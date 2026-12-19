package com.euler.catalog

import android.content.Context

/**
 * v246 — marcha atual ('P','R','N','D' ou null), em qualquer carro que fazemos:
 *  • BYD simples: BYDAutoGearboxDevice.getGearboxAutoModeType() (1 P · 2 R · 3 N · 4 D)
 *  • BYD Google / Geely: android.car GEAR_SELECTION/CURRENT_GEAR (1 N · 2 R · 4 P · 8+ D)
 *  • Chery (DesaySV): barramento VDBus, item 26 (1 P · 2 R · 3 N · 4 D)
 */
object Marcha {
    private const val GEAR_SELECTION = 0x11400400
    private const val CURRENT_GEAR = 0x11400401

    fun ler(ctx: Context): Char? = try {
        when (Store.grupo(ctx)) {
            "byd_simples" -> byd(ctx) ?: car(ctx)
            "chery" -> when (DesayBus.lerInt(ctx, DesayBus.M_READONLY, 26)) { 1 -> 'P'; 2 -> 'R'; 3 -> 'N'; 4 -> 'D'; else -> null }
            else -> car(ctx) ?: byd(ctx)
        }
    } catch (_: Throwable) { null }

    private fun byd(ctx: Context): Char? = try {
        val c = Class.forName("android.hardware.bydauto.gearbox.BYDAutoGearboxDevice")
        val d = c.getMethod("getInstance", Context::class.java).invoke(null, BydUnlock.BypassCtx(ctx.applicationContext))
        when ((c.getMethod("getGearboxAutoModeType").invoke(d) as? Number)?.toInt()) { 1 -> 'P'; 2 -> 'R'; 3 -> 'N'; 4 -> 'D'; else -> null }
    } catch (_: Throwable) { null }

    private fun car(ctx: Context): Char? {
        val m = Telemetry5.manager(ctx) ?: return null
        val v = (Telemetry5.ler(m, GEAR_SELECTION) ?: Telemetry5.ler(m, CURRENT_GEAR))?.toInt() ?: return null
        return when { v == 1 -> 'N'; v == 2 -> 'R'; v == 4 -> 'P'; v >= 8 -> 'D'; else -> null }
    }
}
