package com.euler.catalog

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager

/**
 * v241 — "Limpar dados de apps desinstalados" (ideia do Sapo), em TODOS os usuários do Android.
 *
 *  • Nos carros Google há dois usuários (0 e 10). Desinstalar pela tela tira o app só do usuário em uso;
 *    no outro ele continua (com dados). Aqui: app de terceiros que NÃO está no usuário do app (o que o
 *    motorista usa) sai também dos outros usuários. Nunca mexe em app de sistema nem no próprio Upgrade Lab,
 *    e nunca remove o que ainda está instalado no usuário em uso.
 *  • Pastas que sobram em Android/data e Android/obb de apps que não existem mais (em nenhum usuário) são apagadas.
 *
 * Roda pelo botão da loja e, sozinho, logo depois que um app é desinstalado de verdade (com os dados).
 */
object Limpeza {
    private val PKG_RX = Regex("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+$")

    /** Limpeza geral. Chamar fora da thread principal. Devolve o relatório. */
    fun orfaos(ctx: Context): String {
        val app = ctx.applicationContext
        if (Store.isChery(app)) return "Chery: sem ADB — a limpeza precisa do shell."
        val eu = Platform.androidUserId()
        val p = app.packageName
        // só apps da loja (o catálogo) são tirados dos outros usuários — nunca algo instalado de propósito só no usuário 0
        val cat = try { Store.catalogPackages().filter { PKG_RX.matches(it) && it != p }.distinct() } catch (_: Throwable) { emptyList() }
        val sc = StringBuilder()
        sc.append("CAT=\"${cat.joinToString(" ")}\"; ")
        sc.append("ME=$eu; US=\$(pm list users 2>/dev/null | grep -o 'UserInfo{[0-9]*' | grep -o '[0-9]*' | tr '\\n' ' '); [ -z \"\$US\" ] && US=0; ")
        // 1) apps de terceiros nos OUTROS usuários que não estão no meu → desinstala deles
        sc.append("MEUS=\$(pm list packages -3 --user \$ME 2>/dev/null | sed 's/package://'); N1=0; ")
        sc.append("for U in \$US; do [ \$U = \$ME ] && continue; for P in \$(pm list packages -3 --user \$U 2>/dev/null | sed 's/package://'); do ")
        sc.append("[ \$P = $p ] && continue; echo \"\$MEUS\" | grep -qx \"\$P\" && continue; case \" \$CAT \" in *\" \$P \"*) ;; *) continue ;; esac; ")
        sc.append("pm uninstall --user \$U \$P >/dev/null 2>&1 && { N1=\$((N1+1)); echo \"APP \$P (usuário \$U)\"; }; done; done; ")
        // 2) pastas órfãs em Android/data e Android/obb (em qualquer usuário)
        sc.append("TODOS=\$(for U in \$US; do pm list packages -u --user \$U 2>/dev/null; done | sed 's/package://' | sort -u); N2=0; ")
        sc.append("for U in \$US; do for B in /storage/emulated/\$U/Android/data /storage/emulated/\$U/Android/obb /data/media/\$U/Android/data /data/media/\$U/Android/obb; do ")
        sc.append("[ -d \$B ] || continue; for D in \$B/*; do [ -d \"\$D\" ] || continue; P=\${D##*/}; case \$P in *.*) ;; *) continue ;; esac; ")
        sc.append("echo \"\$TODOS\" | grep -qx \"\$P\" && continue; rm -rf \"\$D\" 2>/dev/null && { N2=\$((N2+1)); echo \"PASTA \$D\"; }; done; done; done; ")
        sc.append("echo \"RES \$N1 \$N2\"; echo UBYD_OK")
        val r = try { AdbShell.run(app, sc.toString(), 120000) } catch (t: Throwable) { AdbShell.Result(false, "", t.message ?: "erro") }
        if (!r.output.contains("UBYD_OK")) return "Não consegui limpar: ${r.reason.ifBlank { r.output.take(160) }}"
        val res = Regex("RES (\\d+) (\\d+)").find(r.output)
        val n1 = res?.groupValues?.get(1) ?: "0"; val n2 = res?.groupValues?.get(2) ?: "0"
        val itens = r.output.lines().filter { it.startsWith("APP ") || it.startsWith("PASTA ") }
        val txt = buildString {
            append("LIMPEZA DE APPS DESINSTALADOS (v241)\n")
            append("Usuário em uso: $eu\n")
            append("Apps que tinham ficado em outro usuário: $n1\n")
            append("Pastas de dados órfãs apagadas: $n2\n")
            if (itens.isNotEmpty()) { append("\n"); itens.take(80).forEach { append("• ").append(it).append('\n') } }
            if (n1 == "0" && n2 == "0") append("\nNada para limpar ✅\n")
        }
        try { CrashReport.sendTexto(app, "info", "LIMPEZA DE APPS DESINSTALADOS", txt) } catch (_: Throwable) {}
        return txt
    }

    /** Depois que [pkg] foi desinstalado de verdade (com os dados) no usuário em uso: tira dos outros e limpa as pastas. */
    fun depoisDeDesinstalar(ctx: Context, pkg: String) {
        val app = ctx.applicationContext
        if (!PKG_RX.matches(pkg) || pkg == app.packageName) return
        if (Store.isChery(app)) return
        if (try { ModoRevisao.ativo(app) } catch (_: Throwable) { false }) return
        // ainda existe neste usuário (escondido/desativado) → não é desinstalação
        // (com MATCH_UNINSTALLED o Android devolve o app se ele existir em OUTRO usuário; FLAG_INSTALLED diz se é neste)
        val existe = try {
            val ai = app.packageManager.getApplicationInfo(pkg, PackageManager.MATCH_UNINSTALLED_PACKAGES)
            (ai.flags and android.content.pm.ApplicationInfo.FLAG_INSTALLED) != 0
        } catch (_: Throwable) { false }
        if (existe) return
        Thread {
            try {
                val r = AdbShell.run(app,
                    "for U in \$(pm list users 2>/dev/null | grep -o 'UserInfo{[0-9]*' | grep -o '[0-9]*'); do " +
                    "pm list packages -s --user \$U 2>/dev/null | grep -qx 'package:$pkg' && continue; " +
                    "pm uninstall --user \$U $pkg >/dev/null 2>&1 && echo \"removido do usuário \$U\"; " +
                    "rm -rf /storage/emulated/\$U/Android/data/$pkg /storage/emulated/\$U/Android/obb/$pkg /data/media/\$U/Android/data/$pkg /data/media/\$U/Android/obb/$pkg 2>/dev/null; done; echo UBYD_OK", 30000)
                VLog.add(app, "desinstalado $pkg → limpeza nos usuários: ${r.output.replace("UBYD_OK", "").trim().replace("\n", "; ").ifBlank { "só pastas" }}")
            } catch (_: Throwable) {}
        }.start()
    }

    /** Receiver para o MonitorService: só desinstalação de verdade (não atualização, não esconder). */
    fun aoRemover(ctx: Context, i: Intent) {
        if (i.action != Intent.ACTION_PACKAGE_FULLY_REMOVED && i.action != Intent.ACTION_PACKAGE_REMOVED) return
        if (i.getBooleanExtra(Intent.EXTRA_REPLACING, false)) return
        if (i.action == Intent.ACTION_PACKAGE_REMOVED && !i.getBooleanExtra(Intent.EXTRA_DATA_REMOVED, false)) return
        val pkg = i.data?.schemeSpecificPart ?: return
        depoisDeDesinstalar(ctx, pkg)
    }
}
