package com.euler.catalog

import android.content.Context
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.SystemClock
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Microfone do app — UMA captura só, compartilhada (v131, refeito após a engenharia reversa do
 * Overdrive, Sentry, YouTube e Electro, que nunca travam o mic neste BYD).
 *
 * O que os quatro fazem igual, e o nosso fazia diferente:
 *  - Abrem o mic com UMA configuração fixa e mantêm aberto. (Nós varríamos até ~20 combinações de
 *    fonte/taxa/canais abrindo e fechando em sequência.)
 *  - Um único dono: o Overdrive tem uma captura só e o assistente de voz, a gravação e o áudio ao
 *    vivo RECEBEM dela. (Nós abríamos 2–3 capturas ao mesmo tempo no mesmo app: Hey Up ambiente,
 *    Falar agora, Ouvir do cliente — e ainda um processo de diagnóstico no shell.)
 *  - Param assim: stop() → espera a thread de leitura sair → release(). (Nós dávamos release() de
 *    outra thread com a leitura em andamento.)
 *  - Esperam o estado RECORDING confirmar depois do startRecording().
 *  - Não mexem no modo de áudio nem no mudo do sistema para abrir o mic (o Sentry só CEDE o mic
 *    quando o Android está em chamada).
 *
 * Configuração: a do YouTube (que é justamente o que "destravava" o mic): VOICE_RECOGNITION, 16 kHz,
 * mono, construtor clássico. 16 kHz é o que o Vosk usa e o que o áudio ao vivo envia, sem conversão.
 * Reserva (só se a principal não entregar áudio): MIC a 48 kHz (Sentry/Overdrive), reduzida a 16 kHz.
 *
 * Quem precisa de áudio pede uma "torneira" (Tap) e lê blocos de 20 ms. A captura liga com a 1ª
 * torneira e desliga sozinha 3 s depois que a última fecha.
 */
object MicHub {
    const val RATE = 16000

    private class Cfg(val source: Int, val rate: Int, val nome: String)
    private val PRINCIPAL = Cfg(MediaRecorder.AudioSource.VOICE_RECOGNITION, 16000, "VOICE_RECOGNITION 16 kHz")
    private val RESERVA = Cfg(MediaRecorder.AudioSource.MIC, 48000, "MIC 48 kHz")

    class Tap internal constructor(val name: String) : AutoCloseable {
        internal val q = LinkedBlockingQueue<ShortArray>(250)   // ~5 s de áudio
        @Volatile internal var open = true
        /** Próximo bloco de 20 ms (16 kHz mono) ou null se nada chegou no tempo. */
        fun read(timeoutMs: Long): ShortArray? = try { q.poll(timeoutMs, TimeUnit.MILLISECONDS) } catch (_: InterruptedException) { null }
        internal fun offer(a: ShortArray) { if (!q.offer(a)) { q.poll(); q.offer(a) } }
        override fun close() { if (open) { open = false; detach(this) } }
    }

    private val lock = Object()
    private val taps = CopyOnWriteArrayList<Tap>()
    @Volatile private var rec: AudioRecord? = null
    @Volatile private var reader: Thread? = null
    @Volatile private var running = false
    @Volatile private var cfgAtual: Cfg? = null
    @Volatile private var frames = 0L
    @Volatile private var lastFrameAt = 0L
    @Volatile var lastInfo: String = "parado"; private set
    @Volatile private var limpouSobras = false

    /** Abre uma torneira. null = não deu para abrir o mic ([lastInfo] diz o motivo). */
    fun open(ctx: Context, name: String): Tap? {
        val app = ctx.applicationContext
        limparSobras(app)
        var err = ""
        synchronized(lock) {
            val t = Tap(name)
            taps += t
            if (running && rec != null) return t
            val e = startLocked(app)
            if (e == null) return t
            taps.remove(t)
            lastInfo = e
            err = e
        }
        relatarFalha(app, name, err)
        return null
    }

    @Volatile private var ultimoRelato = 0L
    /** v132: quando o Android recusa o mic, manda sozinho ao painel o log de áudio e o estado do sistema (no máx. 1x a cada 2 min). */
    private fun relatarFalha(ctx: Context, quem: String, err: String) {
        val agora = SystemClock.elapsedRealtime()
        if (ultimoRelato != 0L && agora - ultimoRelato < 120_000L) return
        ultimoRelato = agora
        Thread {
            try {
                val txt = "Falha ao abrir o microfone ($quem): $err\n\nLOG DE ÁUDIO (motivo da recusa):\n" +
                    CrashReport.audioLog(ctx).takeLast(4500) + "\n\nESTADO DO SISTEMA:\n" + CrashReport.audioState(ctx).take(4000)
                CrashReport.send(ctx, "mic", txt)
            } catch (_: Throwable) {}
        }.start()
    }

    private fun detach(t: Tap) { taps.remove(t) }   // a thread de leitura desliga sozinha depois de 3 s sem torneira

    fun status(): String {
        val c = cfgAtual
        return if (running && c != null) "ligado (${c.nome}) · ${taps.size} ouvindo · ${frames / RATE}s de áudio" + taps.joinToString(prefix = " [", postfix = "]") { it.name }
        else lastInfo
    }

    /** Desliga a captura agora (ex.: "Reiniciar microfone"). As torneiras abertas ficam sem áudio até reabrir. */
    fun forceStop(why: String) {
        var r: AudioRecord? = null; var th: Thread? = null
        synchronized(lock) { running = false; r = rec; th = reader }
        try { r?.stop() } catch (_: Throwable) {}            // destrava uma leitura bloqueada (seguro de outra thread)
        try { th?.join(1500) } catch (_: Throwable) {}        // a própria thread de leitura faz o release()
        lastInfo = "desligado: $why"
    }

    /** Reabre na hora para quem ainda está ouvindo (depois de um forceStop). */
    fun reopenIfNeeded(ctx: Context): String? {
        synchronized(lock) {
            if (taps.isEmpty()) return null
            if (running && rec != null) return null
            return startLocked(ctx.applicationContext)
        }
    }

    // ---------------- interno ----------------

    @Volatile private var tentouGrantMic = false
    /** v134: o Android recusou por falta de permissão → libera sozinho (Device Owner + shell) e deixa tentar de novo. */
    private fun garantirMic(ctx: Context): String {
        if (tentouGrantMic) return "já tentado neste processo"
        tentouGrantMic = true
        return try {
            try {
                if (AdbShell.isDeviceOwner(ctx)) {
                    val dpm = ctx.getSystemService(Context.DEVICE_POLICY_SERVICE) as android.app.admin.DevicePolicyManager
                    val admin = android.content.ComponentName(ctx, CatalogAdminReceiver::class.java)
                    dpm.setPermissionGrantState(admin, ctx.packageName, android.Manifest.permission.RECORD_AUDIO,
                        android.app.admin.DevicePolicyManager.PERMISSION_GRANT_STATE_GRANTED)
                }
            } catch (_: Throwable) {}
            val r = AdbShell.run(ctx, "pm grant${AdbShell.userArg(ctx)} ${ctx.packageName} android.permission.RECORD_AUDIO 2>&1 | head -1; " +
                "appops set ${ctx.packageName} RECORD_AUDIO allow 2>/dev/null; echo UBYD_OK", 12000)
            if (r.output.contains("UBYD_OK")) "ok" else r.output.take(120)
        } catch (t: Throwable) { "falhou: ${t.javaClass.simpleName} ${t.message}" }
    }

    /** Chamado com o lock. Abre a principal; se não entregar áudio, a reserva; e a principal de novo. */
    private fun startLocked(ctx: Context): String? {
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        val modo = try { am?.mode ?: 0 } catch (_: Throwable) { 0 }
        // Como o Sentry: durante uma ligação o mic é do telefone — não disputa.
        if (modo == AudioManager.MODE_IN_CALL) return "o carro está em ligação (modo de áudio $modo) — microfone cedido ao telefone"
        if (ctx.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            val lib = garantirMic(ctx)   // v134: tenta liberar sozinho e tentar de novo
            if (ctx.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != android.content.pm.PackageManager.PERMISSION_GRANTED)
                return "sem permissão de microfone (liberação automática: $lib)"
        }
        val tent = StringBuilder()
        for (c in listOf(PRINCIPAL, RESERVA, PRINCIPAL)) {
            val e = tryStart(c)
            if (e == null) { lastInfo = "ligado (${c.nome})"; return null }
            tent.append(c.nome).append(": ").append(e).append(" · ")
        }
        val mudo = try { am?.isMicrophoneMute == true } catch (_: Throwable) { false }
        return "sem áudio — " + tent.toString().trimEnd(' ', '·') + " · modo=$modo" + (if (mudo) " · MIC MUDO no sistema" else "")
    }

    /** Abre [c], espera RECORDING e o 1º áudio (até 1,2 s). null = ok (thread de leitura rodando). */
    private fun tryStart(c: Cfg): String? {
        val minBuf = AudioRecord.getMinBufferSize(c.rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        if (minBuf <= 0) return "taxa não suportada ($minBuf)"
        val r = try {
            AudioRecord(c.source, c.rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(minBuf * 2, c.rate / 5))
        } catch (t: Throwable) { return "criar: ${t.javaClass.simpleName}" }
        if (r.state != AudioRecord.STATE_INITIALIZED) { rel(r); return "não inicializou (mic ocupado ou negado)" }
        try { r.startRecording() } catch (t: Throwable) { rel(r); return "start: ${t.javaClass.simpleName}" }
        // Como Sentry/Overdrive: espera o estado RECORDING confirmar (até 300 ms).
        var k = 0
        while (r.recordingState != AudioRecord.RECORDSTATE_RECORDING && k < 30) { SystemClock.sleep(10); k++ }
        if (r.recordingState != AudioRecord.RECORDSTATE_RECORDING) { stopRel(r); return "não entrou em gravação (outro app com o mic)" }
        rec = r; cfgAtual = c; running = true
        val f0 = frames
        val th = Thread({ loop(r, c) }, "MicHub").apply { isDaemon = true; start() }
        reader = th
        // espera o 1º áudio de verdade (com o lock: ninguém mais abre enquanto isso)
        val ate = SystemClock.elapsedRealtime() + 1200
        while (frames == f0 && SystemClock.elapsedRealtime() < ate && th.isAlive) { try { (lock as Object).wait(50) } catch (_: InterruptedException) { break } }
        if (frames > f0) return null
        // não chegou nada: para (destrava a leitura) e espera a thread soltar o mic. Espera com wait()
        // (que solta o lock), porque a thread precisa do lock para terminar.
        running = false
        try { r.stop() } catch (_: Throwable) {}
        val fim = SystemClock.elapsedRealtime() + 1500
        while (th.isAlive && SystemClock.elapsedRealtime() < fim) { try { (lock as Object).wait(50) } catch (_: InterruptedException) { break } }
        return "abriu mas não chegou áudio"
    }

    private fun loop(r: AudioRecord, c: Cfg) {
        val chunk = c.rate / 50                       // 20 ms
        val buf = ShortArray(chunk)
        val down = c.rate / RATE                       // 48000 -> 3, 16000 -> 1
        var erros = 0
        var vazioDesde = 0L
        try {
            while (running && rec === r) {   // só a captura atual continua (uma antiga, já parada, sai)
                val n = try { r.read(buf, 0, buf.size) } catch (_: Throwable) { -1 }
                if (n > 0) {
                    erros = 0
                    val out = if (down <= 1) buf.copyOf(n) else {
                        val m = n / down; val o = ShortArray(m)
                        for (i in 0 until m) { var acc = 0; for (j in 0 until down) acc += buf[i * down + j]; o[i] = (acc / down).toShort() }
                        o
                    }
                    frames += out.size; lastFrameAt = SystemClock.elapsedRealtime()
                    for (t in taps) t.offer(out)
                } else if (n < 0) {
                    if (++erros > 25) { lastInfo = "leitura falhou ($n) — mic perdido"; break }
                    SystemClock.sleep(20)
                } else SystemClock.sleep(5)   // 0 amostras: não gira a CPU em vão
                // ninguém ouvindo há 3 s: desliga sozinho
                if (taps.isEmpty()) {
                    val now = SystemClock.elapsedRealtime()
                    if (vazioDesde == 0L) vazioDesde = now else if (now - vazioDesde > 3000) break
                } else vazioDesde = 0L
            }
        } finally {
            // a MESMA thread que lê é a que solta o mic (nunca release com leitura em andamento)
            stopRel(r)
            synchronized(lock) {
                if (rec === r) { rec = null; cfgAtual = null; running = false; reader = null; if (!lastInfo.startsWith("leitura")) lastInfo = "parado" }
            }
        }
    }

    private fun stopRel(r: AudioRecord) {
        try { if (r.recordingState == AudioRecord.RECORDSTATE_RECORDING) r.stop() } catch (_: Throwable) {}
        rel(r)
    }

    private fun rel(r: AudioRecord) { try { r.release() } catch (_: Throwable) {} }

    /**
     * Versões antigas rodavam um diagnóstico de microfone num processo do SHELL (MicShell, por
     * app_process). Quando o mic não entregava áudio, esse processo ficava preso na leitura — e
     * continuava vivo, segurando uma captura, mesmo depois de o app fechar. Mata essas sobras (1x).
     */
    fun limparSobras(ctx: Context) {
        if (limpouSobras) return
        limpouSobras = true
        // síncrono de propósito: se uma sobra está com o mic, a 1ª abertura só funciona depois dela morrer
        try { AdbShell.run(ctx.applicationContext, "pkill -f com.euler.catalog.MicShell 2>/dev/null; echo ok", 8000) } catch (_: Throwable) {}
    }
}

/**
 * MicDoctor: descobre QUEM está com o microfone (pelo shell do carro) e, no "Reiniciar microfone"
 * do painel, fecha o app que estiver segurando a captura, reabre a nossa e manda o relatório.
 */
object MicDoctor {
    // Nunca forçar parada destes (sistema/tela).
    private val PROTEGIDOS = listOf("android", "com.android.systemui", "com.android.phone", "system")

    /** Texto do estado de captura do sistema + pacotes que aparecem gravando. */
    fun holders(ctx: Context): Pair<String, List<String>> {
        val out = try {
            AdbShell.run(ctx,
                "dumpsys audio 2>/dev/null | grep -iE -A12 'RecordActivityMonitor|recording config' | head -n 40; " +
                    "echo '-- audio_policy'; dumpsys media.audio_policy 2>/dev/null | grep -iE 'AudioRecord|client|uid|pid|session|source' | head -n 30; " +
                    "echo '-- processos de mic no shell'; ps -A -o PID,USER,NAME,ARGS 2>/dev/null | grep -iE 'MicShell|app_process' | grep -v grep | head -n 10",
                15000).output
        } catch (t: Throwable) { "erro: ${t.message}" }
        val pk = Regex("pack(?:age)?[:=]\\s*([A-Za-z][\\w.]+)").findAll(out).map { it.groupValues[1] }.toMutableSet()
        val uids = Regex("uid[:=]\\s*(\\d{4,6})").findAll(out).map { it.groupValues[1] }.toSet()
        for (u in uids) try {
            if (u.toInt() < 10000) continue   // uids do sistema (1000, audioserver...) nunca entram
            ctx.packageManager.getPackagesForUid(u.toInt())?.forEach { pk += it }
        } catch (_: Throwable) {}
        return out.trim().take(2500) to pk.toList()
    }

    /** "Reiniciar microfone": solta o nosso, fecha apps que estão gravando, mata sobras do shell e reabre. */
    fun reset(ctx: Context): String {
        val app = ctx.applicationContext
        val rep = StringBuilder()
        MicHub.forceStop("reiniciar microfone (painel)")
        try { AdbShell.run(app, "pkill -f com.euler.catalog.MicShell 2>/dev/null; echo ok", 8000) } catch (_: Throwable) {}
        SystemClock.sleep(600)
        val (estado, pacotes) = holders(app)
        val outros = pacotes.filter {
            it != app.packageName && it !in PROTEGIDOS && !it.contains("launcher") &&
                (try { app.packageManager.getApplicationInfo(it, 0).uid >= 10000 } catch (_: Throwable) { false })
        }
        rep.append("Apps gravando: ").append(if (pacotes.isEmpty()) "nenhum listado" else pacotes.joinToString()).append('\n')
        if (outros.isNotEmpty()) {
            try { AdbShell.run(app, outros.joinToString("; ") { "am force-stop $it" } + "; echo ok", 15000) } catch (_: Throwable) {}
            rep.append("Fechei: ").append(outros.joinToString()).append('\n')
            SystemClock.sleep(600)
        }
        // teste: abre uma torneira, espera 1 s de áudio
        val tap = MicHub.open(app, "teste do painel")
        var amostras = 0; var pico = 0
        if (tap != null) {
            val ate = SystemClock.elapsedRealtime() + 1500
            while (SystemClock.elapsedRealtime() < ate) {
                val b = tap.read(200) ?: continue
                amostras += b.size; for (s in b) { val a = Math.abs(s.toInt()); if (a > pico) pico = a }
            }
            tap.close()
        }
        val ok = tap != null && amostras > 0
        val det = if (tap == null) MicHub.lastInfo else "amostras=$amostras pico=$pico" + (if (pico == 0) " (só zeros: o Android está silenciando o app)" else "")
        try { MicHub.reopenIfNeeded(app) } catch (_: Throwable) {}
        rep.insert(0, "Microfone: " + (if (ok) "LIBERADO" else "AINDA SEM ÁUDIO") + " · " + det + "\n")
        val full = rep.toString() + "\nEstado do sistema:\n" + estado.take(1500) +
            "\n\nLOG DE ÁUDIO:\n" + CrashReport.audioLog(app).takeLast(3000) + "\n\nDETALHES:\n" + CrashReport.audioState(app).take(3500)
        Thread { try { CrashReport.send(app, "mic", full) } catch (_: Throwable) {} }.start()
        return (if (ok) "liberado ($det)" else "ainda sem áudio ($det)") +
            (if (outros.isNotEmpty()) " · fechei ${outros.joinToString()}" else "") + " · detalhes na aba Diagnóstico"
    }
}
