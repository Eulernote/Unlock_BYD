package com.euler.catalog

import android.content.Context

/**
 * Checagem periódica (revogação/remoção + atualizações). Antes rodava por WorkManager, mas nesta
 * ROM BYD o WorkManager quebra na inicialização (android.app.Application.getProcessName() volta NULO
 * -> "getProcessName() must not be null" no ForceStopRunnable), derrubando o app e, pior, bloqueando
 * o próprio update. Agora roda direto pelo MonitorService (que já fica sempre ligado), sem WorkManager.
 */
object Checker {
    @Volatile private var ultimaOk = 0L

    /**
     * Uma rodada de checagem. Deve ser chamada numa thread de fundo (faz rede/IO).
     * v133: uma de cada vez (o job, o serviço e a abertura do app podem chamar juntos — nunca dois
     * downloads/instalações em paralelo) e no máximo 1x por minuto. Devolve false se o servidor não
     * respondeu (sem internet ainda), para o job tentar de novo como o WorkManager fazia (retry).
     */
    @Synchronized
    fun runOnce(ctx: Context): Boolean {
        if (ultimaOk != 0L && android.os.SystemClock.elapsedRealtime() - ultimaOk < 60_000L) return true
        try {
            val r = Store.register(ctx)
            if (r.status == "error") return false
            ultimaOk = android.os.SystemClock.elapsedRealtime()
            if (r.status == "revoked") {
                // Travado: volta o instalador original da BYD (Lock) e, se pedido, apaga os apps da loja.
                Store.applyRevoke(ctx, r.wipe)
            } else if (r.status == "active") {
                // Depois de uma atualização do app, o BYD apaga o auto-start: re-habilita sozinho (via ADB).
                try { Store.ensureAutostartAfterUpdate(ctx) } catch (_: Exception) {}
                // Canal de teste: se este carro foi marcado no painel, atualiza pra versão de teste.
                try { Updater.testUpdateIfNeeded(ctx, r.testVc, r.testUrl) } catch (_: Exception) {}
                // Auto-atualização do próprio Upgrade Lab (qualquer rede).
                try { Updater.selfUpdateIfNeeded(ctx) } catch (_: Exception) {}
                // Outros apps instalados: sempre que estiver no Wi-Fi.
                try { if (Updater.isUnmetered(ctx)) Updater.updateInstalledApps(ctx) } catch (_: Exception) {}
            }
        } catch (_: Exception) { return false }
        return true
    }
}
