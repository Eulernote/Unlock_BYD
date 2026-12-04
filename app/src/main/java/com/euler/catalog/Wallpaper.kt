package com.euler.catalog

import android.app.WallpaperManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.net.Uri
import android.os.Build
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
        // Fura cache (CF/cliente): a leitura logo após o upload podia pegar imagem antiga.
        val url = Store.SERVER + "/c/api/wall-img?car=" + Store.carId(app) + "&t=" + System.currentTimeMillis()
        val b64 = try { Store.httpGet(url) } catch (t: Throwable) { return "erro ao baixar: ${t.message}" }
        if (b64.isNullOrBlank()) return "sem imagem no servidor"
        val bytes = try { Base64.decode(b64.trim(), Base64.DEFAULT) } catch (t: Throwable) { return "imagem inválida" }
        // Dimensão de ORIGEM da imagem baixada — p/ diagnóstico (foto do cliente = 1920x1080/1080x1920;
        // a imagem de teste do app = 1280x1280).
        val origem = try {
            val o = BitmapFactory.Options(); o.inJustDecodeBounds = true
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o); "${o.outWidth}x${o.outHeight}"
        } catch (_: Throwable) { "?" }
        // 1º: caminho NATIVO da BYD (android.app.BydWallpaperManager) — o mesmo que a galeria usa, que
        // renderiza de verdade (type=2). O WallpaperManager padrão (type=11) está saindo preto neste launcher.
        val rb = aplicarBYD(app, bytes)
        if (rb.startsWith("papel BYD aplicado")) return "$rb · origem $origem, ${bytes.size}B"
        // 2º: WallpaperManager padrão (reserva).
        val r = aplicarPadrao(app, bytes)
        if (r.startsWith("papel de parede aplicado")) return "$r · origem $origem, ${bytes.size}B · (BYD: ${rb.take(80)})"
        // Reserva: salva no álbum e abre a galeria da BYD (1 toque) caso o padrão falhe.
        val uri = salvarNoAlbumUri(app, bytes) ?: return r
        return "$r | reserva: " + abrirGaleria(app, uri)
    }

    /** Aplica via WallpaperManager padrão (home + bloqueio). Faz center-crop pra proporção da
     *  tela (sem distorcer). A tela do Dolphin Mini gira: usamos o maior lado como alvo e deixamos
     *  o sistema recortar ao girar. */
    fun aplicarPadrao(ctx: Context, bytes: ByteArray): String {
        val wm = WallpaperManager.getInstance(ctx.applicationContext)
        val raw = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return "imagem inválida"
        val dm = ctx.resources.displayMetrics
        // alvo = tela atual (cobrindo os dois lados caso a tela gire)
        val sw = Math.max(dm.widthPixels, if (wm.desiredMinimumWidth > 0) wm.desiredMinimumWidth else 0)
        val sh = Math.max(dm.heightPixels, if (wm.desiredMinimumHeight > 0) wm.desiredMinimumHeight else 0)
        val tw = if (sw > 0) sw else raw.width
        val th = if (sh > 0) sh else raw.height
        val bmp = try { centerCrop(raw, tw, th) } catch (_: Throwable) { raw }
        return try {
            if (Build.VERSION.SDK_INT >= 24) wm.setBitmap(bmp, null, true, WallpaperManager.FLAG_SYSTEM or WallpaperManager.FLAG_LOCK)
            else @Suppress("DEPRECATION") wm.setBitmap(bmp)
            try { wm.forgetLoadedWallpaper() } catch (_: Throwable) {}
            "papel de parede aplicado (${bmp.width}x${bmp.height})"
        } catch (t: Throwable) { "erro ao aplicar padrão: ${t.javaClass.simpleName} ${t.message}" }
    }

    /** Caminho NATIVO da BYD: android.app.BydWallpaperManager (via reflexão; temos APIs escondidas).
     *  Reflete a assinatura real de setBYDWallpaper e chama preenchendo os argumentos por tipo. */
    fun aplicarBYD(ctx: Context, bytes: ByteArray): String {
        val log = StringBuilder("\n-- BydWallpaperManager --\n")
        val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return "imagem inválida"
        val f = File(ctx.filesDir, "byd_wall.jpg")
        try { FileOutputStream(f).use { bmp.compress(Bitmap.CompressFormat.JPEG, 92, it) } } catch (_: Throwable) {}
        return try {
            val cls = Class.forName("android.app.BydWallpaperManager")
            val mgr = cls.getMethod("getInstance").invoke(null)
            try { cls.getMethod("setContext", Context::class.java).invoke(mgr, ctx.applicationContext) } catch (_: Throwable) {}
            for (m in cls.methods) { val n = m.name; if (n.contains("allpaper", true)) log.append("· ").append(n).append("(").append(m.parameterTypes.joinToString { it.simpleName }).append("):").append(m.returnType.simpleName).append("\n") }
            val setM = cls.methods.firstOrNull { it.name == "setBYDWallpaper" } ?: cls.methods.firstOrNull { it.name.equals("setBydWallpaper", true) }
            if (setM == null) return "classe existe, sem setBYDWallpaper$log"
            val pt = setM.parameterTypes
            val args = arrayOfNulls<Any?>(pt.size)
            for (i in pt.indices) {
                val p = pt[i]
                args[i] = when {
                    p == Bitmap::class.java -> bmp
                    p == String::class.java -> f.absolutePath
                    p == Context::class.java -> ctx.applicationContext
                    p == Int::class.javaPrimitiveType || p == Integer::class.java -> 2 // SINGLE_PICTURE
                    p == Boolean::class.javaPrimitiveType || p == java.lang.Boolean::class.java -> true
                    else -> null
                }
            }
            val r = setM.invoke(mgr, *args)
            "papel BYD aplicado: setBYDWallpaper(${pt.joinToString { it.simpleName }}) → $r$log"
        } catch (t: Throwable) { ("falhou BYD: ${t.javaClass.simpleName} ${t.message}$log").take(1500) }
    }

    /** Recorta a imagem no centro pra preencher tw×th preservando a proporção (sem esticar). */
    private fun centerCrop(src: Bitmap, tw: Int, th: Int): Bitmap {
        if (tw <= 0 || th <= 0) return src
        val scale = Math.max(tw.toFloat() / src.width, th.toFloat() / src.height)
        val sw = Math.round(src.width * scale)
        val sh = Math.round(src.height * scale)
        val scaled = Bitmap.createScaledBitmap(src, Math.max(sw, tw), Math.max(sh, th), true)
        val x = Math.max(0, (scaled.width - tw) / 2)
        val y = Math.max(0, (scaled.height - th) / 2)
        return Bitmap.createBitmap(scaled, x, y, Math.min(tw, scaled.width), Math.min(th, scaled.height))
    }

    /** Abre a nossa foto do álbum na galeria da BYD (ImageShowActivity exportada) pra aplicar com 1 toque. */
    fun abrirGaleria(ctx: Context, uri: android.net.Uri): String {
        val alvo = android.content.Intent(android.content.Intent.ACTION_VIEW)
            .setDataAndType(uri, "image/jpeg")
            .addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            ctx.startActivity(android.content.Intent(alvo).setClassName("com.byd.auto_photo", "com.byd.auto_photo.ImageShowActivity"))
            "foto no álbum — abri a galeria; toque em \"Usar como papel de parede\""
        } catch (t: Throwable) {
            try { ctx.startActivity(alvo); "foto no álbum — abri o visualizador; toque em usar como papel de parede" }
            catch (e: Throwable) { "foto salva no álbum (abra Álbuns → a foto → \"Usar como papel de parede\")" }
        }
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

    /** Remove o papel de parede custom (WallpaperManager padrão) — o sistema volta ao padrão da BYD. */
    fun voltarPadrao(ctx: Context): String = try {
        val wm = WallpaperManager.getInstance(ctx.applicationContext)
        if (Build.VERSION.SDK_INT >= 24) wm.clear(WallpaperManager.FLAG_SYSTEM or WallpaperManager.FLAG_LOCK) else @Suppress("DEPRECATION") wm.clear()
        try { wm.forgetLoadedWallpaper() } catch (_: Throwable) {}
        "papel de parede de fábrica restaurado"
    } catch (t: Throwable) { "falhou: ${t.javaClass.simpleName} ${t.message}" }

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

        // E) WallpaperManager PADRÃO (igual ao Wallcraft).
        sb.append("\n[E] WallpaperManager padrão: ").append(aplicarPadrao(ctx, bytes)).append("\n")

        // F) BYD NATIVO (android.app.BydWallpaperManager) — caminho da galeria. Aplicado por ÚLTIMO
        // de propósito: é o resultado que deve ficar visível na tela pra você conferir se renderiza.
        sb.append("\n[F] BYD nativo: ").append(aplicarBYD(ctx, bytes)).append("\n")

        // A) caminho privado do app (via set_wallpaper_path)
        val path = salvar(ctx, bytes)
        if (path != null) { sb.append("\n[A] arquivo do app:\n").append(aplicar(ctx, path)) }

        // B) imagem no ÁLBUM via set_wallpaper_path (type SYS_ALBUM_PHOTO)
        val albumUri = salvarNoAlbumUri(ctx, bytes)
        val album = albumUri?.let { uriPath(ctx, it) }
        sb.append("\n[B] álbum: ").append(album ?: albumUri?.toString() ?: "falhou").append("\n")
        if (album != null) sb.append(aplicarAlbum(ctx, album))

        // C) handlers de intent de papel de parede
        sb.append("\n[C] handlers:\n").append(handlersIntent(ctx))

        // D) providers de tema (multipletheme/automultipletheme) — se a escrita for 'normal'
        sb.append("\n[D] tema:\n").append(tentarTema(ctx, album ?: ""))
        return sb.toString().take(4000)
    }

    /** Tenta aplicar pelos providers de tema da BYD (multipletheme/automultipletheme). */
    private fun tentarTema(ctx: Context, path: String): String {
        val sb = StringBuilder()
        val autoridades = listOf("com.byd.multipletheme.ContentProvider", "com.byd.automultipletheme.ContentProvider")
        for (auth in autoridades) {
            val base = "content://$auth/wallpaper"
            // 1) query (ver se temos leitura + esquema)
            try {
                val cur = ctx.contentResolver.query(android.net.Uri.parse(base), null, null, null, null)
                if (cur != null) { sb.append(auth).append(" query: cols=").append(cur.columnNames.joinToString(",")).append(" linhas=").append(cur.count).append("\n"); cur.close() }
                else sb.append(auth).append(" query: null\n")
            } catch (t: Throwable) { sb.append(auth).append(" query ERRO: ").append(t.message?.take(70)).append("\n") }
            // 2) insert com colunas prováveis
            if (path.isNotEmpty()) {
                try {
                    val cv = android.content.ContentValues().apply {
                        put("path", path); put("type", 2); put("wallpaper_path", path); put("wallpaper_type", 2)
                        put("package_name", ctx.packageName)
                    }
                    val u = ctx.contentResolver.insert(android.net.Uri.parse(base), cv)
                    sb.append(auth).append(" insert → ").append(u?.toString() ?: "null").append(" | info: ").append(infoResumo(ctx)).append("\n")
                } catch (t: Throwable) { sb.append(auth).append(" insert ERRO: ").append(t.javaClass.simpleName).append(" ").append(t.message?.take(60)).append("\n") }
            }
        }
        return sb.toString().take(1000)
    }

    /** Salva a imagem no álbum (MediaStore/Pictures) e devolve o URI do MediaStore. */
    private fun salvarNoAlbumUri(ctx: Context, bytes: ByteArray): android.net.Uri? {
        return try {
            val cv = android.content.ContentValues().apply {
                put(android.provider.MediaStore.Images.Media.DISPLAY_NAME, "ul_wall.jpg")
                put(android.provider.MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                if (android.os.Build.VERSION.SDK_INT >= 29) put(android.provider.MediaStore.Images.Media.RELATIVE_PATH, "Pictures/UpgradeLab")
            }
            val uri = ctx.contentResolver.insert(android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cv) ?: return null
            ctx.contentResolver.openOutputStream(uri)?.use { it.write(bytes); it.flush() }
            uri
        } catch (t: Throwable) { null }
    }

    /** Caminho real (_data) de um URI do MediaStore. */
    private fun uriPath(ctx: Context, uri: android.net.Uri): String? = try {
        var data: String? = null
        ctx.contentResolver.query(uri, arrayOf(android.provider.MediaStore.Images.Media.DATA), null, null, null)?.use { if (it.moveToFirst()) data = it.getString(0) }
        data
    } catch (t: Throwable) { null }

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

    /** Lista quem responde aos intents de "definir como papel de parede" (canal sancionado da BYD). */
    private fun handlersIntent(ctx: Context): String {
        val pm = ctx.packageManager
        val sb = StringBuilder()
        val tentativas = listOf(
            "ATTACH_DATA" to android.content.Intent(android.content.Intent.ACTION_ATTACH_DATA).apply { setType("image/*") },
            "SET_WALLPAPER" to android.content.Intent("android.intent.action.SET_WALLPAPER"),
            "CROP_AND_SET" to android.content.Intent("android.service.wallpaper.CROP_AND_SET_WALLPAPER").apply { setType("image/*") }
        )
        for ((nome, it) in tentativas) {
            try {
                val res = pm.queryIntentActivities(it, 0)
                sb.append(nome).append(": ").append(if (res.isEmpty()) "ninguém" else res.joinToString(", ") { it.activityInfo.packageName + "/" + it.activityInfo.name.substringAfterLast('.') }).append("\n")
            } catch (t: Throwable) { sb.append(nome).append(" ERRO: ").append(t.message?.take(60)).append("\n") }
        }
        return sb.toString().take(900)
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
