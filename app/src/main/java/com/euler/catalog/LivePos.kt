package com.euler.catalog

import android.annotation.SuppressLint
import android.content.Context
import android.location.Location
import android.location.LocationManager
import org.json.JSONObject

/**
 * LOCALIZAÇÃO / POSIÇÃO AO VIVO (v134). O app passa a ler a posição do carro (GPS da central) e a
 * enviar ao painel, para o cliente ver "onde o carro está" em tempo real. Base para o módulo de
 * telemetria da v135 (gravar trajeto quando entra em D, consumo por trajeto, etc.).
 *
 * No DiLink3 somos Device Owner, então concedemos as permissões de localização sem pop-up. Nada aqui
 * lança exceção; se não houver permissão/GPS, só reporta isso.
 */
object LivePos {
    private val LOC_PERMS = listOf(
        "android.permission.ACCESS_FINE_LOCATION",
        "android.permission.ACCESS_COARSE_LOCATION",
        "android.permission.ACCESS_BACKGROUND_LOCATION")

    /** Concede as permissões de localização (Device Owner no DiLink3; senão tenta pelo shell). */
    fun garantirPermissao(ctx: Context): String {
        val app = ctx.applicationContext
        // 1) Device Owner concede silencioso (foreground). O background precisa de grant separado via shell.
        try {
            if (AdbShell.isDeviceOwner(app)) {
                val dpm = app.getSystemService(Context.DEVICE_POLICY_SERVICE) as android.app.admin.DevicePolicyManager
                val admin = android.content.ComponentName(app, CatalogAdminReceiver::class.java)
                for (p in listOf("android.permission.ACCESS_FINE_LOCATION", "android.permission.ACCESS_COARSE_LOCATION")) {
                    try { dpm.setPermissionGrantState(admin, app.packageName, p, android.app.admin.DevicePolicyManager.PERMISSION_GRANT_STATE_GRANTED) } catch (_: Throwable) {}
                }
            }
        } catch (_: Throwable) {}
        // 2) Shell cobre o background e o que o DO não pegou.
        return try {
            val cmd = LOC_PERMS.joinToString("; ") { "pm grant ${app.packageName} $it 2>&1 | head -1" } +
                "; appops set ${app.packageName} COARSE_LOCATION allow 2>/dev/null; appops set ${app.packageName} FINE_LOCATION allow 2>/dev/null; echo UBYD_OK"
            val r = AdbShell.run(app, cmd, 15000)
            if (r.output.contains("UBYD_OK")) "permissões de localização concedidas" else "grant parcial: ${r.output.take(200)}"
        } catch (t: Throwable) { "grant falhou: ${t.javaClass.simpleName} ${t.message}" }
    }

    /** Lê a última posição conhecida (passiva, sem ligar o GPS). Devolve null se não houver. */
    @SuppressLint("MissingPermission")
    fun lerAgora(ctx: Context): JSONObject? {
        return try {
            val lm = ctx.applicationContext.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return null
            var melhor: Location? = null
            for (prov in listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER, LocationManager.PASSIVE_PROVIDER)) {
                val l = try { lm.getLastKnownLocation(prov) } catch (_: Throwable) { null } ?: continue
                if (melhor == null || l.time > melhor!!.time) melhor = l
            }
            val l = melhor ?: return null
            JSONObject().put("t", "pos").put("lat", l.latitude).put("lng", l.longitude)
                .put("acc", l.accuracy.toDouble()).put("spd", l.speed.toDouble()).put("fix", l.time)
        } catch (_: Throwable) { null }
    }

    /** Lê e envia a posição ao painel (/api/pos). Chamado pelo serviço de monitoramento. */
    fun enviar(ctx: Context): Boolean {
        return try {
            val o = lerAgora(ctx) ?: return false
            val body = o.put("id", Store.carId(ctx)).toString()
            Store.httpPostJson(Store.SERVER + "/api/pos", body) != null
        } catch (_: Throwable) { false }
    }

    /** Texto para o diagnóstico: provedores ligados + última posição. */
    fun diagnostico(ctx: Context): String {
        val sb = StringBuilder()
        try {
            val lm = ctx.applicationContext.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
            val gps = try { lm?.isProviderEnabled(LocationManager.GPS_PROVIDER) } catch (_: Throwable) { null }
            val net = try { lm?.isProviderEnabled(LocationManager.NETWORK_PROVIDER) } catch (_: Throwable) { null }
            sb.append("GPS=").append(gps).append(" · rede=").append(net).append('\n')
        } catch (t: Throwable) { sb.append("provedores: ${t.javaClass.simpleName}\n") }
        val o = lerAgora(ctx)
        if (o == null) sb.append("Última posição: não disponível (sem permissão, sem GPS fixo ou nunca leu).")
        else {
            val idadeS = ((System.currentTimeMillis() - o.optLong("fix")) / 1000).coerceAtLeast(0)
            sb.append("Última posição: ").append(String.format(java.util.Locale.US, "%.5f, %.5f", o.optDouble("lat"), o.optDouble("lng")))
                .append(" · precisão ±").append(o.optDouble("acc").toInt()).append(" m · há ").append(idadeS).append(" s")
        }
        return sb.toString()
    }
}
