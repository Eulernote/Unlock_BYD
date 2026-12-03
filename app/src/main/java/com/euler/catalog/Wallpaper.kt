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
    // Valores REAIS do call() do WallpaperProvider (extraídos do DEX do com.byd.wallpaperhome).
    private const val MAIN = "com.byd.wallpaper"
    private val STATE = Uri.parse("content://com.byd.wallpaper/wallpaperState")
    private const val M_SET = "set_wallpaper_path"
    private const val M_RESET = "reset_wallpaper"
    private const val M_CLEAR = "clear_wallpaper"
    private const val M_INFO = "get_wallpaper_info"
    private const val K_PATH = "wallpaper_path"
    private const val K_TYPE = "wallpaper_type"
    private const val K_SERVICE = "wallpaper_service"
    private const val K_THEME = "theme_id"
    private const val K_PKG = "package_name"
    private const val K_VC = "app_version_code"
    private const val K_VN = "app_version_name"
    private const val K_USER = "account_user_id"
    private const val SERVICE = "com.byd.wallpaper.service.BydWallpaperService"
    // Tipos de foto estática (valores reais do DEX), em ordem de probabilidade. A prova varre e confirma.
    private val TIPOS = listOf(2 to "SINGLE_PICTURE", 11 to "THIRD_PARTY", 12 to "SYS_ALBUM_PHOTO", 6 to "SENSE_SINGLE_PICTURE", 3 to "PHONE")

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

    /** Aplica a imagem via call() set_wallpaper_path. Varre os candidatos de type e confirma pelo get_wallpaper_info. */
    fun aplicar(ctx: Context, path: String): String {
        val tema = temaAtual(ctx)
        val vc = try { ctx.packageManager.getPackageInfo(ctx.packageName, 0).let { @Suppress("DEPRECATION") it.versionCode } } catch (_: Throwable) { 0 }
        val vn = try { ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: "" } catch (_: Throwable) { "" }
        val log = StringBuilder("aplicar path=$path tema=$tema\nantes info: ").append(infoResumo(ctx)).append("\n")
        var ok = false
        for ((tipo, nome) in TIPOS) {
            val ex = Bundle().apply {
                putString(K_PATH, path); putInt(K_TYPE, tipo); putString(K_SERVICE, SERVICE)
                if (tema.isNotEmpty()) putString(K_THEME, tema)
                putString(K_PKG, ctx.packageName); putInt(K_VC, vc); putString(K_VN, vn); putInt(K_USER, 0)
            }
            try {
                val r = ctx.contentResolver.call(MAIN, M_SET, path, ex)
                val info = infoResumo(ctx)
                log.append("type=").append(tipo).append("(").append(nome).append(") → ret=").append(bundleStr(r)).append(" | info: ").append(info).append("\n")
                if (info.contains("ul_wall") || estadoCurto(ctx).contains("ul_wall")) { ok = true; break }
            } catch (t: Throwable) { log.append("type=").append(tipo).append("(").append(nome).append(") ERRO: ").append(t.javaClass.simpleName).append(" ").append(t.message?.take(80)).append("\n") }
        }
        return (if (ok) "papel de parede aplicado\n" else "não confirmei a aplicação (ver log)\n") + log.toString().take(1900)
    }

    /** Resumo do get_wallpaper_info (path/type/status) — é onde o papel de parede ativo aparece. */
    private fun infoResumo(ctx: Context): String {
        return try {
            val r = ctx.contentResolver.call(MAIN, M_INFO, null, Bundle()) ?: return "info=null"
            "path=" + (r.getString("wallpaper_path") ?: "") + " type=" + r.get("wallpaper_type") + " status=" + r.get("wallpaper_status")
        } catch (t: Throwable) { "info err:${t.message?.take(50)}" }
    }

    fun voltarPadrao(ctx: Context): String {
        val log = StringBuilder("reset\nantes: ").append(estadoCurto(ctx)).append("\n")
        var ok = false
        for (m in listOf(M_RESET, M_CLEAR)) {
            try {
                val r = ctx.contentResolver.call(MAIN, m, null, Bundle())
                val depois = estadoCurto(ctx)
                log.append(m).append(" → ").append(bundleStr(r)).append(" | depois: ").append(depois).append("\n")
                if (!depois.contains("ul_wall")) ok = true
            } catch (t: Throwable) { log.append(m).append(" ERRO: ").append(t.message?.take(80)).append("\n") }
        }
        return (if (ok) "papel de parede de fábrica restaurado\n" else "reset não confirmado (ver log)\n") + log.toString().take(1300)
    }

    /** Prova completa: lê estado, pede info, gera imagem teste e tenta aplicar — relatório pro painel. */
    fun prova(ctx: Context): String {
        val sb = StringBuilder("== PROVA DO PAPEL DE PAREDE ==\n")
        sb.append("estado atual:\n").append(estado(ctx)).append("\n")
        sb.append("info: ").append(infoResumo(ctx)).append("\n")
        val bytes = try {
            val bmp = Bitmap.createBitmap(1920, 720, Bitmap.Config.ARGB_8888)
            val c = Canvas(bmp); c.drawColor(Color.rgb(12, 21, 19))
            val p = Paint(Paint.ANTI_ALIAS_FLAG); p.color = Color.rgb(25, 227, 195); p.textSize = 92f; p.textAlign = Paint.Align.CENTER
            c.drawText("Upgrade Lab", 960f, 380f, p)
            val bos = ByteArrayOutputStream(); bmp.compress(Bitmap.CompressFormat.JPEG, 92, bos); bos.toByteArray()
        } catch (t: Throwable) { null } ?: run { sb.append("não gerei a imagem teste\n"); return sb.toString().take(2000) }

        // A) caminho privado do app (via set_wallpaper_path)
        val path = salvar(ctx, bytes)
        if (path != null) { sb.append("\n[A] arquivo do app:\n").append(aplicar(ctx, path)) }

        // B) imagem no ÁLBUM (galeria) — o carro aceita foto que esteja no álbum (type SYS_ALBUM_PHOTO)
        val album = salvarNoAlbum(ctx, bytes)
        sb.append("\n[B] álbum: ").append(album ?: "falhou ao salvar no álbum").append("\n")
        if (album != null && !sb.toString().contains("ul_wall")) sb.append(aplicarAlbum(ctx, album))

        // C) BydWallpaperManager via reflexão (serviço de sistema)
        sb.append("\n[C] ").append(tentarManager(ctx, album ?: path ?: ""))
        return sb.toString().take(3200)
    }

    /** Salva a imagem no álbum (MediaStore/Pictures) e devolve o caminho real (_data). */
    private fun salvarNoAlbum(ctx: Context, bytes: ByteArray): String? {
        return try {
            val cv = android.content.ContentValues().apply {
                put(android.provider.MediaStore.Images.Media.DISPLAY_NAME, "ul_wall.jpg")
                put(android.provider.MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                if (android.os.Build.VERSION.SDK_INT >= 29) put(android.provider.MediaStore.Images.Media.RELATIVE_PATH, "Pictures/UpgradeLab")
            }
            val uri = ctx.contentResolver.insert(android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cv) ?: return null
            ctx.contentResolver.openOutputStream(uri)?.use { it.write(bytes); it.flush() }
            var data: String? = null
            ctx.contentResolver.query(uri, arrayOf(android.provider.MediaStore.Images.Media.DATA), null, null, null)?.use { if (it.moveToFirst()) data = it.getString(0) }
            data
        } catch (t: Throwable) { null }
    }

    /** Aplica a imagem do álbum via set_wallpaper_path com os tipos de foto de álbum. */
    private fun aplicarAlbum(ctx: Context, path: String): String {
        val tema = temaAtual(ctx)
        val log = StringBuilder("aplicarAlbum path=$path\n")
        for ((tipo, nome) in listOf(12 to "SYS_ALBUM_PHOTO", 2 to "SINGLE_PICTURE", 6 to "SENSE_SINGLE_PICTURE")) {
            val ex = Bundle().apply {
                putString(K_PATH, path); putInt(K_TYPE, tipo); putString(K_SERVICE, SERVICE)
                if (tema.isNotEmpty()) putString(K_THEME, tema)
                putString(K_PKG, ctx.packageName); putInt(K_USER, 0)
            }
            try {
                val r = ctx.contentResolver.call(MAIN, M_SET, path, ex)
                log.append("type=").append(tipo).append("(").append(nome).append(") → ret=").append(bundleStr(r)).append(" | info: ").append(infoResumo(ctx)).append("\n")
                if (infoResumo(ctx).contains("ul_wall")) break
            } catch (t: Throwable) { log.append("type=").append(tipo).append(" ERRO: ").append(t.message?.take(70)).append("\n") }
        }
        return log.toString()
    }

    /** Plano B: android.app.BydWallpaperManager via reflexão (temos APIs escondidas liberadas). */
    private fun tentarManager(ctx: Context, path: String): String {
        return try {
            val cls = Class.forName("android.app.BydWallpaperManager")
            var mgr: Any? = null
            val como = StringBuilder("BydWallpaperManager achado; ")
            for (sv in listOf("bydwallpaper", "byd_wallpaper", "wallpaper")) {
                try { val m = ctx.getSystemService(sv); if (m != null && cls.isInstance(m)) { mgr = m; como.append("via getSystemService($sv); "); break } } catch (_: Throwable) {}
            }
            if (mgr == null) { try { mgr = cls.getMethod("getInstance", Context::class.java).invoke(null, ctx); como.append("via getInstance; ") } catch (_: Throwable) {} }
            if (mgr == null) { try { mgr = cls.getConstructor(Context::class.java).newInstance(ctx); como.append("via construtor; ") } catch (_: Throwable) {} }
            if (mgr == null) return como.append("não consegui instanciar").toString()
            val metodos = cls.methods.filter { it.name.contains("Wallpaper") || it.name.contains("updateSelect") }.joinToString(",") { it.name + "(" + it.parameterTypes.joinToString { p -> p.simpleName } + ")" }
            como.append("métodos: ").append(metodos.take(300))
            // tenta updateSelectWallpaperFiles(String, int) e (String, String)
            if (path.isNotEmpty()) {
                for (args in listOf(arrayOf<Any>(path, 2), arrayOf<Any>(path, "2"), arrayOf<Any>(path, 12))) {
                    try {
                        val types = args.map { if (it is Int) Integer.TYPE else String::class.java }.toTypedArray()
                        val mm = cls.getMethod("updateSelectWallpaperFiles", *types)
                        val rr = mm.invoke(mgr, *args)
                        como.append(" | updateSelect(${args[1]})=").append(rr).append(" info:").append(infoResumo(ctx))
                        if (infoResumo(ctx).contains("ul_wall")) break
                    } catch (t: Throwable) { como.append(" | updateSelect(${args[1]}) ERRO:").append(t.cause?.message?.take(50) ?: t.message?.take(50)) }
                }
            }
            como.toString()
        } catch (t: Throwable) { "BydWallpaperManager indisponível: ${t.javaClass.simpleName} ${t.message?.take(80)}" }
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

    /** themeId atual (passado em theme_id ao aplicar). */
    private fun temaAtual(ctx: Context): String {
        return try {
            val c = ctx.contentResolver.query(STATE, null, null, null, null) ?: return ""
            var s = ""
            if (c.moveToFirst()) { val i = c.getColumnIndex("themeId"); if (i >= 0) s = c.getString(i) ?: "" }
            c.close(); s
        } catch (t: Throwable) { "" }
    }
    private fun bundleStr(b: Bundle?): String {
        if (b == null) return "null"
        return try { b.keySet().joinToString(",") { "$it=${b.get(it)}" }.take(220) } catch (t: Throwable) { "bundle" }
    }
}
