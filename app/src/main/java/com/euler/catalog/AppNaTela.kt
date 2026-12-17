package com.euler.catalog

import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.os.Handler
import android.os.Looper

/**
 * v241 — "acesso ao uso" (PACKAGE_USAGE_STATS) como RESERVA da acessibilidade.
 *
 * O normal é o guardião (AutostartService) avisar qual app veio para a frente. Se a acessibilidade
 * cair (a central reinicia e não reconecta, a BYD desliga…), este vigia lê os eventos de uso do
 * Android a cada 3 s e entrega o app da tela para os mesmos lugares (freeform, cluster, botões).
 * Só roda enquanto a acessibilidade estiver fora.
 */
object AppNaTela {
    private val ui = Handler(Looper.getMainLooper())
    @Volatile private var ligado = false
    private var ultimo: String? = null
    private var desde = 0L

    /** Último app que foi para a frente segundo o acesso ao uso (null se sem permissão/sem evento). */
    fun porUso(ctx: Context): String? = try {
        val um = ctx.getSystemService(Context.USAGE_STATS_SERVICE) as UsageStatsManager
        val agora = System.currentTimeMillis()
        val ev = um.queryEvents(agora - 60_000, agora)
        val e = UsageEvents.Event()
        var pkg: String? = null
        while (ev.hasNextEvent()) {
            ev.getNextEvent(e)
            if (e.eventType == UsageEvents.Event.MOVE_TO_FOREGROUND) pkg = e.packageName
        }
        pkg
    } catch (_: Throwable) { null }

    /** O app da tela: acessibilidade primeiro; se ela estiver fora, o acesso ao uso. */
    fun atual(ctx: Context): String? {
        val acc = AutostartService.instance != null
        return if (acc) AutostartService.ultimoForegroundPkg else porUso(ctx) ?: AutostartService.ultimoForegroundPkg
    }

    fun iniciar(ctx: Context) {
        if (ligado) return
        ligado = true
        val app = ctx.applicationContext
        val tick = object : Runnable {
            override fun run() {
                if (!ligado) return
                try {
                    if (AutostartService.instance == null) {
                        val p = porUso(app)
                        if (p != null && p != ultimo) {
                            ultimo = p
                            if (p != app.packageName && !p.startsWith("com.android.systemui") && !p.contains("launcher")) {
                                AutostartService.ultimoForegroundPkg = p
                                AutostartService.ultimaTelaApp = p
                                try { Freeform.onForeground(app, p) } catch (_: Throwable) {}
                            }
                            if (System.currentTimeMillis() - desde > 30 * 60_000L) {
                                desde = System.currentTimeMillis()
                                VLog.add(app, "acessibilidade fora — usando o acesso ao uso para saber o app da tela ($p)")
                            }
                        }
                    }
                } catch (_: Throwable) {}
                ui.postDelayed(this, 3000)
            }
        }
        ui.postDelayed(tick, 5000)
    }

    fun parar() { ligado = false }
}
