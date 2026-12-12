package com.euler.catalog

import android.content.Context
import android.content.Intent

/**
 * CÂMERA TRASEIRA/LATERAL — Geely/ECARX (EVS) — v212.
 *
 * Nesses carros a câmera NÃO vem por AVMCamera nem Camera2 (o diagnóstico mostrou 0 câmeras nesses
 * caminhos). O caminho real (visto no app Sapo/com.ex.auto) é o app de estacionamento/EVS da ECARX:
 *   activity  com.ecarx.parking/.MainAvmActivity
 *   fallback  broadcast br.com.central.dualdashcam.action.SHOW_REAR_PIP (se o DualDashcam existir)
 *
 * Usado pela "câmera ao ligar a seta" (DoorWatcher). Caminho exato a confirmar no Diagnóstico Geely.
 */
object CarCamera {
    private const val PARKING = "com.ecarx.parking"
    private const val PARKING_ACT = "com.ecarx.parking.MainAvmActivity"
    private const val PIP_SHOW = "br.com.central.dualdashcam.action.SHOW_REAR_PIP"
    private const val PIP_HIDE = "br.com.central.dualdashcam.action.HIDE_REAR_PIP"

    fun openRear(ctx: Context): Boolean {
        val c = ctx.applicationContext
        // 1) activity de AVM/estacionamento da ECARX
        try {
            val i = Intent().setClassName(PARKING, PARKING_ACT).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            c.startActivity(i); return true
        } catch (_: Throwable) {}
        // 2) PiP do DualDashcam (se instalado)
        try { c.sendBroadcast(Intent(PIP_SHOW)); return true } catch (_: Throwable) {}
        return false
    }

    fun hideRear(ctx: Context) {
        try { ctx.applicationContext.sendBroadcast(Intent(PIP_HIDE)) } catch (_: Throwable) {}
    }
}
