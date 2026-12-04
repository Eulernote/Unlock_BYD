package com.euler.catalog

import android.content.Context
import android.os.SystemClock
import android.util.Log
import org.webrtc.DataChannel
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Áudio ao vivo do carro para o app do cliente ("Ouvir"), pelo canal de dados do WebRTC (PCM 16 kHz mono).
 *
 * v131: não abre mais o microfone sozinho. Pede uma "torneira" ao MicHub — a MESMA captura que o
 * Hey Up usa (como o Overdrive faz: um mic só, vários ouvintes). Antes este arquivo abria a sua própria
 * captura varrendo 10 combinações, e quando falhava ainda lançava um diagnóstico num processo do
 * shell que podia ficar preso segurando o mic.
 */
object AudioMic {
    private const val TAG = "UBYD-mic"
    @Volatile private var running = false
    @Volatile private var tap: MicHub.Tap? = null
    @Volatile private var thread: Thread? = null

    /** Liberar permissão/AppOps pelo shell — só quando a permissão não está concedida. */
    private fun grant(ctx: Context) {
        try {
            val pkg = ctx.packageName
            AdbShell.run(ctx, "pm grant $pkg android.permission.RECORD_AUDIO 2>/dev/null; appops set $pkg RECORD_AUDIO allow 2>/dev/null; echo ok", 12000)
        } catch (_: Throwable) {}
    }

    fun start(ctx: Context, dc: DataChannel): String {
        stop()
        if (ctx.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            grant(ctx); return "liberei a permissão do microfone — toque em Ouvir de novo"
        }
        val t = MicHub.open(ctx, "Ouvir (app do cliente)") ?: return "microfone: ${MicHub.lastInfo}"
        tap = t
        running = true
        thread = Thread({
            try {
                // Ganho com limitador + portão de ruído (só na cópia enviada ao celular; não mexe na
                // captura que o Hey Up compartilha). Mais alto que antes, sem estourar:
                //  - fala normal: amplifica até ~2.4x, mas nunca deixa o pico passar de ~28000 (sem clipe);
                //  - silêncio (pico < GATE): abaixa pra cortar o chiado de fundo.
                //  - suavização: o ganho caminha devagar entre buffers, sem clique.
                // v169: mais alto (o cliente só ouvia bem com o celular quase no máximo): teto do ganho
                // 2,4x -> 4,5x e mínimo de 1,2x (+20%) na fala; o limitador continua segurando o pico.
                val GATE = 220; val TETO = 30000.0; val MAXG = 4.5; val PISO = 0.30; val MING = 1.2
                var gain = 1.0
                while (running && t.open) {
                    val b = t.read(250) ?: continue
                    if (dc.state() != DataChannel.State.OPEN) break
                    var peak = 1
                    for (s in b) { val a = Math.abs(s.toInt()); if (a > peak) peak = a }
                    val alvo = if (peak < GATE) PISO else Math.max(MING, Math.min(MAXG, TETO / peak))
                    gain += (alvo - gain) * 0.25   // suaviza entre buffers (~60 ms), sem clique
                    val bb = ByteBuffer.allocate(b.size * 2).order(ByteOrder.LITTLE_ENDIAN)
                    for (s in b) {
                        var v = Math.round(s * gain).toInt()
                        // limitador suave acima de ~0,85 (evita o estalo de clipe quando o ganho sobe)
                        val av = Math.abs(v)
                        if (av > 27800) v = (if (v > 0) 1 else -1) * (27800 + ((av - 27800) * 0.25).toInt())
                        if (v > 32767) v = 32767 else if (v < -32768) v = -32768
                        bb.putShort(v.toShort())
                    }
                    bb.flip()
                    if (!(try { dc.send(DataChannel.Buffer(bb, true)) } catch (_: Throwable) { false })) break
                }
            } catch (_: Throwable) {
            } finally {
                try { t.close() } catch (_: Throwable) {}
                if (tap === t) tap = null
            }
        }, "live-mic-send").apply { isDaemon = true; start() }
        Log.i(TAG, "áudio ao vivo ligado: ${MicHub.status()}")
        return "ok (${MicHub.status()})"
    }

    fun stop() {
        running = false
        // Só fecha a torneira: quem solta o microfone é a thread de leitura do MicHub (3 s sem ouvintes).
        try { tap?.close() } catch (_: Throwable) {}
        tap = null
        thread = null
    }

    /** Teste do menu escondido: ouve 2 s pelo MicHub (sem câmera) e diz se veio som. */
    fun probe(ctx: Context): String {
        if (ctx.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != android.content.pm.PackageManager.PERMISSION_GRANTED) { grant(ctx); return "liberei a permissão — rode de novo" }
        val t = MicHub.open(ctx, "teste sem câmera") ?: return "❌ não abriu: ${MicHub.lastInfo}"
        var n = 0; var pico = 0
        try {
            val ate = SystemClock.elapsedRealtime() + 2000
            while (SystemClock.elapsedRealtime() < ate) {
                val b = t.read(200) ?: continue
                n += b.size; for (s in b) { val a = Math.abs(s.toInt()); if (a > pico) pico = a }
            }
        } finally { t.close() }
        return (if (n > 0 && pico > 30) "✅ GRAVOU" else if (n > 0) "⚠ chegou áudio mas quase mudo" else "❌ não chegou áudio") +
            "\n${MicHub.status()}\namostras=$n pico=$pico"
    }
}
