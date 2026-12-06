package com.euler.catalog

import android.content.Context
import com.euler.catalog.assistant.AppCatalog

/**
 * MODO FREEFORM — BYD Google (DiLink5) — v179.
 *
 * Nos carros Google um app aberto em tela cheia TRAVA com o carro em movimento (bloqueio de vídeo em D).
 * Em janela (freeform) ele continua rodando. Hoje o cliente precisa do app Taskbar e abrir tudo por ele.
 * Aqui o próprio app faz isso, pelo shell local do carro (mesma abordagem do MestreBYD Freeform):
 *
 *  1) habilita o suporte a freeform no sistema (uma vez; pede um reinício) — enableSupport();
 *  2) quando um app DA NOSSA LISTA (catálogo da loja) abre em tela cheia, o guardião de acessibilidade
 *     chama onForeground(), que re-lança o app em janela (am start --windowingMode 5). Assim o cliente
 *     abre o ícone normalmente e ele já cai em freeform — sem Taskbar.
 *
 * Tudo gated em Store.isGoogle(): não toca em BYD simples / Chery / Geely.
 */
object Freeform {
    private const val WINDOWING_MODE_FREEFORM = 5
    // nunca colocar em janela: sistema, BYD, nosso app e a infra (microG/Equalizer/Aurora/Taskbar)
    private val NUNCA = listOf("com.euler.catalog", "com.byd.", "com.android.", "android",
        "app.revanced.android.gms", "com.jazibkhan.equalizer", "com.aurora.store", "com.farmerbb.taskbar")

    private fun prefs(ctx: Context) = ctx.applicationContext.getSharedPreferences("ubyd_freeform", Context.MODE_PRIVATE)
    /** Ligado por padrão nos carros Google. */
    fun ligado(ctx: Context): Boolean = Store.isGoogle(ctx) && prefs(ctx).getBoolean("on", true)
    fun setLigado(ctx: Context, v: Boolean) = prefs(ctx).edit().putBoolean("on", v).apply()

    private var ultimoPkg = ""
    private var ultimoEm = 0L

    /** Habilita o suporte a freeform no sistema (uma vez por versão). Pede reinício na 1ª vez. */
    fun enableSupport(ctx: Context): String {
        if (!Store.isGoogle(ctx)) return "não é carro Google"
        val cmds = listOf(
            "settings put global enable_freeform_support 1",
            "settings put global force_resizable_activities 1",
            "settings put global enable_non_resizable_multi_window 1",
            "settings put secure freeform_window_management 1")
        return try {
            AdbShell.run(ctx, cmds.joinToString("; ") + "; echo UBYD_OK", 15000)
            val ja = prefs(ctx).getBoolean("enabled", false)
            prefs(ctx).edit().putBoolean("enabled", true).apply()
            if (ja) "suporte a freeform já estava ligado" else "suporte a freeform ligado — reinicie o carro uma vez"
        } catch (t: Throwable) { "falhou: ${t.message}" }
    }

    /** É um app da nossa lista (catálogo da loja), instalado e que pode ir para janela? */
    fun alvo(ctx: Context, pkg: String): Boolean {
        if (pkg.isBlank() || NUNCA.any { pkg == it || pkg.startsWith(it) }) return false
        val doCatalogo = try { AppCatalog.pacotes().contains(pkg) } catch (_: Throwable) { false }
        if (!doCatalogo) return false
        return try { ctx.packageManager.getLaunchIntentForPackage(pkg) != null } catch (_: Throwable) { false }
    }

    /**
     * Chamado pelo guardião quando um app vem para a frente. Se for alvo e estiver em tela cheia,
     * re-lança em janela. Debounce por pacote para não entrar em laço (o re-lançamento gera novo evento).
     */
    fun onForeground(ctx: Context, pkg: String) {
        if (!ligado(ctx) || !alvo(ctx, pkg)) return
        val agora = System.currentTimeMillis()
        if (pkg == ultimoPkg && agora - ultimoEm < 4000) return
        val comp = try {
            val i = ctx.packageManager.getLaunchIntentForPackage(pkg)
            i?.component?.let { "${it.packageName}/${it.className}" }
        } catch (_: Throwable) { null } ?: return
        ultimoPkg = pkg; ultimoEm = agora
        Thread {
            try {
                val u = Platform.androidUserId()
                val us = if (u != 0) " --user $u" else ""
                // re-lança a activity principal do app já no modo janela (freeform = 5)
                AdbShell.run(ctx, "am start$us --windowingMode $WINDOWING_MODE_FREEFORM -n $comp 2>&1 | head -2; echo ok", 10000)
            } catch (_: Throwable) {}
        }.start()
    }
}
