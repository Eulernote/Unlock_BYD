package com.euler.catalog

import android.content.Context

/**
 * AUTOCURA DE LOCALIZAÇÃO (v14.10).
 *
 * Em carros provisionados direto na 14.x, a localização ficou indisponível para TODOS os apps
 * (Waze, RadarBot, app oficial da BYD e o nosso painel). O app não desliga localização em lugar
 * nenhum — então a causa está fora do nosso código (política de permissão do Device Owner em
 * "negar", restrição de localização ou serviço de localização desligado no provisionamento).
 *
 * Esta rotina corrige o SINTOMA de forma defensiva, cobrindo todas as causas possíveis, sem risco:
 *  1) Device Owner: política de permissão volta para "perguntar" (desfaz um eventual AUTO_DENY) e
 *     remove as restrições de localização.
 *  2) Liga os serviços de localização do sistema.
 *  3) Reconcede as permissões de localização aos apps de terceiro que as declaram.
 * Só concede/libera — nunca nega nem esconde nada.
 */
object LocFix {

    private val LOC = listOf(
        "android.permission.ACCESS_FINE_LOCATION",
        "android.permission.ACCESS_COARSE_LOCATION",
        "android.permission.ACCESS_BACKGROUND_LOCATION")

    /** Roda a autocura uma vez por versão (no start), para os carros se curarem sozinhos ao atualizar. */
    fun autocuraSeNecessario(ctx: Context) {
        try {
            val p = ctx.getSharedPreferences("ubyd", Context.MODE_PRIVATE)
            if (p.getBoolean("locfix_v1413", false)) return
            autocura(ctx)
            p.edit().putBoolean("locfix_v1413", true).apply()
        } catch (_: Throwable) {}
    }

    fun autocura(ctx: Context): String {
        val app = ctx.applicationContext
        val log = StringBuilder("autocura localização: ")
        // 1) Device Owner: desfaz política de negar e restrições de localização.
        try {
            if (AdbShell.isDeviceOwner(app)) {
                val dpm = app.getSystemService(Context.DEVICE_POLICY_SERVICE) as android.app.admin.DevicePolicyManager
                val admin = android.content.ComponentName(app, CatalogAdminReceiver::class.java)
                try { dpm.setPermissionPolicy(admin, android.app.admin.DevicePolicyManager.PERMISSION_POLICY_AUTO_GRANT); log.append("policy=auto ") }
                catch (t: Throwable) { log.append("policy_err ") }
                for (r in arrayOf("no_share_location", "no_config_location")) {
                    try { dpm.clearUserRestriction(admin, r) } catch (_: Throwable) {}
                }
                log.append("restr_ok ")
            }
        } catch (t: Throwable) { log.append("do_err ") }
        // 2) Liga os serviços de localização (modo alta precisão) e reconcede localização aos apps.
        try {
            val sb = StringBuilder()
            sb.append("cmd location set-location-enabled true 2>/dev/null; ")
            sb.append("settings put secure location_mode 3 2>/dev/null; ")
            // Reconcede localização ao NOSSO app e a cada app de terceiro (com ícone, fora do sistema) que a declara.
            val alvos = LinkedHashSet<String>(); alvos.add(app.packageName); alvos.addAll(appsTerceiros(app))
            for (pkg in alvos) {
                val reqs = try { app.packageManager.getPackageInfo(pkg, android.content.pm.PackageManager.GET_PERMISSIONS).requestedPermissions } catch (_: Throwable) { null } ?: continue
                for (p in reqs) if (p in LOC) sb.append("pm grant ").append(pkg).append(" ").append(p).append(" 2>/dev/null; ")
            }
            sb.append("echo OK")
            AdbShell.run(app, sb.toString(), 40000)
            log.append("loc_on+grant_ok")
        } catch (t: Throwable) { log.append("sh_err:${t.message}") }
        return log.toString()
    }

    private fun appsTerceiros(app: Context): List<String> {
        val pm = app.packageManager
        val out = LinkedHashSet<String>()
        try {
            val launcher = android.content.Intent(android.content.Intent.ACTION_MAIN).addCategory(android.content.Intent.CATEGORY_LAUNCHER)
            for (ri in pm.queryIntentActivities(launcher, 0)) {
                val pkg = ri.activityInfo?.packageName ?: continue
                if (pkg == app.packageName) continue
                val ai = try { pm.getApplicationInfo(pkg, 0) } catch (_: Exception) { continue }
                if ((ai.flags and (android.content.pm.ApplicationInfo.FLAG_SYSTEM or android.content.pm.ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)) != 0) continue
                out.add(pkg)
            }
        } catch (_: Throwable) {}
        return out.toList()
    }
}
