package com.euler.catalog

import android.content.Context
import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Surface
import java.io.File
import java.lang.reflect.Method
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Gravação (v185, slice 1 — carro ligado):
 *
 * Duas fontes possíveis:
 *  - PANO/360: uma câmera só traz as 4 numa faixa (ré|esq|dir|frente) → remonto num 2x2.
 *  - 4 CÂMERAS separadas: quando o carro não expõe o pano (ex.: Dolphin GS), abro as 4
 *    câmeras e componho o 2x2 (cada uma num quadrante).
 * Em ambos: UM encoder H.264 de hardware → clipes .mp4 de 5 min.
 *
 * Saída VISÍVEL na memória principal: /Gravações/Carro ligado/<dia>/<clipe>.mp4
 * (fallback: pasta privada do app, se o carro não deixar gravar na raiz).
 * Armazenamento no limite: ao faltar ~500 MB do teto, apaga só o clipe mais antigo e
 * remove a pasta de dia vazia. Qualidade base: Econômica.
 */
object RecCam {
    private const val TAG = "RecCam"
    private const val PASTA = "Gravações"

    enum class Qual(val label: String, val bitrate: Int) {
        ECONOMICA("Econômica", 2_500_000),
        ALTA("Alta", 5_000_000),
        MAXIMA("Máxima", 10_000_000)
    }

    private const val FPS = 15
    private const val SEG_MS = 60 * 1000L   // v228: clipes de 1 min (eram 5) — abrem rápido no painel
    private const val KEYFRAME_S = 2
    private const val TILE_W = 720
    private const val TILE_H = 576
    private const val OUT_W0 = TILE_W * 2
    private const val OUT_H0 = TILE_H * 2
    private const val MARGIN_BYTES = 500L * 1024 * 1024
    private const val TEMP_PAUSE = 90
    private const val TEMP_RESUME = 85

    private val PANO_ORDER = listOf("pano_h", "pano_l", "byd_apa", "apa")
    // Slots do 2x2 (quadrante) na ordem canônica.
    private val SLOTS = listOf(
        Slot(0, 0, "frente"), Slot(1, 0, "direita"), Slot(0, 1, "ré"), Slot(1, 1, "esquerda")
    )
    private data class Slot(val qx: Int, val qy: Int, val nome: String)

    /** Uma câmera física (ou o pano) com sua própria textura. */
    private class Fonte(val tag: String, val id: Int) {
        var avm: Any? = null
        var oesTex = 0
        var st: SurfaceTexture? = null
        val ready = AtomicBoolean(false)
        val mtx = FloatArray(16)
        var w = 0; var h = 0
    }
    /** Um retângulo do 2x2: de qual fonte, qual fatia horizontal [u0,u1], em qual quadrante. */
    private data class Quad(val fonte: Int, val u0: Float, val u1: Float, val slot: Slot)

    // v231: Geely grava o quadro "dvr" do bdstar (1920×800, as 4 câmeras num 2×2) — como o Centinela.
    private var OUT_W = OUT_W0
    private var OUT_H = OUT_H0
    @Volatile private var geelyDvr = false
    private var geelySurf: Surface? = null
    @Volatile private var running = false
    // ---------- v234: SENTINELA (carro desligado, grava só quando há movimento) ----------
    @Volatile var sentinela = false; private set
    @Volatile var eventos = 0; private set
    @Volatile var ultimoMovimentoMs = 0L; private set
    private var ultChecDeslMs = 0L; private var ultDesl = true
    /** Avisado (thread da gravação) quando um evento do sentinela começa — o MonitorService manda ao painel. */
    @Volatile var aoMovimento: ((String) -> Unit)? = null
    private var evAtivo = false
    private var evInicioMs = 0L
    private var evFile: File? = null
    private var evBaseUs = -1L
    private var fmtSaida: MediaFormat? = null
    @Volatile private var saidaOk = false          // o encoder já soltou o formato (chegou quadro)
    private var fbo = 0; private var fboTex = 0
    private const val MW = 64; private const val MH = 48
    private var lumaAnt: ByteArray? = null
    private var ultimaChecagemMs = 0L
    private var seguidos = 0
    private const val EV_SOBRA_MS = 20_000L      // continua gravando 20 s depois do último movimento
    private const val EV_MIN_MS = 15_000L
    private const val EV_MAX_MS = 120_000L
    private fun limiarMov(): Double = when (appCtx?.let { Store.sentSens(it) } ?: 1) { 0 -> 0.06; 2 -> 0.012; else -> 0.025 }
    // v233: escada de tentativas quando a câmera "abre" mas não entrega imagem (Mini: 1133 clipes de 0 byte).
    //  0 = jeito normal (pano/4 câmeras no GL) · 1 = só a câmera do ao vivo, no GL (igual à câmera ao vivo)
    //  2 = só a câmera do ao vivo, direto no gravador. Sem imagem em 10 s → próximo degrau; no fim, para.
    @Volatile private var estagio = 0
    private var estagioDesdeMs = 0L
    @Volatile private var quadros = 0L          // quadros recebidos no degrau atual
    @Volatile var quadrosTotal = 0L; private set
    @Volatile var ultimoQuadroMs = 0L; private set
    private const val SEM_IMAGEM_MS = 10_000L
    private const val ESPERA_FALHA_MS = 10 * 60_000L
    /** Pode tentar gravar agora? (depois de uma falha, só de novo em 10 min) */
    fun podeTentar(ctx: Context): Boolean =
        System.currentTimeMillis() - ctx.getSharedPreferences("rec", Context.MODE_PRIVATE).getLong("falha_at", 0L) > ESPERA_FALHA_MS
    fun diag(ctx: Context): String {
        val p = ctx.getSharedPreferences("rec", Context.MODE_PRIVATE)
        val nomes = arrayOf("normal (GL)", "câmera do ao vivo (GL)", "câmera do ao vivo (direto)")
        return "Estado: $status · fonte: $modoFonte · jeito: ${nomes.getOrElse(estagio) { "?" }}\n" +
            "Quadros recebidos: $quadrosTotal" + (if (ultimoQuadroMs > 0) " (último há ${(System.currentTimeMillis() - ultimoQuadroMs) / 1000}s)" else "") + "\n" +
            "Jeito que funcionou neste carro: " + p.getInt("estagio_ok", -1).let { if (it < 0) "ainda nenhum" else nomes.getOrElse(it) { "?" } } + "\n" +
            "Última falha: " + p.getString("falha_msg", "nenhuma") + "\n" +
            "Áudio da cabine: " + (if (Store.recAudio(ctx)) RecAudio.estado else "desligado no painel") + " · clipes de ${Store.recSegMin(ctx)} min\n" +
            "Último erro ao iniciar: " + lastError.ifEmpty { "nenhum" }
    }
    @Volatile private var solo = false   // 1 câmera só → tela cheia (sem 2x2 com quadrantes pretos)
    @Volatile private var soloDirect = false // 1 câmera alimentando DIRETO o input surface do encoder (sem GL)
    private var soloAvm: Any? = null
    @Volatile var status = "parado"; private set
    @Volatile var lastError = ""; private set
    @Volatile private var clips = 0
    @Volatile private var modoFonte = "?"
    private var thread: HandlerThread? = null
    private var handler: Handler? = null

    private val fontes = ArrayList<Fonte>()
    private val quads = ArrayList<Quad>()
    private var avmCls: Class<*>? = null
    private var appCtx: Context? = null
    private var rootDir: File? = null

    // GL
    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglConfig: EGLConfig? = null
    private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var program = 0
    private var aPos = 0
    private var aTex = 0
    private var uST = 0
    private var posBuf: FloatBuffer? = null
    private val texBufCache = HashMap<String, FloatBuffer>()

    // encoder/muxer do segmento
    private var encoder: MediaCodec? = null
    private var inputSurface: Surface? = null
    private var muxer: MediaMuxer? = null
    private var segFile: File? = null   // v228: clipe aberto (para o faststart/miniatura ao fechar)
    private var muxTrack = -1
    private var muxStarted = false
    // v244: áudio da cabine no mesmo MP4 (só no modo carro ligado)
    private var audTrack = -1
    private var segVidUs = -1L       // pts do 1º quadro de vídeo escrito no clipe
    private var segVidNs = 0L        // horário (nanoTime) em que ele foi escrito
    private var audUltUs = -1L
    private var segStartMs = 0L
    private var segMs = SEG_MS      // v244: duração do clipe escolhida no painel (1 a 10 min)
    private var baseNs = 0L
    private var lastRenderNs = 0L
    private var budget = 0L
    private var bitrate = 0

    fun isRunning() = running
    fun gravandoGeely() = running && geelyDvr

    /** Status compacto para o painel do cliente (rec_get). */
    fun statusJson(ctx: Context): String {
        val root = recRoot(ctx, "ligado")
        val mb = try { dirSize(root) / (1024 * 1024) } catch (_: Throwable) { 0L }
        var freeMb = 0L; var totalMb = 0L
        try {
            val sf = android.os.StatFs(root.absolutePath)
            freeMb = sf.availableBytes / (1024 * 1024)
            totalMb = sf.totalBytes / (1024 * 1024)
        } catch (_: Throwable) {}
        return org.json.JSONObject()
            .put("on", Store.recOn(ctx))
            .put("running", running)
            .put("q", Store.recQuality(ctx).name)
            .put("gb", Store.recBudgetGb(ctx))
            .put("clips", clips)
            .put("mb", mb)
            .put("freeMb", freeMb)
            .put("totalMb", totalMb)
            .put("fonte", modoFonte)
            .put("sent", Store.sentOn(ctx))
            .put("sentSens", Store.sentSens(ctx))
            .put("sentAtivo", running && sentinela)
            .put("sentEventos", eventos)
            .put("audio", Store.recAudio(ctx))
            .put("audioEstado", RecAudio.estado)
            .put("seg", Store.recSegMin(ctx))
            .toString()
    }

    fun resumo(): String {
        if (!running) {
            return if (lastError.isNotEmpty()) "Parada. Último erro: $lastError" else "Gravação parada. $status"
        }
        val r = rootDir
        val mb = if (r != null) dirSize(r) / (1024 * 1024) else 0
        val gb = budget / (1024 * 1024 * 1024)
        val q = Store.recQuality(appCtx!!).label
        return "Gravando ($q · fonte: $modoFonte) · $clips clipe(s) · ${mb} MB de ~${gb} GB\nPasta: ${r?.absolutePath}\n$status"
    }

    // ---------------- ciclo de vida ----------------

    fun start(ctx: Context, modoSentinela: Boolean = false): String {
        if (running) return "já está gravando"
        appCtx = ctx.applicationContext
        sentinela = modoSentinela; evAtivo = false; lumaAnt = null; seguidos = 0; saidaOk = false; fmtSaida = null
        lastError = ""
        bitrate = Store.recQuality(ctx).bitrate
        budget = Store.recBudgetBytes(ctx)
        rootDir = recRoot(ctx, if (modoSentinela) "desligado" else "ligado")
        // v244: áudio da cabine junto (só com o carro ligado; o sentinela continua só com imagem)
        try { if (!modoSentinela && Store.recAudio(ctx)) RecAudio.iniciar() else RecAudio.parar() } catch (_: Throwable) {}
        limitarAoLivre()
        clips = 0
        try { limparVazios(ctx) } catch (_: Throwable) {}
        estagio = 0; quadros = 0; quadrosTotal = 0; ultimoQuadroMs = 0
        val t = HandlerThread("rec-cam"); t.start(); thread = t
        val h = Handler(t.looper); handler = h
        val done = java.util.concurrent.CountDownLatch(1)
        h.post {
            try {
                descobrirFontes()
                if (fontes.isEmpty()) throw IllegalStateException("nenhuma câmera encontrada neste carro")
                abrirSegmento()          // cria encoder + contexto EGL + programa + texturas das fontes
                // v242: se o jeito normal nem abre a câmera (ex.: Mini só com a ré), tenta JÁ os outros jeitos
                // aqui — antes a escada só rodava depois de começar, então o Mini nunca chegava neles.
                var erro: Throwable? = try { ligarFontes(); null } catch (e: Throwable) { e }
                if (erro != null && geelyDvr) throw erro
                while (erro != null && estagio < 2) { erro = try { avancarEstagio(semRelatorio = true); null } catch (e: Throwable) { e } }
                if (erro != null) throw erro
                // v233: começa no jeito que já funcionou neste carro (não perde 10-20 s toda vez)
                val ok = appCtx!!.getSharedPreferences("rec", Context.MODE_PRIVATE).getInt("estagio_ok", 0)
                if (!geelyDvr && ok > estagio) for (k in estagio + 1..ok) avancarEstagio(semRelatorio = true)
                estagioDesdeMs = System.currentTimeMillis()
                running = true
                status = "iniciando…"
                baseNs = System.nanoTime(); lastRenderNs = 0L
                h.post(tick)
            } catch (e: Throwable) {
                lastError = (e.message ?: e.javaClass.simpleName)
                try { pararInterno() } catch (_: Throwable) {}
            } finally { done.countDown() }
        }
        done.await()
        if (running) return "gravação iniciada (${Store.recQuality(ctx).label}, fonte: $modoFonte)"
        marcarFalha(ctx, "não iniciou: $lastError")
        try { CrashReport.teste(ctx, "Gravação — falha ao iniciar", false, "Erro: $lastError\nFonte: $modoFonte\nCâmeras: ${fontes.map { it.tag + "#" + it.id }}") } catch (_: Throwable) {}
        return "falha ao iniciar: $lastError"
    }

    fun stop(): String {
        if (!running && thread == null) return "já estava parado"
        val h = handler
        if (h != null) {
            val done = java.util.concurrent.CountDownLatch(1)
            h.post { try { pararInterno() } catch (_: Throwable) {} finally { done.countDown() } }
            try { done.await() } catch (_: Throwable) {}
        }
        thread?.quitSafely(); thread = null; handler = null
        status = "parado"
        return "gravação parada ($clips clipe(s))"
    }

    private val tick = object : Runnable {
        override fun run() {
            if (!running) return
            val h = handler ?: return
            try {
                val temp = maxTempC()
                if (temp >= TEMP_PAUSE) { status = "pausado (temperatura ${temp}°C)"; h.postDelayed(this, 5000); return }
                if (status.startsWith("pausado") && temp > TEMP_RESUME) { h.postDelayed(this, 1000); return }

                if (!sentinela && System.currentTimeMillis() - segStartMs >= segMs) rotacionarSegmento()

                val algumPronto = fontes.any { it.ready.get() } || (soloDirect && saidaOk)
                if (algumPronto) { quadros++; quadrosTotal++; ultimoQuadroMs = System.currentTimeMillis() }
                if (quadros == 0L && System.currentTimeMillis() - estagioDesdeMs > SEM_IMAGEM_MS) {
                    if (geelyDvr || estagio >= 2) { falhouSemImagem(); return }
                    avancarEstagio(semRelatorio = false); estagioDesdeMs = System.currentTimeMillis()
                    h.postDelayed(this, 100); return
                }
                if (quadros == 30L) appCtx?.getSharedPreferences("rec", Context.MODE_PRIVATE)?.edit()?.putInt("estagio_ok", estagio)?.apply()
                if (algumPronto && !soloDirect) {
                    val now = System.nanoTime()
                    if (lastRenderNs == 0L || now - lastRenderNs >= 1_000_000_000L / FPS) {
                        lastRenderNs = now
                        desenhar(now)
                        if (sentinela) checarMovimento()
                    }
                }
                if (sentinela) gerirEvento()
                drenar(false)
                status = if (sentinela) (if (evAtivo) "sentinela · gravando movimento" else "sentinela · vigiando") + " · $eventos evento(s)" else "gravando · $clips clipe(s)"
            } catch (e: Throwable) { Log.w(TAG, "tick: ${e.message}") }
            h.postDelayed(this, (1000 / FPS / 2).toLong().coerceAtLeast(10))
        }
    }

    // ---------------- descoberta das fontes ----------------

    private fun descobrirFontes() {
        fontes.clear(); quads.clear(); solo = false; soloDirect = false; soloAvm = null
        geelyDvr = false; OUT_W = OUT_W0; OUT_H = OUT_H0
        val c0 = appCtx
        if (c0 != null && Store.isGeely(c0) && BdstarEvs.isAvailable()) {
            if (LiveCam.geelyEmUso()) throw IllegalStateException("câmera aberta no app do cliente — a gravação volta quando fechar")
            geelyDvr = true; OUT_W = 1920; OUT_H = 800
            modoFonte = "Geely dvr 1920x800 (4 câmeras)"
            fontes.add(Fonte("g:dvr", -1))
            quads.add(Quad(0, 0f, 1f, SLOTS[0])); solo = true
            return
        }
        val cls = bydClass("android.hardware.AVMCamera") ?: throw IllegalStateException("este carro não tem a câmera da BYD (AVMCamera)")
        avmCls = cls
        val pano = PANO_ORDER.firstOrNull { cameraId(it) >= 0 }
        if (pano != null) {
            // 1 fonte: a faixa pano, fatiada nas 4 visões.
            modoFonte = "pano ($pano)"
            fontes.add(Fonte(pano, cameraId(pano)))
            // ré 0.00 | esq 0.25 | dir 0.50 | frente 0.75  → slots canônicos
            quads.add(Quad(0, 0.75f, 1.00f, SLOTS[0])) // frente
            quads.add(Quad(0, 0.50f, 0.75f, SLOTS[1])) // direita
            quads.add(Quad(0, 0.00f, 0.25f, SLOTS[2])) // ré
            quads.add(Quad(0, 0.25f, 0.50f, SLOTS[3])) // esquerda
            return
        }
        // v242: carro com UMA câmera (ex.: Dolphin Mini, só a ré): grava só ela, em tela cheia, do mesmo jeito
        // que o "ao vivo" abre. Antes tentava abrir 4 (ids crus 0..5) e a câmera de verdade não entregava imagem.
        // Só quando o PRÓPRIO carro diz que tem 1 câmera (BmmCameraInfo.getCameraNumbers) — assim os de 4 câmeras
        // sem faixa pano continuam como estavam.
        val temOutras = listOf("front", "left", "right").any { cameraId(it) >= 0 }
        val unica = listOf("rvs", "rear").firstOrNull { cameraId(it) >= 0 }
        val nCam = try { (bydClass("android.hardware.BmmCameraInfo")?.getMethod("getCameraNumbers")?.invoke(null) as? Number)?.toInt() ?: -1 } catch (_: Throwable) { -1 }
        if (!temOutras && unica != null && nCam in 1..1) {
            fontes.add(Fonte(unica, cameraId(unica)))
            quads.add(Quad(0, 0f, 1f, SLOTS[0])); solo = true
            modoFonte = "1 câmera [$unica#${cameraId(unica)}] (tela cheia)"
            return
        }
        // Sem pano: abre até 4 câmeras separadas. Tenta tags nomeadas; completa com ids crus 0..5.
        val usados = HashSet<Int>()
        for (tag in listOf("front", "rear", "left", "right", "rvs", "rf", "rear_l", "front_l")) {
            val id = cameraId(tag)
            if (id >= 0 && usados.add(id)) { fontes.add(Fonte(tag, id)); if (fontes.size >= 4) break }
        }
        var i = 0
        while (fontes.size < 4 && i <= 5) { if (usados.add(i)) fontes.add(Fonte("id:$i", i)); i++ }
        modoFonte = "4 câmeras [" + fontes.joinToString(", ") { it.tag + "#" + it.id } + "]" + (if (nCam >= 0) " · o carro diz $nCam câmera(s)" else "")
        // cada fonte num quadrante, na ordem descoberta (o teste confirma a posição visualmente)
        for ((idx, f) in fontes.withIndex()) {
            if (idx >= SLOTS.size) break
            quads.add(Quad(idx, 0f, 1f, SLOTS[idx]))
        }
    }

    private fun ligarFontes(direto: Boolean = false) {
        if (geelyDvr) {
            val f = fontes[0]; val st = f.st ?: throw IllegalStateException("sem textura")
            f.w = 1920; f.h = 800; st.setDefaultBufferSize(f.w, f.h)
            val surf = Surface(st)
            if (!BdstarEvs.attach(surf, "dvr", "avm")) { try { surf.release() } catch (_: Throwable) {}; throw IllegalStateException("bdstar não aceitou o quadro dvr") }
            geelySurf = surf
            return
        }
        val cls = avmCls ?: throw IllegalStateException("sem classe AVMCamera")
        // v241: Google 100F — não disputa a câmera com o carro; se ele pedir de volta, a gravação para.
        val google = appCtx?.let { try { Store.isGoogle(it) } catch (_: Throwable) { false } } ?: false
        if (google && Cam100F.carroUsando()) throw IllegalStateException("a câmera está com o carro agora (${Cam100F.usuarioAtual()})")
        var abertas = 0
        for (f in fontes) {
            try {
                val obj: Any = AvmOpen.abrir(cls, f.id, appCtx) ?: continue
                f.avm = obj
                if (google) Cam100F.registrarCeder(obj) { ev ->
                    val c = appCtx
                    try { CrashReport.mark("gravação: o carro pediu a câmera ($ev) — parando") } catch (_: Throwable) {}
                    if (c != null) android.os.Handler(android.os.Looper.getMainLooper()).post { try { RecordingService.desligar(c) } catch (_: Throwable) {} }
                }
                try { method(cls, "setCameraFps", 1)?.invoke(obj, 25) } catch (_: Throwable) {}
                val dw = try { method(cls, "getPreviewWidth", 0)?.invoke(obj) as? Int ?: 0 } catch (_: Throwable) { 0 }
                val dh = try { method(cls, "getPreviewHeight", 0)?.invoke(obj) as? Int ?: 0 } catch (_: Throwable) { 0 }
                val isPano = f.tag in PANO_ORDER
                f.w = if (dw > 0) dw else if (isPano) 5120 else 720
                f.h = if (dh > 0) dh else if (isPano) 960 else 576
                if (dw <= 0 || dh <= 0) try { method(cls, "setPreviewSize", 2)?.invoke(obj, f.w, f.h) } catch (_: Throwable) {}
                val st = f.st ?: continue
                st.setDefaultBufferSize(f.w, f.h)
                var bound = false
                for (mName in listOf("addTexture", "setTexture")) {
                    val mm = (cls.methods + cls.declaredMethods).firstOrNull { it.name == mName && it.parameterTypes.size == 2 && it.parameterTypes[0] == SurfaceTexture::class.java } ?: continue
                    mm.isAccessible = true
                    try { if (mm.invoke(obj, st, 0) != false) bound = true } catch (_: Throwable) {}
                }
                // v241: 100F não tem addTexture — liga por addPreviewSurface(Surface, 0).
                if (!bound && google) { val sf = Surface(st); if (Cam100F.ligarSurface(obj, sf, 0)) bound = true else try { sf.release() } catch (_: Throwable) {} }
                if (!bound) { fecharAvm(obj); f.avm = null; continue }
                if (!(google && Cam100F.emPreview(obj) == true))
                    if (method(cls, "startPreview", 0)?.invoke(obj) == false) { fecharAvm(obj); f.avm = null; continue }
                abertas++
            } catch (_: Throwable) {}
        }
        if (abertas == 0) throw IllegalStateException("não consegui abrir nenhuma câmera (fonte: $modoFonte)")
        // 1 câmera só (ex.: Dolphin Mini GL): grava a câmera inteira, não num canto com 3 quadrantes pretos.
        val abertasIdx = fontes.withIndex().filter { it.value.avm != null }.map { it.index }
        if (direto && abertasIdx.isNotEmpty()) {
            solo = true; ligarSoloDireto(abertasIdx[0])
            if (!soloDirect) throw IllegalStateException("esta câmera não aceita gravar direto")
            return
        }
        if (modoFonte.startsWith("4 câmeras") && abertasIdx.size == 1) {
            val idx = abertasIdx[0]
            quads.clear(); quads.add(Quad(idx, 0f, 1f, SLOTS[0]))
            solo = true
            modoFonte = "1 câmera [" + fontes[idx].tag + "#" + fontes[idx].id + "] (tela cheia)"
            ligarSoloDireto(idx)
            if (soloDirect) modoFonte += " [direto]"
        }
    }

    /** 1 câmera (ex.: Dolphin Mini GL): tira o GL do input surface do encoder e manda a câmera
     *  renderizar DIRETO nele. No Mini GL o addTexture/SurfaceTexture "aceita" mas não entrega frames
     *  (mp4 de 0 byte); addPreviewSurface no input surface resolve. Se a API não existir, volta ao GL. */
    private fun ligarSoloDireto(idx: Int) {
        val f = fontes.getOrNull(idx) ?: return
        val obj = f.avm ?: return
        if (eglSurface != EGL14.EGL_NO_SURFACE) {
            try { EGL14.eglDestroySurface(eglDisplay, eglSurface) } catch (_: Throwable) {}
            eglSurface = EGL14.EGL_NO_SURFACE
        }
        soloAvm = obj
        soloDirect = apontarSoloPara(inputSurface)
        if (!soloDirect) { soloAvm = null; inputSurface?.let { makeWindow(it) } } // fallback: segue no GL
    }

    /** Aponta a câmera solo para um Surface (o input surface do encoder do segmento atual). */
    private fun apontarSoloPara(surface: Surface?): Boolean {
        val cls = avmCls ?: return false
        val obj = soloAvm ?: return false
        surface ?: return false
        try { method(cls, "stopPreview", 0)?.invoke(obj) } catch (_: Throwable) {}
        for (rm in listOf("rmPreviewSurface", "rmTexture")) {
            val m = (cls.methods + cls.declaredMethods).firstOrNull { it.name == rm } ?: continue
            try {
                m.isAccessible = true
                when {
                    m.parameterTypes.size == 1 && m.parameterTypes[0] == Int::class.javaPrimitiveType -> m.invoke(obj, 0)
                    m.parameterTypes.isEmpty() -> m.invoke(obj)
                }
            } catch (_: Throwable) {}
        }
        val add = (cls.methods + cls.declaredMethods).firstOrNull {
            (it.name == "setPreviewSurface" || it.name == "addPreviewSurface") &&
                it.parameterTypes.size == 2 && it.parameterTypes[0] == Surface::class.java
        } ?: return false
        add.isAccessible = true
        val ok = try { add.invoke(obj, surface, 0); true } catch (_: Throwable) { false }
        if (ok) try { method(cls, "startPreview", 0)?.invoke(obj) } catch (_: Throwable) {}
        return ok
    }

    private fun fecharAvm(o: Any) {
        val c = o.javaClass
        for (n in listOf("stopPreview", "close", "release")) try { method(c, n, 0)?.invoke(o) } catch (_: Throwable) {}
    }

    private fun desligarFontes() {
        try { geelySurf?.release() } catch (_: Throwable) {}
        geelySurf = null
        for (f in fontes) {
            val o = f.avm ?: continue
            try { f.st?.let { st -> o.javaClass.methods.firstOrNull { it.name == "rmTexture" && it.parameterTypes.size == 2 }?.invoke(o, st, 0) } } catch (_: Throwable) {}
            fecharAvm(o); f.avm = null
        }
    }

    // ---------------- GL ----------------

    private fun initEglContext() {
        val dpy = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val ver = IntArray(2); EGL14.eglInitialize(dpy, ver, 0, ver, 1)
        val attr = intArrayOf(
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT, EGLExt.EGL_RECORDABLE_ANDROID, 1, EGL14.EGL_NONE
        )
        val cfgs = arrayOfNulls<EGLConfig>(1); val n = IntArray(1)
        EGL14.eglChooseConfig(dpy, attr, 0, cfgs, 0, 1, n, 0)
        val cfg = cfgs[0] ?: throw IllegalStateException("sem EGLConfig")
        val ctx = EGL14.eglCreateContext(dpy, cfg, EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0)
        eglDisplay = dpy; eglConfig = cfg; eglContext = ctx
    }

    private fun makeWindow(surface: Surface) {
        eglSurface = EGL14.eglCreateWindowSurface(eglDisplay, eglConfig!!, surface, intArrayOf(EGL14.EGL_NONE), 0)
        EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)
    }

    private fun initProgramAndTextures() {
        program = buildProgram(VERT, FRAG)
        aPos = GLES20.glGetAttribLocation(program, "aPos")
        aTex = GLES20.glGetAttribLocation(program, "aTex")
        uST = GLES20.glGetUniformLocation(program, "uSTMatrix")
        posBuf = fb(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f))
        criarTexturas()
    }

    private fun criarTexturas() {
        for (f in fontes) {
            val tex = IntArray(1); GLES20.glGenTextures(1, tex, 0); f.oesTex = tex[0]
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, f.oesTex)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
            val st = SurfaceTexture(f.oesTex)
            st.setOnFrameAvailableListener({ f.ready.set(true) }, handler)
            f.st = st
        }
        for (q in quads) texBufCache[q.slot.nome] = fb(floatArrayOf(q.u0, 0f, 0f, 1f, q.u1, 0f, 0f, 1f, q.u0, 1f, 0f, 1f, q.u1, 1f, 0f, 1f))
    }

    private fun desenhar(nowNs: Long) {
        for (f in fontes) if (f.ready.getAndSet(false)) {
            try { f.st?.updateTexImage(); f.st?.getTransformMatrix(f.mtx) } catch (_: Throwable) {}
        }
        GLES20.glClearColor(0f, 0f, 0f, 1f); GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        GLES20.glUseProgram(program)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        val pb = posBuf!!; pb.position(0)
        GLES20.glEnableVertexAttribArray(aPos)
        GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 0, pb)
        val halfW = OUT_W / 2; val halfH = OUT_H / 2
        for (q in quads) {
            val f = fontes.getOrNull(q.fonte) ?: continue
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, f.oesTex)
            GLES20.glUniformMatrix4fv(uST, 1, false, f.mtx, 0)
            if (solo) GLES20.glViewport(0, 0, OUT_W, OUT_H)
            else GLES20.glViewport(q.slot.qx * halfW, (1 - q.slot.qy) * halfH, halfW, halfH)
            val tb = texBufCache[q.slot.nome]!!; tb.position(0)
            GLES20.glEnableVertexAttribArray(aTex)
            GLES20.glVertexAttribPointer(aTex, 4, GLES20.GL_FLOAT, false, 0, tb)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        }
        EGLExt.eglPresentationTimeANDROID(eglDisplay, eglSurface, nowNs - baseNs)
        EGL14.eglSwapBuffers(eglDisplay, eglSurface)
    }

    // ---------------- encoder / segmento ----------------

    private fun abrirSegmento() {
        // relê qualidade/armazenamento a cada clipe, pra mudança do painel valer sem reiniciar
        appCtx?.let { budget = Store.recBudgetBytes(it); bitrate = Store.recQuality(it).bitrate; segMs = Store.recSegMin(it) * 60_000L }
        val root = rootDir ?: recRoot(appCtx!!, "ligado").also { rootDir = it }
        limitarAoLivre()
        ensureSpace(root, budget)
        val now = Date()
        val dayDir = File(root, SimpleDateFormat("yyyy-MM-dd", Locale.US).format(now)); dayDir.mkdirs()
        val f = File(dayDir, SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.US).format(now) + ".mp4")

        val fmt = MediaFormat.createVideoFormat("video/avc", OUT_W, OUT_H)
        fmt.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
        fmt.setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
        fmt.setInteger(MediaFormat.KEY_FRAME_RATE, FPS)
        fmt.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, KEYFRAME_S)
        val enc = MediaCodec.createEncoderByType("video/avc")
        enc.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        val surf = enc.createInputSurface()
        enc.start()
        encoder = enc; inputSurface = surf

        segFile = if (sentinela) null else f
        // v233: o arquivo só nasce quando chega o primeiro quadro codificado (nada de clipe de 0 byte)
        muxer = null
        muxTrack = -1; muxStarted = false
        segStartMs = System.currentTimeMillis()

        if (eglContext == EGL14.EGL_NO_CONTEXT) {
            initEglContext(); makeWindow(surf); initProgramAndTextures()
        } else {
            if (!soloDirect) makeWindow(surf)   // solo direto: a câmera renderiza no surface, sem GL
        }
    }

    private fun rotacionarSegmento() {
        // solo direto: para a câmera antes de encerrar o stream, pra não empurrar frame num surface já liberado
        if (soloDirect) { val c = avmCls; val o = soloAvm; if (c != null && o != null) try { method(c, "stopPreview", 0)?.invoke(o) } catch (_: Throwable) {} }
        try { encoder?.signalEndOfInputStream(); drenar(true) } catch (_: Throwable) {}
        fecharSegmento()
        if (eglSurface != EGL14.EGL_NO_SURFACE) { EGL14.eglDestroySurface(eglDisplay, eglSurface); eglSurface = EGL14.EGL_NO_SURFACE }
        abrirSegmento()
        if (soloDirect) apontarSoloPara(inputSurface)   // re-aponta a câmera para o input surface do novo segmento
    }

    private fun fecharSegmento() {
        try { encoder?.stop() } catch (_: Throwable) {}
        try { encoder?.release() } catch (_: Throwable) {}
        encoder = null
        try { inputSurface?.release() } catch (_: Throwable) {}
        inputSurface = null
        try { if (muxStarted) muxer?.stop() } catch (_: Throwable) {}
        try { muxer?.release() } catch (_: Throwable) {}
        muxer = null
        if (muxStarted) { clips++; val f = segFile; val c = appCtx; if (f != null && c != null) Mp4Fast.posProcessar(c, f) }
        segFile = null
        muxStarted = false; muxTrack = -1; audTrack = -1; segVidUs = -1L; segVidNs = 0L; audUltUs = -1L
    }

    private fun drenar(ate: Boolean) {
        val enc = encoder ?: return
        val info = MediaCodec.BufferInfo()
        var espera = 0
        while (true) {
            val idx = try { enc.dequeueOutputBuffer(info, if (ate) 10000 else 0) } catch (_: Throwable) { break }
            if (idx == MediaCodec.INFO_TRY_AGAIN_LATER) { if (ate && espera++ < 300) continue else break }
            if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                fmtSaida = enc.outputFormat; saidaOk = true
                if (sentinela) continue          // sentinela: o arquivo só nasce num evento de movimento
                if (muxer == null) { val sf = segFile ?: break; sf.parentFile?.mkdirs(); muxer = MediaMuxer(sf.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4) }
                val m = muxer ?: break
                muxTrack = m.addTrack(enc.outputFormat)
                // v244: trilha de áudio (o formato do AAC sai logo no começo; espera até 1,5 s só no 1º clipe)
                audTrack = -1; segVidUs = -1L; segVidNs = 0L; audUltUs = -1L
                if (appCtx?.let { Store.recAudio(it) } == true) {
                    var w = 0
                    while (RecAudio.formato == null && RecAudio.estado.startsWith("abrindo") && w++ < 30) try { Thread.sleep(50) } catch (_: Throwable) {}
                    RecAudio.formato?.let { af -> audTrack = try { m.addTrack(af) } catch (_: Throwable) { -1 } }
                }
                m.start(); muxStarted = true
                continue
            }
            if (idx < 0) continue
            val buf = try { enc.getOutputBuffer(idx) } catch (_: Throwable) { null }
            if (buf != null && sentinela && info.size > 0 && (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                // começa o arquivo do evento no primeiro quadro-chave depois do movimento
                if (evAtivo && !muxStarted && (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0) {
                    val ef = evFile; val fm = fmtSaida
                    if (ef != null && fm != null) try {
                        ef.parentFile?.mkdirs()
                        val m = MediaMuxer(ef.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                        muxTrack = m.addTrack(fm); m.start(); muxer = m; muxStarted = true; evBaseUs = info.presentationTimeUs
                    } catch (_: Throwable) {}
                }
                if (muxStarted) {
                    buf.position(info.offset); buf.limit(info.offset + info.size)
                    val bi = MediaCodec.BufferInfo(); bi.set(0, info.size, (info.presentationTimeUs - evBaseUs).coerceAtLeast(0), info.flags)
                    try { muxer?.writeSampleData(muxTrack, buf.slice(), bi) } catch (_: Throwable) {}
                }
            } else if (buf != null && muxStarted && info.size > 0 && (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                buf.position(info.offset); buf.limit(info.offset + info.size)
                try { muxer?.writeSampleData(muxTrack, buf, info) } catch (_: Throwable) {}
                if (segVidUs < 0) { segVidUs = info.presentationTimeUs; segVidNs = System.nanoTime() }
            }
            try { enc.releaseOutputBuffer(idx, false) } catch (_: Throwable) {}
            if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break
        }
        escreverAudio()
    }

    /** v242: nunca reserva mais do que o carro tem (livre + o que as gravações já ocupam), com 1 GB de folga. */
    private fun limitarAoLivre() {
        try {
            val r = rootDir ?: return
            val cab = android.os.StatFs(r.absolutePath).availableBytes + dirSize(r) - 1024L * 1024L * 1024L
            if (cab > 0 && budget > cab) budget = cab
        } catch (_: Throwable) {}
    }

    /** v244: passa o áudio captado para o clipe aberto, alinhado ao 1º quadro de vídeo do clipe. */
    private fun escreverAudio() {
        val m = muxer
        if (sentinela || !muxStarted || audTrack < 0 || m == null || segVidUs < 0) {
            // sem clipe aberto com áudio: descarta o que é velho demais para não acumular
            val lim = System.nanoTime() - 3_000_000_000L
            while (true) { val q = RecAudio.fila.peek() ?: break; if (q.ns < lim) RecAudio.fila.poll() else break }
            return
        }
        val bi = MediaCodec.BufferInfo()
        while (true) {
            val q = RecAudio.fila.poll() ?: break
            if (q.ns < segVidNs) continue                       // captado antes do clipe começar
            val us = segVidUs + (q.ns - segVidNs) / 1000
            if (us <= audUltUs) continue                        // o MP4 exige horário crescente
            audUltUs = us
            bi.set(0, q.dados.size, us, 0)
            try { m.writeSampleData(audTrack, java.nio.ByteBuffer.wrap(q.dados), bi) } catch (_: Throwable) {}
        }
    }

    private fun pararInterno() {
        running = false
        try { RecAudio.parar() } catch (_: Throwable) {}
        if (evAtivo) try { fecharEvento() } catch (_: Throwable) {}
        try { if (fbo != 0) { GLES20.glDeleteFramebuffers(1, intArrayOf(fbo), 0); GLES20.glDeleteTextures(1, intArrayOf(fboTex), 0) } } catch (_: Throwable) {}
        fbo = 0; fboTex = 0
        try { desligarFontes() } catch (_: Throwable) {}
        try { encoder?.signalEndOfInputStream(); drenar(true) } catch (_: Throwable) {}
        fecharSegmento()
        for (f in fontes) { try { f.st?.setOnFrameAvailableListener(null) } catch (_: Throwable) {}; try { f.st?.release() } catch (_: Throwable) {} }
        fontes.clear(); quads.clear(); texBufCache.clear()
        soloDirect = false; soloAvm = null
        if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
            try { if (eglSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(eglDisplay, eglSurface) } catch (_: Throwable) {}
            try { if (eglContext != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(eglDisplay, eglContext) } catch (_: Throwable) {}
            try { EGL14.eglTerminate(eglDisplay) } catch (_: Throwable) {}
        }
        eglDisplay = EGL14.EGL_NO_DISPLAY; eglContext = EGL14.EGL_NO_CONTEXT; eglSurface = EGL14.EGL_NO_SURFACE
    }

    // ---------------- v234: sentinela ----------------

    /** Desenha a imagem atual num quadro minúsculo (64×48), lê o brilho e compara com o anterior. */
    private fun checarMovimento() {
        val agora = System.currentTimeMillis()
        if (agora - ultimaChecagemMs < 400) return
        ultimaChecagemMs = agora
        if (fbo == 0) {
            val t = IntArray(1); GLES20.glGenTextures(1, t, 0); fboTex = t[0]
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, fboTex)
            GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, MW, MH, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            val f = IntArray(1); GLES20.glGenFramebuffers(1, f, 0); fbo = f[0]
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo)
            GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, fboTex, 0)
        } else GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo)
        GLES20.glUseProgram(program)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        val pb = posBuf!!; pb.position(0)
        GLES20.glEnableVertexAttribArray(aPos)
        GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 0, pb)
        for (q in quads) {
            val f = fontes.getOrNull(q.fonte) ?: continue
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, f.oesTex)
            GLES20.glUniformMatrix4fv(uST, 1, false, f.mtx, 0)
            if (solo) GLES20.glViewport(0, 0, MW, MH) else GLES20.glViewport(q.slot.qx * MW / 2, (1 - q.slot.qy) * MH / 2, MW / 2, MH / 2)
            val tb = texBufCache[q.slot.nome] ?: continue; tb.position(0)
            GLES20.glEnableVertexAttribArray(aTex)
            GLES20.glVertexAttribPointer(aTex, 4, GLES20.GL_FLOAT, false, 0, tb)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        }
        val px = java.nio.ByteBuffer.allocateDirect(MW * MH * 4)
        GLES20.glReadPixels(0, 0, MW, MH, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, px)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        val luma = ByteArray(MW * MH)
        for (k in 0 until MW * MH) {
            val r = px.get(k * 4).toInt() and 0xFF; val g = px.get(k * 4 + 1).toInt() and 0xFF; val b = px.get(k * 4 + 2).toInt() and 0xFF
            luma[k] = ((r * 77 + g * 150 + b * 29) shr 8).toByte()
        }
        val ant = lumaAnt; lumaAnt = luma
        if (ant == null || agora - estagioDesdeMs < 8000) return       // a câmera ainda está acertando a exposição
        var mud = 0
        for (k in luma.indices) if (Math.abs((luma[k].toInt() and 0xFF) - (ant[k].toInt() and 0xFF)) > 28) mud++
        val frac = mud.toDouble() / luma.size
        // mudança na imagem inteira = luz (farol, nuvem, poste acendendo), não alguém chegando
        if (frac >= limiarMov() && frac < 0.55) { if (++seguidos >= 2) { ultimoMovimentoMs = agora; seguidos = 0 } } else seguidos = 0
    }

    private fun gerirEvento() {
        val agora = System.currentTimeMillis()
        val mov = agora - ultimoMovimentoMs < 1500
        // v241: carro ligado (ignição ou tela acesa) → não abre evento nem avisa; o serviço troca o modo em seguida.
        if (!evAtivo && mov) {
            if (agora - ultChecDeslMs > 2000) { ultChecDeslMs = agora; ultDesl = appCtx?.let { Store.carroDesligado(it) } ?: true }
            if (ultDesl) iniciarEvento() else ultimoMovimentoMs = 0L
        }
        else if (evAtivo) {
            val dur = agora - evInicioMs
            if ((agora - ultimoMovimentoMs > EV_SOBRA_MS && dur > EV_MIN_MS) || dur > EV_MAX_MS) fecharEvento()
        }
    }

    private fun iniciarEvento() {
        val root = rootDir ?: return
        try { ensureSpace(root, budget) } catch (_: Throwable) {}
        val now = Date()
        val dayDir = File(root, SimpleDateFormat("yyyy-MM-dd", Locale.US).format(now))
        evFile = File(dayDir, SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.US).format(now) + ".mp4")
        evAtivo = true; evInicioMs = System.currentTimeMillis(); evBaseUs = -1L; muxStarted = false; muxer = null
        eventos++
        try { encoder?.setParameters(android.os.Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) }) } catch (_: Throwable) {}
        try { aoMovimento?.invoke(SimpleDateFormat("HH:mm", Locale.US).format(now)) } catch (_: Throwable) {}
    }

    private fun fecharEvento() {
        evAtivo = false
        val f = evFile; evFile = null
        try { if (muxStarted) muxer?.stop() } catch (_: Throwable) {}
        try { muxer?.release() } catch (_: Throwable) {}
        muxer = null
        if (muxStarted) { clips++; val c = appCtx; if (f != null && c != null) Mp4Fast.posProcessar(c, f) }
        muxStarted = false; muxTrack = -1
    }

    // ---------------- v233: escada de tentativas ----------------

    /** Troca o jeito de pegar a imagem (roda na thread da gravação, com o contexto GL atual). */
    private fun avancarEstagio(semRelatorio: Boolean) {
        val de = estagio
        estagio++
        quadros = 0
        try { desligarFontes() } catch (_: Throwable) {}
        for (f in fontes) { try { f.st?.setOnFrameAvailableListener(null) } catch (_: Throwable) {}; try { f.st?.release() } catch (_: Throwable) {} }
        fontes.clear(); quads.clear(); texBufCache.clear()
        soloDirect = false; soloAvm = null
        // a câmera que o "ao vivo" abre primeiro (é a que comprovadamente mostra imagem)
        val tag = listOf("rvs", "rear", "front", "rf").firstOrNull { cameraId(it) >= 0 } ?: "id:0"
        val id = if (tag.startsWith("id:")) tag.removePrefix("id:").toInt() else cameraId(tag)
        fontes.add(Fonte(tag, id)); quads.add(Quad(0, 0f, 1f, SLOTS[0])); solo = true
        modoFonte = "1 câmera [$tag#$id] " + (if (estagio == 1) "(GL)" else "(direto)")
        if (eglSurface == EGL14.EGL_NO_SURFACE) inputSurface?.let { makeWindow(it) }
        criarTexturas()
        ligarFontes(direto = estagio >= 2)
        if (!semRelatorio) appCtx?.let { c -> try { CrashReport.mark("gravação: sem imagem no jeito $de → tentando $modoFonte") } catch (_: Throwable) {} }
    }

    private fun falhouSemImagem() {
        val c = appCtx
        val msg = "a câmera abre mas não entrega imagem (testados os 3 jeitos; última fonte: $modoFonte)"
        status = "parado — sem imagem da câmera"
        try { pararInterno() } catch (_: Throwable) {}
        if (c != null) {
            marcarFalha(c, msg)
            try { CrashReport.teste(c, "Gravação: câmera não entrega imagem", false, msg + "\nTenta de novo sozinha em 10 min.") } catch (_: Throwable) {}
            try { RecordingService.desligar(c) } catch (_: Throwable) {}
        }
    }

    private fun marcarFalha(ctx: Context, msg: String) {
        ctx.getSharedPreferences("rec", Context.MODE_PRIVATE).edit()
            .putLong("falha_at", System.currentTimeMillis()).remove("estagio_ok")
            .putString("falha_msg", SimpleDateFormat("dd/MM HH:mm", Locale.US).format(Date()) + " — " + msg).apply()
    }

    /** Apaga os clipes de 0 byte deixados pelas versões antigas (e pastas de dia que ficarem vazias). */
    fun limparVazios(ctx: Context): Int {
        var n = 0
        for (modo in listOf("ligado", "desligado")) {
            val root = try { recRoot(ctx, modo) } catch (_: Throwable) { continue }
            root.listFiles()?.forEach { dia ->
                if (!dia.isDirectory) return@forEach
                dia.listFiles()?.forEach { f -> if (f.isFile && f.name.endsWith(".mp4") && f.length() == 0L && f != segFile) { if (f.delete()) n++ } }
                if (dia.listFiles()?.isEmpty() == true) dia.delete()
            }
        }
        return n
    }

    // ---------------- armazenamento ----------------

    /** Pasta visível na memória principal: /Gravações/Carro ligado|desligado/ (fallback: pasta do app). */
    fun recRoot(ctx: Context, modo: String): File {
        val sub = if (modo == "desligado") "Carro desligado" else "Carro ligado"
        try {
            val ext = Environment.getExternalStorageDirectory()
            if (ext != null) {
                val d = File(File(ext, PASTA), sub)
                if ((d.exists() || d.mkdirs()) && podeEscrever(d)) return d
            }
        } catch (_: Throwable) {}
        val base = ctx.getExternalFilesDir(null) ?: ctx.filesDir
        val d = File(File(base, "gravacoes"), sub); d.mkdirs(); return d
    }

    private fun podeEscrever(d: File): Boolean = try { val t = File(d, ".w"); t.writeText("x"); t.delete(); true } catch (_: Throwable) { false }

    private fun dirSize(f: File): Long {
        var s = 0L; f.listFiles()?.forEach { s += if (it.isDirectory) dirSize(it) else it.length() }; return s
    }

    private fun clipesOrdenados(root: File): List<File> {
        val dias = root.listFiles()?.filter { it.isDirectory }?.sortedBy { it.name } ?: return emptyList()
        val out = ArrayList<File>()
        for (d in dias) d.listFiles()?.filter { it.isFile && it.name.endsWith(".mp4") }?.sortedBy { it.name }?.let { out.addAll(it) }
        return out
    }

    private fun ensureSpace(root: File, budget: Long) {
        var usado = dirSize(root); var guarda = 0
        while (usado + MARGIN_BYTES > budget && guarda++ < 100000) {
            val mais = clipesOrdenados(root).firstOrNull() ?: break
            val len = mais.length(); val dia = mais.parentFile
            if (!mais.delete()) break
            usado -= len
            if (dia != null && dia.listFiles()?.none { it.isFile && it.name.endsWith(".mp4") } != false) dia.delete()
        }
    }

    // ---------------- temperatura ----------------

    private fun maxTempC(): Int {
        var mx = -1000
        try {
            File("/sys/class/thermal").listFiles()?.forEach { z ->
                val f = File(z, "temp")
                if (f.exists()) {
                    val v = f.readText().trim().toLongOrNull() ?: return@forEach
                    val c = (if (v > 1000) v / 1000 else v).toInt()
                    if (c in -40..200 && c > mx) mx = c
                }
            }
        } catch (_: Throwable) {}
        return mx
    }

    // ---------------- reflexão BYD ----------------

    private fun bydClass(name: String): Class<*>? = BydCam.klass(name)

    private fun method(cls: Class<*>, name: String, argc: Int): Method? =
        (cls.methods + cls.declaredMethods).firstOrNull { it.name == name && it.parameterTypes.size == argc }?.also { it.isAccessible = true }

    private fun cameraId(tag: String): Int {
        if (tag.startsWith("id:")) return tag.substring(3).toIntOrNull() ?: -1
        val info = bydClass("android.hardware.BmmCameraInfo") ?: return -1
        val getId = method(info, "getCameraId", 1) ?: return -1
        return try { getId.invoke(null, tag) as? Int ?: -1 } catch (_: Throwable) { -1 }
    }

    private fun instanciarAvm(cls: Class<*>, id: Int): Any? {
        val ctx = appCtx
        // 1) assinaturas conhecidas, na ordem que já funciona no DiLink3/DiLink5 (não mexe nos carros atuais)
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
            try { val ctor = cls.getDeclaredConstructor(*tipos); ctor.isAccessible = true; return ctor.newInstance(*args) }
            catch (_: NoSuchMethodException) {} catch (_: Throwable) {}
        }
        // 2) fallback: tenta QUALQUER construtor declarado, montando os argumentos pelo tipo.
        //    Cobre bases novas (ex.: Dolphin Mini GL) cuja assinatura não estava na lista acima.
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
                        !t.isPrimitive -> null            // listener/handler/etc.: tenta null
                        else -> { ok = false; null }      // primitivo desconhecido: pula esse construtor
                    }
                }.toTypedArray()
                if (!ok) continue
                return ctor.newInstance(*args)
            } catch (_: Throwable) {}
        }
        return null
    }

    // ---------------- util GL ----------------

    private fun fb(a: FloatArray): FloatBuffer {
        val b = ByteBuffer.allocateDirect(a.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
        b.put(a); b.position(0); return b
    }

    private fun buildProgram(vs: String, fs: String): Int {
        val v = compile(GLES20.GL_VERTEX_SHADER, vs); val f = compile(GLES20.GL_FRAGMENT_SHADER, fs)
        val p = GLES20.glCreateProgram()
        GLES20.glAttachShader(p, v); GLES20.glAttachShader(p, f); GLES20.glLinkProgram(p)
        val st = IntArray(1); GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, st, 0)
        if (st[0] == 0) throw IllegalStateException("link shader: " + GLES20.glGetProgramInfoLog(p))
        return p
    }

    private fun compile(type: Int, src: String): Int {
        val s = GLES20.glCreateShader(type); GLES20.glShaderSource(s, src); GLES20.glCompileShader(s)
        val st = IntArray(1); GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, st, 0)
        if (st[0] == 0) throw IllegalStateException("compile shader: " + GLES20.glGetShaderInfoLog(s))
        return s
    }

    private const val VERT =
        "attribute vec4 aPos;\n" +
        "attribute vec4 aTex;\n" +
        "uniform mat4 uSTMatrix;\n" +
        "varying vec2 vTex;\n" +
        "void main(){ gl_Position = aPos; vTex = (uSTMatrix * aTex).xy; }\n"

    private const val FRAG =
        "#extension GL_OES_EGL_image_external : require\n" +
        "precision mediump float;\n" +
        "varying vec2 vTex;\n" +
        "uniform samplerExternalOES sTex;\n" +
        "void main(){ gl_FragColor = texture2D(sTex, vTex); }\n"
}
