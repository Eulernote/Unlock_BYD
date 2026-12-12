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

    // IDs padrão do Android Automotive (fallback; o normal é resolver pela classe real, que existe aqui).
    private val PADRAO = mapOf(
        "HVAC_POWER_ON" to 354419984, "HVAC_AC_ON" to 354419973,
        "HVAC_FAN_SPEED" to 356517121, "HVAC_TEMPERATURE_SET" to 358614275,
        "WINDOW_MOVE" to 373295873, "DOOR_LOCK" to 371198722,
        "DOOR_POS" to 373295872, "TURN_SIGNAL_STATE" to 289408008)

    // Áreas de porta para ler DOOR_POS (dianteiras + traseiras).
    val AREAS_DOOR_POS = intArrayOf(0x0001, 0x0004, 0x0010, 0x0040)

    // Áreas de janela (VehicleAreaWindow) — portas dianteiras e traseiras.
    private val AREAS_JANELA = intArrayOf(0x0010, 0x0040, 0x0100, 0x0400)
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

    /** Abre uma fresta em todos os vidros por `ms` e para. Usado pela "janela acompanha a porta". */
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
                var ok = false
                for (a in intArrayOf(0, 0x01, 0x04, 0x31, 0x49)) if (setInt(m, fid, a, n.coerceIn(1, 7))) { ok = true; break }
                if (ok) "ok ventilação $n" else "ERRO ventilação não aceitou (área?)"
            }
            "temp" -> {
                val tid = id["HVAC_TEMPERATURE_SET"] ?: return "ERRO sem HVAC_TEMPERATURE_SET"
                var ok = false
                for (a in intArrayOf(0, 0x01, 0x04, 0x31, 0x49)) if (setFloat(m, tid, a, n.coerceIn(16, 33).toFloat())) { ok = true; break }
                if (ok) "ok temperatura $n" else "ERRO temperatura não aceitou (área?)"
            }
            "lock", "unlock" -> {
                val lid = id["DOOR_LOCK"] ?: return "ERRO sem DOOR_LOCK"
                val lock = c == "lock"
                var ok = false
                for (a in AREAS_PORTA) if (setBool(m, lid, a, lock)) ok = true
                if (ok) "ok ${if (lock) "trancado" else "destrancado"} (sem confirmação de leitura)" else "ERRO trava não aceitou"
            }
            "win" -> {
                // win 1=abrir 2=fechar 3=parar (compat. painel)
                val wid = id["WINDOW_MOVE"] ?: return "ERRO sem WINDOW_MOVE"
                val dir = when (n) { 1 -> 1; 2 -> -1; else -> 0 }
                if (moverVidros(m, wid, dir)) "ok vidros ${when (n) { 1 -> "abrindo"; 2 -> "fechando"; else -> "parado" }}" else "ERRO vidros não aceitaram"
            }
            "flash", "find" -> "ERRO $c ainda não mapeado no Geely (ver Diagnóstico Geely)"
            else -> "ERRO comando desconhecido: $c"
        }
    }
}
