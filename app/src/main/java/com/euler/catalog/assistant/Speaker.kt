package com.euler.catalog.assistant

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Build
import android.speech.tts.TextToSpeech
import org.json.JSONObject
import java.util.Locale

/**
 * Voz de resposta do assistente.
 *
 * v172: voz RAZO (Piper pt-BR, offline). As falas são geradas na compilação (assets/voz, WAV 22 kHz)
 * e o carro só toca/junta os pedaços — não precisa de motor de voz no sistema (os BYD simples não
 * têm voz em português, por isso o assistente ficava mudo). Frases com partes variáveis são montadas:
 * "Abrindo o" + "Waze", "Temperatura em" + "22" + "graus". O que não tiver fala pronta usa a voz do
 * sistema, se existir.
 */
class Speaker(ctx: Context) {

    companion object {
        /** Até quando o assistente está falando (o microfone ignora esse trecho, p/ não ouvir a si mesmo). */
        @Volatile var falandoAte = 0L
        @Volatile var ultimoModo = ""
    }

    private val app = ctx.applicationContext
    private var ready = false
    private var tts: TextToSpeech? = null
    private val idx: Map<String, String> by lazy { carregarIndice() }
    private val SR = 22050
    @Volatile private var geracao = 0

    init {
        tts = TextToSpeech(app) { status ->
            if (status == TextToSpeech.SUCCESS) {
                try { tts?.language = Locale("pt", "BR") } catch (_: Throwable) {}
                ready = true
            }
        }
    }

    fun temRazo(): Boolean = idx.isNotEmpty()

    private fun carregarIndice(): Map<String, String> = try {
        val j = JSONObject(app.assets.open("voz/index.json").bufferedReader().readText())
        val m = HashMap<String, String>(); j.keys().forEach { k -> m[k] = j.getString(k) }; m
    } catch (_: Throwable) { emptyMap() }

    private fun norm(t: String): String =
        java.text.Normalizer.normalize(t.lowercase(), java.text.Normalizer.Form.NFD).replace(Regex("\\p{M}"), "")
            .replace(Regex("[^a-z0-9 ]+"), " ").replace(Regex("\\s+"), " ").trim()

    /** Monta a sequência de falas prontas para o texto; null se não tiver como. */
    private fun pedacos(texto: String): List<String>? {
        val t = norm(texto)
        if (t.isEmpty()) return null
        idx[t]?.let { return listOf(it) }
        fun k(s: String) = idx[norm(s)]
        Regex("^abrindo o (.+)$").find(t)?.let { m ->
            val nome = m.groupValues[1]
            if (nome.startsWith("youtube com")) return (k("Beleza, procurando no YouTube.") ?: k("Abrindo o YouTube"))?.let { listOf(it) }
            val n = idx[nome] ?: return null
            return listOfNotNull(k("Abrindo o"), n).takeIf { it.size == 2 }
        }
        Regex("^temperatura em (\\d+) graus$").find(t)?.let { m -> return listOfNotNull(k("Temperatura em"), idx[m.groupValues[1]], k("graus.")).takeIf { it.size == 3 } }
        Regex("^ventilacao no (\\d+)$").find(t)?.let { m -> return listOfNotNull(k("Ventilação no"), idx[m.groupValues[1]]).takeIf { it.size == 2 } }
        if (t.startsWith("tracando rota") || t.startsWith("beleza tracando")) return (k("Beleza, traçando a rota no Waze.") ?: k("Traçando a rota no Waze"))?.let { listOf(it) }
        if (t.startsWith("tocando ") && t.endsWith(" no spotify")) return (k("Beleza, tocando no Spotify.") ?: k("Tocando no Spotify"))?.let { listOf(it) }
        if (t.startsWith("costuma ter transito")) return k("Quer que eu abra o Waze?")?.let { listOf(it) }
        return null
    }

    fun speak(text: String) {
        if (text.isBlank()) return
        val seq = try { pedacos(text) } catch (_: Throwable) { null }
        if (seq != null) { ultimoModo = "razo"; tocar(seq); return }
        if (ready) {
            ultimoModo = "sistema"
            falandoAte = System.currentTimeMillis() + 600L + text.length * 70L
            tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "heyup")
        } else {
            // sem fala pronta e sem voz do sistema: ao menos confirma
            ultimoModo = "razo(pronto)"
            idx[norm("Pronto.")]?.let { tocar(listOf(it)) }
        }
    }

    private fun lerWav(arq: String): ShortArray? = try {
        val b = app.assets.open("voz/$arq").use { it.readBytes() }
        // procura o bloco "data" (cabeçalho WAV)
        var i = 12; var ini = 44; var tam = b.size - 44
        while (i + 8 <= b.size) {
            val id = String(b, i, 4, Charsets.US_ASCII)
            val sz = (b[i + 4].toInt() and 0xff) or ((b[i + 5].toInt() and 0xff) shl 8) or ((b[i + 6].toInt() and 0xff) shl 16) or ((b[i + 7].toInt() and 0xff) shl 24)
            if (id == "data") { ini = i + 8; tam = minOf(sz, b.size - ini); break }
            i += 8 + sz
        }
        val out = ShortArray(tam / 2)
        for (k in out.indices) out[k] = ((b[ini + 2 * k].toInt() and 0xff) or (b[ini + 2 * k + 1].toInt() shl 8)).toShort()
        out
    } catch (_: Throwable) { null }

    private fun tocar(arquivos: List<String>) {
        val minha = ++geracao
        Thread {
            try {
                val partes = arquivos.mapNotNull { lerWav(it) }
                if (partes.isEmpty()) return@Thread
                val pausa = ShortArray(SR / 14)   // ~70 ms entre pedaços
                val total = partes.sumOf { it.size } + pausa.size * (partes.size - 1)
                val pcm = ShortArray(total); var p = 0
                partes.forEachIndexed { i, a -> System.arraycopy(a, 0, pcm, p, a.size); p += a.size; if (i < partes.size - 1) p += pausa.size }
                val durMs = total * 1000L / SR
                falandoAte = System.currentTimeMillis() + durMs + 250
                val am = app.getSystemService(Context.AUDIO_SERVICE) as AudioManager
                val attrs = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
                var foco: AudioFocusRequest? = null
                try {
                    if (Build.VERSION.SDK_INT >= 26) { foco = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK).setAudioAttributes(attrs).build(); am.requestAudioFocus(foco) }
                } catch (_: Throwable) {}
                val tr = AudioTrack(attrs, AudioFormat.Builder().setSampleRate(SR).setEncoding(AudioFormat.ENCODING_PCM_16BIT).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build(),
                    maxOf(total * 2, AudioTrack.getMinBufferSize(SR, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)),
                    AudioTrack.MODE_STATIC, AudioManager.AUDIO_SESSION_ID_GENERATE)
                try {
                    tr.write(pcm, 0, total)
                    if (minha != geracao) return@Thread
                    tr.play()
                    val fim = System.currentTimeMillis() + durMs + 150
                    while (System.currentTimeMillis() < fim && minha == geracao) Thread.sleep(30)
                } finally {
                    try { tr.stop() } catch (_: Throwable) {}
                    tr.release()
                    try { if (Build.VERSION.SDK_INT >= 26 && foco != null) am.abandonAudioFocusRequest(foco) } catch (_: Throwable) {}
                }
            } catch (_: Throwable) {}
        }.start()
    }

    fun shutdown() {
        geracao++
        try { tts?.stop(); tts?.shutdown() } catch (_: Throwable) {}
    }
}
