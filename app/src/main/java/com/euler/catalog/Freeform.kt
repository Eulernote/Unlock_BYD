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
    // v212: borda. Com 1px a janela ficava do tamanho EXATO da tela e o Song (DiLink5) a tratava como
    // tela cheia e a chutava pra fora do freeform — o app (ex.: Every Cine) reabria sem freeform e
    // entrava em loop. Deixando uma margem CLARA em cima e embaixo, o sistema a mantém como janela.
    private const val BORDA_X = 2    // margem lateral (px)
    private const val BORDA_Y = 48   // margem em cima e embaixo (px) — o que segura no freeform
    // Fora do freeform SEMPRE (mesmo sendo app de usuário): nosso app, a infra (microG/Equalizer/
    // Aurora/Taskbar), o Waze (projeta no cluster) e o Electro (app de câmera, tem que abrir cheio).
    // O RESTO dos apps de SISTEMA (launcher, Configurações, apps da BYD, serviços do Google) é barrado
    // pela flag de sistema em alvo() — assim um app de usuário que só usa um pacote com.android.*
    // (ex.: Every Cine = com.android.everycine.tv) continua indo para freeform.
    private val NUNCA_EXATO = listOf(
        "com.euler.catalog",
        "app.revanced.android.gms", "com.jazibkhan.equalizer", "com.aurora.store", "com.farmerbb.taskbar",
        "com.waze", "br.com.rory.electro")
    private val convertidos = java.util.Collections.synchronizedSet(HashSet<Int>())  // tarefas já postas em freeform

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

    /** Qualquer app de USUÁRIO com ícone (launcher), fora da lista fixa, pode ir para janela.
     *  Barra apps de sistema pela flag (launcher/BYD/Google), mas não barra por prefixo — assim o
     *  Every Cine (com.android.everycine.tv, app de usuário) passa. */
    fun alvo(ctx: Context, pkg: String): Boolean {
        if (pkg.isBlank() || NUNCA_EXATO.any { pkg == it }) return false
        val pm = ctx.packageManager
        val temIcone = try { pm.getLaunchIntentForPackage(pkg) != null } catch (_: Throwable) { false }
        if (!temIcone) return false
        val ehSistema = try {
            val ai = pm.getApplicationInfo(pkg, 0)
            val mask = android.content.pm.ApplicationInfo.FLAG_SYSTEM or android.content.pm.ApplicationInfo.FLAG_UPDATED_SYSTEM_APP
            (ai.flags and mask) != 0
        } catch (_: Throwable) { false }
        return !ehSistema
    }

    /**
     * Chamado pelo guardião quando um app vem para a frente. Se for alvo e estiver em tela cheia,
     * re-lança em janela. Debounce por pacote para não entrar em laço (o re-lançamento gera novo evento).
     */
    fun onForeground(ctx: Context, pkg: String) {
        if (!ligado(ctx) || !alvo(ctx, pkg)) return
        val agora = System.currentTimeMillis()
        if (pkg == ultimoPkg && agora - ultimoEm < 3000) return
        // v215: caminho NOVO (ligado pelo gatilho do menu oculto). Lança o app ele mesmo com
        // ActivityOptions.setLaunchWindowingMode + setLaunchBounds (+ backdrop), como Taskbar/MestreBYD.
        if (Store.freeformNovo(ctx)) {
            ultimoPkg = pkg; ultimoEm = agora
            Thread { lancarNovo(ctx, pkg) }.start()
            return
        }
        val li = try { ctx.packageManager.getLaunchIntentForPackage(pkg) } catch (_: Throwable) { null } ?: return
        val comp = li.component?.let { "${it.packageName}/${it.className}" } ?: return
        ultimoPkg = pkg; ultimoEm = agora
        Thread {
            val (w, h) = fullSize(ctx)
            val u = Platform.androidUserId()
            val us = if (u != 0) " --user $u" else ""

            fun achaTid(): Int? = try {
                val r = AdbShell.run(ctx,
                    "dumpsys activity activities 2>/dev/null | grep 'Task{' | grep '$pkg' | grep -oE '#[0-9]+' | head -1 | tr -d '#'; echo FIM", 8000)
                Regex("(\\d+)").find(r.output.substringBefore("FIM"))?.groupValues?.get(1)?.toIntOrNull()
            } catch (_: Throwable) { null }

            var tid = achaTid()
            val jaConvertido = tid != null && convertidos.contains(tid)

            // 1) CONVERTE para freeform UMA VEZ por tarefa. Re-lançar (am start) a cada evento fazia
            //    apps com splash (Velo/Maxnet) voltarem pro splash toda hora = loop abre/fecha. Agora,
            //    se a tarefa já foi convertida, NÃO re-lança: só ajusta o tamanho.
            if (!jaConvertido) {
                try {
                    AdbShell.run(ctx, "am start$us --windowingMode $WINDOWING_MODE_FREEFORM -n $comp 2>&1 | head -2; echo ok", 10000)
                } catch (_: Throwable) {}
                var tent = 0
                while (tid == null && tent < 4) { try { Thread.sleep(800) } catch (_: Throwable) {}; tid = achaTid(); tent++ }
                tid?.let { convertidos.add(it) }
                if (convertidos.size > 64) convertidos.clear()
            }

            // 2) REDIMENSIONA (sempre) a tarefa já aberta — borda de 1px. Não re-lança.
            var via = if (jaConvertido) "freeform (só ajuste)" else "freeform (tamanho padrão)"
            if (tid != null && w > 0 && h > 0) {
                val l = BORDA_X; val t = BORDA_Y; val r = w - BORDA_X; val b = h - BORDA_Y
                try {
                    val out = AdbShell.run(ctx, "am task resize $tid $l $t $r $b 2>&1 && echo UBYD_MAX=$tid; echo UBYD_FIM", 8000)
                    if (out.output.contains("UBYD_MAX=")) via = "maximizado ${r - l}x${b - t} (task $tid)"
                } catch (_: Throwable) {}
            }
            logUmaVez(ctx, pkg, via)
        }.start()
    }

    /**
     * v215 — CAMINHO NOVO: lança o app em freeform como Taskbar/MestreBYD —
     * backdrop (prima o stack) → delay 150 ms → startActivity(app, ActivityOptions
     * setLaunchBounds(largura cheia, só topo/baixo) + setLaunchWindowingMode(5)).
     * Bem mais confiável que converter com `am` depois do app já ter aberto em tela cheia.
     */
    private fun lancarNovo(ctx: Context, pkg: String) {
        val li = try { ctx.packageManager.getLaunchIntentForPackage(pkg) } catch (_: Throwable) { null } ?: return
        li.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
        val (w, h) = fullSize(ctx)
        if (w <= 0 || h <= 0) return
        val top = barTop(ctx)
        val bot = barBottom(ctx)
        // Largura cheia (lateral 0); só desconta as barras em cima/embaixo. Se não achar as barras,
        // usa uma margem mínima p/ o retângulo não ser EXATAMENTE a tela cheia (senão vira fullscreen).
        val t = if (top > 0) top else 48
        val b = if (bot > 0) h - bot else h - 48
        val bounds = android.graphics.Rect(0, t, w, b)
        try {
            BackdropActivity.show(ctx)
            try { Thread.sleep(150) } catch (_: Throwable) {}
            val opts = android.app.ActivityOptions.makeBasic()
            try { opts.javaClass.getMethod("setLaunchBounds", android.graphics.Rect::class.java).invoke(opts, bounds) } catch (_: Throwable) {}
            try { opts.javaClass.getMethod("setLaunchWindowingMode", Int::class.javaPrimitiveType).invoke(opts, WINDOWING_MODE_FREEFORM) } catch (_: Throwable) {}
            ctx.startActivity(li, opts.toBundle())
            logUmaVez(ctx, pkg, "freeform NOVO ${w}x${b - t} (ActivityOptions+backdrop)")
        } catch (t2: Throwable) {
            logUmaVez(ctx, pkg, "freeform NOVO falhou: ${t2.javaClass.simpleName}")
        }
    }

    /**
     * v216 — aplica o estado de UXR (restrição de direção) conforme Store.uxrOff.
     * uxrOff=true → `enable-uxr false` (desliga o aviso de "carro andando"); false → `enable-uxr true`.
     * Mesmo comando do MestreBYD. Independente do freeform. Reaplica no boot (pode resetar ao reiniciar).
     */
    fun aplicarUxr(ctx: Context): String {
        val v = if (Store.uxrOff(ctx)) "false" else "true"
        return try {
            AdbShell.run(ctx, "cmd car_service enable-uxr $v 2>&1; echo UBYD_FIM", 10000).output
        } catch (t: Throwable) { "erro: ${t.message}" }
    }

    /** Altura da barra de status (px) pelos recursos do sistema; 0 se não achar. */
    private fun barTop(ctx: Context): Int = try {
        val id = ctx.resources.getIdentifier("status_bar_height", "dimen", "android")
        if (id > 0) ctx.resources.getDimensionPixelSize(id) else 0
    } catch (_: Throwable) { 0 }
    /** Altura da barra de navegação (px) pelos recursos do sistema; 0 se não achar. */
    private fun barBottom(ctx: Context): Int = try {
        val id = ctx.resources.getIdentifier("navigation_bar_height", "dimen", "android")
        if (id > 0) ctx.resources.getDimensionPixelSize(id) else 0
    } catch (_: Throwable) { 0 }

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
