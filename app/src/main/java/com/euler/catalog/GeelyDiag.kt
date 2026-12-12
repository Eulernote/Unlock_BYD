package com.euler.catalog

import android.content.Context

/**
 * DIAGNÓSTICO GEELY (ECARX/Flyme, android.car) — v212.
 *
 * Confirma, só por LEITURA, os IDs e as ÁREAS das propriedades que o controle do Geely usa
 * (CarGeely): ar, ventilação, temperatura, vidros, trava, porta, seta e telemetria. É aqui que se
 * descobre a área certa do HVAC_TEMPERATURE_SET e dos vidros/portas (que ficaram "parciais"), e se
 * o caminho de câmera da ECARX existe. Não aciona nada. Manda o texto pro painel (menu oculto).
 */
object GeelyDiag {

    private val PROPS = listOf(
        "HVAC_POWER_ON", "HVAC_AC_ON", "HVAC_FAN_SPEED", "HVAC_TEMPERATURE_SET", "HVAC_TEMPERATURE_CURRENT",
        "WINDOW_POS", "WINDOW_MOVE", "DOOR_LOCK", "DOOR_POS", "TURN_SIGNAL_STATE",
        "EV_BATTERY_LEVEL", "INFO_EV_BATTERY_CAPACITY", "RANGE_REMAINING", "PERF_ODOMETER", "IGNITION_STATE")

    fun rodar(ctx: Context): String {
        val sb = StringBuilder()
        val vc = try { ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionCode } catch (_: Throwable) { 0 }
        sb.append("================ DIAGNÓSTICO GEELY (android.car) ================\n")
        sb.append("Carro ").append(Store.carId(ctx)).append(" · v").append(vc).append(" · só leitura\n")
        sb.append("grupo=").append(Store.grupo(ctx)).append(" · modelo=").append(Platform.prop("ro.product.model")).append(" · SDK=").append(android.os.Build.VERSION.SDK_INT).append("\n\n")

        val m = openManager(ctx)
        if (m == null) { sb.append("❌ android.car CarPropertyManager NÃO abriu — este carro não tem a API padrão.\n"); return sb.toString() }
        sb.append("✅ CarPropertyManager aberto\n")

        val idCls = try { Class.forName("android.car.VehiclePropertyIds") } catch (_: Throwable) { null }
        sb.append("\n──────── PROPRIEDADES (id · áreas · valor atual) ────────\n")
        for (nome in PROPS) {
            val id = resolveId(idCls, nome)
            if (id == null) { sb.append("• ").append(nome).append(": (sem id)\n"); continue }
            sb.append("• ").append(nome).append(" (0x").append(Integer.toHexString(id)).append(")")
            val areas = areaIds(m, id)
            if (areas == null) sb.append(" · config indisponível (talvez não exista neste carro)")
            else {
                sb.append(" · áreas=").append(if (areas.isEmpty()) "[global]" else areas.joinToString(",") { "0x" + Integer.toHexString(it) })
                val alvos = if (areas.isEmpty()) intArrayOf(0) else areas
                val vals = alvos.joinToString(" ") { a -> "0x${Integer.toHexString(a)}=${readAny(m, id, a) ?: "—"}" }
                if (vals.isNotBlank()) sb.append("\n    val: ").append(vals)
            }
            sb.append("\n")
        }

        sb.append("\n──────── CÂMERA (caminho ECARX/EVS) ────────\n")
        val pm = ctx.packageManager
        for (p in listOf("com.ecarx.parking", "br.com.central.dualdashcam")) {
            val existe = try { pm.getPackageInfo(p, 0); true } catch (_: Throwable) { false }
            sb.append("• ").append(p).append(": ").append(if (existe) "instalado" else "ausente").append("\n")
        }
        val act = try {
            val i = android.content.Intent().setClassName("com.ecarx.parking", "com.ecarx.parking.MainAvmActivity")
            pm.resolveActivity(i, 0) != null
        } catch (_: Throwable) { false }
        sb.append("• MainAvmActivity resolve: ").append(if (act) "sim" else "não").append("\n")

        sb.append("\n================ FIM ================\n")
        return sb.toString()
    }

    private fun openManager(ctx: Context): Any? {
        return try {
            val carCls = Class.forName("android.car.Car")
            val c = carCls.getMethod("createCar", Context::class.java).invoke(null, ctx.applicationContext) ?: return null
            carCls.getMethod("getCarManager", String::class.java).invoke(c, "property")
        } catch (_: Throwable) { null }
    }

    private fun resolveId(cls: Class<*>?, nome: String): Int? = try { cls?.getField(nome)?.getInt(null) } catch (_: Throwable) { null }

    /** Áreas da propriedade via getCarPropertyConfig(id).getAreaIds(). null = sem config. */
    private fun areaIds(m: Any, id: Int): IntArray? {
        return try {
            val cfg = m.javaClass.getMethod("getCarPropertyConfig", Int::class.javaPrimitiveType).invoke(m, id) ?: return null
            (cfg.javaClass.getMethod("getAreaIds").invoke(cfg) as? IntArray) ?: IntArray(0)
        } catch (_: Throwable) { null }
    }

    /** Lê a propriedade tentando int, depois boolean, depois float. */
    private fun readAny(m: Any, id: Int, area: Int): String? {
        try { (m.javaClass.getMethod("getIntProperty", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType).invoke(m, id, area) as? Number)?.let { return it.toString() } } catch (_: Throwable) {}
        try { (m.javaClass.getMethod("getBooleanProperty", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType).invoke(m, id, area) as? Boolean)?.let { return it.toString() } } catch (_: Throwable) {}
        try { (m.javaClass.getMethod("getFloatProperty", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType).invoke(m, id, area) as? Number)?.let { return it.toString() } } catch (_: Throwable) {}
        return null
    }
}
