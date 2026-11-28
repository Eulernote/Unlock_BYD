package com.euler.catalog

import android.app.Application
import androidx.work.Configuration

/**
 * Application do app. Serve só para configurar o WorkManager com setDefaultProcessName:
 * nesta multimídia BYD, android.app.Application.getProcessName() volta NULO e o WorkManager
 * quebra com "getProcessName() must not be null" (ex.: ao cancelar/reagendar trabalho),
 * derrubando o app. Ao fixar o nome do processo, o WorkManager para de chamar o método quebrado.
 */
class UbydApp : Application(), Configuration.Provider {
    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder()
            .setDefaultProcessName(packageName)
            .build()
}
