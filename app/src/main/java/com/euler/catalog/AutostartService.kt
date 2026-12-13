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
    private val batimento = object : Runnable {
        override fun run() {
            try {
                val app = applicationContext
                if (MonitorService.enabled(app)) {
                    MonitorService.sync(app, true)                 // idempotente: só sobe se não estiver de pé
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
        // v179: freeform (carros Google) — quando um app da loja vem para a frente em tela cheia,
        // joga para janela para ele não travar com o carro em movimento. Roda mesmo fora do fluxo de
        // início automático (por isso vem antes do 'armed').
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            // v200: guarda o último app DE VERDADE em primeiro plano (não-sistema, não o nosso) — o cluster
            // usa isso no Google, onde o parse do dumpsys erra quando o app abre em freeform.
            if (pkg != applicationContext.packageName && !pkg.startsWith("com.android.systemui")
                && !pkg.startsWith("com.byd.launcher") && !pkg.startsWith("com.android.launcher")) ultimoForegroundPkg = pkg
            try { Freeform.onForeground(applicationContext, pkg) } catch (_: Throwable) {}
        }
        if (!armed) return
        if (AUTOSTART_PKGS.none { pkg.startsWith(it) }) return
        if (lastResult == "(ainda não rodou)") lastResult = "tela da BYD aberta ($pkg), procurando o Upgrade Lab…"
        try { tryToggle() } catch (e: Exception) { lastResult = "erro ao ler a tela: ${e.javaClass.simpleName} ${e.message}" }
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
        @Volatile var ultimoForegroundPkg: String? = null   // v200: último app não-sistema em primeiro plano (p/ o cluster no Google)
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
