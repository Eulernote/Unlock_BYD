package com.euler.catalog

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * v246 — referências da tampa de carregamento/abastecimento, POR MODELO, guardadas no servidor.
 *
 * O técnico registra uma vez por modelo (menu oculto › Porta de carregamento): escolhe a câmera (e o pedaço
 * da faixa, se for 360), tira "tampa FECHADA" e "tampa ABERTA". O app descobre sozinho onde fica a tampa
 * (a região que mais muda entre as duas fotos) e manda tudo ao servidor; todos os carros do mesmo modelo baixam.
 * No carro fica só o recorte pequeno em cinza (256 px de largura), nunca fotos inteiras.
 *
 * Comparação: o pedaço da tampa da imagem ao vivo é comparado com o da foto fechada e o da aberta, pelos
 * CONTORNOS (gradiente), não pelo brilho — assim muda menos com sol/noite. Mais parecido com "aberta" = aberta.
 */
object TampaRef {
    const val LARG = 256

    class Ref(
        val fonte: String, val seg: Int, val nSeg: Int, val lado: String,
        val roi: FloatArray,            // x, y, w, h em 0..1 dentro do pedaço da câmera
        val fechada: Bitmap, val aberta: Bitmap, val modelo: String
    )

    @Volatile private var cache: Ref? = null
    private fun pf(ctx: Context) = ctx.getSharedPreferences("tampa_ref", Context.MODE_PRIVATE)
    fun modelo(ctx: Context) = (Store.prefs(ctx).getString("model", "") ?: "").trim()

    // ---------------- imagem ----------------
    /** Pedaço [seg] (1..nSeg; 0 = inteira) do quadro [full], em cinza com LARG de largura. */
    fun recorte(full: Bitmap, seg: Int, nSeg: Int): Bitmap {
        val n = max(1, nSeg)
        val sw = full.width / n
        val x0 = if (seg in 1..n) (seg - 1) * sw else 0
        val wv = if (seg in 1..n) sw else full.width
        val h = max(1, (LARG.toFloat() * full.height / wv).toInt())
        val c = Bitmap.createBitmap(full, x0, 0, wv, full.height)
        val s = Bitmap.createScaledBitmap(c, LARG, h, true)
        if (c !== full && c !== s) c.recycle()
        return s
    }

    private fun cinza(b: Bitmap): FloatArray {
        val px = IntArray(b.width * b.height); b.getPixels(px, 0, b.width, 0, 0, b.width, b.height)
        return FloatArray(px.size) { i -> val p = px[i]; 0.299f * ((p shr 16) and 255) + 0.587f * ((p shr 8) and 255) + 0.114f * (p and 255) }
    }

    private fun gradiente(g: FloatArray, w: Int, h: Int): FloatArray {
        val o = FloatArray(g.size)
        for (y in 1 until h - 1) for (x in 1 until w - 1) {
            val i = y * w + x
            val gx = (g[i - w + 1] + 2 * g[i + 1] + g[i + w + 1]) - (g[i - w - 1] + 2 * g[i - 1] + g[i + w - 1])
            val gy = (g[i + w - 1] + 2 * g[i + w] + g[i + w + 1]) - (g[i - w - 1] + 2 * g[i - w] + g[i - w + 1])
            o[i] = sqrt(gx * gx + gy * gy)
        }
        return o
    }

    /** Região que mais mudou entre fechada e aberta (a tampa), em 0..1; null se não achar algo claro. */
    fun acharTampa(fechada: Bitmap, aberta: Bitmap): FloatArray? {
        val w = min(fechada.width, aberta.width); val h = min(fechada.height, aberta.height)
        val a = cinza(fechada); val b = cinza(aberta)
        val gw = 64; val gh = max(8, 64 * h / w)
        val cel = FloatArray(gw * gh)
        for (y in 0 until h) for (x in 0 until w) {
            val d = abs(a[y * fechada.width + x] - b[y * aberta.width + x])
            cel[(y * gh / h) * gw + (x * gw / w)] += d
        }
        val media = cel.average().toFloat()
        val dp = sqrt(cel.map { (it - media) * (it - media) }.average().toFloat())
        val lim = media + 2f * dp
        val marca = BooleanArray(cel.size) { cel[it] > lim && cel[it] > 0 }
        // maior grupo de células vizinhas acima do limite
        val visto = BooleanArray(cel.size); var melhor: IntArray? = null; var melhorTam = 0
        for (i in cel.indices) {
            if (!marca[i] || visto[i]) continue
            val fila = ArrayDeque<Int>(); fila.add(i); visto[i] = true
            var x0 = gw; var y0 = gh; var x1 = 0; var y1 = 0; var n = 0
            while (fila.isNotEmpty()) {
                val c = fila.removeFirst(); val cx = c % gw; val cy = c / gw; n++
                x0 = min(x0, cx); y0 = min(y0, cy); x1 = max(x1, cx); y1 = max(y1, cy)
                for ((dx, dy) in listOf(1 to 0, -1 to 0, 0 to 1, 0 to -1)) {
                    val nx = cx + dx; val ny = cy + dy
                    if (nx < 0 || ny < 0 || nx >= gw || ny >= gh) continue
                    val j = ny * gw + nx
                    if (marca[j] && !visto[j]) { visto[j] = true; fila.add(j) }
                }
            }
            if (n > melhorTam) { melhorTam = n; melhor = intArrayOf(x0, y0, x1, y1) }
        }
        val m = melhor ?: return null
        if (melhorTam < 3) return null
        var rx = m[0].toFloat() / gw; var ry = m[1].toFloat() / gh
        var rw = (m[2] - m[0] + 1).toFloat() / gw; var rh = (m[3] - m[1] + 1).toFloat() / gh
        // folga de 15% em volta
        rx -= rw * 0.15f; ry -= rh * 0.15f; rw *= 1.3f; rh *= 1.3f
        rx = rx.coerceIn(0f, 1f); ry = ry.coerceIn(0f, 1f); rw = min(rw, 1f - rx); rh = min(rh, 1f - ry)
        if (rw * rh > 0.4f) return null      // mudou a imagem quase toda: luz/câmera mexeu — refazer
        return floatArrayOf(rx, ry, rw, rh)
    }

    private fun assinatura(b: Bitmap, roi: FloatArray): FloatArray {
        val w = b.width; val h = b.height
        val g = gradiente(cinza(b), w, h)
        val x0 = (roi[0] * w).toInt().coerceIn(0, w - 2); val y0 = (roi[1] * h).toInt().coerceIn(0, h - 2)
        val x1 = ((roi[0] + roi[2]) * w).toInt().coerceIn(x0 + 1, w); val y1 = ((roi[1] + roi[3]) * h).toInt().coerceIn(y0 + 1, h)
        // amostra fixa 24x24 dentro da região (mesmo tamanho para as três imagens)
        val o = FloatArray(24 * 24)
        for (j in 0 until 24) for (i in 0 until 24) {
            val x = x0 + (x1 - x0 - 1) * i / 23; val y = y0 + (y1 - y0 - 1) * j / 23
            o[j * 24 + i] = g[y * w + x]
        }
        val mu = o.average().toFloat(); val sd = sqrt(o.map { (it - mu) * (it - mu) }.average().toFloat()).coerceAtLeast(1e-3f)
        for (k in o.indices) o[k] = (o[k] - mu) / sd
        return o
    }

    private fun corr(a: FloatArray, b: FloatArray): Float { var s = 0f; for (i in a.indices) s += a[i] * b[i]; return s / a.size }

    /** Compara o quadro ao vivo (já recortado) com as referências: true = aberta, false = fechada, null = não deu para saber. */
    fun aberta(r: Ref, vivo: Bitmap): Boolean? {
        val v = assinatura(vivo, r.roi)
        val sa = corr(v, assinatura(r.aberta, r.roi))
        val sf = corr(v, assinatura(r.fechada, r.roi))
        ultimaComparacao = "parecida com aberta=%.2f fechada=%.2f".format(sa, sf)
        return when {
            sa > sf + 0.08f && sa > 0.25f -> true
            sf > sa + 0.08f && sf > 0.25f -> false
            else -> null
        }
    }
    @Volatile var ultimaComparacao = ""; private set

    // ---------------- guardar / servidor ----------------
    private fun b64(b: Bitmap): String { val o = ByteArrayOutputStream(); b.compress(Bitmap.CompressFormat.JPEG, 85, o); return Base64.encodeToString(o.toByteArray(), Base64.NO_WRAP) }
    private fun bmp(s: String): Bitmap? = try { val d = Base64.decode(s, Base64.DEFAULT); BitmapFactory.decodeByteArray(d, 0, d.size) } catch (_: Throwable) { null }

    private fun paraJson(r: Ref) = JSONObject().put("fonte", r.fonte).put("seg", r.seg).put("nSeg", r.nSeg).put("lado", r.lado)
        .put("roi", JSONArray().apply { r.roi.forEach { put(it.toDouble()) } }).put("fechada", b64(r.fechada)).put("aberta", b64(r.aberta)).put("modelo", r.modelo)

    private fun deJson(j: JSONObject): Ref? = try {
        val roi = j.getJSONArray("roi").let { a -> FloatArray(4) { a.getDouble(it).toFloat() } }
        Ref(j.getString("fonte"), j.optInt("seg", 0), j.optInt("nSeg", 1), j.optString("lado", "direita"), roi,
            bmp(j.getString("fechada"))!!, bmp(j.getString("aberta"))!!, j.optString("modelo"))
    } catch (_: Throwable) { null }

    /** A referência deste carro (cache → aparelho → servidor). Pode ir à internet: chamar fora da thread principal. */
    fun obter(ctx: Context, internet: Boolean = true): Ref? {
        cache?.let { return it }
        val p = pf(ctx)
        p.getString("ref", null)?.let { s -> deJson(JSONObject(s))?.let { cache = it; return it } }
        if (!internet) return null
        val mod = modelo(ctx); if (mod.isBlank()) return null
        val resp = try { Store.httpGet(Store.SERVER + "/api/tampa-ref?modelo=" + java.net.URLEncoder.encode(mod, "UTF-8")) } catch (_: Throwable) { null } ?: return null
        val j = try { JSONObject(resp) } catch (_: Throwable) { return null }
        guardarSensor(ctx, j.optJSONObject("sensor"))
        val r = j.optJSONObject("ref")?.let { deJson(it) } ?: return null
        p.edit().putString("ref", j.getJSONObject("ref").toString()).putLong("ref_t", System.currentTimeMillis()).apply()
        cache = r
        return r
    }

    /** Busca de novo no servidor 1x por dia (o técnico pode ter registrado o modelo depois). */
    fun atualizarSeVelha(ctx: Context) {
        val p = pf(ctx)
        if (System.currentTimeMillis() - p.getLong("ref_t", 0) < 24 * 3600_000L && (p.contains("ref") || p.contains("sensor"))) return
        p.edit().putLong("ref_t", System.currentTimeMillis()).apply()
        val mod = modelo(ctx); if (mod.isBlank()) return
        val resp = try { Store.httpGet(Store.SERVER + "/api/tampa-ref?modelo=" + java.net.URLEncoder.encode(mod, "UTF-8")) } catch (_: Throwable) { null } ?: return
        val jr = try { JSONObject(resp) } catch (_: Throwable) { null } ?: return
        guardarSensor(ctx, jr.optJSONObject("sensor"))
        val ref = jr.optJSONObject("ref") ?: return
        deJson(ref)?.let { cache = it; p.edit().putString("ref", ref.toString()).apply() }
    }

    /** Salva no carro e manda ao servidor para o modelo inteiro. Devolve a mensagem para a tela. */
    fun salvar(ctx: Context, r: Ref): String {
        val j = paraJson(r)
        pf(ctx).edit().putString("ref", j.toString()).putLong("ref_t", System.currentTimeMillis()).apply()
        cache = r
        val body = JSONObject().put("id", Store.carId(ctx)).put("modelo", r.modelo).put("ref", j).toString()
        val resp = try { Store.httpPostJson(Store.SERVER + "/api/tampa-ref", body) } catch (_: Throwable) { null }
        return if (resp != null && resp.contains("\"ok\":true")) "Salvo neste carro e no servidor para todos os ${r.modelo}."
               else "Salvo neste carro. Não consegui mandar ao servidor (${resp?.take(80) ?: "sem internet"}) — tente salvar de novo."
    }

    // ---------------- sensor do modelo (achado pela varredura por diferença) ----------------
    @Volatile private var sensorCache: JSONObject? = null
    private fun guardarSensor(ctx: Context, s: JSONObject?) {
        if (s == null || !s.has("chave")) return
        sensorCache = s; pf(ctx).edit().putString("sensor", s.toString()).apply()
    }
    fun sensorDoModelo(ctx: Context): JSONObject? = sensorCache ?: pf(ctx).getString("sensor", null)?.let { try { JSONObject(it) } catch (_: Throwable) { null } }?.also { sensorCache = it }
    fun sensorDesc(ctx: Context): String = sensorDoModelo(ctx)?.let { "${it.optString("nome", it.optString("chave"))} (fechada=${it.optString("fechada")} · aberta=${it.optString("aberta")})" } ?: "nenhum"

    /** true = aberta, false = fechada, null = sem sensor / leitura não bate com nenhum dos dois. Pode usar o shell: fora da thread principal. */
    fun lerSensorDoModelo(ctx: Context): Boolean? {
        val s = sensorDoModelo(ctx) ?: return null
        val v = PortaVarredura.lerChave(ctx, s.optString("chave")) ?: return null
        return when (v) { s.optString("aberta") -> true; s.optString("fechada") -> false; else -> null }
    }

    /** Salva o sensor no carro e no servidor para o modelo inteiro. */
    fun salvarSensor(ctx: Context, sensor: JSONObject): String {
        guardarSensor(ctx, sensor)
        val mod = modelo(ctx)
        if (mod.isBlank()) return "Salvo só neste carro (sem modelo cadastrado)."
        val body = JSONObject().put("id", Store.carId(ctx)).put("modelo", mod).put("sensor", sensor).toString()
        val resp = try { Store.httpPostJson(Store.SERVER + "/api/tampa-ref", body) } catch (_: Throwable) { null }
        return if (resp != null && resp.contains("\"ok\":true")) "Sensor salvo neste carro e no servidor para todos os $mod."
               else "Sensor salvo neste carro. Não consegui mandar ao servidor (${resp?.take(80) ?: "sem internet"})."
    }

    fun apagarLocal(ctx: Context) { pf(ctx).edit().remove("ref").remove("ref_t").apply(); cache = null }
}
