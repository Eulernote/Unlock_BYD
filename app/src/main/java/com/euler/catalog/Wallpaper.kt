package com.euler.catalog

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.net.Uri
import android.os.Bundle
import android.util.Base64
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream

/**
 * PAPEL DE PAREDE (v14.21). A BYD não usa o WallpaperManager padrão (por isso a tela preta): o fundo
 * é um live wallpaper (BydWallpaperService) que lê do provider content://com.byd.wallpaper.
 * Escrever direto no provider exige a permissão signature WRITE_SETTINGS, que app de terceiro não tem.
 * Mas o provider expõe call() com métodos prontos (METHOD_SET_WALLPAPER_PATH / METHOD_RESET_WALLPAPER),
 * e o call() não é barrado pela permissão de escrita — é por aí que aplicamos a foto.
 * READ_SETTINGS é 'normal', então conseguimos LER o estado (wallpaperState) pra confirmar.
 */
object Wallpaper {
    private const val LINK = "com.byd.wallpaper.link"   // authority (call por authority: API baixa)
    private const val MAIN = "com.byd.wallpaper"
    private val STATE = Uri.parse("content://com.byd.wallpaper/wallpaperState")
    private const val M_SET = "METHOD_SET_WALLPAPER_PATH"
    private const val M_RESET = "METHOD_RESET_WALLPAPER"
    private const val M_CLEAR = "METHOD_CLEAR_WALLPAPER"
    private const val M_INFO = "METHOD_GET_WALLPAPER_INFO"
    private const val K_PATH = "METHOD_KEY_WALLPAPER_PATH"
    private const val K_TYPE = "METHOD_KEY_WALLPAPER_TYPE"
    private const val K_SERVICE = "METHOD_KEY_WALLPAPER_SERVICE"
    private const val K_STATUS = "METHOD_KEY_WALLPAPER_STATUS"
    private const val SERVICE = "com.byd.wallpaper.service.BydWallpaperService"

    private fun salvar(ctx: Context, bytes: ByteArray): String? = try {
        val dir = ctx.getExternalFilesDir(null) ?: ctx.filesDir
        val f = File(dir, "ul_wall.jpg"); FileOutputStream(f).use { it.write(bytes); it.flush() }
        try { f.setReadable(true, false) } catch (_: Throwable) {}
        f.absolutePath
    } catch (t: Throwable) { null }

    fun aplicarDaWeb(ctx: Context): String {
        val app = ctx.applicationContext
        val b64 = try { Store.httpGet(Store.SERVER + "/c/api/wall-img?car=" + Store.carId(app)) } catch (t: Throwable) { return "erro ao baixar: ${t.message}" }
        if (b64.isNullOrBlank()) return "sem imagem no servidor"
        val bytes = try { Base64.decode(b64.trim(), Base64.DEFAULT) } catch (t: Throwable) { return "imagem inválida" }
        val path = salvar(app, bytes) ?: return "erro ao salvar imagem"
        return aplicar(app, path)
    }

    /** Aplica a imagem via call() do provider BYD. Tenta link e main; type nos candidatos conhecidos. */
    fun aplicar(ctx: Context, path: String): String {
        val log = StringBuilder("aplicar path=$path\nantes: ").append(estadoCurto(ctx)).append("\n")
        var ok = false
        outer@ for (auth in listOf(LINK, MAIN)) {
            for (tipo in listOf(10, 7, 1, 13, 12)) {
                val ex = Bundle().apply {
                    putString(K_PATH, path); putInt(K_TYPE, tipo)
                    putString(K_SERVICE, SERVICE); putInt(K_STATUS, 1)
                }
                try {
                    val r = ctx.contentResolver.call(auth, M_SET, path, ex)
                    val depois = estadoCurto(ctx)
                    log.append(shortAuth(auth)).append(" type=").append(tipo).append(" → ret=").append(bundleStr(r)).append(" | depois: ").append(depois).append("\n")
                    if (depois.contains("ul_wall") || bundleStr(r).contains("true")) { ok = true; break@outer }
                } catch (t: Throwable) { log.append(shortAuth(auth)).append(" type=").append(tipo).append(" ERRO: ").append(t.javaClass.simpleName).append(" ").append(t.message?.take(90)).append("\n") }
            }
        }
        return (if (ok) "papel de parede aplicado\n" else "não confirmei a aplicação (ver log)\n") + log.toString().take(1700)
    }

    fun voltarPadrao(ctx: Context): String {
        val log = StringBuilder("reset\nantes: ").append(estadoCurto(ctx)).append("\n")
        var ok = false
        for (auth in listOf(LINK, MAIN)) for (m in listOf(M_RESET, M_CLEAR)) {
            try {
                val r = ctx.contentResolver.call(auth, m, null, Bundle())
                log.append(shortAuth(auth)).append(" ").append(m).append(" → ").append(bundleStr(r)).append("\n")
                if (r != null) ok = true
            } catch (t: Throwable) { log.append(shortAuth(auth)).append(" ").append(m).append(" ERRO: ").append(t.message?.take(80)).append("\n") }
        }
        log.append("depois: ").append(estadoCurto(ctx))
        return (if (ok) "papel de parede de fábrica restaurado\n" else "reset não confirmado (ver log)\n") + log.toString().take(1300)
    }

    /** Prova completa: lê estado, pede info, gera imagem teste e tenta aplicar — relatório pro painel. */
    fun prova(ctx: Context): String {
        val sb = StringBuilder("== PROVA DO PAPEL DE PAREDE ==\n")
        sb.append("estado atual:\n").append(estado(ctx)).append("\n")
        for (auth in listOf(LINK, MAIN)) {
            try { val r = ctx.contentResolver.call(auth, M_INFO, null, Bundle()); sb.append("info ").append(shortAuth(auth)).append(": ").append(bundleStr(r)).append("\n") }
            catch (t: Throwable) { sb.append("info ").append(shortAuth(auth)).append(" ERRO: ").append(t.message?.take(90)).append("\n") }
        }
        val path = try {
            val bmp = Bitmap.createBitmap(1920, 720, Bitmap.Config.ARGB_8888)
            val c = Canvas(bmp); c.drawColor(Color.rgb(12, 21, 19))
            val p = Paint(Paint.ANTI_ALIAS_FLAG); p.color = Color.rgb(25, 227, 195); p.textSize = 92f; p.textAlign = Paint.Align.CENTER
            c.drawText("Upgrade Lab", 960f, 380f, p)
            val bos = ByteArrayOutputStream(); bmp.compress(Bitmap.CompressFormat.JPEG, 92, bos)
            salvar(ctx, bos.toByteArray())
        } catch (t: Throwable) { null }
        if (path == null) { sb.append("não gerei a imagem teste\n"); return sb.toString().take(2000) }
        sb.append("\n").append(aplicar(ctx, path))
        return sb.toString().take(2600)
    }

    /** Leitura completa do wallpaperState (precisa de READ_SETTINGS, que é 'normal'). */
    fun estado(ctx: Context): String {
        return try {
            val c = ctx.contentResolver.query(STATE, null, null, null, null) ?: return "provider: null"
            val sb = StringBuilder("colunas=").append(c.columnNames.joinToString(",")).append(" linhas=").append(c.count).append("\n")
            var n = 0
            while (c.moveToNext() && n < 3) {
                for (i in 0 until c.columnCount) sb.append("  ").append(c.getColumnName(i)).append("=").append(try { c.getString(i) } catch (_: Throwable) { "?" })
                sb.append("\n"); n++
            }
            c.close(); sb.toString()
        } catch (t: Throwable) { "provider ERRO: ${t.javaClass.simpleName} ${t.message?.take(120)}" }
    }

    private fun estadoCurto(ctx: Context): String {
        return try {
            val c = ctx.contentResolver.query(STATE, null, null, null, null) ?: return "null"
            var s = "—"
            if (c.moveToFirst()) {
                val ip = c.getColumnIndex("selectPath"); val it = c.getColumnIndex("type")
                s = "type=" + (if (it >= 0) c.getString(it) else "?") + " path=" + (if (ip >= 0) (c.getString(ip) ?: "") else "?")
            }
            c.close(); s
        } catch (t: Throwable) { "err:${t.message?.take(50)}" }
    }

    private fun shortAuth(a: String) = if (a.endsWith(".link")) "link" else "main"
    private fun bundleStr(b: Bundle?): String {
        if (b == null) return "null"
        return try { b.keySet().joinToString(",") { "$it=${b.get(it)}" }.take(220) } catch (t: Throwable) { "bundle" }
    }
}
