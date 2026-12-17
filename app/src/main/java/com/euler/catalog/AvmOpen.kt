package com.euler.catalog

import android.content.Context
import java.lang.reflect.Modifier

/**
 * Abertura da AVMCamera da BYD, tentando TODAS as fábricas conhecidas em cada base.
 *
 * Por que: no DiLink3 a câmera abre com `new AVMCamera(int)` + `open()`. No DiLink5 (Google) esse
 * construtor NÃO existe, e `open(int)` estático sozinho volta null. Mas a classe do DiLink5 expõe
 * outras fábricas ESTÁTICAS que a gente não tentava — `getLocalCamera(int)`, `open(int,int)`,
 * `open(int,WatermarkRender)` — e uma delas costuma ser a que abre. Esta escada tenta todas e devolve
 * o primeiro objeto AVMCamera válido, ou null.
 */
object AvmOpen {
    private val I = Int::class.javaPrimitiveType!!

    private fun estatico(cls: Class<*>, nome: String, tipos: Array<Class<*>>): java.lang.reflect.Method? =
        (cls.methods + cls.declaredMethods).firstOrNull {
            it.name == nome && Modifier.isStatic(it.modifiers) &&
            it.parameterTypes.size == tipos.size &&
            it.parameterTypes.indices.all { i -> it.parameterTypes[i] == tipos[i] }
        }?.also { it.isAccessible = true }

    /** Abre a câmera [id]. [log] recebe qual fábrica funcionou (ou os erros), p/ diagnóstico. */
    fun abrir(cls: Class<*>, id: Int, ctx: Context?, log: ((String) -> Unit)? = null): Any? {
        fun usavel(o: Any?) = o != null && o !is Boolean && cls.isInstance(o)

        // v241: Google 100F (Atto 2, Song Pro Flex…) — o jeito do Connect Pulse: new AVMCamera(id, 0) + open().
        // Vem PRIMEIRO no Google; antes ele caía em fábricas que devolviam um objeto que não abria.
        if (ctx != null && (try { Store.isGoogle(ctx) } catch (_: Throwable) { false })) {
            try {
                val c = cls.getDeclaredConstructor(I, I); c.isAccessible = true
                val o = c.newInstance(id, 0)
                val op = (cls.methods + cls.declaredMethods).firstOrNull { it.name == "open" && !Modifier.isStatic(it.modifiers) && it.parameterTypes.isEmpty() }?.also { it.isAccessible = true }
                val r = op?.invoke(o)
                if (op != null && r != false) { log?.invoke("100F: AVMCamera($id,0) + open(): ok"); return o }
                log?.invoke("100F: AVMCamera($id,0) + open() = $r")
                try { (cls.methods.firstOrNull { it.name == "close" && it.parameterTypes.isEmpty() })?.invoke(o) } catch (_: Throwable) {}
            } catch (_: NoSuchMethodException) {
            } catch (t: Throwable) { log?.invoke("100F: ${(t.cause ?: t).javaClass.simpleName}: ${(t.cause ?: t).message?.take(80)}") }
        }

        // 1) Fábricas estáticas de 1 argumento (int): open(int), getLocalCamera(int).
        for (nome in listOf("open", "getLocalCamera")) {
            val m = estatico(cls, nome, arrayOf(I)) ?: continue
            val o = try { m.invoke(null, id) } catch (t: Throwable) { log?.invoke("$nome($id) estático: ${t.cause?.javaClass?.simpleName ?: t.javaClass.simpleName}"); null }
            if (usavel(o)) { log?.invoke("$nome($id) estático: ok"); return o }
        }
        // 2) open(int,int) estático (id, modo=0).
        estatico(cls, "open", arrayOf(I, I))?.let { m ->
            val o = try { m.invoke(null, id, 0) } catch (_: Throwable) { null }
            if (usavel(o)) { log?.invoke("open($id,0) estático: ok"); return o }
        }
        // 3) open(int, <ref>[, int]) estático — ex.: open(int, WatermarkRender), open(int, WatermarkRender, int).
        //    Passa null no objeto e 0 nos ints extras.
        for (m in cls.methods) {
            if (m.name != "open" || !Modifier.isStatic(m.modifiers)) continue
            val pt = m.parameterTypes
            if (pt.size < 2 || pt[0] != I || pt[1].isPrimitive) continue
            m.isAccessible = true
            val args = arrayOfNulls<Any?>(pt.size); args[0] = id
            for (i in 2 until pt.size) if (pt[i].isPrimitive) args[i] = 0
            val o = try { m.invoke(null, *args) } catch (_: Throwable) { null }
            if (usavel(o)) { log?.invoke("open(${pt.joinToString(",") { it.simpleName }}) estático: ok"); return o }
        }
        // 4) Construtor + open() de instância (caminho DiLink3).
        val obj = construir(cls, id, ctx)
        if (obj == null) { log?.invoke("nenhum construtor conhecido"); return null }
        fun instancia(nome: String, tipos: Array<Class<*>>, args: Array<Any?>): Any? =
            (cls.methods + cls.declaredMethods).firstOrNull {
                it.name == nome && !Modifier.isStatic(it.modifiers) &&
                it.parameterTypes.size == tipos.size && it.parameterTypes.indices.all { i -> it.parameterTypes[i] == tipos[i] }
            }?.also { it.isAccessible = true }?.let { try { it.invoke(obj, *args) } catch (_: Throwable) { null } }
        val abriu = instancia("open", arrayOf(I), arrayOf(id)) ?: instancia("open", arrayOf(), arrayOf())
        if (abriu == false) { log?.invoke("construtor + open() = false (ocupada/ id inválido)"); return null }
        log?.invoke("construtor + open(): ok")
        return obj
    }

    /** Tenta os construtores conhecidos (int; vazio; int,int; Context; Context,int) e, por fim, qualquer um. */
    private fun construir(cls: Class<*>, id: Int, ctx: Context?): Any? {
        val conhecidas: List<Pair<Array<Class<*>>, Array<Any?>>> = buildList {
            add(arrayOf<Class<*>>(I) to arrayOf<Any?>(id))
            add(arrayOf<Class<*>>() to arrayOf<Any?>())
            add(arrayOf<Class<*>>(I, I) to arrayOf<Any?>(id, 0))
            if (ctx != null) {
                add(arrayOf<Class<*>>(Context::class.java) to arrayOf<Any?>(ctx))
                add(arrayOf<Class<*>>(Context::class.java, I) to arrayOf<Any?>(ctx, id))
            }
        }
        for ((tipos, args) in conhecidas) {
            try { val c = cls.getDeclaredConstructor(*tipos); c.isAccessible = true; return c.newInstance(*args) }
            catch (_: NoSuchMethodException) {} catch (_: Throwable) {}
        }
        for (c in cls.declaredConstructors.sortedBy { it.parameterTypes.size }) {
            try {
                c.isAccessible = true
                var ok = true
                val args = c.parameterTypes.map { t ->
                    when {
                        t == I || t == Integer::class.java -> id
                        t == Long::class.javaPrimitiveType || t == java.lang.Long::class.java -> id.toLong()
                        t == Boolean::class.javaPrimitiveType || t == java.lang.Boolean::class.java -> false
                        t == Context::class.java -> ctx
                        !t.isPrimitive -> null
                        else -> { ok = false; null }
                    }
                }.toTypedArray()
                if (!ok) continue
                return c.newInstance(*args)
            } catch (_: Throwable) {}
        }
        return null
    }
}
