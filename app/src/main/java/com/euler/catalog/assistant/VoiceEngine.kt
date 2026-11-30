package com.euler.catalog.assistant

import android.content.Context
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.util.Log
import com.euler.catalog.MicGate
import com.euler.catalog.MicOpen
import org.json.JSONObject
import org.vosk.LibVosk
import org.vosk.LogLevel
import org.vosk.Model
import org.vosk.Recognizer
import kotlin.math.sqrt

/**
 * Motor de voz offline do "Hey Up", sobre o Vosk (Kaldi).
 *
 * O reconhecimento (Vosk) já funciona nesta multimídia. O bloqueio é o microfone: o AudioRecord
 * inicia mas não entrega frames. Pela engenharia reversa do Electro/Sentry/Overdrive (que gravam
 * mic neste carro), a captura deles é um AudioRecord simples — a diferença está em CONFIG/ESTADO.
 * Então o abridor aqui: (1) tira o mute do mic, (2) lê o sample rate nativo do aparelho, e (3) varre
 * fontes × taxas × (mono/estéreo) lendo de verdade, e usa a 1ª combinação que entregar áudio.
 */
class VoiceEngine(
    private val ctx: Context,
    private val onWake: () -> Unit,
    private val onText: (String) -> Unit,
    private val onError: (String) -> Unit
) {
    private val TAG = "VoiceEngine"
    private val OUT_RATE = 16000 // taxa que o Vosk espera

    @Volatile private var running = false
    private var thread: Thread? = null

    private var model: Model? = null
    @Volatile private var libReady = false

    private val WAKE = listOf("hey up", "ei up", "reup", "re up", "rê up", " up ")

    class MicPick(val rec: AudioRecord, val sampleRate: Int, val channels: Int, val source: Int, val device: String = "padrão") {
        fun desc() = "fonte=$source taxa=$sampleRate canais=$channels entrada=$device"
    }

    private fun ensureModel() {
        if (!libReady) {
            CrashLog.stage(ctx, "voz: carregando a lib nativa (Vosk)")
            LibVosk.setLogLevel(LogLevel.WARNINGS)
            libReady = true
            CrashLog.stage(ctx, "voz: lib nativa OK")
        }
        if (model == null) {
            if (!VoiceModels.isReady(ctx)) VoiceModels.download(ctx) {}
            CrashLog.stage(ctx, "voz: carregando modelo (Vosk)")
            model = Model(VoiceModels.modelDir(ctx).absolutePath)
            CrashLog.stage(ctx, "voz: modelo carregado OK")
        }
    }

    /** Converte um frame lido (mono ou estéreo interleaved) para mono 16 kHz. */
    private fun paraMono16k(buf: ShortArray, n: Int, channels: Int, sr: Int): ShortArray {
        // 1) estéreo -> mono (média dos pares)
        val mono: ShortArray; val mN: Int
        if (channels >= 2) {
            mN = n / 2
            mono = ShortArray(mN)
            for (i in 0 until mN) mono[i] = ((buf[2 * i] + buf[2 * i + 1]) / 2).toShort()
        } else { mono = buf; mN = n }
        // 2) reamostra para 16 kHz (vizinho mais próximo)
        if (sr == OUT_RATE) return mono.copyOf(mN)
        val outN = (mN.toLong() * OUT_RATE / sr).toInt()
        if (outN <= 0) return ShortArray(0)
        val out = ShortArray(outN)
        val step = sr.toDouble() / OUT_RATE
        var pos = 0.0
        for (i in 0 until outN) { out[i] = mono[pos.toInt().coerceIn(0, mN - 1)]; pos += step }
        return out
    }

    private fun rmsDe(buf: ShortArray, n: Int, channels: Int): Double {
        var soma = 0.0; var c = 0
        var i = 0
        while (i < n) { val v = buf[i] / 32768.0; soma += v * v; c++; i += channels }
        return if (c > 0) sqrt(soma / c) else 0.0
    }

    /** Relatório da última tentativa de abrir o mic (vai para o erro e para o teste de pronúncia). */
    @Volatile var lastMicLog: String = ""; private set

    /**
     * Abre o microfone de verdade (v131: pelo MicOpen comum, que além de fonte × taxa × canais
     * testa cada ENTRADA de áudio do aparelho e lembra a que funcionou).
     */
    private fun openLiveMic(): MicPick? {
        // Uma passada só: o MicOpen já varre todas as combinações e entradas (2 passadas levavam ~30 s).
        val log = StringBuilder()
        val p = try { MicOpen.open(ctx, null, log) } catch (t: Throwable) { log.append("erro ${t.message}\n"); null }
        lastMicLog = log.toString()
        if (p != null) {
            CrashLog.stage(ctx, "mic: ATIVO ${p.desc()}")
            return MicPick(p.rec, p.rate, p.channels, p.source, p.device)
        }
        CrashLog.stage(ctx, "mic: sem audio em nenhuma entrada")
        return null
    }

    private fun textoDe(json: String): String =
        try { JSONObject(json).optString("text").trim() } catch (_: Throwable) { "" }

    /**
     * Gramática = vocabulário dos comandos + nomes de apps do catálogo + "[unk]".
     * Isso guia o Vosk a reconhecer os comandos com muito mais precisão (ex.: "abrir" não vira
     * "abril"). O "[unk]" deixa palavras livres (destinos, nomes de música) ainda passarem.
     */
    private fun construirGramatica(): String {
        val base = ("liga ligar ligue desliga desligar desligue abre abrir abra fecha fechar feche " +
            "sobe subir baixa baixar abaixa trava travar tranca destrava destravar destranca " +
            "ventila ventilar poe poem bota botar coloca colocar coloque manda mandar joga jogar quero " +
            "entra entrar roda rodar inicia iniciar chama chamar vai leva tela na minha " +
            "toca tocar procura pesquisa navega navegar partida " +
            "ar condicionado temperatura clima vidro vidros janela janelas carro veiculo porta malas pisca " +
            "farol farois banco musica video volume " +
            "um uma dois duas tres quatro cinco seis sete oito nove dez onze doze treze quatorze catorze " +
            "quinze dezesseis dezessete dezoito dezenove vinte trinta grau graus nivel " +
            "no na o a os as de do dos das pro pra para com e em " +
            "youtube waze spotify netflix whatsapp radio configuracoes configuracao instagram google hey up re reup")
        val palavras = LinkedHashSet<String>()
        base.split(" ").forEach { if (it.isNotBlank()) palavras.add(it) }
        try { AppCatalog.vocabulario().forEach { w -> if (w.length > 1) palavras.add(w) } } catch (_: Throwable) {}
        val arr = org.json.JSONArray()
        palavras.forEach { arr.put(it) }
        arr.put("[unk]")
        return arr.toString()
    }

    // Reconhecimento LIVRE (sem gramática): a gramática deixava comandos curtos precisos, mas
    // quebrava frases longas com palavras fora da lista (destinos do Waze, nomes de música). O
    // modelo livre entende a frase inteira; a precisão dos comandos é recuperada no interpretador
    // (acharApp tolerante: nome parcial, sinônimos, pronúncia aproximada).
    private fun novoRecognizer(): Recognizer = Recognizer(model, OUT_RATE.toFloat())

    /**
     * Auto-concede a permissão e o AppOps do microfone pelo shell do carro (uid 2000), como o
     * usuário pediu — e reporta o estado real (permissão + modo do AppOps), que diz se o bloqueio
     * é de permissão/AppOps ou de outra coisa.
     */
    private fun preparaMicPeloShell(): String {
        return try {
            val pkg = ctx.packageName
            val cmd = "pm grant $pkg android.permission.RECORD_AUDIO 2>&1; " +
                "appops set $pkg RECORD_AUDIO allow 2>&1; " +
                "appops get $pkg RECORD_AUDIO 2>&1"
            val r = com.euler.catalog.AdbShell.run(ctx, cmd, 20000)
            val perm = if (ctx.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO)
                == android.content.pm.PackageManager.PERMISSION_GRANTED) "OK" else "NEGADA"
            val appops = r.output.replace("\n", " ").trim().take(90)
            val info = "perm=$perm appops=[$appops]"
            CrashLog.stage(ctx, "mic: self-grant $info")
            info
        } catch (e: Throwable) {
            CrashLog.stage(ctx, "mic: self-grant falhou: ${e.message}")
            "self-grant falhou: ${e.message}"
        }
    }

    fun captureOnce() {
        Thread({
            CrashLog.stage(ctx, "voz: iniciando (push-to-talk)")
            try { ensureModel() } catch (e: Throwable) {
                onError("Erro ao iniciar a voz: ${e.message}"); CrashLog.write(ctx, "voz-init", e); return@Thread
            }
            val rec = try { novoRecognizer() } catch (e: Throwable) {
                onError("Erro ao criar o reconhecedor: ${e.message}"); return@Thread
            }
            // Garante permissão/AppOps do microfone pelo shell do carro ANTES de abrir.
            val permInfo = preparaMicPeloShell()
            if (!MicGate.acquire(OWNER_PTT, 3000)) {
                rec.close(); onError("O microfone está em uso por: ${MicGate.holder}. Tente de novo em alguns segundos."); return@Thread
            }
            var pick = try { openLiveMic() } catch (e: Throwable) {
                MicGate.release(OWNER_PTT); rec.close(); onError("Erro ao abrir o microfone: ${e.message}"); return@Thread
            }
            // Mic travado: tenta reiniciar o audioserver sozinho (sem reboot) e abre de novo, antes
            // de desistir. É o que resolve o caso "trava e não volta nem desligando o carro".
            if (pick == null) {
                CrashLog.stage(ctx, "mic: travado -> destravando (reconhecedor do sistema)")
                val rz = try { com.euler.catalog.MicUnstick.kick(ctx) } catch (e: Throwable) { "falhou: ${e.message}" }
                CrashLog.stage(ctx, "mic: unstick -> $rz")
                pick = try { openLiveMic() } catch (_: Throwable) { null }
            }
            if (pick == null) {
                MicGate.release(OWNER_PTT)
                rec.close()
                val tent = lastMicLog.lines().filter { it.isNotBlank() }.takeLast(3).joinToString(" | ")
                Thread { try { com.euler.catalog.CrashReport.send(ctx, "mic", "Hey Up (Falar agora): sem áudio. $permInfo\n$lastMicLog") } catch (_: Throwable) {} }.start()
                onError("Microfone sem áudio em nenhuma entrada (relatório enviado ao painel). $permInfo · $tent")
                return@Thread
            }
            val audio = pick.rec
            try {
                onWake()
                val buf = ShortArray(maxOf(pick.sampleRate / 10 * pick.channels, 640))
                // 1) mede o chão de ruído (~300 ms), alimentando o Vosk também
                var floor = 0.0; var nf = 0
                val tf0 = System.currentTimeMillis()
                while (System.currentTimeMillis() - tf0 < 300) {
                    val n = audio.read(buf, 0, buf.size); if (n <= 0) continue
                    floor += rmsDe(buf, n, pick.channels); nf++
                    val a16 = paraMono16k(buf, n, pick.channels, pick.sampleRate); if (a16.isNotEmpty()) rec.acceptWaveForm(a16, a16.size)
                }
                floor = if (nf > 0) floor / nf else 0.0012
                val limiar = maxOf(floor * 3.5, 0.0035) // voz = acima do chão de ruído (adaptativo)
                CrashLog.stage(ctx, "voz: fale agora (chao=${"%.4f".format(floor)} limiar=${"%.4f".format(limiar)})")
                // 2) grava até 1,5 s de silêncio após começar a falar — permite pausas entre palavras
                //    e entre comandos (frase longa / vários comandos de uma vez)
                var falou = false
                var pico = 0.0
                val inicio = System.currentTimeMillis()
                var ultimaFala = inicio
                while (System.currentTimeMillis() - inicio < 15000) {
                    val n = audio.read(buf, 0, buf.size)
                    if (n <= 0) continue
                    val rms = rmsDe(buf, n, pick.channels)
                    if (rms > pico) pico = rms
                    val a16 = paraMono16k(buf, n, pick.channels, pick.sampleRate)
                    if (a16.isNotEmpty()) rec.acceptWaveForm(a16, a16.size)
                    val agora = System.currentTimeMillis()
                    if (rms > limiar) { falou = true; ultimaFala = agora }
                    else if (falou && agora - ultimaFala >= 1500) break
                    else if (!falou && agora - inicio > 6000) break
                }
                val nivel = "%.4f".format(pico)
                CrashLog.stage(ctx, "voz: captura fim (nivelMax=$nivel falou=$falou ${pick.desc()})")
                val texto = textoDe(rec.finalResult)
                CrashLog.stage(ctx, "voz: reconhecido = \"$texto\"")
                when {
                    texto.isNotBlank() -> onText(texto)
                    pico < 0.004 -> onError("Mic abriu (${pick.desc()}) mas veio quase mudo (nivel $nivel).")
                    else -> onError("Nao entendi (nivel $nivel). Fale mais claro apos tocar.")
                }
            } catch (e: Throwable) {
                onError("Erro na captura: ${e.message}"); CrashLog.write(ctx, "voz-captura", e)
            } finally {
                try { audio.stop(); audio.release() } catch (_: Throwable) {}
                try { rec.close() } catch (_: Throwable) {}
                MicGate.release(OWNER_PTT)
            }
        }, "hey-up-ptt").start()
    }

    fun start() {
        if (running) return
        try { ensureModel() } catch (e: Throwable) {
            onError("Erro ao iniciar a voz: ${e.message}"); return
        }
        running = true
        thread = Thread({ loop() }, "hey-up-voice").apply { start() }
    }

    fun stop() {
        running = false
        thread?.join(1500)
        thread = null
    }

    private fun loop() {
        val rec = try { novoRecognizer() } catch (e: Throwable) {
            onError("Erro ao criar o reconhecedor: ${e.message}"); return
        }
        try {
            while (running) {
                // espera o mic ficar livre (outro uso — Falar agora, áudio ao vivo — tem prioridade)
                if (!MicGate.acquire(MicGate.AMBIENT, 1500)) continue
                MicGate.clearYield()
                val pick = try { openLiveMic() } catch (_: Throwable) { null }
                if (pick == null) {
                    MicGate.release(MicGate.AMBIENT)
                    onError("Mic nao entrega audio (modo ambiente). Relatório enviado ao painel.")
                    Thread { try { com.euler.catalog.CrashReport.send(ctx, "mic", "Hey Up (modo ambiente): sem áudio.\n$lastMicLog") } catch (_: Throwable) {} }.start()
                    return
                }
                val audio = pick.rec
                val buf = ShortArray(maxOf(pick.sampleRate / 10 * pick.channels, 640))
                var erros = 0
                try {
                    CrashLog.stage(ctx, "voz: ambiente ligado (diga Hey Up) [${pick.desc()}]")
                    while (running && !MicGate.yieldRequested) {
                        val n = audio.read(buf, 0, buf.size)
                        if (n <= 0) { if (++erros > 50) break; try { Thread.sleep(20) } catch (_: Throwable) {}; continue }
                        erros = 0
                        val a16 = paraMono16k(buf, n, pick.channels, pick.sampleRate)
                        if (a16.isNotEmpty() && rec.acceptWaveForm(a16, a16.size)) {
                            val texto = textoDe(rec.result).lowercase()
                            if (texto.isBlank()) continue
                            val gatilho = WAKE.firstOrNull { texto.contains(it.trim()) }
                            if (gatilho != null) {
                                onWake()
                                val comando = texto.substringAfter(gatilho.trim()).trim()
                                if (comando.isNotBlank()) onText(comando)
                            }
                        }
                    }
                } catch (e: Throwable) {
                    onError("Erro na captura: ${e.message}")
                } finally {
                    try { audio.stop(); audio.release() } catch (_: Throwable) {}
                    MicGate.release(MicGate.AMBIENT)
                }
                // soltou porque outro pediu: dá a vez e volta a ouvir quando ficar livre
                while (running && !MicGate.isFreeForAmbient()) { try { Thread.sleep(300) } catch (_: Throwable) {} ; if (MicGate.holder == null) MicGate.clearYield() }
            }
        } finally {
            try { rec.close() } catch (_: Throwable) {}
        }
    }

    // ---------------- Teste de pronúncia (v131) ----------------

    /**
     * Grava UMA fala e devolve, por escrito, exatamente o que o reconhecedor ouviu: a frase, letra
     * por letra, as outras possibilidades que ele considerou e o que o assistente faria com isso.
     * Serve para descobrir como o modelo transcreve nomes em inglês (ex.: Waze) e ensinar o apelido.
     */
    fun testePronuncia(onResult: (String) -> Unit) {
        Thread({
            try { ensureModel() } catch (e: Throwable) { onResult("Erro ao iniciar a voz: ${e.message}"); return@Thread }
            preparaMicPeloShell()
            if (!MicGate.acquire(OWNER_TEST, 3000)) { onResult("O microfone está em uso por: ${MicGate.holder}. Tente de novo."); return@Thread }
            val pick = try { openLiveMic() } catch (_: Throwable) { null }
            if (pick == null) {
                MicGate.release(OWNER_TEST)
                onResult("Microfone sem áudio em nenhuma entrada.\n\nTentativas:\n$lastMicLog")
                return@Thread
            }
            val gravado = ArrayList<ShortArray>()
            var pico = 0.0; var falou = false
            val audio = pick.rec
            try {
                onWake()
                val buf = ShortArray(maxOf(pick.sampleRate / 10 * pick.channels, 640))
                var floor = 0.0; var nf = 0
                val tf0 = System.currentTimeMillis()
                while (System.currentTimeMillis() - tf0 < 300) {
                    val n = audio.read(buf, 0, buf.size); if (n <= 0) continue
                    floor += rmsDe(buf, n, pick.channels); nf++
                    paraMono16k(buf, n, pick.channels, pick.sampleRate).let { if (it.isNotEmpty()) gravado += it }
                }
                floor = if (nf > 0) floor / nf else 0.0012
                val limiar = maxOf(floor * 3.5, 0.0035)
                val inicio = System.currentTimeMillis(); var ultimaFala = inicio
                while (System.currentTimeMillis() - inicio < 10000) {
                    val n = audio.read(buf, 0, buf.size); if (n <= 0) continue
                    val rms = rmsDe(buf, n, pick.channels); if (rms > pico) pico = rms
                    paraMono16k(buf, n, pick.channels, pick.sampleRate).let { if (it.isNotEmpty()) gravado += it }
                    val agora = System.currentTimeMillis()
                    if (rms > limiar) { falou = true; ultimaFala = agora }
                    else if (falou && agora - ultimaFala >= 1200) break
                    else if (!falou && agora - inicio > 6000) break
                }
            } catch (e: Throwable) {
                onResult("Erro na captura: ${e.message}")
                return@Thread
            } finally {
                try { audio.stop(); audio.release() } catch (_: Throwable) {}
                MicGate.release(OWNER_TEST)
            }
            onResult(analisar(gravado, pick, pico, falou))
        }, "hey-up-teste").start()
    }

    private fun analisar(gravado: List<ShortArray>, pick: MicPick, pico: Double, falou: Boolean): String {
        // Passada 1: várias possibilidades (alternativas). Passada 2: palavra a palavra com confiança.
        val alts = ArrayList<Pair<String, Double>>()
        var palavras = ""
        try {
            val r1 = Recognizer(model, OUT_RATE.toFloat())
            try {
                r1.setMaxAlternatives(5)
                for (a in gravado) r1.acceptWaveForm(a, a.size)
                val arr = JSONObject(r1.finalResult).optJSONArray("alternatives")
                if (arr != null) for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val t = o.optString("text").trim()
                    if (t.isNotEmpty() && alts.none { it.first == t }) alts += t to o.optDouble("confidence", 0.0)
                }
            } finally { r1.close() }
        } catch (_: Throwable) {}
        try {
            val r2 = Recognizer(model, OUT_RATE.toFloat())
            try {
                r2.setWords(true)
                for (a in gravado) r2.acceptWaveForm(a, a.size)
                val j = JSONObject(r2.finalResult)
                val res = j.optJSONArray("result")
                if (res != null) palavras = (0 until res.length()).mapNotNull { res.optJSONObject(it) }
                    .joinToString(" · ") { "${it.optString("word")} ${"%.0f".format(it.optDouble("conf", 0.0) * 100)}%" }
                if (alts.isEmpty()) j.optString("text").trim().takeIf { it.isNotEmpty() }?.let { alts += it to 0.0 }
            } finally { r2.close() }
        } catch (_: Throwable) {}

        val sb = StringBuilder()
        if (alts.isEmpty()) {
            sb.append("NÃO OUVI NENHUMA PALAVRA.\n")
            sb.append(if (!falou) "Não detectei fala (nível máx ${"%.4f".format(pico)}). Fale mais perto/mais alto logo depois de tocar.\n"
                      else "Detectei som (nível máx ${"%.4f".format(pico)}), mas o modelo não reconheceu palavras.\n")
        } else {
            val melhor = alts[0].first
            sb.append("OUVI: \"").append(melhor).append("\"\n\n")
            sb.append("LETRA POR LETRA:\n").append(soletrar(melhor)).append("\n\n")
            if (palavras.isNotEmpty()) sb.append("PALAVRAS (confiança): ").append(palavras).append("\n\n")
            if (alts.size > 1) {
                sb.append("OUTRAS POSSIBILIDADES:\n")
                alts.drop(1).forEachIndexed { i, (t, _) -> sb.append("  ${i + 2}) \"").append(t).append("\"  ->  ").append(soletrar(t)).append('\n') }
                sb.append('\n')
            }
            val a = CommandParser.interpretar(melhor)
            sb.append("O ASSISTENTE FARIA: ").append(a.type).append(" · ").append(a.speak)
            a.pkg?.let { sb.append(" · ").append(it) }
            a.destination?.let { sb.append(" · destino: ").append(it) }
            sb.append('\n')
            val app = try { AppCatalog.findInText(melhor) } catch (_: Throwable) { null }
            sb.append("APP RECONHECIDO NA FRASE: ").append(app?.let { "${it.first} (${it.second})" } ?: "nenhum").append('\n')
        }
        sb.append("\nmic: ").append(pick.desc()).append(" · nível máx ${"%.4f".format(pico)}")
        return sb.toString()
    }

    /** "abre o uais" -> "A-B-R-E  ·  O  ·  U-A-I-S" */
    private fun soletrar(t: String): String =
        t.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
            .joinToString("  ·  ") { w -> w.uppercase().toCharArray().joinToString("-") }

    private companion object {
        const val OWNER_PTT = "Hey Up (Falar agora)"
        const val OWNER_TEST = "Hey Up (teste de pronúncia)"
    }
}
