package com.euler.catalog

import android.app.AppOpsManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import android.os.PowerManager
import android.provider.Settings

/**
 * v241 — botão "Liberar todas as permissões para este aplicativo".
 *
 * Faz de uma vez o que antes só a varredura do Google fazia, e em TODOS os usuários do Android
 * (0 e 10 nos carros Google/Automotive — o app roda no 10 e comando sem --user cai no 0).
 *
 * Por grupo:
 *  • BYD simples ...... tudo + lista "não matar" (ssc_whitelist) + whitelist BYD · sem freeform
 *  • BYD Google ....... tudo + ssc_whitelist + freeform
 *  • Geely ............ tudo, sem ssc_whitelist e sem freeform
 *  • Chery ............ sem ADB: só o que o Device Owner consegue (o guardião continua pelo cabo)
 *
 * Também roda sozinho 1x por versão (MonitorService), então a ativação e as atualizações já saem liberadas.
 */
object LiberarTudo {

    private const val EQUALIZER = "com.jazibkhan.equalizer"

    /** appops que o app precisa (nome → para que serve). */
    private val OPS = listOf(
        "SYSTEM_ALERT_WINDOW", "REQUEST_INSTALL_PACKAGES", "MANAGE_EXTERNAL_STORAGE", "GET_USAGE_STATS",
        "RUN_IN_BACKGROUND", "RUN_ANY_IN_BACKGROUND", "WAKE_LOCK", "AUTO_START", "BOOT_COMPLETED",
        "CAMERA", "RECORD_AUDIO", "FINE_LOCATION", "COARSE_LOCATION", "MONITOR_LOCATION",
        "READ_EXTERNAL_STORAGE", "WRITE_EXTERNAL_STORAGE", "LEGACY_STORAGE", "WRITE_SETTINGS", "PROJECT_MEDIA")

    @Volatile private var rodando = false

    /** Roda tudo e devolve o relatório (✅/❌ por item). Chamar fora da thread principal. */
    fun rodar(ctx: Context, origem: String = "botão"): String {
        val app = ctx.applicationContext
        if (rodando) return "Já está liberando — aguarde terminar."
        rodando = true
        try {
            val g = Store.grupo(app)
            val google = g == "byd_google"
            val byd = g == "byd_simples" || google
            val chery = g == "chery"
            val sb = StringBuilder()
            sb.append("LIBERAR TODAS AS PERMISSÕES (v${try { app.packageManager.getPackageInfo(app.packageName, 0).versionCode } catch (_: Throwable) { 0 }} · $origem)\nGrupo: $g · usuário do app: ${Platform.androidUserId()}\n\n")

            // 1) Device Owner (todos os grupos que o têm): comuns de todos os apps + política AUTO_GRANT
            val perm = try { Permissoes.aplicarTodos(app, usarShell = true) } catch (t: Throwable) { null }

            // 2) Shell (BYD/Geely): tudo de uma vez, em todos os usuários
            var shellTxt = ""
            var shellOk = false
            if (!chery) {
                val r = try { AdbShell.run(app, script(app, byd, google), 90000) } catch (t: Throwable) { AdbShell.Result(false, "", t.message ?: "erro") }
                shellOk = r.output.contains("UBYD_OK")
                shellTxt = r.output.lines().filter { it.startsWith("U:") || it.startsWith("SSC") }.joinToString("\n")
                if (!shellOk) sb.append("❌ Shell (ADB local) indisponível: ${r.reason.ifBlank { r.output.take(120) }}\n")
                if (shellOk && google) try { Freeform.enableSupport(app) } catch (_: Throwable) {}
                if (shellOk) try { AdbShell.ensureGuard(app) } catch (_: Throwable) {}
            } else {
                // Chery: sem ADB — tenta ligar o guardião pelo que o app consegue sozinho
                try { if (!AutostartService.isEnabled(app)) Autocura.ligarGuardiaoSemShell(app) } catch (_: Throwable) {}
            }

            // 3) Conferência real (o que o próprio app enxerga)
            fun l(ok: Boolean?, nome: String, det: String = "") {
                sb.append(when (ok) { true -> "✅ "; false -> "❌ "; null -> "➖ " }).append(nome)
                if (det.isNotBlank()) sb.append(" — ").append(det)
                sb.append('\n')
            }
            val pm = app.packageManager
            fun tem(p: String) = try { app.checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED } catch (_: Throwable) { false }
            // v242: com targetSdk 25 o canRequestPackageInstalls() sempre diz "não" — o que vale é a operação liberada
            // (ou ser Device Owner, que instala direto pela loja).
            l(opOk(app, "android:request_install_packages") || AdbShell.isDeviceOwner(app) || (try { pm.canRequestPackageInstalls() } catch (_: Throwable) { false }), "Instalar apps",
              if (AdbShell.isDeviceOwner(app) && !opOk(app, "android:request_install_packages")) "pelo Device Owner" else "")
            l(if (Build.VERSION.SDK_INT >= 30) (try { Environment.isExternalStorageManager() } catch (_: Throwable) { false }) || tem("android.permission.WRITE_EXTERNAL_STORAGE")
              else tem("android.permission.WRITE_EXTERNAL_STORAGE"), "Armazenamento")
            l(try { Settings.canDrawOverlays(app) } catch (_: Throwable) { false }, "Sobreposição (barra flutuante)")
            l(tem("android.permission.CAMERA") && opOk(app, AppOpsManager.OPSTR_CAMERA), "Câmera")
            l(tem("android.permission.RECORD_AUDIO") && opOk(app, AppOpsManager.OPSTR_RECORD_AUDIO), "Microfone")
            l(tem("android.permission.ACCESS_FINE_LOCATION"), "Localização",
                if (Build.VERSION.SDK_INT >= 29 && !tem("android.permission.ACCESS_BACKGROUND_LOCATION")) "sem 'o tempo todo'" else "")
            l(opOk(app, "android:get_usage_stats"), "Acesso ao uso (reserva da acessibilidade)")
            l(try { (app.getSystemService(Context.POWER_SERVICE) as PowerManager).isIgnoringBatteryOptimizations(app.packageName) } catch (_: Throwable) { false }, "Fora da economia de bateria")
            l(if (chery) null else shellOk, "Início automático + segundo plano", if (chery) "Chery: sem ADB" else "")
            val eq = try { pm.getApplicationInfo(EQUALIZER, 0); true } catch (_: Throwable) { false }
            l(if (!eq || chery) null else shellOk, "Início automático do equalizador", if (!eq) "não instalado" else "")
            l(try { AutostartService.isEnabled(app) } catch (_: Throwable) { false }, "Guardião (acessibilidade)", if (chery) "no Chery liga pelo cabo" else "")
            if (byd) {
                val ssc = shellTxt.lines().firstOrNull { it.startsWith("SSC") } ?: ""
                l(shellOk && ssc.contains(app.packageName), "Lista \"não matar\" da BYD (ssc_whitelist)", if (!shellOk) "sem shell" else "")
            } else l(null, "Lista \"não matar\" (ssc_whitelist)", "não existe neste grupo")
            if (google) l(shellOk, "Freeform (janelas)") else l(null, "Freeform", "só nos carros Google")
            perm?.let {
                val falt = it.faltando.size
                l(falt == 0, "Permissões dos apps instalados", if (falt == 0) "todos ok" else "$falt app(s) com permissão especial faltando")
            }
            if (shellTxt.isNotBlank()) sb.append("\nUsuários tratados:\n").append(shellTxt.lines().filter { it.startsWith("U:") }.joinToString("\n")).append('\n')
            perm?.let { sb.append("\n").append(it.texto) }
            val txt = sb.toString()
            try { Store.prefs(app).edit().putString("lib_rel", txt).putLong("lib_t", System.currentTimeMillis()).apply() } catch (_: Throwable) {}
            try { CrashReport.sendTexto(app, "info", "LIBERAR TODAS AS PERMISSÕES", txt) } catch (_: Throwable) {}
            return txt
        } finally { rodando = false }
    }

    private fun opOk(ctx: Context, op: String): Boolean = try {
        val aom = ctx.getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
        val uid = android.os.Process.myUid()
        val m = if (Build.VERSION.SDK_INT >= 29) aom.unsafeCheckOpNoThrow(op, uid, ctx.packageName)
                else @Suppress("DEPRECATION") aom.checkOpNoThrow(op, uid, ctx.packageName)
        m == AppOpsManager.MODE_ALLOWED
    } catch (_: Throwable) { false }

    /** Monta o script do shell. Repete cada comando para cada usuário do Android (0, 10…). */
    private fun script(ctx: Context, byd: Boolean, google: Boolean): String {
        val p = ctx.packageName
        val perms = try {
            ctx.packageManager.getPackageInfo(p, PackageManager.GET_PERMISSIONS).requestedPermissions?.toList() ?: emptyList()
        } catch (_: Throwable) { emptyList() }
        val acc = android.content.ComponentName(ctx, AutostartService::class.java).flattenToString()
        val eq = try { ctx.packageManager.getApplicationInfo(EQUALIZER, 0); true } catch (_: Throwable) { false }
        val alvos = if (eq) "$p $EQUALIZER" else p
        val sb = StringBuilder()
        // usuários: todos os que existem + 0 e 10 garantidos (se não existir, o comando só falha calado)
        sb.append("US=\"0 10 \$(pm list users 2>/dev/null | grep -o 'UserInfo{[0-9]*' | grep -o '[0-9]*' | tr '\\n' ' ')\"; ")
        sb.append("US=\$(echo \$US | tr ' ' '\\n' | sort -un | tr '\\n' ' '); ")
        sb.append("for U in \$US; do pm list users 2>/dev/null | grep -q \"UserInfo{\$U:\" || [ \$U = 0 ] || continue; ")
        // permissões comuns do nosso app
        sb.append("for G in ").append(perms.joinToString(" ")).append("; do pm grant --user \$U $p \$G >/dev/null 2>&1; done; ")
        // appops do nosso app (e o modo 'allow' de verdade — a câmera vinha só 'foreground')
        sb.append("for O in ").append(OPS.joinToString(" ")).append("; do cmd appops set --user \$U $p \$O allow >/dev/null 2>&1; done; ")
        sb.append("cmd appops set --user \$U --uid $p CAMERA allow >/dev/null 2>&1; cmd appops set --user \$U --uid $p RECORD_AUDIO allow >/dev/null 2>&1; ")
        // equalizador: segundo plano/início automático
        if (eq) sb.append("for O in RUN_IN_BACKGROUND RUN_ANY_IN_BACKGROUND WAKE_LOCK AUTO_START BOOT_COMPLETED; do cmd appops set --user \$U $EQUALIZER \$O allow >/dev/null 2>&1; done; ")
        // guardião (acessibilidade) — acrescenta sem apagar os outros serviços
        sb.append("CUR=\$(settings --user \$U get secure enabled_accessibility_services 2>/dev/null); [ \"\$CUR\" = null ] && CUR=; ")
        sb.append("case \":\$CUR:\" in *:$acc:*) ;; *) settings --user \$U put secure enabled_accessibility_services \"\${CUR:+\$CUR:}$acc\" >/dev/null 2>&1 ;; esac; ")
        sb.append("settings --user \$U put secure accessibility_enabled 1 >/dev/null 2>&1; ")
        // localização do sistema ligada
        sb.append("LM=\$(settings --user \$U get secure location_mode 2>/dev/null); [ \"\$LM\" = 0 ] && settings --user \$U put secure location_mode 3 >/dev/null 2>&1; ")
        // lista "não matar" por usuário (secure é por usuário) — só BYD
        if (byd) for (a in alvos.split(' ')) sb.append(sscUser(a)).append("; ")
        sb.append("echo \"U:\$U ok\"; done; ")
        // fora da economia de bateria (vale para o aparelho todo)
        for (a in alvos.split(' ')) sb.append("dumpsys deviceidle whitelist +$a >/dev/null 2>&1; ")
        if (byd) {
            for (a in alvos.split(' ')) {
                sb.append("content call --uri content://com.byd.appstartup/whitelist --method add --arg '$a' >/dev/null 2>&1; ")
                sb.append("CUR=\$(settings get global ssc_whitelist); [ \"\$CUR\" = null ] && CUR=; case \",\$CUR,\" in *,$a,*) ;; *) settings put global ssc_whitelist \"\${CUR:+\$CUR,}$a\" >/dev/null 2>&1 ;; esac; ")
            }
            sb.append("echo \"SSC \$(settings get global ssc_whitelist) | \$(settings get secure ssc_whitelist)\"; ")
        }
        if (google) sb.append("settings put global enable_freeform_support 1; settings put global force_resizable_activities 1; settings put global enable_non_resizable_multi_window 1; settings put secure freeform_window_management 1; ")
        sb.append("echo UBYD_OK")
        return sb.toString()
    }

    private fun sscUser(pkg: String) =
        "CUR=\$(settings --user \$U get secure ssc_whitelist 2>/dev/null); [ \"\$CUR\" = null ] && CUR=; case \",\$CUR,\" in *,$pkg,*) ;; *) settings --user \$U put secure ssc_whitelist \"\${CUR:+\$CUR,}$pkg\" >/dev/null 2>&1 ;; esac"

    /** v241: "Instalar todos" também liga o guardião (acessibilidade), em todos os usuários. Idempotente. */
    fun ligarGuardiao(ctx: Context): String {
        val app = ctx.applicationContext
        if (try { AutostartService.isEnabled(app) } catch (_: Throwable) { false }) return "guardião já ligado"
        if (Store.isChery(app)) return "Chery: " + (try { Autocura.ligarGuardiaoSemShell(app) } catch (t: Throwable) { "erro ${t.message}" })
        val acc = android.content.ComponentName(app, AutostartService::class.java).flattenToString()
        val r = AdbShell.run(app,
            "for U in 0 10; do CUR=\$(settings --user \$U get secure enabled_accessibility_services 2>/dev/null); [ \"\$CUR\" = null ] && CUR=; " +
            "case \":\$CUR:\" in *:$acc:*) ;; *) settings --user \$U put secure enabled_accessibility_services \"\${CUR:+\$CUR:}$acc\" >/dev/null 2>&1 ;; esac; " +
            "settings --user \$U put secure accessibility_enabled 1 >/dev/null 2>&1; done; echo UBYD_OK", 20000)
        if (!r.output.contains("UBYD_OK")) try { Autocura.ligarGuardiaoSemShell(app) } catch (_: Throwable) {}
        return if (r.output.contains("UBYD_OK")) "guardião ligado pelo shell" else "shell indisponível (${r.reason})"
    }

    /** Automático: 1x por versão (até 3 tentativas), um pouco depois do serviço subir. */
    fun automatico(ctx: Context) {
        val app = ctx.applicationContext
        val pf = Store.prefs(app)
        val vc = try { app.packageManager.getPackageInfo(app.packageName, 0).versionCode } catch (_: Throwable) { 0 }
        if (pf.getInt("lib_auto_vc", -1) == vc) return
        if (!Store.isOnboarded(app)) return
        val n = pf.getInt("lib_auto_n_$vc", 0)
        if (n >= 3) return
        pf.edit().putInt("lib_auto_n_$vc", n + 1).apply()
        Thread {
            try { Thread.sleep(25_000) } catch (_: Throwable) {}
            val r = try { rodar(app, "automático") } catch (_: Throwable) { "" }
            if (r.contains("Guardião (acessibilidade)") && !r.contains("❌ Shell")) pf.edit().putInt("lib_auto_vc", vc).apply()
        }.start()
    }
}
