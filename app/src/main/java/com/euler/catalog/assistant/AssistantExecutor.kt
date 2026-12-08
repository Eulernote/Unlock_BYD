package com.euler.catalog.assistant

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log

/**
 * Executa a Action devolvida pelo CommandParser: abre apps, dispara intents de
 * Waze/Spotify/YouTube e aciona o carro via BydControl. Devolve a frase a ser
 * falada pela voz (Razo) — quem fala é a camada de voz (AssistantService).
 *
 * As partes de carro (ar/vidros/power) rodam em thread de fundo pelo chamador,
 * porque powerOn dorme 2s e as chamadas bydauto podem bloquear.
 */
class AssistantExecutor(private val ctx: Context) {

    private val TAG = "AssistantExec"

    /** Executa e devolve o texto de resposta falada. */
    fun execute(a: Action): String {
        try {
            when (a.type) {
                ActionType.OPEN_APP -> {
                    val p = a.pkg ?: a.appLabel?.let { AppCatalog.resolveByLabel(ctx, it) }
                    when {
                        p != null -> openApp(p)
                        a.appLabel != null -> return "Nao encontrei esse app no carro."
                        else -> {} // ação interna (ex.: câmeras) — só fala
                    }
                }
                ActionType.WAZE -> a.destination?.let { openWaze(it) }
                ActionType.MEDIA -> a.query?.let { openMedia(a.pkg, it) }
                ActionType.AC -> runAc(a)
                ActionType.WINDOWS -> runWindows(a)
                ActionType.REMOTE_KEY -> runRemote(a)
                ActionType.INFO -> {}
                ActionType.UNKNOWN -> {}
            }
        } catch (e: Throwable) {
            Log.w(TAG, "execute ${a.type} falhou: ${e.message}")
            return "Nao consegui fazer isso agora."
        }
        return a.speak
    }

    private fun openApp(pkg: String) {
        val launch = ctx.packageManager.getLaunchIntentForPackage(pkg)
        if (launch != null) {
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ctx.startActivity(launch)
        } else {
            Log.w(TAG, "app nao instalado: $pkg")
        }
    }

    private fun openWaze(dest: String) {
        val uri = Uri.parse("https://waze.com/ul?q=" + Uri.encode(dest) + "&navigate=yes")
        val i = Intent(Intent.ACTION_VIEW, uri).apply {
            setPackage("com.waze")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        try { ctx.startActivity(i) } catch (e: Exception) {
            // Waze nao instalado -> abre no navegador/loja
            ctx.startActivity(Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }

    private fun openMedia(pkg: String?, query: String) {
        if (pkg != null && pkg.contains("spotify")) {
            // Spotify: busca via intent de SEARCH
            val i = Intent(Intent.ACTION_VIEW, Uri.parse("spotify:search:" + Uri.encode(query))).apply {
                setPackage("com.spotify.music"); addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            try { ctx.startActivity(i); return } catch (_: Exception) {}
        }
        // YouTube: abre direto na PÁGINA DE RESULTADOS dentro do app. O ACTION_SEARCH é ignorado
        // pelo ReVanced (abre a home); o VIEW da URL de resultados com o pacote setado é confiável.
        val ytPkg = pkg ?: "app.revanced.android.youtube"
        val resultados = Uri.parse("https://www.youtube.com/results?search_query=" + Uri.encode(query))
        val inApp = Intent(Intent.ACTION_VIEW, resultados).apply {
            `package` = ytPkg; addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        try { ctx.startActivity(inApp); return } catch (_: Exception) {}
        // alternativa: ACTION_SEARCH
        try {
            ctx.startActivity(Intent(Intent.ACTION_SEARCH).apply {
                `package` = ytPkg; putExtra("query", query); addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }); return
        } catch (_: Exception) {}
        // fallback: navegador
        ctx.startActivity(Intent(Intent.ACTION_VIEW, resultados).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    // v186: se o carro negar ao app (ex.: Denza), repete o mesmo comando pelo shell (CarCtl).
    private fun viaShell(args: String) { Thread { try { com.euler.catalog.AdbShell.carCtl(ctx, args) } catch (_: Throwable) {} }.start() }
    private fun shellPrimeiro() = try { com.euler.catalog.AdbShell.ctlViaShell(ctx) } catch (_: Throwable) { false }

    private fun runAc(a: Action) {
        when (a.method) {
            "start" -> if (shellPrimeiro() || !BydControl.acStart(ctx)) viaShell("ac_on")
            "stop" -> if (shellPrimeiro() || !BydControl.acStop(ctx)) viaShell("ac_off")
            "setAcTemperature" -> if (a.args.size >= 2) { if (shellPrimeiro() || !BydControl.acTemperature(ctx, a.args[0], a.args[1])) viaShell("temp ${a.args[1]}") }
            "setAcWindLevel" -> if (a.args.size >= 2) { if (shellPrimeiro() || !BydControl.acWindLevel(ctx, a.args[1])) viaShell("fan ${a.args[1]}") }
        }
    }

    private fun runWindows(a: Action) {
        if (a.method == "setAllWindowState" && a.args.size == 4) {
            if (shellPrimeiro() || !BydControl.setWindows(ctx, a.args[0], a.args[1], a.args[2], a.args[3]))
                viaShell("winall ${a.args[0]} ${a.args[1]} ${a.args[2]} ${a.args[3]}")
        }
        // "setAllWindowState(ventilar)" entra quando confirmarmos o valor de ventilacao por modelo
    }

    private fun runRemote(a: Action) {
        when (a.remoteCode) {
            1 -> BydControl.powerOn(ctx)   // usa a sequencia 9 -> 2s -> 1
            9 -> BydControl.powerOff(ctx)
            else -> a.remoteCode?.let { BydControl.remoteKey(ctx, it) }
        }
    }
}
