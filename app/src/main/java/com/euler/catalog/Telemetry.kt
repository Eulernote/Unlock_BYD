package com.euler.catalog

import android.content.Context
import org.json.JSONObject

/**
 * Telemetria da bateria (v71): % da bateria de tração (com casa decimal) e tensão da bateria de 12V,
 * lidas pela API da BYD (mesmas chamadas do Overdrive). Vai para o hub a cada 2 min junto com o
 * monitoramento, para o painel e o app do cliente mostrarem o gráfico de consumo (ex.: com a vigia ligada).
 */
object Telemetry {
    @Volatile var lastErr = ""
    private fun device(ctx: Context, cls: String): Pair<Class<*>, Any>? = try {
        val c = Class.forName(cls)
        val d = c.getMethod("getInstance", Context::class.java).invoke(null, BydUnlock.BypassCtx(ctx.applicationContext))
        if (d != null) c to d else { lastErr = cls.substringAfterLast('.') + ": null"; null }
    } catch (t: Throwable) { val e = t.cause ?: t; lastErr = cls.substringAfterLast('.') + ": " + e.javaClass.simpleName + " " + (e.message ?: "").take(120); null }

    private fun num(dev: Pair<Class<*>, Any>?, vararg names: String): Double? {
        dev ?: return null
        for (n in names) {
            val v = try { dev.first.getMethod(n).invoke(dev.second) } catch (_: Throwable) { null }
            if (v is Number) return v.toDouble()
        }
        return null
    }

    /** Lê um valor pelo código de função da BYD (getDouble protegido do AbsBYDAutoDevice) — como o Sentry. */
    private fun featDouble(dev: Pair<Class<*>, Any>?, type: Int, fidName: String): Double? {
        dev ?: return null
        val fid = try { Class.forName("android.hardware.bydauto.BYDAutoFeatureIds").getField(fidName).getInt(null) } catch (_: Throwable) { return null }
        var c: Class<*>? = dev.second.javaClass
        while (c != null) {
            try {
                val m = c.getDeclaredMethod("getDouble", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType); m.isAccessible = true
                val v = (m.invoke(dev.second, type, fid) as Number).toDouble()
                return if (v.isNaN() || v == -2.147482645E9) null else v
            } catch (_: NoSuchMethodException) { c = c.superclass } catch (_: Throwable) { return null }
        }
        return null
    }

    /** 12V pelo aparelho OTA (tipo 1018/1032, OTA_BATTERY_POWER_VOLTAGE / OTA_BATTERY_VOLTAGE). Devolve (volts, origem). */
    fun v12Ota(ctx: Context): Pair<Double, String>? {
        val ota = device(ctx, "android.hardware.bydauto.ota.BYDAutoOtaDevice") ?: return null
        for ((t, f) in listOf(1018 to "OTA_BATTERY_POWER_VOLTAGE", 1032 to "OTA_BATTERY_POWER_VOLTAGE", 1018 to "OTA_BATTERY_VOLTAGE")) {
            val v = featDouble(ota, t, f) ?: continue
            if (v in 6.0..17.0) return v to "$t/$f"
        }
        return null
    }

    /** v135: tenta o método nomeado (ex.: getStatisticBatteryHealthyIndex) e, se não existir, o feature id (tipo 1014). */
    private fun statVal(dev: Pair<Class<*>, Any>?, method: String, fid: String): Double? {
        num(dev, method)?.let { return it }
        return featDouble(dev, 1014, fid)
    }

    /** Valores "inválidos/indisponível" que a BYD devolve em vez de null (máximos de campo, -1 etc.). */
    private fun ehSentinela(v: Double): Boolean {
        val a = Math.abs(v)
        return v == -1.0 || a == 65535.0 || a == 1048575.0 || a == 16777215.0 || a == 2147483647.0 || a == 4294967295.0 || a == 2.147482645E9
    }

    fun read(ctx: Context): JSONObject {
        // v179: carros Google leem pela API android.car (a via BYDAuto é negada neles)
        // v193: Chery/Jaecoo/Omoda (DesaySV) também — android.car funciona (confirmado na varredura)
        // v200: no Google a android.car dá soc/combinada (rangeTot)/gás; o shell (StatisticDevice)
        // completa a autonomia só da BATERIA ("range"), a de combustível ("grange") e o odômetro.
        if (Store.isGoogle(ctx)) try {
            Telemetry5.read(ctx)?.let { o5 -> try { shellFill(ctx, o5) } catch (_: Throwable) {}; return o5 }
        } catch (_: Throwable) {}
        // v232: Chery/Jaecoo/Omoda (DesaySV): android.car (agora com CAR_ENERGY/CAR_SPEED concedidas pelo
        // Device Owner) + o barramento da DesaySV (CarInfo) completa bateria, odômetro, autonomia e gasolina.
        if (Store.isChery(ctx) || DesayBus.isDesay()) {
            val o5 = try { Telemetry5.read(ctx) } catch (_: Throwable) { null } ?: JSONObject().put("t", "tele")
            try { DesayBus.telemetria(ctx, o5) } catch (_: Throwable) {}
            if (o5.length() > 1) return o5
        }
        // v212: Geely EX2 (ECARX/Flyme, Android 9) — sem BYDAuto; android.car dá soc/autonomia/odômetro.
        if (Store.isGeely(ctx)) try { Telemetry5.read(ctx)?.let { return it } } catch (_: Throwable) {}
        val o = JSONObject().put("t", "tele")
        val stat = device(ctx, "android.hardware.bydauto.statistic.BYDAutoStatisticDevice")
        val body = device(ctx, "android.hardware.bydauto.bodywork.BYDAutoBodyworkDevice")
        // v241: calibragem dos pneus (psi)
        try { Pneus.byd(device(ctx, "android.hardware.bydauto.tyre.BYDAutoTyreDevice")?.second)?.let { o.put("pneus", it) } } catch (_: Throwable) {}
        num(stat, "getElecPercentageValue")?.let { if (it > 0 && it <= 100) o.put("soc", Math.round(it * 10) / 10.0) }
        // v180: carros HÍBRIDOS — % de gasolina (getFuelPercentageValue), além da bateria. Nos elétricos
        // puros (ex.: Dolphin) isso devolve 255 e a autonomia de combustível 2046/2047 (sentinelas) → não
        // entra. Só aparece quando o carro realmente tem tanque (os dois valores fazem sentido), igual
        // Electro/Overdrive/Sentry. Vale para BYD simples; no Google é o Telemetry5 que trata.
        run {
            val fpct = num(stat, "getFuelPercentageValue", "getFuelPercentage", "getStatisticFuelPercentage")
            val frange = num(stat, "getFuelDrivingRangeValue", "getFuelDrivingRange", "getStatisticFuelDrivingRange")
            val temTanque = frange != null && !ehSentinela(frange) && frange in 0.0..2000.0
            if (fpct != null && !ehSentinela(fpct) && fpct in 0.0..100.0 && temTanque) {
                o.put("gas", Math.round(fpct * 10) / 10.0)
                o.put("grange", frange!!.toInt())
            }
        }
        // v139: nomes reais de método do Electro (funcionam sem a permissão BYDAUTO_STATISTIC_GET,
        // igual ao getElecPercentageValue acima). O getDouble(fid) fica só como reserva (precisa da perm).
        // ODÔMETRO: getEVMileageValue devolveu 1048575 (=2^20-1, sentinela "indisponível") neste carro.
        // Rejeita sentinelas conhecidos; o nome certo sai do dump do StatisticDevice no diagnóstico.
        (num(stat, "getTotalMileageValue", "getMileageValue", "getEVMileageValue", "getStatisticTotalMileage")
            ?: featDouble(stat, 1014, "STATISTIC_TOTAL_MILEAGE") ?: featDouble(stat, 1014, "STATISTIC_MILEAGE_EV"))
            ?.let { if (!ehSentinela(it) && it >= 1 && it < 1_000_000) o.put("odo", Math.round(it * 10) / 10.0) }
        // AUTONOMIA (km restantes elétricos)
        (num(stat, "getElecDrivingRangeValue", "getEVDrivingRangeValue", "getDrivingRangeValue", "getStatisticElecDrivingRange")
            ?: featDouble(stat, 1014, "STATISTIC_ELEC_DRIVING_RANGE"))
            ?.let { if (it >= 0 && it < 2000) o.put("range", it.toInt()) }
        // kWh consumido acumulado (para o histórico de percursos)
        num(stat, "getTotalElecConValue", "getTotalElecConsumptionValue")?.let { if (it >= 0 && it < 1_000_000) o.put("kwh", Math.round(it * 10) / 10.0) }
        // TEMP da bateria de tração (-1 é sentinela "indisponível" neste firmware → ignora)
        (num(stat, "getAverageBatteryTempValue", "getBatteryTempValue", "getStatisticAverageBatteryTemp")
            ?: featDouble(stat, 1014, "STATISTIC_AVERAGE_BATTERY_TEMP"))
            ?.let { if (!ehSentinela(it) && it > 0 && it < 120) o.put("btemp", it.toInt()) }
        // SAÚDE da bateria (SOH) — candidatos de método; fid como reserva.
        (num(stat, "getBatterySohValue", "getSohValue", "getBatteryHealthValue", "getBatteryHealthyValue", "getStatisticBatteryHealthyIndex")
            ?: featDouble(stat, 1014, "STATISTIC_BATTERY_HEALTHY_INDEX"))
            ?.let { if (it in 1.0..100.0) o.put("soh", it.toInt()) }
        // v181: CARREGANDO — potência de carga > 0 = carregando. getChargingPower é o sinal mais direto;
        // se o firmware não devolver, fica como desconhecido (o MonitorService infere pela subida do soc).
        run {
            val chg = device(ctx, "android.hardware.bydauto.charging.BYDAutoChargingDevice")
            num(chg, "getChargingPower", "getChargePower", "getChargingPowerValue")?.let {
                if (!ehSentinela(it)) o.put("chg", if (it > 0.05) 1 else 0)
            }
            if (!o.has("chg")) num(chg, "getChargerWorkState", "getChargingState", "getChargerState")?.let {
                if (!ehSentinela(it) && it in 0.0..20.0) { /* códigos variam; só usa se claramente 0=parado */ if (it == 0.0) o.put("chg", 0) }
            }
        }
        // v175: sem permissão no app → usa a leitura feita pelo SHELL (igual ao SentryEV), guardada em cache
        if (!o.has("soh")) try { Soh.cache(ctx)?.let { o.put("soh", it) } } catch (_: Throwable) {}
        num(body, "getBatteryVoltage", "getBatteryPowerVoltage")?.let { raw ->
            // Alguns firmwares devolvem em décimos ou centésimos de volt.
            val v = when { raw > 100 -> raw / 100.0; raw > 20 -> raw / 10.0; else -> raw }
            if (v in 5.0..20.0) o.put("v12", Math.round(v * 100) / 100.0)
            o.put("v12raw", raw)
        }
        if (!o.has("v12")) try { v12Ota(ctx)?.let { (v, _) -> o.put("v12", Math.round(v * 100) / 100.0) } } catch (_: Throwable) {}
        // v228: IGNIÇÃO pela API do carro (mesmo caminho do EvSound): BodyworkDevice.getPowerLevel
        // 0=OFF 1=ACC 2=ON 3=OK/READY. Antes vinha só do aviso de ACC salvo, que travava em "ligado".
        num(body, "getPowerLevel")?.let { lv ->
            if (!ehSentinela(lv) && lv in 0.0..10.0) { o.put("pwr", lv.toInt()); o.put("acc", if (lv >= 2.0) 1 else 0); o.put("accSrc", "powerLevel") }
        }
        num(body, "getBatteryVoltageLevel")?.let { o.put("v12lvl", it.toInt()) }
        num(body, "getAutoSystemState")?.let { o.put("sys", it.toInt()) }
        // Este modelo não informa a tensão da 12V; só um aviso de "12V baixa" (registrado para análise).
        num(device(ctx, "android.hardware.bydauto.power.BYDAutoPowerDevice"), "getBatteryLowVoltageState")?.let { o.put("lv12", it.toInt()) }
        // v186: o app não conseguiu ler (Denza e DiLink novos negam BYDAUTO_*_GET ao app) → completa
        // com a leitura feita pelo SHELL (CarCtl "tele"), que tem a permissão. Cache de 60 s.
        if (!o.has("soc") || !o.has("odo")) try { shellFill(ctx, o) } catch (_: Throwable) {}
        if (!o.has("soc") && !o.has("v12") && lastErr.isNotEmpty()) o.put("err", lastErr)
        return o
    }

    @Volatile private var shellCache: JSONObject? = null
    @Volatile private var shellTs = 0L
    @Volatile private var shellTentativa = 0L

    private fun shellFill(ctx: Context, o: JSONObject) {
        val pr = ctx.getSharedPreferences("ubyd", Context.MODE_PRIVATE)
        val aprendido = pr.getBoolean("tele_shell", false) || Store.isDenza(ctx)
        val agora = System.currentTimeMillis()
        // Sem ter aprendido que o shell funciona: tenta no máximo a cada 10 min (não pesa nos BYD simples).
        if (!aprendido && agora - shellTentativa < 10 * 60_000L) return
        var j = shellCache
        if (j == null || agora - shellTs > 60_000L) {
            shellTentativa = agora
            val r = AdbShell.carCtlShell(ctx, "tele")
            j = try { if (r.output.trim().startsWith("{")) JSONObject(r.output.trim()) else null } catch (_: Throwable) { null }
            if (j != null) { shellCache = j; shellTs = agora }
            if (j?.has("soc") == true && !pr.getBoolean("tele_shell", false)) pr.edit().putBoolean("tele_shell", true).apply()
        }
        j ?: return
        var usou = false
        for (k in listOf("soc", "odo", "range", "kwh", "btemp", "soh", "gas", "grange", "chg", "v12", "sys", "pneus")) {
            if (!o.has(k) && j.has(k)) { o.put(k, j.get(k)); usou = true }
        }
        if (usou) { o.put("via", "shell"); o.remove("err") }
    }

    /** v186: só o caminho do app (sem o shell) — para a varredura Denza comparar os dois. */
    fun readLocal(ctx: Context): JSONObject {
        val pr = ctx.getSharedPreferences("ubyd", Context.MODE_PRIVATE)
        val antes = shellTentativa
        shellTentativa = System.currentTimeMillis()  // impede o shellFill nesta leitura (se não aprendido)
        val o = try {
            if (pr.getBoolean("tele_shell", false) || Store.isDenza(ctx)) {
                val c = shellCache; shellCache = JSONObject(); val t = shellTs; shellTs = System.currentTimeMillis()
                try { read(ctx) } finally { shellCache = c; shellTs = t }
            } else read(ctx)
        } finally { shellTentativa = antes }
        return o
    }

    /** Diagnóstico: lista os métodos get*()/sem argumento do StatisticDevice e o que cada um devolve.
     *  Serve para descobrir o nome real de SOH/autonomia/odômetro neste firmware, sem ter que chutar. */
    fun dumpStat(ctx: Context): String {
        val sb = StringBuilder()
        val stat = device(ctx, "android.hardware.bydauto.statistic.BYDAutoStatisticDevice")
        if (stat == null) return "StatisticDevice: indisponível (${lastErr})"
        sb.append("Métodos do StatisticDevice (0 args):\n")
        val métodos = try {
            stat.first.methods
                .filter { it.parameterTypes.isEmpty() && (it.name.startsWith("get") || it.name.startsWith("is")) }
                .sortedBy { it.name }
        } catch (_: Throwable) { emptyList() }
        for (m in métodos) {
            val v = try { m.isAccessible = true; m.invoke(stat.second) } catch (t: Throwable) { "(${(t.cause ?: t).javaClass.simpleName})" }
            if (v is Number || v is Boolean) sb.append("  ${m.name} = $v\n")
        }
        return sb.toString().take(3000)
    }
}
