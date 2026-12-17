package com.euler.catalog

import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaRecorder
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * v244 — áudio da cabine nas gravações com o carro ligado.
 *
 * Grava o microfone do carro (AudioRecord) e codifica em AAC (MediaCodec) numa thread própria, a sessão
 * inteira. Cada quadro AAC sai com o horário em que foi captado (System.nanoTime). A gravação de vídeo
 * (RecCam) pega desta fila e escreve no mesmo MP4, alinhando pelo horário do 1º quadro de vídeo de cada clipe.
 * Se o microfone não abrir (ocupado/sem permissão), a gravação segue só com vídeo — nunca derruba o vídeo.
 */
object RecAudio {
    private const val RATE = 44100
    private const val BITRATE = 64000

    class Quadro(val dados: ByteArray, val ns: Long, val flags: Int)

    val fila = ConcurrentLinkedQueue<Quadro>()
    @Volatile var formato: MediaFormat? = null; private set
    @Volatile var estado = "desligado"; private set
    @Volatile private var rodando = false
    private var th: Thread? = null

    fun ativo() = rodando && formato != null

    fun iniciar() {
        if (rodando) return
        rodando = true; formato = null; fila.clear(); estado = "abrindo o microfone…"
        th = Thread({ loop() }, "rec-audio").apply { start() }
    }

    fun parar() {
        rodando = false
        try { th?.join(1500) } catch (_: Throwable) {}
        th = null; fila.clear(); formato = null
        if (!estado.startsWith("erro")) estado = "desligado"
    }

    private fun loop() {
        var rec: AudioRecord? = null
        var enc: MediaCodec? = null
        try {
            val min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            val buf = maxOf(min, 4096) * 2
            rec = AudioRecord(MediaRecorder.AudioSource.MIC, RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, buf)
            if (rec.state != AudioRecord.STATE_INITIALIZED) { estado = "erro: microfone não abriu (ocupado?)"; return }
            val fmt = MediaFormat.createAudioFormat("audio/mp4a-latm", RATE, 1)
            fmt.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            fmt.setInteger(MediaFormat.KEY_BIT_RATE, BITRATE)
            fmt.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, buf)
            enc = MediaCodec.createEncoderByType("audio/mp4a-latm")
            enc.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            enc.start()
            rec.startRecording()
            if (rec.recordingState != AudioRecord.RECORDSTATE_RECORDING) { estado = "erro: microfone não começou a gravar"; return }
            estado = "gravando áudio"
            val pcm = ByteArray(2048)
            val info = MediaCodec.BufferInfo()
            var amostras = 0L
            var inicioNs = 0L
            while (rodando) {
                val n = rec.read(pcm, 0, pcm.size)
                if (n > 0) {
                    if (inicioNs == 0L) inicioNs = System.nanoTime()
                    val ii = enc.dequeueInputBuffer(10_000)
                    if (ii >= 0) {
                        val ib = enc.getInputBuffer(ii)!!; ib.clear(); ib.put(pcm, 0, n)
                        // horário pela contagem de amostras (sem tremedeira), ancorado no relógio do aparelho
                        val ns = inicioNs + amostras * 1_000_000_000L / RATE
                        enc.queueInputBuffer(ii, 0, n, ns / 1000, 0)
                        amostras += n / 2
                    }
                } else if (n < 0) { estado = "erro: leitura do microfone ($n)"; break }
                while (true) {
                    val oi = enc.dequeueOutputBuffer(info, 0)
                    if (oi == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) { formato = enc.outputFormat; continue }
                    if (oi < 0) break
                    if (info.size > 0 && (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                        val ob = enc.getOutputBuffer(oi)!!
                        ob.position(info.offset); ob.limit(info.offset + info.size)
                        val b = ByteArray(info.size); ob.get(b)
                        fila.add(Quadro(b, info.presentationTimeUs * 1000, info.flags))
                        while (fila.size > 600) fila.poll()   // ~14 s de folga no máximo
                    }
                    enc.releaseOutputBuffer(oi, false)
                }
            }
        } catch (t: Throwable) {
            estado = "erro: ${t.javaClass.simpleName} ${t.message?.take(80) ?: ""}"
        } finally {
            try { rec?.stop() } catch (_: Throwable) {}
            try { rec?.release() } catch (_: Throwable) {}
            try { enc?.stop() } catch (_: Throwable) {}
            try { enc?.release() } catch (_: Throwable) {}
            rodando = false; formato = null
        }
    }
}
