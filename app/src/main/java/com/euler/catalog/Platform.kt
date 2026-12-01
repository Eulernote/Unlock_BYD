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
        // v135: o CarServiceProvider existe TAMBÉM no DiLink3, então não serve para distinguir.
        // Sinais confiáveis: a versão do gbClient (dilink3.0 x dilink100), o Android (DiLink3=10/SDK29,
        // DiLink5=12+/SDK31+) e o produto/modelo. A detecção é explícita, por ordem de confiança.
        val gb = prop("persist.sys.gbClientVersion").lowercase()  // ex.: dilink3.0_... ou dilink100f_...
        val device = (prop("ro.product.device") + " " + prop("ro.build.product") + " " + prop("ro.product.model")).lowercase()
        val sdk = android.os.Build.VERSION.SDK_INT
        val uid = androidUserId()

        val k: Kind; val por: String
        when {
            gb.contains("dilink100") || gb.contains("dilink5") -> { k = Kind.DILINK5; por = "gbClientVersion=$gb" }
            gb.contains("dilink3") || device.contains("dilink3") -> { k = Kind.DILINK3; por = "gbClientVersion/produto DiLink3 ($gb)" }
            device.contains("dilink5") || device.contains("dilink100") -> { k = Kind.DILINK5; por = "produto=$device" }
            sdk >= 31 -> { k = Kind.DILINK5; por = "Android SDK $sdk (12+)" }
            uid >= 10 && (try { hasCarServiceProvider(ctx) } catch (_: Throwable) { false }) -> { k = Kind.DILINK5; por = "usuário $uid + CarServiceProvider" }
            else -> { k = Kind.DILINK3; por = "sem sinais de DiLink5 (SDK $sdk, usuário $uid)" }
        }
        motivo = "${k.name} · $por"
        return k
    }

    /** Linha curta para relatórios/diagnóstico. */
    fun resumo(ctx: Context): String {
        val k = kind(ctx)
        return "Plataforma: ${k.name} · Android ${android.os.Build.VERSION.RELEASE} (SDK ${android.os.Build.VERSION.SDK_INT}) · " +
            "modelo=${prop("ro.product.model").ifBlank { android.os.Build.MODEL }} · firmware=${prop("ro.build.display.id").ifBlank { android.os.Build.DISPLAY }}\n$motivo"
    }
}
