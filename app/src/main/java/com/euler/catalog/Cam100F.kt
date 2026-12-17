package com.euler.catalog

import android.os.IBinder
import android.view.Surface
import java.lang.reflect.Proxy

/**
 * v241 — câmeras dos BYD Google (plataforma 100F: Atto 2, Song Pro Flex, Dolphin GS Google…), do jeito
 * que o Connect Pulse faz e que comprovadamente funciona no Atto 2:
 *  1) pergunta ao serviço "bydcameramanager" QUEM está usando a câmera — se for o carro (ré, 360), não disputa;
 *  2) registra o aviso de "ceder" (AVMCamera.IEventCallback): quando o carro pede a câmera de volta
 *     (eventos 8, 1002 ou -10086), a gente solta na hora — nunca trava a ré nem a 360 da tela;
 *  3) liga a imagem por addPreviewSurface(Surface, alvo) quando addTexture não existe;
 *  4) só dá startPreview se a câmera ainda NÃO estiver em preview.
 */
object Cam100F {
    @Volatile var ultimoEvento = ""; private set
    private val NOSSOS = setOf("com.euler.catalog", "")

    /** Pacote que está com a câmera agora (null = não deu para perguntar). */
    fun usuarioAtual(): String? = try {
        val sm = Class.forName("android.os.ServiceManager")
        val b = sm.getMethod("getService", String::class.java).invoke(null, "bydcameramanager") as? IBinder
        if (b == null) null else {
            val stub = BydCam.klass("android.hardware.IBYDCameraService\$Stub") ?: Class.forName("android.hardware.IBYDCameraService\$Stub")
            val itf = stub.getMethod("asInterface", IBinder::class.java).invoke(null, b)
            val r = itf?.javaClass?.methods?.firstOrNull { it.name == "getCurrentCameraUser" && it.parameterTypes.isEmpty() }?.invoke(itf)
            when (r) {
                null -> ""
                is String -> r
                else -> (r.javaClass.methods.firstOrNull { it.name == "getPackageName" && it.parameterTypes.isEmpty() }?.invoke(r) as? String) ?: r.toString()
            }
        }
    } catch (_: Throwable) { null }

    /** true se o CARRO (outro app) está usando a câmera agora. */
    fun carroUsando(): Boolean {
        val u = usuarioAtual()?.trim() ?: return false
        return u.isNotEmpty() && u != "null" && u !in NOSSOS
    }

    /** Registra o aviso de "devolva a câmera". [aoCeder] roda quando o carro pedir. true se registrou. */
    fun registrarCeder(obj: Any, aoCeder: (String) -> Unit): Boolean = try {
        val cls = obj.javaClass
        val itf = (cls.classes + cls.declaredClasses).firstOrNull { it.isInterface && it.simpleName == "IEventCallback" }
        val set = if (itf == null) null else (cls.methods + cls.declaredMethods).firstOrNull { it.name == "setEventCallback" && it.parameterTypes.size == 1 && it.parameterTypes[0] == itf }
        if (itf == null || set == null) false else {
            set.isAccessible = true
            val px = Proxy.newProxyInstance(itf.classLoader, arrayOf(itf)) { self, m, a ->
                when (m.name) {
                    "equals" -> self === a?.getOrNull(0)
                    "hashCode" -> System.identityHashCode(self)
                    "toString" -> "UpgradeLabCeder"
                    else -> {
                        val ev = (a?.getOrNull(1) as? Int) ?: (a?.getOrNull(0) as? Int)
                        ultimoEvento = "${m.name}(${a?.joinToString { it?.toString() ?: "null" } ?: ""})"
                        if (m.name.startsWith("on") && ev != null && (ev == 8 || ev == 1002 || ev == -10086)) {
                            try { aoCeder("evento $ev") } catch (_: Throwable) {}
                        }
                        when (m.returnType) {
                            java.lang.Boolean.TYPE -> false
                            Integer.TYPE -> 0
                            java.lang.Long.TYPE -> 0L
                            else -> null
                        }
                    }
                }
            }
            set.invoke(obj, px)
            true
        }
    } catch (_: Throwable) { false }

    /** Liga a imagem numa Surface: addPreviewSurface(Surface, alvo) ou addPreviewSurface(Surface). */
    fun ligarSurface(obj: Any, surface: Surface, alvo: Int = 0): Boolean {
        val cls = obj.javaClass
        val ms = (cls.methods + cls.declaredMethods).filter { it.name == "addPreviewSurface" || it.name == "setPreviewSurface" }
        ms.firstOrNull { it.parameterTypes.size == 2 && it.parameterTypes[0] == Surface::class.java && it.parameterTypes[1] == Integer.TYPE }?.let {
            it.isAccessible = true
            return try { it.invoke(obj, surface, alvo) != false } catch (_: Throwable) { false }
        }
        ms.firstOrNull { it.parameterTypes.size == 1 && it.parameterTypes[0] == Surface::class.java }?.let {
            it.isAccessible = true
            return try { it.invoke(obj, surface) != false } catch (_: Throwable) { false }
        }
        return false
    }

    /** A câmera já está em preview (ex.: o carro abriu a 360)? null = não sabe. */
    fun emPreview(obj: Any): Boolean? = try {
        obj.javaClass.methods.firstOrNull { it.name == "isPreview" && it.parameterTypes.isEmpty() }?.invoke(obj) as? Boolean
    } catch (_: Throwable) { null }

    fun soltarSurface(obj: Any, surface: Surface) {
        try {
            val m = (obj.javaClass.methods).firstOrNull { (it.name == "removePreviewSurface" || it.name == "rmPreviewSurface") && it.parameterTypes.isNotEmpty() && it.parameterTypes[0] == Surface::class.java }
            if (m != null) { if (m.parameterTypes.size == 2) m.invoke(obj, surface, 0) else m.invoke(obj, surface) }
        } catch (_: Throwable) {}
    }
}
