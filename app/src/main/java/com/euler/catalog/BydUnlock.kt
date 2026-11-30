package com.euler.catalog

import android.content.Context
import android.content.ContextWrapper
import android.os.Binder
import android.os.Build

/**
 * Liberações internas da BYD (v77), copiadas do Overdrive (que funciona no Dolphin GS):
 *  1) accmodemanager.setPkg2AccWhiteList(pacote) → o app entra na lista branca do ACC (permite manter acordada).
 *  2) bg_datacache.setAppOpsData(uid, 0) (Android ≤ 11) / byd_datacached.setAppStartupData(uid, 0) (Android 12+)
 *     → libera o app no cache de permissões da BYD (leituras da bateria, ar, etc.).
 * Feitas com o contexto do sistema (ActivityThread.systemMain) e com as APIs escondidas liberadas.
 *
 * v133 — IMPORTANTE: o systemMain() NUNCA pode rodar dentro do processo do app. Ele cria um
 * ActivityThread "do sistema" e o registra como o ActivityThread ATUAL do processo. Daí em diante o
 * app inteiro passa a se identificar como pacote "android":
 *   - todo AudioRecord sai com opPackageName "android" → o Android recusa ("Request denied by app op:
 *     27 · recording not allowed for uid 10067") → era o "microfone travado" desde a v77;
 *   - Application.getProcessName() volta nulo → era o crash do WorkManager da v128.
 * O Overdrive faz isso no daemon dele, num processo separado. Agora nós também: a parte do sistema
 * roda pelo shell do carro (app_process, como o CarCtl), nunca aqui dentro.
 */
object BydUnlock {
    /** Contexto que responde "permitido" para checagens de permissão feitas do lado do app. */
    class BypassCtx(base: Context) : ContextWrapper(base) {
        private val G = android.content.pm.PackageManager.PERMISSION_GRANTED
        override fun checkPermission(permission: String, pid: Int, uid: Int) = G
        override fun checkCallingPermission(permission: String) = G
        override fun checkCallingOrSelfPermission(permission: String) = G
        override fun checkSelfPermission(permission: String) = G
        override fun enforcePermission(permission: String, pid: Int, uid: Int, message: String?) {}
        override fun enforceCallingPermission(permission: String, message: String?) {}
        override fun enforceCallingOrSelfPermission(permission: String, message: String?) {}
        override fun getApplicationContext(): Context = this
    }

    @Volatile var lastLog = ""
    @Volatile private var appLockToken: Binder? = null

    @Synchronized
    fun apply(ctx: Context): String {
        val out = StringBuilder()
        val pkg = ctx.packageName
        try {
            if (Build.VERSION.SDK_INT >= 28) org.lsposed.hiddenapibypass.HiddenApiBypass.addHiddenApiExemptions("")
            out.append("APIs escondidas: liberadas\n")
        } catch (t: Throwable) { out.append("APIs escondidas: ${t.javaClass.simpleName}\n") }
        // 1) pelo próprio app (contexto normal, sem mexer na identidade do processo)
        val a = accWhitelist(ctx.applicationContext, pkg)
        val d = datacache(ctx.applicationContext, pkg)
        out.append("[app] ACC lista branca: $a\n[app] cache BYD: $d\n")
        // 2) se não deu, com o contexto do sistema — num processo SEPARADO, pelo shell do carro
        if (!(a.startsWith("OK") && d.startsWith("OK"))) {
            val r = try {
                val apk = ctx.applicationInfo.sourceDir
                AdbShell.run(ctx, "CLASSPATH=$apk app_process /system/bin com.euler.catalog.BydUnlock $pkg 2>&1 | grep UBYD_RES | tail -n 1", 25000).output
                    .substringAfter("UBYD_RES ", "").trim().ifBlank { "sem resposta do shell" }
            } catch (t: Throwable) { "shell: ${err(t)}" }
            out.append("[sistema, pelo shell] $r\n")
        }
        lastLog = out.toString().trim()
        return lastLog
    }

    /** Roda pelo shell do carro (app_process), num processo próprio: aqui o systemMain() é seguro. */
    @JvmStatic
    fun main(args: Array<String>) {
        val out = try {
            if (android.os.Looper.myLooper() == null) try { android.os.Looper.prepareMainLooper() } catch (_: Throwable) {}
            if (Build.VERSION.SDK_INT >= 28) try { org.lsposed.hiddenapibypass.HiddenApiBypass.addHiddenApiExemptions("") } catch (_: Throwable) {}
            val pkg = args.getOrNull(0) ?: "com.euler.catalog"
            val at = Class.forName("android.app.ActivityThread")
            val main = at.getMethod("systemMain").invoke(null)
            val sys = at.getMethod("getSystemContext").invoke(main) as Context
            val c = try { sys.createPackageContext(pkg, Context.CONTEXT_INCLUDE_CODE or Context.CONTEXT_IGNORE_SECURITY) } catch (_: Throwable) { sys }
            "ACC lista branca: ${accWhitelist(c, pkg)} · cache BYD: ${datacache(c, pkg)}"
        } catch (t: Throwable) { "ERRO ${err(t)}" }
        println("UBYD_RES $out")
        System.out.flush()
        System.exit(0)
    }

    private fun err(t: Throwable): String { val c = t.cause ?: t; return "${c.javaClass.simpleName}: ${(c.message ?: "").take(140)}" }

    private fun accWhitelist(c: Context, pkg: String): String { return try {
        val svc = BypassCtx(c).getSystemService("accmodemanager") ?: return "serviço não existe"
        val f = svc.javaClass.getDeclaredField("mService"); f.isAccessible = true
        val inner = f.get(svc) ?: return "mService nulo"
        val m = inner.javaClass.getDeclaredMethod("setPkg2AccWhiteList", String::class.java); m.isAccessible = true
        "OK (" + m.invoke(inner, pkg) + ")"
    } catch (t: Throwable) { err(t) } }

    private fun datacache(c: Context, pkg: String): String { return try {
        val bc = BypassCtx(c)
        val uid = bc.packageManager.getApplicationInfo(pkg, 0).uid
        if (Build.VERSION.SDK_INT >= 31) {
            val s = bc.getSystemService("byd_datacached") ?: return "byd_datacached não existe"
            "OK (" + s.javaClass.getMethod("setAppStartupData", String::class.java, Int::class.javaPrimitiveType).invoke(s, uid.toString(), 0) + ")"
        } else {
            val s = bc.getSystemService("bg_datacache") ?: return "bg_datacache não existe"
            "OK (" + s.javaClass.getMethod("setAppOpsData", String::class.java, Int::class.javaPrimitiveType).invoke(s, uid.toString(), 0) + ")"
        }
    } catch (t: Throwable) { err(t) } }

    /** Teste: a trava de ACC pedida pelo PRÓPRIO app (depois da lista branca), segura enquanto o app viver. */
    fun appAccLock(): String {
        val logs = StringBuilder()
        AccDaemon.logger = { logs.append(it).append('\n') }
        return try {
            val t = Binder()
            val ok = AccDaemon.acquire(t)
            if (ok) appLockToken = t
            (if (ok) "Trava de ACC pelo app: OK\n" else "Trava de ACC pelo app: falhou\n") + logs
        } finally { AccDaemon.logger = null }
    }
}
