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
 * Gravação (v184, slice 1 — carro ligado):
 *
 * Fonte: o stream pano/360 da BYD (uma câmera só) traz as 4 câmeras numa faixa
 * (ré | esquerda | direita | frente). A gente remonta via GPU num 2x2 canônico
 * (frente TL, direita TR, ré BL, esquerda BR) e codifica com UM encoder H.264 de
 * hardware. Um encoder só = garantido que roda, independente de quantos o carro aguenta.
 *
 * Saída: clipes .mp4 de 5 min em pastas por dia, dentro do próprio carro
 * (getExternalFilesDir, sem nuvem). Ao faltar ~500 MB para o teto escolhido,
 * apaga SÓ o clipe mais antigo (nunca o dia inteiro) e, quando uma pasta de dia
 * esvazia, remove a pasta. Qualidade base: Econômica.
 */
object RecCam {
    private const val TAG = "RecCam"

    /** Qualidades de gravação (taxa do 2x2 ~1440x1152 @15fps). Base: Econômica. */
    enum class Qual(val label: String, val bitrate: Int) {
        ECONOMICA("Econômica", 2_500_000),
        ALTA("Alta", 5_000_000),
        MAXIMA("Máxima", 10_000_000)
    }

    private const val FPS = 15
    private const val SEG_MS = 5 * 60 * 1000L          // clipe de 5 min
    private const val KEYFRAME_S = 2
    private const val TILE_W = 720
    private const val TILE_H = 576
    private const val OUT_W = TILE_W * 2               // 1440
    private const val OUT_H = TILE_H * 2               // 1152
    private const val MARGIN_BYTES = 500L * 1024 * 1024 // folga de ~500 MB
    private const val TEMP_PAUSE = 90                   // °C: pausa acima disso
    private const val TEMP_RESUME = 85                  // °C: retoma abaixo disso

    // Faixa pano (ré|esq|dir|frente) → 2x2. off = início da fatia (0.25 de largura cada). qx/qy = quadrante (0=topo/esq).
    private data class View(val key: String, val off: Float, val qx: Int, val qy: Int)
    private val VIEWS = listOf(
        View("frente", 0.75f, 0, 0),
        View("direita", 0.50f, 1, 0),
        View("ré", 0.00f, 0, 1),
        View("esquerda", 0.25f, 1, 1)
    )

    private val PANO_ORDER = listOf("pano_h", "pano_l", "byd_apa", "apa")

    @Volatile private var running = false
    @Volatile var status = "parado"; private set
    @Volatile private var clips = 0
    private var thread: HandlerThread? = null
    private var handler: Handler? = null

    // estado da câmera (reflexão BYD)
    private var avm: Any? = null
    private var avmCls: Class<*>? = null
    private var appCtx: Context? = null

    // GL / EGL
    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglConfig: EGLConfig? = null
    private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var program = 0
    private var aPos = 0
    private var aTex = 0
    private var uST = 0
    private var oesTex = 0
    private var surfaceTexture: SurfaceTexture? = null
    private val stMatrix = FloatArray(16)
    private val frameReady = AtomicBoolean(false)
    private var posBuf: FloatBuffer? = null
    private val texBufs = HashMap<String, FloatBuffer>()

    // encoder / muxer do segmento atual
    private var encoder: MediaCodec? = null
    private var inputSurface: Surface? = null
    private var muxer: MediaMuxer? = null
    private var muxTrack = -1
    private var muxStarted = false
    private var segFile: File? = null
    private var segStartMs = 0L
    private var baseNs = 0L
    private var lastRenderNs = 0L
    private var budget = 0L
    private var bitrate = 0

    fun isRunning() = running

    fun resumo(): String {
        if (!running) return "Gravação parada. $status"
        val root = recRoot(appCtx ?: return status)
        val mb = dirSize(root) / (1024 * 1024)
        val gb = budget / (1024 * 1024 * 1024)
        return "Gravando (${Store.recQuality(appCtx!!).label}) · $clips clipe(s) · ${mb} MB usados de ~${gb} GB\n$status"
    }

    // ---------------- ciclo de vida ----------------

    fun start(ctx: Context): String {
        if (running) return "já está gravando"
        appCtx = ctx.applicationContext
        val q = Store.recQuality(ctx)
        bitrate = q.bitrate
        budget = Store.recBudgetBytes(ctx)
        clips = 0
        val t = HandlerThread("rec-cam"); t.start(); thread = t
        val h = Handler(t.looper); handler = h
        val err = StringBuilder()
        val done = java.util.concurrent.CountDownLatch(1)
        h.post {
            try {
                abrirCamera()
                initGL()
                abrirSegmento()
                bindCamera()
                running = true
                status = "iniciando…"
                baseNs = System.nanoTime(); lastRenderNs = 0L
                h.post(tick)
            } catch (e: Throwable) {
                err.append(e.message ?: e.javaClass.simpleName)
                try { pararInterno() } catch (_: Throwable) {}
            } finally { done.countDown() }
        }
        done.await()
        return if (running) "gravação iniciada (${q.label})" else "falha ao iniciar: $err"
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
                // proteção de temperatura
                val temp = maxTempC()
                if (temp >= TEMP_PAUSE) {
                    status = "pausado (temperatura ${temp}°C)"
                    h.postDelayed(this, 5000); return
                }
                if (status.startsWith("pausado") && temp > TEMP_RESUME) { h.postDelayed(this, 1000); return }

                // troca de clipe a cada 5 min
                if (System.currentTimeMillis() - segStartMs >= SEG_MS) { rotacionarSegmento() }

                if (frameReady.getAndSet(false)) {
                    val now = System.nanoTime()
                    if (lastRenderNs == 0L || now - lastRenderNs >= 1_000_000_000L / FPS) {
                        lastRenderNs = now
                        desenhar(now)
                    } else {
                        try { surfaceTexture?.updateTexImage() } catch (_: Throwable) {}
                    }
                }
                drenar(false)
                status = "gravando · $clips clipe(s)"
            } catch (e: Throwable) {
                Log.w(TAG, "tick: ${e.message}")
            }
            h.postDelayed(this, (1000 / FPS / 2).toLong().coerceAtLeast(10))
        }
    }

    // ---------------- câmera pano (reflexão BYD) ----------------

    private fun abrirCamera() {
        val cls = bydClass("android.hardware.AVMCamera") ?: throw IllegalStateException("este carro não tem a câmera da BYD (AVMCamera)")
        avmCls = cls
        val tag = PANO_ORDER.firstOrNull { cameraId(it) >= 0 }
            ?: throw IllegalStateException("este carro não expõe a câmera 360/pano (as 4 câmeras numa faixa)")
        val id = cameraId(tag)
        var obj: Any? = try { method(cls, "open", 1)?.invoke(null, id) } catch (_: Throwable) { null }
        if (obj == null || obj is Boolean) {
            obj = instanciarAvm(cls, id) ?: throw IllegalStateException("não consegui criar a câmera da BYD")
            val abriu = (try { method(cls, "open", 1)?.invoke(obj, id) } catch (_: Throwable) { null })
                ?: (try { method(cls, "open", 0)?.invoke(obj) } catch (_: Throwable) { null })
            if (abriu == false) throw IllegalStateException("câmera 360 ocupada (id $id)")
        }
        avm = obj
        try { method(cls, "setCameraFps", 1)?.invoke(obj, 25) } catch (_: Throwable) {}
        // A faixa pano costuma ser ~5120x960; a fatia por câmera é por fração, então o tamanho exato não importa.
        val defW = try { method(cls, "getPreviewWidth", 0)?.invoke(obj) as? Int ?: 0 } catch (_: Throwable) { 0 }
        val defH = try { method(cls, "getPreviewHeight", 0)?.invoke(obj) as? Int ?: 0 } catch (_: Throwable) { 0 }
        val w = if (defW > 0) defW else 5120
        val hh = if (defH > 0) defH else 960
        if (defW <= 0 || defH <= 0) try { method(cls, "setPreviewSize", 2)?.invoke(obj, w, hh) } catch (_: Throwable) {}
        panoW = w; panoH = hh
    }

    private var panoW = 5120
    private var panoH = 960

    private fun bindCamera() {
        val cls = avmCls ?: return
        val obj = avm ?: return
        val st = surfaceTexture ?: throw IllegalStateException("sem SurfaceTexture")
        st.setDefaultBufferSize(panoW, panoH)
        var bound = false
        for (mName in listOf("addTexture", "setTexture")) {
            val mm = (cls.methods + cls.declaredMethods).firstOrNull { it.name == mName && it.parameterTypes.size == 2 && it.parameterTypes[0] == SurfaceTexture::class.java } ?: continue
            mm.isAccessible = true
            try { if (mm.invoke(obj, st, 0) != false) bound = true } catch (_: Throwable) {}
        }
        if (!bound) throw IllegalStateException("não consegui ligar a imagem da câmera 360")
        if (method(cls, "startPreview", 0)?.invoke(obj) == false) throw IllegalStateException("startPreview falhou")
    }

    private fun fecharCamera() {
        val o = avm ?: return
        avm = null
        val c = o.javaClass
        try { surfaceTexture?.let { st -> c.methods.firstOrNull { it.name == "rmTexture" && it.parameterTypes.size == 2 }?.invoke(o, st, 0) } } catch (_: Throwable) {}
        for (n in listOf("stopPreview", "close")) try { method(c, n, 0)?.invoke(o) } catch (_: Throwable) {}
    }

    // ---------------- GL ----------------

    private fun initGL() {
        // 1) encoder + input surface primeiro (a janela EGL desenha no surface do encoder)
        // feito dentro de abrirSegmento(); aqui só o contexto + programa + textura OES + SurfaceTexture.
    }

    private fun initEglContext() {
        val dpy = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val ver = IntArray(2)
        EGL14.eglInitialize(dpy, ver, 0, ver, 1)
        val attr = intArrayOf(
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGLExt.EGL_RECORDABLE_ANDROID, 1, EGL14.EGL_NONE
        )
        val cfgs = arrayOfNulls<EGLConfig>(1); val n = IntArray(1)
        EGL14.eglChooseConfig(dpy, attr, 0, cfgs, 0, 1, n, 0)
        val cfg = cfgs[0] ?: throw IllegalStateException("sem EGLConfig")
        val ctxAttr = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE)
        val ctx = EGL14.eglCreateContext(dpy, cfg, EGL14.EGL_NO_CONTEXT, ctxAttr, 0)
        eglDisplay = dpy; eglConfig = cfg; eglContext = ctx
    }

    private fun makeWindow(surface: Surface) {
        val surfAttr = intArrayOf(EGL14.EGL_NONE)
        eglSurface = EGL14.eglCreateWindowSurface(eglDisplay, eglConfig!!, surface, surfAttr, 0)
        EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)
    }

    private fun initProgramAndTexture() {
        program = buildProgram(VERT, FRAG)
        aPos = GLES20.glGetAttribLocation(program, "aPos")
        aTex = GLES20.glGetAttribLocation(program, "aTex")
        uST = GLES20.glGetUniformLocation(program, "uSTMatrix")
        val tex = IntArray(1); GLES20.glGenTextures(1, tex, 0); oesTex = tex[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTex)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

        val st = SurfaceTexture(oesTex)
        st.setOnFrameAvailableListener({ frameReady.set(true) }, handler)
        surfaceTexture = st

        posBuf = fb(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f))
        for (v in VIEWS) {
            val a = v.off; val b = v.off + 0.25f
            texBufs[v.key] = fb(floatArrayOf(a, 0f, 0f, 1f,  b, 0f, 0f, 1f,  a, 1f, 0f, 1f,  b, 1f, 0f, 1f))
        }
    }

    private fun desenhar(nowNs: Long) {
        val st = surfaceTexture ?: return
        try { st.updateTexImage() } catch (_: Throwable) { return }
        st.getTransformMatrix(stMatrix)
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        GLES20.glUseProgram(program)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTex)
        GLES20.glUniformMatrix4fv(uST, 1, false, stMatrix, 0)
        val pb = posBuf!!
        pb.position(0)
        GLES20.glEnableVertexAttribArray(aPos)
        GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 0, pb)
        val halfW = OUT_W / 2; val halfH = OUT_H / 2
        for (v in VIEWS) {
            val vx = v.qx * halfW
            val vy = (1 - v.qy) * halfH   // GL: origem embaixo; qy=0 (topo) → metade de cima
            GLES20.glViewport(vx, vy, halfW, halfH)
            val tbuf = texBufs[v.key]!!; tbuf.position(0)
            GLES20.glEnableVertexAttribArray(aTex)
            GLES20.glVertexAttribPointer(aTex, 4, GLES20.GL_FLOAT, false, 0, tbuf)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        }
        EGLExt.eglPresentationTimeANDROID(eglDisplay, eglSurface, nowNs - baseNs)
        EGL14.eglSwapBuffers(eglDisplay, eglSurface)
    }

    // ---------------- encoder / segmento ----------------

    private fun abrirSegmento() {
        val ctx = appCtx!!
        val root = recRoot(ctx)
        ensureSpace(root, budget)
        val now = Date()
        val dayDir = File(root, SimpleDateFormat("yyyy-MM-dd", Locale.US).format(now)); dayDir.mkdirs()
        val f = File(dayDir, SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.US).format(now) + ".mp4")
        segFile = f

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

        muxer = MediaMuxer(f.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        muxTrack = -1; muxStarted = false
        segStartMs = System.currentTimeMillis()

        // contexto EGL na 1ª vez; depois só recria a janela (surface do novo encoder)
        if (eglContext == EGL14.EGL_NO_CONTEXT) {
            initEglContext()
            makeWindow(surf)
            initProgramAndTexture()
        } else {
            makeWindow(surf)
        }
    }

    private fun rotacionarSegmento() {
        try {
            encoder?.signalEndOfInputStream()
            drenar(true)
        } catch (_: Throwable) {}
        fecharSegmento()
        if (eglSurface != EGL14.EGL_NO_SURFACE) { EGL14.eglDestroySurface(eglDisplay, eglSurface); eglSurface = EGL14.EGL_NO_SURFACE }
        abrirSegmento()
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
        if (muxStarted) clips++
        muxStarted = false; muxTrack = -1
    }

    private fun drenar(ate: Boolean) {
        val enc = encoder ?: return
        val info = MediaCodec.BufferInfo()
        var espera = 0
        while (true) {
            val idx = try { enc.dequeueOutputBuffer(info, if (ate) 10000 else 0) } catch (_: Throwable) { break }
            if (idx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                if (ate && espera++ < 300) continue else break
            }
            if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                val m = muxer ?: break
                muxTrack = m.addTrack(enc.outputFormat); m.start(); muxStarted = true
                continue
            }
            if (idx < 0) continue
            val buf = try { enc.getOutputBuffer(idx) } catch (_: Throwable) { null }
            if (buf != null && muxStarted && info.size > 0 && (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                buf.position(info.offset); buf.limit(info.offset + info.size)
                try { muxer?.writeSampleData(muxTrack, buf, info) } catch (_: Throwable) {}
            }
            try { enc.releaseOutputBuffer(idx, false) } catch (_: Throwable) {}
            if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break
        }
    }

    private fun pararInterno() {
        running = false
        try { fecharCamera() } catch (_: Throwable) {}
        try { encoder?.signalEndOfInputStream(); drenar(true) } catch (_: Throwable) {}
        fecharSegmento()
        try { surfaceTexture?.setOnFrameAvailableListener(null) } catch (_: Throwable) {}
        try { surfaceTexture?.release() } catch (_: Throwable) {}
        surfaceTexture = null
        if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
            try { if (eglSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(eglDisplay, eglSurface) } catch (_: Throwable) {}
            try { if (eglContext != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(eglDisplay, eglContext) } catch (_: Throwable) {}
            try { EGL14.eglTerminate(eglDisplay) } catch (_: Throwable) {}
        }
        eglDisplay = EGL14.EGL_NO_DISPLAY; eglContext = EGL14.EGL_NO_CONTEXT; eglSurface = EGL14.EGL_NO_SURFACE
    }

    // ---------------- armazenamento ----------------

    fun recRoot(ctx: Context): File {
        val base = ctx.getExternalFilesDir(null) ?: ctx.filesDir
        val d = File(base, "gravacoes"); d.mkdirs(); return d
    }

    private fun dirSize(f: File): Long {
        var s = 0L
        f.listFiles()?.forEach { s += if (it.isDirectory) dirSize(it) else it.length() }
        return s
    }

    /** Todos os clipes do mais antigo ao mais novo (pastas por dia ordenadas, arquivos ordenados). */
    private fun clipesOrdenados(root: File): List<File> {
        val dias = root.listFiles()?.filter { it.isDirectory }?.sortedBy { it.name } ?: return emptyList()
        val out = ArrayList<File>()
        for (d in dias) d.listFiles()?.filter { it.isFile && it.name.endsWith(".mp4") }?.sortedBy { it.name }?.let { out.addAll(it) }
        return out
    }

    /** Mantém ~500 MB de folga para o teto: apaga o clipe mais antigo; some a pasta de dia vazia. */
    private fun ensureSpace(root: File, budget: Long) {
        var usado = dirSize(root)
        var guarda = 0
        while (usado + MARGIN_BYTES > budget && guarda++ < 100000) {
            val mais = clipesOrdenados(root).firstOrNull() ?: break
            val len = mais.length()
            val dia = mais.parentFile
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

    // ---------------- reflexão BYD (espelha LiveCam) ----------------

    private fun bydClass(name: String): Class<*>? {
        try { return Class.forName(name) } catch (_: Throwable) {}
        val jar = File("/system/framework/bmmcamera.jar")
        if (!jar.exists()) return null
        return try { Class.forName(name, true, dalvik.system.PathClassLoader(jar.absolutePath, RecCam::class.java.classLoader)) } catch (_: Throwable) { null }
    }

    private fun method(cls: Class<*>, name: String, argc: Int): Method? =
        (cls.methods + cls.declaredMethods).firstOrNull { it.name == name && it.parameterTypes.size == argc }?.also { it.isAccessible = true }

    private fun cameraId(tag: String): Int {
        val info = bydClass("android.hardware.BmmCameraInfo") ?: return -1
        val getId = method(info, "getCameraId", 1) ?: return -1
        return try { getId.invoke(null, tag) as? Int ?: -1 } catch (_: Throwable) { -1 }
    }

    private fun instanciarAvm(cls: Class<*>, id: Int): Any? {
        val ctx = appCtx
        val tentativas: List<Pair<Array<Class<*>>, Array<Any?>>> = buildList {
            add(arrayOf<Class<*>>(Int::class.javaPrimitiveType!!) to arrayOf<Any?>(id))
            add(arrayOf<Class<*>>() to arrayOf<Any?>())
            add(arrayOf<Class<*>>(Int::class.javaPrimitiveType!!, Int::class.javaPrimitiveType!!) to arrayOf<Any?>(id, 0))
            if (ctx != null) {
                add(arrayOf<Class<*>>(Context::class.java) to arrayOf<Any?>(ctx))
                add(arrayOf<Class<*>>(Context::class.java, Int::class.javaPrimitiveType!!) to arrayOf<Any?>(ctx, id))
            }
        }
        for ((tipos, args) in tentativas) {
            try { val ctor = cls.getDeclaredConstructor(*tipos); ctor.isAccessible = true; return ctor.newInstance(*args) }
            catch (_: NoSuchMethodException) {} catch (_: Throwable) {}
        }
        return null
    }

    // ---------------- util GL ----------------

    private fun fb(a: FloatArray): FloatBuffer {
        val b = ByteBuffer.allocateDirect(a.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
        b.put(a); b.position(0); return b
    }

    private fun buildProgram(vs: String, fs: String): Int {
        val v = compile(GLES20.GL_VERTEX_SHADER, vs)
        val f = compile(GLES20.GL_FRAGMENT_SHADER, fs)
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
