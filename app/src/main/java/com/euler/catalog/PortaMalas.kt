package com.euler.catalog

import android.content.Context

/**
 * v241 — porta-malas elétrico. Nem todo carro tem (ex.: Song Plus 2025 simples tem; Dolphin GS não).
 * Descobre 1x por versão e guarda: 1) chaves EXIST_* do porta-malas na tabela Global (o próprio carro diz);
 * 2) se não houver, os getters do porta-malas da BYD (modo elétrico / altura de abertura) com valor válido.
 * O resultado vai na telemetria ("pm":1) e o painel só mostra os botões quando o carro tem.
 */
object PortaMalas {
    private val RX_EXIST = Regex("(?i)^(EXIST_[A-Z0-9_]*(TAIL|BACK_?DOOR|TRUNK|TAILGATE|BOOT)[A-Z0-9_]*)=(.*)$")

    /** true/false se já se sabe; null se ainda não deu para descobrir. Não bloqueia (lê o cache). */
    fun tem(ctx: Context): Boolean? {
        val p = Store.prefs(ctx)
        return when (p.getInt("pm_cap", -1)) { 1 -> true; 0 -> false; else -> null }
    }

    /** Descobre (pelo shell). Chamar fora da thread principal. Refaz 1x por versão. */
    fun descobrir(ctx: Context, forcar: Boolean = false): String {
        val app = ctx.applicationContext
        val p = Store.prefs(app)
        val vc = try { app.packageManager.getPackageInfo(app.packageName, 0).versionCode } catch (_: Throwable) { 0 }
        if (!forcar && p.getInt("pm_cap_vc", -1) == vc && p.getInt("pm_cap", -1) != -1) return "já sabido: ${p.getInt("pm_cap", -1)}"
        if (Store.isGeely(app) || Store.isChery(app) || DesayBus.isDesay()) {
            p.edit().putInt("pm_cap", 0).putInt("pm_cap_vc", vc).apply(); return "grupo sem comando de porta-malas conhecido"
        }
        val lst = try { AdbShell.run(app, "settings list global 2>/dev/null | grep -iE 'EXIST_.*(TAIL|BACK_?DOOR|TRUNK|BOOT)'; echo UBYD_OK", 12000) } catch (_: Throwable) { null }
        var cap: Int? = null
        var det = ""
        if (lst != null && lst.output.contains("UBYD_OK")) {
            val achadas = lst.output.lines().mapNotNull { RX_EXIST.find(it.trim()) }
            if (achadas.isNotEmpty()) {
                det = "EXIST: " + achadas.joinToString(",") { "${it.groupValues[1]}=${it.groupValues[3]}" }
                cap = if (achadas.any { it.groupValues[3].trim() == "1" || it.groupValues[3].trim().equals("true", true) }) 1 else 0
            }
        }
        if (cap == null) {
            val r = try { AdbShell.carCtl(app, "trunk_cap") } catch (_: Throwable) { null }
            val out = r?.output ?: ""
            det = (det + " " + out).trim()
            // modo elétrico/altura com valor válido (não sentinela) = tem porta-malas elétrico
            val vals = Regex("(getBackDoorElectricMode|getBackDoorOpenedHeight)=(-?\\d+)").findAll(out).map { it.groupValues[2].toInt() }.toList()
            cap = if (vals.any { it in 1..100 }) 1 else if (out.contains("valores=")) 0 else null
        }
        if (cap != null) p.edit().putInt("pm_cap", cap).putInt("pm_cap_vc", vc).putString("pm_cap_det", det.take(300)).apply()
        return "porta-malas elétrico: ${when (cap) { 1 -> "SIM"; 0 -> "não"; else -> "?" }} · $det"
    }
}
