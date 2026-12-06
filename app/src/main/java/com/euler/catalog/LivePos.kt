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
            val cmd = LOC_PERMS.joinToString("; ") { "pm grant${AdbShell.userArg(app)} ${app.packageName} $it 2>&1 | head -1" } +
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
            val resp = Store.httpPostJson(Store.SERVER + "/api/pos", body) ?: return false
            // o painel devolve o modo de gravação de percurso escolhido pelo cliente
            try { val j = JSONObject(resp); if (j.has("tripMode")) Trips.setModo(ctx, j.optString("tripMode", "move")) } catch (_: Throwable) {}
            true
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

    private fun temFine(ctx: Context): Boolean =
        try { ctx.checkCallingOrSelfPermission("android.permission.ACCESS_FINE_LOCATION") == android.content.pm.PackageManager.PERMISSION_GRANTED } catch (_: Throwable) { false }

    private fun nomeConst(ct: Int): String = when (ct) {
        1 -> "GPS"; 2 -> "SBAS"; 3 -> "GLONASS"; 4 -> "QZSS"; 5 -> "BeiDou"; 6 -> "Galileo"; else -> "?"
    }

    /**
     * Varredura ao vivo do GNSS (v147): liga o motor do GPS e conta os satélites à vista, com sinal e
     * usados no fix. Serve para separar ANTENA DESCONECTADA (0 satélite para sempre) de COLD START
     * em andamento (satélites aparecendo, sinal subindo) quando o mapa mostra a posição errada.
     * Bloqueia até ~timeoutMs — só é chamado no diagnóstico completo.
     */
    @SuppressLint("MissingPermission")
    fun satelites(ctx: Context, timeoutMs: Long = 9000): String {
        val app = ctx.applicationContext
        val lm = app.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
            ?: return "Satélites: sem LocationManager"
        if (!temFine(app)) return "Satélites: sem permissão fina — não dá pra ligar o motor do GNSS"
        val ht = android.os.HandlerThread("ubyd-gnss").apply { start() }
        val handler = android.os.Handler(ht.looper)
        val ultimo = java.util.concurrent.atomic.AtomicReference<android.location.GnssStatus?>(null)
        val relatos = java.util.concurrent.atomic.AtomicInteger(0)
        val cb = object : android.location.GnssStatus.Callback() {
            override fun onSatelliteStatusChanged(status: android.location.GnssStatus) {
                ultimo.set(status); relatos.incrementAndGet()
            }
        }
        val listener = object : android.location.LocationListener {
            override fun onLocationChanged(location: Location) {}
            override fun onStatusChanged(provider: String?, status: Int, extras: android.os.Bundle?) {}
            override fun onProviderEnabled(provider: String) {}
            override fun onProviderDisabled(provider: String) {}
        }
        return try {
            val reg = try { lm.registerGnssStatusCallback(cb, handler) } catch (_: Throwable) { false }
            // acorda o motor do GPS para ele varrer o céu (sem isso o GNSS fica desligado e não reporta)
            try { lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, listener, ht.looper) } catch (_: Throwable) {}
            if (!reg) return "Satélites: não foi possível registrar o GNSS (base não expõe GnssStatus)"
            val fim = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < fim) { try { Thread.sleep(400) } catch (_: Throwable) {} }
            val s = ultimo.get()
                ?: return "Satélites: 0 relato em ${timeoutMs / 1000}s — o motor GNSS nem reportou.\n→ ANTENA de GPS desconectada/com defeito, ou céu totalmente bloqueado."
            val n = s.satelliteCount
            var usados = 0; var comSinal = 0; var melhorSnr = 0f
            val porConst = LinkedHashMap<String, Int>()
            for (i in 0 until n) {
                val snr = try { s.getCn0DbHz(i) } catch (_: Throwable) { 0f }
                if (try { s.usedInFix(i) } catch (_: Throwable) { false }) usados++
                if (snr > 0f) comSinal++
                if (snr > melhorSnr) melhorSnr = snr
                val c = nomeConst(try { s.getConstellationType(i) } catch (_: Throwable) { 0 })
                porConst[c] = (porConst[c] ?: 0) + 1
            }
            val sb = StringBuilder()
            sb.append("Satélites: ").append(n).append(" à vista · ").append(comSinal).append(" com sinal · ").append(usados).append(" usados no fix")
            if (porConst.isNotEmpty()) sb.append(" (").append(porConst.entries.joinToString(", ") { "${it.key} ${it.value}" }).append(")")
            sb.append("\nMelhor sinal: ").append(String.format(java.util.Locale.US, "%.0f", melhorSnr)).append(" dBHz")
            sb.append("\n→ ")
            when {
                n == 0 -> sb.append("NENHUM satélite à vista — forte indício de ANTENA DE GPS desconectada/defeituosa (troque o encaixe da antena).")
                usados >= 4 -> sb.append("fix possível (${usados} satélites usados). Se o mapa erra a posição, é cache antigo; corrige sozinho em movimento.")
                comSinal == 0 -> sb.append("satélites à vista mas SEM sinal — antena fraca/mal encaixada ou céu bloqueado.")
                else -> sb.append("captando sinal, ainda sem fix — cold start em andamento; aguarde a céu aberto (10-15 min).")
            }
            sb.toString()
        } catch (t: Throwable) {
            "Satélites: ${t.javaClass.simpleName} ${t.message}"
        } finally {
            try { lm.unregisterGnssStatusCallback(cb) } catch (_: Throwable) {}
            try { lm.removeUpdates(listener) } catch (_: Throwable) {}
            try { ht.quitSafely() } catch (_: Throwable) {}
        }
    }
}
