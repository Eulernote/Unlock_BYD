package com.euler.catalog

import android.content.Context
import android.content.pm.ApplicationInfo
import java.io.File
import java.util.zip.ZipFile

/**
 * v247 — VARREDURA "SENHA PARA DIRIGIR" (só leitura, não aciona nada), em qualquer carro.
 *
 * Objetivo: achar a função nativa que alguns carros têm (Dolphin Plus, Geely…): com a senha ligada,
 * o carro liga em P mas não engata D/R sem digitar a senha de 4 dígitos na multimídia.
 * Se o carro não expõe a função, listar o que poderia segurar a marcha (gearbox/EPB/park/potência).
 *
 * 1) por NOME: classes da BYD achadas no próprio framework do carro, métodos com nome de senha/trava/antifurto
 *    (com o valor atual dos get), propriedades android.car, settings e os textos dentro dos apps do sistema
 *    (qual app tem "Senha para dirigir"/"驾驶密码" e quais nomes internos ele usa).
 * 2) por DIFERENÇA: lê TUDO com a senha desligada (2×), liga a senha na multimídia, lê de novo —
 *    o que mudou é o comando da função.
 */
object SenhaVarredura {
    private val RX_METODO = Regex("(?i)passw|pwd|passcode|pincode|_pin\\b|pin(code|num|set|state|enable|verif)|drive.?lock|driving.?lock|antitheft|anti.?theft|theft|immobil|start.?lock|gear.?lock|shift.?lock|lock.?gear|forbid|prohibit|permit.?driv|authori[sz]|verif|secur|valet|guard")
    private val RX_BLOQUEIO_CLS = Regex("(?i)gear|park|epb|brake|esp|power|engine|motor|speed|drive|vcu|safety|security|instrument")
    private val RX_STR = Regex("(?i)[A-Za-z0-9_./$:-]{0,40}(drive_?pass|driv\\w{0,12}pwd|pwd\\w{0,12}driv|passw\\w{0,12}driv|driv\\w{0,12}passw|drive_?lock|driving_?lock|anti_?theft|gear_?lock|shift_?lock|start_?pass|start_?pwd|driving_?code|drive_?code|security_?code|pin_?code)[A-Za-z0-9_./$:-]{0,40}")
    private val TEXTOS = listOf("Senha para dirigir", "senha para dirigir", "Senha de condução", "Senha para conduzir", "Drive password", "Driving password",
        "Driving Password", "Drive Password", "Password to drive", "Start password", "驾驶密码", "行车密码", "启动密码", "起步密码", "防盗密码")

    // ---------------- classes BYD do próprio carro ----------------
    @Volatile private var classesCache: List<String>? = null
    fun classesByd(): List<String> {
        classesCache?.let { return it }
        val achadas = sortedSetOf<String>()
        val rx = Regex("Landroid/hardware/bydauto/[A-Za-z0-9_/]+Device;")
        val jars = (File("/system/framework").listFiles() ?: emptyArray()).filter { it.name.endsWith(".jar") }
        for (j in jars) try {
            ZipFile(j).use { z ->
                for (e in z.entries()) if (e.name.startsWith("classes") && e.name.endsWith(".dex")) {
                    val txt = String(z.getInputStream(e).readBytes(), Charsets.ISO_8859_1)
                    rx.findAll(txt).forEach { achadas += it.value.removePrefix("L").removeSuffix(";").replace('/', '.') }
                }
            }
        } catch (_: Throwable) {}
        // garante as conhecidas mesmo se a leitura do framework falhar
        listOf("setting.BYDAutoSettingDevice", "gearbox.BYDAutoGearboxDevice", "bodywork.BYDAutoBodyworkDevice", "doorlock.BYDAutoDoorLockDevice",
            "power.BYDAutoPowerDevice", "special.BYDAutoSpecialDevice", "safetybelt.BYDAutoSafetyBeltDevice", "engine.BYDAutoEngineDevice",
            "park.BYDAutoParkDevice", "instrument.BYDAutoInstrumentDevice", "speed.BYDAutoSpeedDevice").forEach { achadas += "android.hardware.bydauto.$it" }
        return achadas.filter { try { Class.forName(it); true } catch (_: Throwable) { false } }.also { classesCache = it }
    }

    private fun instancia(ctx: Context, cls: String): Any? = try {
        Class.forName(cls).getMethod("getInstance", Context::class.java).invoke(null, BydUnlock.BypassCtx(ctx.applicationContext))
    } catch (_: Throwable) { null }

    private fun google(ctx: Context) = try { Store.isGoogle(ctx) } catch (_: Throwable) { false }

    /** Todos os get/is sem argumento de uma classe BYD: no app (simples) ou pelo shell (Google). */
    private fun getters(ctx: Context, cls: String): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        if (google(ctx)) {
            val r = try { AdbShell.carCtlShell(ctx, "dump $cls").output } catch (_: Throwable) { "" }
            r.substringAfter("OK[", "").substringBefore("] ERROS").split(' ').forEach { p -> val i = p.indexOf('='); if (i > 0) out["get" + p.substring(0, i)] = p.substring(i + 1) }
            return out
        }
        val d = instancia(ctx, cls) ?: return out
        for (m in d.javaClass.methods) {
            if (m.parameterTypes.isNotEmpty() || !(m.name.startsWith("get") || m.name.startsWith("is")) || m.name in setOf("getClass", "getInstance", "getFeatureList")) continue
            val v = try { m.invoke(d) } catch (_: Throwable) { null }
            if (v is Number || v is Boolean || v is String) out[m.name] = v.toString()
        }
        return out
    }

    // ---------------- 1) por nome ----------------
    fun porNome(ctx: Context): String {
        val app = ctx.applicationContext
        val sb = StringBuilder()
        val g = try { Store.grupo(app) } catch (_: Throwable) { "?" }
        sb.append("Grupo ").append(g).append(" · modelo ").append(TampaRef.modelo(app).ifBlank { "?" }).append("\n")

        // BYD
        val classes = classesByd()
        if (classes.isNotEmpty()) {
            sb.append("\n• BYD: ${classes.size} aparelhos no framework deste carro\n")
            var achou = 0
            val bloqueio = StringBuilder()
            for (cls in classes) {
                val c = try { Class.forName(cls) } catch (_: Throwable) { continue }
                val curto = cls.substringAfterLast('.')
                val ms = c.declaredMethods.filter { RX_METODO.containsMatchIn(it.name) }.map { m -> m.name + "(" + m.parameterTypes.joinToString(",") { it.simpleName } + ")" }.distinct().sorted()
                val vals = if (ms.isNotEmpty()) getters(app, cls) else emptyMap()
                if (ms.isNotEmpty()) {
                    achou += ms.size
                    sb.append("  ▸ ").append(curto).append(":\n")
                    for (m in ms.take(40)) {
                        val nome = m.substringBefore("(")
                        sb.append("     ").append(m).append(vals[nome]?.let { "  = $it" } ?: "").append("\n")
                    }
                }
                if (RX_BLOQUEIO_CLS.containsMatchIn(curto)) {
                    val setters = c.declaredMethods.filter { it.name.startsWith("set") && java.lang.reflect.Modifier.isPublic(it.modifiers) }.map { it.name + "(" + it.parameterTypes.joinToString(",") { p -> p.simpleName } + ")" }.distinct().sorted()
                    if (setters.isNotEmpty()) bloqueio.append("  ▸ ").append(curto).append(": ").append(setters.take(60).joinToString(" · ")).append("\n")
                }
            }
            if (achou == 0) sb.append("  nenhum método com nome de senha/trava/antifurto\n")
            sb.append("\n• BYD — comandos (set) em marcha/freio/parking/potência/velocidade (para bloquear a marcha se não houver senha nativa; NÃO acionados):\n")
            sb.append(if (bloqueio.isEmpty()) "  nenhum\n" else bloqueio)
        }

        // android.car
        try {
            val m = Telemetry5.manager(app)
            val lst = m?.let { try { it.javaClass.getMethod("getPropertyList").invoke(it) as? List<*> } catch (_: Throwable) { null } }
            if (lst != null) {
                val ids = try { Class.forName("android.car.VehiclePropertyIds") } catch (_: Throwable) { null }
                val nomes = lst.mapNotNull { cfg -> try { cfg!!.javaClass.getMethod("getPropertyId").invoke(cfg) as Int } catch (_: Throwable) { null } }
                    .map { id -> id to (try { ids?.getMethod("toString", Int::class.javaPrimitiveType)?.invoke(null, id) as? String } catch (_: Throwable) { null } ?: "0x" + Integer.toHexString(id)) }
                val bate = nomes.filter { RX_METODO.containsMatchIn(it.second) || Regex("(?i)GEAR|LOCK|PARKING_BRAKE|IGNITION").containsMatchIn(it.second) }
                sb.append("\n• android.car: ${nomes.size} propriedades; ligadas a senha/trava/marcha:\n")
                if (bate.isEmpty()) sb.append("  nenhuma\n")
                for ((id, n) in bate.take(40)) {
                    val v = try { m!!.javaClass.getMethod("getProperty", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType).invoke(m, id, 0)?.let { it.javaClass.getMethod("getValue").invoke(it) } } catch (_: Throwable) { null }
                    sb.append("  ").append(n).append(" (0x").append(Integer.toHexString(id)).append(") = ").append(when (v) { is IntArray -> v.joinToString(","); is Array<*> -> v.joinToString(","); null -> "—"; else -> v.toString() }).append("\n")
                }
            }
        } catch (_: Throwable) {}

        // settings
        val sets = settings(app)
        val sBate = sets.filter { RX_METODO.containsMatchIn(it.key) || Regex("(?i)lock|driv").containsMatchIn(it.key) }
        sb.append("\n• Settings (${sets.size} chaves): ligadas a senha/trava/direção:\n")
        if (sBate.isEmpty()) sb.append("  nenhuma\n") else sBate.entries.take(50).forEach { sb.append("  ").append(it.key).append(" = ").append(it.value.take(40)).append("\n") }

        // textos nos apps do sistema
        sb.append("\n• Apps do sistema com a tela de senha para dirigir:\n")
        sb.append(apps(app))
        return sb.toString()
    }

    private fun settings(ctx: Context): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        val r = try { AdbShell.run(ctx, "for t in global system secure; do settings list \$t 2>/dev/null | sed \"s/^/\$t./\"; done; echo UBYD_OK", 20000) } catch (_: Throwable) { null } ?: return out
        if (!r.output.contains("UBYD_OK")) return out
        for (ln in r.output.lines()) { val i = ln.indexOf('='); if (i > 0) out["set." + ln.substring(0, i)] = ln.substring(i + 1).take(80) }
        return out
    }

    /** Procura os textos da função nos recursos dos apps do sistema e, nesses apps, os nomes internos no código. */
    private fun apps(ctx: Context): String {
        val sb = StringBuilder()
        val pm = ctx.packageManager
        val alvos = TEXTOS.flatMap { t -> listOf(t.toByteArray(Charsets.UTF_8), t.toByteArray(Charsets.UTF_16LE)) }
        val sistema = try { pm.getInstalledApplications(0) } catch (_: Throwable) { emptyList<ApplicationInfo>() }
            .filter { it.flags and ApplicationInfo.FLAG_SYSTEM != 0 && it.sourceDir != null }
        var achou = 0
        val t0 = System.currentTimeMillis()
        for (ai in sistema) {
            if (System.currentTimeMillis() - t0 > 90_000) { sb.append("  (parei por tempo — 90 s)\n"); break }
            val f = File(ai.sourceDir); if (!f.canRead() || f.length() > 400L * 1024 * 1024) continue
            try {
                ZipFile(f).use { z ->
                    val arsc = z.getEntry("resources.arsc") ?: return@use
                    if (arsc.size > 60L * 1024 * 1024) return@use
                    val b = z.getInputStream(arsc).readBytes()
                    val achados = TEXTOS.filterIndexed { i, _ -> contem(b, alvos[i * 2]) || contem(b, alvos[i * 2 + 1]) }
                    if (achados.isEmpty()) return@use
                    achou++
                    sb.append("  ▸ ").append(ai.packageName).append(" — tem: ").append(achados.joinToString(", ")).append("\n")
                    val nomes = sortedSetOf<String>()
                    for (e in z.entries()) if (e.name.startsWith("classes") && e.name.endsWith(".dex") && e.size < 80L * 1024 * 1024) {
                        val txt = String(z.getInputStream(e).readBytes(), Charsets.ISO_8859_1)
                        RX_STR.findAll(txt).forEach { if (nomes.size < 80) nomes += it.value }
                        // métodos BYD de senha chamados por esse app
                        Regex("(?i)(set|get|is)[A-Za-z]{0,30}(Passw|Pwd|Theft|DriveLock|GearLock|Pin)[A-Za-z]{0,30}").findAll(txt).forEach { if (nomes.size < 80) nomes += it.value }
                    }
                    if (nomes.isEmpty()) sb.append("     (nenhum nome interno reconhecido no código; o código pode estar em outro app)\n")
                    else nomes.forEach { sb.append("     ").append(it).append("\n") }
                    Unit
                }
            } catch (_: Throwable) {}
        }
        if (achou == 0) sb.append("  nenhum app do sistema tem o texto da função (o carro provavelmente não tem a senha nativa)\n")
        return sb.toString()
    }

    private fun contem(h: ByteArray, n: ByteArray): Boolean {
        if (n.isEmpty() || h.size < n.size) return false
        val p = n[0]
        var i = 0
        val fim = h.size - n.size
        while (i <= fim) {
            if (h[i] == p) { var k = 1; while (k < n.size && h[i + k] == n[k]) k++; if (k == n.size) return true }
            i++
        }
        return false
    }

    // ---------------- 2) por diferença ----------------
    fun coletar(ctx: Context): LinkedHashMap<String, String> {
        val app = ctx.applicationContext
        val out = LinkedHashMap<String, String>()
        for (cls in classesByd()) for ((k, v) in getters(app, cls)) out["byd.${cls.substringAfterLast('.')}.$k"] = v
        try {
            val m = Telemetry5.manager(app)
            val lst = m?.let { it.javaClass.getMethod("getPropertyList").invoke(it) as? List<*> }
            val gp = m?.javaClass?.getMethod("getProperty", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
            if (lst != null && gp != null) for (cfg in lst) {
                val id = try { cfg!!.javaClass.getMethod("getPropertyId").invoke(cfg) as Int } catch (_: Throwable) { continue }
                val areas = try { (cfg!!.javaClass.getMethod("getAreaIds").invoke(cfg) as? IntArray)?.toList() } catch (_: Throwable) { null }?.ifEmpty { listOf(0) } ?: listOf(0)
                for (a in areas.take(8)) {
                    val v = try { gp.invoke(m, id, a)?.let { it.javaClass.getMethod("getValue").invoke(it) } } catch (_: Throwable) { null } ?: continue
                    out["car.0x%08x@%d".format(id, a)] = when (v) { is IntArray -> v.joinToString(","); is FloatArray -> v.joinToString(","); is ByteArray -> v.joinToString(","); is Array<*> -> v.joinToString(","); else -> v.toString() }.take(80)
                }
            }
        } catch (_: Throwable) {}
        if (try { Store.isChery(app) || DesayBus.isDesay() } catch (_: Throwable) { false })
            for (mod in listOf(DesayBus.M_CAR_SETTING, DesayBus.M_NEW_ENERGY, DesayBus.M_READONLY, DesayBus.M_VR))
                for (id in 0 until 512) { val v = try { DesayBus.ler(app, mod, id) } catch (_: Throwable) { null } ?: continue; out["desay.$mod.$id"] = v.joinToString(",") }
        out.putAll(settings(app))
        return out
    }

    @Volatile var leituraDesligada1: Map<String, String>? = null
    @Volatile var leituraDesligada2: Map<String, String>? = null

    /** Compara: o que é igual nas 2 leituras com a senha desligada e diferente com ela ligada. */
    fun comparar(ligada: Map<String, String>): String {
        val a = leituraDesligada1 ?: return "Faça antes a leitura com a senha DESLIGADA."
        val b = leituraDesligada2 ?: a
        val dif = ligada.mapNotNull { (k, v) -> val x = a[k] ?: return@mapNotNull null; if (b[k] != x || x == v) null else Triple(k, x, v) }
        val novos = ligada.keys.filter { it !in a }
        val sb = StringBuilder("Sinais lidos: ${ligada.size}\n")
        if (dif.isEmpty() && novos.isEmpty()) sb.append("Nada mudou ao ligar a senha. A multimídia guarda a senha num lugar que o app não lê (ou a senha é só da tela, não do carro).\n")
        else {
            sb.append("MUDARAM ao ligar a senha para dirigir (candidatos ao comando):\n")
            dif.sortedByDescending { if (RX_METODO.containsMatchIn(it.first)) 1 else 0 }.take(60).forEach { sb.append("  ").append(it.first).append(": ").append(it.second).append(" → ").append(it.third).append("\n") }
            if (novos.isNotEmpty()) { sb.append("Apareceram (não existiam antes):\n"); novos.take(30).forEach { sb.append("  ").append(it).append(" = ").append(ligada[it]).append("\n") } }
        }
        return sb.toString()
    }
}
