package com.euler.catalog

import android.content.Context
import android.os.Process
import org.json.JSONObject
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Relatório de falhas (v131). Até a v130 o app caía no carro e ninguém via o motivo: o erro ficava
 * só no logcat do carro. Agora:
 *  1) Erro Java (exceção não tratada): grava a pilha num arquivo antes do app morrer.
 *  2) Erro nativo (WebRTC, câmera da BYD, Vosk — não gera pilha Java): cada etapa sensível marca
 *     "onde estou" (mark). Se o app morrer no meio, a próxima abertura acha a etapa pendente.
 *  3) Na próxima abertura (flush), junta tudo + o buffer de crash do logcat (lido pelo ADB local,
 *     que tem a pilha nativa) e manda ao painel (/api/diag), aba Diagnóstico da ficha do veículo.
 */
object CrashReport {
    private const val FILE_CRASH = "crash_java.txt"
    private const val FILE_STAGE = "crash_stage.txt"
    private val fmt get() = SimpleDateFormat("dd/MM HH:mm:ss", Locale.US)

    @Volatile private var appCtx: Context? = null

    fun install(ctx: Context) {
        val app = ctx.applicationContext
        appCtx = app
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            try {
                val sw = StringWriter(); e.printStackTrace(PrintWriter(sw))
                val stage = readStage(app)
                File(app.filesDir, FILE_CRASH).writeText(
                    "${fmt.format(Date())} v${vc(app)} thread=${t.name}\n" +
                        (if (stage != null) "etapa: $stage\n" else "") + sw.toString().take(6000))
            } catch (_: Throwable) {}
            prev?.uncaughtException(t, e)
        }
    }

    /** Marca a etapa sensível atual (sobrevive a crash nativo). Ex.: "câmera: abrindo AVM id 3". */
    fun mark(stage: String) {
        val c = appCtx ?: return
        try { File(c.filesDir, FILE_STAGE).writeText("${Process.myPid()}|${System.currentTimeMillis()}|$stage") } catch (_: Throwable) {}
    }

    /** Etapa sensível terminou bem: limpa a marca. */
    fun clear() {
        val c = appCtx ?: return
        try { File(c.filesDir, FILE_STAGE).delete() } catch (_: Throwable) {}
    }

    private fun readStage(ctx: Context): String? = try {
        val f = File(ctx.filesDir, FILE_STAGE)
        if (f.exists()) f.readText().split("|", limit = 3).getOrNull(2) else null
    } catch (_: Throwable) { null }

    class Pending(val first: String, val second: Long, val pid: Int)

    /**
     * Etapa que ficou pendente de um processo ANTERIOR (= o app morreu no meio dela, por queda
     * OU porque a BYD fechou o app/desligou a central). first = etapa, second = quando, pid = processo morto.
     */
    fun pendingFromDeadProcess(ctx: Context): Pending? = try {
        val f = File(ctx.filesDir, FILE_STAGE)
        if (!f.exists()) null else {
            val p = f.readText().split("|", limit = 3)
            val pid = p.getOrNull(0)?.toIntOrNull() ?: -1
            val ts = p.getOrNull(1)?.toLongOrNull() ?: 0L
            if (pid != Process.myPid() && p.size == 3) Pending(p[2], ts, pid) else null
        }
    } catch (_: Throwable) { null }

    /**
     * O processo [pid] morreu por QUEDA (não por ter sido fechado)? Procura no buffer de crash do
     * logcat a marca do Android para esse processo ("PID: 1234" no erro Java, "pid: 1234" no nativo).
     * true = caiu · false = log lido e sem queda (foi fechado) · null = não deu para ler o log.
     */
    fun diedByCrash(ctx: Context, pid: Int): Boolean? = try {
        if (pid <= 0) null else {
            val r = AdbShell.run(ctx, "logcat -b crash -d 2>/dev/null | grep -ciE 'pid: $pid([^0-9]|$)'; echo UBYD_END", 12000)
            if (!r.output.contains("UBYD_END")) null
            else (r.output.substringBefore("UBYD_END").trim().lines().lastOrNull()?.trim()?.toIntOrNull() ?: 0) > 0
        }
    } catch (_: Throwable) { null }

    /** Chamado ao subir o serviço/abrir o app (em thread de fundo): envia ao painel o que sobrou do crash anterior. */
    @Synchronized fun flush(ctx: Context) {
        val app = ctx.applicationContext
        val sb = StringBuilder()
        try {
            val jf = File(app.filesDir, FILE_CRASH)
            if (jf.exists()) { sb.append("ERRO JAVA:\n").append(jf.readText()).append("\n"); jf.delete() }
        } catch (_: Throwable) {}
        val pend = pendingFromDeadProcess(app)
        val sp = app.getSharedPreferences("ubyd_crash", Context.MODE_PRIVATE)
        if (pend != null && sp.getLong("sentTs", 0L) != pend.second) {
            sp.edit().putLong("sentTs", pend.second).apply()   // não reenvia a mesma queda
            val caiu = diedByCrash(app, pend.pid)
            sb.append(when (caiu) { true -> "O APP CAIU NA ETAPA: "; false -> "O APP FOI FECHADO (sem erro) NA ETAPA: "; else -> "O APP PAROU NA ETAPA: " })
                .append(pend.first).append(" (").append(fmt.format(Date(pend.second))).append(")\n")
            // não apaga aqui: o LiveCam usa essa marca para o "freio" de câmera. Ele limpa quando decidir.
        }
        if (sb.isEmpty()) return
        // Pilha nativa / erro do sistema: buffer de crash do logcat (o shell do carro tem acesso).
        try {
            val r = AdbShell.run(app, "logcat -b crash -d -t 120 2>/dev/null | tail -n 120", 15000)
            val out = r.output.trim()
            if (out.isNotBlank()) sb.append("\nLOGCAT (crash):\n").append(out.takeLast(7000))
        } catch (_: Throwable) {}
        send(app, "crash", sb.toString())
    }

    /** Envia um relatório ao painel (aba Diagnóstico). type: crash | mic | pronuncia | info. */
    fun send(ctx: Context, type: String, text: String): Boolean = try {
        val body = JSONObject().put("id", Store.carId(ctx)).put("type", type).put("vc", vc(ctx))
            .put("text", text.take(9000)).toString()
        Store.httpPostJson(Store.SERVER + "/api/diag", body) != null
    } catch (_: Throwable) { false }

    private fun vc(ctx: Context): Int = try {
        @Suppress("DEPRECATION") ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionCode
    } catch (_: Throwable) { 0 }
}
