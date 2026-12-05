package com.euler.catalog

import android.content.Context
import android.os.Looper

/**
 * CONTROLES DO CARRO (teste v73) — trancar, destrancar, piscar, ar-condicionado, janelas.
 *
 * Roda como processo do shell (pelo ADB local, com app_process), igual ao Sentry: as APIs da BYD que
 * mudam algo no carro só aceitam chamadas de processos com mais privilégio que um app comum.
 * Uso: app_process /system/bin com.euler.catalog.CarCtl comando args
 * Responde uma linha "UBYD_RES ..." com o resultado.
 *
 * Fonte dos códigos: análise do Sentry (BYDAutoManager.setBuffer(1034, 0xAA000004, quadro) com o código
 * no byte 22: 7 = trancar, 5 = destrancar, 22 = piscar, 10 = achar o carro (pisca + buzina)).
 */
object CarCtl {
    /** Permissões da BYD que o app precisa (concedidas pelo ADB). O ar e as janelas rodam DENTRO do app, como no Sentry. */
    val PERMS = listOf("BYDAUTO_STATISTIC_GET", "BYDAUTO_BODYWORK_GET", "BYDAUTO_BMS_GET", "BYDAUTO_POWER_GET", "BYDAUTO_ENERGY_GET",
        "BYDAUTO_AC_GET", "BYDAUTO_AC_SET", "BYDAUTO_AC_COMMON", "BYDAUTO_BODYWORK_SET", "BYDAUTO_BODYWORK_COMMON",
        "BYDAUTO_DOORLOCK_GET", "BYDAUTO_DOOR_LOCK_GET", "BYDAUTO_LIGHT_GET", "BYDAUTO_LIGHT_SET", "RECORD_AUDIO", "CAMERA")
    /** Comandos que precisam do shell (quadro bruto no BYDAutoManager). O resto roda no app. */
    val SHELL_CMDS = setOf("lock", "unlock", "flash", "find", "buf", "soh", "feat")

    /** Executa no próprio processo do app (ar, temperatura, ventilação, janelas, estado, métodos). */
    fun local(ctx: Context, args: String): String {
        val p = args.trim().split(Regex("\\s+"))
        return try { exec(BydUnlock.BypassCtx(ctx.applicationContext), p.firstOrNull() ?: "help", p.drop(1)) } catch (t: Throwable) { val c = t.cause ?: t; "ERRO ${c.javaClass.simpleName}: ${c.message}" }
    }

    private val FRAME = byteArrayOf(28, 2, 20, 0, -2, 20, 46, -126, 92, -15, 120, 80, 68, -94, -71, -54, 21, -93, -18, -68, -44, 123, 22, 0, 0, 0)
    private val DEV = mapOf(
        "ac" to "android.hardware.bydauto.ac.BYDAutoAcDevice",
        "body" to "android.hardware.bydauto.bodywork.BYDAutoBodyworkDevice",
        "window" to "android.hardware.bydauto.window.BYDAutoWindowDevice",
        "lock" to "android.hardware.bydauto.doorlock.BYDAutoDoorLockDevice",
        "lock2" to "android.hardware.bydauto.doorlock.BYDAutoDoorlockDevice",
        "power" to "android.hardware.bydauto.power.BYDAutoPowerDevice",
        "light" to "android.hardware.bydauto.light.BYDAutoLightDevice",
        "special" to "android.hardware.bydauto.special.BYDAutoSpecialDevice",
        "stat" to "android.hardware.bydauto.statistic.BYDAutoStatisticDevice",
    )

    @JvmStatic
    fun main(args: Array<String>) {
        val out = try {
            if (Looper.myLooper() == null) try { Looper.prepareMainLooper() } catch (_: Throwable) {}
            val ctx = context()
            exec(ctx, args.getOrNull(0) ?: "help", args.drop(1))
        } catch (t: Throwable) { val c = t.cause ?: t; "ERRO ${c.javaClass.simpleName}: ${c.message}" }
        println("UBYD_RES $out")
        System.out.flush()
        System.exit(0)
    }

    private fun context(): Context {
        val at = Class.forName("android.app.ActivityThread")
        val main = at.getMethod("systemMain").invoke(null)
        return at.getMethod("getSystemContext").invoke(main) as Context
    }

    private var lastDevErr = ""
    private fun dev(ctx: Context, key: String): Any? {
        val cls = DEV[key] ?: key
        return try { Class.forName(cls).getMethod("getInstance", Context::class.java).invoke(null, ctx).also { if (it == null) lastDevErr = "getInstance devolveu null" } }
        catch (t: Throwable) { val c = t.cause ?: t; lastDevErr = "${c.javaClass.simpleName}: ${c.message}"; null }
    }

    /** Chama o método <name> com N inteiros. Mostra o retorno (0 costuma ser sucesso). */
    private fun call(obj: Any?, name: String, vararg a: Int): String {
        if (obj == null) return "$name: aparelho não abriu ($lastDevErr)"
        val m = obj.javaClass.methods.firstOrNull { it.name == name && it.parameterTypes.size == a.size && it.parameterTypes.all { p -> p == Int::class.javaPrimitiveType } }
            ?: return "$name(${a.size} args): método não existe"
        return try { "$name(${a.joinToString(",")})=" + m.invoke(obj, *a.map { it as Any }.toTypedArray()) }
        catch (t: Throwable) { val c = t.cause ?: t; "$name: ${c.javaClass.simpleName} ${c.message}" }
    }

    private fun get(obj: Any?, name: String, vararg a: Int): String = call(obj, name, *a).substringAfter("=", "?")

    private fun buf(ctx: Context, code: Int): String {
        val mgr = ctx.getSystemService("auto") ?: return "sem BYDAutoManager"
        val b = FRAME.clone(); b[0] = 94; b[22] = code.toByte()
        return try {
            val m = mgr.javaClass.getMethod("setBuffer", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, ByteArray::class.java)
            "setBuffer($code)=" + m.invoke(mgr, 1034, 0xAA000004L.toInt(), b)
        } catch (t: Throwable) { val c = t.cause ?: t; "setBuffer: ${c.javaClass.simpleName} ${c.message}" }
    }

    /** Modo sentinela NATIVO da BYD (como o Sentry): mantém o carro "acordado" estacionado. */
    private fun sentry(ctx: Context, on: Boolean): String {
        val names = listOf("SPECIAL_LOCAL_CTL_ENTER_SENTRY_MODE_SET", "SPECIAL_SENTRY_MODE_SET", "SPECIAL_SENTRY_MODE_WAKEUP_INTELLIGENT_DRIVING_CONTROLER_SET",
            "SPECIAL_SENTRY_MODE_WORK_STATE_SET", "SPECIAL_SENTRY_MODE_VIDEO_STREAM_SOURCE_SET", "SPECIAL_SENTRY_MODE_NEED_409_SET")
        val fids = LinkedHashMap<String, Int>()
        for (cn in listOf("android.hardware.bydauto.BYDAutoFeatureIds\$Special", "android.hardware.bydauto.BYDAutoFeatureIds")) {
            val c = try { Class.forName(cn) } catch (_: Throwable) { null } ?: continue
            for (n in names) try { fids[n.removePrefix("SPECIAL_")] = c.getField(n).getInt(null) } catch (_: Throwable) {}
            if (fids.isNotEmpty()) break
        }
        if (fids.isEmpty()) return "códigos do sentinela não existem neste carro"
        val dev = dev(ctx, "special") ?: return "aparelho Special não abriu ($lastDevErr)"
        val evc = try { Class.forName("android.hardware.bydauto.BYDAutoEventValue") } catch (t: Throwable) { return "sem BYDAutoEventValue" }
        val set = try { dev.javaClass.getMethod("set", IntArray::class.java, evc) } catch (t: Throwable) { return "sem set(int[], valor)" }
        val out = StringBuilder()
        for ((n, fid) in fids) {
            var res = "?"
            for (vt in 1..5) {
                res = try {
                    val ev = evc.newInstance()
                    try { evc.getField("intValue").setInt(ev, if (on) 1 else 0) } catch (_: Throwable) {}
                    try { evc.getField("valueType").setInt(ev, vt) } catch (_: Throwable) {}
                    "t$vt=" + set.invoke(dev, intArrayOf(fid), ev)
                } catch (t: Throwable) { val c = t.cause ?: t; "t$vt:${c.javaClass.simpleName}" }
                if (res.endsWith("=0")) break
            }
            out.append(n.lowercase()).append(' ').append(res).append("; ")
        }
        return out.toString()
    }

    /** Diagnóstico: métodos de bateria/tensão (com valores) e as operações do serviço de ACC. */
    private fun diag(ctx: Context): String {
        val out = StringBuilder()
        for (k in listOf("body", "stat", "power")) {
            val o = dev(ctx, k); if (o == null) { out.append("$k: não abriu ($lastDevErr)\n"); continue }
            val ms = o.javaClass.methods.filter { it.parameterTypes.isEmpty() && it.name.startsWith("get") && Regex("(?i)volt|batter|power|elec|soc|acc").containsMatchIn(it.name) }
            out.append("$k: ").append(ms.sortedBy { it.name }.joinToString(" ") { m -> m.name.removePrefix("get") + "=" + (try { m.invoke(o) } catch (t: Throwable) { "x" }) }).append("\n")
        }
        out.append("12V (OTA, como o Sentry): ").append(try { Telemetry.v12Ota(ctx)?.let { "${it.first} V (${it.second})" } ?: "sem leitura (${Telemetry.lastErr})" } catch (t: Throwable) { t.javaClass.simpleName }).append("\n")
        try {
            val st = Class.forName("android.os.IAccModeManager\$Stub")
            out.append("ACC: ").append(st.declaredFields.filter { it.name.startsWith("TRANSACTION_") }.joinToString(" ") { f -> f.isAccessible = true; f.name.removePrefix("TRANSACTION_") + "=" + f.getInt(null) }).append("\n")
        } catch (t: Throwable) { out.append("ACC Stub: ${t.javaClass.simpleName}\n") }
        return out.toString().trim()
    }

    /** Estado atual do ar: {t:'ac', on, temp, fan} ou null se não conseguir ler. Usado pelo painel em tempo real. */
    fun acState(ctx: Context): org.json.JSONObject? {
        val c = BydUnlock.BypassCtx(ctx.applicationContext)
        val ac = dev(c, "ac") ?: return null
        val on = numCall(ac, "getAcStartState")
        val temp = numCall(ac, "getAcTemperature", 1) ?: numCall(ac, "getAcTemperature")
        val fan = numCall(ac, "getAcWindLevel")
        if (on == null && temp == null && fan == null) return null
        val o = org.json.JSONObject().put("t", "ac")
        if (on != null) o.put("on", on.toInt() != 0)
        if (temp != null && temp >= 15 && temp <= 35) o.put("temp", temp.toInt())
        if (fan != null && fan >= 0 && fan <= 10) o.put("fan", fan.toInt())
        return o
    }
    private fun featId(nome: String): Int? = try { Class.forName("android.hardware.bydauto.BYDAutoFeatureIds").getField(nome).getInt(null) } catch (_: Throwable) { null }

    /** get(int tipo, int fid) declarado na classe ou numa superclasse (AbsBYDAutoDevice) — igual ao Sentry. */
    private fun metodo(obj: Any, nome: String): java.lang.reflect.Method? {
        var c: Class<*>? = obj.javaClass
        while (c != null) {
            try { return c.getDeclaredMethod(nome, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType).also { it.isAccessible = true } } catch (_: Throwable) {}
            c = c.superclass
        }
        return null
    }
    private fun featGet(obj: Any, tipo: Int, fid: Int): Int? = try { (metodo(obj, "get")?.invoke(obj, tipo, fid) as? Number)?.toInt() } catch (_: Throwable) { null }
    private fun featGetD(obj: Any, tipo: Int, fid: Int): Double? = try { (metodo(obj, "getDouble")?.invoke(obj, tipo, fid) as? Number)?.toDouble() } catch (_: Throwable) { null }

    private fun numCall(obj: Any?, name: String, vararg a: Int): Double? {
        obj ?: return null
        val m = obj.javaClass.methods.firstOrNull { it.name == name && it.parameterTypes.size == a.size && it.parameterTypes.all { p -> p == Int::class.javaPrimitiveType } } ?: return null
        return try { (m.invoke(obj, *a.map { it as Any }.toTypedArray()) as? Number)?.toDouble() } catch (_: Throwable) { null }
    }

    private fun exec(ctx: Context, cmd: String, a: List<String>): String {
        val ints = a.mapNotNull { it.toIntOrNull() }
        return when (cmd) {
            // Trancar/destrancar em dobro: a BYD às vezes não atua no 1º setBuffer (volta =0 mas não move).
            // Mandar duas vezes firma sem efeito colateral (o estado final é o mesmo).
            "lock" -> { val r = buf(ctx, 7); Thread.sleep(350); buf(ctx, 7); r }
            "unlock" -> { val r = buf(ctx, 5); Thread.sleep(350); buf(ctx, 5); r }
            "flash" -> buf(ctx, 22)
            "find" -> buf(ctx, 10)
            "ac_on" -> { val ac = dev(ctx, "ac"); call(ac, "start", 0) + " · estado=" + get(ac, "getAcStartState") }
            "ac_off" -> { val ac = dev(ctx, "ac"); call(ac, "stop", 0) + " · estado=" + get(ac, "getAcStartState") }
            "temp" -> { // para na 1ª variação que funciona; não polui com "não existe" (senão o comando
                        // seria marcado como falho mesmo tendo funcionado — a leitura de volta é instável aqui).
                val ac = dev(ctx, "ac"); val t = ints.firstOrNull() ?: 22
                var okStr: String? = null
                for (arr in listOf(intArrayOf(0, t, 0, 1), intArrayOf(1, t, 0, 1), intArrayOf(0, t), intArrayOf(1, t))) {
                    val r = call(ac, "setAcTemperature", *arr)
                    if (r.contains("=0")) { okStr = "setAcTemperature(${arr.joinToString(",")})=0 → temperatura $t enviada"; break }
                }
                okStr ?: "ERRO: nenhuma variação de setAcTemperature funcionou"
            }
            "fan" -> { val ac = dev(ctx, "ac"); val n = ints.firstOrNull() ?: 3; call(ac, "setAcWindLevel", 0, n) + " · lido " + get(ac, "getAcWindLevel") }
            "win" -> { // win <comando 1=abrir 2=fechar 3=parar> [área 0=todas]
                val body = dev(ctx, "body"); val c = ints.getOrNull(0) ?: 3; val area = ints.getOrNull(1) ?: 0
                call(body, "setBodyWindowCtrlState", area, c) + " | " + call(body, "setBodyWindowCtrlState", c, area)
            }
            "state" -> {
                val ac = dev(ctx, "ac"); val body = dev(ctx, "body"); val l1 = dev(ctx, "lock") ?: dev(ctx, "lock2")
                "ar=" + get(ac, "getAcStartState") + " temp=" + get(ac, "getAcTemperature", 1) + " vent=" + get(ac, "getAcWindLevel") +
                    " trava=" + get(l1, "getDoorlockState", 1) + " sistema=" + get(body, "getAutoSystemState")
            }
            "methods" -> { // methods <aparelho>: lista os métodos set/get
                val o = dev(ctx, a.getOrNull(0) ?: "ac") ?: return "aparelho não existe"
                o.javaClass.methods.map { it.name + "(" + it.parameterTypes.size + ")" }.filter { it.startsWith("set") || it.startsWith("get") || it == "start(1)" || it == "stop(1)" }.distinct().sorted().joinToString(" ")
            }
            "sentry" -> sentry(ctx, (ints.firstOrNull() ?: 1) != 0)
            "diag" -> diag(ctx)
            "wake" -> { val pw = dev(ctx, "power"); call(pw, "wakeUpMcu") + " · " + call(pw, "getBatteryRemainPowerEV").substringAfter("=") + " restante" }
            "call" -> call(dev(ctx, a.getOrNull(0) ?: ""), a.getOrNull(1) ?: "", *a.drop(2).mapNotNull { it.toIntOrNull() }.toIntArray())
            "buf" -> buf(ctx, ints.firstOrNull() ?: 22)
            // v175: SAÚDE DA BATERIA (SOH) — mesmo caminho do SentryEV: StatisticDevice.get(1014, fid)
            // pelo shell (o app sozinho não tem a BYDAUTO_STATISTIC_GET). Também lê pelo getDouble.
            "soh" -> {
                val st = dev(ctx, "stat") ?: return "ERRO aparelho stat: $lastDevErr"
                val fid = featId("STATISTIC_BATTERY_HEALTHY_INDEX") ?: return "ERRO fid STATISTIC_BATTERY_HEALTHY_INDEX ausente"
                val vi = featGet(st, 1014, fid)
                val vd = featGetD(st, 1014, fid)
                "soh=" + (vi?.toString() ?: "?") + " dbl=" + (vd?.toString() ?: "?") + " fid=" + fid +
                    " metodo=" + (numCall(st, "getStatisticBatteryHealthyIndex")?.toString() ?: "?")
            }
            // feat <tipo> <NOME_DO_FID|número>...  — lê qualquer valor da BYD pelo shell (descoberta)
            "feat" -> {
                val tipo = a.getOrNull(0)?.toIntOrNull() ?: 1014
                val alvo = when (tipo) { 1014 -> "stat"; else -> null }
                val o = (alvo?.let { dev(ctx, it) }) ?: dev(ctx, "stat") ?: return "ERRO aparelho"
                a.drop(1).joinToString(" ") { n ->
                    val f = n.toIntOrNull() ?: featId(n)
                    if (f == null) "$n=?fid" else "$n=" + (featGet(o, tipo, f) ?: "?") + "/" + (featGetD(o, tipo, f) ?: "?")
                }
            }
            else -> "comandos: lock unlock flash find ac_on ac_off temp N fan N win C [área] state methods <ac|body|window|lock|power> call <aparelho> <método> ints... buf N"
        }
    }
}
