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

    fun openRear(ctx: Context): Boolean = openSide(ctx, 0)

    /**
     * Abre a câmera do lado da seta. side: 1=esquerda, 2=direita, 0=traseira
     * (BCM_TURN_LEVER_STATUS / TurnSignalMonitor do DualDashcam: LEFT=1, RIGHT=2).
     * Caminho preferido: bdstar.render.engine (visão real, por lado) na nossa própria tela.
     * Fallback: activity de AVM da ECARX (mostra a surround inteira).
     */
    fun openSide(ctx: Context, side: Int): Boolean {
        val c = ctx.applicationContext
        // 1) bdstar.render.engine → nossa GeelyCamActivity (lado certo).
        if (BdstarEvs.isAvailable()) {
            try { GeelyCamActivity.openSide(c, side); return true } catch (_: Throwable) {}
        }
        // 2) activity de AVM/estacionamento da ECARX (fallback, surround inteira).
        val lado = when (side) { 1 -> "left"; 2 -> "right"; else -> "rear" }
        try {
            val i = Intent().setClassName(PARKING, PARKING_ACT).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            i.putExtra("side", lado); i.putExtra("camera", lado); i.putExtra("view", lado); i.putExtra("position", side)
            c.startActivity(i); return true
        } catch (_: Throwable) {}
        // 3) PiP do DualDashcam (se instalado)
        try { c.sendBroadcast(Intent(PIP_SHOW).putExtra("side", lado)); return true } catch (_: Throwable) {}
        return false
    }

    fun hideRear(ctx: Context) {
        try { GeelyCamActivity.fecharSeAberta() } catch (_: Throwable) {}
        try { ctx.applicationContext.sendBroadcast(Intent(PIP_HIDE)) } catch (_: Throwable) {}
    }
}
