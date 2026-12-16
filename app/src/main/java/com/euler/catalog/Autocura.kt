package com.euler.catalog

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.provider.Settings

/**
 * v232 — AUTOCURA (roda no boot, ao subir o serviço e periodicamente; sempre fora da thread principal).
 *
 *  1) Permissões de todos os apps (Permissoes.aplicarTodos) — no máx. a cada 30 min (ou forçado).
 *  2) Guardião SEM shell: se o app tem WRITE_SECURE_SETTINGS (dada 1x pelo cabo), ele mesmo liga a
 *     própria acessibilidade — como o JConfig. Nos Chery, que não têm ADB local, é o que mantém o guardião.
 *  3) Se o shell (ADB local) estiver de pé: o app se dá, sozinho, tudo que só o shell dá
 *     (WRITE_SECURE_SETTINGS, PROJECT_MEDIA p/ o acesso remoto, sobrepor telas, segundo plano, fora da
 *     economia de bateria) e, na DesaySV, tenta deixar o ADB por rede fixo (persist.adb.tcp.port=5555).
 */
object Autocura {
    private const val PREF = "ubyd"
    @Volatile private var rodando = false

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)

    fun temWriteSecure(ctx: Context): Boolean =
        ctx.checkSelfPermission("android.permission.WRITE_SECURE_SETTINGS") == PackageManager.PERMISSION_GRANTED

    /** Liga o guardião (acessibilidade) gravando direto nas configurações. Precisa de WRITE_SECURE_SETTINGS. */
    fun ligarGuardiaoSemShell(ctx: Context): String {
        if (!temWriteSecure(ctx)) return "sem WRITE_SECURE_SETTINGS"
        return try {
            val cr = ctx.contentResolver
            val comp = ComponentName(ctx, AutostartService::class.java).flattenToString()
            val short = ComponentName(ctx, AutostartService::class.java).flattenToShortString()
            val cur = Settings.Secure.getString(cr, "enabled_accessibility_services") ?: ""
            val lista = cur.split(':').filter { it.isNotBlank() }
            if (lista.none { it.equals(comp, true) || it.equals(short, true) }) {
                Settings.Secure.putString(cr, "enabled_accessibility_services", (lista + comp).joinToString(":"))
            }
            if (Settings.Secure.getInt(cr, "accessibility_enabled", 0) != 1) Settings.Secure.putInt(cr, "accessibility_enabled", 1)
            "ok"
        } catch (t: Throwable) { "${t.javaClass.simpleName}: ${t.message}" }
    }

    fun guardiaoLigadoNasConfig(ctx: Context): Boolean = try {
        val cur = Settings.Secure.getString(ctx.contentResolver, "enabled_accessibility_services") ?: ""
        cur.contains(ComponentName(ctx, AutostartService::class.java).flattenToString(), true) ||
            cur.contains(ComponentName(ctx, AutostartService::class.java).flattenToShortString(), true)
    } catch (_: Throwable) { false }

    /** Comandos que só o shell faz; o app os roda sozinho quando consegue o ADB local. */
    fun configurarPeloShell(ctx: Context): String {
        val pkg = ctx.packageName
        val desay = DesayBus.isDesay() || Store.isChery(ctx)
        val cmd = StringBuilder()
            .append("pm grant $pkg android.permission.WRITE_SECURE_SETTINGS 2>&1; ")
            .append("appops set $pkg PROJECT_MEDIA allow 2>&1; ")
            .append("appops set $pkg SYSTEM_ALERT_WINDOW allow 2>&1; ")
            .append("appops set $pkg RUN_ANY_IN_BACKGROUND allow 2>&1; ")
            .append("appops set $pkg RUN_IN_BACKGROUND allow 2>&1; ")
            .append("appops set $pkg MANAGE_EXTERNAL_STORAGE allow 2>&1; ")
            .append("dumpsys deviceidle whitelist +$pkg 2>&1; ")
        if (desay) cmd.append("setprop persist.adb.tcp.port 5555 2>&1; echo PERSIST=\$(getprop persist.adb.tcp.port); ")
        cmd.append("echo UBYD_OK")
        val r = try { AdbShell.run(ctx, cmd.toString(), 20000) } catch (t: Throwable) { null }
        val out = r?.output ?: ""
        val res = when {
            r == null -> "falhou"
            out.contains("UBYD_OK") -> "ok" + (Regex("PERSIST=(\\S*)").find(out)?.groupValues?.get(1)?.let { " · porta fixa=" + it.ifBlank { "NÃO aceita" } } ?: "")
            else -> "sem shell (${r.reason})"
        }
        prefs(ctx).edit().putString("autocura_shell", res + " · " + java.text.SimpleDateFormat("dd/MM HH:mm", java.util.Locale.US).format(java.util.Date())).apply()
        return res
    }

    /** Roda tudo. [forcar] ignora o intervalo mínimo das permissões. */
    fun rodar(ctx: Context, forcar: Boolean = false): String {
        val app = ctx.applicationContext
        if (rodando) return "já rodando"
        rodando = true
        val sb = StringBuilder()
        try {
            // shell primeiro (ele pode dar o WRITE_SECURE_SETTINGS que o passo do guardião usa)
            val ultimoShell = prefs(app).getLong("autocura_shell_t", 0)
            if (forcar || System.currentTimeMillis() - ultimoShell > 6 * 3600_000L || !temWriteSecure(app)) {
                val r = configurarPeloShell(app)
                sb.append("Shell: ").append(r).append('\n')
                if (r.startsWith("ok")) prefs(app).edit().putLong("autocura_shell_t", System.currentTimeMillis()).apply()
            }
            if (!guardiaoLigadoNasConfig(app)) sb.append("Guardião sem shell: ").append(ligarGuardiaoSemShell(app)).append('\n')
            val ult = prefs(app).getLong("perm_rel_t", 0)
            if (forcar || System.currentTimeMillis() - ult > 30 * 60_000L) {
                sb.append(Permissoes.aplicarTodos(app).texto)
            }
        } catch (t: Throwable) {
            sb.append("erro: ${t.javaClass.simpleName} ${t.message}\n")
        } finally { rodando = false }
        return sb.toString()
    }

    fun rodarEmSegundoPlano(ctx: Context, forcar: Boolean = false) {
        val app = ctx.applicationContext
        try { Thread { try { rodar(app, forcar) } catch (_: Throwable) {} }.start() } catch (_: Throwable) {}
    }

    /** Estado resumido (para as varreduras). */
    fun estado(ctx: Context): String {
        val p = prefs(ctx)
        return "WRITE_SECURE_SETTINGS: ${if (temWriteSecure(ctx)) "concedida ✅" else "NÃO ❌ (dar pelo cabo: pm grant)"}\n" +
            "Guardião nas configurações: ${if (guardiaoLigadoNasConfig(ctx)) "ligado ✅" else "desligado ❌"}\n" +
            "Última configuração pelo shell: ${p.getString("autocura_shell", "nunca")}\n"
    }
}
