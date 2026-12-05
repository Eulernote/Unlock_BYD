package com.euler.catalog

import android.content.Context
import com.euler.catalog.assistant.CrashLog

/**
 * v175 — SAÚDE DA BATERIA (SOH).
 * O app não tem a permissão BYDAUTO_STATISTIC_GET, então lê como o SentryEV: pelo shell do carro
 * (app_process / CarCtl "soh") → BYDAutoStatisticDevice.get(1014, STATISTIC_BATTERY_HEALTHY_INDEX).
 * A saúde muda devagar: lê no máximo a cada 6 h (ou quando pedido) e guarda; a telemetria usa o cache.
 */
object Soh {
    private const val INTERVALO = 6 * 3600_000L
    private fun p(ctx: Context) = ctx.getSharedPreferences("ubyd", Context.MODE_PRIVATE)

    fun cache(ctx: Context): Int? {
        val pr = p(ctx)
        val v = pr.getInt("soh_val", -1)
        if (System.currentTimeMillis() - pr.getLong("soh_ts", 0L) > INTERVALO) atualizarEmSegundoPlano(ctx)
        return if (v in 1..100) v else null
    }

    @Volatile private var rodando = false
    @Volatile var ultimo = ""; private set

    fun atualizarEmSegundoPlano(ctx: Context) {
        if (rodando) return
        rodando = true
        val app = ctx.applicationContext
        Thread { try { ler(app) } catch (_: Throwable) {} finally { rodando = false } }.start()
    }

    /** Lê agora pelo shell. Devolve a saída do CarCtl (para o diagnóstico). */
    fun ler(ctx: Context): String {
        val pr = p(ctx)
        pr.edit().putLong("soh_ts", System.currentTimeMillis()).apply()   // não insiste em loop se falhar
        val out = try { AdbShell.carCtl(ctx, "soh").output.trim() } catch (t: Throwable) { "ERRO ${t.message}" }
        ultimo = out
        val v = Regex("soh=(\\d+)").find(out)?.groupValues?.get(1)?.toIntOrNull()
            ?: Regex("dbl=(\\d+)(?:\\.\\d+)?").find(out)?.groupValues?.get(1)?.toIntOrNull()
        if (v != null && v in 1..100) pr.edit().putInt("soh_val", v).apply()
        CrashLog.stage(ctx, "SOH (shell): $out")
        return out
    }
}
