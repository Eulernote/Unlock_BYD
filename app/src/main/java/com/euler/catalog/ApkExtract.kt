package com.euler.catalog

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * EXTRATOR DE APK (v200+). Pelo menu oculto o técnico lista os apps do carro, escolhe um, e o APK
 * (base + splits) sobe para o painel adm no R2, em extracts/<carro>/, aparecendo na aba "Arquivos".
 * Serve para a gente puxar apps do sistema BYD (ex.: com.byd.carsettings) e fazer engenharia reversa.
 * Autenticado pelo carId (mesmo esquema de /api/trip e /api/diag). Upload em partes (multipart R2).
 */
object ApkExtract {
    private const val PART = 8 * 1024 * 1024   // 8 MB por parte (multipart R2 exige >=5MB, exceto a última)

    data class AppInfo(val label: String, val pkg: String, val vc: Long, val size: Long, val files: List<File>)

    /** Todos os apps instalados que têm APK legível, ordenados por nome. */
    fun listApps(ctx: Context): List<AppInfo> {
        val pm = ctx.packageManager
        val out = ArrayList<AppInfo>()
        val pks = try { pm.getInstalledPackages(0) } catch (_: Throwable) { emptyList() }
        for (pi in pks) {
            try {
                val ai = pi.applicationInfo ?: continue
                val files = ArrayList<File>()
                ai.sourceDir?.let { files.add(File(it)) }
                ai.splitSourceDirs?.forEach { s -> files.add(File(s)) }
                if (files.isEmpty() || !files[0].exists()) continue
                val size = files.sumOf { try { it.length() } catch (_: Throwable) { 0L } }
                val vc = if (android.os.Build.VERSION.SDK_INT >= 28) pi.longVersionCode else @Suppress("DEPRECATION") pi.versionCode.toLong()
                val label = try { pm.getApplicationLabel(ai).toString() } catch (_: Throwable) { pi.packageName }
                out.add(AppInfo(label, pi.packageName, vc, size, files))
            } catch (_: Throwable) {}
        }
        out.sortBy { it.label.lowercase() }
        return out
    }

    /** Envia os APKs (base + splits) de um app ao painel. Devolve texto de resultado. */
    fun upload(ctx: Context, app: AppInfo, progress: (String) -> Unit): String {
        val id = Store.carId(ctx)
        var enviados = 0
        for ((idx, f) in app.files.withIndex()) {
            if (!f.exists()) continue
            val nome = if (idx == 0) "${app.pkg}__v${app.vc}__base.apk" else "${app.pkg}__v${app.vc}__${f.name}"
            val ok = enviarArquivo(ctx, id, nome, f) { pct -> progress("Enviando ${app.label}" + (if (app.files.size > 1) " (${idx + 1}/${app.files.size})" else "") + "…  $pct%") }
            if (!ok) return "falhou ao enviar ${f.name}"
            enviados++
        }
        return "✓ $enviados arquivo(s) no painel (aba Arquivos → extracts/$id)"
    }

    private fun enviarArquivo(ctx: Context, id: String, name: String, f: File, progress: (Int) -> Unit): Boolean {
        val s = Store.httpPostJson(Store.SERVER + "/api/apk/start", JSONObject().put("id", id).put("name", name).toString()) ?: return false
        val sj = try { JSONObject(s) } catch (_: Throwable) { return false }
        if (!sj.optBoolean("ok")) return false
        val uploadId = sj.optString("uploadId"); val key = sj.optString("key")
        if (uploadId.isEmpty() || key.isEmpty()) return false
        val total = f.length()
        val parts = JSONArray()
        var n = 1
        try {
            f.inputStream().use { ins ->
                val buf = ByteArray(PART)
                var lido = 0L
                while (true) {
                    var off = 0
                    while (off < PART) { val k = ins.read(buf, off, PART - off); if (k < 0) break; off += k }
                    if (off == 0) break
                    val bytes = if (off == PART) buf else buf.copyOf(off)
                    val url = Store.SERVER + "/api/apk/part?car=" + enc(id) + "&key=" + enc(key) + "&uploadId=" + enc(uploadId) + "&n=" + n
                    val pr = putBytes(url, bytes) ?: return false
                    val part = try { JSONObject(pr).optJSONObject("part") } catch (_: Throwable) { null } ?: return false
                    parts.put(JSONObject().put("partNumber", part.optInt("partNumber", n)).put("etag", part.optString("etag")))
                    lido += off; n++
                    if (total > 0) progress(((lido * 100) / total).toInt())
                    if (off < PART) break
                }
            }
        } catch (_: Throwable) { return false }
        val d = Store.httpPostJson(Store.SERVER + "/api/apk/done",
            JSONObject().put("id", id).put("key", key).put("uploadId", uploadId).put("parts", parts).toString()) ?: return false
        return try { JSONObject(d).optBoolean("ok") } catch (_: Throwable) { false }
    }

    private fun enc(s: String) = java.net.URLEncoder.encode(s, "UTF-8")

    private fun putBytes(urlStr: String, bytes: ByteArray): String? {
        return try {
            val c = URL(urlStr).openConnection() as HttpURLConnection
            c.requestMethod = "PUT"
            c.doOutput = true
            c.connectTimeout = 15000; c.readTimeout = 120000
            c.setFixedLengthStreamingMode(bytes.size)
            c.setRequestProperty("Content-Type", "application/octet-stream")
            c.outputStream.use { it.write(bytes) }
            val code = c.responseCode
            val body = (if (code in 200..299) c.inputStream else c.errorStream)?.bufferedReader()?.use { it.readText() }
            if (code in 200..299) body else null
        } catch (_: Throwable) { null }
    }
}
