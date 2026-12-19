package com.euler.catalog

import android.content.Context
import org.json.JSONObject

/**
 * v246 — VARREDURA DA TAMPA DE CARREGAMENTO/ABASTECIMENTO, em qualquer carro.
 *
 * Lê TODOS os sinais que o app alcança naquele carro e devolve chave → valor:
 *  • BYD: todos os get*() dos aparelhos BYDAuto ligados à carga/carroceria + getChargingCapState(0..3)
 *    (no app no BYD simples; pelo shell no BYD Google)
 *  • android.car (BYD Google, Geely, Chery…): todas as propriedades e áreas que o carro declara —
 *    inclusive as padrão EV_CHARGE_PORT_OPEN / FUEL_DOOR_OPEN / EV_CHARGE_PORT_CONNECTED
 *  • Chery/DesaySV: itens 0..299 dos módulos do barramento VDBus
 * Dois usos:
 *  1) por NOME: lista o que parece tampa/porta de carga (vai no diagnóstico completo de todo carro);
 *  2) por DIFERENÇA: varre com a tampa fechada (2×, para descartar o que muda sozinho) e aberta;
 *     o que mudou é candidato a sensor — o técnico escolhe e ele vira o sensor do modelo.
 */
object PortaVarredura {
    val RX_NOME = Regex("(?i)charg\\w*(cap|port|lid|flap|cover|door|inlet|socket)|(cap|port|lid|flap|cover|door|inlet)\\w*charg|fuel.?door|charge.?port|refuel|filler|tampa|bocal|portinhola|ChargingCap|FUEL_DOOR|EV_CHARGE_PORT")
    private val RX_SETTING = Regex("(?i)charg|fuel|cap|lid|flap|port|door|tampa")

    private val DEVS_BYD = mapOf(
        "charging" to "android.hardware.bydauto.charging.BYDAutoChargingDevice",
        "body" to "android.hardware.bydauto.bodywork.BYDAutoBodyworkDevice",
        "setting" to "android.hardware.bydauto.setting.BYDAutoSettingDevice",
        "door" to "android.hardware.bydauto.doorlock.BYDAutoDoorLockDevice",
        "energy" to "android.hardware.bydauto.energy.BYDAutoEnergyDevice")

    /** chave → valor. Pode demorar alguns segundos: chamar fora da thread principal. */
    fun coletar(ctx: Context): LinkedHashMap<String, String> {
        val out = LinkedHashMap<String, String>()
        val g = try { Store.grupo(ctx) } catch (_: Throwable) { "" }
        if (g.startsWith("byd")) byd(ctx, g == "byd_google", out)
        carro(ctx, out)
        if (g == "chery" || (try { DesayBus.isDesay() } catch (_: Throwable) { false })) desay(ctx, out)
        settings(ctx, out)
        return out
    }

    private fun byd(ctx: Context, google: Boolean, out: MutableMap<String, String>) {
        if (!google) {
            for ((k, cls) in DEVS_BYD) try {
                val c = Class.forName(cls)
                val d = c.getMethod("getInstance", Context::class.java).invoke(null, BydUnlock.BypassCtx(ctx.applicationContext)) ?: continue
                for (m in c.methods.filter { it.parameterTypes.isEmpty() && (it.name.startsWith("get") || it.name.startsWith("is")) && it.name !in setOf("getClass", "getInstance", "getFeatureList") }) {
                    val v = try { m.invoke(d) } catch (_: Throwable) { null }
                    if (v is Number || v is Boolean || v is String) out["byd.$k.${m.name}"] = v.toString()
                }
                for (m in c.methods.filter { it.parameterTypes.size == 1 && it.parameterTypes[0] == Int::class.javaPrimitiveType && it.name.startsWith("get") && RX_NOME.containsMatchIn(it.name) })
                    for (a in 0..3) { val v = try { m.invoke(d, a) } catch (_: Throwable) { null }; if (v is Number || v is Boolean) out["byd.$k.${m.name}($a)"] = v.toString() }
            } catch (_: Throwable) {}
        } else {
            for (k in listOf("charging", "body", "setting")) {
                val r = try { AdbShell.carCtlShell(ctx, "dump $k").output } catch (_: Throwable) { "" }
                val dentro = r.substringAfter("OK[", "").substringBefore("]")
                for (par in dentro.split(' ')) { val i = par.indexOf('='); if (i > 0) out["byd.$k.get${par.substring(0, i)}"] = par.substring(i + 1) }
            }
            val pc = try { AdbShell.carCtl(ctx, "porta_carga").output } catch (_: Throwable) { "" }
            Regex("cap=([-\\d,x]+)").find(pc)?.groupValues?.get(1)?.split(',')?.forEachIndexed { a, v -> if (v != "x") out["byd.charging.getChargingCapState($a)"] = v }
        }
    }

    /** android.car: todas as propriedades/áreas. Chave car.0xID@área (o nome fica em [nomes]). */
    val nomes = HashMap<String, String>()
    private fun carro(ctx: Context, out: MutableMap<String, String>) {
        val m = Telemetry5.manager(ctx) ?: return
        val lst = try { m.javaClass.getMethod("getPropertyList").invoke(m) as? List<*> } catch (_: Throwable) { null } ?: return
        val ids = try { Class.forName("android.car.VehiclePropertyIds") } catch (_: Throwable) { null }
        val gp = try { m.javaClass.getMethod("getProperty", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType) } catch (_: Throwable) { return }
        for (cfg in lst) {
            cfg ?: continue
            val id = try { cfg.javaClass.getMethod("getPropertyId").invoke(cfg) as Int } catch (_: Throwable) { continue }
            val areas = try { (cfg.javaClass.getMethod("getAreaIds").invoke(cfg) as? IntArray)?.toList() } catch (_: Throwable) { null }?.ifEmpty { listOf(0) } ?: listOf(0)
            val nome = try { ids?.getMethod("toString", Int::class.javaPrimitiveType)?.invoke(null, id) as? String } catch (_: Throwable) { null } ?: "0x" + Integer.toHexString(id)
            for (a in areas.take(8)) {
                val v = try { gp.invoke(m, id, a)?.let { it.javaClass.getMethod("getValue").invoke(it) } } catch (_: Throwable) { null } ?: continue
                val txt = when (v) { is IntArray -> v.joinToString(","); is FloatArray -> v.joinToString(","); is LongArray -> v.joinToString(","); is ByteArray -> v.joinToString(","); is Array<*> -> v.joinToString(","); else -> v.toString() }
                val k = "car.0x%08x@%d".format(id, a)
                out[k] = txt.take(80); nomes[k] = "$nome@$a"
            }
        }
    }

    private fun desay(ctx: Context, out: MutableMap<String, String>) {
        for (mod in listOf(DesayBus.M_CAR_SETTING, DesayBus.M_NEW_ENERGY, DesayBus.M_READONLY, DesayBus.M_VR, DesayBus.M_HVAC))
            for (id in 0 until 300) {
                val v = try { DesayBus.ler(ctx, mod, id) } catch (_: Throwable) { null } ?: continue
                out["desay.$mod.$id"] = v.joinToString(",")
            }
    }

    private fun settings(ctx: Context, out: MutableMap<String, String>) {
        if (try { Store.isChery(ctx) } catch (_: Throwable) { false }) return
        val r = try { AdbShell.run(ctx, "for t in global system secure; do settings list \$t 2>/dev/null | sed \"s/^/\$t./\"; done; echo UBYD_OK", 15000) } catch (_: Throwable) { null } ?: return
        if (!r.output.contains("UBYD_OK")) return
        for (ln in r.output.lines()) { val i = ln.indexOf('='); if (i > 0 && RX_SETTING.containsMatchIn(ln.substring(0, i))) out["set.${ln.substring(0, i)}"] = ln.substring(i + 1).take(80) }
    }

    fun nome(k: String) = nomes[k] ?: k

    /** Lê UMA chave (para usar como sensor do modelo). null = não deu. */
    fun lerChave(ctx: Context, k: String): String? = try { lerChave0(ctx, k) } catch (_: Throwable) { null }

    private fun lerChave0(ctx: Context, k: String): String? {
        return when {
            k.startsWith("car.") -> {
                val m = Telemetry5.manager(ctx) ?: return null
                val id = java.lang.Long.decode(k.substringAfter("car.").substringBefore("@")).toInt()
                val a = k.substringAfter("@").toInt()
                val v = m.javaClass.getMethod("getProperty", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType).invoke(m, id, a)?.let { it.javaClass.getMethod("getValue").invoke(it) }
                when (v) { null -> null; is IntArray -> v.joinToString(","); is FloatArray -> v.joinToString(","); is Array<*> -> v.joinToString(","); else -> v.toString() }
            }
            k.startsWith("desay.") -> { val p = k.split('.'); DesayBus.ler(ctx, p[1].toInt(), p[2].toInt())?.joinToString(",") }
            k.startsWith("byd.") -> {
                val p = k.removePrefix("byd.").split('.', limit = 2); val dev = p[0]; val met = p[1]
                val google = try { Store.isGoogle(ctx) } catch (_: Throwable) { false }
                if (google) {
                    if (met.startsWith("getChargingCapState(")) {
                        val a = met.substringAfter("(").substringBefore(")").toInt()
                        Regex("cap=([-\\d,x]+)").find(AdbShell.carCtl(ctx, "porta_carga").output)?.groupValues?.get(1)?.split(',')?.getOrNull(a)
                    } else {
                        val r = AdbShell.carCtlShell(ctx, "dump $dev").output
                        Regex("(?:^|[\\[ ])" + Regex.escape(met.removePrefix("get")) + "=([^ \\]]+)").find(r)?.groupValues?.get(1)
                    }
                } else {
                    val c = Class.forName(DEVS_BYD[dev] ?: return null)
                    val d = c.getMethod("getInstance", Context::class.java).invoke(null, BydUnlock.BypassCtx(ctx.applicationContext))
                    if (met.contains("(")) { val a = met.substringAfter("(").substringBefore(")").toInt(); c.getMethod(met.substringBefore("("), Int::class.javaPrimitiveType).invoke(d, a)?.toString() }
                    else c.getMethod(met).invoke(d)?.toString()
                }
            }
            k.startsWith("set.") -> { val p = k.removePrefix("set.").split('.', limit = 2); AdbShell.run(ctx, "settings get ${p[0]} ${p[1]}", 8000).output.trim().lines().firstOrNull() }
            else -> null
        }
    }

    /** Relatório por NOME (vai no diagnóstico completo de todo carro). */
    fun porNome(ctx: Context): String {
        val tudo = coletar(ctx)
        val sb = StringBuilder("Sinais lidos neste carro: ${tudo.size}\n")
        val achados = tudo.filter { (k, _) -> RX_NOME.containsMatchIn(k) || RX_NOME.containsMatchIn(nome(k)) }
        if (achados.isEmpty()) sb.append("Nenhum sinal com nome de tampa/porta de carga. Use a varredura por DIFERENÇA (menu oculto › Porta de carregamento).\n")
        else { sb.append("Parecem tampa/porta de carga:\n"); achados.entries.take(40).forEach { sb.append("  • ${nome(it.key)} = ${it.value}\n") } }
        return sb.toString()
    }

    /** Diferença entre tampa fechada (2 leituras) e aberta. Candidatos: muda fechada→aberta e não muda sozinho. */
    fun diferenca(f1: Map<String, String>, f2: Map<String, String>, ab: Map<String, String>): List<Triple<String, String, String>> =
        ab.mapNotNull { (k, va) ->
            val a = f1[k] ?: return@mapNotNull null
            if (f2[k] != a || a == va) null else Triple(k, a, va)
        }.sortedByDescending { if (RX_NOME.containsMatchIn(it.first) || RX_NOME.containsMatchIn(nome(it.first))) 1 else 0 }

    fun sensorJson(k: String, fechada: String, aberta: String): JSONObject = JSONObject().put("chave", k).put("nome", nome(k)).put("fechada", fechada).put("aberta", aberta)
}
