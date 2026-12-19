package com.euler.catalog

import android.content.Context
import android.graphics.SurfaceTexture
import android.view.Surface
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * v246 — abre UMA fonte de câmera direto numa SurfaceTexture (a de um TextureView na tela), para o aviso de
 * tampa aberta e para a tela de registrar as referências. Independe do ao vivo/gravação.
 *
 * Fontes (o técnico escolhe na calibração a que mostra a tampa):
 *  • "avm:<tag>" — câmera da BYD (DiLink3/DiLink5): tags do BmmCameraInfo (pano_h = faixa das 4 câmeras, rvs, front…)
 *  • "avm:id:<n>" — id cru da BYD
 *  • "c2:<id>"   — Camera2 padrão do Android (Chery/DesaySV e outros)
 * Numa faixa de 4 câmeras o "seg" (1..4) escolhe o pedaço; quem recorta é a tela (TextureView.setTransform).
 */
class TampaCam private constructor(
    val fonte: String, val w: Int, val h: Int,
    private val fechar: () -> Unit
) {
    fun close() { try { fechar() } catch (_: Throwable) {} }

    companion object {
        private fun bydClass(n: String): Class<*>? = try { BydCam.klass(n) ?: Class.forName(n) } catch (_: Throwable) { null }

        private fun cameraId(tag: String): Int {
            if (tag.startsWith("id:")) return tag.substring(3).toIntOrNull() ?: -1
            val info = bydClass("android.hardware.BmmCameraInfo") ?: return -1
            return try { info.getMethod("getCameraId", String::class.java).invoke(null, tag) as? Int ?: -1 } catch (_: Throwable) { -1 }
        }

        /** Fontes que este carro tem, com um nome para a tela. */
        fun fontes(ctx: Context): List<Pair<String, String>> {
            val out = ArrayList<Pair<String, String>>()
            if (bydClass("android.hardware.AVMCamera") != null) {
                for (t in listOf("pano_h", "pano_l", "byd_apa", "apa", "front", "left", "right", "rear", "rvs", "rf"))
                    if (cameraId(t) >= 0) out += "avm:$t" to (if (t.startsWith("pano") || t.endsWith("apa")) "360 · faixa ($t)" else "BYD $t")
                if (out.isEmpty()) for (i in 0..3) out += "avm:id:$i" to "BYD câmera $i"
            }
            try {
                val cm = ctx.getSystemService(Context.CAMERA_SERVICE) as android.hardware.camera2.CameraManager
                for (id in cm.cameraIdList) out += "c2:$id" to "Câmera $id"
            } catch (_: Throwable) {}
            return out
        }

        /** É faixa de várias câmeras lado a lado? (largura > 2,5× a altura) */
        fun ehFaixa(w: Int, h: Int) = h > 0 && w.toFloat() / h > 2.5f

        /** Abre [fonte] na [st]. Chamar fora da thread principal. Lança erro com o motivo em português. */
        fun abrir(ctx: Context, fonte: String, st: SurfaceTexture): TampaCam =
            if (fonte.startsWith("c2:")) abrirC2(ctx, fonte.removePrefix("c2:"), st, fonte) else abrirAvm(ctx, fonte.removePrefix("avm:"), st, fonte)

        private fun abrirAvm(ctx: Context, tag: String, st: SurfaceTexture, fonte: String): TampaCam {
            val cls = bydClass("android.hardware.AVMCamera") ?: throw IllegalStateException("este carro não tem a câmera da BYD")
            val id = cameraId(tag); if (id < 0) throw IllegalStateException("o carro não tem a câmera '$tag'")
            val google = try { Store.isGoogle(ctx) } catch (_: Throwable) { false }
            if (google && Cam100F.carroUsando()) throw IllegalStateException("a câmera está com o carro agora")
            val obj = AvmOpen.abrir(cls, id, ctx) ?: throw IllegalStateException("não abriu a câmera $tag")
            fun m(n: String, a: Int) = (cls.methods + cls.declaredMethods).firstOrNull { it.name == n && it.parameterTypes.size == a }?.also { it.isAccessible = true }
            var surf: Surface? = null
            var iniciou = true
            val fechar = {
                surf?.let { Cam100F.soltarSurface(obj, it); try { it.release() } catch (_: Throwable) {} }
                for (n in if (iniciou) listOf("stopPreview", "close") else listOf("close")) try { m(n, 0)?.invoke(obj) } catch (_: Throwable) {}
            }
            try {
                if (google) Cam100F.registrarCeder(obj) { _ -> fechar() }
                try { m("setCameraFps", 1)?.invoke(obj, 25) } catch (_: Throwable) {}
                var w = try { m("getPreviewWidth", 0)?.invoke(obj) as? Int ?: 0 } catch (_: Throwable) { 0 }
                var h = try { m("getPreviewHeight", 0)?.invoke(obj) as? Int ?: 0 } catch (_: Throwable) { 0 }
                if (w <= 0 || h <= 0) {
                    if (tag.startsWith("pano") || tag.endsWith("apa")) { w = 5120; h = 960 } else { w = 1280; h = 720 }
                    try { m("setPreviewSize", 2)?.invoke(obj, w, h) } catch (_: Throwable) {}
                }
                st.setDefaultBufferSize(w, h)
                var ok = false
                for (n in listOf("addTexture", "setTexture")) {
                    val mm = (cls.methods + cls.declaredMethods).firstOrNull { it.name == n && it.parameterTypes.size == 2 && it.parameterTypes[0] == SurfaceTexture::class.java } ?: continue
                    mm.isAccessible = true
                    try { if (mm.invoke(obj, st, 0) != false) ok = true } catch (_: Throwable) {}
                }
                if (!ok) { val s = Surface(st); if (Cam100F.ligarSurface(obj, s, 0)) { ok = true; surf = s } else try { s.release() } catch (_: Throwable) {} }
                if (!ok) throw IllegalStateException("não liguei a imagem da câmera $tag")
                if (google && Cam100F.emPreview(obj) == true) iniciou = false
                else if (m("startPreview", 0)?.invoke(obj) == false) throw IllegalStateException("a câmera $tag não começou")
                return TampaCam(fonte, w, h, fechar)
            } catch (t: Throwable) { fechar(); throw t }
        }

        @android.annotation.SuppressLint("MissingPermission")
        private fun abrirC2(ctx: Context, id: String, st: SurfaceTexture, fonte: String): TampaCam {
            val cm = ctx.getSystemService(Context.CAMERA_SERVICE) as android.hardware.camera2.CameraManager
            val map = cm.getCameraCharacteristics(id).get(android.hardware.camera2.CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            val sizes = map?.getOutputSizes(SurfaceTexture::class.java)?.toList() ?: emptyList()
            val pick = sizes.filter { it.width <= 1280 }.maxByOrNull { it.width * it.height } ?: sizes.minByOrNull { it.width * it.height } ?: android.util.Size(1280, 720)
            st.setDefaultBufferSize(pick.width, pick.height)
            val surf = Surface(st)
            val th = android.os.HandlerThread("tampa-c2").also { it.start() }
            val hd = android.os.Handler(th.looper)
            val latch = CountDownLatch(1)
            var dev: android.hardware.camera2.CameraDevice? = null
            var sess: android.hardware.camera2.CameraCaptureSession? = null
            var erro: String? = null
            cm.openCamera(id, object : android.hardware.camera2.CameraDevice.StateCallback() {
                override fun onOpened(d: android.hardware.camera2.CameraDevice) {
                    dev = d
                    try {
                        @Suppress("DEPRECATION")
                        d.createCaptureSession(listOf(surf), object : android.hardware.camera2.CameraCaptureSession.StateCallback() {
                            override fun onConfigured(s: android.hardware.camera2.CameraCaptureSession) {
                                try {
                                    val rb = d.createCaptureRequest(android.hardware.camera2.CameraDevice.TEMPLATE_PREVIEW); rb.addTarget(surf)
                                    s.setRepeatingRequest(rb.build(), null, hd); sess = s
                                } catch (t: Throwable) { erro = t.message }
                                latch.countDown()
                            }
                            override fun onConfigureFailed(s: android.hardware.camera2.CameraCaptureSession) { erro = "sessão recusada"; latch.countDown() }
                        }, hd)
                    } catch (t: Throwable) { erro = t.message; latch.countDown() }
                }
                override fun onDisconnected(d: android.hardware.camera2.CameraDevice) { try { d.close() } catch (_: Throwable) {}; latch.countDown() }
                override fun onError(d: android.hardware.camera2.CameraDevice, e: Int) { erro = "erro $e"; try { d.close() } catch (_: Throwable) {}; latch.countDown() }
            }, hd)
            latch.await(6, TimeUnit.SECONDS)
            val fechar = {
                try { sess?.close() } catch (_: Throwable) {}
                try { dev?.close() } catch (_: Throwable) {}
                try { surf.release() } catch (_: Throwable) {}
                try { th.quitSafely() } catch (_: Throwable) {}
                Unit
            }
            if (sess == null) { fechar(); throw IllegalStateException("não abri a câmera $id: ${erro ?: "sem resposta"}") }
            return TampaCam(fonte, pick.width, pick.height, fechar)
        }
    }
}
