package com.euler.catalog

import android.content.Context

/**
 * CONTROLE DO CARRO — Geely EX2 (ECARX/Flyme, Android 9) — v212.
 *
 * Nesses carros NÃO existe BYDAuto (android.hardware.bydauto.* → ClassNotFound). O caminho que
 * funciona (confirmado na varredura) é a API padrão do Android Automotive, android.car.
 * CarPropertyManager, lida/escrita por reflexão — igual ao Telemetry5, mas aqui também ESCREVE:
 *
 *   ar on/off     HVAC_POWER_ON  (boolean, área global 0)   — confirmado na varredura
 *   ventilação    HVAC_FAN_SPEED (int)
 *   temperatura   HVAC_TEMPERATURE_SET (float °C)           — área certa fica p/ o Diagnóstico Geely
 *   vidros        WINDOW_MOVE (int: +abre / -fecha / 0 para) — confirmado (área 0x10 mexeu)
 *   trava         DOOR_LOCK (boolean: true=trancado)         — aceito, sem confirmação de leitura
 *
 * Nunca lança: devolve "ok ..." ou "ERRO ...". Usado só quando Store.isGeely(ctx).
 */
object CarGeely {

    @Volatile private var car: Any? = null
    @Volatile private var cpm: Any? = null
    private var ids: Map<String, Int>? = null

    // IDs padrão do Android Automotive. Confirmados no Diagnóstico Geely do EX2 (12/12, 1C39-B52B).
    private val PADRAO = mapOf(
        "HVAC_POWER_ON" to 354419984, "HVAC_AC_ON" to 354419973,
        "HVAC_FAN_SPEED" to 356517120, "HVAC_TEMPERATURE_SET" to 358614275,
        "WINDOW_POS" to 322964416, "WINDOW_MOVE" to 322964417, "DOOR_LOCK" to 371198722,
        "DOOR_POS" to 373295872, "TURN_SIGNAL_STATE" to 289408008)

    // Áreas de porta para ler DOOR_POS (confirmado: 0x1,0x4,0x10,0x40 + 0x20000000 capô/mala).
    val AREAS_DOOR_POS = intArrayOf(0x0001, 0x0004, 0x0010, 0x0040)

    // Áreas de janela (VehicleAreaWindow) — confirmado no EX2: 4 vidros das portas.
    private val AREAS_JANELA = intArrayOf(0x0010, 0x0040, 0x0100, 0x0400)
    // Áreas do HVAC_TEMPERATURE_SET no EX2: 2 zonas (0x1 esq, 0x4 dir). 0 = tentativa global.
    private val AREAS_TEMP = intArrayOf(0x0001, 0x0004, 0)
    // Áreas de porta comuns (VehicleAreaDoor ROW1_LEFT/RIGHT, ROW2_LEFT/RIGHT) + global.
    private val AREAS_PORTA = intArrayOf(0, 0x0001, 0x0004, 0x0010, 0x0040)

    private fun resolveIds(): Map<String, Int> {
        ids?.let { return it }
        val m = LinkedHashMap<String, Int>()
        val cls = try { Class.forName("android.car.VehiclePropertyIds") } catch (_: Throwable) { null }
        for ((k, v) in PADRAO) m[k] = if (cls != null) try { cls.getField(k).getInt(null) } catch (_: Throwable) { v } else v
        ids = m
        return m
    }

    private fun manager(ctx: Context): Any? {
        cpm?.let { return it }
        return try {
            val carCls = Class.forName("android.car.Car")
            val c = carCls.getMethod("createCar", Context::class.java).invoke(null, ctx.applicationContext) ?: return null
            val m = carCls.getMethod("getCarManager", String::class.java).invoke(c, "property") ?: return null
            car = c; cpm = m; m
        } catch (_: Throwable) { null }
    }

    private fun getInt(m: Any, id: Int, area: Int): Int? = try {
        (m.javaClass.getMethod("getIntProperty", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType).invoke(m, id, area) as? Number)?.toInt()
    } catch (_: Throwable) { null }

    /** Lê um inteiro de uma propriedade android.car pelo nome (resolve o id). null se falhar. */
    fun readInt(ctx: Context, nome: String, area: Int): Int? {
        val m = manager(ctx) ?: return null
        val id = resolveIds()[nome] ?: return null
        return getInt(m, id, area)
    }

    private fun setBool(m: Any, id: Int, area: Int, v: Boolean): Boolean = try {
        m.javaClass.getMethod("setBooleanProperty", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, Boolean::class.javaPrimitiveType)
            .invoke(m, id, area, v); true
    } catch (_: Throwable) { false }

    private fun setInt(m: Any, id: Int, area: Int, v: Int): Boolean = try {
        m.javaClass.getMethod("setIntProperty", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
            .invoke(m, id, area, v); true
    } catch (_: Throwable) { false }

    /** v228: igual ao setInt, mas devolve a mensagem de erro do carro (null = aceitou). */
    private fun setIntErr(m: Any, id: Int, area: Int, v: Int): String? = try {
        m.javaClass.getMethod("setIntProperty", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
            .invoke(m, id, area, v); null
    } catch (t: Throwable) { val c = (t as? java.lang.reflect.InvocationTargetException)?.targetException ?: t; "${c.javaClass.simpleName}: ${c.message ?: ""}".take(120) }

    // v228: IDs da Geely achados no Sapo (15/12)
    private const val GEELY_LOCK_A = 0x2140A152      // trava: 1 tranca / 0 destranca (área 0)
    private const val GEELY_LOCK_B = 0x2140A621      // reserva
    private const val GEELY_TEMP = 0x25401036        // temperatura (float, área 1, 17–32 °C)
    private const val HAZARD_SWITCH = 0x11400E13     // pisca-alerta (int)
    private const val HAZARD_STATE = 0x11400E03

    private fun setFloat(m: Any, id: Int, area: Int, v: Float): Boolean = try {
        m.javaClass.getMethod("setFloatProperty", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, Float::class.javaPrimitiveType)
            .invoke(m, id, area, v); true
    } catch (_: Throwable) { false }

    /** Move os vidros: dir>0 abre, dir<0 fecha, 0 para. Tenta todas as áreas; true se alguma aceitou. */
    private fun moverVidros(m: Any, id: Int, dir: Int): Boolean {
        var ok = false
        for (a in AREAS_JANELA) if (setInt(m, id, a, dir)) ok = true
        return ok
    }

    /**
     * Lê a seta pelo prop VENDOR BCM_TURN_LEVER_STATUS (557883909 = 0x2140A205), área global.
     * Confirmado no TurnSignalMonitor do DualDashcam: 0=nenhuma, 1=esquerda, 2=direita.
     * Mais confiável que o TURN_SIGNAL_STATE padrão (que no EX2 ficou em 0).
     */
    fun readTurnVendor(ctx: Context): Int {
        val m = manager(ctx) ?: return 0
        return try {
            (m.javaClass.getMethod("getIntProperty", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
                .invoke(m, 557883909, 0) as? Int) ?: 0
        } catch (_: Throwable) { 0 }
    }

    /** Max do WINDOW_POS numa área (getCarPropertyConfig.getMaxValue). null se indisponível. */
    private fun maxPos(m: Any, id: Int, area: Int): Int? {
        return try {
            val cfg = m.javaClass.getMethod("getCarPropertyConfig", Int::class.javaPrimitiveType).invoke(m, id) ?: return null
            (cfg.javaClass.getMethod("getMaxValue", Int::class.javaPrimitiveType).invoke(cfg, area) as? Number)?.toInt()
        } catch (_: Throwable) { null }
    }

    /**
     * Abre os vidros em `pct`% (10..100). Caminho preferido: WINDOW_POS = pct% do máximo da área
     * (posição absoluta). Fallback: WINDOW_MOVE por tempo proporcional (pct → até 3 s) e para.
     */
    fun setWindowPct(ctx: Context, pct: Int): Boolean {
        val m = manager(ctx) ?: return false
        val p = pct.coerceIn(10, 100)
        val posId = resolveIds()["WINDOW_POS"]
        if (posId != null) {
            var ok = false
            for (a in AREAS_JANELA) {
                val mx = maxPos(m, posId, a) ?: continue
                if (mx > 0 && setInt(m, posId, a, Math.round(mx * p / 100f))) ok = true
            }
            if (ok) return true
        }
        // Fallback: movimento por tempo (vidros sem WINDOW_POS utilizável).
        val moveId = resolveIds()["WINDOW_MOVE"] ?: return false
        if (!moverVidros(m, moveId, 1)) return false
        val ms = (p / 100f * 3000f).toLong().coerceIn(300, 3000)
        try { Thread.sleep(ms) } catch (_: Throwable) {}
        moverVidros(m, moveId, 0)
        return true
    }

    /** Compat.: abre uma fresta por `ms` (usado pelo legado). Prefira setWindowPct. */
    fun crackWindows(ctx: Context, ms: Int): Boolean {
        val m = manager(ctx) ?: return false
        val id = resolveIds()["WINDOW_MOVE"] ?: return false
        val abriu = moverVidros(m, id, 1)
        if (!abriu) return false
        try { Thread.sleep(ms.toLong().coerceIn(200, 4000)) } catch (_: Throwable) {}
        moverVidros(m, id, 0)
        return true
    }

    /** Executa um comando do carro pela API android.car. Devolve "ok ..." ou "ERRO ...". */
    fun cmd(ctx: Context, args: String): String {
        val m = manager(ctx) ?: return "ERRO android.car indisponível"
        val id = resolveIds()
        val parts = args.trim().split(Regex("\\s+"))
        val c = parts.getOrElse(0) { "" }
        val n = parts.getOrNull(1)?.toIntOrNull() ?: 0
        return when (c) {
            "ac_on", "ac_off" -> {
                val on = c == "ac_on"
                val pwr = id["HVAC_POWER_ON"]
                var ok = pwr != null && setBool(m, pwr, 0, on)
                if (!ok) id["HVAC_AC_ON"]?.let { ok = setBool(m, it, 0, on) }
                if (ok) "ok ar ${if (on) "ligado" else "desligado"}" else "ERRO ar não aceitou (HVAC_POWER_ON)"
            }
            "fan" -> {
                val fid = id["HVAC_FAN_SPEED"] ?: return "ERRO sem HVAC_FAN_SPEED"
                // EX2: HVAC_FAN_SPEED é global (área 0).
                var ok = false
                for (a in intArrayOf(0, 0x01, 0x04)) if (setInt(m, fid, a, n.coerceIn(1, 7))) { ok = true; break }
                if (ok) "ok ventilação $n" else "ERRO ventilação não aceitou (área?)"
            }
            "temp" -> {
                // v228: o Sapo escreve a temperatura no vendor 0x25401036 (área 1). Tenta primeiro.
                val t = n.coerceIn(17, 32).toFloat()
                if (setFloat(m, GEELY_TEMP, 1, t)) return "ok temperatura $n (0x25401036)"
                val tid = id["HVAC_TEMPERATURE_SET"] ?: return "ERRO sem HVAC_TEMPERATURE_SET"
                // EX2: 2 zonas (0x1 esq, 0x4 dir). Aplica nas duas.
                var ok = false
                for (a in AREAS_TEMP) if (setFloat(m, tid, a, n.coerceIn(16, 33).toFloat())) ok = true
                if (ok) "ok temperatura $n" else "ERRO temperatura não aceitou (área?)"
            }
            "lock", "unlock" -> {
                // v228: caminho do Sapo — prop vendor 0x2140A152 (reserva 0x2140A621), 1=tranca 0=destranca,
                // e CONFIRMA lendo de volta. O DOOR_LOCK padrão não existe no EX2 (antes dava "ok" falso).
                val lock = c == "lock"; val alvo = if (lock) 1 else 0
                val erros = ArrayList<String>()
                for (pid in intArrayOf(GEELY_LOCK_A, GEELY_LOCK_B)) {
                    val e = setIntErr(m, pid, 0, alvo)
                    if (e != null) { erros.add("0x%X: %s".format(pid, e)); continue }
                    Thread.sleep(250)
                    val lido = getInt(m, pid, 0)
                    if (lido == alvo) return "ok ${if (lock) "trancado" else "destrancado"} (confirmado 0x%X=%d)".format(pid, lido)
                    erros.add("0x%X: escrito, leitura=%s".format(pid, lido?.toString() ?: "?"))
                }
                "ERRO trava não confirmou — " + erros.joinToString(" · ")
            }
            "win" -> {
                // win 1=abrir 2=fechar 3=parar (compat. painel). v228: caminho do Sapo — WINDOW_POS
                // 100=aberto / 0=fechado vidro por vidro, e confere a posição depois. WINDOW_MOVE fica de reserva.
                if (n == 3) { val wid = id["WINDOW_MOVE"]; if (wid != null) moverVidros(m, wid, 0); return "ok vidros parados" }
                val pos = id["WINDOW_POS"] ?: return "ERRO sem WINDOW_POS"
                val alvo = if (n == 1) 100 else 0
                val antes = AREAS_JANELA.map { getInt(m, pos, it) }
                val erros = ArrayList<String>()
                for (a in AREAS_JANELA) setIntErr(m, pos, a, alvo)?.let { erros.add("0x%X: %s".format(a, it)) }
                Thread.sleep(1500)
                val depois = AREAS_JANELA.map { getInt(m, pos, it) }
                if (antes != depois) return "ok vidros ${if (n == 1) "abrindo" else "fechando"} (posição $antes → $depois)"
                // reserva: movimento
                val wid = id["WINDOW_MOVE"]
                if (wid != null && moverVidros(m, wid, if (n == 1) 1 else -1)) {
                    Thread.sleep(1500)
                    val d2 = AREAS_JANELA.map { getInt(m, pos, it) }
                    if (d2 != antes) return "ok vidros ${if (n == 1) "abrindo" else "fechando"} (WINDOW_MOVE, posição $antes → $d2)"
                }
                "ERRO vidros não mexeram (posição $antes → $depois)" + if (erros.isNotEmpty()) " · " + erros.joinToString(" · ") else ""
            }
            "flash", "find" -> {
                // v228: pisca-alerta padrão (HAZARD_LIGHTS_SWITCH) por ~6 s, confirmando pelo HAZARD_LIGHTS_STATE.
                val e = setIntErr(m, HAZARD_SWITCH, 0, 1)
                if (e != null) return "ERRO pisca não aceitou: $e"
                Thread.sleep(800)
                val st = getInt(m, HAZARD_STATE, 0)
                Thread { try { Thread.sleep(6000); setIntErr(m, HAZARD_SWITCH, 0, 0) } catch (_: Throwable) {} }.start()
                if (st != null && st != 0) "ok pisca ligado (estado=$st)" else "ERRO pisca escrito mas o estado não mudou (estado=${st ?: "?"})"
            }
            "win_pct" -> if (setWindowPct(ctx, n)) "ok vidros em $n%" else "ERRO vidros não aceitaram (%)"
            else -> "ERRO comando desconhecido: $c"
        }
    }
}
