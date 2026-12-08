package com.euler.catalog

import java.io.File

/**
 * Carregador ÚNICO das classes da câmera BYD (bmmcamera.jar: AVMCamera, BmmCameraInfo…).
 *
 * Por que existe:
 *  - Em bases DiLink3/DiLink5 (ex.: Dolphin GS) as classes já estão visíveis ao app e
 *    `Class.forName` resolve direto — a libbmmcamera_jni.so vem no mesmo ClassLoader.
 *  - Em FissionCluster (ex.: Dolphin Mini GL) a classe NÃO está no classpath do app;
 *    é preciso carregar o /system/framework/bmmcamera.jar à mão.
 *
 * ARMADILHA (a causa do "câmera não abre" + gravação de 0 byte no Mini GL):
 *  uma mesma biblioteca nativa (libbmmcamera_jni.so) só pode ser aberta por UM
 *  ClassLoader por processo. Se cada chamada criar um PathClassLoader novo — ou se um
 *  ponto usa addDexPath no loader do app e outro usa um PathClassLoader dedicado — a 2ª
 *  tentativa estoura:
 *      UnsatisfiedLinkError: ... libbmmcamera_jni.so already opened by ClassLoader ...
 *  e aí NENHUMA câmera abre (nem ao vivo, nem na gravação).
 *
 * Solução: um só ClassLoader, criado uma única vez e reaproveitado por todos
 * (LiveCam, RecCam, CameraTestActivity), com cache das classes. Nunca usar addDexPath.
 */
object BydCam {
    @Volatile private var shared: ClassLoader? = null
    private val cache = HashMap<String, Class<*>?>()

    /** Resolve uma classe da BYD de forma consistente em todo o app. Retorna null se o carro não tiver. */
    @Synchronized
    fun klass(name: String): Class<*>? {
        if (cache.containsKey(name)) return cache[name]
        var c: Class<*>? = null
        // 1) Já visível ao app (DiLink/GS): usa direto — a .so pertence ao mesmo loader.
        try { c = Class.forName(name) } catch (_: Throwable) {}
        // 2) Framework isolado (FissionCluster/Mini GL): UM PathClassLoader dedicado,
        //    criado uma vez e reaproveitado — a .so é aberta por um loader só.
        if (c == null) {
            val l = shared ?: run {
                val jar = File("/system/framework/bmmcamera.jar")
                if (jar.exists())
                    dalvik.system.PathClassLoader(jar.absolutePath, BydCam::class.java.classLoader).also { shared = it }
                else null
            }
            if (l != null) try { c = Class.forName(name, true, l) } catch (_: Throwable) {}
        }
        cache[name] = c
        return c
    }
}
