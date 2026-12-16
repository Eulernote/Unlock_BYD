package com.euler.catalog

import android.app.Activity
import android.os.Bundle

/**
 * v231: tela invisível usada pelo guardião (shell) quando a BYD mata o serviço religado em segundo plano.
 * Abrir uma Activity é o que a ROM deixa passar (abrir o app à mão religava na hora); ela só sobe o
 * MonitorService e fecha no mesmo instante, sem mostrar nada.
 */
class WakeActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        try {
            if (MonitorService.enabled(this)) MonitorService.sync(this, true)
            VLog.add(applicationContext, "religado pela tela invisível (guardião)")
        } catch (_: Throwable) {}
        finish()
        overridePendingTransition(0, 0)
    }
}
