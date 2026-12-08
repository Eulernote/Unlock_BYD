package com.euler.catalog

import android.content.Context

/**
 * v186 — SONDA DO SERVIÇO DE AR NOVO DA BYD (com.byd.ac / serviço "byd_airconditioning").
 *
 * Nos DiLink novos (ex.: Denza B5) o BYDAutoAcDevice nega o app (BYDAUTO_AC_GET/SET são de assinatura),
 * mas existe um serviço de ar separado, com a biblioteca com.byd.ac.jar no sistema
 * (BydAcManager → AcAirConditionerManager.getBydAutoAcValue / setBydAutoAcValue(PropertyValue)).
 * Esta sonda descobre como abrir esse serviço e, se pedido, tenta ligar/desligar o ar por ele.
 * Roda tanto no app quanto no shell (CarCtl "bydac"). Nunca lança exceção para fora.
 *
 * ligar: null = só ler · true = tentar ligar · false = tentar desligar
 */
object BydAcProbe {
    private val JARS = listOf("/system/framework/com.byd.ac.jar", "/system_ext/framework/com.byd.ac.jar",
        "/product/framework/com.byd.ac.jar", "/vendor/framework/com.byd.ac.jar")

    private fun classe(nome: String, cl: ClassLoader?): Class<*>? =
        try { if (cl != null) Class.forName(nome, true, cl) else Class.forName(nome) } catch (_: Throwable) { null }

    private fun err(t: Throwable): String { val c = (t as? java.lang.reflect.InvocationTargetException)?.targetException ?: t.cause ?: t; return "${c.javaClass.simpleName}: ${c.message?.take(120)}" }

    fun probe(ctx: Context, ligar: Boolean?): String {
        val out = StringBuilder()
        try {
            // 1) carregar as classes (do classpath do processo ou direto do jar do sistema)
            var cl: ClassLoader? = null
            var mgrCls = classe("com.byd.ac.BydAcManager", null)
            if (mgrCls == null) {
                val jar = JARS.firstOrNull { java.io.File(it).exists() }
                if (jar == null) return "ERRO com.byd.ac.jar não encontrado"
                cl = dalvik.system.PathClassLoader(jar, BydAcProbe::class.java.classLoader)
                mgrCls = classe("com.byd.ac.BydAcManager", cl) ?: return "ERRO classe BydAcManager não carregou de $jar"
                out.append("jar=$jar ")
            } else out.append("classe no processo ")

            // 2) instância do BydAcManager
            var mgr: Any? = null
            for (m in mgrCls.methods.filter { java.lang.reflect.Modifier.isStatic(it.modifiers) && mgrCls.isAssignableFrom(it.returnType) }) {
                mgr = try { when (m.parameterTypes.size) { 0 -> m.invoke(null); 1 -> if (m.parameterTypes[0] == Context::class.java) m.invoke(null, ctx) else null; else -> null } } catch (t: Throwable) { out.append("${m.name}:${err(t)} "); null }
                if (mgr != null) { out.append("instância=${m.name} "); break }
            }
            if (mgr == null) for (k in mgrCls.declaredConstructors) {
                mgr = try { k.isAccessible = true; when { k.parameterTypes.isEmpty() -> k.newInstance(); k.parameterTypes.size == 1 && k.parameterTypes[0] == Context::class.java -> k.newInstance(ctx); else -> null } } catch (t: Throwable) { out.append("construtor:${err(t)} "); null }
                if (mgr != null) { out.append("instância=construtor "); break }
            }
            if (mgr == null) return out.append("ERRO não consegui instanciar o BydAcManager").toString()
            try { out.append("tipo=" + mgrCls.getMethod("getDeviceType").invoke(mgr) + " ") } catch (_: Throwable) {}
            try { out.append("modelo=" + mgrCls.getMethod("getCarModeId").invoke(mgr) + " ") } catch (_: Throwable) {}

            // 3) gerente do ar-condicionado
            val acCls = classe("com.byd.ac.manager.AcAirConditionerManager", cl ?: mgrCls.classLoader)
            var ac: Any? = null
            val nomes = LinkedHashSet<String>()
            for (cn in listOf("com.byd.ac.BydAcFeatures", "com.byd.ac.ServiceState", "com.byd.ac.BydAcManager")) {
                val c = classe(cn, cl ?: mgrCls.classLoader) ?: continue
                for (f in c.fields) if (f.type == String::class.java && java.lang.reflect.Modifier.isStatic(f.modifiers)) try { nomes += f.get(null) as String } catch (_: Throwable) {}
            }
            nomes += listOf("AcAirConditionerManager", "air_conditioner", "airconditioner", "ac", "AC", "ac_air_conditioner")
            val getSm = try { mgrCls.getMethod("getServiceManager", String::class.java) } catch (_: Throwable) { null }
            if (getSm != null) for (n in nomes) {
                val r = try { getSm.invoke(mgr, n) } catch (_: Throwable) { null }
                if (r != null && (acCls == null || acCls.isInstance(r))) { ac = r; out.append("gerente='$n' "); break }
            }
            if (ac == null && acCls != null) {
                for (m in acCls.methods.filter { java.lang.reflect.Modifier.isStatic(it.modifiers) && acCls.isAssignableFrom(it.returnType) }) {
                    ac = try { if (m.parameterTypes.isEmpty()) m.invoke(null) else if (m.parameterTypes.size == 1 && m.parameterTypes[0] == Context::class.java) m.invoke(null, ctx) else null } catch (_: Throwable) { null }
                    if (ac != null) { out.append("gerente=${m.name} "); break }
                }
            }
            if (ac == null) return out.append("ERRO gerente do ar não abriu (nomes testados: ${nomes.take(12).joinToString()})").toString()

            // 4) leituras: tipo, estados e os PropertyIds de ligar/temperatura/vento
            for (m in listOf("getAcType", "getAreaType", "getFaultNumber", "getMinWindLevel", "getTempUnitType"))
                try { out.append(m.removePrefix("get") + "=" + ac.javaClass.getMethod(m).invoke(ac) + " ") } catch (t: Throwable) { out.append(m.removePrefix("get") + ":" + err(t).take(60) + " ") }
            val ids = LinkedHashMap<String, Int>()
            classe("com.byd.ac.PropertyIds", cl ?: mgrCls.classLoader)?.fields?.forEach { f ->
                if (f.type == Int::class.javaPrimitiveType && Regex("(?i)power|switch|start|on_?off|temp|wind|blow|ac_?on").containsMatchIn(f.name)) try { ids[f.name] = f.getInt(null) } catch (_: Throwable) {}
            }
            out.append("\nPropertyIds(${ids.size}): " + ids.entries.take(40).joinToString(" ") { "${it.key}=${it.value}" })
            val getV = ac.javaClass.methods.firstOrNull { it.name == "getBydAutoAcValue" && it.parameterTypes.size == 2 }
            val getS = ac.javaClass.methods.firstOrNull { it.name == "getSwitchStatus" && it.parameterTypes.size == 2 }
            out.append("\nleituras:")
            for ((n, id) in ids.entries.take(16)) {
                val v1 = try { getV?.invoke(ac, id, 0) } catch (t: Throwable) { "x:" + err(t).take(50) }
                val v2 = try { getS?.invoke(ac, id, 0) } catch (t: Throwable) { "x:" + err(t).take(50) }
                out.append(" $n=$v1/$v2")
            }

            // 5) ação (opcional): setBydAutoAcValue(PropertyValue) com o id de liga/desliga
            if (ligar != null) {
                val pvCls = classe("com.byd.ac.PropertyValue", cl ?: mgrCls.classLoader) ?: return out.append("\nERRO sem PropertyValue").toString()
                val set = ac.javaClass.methods.firstOrNull { it.name == "setBydAutoAcValue" && it.parameterTypes.size == 1 } ?: return out.append("\nERRO sem setBydAutoAcValue").toString()
                val alvo = ids.entries.firstOrNull { Regex("(?i)^(ac_?)?(power|switch|start|on_?off)").containsMatchIn(it.key) }
                    ?: ids.entries.firstOrNull { Regex("(?i)power|switch|start|on_?off").containsMatchIn(it.key) }
                    ?: return out.append("\nERRO nenhum PropertyId de liga/desliga").toString()
                val valor = if (ligar) 1 else 0
                out.append("\nconstrutores PropertyValue: " + pvCls.constructors.joinToString(" | ") { k -> k.parameterTypes.joinToString(",") { it.simpleName } })
                var res = "nenhum construtor serviu"
                for (k in pvCls.constructors.sortedBy { it.parameterTypes.size }) {
                    val p = k.parameterTypes
                    val args: Array<Any>? = when {
                        p.size == 2 && p.all { it == Int::class.javaPrimitiveType } -> arrayOf(alvo.value, valor)
                        p.size == 3 && p.all { it == Int::class.javaPrimitiveType } -> arrayOf(alvo.value, 0, valor)
                        p.size == 3 && p[0] == Int::class.javaPrimitiveType && p[1] == Int::class.javaPrimitiveType && p[2] == Any::class.java -> arrayOf(alvo.value, 0, valor)
                        p.size == 2 && p[0] == Int::class.javaPrimitiveType && p[1] == Any::class.java -> arrayOf(alvo.value, valor)
                        else -> null
                    }
                    if (args == null) continue
                    res = try { "set(${alvo.key}=${alvo.value}, ${p.joinToString(",") { it.simpleName }})=" + set.invoke(ac, k.newInstance(*args)) } catch (t: Throwable) { "set ${p.size} args: ${err(t)}" }
                    if (!res.contains("Exception") && !res.contains("Error")) break
                }
                out.append("\nAÇÃO ${if (ligar) "ligar" else "desligar"}: $res")
                try { Thread.sleep(1200) } catch (_: Throwable) {}
                out.append(" · depois: " + (try { getV?.invoke(ac, alvo.value, 0) } catch (t: Throwable) { err(t).take(60) }))
            }
        } catch (t: Throwable) { out.append(" ERRO ${err(t)}") }
        return out.toString()
    }
}
