package com.euler.catalog

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context

/**
 * Mantém o carro online sem precisar abrir o app (v131).
 *
 * Problema da v130: com o WorkManager removido, o serviço só subia pelo aviso de "carro ligou"
 * (BOOT_COMPLETED) ou abrindo o app. A BYD não entrega esse aviso a apps fora do início automático
 * — e o início automático é apagado a cada atualização. Resultado: carro offline até abrir o app.
 *
 * Aqui usamos o JobScheduler do Android direto (era o que o WorkManager usava por baixo e já
 * funcionava nesta ROM), sem a parte do WorkManager que quebrava. O job é persistente: o próprio
 * sistema o restaura depois que a central reinicia, sem depender do aviso de boot.
 * A cada rodada: sobe o MonitorService (se o monitoramento estiver liberado) e faz a checagem.
 */
class KeepAliveJob : JobService() {

    companion object {
        private const val JOB_ID = 4311
        private const val PERIOD_MS = 15 * 60_000L

        fun schedule(ctx: Context) {
            val app = ctx.applicationContext
            val js = app.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler ?: return
            if (js.allPendingJobs.any { it.id == JOB_ID }) return
            val info = JobInfo.Builder(JOB_ID, ComponentName(app, KeepAliveJob::class.java))
                .setPeriodic(PERIOD_MS)
                .setPersisted(true)   // sobrevive ao reinício da central (precisa de RECEIVE_BOOT_COMPLETED)
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .build()
            try { js.schedule(info) } catch (_: Throwable) {}
        }
    }

    override fun onStartJob(params: JobParameters?): Boolean {
        val app = applicationContext
        try { if (MonitorService.enabled(app)) MonitorService.sync(app, true) } catch (_: Throwable) {}
        Thread {
            try { if (Store.isOnboarded(app)) Checker.runOnce(app) } catch (_: Throwable) {}
            try { jobFinished(params, false) } catch (_: Throwable) {}
        }.start()
        return true
    }

    override fun onStopJob(params: JobParameters?): Boolean = true
}
