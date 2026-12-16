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
        // Motivo escrito pelo WebRTC antes de abortar (fica no log principal, não no de crash).
        if (pend?.first?.startsWith("câmera") == true || pend?.first?.startsWith("microfone") == true)
            sb.append("\nLOG DO WEBRTC (motivo da queda):\n").append(webrtcLog(app).takeLast(4500)).append('\n')
        // Pilha nativa / erro do sistema: buffer de crash do logcat (o shell do carro tem acesso).
        try {
            val r = AdbShell.run(app, "logcat -b crash -d -t 120 2>/dev/null | tail -n 120", 15000)
            val out = r.output.trim()
            if (out.isNotBlank()) sb.append("\nLOGCAT (crash):\n").append(out.takeLast(3500))
        } catch (_: Throwable) {}
        send(app, "crash", sb.toString())
    }

    // ---------------- Coleta automática pelo shell do carro (v132) ----------------
    // Antes era preciso rodar estes comandos à mão por ADB; agora vão junto nos relatórios.

    private fun sh(ctx: Context, cmd: String, timeoutMs: Int = 15000): String = try {
        AdbShell.run(ctx.applicationContext, cmd, timeoutMs).output.trim()
    } catch (t: Throwable) { "(shell falhou: ${t.message})" }

    /** Motivo exato de uma queda do WebRTC: ele escreve no log (tag "rtc") antes de fechar o app. */
    fun webrtcLog(ctx: Context): String =
        sh(ctx, "logcat -d -b main -s rtc:V 2>/dev/null | tail -n 40; echo '-- erros webrtc'; " +
            "logcat -d -b main -t 8000 2>/dev/null | grep -E 'Check failed|Fatal error|org.webrtc|PeerConnection|NetworkMonitor' | tail -n 25")

    /** Por que o Android recusa/aceita a gravação: linhas do log de áudio. */
    fun audioLog(ctx: Context): String =
        sh(ctx, "logcat -d -b main,system -t 6000 2>/dev/null | grep -iE 'AudioRecord|AudioPolicy|APM_|AudioFlinger|startInput|RECORD_AUDIO|app op|AudioSystem|AudioService' | tail -n 60")

    /**
     * v133: com que pacote o processo do app está se identificando para o Android. Tem que ser
     * com.euler.catalog. Se aparecer "android", algo rodou ActivityThread.systemMain() aqui dentro
     * e o Android vai recusar o microfone (e outras coisas) para o app.
     */
    fun identidade(ctx: Context): String {
        val op = try {
            Class.forName("android.app.ActivityThread").getMethod("currentOpPackageName").invoke(null) as? String
        } catch (t: Throwable) { "? (${t.javaClass.simpleName})" }
        val proc = try { if (android.os.Build.VERSION.SDK_INT >= 28) android.app.Application.getProcessName() else "?" } catch (_: Throwable) { "?" }
        val ok = op == ctx.packageName
        return "identidade do app: opPackage=$op · processo=$proc " + (if (ok) "(OK)" else "(ERRADO — o Android vai recusar o microfone)")
    }

    /** Estado do microfone no sistema: permissão, AppOps, entradas abertas e quem está gravando. */
    fun audioState(ctx: Context): String {
        val pkg = ctx.packageName
        return identidade(ctx) + "\n" + sh(ctx, "echo '-- permissão'; dumpsys package $pkg 2>/dev/null | grep -iE 'RECORD_AUDIO|targetSdk' | head -n 6; " +
            "echo '-- appops'; cmd appops get $pkg RECORD_AUDIO 2>/dev/null; appops get --uid $pkg RECORD_AUDIO 2>/dev/null | head -n 3; " +
            "echo '-- audio_policy'; dumpsys media.audio_policy 2>/dev/null | grep -iE -A8 'Inputs dump|AudioRecord|Record clients|Input [0-9]' | head -n 80; " +
            "echo '-- audio_flinger'; dumpsys media.audio_flinger 2>/dev/null | grep -iE -A14 'Input thread' | head -n 70; " +
            "echo '-- gravações'; dumpsys audio 2>/dev/null | grep -iE -A10 'RecordActivityMonitor' | head -n 25", 25000)
    }

    /**
     * v133: resultado de qualquer coisa testada no carro — dando certo OU não — vai para a aba
     * Diagnóstico (tipo "teste"). Não trava quem chama (envia numa thread).
     */
    fun teste(ctx: Context, assunto: String, ok: Boolean, detalhe: String) {
        val app = ctx.applicationContext
        Thread {
            try { send(app, "teste", (if (ok) "✅ " else "❌ ") + assunto + "\n" + detalhe.take(6000)) } catch (_: Throwable) {}
        }.start()
    }

    /** Envia um relatório ao painel (aba Diagnóstico). type: crash | mic | pronuncia | info | teste. */
    /** v228: texto grande (ex.: diagnóstico com todas as propriedades) vai em partes de ~8,5 mil
     *  caracteres, quebrando por linha. As partes vão primeiro e o resumo por último (fica no topo). */
    fun sendLongo(ctx: Context, type: String, resumo: String, extra: String, titulo: String): Boolean {
        val partes = ArrayList<String>(); val cur = StringBuilder()
        for (l in extra.lines()) {
            if (cur.length + l.length + 1 > 8500) { partes.add(cur.toString()); cur.setLength(0) }
            cur.append(l.take(8400)).append('\n')
        }
        if (cur.isNotBlank()) partes.add(cur.toString())
        val lim = partes.take(15)
        for ((i, p) in lim.withIndex().reversed()) send(ctx, type, "$titulo — parte ${i + 1}/${lim.size}\n$p")
        return send(ctx, type, resumo + if (lim.isNotEmpty()) "\n(lista completa em ${lim.size} parte(s) logo abaixo)" else "")
    }

    /** v232: manda qualquer texto de diagnóstico ao painel; se for grande, em partes (quebrando por linha). */
    fun sendTexto(ctx: Context, type: String, titulo: String, text: String): Boolean {
        if (text.length <= 8800) return send(ctx, type, text)
        val partes = ArrayList<String>(); val cur = StringBuilder()
        for (l in text.lines()) {
            if (cur.length + l.length + 1 > 8500) { partes.add(cur.toString()); cur.setLength(0) }
            cur.append(l.take(8400)).append('\n')
        }
        if (cur.isNotBlank()) partes.add(cur.toString())
        var ok = true
        val lim = partes.take(20)
        for ((i, pt) in lim.withIndex()) { ok = send(ctx, type, "[$titulo — parte ${i + 1}/${lim.size}]\n$pt") && ok; try { Thread.sleep(300) } catch (_: Throwable) {} }
        return ok
    }

    fun send(ctx: Context, type: String, text: String): Boolean = try {
        val body = JSONObject().put("id", Store.carId(ctx)).put("type", type).put("vc", vc(ctx))
            .put("text", text.take(9000)).toString()
        Store.httpPostJson(Store.SERVER + "/api/diag", body) != null
    } catch (_: Throwable) { false }

    private fun vc(ctx: Context): Int = try {
        @Suppress("DEPRECATION") ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionCode
    } catch (_: Throwable) { 0 }
}
