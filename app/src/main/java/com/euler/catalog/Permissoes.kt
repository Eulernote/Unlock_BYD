package com.euler.catalog

import android.app.AppOpsManager
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.PermissionInfo
import android.net.Uri
import android.os.Build
import android.provider.Settings

/**
 * v232 — PERMISSÕES DOS APPS (igual ao JConfig/JStore no Jaecoo).
 *
 * 1) Política do Device Owner em AUTO_GRANT: qualquer permissão "perigosa" que um app pedir é concedida.
 * 2) Varre TODOS os apps instalados (não-sistema) e concede, uma a uma, as permissões perigosas pedidas
 *    (setPermissionGrantState). Roda ao ligar o serviço, no boot e depois de cada instalação.
 * 3) Permissões ESPECIAIS (instalar apps, acesso a todos os arquivos, sobrepor telas) não são concedidas
 *    pelo Device Owner — só pelo shell (appops). Se o carro tem shell (ADB local), vão todas num comando só.
 *    Sem shell, o app lista o que falta (vai pro painel) e, na loja, abre a tela de ajuste do app.
 */
object Permissoes {

    /** permissão especial → nome da operação appops */
    private val ESPECIAIS = linkedMapOf(
        "android.permission.REQUEST_INSTALL_PACKAGES" to "REQUEST_INSTALL_PACKAGES",
        "android.permission.MANAGE_EXTERNAL_STORAGE" to "MANAGE_EXTERNAL_STORAGE",
        "android.permission.SYSTEM_ALERT_WINDOW" to "SYSTEM_ALERT_WINDOW"
    )
    private val NOME_ESPECIAL = mapOf(
        "REQUEST_INSTALL_PACKAGES" to "instalar apps",
        "MANAGE_EXTERNAL_STORAGE" to "acesso a todos os arquivos",
        "SYSTEM_ALERT_WINDOW" to "sobrepor telas"
    )

    private fun admin(ctx: Context) = ComponentName(ctx, CatalogAdminReceiver::class.java)
    private fun dpm(ctx: Context) = ctx.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
    fun souDono(ctx: Context): Boolean = try { dpm(ctx).isDeviceOwnerApp(ctx.packageName) } catch (_: Throwable) { false }

    /** Apps de terceiros instalados (o nosso incluído). */
    fun appsTerceiros(ctx: Context): List<PackageInfo> = try {
        @Suppress("DEPRECATION")
        ctx.packageManager.getInstalledPackages(PackageManager.GET_PERMISSIONS).filter { pi ->
            val f = pi.applicationInfo?.flags ?: 0
            (f and ApplicationInfo.FLAG_SYSTEM) == 0 && (f and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) == 0
        }
    } catch (_: Throwable) { emptyList() }

    private fun ehPerigosa(pm: PackageManager, p: String): Boolean = try {
        val pi = pm.getPermissionInfo(p, 0)
        val base = if (Build.VERSION.SDK_INT >= 28) pi.protection else (pi.protectionLevel and PermissionInfo.PROTECTION_MASK_BASE)
        base == PermissionInfo.PROTECTION_DANGEROUS
    } catch (_: Throwable) { false }

    /** Coloca a política em AUTO_GRANT (o que o JConfig faz). Idempotente. */
    fun politicaAuto(ctx: Context): Boolean = try {
        if (!souDono(ctx)) false else {
            val d = dpm(ctx); val a = admin(ctx)
            if (d.getPermissionPolicy(a) != DevicePolicyManager.PERMISSION_POLICY_AUTO_GRANT)
                d.setPermissionPolicy(a, DevicePolicyManager.PERMISSION_POLICY_AUTO_GRANT)
            try { d.setPermittedAccessibilityServices(a, null) } catch (_: Throwable) {}
            true
        }
    } catch (_: Throwable) { false }

    /** Concede as permissões perigosas de um app pelo Device Owner. Devolve quantas ficaram concedidas. */
    fun concederPerigosas(ctx: Context, pi: PackageInfo): Int {
        if (!souDono(ctx)) return 0
        val pm = ctx.packageManager; val d = dpm(ctx); val a = admin(ctx)
        var n = 0
        for (p in pi.requestedPermissions ?: emptyArray()) {
            if (!ehPerigosa(pm, p)) continue
            try {
                if (d.getPermissionGrantState(a, pi.packageName, p) != DevicePolicyManager.PERMISSION_GRANT_STATE_GRANTED)
                    d.setPermissionGrantState(a, pi.packageName, p, DevicePolicyManager.PERMISSION_GRANT_STATE_GRANTED)
                n++
            } catch (_: Throwable) {}
        }
        return n
    }

    /** Operações especiais que o app pede e que ainda não estão liberadas. */
    fun especiaisFaltando(ctx: Context, pi: PackageInfo): List<String> {
        val pedidas = (pi.requestedPermissions ?: emptyArray()).toSet()
        val uid = pi.applicationInfo?.uid ?: return emptyList()
        val aom = ctx.getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
        val out = ArrayList<String>()
        val proprio = pi.packageName == ctx.packageName
        for ((perm, op) in ESPECIAIS) {
            if (perm !in pedidas) continue
            // v242: "acesso a todos os arquivos" só existe no Android 11+ (no Android 10 o armazenamento comum basta)
            if (op == "MANAGE_EXTERNAL_STORAGE" && Build.VERSION.SDK_INT < 30) continue
            val opStr = when (op) {
                "SYSTEM_ALERT_WINDOW" -> AppOpsManager.OPSTR_SYSTEM_ALERT_WINDOW
                "REQUEST_INSTALL_PACKAGES" -> "android:request_install_packages"
                else -> "android:manage_external_storage"
            }
            val modo = try {
                if (Build.VERSION.SDK_INT >= 29) aom.unsafeCheckOpNoThrow(opStr, uid, pi.packageName)
                else @Suppress("DEPRECATION") aom.checkOpNoThrow(opStr, uid, pi.packageName)
            } catch (_: Throwable) { -1 }
            // v242: o Android não deixa um app ler as permissões de OUTRO app (-1) — aí não dá para afirmar que falta;
            // quem confere esses é o shell (conferirPeloShell).
            if (modo == -1 && !proprio) { out += "?$op"; continue }
            if (modo != AppOpsManager.MODE_ALLOWED) out += op
        }
        return out
    }

    /** v242: confere pelo shell (appops get) o que o app não consegue ler dos outros apps. Devolve só o que falta de verdade. */
    private fun conferirPeloShell(ctx: Context, faltas: Map<String, List<String>>): Map<String, List<String>>? {
        val alvo = faltas.filterValues { it.isNotEmpty() }
        if (alvo.isEmpty()) return emptyMap()
        val sb = StringBuilder()
        for ((pkg, ops) in alvo) for (o in ops) { val op = o.removePrefix("?"); sb.append("echo \"@@ $pkg $op \$(appops get $pkg $op 2>&1 | tr '\\n' ' ')\"; ") }
        sb.append("echo UBYD_OK")
        val r = try { AdbShell.run(ctx, sb.toString(), 30000) } catch (_: Throwable) { null } ?: return null
        if (!r.output.contains("UBYD_OK")) return null
        val res = LinkedHashMap<String, MutableList<String>>()
        for (ln in r.output.lines()) {
            if (!ln.startsWith("@@ ")) continue
            val parts = ln.removePrefix("@@ ").split(' ', limit = 3)
            if (parts.size < 2) continue
            val pkg = parts[0]; val op = parts[1]; val txt = parts.getOrElse(2) { "" }
            val ok = Regex("$op: allow", RegexOption.IGNORE_CASE).containsMatchIn(txt) || txt.contains("allow;") || txt.trim().endsWith("allow")
            if (!ok) res.getOrPut(pkg) { ArrayList() }.add(op)
        }
        return res
    }

    fun nome(op: String) = NOME_ESPECIAL[op] ?: op

    /** Libera pelo shell as operações especiais de vários apps num comando só. true se o shell respondeu. */
    private fun liberarPeloShell(ctx: Context, faltas: Map<String, List<String>>): Boolean {
        if (faltas.isEmpty()) return true
        // v235: o ADB das centrais DesaySV (Chery) FECHA qualquer comando que contenha "install".
        // Então: o app vai pelo uid quando o pacote tem "install" no nome, e a operação de instalar apps
        // vai pelo número (66 = REQUEST_INSTALL_PACKAGES, fixo desde o Android 8).
        val desay = DesayBus.isDesay() || Store.isChery(ctx)
        val pm = ctx.packageManager
        val sb = StringBuilder()
        for ((pkg, ops0) in faltas) for (op in ops0.map { it.removePrefix("?") }) {
            val alvo = if (pkg.contains("install", true)) (try { pm.getApplicationInfo(pkg, 0).uid.toString() } catch (_: Throwable) { continue }) else pkg
            val opArg = if (op == "REQUEST_INSTALL_PACKAGES" && desay) "66" else op
            sb.append("appops set $alvo $opArg allow 2>/dev/null; ")
            if (op == "MANAGE_EXTERNAL_STORAGE" && alvo == pkg) sb.append("appops set --uid $pkg $op allow 2>/dev/null; ")
            // v241: também nos usuários 0 e 10 (carros Google/Automotive têm dois; o app pode estar em qualquer um)
            if (!desay && alvo == pkg) sb.append("for U in 0 10; do appops set --user \$U $pkg $op allow 2>/dev/null; done; ")
        }
        sb.append("echo UBYD_OK")
        val r = try { AdbShell.run(ctx, sb.toString(), 30000) } catch (_: Throwable) { null }
        return r?.output?.contains("UBYD_OK") == true
    }

    data class Relatorio(val texto: String, val faltando: Map<String, List<String>>, val shell: Boolean)

    /**
     * Aplica tudo em todos os apps de terceiros. Pode demorar alguns segundos (rodar fora da thread principal).
     * [usarShell]=false pula a tentativa de shell (ex.: chamado em sequência rápida).
     */
    fun aplicarTodos(ctx: Context, usarShell: Boolean = true): Relatorio {
        val app = ctx.applicationContext
        val sb = StringBuilder()
        val dono = souDono(app)
        sb.append("Device Owner: ").append(if (dono) "sim" else "NÃO").append('\n')
        if (dono) sb.append("Política AUTO_GRANT: ").append(if (politicaAuto(app)) "ok" else "falhou").append('\n')
        val apps = appsTerceiros(app)
        val faltas = LinkedHashMap<String, List<String>>()
        var tot = 0
        for (pi in apps) {
            tot += concederPerigosas(app, pi)
            val f = especiaisFaltando(app, pi)
            if (f.isNotEmpty()) faltas[pi.packageName] = f
        }
        sb.append("Apps verificados: ${apps.size} · permissões comuns concedidas: $tot\n")
        var shellOk = false
        if (faltas.isNotEmpty() && usarShell) {
            shellOk = liberarPeloShell(app, faltas)
            if (shellOk) {
                // confere de novo
                val rest = LinkedHashMap<String, List<String>>()
                for (pi in appsTerceiros(app)) { val f = especiaisFaltando(app, pi); if (f.isNotEmpty()) rest[pi.packageName] = f }
                faltas.clear(); faltas.putAll(rest)
            }
        }
        // v242: o que o app não consegue ler dos outros ("?op") é conferido pelo shell; sem shell, fica como "não confirmado"
        var naoConfirmado = 0
        if (faltas.values.any { l -> l.any { it.startsWith("?") } }) {
            val conf = if (usarShell) conferirPeloShell(app, faltas) else null
            if (conf != null) { faltas.clear(); faltas.putAll(conf) }
            else { naoConfirmado = faltas.values.sumOf { l -> l.count { it.startsWith("?") } }; val limpo = faltas.mapValues { e -> e.value.map { it.removePrefix("?") } }; faltas.clear(); faltas.putAll(limpo) }
        }
        sb.append("Shell (ADB local): ").append(if (shellOk) "ok — especiais liberadas e conferidas" else if (faltas.isEmpty()) "não precisou" else "indisponível").append('\n')
        if (naoConfirmado > 0) sb.append("Sem shell para conferir $naoConfirmado permissão(ões) especial(is) dos outros apps (listadas abaixo como faltando)\n")
        if (faltas.isEmpty()) sb.append("Permissões especiais: todas ok ✅\n")
        else {
            sb.append("Permissões especiais FALTANDO (precisam de shell ou de um toque no carro):\n")
            val pm = app.packageManager
            for ((pkg, ops) in faltas) {
                val lbl = try { pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString() } catch (_: Throwable) { pkg }
                sb.append("  • $lbl ($pkg): ${ops.joinToString(", ") { nome(it) }}\n")
            }
        }
        val txt = sb.toString()
        try { app.getSharedPreferences("ubyd", Context.MODE_PRIVATE).edit().putString("perm_rel", txt).putLong("perm_rel_t", System.currentTimeMillis()).apply() } catch (_: Throwable) {}
        return Relatorio(txt, faltas, shellOk)
    }

    /** v242: o shell respondeu na última aplicarUm (aí NUNCA se abre tela de ajuste — só relata). */
    @Volatile var ultimoShellOk = false

    /** Depois de instalar um app: comuns pelo DO + especiais pelo shell. Devolve o que ainda falta. */
    fun aplicarUm(ctx: Context, pkg: String): List<String> {
        val app = ctx.applicationContext
        val pi = try { app.packageManager.getPackageInfo(pkg, PackageManager.GET_PERMISSIONS) } catch (_: Throwable) { return emptyList() }
        politicaAuto(app)
        concederPerigosas(app, pi)
        var f = especiaisFaltando(app, pi)
        ultimoShellOk = false
        if (f.isNotEmpty() && liberarPeloShell(app, mapOf(pkg to f))) { ultimoShellOk = true; f = especiaisFaltando(app, pi) }
        // v242: o que o app não consegue ler é conferido pelo shell; sem shell, conta como faltando (abre a tela de ajuste)
        if (f.any { it.startsWith("?") }) f = conferirPeloShell(app, mapOf(pkg to f))?.get(pkg) ?: f.map { it.removePrefix("?") }
        return f
    }

    /** Intent da tela do sistema que libera a operação especial para o app (para o toque manual). */
    fun telaDeAjuste(pkg: String, op: String): Intent? {
        val uri = Uri.parse("package:$pkg")
        return when (op) {
            "REQUEST_INSTALL_PACKAGES" -> Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, uri)
            "MANAGE_EXTERNAL_STORAGE" -> if (Build.VERSION.SDK_INT >= 30) Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, uri) else null
            "SYSTEM_ALERT_WINDOW" -> Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, uri)
            else -> null
        }?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    /** Abre a tela de ajuste se ela existir nesta central. true se abriu. */
    fun abrirAjuste(ctx: Context, pkg: String, op: String): Boolean {
        val i = telaDeAjuste(pkg, op) ?: return false
        return try {
            if (i.resolveActivity(ctx.packageManager) == null) false else { ctx.startActivity(i); true }
        } catch (_: Throwable) { false }
    }
}
