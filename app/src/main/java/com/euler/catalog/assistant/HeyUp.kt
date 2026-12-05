package com.euler.catalog.assistant

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import com.euler.catalog.CrashReport

/**
 * HEY UP SEMPRE LIGADO (v134). A partir do momento em que o app tem o microfone, o assistente fica
 * ouvindo em segundo plano SÓ a palavra "Hey Up" (modo ambiente, gramática leve que já existe no
 * VoiceEngine). Ao ouvir "Hey Up": responde "Oi, pode falar", mostra um aviso curto na tela, ouve o
 * comando, executa e confirma, e volta a esperar. O "Falar agora" continua igual.
 *
 * É ADITIVO: só liga o modo ambiente do VoiceEngine (que já era usado pela tela de teste) a partir do
 * serviço de monitoramento. Dá para desligar pelo menu oculto. Nada aqui lança exceção.
 */
object HeyUp {
    @Volatile private var engine: VoiceEngine? = null
    @Volatile private var speaker: Speaker? = null
    @Volatile private var exec: AssistantExecutor? = null
    @Volatile private var ligado = false
    @Volatile private var disparos = 0
    @Volatile private var ultimoErro = 0L
    private val ui = Handler(Looper.getMainLooper())

    private fun prefs(ctx: Context) = ctx.applicationContext.getSharedPreferences("ubyd_heyup", Context.MODE_PRIVATE)

    /**
     * v169: DESLIGADO por padrão. Só liga quando alguém aperta "Ligar Hey Up" (carro novo ou atualizado
     * vem desligado). Chave nova de propósito: quem estava com o "sempre" antigo ligado volta desligado.
     */
    private const val K_SEMPRE = "sempre_v169"
    fun habilitado(ctx: Context): Boolean = prefs(ctx).getBoolean(K_SEMPRE, false)

    fun setHabilitado(ctx: Context, v: Boolean) {
        prefs(ctx).edit().putBoolean(K_SEMPRE, v).apply()
        // v172: ao ligar o Hey Up, baixa o modelo do Whisper (uma vez) se ainda não tiver
        if (v) try { if (Whisper.libOk && !Whisper.baixado(ctx)) Whisper.baixar(ctx) } catch (_: Throwable) {}
        if (v) ligar(ctx) else desligar()
    }

    fun estado(): String = if (ligado) "ligado · $disparos disparo(s)" else "desligado"

    /** Liga o modo ambiente em segundo plano (idempotente). */
    @Synchronized
    fun ligar(ctx: Context) {
        val app = ctx.applicationContext
        if (ligado) return
        if (!habilitado(app)) return
        try { engine?.stop() } catch (_: Throwable) {}   // v135: não deixa sobrar motor antigo ("2 ouvindo")
        engine = null
        try {
            if (speaker == null) speaker = Speaker(app)
            if (exec == null) exec = AssistantExecutor(app)
            val e = VoiceEngine(app,
                onWake = {
                    try { speaker?.speak("Oi, pode falar") } catch (_: Throwable) {}
                    avisoTela(app, "🎤 Pode falar")
                },
                onText = { txt -> executar(app, txt) },
                onError = { msg -> aoErro(app, msg) })
            engine = e
            e.start()
            ligado = true
            try { Whisper.preCarregar(app) } catch (_: Throwable) {}
            CrashReport.teste(app, "Hey Up sempre ligado", true, "modo ambiente iniciado — diga \"Hey Up\" para acionar.")
        } catch (t: Throwable) {
            ligado = false
            CrashReport.teste(app, "Hey Up sempre ligado", false, "falhou ao iniciar: ${t.javaClass.simpleName} ${t.message}")
        }
    }

    @Synchronized
    fun desligar() {
        try { engine?.stop() } catch (_: Throwable) {}
        try { Whisper.liberar() } catch (_: Throwable) {}
        engine = null
        ligado = false
    }

    private fun executar(app: Context, frase: String) {
        disparos++
        val n = disparos
        Thread {
            var acao = "?"; var resposta = ""
            try {
                val a = CommandParser.interpretar(frase)
                acao = a.type.name
                resposta = try { exec?.execute(a) ?: "" } catch (e: Throwable) { "Erro: ${e.message}" }
                if (resposta.isNotBlank()) try { speaker?.speak(resposta) } catch (_: Throwable) {}
            } catch (t: Throwable) {
                resposta = "Erro ao interpretar: ${t.message}"
            }
            try { CrashReport.teste(app, "Hey Up disparo #$n", !resposta.startsWith("Erro"),
                "ouviu: \"$frase\"\nação: $acao\nresposta: $resposta") } catch (_: Throwable) {}
        }.start()
    }

    /** Se o mic ainda não estava pronto, tenta de novo daqui a pouco (no máx. 1 relato a cada 2 min). */
    private fun aoErro(app: Context, msg: String) {
        ligado = false
        try { engine?.stop() } catch (_: Throwable) {}   // fecha a torneira do motor que falhou
        engine = null
        val agora = System.currentTimeMillis()
        if (agora - ultimoErro > 120_000L) {
            ultimoErro = agora
            try { CrashReport.send(app, "mic", "Hey Up sempre ligado parou: $msg — vou tentar religar.") } catch (_: Throwable) {}
        }
        ui.postDelayed({ try { if (habilitado(app)) ligar(app) } catch (_: Throwable) {} }, 30_000)
    }

    private fun avisoTela(app: Context, texto: String) {
        ui.post { try { Toast.makeText(app, texto, Toast.LENGTH_SHORT).show() } catch (_: Throwable) {} }
    }
}
