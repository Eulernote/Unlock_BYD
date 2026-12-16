package com.euler.catalog

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Point
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject
import org.webrtc.DataChannel
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpReceiver
import org.webrtc.RtpTransceiver
import org.webrtc.ScreenCapturerAndroid
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoSource
import org.webrtc.VideoTrack
import java.util.concurrent.Executors

/**
 * v176 — ACESSO REMOTO (BYD simples / DiLink3).
 *
 * Fluxo: o cliente gera um código no app dele → o admin digita no painel → o carro recebe "rreq"
 * e mostra NA CENTRAL "<admin> está solicitando acesso remoto ao seu carro" (Permitir / Negar).
 * Permitido: a tela da central vai ao vivo para o painel (WebRTC, tela via MediaProjection) e os
 * toques do painel viram gestos na central (acessibilidade; reserva: "input" pelo shell).
 * Enquanto dura, uma faixa "Suporte remoto Upgrade Lab ativo · Encerrar" fica na tela.
 */
object RemoteScreen {
    private const val TAG = "UbydRemote"
    private const val MAX_SESSAO_MS = 60 * 60_000L
    private val exec = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())

    @Volatile private var app: Context? = null
    @Volatile private var viewer = ""
    @Volatile private var admin = ""
    private var ice: JSONArray? = null
    private var send: ((JSONObject) -> Unit)? = null

    private var factory: PeerConnectionFactory? = null
    private var egl: EglBase? = null
    private var pc: PeerConnection? = null
    private var capturer: ScreenCapturerAndroid? = null
    private var helper: SurfaceTextureHelper? = null
    private var source: VideoSource? = null
    private var track: VideoTrack? = null
    private var offerSent = false

    private var dialogo: View? = null
    private var faixa: View? = null
    private val fimSessao = Runnable { encerrar("tempo máximo da sessão (60 min)") }

    fun ativo(): Boolean = viewer.isNotEmpty()

    // ------------------------------------------------------------------ pedido de permissão

    fun request(ctx: Context, v: String, adminNome: String, iceSrv: JSONArray?, s: (JSONObject) -> Unit) {
        app = ctx.applicationContext
        if (viewer.isNotEmpty() && viewer != v) encerrar("outra sessão foi aberta")
        viewer = v; admin = adminNome.ifBlank { "A Upgrade Lab" }; ice = iceSrv; send = s
        a11yFalhas = 0; avisouFalha = false
        // libera a sobreposição e a gravação de tela sem a pergunta do sistema (Android 10 + shell)
        Thread {
            try { AdbShell.run(ctx, "appops set ${ctx.packageName} SYSTEM_ALERT_WINDOW allow; appops set ${ctx.packageName} PROJECT_MEDIA allow; echo UBYD_OK", 12000) } catch (_: Throwable) {}
            main.post { mostrarPedido() }
        }.start()
        CrashReport.teste(ctx, "Acesso remoto: pedido de $admin", true, "aguardando o motorista")
    }

    /** Estado do appops PROJECT_MEDIA do nosso app (allow/default/ignore). */
    fun modoProjectMedia(c: Context): String = try {
        val aom = c.getSystemService(Context.APP_OPS_SERVICE) as android.app.AppOpsManager
        val m = if (Build.VERSION.SDK_INT >= 29) aom.unsafeCheckOpNoThrow("android:project_media", android.os.Process.myUid(), c.packageName)
            else @Suppress("DEPRECATION") aom.checkOpNoThrow("android:project_media", android.os.Process.myUid(), c.packageName)
        when (m) { android.app.AppOpsManager.MODE_ALLOWED -> "liberado"; android.app.AppOpsManager.MODE_DEFAULT -> "padrão (pergunta)"; else -> "bloqueado($m)" }
    } catch (t: Throwable) { "?" }

    private fun tipoJanela(): Int = if (Build.VERSION.SDK_INT >= 26) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        else @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE

    private fun mostrarPedido() {
        val app0 = app ?: return
        removerDialogo()
        // v226: 3 caminhos p/ mostrar o pedido. 1) sobreposição comum (precisa SYSTEM_ALERT_WINDOW);
        // 2) janela do guardião (acessibilidade, TYPE_ACCESSIBILITY_OVERLAY — não precisa de sobreposição);
        // 3) tela própria (RemoteConsentActivity). O Dolphin GS bloqueou o 1 (sem shell p/ o appops).
        val podeSobrepor = try { Build.VERSION.SDK_INT < 23 || android.provider.Settings.canDrawOverlays(app0) } catch (_: Throwable) { false }
        val guardiao = AutostartService.instance
        val caminhos = ArrayList<Pair<String, Context>>()
        if (podeSobrepor) caminhos += "sobreposição" to app0
        if (guardiao != null && Build.VERSION.SDK_INT >= 22) caminhos += "guardião (acessibilidade)" to (guardiao as Context)
        val falhas = ArrayList<String>()
        if (!podeSobrepor) falhas += "sobreposição sem permissão"
        if (guardiao == null) falhas += "guardião desligado"
        for ((nome, c) in caminhos) {
            val tipo = if (nome.startsWith("guardião")) WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY else tipoJanela()
            val erro = montarPedido(c, tipo)
            if (erro == null) { CrashReport.teste(app0, "Acesso remoto: pedido exibido por $nome", true, ""); return }
            falhas += "$nome: $erro"
        }
        // 3) tela própria
        try {
            pedidoNaTela = true
            app0.startActivity(Intent(app0, RemoteConsentActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
                .putExtra("admin", admin))
            CrashReport.teste(app0, "Acesso remoto: pedido exibido em tela própria", true, falhas.joinToString(" · "))
            main.postDelayed({ if (pedidoNaTela) { RemoteConsentActivity.fechar(); responder(false, "O motorista não respondeu em 60 s.") } }, 60_000)
            return
        } catch (t: Throwable) { pedidoNaTela = false; falhas += "tela própria: ${t.message}" }
        Log.w(TAG, "pedido: ${falhas.joinToString()}")
        enviar(JSONObject().put("t", "error").put("msg", "não consegui mostrar o pedido na central (${falhas.joinToString(" · ")})"))
    }

    @Volatile private var pedidoNaTela = false
    private var dialogoWm: WindowManager? = null

    /** Chamado pela RemoteConsentActivity. */
    fun respostaDaTela(ok: Boolean) {
        if (!pedidoNaTela) return
        pedidoNaTela = false
        main.post { responder(ok) }
    }

    /** Monta a caixa Permitir/Negar numa janela do contexto dado. Retorna null se mostrou, ou o erro. */
    private fun montarPedido(c: Context, tipo: Int): String? {
        val wm = c.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val box = LinearLayout(c).apply {
            orientation = LinearLayout.VERTICAL; setPadding(48, 40, 48, 36); setBackgroundColor(Color.parseColor("#F21C2430"))
            gravity = Gravity.CENTER_HORIZONTAL
        }
        box.addView(TextView(c).apply { text = "📲"; textSize = 34f; gravity = Gravity.CENTER })
        box.addView(TextView(c).apply {
            text = "$admin está solicitando acesso remoto ao seu carro"
            textSize = 22f; setTextColor(Color.WHITE); gravity = Gravity.CENTER; setPadding(0, 12, 0, 8)
        })
        box.addView(TextView(c).apply {
            text = "A Upgrade Lab vai ver a tela da central e poder tocar nela para dar suporte. Você pode encerrar a qualquer momento."
            textSize = 15f; setTextColor(Color.parseColor("#AAB4BF")); gravity = Gravity.CENTER; setPadding(0, 0, 0, 24)
        })
        val linha = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
        val negar = Button(c).apply { text = "Negar"; textSize = 18f; setOnClickListener { responder(false) } }
        val permitir = Button(c).apply { text = "Permitir"; textSize = 18f; setTextColor(Color.parseColor("#04201D")); setBackgroundColor(Color.parseColor("#19C3B0")); setOnClickListener { responder(true) } }
        linha.addView(negar, LinearLayout.LayoutParams(0, 120, 1f).apply { marginEnd = 24 })
        linha.addView(permitir, LinearLayout.LayoutParams(0, 120, 1f))
        box.addView(linha, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        val lp = WindowManager.LayoutParams(900, WindowManager.LayoutParams.WRAP_CONTENT, tipo,
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or WindowManager.LayoutParams.FLAG_DIM_BEHIND, PixelFormat.TRANSLUCENT)
        lp.gravity = Gravity.CENTER; lp.dimAmount = 0.5f
        try { wm.addView(box, lp); dialogo = box; dialogoWm = wm } catch (t: Throwable) {
            Log.w(TAG, "overlay: ${t.message}")
            return "${t.javaClass.simpleName}: ${t.message?.take(80)}"
        }
        main.postDelayed({ if (dialogo === box) responder(false, "O motorista não respondeu em 60 s.") }, 60_000)
        return null
    }

    private fun removerDialogo() {
        if (pedidoNaTela) { pedidoNaTela = false; RemoteConsentActivity.fechar() }
        val d = dialogo ?: return
        dialogo = null
        val wm = dialogoWm ?: (app?.getSystemService(Context.WINDOW_SERVICE) as? WindowManager)
        dialogoWm = null
        try { wm?.removeView(d) } catch (_: Throwable) {}
    }

    private fun responder(ok: Boolean, msg: String? = null) {
        removerDialogo()
        val c = app ?: return
        enviar(JSONObject().put("t", "rres").put("ok", ok).apply { if (msg != null) put("msg", msg) })
        CrashReport.teste(c, "Acesso remoto: ${if (ok) "PERMITIDO" else "negado"} ($admin)", ok, msg ?: "")
        if (!ok) { limpar(); return }
        // a gravação de tela precisa de uma Activity (resultado do MediaProjection)
        try {
            c.startActivity(Intent(c, RemoteCaptureActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION))
        } catch (t: Throwable) { falhar("não abriu a captura de tela: ${t.message}") }
    }

    // ------------------------------------------------------------------ transmissão da tela

    @Volatile var aguardandoCaptura = false
    @Volatile var capturaDesde = 0L

    fun comPermissaoDeTela(data: Intent?, detalhe: String = "") {
        aguardandoCaptura = false
        if (data == null) {
            val c = app
            val proj = try { if (c != null) modoProjectMedia(c) else "?" } catch (_: Throwable) { "?" }
            falhar("a gravação de tela foi recusada${if (detalhe.isNotBlank()) " ($detalhe)" else ""} · PROJECT_MEDIA=$proj · guardião=${if (AutostartService.instance != null) "ligado" else "DESLIGADO"}")
            return
        }
        exec.execute {
            try { iniciarStream(data) } catch (t: Throwable) { Log.e(TAG, "stream", t); falhar("${t.javaClass.simpleName}: ${t.message}") }
        }
    }

    private fun tamanhoTela(c: Context): Point {
        val p = Point()
        try { @Suppress("DEPRECATION") (c.getSystemService(Context.WINDOW_SERVICE) as WindowManager).defaultDisplay.getRealSize(p) } catch (_: Throwable) {}
        if (p.x <= 0 || p.y <= 0) { p.x = 1920; p.y = 720 }
        return p
    }

    private fun iniciarStream(data: Intent) {
        val c = app ?: return
        if (factory == null) {
            try { PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions.builder(c).createInitializationOptions()) } catch (_: Throwable) {}
            val e = EglBase.create(); egl = e
            factory = PeerConnectionFactory.builder()
                .setVideoEncoderFactory(DefaultVideoEncoderFactory(e.eglBaseContext, true, false))
                .setVideoDecoderFactory(DefaultVideoDecoderFactory(e.eglBaseContext))
                .createPeerConnectionFactory()
        }
        val f = factory!!
        val tela = tamanhoTela(c)
        // até 1280 de largura (nítido e leve no 4G); mantém a proporção da central
        val w = minOf(1280, tela.x) / 2 * 2
        val h = (w.toLong() * tela.y / tela.x).toInt() / 2 * 2
        val hp = SurfaceTextureHelper.create("ubyd-remote", egl!!.eglBaseContext)
        val src = f.createVideoSource(true)
        val cap = ScreenCapturerAndroid(data, object : MediaProjection.Callback() {
            override fun onStop() { main.post { encerrar("a gravação de tela parou") } }
        })
        cap.initialize(hp, c, src.capturerObserver)
        cap.startCapture(w, h, 30)
        try { VLog.add(c, "remoto: transmissão iniciada ${w}x${h} (tela ${tela.x}x${tela.y})") } catch (_: Throwable) {}
        helper = hp; source = src; capturer = cap
        track = f.createVideoTrack("tela0", src)

        val servers = ArrayList<PeerConnection.IceServer>()
        ice?.let { arr ->
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val urls = ArrayList<String>()
                when (val u = o.opt("urls")) { is JSONArray -> for (j in 0 until u.length()) urls += u.optString(j); is String -> urls += u }
                if (urls.isEmpty()) continue
                val b = PeerConnection.IceServer.builder(urls)
                if (o.has("username")) b.setUsername(o.optString("username"))
                if (o.has("credential")) b.setPassword(o.optString("credential"))
                servers += b.createIceServer()
            }
        }
        if (servers.isEmpty()) servers += PeerConnection.IceServer.builder("stun:stun.cloudflare.com:3478").createIceServer()
        val cfg = PeerConnection.RTCConfiguration(servers).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_ONCE
        }
        offerSent = false
        val p = f.createPeerConnection(cfg, object : PeerConnection.Observer {
            override fun onIceGatheringChange(s: PeerConnection.IceGatheringState) { if (s == PeerConnection.IceGatheringState.COMPLETE) exec.execute { mandarOferta() } }
            override fun onConnectionChange(s: PeerConnection.PeerConnectionState) {
                if (s == PeerConnection.PeerConnectionState.FAILED) main.post { encerrar("a conexão de vídeo caiu") }
            }
            override fun onSignalingChange(s: PeerConnection.SignalingState) {}
            override fun onIceConnectionChange(s: PeerConnection.IceConnectionState) {}
            override fun onIceConnectionReceivingChange(b: Boolean) {}
            override fun onIceCandidate(c: IceCandidate) {}
            override fun onIceCandidatesRemoved(c: Array<out IceCandidate>) {}
            override fun onAddStream(s: MediaStream) {}
            override fun onRemoveStream(s: MediaStream) {}
            override fun onDataChannel(d: DataChannel) {}
            override fun onRenegotiationNeeded() {}
            override fun onAddTrack(r: RtpReceiver?, s: Array<out MediaStream>?) {}
        }) ?: throw IllegalStateException("sem conexão WebRTC")
        pc = p
        val tr = p.addTransceiver(track, RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.SEND_ONLY, listOf("tela")))
        try {
            val prm = tr.sender.parameters
            for (enc in prm.encodings) { enc.maxBitrateBps = 4_000_000; enc.maxFramerate = 30 }
            prm.degradationPreference = org.webrtc.RtpParameters.DegradationPreference.MAINTAIN_FRAMERATE
            tr.sender.setParameters(prm)
        } catch (_: Throwable) {}
        p.createOffer(object : Sdp() {
            override fun onCreateSuccess(sdp: SessionDescription) {
                exec.execute {
                    p.setLocalDescription(object : Sdp() {
                        override fun onSetSuccess() { main.postDelayed({ exec.execute { mandarOferta() } }, 3000) }
                        override fun onSetFailure(e: String?) { falhar("setLocal: $e") }
                    }, sdp)
                }
            }
            override fun onCreateFailure(e: String?) { falhar("oferta: $e") }
        }, MediaConstraints())
        main.post { mostrarFaixa(); main.removeCallbacks(fimSessao); main.postDelayed(fimSessao, MAX_SESSAO_MS) }
        CrashReport.teste(c, "Acesso remoto: transmitindo a tela", true, "${w}x$h · admin=$admin")
    }

    private fun mandarOferta() {
        val p = pc ?: return
        if (offerSent) return
        val sdp = p.localDescription?.description ?: return
        offerSent = true
        enviar(JSONObject().put("t", "offer").put("sdp", sdp).put("remote", true))
    }

    fun answer(v: String, sdp: String) {
        if (v != viewer) return
        exec.execute { pc?.setRemoteDescription(Sdp(), SessionDescription(SessionDescription.Type.ANSWER, sdp)) }
    }

    // ------------------------------------------------------------------ toques / teclas

    fun input(ctx: Context, v: String, m: JSONObject) {
        if (v != viewer || pc == null) return
        val c = ctx.applicationContext
        val tela = tamanhoTela(c)
        fun px(k: String) = (m.optDouble(k, 0.5).coerceIn(0.0, 1.0) * (tela.x - 1)).toFloat()
        fun py(k: String) = (m.optDouble(k, 0.5).coerceIn(0.0, 1.0) * (tela.y - 1)).toFloat()
        val svc = AutostartService.instance
        when (m.optString("k")) {
            "tap" -> gesto(c, svc, px("x"), py("y"), px("x"), py("y"), 60)
            "long" -> gesto(c, svc, px("x"), py("y"), px("x"), py("y"), 700)
            "swipe" -> gesto(c, svc, px("x"), py("y"), px("x2"), py("y2"), m.optInt("ms", 300).coerceIn(80, 3000))
            "back" -> tecla(c, svc, AccessibilityService.GLOBAL_ACTION_BACK, 4)
            "home" -> tecla(c, svc, AccessibilityService.GLOBAL_ACTION_HOME, 3)
            "recents" -> tecla(c, svc, AccessibilityService.GLOBAL_ACTION_RECENTS, 187)
            "text" -> texto(c, svc, m.optString("txt"))
        }
    }

    /**
     * v186: toque remoto com confirmação. Antes, se o serviço de acessibilidade aceitasse o gesto e o
     * sistema o cancelasse depois (visto num Dolphin Mini GS), o toque sumia sem cair no ADB. Agora:
     * espera o retorno do gesto (concluído/cancelado) por até ~1 s além da duração; se não concluir,
     * repete pelo shell (input tap/swipe). Se nenhum caminho funcionar, avisa o painel.
     * Depois de 2 cancelamentos seguidos, vai direto pelo shell nesta sessão.
     */
    @Volatile private var a11yFalhas = 0
    @Volatile private var avisouFalha = false

    private fun gesto(c: Context, svc: AutostartService?, x: Float, y: Float, x2: Float, y2: Float, ms: Int) {
        val cmd = if (x == x2 && y == y2 && ms < 300) "input tap ${x.toInt()} ${y.toInt()}" else "input swipe ${x.toInt()} ${y.toInt()} ${x2.toInt()} ${y2.toInt()} $ms"
        Thread {
            var feito = false
            if (svc != null && Build.VERSION.SDK_INT >= 24 && a11yFalhas < 2) {
                try {
                    val fim = java.util.concurrent.CountDownLatch(1)
                    val ok = booleanArrayOf(false)
                    val cb = object : AccessibilityService.GestureResultCallback() {
                        override fun onCompleted(d: GestureDescription?) { ok[0] = true; fim.countDown() }
                        override fun onCancelled(d: GestureDescription?) { fim.countDown() }
                    }
                    val path = Path().apply { moveTo(x, y); lineTo(x2, y2) }
                    val g = GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(path, 0, ms.toLong())).build()
                    var aceito = false
                    main.post { aceito = try { svc.dispatchGesture(g, cb, main) } catch (_: Throwable) { false }; if (!aceito) fim.countDown() }
                    fim.await(ms + 1200L, java.util.concurrent.TimeUnit.MILLISECONDS)
                    feito = ok[0]
                } catch (_: Throwable) {}
                if (feito) a11yFalhas = 0 else a11yFalhas++
            }
            if (!feito) {
                val r = try { AdbShell.run(c, "$cmd; echo UBYD_OK", 6000) } catch (_: Throwable) { null }
                feito = r?.output?.contains("UBYD_OK") == true
            }
            if (!feito && !avisouFalha) {
                avisouFalha = true
                val msg = "o toque não foi executado na central (acessibilidade ${if (svc == null) "desligada" else "cancelou o gesto"} e o ADB local não respondeu)"
                try { CrashReport.teste(c, "Acesso remoto: toque falhou", false, msg) } catch (_: Throwable) {}
                enviar(JSONObject().put("t", "error").put("msg", msg))
            }
        }.start()
    }

    private fun tecla(c: Context, svc: AutostartService?, acao: Int, keycode: Int) {
        if (svc != null && a11yFalhas < 2) try { if (svc.performGlobalAction(acao)) return } catch (_: Throwable) {}
        Thread { try { AdbShell.run(c, "input keyevent $keycode", 6000) } catch (_: Throwable) {} }.start()
    }

    private fun texto(c: Context, svc: AutostartService?, txt: String) {
        if (txt.isEmpty()) return
        try {
            val campo = svc?.rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            if (campo != null) {
                val atual = campo.text?.toString() ?: ""
                val b = Bundle(); b.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, atual + txt)
                if (campo.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, b)) return
            }
        } catch (_: Throwable) {}
        val seguro = txt.replace("\\", "").replace("'", "").replace(" ", "%s")
        Thread { try { AdbShell.run(c, "input text '$seguro'", 8000) } catch (_: Throwable) {} }.start()
    }

    // ------------------------------------------------------------------ faixa e encerramento

    private fun mostrarFaixa() {
        val c = app ?: return
        if (faixa != null) return
        val wm = c.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val bar = LinearLayout(c).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#E9B949")); setPadding(28, 10, 16, 10)
        }
        bar.addView(TextView(c).apply { text = "Suporte remoto Upgrade Lab ativo ($admin)"; textSize = 15f; setTextColor(Color.parseColor("#3A2A06")) },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        bar.addView(Button(c).apply { text = "Encerrar"; textSize = 14f; setOnClickListener { encerrar("O motorista encerrou o acesso remoto.") } })
        val lp = WindowManager.LayoutParams(WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT, tipoJanela(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, PixelFormat.TRANSLUCENT)
        lp.gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL; lp.y = 8
        try { wm.addView(bar, lp); faixa = bar } catch (_: Throwable) {}
    }

    private fun removerFaixa() {
        val f = faixa ?: return
        faixa = null
        try { (app?.getSystemService(Context.WINDOW_SERVICE) as? WindowManager)?.removeView(f) } catch (_: Throwable) {}
    }

    fun stop(v: String) { if (v == viewer) main.post { encerrar(null) } }

    private fun falhar(msg: String) {
        app?.let { CrashReport.teste(it, "Acesso remoto falhou", false, msg) }
        enviar(JSONObject().put("t", "error").put("msg", msg))
        main.post { encerrar(null) }
    }

    /** Encerra tudo. [aviso] != null → avisa o painel (ex.: o motorista tocou em Encerrar). */
    fun encerrar(aviso: String?) {
        try { app?.let { VLog.add(it, "remoto: encerrado — ${aviso}") } } catch (_: Throwable) {}
        if (aviso != null) enviar(JSONObject().put("t", "rend").put("msg", aviso))
        main.removeCallbacks(fimSessao)
        removerDialogo(); removerFaixa()
        exec.execute {
            try { capturer?.stopCapture() } catch (_: Throwable) {}
            try { capturer?.dispose() } catch (_: Throwable) {}
            try { pc?.close() } catch (_: Throwable) {}
            try { track?.dispose() } catch (_: Throwable) {}
            try { source?.dispose() } catch (_: Throwable) {}
            try { helper?.dispose() } catch (_: Throwable) {}
            capturer = null; pc = null; track = null; source = null; helper = null
        }
        limpar()
    }

    private fun limpar() { viewer = ""; send = null }

    private fun enviar(o: JSONObject) {
        val v = viewer; val s = send ?: return
        if (v.isEmpty()) return
        try { s(o.put("v", v)) } catch (_: Throwable) {}
    }

    private open class Sdp : SdpObserver {
        override fun onCreateSuccess(sdp: SessionDescription) {}
        override fun onSetSuccess() {}
        override fun onCreateFailure(e: String?) {}
        override fun onSetFailure(e: String?) {}
    }
}

/** Tela invisível que só pede a gravação de tela (com o appops liberado, o Android 10 não pergunta). */
class RemoteCaptureActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        RemoteScreen.aguardandoCaptura = true; RemoteScreen.capturaDesde = System.currentTimeMillis()
        try {
            val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            @Suppress("DEPRECATION") startActivityForResult(mpm.createScreenCaptureIntent(), 7)
        } catch (t: Throwable) { RemoteScreen.comPermissaoDeTela(null); finish() }
    }
    @Deprecated("")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION") super.onActivityResult(requestCode, resultCode, data)
        RemoteScreen.comPermissaoDeTela(if (resultCode == RESULT_OK) data else null, "resultado=$resultCode${if (data == null) ", sem dados" else ""}")
        finish()
        overridePendingTransition(0, 0)
    }
}

/** v226: pedido Permitir/Negar em tela própria — último recurso quando nem a sobreposição nem o
 *  guardião (acessibilidade) conseguem mostrar a janela. */
class RemoteConsentActivity : Activity() {
    companion object {
        @Volatile private var atual: RemoteConsentActivity? = null
        fun fechar() { val a = atual ?: return; a.runOnUiThread { try { a.finish() } catch (_: Throwable) {} } }
    }
    private var respondeu = false
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        atual = this
        val admin = intent.getStringExtra("admin").orEmpty().ifBlank { "A Upgrade Lab" }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(48, 40, 48, 36); setBackgroundColor(Color.parseColor("#1C2430"))
            gravity = Gravity.CENTER
        }
        box.addView(TextView(this).apply { text = "📲"; textSize = 34f; gravity = Gravity.CENTER })
        box.addView(TextView(this).apply {
            text = "$admin está solicitando acesso remoto ao seu carro"
            textSize = 22f; setTextColor(Color.WHITE); gravity = Gravity.CENTER; setPadding(0, 12, 0, 8)
        })
        box.addView(TextView(this).apply {
            text = "A Upgrade Lab vai ver a tela da central e poder tocar nela para dar suporte. Você pode encerrar a qualquer momento."
            textSize = 15f; setTextColor(Color.parseColor("#AAB4BF")); gravity = Gravity.CENTER; setPadding(0, 0, 0, 24)
        })
        val linha = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
        linha.addView(Button(this).apply { text = "Negar"; textSize = 18f; setOnClickListener { resp(false) } },
            LinearLayout.LayoutParams(0, 120, 1f).apply { marginEnd = 24 })
        linha.addView(Button(this).apply { text = "Permitir"; textSize = 18f; setTextColor(Color.parseColor("#04201D")); setBackgroundColor(Color.parseColor("#19C3B0")); setOnClickListener { resp(true) } },
            LinearLayout.LayoutParams(0, 120, 1f))
        box.addView(linha, LinearLayout.LayoutParams(900, LinearLayout.LayoutParams.WRAP_CONTENT))
        setContentView(box)
    }
    private fun resp(ok: Boolean) { respondeu = true; RemoteScreen.respostaDaTela(ok); finish() }
    override fun onDestroy() { if (atual === this) atual = null; super.onDestroy() }
}
