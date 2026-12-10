package com.euler.catalog

import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import java.io.File
import java.lang.reflect.Method
import java.lang.reflect.Modifier

/**
 * Diagnóstico de câmera headless — junta TUDO num texto e devolve, para o menu oculto mandar ao
 * painel (aba Diagnóstico). Assim o cliente copia e cola em vez de fotografar a tela.
 *
 * Cobre: props do carro, classes BYD (BmmCameraInfo/AVMCamera), enumeração de câmeras pela
 * BmmCameraInfo (getCameraNumbers/getValidCameraTag/getCameraId…), tentativa de ABRIR cada id pela
 * escada AvmOpen (diz qual fábrica funcionou ou por que falhou), Camera2 padrão, e uma sonda pelo
 * shell (serviços/props/dumpsys de EVS, qcarcam, media.camera).
 */
object CamDiag {
    private val TAGS = arrayOf("front", "rear", "rvs", "rf", "dms", "face", "pano_h", "pano_l",
        "apa", "byd_apa", "d954_h_m", "d954_h_s", "d954_l_m", "d954_l_s", "left", "right", "avm", "3d", "bird")

    private fun mAny(cls: Class<*>, name: String, argc: Int, static: Boolean): Method? =
        (cls.methods + cls.declaredMethods).firstOrNull {
            it.name == name && it.parameterTypes.size == argc && Modifier.isStatic(it.modifiers) == static
        }?.also { it.isAccessible = true }

    private fun fmt(v: Any?): String = when (v) {
        null -> "null"
        is IntArray -> v.joinToString(",")
        is Array<*> -> v.joinToString(",") { it?.toString() ?: "null" }
        is Collection<*> -> v.joinToString(",") { it?.toString() ?: "null" }
        else -> v.toString()
    }

    fun rodar(ctx: Context): String {
        val sb = StringBuilder()
        val vc = try { ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionCode } catch (_: Throwable) { 0 }
        sb.append("================ DIAGNÓSTICO DE CÂMERAS ================\n")
        sb.append("v$vc · ").append(java.text.SimpleDateFormat("dd/MM HH:mm:ss", java.util.Locale.US).format(java.util.Date())).append("\n")

        // ---- props do carro ----
        try {
            val sp = Class.forName("android.os.SystemProperties").getMethod("get", String::class.java)
            sb.append("\n── PROPS ──\n")
            for (k in listOf("ro.product.model", "ro.build.version.incremental", "vehicle.config.cam_sort",
                    "persist.sys.avm.type", "ro.vendor.avm", "persist.sys.vehicle_camera_support_mark",
                    "ro.hardware.camera", "sys.byd.pano", "sys.byd.pano_start"))
                sb.append("  $k = ").append(sp.invoke(null, k)).append("\n")
        } catch (t: Throwable) { sb.append("props: ${t.message}\n") }

        // ---- classes BYD ----
        sb.append("\n── CLASSES BYD ──\n")
        sb.append("  bmmcamera.jar existe: ${File("/system/framework/bmmcamera.jar").exists()}\n")
        val infoCls = BydCam.klass("android.hardware.BmmCameraInfo")
        val avmCls = BydCam.klass("android.hardware.AVMCamera")
        sb.append("  BmmCameraInfo: ${if (infoCls != null) "ENCONTRADA" else "não existe"} · AVMCamera: ${if (avmCls != null) "ENCONTRADA" else "não existe"}\n")

        // ---- enumeração pela BmmCameraInfo ----
        if (infoCls != null) {
            sb.append("\n── BmmCameraInfo (enumeração) ──\n")
            for (nome in listOf("getCameraNumbers", "getValidCameraTag", "getAvailableCameraTypeList", "getCameraTypeListForCameraInfo")) {
                try { mAny(infoCls, nome, 0, true)?.let { sb.append("  $nome() = ${fmt(it.invoke(null))}\n") } }
                catch (t: Throwable) { sb.append("  $nome(): ERRO ${t.cause?.javaClass?.simpleName ?: t.javaClass.simpleName}\n") }
            }
            val getId = mAny(infoCls, "getCameraId", 1, true)
            val achou = ArrayList<String>()
            for (t in TAGS) try {
                val id = (getId?.invoke(null, t) as? Int) ?: -1
                if (id >= 0) { achou.add("$t=$id"); }
            } catch (_: Throwable) {}
            sb.append("  getCameraId(tag) válidos: ${if (achou.isEmpty()) "NENHUM" else achou.joinToString(", ")}\n")
            for (i in 0..7) try {
                val tag = mAny(infoCls, "getCameraTag", 1, true)?.invoke(null, i)
                val sup = try { mAny(infoCls, "getSupplier", 1, true)?.invoke(null, i) } catch (_: Throwable) { null }
                val sm = try { mAny(infoCls, "getSensorModule", 1, true)?.invoke(null, i) } catch (_: Throwable) { null }
                val w = try { mAny(infoCls, "getDefaultPreviewWidth", 1, true)?.invoke(null, i) as? Int ?: 0 } catch (_: Throwable) { 0 }
                val h = try { mAny(infoCls, "getDefaultPreviewHeight", 1, true)?.invoke(null, i) as? Int ?: 0 } catch (_: Throwable) { 0 }
                if (tag != null || sup != null || w > 0) sb.append("  id $i: tag=${fmt(tag)} supplier=${fmt(sup)} sensor=${fmt(sm)} ${if (w > 0) "${w}x$h" else ""}\n")
            } catch (_: Throwable) {}
            sb.append("  métodos: " + infoCls.declaredMethods.joinToString(" | ") { sig(it) }.take(1500) + "\n")
        }
        if (avmCls != null) {
            sb.append("\n── AVMCamera ──\n")
            sb.append("  construtores: " + avmCls.declaredConstructors.joinToString(" | ") { it.parameterTypes.joinToString(",") { p -> p.simpleName }.ifBlank { "()" } } + "\n")
            sb.append("  métodos: " + avmCls.declaredMethods.joinToString(" | ") { sig(it) }.take(2500) + "\n")
        }

        // ---- tentativa de ABRIR cada id pela escada ----
        if (avmCls != null) {
            sb.append("\n── TENTATIVA DE ABRIR (escada AvmOpen) ──\n")
            for (id in 0..5) {
                val passos = ArrayList<String>()
                val obj = try { AvmOpen.abrir(avmCls, id, ctx) { passos.add(it) } } catch (t: Throwable) { passos.add("exceção ${t.javaClass.simpleName}"); null }
                if (obj != null) {
                    val w = try { mAny(avmCls, "getPreviewWidth", 0, false)?.invoke(obj) } catch (_: Throwable) { null }
                    val h = try { mAny(avmCls, "getPreviewHeight", 0, false)?.invoke(obj) } catch (_: Throwable) { null }
                    sb.append("  id $id: ABRIU [${passos.lastOrNull() ?: "?"}] · ${fmt(w)}x${fmt(h)}\n")
                    for (n in listOf("stopPreview", "close", "release")) try { mAny(avmCls, n, 0, false)?.invoke(obj) } catch (_: Throwable) {}
                } else {
                    sb.append("  id $id: NÃO ABRIU · ${passos.joinToString(" / ")}\n")
                }
            }
        }

        // ---- Camera2 padrão ----
        sb.append("\n── Camera2 (padrão Android) ──\n")
        try {
            val cm = ctx.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val ids = cm.cameraIdList
            if (ids.isEmpty()) sb.append("  nenhuma câmera listada (API2)\n")
            for (id in ids) {
                val ch = cm.getCameraCharacteristics(id)
                val facing = when (ch.get(CameraCharacteristics.LENS_FACING)) { 0 -> "frente"; 1 -> "trás"; 2 -> "externa"; else -> "?" }
                sb.append("  id $id ($facing)\n")
            }
        } catch (t: Throwable) { sb.append("  Camera2: ${t.message}\n") }

        // ---- sonda pelo shell (EVS / qcarcam / media.camera / serviços) ----
        sb.append("\n── SHELL (serviços/props/HAL) ──\n")
        try {
            val cmd = "getprop | grep -iE 'cam|avm|pano|evs|qcarcam' | head -40; echo '--- services'; " +
                "service list | grep -iE 'cam|avm|bmm|evs|qcarcam' | head -20; echo '--- media.camera'; " +
                "dumpsys media.camera 2>/dev/null | grep -iE 'Number of camera|Device [0-9]|facing|Status|Client' | head -20; echo '--- evs'; " +
                "dumpsys android.automotive.evs.IEvsEnumerator/default 2>/dev/null | head -30; echo '--- pacotes'; " +
                "pm list packages | grep -iE 'cam|avm|pano|360|evs' | head -20"
            val r = AdbShell.run(ctx, cmd, 60000)
            sb.append(if (r.output.isNotBlank()) r.output.take(3000) else "sem saída (${r.reason})").append("\n")
        } catch (t: Throwable) { sb.append("shell: ${t.message}\n") }

        sb.append("================ FIM ================\n")
        return sb.toString()
    }

    private fun sig(m: Method) = m.name + "(" + m.parameterTypes.joinToString(",") { it.simpleName } + ")" +
        (if (Modifier.isStatic(m.modifiers)) " [s]" else "")

    private fun gp(ctx: Context, k: String): String = try { AdbShell.run(ctx, "getprop $k", 5000).output.trim() } catch (_: Throwable) { "?" }

    private fun nums(): Int {
        val cls = BydCam.klass("android.hardware.BmmCameraInfo") ?: return -1
        return try { (mAny(cls, "getCameraNumbers", 0, true)?.invoke(null) as? Int) ?: -1 } catch (_: Throwable) { -1 }
    }

    /**
     * ÚLTIMO EXPERIMENTO: tentar LIGAR o pipeline AVM/pano pelas props e ver se o carro passa a
     * enumerar câmera (getCameraNumbers > 0). Começa pelo runtime (sys.byd.pano_start, reversível no
     * reboot); se não resolver, testa o persist support_mark; por fim reset()/processCamProperty da
     * BmmCameraInfo. Se nada enumerar, reverte o support_mark p/ 0 (sem deixar rastro).
     */
    fun tentarLigar(ctx: Context): String {
        val sb = StringBuilder("======== TENTAR LIGAR CÂMERA (pano/AVM) ========\n")
        sb.append("getCameraNumbers() antes: ${nums()}\n")

        try { AdbShell.run(ctx, "setprop sys.byd.pano 1 2>&1; setprop sys.byd.pano_start 1 2>&1; echo ok", 10000) } catch (_: Throwable) {}
        try { Thread.sleep(2500) } catch (_: Throwable) {}
        sb.append("após sys.byd.pano_start=1: nums=${nums()} · pano=${gp(ctx, "sys.byd.pano")} pano_start=${gp(ctx, "sys.byd.pano_start")}\n")

        var n = nums()
        if (n <= 0) {
            try { AdbShell.run(ctx, "setprop persist.sys.vehicle_camera_support_mark 1 2>&1; echo ok", 10000) } catch (_: Throwable) {}
            try { Thread.sleep(2500) } catch (_: Throwable) {}
            n = nums()
            sb.append("após support_mark=1: nums=$n · support_mark=${gp(ctx, "persist.sys.vehicle_camera_support_mark")}\n")
        }
        if (n <= 0) {
            try {
                val cls = BydCam.klass("android.hardware.BmmCameraInfo")
                if (cls != null) { mAny(cls, "reset", 0, true)?.invoke(null); mAny(cls, "processCamProperty", 0, true)?.invoke(null) }
                Thread.sleep(1500); n = nums()
                sb.append("após reset()/processCamProperty(): nums=$n\n")
            } catch (t: Throwable) { sb.append("reset(): ${t.cause?.javaClass?.simpleName ?: t.message}\n") }
        }

        if (n > 0) {
            sb.append(">> PIPELINE LIGOU! $n câmera(s). Abrindo id 0…\n")
            try {
                val cls = BydCam.klass("android.hardware.AVMCamera")!!
                val passos = ArrayList<String>()
                val obj = AvmOpen.abrir(cls, 0, ctx) { passos.add(it) }
                sb.append("  abrir id0: ${if (obj != null) "ABRIU [${passos.lastOrNull()}]" else "não abriu · ${passos.joinToString(" / ")}"}\n")
                if (obj != null) for (nm in listOf("stopPreview", "close")) try { mAny(cls, nm, 0, false)?.invoke(obj) } catch (_: Throwable) {}
            } catch (t: Throwable) { sb.append("  abrir id0: erro ${t.message}\n") }
        } else {
            sb.append(">> Continua 0 câmeras — o AVM não acendeu por prop. Revertendo support_mark p/ 0.\n")
            try { AdbShell.run(ctx, "setprop persist.sys.vehicle_camera_support_mark 0 2>&1; echo ok", 10000) } catch (_: Throwable) {}
        }
        sb.append("================ FIM ================\n")
        return sb.toString()
    }
}
