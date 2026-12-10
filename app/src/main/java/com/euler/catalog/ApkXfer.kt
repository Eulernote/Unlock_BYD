package com.euler.catalog

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * EXTRATOR DE APK (v201) — lista os apps instalados no carro e envia o APK escolhido para o painel,
 * reusando o MESMO transporte das gravações (blocos base64 pelo hub; o painel remonta e baixa):
 *  - apk_list  → lista pacote, nome, versão, tamanho, se é do sistema e nº de splits.
 *  - apkfetch  → envia o(s) arquivo(s) APK do pacote em pedaços (apkmeta + apkchunk), com apkack a cada bloco.
 * Pega QUALQUER app que o PackageManager enxergue — inclui os do sistema BYD (ex.: com.byd.carsettings),
 * que é o que a gente precisa pra engenharia reversa. Apps divididos vão com o base + os splits, em sequência.
 */
object ApkXfer {
    private const val CH = 256 * 1024
    private val senders = ConcurrentHashMap<String, Sender>()

    fun list(ctx: Context, v: String, send: (JSONObject) -> Unit) {
        Thread {
            try {
                val pm = ctx.packageManager
                val arr = JSONArray()
                for (ai in pm.getInstalledApplications(0).sortedBy { it.packageName }) {
                    val pkg = ai.packageName
                    val nome = try { pm.getApplicationLabel(ai).toString() } catch (_: Throwable) { pkg }
                    val sys = (ai.flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)) != 0
                    val vc = try {
                        val pi = pm.getPackageInfo(pkg, 0)
                        if (Build.VERSION.SDK_INT >= 28) pi.longVersionCode else @Suppress("DEPRECATION") pi.versionCode.toLong()
                    } catch (_: Throwable) { 0L }
                    val splits = try { ai.splitSourceDirs?.size ?: 0 } catch (_: Throwable) { 0 }
                    val size = try { File(ai.sourceDir).length() + (ai.splitSourceDirs?.sumOf { File(it).length() } ?: 0L) } catch (_: Throwable) { 0L }
                    arr.put(JSONObject().put("pkg", pkg).put("nome", nome).put("sys", sys)
                        .put("vc", vc).put("splits", splits).put("mb", size / 1048576))
                }
                send(JSONObject().put("t", "apklist").put("v", v).put("apps", arr))
            } catch (e: Throwable) {
                send(JSONObject().put("t", "apklist").put("v", v).put("err", e.message ?: "erro"))
            }
        }.start()
    }

    fun fetch(ctx: Context, v: String, pkg: String, send: (JSONObject) -> Unit) {
        try {
            val ai = ctx.packageManager.getApplicationInfo(pkg, 0)
            val files = ArrayList<Pair<String, File>>()
            File(ai.sourceDir).let { if (it.isFile) files.add("$pkg.apk" to it) }                      // base
            ai.splitSourceDirs?.forEach { sp -> File(sp).let { if (it.isFile) files.add("$pkg.${it.name}" to it) } }  // splits
            if (files.isEmpty()) { send(JSONObject().put("t", "apkmeta").put("v", v).put("err", "sem arquivo de APK")); return }
            cancel(v)
            val s = Sender(v, files, send); senders[v] = s; s.begin()
        } catch (e: Throwable) {
            send(JSONObject().put("t", "apkmeta").put("v", v).put("err", e.message ?: "erro"))
        }
    }

    fun ack(v: String, seq: Int) { senders[v]?.onAck(seq) }
    fun cancel(v: String) { senders.remove(v)?.stop() }

    private class Sender(val v: String, val files: List<Pair<String, File>>, val send: (JSONObject) -> Unit) {
        @Volatile private var acked = -1
        @Volatile private var stopped = false
        private val lock = Object()
        fun onAck(seq: Int) { synchronized(lock) { if (seq > acked) acked = seq; lock.notifyAll() } }
        fun stop() { stopped = true; synchronized(lock) { lock.notifyAll() } }
        fun begin() {
            Thread {
                try {
                    for ((idx, pair) in files.withIndex()) {
                        if (stopped) break
                        val (nome, f) = pair
                        acked = -1
                        val total = f.length()
                        val n = ((total + CH - 1) / CH).toInt().coerceAtLeast(1)
                        // fileIdx/files deixam o painel saber que é um novo arquivo (apps com splits mandam vários)
                        send(JSONObject().put("t", "apkmeta").put("v", v).put("name", nome).put("size", total)
                            .put("chunks", n).put("fileIdx", idx).put("files", files.size))
                        f.inputStream().use { fis ->
                            val buf = ByteArray(CH); var seq = 0
                            while (seq < n && !stopped) {
                                var off = 0
                                while (off < CH) { val r = fis.read(buf, off, CH - off); if (r <= 0) break; off += r }
                                if (off <= 0) break
                                val b64 = Base64.encodeToString(buf, 0, off, Base64.NO_WRAP)
                                send(JSONObject().put("t", "apkchunk").put("v", v).put("seq", seq).put("d", b64)
                                    .put("last", seq == n - 1).put("fileIdx", idx))
                                synchronized(lock) {
                                    val deadline = System.currentTimeMillis() + 30_000L
                                    while (acked < seq && !stopped && System.currentTimeMillis() < deadline) lock.wait(1000)
                                }
                                if (acked < seq) { stopped = true; break }   // painel parou de confirmar
                                seq++
                            }
                        }
                    }
                } catch (_: Throwable) {
                } finally { senders.remove(v) }
            }.start()
        }
    }
}
