package com.euler.catalog

import org.json.JSONArray

/**
 * v241 — calibragem dos pneus (psi), na ordem [dianteiro esq., dianteiro dir., traseiro esq., traseiro dir.].
 *  • BYD (simples e Google pelo shell): BYDAutoTyreDevice.getTyrePressureValue(1..4) em kPa (100..450 válido).
 *  • android.car (Google/Chery/Geely): TIRE_PRESSURE (0x17600309), áreas da roda 1,2,4,8, em kPa.
 * Valor fora da faixa vira null (o painel mostra "—").
 */
object Pneus {
    private const val KPA_PSI = 0.1450377
    const val TIRE_PRESSURE = 0x17600309
    private val AREAS_CAR = intArrayOf(0x1, 0x2, 0x4, 0x8)

    private fun psi(kpa: Double?): Int? = if (kpa == null || kpa.isNaN() || kpa < 100 || kpa > 450) null else Math.round(kpa * KPA_PSI).toInt()

    private fun arr(v: List<Int?>): JSONArray? =
        if (v.all { it == null }) null else JSONArray().apply { v.forEach { x -> if (x != null) put(x) else put(org.json.JSONObject.NULL) } }

    /** [dev] = instância do BYDAutoTyreDevice. */
    fun byd(dev: Any?): JSONArray? {
        dev ?: return null
        val m = try { dev.javaClass.getMethod("getTyrePressureValue", Int::class.javaPrimitiveType) } catch (_: Throwable) { return null }
        return arr((1..4).map { a -> psi(try { (m.invoke(dev, a) as? Number)?.toDouble() } catch (_: Throwable) { null }) })
    }

    /** [cpm] = CarPropertyManager (android.car). */
    fun car(cpm: Any?): JSONArray? {
        cpm ?: return null
        val gp = try { cpm.javaClass.getMethod("getProperty", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType) } catch (_: Throwable) { return null }
        return arr(AREAS_CAR.map { a ->
            psi(try { val v = gp.invoke(cpm, TIRE_PRESSURE, a); (v?.javaClass?.getMethod("getValue")?.invoke(v) as? Number)?.toDouble() } catch (_: Throwable) { null })
        })
    }
}
