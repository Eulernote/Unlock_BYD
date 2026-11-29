package com.euler.catalog

import android.content.Context
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.util.Log
import org.webrtc.DataChannel
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Captura do microfone no próprio app (como o Electro, que funciona neste BYD), usando AudioRecord.Builder
 * — o construtor antigo deixava "estado=1, sem dados" aqui. 48 kHz, reduzido para 16 kHz, enviado pelo
 * canal de dados do WebRTC. Fonte padrão 7 (VOICE_COMMUNICATION), como o Electro, com alternativas.
 */
object AudioMic {
    private const val TAG = "UBYD-mic"
    private val SOURCES = intArrayOf(7, 6, 1, 5, 0) // VOICE_COMMUNICATION, VOICE_RECOGNITION, MIC, CAMCORDER, DEFAULT
    private val RATES = intArrayOf(48000, 16000)
    @Volatile private var running = false
    @Volatile private var prepared = false
    private var thread: Thread? = null
    // Referência ao AudioRecord ativo, para liberar DE VERDADE no stop() e nunca vazar o mic no audioserver.
    @Volatile private var active: AudioRecord? = null

    private fun prepare(ctx: Context) {
        try { (ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager).isMicrophoneMute = false } catch (_: Throwable) {}
        if (prepared) return
        prepared = true
        try {
            val pkg = ctx.packageName
            AdbShell.run(ctx, "appops set $pkg RECORD_AUDIO allow 2>/dev/null; cmd appops set $pkg RECORD_AUDIO allow 2>/dev/null; pm grant $pkg android.permission.RECORD_AUDIO 2>/dev/null; echo ok", 12000)
        } catch (_: Throwable) {}
    }

    private fun build(src: Int, rate: Int, buf: Int): AudioRecord =
        AudioRecord.Builder()
            .setAudioSource(src)
            .setAudioFormat(AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(rate)
                .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                .build())
            .setBufferSizeInBytes(buf)
            .build()

    fun start(ctx: Context, dc: DataChannel): String = start(ctx, dc, true)

    private fun start(ctx: Context, dc: DataChannel, allowReset: Boolean): String {
        stop()
        if (ctx.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            prepared = false; prepare(ctx); return "liberei a permissão do microfone — toque em Ouvir de novo"
        }
        prepare(ctx)
        var diag = "sem microfone"
        for (rate in RATES) {
            val minBuf = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            if (minBuf <= 0) continue
            val bufSize = Math.max(minBuf * 4, 30720)
            for (src in SOURCES) {
                val rec = try { build(src, rate, bufSize) } catch (t: Throwable) { diag = "fonte $src@$rate: ${t.message}"; continue }
                if (rec.state != AudioRecord.STATE_INITIALIZED) { diag = "fonte $src@$rate: não inicializou"; rel(rec); continue }
                try { rec.startRecording() } catch (t: Throwable) { diag = "fonte $src@$rate: ${t.message}"; rel(rec); continue }
                // Aquecimento do HAL: espera a fonte ENTREGAR FRAMES (dados). Para áudio ao vivo não
                // exigimos som — o painel transmite o que houver na cabine, mesmo baixo. Antes a gente
                // rejeitava por "só silêncio" (maxAbs<=30) e perdia um mic que funciona.
                val probe = ByteArray(1920)
                var total = 0; var maxAbs = 0; var t = 0
                while (t < 40) {
                    val n = rec.read(probe, 0, probe.size)
                    if (n > 0) {
                        total += n
                        val sh = ByteBuffer.wrap(probe, 0, n).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                        while (sh.hasRemaining()) { val a = Math.abs(sh.get().toInt()); if (a > maxAbs) maxAbs = a }
                        if (total > 4000) break // já está entregando frames: serve
                    } else if (n < 0 && n != AudioRecord.ERROR_INVALID_OPERATION) break
                    try { Thread.sleep(50) } catch (_: InterruptedException) {}
                    t++
                }
                val state = rec.recordingState
                if (total <= 0) { diag = "fonte $src@$rate: estado=$state, sem frames"; try { rec.stop() } catch (_: Throwable) {}; rel(rec); continue }
                Log.i(TAG, "microfone ok fonte $src @ $rate (pico $maxAbs, bytes $total)")
                running = true
                active = rec
                val down = rate / 16000
                thread = Thread {
                    val inBuf = ByteArray(if (rate == 48000) 1920 else 640)
                    try {
                        while (running) {
                            val n = rec.read(inBuf, 0, inBuf.size)
                            if (n <= 0) { if (n == AudioRecord.ERROR_DEAD_OBJECT) break else continue }
                            if (dc.state() != DataChannel.State.OPEN) break
                            if (!sendDown(dc, inBuf, n, down)) break
                        }
                    } finally { try { rec.stop() } catch (_: Throwable) {}; rel(rec); if (active === rec) active = null }
                }.apply { isDaemon = true; start() }
                return "ok (fonte $src @ $rate Hz)"
            }
        }
        // Nenhuma fonte entregou áudio: pode ser o mic travado (handle preso no audioserver depois
        // que a BYD matou um app no meio da captura). Reinicia o audioserver uma vez e tenta de novo.
        if (allowReset) {
            try { MicUnstick.kick(ctx) } catch (_: Throwable) {}
            return start(ctx, dc, false)
        }
        return diag + diagExtra(ctx)
    }

    /** Diagnóstico extra quando a captura no app falha: AppOps do microfone e teste de captura pelo shell. */
    private fun diagExtra(ctx: Context): String {
        val sb = StringBuilder()
        try {
            val ops = AdbShell.run(ctx, "cmd appops get ${ctx.packageName} RECORD_AUDIO 2>/dev/null | head -1", 8000).output.trim()
            if (ops.isNotBlank()) sb.append(" · AppOps: ").append(ops.take(60))
        } catch (_: Throwable) {}
        try {
            val apk = ctx.applicationInfo.sourceDir
            val out = AdbShell.run(ctx, "CLASSPATH=$apk app_process /system/bin com.euler.catalog.MicShell diag 2>&1 | grep '^MIC' | sed 's/^MIC //'", 28000).output.trim()
            sb.append(" · Shell: ").append(if (out.isBlank()) "(sem saída — não rodou)" else out.lines().joinToString(" | ").take(260))
        } catch (t: Throwable) { sb.append(" · Shell erro: ").append(t.message) }
        return sb.toString()
    }

    private fun sendDown(dc: DataChannel, data: ByteArray, len: Int, down: Int): Boolean {
        if (down <= 1) return try { dc.send(DataChannel.Buffer(ByteBuffer.wrap(data.copyOf(len)), true)); true } catch (_: Throwable) { false }
        val inSh = ByteBuffer.wrap(data, 0, len).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        val nIn = inSh.remaining()
        val out = ByteBuffer.allocate((nIn / down) * 2).order(ByteOrder.LITTLE_ENDIAN)
        var i = 0
        while (i + down <= nIn) {
            var acc = 0; for (k in 0 until down) acc += inSh.get(i + k).toInt()
            out.putShort((acc / down).toShort()); i += down
        }
        out.flip()
        return try { dc.send(DataChannel.Buffer(out, true)); true } catch (_: Throwable) { false }
    }

    private fun rel(rec: AudioRecord) { try { rec.release() } catch (_: Throwable) {} }

    /** Teste isolado: grava o microfone SEM abrir a câmera, para ver se o conflito é câmera + mic. */
    fun probe(ctx: Context): String {
        if (ctx.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != android.content.pm.PackageManager.PERMISSION_GRANTED) { prepare(ctx); return "liberei a permissão — rode de novo" }
        prepare(ctx)
        val sb = StringBuilder()
        for (rate in RATES) {
            val minBuf = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            if (minBuf <= 0) continue
            val bufSize = Math.max(minBuf * 4, 30720)
            for (src in SOURCES) {
                val rec = try { build(src, rate, bufSize) } catch (t: Throwable) { sb.append("$src@$rate: criar ${t.message}\n"); continue }
                if (rec.state != AudioRecord.STATE_INITIALIZED) { sb.append("$src@$rate: não inicializou\n"); rel(rec); continue }
                try { rec.startRecording() } catch (t: Throwable) { sb.append("$src@$rate: start ${t.message}\n"); rel(rec); continue }
                val b = ByteArray(1920); var total = 0; var maxAbs = 0; var t = 0
                while (t < 30) {
                    val n = rec.read(b, 0, b.size)
                    if (n > 0) { total += n; val sh = java.nio.ByteBuffer.wrap(b, 0, n).order(java.nio.ByteOrder.LITTLE_ENDIAN).asShortBuffer(); while (sh.hasRemaining()) { val a = Math.abs(sh.get().toInt()); if (a > maxAbs) maxAbs = a }; if (total > 8000 && maxAbs > 30) break; if (total > 24000) break }
                    else if (n < 0 && n != AudioRecord.ERROR_INVALID_OPERATION) break
                    try { Thread.sleep(50) } catch (_: InterruptedException) {}; t++
                }
                sb.append("$src@$rate: estado=${rec.recordingState} bytes=$total pico=$maxAbs\n")
                try { rec.stop() } catch (_: Throwable) {}; rel(rec)
                if (total > 0 && maxAbs > 30) { sb.append("\n✅ GRAVOU na fonte $src @ $rate (pico $maxAbs) — o problema é a câmera!"); return sb.toString() }
            }
        }
        sb.append("\n❌ nem sem câmera gravou — não é a câmera")
        return sb.toString()
    }

    fun stop() {
        running = false
        thread = null
        // Libera o AudioRecord na hora (não espera a thread) — garante que o mic é devolvido ao sistema.
        val a = active; active = null
        if (a != null) { try { a.stop() } catch (_: Throwable) {}; try { a.release() } catch (_: Throwable) {} }
    }
}
