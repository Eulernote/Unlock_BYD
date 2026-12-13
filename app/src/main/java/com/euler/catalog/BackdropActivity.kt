package com.euler.catalog

import android.app.Activity
import android.app.ActivityOptions
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper

/**
 * v215 — BACKDROP do freeform (carros Google). Mesmo truque do MestreBYD/Taskbar:
 * antes de lançar o app em freeform, sobe uma activity de apoio (sem animação) para "primar"
 * o stack de freeform. Sem isso, o lançamento em freeform cai em tela cheia de forma imprevisível.
 * Ela se encerra sozinha depois de um instante (só serve para criar o contexto de janela).
 */
class BackdropActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        try { overridePendingTransition(0, 0) } catch (_: Throwable) {}
        // Encerra sozinha — o app real já foi lançado por cima em freeform.
        Handler(Looper.getMainLooper()).postDelayed({ try { finish(); overridePendingTransition(0, 0) } catch (_: Throwable) {} }, 1800)
    }

    companion object {
        /** Sobe o backdrop em freeform (windowingMode 5) para o stack existir antes do app real. */
        fun show(ctx: Context) {
            try {
                val i = Intent(ctx, BackdropActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                val opts = ActivityOptions.makeBasic()
                try {
                    ActivityOptions::class.java.getMethod("setLaunchWindowingMode", Int::class.javaPrimitiveType)
                        .invoke(opts, 5)
                } catch (_: Throwable) {}
                ctx.startActivity(i, opts.toBundle())
            } catch (_: Throwable) {}
        }
    }
}
