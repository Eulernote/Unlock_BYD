package com.euler.catalog

import android.content.Context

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
    private const val MARGEM_PCT = 3   // margem (%) em cada lado ao maximizar — não encostar nas bordas
    // nunca colocar em janela: sistema, launcher, BYD, serviços do Google e a infra
    // (microG/Equalizer/Aurora/Taskbar). Todo o RESTO que tenha ícone vai para freeform.
    private val NUNCA = listOf(
        "com.euler.catalog", "com.byd.", "com.android.", "android",
        "app.revanced.android.gms", "com.jazibkhan.equalizer", "com.aurora.store", "com.farmerbb.taskbar",
        "com.google.android.gms", "com.google.android.gsf", "com.google.android.carassistant",
        "com.google.android.apps.automotive", "com.google.android.packageinstaller",
        "com.google.android.permissioncontroller", "com.google.android.tts",
        "com.qualcomm.", "com.quicinc.")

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

    /** Qualquer app com ícone (launcher), fora da lista de proibidos, pode ir para janela.
     *  Não é mais restrito ao catálogo da loja: pega também o que o cliente baixou pela loja da
     *  BYD (ex.: Waze), que também trava em movimento em tela cheia. */
    fun alvo(ctx: Context, pkg: String): Boolean {
        if (pkg.isBlank() || NUNCA.any { pkg == it || pkg.startsWith(it) }) return false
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
        Thread {
            val (w, h) = fullSize(ctx)
            val u = Platform.androidUserId()
            val us = if (u != 0) " --user $u" else ""
            // 1) GARANTE freeform (comportamento atual que já funciona — joga a tarefa já aberta para
            //    janela). Sem regressão: mesmo que o passo 2 falhe, o app fica em freeform e o vídeo
            //    continua rodando com o carro em movimento.
            try {
                AdbShell.run(ctx, "am start$us --windowingMode $WINDOWING_MODE_FREEFORM -n $comp 2>&1 | head -2; echo ok", 10000)
            } catch (_: Throwable) {}
            // 2) MAXIMIZA como o Taskbar ("Default window size: Maximized"). IMPORTANTE: o guardião só
            //    reage DEPOIS que o app já abriu, então setLaunchBounds (que só vale ao CRIAR a janela)
            //    não pega aqui — por isso antes ficava no tamanho padrão. A ferramenta certa para uma
            //    janela JÁ ABERTA é 'am task resize <taskId> 0 0 w h', que redimensiona a tarefa
            //    freeform existente (funciona mesmo com app de orientação fixa, ex. YouTube).
            //    Deixo 1px de margem na altura para a janela continuar FREEFORM e não virar fullscreen
            //    de verdade (o que traria de volta o bloqueio de vídeo em D).
            var via = "freeform (tamanho padrão)"
            if (w > 0 && h > 0) {
                // margem nos 4 lados: a janela fica GRANDE mas NÃO encosta nas bordas, então o carro
                // não a confunde com fullscreen e não entra o bloqueio de vídeo em movimento (que
                // acontecia com apps não-resizable tipo Every Cine quando a janela ia até a borda).
                val mx = (w * MARGEM_PCT) / 100
                val my = (h * MARGEM_PCT) / 100
                val l = mx; val t = my; val r = w - mx; val b = h - my
                try {
                    val out = AdbShell.run(ctx,
                        "for i in 1 2 3 4; do " +
                        "  id=\$(dumpsys activity activities 2>/dev/null | grep 'Task{' | grep '$pkg' | grep -oE '#[0-9]+' | head -1 | tr -d '#'); " +
                        "  if [ -n \"\$id\" ]; then am task resize \$id $l $t $r $b 2>&1 && echo \"UBYD_MAX=\$id\"; break; fi; " +
                        "  sleep 1; " +
                        "done; echo UBYD_FIM", 20000)
                    val m = Regex("UBYD_MAX=(\\d+)").find(out.output)
                    if (m != null) via = "maximizado ${r - l}x${b - t} (task ${m.groupValues[1]})"
                } catch (_: Throwable) {}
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
