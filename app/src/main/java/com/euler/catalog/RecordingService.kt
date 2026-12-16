package com.euler.catalog

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder

/**
 * Hospeda o motor de gravação (RecCam) em primeiro plano enquanto o carro está ligado.
 * v184 slice 1: ligado/desligado manualmente (menu oculto) para os testes do carro em movimento.
 */
class RecordingService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            try { RecCam.stop() } catch (_: Throwable) {}
            stopForegroundCompat(); stopSelf()
            return START_NOT_STICKY
        }
        startForegroundSafe()
        Thread {
            try { RecCam.start(applicationContext, intent?.getBooleanExtra(EXTRA_SENT, false) == true) } catch (_: Throwable) {}
            if (!RecCam.isRunning()) { stopForegroundCompat(); try { stopSelf() } catch (_: Throwable) {} }
        }.start()
        return START_STICKY
    }

    override fun onDestroy() {
        try { RecCam.stop() } catch (_: Throwable) {}
        super.onDestroy()
    }

    private fun startForegroundSafe() {
        try {
            val ch = "ubyd_rec"
            if (Build.VERSION.SDK_INT >= 26) {
                val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                nm.createNotificationChannel(NotificationChannel(ch, "Gravação", NotificationManager.IMPORTANCE_MIN))
            }
            val n: Notification = (if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, ch) else @Suppress("DEPRECATION") Notification.Builder(this))
                .setContentTitle("Gravação das câmeras")
                .setContentText("Gravando enquanto o veículo está ligado")
                .setSmallIcon(R.mipmap.ic_launcher)
                .build()
            if (Build.VERSION.SDK_INT >= 34) startForeground(45, n, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            else startForeground(45, n)
        } catch (_: Exception) {}
    }

    private fun stopForegroundCompat() {
        try {
            if (Build.VERSION.SDK_INT >= 24) stopForeground(Service.STOP_FOREGROUND_REMOVE)
            else @Suppress("DEPRECATION") stopForeground(true)
        } catch (_: Throwable) {}
    }

    companion object {
        const val ACTION_STOP = "com.euler.catalog.REC_STOP"
        const val EXTRA_SENT = "sentinela"

        fun ligar(ctx: Context, sentinela: Boolean = false) {
            val i = Intent(ctx, RecordingService::class.java).putExtra(EXTRA_SENT, sentinela)
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i)
        }

        fun desligar(ctx: Context) {
            val i = Intent(ctx, RecordingService::class.java).setAction(ACTION_STOP)
            try { if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i) } catch (_: Throwable) {}
        }
    }
}
