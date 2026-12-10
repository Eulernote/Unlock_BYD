package com.euler.catalog

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * HISTÓRICO DE DESLOCAMENTOS (v14.15). O app grava cada percurso localmente e envia fechado ao
 * painel (/api/trip). Resiste a quedas de internet: se o envio falhar, o percurso fica num buffer
 * local e é reenviado depois.
 *
 * Início do percurso = o carro começou a se mover (distância vs. última posição parada).
 * Fim = parado por PARADA_MS, ou o serviço reiniciou com um percurso velho pendurado (power-off).
 *
 * Alimentado por dois pontos do MonitorService:
 *   onPos  — a cada ~20s (posição ao vivo): detecta movimento, abre/atualiza/fecha e monta a rota.
 *   onTele — a cada ~120s (telemetria): guarda odômetro/soc/kwh p/ as pontas de início e fim.
 * Nada aqui lança para fora; tudo em try/catch. A rede só é tocada dentro das Threads dos ticks.
 */
object Trips {
    private const val CUR = "trip_cur"       // percurso em andamento (JSON)
    private const val PEND = "trip_pending"  // percursos fechados aguardando envio (JSON array)
    private const val LAST_ODO = "trip_last_odo"
    private const val LAST_SOC = "trip_last_soc"
    private const val LAST_KWH = "trip_last_kwh"
    private const val LAST_GAS = "trip_last_gas"     // % de combustível (p/ consumo nos Google)
    private const val LAST_GCAP = "trip_last_gcap"   // litros do tanque
    private const val SEED_LAT = "trip_seed_lat"
    private const val SEED_LNG = "trip_seed_lng"

    private const val MOVE_M = 25.0            // metros p/ considerar que andou
    private const val SPD_MOVE = 1.5           // m/s (~5 km/h) também conta como movimento
    private const val PARADA_MS = 5 * 60_000L  // parado por 5 min fecha o percurso
    private const val STALE_MS = 10 * 60_000L  // percurso sem mexer há 10 min ao iniciar = fecha
    private const val MIN_DIST_M = 300.0       // percurso menor que isso (e curto) é descartado
    private const val MIN_DUR_MS = 60_000L
    private const val MAX_PTS = 600            // teto de pontos por percurso
    private const val MAX_PEND = 20            // teto de percursos no buffer local

    private const val MODE = "trip_mode"   // "move" (andar→parar) | "acc" (ligar→desligar)

    // Acumuladores de VIDA (p/ Trip A/B): contados NO CARRO, mesmo offline. O painel guarda a base no
    // "zerar" e mostra o delta. Bateria = soma só das QUEDAS de SOC; tempo = tempo em movimento.
    private const val VIDA_SOC = "vida_soc"          // % total já caído (Float)
    private const val VIDA_SOC_PREV = "vida_soc_prev" // último SOC visto
    private const val VIDA_MS = "vida_ms"            // ms dirigindo (Long)
    private const val VIDA_LAT = "vida_lat"; private const val VIDA_LNG = "vida_lng"; private const val VIDA_TS = "vida_ts"

    private fun p(ctx: Context) = Store.prefs(ctx)

    /** Atualiza o acumulador de bateria usada (só quedas de SOC). Chamado antes de enviar a telemetria. */
    fun acumulaVida(ctx: Context, t: JSONObject) {
        try {
            if (!t.has("soc")) return
            val cur = t.optDouble("soc"); val pr = p(ctx)
            val prev = pr.getFloat(VIDA_SOC_PREV, Float.NaN)
            if (!prev.isNaN() && cur < prev) pr.edit().putFloat(VIDA_SOC, pr.getFloat(VIDA_SOC, 0f) + (prev - cur).toFloat()).apply()
            pr.edit().putFloat(VIDA_SOC_PREV, cur.toFloat()).apply()
        } catch (_: Throwable) {}
    }
    fun socUsedLife(ctx: Context): Double = try { p(ctx).getFloat(VIDA_SOC, 0f).toDouble() } catch (_: Throwable) { 0.0 }
    fun driveMsLife(ctx: Context): Long = try { p(ctx).getLong(VIDA_MS, 0L) } catch (_: Throwable) { 0L }

    /**
     * v169: o carro grava os DOIS modos ao mesmo tempo, cada um com seu percurso em andamento:
     *   "move" (anda→para: parado 5 min fecha) e "acc" (liga→desliga: fecha no ACC_OFF).
     * O botão "Por viagem / Por ignição" do app do cliente passa a ser só o filtro da lista.
     * (Antes o carro gravava só no modo escolhido, por isso a aba de ignição ficava vazia.)
     * setModo fica só para compatibilidade com a resposta do /api/pos.
     */
    fun setModo(ctx: Context, m: String) {
        try {
            val v = if (m == "acc") "acc" else "move"
            if (p(ctx).getString(MODE, "move") != v) p(ctx).edit().putString(MODE, v).apply()
        } catch (_: Throwable) {}
    }

    private val MODOS = arrayOf("move", "acc")
    private fun kCur(m: String) = if (m == "acc") "trip_cur_acc" else CUR
    private fun kSeedLat(m: String) = if (m == "acc") "trip_seed_lat_acc" else SEED_LAT
    private fun kSeedLng(m: String) = if (m == "acc") "trip_seed_lng_acc" else SEED_LNG
    private const val ACC_PARADA_MS = 30 * 60_000L  // ignição: se ficar 30 min parado sem ACC_OFF, fecha mesmo assim

    /** Ignição do carro (ACC_ON/ACC_OFF): abre/fecha o percurso do modo "acc". */
    fun onAcc(ctx: Context, on: Boolean) {
        try {
            val m = "acc"
            val cur = curTrip(ctx, m)
            if (on) {
                if (cur == null) {
                    val pr = p(ctx)
                    val sLat = pr.getFloat(kSeedLat(m), Float.NaN); val sLng = pr.getFloat(kSeedLng(m), Float.NaN)
                    salvarCur(ctx, m, abrir(ctx,
                        if (sLat.isNaN()) Double.NaN else sLat.toDouble(),
                        if (sLng.isNaN()) Double.NaN else sLng.toDouble(),
                        System.currentTimeMillis()))
                }
            } else if (cur != null) fechar(ctx, m, cur)
        } catch (_: Throwable) {}
    }

    /** Odômetro/soc/kwh mais recentes (do teleTick). Viram a baseline do início e o candidato a fim. */
    fun onTele(ctx: Context, t: JSONObject) {
        try {
            val pr = p(ctx)
            val e = pr.edit()
            if (t.has("odo")) e.putFloat(LAST_ODO, t.optDouble("odo").toFloat())
            if (t.has("soc")) e.putFloat(LAST_SOC, t.optDouble("soc").toFloat())
            if (t.has("kwh")) e.putFloat(LAST_KWH, t.optDouble("kwh").toFloat())
            if (t.has("gas")) e.putFloat(LAST_GAS, t.optDouble("gas").toFloat())
            if (t.has("gcap")) e.putFloat(LAST_GCAP, t.optDouble("gcap").toFloat())
            e.apply()
            for (m in MODOS) {
                val cur = curTrip(ctx, m) ?: continue
                if (t.has("odo")) cur.put("endOdo", t.optDouble("odo"))
                if (t.has("soc")) cur.put("endSoc", t.optDouble("soc"))
                if (t.has("kwh")) cur.put("endKwh", t.optDouble("kwh"))
                if (t.has("gas")) cur.put("endGas", t.optDouble("gas"))
                salvarCur(ctx, m, cur)
            }
            enviarPendentes(ctx)
        } catch (_: Throwable) {}
    }

    /** Posição ao vivo: detecta movimento, abre/atualiza/fecha os percursos (dos 2 modos) e monta a rota. */
    fun onPos(ctx: Context, lat: Double, lng: Double, spd: Double, acc: Double) {
        try {
            if (!lat.isFinite() || !lng.isFinite() || (lat == 0.0 && lng == 0.0)) return
            if (acc > 0 && acc > 120) return // posição muito imprecisa: ignora
            val agora = System.currentTimeMillis()
            // Acumulador de VIDA: tempo dirigindo (independente de ter percurso ativo). Conta o intervalo
            // entre posições quando o carro se moveu (posição mudou ≥ MOVE_M ou velocidade > limiar).
            run {
                val pr = p(ctx)
                val plat = pr.getFloat(VIDA_LAT, Float.NaN); val plng = pr.getFloat(VIDA_LNG, Float.NaN); val pts0 = pr.getLong(VIDA_TS, 0L)
                val movendo = spd > SPD_MOVE || (!plat.isNaN() && !plng.isNaN() && dist(plat.toDouble(), plng.toDouble(), lat, lng) >= MOVE_M)
                if (movendo && pts0 > 0L) { val dt = agora - pts0; if (dt in 1..60000L) pr.edit().putLong(VIDA_MS, pr.getLong(VIDA_MS, 0L) + dt).apply() }
                pr.edit().putFloat(VIDA_LAT, lat.toFloat()).putFloat(VIDA_LNG, lng.toFloat()).putLong(VIDA_TS, agora).apply()
            }
            for (m in MODOS) try { onPosModo(ctx, m, lat, lng, spd, agora) } catch (_: Throwable) {}
        } catch (_: Throwable) {}
    }

    private fun onPosModo(ctx: Context, m: String, lat: Double, lng: Double, spd: Double, agora: Long) {
        val cur = curTrip(ctx, m)
        if (cur == null) {
            val pr = p(ctx)
            // Abre no movimento nos dois modos (robusto mesmo se o ACC_ON não disparar).
            // A diferença do modo "acc" é só no fechamento (parada curta não corta; só desligar).
            val sLat = pr.getFloat(kSeedLat(m), Float.NaN)
            val sLng = pr.getFloat(kSeedLng(m), Float.NaN)
            if (!sLat.isNaN() && !sLng.isNaN()) {
                val d = dist(sLat.toDouble(), sLng.toDouble(), lat, lng)
                if (d >= MOVE_M || spd > SPD_MOVE) {
                    val novo = abrir(ctx, sLat.toDouble(), sLng.toDouble(), agora)
                    addPonto(novo, lat, lng, agora)
                    novo.put("distM", d)
                    novo.put("lastMove", agora)
                    salvarCur(ctx, m, novo)
                    return
                }
            }
            pr.edit().putFloat(kSeedLat(m), lat.toFloat()).putFloat(kSeedLng(m), lng.toFloat()).apply()
            return
        }
        // percurso ativo: acumula pontos
        val lla = cur.optDouble("lastLat", Double.NaN)
        if (lla.isNaN()) {
            addPonto(cur, lat, lng, agora); cur.put("lastMove", agora)
        } else {
            val d = dist(lla, cur.optDouble("lastLng", Double.NaN), lat, lng)
            if (d >= MOVE_M || spd > SPD_MOVE) {
                addPonto(cur, lat, lng, agora)
                cur.put("distM", cur.optDouble("distM") + d)
                cur.put("lastMove", agora)
            }
        }
        val parada = agora - cur.optLong("lastMove")
        // "move" fecha por parada de 5 min; "acc" fecha no ACC_OFF (ou 30 min parado, de segurança).
        if ((m == "move" && parada >= PARADA_MS) || (m == "acc" && parada >= ACC_PARADA_MS)) fechar(ctx, m, cur)
        else salvarCur(ctx, m, cur)
    }

    /** No start do serviço: fecha percurso velho pendurado (power-off) e reenvia o buffer. */
    fun aoIniciar(ctx: Context) {
        try {
            for (m in MODOS) {
                val cur = curTrip(ctx, m)
                if (cur != null && System.currentTimeMillis() - cur.optLong("lastMove") >= STALE_MS) fechar(ctx, m, cur)
            }
            enviarPendentes(ctx)
        } catch (_: Throwable) {}
    }

    private fun abrir(ctx: Context, seedLat: Double, seedLng: Double, agora: Long): JSONObject {
        val pr = p(ctx)
        val o = JSONObject()
        o.put("start", agora)
        o.put("lastMove", agora)
        pr.getFloat(LAST_ODO, Float.NaN).let { if (!it.isNaN()) o.put("startOdo", it.toDouble()) }
        pr.getFloat(LAST_SOC, Float.NaN).let { if (!it.isNaN()) o.put("startSoc", it.toDouble()) }
        pr.getFloat(LAST_KWH, Float.NaN).let { if (!it.isNaN()) o.put("startKwh", it.toDouble()) }
        pr.getFloat(LAST_GAS, Float.NaN).let { if (!it.isNaN()) o.put("startGas", it.toDouble()) }
        pr.getFloat(LAST_GCAP, Float.NaN).let { if (!it.isNaN()) o.put("gcap", it.toDouble()) }
        o.put("distM", 0.0)
        val pts = JSONArray()
        if (seedLat.isFinite() && seedLng.isFinite() && !(seedLat == 0.0 && seedLng == 0.0)) {
            pts.put(ponto(seedLat, seedLng, agora)); o.put("lastLat", seedLat); o.put("lastLng", seedLng)
        }
        o.put("pts", pts)
        return o
    }

    private fun addPonto(cur: JSONObject, lat: Double, lng: Double, ms: Long) {
        val pts = cur.optJSONArray("pts") ?: JSONArray().also { cur.put("pts", it) }
        if (pts.length() < MAX_PTS) pts.put(ponto(lat, lng, ms))
        cur.put("lastLat", lat); cur.put("lastLng", lng)
    }

    private fun ponto(lat: Double, lng: Double, ms: Long): JSONArray =
        JSONArray().put(round5(lat)).put(round5(lng)).put(ms)

    private fun fechar(ctx: Context, m: String, cur: JSONObject) {
        try {
            val pr = p(ctx)
            val end = cur.optLong("lastMove")
            cur.put("end", end)
            if (!cur.has("endOdo")) pr.getFloat(LAST_ODO, Float.NaN).let { if (!it.isNaN()) cur.put("endOdo", it.toDouble()) }
            if (!cur.has("endSoc")) pr.getFloat(LAST_SOC, Float.NaN).let { if (!it.isNaN()) cur.put("endSoc", it.toDouble()) }
            if (!cur.has("endKwh")) pr.getFloat(LAST_KWH, Float.NaN).let { if (!it.isNaN()) cur.put("endKwh", it.toDouble()) }
            if (!cur.has("endGas")) pr.getFloat(LAST_GAS, Float.NaN).let { if (!it.isNaN()) cur.put("endGas", it.toDouble()) }
            limparCur(ctx, m)
            // atualiza a semente p/ a posição final (parada)
            if (cur.has("lastLat")) pr.edit().putFloat(kSeedLat(m), cur.optDouble("lastLat").toFloat()).putFloat(kSeedLng(m), cur.optDouble("lastLng").toFloat()).apply()
            val distM = cur.optDouble("distM")
            val durMs = end - cur.optLong("start")
            if (distM < MIN_DIST_M && durMs < MIN_DUR_MS) return // percurso insignificante, descarta
            if (m == "acc" && distM < 100.0) return               // ligou e desligou sem sair do lugar
            enfileirar(ctx, montarResumo(ctx, m, cur))
            enviarPendentes(ctx)
        } catch (_: Throwable) { limparCur(ctx, m) }
    }

    private fun montarResumo(ctx: Context, m: String, cur: JSONObject): JSONObject {
        val o = JSONObject()
        o.put("id", Store.carId(ctx))
        // tid do modo ignição desloca 1 ms p/ nunca colidir com o percurso "move" que abriu no mesmo instante
        o.put("tid", cur.optLong("start") + (if (m == "acc") 1L else 0L))
        o.put("start", cur.optLong("start"))
        o.put("end", cur.optLong("end"))
        o.put("distKm", Math.round(cur.optDouble("distM") / 100.0) / 10.0)
        val so = cur.opt("startOdo"); val eo = cur.opt("endOdo")
        if (so is Number && eo is Number) {
            val km = eo.toDouble() - so.toDouble()
            if (km in 0.0..2000.0) o.put("km", Math.round(km * 10) / 10.0)
        }
        val ss = cur.opt("startSoc"); val es = cur.opt("endSoc")
        if (ss is Number && es is Number) o.put("socUsed", Math.round((ss.toDouble() - es.toDouble()) * 10) / 10.0)
        val sk = cur.opt("startKwh"); val ek = cur.opt("endKwh")
        if (sk is Number && ek is Number) { val k = ek.toDouble() - sk.toDouble(); if (k in 0.0..500.0) o.put("kwh", Math.round(k * 100) / 100.0) }
        // v200 (híbridos Google): consumo de combustível no percurso — litros gastos e média km/l.
        val sg = cur.opt("startGas"); val eg = cur.opt("endGas"); val gcap = cur.opt("gcap")
        if (sg is Number && eg is Number && gcap is Number && gcap.toDouble() > 0) {
            val litros = (sg.toDouble() - eg.toDouble()) / 100.0 * gcap.toDouble()
            if (litros in 0.05..200.0) {
                o.put("litros", Math.round(litros * 100) / 100.0)
                val km = (o.opt("km") as? Number)?.toDouble() ?: o.optDouble("distKm", 0.0)
                if (km > 0.5) o.put("kml", Math.round(km / litros * 10) / 10.0)
            }
        }
        o.put("pts", cur.optJSONArray("pts") ?: JSONArray())
        o.put("mode", m)   // modo em que o percurso foi gravado (move/acc)
        return o
    }

    private fun enfileirar(ctx: Context, resumo: JSONObject) {
        val pr = p(ctx)
        val arr = try { JSONArray(pr.getString(PEND, "[]")) } catch (_: Throwable) { JSONArray() }
        arr.put(resumo)
        val fim = if (arr.length() > MAX_PEND) {
            val n = JSONArray(); for (i in arr.length() - MAX_PEND until arr.length()) n.put(arr.get(i)); n
        } else arr
        pr.edit().putString(PEND, fim.toString()).apply()
    }

    /** Reenvia o buffer de percursos fechados. Roda dentro das Threads dos ticks (tem rede). */
    fun enviarPendentes(ctx: Context) {
        try {
            val pr = p(ctx)
            val arr = try { JSONArray(pr.getString(PEND, "[]")) } catch (_: Throwable) { JSONArray() }
            if (arr.length() == 0) return
            val restam = JSONArray()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val ok = try { Store.httpPostJson(Store.SERVER + "/api/trip", o.toString()) != null } catch (_: Throwable) { false }
                if (!ok) restam.put(o)
            }
            pr.edit().putString(PEND, restam.toString()).apply()
        } catch (_: Throwable) {}
    }

    private fun curTrip(ctx: Context, m: String): JSONObject? {
        return try {
            val s = p(ctx).getString(kCur(m), null) ?: return null
            JSONObject(s)
        } catch (_: Throwable) { null }
    }

    private fun salvarCur(ctx: Context, m: String, o: JSONObject) { p(ctx).edit().putString(kCur(m), o.toString()).apply() }
    private fun limparCur(ctx: Context, m: String) { p(ctx).edit().remove(kCur(m)).apply() }
    private fun round5(v: Double) = Math.round(v * 100000.0) / 100000.0

    private fun dist(la1: Double, lo1: Double, la2: Double, lo2: Double): Double {
        if (!la1.isFinite() || !la2.isFinite()) return 0.0
        val r = 6371000.0
        val dLa = Math.toRadians(la2 - la1); val dLo = Math.toRadians(lo2 - lo1)
        val a = Math.sin(dLa / 2) * Math.sin(dLa / 2) +
            Math.cos(Math.toRadians(la1)) * Math.cos(Math.toRadians(la2)) * Math.sin(dLo / 2) * Math.sin(dLo / 2)
        return 2 * r * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a))
    }
}
