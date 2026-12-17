package com.euler.catalog

import android.accessibilityservice.AccessibilityService
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.IBinder
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView

/**
 * BOTÕES FLUTUANTES DE NAVEGAÇÃO — v212.
 *
 * Carros como o Geely EX2 e o Jetour T2 não têm botão de Voltar, Home ou Multitarefas na tela.
 * Alguns apps caem numa tela sem saída e os apps vão acumulando em segundo plano, pesando a central.
 * Este overlay põe uma barrinha flutuante com:
 *   modo "nav"   → ◀ Voltar · ⌂ Início · ▣ Recentes  (via AccessibilityService = o guardião)
 *   modo "close" → ◀ Voltar · ⌂ Início · ✕ Fechar tudo (Voltar/Home + mata apps pelo shell)
 *
 * Ligado/desligado pela tela de Configurações do carro (Store.navFloater / navModo).
 */
class NavFloaterService : android.app.Service() {
    private lateinit var wm: WindowManager
    private var bar: View? = null
    private var wmBar: WindowManager? = null   // v241: o WindowManager que de fato desenhou a barra
    private var lp: WindowManager.LayoutParams? = null
    private val ui = android.os.Handler(android.os.Looper.getMainLooper())

    override fun onBind(i: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        inst = this
        startForegroundSafe()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!Store.navFloater(this)) { stopSelf(); return START_NOT_STICKY }
        mostrar()
        return START_STICKY
    }

    private fun pill(txt: String, onClick: () -> Unit): TextView {
        val b = TextView(this)
        // v239: tamanho e cor personalizáveis (Configurações do carro → Botões flutuantes)
        val s = Store.navTam(this) / 100f
        val cor = Store.navCor(this)
        // texto escuro em fundo claro, branco em fundo escuro
        val claro = (Color.red(cor) * 299 + Color.green(cor) * 587 + Color.blue(cor) * 114) / 1000 > 160 && Color.alpha(cor) > 120
        b.text = txt; b.textSize = 20f * s; b.setTextColor(if (claro) Color.parseColor("#111111") else Color.WHITE)
        b.gravity = Gravity.CENTER
        val pad = (dp(10) * s).toInt(); val padH = (dp(14) * s).toInt(); b.setPadding(padH, pad, padH, pad)
        val bg = GradientDrawable(); bg.setColor(cor); bg.cornerRadius = dp(14) * s
        b.background = bg
        wireTouch(b, onClick)   // toque = clique; pressionar e segurar = arrastar a barra toda
        return b
    }

    /**
     * Toque curto executa a ação; pressionar e segurar (long-press) entra em modo arrastar e
     * reposiciona a barra inteira. Precisa estar em cada botão porque eles consomem o toque.
     */
    private fun wireTouch(v: View, onTap: () -> Unit) {
        val slop = dp(12)
        val longMs = 350L
        var downX = 0f; var downY = 0f
        var startX = 0; var startY = 0
        var dragging = false; var moved = false
        var longRun: Runnable? = null
        v.setOnTouchListener { _, ev ->
            val p = lp ?: return@setOnTouchListener false
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = ev.rawX; downY = ev.rawY; startX = p.x; startY = p.y
                    dragging = false; moved = false
                    longRun = Runnable {
                        dragging = true
                        try { v.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS) } catch (_: Throwable) {}
                    }
                    ui.postDelayed(longRun!!, longMs)
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val ddx = ev.rawX - downX; val ddy = ev.rawY - downY
                    if (!dragging && (Math.abs(ddx) > slop || Math.abs(ddy) > slop)) {
                        moved = true; longRun?.let { ui.removeCallbacks(it) }
                    }
                    if (dragging) {
                        // gravity BOTTOM|END: x cresce para a esquerda, y cresce para cima.
                        p.x = (startX - ddx).toInt().coerceAtLeast(0)
                        p.y = (startY - ddy).toInt().coerceAtLeast(0)
                        bar?.let { try { (wmBar ?: wm).updateViewLayout(it, p) } catch (_: Throwable) {} }
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    longRun?.let { ui.removeCallbacks(it) }
                    if (dragging) { Store.setNavFloaterPos(applicationContext, p.x, p.y) }
                    else if (!moved && ev.actionMasked == MotionEvent.ACTION_UP) onTap()
                    dragging = false
                    true
                }
                else -> false
            }
        }
    }

    private fun mostrar() {
        remover()
        val modo = Store.navModo(this)
        val row = LinearLayout(this); row.orientation = LinearLayout.HORIZONTAL; row.gravity = Gravity.CENTER
        fun add(v: View) { val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT); lp.leftMargin = dp(6); lp.rightMargin = dp(6); row.addView(v, lp) }
        if (modo == "close") {
            add(pill("◀") { acao(AccessibilityService.GLOBAL_ACTION_BACK) })
            add(pill("⌂") { acaoHome() })
            add(pill("✕") { fecharApps() })
        } else {
            add(pill("◀") { acao(AccessibilityService.GLOBAL_ACTION_BACK) })
            add(pill("⌂") { acaoHome() })
            add(pill("▣") { acao(AccessibilityService.GLOBAL_ACTION_RECENTS) })
        }
        val type = if (Build.VERSION.SDK_INT >= 26) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                   else @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE
        val p = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
            type, WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, PixelFormat.TRANSLUCENT)
        p.gravity = Gravity.BOTTOM or Gravity.END
        p.x = Store.navFloaterX(this); p.y = Store.navFloaterY(this)
        lp = p
        // O arrastar é tratado em cada botão (wireTouch): pressionar e segurar move a barra.
        // v241: sem a permissão de sobrepor (ou se o sistema recusar a janela), desenha a barra pela
        // ACESSIBILIDADE (TYPE_ACCESSIBILITY_OVERLAY) — não precisa da permissão de sobreposição.
        val podeSobrepor = try { android.provider.Settings.canDrawOverlays(this) } catch (_: Throwable) { true }
        fun pelaAcessibilidade(): Boolean {
            val acc = AutostartService.instance ?: return false
            if (Build.VERSION.SDK_INT < 22) return false
            return try {
                val wa = acc.getSystemService(Context.WINDOW_SERVICE) as WindowManager
                p.type = WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
                wa.addView(row, p); wmBar = wa; bar = row
                if (ocultoPeloInstalador) row.visibility = View.GONE
                VLog.add(applicationContext, "botões flutuantes pela acessibilidade (sem permissão de sobrepor)")
                true
            } catch (_: Throwable) { false }
        }
        if (!podeSobrepor && pelaAcessibilidade()) return
        try { wm.addView(row, p); wmBar = wm; bar = row; if (ocultoPeloInstalador) row.visibility = View.GONE }
        catch (_: Throwable) { if (!pelaAcessibilidade()) stopSelf() }
    }

    private fun acao(action: Int) {
        val svc = AutostartService.instance
        // v230: no Geely a acessibilidade não lê a tela (diagnóstico: pkg=?) — vai direto pelo ADB,
        // sem abrir os recentes nem arriscar clique em ícone da tela inicial.
        if (svc != null && !Store.isGeely(applicationContext)) {
            val ok = try { svc.performGlobalAction(action) } catch (_: Throwable) { false }
            // v238: registra no painel as primeiras tentativas (o "voltar" não funcionava no Jetour T2)
            diagVoltar(svc, action, ok)
            if (!ok && action == AccessibilityService.GLOBAL_ACTION_BACK) voltarPorTela(svc)
        }
        else {
            // sem acessibilidade ativa: cai pro keyevent via shell (back=4, recents=187)
            val key = if (action == AccessibilityService.GLOBAL_ACTION_RECENTS) 187 else 4
            Thread {
                val ok = try { AdbShell.run(applicationContext, "input keyevent $key", 5000).ok } catch (_: Throwable) { false }
                if (!ok) {
                    // v232 (Chery, sem shell): religa o guardião direto nas configurações (WRITE_SECURE_SETTINGS)
                    val r = try { Autocura.ligarGuardiaoSemShell(applicationContext) } catch (_: Throwable) { "erro" }
                    android.os.Handler(android.os.Looper.getMainLooper()).post {
                        try {
                            android.widget.Toast.makeText(applicationContext,
                                if (r == "ok") "Ligando o guardião… toque de novo em 2 s"
                                else "Voltar precisa do guardião (acessibilidade). Faça a preparação pelo cabo.",
                                android.widget.Toast.LENGTH_SHORT).show()
                        } catch (_: Throwable) {}
                    }
                }
            }.start()
        }
    }

    @Volatile private var diagN = 0
    private fun diagVoltar(svc: AutostartService, action: Int, ok: Boolean) {
        if (diagN >= 3) return
        diagN++
        Thread {
            try {
                Thread.sleep(700)
                val ativa = try { svc.rootInActiveWindow?.packageName?.toString() } catch (_: Throwable) { null }
                val janelas = try {
                    if (Build.VERSION.SDK_INT >= 30) {
                        val sa = svc.windowsOnAllDisplays; val sb = StringBuilder()
                        for (k in 0 until sa.size()) for (w in sa.valueAt(k)) sb.append("d${sa.keyAt(k)}:${w.root?.packageName ?: "?"}${if (w.isFocused) "*" else ""}${if (w.isActive) "a" else ""} ")
                        sb.toString().trim()
                    } else svc.windows.joinToString(" ") { "${it.root?.packageName ?: "?"}${if (it.isFocused) "*" else ""}" }
                } catch (t: Throwable) { "erro ${t.javaClass.simpleName}" }
                val nome = when (action) { AccessibilityService.GLOBAL_ACTION_BACK -> "voltar"; AccessibilityService.GLOBAL_ACTION_RECENTS -> "recentes"; else -> "ação $action" }
                CrashReport.teste(applicationContext, "Botão flutuante: $nome", ok,
                    "performGlobalAction=$ok · app na frente=${AutostartService.ultimaTelaApp} · janela ativa=$ativa · janelas: $janelas")
            } catch (_: Throwable) {}
        }.start()
    }

    /** v238: se o sistema recusar o "voltar" global, procura na tela do app um botão de voltar/fechar e toca nele. */
    private fun voltarPorTela(svc: AutostartService) {
        Thread {
            try {
                val root = svc.rootInActiveWindow ?: return@Thread
                val q = ArrayDeque<android.view.accessibility.AccessibilityNodeInfo>(); q.add(root); var n = 0
                while (q.isNotEmpty() && n < 3000) {
                    val x = q.removeFirst(); n++
                    val d = (x.contentDescription?.toString() ?: "").lowercase()
                    val id = (x.viewIdResourceName ?: "").lowercase()
                    if (d in setOf("navigate up", "voltar", "back", "navegar para cima", "subir um nível") || id.endsWith(":id/up") || id.endsWith("/home") && d.isNotEmpty()) {
                        if (x.isClickable && x.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK)) return@Thread
                    }
                    for (i in 0 until x.childCount) x.getChild(i)?.let { q.add(it) }
                }
            } catch (_: Throwable) {}
        }.start()
    }

    private fun acaoHome() {
        try {
            startActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: Throwable) {
            val svc = AutostartService.instance
            if (svc != null) try { svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME) } catch (_: Throwable) {}
        }
    }

    /**
     * Fecha os apps abertos de verdade. Volta pra Home e então:
     *  1) DENTRO do app (sem ADB — funciona no Chery): killBackgroundProcesses em cada app de terceiros.
     *     Depois da Home o app que estava aberto vira 2º plano e é encerrado. Permissão normal
     *     KILL_BACKGROUND_PROCESSES; não precisa de Device Owner.
     *  2) Reforço via shell quando houver ADB-TCP: force-stop dos apps de terceiros nos recentes.
     * Nunca mexe no nosso pacote, no launcher nem no sistema.
     */
    private fun fecharApps() {
        // 1) Acessibilidade (sem ADB): abre recentes e clica no "limpar tudo" — caminho p/ Chery.
        val svc = AutostartService.instance
        // v238: Chery/Jetour (DesaySV) não tem tela de recentes com "limpar tudo" — fecha como Device Owner.
        if (DesayBus.isDesay()) { fecharComoDono(); return }
        if (svc != null) {
            svc.fecharTudoAcess { ok -> if (!ok) fecharAppsFallback() }
            return
        }
        fecharAppsFallback()
    }

    /**
     * v239: fecha sem ADB (Chery): volta pra Home e encerra em segundo plano os apps de terceiros abertos.
     * NÃO usa mais "esconder e devolver" (v238): esconder um app faz o Android apagar as permissões
     * especiais dele (instalar apps, todos os arquivos, sobrepor) — e sem shell no Chery não dá para devolver.
     */
    private fun fecharComoDono() {
        acaoHome()
        Thread {
            try { Thread.sleep(700) } catch (_: Throwable) {}
            val teclados = try { (getSystemService(Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager).inputMethodList.map { it.packageName }.toSet() } catch (_: Throwable) { emptySet<String>() }
            val lista = synchronized(AutostartService.abertos) { AutostartService.abertos.toList() }.filter { it != packageName && it !in teclados }
            // v240: para quem está tocando (YouTube, Spotify…) — o serviço de música não morre sem shell
            val parados = try { ClusterMusica.pararMidia(applicationContext, lista) } catch (_: Throwable) { emptyList<String>() }
            if (parados.isNotEmpty()) try { Thread.sleep(1200) } catch (_: Throwable) {}   // o app sai do primeiro plano ao parar
            val am = getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager
            val todos = (lista + parados).distinct()
            for (rodada in 1..2) {   // 2 rodadas: o app que acabou de sair da frente demora um pouco a virar 2º plano
                for (p in todos) try { am.killBackgroundProcesses(p) } catch (_: Throwable) {}
                try { Thread.sleep(800) } catch (_: Throwable) {}
            }
            // v240: o YouTube (e o YouTube Music) não larga a música nem pausado. Só para ESTES, usa o
            // "esconder e devolver" do Device Owner (encerra de verdade). Ele perde só o "sobrepor telas"
            // (que ele não precisa); nos outros apps isso apagaria "instalar apps"/"arquivos", então não usa.
            val youtube = todos.filter { it in YOUTUBES }
            var escondeu = 0
            if (youtube.isNotEmpty()) try {
                val dpm = getSystemService(Context.DEVICE_POLICY_SERVICE) as android.app.admin.DevicePolicyManager
                val ad = android.content.ComponentName(this, CatalogAdminReceiver::class.java)
                if (dpm.isDeviceOwnerApp(packageName)) for (p in youtube) {
                    try { if (dpm.setApplicationHidden(ad, p, true)) { escondeu++; Thread.sleep(300) } } catch (_: Throwable) {}
                    for (t in 1..3) try { if (!dpm.isApplicationHidden(ad, p) || dpm.setApplicationHidden(ad, p, false)) break } catch (_: Throwable) { Thread.sleep(200) }
                }
            } catch (_: Throwable) {}
            AutostartService.abertos.clear()
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                try { android.widget.Toast.makeText(applicationContext, if (todos.isNotEmpty()) "Fechei ${todos.size} app(s)" + (if (parados.isNotEmpty()) " e parei a música" else "") else "Nenhum app aberto para fechar", android.widget.Toast.LENGTH_SHORT).show() } catch (_: Throwable) {}
            }
            try { CrashReport.teste(applicationContext, "Botão flutuante: fechar tudo", true, "encerrados em 2º plano: ${todos.joinToString(",")} · música parada: ${parados.joinToString(",").ifEmpty { "nenhuma" }} · youtube encerrado: $escondeu") } catch (_: Throwable) {}
        }.start()
    }

    private fun fecharAppsFallback() {
        acaoHome()
        Thread {
            try { Thread.sleep(500) } catch (_: Throwable) {}  // deixa o app aberto cair pra 2º plano
            // 1) caminho in-process (Chery e qualquer carro)
            try {
                val am = getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager
                val me = packageName
                for (pi in packageManager.getInstalledPackages(0)) {
                    val ai = pi.applicationInfo ?: continue
                    val sys = (ai.flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM) != 0
                    val upd = (ai.flags and android.content.pm.ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0
                    val p = pi.packageName
                    if (p == me || (sys && !upd)) continue   // pula o sistema (não atualizado) e nós mesmos
                    try { am.killBackgroundProcesses(p) } catch (_: Throwable) {}
                }
            } catch (_: Throwable) {}
            // 2) reforço via shell (carros com ADB-TCP): force-stop dos recentes
            val cmd = "me=$packageName\n" +
                "tp=\$(pm list packages -3 2>/dev/null | sed 's/package://' | tr '\\n' ' ')\n" +   // v230: lista em UMA linha (antes nada casava)
                "rec=\$( (dumpsys activity recents 2>/dev/null; dumpsys activity activities 2>/dev/null) | grep -oE 'cmp=[A-Za-z0-9._]+/' | sed 's/cmp=//;s#/##' | sort -u)\n" +
                "for p in \$rec; do\n" +
                "  case \" \$tp \" in *\" \$p \"*) if [ \"\$p\" != \"\$me\" ]; then am force-stop \"\$p\"; fi;; esac\n" +
                "done\n" +
                "am kill-all 2>/dev/null\n" +
                "echo UBYD_OK"
            try { AdbShell.run(applicationContext, cmd, 12000) } catch (_: Throwable) {}
        }.start()
    }

    private fun remover() {
        val b = bar ?: return; bar = null
        try { (wmBar ?: wm).removeView(b) } catch (_: Throwable) {}
        wmBar = null
    }

    override fun onDestroy() { if (inst === this) inst = null; remover(); super.onDestroy() }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun startForegroundSafe() {
        try {
            val ch = "ubyd_nav"
            if (Build.VERSION.SDK_INT >= 26) {
                val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                nm.createNotificationChannel(NotificationChannel(ch, "Botões flutuantes", NotificationManager.IMPORTANCE_MIN))
            }
            val n: Notification = (if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, ch) else @Suppress("DEPRECATION") Notification.Builder(this))
                .setContentTitle("Botões de navegação").setSmallIcon(R.mipmap.ic_launcher).build()
            if (Build.VERSION.SDK_INT >= 34) startForeground(47, n, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            else startForeground(47, n)
        } catch (_: Exception) {}
    }

    companion object {
        /** v240: apps que o "fechar tudo" pode esconder e devolver (não dependem de permissões especiais). */
        val YOUTUBES = setOf("app.revanced.android.youtube", "com.google.android.youtube", "app.rvx.android.youtube",
            "com.google.android.apps.youtube.music", "app.revanced.android.apps.youtube.music", "app.rvx.android.apps.youtube.music")
        @Volatile private var inst: NavFloaterService? = null
        @Volatile private var ocultoPeloInstalador = false
        /**
         * v239: o instalador do Android ignora o toque em "Instalar" quando há uma janela flutuante por cima
         * (proteção contra clique disfarçado) — só o "Cancelar" funcionava. Some com a barra enquanto o
         * instalador estiver na frente e volta depois.
         */
        fun instaladorNaFrente(sim: Boolean) {
            if (sim == ocultoPeloInstalador) return
            ocultoPeloInstalador = sim
            val s = inst ?: return
            android.os.Handler(android.os.Looper.getMainLooper()).post { try { s.bar?.visibility = if (sim) View.GONE else View.VISIBLE } catch (_: Throwable) {} }
        }
        fun aplicar(ctx: Context) {
            val i = Intent(ctx, NavFloaterService::class.java)
            if (Store.navFloater(ctx)) { try { if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i) } catch (_: Throwable) {} }
            else { try { ctx.stopService(i) } catch (_: Throwable) {} }
        }
    }
}
