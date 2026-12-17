package com.euler.catalog

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Carro ligou (ou o app acabou de ser atualizado): garante o MonitorService ligado. A checagem
 * periódica (revogação/atualização) roda dentro do MonitorService — sem WorkManager, que quebra
 * nesta ROM BYD (getProcessName null) e bloqueava o update.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent?) {
        if (MonitorService.enabled(ctx)) MonitorService.sync(ctx, true)
        try {
            if (!Store.isOnboarded(ctx)) return
            // Sobe o serviço (ele cuida das checagens). E dispara uma checagem imediata em segundo plano.
            schedule(ctx.applicationContext, now = true)
        } catch (_: Exception) {}
    }

    companion object {
        fun schedule(ctx: Context, now: Boolean) {
            // O serviço (sempre ligado quando habilitado) roda a checagem periódica. Aqui só garantimos
            // que ele está de pé e, se now, disparamos uma checagem imediata em segundo plano.
            try { if (MonitorService.enabled(ctx)) MonitorService.sync(ctx, true) } catch (_: Exception) {}
            try { KeepAliveJob.schedule(ctx) } catch (_: Throwable) {}
            try { ModoRevisao.curarIcone(ctx) } catch (_: Throwable) {}
            // Pós-boot o guardião do shell morreu junto com a central: re-arma ele aqui também.
            if (MonitorService.enabled(ctx)) try { Thread { AdbShell.ensureGuard(ctx.applicationContext) }.start() } catch (_: Throwable) {}
            // v133: e uma checagem extra assim que a rede subir (como o "ubyd-check-now" do WorkManager).
            if (now) try { KeepAliveJob.scheduleNow(ctx) } catch (_: Throwable) {}
            if (now) Thread {
                try { CrashReport.flush(ctx) } catch (_: Throwable) {}
                try { Checker.runOnce(ctx) } catch (_: Throwable) {}
                try { Autocura.rodar(ctx.applicationContext, forcar = true) } catch (_: Throwable) {}
                try { ClusterMusica.iniciar(ctx.applicationContext) } catch (_: Throwable) {}
            }.start()
        }
    }
}
