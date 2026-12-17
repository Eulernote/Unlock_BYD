package com.euler.catalog

import android.content.Context
import org.json.JSONObject

/**
 * TELEMETRIA — DiLink5 / BYD Google (Android Automotive) — v179.
 *
 * No DiLink5 a via BYDAuto* (BYDAutoBodyworkDevice/StatisticDevice) é NEGADA, então a telemetria
 * antiga devolvia só erro. O caminho que FUNCIONA (confirmado na varredura dos dois carros Google)
 * é a API padrão do Android Automotive — android.car.CarPropertyManager — lida por reflexão, sem
 * precisar de permissão de assinatura:
 *
 *   EV_BATTERY_LEVEL (Wh)  +  INFO_EV_BATTERY_CAPACITY (Wh)  -> % de carga (soc)
 *   RANGE_REMAINING (m)                                      -> autonomia do carro (range, km)
 *   PERF_VEHICLE_SPEED (m/s), ENV_OUTSIDE_TEMPERATURE (°C)   -> extras
 *   SOH                                                      -> continua pelo shell (Soh.cache)
 *
 * Só é usada quando o carro está marcado como "byd_google" (Store.isGoogle). Devolve null se não
 * conseguir abrir o serviço ou se não achar a carga — aí o Telemetry cai no caminho antigo.
 */
object Telemetry5 {
    // IDs padrão do Android Automotive (VehiclePropertyIds). Resolvidos pela classe real quando existe.
    private val PADRAO = mapOf(
        "EV_BATTERY_LEVEL" to 291504905, "INFO_EV_BATTERY_CAPACITY" to 291504390,
        "RANGE_REMAINING" to 291504904, "PERF_VEHICLE_SPEED" to 291504647,
        "ENV_OUTSIDE_TEMPERATURE" to 291505923, "EV_BATTERY_INSTANTANEOUS_CHARGE_RATE" to 291504908,
        "FUEL_LEVEL" to 291504903, "INFO_FUEL_CAPACITY" to 291504388,
        "IGNITION_STATE" to 289408009)   // 0x11400409 — p/ ligado/desligado no Chery

    @Volatile private var car: Any? = null
    @Volatile private var cpm: Any? = null
    @Volatile private var ids: Map<String, Int>? = null

    private fun resolveIds(): Map<String, Int> {
        ids?.let { return it }
        val m = LinkedHashMap<String, Int>()
        val cls = try { Class.forName("android.car.VehiclePropertyIds") } catch (_: Throwable) { null }
        for ((k, v) in PADRAO) m[k] = if (cls != null) try { cls.getField(k).getInt(null) } catch (_: Throwable) { v } else v
        ids = m
        return m
    }

    /** Abre (e cacheia) o CarPropertyManager pela API android.car. null se a base não tiver. */
    private fun manager(ctx: Context): Any? {
        cpm?.let { return it }
        return try {
            val carCls = Class.forName("android.car.Car")
            val c = carCls.getMethod("createCar", Context::class.java).invoke(null, ctx.applicationContext) ?: return null
            val m = carCls.getMethod("getCarManager", String::class.java).invoke(c, "property") ?: return null
            car = c; cpm = m; m
        } catch (_: Throwable) { null }
    }

    /** Lê uma propriedade (área global 0). Devolve o número ou null. */
    private fun ler(m: Any, id: Int): Double? = try {
        val v = m.javaClass.getMethod("getProperty", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType).invoke(m, id, 0)
        (v?.javaClass?.getMethod("getValue")?.invoke(v) as? Number)?.toDouble()
    } catch (_: Throwable) { null }

    /** v228: lê tentando as áreas que o Sapo usa (0, 1, 0x1000000) — vendor da Geely não é sempre área 0. */
    private fun lerAreas(m: Any, id: Int): Double? {
        for (a in intArrayOf(0, 1, 0x1000000)) try {
            val v = m.javaClass.getMethod("getProperty", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType).invoke(m, id, a)
            (v?.javaClass?.getMethod("getValue")?.invoke(v) as? Number)?.toDouble()?.let { return it }
        } catch (_: Throwable) {}
        return null
    }

    // v228: IDs da Geely (garimpo do Sapo, 15/12)
    private const val GEELY_SOC = 0x2140A6ED       // % real da bateria (float; >100 → ÷10)
    private const val PERF_ODOMETER = 0x11600204   // km (float)
    private const val GEELY_RANGE = 0x11400308     // autonomia km
    private const val GEELY_12V = 0x21408006       // 12 V (int, escala variável)

    private const val GEELY_KWH_CAP = 39.4
    private fun kwhGeely(ctx: Context, soc: Double, carregando: Boolean): Double? {
        if (soc < 0) return null
        val p = ctx.getSharedPreferences("geely_kwh", Context.MODE_PRIVATE)
        var acc = p.getFloat("acc", 0f).toDouble()
        val ult = p.getFloat("soc", -1f).toDouble()
        if (ult >= 0 && soc < ult && !carregando && ult - soc < 20) acc += (ult - soc) / 100.0 * GEELY_KWH_CAP
        p.edit().putFloat("acc", acc.toFloat()).putFloat("soc", soc.toFloat()).apply()
        return Math.round(acc * 10) / 10.0
    }

    fun read(ctx: Context): JSONObject? {
        val m = manager(ctx) ?: return null
        val id = resolveIds()
        val o = JSONObject().put("t", "tele")
        val geely = try { Store.isGeely(ctx) } catch (_: Throwable) { false }
        if (geely) {
            lerAreas(m, GEELY_SOC)?.let { v -> val p = if (v > 100.0) v / 10.0 else v
                if (p in 0.0..100.0) { o.put("soc", Math.round(p * 10) / 10.0); o.put("socSrc", "geely") } }
            lerAreas(m, GEELY_RANGE)?.let { if (it in 0.0..2000.0) o.put("range", it.toInt()) }
            lerAreas(m, GEELY_12V)?.let { r -> val v = when { r in 5.0..20.0 -> r; r in 5000.0..20000.0 -> r / 1000.0; r in 50.0..200.0 -> r / 10.0; else -> -1.0 }
                if (v > 0) o.put("v12", Math.round(v * 100) / 100.0) }
        }
        // v228: odômetro (antes não era lido aqui → o Trip dizia "sem acesso ao odômetro")
        lerAreas(m, PERF_ODOMETER)?.let { if (it >= 1 && it < 2_000_000) o.put("odo", Math.round(it * 10) / 10.0) }
        val nivel = id["EV_BATTERY_LEVEL"]?.let { ler(m, it) }
        val cap = id["INFO_EV_BATTERY_CAPACITY"]?.let { ler(m, it) }
        // v228: nível == capacidade é valor de mentira do HAL (Geely EX2 dava sempre 100%) → descarta
        if (!o.has("soc") && nivel != null && cap != null && cap > 0 && nivel != cap) {
            val soc = (nivel / cap) * 100.0
            if (soc in 0.0..100.5) o.put("soc", Math.round(soc.coerceAtMost(100.0) * 10) / 10.0)
        }
        // v200: RANGE_REMAINING do android.car é a autonomia COMBINADA (bateria + combustível) do carro.
        // Vai como "rangeTot". A autonomia só da BATERIA ("range") e do combustível ("grange") vêm do
        // StatisticDevice pelo shell (o Telemetry completa no dispatcher, em Store.isGoogle).
        id["RANGE_REMAINING"]?.let { ler(m, it) }?.let { if (it in 0.0..2_000_000.0) o.put("rangeTot", Math.round(it / 1000.0).toInt()) }
        // v180: HÍBRIDO — % de gasolina. FUEL_LEVEL e INFO_FUEL_CAPACITY vêm em mililitros; só entra
        // quando há tanque (capacidade > 0). Carro elétrico puro não tem essas propriedades → fica sem gas.
        run {
            val nivel = id["FUEL_LEVEL"]?.let { ler(m, it) }
            val cap = id["INFO_FUEL_CAPACITY"]?.let { ler(m, it) }
            if (cap != null && cap > 0 && nivel != cap && !geely) o.put("gcap", Math.round(cap / 1000.0 * 10) / 10.0)   // litros do tanque (p/ consumo nos trips)
            // v228: tanque "cheio" igual à capacidade num elétrico = HAL de mentira → sem gasolina (some o ícone)
            if (nivel != null && cap != null && cap > 0 && nivel >= 0 && nivel != cap && !geely) {
                val g = (nivel / cap) * 100.0
                if (g in 0.0..100.5) o.put("gas", Math.round(g.coerceAtMost(100.0) * 10) / 10.0)
            }
        }
        id["PERF_VEHICLE_SPEED"]?.let { ler(m, it) }?.let { if (it >= 0 && it < 120) o.put("kmh", Math.round(it * 3.6).toInt()) }
        id["ENV_OUTSIDE_TEMPERATURE"]?.let { ler(m, it) }?.let { if (it > -50 && it < 90) o.put("otemp", Math.round(it).toInt()) }
        // v193: IGNIÇÃO (ligado/desligado) pela android.car — IgnitionState: 0=UNDEF,1=LOCK,2=OFF,3=ACC,4=ON,5=START.
        // ACC/ON/START (>=3) = ligado; OFF/LOCK = desligado. É o sinal confiável de ignição no Chery (DesaySV).
        id["IGNITION_STATE"]?.let { ler(m, it) }?.let { if (it in 0.0..5.0) o.put("acc", if (it >= 3.0) 1 else 0) }
        // v181: CARREGANDO — taxa de carga instantânea > 0 = carregando (confiável na android.car).
        id["EV_BATTERY_INSTANTANEOUS_CHARGE_RATE"]?.let { ler(m, it) }?.let { if (it > 0.05) o.put("chg", 1) else o.put("chg", 0) }
        // v231: Geely não informa energia gasta → "kwh" acumulado pelas QUEDAS do SOC × capacidade (EX2: 39,4 kWh).
        // Subida de SOC (carga) não soma. É o mesmo campo que os BYD mandam, então trip e percursos já usam.
        if (geely) try { kwhGeely(ctx, o.optDouble("soc", -1.0), o.optInt("chg", 0) == 1)?.let { o.put("kwh", it) } } catch (_: Throwable) {}
        // SOH continua pelo shell (igual ao SentryEV), já guardado em cache
        try { Soh.cache(ctx)?.let { o.put("soh", it) } } catch (_: Throwable) {}
        try { Pneus.car(m)?.let { o.put("pneus", it) } } catch (_: Throwable) {}   // v241: calibragem (psi)
        // sem carga = não vale a pena; deixa o caminho antigo tentar
        if (!o.has("soc") && !o.has("rangeTot")) return null
        return o
    }
}
