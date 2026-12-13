package com.euler.catalog

import android.os.IBinder
import android.os.Parcel
import android.view.Surface
import java.nio.charset.StandardCharsets

/**
 * Câmera do Geely via serviço de render do sistema **bdstar.render.engine**.
 * Mesmo mecanismo dos apps centinela (com.bilang042.aureseyes) e DualDashcam (br.com.central.dualdashcam):
 * pega o binder pelo ServiceManager, extrai o SurfaceProducer da Surface (hack de Parcel, offset ~12)
 * e manda numa transação (code=2) o previewType + cameraId. A câmera passa a desenhar na Surface.
 *
 * previewType: "avm" | "rvc" | "dvr"      cameraId: "avm" | "left" | "right" | "rvc"
 * É o caminho para MOSTRAR (SurfaceView) e, depois, GRAVAR (input surface do MediaCodec) no Geely.
 */
object BdstarEvs {
    private const val SERVICE = "bdstar.render.engine"
    private const val TRANSACTION_SET_PREVIEW_PARAM = 2

    fun isAvailable(): Boolean = try {
        val b = getService(SERVICE); b != null && b.isBinderAlive
    } catch (_: Throwable) { false }

    /** Anexa a câmera (cameraId) a uma Surface com o previewType dado. true se a transação passou. */
    fun attach(surface: Surface?, previewType: String, cameraId: String): Boolean {
        if (surface == null || !surface.isValid) return false
        val b = getService(SERVICE) ?: return false
        val producer = readSurfaceProducer(surface) ?: return false
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(SERVICE)
            data.writeStrongBinder(producer)
            writeCString(data, previewType)
            writeCString(data, cameraId)
            b.transact(TRANSACTION_SET_PREVIEW_PARAM, data, reply, 0)
        } catch (_: Throwable) {
            false
        } finally {
            reply.recycle(); data.recycle()
        }
    }

    private fun getService(name: String): IBinder? = try {
        val sm = Class.forName("android.os.ServiceManager")
        sm.getDeclaredMethod("getService", String::class.java).invoke(null, name) as? IBinder
    } catch (_: Throwable) { null }

    private fun readStrongBinderAt(p: Parcel, pos: Int): IBinder? = try {
        p.setDataPosition(pos); p.readStrongBinder()
    } catch (_: Throwable) { null }

    /** Lê o IGraphicBufferProducer da Surface (o binder embutido no Parcel da Surface). */
    private fun readSurfaceProducer(s: Surface): IBinder? {
        val p = Parcel.obtain()
        try {
            s.writeToParcel(p, 0)
            val direct = readStrongBinderAt(p, 12)
            if (direct != null) return direct
            var i = 0
            val sz = p.dataSize()
            while (i < sz) {
                val b = readStrongBinderAt(p, i)
                if (b != null) return b
                i += 4
            }
            return null
        } catch (_: Throwable) {
            return null
        } finally {
            p.recycle()
        }
    }

    /** Escreve uma C-string alinhada em 4 bytes (como o serviço nativo espera). */
    private fun writeCString(dst: Parcel, s: String) {
        val bytes = s.toByteArray(StandardCharsets.US_ASCII)
        val len = (bytes.size + 1 + 3) and -4
        val buf = ByteArray(len)
        System.arraycopy(bytes, 0, buf, 0, bytes.size)
        val tmp = Parcel.obtain()
        try {
            tmp.unmarshall(buf, 0, len)
            tmp.setDataPosition(0)
            dst.appendFrom(tmp, 0, len)
        } finally {
            tmp.recycle()
        }
    }
}
