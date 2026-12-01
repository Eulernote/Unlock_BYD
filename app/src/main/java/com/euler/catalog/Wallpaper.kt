package com.euler.catalog

import android.app.WallpaperManager
import android.content.Context
import android.graphics.BitmapFactory
import android.util.Base64

/**
 * PAPEL DE PAREDE (v135). O app do cliente recorta a imagem no tamanho da central e envia ao servidor;
 * aqui o carro baixa essa imagem (base64) e a define como papel de parede. "Voltar ao padrão" repõe o
 * de fábrica da BYD (WallpaperManager.clear).
 */
object Wallpaper {
    fun aplicarDaWeb(ctx: Context): String {
        val app = ctx.applicationContext
        val b64 = try { Store.httpGet(Store.SERVER + "/c/api/wall-img?car=" + Store.carId(app)) } catch (t: Throwable) { return "erro ao baixar: ${t.message}" }
        if (b64.isNullOrBlank()) return "sem imagem no servidor"
        return try {
            val bytes = Base64.decode(b64.trim(), Base64.DEFAULT)
            val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return "imagem inválida"
            WallpaperManager.getInstance(app).setBitmap(bmp)
            "papel de parede aplicado (${bmp.width}x${bmp.height})"
        } catch (t: Throwable) { "erro ao aplicar: ${t.javaClass.simpleName} ${t.message}" }
    }

    fun voltarPadrao(ctx: Context): String = try {
        WallpaperManager.getInstance(ctx.applicationContext).clear()
        "papel de parede de fábrica restaurado"
    } catch (t: Throwable) { "falhou: ${t.message}" }
}
