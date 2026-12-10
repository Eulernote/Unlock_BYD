package com.euler.catalog

import android.app.ActivityOptions
import android.content.Context
import android.content.Intent
import android.graphics.Rect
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
        val li = try { ctx.packageManager.getLaunchIntentForPackage(pkg) } catch (_: Throwable) { null } ?: return
        val comp = li.component?.let { "${it.packageName}/${it.className}" } ?: return
        ultimoPkg = pkg; ultimoEm = agora
        li.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        Thread {
            val (w, h) = fullSize(ctx)
            // 1) GARANTE freeform (é o comportamento atual que já funciona — joga a tarefa já aberta
            //    para janela). Sem regressão: mesmo que o passo 2 falhe, o app fica em freeform e o
            //    vídeo continua rodando com o carro em movimento.
            try {
                val u = Platform.androidUserId()
                val us = if (u != 0) " --user $u" else ""
                AdbShell.run(ctx, "am start$us --windowingMode $WINDOWING_MODE_FREEFORM -n $comp 2>&1 | head -2; echo ok", 10000)
            } catch (_: Throwable) {}
            // 2) MAXIMIZA (igual ao "Default window size: Maximized" do Taskbar): a tarefa já está em
            //    freeform, então re-lançar com setLaunchBounds da tela inteira só redimensiona a janela —
            //    continua freeform (multi-window), então NÃO volta o bloqueio de vídeo. setLaunchBounds é
            //    API pública; o windowing mode é hidden (reflexão). 2ª tentativa com 1px de margem caso a
            //    ROM promova a janela 100% cheia para fullscreen de verdade.
            var via = "freeform (tamanho padrão)"
            if (w > 0 && h > 0) {
                for (tentativa in 0..1) {
                    try {
                        val inset = if (tentativa == 0) 0 else 1
                        val opts = ActivityOptions.makeBasic()
                        try {
                            ActivityOptions::class.java.getMethod("setLaunchWindowingMode", Int::class.javaPrimitiveType)
                                .invoke(opts, WINDOWING_MODE_FREEFORM)
                        } catch (_: Throwable) {}
                        opts.setLaunchBounds(Rect(inset, inset, w - inset, h - inset))
                        ctx.startActivity(li, opts.toBundle())
                        via = "maximizado ${w}x${h}${if (inset > 0) " (-1px)" else ""}"
                        break
                    } catch (_: Throwable) { /* tenta a próxima / mantém freeform */ }
                }
            }
            logUmaVez(ctx, pkg, via)
        }.start()
    }

    /** Tamanho real da tela principal do carro (para abrir maximizado). */
    private fun fullSize(ctx: Context): Pair<Int, Int> = try {
        val wm = ctx.getSystemService(Context.WINDOW_SERVICE) as android.view.WindowManager
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            val b = wm.maximumWindowMetrics.bounds; b.width() to b.height()
        } else {
            val dm = android.util.DisplayMetrics()
            @Suppress("DEPRECATION") wm.defaultDisplay.getRealMetrics(dm)
            dm.widthPixels to dm.heightPixels
        }
    } catch (_: Throwable) { 0 to 0 }

    private val jaLogado = java.util.Collections.synchronizedSet(HashSet<String>())
    private fun logUmaVez(ctx: Context, pkg: String, via: String) {
        if (!jaLogado.add(pkg)) return
        try { CrashReport.send(ctx, "info", "FREEFORM — $pkg aberto em janela cheia ($via).") } catch (_: Throwable) {}
    }

    private var ultimaLiberacao = 0L
    /**
     * Liberação automática na ativação (carro Google): assim que o shell local é autorizado
     * (depois do "permitir depuração"), concede a permissão de instalação da loja e aplica os
     * comandos de freeform — automaticamente. Idempotente: tenta até dar certo uma vez, registra
     * no Diagnóstico e não repete. Os botões manuais (Liberar instalação / apps em movimento)
     * continuam funcionando como segurança.
     */
    fun autoLiberar(ctx: Context) {
        if (!Store.isGoogle(ctx)) return
        val p = prefs(ctx)
        if (p.getBoolean("autoLiberado", false)) return
        val agora = System.currentTimeMillis()
        if (agora - ultimaLiberacao < 20000) return   // não martela o shell enquanto a depuração não é aceita
        ultimaLiberacao = agora
        Thread {
            try {
                val inst = AdbShell.grantInstallPermission(ctx, ctx.packageName)   // libera a loja a instalar
                val ff = enableSupport(ctx)                                        // os comandos de freeform
                val ffOk = !ff.startsWith("falhou") && !ff.startsWith("não é")
                // v200: no Google o appop de localização/mic nasce "foreground only" (silencia Hey Up e trips
                // com o app fora da tela). Tenta liberar em SEGUNDO PLANO pelo shell (best-effort).
                try {
                    val u = Platform.androidUserId(); val us = if (u != 0) " --user $u" else ""
                    val pk = ctx.packageName
                    AdbShell.run(ctx, "appops set$us $pk FINE_LOCATION allow 2>&1; appops set$us $pk COARSE_LOCATION allow 2>&1; " +
                        "appops set$us $pk RECORD_AUDIO allow 2>&1; appops set$us $pk MONITOR_LOCATION allow 2>&1; " +
                        "appops set$us $pk MONITOR_HIGH_POWER_LOCATION allow 2>&1; echo ok", 15000)
                } catch (_: Throwable) {}
                if (inst.ok && ffOk) {
                    p.edit().putBoolean("autoLiberado", true).apply()
                    try { CrashReport.send(ctx, "info", "LIBERAÇÃO AUTOMÁTICA (Google) — instalação da loja liberada + freeform aplicado na ativação.") } catch (_: Throwable) {}
                }
            } catch (_: Throwable) {}
        }.start()
    }
}
