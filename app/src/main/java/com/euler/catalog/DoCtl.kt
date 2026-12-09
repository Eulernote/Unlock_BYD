package com.euler.catalog

import android.app.admin.DevicePolicyManager
import android.content.Context

/** Auto-remoção do Device Owner do nosso app.
 *  Via ADB "dpm remove-active-admin" NÃO funciona num app de release (não test-only): o Android recusa.
 *  O caminho que funciona é o próprio app (sendo DO) se limpar com clearDeviceOwnerApp().
 *  Útil nos Chery, onde reset de fábrica é chato: tira o nosso DO pra poder instalar o JConfig pelo site deles. */
object DoCtl {
    fun clear(ctx: Context): String {
        val app = ctx.applicationContext
        val dpm = app.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
        if (!dpm.isDeviceOwnerApp(app.packageName)) return "device owner removido (já não éramos device owner)"
        return try {
            @Suppress("DEPRECATION") dpm.clearDeviceOwnerApp(app.packageName)
            if (dpm.isDeviceOwnerApp(app.packageName)) "erro: ainda somos device owner após clearDeviceOwnerApp"
            else "device owner removido"
        } catch (t: Throwable) { "erro ao remover device owner: ${t.javaClass.simpleName} ${t.message}" }
    }
}
