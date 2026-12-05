package com.euler.catalog.assistant

import android.content.Context
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.util.Log
import com.euler.catalog.MicHub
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

    /**
     * v131: o Hey Up não abre mais o microfone sozinho — lê de uma "torneira" do MicHub (a mesma
     * captura do áudio ao vivo), como o assistente do Overdrive faz. Sempre 16 kHz mono.
     */
    class MicPick(val tap: MicHub.Tap) {
        val sampleRate = MicHub.RATE
        val channels = 1
        private var pend: ShortArray? = null
        private var off = 0
        /** v169: passa-alta + ganho automático (mín. +20%) + limitador, antes do reconhecedor. */
        val prep = VozPrep()
        /** Copia até [n] amostras; espera no máximo ~300 ms. 0 = nada chegou. */
        fun read(buf: ShortArray, o: Int, n: Int): Int {
            var p = pend
            if (p == null || off >= p.size) { p = prep.processa(tap.read(300) ?: return 0); pend = p; off = 0 }
            val k = minOf(n, p.size - off)
            System.arraycopy(p, off, buf, o, k); off += k
            return k
        }
        fun close() { try { tap.close() } catch (_: Throwable) {} }
        fun desc() = MicHub.status()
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

    /** Pede uma torneira ao MicHub. null = mic indisponível ([lastMicLog] tem o motivo). */
    private fun openLiveMic(quem: String): MicPick? {
        val t = try { MicHub.open(ctx, quem) } catch (e: Throwable) { null }
        lastMicLog = MicHub.lastInfo
        if (t == null) { CrashLog.stage(ctx, "mic: indisponível — ${MicHub.lastInfo}"); return null }
        CrashLog.stage(ctx, "mic: ${MicHub.status()}")
        return MicPick(t)
    }

    private fun textoDe(json: String): String =
        try { val o = JSONObject(json); o.optString("text").ifBlank { o.optString("partial") }.trim() } catch (_: Throwable) { "" }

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
            val rec = try { novoRecognizer().also { try { it.setWords(true) } catch (_: Throwable) {} } } catch (e: Throwable) {
                onError("Erro ao criar o reconhecedor: ${e.message}"); return@Thread
            }
            // Garante permissão/AppOps do microfone pelo shell do carro ANTES de abrir.
            val permInfo = preparaMicPeloShell()
            var pick = try { openLiveMic(OWNER_PTT) } catch (e: Throwable) {
                rec.close(); onError("Erro ao abrir o microfone: ${e.message}"); return@Thread
            }
            // Mic travado: tenta reiniciar o audioserver sozinho (sem reboot) e abre de novo, antes
            // de desistir. É o que resolve o caso "trava e não volta nem desligando o carro".
            if (pick == null) {
                CrashLog.stage(ctx, "mic: travado -> destravando (reconhecedor do sistema)")
                val rz = try { com.euler.catalog.MicUnstick.kick(ctx) } catch (e: Throwable) { "falhou: ${e.message}" }
                CrashLog.stage(ctx, "mic: unstick -> $rz")
                pick = try { openLiveMic(OWNER_PTT) } catch (_: Throwable) { null }
            }
            if (pick == null) {
                rec.close()
                val tent = lastMicLog.lines().filter { it.isNotBlank() }.takeLast(3).joinToString(" | ")
                Thread { try { com.euler.catalog.CrashReport.send(ctx, "mic", "Hey Up (Falar agora): sem áudio. $permInfo\n$lastMicLog") } catch (_: Throwable) {} }.start()
                onError("Microfone sem áudio (relatório enviado ao painel): $tent · $permInfo")
                return@Thread
            }
            val audio = pick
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
                val gravado = ArrayList<ShortArray>()
                val inicio = System.currentTimeMillis()
                var ultimaFala = inicio
                while (System.currentTimeMillis() - inicio < 15000) {
                    val n = audio.read(buf, 0, buf.size)
                    if (n <= 0) continue
                    val rms = rmsDe(buf, n, pick.channels)
                    if (rms > pico) pico = rms
                    val a16 = paraMono16k(buf, n, pick.channels, pick.sampleRate)
                    if (a16.isNotEmpty()) { rec.acceptWaveForm(a16, a16.size); gravado += a16 }
                    val agora = System.currentTimeMillis()
                    if (rms > limiar) { falou = true; ultimaFala = agora }
                    else if (falou && agora - ultimaFala >= 1500) break
                    else if (!falou && agora - inicio > 6000) break
                }
                val nivel = "%.4f".format(pico)
                CrashLog.stage(ctx, "voz: captura fim (nivelMax=$nivel falou=$falou ${pick.desc()})")
                val voskJson = rec.finalResult
                val textoVosk = textoDe(voskJson)
                // v172: Whisper sobre a mesma gravação (bem mais preciso); Vosk fica de reserva.
                // v173: comando curto e simples ouvido com confiança pelo Vosk vai direto (sem esperar).
                var texto = textoVosk
                val atalho = atalhoVosk(voskJson)
                if (atalho != null) { texto = atalho; ultimoMotor = "vosk (atalho rápido)" }
                else if (falou && Whisper.pronto(ctx)) {
                    val tot = gravado.sumOf { it.size }; val all = ShortArray(tot); var q = 0
                    for (x in gravado) { System.arraycopy(x, 0, all, q, x.size); q += x.size }
                    val w = try { Whisper.transcrever(ctx, all) } catch (_: Throwable) { "" }
                    texto = fundir(w, voskJson)
                } else ultimoMotor = "vosk"
                CrashLog.stage(ctx, "voz: reconhecido ($ultimoMotor) = \"$texto\" · vosk ouviu \"$textoVosk\"")
                when {
                    texto.isNotBlank() -> onText(texto)
                    pico < 0.004 -> onError("Mic abriu (${pick.desc()}) mas veio quase mudo (nivel $nivel).")
                    else -> onError("Nao entendi (nivel $nivel). Fale mais claro apos tocar.")
                }
            } catch (e: Throwable) {
                onError("Erro na captura: ${e.message}"); CrashLog.write(ctx, "voz-captura", e)
            } finally {
                audio.close()
                try { rec.close() } catch (_: Throwable) {}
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

    /** v135: gramática só com a palavra de acordar — o loop ambiente para de transcrever fala solta e disparar sozinho. */
    private fun gramaticaWake(): String {
        val arr = org.json.JSONArray()
        // só frases (sem o "up" solto, que dispararia em "grupo", "ocupado"...)
        WAKE.map { it.trim() }.filter { it.length >= 4 && it != "up" }.distinct().forEach { arr.put(it) }
        arr.put("[unk]")
        return arr.toString()
    }

    // v169: últimos ~2,5 s de áudio (já tratado) — para conferir a palavra de acordar com o modelo livre
    private val anel = ShortArray(16000 * 5 / 2)
    private var anelPos = 0
    private var anelCheio = false
    private fun anelPoe(a: ShortArray, n: Int) {
        for (i in 0 until n) { anel[anelPos] = a[i]; anelPos++; if (anelPos >= anel.size) { anelPos = 0; anelCheio = true } }
    }
    private fun anelUltimos(ms: Int): ShortArray {
        val k = minOf(16 * ms, if (anelCheio) anel.size else anelPos)
        val out = ShortArray(k)
        var p = anelPos - k; if (p < 0) p += anel.size
        for (i in 0 until k) { out[i] = anel[p]; p++; if (p >= anel.size) p = 0 }
        return out
    }

    /** Fala livre que "soa" como Hey Up (o modelo pt transcreve de vários jeitos). */
    private val PARECE_WAKE = Regex("(^|\\s)(h?e[iy]|rei|hei|hey|ei|ai|e|eu|re|rê)\\s*(up|ap|ape|apa|apo|upi|ope|op|ab|abe)(\\s|$)|reape|reup|heyup|eiup|rei ap|hey ap")

    @Volatile var wakeAceitos = 0; private set
    @Volatile var wakeRecusados = 0; private set
    @Volatile var ultimaRecusa = ""; private set
    private var ultimoRelatoRecusa = 0L

    /**
     * v169: confirma a palavra de acordar em 3 filtros, para parar o disparo à toa:
     *  1) energia: o trecho tem fala de verdade (acima do ruído medido);
     *  2) confiança do reconhecedor com gramática (palavra a palavra) ≥ 0,80;
     *  3) o reconhecedor LIVRE, sobre o mesmo áudio, também ouviu algo parecido com "Hey Up".
     */
    private fun confirmaWake(json: String, pick: MicPick): Boolean {
        var motivo = ""
        try {
            val trecho = anelUltimos(1800)
            var pico = 0.0
            run { var i = 0; while (i + 320 <= trecho.size) { var s = 0.0; for (j in i until i + 320) { val v = trecho[j] / 32768.0; s += v * v }; val r = sqrt(s / 320); if (r > pico) pico = r; i += 320 } }
            // o trecho já está com ganho; exige pico bem acima do ruído (também com ganho aplicado)
            val ruidoG = pick.prep.chaoRuido() * pick.prep.ultimoGanho
            if (pico < maxOf(ruidoG * 4.0, 0.03)) { motivo = "pouca energia (pico ${"%.3f".format(pico)})"; return recusa(motivo) }
            val res = try { JSONObject(json).optJSONArray("result") } catch (_: Throwable) { null }
            if (res != null && res.length() > 0) {
                var soma = 0.0; var c = 0
                for (i in 0 until res.length()) { val o = res.optJSONObject(i) ?: continue; val w = o.optString("word"); if (w == "[unk]") continue; soma += o.optDouble("conf", 0.0); c++ }
                val conf = if (c > 0) soma / c else 0.0
                if (conf < 0.80) { motivo = "confiança baixa (${"%.2f".format(conf)})"; return recusa(motivo) }
            }
            val livre = try {
                val r = Recognizer(model, OUT_RATE.toFloat())
                try { r.acceptWaveForm(trecho, trecho.size); textoDe(r.finalResult).lowercase() } finally { r.close() }
            } catch (_: Throwable) { "" }
            val limpo = java.text.Normalizer.normalize(livre, java.text.Normalizer.Form.NFD).replace(Regex("\\p{M}"), "")
            if (limpo.isNotBlank() && !PARECE_WAKE.containsMatchIn(limpo)) { motivo = "modelo livre ouviu \"$livre\""; return recusa(motivo) }
            wakeAceitos++
            return true
        } catch (_: Throwable) { return true }
    }

    private fun recusa(motivo: String): Boolean {
        wakeRecusados++
        ultimaRecusa = motivo
        CrashLog.stage(ctx, "voz: Hey Up recusado — $motivo")
        val agora = System.currentTimeMillis()
        if (agora - ultimoRelatoRecusa > 10 * 60_000L) {   // no máx. 1 relato a cada 10 min no painel
            ultimoRelatoRecusa = agora
            Thread { try { com.euler.catalog.CrashReport.teste(ctx, "Hey Up: disparo falso barrado", true, "$motivo · aceitos=$wakeAceitos recusados=$wakeRecusados") } catch (_: Throwable) {} }.start()
        }
        return false
    }

    private fun loop() {
        val pick = try { openLiveMic(OWNER_AMBIENT) } catch (_: Throwable) { null }
        if (pick == null) {
            onError("Mic nao entrega audio (modo ambiente): ${MicHub.lastInfo}")
            Thread { try { com.euler.catalog.CrashReport.send(ctx, "mic", "Hey Up (modo ambiente): ${MicHub.lastInfo}") } catch (_: Throwable) {} }.start()
            return
        }
        val wake = try { Recognizer(model, OUT_RATE.toFloat(), gramaticaWake()).also { try { it.setWords(true) } catch (_: Throwable) {} } } catch (e: Throwable) {
            pick.close(); onError("Erro ao criar o reconhecedor: ${e.message}"); return
        }
        val buf = ShortArray(1600)   // 100 ms
        try {
            CrashLog.stage(ctx, "voz: ambiente ligado (so 'Hey Up') [${pick.desc()}]")
            while (running) {
                val n = pick.read(buf, 0, buf.size)
                if (n <= 0) continue
                val a16 = buf.copyOf(n)
                anelPoe(a16, n)
                // Decide SÓ no resultado final (nunca no parcial): o parcial oscila e o reconhecedor
                // com gramática curta "encaixa" fala de fundo (rádio) na palavra de acordar → disparava à toa.
                if (!wake.acceptWaveForm(a16, a16.size)) continue
                val json = wake.result
                val bruto = textoDe(json).lowercase()
                try { wake.reset() } catch (_: Throwable) {}
                if (bruto.isBlank()) continue
                val limpo = bruto.replace("[unk]", " ").replace(Regex("\\s+"), " ").trim()
                if (limpo.isBlank()) continue
                val nPalavras = limpo.split(" ").count { it.isNotBlank() }
                // Só acorda se a fala FINAL for curta (até 3 palavras) E contiver a palavra de acordar
                // como palavra isolada — assim uma frase inteira do rádio não dispara.
                val bateu = WAKE.any { val w = it.trim(); limpo == w || limpo.startsWith("$w ") || limpo.endsWith(" $w") || limpo.contains(" $w ") }
                if (bateu && nPalavras <= 3 && confirmaWake(json, pick)) {
                    onWake()
                    val comando = capturarComando(pick, buf)
                    if (comando.isNotBlank()) onText(comando)
                    try { wake.reset() } catch (_: Throwable) {}
                }
            }
        } catch (e: Throwable) {
            onError("Erro na captura: ${e.message}")
        } finally {
            pick.close()
            try { wake.close() } catch (_: Throwable) {}
        }
    }

    /** Depois do "Hey Up": troca para reconhecimento livre e grava o comando (até ~6 s ou o fim da fala). */
    /** v172: espera o assistente terminar de falar ("Oi, pode falar") e descarta esse áudio. */
    private fun esperaFalaDoAssistente(pick: MicPick, buf: ShortArray) {
        val limite = System.currentTimeMillis() + 4000
        while (running && System.currentTimeMillis() < minOf(limite, Speaker.falandoAte)) pick.read(buf, 0, buf.size)
    }

    /**
     * v172: grava a frase do comando (fim por silêncio) e entende com o WHISPER; se o Whisper não
     * estiver pronto (modelo não baixado) ou falhar, usa o Vosk como antes sobre o mesmo áudio.
     */
    private fun capturarComando(pick: MicPick, buf: ShortArray): String {
        esperaFalaDoAssistente(pick, buf)
        val audio = gravarFrase(pick, buf, esperaMs = 5000, silencioMs = 1100, maxMs = 10000) ?: return ""
        return entender(audio)
    }

    /** Grava do início da fala até [silencioMs] de silêncio. null = ninguém falou. */
    private fun gravarFrase(pick: MicPick, buf: ShortArray, esperaMs: Long, silencioMs: Long, maxMs: Long): ShortArray? {
        val partes = ArrayList<ShortArray>()
        var falou = false
        val inicio = System.currentTimeMillis()
        var ultimaFala = inicio
        var chao = -1.0
        var preRolo = ArrayList<ShortArray>()   // ~300 ms antes da fala (não corta a 1ª sílaba)
        while (running && System.currentTimeMillis() - inicio < maxMs) {
            val n = pick.read(buf, 0, buf.size)
            if (n <= 0) continue
            val a = buf.copyOf(n)
            var soma = 0.0; for (v in a) { val f = v / 32768.0; soma += f * f }
            val rms = sqrt(soma / n)
            if (chao < 0) chao = rms else if (!falou) chao = chao * 0.9 + rms * 0.1
            val limiar = maxOf(chao * 2.8, 0.012)
            val agora = System.currentTimeMillis()
            if (rms > limiar) { if (!falou) { partes.addAll(preRolo); falou = true }; ultimaFala = agora }
            if (falou) partes += a else { preRolo += a; if (preRolo.size > 3) preRolo.removeAt(0) }
            if (falou && agora - ultimaFala >= silencioMs) break
            if (!falou && agora - inicio > esperaMs) break
        }
        if (!falou) return null
        val tot = partes.sumOf { it.size }
        val out = ShortArray(tot); var p = 0
        for (x in partes) { System.arraycopy(x, 0, out, p, x.size); p += x.size }
        return out
    }

    @Volatile var ultimoMotor = ""; private set

    /**
     * v173: ATALHO RÁPIDO. Comando curto e simples (abrir app, ar, vidros, travas) que o Vosk ouviu com
     * confiança alta é executado na hora, sem esperar o Whisper. Frases com destino/busca (Waze,
     * YouTube, Spotify) ou ouvidas com dúvida vão para o Whisper. Devolve o texto ou null.
     */
    private fun atalhoVosk(json: String): String? {
        return try {
            val j = JSONObject(json)
            val txt = j.optString("text").trim()
            if (txt.isEmpty()) return null
            val res = j.optJSONArray("result") ?: return null
            var soma = 0.0; var n = 0
            for (i in 0 until res.length()) { val o = res.optJSONObject(i) ?: continue; soma += o.optDouble("conf", 0.0); n++ }
            val conf = if (n > 0) soma / n else 0.0
            if (n == 0 || n > 4 || conf < 0.85) return null
            val a = CommandParser.interpretar(txt)
            val simples = when (a.type) {
                ActionType.OPEN_APP -> a.pkg != null
                ActionType.AC, ActionType.WINDOWS, ActionType.REMOTE_KEY -> true
                else -> false
            }
            if (simples) txt else null
        } catch (_: Throwable) { null }
    }

    /** Áudio 16 kHz mono -> texto. Atalho do Vosk p/ comando simples; senão Whisper; Vosk de reserva. */
    fun entender(audio: ShortArray): String {
        val voskJson = try {
            val r = novoRecognizer(); try { r.setWords(true); r.acceptWaveForm(audio, audio.size); r.finalResult } finally { r.close() }
        } catch (_: Throwable) { "" }
        atalhoVosk(voskJson)?.let { ultimoMotor = "vosk (atalho rápido)"; CrashLog.stage(ctx, "voz: atalho rápido (vosk) = \"$it\""); return it }
        if (Whisper.pronto(ctx)) {
            val w = try { Whisper.transcrever(ctx, audio) } catch (_: Throwable) { "" }
            return fundir(w, voskJson)
        }
        ultimoMotor = "vosk"
        return textoDe(voskJson).trim()
    }

    /**
     * v178: JUNTA o que os dois ouviram num comando só.
     *  1) corrige as palavras do Whisper com a grafia do Vosk quando o Vosk ouviu uma palavra parecida
     *     com confiança alta (ex.: Whisper "Agas" + Vosk "águas" 94% → "águas");
     *  2) testa, nesta ordem: Whisper corrigido, Whisper puro, Vosk, e "colagens" (o comando de um com
     *     o destino do outro) — fica com a primeira frase que o assistente ENTENDE;
     *  3) se nenhuma for entendida, devolve o Whisper corrigido (melhor texto para pedir repetição).
     */
    fun fundir(whisper: String, voskJson: String): String {
        val vosk = textoDe(voskJson).trim()
        val palavrasVosk = palavrasConfiaveis(voskJson)
        val w = whisper.trim()
        if (w.isBlank()) { ultimoMotor = "vosk"; return vosk }
        val corrigido = corrigirComVosk(w, palavrasVosk)
        val candidatos = LinkedHashMap<String, String>()   // texto -> motor
        candidatos[corrigido] = if (corrigido != w) "whisper+vosk" else "whisper"
        candidatos.putIfAbsent(w, "whisper")
        if (vosk.isNotBlank()) candidatos.putIfAbsent(vosk, "vosk")
        // colagem: verbo/app de um + o resto do outro (quando um entendeu o app e o outro o destino)
        val aW = try { CommandParser.interpretar(corrigido) } catch (_: Throwable) { null }
        val aV = try { CommandParser.interpretar(vosk) } catch (_: Throwable) { null }
        if (aW != null && aV != null) {
            if (aW.type == ActionType.UNKNOWN && aV.type == ActionType.WAZE) {
                val dest = Regex("\\b(para|pra|pro|ate|até)\\b\\s+(.*)$", RegexOption.IGNORE_CASE).find(corrigido)?.groupValues?.get(2)
                if (!dest.isNullOrBlank()) candidatos.putIfAbsent("abra o waze e coloque para $dest", "whisper+vosk")
            }
        }
        for ((txt, motor) in candidatos) {
            val a = try { CommandParser.interpretar(txt) } catch (_: Throwable) { continue }
            if (a.type != ActionType.UNKNOWN) {
                ultimoMotor = motor
                CrashLog.stage(ctx, "voz: fusão escolheu ($motor) \"$txt\" · whisper \"$w\" · vosk \"$vosk\"")
                return txt
            }
        }
        ultimoMotor = if (corrigido != w) "whisper+vosk" else "whisper"
        return corrigido
    }

    /** Palavras do Vosk com confiança ≥ 0,80 (minúsculas, sem acento para comparar; guarda a grafia). */
    private fun palavrasConfiaveis(json: String): List<String> = try {
        val res = JSONObject(json).optJSONArray("result")
        val out = ArrayList<String>()
        if (res != null) for (i in 0 until res.length()) {
            val o = res.optJSONObject(i) ?: continue
            val wd = o.optString("word"); if (wd.isBlank() || wd == "[unk]") continue
            if (o.optDouble("conf", 0.0) >= 0.80 && wd.length >= 3) out.add(wd)
        }
        out
    } catch (_: Throwable) { emptyList() }

    private fun semAcento(t: String) = java.text.Normalizer.normalize(t.lowercase(), java.text.Normalizer.Form.NFD).replace(Regex("\\p{M}"), "")

    /** Troca cada palavra do Whisper pela do Vosk quando são parecidas (mas não iguais). */
    private fun corrigirComVosk(w: String, vosk: List<String>): String {
        if (vosk.isEmpty()) return w
        val vs = vosk.map { it to semAcento(it) }
        return w.split(Regex("\\s+")).joinToString(" ") { tok ->
            val limpo = tok.trim(',', '.', '!', '?', ';', ':')
            val n = semAcento(limpo)
            if (n.length < 3) return@joinToString tok
            if (vs.any { it.second == n }) return@joinToString tok
            var melhor: String? = null; var melhorD = Int.MAX_VALUE
            for ((orig, nv) in vs) {
                val d = levenshtein(n, nv)
                val lim = if (maxOf(n.length, nv.length) <= 5) 1 else 2
                if (d <= lim && d < melhorD) { melhorD = d; melhor = orig }
            }
            melhor ?: tok
        }
    }

    private fun levenshtein(a: String, b: String): Int {
        if (a == b) return 0
        var prev = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            val cur = IntArray(b.length + 1); cur[0] = i
            for (j in 1..b.length) cur[j] = minOf(cur[j - 1] + 1, prev[j] + 1, prev[j - 1] + if (a[i - 1] == b[j - 1]) 0 else 1)
            prev = cur
        }
        return prev[b.length]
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
            val pick = try { openLiveMic(OWNER_TEST) } catch (_: Throwable) { null }
            if (pick == null) {
                onResult("Microfone indisponível: $lastMicLog")
                return@Thread
            }
            val gravado = ArrayList<ShortArray>()
            var pico = 0.0; var falou = false
            val audio = pick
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
                    else if (falou && agora - ultimaFala >= 1500) break
                    else if (!falou && agora - inicio > 6000) break
                }
            } catch (e: Throwable) {
                onResult("Erro na captura: ${e.message}")
                return@Thread
            } finally {
                audio.close()
            }
            onResult(analisar(gravado, pick, pico, falou))
        }, "hey-up-teste").start()
    }

    private fun analisar(gravado: List<ShortArray>, pick: MicPick, pico: Double, falou: Boolean): String {
        // Passada 1: várias possibilidades (alternativas). Passada 2: palavra a palavra com confiança.
        val alts = ArrayList<Pair<String, Double>>()
        var palavras = ""
        var voskJsonPalavras = ""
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
                voskJsonPalavras = r2.finalResult
                val j = JSONObject(voskJsonPalavras)
                val res = j.optJSONArray("result")
                if (res != null) palavras = (0 until res.length()).mapNotNull { res.optJSONObject(it) }
                    .joinToString(" · ") { "${it.optString("word")} ${"%.0f".format(it.optDouble("conf", 0.0) * 100)}%" }
                if (alts.isEmpty()) j.optString("text").trim().takeIf { it.isNotEmpty() }?.let { alts += it to 0.0 }
            } finally { r2.close() }
        } catch (_: Throwable) {}

        val sb = StringBuilder()
        // v172: o que o Whisper entendeu da mesma gravação (é ele que o assistente usa quando pronto)
        val wTxt = try {
            if (Whisper.pronto(ctx)) { val tot = gravado.sumOf { it.size }; val all = ShortArray(tot); var q = 0
                for (x in gravado) { System.arraycopy(x, 0, all, q, x.size); q += x.size }
                Whisper.transcrever(ctx, all) } else null
        } catch (_: Throwable) { null }
        if (wTxt != null) {
            sb.append("WHISPER OUVIU: \"").append(wTxt).append("\"  (").append("%.1f".format(Whisper.ultimoTempoMs / 1000.0)).append(" s · ").append(Whisper.escolhido(ctx).id).append(")\n")
            if (Whisper.ultimasEtapas.isNotBlank()) sb.append("  tempos: ").append(Whisper.ultimasEtapas).append("\n")
            if (wTxt.isNotBlank()) { val aw = CommandParser.interpretar(wTxt); sb.append("  → o assistente faria: ").append(aw.type).append(" · ").append(aw.speak).append("\n") }
            if (wTxt.isNotBlank()) {
                val comb = try { fundir(wTxt, voskJsonPalavras) } catch (_: Throwable) { wTxt }
                val ac = CommandParser.interpretar(comb)
                sb.append("\nCOMBINADO (Whisper + Vosk) — é o que o Hey Up usa: \"").append(comb).append("\"  [").append(ultimoMotor).append("]\n")
                sb.append("  → o assistente faria: ").append(ac.type).append(" · ").append(ac.speak)
                ac.pkg?.let { sb.append(" · ").append(it) }
                ac.destination?.let { sb.append(" · destino: ").append(it) }
                sb.append("\n")
            }
            sb.append("\n(abaixo: o que o Vosk, sozinho, entendeu)\n")
        } else sb.append("Whisper: ").append(Whisper.status(ctx)).append("\n\n")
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
        const val OWNER_AMBIENT = "Hey Up (modo ambiente)"
        const val OWNER_TEST = "Hey Up (teste de pronúncia)"
    }
}
