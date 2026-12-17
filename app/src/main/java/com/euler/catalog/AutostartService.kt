package com.euler.catalog

import android.accessibilityservice.AccessibilityService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

/**
 * Re-habilita o início automático do Upgrade Lab DEPOIS de cada atualização, do jeito que o
 * Electro faz: abre a tela de início automático da BYD, acha a LINHA do nosso app, liga o
 * botão daquela linha e fecha — tudo sozinho.
 *
 * Por que um AccessibilityService: o BYD zera o início automático a cada instalação e, com ele
 * desligado, BLOQUEIA o app de rodar em segundo plano (o BootReceiver/CheckWorker nem dispara).
 * Um serviço de acessibilidade é gerenciado pelo sistema: roda sem início automático e é
 * RE-VINCULADO automaticamente depois que o app atualiza — então acorda na hora certa
 * (pós-update) e religa sozinho. Neste firmware os caminhos de shell (appops/content provider)
 * nem existem, então a UI é o único jeito que funciona.
 *
 * Ligado em silêncio via ADB/Device Owner (AdbShell.enableAccessibilityService).
 */
class AutostartService : AccessibilityService() {

    private val ui = Handler(Looper.getMainLooper())
    private var attempts = 0

    override fun onServiceConnected() {
        instance = this
        // v131: o sistema liga este serviço sozinho quando a central inicia (não depende do aviso de
        // boot que a BYD bloqueia). Aproveitamos para subir o monitoramento e o job de checagem.
        try {
            val app = applicationContext
            if (MonitorService.enabled(app)) MonitorService.sync(app, true)
            KeepAliveJob.schedule(app)
            // O sistema RE-VINCULA este serviço de acessibilidade após boot/atualização mesmo sem
            // início automático: é o gancho mais confiável pós-reboot. Aproveita pra re-armar o guardião.
            if (MonitorService.enabled(app)) Thread { try { AdbShell.ensureGuard(app) } catch (_: Throwable) {} }.start()
        } catch (_: Throwable) {}
        // Início automático é só pra BYD simples (Google/Chery/Geely ficam de fora).
        if (Store.autostartAllowed(applicationContext)) {
            // Auto-cura: toda vez que (re)conecta — inclusive logo após uma atualização — religa
            // o início automático sozinho, sem precisar abrir o app nem apertar botão.
            Thread {
                try {
                    AdbShell.enableAutostart(applicationContext)     // reforço (inócuo se não existir)
                    BydAutostart.trySet(applicationContext, true)    // API de hardware (best-effort)
                    if (shouldRunAuto(applicationContext)) requestEnable(applicationContext)
                } catch (_: Exception) {}
            }.start()
        }
        // v198: carros Google — na ativação (logo após o "permitir depuração") libera a instalação da
        // loja + aplica os comandos de freeform, automaticamente e uma vez só. Os botões manuais
        // (Liberar instalação / apps em movimento) continuam como segurança. O freeform por app é
        // aplicado por evento, em onForeground, quando um app da loja abre.
        if (Store.isGoogle(applicationContext)) {
            try { Freeform.autoLiberar(applicationContext) } catch (_: Throwable) {}
            // v216: se o cliente desligou o aviso de movimento, reaplica no boot (o UXR pode resetar ao reiniciar).
            if (Store.uxrOff(applicationContext)) Thread { try { Freeform.aplicarUxr(applicationContext) } catch (_: Throwable) {} }.start()
        }
        // BATIMENTO: enquanto este serviço de acessibilidade estiver vinculado (o sistema o mantém e
        // o RE-VINCULA sozinho mesmo nesta ROM), garante o MonitorService vivo a cada 25 s. É o que
        // mantém o carro online depois que a central dorme/reinicia e a internet volta, SEM abrir o app
        // — os gatilhos do Android (BOOT_COMPLETED, JobScheduler) não são confiáveis aqui.
        try { ui.removeCallbacks(batimento); ui.postDelayed(batimento, 8_000) } catch (_: Throwable) {}
    }

    private var beats = 0
    private var travado = 0
    private var ultimaTelaRemota = ""
    private val batimento = object : Runnable {
        override fun run() {
            try {
                val app = applicationContext
                if (MonitorService.enabled(app)) {
                    MonitorService.sync(app, true)                 // idempotente: só sobe se não estiver de pé
                    // v227: "estar de pé" não basta — confere se o serviço RODA (batimento). Parado:
                    // 1º recria o serviço; se continuar parado ~75 s depois, reinicia o processo.
                    if (MonitorService.paradoHa(app) > 0L) {
                        travado++
                        if (travado == 1) MonitorService.destravar(app, "acessibilidade")
                        else if (travado >= 4) { travado = 0; MonitorService.reiniciarProcesso(app, "acessibilidade") }
                    } else travado = 0
                    beats++
                    if (beats % 6 == 0) Thread { try { AdbShell.ensureGuard(app) } catch (_: Throwable) {} }.start()
                    // v198: re-tenta a liberação automática (Google) — pega o caso de a depuração só ter
                    // sido aceita depois do onServiceConnected. É idempotente e para sozinha após 1 sucesso.
                    if (Store.isGoogle(app)) try { Freeform.autoLiberar(app) } catch (_: Throwable) {}
                }
            } catch (_: Throwable) {}
            ui.postDelayed(this, 25_000)
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        if (event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            event.eventType != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) return
        val pkg = event.packageName?.toString() ?: return
        // v232: o motorista já tocou em "Permitir" no nosso aviso; se a central abrir a pergunta do sistema
        // de gravação de tela (Chery sem shell não tem o PROJECT_MEDIA liberado), confirma por ele.
        if (RemoteScreen.aguardandoCaptura && System.currentTimeMillis() - RemoteScreen.capturaDesde < 20_000) {
            try { confirmarGravacaoDeTela() } catch (_: Throwable) {}
        }
        // v228: durante o acesso remoto, registra cada troca de tela da central (o Geely piscava entre o
        // Upgrade Lab e a tela inicial) — para descobrir QUEM está trazendo a tela para a frente.
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED && RemoteScreen.ativo()) {
            val cls = event.className?.toString()?.substringAfterLast('.') ?: ""
            val chave = "$pkg/$cls"
            if (chave != ultimaTelaRemota) {
                ultimaTelaRemota = chave
                // v229: a "tela" do systemui que pisca não tem nome — anota o que ela mostra (texto, ids,
                // tamanho) para saber se é o aviso de gravação/projeção, a barra, um toast etc.
                val extra = if (pkg.startsWith("com.android.systemui")) try { " [" + descreverJanela(event) + "]" } catch (_: Throwable) { "" } else ""
                VLog.add(applicationContext, "remoto: tela → $chave$extra")
            }
        }
        // v179: freeform (carros Google) — quando um app da loja vem para a frente em tela cheia,
        // joga para janela para ele não travar com o carro em movimento. Roda mesmo fora do fluxo de
        // início automático (por isso vem antes do 'armed').
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            // v239: some com os botões flutuantes enquanto o instalador de apps estiver na frente (senão o
            // "Instalar" não aceita o toque). Teclado/barra/toast do sistema não contam como troca de tela.
            if (pkg.contains("packageinstaller")) NavFloaterService.instaladorNaFrente(true)
            else if (!pkg.startsWith("com.android.systemui") && event.className?.toString()?.contains("Toast") != true) NavFloaterService.instaladorNaFrente(false)
            // v200: guarda o último app DE VERDADE em primeiro plano (não-sistema, não o nosso) — o cluster
            // usa isso no Google, onde o parse do dumpsys erra quando o app abre em freeform.
            if (pkg != applicationContext.packageName && !pkg.startsWith("com.android.systemui")
                && !pkg.startsWith("com.byd.launcher") && !pkg.startsWith("com.android.launcher")
                && !pkg.startsWith("com.desaysv")) {
                ultimoForegroundPkg = pkg   // v232: ignora o launcher/sistema DesaySV (Chery)
                // v238: apps de terceiros abertos desde o último "fechar tudo" (o Chery não tem tela de recentes)
                try {
                    val ai = packageManager.getApplicationInfo(pkg, 0)
                    val sys = (ai.flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM) != 0 &&
                        (ai.flags and android.content.pm.ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) == 0
                    if (!sys) abertos.add(pkg)
                } catch (_: Throwable) {}
            }
            // v238: guarda a janela do app (tela principal) para o "voltar" saber onde está o foco
            ultimaTelaApp = pkg
            try { Freeform.onForeground(applicationContext, pkg) } catch (_: Throwable) {}
        }
        if (!armed) return
        if (AUTOSTART_PKGS.none { pkg.startsWith(it) }) return
        if (lastResult == "(ainda não rodou)") lastResult = "tela da BYD aberta ($pkg), procurando o Upgrade Lab…"
        try { tryToggle() } catch (e: Exception) { lastResult = "erro ao ler a tela: ${e.javaClass.simpleName} ${e.message}" }
    }

    /** v229: resumo curto de uma janela (texto do evento, ids/textos dos primeiros nós e tamanho). */
    private fun descreverJanela(e: AccessibilityEvent): String {
        val sb = StringBuilder()
        val t = (e.text?.joinToString(" ") ?: "").trim(); if (t.isNotEmpty()) sb.append("txt=").append(t.take(60)).append(' ')
        e.contentDescription?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let { sb.append("desc=").append(it.take(40)).append(' ') }
        val src = e.source
        if (src != null) {
            val r = Rect(); src.getBoundsInScreen(r); sb.append("${r.width()}x${r.height()}@${r.left},${r.top} ")
            var n = 0
            fun walk(x: AccessibilityNodeInfo?, d: Int) {
                if (x == null || n >= 6 || d > 4) return
                val id = x.viewIdResourceName?.substringAfter(":id/")
                val tx = (x.text ?: x.contentDescription)?.toString()?.trim()
                if (!id.isNullOrEmpty() || !tx.isNullOrEmpty()) { sb.append(id ?: "").append(if (!tx.isNullOrEmpty()) "=\"${tx.take(25)}\"" else "").append(' '); n++ }
                for (k in 0 until x.childCount) walk(x.getChild(k), d + 1)
            }
            walk(src, 0)
        }
        return sb.toString().trim().take(200)
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        if (instance === this) instance = null
        try { ui.removeCallbacks(batimento) } catch (_: Throwable) {}
        super.onDestroy()
    }

    /**
     * Procura a linha do Upgrade Lab que esteja VISÍVEL na tela, pega o botão (switch) da MESMA
     * linha (pela posição), e liga se estiver desligado. Se a linha não estiver visível, rola.
     */
    private fun tryToggle() {
        val root = rootInActiveWindow ?: return
        val dump = StringBuilder()
        val alvos = AutostartService.targets
        if (alvos.isEmpty()) { finish(false); return }

        // Varre os alvos ainda não resolvidos que estejam VISÍVEIS. Resolve de uma vez os que já estão
        // certos (switch desligado = inicia com o carro) e clica no máximo UM por passada (o clique muda
        // a tela e dispara novo evento, que re-varre a mesma posição).
        var clicked = false
        for ((pkg, label) in alvos) {
            if (AutostartService.done.contains(pkg)) continue
            val textNode = findOnScreenLabel(root, label, pkg, dump) ?: continue
            val textRect = Rect().also { textNode.getBoundsInScreen(it) }
            val sw = findSwitchOnRow(root, textRect, dump) ?: continue
            // Tela "Desativar inicialização automática": switch LIGADO = autostart DESLIGADO.
            if (sw.isChecked) {
                val target = if (sw.isClickable) sw else clickableAncestor(sw) ?: sw
                var ok = target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                if (!ok) ok = tocar(Rect().also { sw.getBoundsInScreen(it) })
                lastResult = "ligando início automático de \"$label\" (clique ${if (ok) "ok" else "falhou"})"
                if (ok) { AutostartService.done.add(pkg); clicked = true; break }
            } else {
                AutostartService.done.add(pkg)
                lastResult = "\"$label\" já inicia com o carro"
            }
        }

        // Todos resolvidos (instalados) → fecha.
        if (AutostartService.done.size >= alvos.size) { lastDump = dump.toString().take(6000); finish(true); return }
        // Clicou um: aguarda o evento de mudança de tela pra continuar.
        if (clicked) return

        // Faltam alvos não vistos nesta rolagem → rola pra baixo. A tela abre no topo, então uma
        // varredura topo→fim cobre tudo; o que não aparecer, não está listado → marca como resolvido.
        attempts++
        if (attempts <= MAX_SCROLLS) {
            val moved = findScrollable(root)?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD) ?: false
            if (!moved) { // fim da lista
                for ((pkg, _) in alvos) AutostartService.done.add(pkg)
                lastDump = dump.toString().take(6000)
                finish(true)
            }
        } else {
            lastDump = dump.toString().take(6000)
            finish(AutostartService.done.isNotEmpty())
        }
    }

    // v178: não depende só dos eventos da BYD (às vezes a tela abre e não manda mais nenhum, e ficava
    // parada). Enquanto armado, re-varre a tela a cada 1,5 s; depois de ~30 s desiste e volta.
    private var polls = 0
    private val vigia = object : Runnable {
        override fun run() {
            if (!armed) return
            polls++
            try {
                val pkg = rootInActiveWindow?.packageName?.toString() ?: ""
                if (AUTOSTART_PKGS.any { pkg.startsWith(it) }) tryToggle()
            } catch (e: Exception) { lastResult = "erro ao ler a tela: ${e.javaClass.simpleName} ${e.message}" }
            if (!armed) return
            if (polls >= 20) { lastResult = "tempo esgotado na tela de início automático (${AutostartService.done.size}/${AutostartService.targets.size} resolvidos)"; finish(AutostartService.done.size >= AutostartService.targets.size); return }
            ui.postDelayed(this, 1500)
        }
    }
    fun iniciarVigia() { ui.post { polls = 0; ui.removeCallbacks(vigia); ui.postDelayed(vigia, 1500) } }

    private fun finish(success: Boolean) {
        attempts = 0
        armed = false
        try { ui.removeCallbacks(vigia) } catch (_: Throwable) {}
        if (success) markAutoDone(applicationContext)
        ui.postDelayed({ try { performGlobalAction(GLOBAL_ACTION_BACK) } catch (_: Exception) {} }, 700)
    }

    /** v178: toque "de dedo" no centro do botão (quando o clique de acessibilidade é recusado). */
    private fun tocar(r: Rect): Boolean = try {
        if (r.width() <= 0 || android.os.Build.VERSION.SDK_INT < 24) false else {
            val p = android.graphics.Path().apply { moveTo(r.exactCenterX(), r.exactCenterY()) }
            dispatchGesture(android.accessibilityservice.GestureDescription.Builder()
                .addStroke(android.accessibilityservice.GestureDescription.StrokeDescription(p, 0, 60)).build(), null, null)
        }
    } catch (_: Throwable) { false }

    // ---- busca na árvore ----

    /** Nó de texto (na tela) cujo texto contém o nome ou o pacote do app. */
    private fun findOnScreenLabel(root: AccessibilityNodeInfo, label: String, pkg: String, dump: StringBuilder): AccessibilityNodeInfo? {
        var best: AccessibilityNodeInfo? = null
        val screen = screenRect()
        bfs(root) { n ->
            val t = ((n.text?.toString() ?: "") + " " + (n.contentDescription?.toString() ?: "")).trim()
            if (t.isNotBlank() && dump.length < 6000) dump.append(t).append(" | ")
            if (best == null && (t.contains(label, true) || t.contains(pkg, true) || (APELIDOS[pkg]?.any { t.contains(it, true) } == true))) {
                val r = Rect().also { n.getBoundsInScreen(it) }
                if (r.width() > 0 && r.height() > 0 && Rect.intersects(r, screen)) best = n
            }
        }
        return best
    }

    /** Switch/checkable cujo centro vertical bate com a linha do texto (mesma fileira). */
    private fun findSwitchOnRow(root: AccessibilityNodeInfo, textRect: Rect, dump: StringBuilder): AccessibilityNodeInfo? {
        val rowCy = textRect.centerY()
        val tol = maxOf(textRect.height(), 110)
        var best: AccessibilityNodeInfo? = null
        var bestScore = Int.MAX_VALUE
        bfs(root) { n ->
            val cn = n.className?.toString() ?: ""
            val checkable = n.isCheckable || cn.contains("Switch", true) || cn.contains("CheckBox", true) ||
                            cn.contains("Toggle", true) || cn.contains("Checkable", true)
            if (checkable) {
                val r = Rect().also { n.getBoundsInScreen(it) }
                if (r.width() > 0 && r.height() > 0) {
                    val dy = Math.abs(r.centerY() - rowCy)
                    if (dy <= tol) {
                        // mesma linha: prefere o mais próximo verticalmente; desempate pelo mais à direita.
                        val score = dy * 10000 - r.centerX()
                        if (score < bestScore) { bestScore = score; best = n }
                        if (dump.length < 6000) dump.append("[sw checked=${n.isChecked} y=${r.centerY()}] ")
                    }
                }
            }
        }
        return best
    }

    /** v232: clica em "Iniciar agora" (e marca "não mostrar de novo") na pergunta de gravação de tela. */
    private fun confirmarGravacaoDeTela() {
        val root = rootInActiveWindow ?: return
        val alvos = listOf("iniciar agora", "começar agora", "comecar agora", "start now", "立即开始", "开始", "允许", "permitir")
        var marcou = false
        var alvo: AccessibilityNodeInfo? = null
        bfs(root) { n ->
            val t = (n.text?.toString() ?: n.contentDescription?.toString() ?: "").lowercase().trim()
            if (t.isEmpty()) return@bfs
            if (!marcou && n.isCheckable && !n.isChecked && (t.contains("não mostrar") || t.contains("don't show") || t.contains("不再"))) {
                try { (clickableAncestor(n) ?: n).performAction(AccessibilityNodeInfo.ACTION_CLICK); marcou = true } catch (_: Throwable) {}
            }
            if (alvo == null && alvos.any { t == it }) alvo = n
        }
        val a = alvo ?: return
        val ok = try { (clickableAncestor(a) ?: a).performAction(AccessibilityNodeInfo.ACTION_CLICK) } catch (_: Throwable) { false }
        if (ok) { RemoteScreen.aguardandoCaptura = false; try { VLog.add(applicationContext, "remoto: confirmei a gravação de tela pelo guardião") } catch (_: Throwable) {} }
    }

    private fun clickableAncestor(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        var cur: AccessibilityNodeInfo? = node
        var up = 0
        while (cur != null && up < 5) {
            if (cur.isClickable) return cur
            cur = cur.parent; up++
        }
        return null
    }

    private fun findScrollable(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        var found: AccessibilityNodeInfo? = null
        bfs(root) { n -> if (found == null && n.isScrollable) found = n }
        return found
    }

    private fun screenRect(): Rect {
        val dm = resources.displayMetrics
        return Rect(0, 0, dm.widthPixels, dm.heightPixels)
    }

    // ───────── NAVEGAÇÃO: diagnóstico + "fechar tudo" por acessibilidade (sem ADB) ─────────

    private fun nomeAcaoGlobal(id: Int): String = when (id) {
        1 -> " = VOLTAR (BACK)"; 2 -> " = INÍCIO (HOME)"; 3 -> " = RECENTES (multitarefa)"
        4 -> " = Notificações"; 5 -> " = Ajustes rápidos"; 6 -> " = Menu energia"
        7 -> " = Dividir tela"; 8 -> " = Bloquear tela"; 9 -> " = Captura de tela"
        else -> ""
    }

    private val PADROES_LIMPAR = listOf(
        "limpar tudo", "fechar tudo", "limpar", "apagar tudo", "remover tudo", "fechar todos",
        "clear all", "clearall", "close all", "remove all", "dismiss all",
        "清除全部", "全部清除", "一键清理", "清空", "关闭全部", "关闭所有"
    )

    private fun descreveNo(n: AccessibilityNodeInfo): String {
        val t = n.text?.toString()?.trim().orEmpty()
        val d = n.contentDescription?.toString()?.trim().orEmpty()
        val vid = try { n.viewIdResourceName ?: "" } catch (_: Throwable) { "" }
        val cls = n.className?.toString()?.substringAfterLast('.') ?: ""
        val b = Rect(); n.getBoundsInScreen(b)
        val flags = buildString { if (n.isClickable) append("C"); if (n.isScrollable) append("S"); if (n.isFocusable) append("F") }
        return "• [$cls] txt='$t' desc='$d' id='$vid' $flags $b"
    }

    /** Dump de nós com texto/desc/id/clicável — para descobrir como o carro nomeia cada botão. */
    private fun dumpNos(root: AccessibilityNodeInfo, sb: StringBuilder, max: Int) {
        var n = 0
        bfs(root) { node ->
            if (n >= max) return@bfs
            val t = node.text?.toString()?.trim().orEmpty()
            val d = node.contentDescription?.toString()?.trim().orEmpty()
            val vid = try { node.viewIdResourceName ?: "" } catch (_: Throwable) { "" }
            if (node.isClickable || t.isNotEmpty() || d.isNotEmpty() || vid.isNotEmpty()) {
                sb.append(descreveNo(node)).append("\n"); n++
            }
        }
        if (n == 0) sb.append("(sem nós visíveis)\n")
    }

    /** Diagnóstico de navegação → texto para o painel. Revela os nomes dos sinais do carro. */
    fun dumpNavSignals(): String {
        val sb = StringBuilder()
        sb.append("🧭 DIAGNÓSTICO DE NAVEGAÇÃO\n")
        sb.append("grupo=").append(Store.grupo(applicationContext)).append(" sdk=").append(android.os.Build.VERSION.SDK_INT)
            .append(" modelo=").append(android.os.Build.MODEL).append("\n")
        val dOwner = try {
            val dpm = getSystemService(Context.DEVICE_POLICY_SERVICE) as android.app.admin.DevicePolicyManager
            dpm.isDeviceOwnerApp(packageName)
        } catch (_: Throwable) { false }
        sb.append("Device Owner: ").append(if (dOwner) "SIM" else "não").append("\n")
        sb.append("Acessibilidade (guardião): ATIVA (este diagnóstico roda por ela, sem ADB)\n")
        val adb = try { AdbShell.run(applicationContext, "echo UBYD_OK", 3500).output.contains("UBYD_OK") } catch (_: Throwable) { false }
        sb.append("ADB-TCP local: ").append(if (adb) "responde" else "NÃO responde (sem depuração)").append("\n")
        sb.append("→ 'Fechar tudo' neste carro vai por: ")
            .append(if (adb) "ADB (force-stop) + acessibilidade" else "ACESSIBILIDADE (recentes + limpar-tudo)").append("\n")
        sb.append("\n── Ações de sistema (getSystemActions) ──\n")
        try {
            if (android.os.Build.VERSION.SDK_INT >= 30) {
                val acts = systemActions
                if (acts.isEmpty()) sb.append("(vazio)\n")
                for (a in acts) sb.append("• id=").append(a.id).append("  label='").append(a.label ?: "").append("'").append(nomeAcaoGlobal(a.id)).append("\n")
            } else sb.append("(só API 30+)\n")
        } catch (e: Throwable) { sb.append("erro: ").append(e.message).append("\n") }

        sb.append("\n── Tela atual ──\n")
        val r0 = rootInActiveWindow
        sb.append("pkg=").append(r0?.packageName ?: "?").append("\n")
        if (r0 != null) dumpNos(r0, sb, 50)

        sb.append("\n── Recentes (após abrir multitarefa) ──\n")
        try {
            ui.post { try { performGlobalAction(GLOBAL_ACTION_RECENTS) } catch (_: Throwable) {} }
            Thread.sleep(1100)
            val r1 = rootInActiveWindow
            sb.append("pkg=").append(r1?.packageName ?: "?").append("\n")
            if (r1 != null) {
                dumpNos(r1, sb, 60)
                val lim = acharLimparTudo(r1)
                sb.append(if (lim != null) "→ ACHEI possível 'limpar tudo': ${descreveNo(lim)}\n" else "→ não achei botão de 'limpar tudo' por texto/id conhecido\n")
            }
            ui.post { try { performGlobalAction(GLOBAL_ACTION_BACK) } catch (_: Throwable) {} }
        } catch (e: Throwable) { sb.append("erro recentes: ").append(e.message).append("\n") }

        sb.append("\n================ FIM ================\n")
        return sb.toString()
    }

    private fun acharLimparTudo(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        var achou: AccessibilityNodeInfo? = null
        bfs(root) { node ->
            if (achou != null) return@bfs
            val t = node.text?.toString()?.lowercase()?.trim().orEmpty()
            val d = node.contentDescription?.toString()?.lowercase()?.trim().orEmpty()
            val vid = (try { node.viewIdResourceName ?: "" } catch (_: Throwable) { "" }).lowercase()
            val porTexto = PADROES_LIMPAR.any { t == it || d == it || t.contains(it) || d.contains(it) }
            val porId = listOf("clearall", "clear_all", "dismiss_all", "dismissall", "clear", "delete_all", "closeall", "clean").any { vid.contains(it) }
            if (porTexto || porId) achou = node
        }
        if (achou != null) return achou
        // Só tenta o fallback geométrico na tela de recentes/systemui (evita clique errado em outra tela).
        val pkg = root.packageName?.toString()?.lowercase() ?: ""
        if (!(pkg.contains("systemui") || pkg.contains("recent") || pkg.contains("launcher"))) return null
        // Fallback geométrico: no systemui o "limpar tudo" costuma ser um ÍCONE clicável (sem texto/id),
        // centralizado e na parte de baixo da tela de recentes (ex.: Mini → Rect 600,580-680,638).
        // Pega o ícone clicável mais embaixo, centralizado, pequeno — ignora os "x" de cada card (ficam no topo).
        val sr = screenRect(); val cx = sr.width() / 2; val sh = sr.height()
        var melhor: AccessibilityNodeInfo? = null; var melhorY = -1
        bfs(root) { node ->
            if (!node.isClickable) return@bfs
            val b = Rect(); node.getBoundsInScreen(b)
            if (b.width() <= 0 || b.height() <= 0) return@bfs
            val centrado = Math.abs(b.centerX() - cx) < sr.width() * 0.18
            val embaixo = b.centerY() > sh * 0.55
            val iconish = b.width() < sr.width() * 0.30 && b.height() < sh * 0.30
            if (centrado && embaixo && iconish && b.centerY() > melhorY) { melhor = node; melhorY = b.centerY() }
        }
        return melhor
    }

    /** "Fechar tudo" por acessibilidade: abre recentes e clica no limpar-tudo. Sem ADB. */
    fun fecharTudoAcess(onResult: (Boolean) -> Unit) {
        Thread {
            var ok = false
            try {
                ui.post { try { performGlobalAction(GLOBAL_ACTION_RECENTS) } catch (_: Throwable) {} }
                Thread.sleep(900)
                val root = rootInActiveWindow
                val alvo = if (root != null) acharLimparTudo(root) else null
                if (alvo != null) {
                    val clk = clickableAncestor(alvo) ?: alvo
                    ok = try { clk.performAction(AccessibilityNodeInfo.ACTION_CLICK) } catch (_: Throwable) { false }
                    if (!ok) { val b = Rect(); alvo.getBoundsInScreen(b); ok = tocar(b) }
                    Thread.sleep(300)
                    ui.post { try { performGlobalAction(GLOBAL_ACTION_HOME) } catch (_: Throwable) {} }
                }
            } catch (_: Throwable) {}
            onResult(ok)
        }.start()
    }

    private fun bfs(root: AccessibilityNodeInfo, visit: (AccessibilityNodeInfo) -> Unit) {
        val q = ArrayDeque<AccessibilityNodeInfo>()
        q.add(root)
        var guard = 0
        while (q.isNotEmpty() && guard < 5000) {
            val n = q.removeFirst(); guard++
            try { visit(n) } catch (_: Exception) {}
            for (i in 0 until n.childCount) { n.getChild(i)?.let { q.add(it) } }
        }
    }

    companion object {
        @Volatile var instance: AutostartService? = null
        @Volatile var ultimoForegroundPkg: String? = null
        /** v238: apps de terceiros que vieram para a frente desde o último "fechar tudo". */
        val abertos: MutableSet<String> = java.util.Collections.synchronizedSet(LinkedHashSet<String>())
        @Volatile var ultimaTelaApp: String? = null   // v200: último app não-sistema em primeiro plano (p/ o cluster no Google)
        @Volatile var armed = false
        @Volatile var lastResult = "(ainda não rodou)"
        @Volatile var lastDump = ""
        // Fila de apps a verificar na tela de início automático (pacote → nome exibido). Resolvida em
        // requestEnable só com os que estão instalados; `done` marca os já acertados nesta passada.
        @Volatile var targets: List<Pair<String, String>> = emptyList()
        val done = java.util.Collections.synchronizedSet(HashSet<String>())

        /** Upgrade Lab + microG + Equalizer, só os instalados, com o rótulo real que aparece na tela. */
        private fun buildTargets(ctx: Context): List<Pair<String, String>> {
            val pm = ctx.packageManager
            val wanted = listOf(ctx.packageName, "app.revanced.android.gms", "com.jazibkhan.equalizer")
            val out = ArrayList<Pair<String, String>>()
            for (p in wanted) {
                try {
                    val ai = pm.getApplicationInfo(p, 0)
                    val label = (pm.getApplicationLabel(ai)?.toString() ?: p).trim()
                    out.add(p to label)
                } catch (_: Exception) { /* não instalado → pula */ }
            }
            return out
        }

        // v178: a BYD às vezes mostra outro nome (ex.: "microG" em vez de "microG Services").
        private val APELIDOS = mapOf(
            "app.revanced.android.gms" to listOf("microG", "GmsCore", "MicroG Services"),
            "com.jazibkhan.equalizer" to listOf("Equalizer", "Equalizador")
        )
        private const val MAX_SCROLLS = 12
        private const val MAX_AUTO_TRIES = 8
        val AUTOSTART_PKGS = listOf("com.byd.appstartmanagement", "com.byd.setting")

        private val AUTOSTART_ACTIVITIES = listOf(
            "com.byd.appstartmanagement" to "com.byd.appstartmanagement.frame.AppStartManagement",
            "com.byd.appstartmanagement" to "com.byd.appstartmanagement.AppStartManagement",
            "com.byd.setting" to "com.byd.setting.activity.AutoStartActivity"
        )

        fun isEnabled(ctx: Context): Boolean {
            return try {
                val flat = Settings.Secure.getString(ctx.contentResolver,
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: return false
                val me = ComponentName(ctx, AutostartService::class.java)
                flat.split(':').any {
                    it.equals(me.flattenToString(), true) || it.equals(me.flattenToShortString(), true)
                }
            } catch (e: Exception) { false }
        }

        /** Abre a tela de início automático da BYD e arma o serviço pra ligar o botão da nossa linha. */
        fun requestEnable(ctx: Context) {
            targets = buildTargets(ctx)
            done.clear()
            // Marcado como ligado, mas o sistema não reconectou o serviço (ex.: logo após atualizar):
            // sem isso a tela da BYD abre e ninguém liga o botão.
            if (instance == null && isEnabled(ctx)) {
                Thread {
                    AdbShell.rebindAccessibilityService(ctx)
                    try { Thread.sleep(2500) } catch (_: Exception) {}
                    armed = true; instance?.attempts = 0
                    if (!openAutostartUi(ctx)) AdbShell.openAutostartPage(ctx)
                    instance?.iniciarVigia()
                }.start()
                return
            }
            armed = true
            instance?.attempts = 0
            if (!openAutostartUi(ctx)) Thread { AdbShell.openAutostartPage(ctx) }.start()
            instance?.iniciarVigia()
        }

        private fun openAutostartUi(ctx: Context): Boolean {
            for ((pkg, cls) in AUTOSTART_ACTIVITIES) {
                try {
                    val i = Intent().setComponent(ComponentName(pkg, cls)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    ctx.startActivity(i); return true
                } catch (_: Exception) {}
            }
            return false
        }

        /** Rodar o fluxo automático? Uma vez confirmado por versão; senão tenta até MAX_AUTO_TRIES. */
        private fun shouldRunAuto(ctx: Context): Boolean {
            return try {
                val p = ctx.getSharedPreferences("ubyd", Context.MODE_PRIVATE)
                val vc = ownVc(ctx)
                if (p.getInt("a11yDoneVc", -1) == vc) return false
                val tries = p.getInt("a11yTries_$vc", 0)
                if (tries >= MAX_AUTO_TRIES) return false
                p.edit().putInt("a11yTries_$vc", tries + 1).apply()
                true
            } catch (e: Exception) { false }
        }

        private fun markAutoDone(ctx: Context) {
            try {
                ctx.getSharedPreferences("ubyd", Context.MODE_PRIVATE)
                    .edit().putInt("a11yDoneVc", ownVc(ctx)).apply()
            } catch (_: Exception) {}
        }

        private fun ownVc(ctx: Context): Int = try {
            @Suppress("DEPRECATION") ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionCode
        } catch (e: Exception) { -1 }
    }
}
