package com.euler.catalog

import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import dadb.AdbKeyPair
import dadb.Dadb
import java.io.File

/**
 * Shell com permissão de ADB, sem notebook.
 *
 * O app se conecta ao ADB do PRÓPRIO carro (127.0.0.1:5555) como cliente ADB — exatamente
 * o que outros apps de cluster fazem. Na primeira conexão o carro mostra "Permitir depuração
 * USB?"; ao tocar em "Sempre permitir", o app passa a ter shell e a chave fica autorizada.
 *
 * Tudo aqui é OPCIONAL. A loja funciona sem isto. Só é acionado quando o painel pede
 * (ex.: Setar Device Owner) ou, no futuro, para a função de cluster. Se a depuração não
 * estiver disponível (ex.: Sealion), falha de forma limpa, sem travar nada.
 */
object AdbShell {

    const val HOST = "127.0.0.1"
    const val PORT = 5555

    data class Result(val ok: Boolean, val output: String, val reason: String = "", val info: String = "")

    private fun admin(ctx: Context) = ComponentName(ctx, CatalogAdminReceiver::class.java)

    /** true se este app já é Device Owner. Não precisa de ADB para saber. */
    fun isDeviceOwner(ctx: Context): Boolean = try {
        (ctx.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager)
            .isDeviceOwnerApp(ctx.packageName)
    } catch (e: Exception) { false }

    /** Chave ADB do app (gerada uma vez e reaproveitada). É ela que o carro memoriza no "Sempre permitir". */
    private fun keyPair(ctx: Context): AdbKeyPair {
        val priv = File(ctx.filesDir, "adbkey")
        val pub = File(ctx.filesDir, "adbkey.pub")
        if (!priv.exists() || !pub.exists()) AdbKeyPair.generate(priv, pub)
        return AdbKeyPair.read(priv, pub)
    }

    /**
     * Roda um comando no shell do carro via ADB local.
     * O timeout é generoso de propósito: na primeira vez, dá tempo de tocar em "Sempre permitir".
     */
    fun run(ctx: Context, command: String, timeoutMs: Int = 45000): Result {
        var dadb: Dadb? = null
        return try {
            dadb = Dadb.create(HOST, PORT, keyPair(ctx), 4000, timeoutMs)
            val r = dadb.shell(command)
            val out = (r.output + r.errorOutput).trim()
            Result(r.exitCode == 0, out, if (r.exitCode == 0) "" else "exit ${r.exitCode}")
        } catch (e: Exception) {
            Result(false, "", adbError(e))
        } finally {
            try { dadb?.close() } catch (_: Exception) {}
        }
    }

    private fun adbError(e: Exception): String {
        val m = (e.message ?: e.javaClass.simpleName)
        return when {
            m.contains("refused", true) || m.contains("ECONNREFUSED", true) ->
                "ADB não está escutando na rede (depuração por TCP desligada)"
            m.contains("timeout", true) || m.contains("timed out", true) ->
                "sem resposta do ADB (autorização não concedida no carro?)"
            m.contains("reset", true) || m.contains("closed", true) ->
                "conexão ADB recusada (autorização negada?)"
            else -> m.take(160)
        }
    }

    /**
     * Define este app como Device Owner via ADB.
     * Requer depuração ligada e o carro sem contas/usuários extras.
     * Confere pelo estado real do sistema, não só pela saída do comando.
     */
    fun setDeviceOwner(ctx: Context): Result {
        if (isDeviceOwner(ctx)) return Result(true, "já era Device Owner")
        val comp = admin(ctx).flattenToShortString() // com.euler.catalog/.CatalogAdminReceiver
        val r = run(ctx, "dpm set-device-owner $comp")
        if (isDeviceOwner(ctx)) return Result(true, r.output.ifBlank { "Success" })
        // Não virou: se nem o shell respondeu, o motivo é o do ADB; senão, interpreta a saída do dpm.
        val reason = if (r.output.isBlank() && r.reason.isNotBlank()) r.reason else parseDpmError(r.output)
        // v172: diz QUAIS contas e QUAIS administradores impedem o Device Owner (vai pro painel e pro Diagnóstico)
        var inv = try { if (r.output.isBlank() && r.reason.isNotBlank()) null else inventarioDono(ctx) } catch (_: Throwable) { null }
        // v228: se as ÚNICAS contas forem a agenda do Bluetooth (pbapsink/pbapsinkfav — não somem ao
        // esquecer o celular), desliga o serviço da agenda, seta o Device Owner e SEMPRE religa no fim.
        if (inv != null && inv.contas.isNotEmpty() && inv.admins.isEmpty() && inv.donos.isEmpty() && inv.usuarios <= 1 &&
            inv.contas.all { it.longo.contains("pbapsink") }) {
            val bt = "com.android.bluetooth/com.android.bluetooth.pbapclient"
            run(ctx, "pm disable $bt.AuthenticationService >/dev/null 2>&1; pm disable $bt.AuthenticationFavService >/dev/null 2>&1; " +
                "sleep 3; dpm set-device-owner $comp; pm enable $bt.AuthenticationService >/dev/null 2>&1; pm enable $bt.AuthenticationFavService >/dev/null 2>&1", 60000)
            if (isDeviceOwner(ctx)) return Result(true, "Success (agenda do Bluetooth desligada só durante o Device Owner e religada)")
            inv = try { inventarioDono(ctx) } catch (_: Throwable) { inv }
        }
        val curto = inv?.let { i ->
            buildList {
                if (i.contas.isNotEmpty()) add("contas: " + i.contas.joinToString(", ") { it.curto })
                if (i.admins.isNotEmpty()) add("admins: " + i.admins.joinToString(", "))
                if (i.donos.isNotEmpty()) add(i.donos.joinToString(", "))
                if (i.usuarios > 1) add("${i.usuarios} usuários")
            }.joinToString(" · ")
        } ?: ""
        val info = inv?.let { i ->
            buildString {
                append("Erro do Android: ").append(r.output.trim().lines().firstOrNull { it.contains("Exception", true) || it.contains("Error", true) } ?: r.output.trim().take(300)).append('\n')
                append("Motivo: ").append(reason).append('\n')
                append("\nCONTAS CADASTRADAS (${i.contas.size}):\n")
                if (i.contas.isEmpty()) append("  nenhuma\n") else i.contas.forEach { append("  • ").append(it.longo).append('\n') }
                append("\nADMINISTRADORES DO DISPOSITIVO ATIVOS (${i.admins.size}):\n")
                if (i.admins.isEmpty()) append("  nenhum\n") else i.admins.forEach { append("  • ").append(it).append('\n') }
                if (i.donos.isNotEmpty()) { append("\nDONOS JÁ DEFINIDOS:\n"); i.donos.forEach { append("  • ").append(it).append('\n') } }
                append("\nUSUÁRIOS NO CARRO (${i.usuarios}):\n").append(i.usuariosTxt.prependIndent("  ")).append('\n')
                append("\nO que fazer: remova as contas listadas (Configurações > Contas, em cada usuário) e desative os administradores listados (Configurações > Segurança > Apps de administração), depois tente de novo.")
            }
        } ?: ""
        return Result(false, r.output, if (curto.isNotBlank()) "$reason — $curto" else reason, info)
    }

    data class Conta(val curto: String, val longo: String)
    data class Inventario(val contas: List<Conta>, val admins: List<String>, val donos: List<String>, val usuarios: Int, val usuariosTxt: String)

    /** Contas (de todos os usuários), administradores ativos e donos atuais — pelo shell. */
    fun inventarioDono(ctx: Context): Inventario {
        val pm = ctx.packageManager
        // tipo de conta -> app (pelos autenticadores registrados)
        val donoDoTipo = HashMap<String, String>()
        try {
            for (a in android.accounts.AccountManager.get(ctx).authenticatorTypes) {
                val lbl = try { pm.getApplicationLabel(pm.getApplicationInfo(a.packageName, 0)).toString() } catch (_: Throwable) { a.packageName }
                donoDoTipo[a.type] = lbl
            }
        } catch (_: Throwable) {}
        fun nomeTipo(t: String): String = donoDoTipo[t] ?: when {
            t == "com.google" -> "Google (YouTube, Play, Gmail)"
            t.contains("spotify") -> "Spotify"
            t.contains("whatsapp") -> "WhatsApp"
            t.contains("byd", true) -> "BYD"
            t.contains("amazon") -> "Amazon"
            t.contains("microsoft") || t.contains("outlook") -> "Microsoft"
            t.contains("facebook") -> "Facebook"
            t.contains("telegram") -> "Telegram"
            else -> t
        }
        val dAcc = run(ctx, "dumpsys account 2>/dev/null", 15000).output
        val contas = ArrayList<Conta>()
        var userAtual = ""
        for (ln in dAcc.lines()) {
            Regex("User UserInfo\\{(\\d+):([^:}]*)").find(ln)?.let { userAtual = "usuário ${it.groupValues[1]}" + (if (it.groupValues[2].isNotBlank()) " (${it.groupValues[2]})" else "") }
            Regex("Account \\{name=([^,]*), type=([^}]*)\\}").find(ln)?.let { m ->
                val nome = m.groupValues[1].trim(); val tipo = m.groupValues[2].trim()
                val c = Conta("${nomeTipo(tipo)}: $nome", "${nomeTipo(tipo)} — $nome  [tipo $tipo${if (userAtual.isNotBlank()) ", $userAtual" else ""}]")
                if (contas.none { it.longo == c.longo }) contas += c
            }
        }
        val dPol = run(ctx, "dumpsys device_policy 2>/dev/null", 15000).output
        val admins = LinkedHashSet<String>(); val donos = LinkedHashSet<String>()
        var emAdmins = false; var userAdm = ""
        for (raw in dPol.lines()) {
            val ln = raw.trim()
            Regex("(?i)Enabled Device Admins \\(User (\\d+)").find(ln)?.let { emAdmins = true; userAdm = it.groupValues[1]; return@let }
            if (ln.startsWith("Device Owner", true) || ln.startsWith("Profile Owner", true)) {
                emAdmins = false
                val comp = Regex("ComponentInfo\\{([^}]+)\\}").find(raw)?.groupValues?.get(1)
                    ?: dPol.lines().dropWhile { it.trim() != ln }.drop(1).take(4).firstNotNullOfOrNull { Regex("(?:admin=)?ComponentInfo\\{([^}]+)\\}").find(it)?.groupValues?.get(1) }
                if (comp != null) donos += "${ln.substringBefore(':').trim()}: ${rotulo(pm, comp)}"
                continue
            }
            if (emAdmins) {
                val m = Regex("^([a-zA-Z0-9_.]+)/([a-zA-Z0-9_.\$]+):?$").find(ln)
                if (m != null) admins += rotulo(pm, ln.trimEnd(':')) + (if (userAdm.isNotBlank()) " (usuário $userAdm)" else "")
                else if (ln.isNotEmpty() && !ln.contains('=') && !ln.contains('/') && !ln.startsWith("policies", true) && ln.endsWith(":")) emAdmins = false
            }
        }
        val users = run(ctx, "pm list users 2>/dev/null", 8000).output
        val nUsers = Regex("UserInfo\\{").findAll(users).count()
        return Inventario(contas, admins.toList(), donos.toList(), nUsers, users.trim())
    }

    private fun rotulo(pm: android.content.pm.PackageManager, comp: String): String {
        val pkg = comp.substringBefore('/')
        val lbl = try { pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString() } catch (_: Throwable) { null }
        return if (lbl != null && lbl != pkg) "$lbl ($comp)" else comp
    }

    /**
     * Re-habilita a inicialização automática deste app na whitelist do BYD, de forma silenciosa.
     * O BYD zera essa whitelist a cada instalação, então isto roda depois de cada atualização.
     * Tenta todos os caminhos que o BYD usa, numa sessão só; sucesso = o shell rodou a sequência.
     */
    fun enableAutostart(ctx: Context): Result = enableAutostartFor(ctx, listOf(ctx.packageName))

    /** Conjunto COMPLETO de autostart (appops + deviceidle + whitelist BYD + ssc_whitelist) para
     *  um ou vários pacotes. É o mesmo que o Upgrade Lab usa — por isso microG/Equalizer precisam dele
     *  inteiro (o loop antigo do modo revisão não punha o ssc_whitelist, então neles não colava). */
    fun enableAutostartFor(ctx: Context, pkgs: List<String>): Result {
        val lista = pkgs.filter { it.isNotBlank() }.distinct()
        if (lista.isEmpty()) return Result(true, "")
        val sb = StringBuilder()
        for (pkg in lista) {
            sb.append("cmd appops set $pkg AUTO_START allow 2>/dev/null ; ")
            sb.append("cmd appops set $pkg BOOT_COMPLETED allow 2>/dev/null ; ")
            sb.append("appops set $pkg RUN_IN_BACKGROUND allow 2>/dev/null ; ")
            sb.append("appops set $pkg RUN_ANY_IN_BACKGROUND allow 2>/dev/null ; ")
            sb.append("appops set $pkg WAKE_LOCK allow 2>/dev/null ; ")
            sb.append("dumpsys deviceidle whitelist +$pkg 2>/dev/null ; ")
            sb.append("content call --uri content://com.byd.appstartup/whitelist --method add --arg '$pkg' 2>/dev/null ; ")
            sb.append(sscAppend("secure", pkg)).append(" ; ")
            sb.append(sscAppend("global", pkg)).append(" ; ")
        }
        sb.append("echo UBYD_OK")
        val r = run(ctx, sb.toString(), 45000)
        return if (r.output.contains("UBYD_OK")) Result(true, r.output) else Result(false, r.output, r.reason)
    }

    /** Acrescenta o pacote à ssc_whitelist (secure/global) sem duplicar, tratando "null". */
    private fun sscAppend(ns: String, pkg: String): String =
        "CUR=\$(settings get $ns ssc_whitelist); [ \"\$CUR\" = null ] && CUR=; case \",\$CUR,\" in *,$pkg,*) ;; *) settings put $ns ssc_whitelist \"\${CUR:+\$CUR,}$pkg\" ;; esac 2>/dev/null"

    /**
     * Liga, em silêncio, o serviço de acessibilidade do Upgrade Lab (usado pra religar o início
     * automático após updates). Só funciona com shell (WRITE_SECURE_SETTINGS). Idempotente.
     */
    fun enableAccessibilityService(ctx: Context): Result {
        val comp = ComponentName(ctx, AutostartService::class.java).flattenToString() // com.euler.catalog/com.euler.catalog.AutostartService
        val cmds = listOf(
            "CUR=\$(settings get secure enabled_accessibility_services); [ \"\$CUR\" = null ] && CUR=; case \":\$CUR:\" in *:$comp:*) ;; *) settings put secure enabled_accessibility_services \"\${CUR:+\$CUR:}$comp\" ;; esac 2>/dev/null",
            "settings put secure accessibility_enabled 1 2>/dev/null",
            "echo UBYD_OK"
        )
        val r = run(ctx, cmds.joinToString(" ; "), 15000)
        return if (r.output.contains("UBYD_OK")) Result(true, r.output) else Result(false, r.output, r.reason)
    }

    /**
     * O serviço está marcado como ligado nas configurações mas o Android não o reconectou (comum logo
     * após uma atualização): tira e recoloca na lista, o que força o sistema a reconectar.
     */
    fun rebindAccessibilityService(ctx: Context): Result {
        val comp = ComponentName(ctx, AutostartService::class.java).flattenToString()
        val short = ComponentName(ctx, AutostartService::class.java).flattenToShortString()
        val cmds = listOf(
            "CUR=\$(settings get secure enabled_accessibility_services); [ \"\$CUR\" = null ] && CUR=",
            "REST=\$(echo \"\$CUR\" | tr ':' '\\n' | grep -v -x -e '$comp' -e '$short' | grep -v '^\$' | paste -sd ':' -)",
            "settings put secure enabled_accessibility_services \"\$REST\"",
            "sleep 1",
            "settings put secure enabled_accessibility_services \"\${REST:+\$REST:}$comp\"",
            "settings put secure accessibility_enabled 1",
            "echo UBYD_OK"
        )
        val r = run(ctx, cmds.joinToString(" ; "), 20000)
        return if (r.output.contains("UBYD_OK")) Result(true, r.output) else Result(false, r.output, r.reason)
    }

    // ---------- VIGIA (carro desligado) — teste v70 ----------
    private const val VIGIA_LOG = "/data/local/tmp/ubyd_vigia.log"
    private const val VIGIA_CLS = "com.euler.catalog.AccDaemon"
    // Padrão para pkill/pgrep que NÃO casa com o próprio comando do shell (senão o pkill mata o shell que o roda).
    private const val VIGIA_PAT = "'[A]ccDaemon'"

    /** Inicia o processo que segura a multimídia acordada por [minutes] minutos (roda como shell, fora do app). */
    fun startVigia(ctx: Context, minutes: Int, heartbeat: String = ""): Result {
        val apk = ctx.applicationInfo.sourceDir
        val cmd = "pkill -f $VIGIA_PAT 2>/dev/null; rm -f $VIGIA_LOG; " +
            "C=com.euler.catalog.Acc; (CLASSPATH=$apk setsid nohup app_process /system/bin ${'$'}{C}Daemon $minutes $heartbeat >/dev/null 2>&1 &) ; " +
            "sleep 3; cat $VIGIA_LOG 2>/dev/null; pgrep -f $VIGIA_PAT >/dev/null && echo UBYD_RUNNING; echo UBYD_OK"
        val r = run(ctx, cmd, 20000)
        return if (r.output.contains("UBYD_RUNNING")) Result(true, r.output.replace("UBYD_RUNNING", "").replace("UBYD_OK", "").trim())
        else Result(false, r.output.replace("UBYD_OK", "").trim(), r.reason)
    }

    fun stopVigia(ctx: Context): Result {
        val r = run(ctx, "pkill -f $VIGIA_PAT 2>/dev/null; sleep 1; pgrep -f $VIGIA_PAT >/dev/null && echo AINDA_RODANDO || echo parada; tail -3 $VIGIA_LOG 2>/dev/null", 15000)
        return Result(!r.output.contains("AINDA_RODANDO"), r.output.trim(), r.reason)
    }

    // ---- Guardião (v83): processo do shell que religa o monitoramento se a BYD matar o app ao desligar o carro.
    private const val WD = "/data/local/tmp/ubyd_wd"
    private const val GUARD_VER = 4   // v227: sobe quando o script do guardião muda (força a troca)
    fun startGuard(ctx: Context): Result {
        val p = ctx.packageName
        val script = listOf(
            "#!/system/bin/sh",
            "P=$p; L=$WD.log",
            "[ -f $WD.pid ] && kill \$(cat $WD.pid) 2>/dev/null",
            "echo \$\$ > $WD.pid; rm -f $WD.stop; echo $GUARD_VER > $WD.ver",
            "[ -f \$L ] && [ \$(wc -c < \$L) -gt 40000 ] && tail -n 100 \$L > \$L.t && mv \$L.t \$L",
            "echo \"\$(date +%d/%m\\ %T) guardião iniciado\" >> \$L",
            "dumpsys deviceidle whitelist +\$P >/dev/null 2>&1",
            "for o in RUN_IN_BACKGROUND RUN_ANY_IN_BACKGROUND WAKE_LOCK AUTO_START BOOT_COMPLETED; do cmd appops set \$P \$o allow >/dev/null 2>&1; done",
            // v228: lista de "não matar" da BYD (achada no EvSound). Só ACRESCENTA, e só se a lista já existir.
            "for T in global secure; do W=\$(settings get \$T ssc_whitelist 2>/dev/null); case \"\$W\" in ''|null) ;; *\$P*) ;; *) settings put \$T ssc_whitelist \"\$W,\$P\" >/dev/null 2>&1 ;; esac; done",
            // v228: armazenamento para as gravações irem para /Gravações (e não para a pasta escondida do app).
            "pm grant \$P android.permission.WRITE_EXTERNAL_STORAGE >/dev/null 2>&1; pm grant \$P android.permission.READ_EXTERNAL_STORAGE >/dev/null 2>&1; cmd appops set \$P MANAGE_EXTERNAL_STORAGE allow >/dev/null 2>&1; cmd appops set \$P WRITE_EXTERNAL_STORAGE allow >/dev/null 2>&1",
            "n=0",
            "while true; do",
            "  [ -f $WD.stop ] && { echo \"\$(date +%T) guardião parado\" >> \$L; rm -f $WD.pid; exit 0; }",
            "  if ! pidof \$P >/dev/null 2>&1; then echo \"\$(date +%T) app encerrado pela BYD -> religando\" >> \$L; am start-foreground-service -n \$P/.MonitorService >/dev/null 2>&1 || am startservice -n \$P/.MonitorService >/dev/null 2>&1; " +
                // v231: no Mini a BYD matava o serviço religado em segundos (3 h offline com o guardião tentando a
                // cada 5 s), mas abrir o app pela tela funcionava na hora. Se o serviço sozinho não pegou, abre a
                // WakeActivity (invisível: sobe o serviço e fecha) — no máximo 1x por minuto.
                "sleep 2; if ! pidof \$P >/dev/null 2>&1; then T=\$(date +%s); if [ \$((T - \${WK:-0})) -ge 60 ]; then WK=\$T; echo \"\$(date +%T) serviço não pegou -> abrindo pela tela invisível\" >> \$L; am start -n \$P/.WakeActivity >/dev/null 2>&1; fi; fi; fi",
            // A cada ~150 s: reafirma que o AutostartService (acessibilidade) continua habilitado.
            // É o único resgate que sobra depois que a central REINICIA e a ROM deixa o app em
            // force-stop (jobs/alarmes caem, o guardião do shell morre no reboot): com a acessibilidade
            // ligada, o sistema RE-VINCULA o AutostartService sozinho no próximo boot -> ele sobe o
            // serviço de novo. Append seguro: só adiciona nossa linha se ela não estiver lá.
            // v227: serviço "órfão" — o Android guarda o MonitorService como existente, mas sem processo
            // (dumpsys: app=null) e nunca o reinicia. Visto 2x seguidas (30 s) → derruba o registro e recria.
            "  if [ \$((n % 6)) -eq 3 ]; then if dumpsys activity services \$P 2>/dev/null | grep -A12 '/.MonitorService}' | grep -q 'app=null'; then if [ -n \"\$ORF\" ]; then echo \"\$(date +%T) serviço órfão (app=null) -> recriando\" >> \$L; am stopservice -n \$P/.MonitorService >/dev/null 2>&1; sleep 2; am start-foreground-service -n \$P/.MonitorService >/dev/null 2>&1 || am startservice -n \$P/.MonitorService >/dev/null 2>&1; ORF=; else ORF=1; fi; else ORF=; fi; fi",
            "  n=\$((n+1)); [ \$((n % 30)) -eq 0 ] && { echo \"\$(date +%T) guardião ok\" >> \$L; AC=\$P/com.euler.catalog.AutostartService; CUR=\$(settings get secure enabled_accessibility_services 2>/dev/null); [ \"\$CUR\" = null ] && CUR=; case \":\$CUR:\" in *:\$AC:*) ;; *) settings put secure enabled_accessibility_services \"\${CUR:+\$CUR:}\$AC\" 2>/dev/null; settings put secure accessibility_enabled 1 2>/dev/null; echo \"\$(date +%T) acessibilidade reafirmada\" >> \$L ;; esac; pm path \$P >/dev/null 2>&1 || exit 0; }",
            "  sleep 5",
            "done").joinToString("\n")
        val cmd = "cat > $WD.sh <<'UBYDEOF'\n$script\nUBYDEOF\nchmod 755 $WD.sh; (setsid nohup sh $WD.sh >/dev/null 2>&1 &); sleep 1; cat $WD.pid 2>/dev/null; echo UBYD_OK"
        return run(ctx, cmd, 20000)
    }
    /** (Re)inicia o guardião só se ele não estiver rodando — evita abrir shell à toa a cada tick. */
    fun ensureGuard(ctx: Context): Result {
        // v227: guardião de versão antiga (sem a checagem de serviço órfão) é trocado pelo novo.
        val chk = run(ctx, "rm -f $WD.stop; [ -f $WD.pid ] && kill -0 \$(cat $WD.pid) 2>/dev/null && [ \"\$(cat $WD.ver 2>/dev/null)\" = $GUARD_VER ] && echo UBYD_RUN || echo UBYD_DEAD", 10000)
        return if (chk.output.contains("UBYD_RUN")) Result(true, "guardião já rodando")
        else startGuard(ctx)
    }

    fun stopGuard(ctx: Context): Result = run(ctx, "touch $WD.stop; echo UBYD_OK", 10000)
    fun guardLog(ctx: Context): String = run(ctx, "tail -n 25 $WD.log 2>/dev/null; [ -f $WD.pid ] && kill -0 \$(cat $WD.pid) 2>/dev/null && echo '● guardião rodando' || echo '○ guardião parado'", 10000).output

    /** v179: no DiLink5/Google o app roda no usuário 10; sem --user o pm grant cai no usuário 0 e
     *  não cola. Devolve " --user N" só nos carros Google; "" nos demais (não muda o BYD simples). */
    fun userArg(ctx: Context): String = try {
        if (Store.isGoogle(ctx)) { val u = Platform.androidUserId(); if (u != 0) " --user $u" else "" } else ""
    } catch (_: Throwable) { "" }

    /** Controles do carro (v73): roda CarCtl como shell e devolve a linha de resultado. */
    fun carCtl(ctx: Context, args: String): Result {
        // v212: Geely EX2 (ECARX/Flyme) não tem BYDAuto — vai pela API android.car (CarGeely).
        if (Store.isGeely(ctx)) {
            val out = try { CarGeely.cmd(ctx, args) } catch (e: Throwable) { "ERRO ${e.message}" }
            return Result(!out.startsWith("ERRO"), out)
        }
        val cmd = args.trim().substringBefore(' ')
        if (cmd !in CarCtl.SHELL_CMDS) {
            // v186: se este carro já mostrou que o app não tem permissão (ex.: Denza) e o shell tem,
            // vai direto pelo shell (mais rápido, sem 3 tentativas locais).
            if (ctlViaShell(ctx)) { val s = carCtlShell(ctx, args); if (s.ok) return s }
            // Ar/janelas: no próprio app. Se faltar permissão, concede pelo ADB e tenta de novo.
            var out = CarCtl.local(ctx, args)
            if (out.contains("aparelho não abriu") || out.contains("Security")) {
                try { BydUnlock.apply(ctx) } catch (_: Throwable) {}
                out = CarCtl.local(ctx, args)
            }
            if (out.contains("aparelho não abriu") || out.contains("Security")) {
                run(ctx, CarCtl.PERMS.joinToString("; ") { "pm grant${userArg(ctx)} ${ctx.packageName} android.permission.$it 2>/dev/null" } + "; echo ok", 15000)
                out = CarCtl.local(ctx, args)
            }
            val bad = out.startsWith("ERRO") || out.contains("aparelho não abriu") || out.contains("não existe") || out.contains("Exception")
            if (!bad) return Result(true, out)
            // v186: o app não tem a permissão da BYD (Denza/DiLink novos) → mesmo comando pelo SHELL,
            // que tem mais privilégio (igual trava/SOH). Se funcionar, lembra para as próximas vezes.
            if (out.contains("Security") || out.contains("permission", true) || out.contains("aparelho não abriu")) {
                val s = carCtlShell(ctx, args)
                if (s.ok) { setCtlViaShell(ctx, true); return Result(true, s.output + " (via shell)") }
                return Result(false, "$out | shell: ${s.output.take(160)}")
            }
            return Result(false, out)
        }
        return carCtlShell(ctx, args)
    }

    /** v186: roda o CarCtl como processo do shell (app_process), com mais privilégio que o app. */
    fun carCtlShell(ctx: Context, args: String): Result {
        val apk = ctx.applicationInfo.sourceDir
        val r = run(ctx, "CLASSPATH=$apk app_process /system/bin com.euler.catalog.CarCtl $args 2>&1 | tail -15", 25000)
        val line = r.output.lines().firstOrNull { it.startsWith("UBYD_RES ") }?.removePrefix("UBYD_RES ")
        if (line == null) return Result(false, r.output.trim(), r.reason)
        val bad = line.startsWith("ERRO") || line.contains("aparelho não abriu") || line.contains("não existe") || line.contains("Security") || line.contains("Exception")
        return Result(!bad, line)
    }

    /** v186: carro em que os comandos da BYD só funcionam pelo shell (aprendido sozinho; Denza já começa assim). */
    fun ctlViaShell(ctx: Context): Boolean =
        ctx.getSharedPreferences("ubyd", Context.MODE_PRIVATE).getBoolean("ctl_shell", false) || Store.isDenza(ctx)
    fun setCtlViaShell(ctx: Context, v: Boolean) { ctx.getSharedPreferences("ubyd", Context.MODE_PRIVATE).edit().putBoolean("ctl_shell", v).apply() }

    /** true = processo da vigia vivo; null = não deu pra perguntar (sem ADB). */
    fun vigiaRunning(ctx: Context): Boolean? {
        val r = run(ctx, "pgrep -f $VIGIA_PAT >/dev/null && echo UBYD_SIM || echo UBYD_NAO", 12000)
        return when { r.output.contains("UBYD_SIM") -> true; r.output.contains("UBYD_NAO") -> false; else -> null }
    }

    fun vigiaStatus(ctx: Context): Result {
        val r = run(ctx, "pgrep -f $VIGIA_PAT >/dev/null && echo '● RODANDO' || echo '○ PARADA'; tail -12 $VIGIA_LOG 2>/dev/null", 15000)
        return Result(true, r.output.trim(), r.reason)
    }

    /** Abre a tela de início automático da BYD pelo shell (fallback quando o Context não consegue). */
    fun openAutostartPage(ctx: Context): Result {
        val cmds = listOf(
            "am start -n com.byd.appstartmanagement/.frame.AppStartManagement 2>/dev/null",
            "am start -n com.byd.appstartmanagement/.AppStartManagement 2>/dev/null",
            "am start -n com.byd.setting/.activity.AutoStartActivity 2>/dev/null",
            "echo UBYD_OK"
        )
        return run(ctx, cmds.joinToString(" ; "), 12000)
    }

    /** Lê o estado atual do início automático (pra diagnóstico). */
    fun autostartState(ctx: Context): String {
        val pkg = ctx.packageName
        val cmd = "echo 'appops AUTO_START:'; cmd appops get $pkg AUTO_START 2>&1; " +
                  "echo 'appops BOOT_COMPLETED:'; cmd appops get $pkg BOOT_COMPLETED 2>&1; " +
                  "echo 'ssc_whitelist(secure):'; settings get secure ssc_whitelist 2>&1; " +
                  "echo 'ssc_whitelist(global):'; settings get global ssc_whitelist 2>&1; " +
                  "echo 'byd whitelist:'; content query --uri content://com.byd.appstartup/whitelist 2>&1 | head -40; " +
                  "echo 'a11y enabled:'; settings get secure enabled_accessibility_services 2>&1"
        return run(ctx, cmd, 15000).output
    }

    /** Concede a permissão de "sobrepor outras telas" a este app, silenciosamente, via ADB. */
    fun grantOverlay(ctx: Context): Result {
        val pkg = ctx.packageName
        return run(ctx, "appops set $pkg SYSTEM_ALERT_WINDOW allow 2>/dev/null ; echo UBYD_OK", 15000)
            .let { if (it.output.contains("UBYD_OK")) Result(true, it.output) else it }
    }

    /** Esconde as barras superior e inferior da multimídia (modo imersivo). Precisa de shell. */
    fun hideBars(ctx: Context): Result {
        val r = run(ctx, "settings put global policy_control immersive.full=* 2>&1 ; echo UBYD_OK", 10000)
        return if (r.output.contains("UBYD_OK") && !r.output.contains("Error", true) && !r.output.contains("Exception", true))
            Result(true, r.output) else Result(false, r.output, r.reason.ifBlank { r.output.take(120) })
    }

    /** Restaura as barras superior e inferior. */
    fun showBars(ctx: Context): Result {
        val r = run(ctx, "settings put global policy_control null 2>&1 ; echo UBYD_OK", 10000)
        return if (r.output.contains("UBYD_OK") && !r.output.contains("Error", true) && !r.output.contains("Exception", true))
            Result(true, r.output) else Result(false, r.output, r.reason.ifBlank { r.output.take(120) })
    }

    /** Libera a permissão de instalar apps (REQUEST_INSTALL_PACKAGES) para um pacote, via shell.
     *  Usado nos carros com sistema Google, onde não há Device Owner pra conceder isso. */
    fun grantInstallPermission(ctx: Context, pkg: String): Result {
        val cmd =
            "appops set $pkg REQUEST_INSTALL_PACKAGES allow 2>&1; " +
            "cmd appops set $pkg REQUEST_INSTALL_PACKAGES allow 2>/dev/null; " +
            "echo UBYD_OK"
        val r = run(ctx, cmd, 15000)
        return if (r.output.contains("UBYD_OK") && !r.output.contains("Exception", true))
            Result(true, r.output) else Result(false, r.output, r.reason.ifBlank { r.output.take(120) })
    }

    /** Injeta os 3 ajustes de janela flutuante (freeform) que o Taskbar precisa p/ vídeo em movimento. */
    fun enableTaskbarFreeform(ctx: Context): Result {
        val cmd =
            "settings put global enable_freeform_support 1 2>&1; " +
            "settings put global force_resizable_activities 1 2>&1; " +
            "settings put secure freeform_window_management 1 2>&1; " +
            "echo UBYD_OK"
        val r = run(ctx, cmd, 15000)
        return if (r.output.contains("UBYD_OK") && !r.output.contains("Exception", true))
            Result(true, r.output) else Result(false, r.output, r.reason.ifBlank { r.output.take(120) })
    }

    /** Descobre o launcher (app da home) e copia o(s) APK(s) dele para /sdcard/Download. */
    /** Copia o(s) APK(s) de um ou vários pacotes para /sdcard/Download/<pacote>.apk. */
    fun extractByPackages(ctx: Context, pkgs: List<String>): Result {
        val lista = pkgs.filter { it.isNotBlank() }.distinct()
        if (lista.isEmpty()) return Result(false, "", "sem pacotes")
        val sb = StringBuilder("mkdir -p /sdcard/Download 2>/dev/null; ")
        for (p in lista) {
            sb.append("i=0; for ap in \$(pm path '").append(p).append("' 2>/dev/null | sed 's/package://'); do ")
            sb.append("if [ \$i -eq 0 ]; then cp \"\$ap\" \"/sdcard/Download/").append(p).append(".apk\" 2>&1; ")
            sb.append("else cp \"\$ap\" \"/sdcard/Download/").append(p).append("_\$i.apk\" 2>&1; fi; i=\$((i+1)); done; ")
        }
        sb.append("echo 'Arquivos em Download:'; ls -la /sdcard/Download/*.apk 2>&1 | tail -30")
        return run(ctx, sb.toString(), 30000)
    }

    fun extractLauncher(ctx: Context): Result {
        val cmd =
            "L=\$(cmd package resolve-activity --brief -a android.intent.action.MAIN -c android.intent.category.HOME 2>/dev/null | grep / | head -1); " +
            "PKG=\${L%%/*}; " +
            "if [ -z \"\$PKG\" ]; then echo 'NAO_ACHEI_LAUNCHER'; else " +
            "mkdir -p /sdcard/Download 2>/dev/null; i=0; " +
            "for p in \$(pm path \"\$PKG\" | sed 's/package://'); do " +
            "if [ \$i -eq 0 ]; then cp \"\$p\" \"/sdcard/Download/launcher_\$PKG.apk\" 2>&1; " +
            "else cp \"\$p\" \"/sdcard/Download/launcher_\${PKG}_\$i.apk\" 2>&1; fi; i=\$((i+1)); done; " +
            "echo \"Launcher: \$PKG\"; echo 'Arquivos em Download:'; ls -la /sdcard/Download/launcher_* 2>&1; fi"
        return run(ctx, cmd, 25000)
    }

    /** Copia os APKs dos apps do cluster (containerservice + clusterdebug) para /sdcard/Download. */
    fun extractClusterApks(ctx: Context): Result {
        val cmd =
            "mkdir -p /sdcard/Download 2>/dev/null; " +
            "for PKG in com.xdja.containerservice com.byd.clusterdebug; do " +
            "P=\$(pm path \"\$PKG\" 2>/dev/null | sed 's/package://' | head -1); " +
            "if [ -z \"\$P\" ]; then echo \"\$PKG: NAO INSTALADO\"; else " +
            "i=0; for p in \$(pm path \"\$PKG\" | sed 's/package://'); do " +
            "if [ \$i -eq 0 ]; then cp \"\$p\" \"/sdcard/Download/cluster_\$PKG.apk\" 2>&1; " +
            "else cp \"\$p\" \"/sdcard/Download/cluster_\${PKG}_\$i.apk\" 2>&1; fi; i=\$((i+1)); done; " +
            "echo \"\$PKG: ok\"; fi; done; " +
            "echo 'Arquivos em Download:'; ls -la /sdcard/Download/cluster_* 2>&1"
        return run(ctx, cmd, 30000)
    }

    /**
     * Reinício controlado da central (último recurso).
     * Sempre funciona para liberar o microfone. Pensado para o carro PARADO — não deve ser automático.
     */
    fun rebootUnit(ctx: Context): Result {
        // svc power reboot usa a permissão REBOOT já concedida ao shell; reboot puro é o fallback.
        val r = run(ctx, "(svc power reboot 2>&1 || reboot 2>&1) ; echo UBYD_OK", 15000)
        // Se a central reiniciar, a conexão cai antes do echo — tratamos timeout/queda como sucesso.
        val ok = r.output.contains("UBYD_OK") || r.reason.contains("sem resposta", true) ||
                 r.reason.contains("closed", true) || r.reason.contains("reset", true)
        return Result(ok, if (ok) "Reiniciando a central…" else (r.output.ifBlank { r.reason }).take(160), r.reason)
    }

    private fun parseDpmError(out: String): String = when {
        out.contains("already", true) && out.contains("owner", true) -> "já existe um owner/admin definido"
        out.contains("account", true) -> "há conta(s) cadastradas no carro — remova antes"
        out.contains("users", true) -> "há mais de um usuário no carro"
        out.isBlank() -> "falha ao definir Device Owner"
        else -> out.take(160)
    }
}
