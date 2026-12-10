package com.euler.catalog

import android.app.ActivityManager
import android.content.Context
import android.os.PowerManager

/**
 * Diagnóstico do GUARDIÃO + energia/rede — para descobrir por que em alguns modelos (ex.: Mini GS,
 * Dolphin GS) o guardião não liga e/ou o carro perde internet ao desligar (aí o celular não vê as
 * câmeras). Junta tudo num texto e manda pro painel (menu oculto). Dois eixos:
 *   1) o guardião está rodando? o shell ADB local responde? (sem shell, o guardião NÃO inicia)
 *   2) o que mantém app+rede vivos no standby: foreground, deviceidle/bateria, wakelock, wifi/dados.
 */
object GuardDiag {
    fun rodar(ctx: Context): String {
        val sb = StringBuilder()
        val pkg = ctx.packageName
        val vc = try { ctx.packageManager.getPackageInfo(pkg, 0).versionCode } catch (_: Throwable) { 0 }
        sb.append("================ DIAGNÓSTICO DO GUARDIÃO ================\n")
        sb.append("v$vc · ").append(java.text.SimpleDateFormat("dd/MM HH:mm:ss", java.util.Locale.US).format(java.util.Date())).append("\n")

        // ── Carro / plataforma ──
        sb.append("\n── CARRO ──\n")
        try {
            val sp = Class.forName("android.os.SystemProperties").getMethod("get", String::class.java)
            val model = sp.invoke(null, "ro.product.model")
            val apelido = ctx.getSharedPreferences("ubyd", Context.MODE_PRIVATE).getString("model", "") ?: ""
            sb.append("  modelo(prop)=$model · apelido(app)=$apelido\n")
        } catch (_: Throwable) {}
        sb.append("  grupo=${Store.grupo(ctx)} · google=${Store.isGoogle(ctx)} · denza=${Store.isDenza(ctx)} · carId=${Store.carId(ctx)}\n")
        sb.append("  SDK=${android.os.Build.VERSION.SDK_INT} · user=${Platform.androidUserId()}\n")

        // ── Shell ADB local (sem ele o guardião não existe) ──
        sb.append("\n── SHELL ADB LOCAL ──\n")
        val shell = AdbShell.run(ctx, "echo UBYD_SHELL_OK; id -u; getprop service.adb.tcp.port; getprop persist.adb.tcp.port; getprop init.svc.adbd", 12000)
        if (shell.output.contains("UBYD_SHELL_OK")) {
            sb.append("  ✅ shell responde\n")
            shell.output.lines().filter { it.isNotBlank() && !it.contains("UBYD_SHELL_OK") }.let {
                sb.append("  uid=${it.getOrNull(0)} · service.adb.tcp.port=${it.getOrNull(1)} · persist.adb.tcp.port=${it.getOrNull(2)} · adbd=${it.getOrNull(3)}\n")
            }
        } else {
            sb.append("  ❌ SHELL NÃO RESPONDE (motivo: ${shell.reason}). SEM shell o guardião não inicia e o religamento não acontece.\n")
            sb.append("  → provável causa do guardião não ligar neste modelo. Checar: depuração ADB autorizada + 'adb tcpip 5555' + persist.adb.tcp.port=5555.\n")
        }

        // ── Guardião (watchdog no shell) ──
        sb.append("\n── GUARDIÃO (watchdog) ──\n")
        try {
            sb.append(AdbShell.guardLog(ctx).trim()).append("\n")
        } catch (t: Throwable) { sb.append("  erro lendo log: ${t.message}\n") }

        // ── App vivo / foreground ──
        sb.append("\n── APP / SERVIÇO ──\n")
        try {
            val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val procs = am.runningAppProcesses ?: emptyList()
            val meu = procs.firstOrNull { it.processName == pkg }
            sb.append("  processo: ${if (meu != null) "vivo (importância ${meu.importance})" else "NÃO encontrado na lista"}\n")
        } catch (t: Throwable) { sb.append("  importância: ${t.message}\n") }
        val svc = AdbShell.run(ctx, "dumpsys activity services $pkg 2>/dev/null | grep -iE 'MonitorService|isForeground|ServiceRecord' | head -8", 12000)
        sb.append(if (svc.output.isNotBlank()) "  " + svc.output.trim().replace("\n", "\n  ") + "\n" else "  (sem serviço listado)\n")

        // ── Energia / standby (por que perde a rede ao desligar) ──
        sb.append("\n── ENERGIA / STANDBY ──\n")
        try {
            val pm = ctx.getSystemService(Context.POWER_SERVICE) as PowerManager
            sb.append("  ignora economia de bateria: ${pm.isIgnoringBatteryOptimizations(pkg)}\n")
        } catch (t: Throwable) { sb.append("  bateria: ${t.message}\n") }
        val energia = AdbShell.run(ctx,
            "echo 'deviceidle whitelist tem o app:'; dumpsys deviceidle whitelist 2>/dev/null | grep -i $pkg || echo '  NÃO'; " +
            "echo 'appops:'; for o in WAKE_LOCK RUN_IN_BACKGROUND RUN_ANY_IN_BACKGROUND; do printf \"  \$o=\"; cmd appops get $pkg \$o 2>/dev/null | head -1; done; " +
            "echo 'wakelocks do app (dumpsys power):'; dumpsys power 2>/dev/null | grep -i $pkg | head -6 || echo '  nenhum'; " +
            "echo 'wakefulness:'; dumpsys power 2>/dev/null | grep -iE 'mWakefulness=|mHolding' | head -3", 20000)
        sb.append(energia.output.trim().replace("\n", "\n  ").let { "  $it\n" })

        // ── Rede ──
        sb.append("\n── REDE ──\n")
        val rede = AdbShell.run(ctx,
            "echo 'airplane:'; settings get global airplane_mode_on 2>/dev/null; " +
            "echo 'wifi_on:'; settings get global wifi_on 2>/dev/null; " +
            "echo 'wifi_sleep_policy(legado):'; settings get global wifi_sleep_policy 2>/dev/null; " +
            "echo 'stay_on_while_plugged_in:'; settings get global stay_on_while_plugged_in 2>/dev/null; " +
            "echo 'mobile_data:'; settings get global mobile_data 2>/dev/null; " +
            "echo 'wifi estado:'; dumpsys wifi 2>/dev/null | grep -iE 'Wi-Fi is|mNetworkInfo|curState' | head -4; " +
            "echo 'rede ativa:'; dumpsys connectivity 2>/dev/null | grep -iE 'NetworkAgentInfo|Active default' | head -4", 20000)
        sb.append(rede.output.trim().replace("\n", "\n  ").let { "  $it\n" })

        // ── Início automático ──
        sb.append("\n── INÍCIO AUTOMÁTICO ──\n")
        try { sb.append(AdbShell.autostartState(ctx).trim().replace("\n", "\n  ").let { "  $it\n" }) } catch (t: Throwable) { sb.append("  ${t.message}\n") }

        sb.append("================ FIM ================\n")
        return sb.toString()
    }
}
