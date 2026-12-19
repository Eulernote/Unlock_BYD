package com.euler.catalog

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView

/**
 * v246 — aviso "Porta de carregamento aberta" (como o Electro).
 *
 * O carro informa o estado da tampa: BYDAutoChargingDevice.getChargingCapState(área) — é o que o Electro lê
 * (no código nativo dele). Também lemos getChargingGunState (conector: 0 desligado, 1 não conectado,
 * 2 AC, 3 DC, 4 AC+DC, 5 V2L).
 *
 * Os códigos da tampa variam por modelo, então o app APRENDE sozinho, sem configurar nada:
 *  • com o carregador conectado a tampa está, com certeza, ABERTA → guarda esse valor como "aberta";
 *  • quando o valor muda (tampa fechada) a área é confirmada como sensor de verdade.
 * Depois disso: carregador fora + tampa com o valor de "aberta" → aviso grande na tela, que some quando fecha.
 * O 1º ciclo (conectar, tirar, fechar) ensina o carro; do 2º em diante avisa. Carro sem sensor: nunca avisa.
 *
 * BYD simples: lê direto no app a cada 3 s. BYD Google: pelo shell a cada 8 s, só com o carro ligado ou carregando.
 */
object PortaCarga {
    private val ui = Handler(Looper.getMainLooper())
    @Volatile private var rodando = false
    @Volatile var ultimo = "sem leitura"; private set
    @Volatile private var estado: Boolean? = null
    /** v246: true = sensor diz tampa aberta (sem carregador) · false = fechada · null = carro sem sensor confirmado. */
    fun sensor(): Boolean? = estado
    /** v246: último estado do conector (0/1 sem carregador · 2+ carregador ligado). */
    @Volatile var gunUlt = 0
    fun gun(): Int = gunUlt
    private var dispensado = false
    private var aviso: View? = null
    private var wmAviso: WindowManager? = null
    private var abertaAntes = false

    private fun pf(ctx: Context) = ctx.getSharedPreferences("porta_carga", Context.MODE_PRIVATE)

    fun iniciar(ctx: Context) {
        val app = ctx.applicationContext
        val g = try { Store.grupo(app) } catch (_: Throwable) { "" }
        if (g != "byd_simples" && g != "byd_google") return
        if (rodando) return
        rodando = true
        Thread({
            var ultimoGun = 0
            while (rodando) {
                var espera = 3000L
                try {
                    val google = g == "byd_google"
                    val ligado = !Store.carroDesligado(app)
                    if (google && !ligado && ultimoGun < 2) espera = 30_000L
                    else {
                        val l = if (google) lerShell(app) else lerDireto(app)
                        if (l != null) { ultimoGun = l.first ?: 0; gunUlt = ultimoGun; avaliar(app, l.first, l.second) }
                        if (google) espera = 8000L
                        else if (!ligado && ultimoGun < 2) espera = 15_000L
                    }
                } catch (_: Throwable) {}
                try { Thread.sleep(espera) } catch (_: Throwable) {}
            }
        }, "porta-carga").apply { isDaemon = true; start() }
    }

    fun parar() { rodando = false; ui.post { esconder() } }

    /** (conector, tampa por área 0..3) direto no app (BYD simples). */
    private fun lerDireto(ctx: Context): Pair<Int?, List<Int?>>? = try {
        val c = Class.forName("android.hardware.bydauto.charging.BYDAutoChargingDevice")
        val d = c.getMethod("getInstance", Context::class.java).invoke(null, BydUnlock.BypassCtx(ctx.applicationContext)) ?: throw IllegalStateException()
        val gun = try { (c.getMethod("getChargingGunState").invoke(d) as? Number)?.toInt() } catch (_: Throwable) { null }
        val m = try { c.getMethod("getChargingCapState", Int::class.javaPrimitiveType) } catch (_: Throwable) { null }
        val caps = (0..3).map { a -> try { (m?.invoke(d, a) as? Number)?.toInt() } catch (_: Throwable) { null } }
        gun to caps
    } catch (_: Throwable) { null }

    /** Mesmo pelo shell (BYD Google): CarCtl "porta_carga" → "gun=X cap=a,b,c,d". */
    private fun lerShell(ctx: Context): Pair<Int?, List<Int?>>? = try {
        val out = AdbShell.carCtl(ctx, "porta_carga").output
        val gun = Regex("gun=(-?\\d+)").find(out)?.groupValues?.get(1)?.toIntOrNull()
        val caps = Regex("cap=([-\\d,x]+)").find(out)?.groupValues?.get(1)?.split(',')?.map { it.toIntOrNull() } ?: emptyList()
        if (gun == null && caps.all { it == null }) null else gun to (caps + listOf(null, null, null, null)).take(4)
    } catch (_: Throwable) { null }

    /** Valor que é claramente "sem resposta" (sentinelas da BYD). */
    private fun valido(v: Int?) = v != null && v in 0..255

    private fun avaliar(ctx: Context, gun: Int?, caps: List<Int?>) {
        val p = pf(ctx)
        val conectado = gun != null && gun >= 2
        val ed = p.edit()
        var aberta = false
        var algumSensor = false
        val txt = StringBuilder("conector=${gun ?: "?"} tampa=")
        for (a in 0..3) {
            val v = caps.getOrNull(a)
            txt.append(if (a > 0) "," else "").append(v ?: "-")
            if (!valido(v)) continue
            val vistos = (p.getString("vistos_$a", "") ?: "").split(',').filter { it.isNotBlank() }.toMutableSet()
            if (vistos.add(v.toString())) ed.putString("vistos_$a", vistos.joinToString(","))
            if (conectado) ed.putInt("aberta_$a", v!!)
            val av = p.getInt("aberta_$a", Int.MIN_VALUE)
            val sensor = vistos.size >= 2 && av != Int.MIN_VALUE
            if (sensor) algumSensor = true
            if (sensor && !conectado && v == av) aberta = true
        }
        ed.apply()
        ultimo = txt.toString() + if (aberta) " → ABERTA (sem carregador)" else ""
        // v246: quem mostra o aviso é o TampaAviso, ao engatar D/R (com a câmera). Aqui só o estado do sensor.
        estado = if (algumSensor) aberta else null
        abertaAntes = aberta
    }

    // ---------------- aviso na tela ----------------
    private fun mostrar(ctx: Context) {
        if (aviso != null) return
        val app = ctx.applicationContext
        val box = LinearLayout(app).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            val pad = (18 * resources.displayMetrics.density).toInt(); setPadding(pad * 2, pad, pad * 2, pad)
            background = GradientDrawable().apply { setColor(Color.parseColor("#E6B3261E")); cornerRadius = 22 * resources.displayMetrics.density; setStroke(3, Color.WHITE) }
        }
        val t = TextView(app).apply {
            text = "⚠  Porta de carregamento aberta\nToque para fechar este aviso"
            setTextColor(Color.WHITE); textSize = 26f; gravity = Gravity.CENTER
        }
        box.addView(t)
        box.setOnClickListener { dispensado = true; esconder() }
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
            if (Build.VERSION.SDK_INT >= 26) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY else @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, PixelFormat.TRANSLUCENT)
        lp.gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
        lp.y = (60 * app.resources.displayMetrics.density).toInt()
        val pode = try { android.provider.Settings.canDrawOverlays(app) } catch (_: Throwable) { true }
        try {
            if (!pode) throw SecurityException()
            val wm = app.getSystemService(Context.WINDOW_SERVICE) as WindowManager
            wm.addView(box, lp); aviso = box; wmAviso = wm
        } catch (_: Throwable) {
            // sem sobreposição: desenha pela acessibilidade (guardião)
            val acc = AutostartService.instance ?: return
            if (Build.VERSION.SDK_INT < 22) return
            try {
                val wa = acc.getSystemService(Context.WINDOW_SERVICE) as WindowManager
                lp.type = WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
                wa.addView(box, lp); aviso = box; wmAviso = wa
            } catch (_: Throwable) {}
        }
    }

    private fun esconder() {
        val v = aviso ?: return
        try { wmAviso?.removeView(v) } catch (_: Throwable) {}
        aviso = null; wmAviso = null
    }

    /** Para o diagnóstico completo. */
    fun diag(ctx: Context): String {
        val p = pf(ctx)
        val sb = StringBuilder()
        sb.append("Última leitura: ").append(ultimo).append('\n')
        for (a in 0..3) {
            val vistos = p.getString("vistos_$a", "") ?: ""
            if (vistos.isBlank()) continue
            val av = p.getInt("aberta_$a", Int.MIN_VALUE)
            sb.append("Área $a: valores vistos [$vistos] · aberta=").append(if (av == Int.MIN_VALUE) "ainda não aprendido (conecte o carregador 1x)" else av)
              .append(if (vistos.split(',').size >= 2 && av != Int.MIN_VALUE) " · SENSOR OK" else " · aguardando ver a tampa fechar").append('\n')
        }
        if (sb.lines().size <= 2) sb.append("Nenhum valor da tampa ainda (carro sem esse sensor ou ainda sem leitura).\n")
        return sb.toString()
    }
}
