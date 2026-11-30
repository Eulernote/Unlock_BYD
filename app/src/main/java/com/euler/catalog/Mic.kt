package com.euler.catalog

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord

/**
 * Microfone — peças comuns (v131).
 *
 * MicGate: um dono por vez. Até a v130, três partes do app abriam o microfone por conta própria
 * (Hey Up em modo ambiente, Hey Up "Falar agora" e o "Ouvir" do app do cliente). Neste BYD a 2ª
 * captura do mesmo app não recebe áudio — e parecia "microfone travado". Agora quem quer o mic
 * pede ao MicGate; o modo ambiente do Hey Up solta o mic quando outro precisa e pega de volta depois.
 */
object MicGate {
    const val AMBIENT = "Hey Up (modo ambiente)"
    private val lock = Object()
    @Volatile var holder: String? = null; private set
    /** Alguém pediu o mic enquanto o modo ambiente estava com ele: o ambiente deve soltar. */
    @Volatile var yieldRequested = false; private set

    /** Pega o mic para [who]. Se o modo ambiente estiver com ele, pede para soltar e espera. */
    fun acquire(who: String, waitMs: Long = 3000): Boolean {
        val end = System.currentTimeMillis() + waitMs
        synchronized(lock) {
            while (holder != null && holder != who) {
                if (holder == AMBIENT) yieldRequested = true
                val left = end - System.currentTimeMillis()
                if (left <= 0) return false
                try { lock.wait(left) } catch (_: InterruptedException) { return false }
            }
            holder = who
            if (who != AMBIENT) yieldRequested = false
            return true
        }
    }

    fun release(who: String) {
        synchronized(lock) {
            if (holder == who) holder = null
            lock.notifyAll()
        }
    }

    /** Pede ao modo ambiente para soltar (ex.: "Reiniciar microfone" do painel). */
    fun requestYield() { synchronized(lock) { if (holder == AMBIENT) yieldRequested = true; lock.notifyAll() } }

    fun isFreeForAmbient(): Boolean = holder == null && !yieldRequested
    fun clearYield() { yieldRequested = false }
}

/**
 * MicOpen: abre o microfone testando de verdade (lê áudio) cada combinação de fonte × taxa ×
 * canais — e, NOVO na v131, também cada ENTRADA de áudio do aparelho (setPreferredDevice).
 *
 * Por que: o que destravava o mic em campo era outro app (busca por voz do YouTube) abrir a captura.
 * Isso indica roteamento: o Android manda a nossa captura para uma entrada que não entrega áudio.
 * Escolhendo a entrada explicitamente (microfone embutido, barramento do carro etc.) a gente faz
 * o mesmo re-roteamento sozinho. A combinação que funcionar fica salva e é tentada primeiro.
 */
object MicOpen {
    class Pick(val rec: AudioRecord, val rate: Int, val channels: Int, val source: Int, val device: String) {
        fun desc() = "fonte=$source taxa=$rate canais=$channels entrada=$device"
    }

    private class Combo(val src: Int, val rate: Int, val stereo: Boolean)

    /**
     * @param rates taxas aceitas por quem vai usar (o áudio ao vivo só sabe reduzir 48000/16000).
     * @param log recebe cada tentativa (vai para o relatório quando nada funciona).
     */
    fun open(ctx: Context, rates: IntArray? = null, log: StringBuilder? = null, allowStereo: Boolean = true): Pick? {
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        try { am?.isMicrophoneMute = false } catch (_: Throwable) {}
        val nativo = try { am?.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE)?.toIntOrNull() ?: 0 } catch (_: Throwable) { 0 }
        fun ok(r: Int) = rates == null || r in rates
        val base = ArrayList<Combo>()
        fun add(src: Int, rate: Int, stereo: Boolean = false) { if (rate > 0 && ok(rate) && (allowStereo || !stereo) && base.none { it.src == src && it.rate == rate && it.stereo == stereo }) base += Combo(src, rate, stereo) }
        add(6, nativo); add(6, 48000); add(1, 48000); add(7, 48000); add(6, 16000); add(1, 16000)
        add(6, nativo, true); add(5, 48000); add(0, 48000); add(7, 16000)

        val devices: List<AudioDeviceInfo> = try {
            (am?.getDevices(AudioManager.GET_DEVICES_INPUTS) ?: emptyArray()).sortedBy {
                when (it.type) { AudioDeviceInfo.TYPE_BUILTIN_MIC -> 0; AudioDeviceInfo.TYPE_BUS -> 1; AudioDeviceInfo.TYPE_TELEPHONY -> 9; else -> 5 }
            }
        } catch (_: Throwable) { emptyList() }
        log?.append("entradas: ").append(if (devices.isEmpty()) "(nenhuma listada)" else devices.joinToString { devName(it) }).append('\n')

        // Captura que entrega quadros mas SÓ ZEROS = o Android está silenciando a gente (outro app com o
        // mic). Não serve para voz: continua procurando e só usa essa se nenhuma outra der som.
        var silenciada: Pair<Combo, AudioDeviceInfo?>? = null
        val onSilent: (Combo, AudioDeviceInfo?) -> Unit = { c, d -> if (silenciada == null) silenciada = c to d }

        // 0) a combinação que funcionou da última vez
        val sp = ctx.getSharedPreferences("ubyd_mic", Context.MODE_PRIVATE)
        val last = sp.getString("ok", null)?.split(",")
        if (last != null && last.size == 4) {
            val c = Combo(last[0].toIntOrNull() ?: 6, last[1].toIntOrNull() ?: 48000, last[2] == "2")
            val dev = devices.firstOrNull { it.id.toString() == last[3] }
            if (ok(c.rate) && (allowStereo || !c.stereo)) tryOne(ctx, c, dev, log, onSilent)?.let { return it }
        }
        // 1) entrada padrão do sistema, todas as combinações
        for (c in base) tryOne(ctx, c, null, log, onSilent)?.let { return it }
        // 2) cada entrada do aparelho escolhida à mão, com as combinações principais
        for (d in devices) for (c in base.take(4)) tryOne(ctx, c, d, log, onSilent)?.let { return it }
        // 3) nada com som: usa a silenciada (pelo menos o áudio ao vivo abre; o relatório mostra "só zeros")
        silenciada?.let { (c, d) -> return tryOne(ctx, c, d, log, null) }
        return null
    }

    private fun devName(d: AudioDeviceInfo): String {
        val tipo = when (d.type) {
            AudioDeviceInfo.TYPE_BUILTIN_MIC -> "mic embutido"; AudioDeviceInfo.TYPE_BUS -> "barramento"
            AudioDeviceInfo.TYPE_TELEPHONY -> "telefonia"; AudioDeviceInfo.TYPE_USB_DEVICE -> "usb"
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "bluetooth"; AudioDeviceInfo.TYPE_WIRED_HEADSET -> "fone"
            AudioDeviceInfo.TYPE_REMOTE_SUBMIX -> "submix"; AudioDeviceInfo.TYPE_FM_TUNER -> "rádio"
            else -> "tipo ${d.type}"
        }
        return "#${d.id} $tipo" + (d.productName?.toString()?.takeIf { it.isNotBlank() }?.let { " ($it)" } ?: "")
    }

    /** @param onSilent não-nulo = recusar captura só de zeros (avisa e devolve null); nulo = aceitar. */
    private fun tryOne(ctx: Context, c: Combo, dev: AudioDeviceInfo?, log: StringBuilder?, onSilent: ((Combo, AudioDeviceInfo?) -> Unit)?): Pick? {
        val cfg = if (c.stereo) AudioFormat.CHANNEL_IN_STEREO else AudioFormat.CHANNEL_IN_MONO
        val ch = if (c.stereo) 2 else 1
        val tag = "${c.src}@${c.rate}${if (c.stereo) "st" else ""}/${dev?.let { "#" + it.id } ?: "padrão"}"
        val minBuf = AudioRecord.getMinBufferSize(c.rate, cfg, AudioFormat.ENCODING_PCM_16BIT)
        if (minBuf <= 0) { log?.append("$tag: taxa não suportada\n"); return null }
        val rec = try {
            AudioRecord.Builder().setAudioSource(c.src)
                .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(c.rate).setChannelMask(cfg).build())
                .setBufferSizeInBytes(maxOf(minBuf * 4, c.rate * ch))
                .build()
        } catch (t: Throwable) { log?.append("$tag: criar ${t.javaClass.simpleName}\n"); return null }
        if (rec.state != AudioRecord.STATE_INITIALIZED) { log?.append("$tag: não inicializou\n"); rel(rec); return null }
        if (dev != null) try { rec.setPreferredDevice(dev) } catch (_: Throwable) {}
        var frames = 0; var pico = 0
        try {
            rec.startRecording()
            val buf = ShortArray(minBuf)
            val t0 = System.currentTimeMillis()
            while (System.currentTimeMillis() - t0 < 700 && frames < 4) {
                val n = rec.read(buf, 0, buf.size)
                if (n > 0) { frames++; for (i in 0 until n) { val a = Math.abs(buf[i].toInt()); if (a > pico) pico = a } }
                else if (n < 0 && n != AudioRecord.ERROR_INVALID_OPERATION) break
                else Thread.sleep(20)
            }
        } catch (t: Throwable) { log?.append("$tag: ${t.javaClass.simpleName}\n") }
        if (frames >= 2 && pico == 0 && onSilent != null) {
            log?.append("$tag: só zeros (silenciado pelo sistema)\n")
            onSilent(c, dev)
            try { rec.stop() } catch (_: Throwable) {}
            rel(rec)
            return null
        }
        if (frames >= 2) {
            val routedDev: String? = try { rec.routedDevice?.let { devName(it) } } catch (_: Throwable) { null }
            val routed = routedDev ?: (dev?.let { devName(it) } ?: "padrão")
            try {
                ctx.getSharedPreferences("ubyd_mic", Context.MODE_PRIVATE).edit()
                    .putString("ok", "${c.src},${c.rate},$ch,${dev?.id ?: -1}").apply()
            } catch (_: Throwable) {}
            log?.append("$tag: OK (quadros=$frames pico=$pico, roteado para $routed)\n")
            return Pick(rec, c.rate, ch, c.src, routed)
        }
        log?.append("$tag: sem áudio (estado=${rec.recordingState})\n")
        try { rec.stop() } catch (_: Throwable) {}
        rel(rec)
        return null
    }

    private fun rel(rec: AudioRecord) { try { rec.release() } catch (_: Throwable) {} }
}

/**
 * MicDoctor: descobre QUEM está com o microfone (pelo shell do carro) e, no "Reiniciar microfone"
 * do painel, fecha o app que estiver segurando a captura. Tudo vira relatório na aba Diagnóstico.
 */
object MicDoctor {
    // Nunca forçar parada destes (sistema/tela).
    private val PROTEGIDOS = listOf("android", "com.android.systemui", "com.android.phone", "system")

    /** Texto do estado de captura do sistema + pacotes que aparecem gravando. */
    fun holders(ctx: Context): Pair<String, List<String>> {
        val out = try {
            AdbShell.run(ctx,
                "dumpsys audio 2>/dev/null | grep -iE -A12 'RecordActivityMonitor|recording config' | head -n 40; " +
                    "echo '-- audio_policy'; dumpsys media.audio_policy 2>/dev/null | grep -iE 'AudioRecord|client|uid|pid|session|source' | head -n 30",
                15000).output
        } catch (t: Throwable) { "erro: ${t.message}" }
        val pk = Regex("pack(?:age)?[:=]\\s*([A-Za-z][\\w.]+)").findAll(out).map { it.groupValues[1] }.toMutableSet()
        // uids sem nome de pacote: resolve pelo pm
        val uids = Regex("uid[:=]\\s*(\\d{4,6})").findAll(out).map { it.groupValues[1] }.toSet()
        for (u in uids) try {
            if (u.toInt() < 10000) continue   // uids do sistema (1000, audioserver...) nunca entram
            val names = ctx.packageManager.getPackagesForUid(u.toInt())
            names?.forEach { pk += it }
        } catch (_: Throwable) {}
        return out.trim().take(2500) to pk.toList()
    }

    /** "Reiniciar microfone": solta o nosso, fecha apps que estão gravando, chuta o HAL e testa. */
    fun reset(ctx: Context): String {
        val app = ctx.applicationContext
        val rep = StringBuilder()
        MicGate.requestYield()
        try { AudioMic.stop() } catch (_: Throwable) {}
        try { Thread.sleep(800) } catch (_: Throwable) {}
        val (estado, pacotes) = holders(app)
        val outros = pacotes.filter {
            it != app.packageName && it !in PROTEGIDOS && !it.contains("launcher") &&
                (try { app.packageManager.getApplicationInfo(it, 0).uid >= 10000 } catch (_: Throwable) { false })
        }
        rep.append("Apps gravando: ").append(if (pacotes.isEmpty()) "nenhum listado" else pacotes.joinToString()).append('\n')
        if (outros.isNotEmpty()) {
            try { AdbShell.run(app, outros.joinToString("; ") { "am force-stop $it" } + "; echo ok", 15000) } catch (_: Throwable) {}
            rep.append("Fechei: ").append(outros.joinToString()).append('\n')
        }
        rep.append("Destravar: ").append(try { MicUnstick.kick(app) } catch (t: Throwable) { "falhou ${t.message}" }).append('\n')
        val log = StringBuilder()
        val ok = if (MicGate.acquire("teste do painel", 4000)) {
            try {
                val p = MicOpen.open(app, null, log)
                if (p != null) { try { p.rec.stop() } catch (_: Throwable) {}; try { p.rec.release() } catch (_: Throwable) {} }
                p?.desc()
            } finally { MicGate.release("teste do painel") }
        } else { log.append("o microfone continua com: ${MicGate.holder}\n"); null }
        val resumo = if (ok != null) "LIBERADO ($ok)" else "AINDA SEM ÁUDIO"
        rep.insert(0, "Microfone: $resumo\n")
        val full = rep.toString() + "\nTentativas:\n" + log + "\nEstado do sistema:\n" + estado
        Thread { try { CrashReport.send(app, "mic", full) } catch (_: Throwable) {} }.start()
        return (if (ok != null) "liberado ($ok)" else "ainda sem áudio") +
            (if (outros.isNotEmpty()) " · fechei ${outros.joinToString()}" else "") + " · detalhes na aba Diagnóstico"
    }
}
