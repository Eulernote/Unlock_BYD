package com.euler.catalog

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.SurfaceTexture
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.TextureView
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import kotlin.math.max
import kotlin.math.min

/**
 * v246 — menu oculto › "Porta de carregamento": registrar, UMA VEZ POR MODELO, a tampa fechada e aberta.
 * 1) escolher a câmera que mostra a tampa (e o pedaço, se for a faixa do 360) e o lado;
 * 2) "Registrar FECHADA" com a tampa fechada; 3) abrir a tampa e "Registrar ABERTA";
 * 4) o app acha a tampa sozinho (mostra o quadro) → "Salvar para todos os <modelo>" manda ao servidor.
 */
class TampaCalibActivity : Activity() {
    private val TEAL = Color.parseColor("#5BB1A8")
    private val DARK = Color.parseColor("#12161C")
    private lateinit var tex: TextureView
    private lateinit var caixa: FrameLayout
    private lateinit var marca: Marca
    private lateinit var status: TextView
    private lateinit var segRow: LinearLayout
    private var cam: TampaCam? = null
    private var st: SurfaceTexture? = null
    private var fonte = ""
    private var seg = 0
    private var lado = "direita"
    private var fechada: Bitmap? = null
    private var aberta: Bitmap? = null
    private var roi: FloatArray? = null

    private lateinit var sStatus: TextView
    private lateinit var candRow: LinearLayout
    private var lidaF1: Map<String, String>? = null
    private var lidaF2: Map<String, String>? = null

    private fun dp(v: Float) = (v * resources.displayMetrics.density).toInt()

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        val raiz = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setBackgroundColor(DARK) }
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; val p = dp(20f); setPadding(p, p, p, p) }
        val sc = ScrollView(this).apply { addView(col) }
        raiz.addView(sc, LinearLayout.LayoutParams(0, -1, 1f))
        caixa = FrameLayout(this).apply { setBackgroundColor(Color.BLACK); clipChildren = true }
        raiz.addView(caixa, LinearLayout.LayoutParams(0, -1, 1.6f))
        tex = TextureView(this); caixa.addView(tex, FrameLayout.LayoutParams(1, 1))
        marca = Marca(this); caixa.addView(marca, FrameLayout.LayoutParams(-1, -1))
        caixa.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> posicionar() }

        val modelo = TampaRef.modelo(this).ifBlank { "(sem modelo cadastrado)" }
        col.addView(txt("Porta de carregamento", 26f, Color.WHITE, true))
        col.addView(txt("Referências do modelo: $modelo\nVale para todos os carros desse modelo.", 16f, Color.parseColor("#C4CDD3")))
        col.addView(txt("1. Câmera que mostra a tampa", 18f, TEAL, true, top = 18f))
        val fontesRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        col.addView(HorizontalScrollView(this).apply { addView(fontesRow) })
        segRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; visibility = View.GONE }
        col.addView(segRow)
        col.addView(txt("2. Lado da tampa", 18f, TEAL, true, top = 14f))
        val ladoRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        col.addView(ladoRow)
        lateinit var bDir: Button; lateinit var bEsq: Button
        bDir = btn("Direita") { lado = "direita"; marcar(bDir, true); marcar(bEsq, false) }
        bEsq = btn("Esquerda") { lado = "esquerda"; marcar(bDir, false); marcar(bEsq, true) }
        ladoRow.addView(bDir); ladoRow.addView(bEsq); marcar(bDir, true); marcar(bEsq, false)
        col.addView(txt("3. Fotos de referência", 18f, TEAL, true, top = 14f))
        col.addView(btn("Registrar tampa FECHADA") { fechada = foto(); calcular("fechada") })
        col.addView(btn("Abra a tampa e registre ABERTA") { aberta = foto(); calcular("aberta") })
        col.addView(btn("Salvar para todos os $modelo", destaque = true) { salvar() })
        col.addView(btn("Testar o aviso agora") { TampaAviso.verificar(this, "teste do menu", forcarMostrar = true) })
        status = txt("Escolha a câmera.", 16f, Color.parseColor("#C4CDD3"), top = 12f)
        col.addView(status)

        // v246: sensor da tampa — procura em todos os sinais que o carro expõe (BYD, android.car, DesaySV, settings)
        col.addView(txt("4. Sensor da tampa (opcional, mais rápido que a câmera)", 18f, TEAL, true, top = 22f))
        col.addView(txt("Sensor atual do modelo: ${TampaRef.sensorDesc(this)}", 14f, Color.parseColor("#C4CDD3")))
        col.addView(btn("Procurar sensor pelo NOME") {
            sStatus.text = "Lendo todos os sinais do carro…"
            Thread { val t = try { PortaVarredura.porNome(applicationContext) } catch (e: Throwable) { "falhou: ${e.message}" }; runOnUiThread { sStatus.text = t } }.start()
        })
        col.addView(btn("Diferença 1: tampa FECHADA → ler sinais") {
            sStatus.text = "Lendo (2 vezes, para descartar o que muda sozinho)… não mexa em nada."
            candRow.removeAllViews()
            Thread {
                val a = PortaVarredura.coletar(applicationContext); Thread.sleep(2500); val b = PortaVarredura.coletar(applicationContext)
                runOnUiThread { lidaF1 = a; lidaF2 = b; sStatus.text = "Fechada: ${a.size} sinais lidos. Agora ABRA a tampa e toque em Diferença 2." }
            }.start()
        })
        col.addView(btn("Diferença 2: tampa ABERTA → comparar") {
            val f1 = lidaF1; val f2 = lidaF2
            if (f1 == null || f2 == null) { sStatus.text = "Faça a Diferença 1 primeiro (tampa fechada)."; return@btn }
            sStatus.text = "Lendo com a tampa aberta…"
            Thread {
                val ab = PortaVarredura.coletar(applicationContext)
                val dif = PortaVarredura.diferenca(f1, f2, ab)
                runOnUiThread {
                    candRow.removeAllViews()
                    if (dif.isEmpty()) sStatus.text = "Nenhum sinal mudou só por abrir a tampa. Este modelo não expõe o sensor — fica a câmera."
                    else {
                        sStatus.text = "Mudaram ${dif.size} sinal(is) ao abrir a tampa. Toque no que é a tampa para salvar como sensor do modelo (feche e abra de novo para conferir o valor na tela):"
                        for ((k, vf, va) in dif.take(10)) candRow.addView(btn("${PortaVarredura.nome(k)}: $vf → $va") {
                            sStatus.text = "Salvando…"
                            Thread { val msg = TampaRef.salvarSensor(applicationContext, PortaVarredura.sensorJson(k, vf, va)); runOnUiThread { sStatus.text = msg } }.start()
                        })
                    }
                }
            }.start()
        })
        candRow = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(candRow)
        sStatus = txt("", 14f, Color.parseColor("#C4CDD3"), top = 8f)
        col.addView(sStatus)
        setContentView(raiz)

        tex.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(s: SurfaceTexture, w: Int, h: Int) { st = s; if (fonte.isNotBlank()) abrir() }
            override fun onSurfaceTextureSizeChanged(s: SurfaceTexture, w: Int, h: Int) {}
            override fun onSurfaceTextureDestroyed(s: SurfaceTexture): Boolean { st = null; return true }
            override fun onSurfaceTextureUpdated(s: SurfaceTexture) {}
        }
        Thread {
            val lista = try { TampaCam.fontes(applicationContext) } catch (_: Throwable) { emptyList() }
            val atual = try { TampaRef.obter(applicationContext) } catch (_: Throwable) { null }
            runOnUiThread {
                if (lista.isEmpty()) status.text = "Este carro não mostrou nenhuma câmera para o app."
                for ((f, nome) in lista) fontesRow.addView(btn(nome) { fonte = f; seg = 0; fechada = null; aberta = null; roi = null; marca.r = null; abrir() })
                if (atual != null) status.text = "Já existe referência deste modelo (${atual.fonte}, pedaço ${atual.seg}, lado ${atual.lado}). Registrar de novo substitui."
            }
        }.start()
    }

    private fun txt(t: String, sz: Float, cor: Int, negrito: Boolean = false, top: Float = 6f) = TextView(this).apply {
        text = t; textSize = sz; setTextColor(cor); if (negrito) typeface = android.graphics.Typeface.DEFAULT_BOLD
        layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(top) }
    }

    private fun btn(t: String, destaque: Boolean = false, f: () -> Unit) = Button(this).apply {
        text = t; isAllCaps = false; textSize = 17f
        setTextColor(if (destaque) Color.parseColor("#0B1412") else Color.WHITE)
        background = GradientDrawable().apply { setColor(if (destaque) TEAL else Color.parseColor("#1F2730")); cornerRadius = dp(12f).toFloat(); setStroke(dp(1f), TEAL) }
        layoutParams = LinearLayout.LayoutParams(-2, dp(56f)).apply { topMargin = dp(8f); rightMargin = dp(8f) }
        setPadding(dp(16f), 0, dp(16f), 0)
        setOnClickListener { f() }
    }

    private fun marcar(b: Button, on: Boolean) {
        b.background = GradientDrawable().apply { setColor(if (on) TEAL else Color.parseColor("#1F2730")); cornerRadius = dp(12f).toFloat(); setStroke(dp(1f), TEAL) }
        b.setTextColor(if (on) Color.parseColor("#0B1412") else Color.WHITE)
    }

    private fun abrir() {
        val s = st ?: return
        try { cam?.close() } catch (_: Throwable) {}; cam = null
        status.text = "Abrindo a câmera…"
        val f = fonte
        Thread {
            try {
                val c = TampaCam.abrir(applicationContext, f, s)
                runOnUiThread {
                    cam = c; posicionar()
                    val faixa = TampaCam.ehFaixa(c.w, c.h)
                    segRow.removeAllViews(); segRow.visibility = if (faixa) View.VISIBLE else View.GONE
                    if (faixa) {
                        seg = 1
                        val bs = ArrayList<Button>()
                        for (i in 1..4) { val b = btn("Pedaço $i") { seg = i; bs.forEachIndexed { k, x -> marcar(x, k + 1 == i) }; fechada = null; aberta = null; roi = null; marca.r = null; posicionar() }; bs += b; segRow.addView(b) }
                        marcar(bs[0], true)
                        status.text = "Câmera ${c.w}×${c.h} (faixa do 360). Escolha o pedaço que mostra a tampa."
                    } else { seg = 0; status.text = "Câmera ${c.w}×${c.h} aberta." }
                }
            } catch (t: Throwable) { runOnUiThread { status.text = "Não abriu: ${t.message}" } }
        }.start()
    }

    private fun nSeg(c: TampaCam) = if (TampaCam.ehFaixa(c.w, c.h)) 4 else 1

    /** Mostra o pedaço escolhido inteiro (sem cortar) para conferir. */
    private fun posicionar() {
        val c = cam ?: return
        val cw = caixa.width.toFloat(); val ch = caixa.height.toFloat(); if (cw <= 0 || ch <= 0) return
        val n = nSeg(c); val segW = c.w.toFloat() / n; val segH = c.h.toFloat()
        val esc = min(cw / segW, ch / segH)
        val dw = segW * esc; val dh = segH * esc; val ox = (cw - dw) / 2f; val oy = (ch - dh) / 2f
        val s = if (n > 1 && seg in 1..n) seg - 1 else 0
        val lp = tex.layoutParams as FrameLayout.LayoutParams
        lp.width = (dw * n).toInt(); lp.height = dh.toInt(); tex.layoutParams = lp
        tex.translationX = ox - s * dw; tex.translationY = oy
        marca.area = floatArrayOf(ox, oy, dw, dh); marca.invalidate()
    }

    private fun foto(): Bitmap? {
        val c = cam ?: run { status.text = "Abra uma câmera primeiro."; return null }
        val n = nSeg(c); val bw = TampaRef.LARG * n; val bh = max(1, (bw.toFloat() * c.h / c.w).toInt())
        val full = tex.getBitmap(bw, bh) ?: return null
        return TampaRef.recorte(full, if (n > 1) seg else 0, n).also { full.recycle() }
    }

    private fun calcular(qual: String) {
        val f = fechada; val a = aberta
        if (f == null || a == null) { status.text = "Foto da tampa $qual registrada. " + if (f == null) "Agora feche a tampa e registre FECHADA." else "Agora abra a tampa e registre ABERTA."; return }
        val r = TampaRef.acharTampa(f, a)
        roi = r; marca.r = r; marca.invalidate()
        status.text = if (r == null) "Não achei a tampa com clareza (a imagem toda mudou ou quase nada mudou). Confira se é a câmera certa e registre de novo, sem mexer em mais nada."
            else "Tampa encontrada (quadro verde-água na imagem). Se o quadro estiver na tampa, toque em Salvar."
    }

    private fun salvar() {
        val c = cam; val f = fechada; val a = aberta; val r = roi
        if (c == null || f == null || a == null || r == null) { status.text = "Falta: câmera, as duas fotos e a tampa encontrada."; return }
        val modelo = TampaRef.modelo(this)
        if (modelo.isBlank()) { status.text = "Este carro não tem modelo cadastrado — cadastre na ativação antes."; return }
        status.text = "Salvando…"
        val ref = TampaRef.Ref(fonte, if (nSeg(c) > 1) seg else 0, nSeg(c), lado, r, f, a, modelo)
        Thread { val msg = TampaRef.salvar(applicationContext, ref); runOnUiThread { status.text = msg } }.start()
    }

    override fun onDestroy() { try { cam?.close() } catch (_: Throwable) {}; cam = null; super.onDestroy() }

    /** Quadro verde-água em volta da tampa encontrada. */
    private class Marca(ctx: android.content.Context) : View(ctx) {
        var r: FloatArray? = null
        var area: FloatArray = floatArrayOf(0f, 0f, 0f, 0f)
        private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#5BB1A8"); style = Paint.Style.STROKE; strokeWidth = ctx.resources.displayMetrics.density * 4 }
        override fun onDraw(c: Canvas) {
            val q = r ?: return
            val (ox, oy, dw, dh) = area.toList()
            c.drawRect(ox + q[0] * dw, oy + q[1] * dh, ox + (q[0] + q[2]) * dw, oy + (q[1] + q[3]) * dh, p)
        }
    }
}
