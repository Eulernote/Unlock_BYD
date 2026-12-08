package com.euler.catalog

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * Modo Técnico — lado CELULAR (v187).
 * Baixa a coletânea do R2 (catálogo + APKs + ícones) para o armazenamento do celular, espelhando
 * os mesmos caminhos do worker (/catalog.json, /f/apps/..., /f/icons/...). Pula JOGOS por tamanho
 * (acima do teto), que o cliente baixa em casa como de costume.
 *
 * Roda com a internet do celular (em casa, no Wi-Fi). NÃO usa o rewrite do carro.
 */
object TecSync {

    /** Teto para considerar "jogo" e pular. Base: 400 MB. */
    const val GAME_CAP_BYTES = 400L * 1024L * 1024L

    data class Result(
        val baixados: Int, val pulados: Int, val falhas: Int, val bytes: Long, val detalhe: String
    )

    private fun relOf(url: String): String? =
        if (url.startsWith(Store.SERVER)) url.substring(Store.SERVER.length).trimStart('/') else null

    private fun human(n: Long): String = when {
        n >= 1_073_741_824L -> String.format(java.util.Locale.US, "%.1f GB", n / 1_073_741_824.0)
        n >= 1_048_576L -> String.format(java.util.Locale.US, "%.0f MB", n / 1_048_576.0)
        n >= 1024L -> "${n / 1024} KB"
        else -> "$n B"
    }

    /**
     * Sincroniza a coletânea. cap = teto de jogo (bytes). cancel = parar. report = progresso (texto).
     */
    fun sync(
        ctx: Context,
        cap: Long = GAME_CAP_BYTES,
        cancel: () -> Boolean = { false },
        report: (String) -> Unit = {}
    ): Result {
        val base = TecServer.baseDir(ctx)
        report("Baixando catálogo…")
        val catJson = Store.httpGet(Store.CATALOG_URL)
            ?: return Result(0, 0, 0, 0, "Não consegui baixar o catálogo (sem internet no celular?)")
        // salva o catálogo (o carro vai ler daqui)
        try { File(base, "catalog.json").writeText(catJson) } catch (e: Exception) {
            return Result(0, 0, 0, 0, "Falha ao gravar no celular: ${e.message}")
        }

        val apps = try { JSONObject(catJson).optJSONArray("apps") } catch (e: Exception) { null }
            ?: return Result(0, 0, 0, 0, "Catálogo sem lista de apps.")

        var baixados = 0; var pulados = 0; var falhas = 0; var bytes = 0L
        val puladosNomes = ArrayList<String>()

        for (i in 0 until apps.length()) {
            if (cancel()) return Result(baixados, pulados, falhas, bytes, "Cancelado.")
            val o = apps.getJSONObject(i)
            val nome = o.optString("name").ifBlank { o.optString("package") }
            val url = o.optString("url").trim()
            val lock = o.optString("lock_url").trim()
            if (url.isEmpty() || lock.isNotEmpty()) continue  // sem url, ou é o instalador (Unlock/Lock)

            val rel = relOf(url)
            if (rel == null) { continue }  // url fora do nosso servidor: não dá pra servir localmente

            // tamanho: pula jogos (acima do teto). Se não der pra saber, baixa (apps comuns informam).
            val size = Store.remoteSize(url)
            if (size in 1 until Long.MAX_VALUE && size > cap) {
                pulados++; puladosNomes.add("$nome (${human(size)})")
                report("Pulado (jogo): $nome")
                continue
            }

            report("Baixando: $nome" + (if (size > 0) " (${human(size)})" else ""))
            val dest = File(base, rel)
            val ok = downloadTo(url, dest, cancel)
            if (ok) {
                baixados++; bytes += dest.length()
                // ícone (pequeno) — melhor esforço
                val icon = o.optString("icon").trim()
                val iconRel = if (icon.isNotEmpty()) relOf(icon) else null
                if (iconRel != null) try { downloadTo(icon, File(base, iconRel), cancel) } catch (_: Throwable) {}
            } else {
                falhas++
                report("Falhou: $nome")
            }
        }

        val det = StringBuilder()
        det.append("Baixados: $baixados · Pulados (jogos): $pulados · Falhas: $falhas\n")
        det.append("Total: ${human(bytes)}\n")
        if (puladosNomes.isNotEmpty()) det.append("\nJogos pulados (baixar em casa):\n- ").append(puladosNomes.joinToString("\n- "))
        return Result(baixados, pulados, falhas, bytes, det.toString())
    }

    /** Baixa url -> dest (via arquivo temporário), seguindo redirecionamentos. */
    private fun downloadTo(urlStr: String, dest: File, cancel: () -> Boolean): Boolean {
        var url = urlStr; var redirects = 0
        try {
            dest.parentFile?.mkdirs()
            val tmp = File(dest.parentFile, dest.name + ".part")
            while (redirects < 6) {
                val c = (URL(url).openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = false; connectTimeout = 20000; readTimeout = 60000
                }
                val code = c.responseCode
                if (code in 300..399) {
                    val loc = c.getHeaderField("Location"); c.disconnect()
                    if (loc.isNullOrBlank()) return false
                    url = loc; redirects++; continue
                }
                if (code != 200) { c.disconnect(); return false }
                c.inputStream.use { input ->
                    tmp.outputStream().use { outp ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            if (cancel()) { c.disconnect(); tmp.delete(); return false }
                            val n = input.read(buf); if (n < 0) break; outp.write(buf, 0, n)
                        }
                    }
                }
                c.disconnect()
                if (tmp.length() == 0L) { tmp.delete(); return false }
                if (dest.exists()) dest.delete()
                return tmp.renameTo(dest)
            }
            return false
        } catch (e: Exception) { return false }
    }
}
