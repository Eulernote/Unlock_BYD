package com.euler.catalog

import android.content.Context
import android.graphics.SurfaceTexture
import android.os.Handler
import android.os.Looper
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoSource
import org.webrtc.VideoTrack
import org.webrtc.DataChannel
import java.io.File
import java.lang.reflect.Method
import java.util.concurrent.Executors

/**
 * Câmeras ao vivo (v60): câmera do carro → WebRTC → celular do cliente.
 *
 * Captura: android.hardware.AVMCamera (API escondida da BYD, validada na v59 no Dolphin Mini)
 * desenhando numa SurfaceTexture do WebRTC (SurfaceTextureHelper). Os quadros vão pro codificador
 * de hardware via DefaultVideoEncoderFactory.
 *
 * Um PeerConnection por celular assistindo; a câmera abre no 1º e fecha quando o último sai.
 * Tudo roda num executor único (ordem garantida, sem corrida entre start/stop).
 */
object LiveCam {
    private const val TAG = "LiveCam"
    private const val OUT_W = 1280
    private const val OUT_H = 720
    private const val OUT_FPS = 15
    private const val MAX_BITRATE = 1_500_000           // teto ~1,5 Mbps (a banda real decide)
    private const val MAX_SESSION_MS = 10 * 60 * 1000L   // trava de segurança no carro: 10 min por sessão
    private val PRIORITY = arrayOf("rvs", "rear", "front", "pano_h", "pano_l", "byd_apa", "apa", "rf")
    private val PANO = setOf("pano_h", "pano_l", "byd_apa", "apa")
    private val PANO_ORDER = listOf("pano_h", "pano_l", "byd_apa", "apa")
    // Visões do 360. Na faixa de 4 câmeras (ex.: 5120x960) a ordem, da esquerda p/ direita, é
    // ré | esquerda | direita | frente (mesma do Overdrive). Em câmera 2x2: frente TL, direita TR, ré BL, esquerda BR.
    private val STRIP_OFF = mapOf("v:front" to 0.75f, "v:right" to 0.5f, "v:rear" to 0.0f, "v:left" to 0.25f)
    // v231: no Geely (quadro "dvr" 1920×800) a ordem é outra — conferido no carro: frente ↖, ré ↗, esquerda ↙, direita ↘.
    private val GRID_Q_GEELY = mapOf("v:front" to intArrayOf(0, 0), "v:rear" to intArrayOf(1, 0), "v:left" to intArrayOf(0, 1), "v:right" to intArrayOf(1, 1))
    private val GRID_Q = mapOf("v:front" to intArrayOf(0, 0), "v:right" to intArrayOf(1, 0), "v:rear" to intArrayOf(0, 1), "v:left" to intArrayOf(1, 1))
    private const val TILE_MAX_W = 960
    private const val GRID360_W = 1920   // 360: as 4 câmeras lado a lado em 1920 de largura (o celular monta a grade 2x2)

    private val exec = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())

    private var factory: PeerConnectionFactory? = null
    private var egl: EglBase? = null
    private var source: VideoSource? = null
    private var track: VideoTrack? = null
    private var helper: SurfaceTextureHelper? = null
    private var avm: Any? = null
    private var bdSurface: android.view.Surface? = null   // Geely: Surface do bdstar.render.engine
    private var camLabel = ""
    @Volatile private var avmSurface: android.view.Surface? = null   // v241: 100F (addPreviewSurface)
    @Volatile private var avmIniciouPreview = true
    @Volatile private var viewKey = ""   // "" = imagem inteira; "v:front"... = recorte de uma câmera do 360
    private var camKey = ""              // o que o celular escolheu (tag real ou "v:...")
    private var camW = 0
    private var camH = 0
    private var defW = 0
    private var defH = 0
    private var sizeMode = "auto"

    private class Peer(val pc: PeerConnection, val send: (JSONObject) -> Unit, var offerSent: Boolean = false, var dc: DataChannel? = null, var mic: Boolean = false)

    @Volatile private var appCtx: Context? = null
    private val peers = HashMap<String, Peer>()
    private val timeouts = HashMap<String, Runnable>()

    @Volatile var lastStatus = "parado"; private set

    // v131: entrega de quadros só enquanto a fonte de vídeo está viva (evita uso depois de descartar = crash nativo).
    private val frameLock = Object()
    @Volatile private var frameAlive = false
    // v131: depois de 1 queda na câmera, a próxima tentativa usa VP8 por software (sem o codificador de hardware).
    @Volatile private var safeMode = false
    private const val CRASH_WINDOW_MS = 30 * 60_000L
    private const val PAUSE_MS = 15 * 60_000L

    private fun fin(d: Double?): Double = if (d == null || d.isNaN() || d.isInfinite()) 0.0 else d

    /**
     * Freio de crash: se o app morreu no meio da câmera/microfone (etapa pendente de outro processo),
     * conta a queda. 1 queda recente = modo seguro; 2 quedas em 30 min = câmera pausada por 15 min.
     * @return mensagem para o celular quando pausada; null = pode abrir.
     */
    private fun breaker(ctx: Context): String? {
        val sp = ctx.getSharedPreferences("ubyd_cam", Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        val pend = CrashReport.pendingFromDeadProcess(ctx)
        var crashes = (sp.getString("crashes", "") ?: "").split(",").mapNotNull { it.toLongOrNull() }.filter { now - it < CRASH_WINDOW_MS }
        if (pend != null && (pend.first.startsWith("câmera") || pend.first.startsWith("microfone")) &&
            sp.getLong("handledTs", 0L) != pend.second) {
            sp.edit().putLong("handledTs", pend.second).apply()
            // Só conta como queda se o Android confirmar (carro desligado no meio da transmissão NÃO conta).
            // Sem como ler o log: conta só se morreu ABRINDO (etapas de preparo), não transmitindo.
            val caiu = CrashReport.diedByCrash(ctx, pend.pid) ?: !pend.first.startsWith("câmera: transmitindo")
            if (caiu) {
                crashes = crashes + pend.second
                sp.edit().putString("lastStage", pend.first).apply()
            }
        }
        sp.edit().putString("crashes", crashes.joinToString(",")).apply()
        safeMode = crashes.isNotEmpty()
        if (crashes.size >= 2) {
            val falta = PAUSE_MS - (now - (crashes.maxOrNull() ?: now))
            if (falta > 0) {
                val min = (falta / 60_000L) + 1
                return "As câmeras derrubaram o app do carro ${crashes.size} vezes (etapa: ${sp.getString("lastStage", "?")}). " +
                    "Pausei as câmeras por $min min para o carro não ficar travado. O relatório já foi para o painel."
            }
        }
        return null
    }

    // ---------------- API usada pelo MonitorService ----------------
    /** cam: "auto", uma tag da BYD ("rvs", "front", "pano_h"…) ou "id:N". size: "auto" ou "LxA" (ex.: "1280x720"). */
    fun start(ctx: Context, v: String, ice: JSONArray?, cam: String, size: String, codec: String, send: (JSONObject) -> Unit) = exec.execute {
        try {
            val app = ctx.applicationContext
            // v131: freio contra o "abre e fecha" — se a câmera derrubou o app 2x seguidas, pausa.
            val freio = breaker(app)
            if (freio != null) { CrashReport.teste(app, "Câmera pausada pelo freio", false, freio); send(JSONObject().put("t", "error").put("v", v).put("code", "crashloop").put("msg", freio)); return@execute }
            val codecUsado = if (safeMode) "VP8" else codec   // depois de 1 queda: codificador por software
            CrashReport.mark("câmera: iniciando WebRTC" + (if (safeMode) " (modo seguro)" else ""))
            ensureFactory(app)
            CrashReport.mark("câmera: preparando imagem")
            ensurePipeline()
            CrashReport.mark("câmera: abrindo câmera '$cam' ($size)")
            selectCam(cam, size)
            stopPeer(v, closeCamIfIdle = false)
            CrashReport.mark("câmera: criando conexão (codec $codecUsado)")
            val pc = createPeer(v, ice, codecUsado, send) ?: throw IllegalStateException("não consegui criar a conexão WebRTC")
            // Canal de dados "mic" (negociado, id 0): o áudio do carro vai por aqui quando o celular pede "Ouvir".
            val dc = try { pc.createDataChannel("mic", DataChannel.Init().apply { negotiated = true; id = 0; ordered = false; maxRetransmits = 0 }) } catch (t: Throwable) { null }
            peers[v] = Peer(pc, send, dc = dc)
            pc.createOffer(object : SdpAdapter() {
                override fun onCreateSuccess(sdp: SessionDescription) {
                    exec.execute {
                        pc.setLocalDescription(object : SdpAdapter() {
                            override fun onSetSuccess() {
                                // Sem trickle: espera juntar os candidatos (ou 3 s) e manda a oferta completa.
                                main.postDelayed({ exec.execute { sendOffer(v, send) } }, 3000)
                            }
                            override fun onSetFailure(e: String?) { fail(v, send, "setLocal: $e") }
                        }, sdp)
                    }
                }
                override fun onCreateFailure(e: String?) { fail(v, send, "oferta: $e") }
            }, MediaConstraints())
            val t = Runnable { exec.execute { send(JSONObject().put("t", "error").put("v", v).put("msg", "tempo máximo da sessão")); stopPeer(v) } }
            timeouts[v] = t; main.postDelayed(t, MAX_SESSION_MS)
            send(info(v))
            lastStatus = "transmitindo ($camLabel ${camW}x$camH) p/ ${peers.size}"
            CrashReport.mark("câmera: transmitindo ($camLabel ${camW}x$camH, $codecUsado)")
            CrashReport.teste(app, "Câmera abriu", true, "câmera=$camLabel (pedida: $cam) ${camW}x$camH codec=$codecUsado" + (if (safeMode) " (modo seguro)" else "") + " · câmeras do carro: ${listCams().joinToString()}")
        } catch (t: Throwable) {
            Log.e(TAG, "start", t)
            fail(v, send, msgOf(t))
        }
    }

    /** Troca de câmera/resolução sem refazer a conexão: reabre a câmera na mesma trilha de vídeo. */
    fun switchCam(v: String, cam: String, size: String) = exec.execute {
        val p = peers[v] ?: return@execute
        try {
            CrashReport.mark("câmera: trocando para '$cam' ($size)")
            selectCam(cam, size)
            CrashReport.mark("câmera: transmitindo ($camLabel ${camW}x$camH)")
            for ((k, peer) in peers) peer.send(info(k))
        } catch (t: Throwable) {
            Log.e(TAG, "switch", t)
            p.send(JSONObject().put("t", "error").put("v", v).put("msg", "câmera $cam: ${msgOf(t)}"))
            try { p.send(info(v)) } catch (_: Throwable) {}
        }
    }

    fun answer(v: String, sdp: String) = exec.execute {
        val p = peers[v] ?: return@execute
        p.pc.setRemoteDescription(object : SdpAdapter() {
            override fun onSetFailure(e: String?) { Log.w(TAG, "setRemote $e") }
        }, SessionDescription(SessionDescription.Type.ANSWER, sdp))
    }

    /** Liga/desliga o microfone do carro para este celular. */
    fun mic(v: String, on: Boolean) = exec.execute {
        val p = peers[v] ?: return@execute
        try {
            if (on) {
                val c = appCtx ?: throw IllegalStateException("sem contexto")
                val dc = p.dc ?: throw IllegalStateException("esta conexão não tem canal de áudio — feche e abra a câmera de novo")
                if (dc.state() != DataChannel.State.OPEN) throw IllegalStateException("o canal de áudio ainda não abriu — tente de novo em 1 segundo")
                Thread({
                    val r = try {
                        CrashReport.mark("microfone: abrindo (áudio ao vivo)")
                        AudioMic.start(c, dc)
                    } catch (t: Throwable) { msgOf(t) }
                    CrashReport.mark("câmera: transmitindo ($camLabel ${camW}x$camH)" + (if (r.startsWith("ok")) " + microfone" else ""))
                    exec.execute {
                        if (peers[v] !== p) { if (r.startsWith("ok") && peers.values.none { it.mic }) AudioMic.stop(); return@execute }
                        p.mic = r.startsWith("ok")
                        if (p.mic) { p.send(JSONObject().put("t", "mic").put("v", v).put("on", true).put("ok", true)); CrashReport.teste(c, "Ouvir (áudio ao vivo)", true, r) }
                        else {
                            p.send(JSONObject().put("t", "mic").put("v", v).put("on", false).put("ok", false).put("msg", r))
                            CrashReport.teste(c, "Ouvir (áudio ao vivo)", false, r)
                        }
                    }
                }, "live-mic").start()
            } else {
                p.mic = false
                if (peers.values.none { it.mic }) AudioMic.stop()
                p.send(JSONObject().put("t", "mic").put("v", v).put("on", false).put("ok", true))
            }
        } catch (t: Throwable) {
            Log.e(TAG, "mic", t)
            p.send(JSONObject().put("t", "mic").put("v", v).put("on", false).put("ok", false).put("msg", msgOf(t)))
        }
    }

    /** Microfone falhou: tenta a próxima combinação (reinicia a transmissão) ou desiste depois de testar todas. */
    fun stop(v: String) = exec.execute { stopPeer(v) }
    fun stopAll() = exec.execute { for (k in peers.keys.toList()) stopPeer(k, closeCamIfIdle = false); closeCamera(); CrashReport.clear() }

    private fun info(v: String): JSONObject {
        val cams = JSONArray(); for (c in listCams()) cams.put(c)
        val o = JSONObject().put("t", "info").put("v", v).put("cam", camKey.ifEmpty { camLabel }).put("real", camLabel).put("w", camW).put("h", camH)
            .put("size", sizeMode).put("def", "${defW}x$defH").put("cams", cams)
        // 360 em faixa: o celular monta a grade 2x2 com estas posições (fração da largura de cada câmera na faixa).
        if (camKey == "v:360" && isStrip()) {
            val t = JSONObject(); for ((k, off) in STRIP_OFF) t.put(k, off.toDouble())
            o.put("layout", "strip4").put("tiles", t)
        } else if (camKey == "v:360") o.put("layout", "grid")
        return o
    }

    // contador de quadros: o carro manda a cada 2 s quantos quadros a câmera entregou (diagnóstico de tela preta)
    private val frames = java.util.concurrent.atomic.AtomicInteger(0)
    private var lastFrames = 0
    private val statsTick = object : Runnable {
        override fun run() {
            exec.execute {
                if (avm == null && c2Device == null && bdSurface == null && !mosOn) return@execute
                val n = frames.get(); val fps = (n - lastFrames) / 2; lastFrames = n
                for ((k, peer) in peers) peerStats(k, peer, fps)
                main.postDelayed(this, 2000)
            }
        }
    }

    // ---------------- internos ----------------
    private fun fail(v: String, send: (JSONObject) -> Unit, msg: String) {
        appCtx?.let { CrashReport.teste(it, "Câmera falhou", false, msg) }
        try { send(JSONObject().put("t", "error").put("v", v).put("msg", msg)) } catch (_: Throwable) {}
        exec.execute { stopPeer(v) }
    }

    private fun msgOf(t: Throwable): String {
        var c: Throwable = t
        while (c.cause != null && c.cause !== c) c = c.cause!!
        return "${c.javaClass.simpleName}: ${c.message}"
    }

    private fun sendOffer(v: String, send: (JSONObject) -> Unit) {
        val p = peers[v] ?: return
        if (p.offerSent) return
        val sdp = p.pc.localDescription?.description ?: return fail(v, send, "sem oferta local")
        p.offerSent = true
        send(JSONObject().put("t", "offer").put("v", v).put("sdp", sdp))
    }

    private fun ensureFactory(ctx: Context) {
        if (factory != null) return
        PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions.builder(ctx).createInitializationOptions())
        val e = EglBase.create(); egl = e
        appCtx = ctx
        // O áudio do carro vai pelo canal de dados (AudioMic), não pela captura do WebRTC (recusada neste BYD).
        factory = PeerConnectionFactory.builder()
            .setVideoEncoderFactory(DefaultVideoEncoderFactory(e.eglBaseContext, true, false))
            .setVideoDecoderFactory(DefaultVideoDecoderFactory(e.eglBaseContext))
            .createPeerConnectionFactory()
    }

    /** Troca a combinação de áudio e recria a fábrica (os vídeos são refeitos pelo reinício automático no celular). */
    private fun createPeer(v: String, ice: JSONArray?, codec: String, send: (JSONObject) -> Unit): PeerConnection? {
        val servers = ArrayList<PeerConnection.IceServer>()
        if (ice != null) for (i in 0 until ice.length()) {
            val o = ice.optJSONObject(i) ?: continue
            val urls = ArrayList<String>()
            when (val u = o.opt("urls")) {
                is JSONArray -> for (j in 0 until u.length()) urls += u.optString(j)
                is String -> urls += u
            }
            if (urls.isEmpty()) continue
            val b = PeerConnection.IceServer.builder(urls)
            if (o.has("username")) b.setUsername(o.optString("username"))
            if (o.has("credential")) b.setPassword(o.optString("credential"))
            servers += b.createIceServer()
        }
        if (servers.isEmpty()) servers += PeerConnection.IceServer.builder("stun:stun.cloudflare.com:3478").createIceServer()
        val cfg = PeerConnection.RTCConfiguration(servers).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_ONCE
        }
        val pc = factory!!.createPeerConnection(cfg, object : PeerConnection.Observer {
            override fun onIceGatheringChange(s: PeerConnection.IceGatheringState) {
                if (s == PeerConnection.IceGatheringState.COMPLETE) exec.execute { sendOffer(v, send) }
            }
            override fun onConnectionChange(s: PeerConnection.PeerConnectionState) {
                Log.i(TAG, "pc $v $s")
                if (s == PeerConnection.PeerConnectionState.FAILED) exec.execute { stopPeer(v) }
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
        }) ?: return null
        val tr = pc.addTransceiver(track, RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.SEND_ONLY, listOf("cam")))
        try {
            val params = tr.sender.parameters
            for (enc in params.encodings) { enc.maxBitrateBps = MAX_BITRATE; enc.maxFramerate = OUT_FPS; enc.scaleResolutionDownBy = 1.0 }
            // Monitoramento: melhor imagem nítida com menos quadros do que imagem borrada (padrão do WebRTC é baixar a resolução).
            params.degradationPreference = org.webrtc.RtpParameters.DegradationPreference.MAINTAIN_RESOLUTION
            tr.sender.setParameters(params)
        } catch (t: Throwable) { Log.w(TAG, "bitrate: ${t.message}") }
        // Padrão H264: o codificador de hardware (OMX.qcom...avc) deu a melhor imagem no teste.
        preferCodec(tr, if (codec == "VP8" || codec == "VP9") codec else "H264")
        return pc
    }

    /** Coloca o codec escolhido em primeiro (por reflexão: nem toda versão do WebRTC tem essa API). */
    private fun preferCodec(tr: RtpTransceiver, name: String) {
        try {
            val f = factory ?: return
            val mt = org.webrtc.MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO
            val caps = f.javaClass.getMethod("getRtpSenderCapabilities", mt.javaClass).invoke(f, mt) ?: return
            @Suppress("UNCHECKED_CAST")
            val codecs = caps.javaClass.getField("codecs").get(caps) as List<Any>
            fun nm(c: Any) = (c.javaClass.getField("name").get(c) as? String ?: "")
            val sorted = codecs.sortedBy { if (nm(it).equals(name, true)) 0 else 1 }
            tr.javaClass.getMethod("setCodecPreferences", List::class.java).invoke(tr, sorted)
        } catch (t: Throwable) { Log.w(TAG, "codec $name: ${t.message}") }
    }

    private val lastBytes = HashMap<String, Long>()
    /** Estatística do lado do carro: codificador usado, o que está limitando a qualidade, banda disponível. */
    private fun peerStats(v: String, p: Peer, camFps: Int) {
        try {
            p.pc.getStats { rep -> try {
                val m = rep.statsMap
                val o = JSONObject().put("t", "stats").put("v", v).put("fps", camFps)
                for (st in m.values) {
                    val mm = st.members
                    if (st.type == "outbound-rtp" && mm["kind"] == "video") {
                        o.put("enc", mm["encoderImplementation"]?.toString() ?: "")
                        o.put("lim", mm["qualityLimitationReason"]?.toString() ?: "")
                        o.put("ow", (mm["frameWidth"] as? Number)?.toInt() ?: 0).put("oh", (mm["frameHeight"] as? Number)?.toInt() ?: 0)
                        o.put("ofps", fin((mm["framesPerSecond"] as? Number)?.toDouble()))
                        val b = (mm["bytesSent"] as? Number)?.toLong() ?: 0L
                        val prev = lastBytes[v]; lastBytes[v] = b
                        if (prev != null) o.put("kbps", (b - prev) * 8 / 2000)
                        val codecId = mm["codecId"]?.toString()
                        if (codecId != null) o.put("codec", m[codecId]?.members?.get("mimeType")?.toString() ?: "")
                    } else if (st.type == "candidate-pair" && mm["nominated"] == true && mm["state"] == "succeeded") {
                        o.put("aob", fin((mm["availableOutgoingBitrate"] as? Number)?.toDouble()) / 1000)
                        o.put("rtt", fin((mm["currentRoundTripTime"] as? Number)?.toDouble()) * 1000)
                        val lid = mm["localCandidateId"]?.toString()
                        if (lid != null) o.put("net", m[lid]?.members?.get("candidateType")?.toString() ?: "")
                    }
                }
                p.send(o)
            } catch (_: Throwable) {} }
        } catch (t: Throwable) { try { p.send(JSONObject().put("t", "stats").put("v", v).put("fps", camFps)) } catch (_: Throwable) {} }
    }

    private fun stopPeer(v: String, closeCamIfIdle: Boolean = true) {
        timeouts.remove(v)?.let { main.removeCallbacks(it) }
        peers.remove(v)?.let { try { it.pc.dispose() } catch (_: Throwable) {} }
        if (peers.values.none { it.mic }) try { AudioMic.stop() } catch (_: Throwable) {}
        if (closeCamIfIdle && peers.isEmpty()) closeCamera()
        if (peers.isEmpty() && avm == null) CrashReport.clear()
        lastStatus = if (peers.isEmpty()) "parado" else "transmitindo p/ ${peers.size}"
    }

    // ---------------- câmera (AVMCamera da BYD) ----------------
    /** Lista os codificadores de vídeo (AVC/HEVC) e o tamanho máximo — p/ planejar a gravação. */
    private fun encodersInfo(): String {
        val sb = StringBuilder("Codificadores de vídeo do carro:\n")
        try {
            val list = android.media.MediaCodecList(android.media.MediaCodecList.REGULAR_CODECS)
            var achou = false
            for (info in list.codecInfos) {
                if (!info.isEncoder) continue
                for (type in info.supportedTypes) {
                    val t = type.lowercase()
                    if (t != "video/avc" && t != "video/hevc" && t != "video/x-vnd.on2.vp8" && t != "video/x-vnd.on2.vp9") continue
                    achou = true
                    val vc = try { info.getCapabilitiesForType(type).videoCapabilities } catch (_: Throwable) { null }
                    val mw = vc?.supportedWidths?.upper ?: 0; val mh = vc?.supportedHeights?.upper ?: 0
                    val hw = if (android.os.Build.VERSION.SDK_INT >= 29) info.isHardwareAccelerated else !info.name.lowercase().contains("google") && !info.name.lowercase().contains("sw")
                    val nome = when (t) { "video/avc" -> "H.264"; "video/hevc" -> "H.265/HEVC"; "video/x-vnd.on2.vp8" -> "VP8"; else -> "VP9" }
                    sb.append("  ").append(nome).append(" · ").append(info.name).append(" · até ${mw}x$mh").append(if (hw) " (hardware)" else " (software)").append("\n")
                }
            }
            if (!achou) sb.append("  nenhum codificador de vídeo encontrado\n")
        } catch (t: Throwable) { sb.append("  erro: ${t.message}\n") }
        return sb.toString()
    }

    /**
     * SONDA DE GRAVAÇÃO (v183): descobre, para montar a gravação das 4 câmeras, (1) quais codificadores
     * de vídeo o carro tem e (2) quantas câmeras AVM abrem AO MESMO TEMPO e o tamanho de cada uma.
     * Abre e fecha rapidinho, sem exibir nada. Rodar com o carro parado/em P.
     */
    fun probeGravacao(ctx: Context): String {
        val sb = StringBuilder("================ SONDA DE GRAVAÇÃO (4 câmeras) ================\n")
        sb.append("v").append(try { ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionCode } catch (_: Throwable) { 0 }).append("\n\n")
        sb.append(encodersInfo()).append("\n")
        if (avm != null) { sb.append("Há uma câmera ao vivo aberta agora — feche o 'ao vivo' e rode de novo.\n"); return sb.toString() }
        val cls = bydClass("android.hardware.AVMCamera")
        if (cls == null) { sb.append("AVMCamera: ausente neste carro.\n================ FIM ================\n"); return sb.toString() }
        sb.append("Abrindo as câmeras (sem exibir) e mantendo abertas p/ testar o simultâneo:\n")
        val abertos = ArrayList<Any>()
        for (id in 0..5) {
            try {
                val obj = AvmOpen.abrir(cls, id, appCtx)
                if (obj == null) { sb.append("  id:$id — não abriu\n"); continue }
                val w = try { method(cls, "getPreviewWidth", 0)?.invoke(obj) as? Int ?: 0 } catch (_: Throwable) { 0 }
                val h = try { method(cls, "getPreviewHeight", 0)?.invoke(obj) as? Int ?: 0 } catch (_: Throwable) { 0 }
                abertos.add(obj)
                sb.append("  id:$id — ABRIU").append(if (w > 0) " · padrão ${w}x$h" else " · tamanho não informado (usaria 720x576)").append("\n")
            } catch (t: Throwable) { sb.append("  id:$id — erro ${t.javaClass.simpleName}: ${t.message}\n") }
        }
        sb.append("\n>> Abertas AO MESMO TEMPO: ").append(abertos.size).append(" câmera(s)\n")
        for (o in abertos) for (n in listOf("stopPreview", "close", "release")) try { method(o.javaClass, n, 0)?.invoke(o) } catch (_: Throwable) {}
        sb.append("(câmeras fechadas)\n================ FIM ================\n")
        return sb.toString()
    }

    /** Cria a AVMCamera tentando os construtores que existem em cada base (DiLink3 e DiLink5). */
    private fun instanciarAvm(cls: Class<*>, id: Int): Any? {
        val ctx = appCtx
        val conhecidas: List<Pair<Array<Class<*>>, Array<Any?>>> = buildList {
            add(arrayOf<Class<*>>(Int::class.javaPrimitiveType!!) to arrayOf<Any?>(id))
            add(arrayOf<Class<*>>() to arrayOf<Any?>())
            add(arrayOf<Class<*>>(Int::class.javaPrimitiveType!!, Int::class.javaPrimitiveType!!) to arrayOf<Any?>(id, 0))
            if (ctx != null) {
                add(arrayOf<Class<*>>(Context::class.java) to arrayOf<Any?>(ctx))
                add(arrayOf<Class<*>>(Context::class.java, Int::class.javaPrimitiveType!!) to arrayOf<Any?>(ctx, id))
            }
        }
        for ((tipos, args) in conhecidas) {
            try {
                val ctor = cls.getDeclaredConstructor(*tipos); ctor.isAccessible = true
                return ctor.newInstance(*args)
            } catch (_: NoSuchMethodException) { } catch (_: Throwable) { }
        }
        // Fallback: tenta QUALQUER construtor declarado (bases novas, ex.: Dolphin Mini GL).
        for (ctor in cls.declaredConstructors.sortedBy { it.parameterTypes.size }) {
            try {
                ctor.isAccessible = true
                var ok = true
                val args = ctor.parameterTypes.map { t ->
                    when {
                        t == Int::class.javaPrimitiveType || t == Integer::class.java -> id
                        t == Long::class.javaPrimitiveType || t == java.lang.Long::class.java -> id.toLong()
                        t == Boolean::class.javaPrimitiveType || t == java.lang.Boolean::class.java -> false
                        t == Context::class.java -> ctx
                        !t.isPrimitive -> null
                        else -> { ok = false; null }
                    }
                }.toTypedArray()
                if (!ok) continue
                return ctor.newInstance(*args)
            } catch (_: Throwable) { }
        }
        return null
    }

    private fun bydClass(name: String): Class<*>? = BydCam.klass(name)

    private fun method(cls: Class<*>, name: String, argc: Int): Method? =
        (cls.methods + cls.declaredMethods).firstOrNull { it.name == name && it.parameterTypes.size == argc }?.also { it.isAccessible = true }

    private fun cameraId(tag: String): Int {
        if (tag.startsWith("id:")) return tag.substring(3).toIntOrNull() ?: -1
        val info = bydClass("android.hardware.BmmCameraInfo") ?: return -1
        val getId = method(info, "getCameraId", 1) ?: return -1
        return try { getId.invoke(null, tag) as? Int ?: -1 } catch (_: Throwable) { -1 }
    }

    /** Câmeras que o carro declara (tags da BYD) + ids crus 0..5 pra testar uma a uma. */
    private fun panoTag(): String? = PANO_ORDER.firstOrNull { cameraId(it) >= 0 }
    private fun isStrip() = camH > 0 && camW.toFloat() / camH > 2.5f

    /** Geely usa o serviço de render bdstar (não a AVMCamera da BYD). */
    private fun isGeelyCam(): Boolean = try { appCtx?.let { Store.isGeely(it) && BdstarEvs.isAvailable() } ?: false } catch (_: Throwable) { false }

    fun listCams(): List<String> {
        // v229: Geely — "Todas/Frente/Esquerda/Direita" saem da imagem de GRAVAÇÃO (dvr) do bdstar, um 2×2
        // das 4 câmeras que NÃO mexe na 360 da tela do carro (é como o Centinela e o DualDashcam fazem).
        // A ré continua pelo caminho próprio (rvc), que já funcionava.
        // v230: a ré também sai do mesmo quadro (um anexo só por sessão — trocar de anexo travava o motor
        // de câmeras do carro, inclusive a câmera nativa da central).
        if (isGeelyCam()) return listOf("v:360", "v:front", "v:rear", "v:left", "v:right")
        // v232: Chery/DesaySV — sem AVMCamera; as câmeras vêm pelo Camera2 padrão (ids 4..7 no Jaecoo 7).
        // v236: com 2 ou mais câmeras, "c2:all" = todas juntas numa grade 2x2 (montada no carro).
        if (usaCamera2()) { val ids = c2Ids(); return (if (ids.size >= 2) listOf("c2:all") else emptyList()) + ids.map { "c2:$it" } }
        val out = ArrayList<String>(); val ids = HashSet<Int>()
        if (panoTag() != null) out.addAll(listOf("v:360", "v:front", "v:rear", "v:left", "v:right"))
        for (t in PRIORITY + arrayOf("dms", "face", "d954_h_m", "d954_h_s", "d954_l_m", "d954_l_s")) {
            val id = cameraId(t); if (id >= 0 && t !in out) { out += t; ids += id }
        }
        for (i in 0..5) if (i !in ids) out += "id:$i"
        return out
    }

    private fun ensurePipeline() {
        if (helper != null) return
        val f = factory!!
        val h = SurfaceTextureHelper.create("unlock-cam", egl!!.eglBaseContext) ?: throw IllegalStateException("SurfaceTextureHelper")
        val src = f.createVideoSource(false)
        val trk = f.createVideoTrack("cam0", src)
        helper = h; source = src; track = trk
        h.setTextureSize(1280, 720)
        src.capturerObserver.onCapturerStarted(true)
        // A câmera da BYD não avança o horário dos quadros: o WebRTC achava que eram repetidos e descartava
        // tudo depois do 1º (vídeo congelado, "envia 0 q/s"). Carimbamos cada quadro com o relógio do carro.
        synchronized(frameLock) { frameAlive = true }
        h.startListening { frame ->
            try {
                synchronized(frameLock) {
                    if (!frameAlive) return@startListening
                    frames.incrementAndGet()
                    val obs = source?.capturerObserver ?: return@startListening
                    val r = viewRect(viewKey, frame.buffer.width, frame.buffer.height)
                    if (r != null) {
                        // Uma câmera só do 360: recorta o pedaço dela (barato: é só a matriz da textura) e escala.
                        val ow = minOf(TILE_MAX_W, r[2]); val oh = (ow.toLong() * r[3] / r[2]).toInt() / 2 * 2
                        if (ow <= 0 || oh <= 0) return@startListening
                        val b = frame.buffer.cropAndScale(r[0], r[1], r[2], r[3], ow, oh)
                        try { obs.onFrameCaptured(org.webrtc.VideoFrame(b, frame.rotation, System.nanoTime())) }
                        finally { b.release() }
                    } else {
                        obs.onFrameCaptured(org.webrtc.VideoFrame(frame.buffer, frame.rotation, System.nanoTime()))
                    }
                }
            } catch (t: Throwable) { Log.w(TAG, "quadro: ${t.message}") }
        }
        lastFrames = frames.get()
        main.removeCallbacks(statsTick); main.postDelayed(statsTick, 2000)
    }

    /** Recorte (x, y, largura, altura) de uma câmera dentro da imagem do 360, ou null = imagem inteira. */
    private fun viewRect(key: String, fw: Int, fh: Int): IntArray? {
        if (key.isEmpty() || fw <= 0 || fh <= 0) return null
        return if (fw.toFloat() / fh > 2.5f) {
            val off = STRIP_OFF[key] ?: return null
            val cw = fw / 4
            intArrayOf((fw * off).toInt().coerceIn(0, fw - cw), 0, cw, fh)
        } else {
            val q = (if (camLabel == "g:dvr") GRID_Q_GEELY else GRID_Q)[key] ?: return null
            intArrayOf(q[0] * fw / 2, q[1] * fh / 2, fw / 2, fh / 2)
        }
    }

    /** Escolhe câmera real ou visão do 360 (frente/ré/esquerda/direita/360) sem reabrir a câmera à toa. */
    private fun selectCam(want0: String, size: String) {
        if (isGeelyCam()) {
            val want = when (want0) { "", "auto", "g:avm" -> "v:360"; "g:left" -> "v:left"; "g:right" -> "v:right"; "g:rvc" -> "v:rear"; else -> want0 }
            if (want.startsWith("v:")) {
                // v230: anexa o quadro "dvr" UMA vez; trocar de câmera é só recorte (nunca reanexa, nem por tamanho).
                if (camLabel != "g:dvr" || bdSurface?.isValid != true) openBdstar("g:dvr", size)
                viewKey = if (want == "v:360") "" else want
                camKey = want
            } else { if (camLabel != want || size != sizeMode) openBdstar(want, size) }
            applyAdapt(); return
        }
        if (usaCamera2()) {
            val ids = c2Ids()
            val want = when {
                want0 == "c2:all" && ids.size >= 2 -> want0
                want0.startsWith("c2:") && want0 != "c2:all" -> want0
                ids.size >= 2 -> "c2:all"
                else -> "c2:" + (ids.firstOrNull() ?: throw IllegalStateException("o carro não tem câmera (Camera2)"))
            }
            if (want == "c2:all") { if (!mosOn) openMosaico() }
            else if (c2Device == null || camLabel != want || size != sizeMode) openC2(want, size)
            viewKey = ""; camKey = want
            applyAdapt(); return
        }
        val pano = panoTag()
        val want = if ((want0 == "auto" || want0.isBlank()) && pano != null) "v:360" else want0
        if (want.startsWith("v:")) {
            val base = pano ?: throw IllegalStateException("este carro não tem câmera 360")
            if (avm == null || camLabel != base || size != sizeMode) openAvm(base, size)
            viewKey = if (want == "v:360") "" else want
            camKey = want
        } else {
            if (avm == null || (want != "auto" && want != camLabel) || size != sizeMode) openAvm(want, size)
            viewKey = ""; camKey = camLabel
        }
        applyAdapt()
    }

    private fun applyAdapt() {
        val w = camW; val h = camH
        if (w <= 0 || h <= 0) return
        if (viewKey.isNotEmpty()) {
            val strip = isStrip()
            val tw = if (strip) w / 4 else w / 2; val th = if (strip) h else h / 2
            val ow = minOf(TILE_MAX_W, tw); val oh = (ow.toLong() * th / tw).toInt() / 2 * 2
            source?.adaptOutputFormat(ow, oh, OUT_FPS)
        } else if (isStrip()) {
            val ow = minOf(w, GRID360_W); source?.adaptOutputFormat(ow, (ow.toLong() * h / w).toInt().coerceAtLeast(90) / 2 * 2, OUT_FPS)
        } else {
            val ow = minOf(w, OUT_W); source?.adaptOutputFormat(ow, (ow.toLong() * h / w).toInt().coerceAtLeast(90) / 2 * 2, OUT_FPS)
        }
    }

    /**
     * Geely: alimenta o pipeline WebRTC com a câmera do bdstar.render.engine.
     * Envolve a MESMA SurfaceTexture do WebRTC numa Surface e anexa pelo BdstarEvs — daí os quadros
     * seguem pro painel igual ao BYD, só trocando a fonte. want: "g:avm/rvc/left/right".
     */
    /** v231: a câmera ao vivo do Geely está anexada ao quadro dvr (a gravação espera ela fechar). */
    fun geelyEmUso(): Boolean = bdSurface != null

    private fun openBdstar(want: String, size: String) {
        val h = helper ?: throw IllegalStateException("pipeline")
        // v231: o quadro dvr só tem um dono. Se a gravação estiver com ele, pausa a gravação (volta ao fechar).
        try { if (RecCam.gravandoGeely()) { RecCam.stop(); appCtx?.let { RecordingService.desligar(it) }; CrashReport.mark("câmera: gravação pausada (ao vivo)") } } catch (_: Throwable) {}
        // v229: só "rvc" (ré) e "dvr" (2×2 das 4 câmeras, 1920×800). O "avm" era a 360 DA TELA do carro:
        // anexar nele fazia a 360 piscar e travava a câmera até reiniciar.
        val cam = if (want == "g:rvc") "rvc" else "avm"
        val prev = if (want == "g:rvc") "rvc" else "dvr"
        var w = if (prev == "dvr") 1920 else 1280; var hh = if (prev == "dvr") 800 else 720
        val m = if (prev == "dvr") null else Regex("^(\\d+)x(\\d+)$").find(size)   // dvr tem tamanho fixo
        if (m != null) { w = m.groupValues[1].toInt(); hh = m.groupValues[2].toInt() }
        // Libera a Surface anterior (troca de câmera) e monta a nova sobre a SurfaceTexture do WebRTC.
        // v231: anexa a Surface nova ANTES de soltar a antiga (o motor nunca fica com uma Surface morta).
        val velha = bdSurface
        h.setTextureSize(w, hh)
        val st: SurfaceTexture = h.surfaceTexture
        st.setDefaultBufferSize(w, hh)
        val surf = android.view.Surface(st)
        bdSurface = surf
        val okAttach = BdstarEvs.attach(surf, prev, cam)
        try { velha?.release() } catch (_: Throwable) {}
        if (!okAttach) throw IllegalStateException("bdstar.render.engine não aceitou a câmera '$cam'")
        camW = w; camH = hh; camLabel = want; viewKey = ""; camKey = want; sizeMode = if (m != null) size else "auto"
        Log.i(TAG, "câmera Geely $cam/$prev ${w}x$hh (bdstar) aberta")
    }

    private fun openAvm(want: String, size: String) {
        closeAvm()
        val h = helper ?: throw IllegalStateException("pipeline")
        val tag = if (want == "auto" || want.isBlank()) (PRIORITY.firstOrNull { cameraId(it) >= 0 } ?: "id:0") else want
        val id = cameraId(tag)
        if (id < 0) throw IllegalStateException("o carro não tem a câmera '$tag'")
        val cls = bydClass("android.hardware.AVMCamera") ?: throw IllegalStateException("este carro não tem a câmera da BYD (AVMCamera)")
        // v241: Google 100F — não disputa a câmera com o carro (ré/360 da tela abertas pelo sistema).
        val google = appCtx?.let { try { Store.isGoogle(it) } catch (_: Throwable) { false } } ?: false
        if (google && Cam100F.carroUsando()) throw IllegalStateException("a câmera está com o carro agora (${Cam100F.usuarioAtual()}) — tente de novo em instantes")
        // Escada de fábricas (DiLink3 e DiLink5): open(int)/getLocalCamera(int)/open(int,int)/
        // open(int,WatermarkRender)/construtor+open(). No DiLink5 o open(int) sozinho volta null.
        val obj: Any = AvmOpen.abrir(cls, id, appCtx) { Log.i(TAG, "abrir câmera id $id: $it") }
            ?: throw IllegalStateException("não consegui abrir a câmera da BYD (id $id)")
        avm = obj
        // v241: aviso de "devolva a câmera" (como o Connect Pulse) — o carro pede, a gente solta na hora.
        if (google) {
            val ok = Cam100F.registrarCeder(obj) { ev -> main.post { try { if (avm === obj) { closeAvm(); CrashReport.mark("câmera: o carro pediu a câmera ($ev) — soltamos") } } catch (_: Throwable) {} } }
            Log.i(TAG, "100F: aviso de ceder " + if (ok) "registrado" else "indisponível")
        }
        try { method(cls, "setCameraFps", 1)?.invoke(obj, 25) } catch (_: Throwable) {}
        // Tamanho padrão da câmera (antes de qualquer setPreviewSize).
        defW = try { method(cls, "getPreviewWidth", 0)?.invoke(obj) as? Int ?: 0 } catch (_: Throwable) { 0 }
        defH = try { method(cls, "getPreviewHeight", 0)?.invoke(obj) as? Int ?: 0 } catch (_: Throwable) { 0 }
        var w: Int; var hh: Int
        val m = Regex("^(\\d+)x(\\d+)$").find(size)
        if (m != null) { w = m.groupValues[1].toInt(); hh = m.groupValues[2].toInt() }
        else if (defW > 0 && defH > 0) { w = defW; hh = defH }
        else if (tag in PANO) { w = 5120; hh = 960 }
        else { w = 720; hh = 576 }    // a câmera não informa o tamanho (0x0); 720x576 com H264 foi a melhor imagem no Dolphin
        if (m != null || defW <= 0 || defH <= 0) try { method(cls, "setPreviewSize", 2)?.invoke(obj, w, hh) } catch (_: Throwable) {}
        sizeMode = if (m != null) size else "auto"
        // O buffer da imagem PRECISA ter o mesmo tamanho que a câmera desenha (senão não chega quadro).
        h.setTextureSize(w, hh)
        val st: SurfaceTexture = h.surfaceTexture
        st.setDefaultBufferSize(w, hh)
        var bound = false
        for (mName in listOf("addTexture", "setTexture")) {
            val mm = (cls.methods + cls.declaredMethods).firstOrNull { it.name == mName && it.parameterTypes.size == 2 && it.parameterTypes[0] == SurfaceTexture::class.java } ?: continue
            mm.isAccessible = true
            try { if (mm.invoke(obj, st, 0) != false) bound = true } catch (_: Throwable) {}
        }
        // v241: 100F não tem addTexture — liga por addPreviewSurface(Surface, 0) (faixa inteira).
        if (!bound) {
            val sf = android.view.Surface(st)
            if (Cam100F.ligarSurface(obj, sf, 0)) { bound = true; avmSurface = sf } else try { sf.release() } catch (_: Throwable) {}
        }
        if (!bound) throw IllegalStateException("não consegui ligar a imagem da câmera")
        // v241: se o carro já está com a câmera em preview (360 na tela), só pega carona — não reinicia.
        avmIniciouPreview = true
        if (google && Cam100F.emPreview(obj) == true) avmIniciouPreview = false
        else if (method(cls, "startPreview", 0)?.invoke(obj) == false) throw IllegalStateException("startPreview falhou")
        camW = w; camH = hh; camLabel = tag
        viewKey = ""; camKey = tag
        Log.i(TAG, "câmera $tag (id $id) ${w}x$hh (padrão ${defW}x$defH) aberta")
    }

    // ---------------- v232: câmera pelo Camera2 (Chery / DesaySV) ----------------
    @Volatile private var c2Device: android.hardware.camera2.CameraDevice? = null
    @Volatile private var c2Session: android.hardware.camera2.CameraCaptureSession? = null
    @Volatile private var c2Surface: android.view.Surface? = null
    private var c2Thread: android.os.HandlerThread? = null

    private fun usaCamera2(): Boolean = try {
        bydClass("android.hardware.AVMCamera") == null && !isGeelyCam() && c2Ids().isNotEmpty()
    } catch (_: Throwable) { false }

    private fun c2Ids(): List<String> = try {
        val cm = appCtx?.getSystemService(Context.CAMERA_SERVICE) as? android.hardware.camera2.CameraManager
        cm?.cameraIdList?.toList() ?: emptyList()
    } catch (_: Throwable) { emptyList() }

    @android.annotation.SuppressLint("MissingPermission")
    private fun openC2(want: String, size: String) {
        closeAvm()
        val ctx = appCtx ?: throw IllegalStateException("contexto")
        val h = helper ?: throw IllegalStateException("pipeline")
        val id = want.removePrefix("c2:")
        val cm = ctx.getSystemService(Context.CAMERA_SERVICE) as android.hardware.camera2.CameraManager
        val map = cm.getCameraCharacteristics(id).get(android.hardware.camera2.CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val sizes = map?.getOutputSizes(SurfaceTexture::class.java)?.toList() ?: emptyList()
        val m = Regex("^(\\d+)x(\\d+)$").find(size)
        val pick = if (m != null) android.util.Size(m.groupValues[1].toInt(), m.groupValues[2].toInt())
            else sizes.filter { it.width <= 1280 }.maxByOrNull { it.width * it.height } ?: sizes.minByOrNull { it.width * it.height } ?: android.util.Size(1280, 960)
        val w = pick.width; val hh = pick.height
        h.setTextureSize(w, hh)
        val st: SurfaceTexture = h.surfaceTexture
        st.setDefaultBufferSize(w, hh)
        val surf = android.view.Surface(st)
        val th = android.os.HandlerThread("ubyd-c2").also { it.start() }
        val hd = android.os.Handler(th.looper)
        val latch = java.util.concurrent.CountDownLatch(1)
        var erro: String? = null
        cm.openCamera(id, object : android.hardware.camera2.CameraDevice.StateCallback() {
            override fun onOpened(d: android.hardware.camera2.CameraDevice) {
                c2Device = d
                try {
                    @Suppress("DEPRECATION")
                    d.createCaptureSession(listOf(surf), object : android.hardware.camera2.CameraCaptureSession.StateCallback() {
                        override fun onConfigured(sess: android.hardware.camera2.CameraCaptureSession) {
                            try {
                                val rb = d.createCaptureRequest(android.hardware.camera2.CameraDevice.TEMPLATE_PREVIEW)
                                rb.addTarget(surf)
                                sess.setRepeatingRequest(rb.build(), null, hd)
                                c2Session = sess
                            } catch (t: Throwable) { erro = "pedido: ${t.message}" }
                            latch.countDown()
                        }
                        override fun onConfigureFailed(sess: android.hardware.camera2.CameraCaptureSession) { erro = "sessão recusada"; latch.countDown() }
                    }, hd)
                } catch (t: Throwable) { erro = "sessão: ${t.message}"; latch.countDown() }
            }
            override fun onDisconnected(d: android.hardware.camera2.CameraDevice) { try { d.close() } catch (_: Throwable) {}; if (c2Device === d) c2Device = null; latch.countDown() }
            override fun onError(d: android.hardware.camera2.CameraDevice, e: Int) { erro = "erro $e"; try { d.close() } catch (_: Throwable) {}; c2Device = null; latch.countDown() }
        }, hd)
        latch.await(6, java.util.concurrent.TimeUnit.SECONDS)
        if (c2Session == null) {
            try { c2Device?.close() } catch (_: Throwable) {}; c2Device = null
            try { surf.release() } catch (_: Throwable) {}; th.quitSafely()
            throw IllegalStateException("não abri a câmera $id pelo Camera2: ${erro ?: "sem resposta"}")
        }
        c2Surface = surf; c2Thread = th
        camW = w; camH = hh; camLabel = want; viewKey = ""; camKey = want; sizeMode = if (m != null) size else "auto"
        Log.i(TAG, "câmera Camera2 $id ${w}x$hh aberta")
    }

    private fun closeC2() {
        closeMosaico()
        try { c2Session?.close() } catch (_: Throwable) {}; c2Session = null
        try { c2Device?.close() } catch (_: Throwable) {}; c2Device = null
        try { c2Surface?.release() } catch (_: Throwable) {}; c2Surface = null
        try { c2Thread?.quitSafely() } catch (_: Throwable) {}; c2Thread = null
    }

    // ---------------- v236: todas as câmeras Camera2 juntas (grade 2x2, montada no carro) ----------------
    // Cada câmera entrega quadros pequenos (YUV) num ImageReader; copiamos cada um no seu quarto de uma imagem
    // I420 e mandamos essa imagem ao WebRTC 15 vezes por segundo. Câmera que não abrir fica preta (as outras seguem).
    private class C2Tile(val id: String, val k: Int) {
        var dev: android.hardware.camera2.CameraDevice? = null
        var sess: android.hardware.camera2.CameraCaptureSession? = null
        var reader: android.media.ImageReader? = null
        var last = 0L
    }
    private val mosTiles = ArrayList<C2Tile>()
    private var mosThread: android.os.HandlerThread? = null
    private var mosH: Handler? = null
    @Volatile private var mosOn = false
    private var mosTW = 640; private var mosTH = 480
    private var mosY = ByteArray(0); private var mosU = ByteArray(0); private var mosV = ByteArray(0)
    private val mosLock = Object()

    private fun yuvSizes(cm: android.hardware.camera2.CameraManager, id: String): List<android.util.Size> = try {
        cm.getCameraCharacteristics(id).get(android.hardware.camera2.CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            ?.getOutputSizes(android.graphics.ImageFormat.YUV_420_888)?.toList() ?: emptyList()
    } catch (_: Throwable) { emptyList() }

    private fun openMosaico() {
        closeAvm()
        val ctx = appCtx ?: throw IllegalStateException("contexto")
        val cm = ctx.getSystemService(Context.CAMERA_SERVICE) as android.hardware.camera2.CameraManager
        val ids = c2Ids().take(4)
        // tamanho de cada quadrado: 640 de largura, altura pela proporção da 1ª câmera
        val ref = yuvSizes(cm, ids.first()).filter { it.width <= 1280 }.maxByOrNull { it.width * it.height }
        mosTW = 640; mosTH = if (ref != null && ref.width > 0) ((640L * ref.height / ref.width).toInt() / 2 * 2).coerceIn(240, 640) else 480
        val W = mosTW * 2; val H = mosTH * 2
        synchronized(mosLock) {
            mosY = ByteArray(W * H) { 16.toByte() }; mosU = ByteArray(W * H / 4) { (-128).toByte() }; mosV = ByteArray(W * H / 4) { (-128).toByte() }
        }
        val th = android.os.HandlerThread("ubyd-c2m").also { it.start() }
        val hd = Handler(th.looper)
        mosThread = th; mosH = hd; mosOn = true
        val erros = ArrayList<String>()
        for ((k, id) in ids.withIndex()) {
            val t = C2Tile(id, k)
            try { abrirTile(cm, t, hd); synchronized(mosTiles) { mosTiles += t } }
            catch (e: Throwable) { erros += "$id: ${e.message}"; fecharTile(t) }
        }
        if (mosTiles.isEmpty()) { closeMosaico(); throw IllegalStateException("não abri nenhuma câmera (${erros.joinToString("; ")})") }
        if (erros.isNotEmpty()) Log.w(TAG, "mosaico: ${erros.joinToString("; ")}")
        camW = W; camH = H; camLabel = "c2:all"; viewKey = ""; camKey = "c2:all"; sizeMode = "auto"
        hd.post(mosTick)
        Log.i(TAG, "mosaico Camera2 ${mosTiles.size} câmera(s) ${W}x$H")
    }

    @android.annotation.SuppressLint("MissingPermission")
    private fun abrirTile(cm: android.hardware.camera2.CameraManager, t: C2Tile, hd: Handler) {
        val sizes = yuvSizes(cm, t.id)
        val sz = sizes.filter { it.width >= mosTW }.minByOrNull { it.width * it.height } ?: sizes.maxByOrNull { it.width * it.height } ?: android.util.Size(1280, 720)
        val rd = android.media.ImageReader.newInstance(sz.width, sz.height, android.graphics.ImageFormat.YUV_420_888, 3)
        t.reader = rd
        rd.setOnImageAvailableListener({ r ->
            val img = try { r.acquireLatestImage() } catch (_: Throwable) { null } ?: return@setOnImageAvailableListener
            try {
                val now = android.os.SystemClock.elapsedRealtime()
                if (mosOn && now - t.last >= 60) { t.last = now; copiarTile(img, t.k) }
            } catch (e: Throwable) { Log.w(TAG, "mosaico quadro: ${e.message}") } finally { img.close() }
        }, hd)
        val latch = java.util.concurrent.CountDownLatch(1)
        var erro: String? = null
        cm.openCamera(t.id, object : android.hardware.camera2.CameraDevice.StateCallback() {
            override fun onOpened(d: android.hardware.camera2.CameraDevice) {
                t.dev = d
                try {
                    @Suppress("DEPRECATION")
                    d.createCaptureSession(listOf(rd.surface), object : android.hardware.camera2.CameraCaptureSession.StateCallback() {
                        override fun onConfigured(sess: android.hardware.camera2.CameraCaptureSession) {
                            try {
                                val rb = d.createCaptureRequest(android.hardware.camera2.CameraDevice.TEMPLATE_PREVIEW)
                                rb.addTarget(rd.surface)
                                sess.setRepeatingRequest(rb.build(), null, hd)
                                t.sess = sess
                            } catch (e: Throwable) { erro = "pedido: ${e.message}" }
                            latch.countDown()
                        }
                        override fun onConfigureFailed(sess: android.hardware.camera2.CameraCaptureSession) { erro = "sessão recusada"; latch.countDown() }
                    }, hd)
                } catch (e: Throwable) { erro = "sessão: ${e.message}"; latch.countDown() }
            }
            override fun onDisconnected(d: android.hardware.camera2.CameraDevice) { try { d.close() } catch (_: Throwable) {}; if (t.dev === d) t.dev = null; latch.countDown() }
            override fun onError(d: android.hardware.camera2.CameraDevice, e: Int) { erro = "erro $e"; try { d.close() } catch (_: Throwable) {}; t.dev = null; latch.countDown() }
        }, hd)
        latch.await(6, java.util.concurrent.TimeUnit.SECONDS)
        if (t.sess == null) throw IllegalStateException(erro ?: "sem resposta")
    }

    /** Copia (com redução simples) um quadro YUV_420_888 para o quarto k da imagem I420. */
    private fun copiarTile(img: android.media.Image, k: Int) {
        val tw = mosTW; val th = mosTH; val W = tw * 2
        val iw = img.width; val ih = img.height
        val dx = (k % 2) * tw; val dy = (k / 2) * th
        val pl = img.planes
        synchronized(mosLock) {
            val y = pl[0].buffer; val ys = pl[0].rowStride; val yp = pl[0].pixelStride
            for (r in 0 until th) {
                val sr = (r.toLong() * ih / th).toInt() * ys; val o = (dy + r) * W + dx
                for (c in 0 until tw) mosY[o + c] = y.get(sr + (c.toLong() * iw / tw).toInt() * yp)
            }
            val cw = tw / 2; val chh = th / 2; val W2 = W / 2; val icw = iw / 2; val ich = ih / 2
            val u = pl[1].buffer; val v = pl[2].buffer; val us = pl[1].rowStride; val up = pl[1].pixelStride
            val vs = pl[2].rowStride; val vp = pl[2].pixelStride
            for (r in 0 until chh) {
                val srow = (r.toLong() * ich / chh).toInt(); val o = (dy / 2 + r) * W2 + dx / 2
                for (c in 0 until cw) {
                    val sc = (c.toLong() * icw / cw).toInt()
                    mosU[o + c] = u.get(srow * us + sc * up); mosV[o + c] = v.get(srow * vs + sc * vp)
                }
            }
        }
    }

    private val mosTick = object : Runnable {
        override fun run() {
            if (!mosOn) return
            try {
                val W = mosTW * 2; val H = mosTH * 2
                val b = org.webrtc.JavaI420Buffer.allocate(W, H)
                synchronized(mosLock) {
                    if (mosY.size == W * H) {
                        val dyb = b.dataY; val du = b.dataU; val dv = b.dataV
                        for (r in 0 until H) { dyb.position(r * b.strideY); dyb.put(mosY, r * W, W) }
                        for (r in 0 until H / 2) {
                            du.position(r * b.strideU); du.put(mosU, r * (W / 2), W / 2)
                            dv.position(r * b.strideV); dv.put(mosV, r * (W / 2), W / 2)
                        }
                    }
                }
                try {
                    synchronized(frameLock) {
                        if (frameAlive) { frames.incrementAndGet(); source?.capturerObserver?.onFrameCaptured(org.webrtc.VideoFrame(b, 0, System.nanoTime())) }
                    }
                } finally { b.release() }
            } catch (t: Throwable) { Log.w(TAG, "mosaico envio: ${t.message}") }
            mosH?.postDelayed(this, 1000L / OUT_FPS)
        }
    }

    private fun fecharTile(t: C2Tile) {
        try { t.sess?.close() } catch (_: Throwable) {}; t.sess = null
        try { t.dev?.close() } catch (_: Throwable) {}; t.dev = null
        try { t.reader?.close() } catch (_: Throwable) {}; t.reader = null
    }

    private fun closeMosaico() {
        if (!mosOn && mosTiles.isEmpty() && mosThread == null) return
        mosOn = false
        mosH?.removeCallbacks(mosTick)
        val ts = synchronized(mosTiles) { val c = ArrayList(mosTiles); mosTiles.clear(); c }
        for (t in ts) fecharTile(t)
        try { mosThread?.quitSafely() } catch (_: Throwable) {}
        mosThread = null; mosH = null
    }

    private fun closeAvm() {
        closeC2()
        val eraGeely = bdSurface != null
        try { bdSurface?.release() } catch (_: Throwable) {}
        bdSurface = null
        // v231: devolve o quadro dvr para a gravação, se o cliente deixou a gravação ligada.
        if (eraGeely) appCtx?.let { c -> main.postDelayed({ try { if (Store.recOn(c) && !RecCam.isRunning() && bdSurface == null) RecordingService.ligar(c) } catch (_: Throwable) {} }, 2000) }
        val o = avm ?: return
        avm = null
        val c = o.javaClass
        avmSurface?.let { sf -> Cam100F.soltarSurface(o, sf); try { sf.release() } catch (_: Throwable) {} }
        avmSurface = null
        try { helper?.surfaceTexture?.let { st -> c.methods.firstOrNull { it.name == "rmTexture" && it.parameterTypes.size == 2 }?.invoke(o, st, 0) } } catch (_: Throwable) {}
        // v241: se pegamos carona no preview do carro (360 na tela), não paramos o preview dele.
        for (n in if (avmIniciouPreview) listOf("stopPreview", "close") else listOf("close")) try { method(c, n, 0)?.invoke(o) } catch (_: Throwable) {}
        avmIniciouPreview = true
    }

    private fun closeCamera() {
        val had = avm != null
        // Primeiro corta a entrega de quadros (espera um quadro em andamento terminar), DEPOIS descarta.
        synchronized(frameLock) { frameAlive = false }
        closeAvm()
        main.removeCallbacks(statsTick)
        try { helper?.stopListening() } catch (_: Throwable) {}
        try { source?.capturerObserver?.onCapturerStopped() } catch (_: Throwable) {}
        try { track?.dispose() } catch (_: Throwable) {}
        try { source?.dispose() } catch (_: Throwable) {}
        try { helper?.dispose() } catch (_: Throwable) {}
        track = null; source = null; helper = null; camLabel = ""; camKey = ""; viewKey = ""
        if (had) Log.i(TAG, "câmera fechada")
    }

    private open class SdpAdapter : SdpObserver {
        override fun onCreateSuccess(sdp: SessionDescription) {}
        override fun onSetSuccess() {}
        override fun onCreateFailure(e: String?) {}
        override fun onSetFailure(e: String?) {}
    }
}
