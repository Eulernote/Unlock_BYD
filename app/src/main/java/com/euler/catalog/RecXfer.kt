package com.euler.catalog

import android.content.Context
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * Transferência das gravações para o painel do cliente (v190):
 *  - rec_list  → lista os clipes por dia.
 *  - recfetch  → envia um clipe em pedaços base64 (recmeta + recchunk), com confirmação (recack) a cada
 *                pedaço para não inundar a conexão/o navegador. O hub repassa tudo ao cliente (msg com "v").
 * Os pedaços vão de 256 KB (≈342 KB em base64), bem abaixo do limite de 1 MiB por mensagem.
 */
object RecXfer {
    private const val CH = 256 * 1024
    private val senders = ConcurrentHashMap<String, Sender>()

    /** v234: "S/<dia>/<clipe>" = clipe do sentinela (pasta "Carro desligado"); sem prefixo = carro ligado. */
    private fun raiz(ctx: Context, rel: String): Pair<File, String> =
        if (rel.startsWith("S/")) RecCam.recRoot(ctx, "desligado") to rel.removePrefix("S/") else RecCam.recRoot(ctx, "ligado") to rel

    fun list(ctx: Context, v: String, send: (JSONObject) -> Unit, sentinela: Boolean = false) {
        Thread {
            try {
                val root = RecCam.recRoot(ctx, if (sentinela) "desligado" else "ligado")
                val pre = if (sentinela) "S/" else ""
                val days = root.listFiles()?.filter { it.isDirectory }?.sortedByDescending { it.name } ?: emptyList()
                val arr = JSONArray(); var count = 0
                for (d in days) {
                    val clips = d.listFiles()?.filter { it.isFile && it.name.endsWith(".mp4") }?.sortedByDescending { it.name } ?: continue
                    val cj = JSONArray()
                    for (c in clips) {
                        val t = c.name.substringAfterLast('_').removeSuffix(".mp4").replace('-', ':')
                        val th = File(d, c.name.removeSuffix(".mp4") + ".jpg").isFile
                        cj.put(JSONObject().put("f", pre + d.name + "/" + c.name).put("t", t).put("mb", c.length() / 1048576)
                            .put("kb", c.length() / 1024).put("th", th))
                        count++; if (count >= 400) break
                    }
                    if (cj.length() > 0) arr.put(JSONObject().put("day", d.name).put("clips", cj))
                    if (count >= 400) break
                }
                send(JSONObject().put("t", "reclist").put("v", v).put("m", if (sentinela) "s" else "").put("days", arr))
            } catch (e: Throwable) {
                send(JSONObject().put("t", "reclist").put("v", v).put("err", e.message ?: "erro"))
            }
        }.start()
    }

    fun fetch(ctx: Context, v: String, rel: String, send: (JSONObject) -> Unit) {
        try {
            val (root, r2) = raiz(ctx, rel)
            val f = File(root, r2)
            // segurança: só arquivos .mp4 realmente dentro da pasta de gravações
            if (!f.canonicalPath.startsWith(root.canonicalPath + File.separator) || !f.isFile || !f.name.endsWith(".mp4")) {
                send(JSONObject().put("t", "recmeta").put("v", v).put("err", "arquivo não encontrado")); return
            }
            cancel(v)
            val s = Sender(v, f, send); senders[v] = s; s.begin()
        } catch (e: Throwable) {
            send(JSONObject().put("t", "recmeta").put("v", v).put("err", e.message ?: "erro"))
        }
    }

    /** v228: miniatura de um clipe (JPG pequeno, numa única mensagem) para a lista do painel. */
    fun thumb(ctx: Context, v: String, rel: String, send: (JSONObject) -> Unit) {
        Thread {
            try {
                val (root, r2) = raiz(ctx, rel)
                val mp4 = File(root, r2)
                val f = File(mp4.parentFile, mp4.name.removeSuffix(".mp4") + ".jpg")
                if (!f.canonicalPath.startsWith(root.canonicalPath + File.separator) || !f.isFile || f.length() > 200_000) {
                    send(JSONObject().put("t", "recthumb").put("v", v).put("f", rel).put("err", "sem miniatura")); return@Thread
                }
                send(JSONObject().put("t", "recthumb").put("v", v).put("f", rel)
                    .put("jpg", Base64.encodeToString(f.readBytes(), Base64.NO_WRAP)))
            } catch (e: Throwable) {
                send(JSONObject().put("t", "recthumb").put("v", v).put("f", rel).put("err", e.message ?: "erro"))
            }
        }.start()
    }

    /** v244: pedaço [off, off+len) de um clipe, para o painel TOCAR enquanto chega (streaming pelo servidor)
     *  e para o download em segundo plano. Responde recpart {rid, off, size, d(base64)}. Até 512 KB por pedido. */
    private val pool = java.util.concurrent.Executors.newFixedThreadPool(3)
    fun range(ctx: Context, v: String, rel: String, rid: String, off: Long, len: Int, send: (JSONObject) -> Unit) {
        pool.execute {
            try {
                val (root, r2) = raiz(ctx, rel)
                val f = File(root, r2)
                if (!f.canonicalPath.startsWith(root.canonicalPath + File.separator) || !f.isFile || !f.name.endsWith(".mp4")) {
                    send(JSONObject().put("t", "recpart").put("v", v).put("rid", rid).put("err", "arquivo não encontrado")); return@execute
                }
                val total = f.length()
                val o = off.coerceIn(0L, total)
                val n = minOf(len.coerceIn(1, 512 * 1024).toLong(), total - o).toInt()
                val buf = ByteArray(n.coerceAtLeast(0))
                java.io.RandomAccessFile(f, "r").use { raf -> raf.seek(o); var lido = 0; while (lido < n) { val r = raf.read(buf, lido, n - lido); if (r <= 0) break; lido += r } }
                send(JSONObject().put("t", "recpart").put("v", v).put("rid", rid).put("off", o).put("size", total)
                    .put("name", f.name).put("push", 1).put("d", Base64.encodeToString(buf, Base64.NO_WRAP)))
            } catch (e: Throwable) {
                send(JSONObject().put("t", "recpart").put("v", v).put("rid", rid).put("err", e.message ?: "erro"))
            }
        }
    }

    /** v245: manda os bytes [off, off+len) do clipe num POST HTTP SEPARADO do websocket (o hub liga direto na
     *  resposta do celular). Assim o vídeo não entope câmera/telemetria/comandos, como acontecia na v244. */
    private val poolPush = java.util.concurrent.Executors.newFixedThreadPool(2)
    fun push(ctx: Context, rel: String, off: Long, len: Long, caminho: String) {
        if (!caminho.startsWith("/hub/push/")) return
        poolPush.execute {
            var con: java.net.HttpURLConnection? = null
            try {
                val (root, r2) = raiz(ctx, rel)
                val f = File(root, r2)
                if (!f.canonicalPath.startsWith(root.canonicalPath + File.separator) || !f.isFile || !f.name.endsWith(".mp4")) return@execute
                val n = minOf(len, f.length() - off)
                if (off < 0 || n <= 0) return@execute
                con = (java.net.URL(Store.SERVER + caminho).openConnection() as java.net.HttpURLConnection).apply {
                    requestMethod = "POST"; doOutput = true; connectTimeout = 15000; readTimeout = 60000
                    setRequestProperty("Content-Type", "application/octet-stream")
                    setFixedLengthStreamingMode(n)
                }
                java.io.RandomAccessFile(f, "r").use { raf ->
                    raf.seek(off)
                    con.outputStream.use { out ->
                        val b = ByteArray(64 * 1024); var falta = n
                        while (falta > 0) { val r = raf.read(b, 0, minOf(b.size.toLong(), falta).toInt()); if (r <= 0) break; out.write(b, 0, r); falta -= r }
                    }
                }
                try { con.responseCode } catch (_: Throwable) {}
            } catch (_: Throwable) {   // celular cancelou/avançou o vídeo → o hub derruba o POST: normal
            } finally { try { con?.disconnect() } catch (_: Throwable) {} }
        }
    }

    fun ack(v: String, seq: Int) { senders[v]?.onAck(seq) }
    fun cancel(v: String) { senders.remove(v)?.stop() }

    private class Sender(val v: String, val f: File, val send: (JSONObject) -> Unit) {
        @Volatile private var acked = -1
        @Volatile private var stopped = false
        private val lock = Object()
        fun onAck(seq: Int) { synchronized(lock) { if (seq > acked) acked = seq; lock.notifyAll() } }
        fun stop() { stopped = true; synchronized(lock) { lock.notifyAll() } }
        fun begin() {
            Thread {
                try {
                    val total = f.length()
                    val n = ((total + CH - 1) / CH).toInt().coerceAtLeast(1)
                    send(JSONObject().put("t", "recmeta").put("v", v).put("name", f.name).put("size", total).put("chunks", n))
                    f.inputStream().use { fis ->
                        val buf = ByteArray(CH); var seq = 0
                        while (seq < n && !stopped) {
                            var off = 0
                            while (off < CH) { val r = fis.read(buf, off, CH - off); if (r <= 0) break; off += r }
                            if (off <= 0) break
                            val b64 = Base64.encodeToString(buf, 0, off, Base64.NO_WRAP)
                            send(JSONObject().put("t", "recchunk").put("v", v).put("seq", seq).put("d", b64).put("last", seq == n - 1))
                            synchronized(lock) {
                                val deadline = System.currentTimeMillis() + 30_000L
                                while (acked < seq && !stopped && System.currentTimeMillis() < deadline) lock.wait(1000)
                            }
                            if (acked < seq) break   // cliente parou de confirmar: aborta
                            seq++
                        }
                    }
                } catch (_: Throwable) {
                } finally { senders.remove(v) }
            }.start()
        }
    }
}
