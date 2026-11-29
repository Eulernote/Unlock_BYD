package com.euler.catalog

import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognizerIntent
import android.speech.RecognitionListener
import android.speech.SpeechRecognizer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Destrava o microfone quando ele "congela" neste BYD.
 *
 * Descoberta em campo: reiniciar a central (ou o audioserver) NÃO destrava. O que destrava é
 * OUTRO app abrir o microfone — na prática, a busca por voz do YouTube, que usa o reconhecedor de
 * voz do Google. Ao abrir uma sessão de reconhecimento, o HAL de entrada é re-inicializado e o
 * microfone volta a entregar áudio para o nosso app.
 *
 * Aqui a gente replica isso de dentro do app, sem depender do usuário abrir o YouTube:
 *  1) Alterna o modo de áudio (NORMAL -> IN_COMMUNICATION -> NORMAL) e tira o mudo — força o HAL a
 *     re-rotear a entrada, como um app de chamada faria.
 *  2) Abre uma sessão curta do SpeechRecognizer do sistema (o mesmo caminho do YouTube) e encerra —
 *     esse é o "chute" que efetivamente destrava.
 *
 * Tudo é best-effort: se o reconhecedor não existir, fica só o passo 1.
 */
object MicUnstick {
    private const val TAG = "UBYD-mic"

    /** Executa o destravamento e espera terminar. Pode ser chamado de qualquer thread. @return relatório curto. */
    fun kick(ctx: Context): String {
        val app = ctx.applicationContext
        val sb = StringBuilder()
        // Passo 1 — alternância de modo de áudio (barato, sem dependências).
        try {
            val am = app.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val prev = am.mode
            try { am.isMicrophoneMute = false } catch (_: Throwable) {}
            try { am.mode = AudioManager.MODE_IN_COMMUNICATION } catch (_: Throwable) {}
            try { Thread.sleep(250) } catch (_: Throwable) {}
            try { am.mode = AudioManager.MODE_NORMAL } catch (_: Throwable) {}
            // restaura o modo anterior se não era NORMAL
            if (prev != AudioManager.MODE_NORMAL) try { am.mode = prev } catch (_: Throwable) {}
            sb.append("modo-audio ok")
        } catch (t: Throwable) { sb.append("modo-audio: ${t.message}") }

        // Passo 2 — sessão curta do reconhecedor do sistema (o "chute" que o YouTube dá).
        val rec = kickRecognizer(app)
        sb.append(" · reconhecedor: ").append(rec)
        return sb.toString()
    }

    /** Abre e fecha uma sessão do SpeechRecognizer na main thread; espera ~2s pelo sinal de que abriu o mic. */
    private fun kickRecognizer(app: Context): String {
        if (!SpeechRecognizer.isRecognitionAvailable(app)) return "indisponível"
        val latch = CountDownLatch(1)
        val resultado = java.util.concurrent.atomic.AtomicReference("sem sinal")
        val main = Handler(Looper.getMainLooper())
        var sr: SpeechRecognizer? = null
        main.post {
            try {
                sr = SpeechRecognizer.createSpeechRecognizer(app)
                sr?.setRecognitionListener(object : RecognitionListener {
                    override fun onReadyForSpeech(params: Bundle?) { resultado.set("abriu o mic"); latch.countDown() }
                    override fun onBeginningOfSpeech() {}
                    override fun onRmsChanged(rmsdB: Float) {}
                    override fun onBufferReceived(buffer: ByteArray?) {}
                    override fun onEndOfSpeech() {}
                    override fun onError(error: Int) {
                        // ERROR_NO_MATCH/ERROR_SPEECH_TIMEOUT = chegou a abrir o mic; os outros não.
                        resultado.set(if (error == SpeechRecognizer.ERROR_NO_MATCH ||
                            error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT) "abriu o mic" else "erro $error")
                        latch.countDown()
                    }
                    override fun onResults(results: Bundle?) { resultado.set("abriu o mic"); latch.countDown() }
                    override fun onPartialResults(partialResults: Bundle?) { resultado.set("abriu o mic"); latch.countDown() }
                    override fun onEvent(eventType: Int, params: Bundle?) {}
                })
                val i = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                    .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    .putExtra(RecognizerIntent.EXTRA_LANGUAGE, "pt-BR")
                sr?.startListening(i)
            } catch (t: Throwable) { resultado.set("falhou: ${t.message}"); latch.countDown() }
        }
        try { latch.await(2500, TimeUnit.MILLISECONDS) } catch (_: Throwable) {}
        // encerra a sessão na main thread (dá tempo do HAL assentar)
        main.post { try { sr?.cancel() } catch (_: Throwable) {}; try { sr?.destroy() } catch (_: Throwable) {} }
        try { Thread.sleep(400) } catch (_: Throwable) {}
        return resultado.get()
    }
}
