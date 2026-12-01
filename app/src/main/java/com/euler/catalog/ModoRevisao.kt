package com.euler.catalog

import android.app.WallpaperManager
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.drawable.BitmapDrawable
import java.io.File
import java.io.FileOutputStream

/**
 * MODO REVISÃO (v135). Deixa a central com a cara de fábrica para entregar o carro a um terceiro:
 * esconde os apps que a loja instalou e o ícone do Upgrade Lab, e repõe o papel de parede da BYD.
 * É REVERSÍVEL — guarda a lista do que escondeu e o papel de parede antigo, e devolve tudo ao sair.
 *
 * Cuidado importante: NUNCA esconde/desabilita o PRÓPRIO app (só o ícone, com DONT_KILL_APP), senão
 * o serviço morreria e não daria para sair do modo. Precisa de Device Owner.
 */
object ModoRevisao {
    private fun prefs(ctx: Context) = ctx.applicationContext.getSharedPreferences("ubyd_rev", Context.MODE_PRIVATE)
    fun ativo(ctx: Context): Boolean = prefs(ctx).getBoolean("on", false)

    private fun dpm(ctx: Context) = ctx.applicationContext.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
    private fun admin(ctx: Context) = ComponentName(ctx.applicationContext, CatalogAdminReceiver::class.java)

    fun entrar(ctx: Context): String {
        val app = ctx.applicationContext
        if (!dpm(app).isDeviceOwnerApp(app.packageName)) return "sem Device Owner — não dá para esconder os apps neste carro"
        val d = dpm(app); val ad = admin(app)
        salvarWallpaper(app)
        val escondidos = ArrayList<String>()
        // Esconde TODOS os apps com ícone que NÃO sejam do sistema (nativos da BYD) nem o nosso.
        // Assim some tudo que foi instalado (loja, Aurora, Hey Up, YouTube, Waze…), e ficam só os
        // apps de fábrica da BYD. Antes só escondia os da nossa loja, por isso sobravam vários.
        val pm = app.packageManager
        val alvos = LinkedHashSet<String>()
        try {
            val launcher = android.content.Intent(android.content.Intent.ACTION_MAIN).addCategory(android.content.Intent.CATEGORY_LAUNCHER)
            for (ri in pm.queryIntentActivities(launcher, 0)) {
                val pkg = ri.activityInfo?.packageName ?: continue
                if (pkg == app.packageName) continue
                val ai = try { pm.getApplicationInfo(pkg, 0) } catch (_: Exception) { continue }
                val sistema = (ai.flags and (android.content.pm.ApplicationInfo.FLAG_SYSTEM or android.content.pm.ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)) != 0
                if (sistema) continue            // nativo da BYD → fica
                alvos.add(pkg)
            }
        } catch (_: Throwable) {}
        for (pkg in alvos) {
            try { d.setApplicationHidden(ad, pkg, true); escondidos.add(pkg) } catch (_: Throwable) {}
        }
        // Esconde os ÍCONES do próprio app (Upgrade Lab + "Hey Up (teste)"), sem matar o processo —
        // o serviço continua rodando para dar o "sair". Antes só escondia o MainActivity, então o
        // ícone do Hey Up continuava aparecendo.
        for (cls in arrayOf("com.euler.catalog.MainActivity", "com.euler.catalog.assistant.AssistantTestActivity")) {
            try {
                app.packageManager.setComponentEnabledSetting(ComponentName(app, cls),
                    PackageManager.COMPONENT_ENABLED_STATE_DISABLED, PackageManager.DONT_KILL_APP)
            } catch (_: Throwable) {}
        }
        try { WallpaperManager.getInstance(app).clear() } catch (_: Throwable) {}
        prefs(app).edit().putBoolean("on", true).putString("hidden", escondidos.joinToString(",")).apply()
        return "modo revisão ligado — ${escondidos.size} app(s) escondido(s), papel de parede de fábrica"
    }

    fun sair(ctx: Context): String {
        val app = ctx.applicationContext
        val d = dpm(app); val ad = admin(app)
        val escondidos = prefs(app).getString("hidden", "")?.split(",")?.filter { it.isNotBlank() } ?: emptyList()
        var devolvidos = 0
        for (pkg in escondidos) try { if (d.setApplicationHidden(ad, pkg, false)) devolvidos++ } catch (_: Throwable) {}
        for (cls in arrayOf("com.euler.catalog.MainActivity", "com.euler.catalog.assistant.AssistantTestActivity")) {
            try {
                app.packageManager.setComponentEnabledSetting(ComponentName(app, cls),
                    PackageManager.COMPONENT_ENABLED_STATE_ENABLED, PackageManager.DONT_KILL_APP)
            } catch (_: Throwable) {}
        }
        restaurarWallpaper(app)
        prefs(app).edit().putBoolean("on", false).remove("hidden").apply()
        return "modo revisão desligado — $devolvidos app(s) de volta, papel de parede restaurado"
    }

    private fun salvarWallpaper(app: Context) {
        try {
            val wm = WallpaperManager.getInstance(app)
            val bmp = (wm.drawable as? BitmapDrawable)?.bitmap ?: return
            FileOutputStream(File(app.filesDir, "wall_backup.png")).use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        } catch (_: Throwable) {}
    }

    private fun restaurarWallpaper(app: Context) {
        try {
            val f = File(app.filesDir, "wall_backup.png")
            if (f.exists()) BitmapFactory.decodeFile(f.absolutePath)?.let { WallpaperManager.getInstance(app).setBitmap(it) }
        } catch (_: Throwable) {}
    }
}
