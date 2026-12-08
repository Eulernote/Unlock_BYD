package com.euler.catalog

import android.app.Application

/**
 * Application do app. O WorkManager foi removido na v130 (quebrava nesta ROM BYD porque
 * android.app.Application.getProcessName() volta NULO). As checagens rodam pelo MonitorService
 * e, desde a v131, também por um JobScheduler próprio (KeepAliveJob), que acorda o app mesmo
 * quando a BYD não entrega o aviso de "carro ligou".
 */
class UbydApp : Application() {
    override fun onCreate() {
        super.onCreate()
        // Relatório de falhas: grava o erro antes do app morrer e manda ao painel na próxima abertura.
        CrashReport.install(this)
        // Modo Técnico (v187): restaura a base ativa (celular do técnico) se estiver ligado neste carro.
        try { TecMode.init(this) } catch (_: Throwable) {}
        try { KeepAliveJob.schedule(this) } catch (_: Throwable) {}
    }
}
