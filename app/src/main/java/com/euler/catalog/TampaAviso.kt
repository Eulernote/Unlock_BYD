package com.euler.catalog

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.max
import kotlin.math.min

/**
 * v246 — aviso "Tampa aberta" (proposta D aprovada): painel escuro de 1/3 da tela nas cores da Upgrade Lab
 * + câmera lateral AO VIVO nos outros 2/3, com uma mira vermelha em volta da tampa.
 *
 * Quando: ao engatar D (vindo de P/N/R). Em P não avisa; em R nunca (a câmera de ré do carro precisa ficar visível).
 * Rapidez (< 1 s): a marcha é lida a cada 200 ms, e parado (P/N) a tampa já é PRÉ-CONFERIDA (ao ligar o carro,
 * ao tirar o carregador, a cada 4 s se estava aberta e a cada 40 s se estava fechada). No D, se a pré-conferência
 * ou o sensor dizem "aberta", o aviso sai na hora e a câmera só confirma depois.
 * Some sozinho: tampa fechou, "Entendi", voltou para P/R ou 45 s.
 * Como decide:
 *  1) sensor da tampa (PortaCarga), se o carro tiver e já estiver confirmado;
 *  2) câmera: abre a câmera registrada para o modelo SEM MOSTRAR, compara 3 quadros com as referências
 *     (fechada/aberta). Só se der "aberta" a tela aparece. Depois confere a cada 1,5 s e some quando fechar.
 * "Entendi" esconde até a próxima vez que engatar D/R. Voltar para P também fecha.
 */
object TampaAviso {
    private val ui = Handler(Looper.getMainLooper())
    @Volatile private var rodando = false
    @Volatile var ultimo = "ainda não verificou"; private set

    private const val DARK = "#12161C"
    private const val TEAL = "#5BB1A8"
    private const val MIRA = "#FF5A4E"

    // ---------------- vigia da marcha ----------------
    fun iniciar(ctx: Context) {
        if (rodando) return
        rodando = true
        val app = ctx.applicationContext
        Thread({
            var antes: Char? = null
            var nRef = 0
            var desligadoAntes = true
            var gunAntes = 0
            var ultPre = 0L
            while (rodando) {
                // v246: marcha lida a cada 200 ms (leitura local, barata) — o aviso tem que sair em < 1 s depois do D
                var espera = 200L
                try {
                    if (Store.carroDesligado(app)) { espera = 5000L; antes = null; desligadoAntes = true }
                    else {
                        if (nRef++ % 3000 == 0) try { TampaRef.atualizarSeVelha(app) } catch (_: Throwable) {}
                        // sensor do modelo (varredura por diferença): lido a cada ~1 s em paralelo, para estar pronto no D
                        if (nRef % 5 == 0 && !lendoSensor && TampaRef.sensorDoModelo(app) != null) {
                            lendoSensor = true
                            Thread { try { sensorModelo = TampaRef.lerSensorDoModelo(app) } catch (_: Throwable) {} finally { lendoSensor = false } }.start()
                        }
                        val g = Marcha.ler(app)
                        if (g != null) {
                            // só no D: no R o carro mostra a câmera de ré, e o aviso em tela cheia não pode cobri-la
                            if (g == 'D' && (antes == 'P' || antes == 'N' || antes == 'R')) verificar(app, "engatou D")
                            if (g == 'R') ui.post { fechar() }
                            if (g == 'P') ui.post { if (!preConferindo) fechar() }
                            // PRÉ-CONFERÊNCIA parado (P/N): já deixa a resposta pronta para o D ser instantâneo.
                            // Quando: ao ligar o carro, ao tirar o carregador e a cada 40 s parado.
                            if (g == 'P' || g == 'N') {
                                val gun = PortaCarga.gun()
                                val agora = System.currentTimeMillis()
                                val motivo = when {
                                    desligadoAntes -> "carro ligou"
                                    gunAntes >= 2 && gun in 0..1 -> "tirou o carregador"
                                    // aberta da última vez → confere de novo a cada 4 s (o motorista pode estar fechando agora)
                                    agora - ultPre > (if (preAberta == true) 4_000L else 40_000L) -> "parado"
                                    else -> null
                                }
                                if (gun >= 2) { preAberta = true; preQuando = agora }   // carregador ligado = tampa aberta
                                else if (motivo != null && agora - ultPre > 4_000L) { ultPre = agora; preConferir(app, motivo) }
                                gunAntes = gun
                            }
                            desligadoAntes = false
                            antes = g
                        } else espera = 1500L
                    }
                } catch (_: Throwable) {}
                try { Thread.sleep(espera) } catch (_: Throwable) {}
            }
        }, "tampa-marcha").apply { isDaemon = true; start() }
    }

    fun parar() { rodando = false; ui.post { fechar() } }

    // ---------------- verificação ----------------
    private var tela: FrameLayout? = null
    private var wmTela: WindowManager? = null
    private var tex: TextureView? = null
    private var cam: TampaCam? = null
    private var ref: TampaRef.Ref? = null
    @Volatile private var visivel = false
    private var verificando = false

    @Volatile private var lendoSensor = false
    @Volatile private var sensorModelo: Boolean? = null
    /** Sensor da tampa: o da BYD (PortaCarga) ou o do modelo achado pela varredura. */
    private fun sensorAgora(): Boolean? = PortaCarga.sensor() ?: sensorModelo

    // pré-conferência: resultado guardado (aberta?, quando)
    @Volatile private var preAberta: Boolean? = null
    @Volatile private var preQuando = 0L
    @Volatile private var preConferindo = false
    private const val PRE_VALIDA_MS = 120_000L

    /** Confere a tampa parado, sem mostrar nada, e guarda o resultado para o D. */
    fun preConferir(ctx: Context, motivo: String) {
        val app = ctx.applicationContext
        ui.post {
            if (verificando || tela != null) return@post
            val r = try { TampaRef.obter(app, internet = false) } catch (_: Throwable) { null } ?: return@post
            preConferindo = true
            ultimo = "pré-conferência ($motivo)"
            montar(app, r, mostrar = false)
            if (tela == null) preConferindo = false
        }
    }

    /** Também usado pelo botão "Testar o aviso" do menu oculto. */
    fun verificar(ctx: Context, motivo: String, forcarMostrar: Boolean = false) {
        val app = ctx.applicationContext
        ui.post {
            // uma pré-conferência em andamento vira a conferência do D (a câmera já está aberta)
            if (preConferindo && tela != null) { preConferindo = false; ultimo = "$motivo (câmera já aberta)" ; return@post }
            if (verificando || tela != null) return@post
            verificando = true
            val sensor = sensorAgora()
            val r = try { TampaRef.obter(app, internet = false) } catch (_: Throwable) { null }
            val pre = if (System.currentTimeMillis() - preQuando < PRE_VALIDA_MS) preAberta else null
            ultimo = "$motivo · sensor=${sensor ?: "sem"} · pré=${pre ?: "-"} · referência=${if (r != null) "sim (${r.fonte} seg ${r.seg})" else "não"}"
            if (sensor == false && !forcarMostrar) { verificando = false; return@post }
            if (r == null) {
                if (sensor == true || forcarMostrar) montar(app, null, mostrar = true)
                verificando = false; return@post
            }
            // já sabe que está aberta (sensor ou pré-conferência) → aviso NA HORA; a câmera confirma depois
            montar(app, r, mostrar = sensor == true || pre == true || forcarMostrar)
            if (visivel) try { VLog.add(app, "tampa aberta ao engatar — aviso na tela (${if (sensor == true) "sensor" else if (pre == true) "pré-conferência" else "teste"})") } catch (_: Throwable) {}
            verificando = false
        }
    }

    private fun montar(ctx: Context, r: TampaRef.Ref?, mostrar: Boolean) {
        ref = r
        val raiz = construirTela(ctx, r)
        val lp = WindowManager.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT,
            if (Build.VERSION.SDK_INT >= 26) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY else @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_FULLSCREEN or WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED or
                (if (mostrar) 0 else WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE),
            PixelFormat.TRANSLUCENT)
        raiz.alpha = if (mostrar) 1f else 0f
        val ok = adicionar(ctx, raiz, lp)
        if (!ok) { ultimo += " · não consegui desenhar na tela"; return }
        visivel = mostrar
        if (mostrar) { val t0 = tela; ui.postDelayed({ if (tela === t0) fechar() }, 45_000L) }
        if (r == null) return
        // câmera: abre quando a superfície da tela existir
        tex?.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
                Thread {
                    try {
                        val c = TampaCam.abrir(ctx, r.fonte, st)
                        ui.post { if (tela == null) c.close() else { cam = c; posicionar(); conferir(ctx, if (visivel) 0 else 3, 0, 0) } }
                    } catch (t: Throwable) {
                        ultimo += " · câmera: ${t.message}"
                        ui.post { if (!visivel) fechar() else mostrarSemCamera() }
                    }
                }.start()
            }
            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) { posicionar() }
            override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean = true
            override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
        }
    }

    /** Compara o quadro atual. [faltam] > 0 = fase escondida (decide com votos); 0 = já na tela (some quando fechar). */
    private fun conferir(ctx: Context, faltam: Int, votosAberta: Int, seguidasFechada: Int) {
        val r = ref ?: return
        val t = tex ?: return
        ui.postDelayed({
            if (tela == null) return@postDelayed
            val res = try {
                val c = cam ?: return@postDelayed
                val n = if (TampaCam.ehFaixa(c.w, c.h)) r.nSeg else 1
                val bw = TampaRef.LARG * max(1, n)
                val bh = max(1, (bw.toFloat() * c.h / c.w).toInt())
                val full: Bitmap = t.getBitmap(bw, bh) ?: return@postDelayed
                val rec = TampaRef.recorte(full, r.seg, n); full.recycle()
                val a = TampaRef.aberta(r, rec); rec.recycle(); a
            } catch (_: Throwable) { null }
            ultimo = ultimo.substringBefore(" · última:") + " · última: ${TampaRef.ultimaComparacao} → ${when (res) { true -> "ABERTA"; false -> "fechada"; null -> "?" }}"
            if (!visivel) {
                val v = votosAberta + if (res == true) 1 else 0
                val fechadas = (3 - faltam + 1) - v
                if (preConferindo) {
                    // parado: 2 quadros, guarda e fecha a câmera
                    if (faltam - 1 > 1) conferir(ctx, faltam - 1, v, 0)
                    else { preAberta = when (v) { 2 -> true; 0 -> false; else -> null }; preQuando = System.currentTimeMillis(); ultimo += " · pré: ${when (preAberta) { true -> "ABERTA"; false -> "fechada"; null -> "dúvida" }}"; fechar() }
                } else if (v >= 2 || sensorAgora() == true) { mostrarAgora(); conferir(ctx, 0, 0, 0) }
                else if (faltam - 1 > 0 && fechadas < 2) conferir(ctx, faltam - 1, v, 0)
                else { preAberta = false; preQuando = System.currentTimeMillis(); fechar() }
            } else {
                val f = if (res == false || sensorAgora() == false) seguidasFechada + 1 else 0
                if (f >= 2) fechar() else conferir(ctx, 0, 0, f)
            }
        }, if (!visivel && faltam == 3) 350L else if (!visivel) 150L else 1000L)
    }

    private fun mostrarAgora() {
        val t = tela ?: return
        visivel = true
        t.animate().alpha(1f).setDuration(200).start()
        try {
            val lp = t.layoutParams as WindowManager.LayoutParams
            lp.flags = lp.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
            wmTela?.updateViewLayout(t, lp)
        } catch (_: Throwable) {}
        try { VLog.add(t.context, "tampa aberta ao engatar — aviso na tela") } catch (_: Throwable) {}
        // nunca fica parado na tela: some sozinho em 45 s (o motorista já viu)
        ui.postDelayed({ if (tela === t) fechar() }, 45_000L)
    }

    private fun mostrarSemCamera() { tex?.visibility = View.INVISIBLE; tela?.findViewWithTag<View>("mira")?.visibility = View.GONE; tela?.findViewWithTag<View>("semcam")?.visibility = View.VISIBLE }

    fun fechar() {
        try { cam?.close() } catch (_: Throwable) {}
        cam = null
        preConferindo = false
        val t = tela ?: return
        try { wmTela?.removeView(t) } catch (_: Throwable) {}
        tela = null; wmTela = null; tex = null; visivel = false
    }

    private fun adicionar(ctx: Context, v: View, lp: WindowManager.LayoutParams): Boolean {
        val pode = try { android.provider.Settings.canDrawOverlays(ctx) } catch (_: Throwable) { true }
        if (pode) try { val wm = ctx.getSystemService(Context.WINDOW_SERVICE) as WindowManager; wm.addView(v, lp); tela = v as FrameLayout; wmTela = wm; return true } catch (_: Throwable) {}
        val acc = AutostartService.instance ?: return false
        if (Build.VERSION.SDK_INT < 22) return false
        return try {
            val wa = acc.getSystemService(Context.WINDOW_SERVICE) as WindowManager
            lp.type = WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
            wa.addView(v, lp); tela = v as FrameLayout; wmTela = wa; true
        } catch (_: Throwable) { false }
    }

    // ---------------- a tela (proposta D) ----------------
    private fun dp(ctx: Context, v: Float) = (v * ctx.resources.displayMetrics.density).toInt()

    private fun construirTela(ctx: Context, r: TampaRef.Ref?): FrameLayout {
        val raiz = FrameLayout(ctx).apply { setBackgroundColor(Color.parseColor("#07090b")) }
        val linha = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        raiz.addView(linha, FrameLayout.LayoutParams(-1, -1))

        // painel 1/3
        val painel = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL; setBackgroundColor(Color.parseColor(DARK))
            val p = dp(ctx, 36f); setPadding(p, p, p, p)
        }
        val icone = FrameLayout(ctx).apply { background = GradientDrawable().apply { setColor(Color.parseColor(TEAL)); cornerRadius = dp(ctx, 22f).toFloat() } }
        icone.addView(Tomada(ctx), FrameLayout.LayoutParams(dp(ctx, 54f), dp(ctx, 54f), Gravity.CENTER))
        painel.addView(icone, LinearLayout.LayoutParams(dp(ctx, 88f), dp(ctx, 88f)))
        painel.addView(TextView(ctx).apply {
            text = "Tampa aberta"; setTextColor(Color.WHITE); textSize = 40f; typeface = android.graphics.Typeface.DEFAULT_BOLD
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(ctx, 22f) })
        painel.addView(TextView(ctx).apply {
            text = "Carregamento / abastecimento. Feche a tampa antes de seguir."; setTextColor(Color.parseColor("#C4CDD3")); textSize = 22f
            setLineSpacing(0f, 1.2f)
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(ctx, 14f) })
        painel.addView(View(ctx), LinearLayout.LayoutParams(-1, 0, 1f))
        painel.addView(Button(ctx).apply {
            text = "Entendi"; isAllCaps = false; textSize = 24f; setTextColor(Color.parseColor("#0B1412")); typeface = android.graphics.Typeface.DEFAULT_BOLD
            background = GradientDrawable().apply { setColor(Color.parseColor(TEAL)); cornerRadius = dp(ctx, 16f).toFloat() }
            setOnClickListener { fechar() }
        }, LinearLayout.LayoutParams(-1, dp(ctx, 68f)))
        painel.addView(TextView(ctx).apply {
            text = "Upgrade Lab · câmera lateral " + (r?.lado ?: "direita"); setTextColor(Color.parseColor(TEAL)); textSize = 16f
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(ctx, 12f) })
        linha.addView(painel, LinearLayout.LayoutParams(0, -1, 1f))
        linha.addView(View(ctx).apply { setBackgroundColor(Color.parseColor(TEAL)) }, LinearLayout.LayoutParams(dp(ctx, 5f), -1))

        // câmera 2/3
        val caixa = FrameLayout(ctx).apply { clipChildren = true; setBackgroundColor(Color.BLACK); tag = "caixa" }
        val t = TextureView(ctx); tex = t
        caixa.addView(t, FrameLayout.LayoutParams(1, 1))
        caixa.addView(Mira(ctx).apply { tag = "mira" }, FrameLayout.LayoutParams(-1, -1))
        caixa.addView(TextView(ctx).apply {
            tag = "semcam"; visibility = if (r == null) View.VISIBLE else View.GONE
            text = "Confira a tampa de carregamento antes de seguir."; setTextColor(Color.parseColor("#C4CDD3")); textSize = 26f; gravity = Gravity.CENTER
            val p = dp(ctx, 40f); setPadding(p, p, p, p)
        }, FrameLayout.LayoutParams(-1, -1))
        if (r == null) t.visibility = View.INVISIBLE
        linha.addView(caixa, LinearLayout.LayoutParams(0, -1, 2f))
        caixa.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> posicionar() }
        return raiz
    }

    /** Coloca a imagem da câmera cobrindo a caixa, mostrando só o pedaço [seg] da faixa, e a mira na tampa. */
    private fun posicionar() {
        val t = tex ?: return; val r = ref ?: return; val c = cam ?: return
        val caixa = t.parent as? View ?: return
        val cw = caixa.width.toFloat(); val ch = caixa.height.toFloat()
        if (cw <= 0 || ch <= 0) return
        val n = if (TampaCam.ehFaixa(c.w, c.h)) max(1, r.nSeg) else 1
        val segW = c.w.toFloat() / n; val segH = c.h.toFloat()
        val esc = max(cw / segW, ch / segH)
        val dw = segW * esc; val dh = segH * esc
        val ox = (cw - dw) / 2f; val oy = (ch - dh) / 2f
        val s = if (n > 1 && r.seg in 1..n) r.seg - 1 else 0
        val lp = t.layoutParams as FrameLayout.LayoutParams
        lp.width = (dw * n).toInt(); lp.height = dh.toInt()
        t.layoutParams = lp
        t.translationX = ox - s * dw; t.translationY = oy
        val mira = (caixa as ViewGroup).findViewWithTag<Mira>("mira") ?: return
        mira.alvo(ox + (r.roi[0] + r.roi[2] / 2f) * dw, oy + (r.roi[1] + r.roi[3] / 2f) * dh, max(r.roi[2] * dw, r.roi[3] * dh) / 2f)
    }

    /** Mira: círculo vermelho com cruz, círculo tracejado e onda verde-água pulsando, etiqueta "TAMPA". */
    private class Mira(ctx: Context) : View(ctx) {
        private var cx = -1f; private var cy = -1f; private var raio = 0f; private var fase = 0f
        private val d = ctx.resources.displayMetrics.density
        private val verm = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor(MIRA); style = Paint.Style.STROKE; strokeWidth = 7 * d; strokeCap = Paint.Cap.ROUND }
        private val tr = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor(TEAL); style = Paint.Style.STROKE; strokeWidth = 2.5f * d; pathEffect = DashPathEffect(floatArrayOf(8 * d, 6 * d), 0f) }
        private val onda = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor(TEAL); style = Paint.Style.STROKE; strokeWidth = 4 * d }
        private val chip = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor(MIRA) }
        private val txt = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = 16 * d; isFakeBoldText = true; letterSpacing = 0.08f }
        private val anim = ValueAnimator.ofFloat(0f, 1f).apply { duration = 1800; repeatCount = ValueAnimator.INFINITE; addUpdateListener { fase = it.animatedValue as Float; invalidate() } }
        fun alvo(x: Float, y: Float, r: Float) { cx = x; cy = y; raio = max(r, 70 * d).coerceAtMost(220 * d); invalidate() }
        override fun onAttachedToWindow() { super.onAttachedToWindow(); if (Build.VERSION.SDK_INT < 26 || ValueAnimator.areAnimatorsEnabled()) anim.start() }
        override fun onDetachedFromWindow() { anim.cancel(); super.onDetachedFromWindow() }
        override fun onDraw(c: Canvas) {
            if (cx < 0) return
            onda.alpha = ((1f - fase) * 200).toInt(); c.drawCircle(cx, cy, raio * (1.35f + 0.35f * fase), onda)
            c.drawCircle(cx, cy, raio * 1.3f, tr)
            c.drawCircle(cx, cy, raio, verm)
            val a = raio * 0.55f; val b = raio * 1.5f
            c.drawLine(cx, cy - b, cx, cy - raio - a * 0.15f, verm); c.drawLine(cx, cy + raio + a * 0.15f, cx, cy + b, verm)
            c.drawLine(cx - b, cy, cx - raio - a * 0.15f, cy, verm); c.drawLine(cx + raio + a * 0.15f, cy, cx + b, cy, verm)
            val tw = txt.measureText("TAMPA"); val px = cx + raio * 0.55f; val py = cy - raio * 1.45f
            c.drawRoundRect(RectF(px, py - 22 * d, px + tw + 22 * d, py + 10 * d), 8 * d, 8 * d, chip)
            c.drawText("TAMPA", px + 11 * d, py + 1 * d, txt)
        }
    }

    /** Ícone de tomada (desenhado, sem emoji). */
    private class Tomada(ctx: Context) : View(ctx) {
        private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor(DARK); style = Paint.Style.STROKE; strokeWidth = ctx.resources.displayMetrics.density * 4.5f; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }
        override fun onDraw(c: Canvas) {
            val w = width.toFloat(); val h = height.toFloat(); val s = min(w, h) / 24f
            c.save(); c.translate((w - 24 * s) / 2, (h - 24 * s) / 2); c.scale(s, s)
            p.strokeWidth = 2f
            c.drawLine(7f, 7f, 7f, 3f, p); c.drawLine(17f, 7f, 17f, 3f, p); c.drawLine(12f, 18f, 12f, 21f, p)
            val path = Path().apply { moveTo(5f, 7f); lineTo(19f, 7f); lineTo(19f, 11f); arcTo(RectF(5f, 4f, 19f, 18f), 0f, 180f); close() }
            c.drawPath(path, p); c.restore()
        }
    }
}
