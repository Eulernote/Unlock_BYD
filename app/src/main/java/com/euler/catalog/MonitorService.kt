package com.euler.catalog

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Câmeras ao vivo (v60): mantém o carro conectado ao hub do servidor (/ws/car) enquanto o
 * monitoramento estiver liberado no painel. A câmera SÓ liga quando um celular vinculado pede
 * (mensagem 'start') e desliga quando ele sai. Conexão parada é leve (um "ping" a cada 50 s).
 */
class MonitorService : Service() {

    companion object {
        private const val TAG = "MonitorService"
        @Volatile var connected = false; private set
        @Volatile private var googleBootFeito = false   // rebind do guardião + equalizador, 1x por processo (Google)

        /** Chamado a cada /api/register: liga ou desliga conforme o painel. */
        fun sync(ctx: Context, on: Boolean) {
            val app = ctx.applicationContext
            val prefs = app.getSharedPreferences("monitor", Context.MODE_PRIVATE)
            val was = prefs.getBoolean("on", false)
            if (was != on) prefs.edit().putBoolean("on", on).apply()
            try {
                val i = Intent(app, MonitorService::class.java)
                if (on) { if (Build.VERSION.SDK_INT >= 26) app.startForegroundService(i) else app.startService(i) }
                else if (was) app.stopService(i)
            } catch (e: Exception) { Log.w(TAG, "sync: ${e.message}") }
        }
        fun enabled(ctx: Context) = ctx.applicationContext.getSharedPreferences("monitor", Context.MODE_PRIVATE).getBoolean("on", false)

        // ---- v227: BATIMENTO REAL do serviço ----
        // Caso visto no Dolphin Mini (15/12): a ROM matou o processo, ele renasceu pela acessibilidade,
        // mas o Android deixou o MonitorService "pendente" (dumpsys: app=null) para sempre. Como o sistema
        // acha que o serviço existe, startForegroundService não faz nada — nem alarme, nem job, nem abrir
        // o app religavam; o carro ficou 4 h offline. Agora medimos se o serviço RODA (batimento a cada
        // 20 s, em uptime — não conta o tempo com a central dormindo) e não só se ele "existe".
        @Volatile var lastBeat = 0L; private set
        private val procStart = android.os.SystemClock.uptimeMillis()
        fun beat() { lastBeat = android.os.SystemClock.uptimeMillis() }

        /** Segundos sem batimento (0 = ok). Dá 90 s de tolerância para o serviço subir num processo novo. */
        fun paradoHa(ctx: Context): Long {
            if (!enabled(ctx)) return 0L
            val now = android.os.SystemClock.uptimeMillis()
            val ref = if (lastBeat > 0L) lastBeat else procStart
            val gap = now - ref
            return if (gap > 90_000L) gap / 1000 else 0L
        }

        /** Passo 1 (sem matar nada): derruba o registro pendente/órfão e cria o serviço de novo. */
        fun destravar(ctx: Context, motivo: String) {
            val app = ctx.applicationContext
            VLog.add(app, "batimento parado (${paradoHa(app)} s) → recriando serviço · $motivo")
            try { app.stopService(Intent(app, MonitorService::class.java)) } catch (_: Throwable) {}
            Handler(Looper.getMainLooper()).postDelayed({ sync(app, true) }, 1500)
        }

        /** Passo 2 (último recurso): agenda a volta e reinicia o próprio processo — o novo processo
         *  esvazia a fila de serviços pendentes do Android. No máximo 1x a cada 10 min. */
        fun reiniciarProcesso(ctx: Context, motivo: String): Boolean {
            val app = ctx.applicationContext
            val pr = app.getSharedPreferences("monitor", Context.MODE_PRIVATE)
            val agora = System.currentTimeMillis()
            if (agora - pr.getLong("killAt", 0L) < 10 * 60_000L) return false
            pr.edit().putLong("killAt", agora).commit()
            VLog.add(app, "batimento parado (${paradoHa(app)} s) → reiniciei o processo · $motivo")
            try {
                val am = app.getSystemService(Context.ALARM_SERVICE) as android.app.AlarmManager
                val i = Intent(app, MonitorService::class.java)
                val fl = PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 23) PendingIntent.FLAG_IMMUTABLE else 0)
                val pi = if (Build.VERSION.SDK_INT >= 26) PendingIntent.getForegroundService(app, 72, i, fl) else PendingIntent.getService(app, 72, i, fl)
                val at = System.currentTimeMillis() + 3_000L
                if (Build.VERSION.SDK_INT >= 23) am.setExactAndAllowWhileIdle(android.app.AlarmManager.RTC_WAKEUP, at, pi)
                else am.setExact(android.app.AlarmManager.RTC_WAKEUP, at, pi)
            } catch (_: Throwable) {}
            android.os.Process.killProcess(android.os.Process.myPid())
            return true
        }
    }

    private val ui = Handler(Looper.getMainLooper())
    // pingInterval: se a rede trocar/cair e o servidor não responder ao ping, o OkHttp derruba a conexão e reconectamos.
    private val http = OkHttpClient.Builder().readTimeout(0, TimeUnit.MILLISECONDS).connectTimeout(15, TimeUnit.SECONDS).pingInterval(20, TimeUnit.SECONDS).build()
    private var netCb: android.net.ConnectivityManager.NetworkCallback? = null
    @Volatile private var lastPong = 0L
    @Volatile private var lastGrant = 0L
    @Volatile private var lastAc = ""
    // Estado do ar (liga/desliga, temperatura, velocidade): lido a cada 5 s e enviado ao painel só quando muda.
    private val acTick = object : Runnable {
        override fun run() {
            Thread {
                try {
                    val a = CarCtl.acState(applicationContext)
                    if (a != null) {
                        val sig = a.optBoolean("on").toString() + "/" + a.optInt("temp", -1) + "/" + a.optInt("fan", -1)
                        if (sig != lastAc) { lastAc = sig; ws?.send(a.toString()) }
                    }
                } catch (_: Exception) {}
            }.start()
            if (running) ui.postDelayed(this, 5_000)
        }
    }
    private var wakeLock: android.os.PowerManager.WakeLock? = null
    private var wifiLock: android.net.wifi.WifiManager.WifiLock? = null
    @Volatile private var teleRelatado = false
    private val socHist = ArrayDeque<Pair<Long, Double>>()   // v228: % dos últimos 20 min (carregando)
    @Volatile private var teleLastSoc = -1.0   // v181: p/ inferir carga pela subida do soc
    private var beat = 0
    private var scrRx: android.content.BroadcastReceiver? = null
    private var pkgRx: android.content.BroadcastReceiver? = null
    private fun netName(): String = try {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
        val n = cm.activeNetwork; val c = n?.let { cm.getNetworkCapabilities(it) }
        when { c == null -> "nenhuma"; c.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"; c.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR) -> "dados"; c.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN) -> "vpn"; else -> "outra" }
    } catch (_: Exception) { "?" }

    /** true se há alguma rede ativa com internet. Usado pela vigia de reconexão. */
    private fun temRede(): Boolean = try {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
        val c = cm.activeNetwork?.let { cm.getNetworkCapabilities(it) }
        c != null && c.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
    } catch (_: Exception) { true } // na dúvida, tenta reconectar

    /** Vigia (v81, método do Electro): a cada 20 s pede ao módulo de energia para não desligar a multimídia. */
    private val wakeTick = object : Runnable {
        override fun run() {
            if (!running) return
            beat()
            if (Vigia.armed(applicationContext)) {
                try { if (wakeLock?.isHeld != true) wakeLock?.acquire() } catch (_: Exception) {}
                try { if (wifiLock?.isHeld != true) wifiLock?.acquire() } catch (_: Exception) {}
                // v229: o Geely não tem a classe de energia da BYD (só gerava "ClassNotFound" no registro).
                if (!Store.isGeely(applicationContext)) Thread {
                    val r = try { CarCtl.local(applicationContext, "wake") } catch (e: Exception) { "erro ${e.message}" }
                    if (r.substringBefore(" ·") != Vigia.wakeLast.substringBefore(" ·")) VLog.add(applicationContext, "wake: $r")
                    Vigia.wakeLast = r; Vigia.wakeOk = r.startsWith("wakeUpMcu()=")
                }.start()
                if (++beat % 3 == 0) VLog.add(applicationContext, "vivo · rede=${netName()} · hub=" + (if (connected) "ok" else "fora"))
            } else {
                Vigia.wakeOk = false
                try { if (wakeLock?.isHeld == true) wakeLock?.release() } catch (_: Exception) {}
                try { if (wifiLock?.isHeld == true) wifiLock?.release() } catch (_: Exception) {}
            }
            ui.postDelayed(this, 20_000)
        }
    }
    private var ws: WebSocket? = null
    private var backoff = 5_000L
    private var running = false

    override fun onBind(intent: Intent?): IBinder? = null

    // v189: gravação com o carro ligado — enquanto o serviço está vivo (carro ligado), honra a flag do cliente.
    private fun aplicaGravacao() {
        try {
            val c = applicationContext
            val on = Store.recOn(c)
            // v234: carro desligado + sentinela ligado = vigia por movimento (no lugar da gravação contínua).
            // Respeita o corte do modo guardião (12V baixa / bateria < 5%).
            val sent = Store.carroDesligado(c) && Store.sentOn(c) && Vigia.armed(c)
            val quer = on || sent
            RecCam.aoMovimento = { hora -> try { ws?.send(JSONObject().put("t", "sentinela").put("hora", hora).toString()) } catch (_: Throwable) {} }
            if (RecCam.isRunning() && quer && RecCam.sentinela != sent) {      // trocou ligado ↔ sentinela
                RecordingService.desligar(c); ui.postDelayed({ try { aplicaGravacao() } catch (_: Throwable) {} }, 4000); return
            }
            // v233: depois de uma falha (câmera sem imagem), só tenta de novo em 10 min — antes era a cada ciclo
            if (quer && !RecCam.isRunning() && !LiveCam.geelyEmUso() && RecCam.podeTentar(c)) RecordingService.ligar(c, sent)
            else if (!quer && RecCam.isRunning()) RecordingService.desligar(c)
        } catch (_: Throwable) {}
    }
    /** Google: libera o equalizador pra rodar/boot e o abre uma vez (pisca e volta pra home). */
    private fun abreEqualizadorGoogle(ctx: Context) {
        val pkg = "com.jazibkhan.equalizer"
        val li = try { ctx.packageManager.getLaunchIntentForPackage(pkg) } catch (_: Throwable) { null } ?: return
        val comp = li.component?.let { "${it.packageName}/${it.className}" } ?: return
        try { AdbShell.enableAutostartFor(ctx, listOf(pkg)) } catch (_: Throwable) {}   // appops/deviceidle/whitelist
        val u = Platform.androidUserId(); val us = if (u != 0) " --user $u" else ""
        try {
            AdbShell.run(ctx,
                "am start$us -n $comp 2>&1 | head -1; sleep 2; " +
                "am start -a android.intent.action.MAIN -c android.intent.category.HOME 2>&1 | head -1; echo UBYD_OK", 15000)
            try { CrashReport.send(ctx, "info", "EQUALIZADOR (Google) — liberado e aberto 1x no boot.") } catch (_: Throwable) {}
        } catch (_: Throwable) {}
    }

    private val gravTick = object : Runnable {
        override fun run() {
            try { aplicaGravacao() } catch (_: Throwable) {}
            if (running) ui.postDelayed(this, 60_000)
        }
    }

    override fun onCreate() {
        super.onCreate()
        startForegroundSafe()
        running = true
        beat()
        try { ModoRevisao.curarIcone(this) } catch (_: Throwable) {}
        // v241: reserva da acessibilidade (acesso ao uso) e "liberar todas as permissões" 1x por versão
        try { AppNaTela.iniciar(this) } catch (_: Throwable) {}
        try { PortaCarga.iniciar(this) } catch (_: Throwable) {}   // v246: sensor da tampa (BYD)
        try { TampaAviso.iniciar(this) } catch (_: Throwable) {}   // v246: ao engatar D/R confere a tampa (sensor + câmera)
        try { LiberarTudo.automatico(this) } catch (_: Throwable) {}
        try { val app = applicationContext; Thread { try { Thread.sleep(40_000); VLog.add(app, PortaMalas.descobrir(app)) } catch (_: Throwable) {} }.start() } catch (_: Throwable) {}
        try {
            // v181: nos BYD simples a BYD zera o início automático ao atualizar/reexibir; re-garante o
            // do próprio app em silêncio (no máx. 1x/30min), sem abrir tela. No Google não precisa.
            if (Store.autostartAllowed(applicationContext)) {
                val pfa = getSharedPreferences("monitor", Context.MODE_PRIVATE)
                if (System.currentTimeMillis() - pfa.getLong("as_reapply", 0L) > 30 * 60_000L) {
                    pfa.edit().putLong("as_reapply", System.currentTimeMillis()).apply()
                    Thread { try { AdbShell.enableAutostartFor(applicationContext, listOf(packageName, "app.revanced.android.gms", "com.jazibkhan.equalizer")) } catch (_: Throwable) {} }.start()
                }
            }
        } catch (_: Throwable) {}
        // v206: coisas do boot no Google, 1x por processo, em thread (não trava a inicialização):
        //  1) REBIND do guardião de acessibilidade — depois de um REBOOT o Android às vezes não
        //     reconecta o AutostartService sozinho no Google e aí NADA abre em freeform; o rebind
        //     (tira e recoloca na lista) força a reconexão. É o único ponto fora do próprio
        //     AutostartService que consegue religá-lo.
        //  2) EQUALIZADOR — libera (appops/deviceidle) e abre 1x (pisca e volta pra home). Depois do
        //     rebind e com uma folga, pra não disputar o shell.
        try {
            if (!googleBootFeito && Store.isGoogle(applicationContext)) {
                googleBootFeito = true
                Thread {
                    try { AdbShell.rebindAccessibilityService(applicationContext) } catch (_: Throwable) {}
                    try { Thread.sleep(3000) } catch (_: Throwable) {}
                    try { abreEqualizadorGoogle(applicationContext) } catch (_: Throwable) {}
                }.start()
            }
        } catch (_: Throwable) {}
        // v212: religa os overlays/assistências conforme as configs (sobrevivem a reboot) e,
        // nos carros android.car, aplica o keep-alive anti-acúmulo (item 7).
        try {
            NavFloaterService.aplicar(applicationContext)
            DoorWatcher.aplicar(applicationContext)
            if (Store.isAndroidCar(applicationContext)) Thread {
                try { AdbShell.run(applicationContext, "settings put global persist.launcher.app_monitor_disabled 1 2>/dev/null; setprop persist.launcher.app_monitor_disabled 1 2>/dev/null; echo ok", 8000) } catch (_: Throwable) {}
            }.start()
        } catch (_: Throwable) {}
        VLog.add(this, "serviço iniciado (v${try { packageManager.getPackageInfo(packageName, 0).versionCode } catch (_: Exception) { 0 }}) · rede=${netName()}")
        try {
            val rx = object : android.content.BroadcastReceiver() {
                override fun onReceive(c: Context, i: Intent) {
                    val a = i.action ?: "?"
                    VLog.add(c, "sistema: " + a.substringAfterLast('.') + " · rede=${netName()}")
                    // histórico por ignição (modo "acc"): ACC_ON abre o percurso, ACC_OFF/desligar fecha.
                    try {
                        if (a.endsWith("ACC_ON")) { Store.setAccOn(c.applicationContext, true); Thread { try { Trips.onAcc(c.applicationContext, true) } catch (_: Throwable) {} }.start() }
                        else if (a.endsWith("ACC_OFF") || a == Intent.ACTION_SHUTDOWN) { Store.setAccOn(c.applicationContext, false); Thread { try { Trips.onAcc(c.applicationContext, false) } catch (_: Throwable) {} }.start() }
                    } catch (_: Throwable) {}
                    // v241: ligou/desligou o carro ou a tela → reavalia na hora gravação × sentinela (antes esperava até 60 s)
                    if (a.endsWith("ACC_ON") || a.endsWith("ACC_OFF") || a == Intent.ACTION_SCREEN_ON || a == Intent.ACTION_SCREEN_OFF)
                        ui.postDelayed({ try { aplicaGravacao() } catch (_: Throwable) {} }, 2500)
                }
            }
            val f = android.content.IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF); addAction(Intent.ACTION_SCREEN_ON); addAction(Intent.ACTION_SHUTDOWN)
                addAction("android.intent.action.ACC_OFF"); addAction("android.intent.action.ACC_ON")
                addAction("com.byd.action.ACC_OFF"); addAction("com.byd.action.ACC_ON"); addAction("android.intent.action.ACTION_ACC_OFF"); addAction("android.intent.action.ACTION_ACC_ON")
            }
            registerReceiver(rx, f); scrRx = rx
            // v241: app desinstalado de verdade → tira dos outros usuários e apaga as pastas que sobraram
            val prx = object : android.content.BroadcastReceiver() {
                override fun onReceive(c: Context, i: Intent) { try { Limpeza.aoRemover(c, i) } catch (_: Throwable) {} }
            }
            val pf = android.content.IntentFilter().apply { addAction(Intent.ACTION_PACKAGE_REMOVED); addAction(Intent.ACTION_PACKAGE_FULLY_REMOVED); addDataScheme("package") }
            try { registerReceiver(prx, pf); pkgRx = prx } catch (_: Throwable) {}
        } catch (_: Exception) {}
        connect()
        ui.postDelayed(pinger, 30_000)
        ui.postDelayed(checkTick, 25_000)
        ui.postDelayed(teleTick, 5_000)
        ui.postDelayed(posTick, 22_000)
        try {
            wakeLock = (getSystemService(Context.POWER_SERVICE) as android.os.PowerManager).newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "UnlockBYD:vigia").apply { setReferenceCounted(false) }
            if (wakeLock?.isHeld != true) wakeLock?.acquire()
        } catch (_: Exception) {}
        // v224: WifiLock — mantém o WiFi 100% ativo em 2º plano/tela apagada (como o Electro).
        // Sem ele, o WiFi entra em economia quando o app sai da frente e o websocket morre → carro
        // "offline até abrir o app". Mantido enquanto o serviço roda; solto no onDestroy.
        try {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as android.net.wifi.WifiManager
            @Suppress("DEPRECATION")
            wifiLock = wm.createWifiLock(android.net.wifi.WifiManager.WIFI_MODE_FULL_HIGH_PERF, "UnlockBYD:wifi").apply { setReferenceCounted(false) }
            if (wifiLock?.isHeld != true) wifiLock?.acquire()
        } catch (_: Exception) {}
        ui.postDelayed(wakeTick, 8_000)
        ui.postDelayed(acTick, 6_000)
        try { aplicaGravacao() } catch (_: Throwable) {}
        ui.postDelayed(gravTick, 12_000)
        // As permissões de leitura da BYD podem precisar ser concedidas (best-effort, pelo ADB do carro).
        Thread {
            // v131: o app caiu da última vez? Manda o relatório (etapa + pilha) para o painel.
            try { CrashReport.flush(applicationContext) } catch (_: Throwable) {}
            try { KeepAliveJob.schedule(applicationContext) } catch (_: Throwable) {}
            // v131: mata processos de diagnóstico de mic de versões antigas que podem ter ficado presos com o mic.
            try { MicHub.limparSobras(applicationContext) } catch (_: Throwable) {}
            // v134: garante a permissão de localização (posição ao vivo). Device Owner concede sem pop-up.
            try { LivePos.garantirPermissao(applicationContext) } catch (_: Throwable) {}
            // v14.10: autocura de localização do SISTEMA (uma vez por versão). Conserta carros onde a
            // localização ficou indisponível para todos os apps após o provisionamento.
            try { LocFix.autocuraSeNecessario(applicationContext) } catch (_: Throwable) {}
            // v14.15: histórico de deslocamentos — fecha percurso velho pendurado (power-off) e reenvia o buffer.
            try { Trips.aoIniciar(applicationContext) } catch (_: Throwable) {}
            // v134: Hey Up sempre ligado — assim que tiver microfone, responde sozinho ao "Hey Up".
            try { com.euler.catalog.assistant.HeyUp.ligar(applicationContext) } catch (_: Throwable) {}
            val lib = try { BydUnlock.apply(applicationContext) } catch (t: Throwable) { "falhou: ${t.message}" }
            var guard = "?"
            try { val g = AdbShell.startGuard(applicationContext); guard = if (g.output.contains("UBYD_OK")) "ativo" else "falhou ${g.reason}"; VLog.add(applicationContext, "guardião: $guard") } catch (t: Throwable) { guard = "falhou ${t.message}" }
            // v133: relatório de início — identidade do app, liberações da BYD (app e shell) e guardião.
            try {
                val ident = CrashReport.identidade(applicationContext)
                // v135: o que importa para "serviço iniciado" é a identidade do app e o guardião. As
                // liberações de ACC/cache da BYD podem falhar (SecurityException) e o app funciona igual,
                // então não marcam mais ❌ — ficam só no detalhe para análise.
                CrashReport.teste(applicationContext, "Serviço iniciado (v${try { packageManager.getPackageInfo(packageName, 0).versionCode } catch (_: Exception) { 0 }})",
                    // v232: no Chery (sem ADB local) o vigia do shell não existe — vale o guardião de acessibilidade
                    ident.contains("(OK)") && (guard == "ativo" || ((Store.isChery(applicationContext) || DesayBus.isDesay()) && Autocura.guardiaoLigadoNasConfig(applicationContext))),
                    "$ident\nguardião (shell): $guard · guardião (acessibilidade): ${if (AutostartService.instance != null) "conectado" else if (Autocura.guardiaoLigadoNasConfig(applicationContext)) "ligado, aguardando" else "DESLIGADO"} · rede: ${netName()}\n\nLiberações da BYD:\n$lib")
            } catch (_: Throwable) {}
            try {
                val pkg = packageName
                AdbShell.run(applicationContext, CarCtl.PERMS
                    .joinToString("; ") { "pm grant $pkg android.permission.$it 2>/dev/null" } + "; echo ok", 15000)
            } catch (_: Exception) {}
        }.start()
        // Trocou de rede (Wi-Fi ↔ 4G ↔ VPN)? A conexão antiga morre em silêncio: reconecta na hora.
        try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
            val cb = object : android.net.ConnectivityManager.NetworkCallback() {
                private var first = true
                override fun onLost(network: android.net.Network) { VLog.add(applicationContext, "rede perdida") }
                override fun onAvailable(network: android.net.Network) {
                    VLog.add(applicationContext, "rede disponível: ${netName()}")
                    if (first) { first = false; return }
                    ui.post { reconnectNow("rede mudou") }
                }
            }
            if (Build.VERSION.SDK_INT >= 24) cm.registerDefaultNetworkCallback(cb)
            netCb = cb
        } catch (e: Exception) { Log.w(TAG, "netcb: ${e.message}") }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // v181: ao ACORDAR (alarme/job/guardião), o socket pode estar "morto" (o servidor já derrubou,
        // mas o cliente não sabe). Se não houve "pong" há mais de 60 s, força reconectar — é o que
        // mantinha o carro "offline" até abrir o app.
        val parado = ws != null && lastPong > 0L && System.currentTimeMillis() - lastPong > 60_000L
        if (ws == null) connect() else if (parado) reconnectNow("acordou com a conexão parada")
        // Reforça o guardião (só sobe se estiver morto) e re-arma o alarme de resgate.
        try { Thread { AdbShell.ensureGuard(applicationContext) }.start() } catch (_: Throwable) {}
        agendarRestart(120_000L)
        return START_STICKY
    }

    /** Religa o serviço se a central matar o app enquanto ele NÃO está em primeiro plano/aberto.
     *  Fica sempre ~2 min à frente; o pinger (30 s) o empurra, então só dispara se o serviço morrer.
     *  É a rede que fecha a janela de 15 min do job quando a ROM mata o processo (sem force-stop). */
    private fun agendarRestart(delayMs: Long) {
        try {
            val am = getSystemService(Context.ALARM_SERVICE) as android.app.AlarmManager
            val i = Intent(this, MonitorService::class.java)
            val fl = PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 23) PendingIntent.FLAG_IMMUTABLE else 0)
            val pi = if (Build.VERSION.SDK_INT >= 26) PendingIntent.getForegroundService(this, 71, i, fl)
                     else PendingIntent.getService(this, 71, i, fl)
            val at = System.currentTimeMillis() + delayMs
            if (Build.VERSION.SDK_INT >= 23) am.setExactAndAllowWhileIdle(android.app.AlarmManager.RTC_WAKEUP, at, pi)
            else am.setExact(android.app.AlarmManager.RTC_WAKEUP, at, pi)
        } catch (_: Throwable) {}
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Algumas ROMs BYD encerram o serviço em primeiro plano quando a "tarefa" do app é fechada.
        // Religa já (alarme em 2 s) e reforça o guardião — assim o carro não cai para offline.
        try { agendarRestart(2_000L) } catch (_: Throwable) {}
        try { Thread { AdbShell.ensureGuard(applicationContext) }.start() } catch (_: Throwable) {}
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        running = false
        VLog.add(this, "serviço encerrado")
        try { scrRx?.let { unregisterReceiver(it) } } catch (_: Exception) {}
        try { pkgRx?.let { unregisterReceiver(it) } } catch (_: Exception) {}
        try { AppNaTela.parar() } catch (_: Exception) {}
        try { PortaCarga.parar() } catch (_: Exception) {}
        try { TampaAviso.parar() } catch (_: Exception) {}
        ui.removeCallbacksAndMessages(null)
        try { if (wakeLock?.isHeld == true) wakeLock?.release() } catch (_: Exception) {}
        try { if (wifiLock?.isHeld == true) wifiLock?.release() } catch (_: Exception) {}
        try { netCb?.let { (getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager).unregisterNetworkCallback(it) } } catch (_: Exception) {}
        try { ws?.close(1000, "off") } catch (_: Exception) {}
        ws = null; connected = false
        LiveCam.stopAll()
        // Monitoramento desligado no painel: solta a multimídia para ela dormir normalmente.
        val app = applicationContext
        Thread { try { Vigia.release(app, "monitoramento desligado") } catch (_: Exception) {} }.start()
        if (!enabled(app)) Thread { try { AdbShell.stopGuard(app) } catch (_: Exception) {} }.start()
        super.onDestroy()
    }

    /** Telemetria da bateria a cada 2 min (vai pro gráfico do painel e do app do cliente). */
    private val teleTick = object : Runnable {
        override fun run() {
            Thread {
                try {
                    var t = Telemetry.read(applicationContext)
                    // Sem leitura? Provavelmente falta permissão da BYD: concede pelo ADB (no máximo a cada 30 min) e lê de novo.
                    if (!t.has("soc") && !t.has("v12") && System.currentTimeMillis() - lastGrant > 30 * 60_000L) {
                        lastGrant = System.currentTimeMillis()
                        AdbShell.run(applicationContext, CarCtl.PERMS.joinToString("; ") { "pm grant $packageName android.permission.$it 2>/dev/null" } + "; echo ok", 20000)
                        t = Telemetry.read(applicationContext)
                    }
                    if (!teleRelatado) {
                        teleRelatado = true
                        CrashReport.teste(applicationContext, "Leitura da bateria (telemetria)", t.has("soc") || t.has("v12"), t.toString().take(800))
                    }
                    val vig = try { Vigia.tick(applicationContext, t) } catch (e: Exception) { "erro" }
                    t.put("vig", vig)
                    // v134: posição do veículo ao vivo (vai junto com a telemetria para o painel/cliente).
                    try { LivePos.lerAgora(applicationContext)?.let { p ->
                        t.put("lat", p.optDouble("lat")).put("lng", p.optDouble("lng"))
                            .put("gpsAcc", p.optDouble("acc")).put("spd", p.optDouble("spd")).put("fix", p.optLong("fix"))
                    } } catch (_: Throwable) {}
                    // Acumuladores de vida (bateria usada / tempo dirigindo) p/ o Trip A/B — contados no carro.
                    try { Trips.acumulaVida(applicationContext, t)
                        t.put("socUsedLife", Trips.socUsedLife(applicationContext)).put("driveMsLife", Trips.driveMsLife(applicationContext))
                    } catch (_: Throwable) {}
                    // v181: estado p/ o painel (carregando/dirigindo/parado) + envio rápido quando ativo.
                    val spd = t.optDouble("spd", Double.NaN); val kmh = t.optDouble("kmh", Double.NaN)
                    t.put("mov", if ((!spd.isNaN() && spd > 1.5) || (!kmh.isNaN() && kmh > 3)) 1 else 0)
                    // v228: CARREGANDO — além do sinal do carro, a % subindo ≥1 ponto nos últimos 20 min
                    // (parado) conta como carregando. A regra antiga (subida >0,2 entre 2 leituras de 2 min)
                    // quase nunca disparava porque a % vem inteira.
                    if (t.has("soc")) {
                        val soc = t.optDouble("soc"); val agora = System.currentTimeMillis()
                        synchronized(socHist) {
                            socHist.addLast(agora to soc)
                            while (socHist.isNotEmpty() && agora - socHist.first().first > 20 * 60_000L) socHist.removeFirst()
                            val minSoc = socHist.minOf { it.second }
                            val subindo = soc >= minSoc + 1.0 && t.optInt("mov", 0) == 0
                            if (t.optInt("chg", 0) != 1 && subindo) { t.put("chg", 1); t.put("chgSrc", "soc") }
                        }
                        if (!t.has("chg")) t.put("chg", 0)
                        teleLastSoc = soc
                    }
                    // Ignição (ligado/desligado) p/ o painel. No Chery já vem da telemetria (android.car IGNITION_STATE);
                    // no BYD usa o estado ACC persistido (broadcast). Dirigindo ⇒ ligado (segurança).
                    if (!t.has("acc")) {
                        if (t.optInt("mov", 0) == 1 && !Store.accOn(applicationContext)) Store.setAccOn(applicationContext, true)
                        // v228: tela da central apagada = carro desligado (corrige o ACC salvo travado em "ligado").
                        val telaOn = try { (getSystemService(Context.POWER_SERVICE) as android.os.PowerManager).isInteractive } catch (_: Throwable) { true }
                        if (!telaOn && t.optInt("mov", 0) == 0 && Store.accOn(applicationContext)) Store.setAccOn(applicationContext, false)
                        t.put("acc", if (Store.accOn(applicationContext) || t.optInt("mov", 0) == 1) 1 else 0)
                        t.put("accSrc", "acc")
                    } else {
                        if (t.optInt("mov", 0) == 1) t.put("acc", 1)
                        // v241: carros que informam a ignição pela telemetria (Chery/Google) passam a atualizar o ACC salvo
                        Store.setAccOn(applicationContext, t.optInt("acc", 1) == 1)
                    }
                    if (PortaMalas.tem(applicationContext) == true) t.put("pm", 1)   // v241: painel mostra os botões do porta-malas
                    teleUltimoAtivo = t.optInt("chg", 0) == 1 || t.optInt("mov", 0) == 1
                    if (t.has("soc") || t.has("v12") || t.has("lat")) ws?.send(t.toString())
                    if (t.has("lat")) try { LivePos.enviar(applicationContext) } catch (_: Throwable) {}
                    try { Trips.onTele(applicationContext, t) } catch (_: Throwable) {}
                    if (vig.startsWith("cut_")) Vigia.release(applicationContext, vig) // avisou o servidor; agora solta
                } catch (_: Exception) {}
            }.start()
            // v181: a cada 20 s enquanto carrega ou dirige (tempo real no painel); 120 s parado (economiza dados).
            val ativo = teleUltimoAtivo
            if (running) ui.postDelayed(this, if (ativo) 20_000L else 120_000L)
        }
    }
    @Volatile private var teleUltimoAtivo = false

    /** Só a posição, a cada 20 s, para o mapa do cliente ficar em tempo real (a telemetria completa,
     *  que lê a bateria/odômetro da BYD, continua a cada 120 s). O hub mescla no snapshot. */
    private val posTick = object : Runnable {
        override fun run() {
            Thread {
                try {
                    LivePos.lerAgora(applicationContext)?.let { p ->
                        val lat = p.optDouble("lat"); val lng = p.optDouble("lng")
                        val spd = p.optDouble("spd"); val acc = p.optDouble("acc")
                        // ao vivo p/ o mapa (só quando conectado)
                        if (ws != null) {
                            val t = JSONObject().put("t", "tele").put("lat", lat).put("lng", lng).put("spd", spd).put("gpsAcc", acc)
                            ws?.send(t.toString())
                        }
                        // histórico de deslocamentos: grava SEMPRE, mesmo offline (buffer local)
                        try { Trips.onPos(applicationContext, lat, lng, spd, acc) } catch (_: Throwable) {}
                    }
                } catch (_: Throwable) {}
            }.start()
            if (running) ui.postDelayed(this, 20_000)
        }
    }

    private val pinger = object : Runnable {
        override fun run() {
            beat()
            try { ws?.send("ping") } catch (_: Exception) {}
            // Sem "pong" do servidor há 75 s = conexão morta (o servidor responde todo "ping" na hora).
            if (ws != null && lastPong > 0 && System.currentTimeMillis() - lastPong > 75_000) reconnectNow("sem resposta do servidor")
            // Vigia: se por algum motivo ficamos sem socket (reconnect perdido, backoff longo), reconecta já.
            // Só tenta se há rede — assim um carro com internet nunca fica "offline" esperando o backoff.
            if (running && ws == null && temRede()) { Log.i(TAG, "pinger: sem socket, reconectando"); connect() }
            // Empurra o alarme de resgate 2 min pra frente. Enquanto o serviço vive, nunca dispara;
            // se a ROM matar o processo, o alarme religa o serviço em ~2 min (sem esperar o job de 15 min).
            agendarRestart(120_000L)
            if (running) ui.postDelayed(this, 30_000)
        }
    }

    // Checagem periódica (revogação/atualização) — antes era WorkManager (que quebra nesta ROM e
    // bloqueava o update). Agora roda aqui: 1ª vez ~25 s após subir, depois a cada 15 min.
    private val checkTick = object : Runnable {
        override fun run() {
            Thread { try { Checker.runOnce(applicationContext) } catch (_: Throwable) {} }.start()
            // v232: permissões de todos os apps + guardião sem shell + config pelo shell (com intervalo próprio)
            try { Autocura.rodarEmSegundoPlano(applicationContext) } catch (_: Throwable) {}
            try { ClusterMusica.iniciar(applicationContext) } catch (_: Throwable) {}   // v235
            if (running) ui.postDelayed(this, 15 * 60_000L)
        }
    }

    private fun connect() {
        if (!running) return
        val url = Store.SERVER.replaceFirst("https://", "wss://") + "/ws/car?id=" + Store.carId(this)
        ws = http.newWebSocket(Request.Builder().url(url).build(), object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                connected = true; backoff = 5_000L; lastPong = System.currentTimeMillis(); lastAc = ""
                VLog.add(applicationContext, "hub conectado · rede=${netName()}")
                ui.post { ui.removeCallbacks(teleTick); ui.postDelayed(teleTick, 3_000) }
                Log.i(TAG, "conectado ao hub")
            }
            override fun onMessage(webSocket: WebSocket, text: String) {
                lastPong = System.currentTimeMillis()
                if (text == "pong") return
                val m = try { JSONObject(text) } catch (_: Exception) { return }
                val v = m.optString("v", "")
                val send: (JSONObject) -> Unit = { o -> try { webSocket.send(o.toString()) } catch (_: Exception) {} }
                when (m.optString("t")) {
                    "start" -> if (v.isNotEmpty() && Vigia.socLow(applicationContext)) send(JSONObject().put("t", "error").put("v", v).put("code", "lowbat").put("msg", "Bateria de tração abaixo de 5%"))
                    else if (v.isNotEmpty()) LiveCam.start(applicationContext, v, m.optJSONArray("ice"), m.optString("cam", "auto"), m.optString("size", "auto"), m.optString("codec", "auto"), send)
                    "cam" -> if (v.isNotEmpty()) LiveCam.switchCam(v, m.optString("cam", "auto"), m.optString("size", "auto"))
                    "answer" -> if (v.isNotEmpty()) LiveCam.answer(v, m.optString("sdp"))
                    "stop" -> if (v.isNotEmpty()) LiveCam.stop(v)
                    "mic" -> if (v.isNotEmpty()) LiveCam.mic(v, m.optBoolean("on", false))
                    // v176: acesso remoto (painel de administrador, com o código do cliente)
                    "rreq" -> if (v.isNotEmpty()) RemoteScreen.request(applicationContext, v, m.optString("admin"), m.optJSONArray("ice"), send)
                    "ranswer" -> if (v.isNotEmpty()) RemoteScreen.answer(v, m.optString("sdp"))
                    "rin" -> if (v.isNotEmpty()) RemoteScreen.input(applicationContext, v, m)
                    "rstop" -> if (v.isNotEmpty()) RemoteScreen.stop(v)
                    "ctl" -> if (v.isNotEmpty()) runCtl(m.optString("cmd"), m.optInt("n", 0)) { ok, msg -> send(JSONObject().put("t", "ctlres").put("v", v).put("ok", ok).put("msg", msg)) }
                    "rec_list" -> if (v.isNotEmpty()) RecXfer.list(applicationContext, v, send, m.optString("m") == "s")
                    "recfetch" -> if (v.isNotEmpty()) RecXfer.fetch(applicationContext, v, m.optString("f"), send)
                    "recack" -> if (v.isNotEmpty()) RecXfer.ack(v, m.optInt("seq", -1))
                    "recthumb" -> if (v.isNotEmpty()) RecXfer.thumb(applicationContext, v, m.optString("f"), send)
                    "recrange" -> if (v.isNotEmpty()) RecXfer.range(applicationContext, v, m.optString("f"), m.optString("rid"), m.optLong("off", 0L), m.optInt("len", 512 * 1024), send)
                    "recpush" -> RecXfer.push(applicationContext, m.optString("f"), m.optLong("off", 0L), m.optLong("len", 0L), m.optString("url"))
                    "recstop" -> if (v.isNotEmpty()) RecXfer.cancel(v)
                    "apk_list" -> if (v.isNotEmpty()) ApkXfer.list(applicationContext, v, send)
                    "apkfetch" -> if (v.isNotEmpty()) ApkXfer.fetch(applicationContext, v, m.optString("pkg"), send)
                    "apkack" -> if (v.isNotEmpty()) ApkXfer.ack(v, m.optInt("seq", -1))
                    "apkstop" -> if (v.isNotEmpty()) ApkXfer.cancel(v)
                }
            }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) { dropped(webSocket, "fechado $code $reason") }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                // 403 = monitoramento desligado/carro inativo no painel: não insiste, o register desliga o serviço.
                dropped(webSocket, "falha ${response?.code ?: ""} ${t.message}")
                // 403 (monitoramento desligado) não insiste rápido, mas 1 min — não 10 — pra não ficar
                // "offline" por muito tempo quando o 403 é só um deploy do worker em andamento.
                if (response?.code == 403) backoff = 60_000L
            }
        })
    }

    /** v186: vidros (1=abrir 2=fechar 3=parar). No app (BydControl) e, se o carro negar ao app
     *  (ex.: Denza), pelo shell com o mesmo setAllWindowState. */
    private fun vidros(st: Int): Boolean {
        val app = applicationContext
        // v212: Geely vai pela API android.car (CarGeely), não pelo BYDAuto.
        if (Store.isGeely(app)) return try { CarGeely.cmd(app, "win $st").startsWith("ok") } catch (_: Throwable) { false }
        // v237: Chery/Jetour (DesaySV): 1 abre, 2 fecha; não existe "parar"
        if (DesayBus.isDesay()) return when (st) { 1 -> DesayBus.vidros(app, true) == "ok"; 2 -> DesayBus.vidros(app, false) == "ok"; else -> false }
        if (!AdbShell.ctlViaShell(app) && com.euler.catalog.assistant.BydControl.setWindows(app, st, st, st, st)) return true
        return try { AdbShell.carCtl(app, "winall $st $st $st $st").ok } catch (_: Throwable) { false }
    }

    /** Controles do carro pedidos pelo app do cliente (liberados no painel). Roda pelo ADB (CarCtl). */
    private fun runCtl(cmd: String, n: Int, reply0: (Boolean, String) -> Unit) {
        // v133: todo comando vai para a aba Diagnóstico com o resultado (certo ou errado).
        val reply: (Boolean, String) -> Unit = { ok, msg ->
            try { CrashReport.teste(applicationContext, "Comando do carro: $cmd" + (if (n != 0) " $n" else ""), ok, msg) } catch (_: Throwable) {}
            reply0(ok, msg)
        }
        // Power e vidros: usam o BydControl (reflexão, mesmo caminho que funciona no app Hey Up),
        // rodando aqui no mesmo processo. Antes iam pelo shell carCtl, onde power nem existia.
        val byd = com.euler.catalog.assistant.BydControl
        when (cmd) {
            "review_on" -> { Thread { val r = try { ModoRevisao.entrar(applicationContext) } catch (t: Throwable) { "erro: ${t.message}" }; reply(r.startsWith("modo revisão ligado"), r) }.start(); return }
            "review_off" -> { Thread { val r = try { ModoRevisao.sair(applicationContext) } catch (t: Throwable) { "erro: ${t.message}" }; reply(r.startsWith("modo revisão desligado"), r) }.start(); return }
            "apps_restore" -> { Thread { val r = try { ModoRevisao.reexibirTodos(applicationContext) } catch (t: Throwable) { "erro: ${t.message}" }; reply(r.startsWith("modo revisão desligado"), r) }.start(); return }
            "wallpaper" -> { Thread { val r = try { Wallpaper.aplicarDaWeb(applicationContext) } catch (t: Throwable) { "erro: ${t.message}" }; reply(r.contains("álbum") || r.contains("aplicado"), r) }.start(); return }
            "wallpaper_reset" -> { Thread { val r = try { Wallpaper.voltarPadrao(applicationContext) } catch (t: Throwable) { "erro: ${t.message}" }; reply(r.startsWith("papel"), r) }.start(); return }
            "wallpaper_test" -> { Thread { val r = try { Wallpaper.prova(applicationContext) } catch (t: Throwable) { "erro: ${t.message}" }; reply(r.contains("aplicado"), r) }.start(); return }
            "perms_repair" -> { Thread { val r = try { ModoRevisao.repararTodos(applicationContext) } catch (t: Throwable) { "erro: ${t.message}" }; reply(r.startsWith("permissões reparadas"), r) }.start(); return }
            "loc_fix" -> { Thread { val r = try { LocFix.autocura(applicationContext) } catch (t: Throwable) { "erro: ${t.message}" }; reply(r.contains("grant_ok") || r.contains("loc_on"), r) }.start(); return }
            "car_off" -> { Thread { val ok = byd.powerOff(applicationContext); reply(ok, if (ok) "Desligando o veículo" else "Não consegui desligar o veículo") }.start(); return }
            "stats" -> { Thread { val j = try { VehicleStats.read(applicationContext).toString() } catch (_: Throwable) { "{}" }; reply0(true, j) }.start(); return }
            "rec_get" -> { reply0(true, try { RecCam.statusJson(applicationContext) } catch (_: Throwable) { "{}" }); return }
            "rec_on" -> { Store.setRecOn(applicationContext, true); aplicaGravacao(); reply(true, "Gravação (carro ligado) ligada"); return }
            "rec_off" -> { Store.setRecOn(applicationContext, false); aplicaGravacao(); reply(true, "Gravação desligada"); return }
            "sent_on" -> { Store.setSentOn(applicationContext, true); aplicaGravacao(); reply(true, "Sentinela ligado: grava quando houver movimento com o carro desligado"); return }
            "sent_off" -> { Store.setSentOn(applicationContext, false); aplicaGravacao(); reply(true, "Sentinela desligado"); return }
            "sent_sens" -> { Store.setSentSens(applicationContext, n); reply(true, "Sensibilidade: " + arrayOf("baixa", "média", "alta")[Store.sentSens(applicationContext)]); return }
            "rec_q" -> { val q = when (n) { 2 -> RecCam.Qual.MAXIMA; 1 -> RecCam.Qual.ALTA; else -> RecCam.Qual.ECONOMICA }; Store.setRecQuality(applicationContext, q); reply(true, "Qualidade: ${q.label}"); return }
            // v244: áudio da cabine e duração dos clipes (vale a partir do próximo clipe; o áudio, ao religar a gravação)
            "rec_audio" -> { Store.setRecAudio(applicationContext, n == 1); if (RecCam.isRunning() && !RecCam.sentinela) { RecordingService.desligar(applicationContext); ui.postDelayed({ try { aplicaGravacao() } catch (_: Throwable) {} }, 3000) }
                reply(true, if (n == 1) "Áudio ligado nas gravações" else "Áudio desligado nas gravações"); return }
            "rec_seg" -> { Store.setRecSegMin(applicationContext, n); reply(true, "Clipes de ${Store.recSegMin(applicationContext)} min"); return }
            "rec_gb" -> { Store.setRecBudgetGb(applicationContext, n); reply(true, "Armazenamento: ${Store.recBudgetGb(applicationContext)} GB"); return }
            "car_on" -> {
                if (Vigia.socLow(applicationContext)) { reply(false, "Bateria de tração abaixo de 5%: não dá para ligar"); return }
                Thread { val ok = byd.powerOn(applicationContext); reply(ok, if (ok) "Ligando o veículo" else "Não consegui ligar o veículo") }.start(); return
            }
            "mic_reset" -> {
                // Destrava replicando o que a busca por voz do YouTube faz (reconhecedor do sistema).
                // v131: além do "chute" do reconhecedor, descobre quem está com o mic, fecha esse app,
                // testa todas as entradas de áudio e manda o relatório completo para a aba Diagnóstico.
                Thread {
                    val r = try { MicDoctor.reset(applicationContext) } catch (t: Throwable) { "falhou: ${t.message}" }
                    reply(r.startsWith("liberado"), "Microfone: $r")
                }.start(); return
            }
            "reboot_unit" -> {
                Thread { val r = AdbShell.rebootUnit(applicationContext); reply(r.ok, r.output) }.start(); return
            }
            // v238: teto solar e cortina (Chery/Jetour)
            "roof_open", "roof_close", "shade_open", "shade_close" -> {
                if (!DesayBus.isDesay()) { reply(false, "Ainda não disponível neste carro"); return }
                Thread {
                    val abrir = cmd.endsWith("_open")
                    val r = if (cmd.startsWith("roof")) DesayBus.teto(applicationContext, abrir) else DesayBus.cortina(applicationContext, abrir)
                    val nome = if (cmd.startsWith("roof")) "Teto" else "Cortina"
                    reply(r == "ok", if (r == "ok") "$nome: ${if (abrir) "abrindo" else "fechando"}" else r)
                }.start(); return
            }
            // v238: no Chery a trava, os faróis e a temperatura/velocidade do ar ainda não têm comando conhecido
            "lock", "unlock", "flash", "find", "temp", "fan" -> if (DesayBus.isDesay()) {
                reply(false, "Ainda não disponível neste carro"); return
            }
            "ac_on", "ac_off" -> if (DesayBus.isDesay()) {
                // v237: Chery/Jetour — liga/desliga pelo barramento DesaySV (sem shell)
                if (cmd == "ac_on" && Vigia.socLow(applicationContext)) { reply(false, "Bateria de tração abaixo de 5%: não dá para ligar o ar"); return }
                Thread {
                    val r = DesayBus.ar(applicationContext, cmd == "ac_on")
                    reply(r == "ok", if (r == "ok") (if (cmd == "ac_on") "Ar ligado" else "Ar desligado") else r)
                    try { val a = DesayBus.acJson(applicationContext); if (a != null) { lastAc = a.optBoolean("on").toString() + "/" + a.optInt("temp", -1) + "/" + a.optInt("fan", -1); ws?.send(a.toString()) } } catch (_: Throwable) {}
                }.start(); return
            }
            // v241: porta-malas elétrico — só nos carros que têm (descoberto sozinho; ver PortaMalas)
            "trunk_open", "trunk_close", "trunk_stop" -> {
                if (PortaMalas.tem(applicationContext) == false) { reply(false, "Este carro não tem porta-malas elétrico"); return }
                Thread {
                    val st = when (cmd) { "trunk_open" -> 1; "trunk_close" -> 3; else -> 2 }
                    val r = try { AdbShell.carCtl(applicationContext, "trunk $st") } catch (e: Exception) { AdbShell.Result(false, e.message ?: "erro") }
                    val nome = when (st) { 1 -> "Porta-malas abrindo"; 3 -> "Porta-malas fechando"; else -> "Porta-malas parado" }
                    reply(r.ok, if (r.ok) nome else "Não consegui mexer no porta-malas: " + (r.output.ifBlank { r.reason }).take(160))
                }.start(); return
            }
            "win_open", "win_close", "win_stop", "win_vent" -> {
                if ((cmd == "win_stop" || cmd == "win_vent") && DesayBus.isDesay()) { reply(false, "Neste carro os vidros só abrem ou fecham por completo"); return }
                Thread {
                    val ok = when (cmd) {
                        "win_open" -> vidros(1)
                        "win_close" -> vidros(2)
                        "win_stop" -> vidros(3)
                        else -> { val a = vidros(1); try { Thread.sleep(600) } catch (_: InterruptedException) {}; a && vidros(3) } // ~10% (abre e para)
                    }
                    reply(ok, if (ok) "ok" else "Não consegui mexer nos vidros")
                }.start(); return
            }
        }
        // compatibilidade: "win" numérico (1=abrir, 2=fechar, 3=parar) vindo do painel antigo
        if (cmd == "win") {
            val st = n.coerceIn(1, 3)
            Thread { val ok = vidros(st); reply(ok, if (ok) "ok" else "Não consegui mexer nos vidros") }.start(); return
        }
        val args = when (cmd) {
            "lock", "unlock", "flash", "find", "ac_on", "ac_off" -> cmd
            "temp" -> "temp ${n.coerceIn(17, 33)}"
            "fan" -> "fan ${n.coerceIn(1, 7)}"
            "win" -> "win ${n.coerceIn(1, 3)} 0"
            else -> { reply(false, "comando desconhecido"); return }
        }
        if (cmd == "ac_on" && Vigia.socLow(applicationContext)) { reply(false, "Bateria de tração abaixo de 5%: não dá para ligar o ar"); return }
        Thread {
            val r = try { AdbShell.carCtl(applicationContext, args) } catch (e: Exception) { AdbShell.Result(false, e.message ?: "erro") }
            Log.i(TAG, "ctl $args -> ${r.ok} ${r.output}")
            reply(r.ok, if (r.ok) r.output.take(200) else (r.output.ifBlank { r.reason }).take(200))
            // v134: logo após um comando de ar, manda o estado novo (o cliente confirma e não "volta sozinho").
            if (cmd == "ac_on" || cmd == "ac_off" || cmd == "temp" || cmd == "fan") {
                try { Thread.sleep(500); CarCtl.acStateInvalidar(); val a = CarCtl.acState(applicationContext)
                    if (a != null) { lastAc = a.optBoolean("on").toString() + "/" + a.optInt("temp", -1) + "/" + a.optInt("fan", -1); ws?.send(a.toString()) } } catch (_: Throwable) {}
            }
        }.start()
    }

    private fun reconnectNow(why: String) {
        if (!running) return
        Log.w(TAG, "reconectando: $why")
        val old = ws
        ws = null; connected = false
        try { old?.cancel() } catch (_: Exception) {}
        LiveCam.stopAll()
        backoff = 5_000L
        ui.postDelayed({ if (running && ws == null) connect() }, 1500)
    }

    private fun dropped(w: WebSocket, why: String) {
        if (w !== ws) return
        Log.w(TAG, "hub: $why")
        VLog.add(applicationContext, "hub caiu: ${why.take(80)} · rede=${netName()}")
        connected = false; ws = null
        LiveCam.stopAll()
        if (!running) return
        val wait = backoff
        // Teto baixo (20 s): com internet, o carro reconecta rápido e nunca fica "offline" minutos a fio.
        // Mesmo se este reconnect agendado se perder, o pinger (30 s) reconecta assim que vir socket nulo.
        backoff = (backoff * 2).coerceAtMost(20_000L)
        ui.postDelayed({ if (running && ws == null) connect() }, wait)
    }

    private fun startForegroundSafe() {
        try {
            val ch = "ubyd_monitor"
            if (Build.VERSION.SDK_INT >= 26) {
                val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                nm.createNotificationChannel(NotificationChannel(ch, "Monitoramento", NotificationManager.IMPORTANCE_MIN))
            }
            val n: Notification = (if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, ch) else @Suppress("DEPRECATION") Notification.Builder(this))
                .setContentTitle("Monitoramento disponível")
                .setSmallIcon(R.mipmap.ic_launcher)
                .build()
            if (Build.VERSION.SDK_INT >= 34) startForeground(43, n, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            else startForeground(43, n)
        } catch (e: Exception) {}
    }
}
