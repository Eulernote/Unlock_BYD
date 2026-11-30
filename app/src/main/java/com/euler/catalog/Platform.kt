package com.euler.catalog

import android.content.Context
import android.os.Process

/**
 * Detecção de plataforma (v134). A frota tem duas bases muito diferentes:
 *
 *  - DILINK3  → DiLink 3.0, Android 10, BYD proprietário. É o que a frota usa. Controles pelo
 *               setBuffer/BYDAuto* (CarCtl), cluster pelo AutoContainer, Device Owner no usuário 0.
 *  - DILINK5  → DiLink 5 / DiLink100 (ex.: Song Pro "Google"), Android 12+ (visto Android 14),
 *               base Android Automotive. App roda no usuário 10. Controles pelo ICarPropertyService
 *               (provider com.byd.car.server.provider.CarServiceProvider), e não pelo BYDAuto* antigo.
 *
 * A ideia é NÃO mudar nada no DiLink3 (que funciona) e ramificar só quando o carro for DiLink5.
 * A detecção é barata e é lida uma vez (cacheada). Nunca deixa o app cair: na dúvida assume DILINK3,
 * que é o caminho testado.
 */
object Platform {
    enum class Kind { DILINK3, DILINK5 }

    @Volatile private var cached: Kind? = null
    @Volatile var motivo: String = ""     // por que foi classificado assim (vai para o diagnóstico)
        private set

    fun kind(ctx: Context): Kind {
        cached?.let { return it }
        val k = detect(ctx)
        cached = k
        return k
    }

    fun isDiLink5(ctx: Context): Boolean = kind(ctx) == Kind.DILINK5

    /** Lê uma system property (ro.*, persist.*) por reflexão, como o Overdrive. */
    fun prop(name: String): String = try {
        val c = Class.forName("android.os.SystemProperties")
        (c.getMethod("get", String::class.java).invoke(null, name) as? String ?: "").trim()
    } catch (_: Throwable) { "" }

    /** Usuário Android em que o app roda. No DiLink5 costuma ser 10 (motorista); no DiLink3 é 0. */
    fun androidUserId(): Int = try { Process.myUserHandle().hashCode() } catch (_: Throwable) {
        try { Process.myUid() / 100000 } catch (_: Throwable) { 0 }
    }

    /** O provider de carro do DiLink5 está presente? (jeito mais confiável de saber a base nova.) */
    fun hasCarServiceProvider(ctx: Context): Boolean = try {
        ctx.packageManager.resolveContentProvider("com.byd.car.server.provider.CarServiceProvider", 0) != null
    } catch (_: Throwable) { false }

    private fun detect(ctx: Context): Kind {
        val razoes = ArrayList<String>()
        var pontosD5 = 0

        val gb = prop("persist.sys.gbClientVersion")              // ex.: dilink100F_dev.202505080
        if (gb.contains("dilink100", true) || gb.contains("dilink5", true)) { pontosD5 += 2; razoes.add("gbClientVersion=$gb") }

        val fission = prop("ro.build.system.fission_single_os")   // marca das bases novas (Overdrive)
        if (fission.isNotBlank() && fission != "0" && !fission.equals("false", true)) { pontosD5 += 1; razoes.add("fission_single_os=$fission") }

        val device = prop("ro.product.device") + " " + prop("ro.product.model") + " " + prop("ro.build.product")
        if (device.contains("100", true) && device.contains("byd", true)) { pontosD5 += 1; razoes.add("device=$device") }

        val uid = androidUserId()
        if (uid >= 10) { pontosD5 += 1; razoes.add("usuário Android=$uid") }

        if (try { hasCarServiceProvider(ctx) } catch (_: Throwable) { false }) { pontosD5 += 2; razoes.add("CarServiceProvider presente") }

        val k = if (pontosD5 >= 2) Kind.DILINK5 else Kind.DILINK3
        motivo = "${k.name} (pontos D5=$pontosD5) · " + (if (razoes.isEmpty()) "nenhum sinal novo" else razoes.joinToString("; "))
        return k
    }

    /** Linha curta para relatórios/diagnóstico. */
    fun resumo(ctx: Context): String {
        val k = kind(ctx)
        return "Plataforma: ${k.name} · Android ${android.os.Build.VERSION.RELEASE} (SDK ${android.os.Build.VERSION.SDK_INT}) · " +
            "modelo=${prop("ro.product.model").ifBlank { android.os.Build.MODEL }} · firmware=${prop("ro.build.display.id").ifBlank { android.os.Build.DISPLAY }}\n$motivo"
    }
}
