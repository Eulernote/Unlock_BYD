package com.euler.catalog.assistant

import android.content.Context
import android.os.SystemClock
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/** Ponte JNI (código nativo em app/src/main/cpp). */
class WhisperLib {
    companion object {
        @JvmStatic external fun init(path: String): Long
        @JvmStatic external fun free(h: Long)
        @JvmStatic external fun transcribe(h: Long, pcm: FloatArray, threads: Int, prompt: String?, audioCtx: Int): String
        @JvmStatic external fun systemInfo(): String
    }
}

/**
 * v172 — WHISPER (whisper.cpp) para entender o COMANDO depois do "Hey Up" e no botão "Falar agora".
 * O "Hey Up" (palavra de acordar) continua no Vosk, que é leve e fica sempre ouvindo; o Whisper só
 * roda sobre a frase já gravada. Muito mais preciso em português e com ruído do carro.
 *
 * O modelo NÃO vai dentro do APK (a frota baixa o APK pelo 4G): é baixado uma vez, do Hugging Face,
 * quando o Hey Up é ligado ou pelo menu oculto, e fica salvo no carro. Sem modelo (ou sem a
 * biblioteca), tudo segue no Vosk como antes.
 */
object Whisper {
    data class Modelo(val id: String, val nome: String, val arquivo: String, val mb: Int, val nota: String)

    val MODELOS = listOf(
        Modelo("base", "Base (rápido)", "ggml-base-q5_1.bin", 57, "~1–2 s por comando; bom"),
        Modelo("small", "Small (recomendado)", "ggml-small-q5_1.bin", 182, "~3–6 s por comando; ótimo em português"),
        Modelo("medium", "Medium (muito preciso, lento)", "ggml-medium-q5_0.bin", 515, "~10–20 s por comando"),
        Modelo("turbo", "Large-v3 Turbo (máxima precisão)", "ggml-large-v3-turbo-q5_0.bin", 548, "o mais preciso; ~10–25 s por comando"))
    const val PADRAO = "small"
    private const val BASE_URL = "https://huggingface.co/ggerganov/whisper.cpp/resolve/main/"

    @Volatile private var handle = 0L
    @Volatile private var carregado = ""
    @Volatile var baixando = ""; private set
    @Volatile var progresso = 0; private set
    @Volatile var ultimoTempoMs = 0L; private set
    @Volatile var ultimoErro = ""; private set
    @Volatile var ultimasEtapas = ""; private set

    val libOk: Boolean by lazy { try { System.loadLibrary("ubydwhisper"); true } catch (t: Throwable) { ultimoErro = "biblioteca: ${t.message}"; false } }

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("heyup", Context.MODE_PRIVATE)
    fun escolhido(ctx: Context): Modelo = MODELOS.firstOrNull { it.id == prefs(ctx).getString("whisper_modelo", PADRAO) } ?: MODELOS[1]
    fun escolher(ctx: Context, id: String) { prefs(ctx).edit().putString("whisper_modelo", id).apply() }
    private fun pasta(ctx: Context) = File(ctx.filesDir, "whisper").apply { mkdirs() }
    fun arquivo(ctx: Context, m: Modelo = escolhido(ctx)) = File(pasta(ctx), m.arquivo)
    fun baixado(ctx: Context, m: Modelo = escolhido(ctx)): Boolean = arquivo(ctx, m).let { it.exists() && it.length() > m.mb * 900_000L }
    /** Pronto para transcrever (biblioteca + modelo baixado). Carrega na 1ª vez. */
    fun pronto(ctx: Context): Boolean = libOk && baixado(ctx)

    fun status(ctx: Context): String {
        val m = escolhido(ctx)
        return buildString {
            append("Whisper: ").append(if (libOk) "biblioteca OK" else "biblioteca ausente ($ultimoErro)")
            append(" · modelo ").append(m.nome).append(": ")
            append(when { baixando.isNotEmpty() -> "baixando $progresso%"; baixado(ctx, m) -> "baixado (${arquivo(ctx, m).length() / 1_000_000} MB)"; else -> "não baixado" })
            if (carregado.isNotEmpty()) append(" · carregado na memória")
            if (ultimoTempoMs > 0) append(" · último comando em ${"%.1f".format(ultimoTempoMs / 1000.0)} s ($ultimasEtapas)")
            if (ultimoErro.isNotEmpty() && libOk) append(" · erro: ").append(ultimoErro)
        }
    }

    /** Baixa o modelo escolhido (em segundo plano). [aoFim] recebe null se deu certo, ou o erro. */
    fun baixar(ctx: Context, modelo: Modelo? = null, aoFim: ((String?) -> Unit)? = null) {
        val app = ctx.applicationContext
        val m = modelo ?: escolhido(app)
        if (baixando.isNotEmpty()) { aoFim?.invoke("já está baixando"); return }
        if (baixado(app, m)) { aoFim?.invoke(null); return }
        baixando = m.id; progresso = 0
        Thread {
            var erro: String? = null
            val tmp = File(pasta(app), m.arquivo + ".part")
            try {
                var url = URL(BASE_URL + m.arquivo)
                var c: HttpURLConnection
                var saltos = 0
                while (true) {
                    c = url.openConnection() as HttpURLConnection
                    c.instanceFollowRedirects = false
                    c.connectTimeout = 20000; c.readTimeout = 60000
                    c.setRequestProperty("User-Agent", "UpgradeLab")
                    if (tmp.exists() && tmp.length() > 0) c.setRequestProperty("Range", "bytes=${tmp.length()}-")
                    val code = c.responseCode
                    if (code in 300..399 && saltos < 6) { url = URL(url, c.getHeaderField("Location")); c.disconnect(); saltos++; continue }
                    break
                }
                val code = c.responseCode
                val anexar = code == 206
                if (code != 200 && code != 206) throw RuntimeException("HTTP $code")
                val total = (if (anexar) tmp.length() else 0L) + c.contentLengthLong
                var feito = if (anexar) tmp.length() else 0L
                c.inputStream.use { inp ->
                    java.io.FileOutputStream(tmp, anexar).use { out ->
                        val b = ByteArray(256 * 1024)
                        while (true) {
                            val n = inp.read(b); if (n < 0) break
                            out.write(b, 0, n); feito += n
                            if (total > 0) progresso = ((feito * 100) / total).toInt()
                        }
                    }
                }
                if (tmp.length() < m.mb * 900_000L) throw RuntimeException("arquivo incompleto (${tmp.length() / 1_000_000} MB)")
                val dest = arquivo(app, m)
                dest.delete(); if (!tmp.renameTo(dest)) throw RuntimeException("não consegui salvar")
                // v174: NÃO apaga os outros modelos — cada um baixado fica guardado; trocar só ativa.
            } catch (t: Throwable) { erro = "${t.javaClass.simpleName}: ${t.message}" }
            baixando = ""
            if (erro != null) ultimoErro = "download: $erro"
            try { com.euler.catalog.CrashReport.teste(app, "Whisper: download ${m.nome}", erro == null, erro ?: "modelo pronto (${m.mb} MB)") } catch (_: Throwable) {}
            aoFim?.invoke(erro)
        }.start()
    }

    @Synchronized
    private fun garantirCarregado(ctx: Context): Long {
        val m = escolhido(ctx)
        if (handle != 0L && carregado == m.id) return handle
        if (handle != 0L) { try { WhisperLib.free(handle) } catch (_: Throwable) {}; handle = 0L; carregado = "" }
        if (!pronto(ctx)) return 0L
        val t0 = SystemClock.elapsedRealtime()
        handle = try { WhisperLib.init(arquivo(ctx, m).absolutePath) } catch (t: Throwable) { ultimoErro = "carregar: ${t.message}"; 0L }
        if (handle != 0L) { carregado = m.id; CrashLog.stage(ctx, "whisper: modelo ${m.id} carregado em ${SystemClock.elapsedRealtime() - t0} ms") }
        else if (ultimoErro.isEmpty()) ultimoErro = "o modelo não carregou (arquivo corrompido? baixe de novo)"
        return handle
    }

    /** Pré-carrega em segundo plano (o 1º comando não espera o carregamento). */
    fun preCarregar(ctx: Context) { if (pronto(ctx)) Thread { try { garantirCarregado(ctx.applicationContext) } catch (_: Throwable) {} }.start() }

    /** Apaga um modelo baixado (libera espaço). Se for o ativo, descarrega da memória. */
    fun apagar(ctx: Context, m: Modelo) {
        if (escolhido(ctx).id == m.id) liberar()
        try { arquivo(ctx, m).delete(); File(pasta(ctx), m.arquivo + ".part").delete() } catch (_: Throwable) {}
    }

    fun liberar() { synchronized(this) { if (handle != 0L) try { WhisperLib.free(handle) } catch (_: Throwable) {}; handle = 0L; carregado = "" } }

    /** Contexto que ajuda o Whisper a acertar nomes de apps e comandos do carro. */
    private fun prompt(): String {
        val apps = try { AppCatalog.nomesParaPrompt().take(40).joinToString(", ") } catch (_: Throwable) { "" }
        return "Comandos de voz no carro em português do Brasil: abrir o Waze, ir para o shopping, me leva para, coloque o destino, tocar no YouTube, tocar no Spotify, " +
            "ligar o ar, desligar o ar, temperatura, abrir os vidros, fechar os vidros, travar, destravar, abrir as câmeras." +
            if (apps.isNotBlank()) " Apps: $apps." else ""
    }

    /** Transcreve áudio 16 kHz mono. "" se não deu (quem chama cai no Vosk). */
    fun transcrever(ctx: Context, pcm16: ShortArray): String {
        if (pcm16.size < 16000 / 4) return ""
        val h = synchronized(this) { garantirCarregado(ctx) }
        if (h == 0L) return ""
        val f = FloatArray(pcm16.size) { pcm16[it] / 32768f }
        val seg = pcm16.size / 16000.0
        // janela do codificador proporcional ao áudio (bem mais rápido que os 30 s fixos); mín. ~8 s
        val actx = minOf(1500, maxOf(300, ((seg + 1.0) * 50).toInt()))
        val threads = threadsRapidos()
        val t0 = SystemClock.elapsedRealtime()
        var txt = try { synchronized(this) { WhisperLib.transcribe(h, f, threads, prompt(), actx) } } catch (t: Throwable) { ultimoErro = "transcrever: ${t.message}"; "" }
        ultimoTempoMs = SystemClock.elapsedRealtime() - t0
        // v174: o nativo manda os tempos por etapa entre \u0001...\u0001
        Regex("[\u0001\u001e]([^\u0001\u001e]*)\u0001").find(txt)?.let { m -> ultimasEtapas = "${m.groupValues[1]} · $threads núcleos · janela $actx"; txt = txt.replace(m.value, "") }
        CrashLog.stage(ctx, "whisper: \"${txt.trim()}\" em ${ultimoTempoMs} ms (áudio ${"%.1f".format(seg)} s, $threads threads)")
        txt = txt.replace(Regex("[\u0000-\u001f]"), " ").replace(Regex("\\b(e?nc|dec|batch|prompt|mel)=\\d+ms\\s*"), " ")
        return limpar(txt)
    }

    /** Tira marcações que o Whisper às vezes devolve ([música], (risos)...) e alucinações comuns no silêncio. */
    private fun limpar(t: String): String {
        var s = t.replace(Regex("\\[[^]]*]|\\([^)]*\\)"), " ").replace(Regex("\\s+"), " ").trim()
        val lixo = listOf("legendas pela comunidade amara.org", "obrigado por assistir", "inscreva-se no canal", "legendado por")
        if (lixo.any { s.lowercase().contains(it) }) s = ""
        return s.trim(' ', '.', ',', '!', '?')
    }

    /**
     * v173: só os núcleos RÁPIDOS. A multimídia (ex.: SM6125 = 4 rápidos + 4 lentos) ficava mais lenta
     * com 7 threads: os núcleos lentos seguram os rápidos a cada etapa. Conta os núcleos de maior
     * frequência máxima (2 a 4).
     */
    fun threadsRapidos(): Int = try {
        val freqs = (0 until Runtime.getRuntime().availableProcessors()).mapNotNull { i ->
            try { java.io.File("/sys/devices/system/cpu/cpu$i/cpufreq/cpuinfo_max_freq").readText().trim().toLong() } catch (_: Throwable) { null } }
        if (freqs.isEmpty()) 4 else { val mx = freqs.max(); freqs.count { it >= mx * 0.85 }.coerceIn(2, 4) }
    } catch (_: Throwable) { 4 }

    fun infoSistema(): String = try { if (libOk) WhisperLib.systemInfo() else "biblioteca ausente" } catch (t: Throwable) { "?" }
}
