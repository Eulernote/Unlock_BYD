package com.euler.catalog

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder

/**
 * VIGIA DE PORTA E SETA — Geely/ECARX (android.car) — v212.
 *
 * Faz polling leve (CarPropertyManager) de:
 *   DOOR_POS          → "janela acompanha a porta": ao abrir uma porta, abre os vidros uma fresta
 *                       (CarGeely.crackWindows) pra aliviar a pressão. Uma vez por abertura.
 *   TURN_SIGNAL_STATE → "câmera ao ligar a seta": ao acionar a seta, abre a câmera traseira/lateral
 *                       (CarCamera.openRear) e esconde quando desliga.
 *
 * Só roda quando é carro android.car (Geely) e pelo menos uma das opções está ligada.
 * Polling (não callback) porque registrar CarPropertyEventCallback por reflexão é frágil.
 */
class DoorWatcher : android.app.Service() {
    @Volatile private var running = false
    private var thread: Thread? = null

    override fun onBind(i: Intent?): IBinder? = null

    override fun onCreate() { super.onCreate(); startForegroundSafe() }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!ativar(this)) { stopSelf(); return START_NOT_STICKY }
        if (!running) { running = true; thread = Thread { loop() }.apply { isDaemon = true; start() } }
        return START_STICKY
    }

    private fun loop() {
        val app = applicationContext
        val portaAberta = HashMap<Int, Boolean>()
        var setaAnterior = 0
        var camAberta = false
        while (running) {
            try {
                if (!ativar(app)) break
                if (Store.janelaPorta(app)) {
                    for (a in CarGeely.AREAS_DOOR_POS) {
                        val pos = CarGeely.readInt(app, "DOOR_POS", a) ?: continue
                        val aberta = pos > 0
                        val antes = portaAberta[a] ?: false
                        if (aberta && !antes) {
                            // porta acabou de abrir → abre os vidros em X% (uma vez)
                            try { CarGeely.setWindowPct(app, Store.janelaAberturaPct(app)) } catch (_: Throwable) {}
                        }
                        portaAberta[a] = aberta
                    }
                }
                if (Store.camSeta(app)) {
                    // TURN_SIGNAL_STATE: 1=direita, 2=esquerda, 0=nenhuma → abre a câmera do lado.
                    val seta = CarGeely.readInt(app, "TURN_SIGNAL_STATE", 0) ?: 0
                    if (seta != 0 && setaAnterior == 0 && !camAberta) { if (CarCamera.openSide(app, seta)) camAberta = true }
                    else if (seta == 0 && setaAnterior != 0 && camAberta) { CarCamera.hideRear(app); camAberta = false }
                    setaAnterior = seta
                }
            } catch (_: Throwable) {}
            try { Thread.sleep(350) } catch (_: Throwable) { break }
        }
        running = false
        stopSelf()
    }

    override fun onDestroy() { running = false; thread?.interrupt(); super.onDestroy() }

    private fun startForegroundSafe() {
        try {
            val ch = "ubyd_door"
            if (Build.VERSION.SDK_INT >= 26) {
                val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                nm.createNotificationChannel(NotificationChannel(ch, "Vigia de porta/seta", NotificationManager.IMPORTANCE_MIN))
            }
            val n: Notification = (if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, ch) else @Suppress("DEPRECATION") Notification.Builder(this))
                .setContentTitle("Assistências do carro").setSmallIcon(R.mipmap.ic_launcher).build()
            if (Build.VERSION.SDK_INT >= 34) startForeground(48, n, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            else startForeground(48, n)
        } catch (_: Exception) {}
    }

    companion object {
        /** Precisa rodar? Só em carro android.car (Geely) e com alguma das opções ligada. */
        fun ativar(ctx: Context): Boolean =
            Store.isAndroidCar(ctx) && (Store.janelaPorta(ctx) || Store.camSeta(ctx))

        fun aplicar(ctx: Context) {
            val i = Intent(ctx, DoorWatcher::class.java)
            if (ativar(ctx)) { try { if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i) } catch (_: Throwable) {} }
            else { try { ctx.stopService(i) } catch (_: Throwable) {} }
        }
    }
}
