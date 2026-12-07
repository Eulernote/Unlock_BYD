package com.euler.catalog

import android.app.ActivityManager
import android.content.Context
import android.os.Environment
import android.os.StatFs
import org.json.JSONObject
import java.io.File

/**
 * CONSUMO DO VEÍCULO (v182) — leitura em tempo real para o menu avançado do cliente.
 * Tudo lido direto pelo processo do app (sem shell, para poder atualizar a cada ~2 s):
 *   cpu  = uso do processador (%), por dois instantes de /proc/stat
 *   ram  = memória do sistema usada/total (MB) via ActivityManager
 *   temp = temperatura do sistema (°C), maior zona térmica legível em /sys/class/thermal
 *   stTot/stFree = armazenamento interno total/livre (GB) via StatFs
 */
object VehicleStats {

    private var lastBusy = 0L
    private var lastTotal = 0L

    private fun cpuPercent(): Int? {
        return try {
            val linha = File("/proc/stat").bufferedReader().use { it.readLine() } ?: return null
            val nums = linha.trim().split(Regex("\\s+")).drop(1).mapNotNull { it.toLongOrNull() }
            if (nums.size < 4) return null
            val idle = nums[3] + (nums.getOrNull(4) ?: 0L)
            val total = nums.sum()
            val busy = total - idle
            val dB = busy - lastBusy; val dT = total - lastTotal
            lastBusy = busy; lastTotal = total
            if (dT <= 0) null else (dB * 100 / dT).toInt().coerceIn(0, 100)
        } catch (_: Throwable) { null }
    }

    private fun tempC(): Int? {
        return try {
            var melhor: Double? = null
            File("/sys/class/thermal").listFiles { f -> f.name.startsWith("thermal_zone") }?.forEach { z ->
                try {
                    val raw = File(z, "temp").readText().trim().toDoubleOrNull()
                    if (raw != null) {
                        val c = if (raw > 1000) raw / 1000.0 else raw
                        if (c in 1.0..130.0 && (melhor == null || c > melhor!!)) melhor = c
                    }
                } catch (_: Throwable) {}
            }
            melhor?.let { Math.round(it).toInt() }
        } catch (_: Throwable) { null }
    }

    fun read(ctx: Context): JSONObject {
        val o = JSONObject().put("t", "stats")
        cpuPercent()?.let { o.put("cpu", it) }
        try {
            val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val mi = ActivityManager.MemoryInfo(); am.getMemoryInfo(mi)
            o.put("ramTot", Math.round(mi.totalMem / 1048576.0).toInt())
            o.put("ramUsed", Math.round((mi.totalMem - mi.availMem) / 1048576.0).toInt())
        } catch (_: Throwable) {}
        tempC()?.let { o.put("temp", it) }
        try {
            val st = StatFs(Environment.getDataDirectory().path)
            val tot = st.blockCountLong * st.blockSizeLong
            val free = st.availableBlocksLong * st.blockSizeLong
            o.put("stTot", Math.round(tot / 1.0e9 * 10) / 10.0)
            o.put("stFree", Math.round(free / 1.0e9 * 10) / 10.0)
        } catch (_: Throwable) {}
        return o
    }
}
