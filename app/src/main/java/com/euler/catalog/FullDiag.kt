package com.euler.catalog

import android.app.WallpaperManager
import android.content.Context
import android.content.pm.PackageManager

/**
 * DIAGNÓSTICO COMPLETO (v134) — um botão só no menu oculto que testa TUDO que já usamos e as coisas
 * novas, separado por categoria, e manda o relatório inteiro para o painel adm. Serve para quando
 * pegar um carro novo/diferente (ex.: Seal): roda, separa por cluster, ar, travas, localização,
 * câmeras, microfone, telemetria e funções gerais, e já diz o que funcionou e o que não.
 *
 * Detecta a plataforma (DiLink3 x DiLink5) e adapta: no DiLink3 testa os controles de verdade (com
 * leitura de volta p/ confirmar); no DiLink5 sonda o serviço de propriedades (sem escrever no carro).
 * NADA aqui lança exceção — cada bloco é protegido. Os diagnósticos individuais continuam existindo.
 */
object FullDiag {

    /** Monta o relatório completo. Se [atuar]=true, aciona travas/ar no DiLink3 e confere o resultado. */
    fun montar(ctx: Context, atuar: Boolean, progresso: ((String) -> Unit)? = null): String {
        val app = ctx.applicationContext
        val d5 = try { Platform.isDiLink5(app) } catch (_: Throwable) { false }
        val sb = StringBuilder()
        val ts = java.text.SimpleDateFormat("dd/MM/yyyy HH:mm:ss", java.util.Locale.US).format(java.util.Date())
        sb.append("================ DIAGNÓSTICO COMPLETO ================\n")
        sb.append("Carro ").append(Store.carId(app)).append(" · ").append(ts).append(" · v").append(vc(app)).append('\n')

        fun secao(titulo: String, corpo: () -> String) {
            progresso?.invoke(titulo)
            sb.append("\n──────── ").append(titulo).append(" ────────\n")
            sb.append(try { corpo().trim() } catch (t: Throwable) { "ERRO: ${t.javaClass.simpleName} ${t.message}" }).append('\n')
        }

        secao("PLATAFORMA / SISTEMA") { Platform.resumo(app) + "\n" + sistema(app) }
        secao("LIBERAÇÕES / IDENTIDADE") { liberacoes(app) }
        secao("DEVICE OWNER / PERMISSÕES") { doDiag(app) }
        secao("MICROFONE") { microfone(app) }
        secao("CÂMERAS") { cameras(app) }
        secao("AR / TEMPERATURA") { if (d5) arD5(app) else ar(app, atuar) }
        secao("TRAVAS / CARROCERIA") { if (d5) travasD5(app) else travas(app, atuar) }
        secao("LOCALIZAÇÃO") { localizacao(app) }
        secao("TELEMETRIA") { telemetria(app) }
        secao("CLUSTER") { cluster(app, d5) }
        secao("PAPEL DE PAREDE / LAUNCHER") { wallpaperDiag(app) }
        secao("FUNÇÕES GERAIS") { gerais(app) }

        sb.append("\n================ FIM ================\n")
        return sb.toString()
    }

    /** Roda em thread, mostra pelo callback e ENVIA ao painel adm. */
    fun rodarEEnviar(ctx: Context, atuar: Boolean, aoVivo: ((String) -> Unit)? = null, aoFim: ((String) -> Unit)? = null) {
        val app = ctx.applicationContext
        Thread {
            val txt = try { montar(app, atuar, aoVivo) } catch (t: Throwable) { "Diagnóstico completo falhou: ${t.javaClass.simpleName} ${t.message}" }
            try { CrashReport.send(app, "completo", txt) } catch (_: Throwable) {}
            aoFim?.invoke(txt)
        }.start()
    }

    // ----------------- categorias -----------------

    private fun sistema(ctx: Context): String {
        val sb = StringBuilder()
        sb.append("fingerprint=").append(android.os.Build.FINGERPRINT).append('\n')
        sb.append("gbClientVersion=").append(Platform.prop("persist.sys.gbClientVersion")).append('\n')
        sb.append("Device Owner: ").append(if (AdbShell.isDeviceOwner(ctx)) "SIM ✅" else "NÃO ❌").append('\n')
        // Permissões que acionam o Play Protect no carro Google (instalador).
        sb.append("Perm. que o Play Protect marca: REQUEST_INSTALL_PACKAGES=")
            .append(temPerm(ctx, "android.permission.REQUEST_INSTALL_PACKAGES")).append('\n')
        return sb.toString()
    }

    private fun liberacoes(ctx: Context): String {
        val sb = StringBuilder()
        sb.append(try { CrashReport.identidade(ctx) } catch (t: Throwable) { "identidade: ${t.message}" }).append('\n')
        sb.append("Liberações BYD:\n").append(try { BydUnlock.apply(ctx) } catch (t: Throwable) { "apply falhou: ${t.message}" }).append('\n')
        val faltando = CarCtl.PERMS.filter { !temPerm(ctx, "android.permission.$it") }
        sb.append("Permissões BYD concedidas: ").append(CarCtl.PERMS.size - faltando.size).append('/').append(CarCtl.PERMS.size)
        if (faltando.isNotEmpty()) sb.append(" · faltam: ").append(faltando.joinToString(" "))
        return sb.toString()
    }

    private fun microfone(ctx: Context): String = try {
        AudioMic.probe(ctx)
    } catch (t: Throwable) { "probe do microfone falhou: ${t.javaClass.simpleName} ${t.message}" }

    private fun cameras(ctx: Context): String {
        val sb = StringBuilder()
        // v135: o caminho real das câmeras da BYD é a AVMCamera (não a camera2 nem BYDAutoAvmDevice).
        sb.append("AVMCamera da BYD: ").append(try {
            Class.forName("android.hardware.AVMCamera"); "disponível ✅"
        } catch (t: Throwable) { "não disponível (${(t.cause ?: t).javaClass.simpleName})" }).append('\n')
        sb.append("Câmeras do carro: ").append(try {
            val cams = LiveCam.listCams()
            if (cams.isEmpty()) "nenhuma detectada ❌" else "${cams.size} — " + cams.joinToString()
        } catch (t: Throwable) { "não deu para listar (${t.javaClass.simpleName})" }).append('\n')
        sb.append("Última queda de câmera registrada: ").append(try { ClusterCastSafeLastCamStage(ctx) } catch (_: Throwable) { "—" })
        return sb.toString()
    }

    // marca de última etapa pendente de câmera (do CrashReport), sem depender de API interna
    private fun ClusterCastSafeLastCamStage(ctx: Context): String {
        val p = CrashReport.pendingFromDeadProcess(ctx) ?: return "nenhuma"
        return if (p.first.startsWith("câmera", true)) p.first else "nenhuma de câmera"
    }

    private fun ar(ctx: Context, atuar: Boolean): String {
        val sb = StringBuilder()
        val antes = try { CarCtl.acState(ctx) } catch (_: Throwable) { null }
        sb.append("Estado atual: ").append(antes?.toString() ?: "não lido").append('\n')
        sb.append("Métodos do ar: ").append(resumoCmd(ctx, "methods ac")).append('\n')
        if (atuar) {
            sb.append("• ligar ar: ").append(resumoCmd(ctx, "ac_on")).append('\n')
            val tempRes = resumoCmd(ctx, "temp 22")
            sb.append("• temperatura 22: ").append(tempRes).append('\n')
            sb.append("• ventilação 3: ").append(resumoCmd(ctx, "fan 3")).append('\n')
            Thread.sleep(400)
            val depois = try { CarCtl.acState(ctx) } catch (_: Throwable) { null }
            sb.append("Estado após comandos: ").append(depois?.toString() ?: "não lido").append('\n')
            val tempLido = depois?.optInt("temp", -1) ?: -1
            val tempEnviou = tempRes.contains("enviada") || tempRes.contains("=0")
            val fanOk = depois?.optInt("fan", -1) == 3
            sb.append("Confirmação: temperatura ").append(
                if (tempLido == 22) "✅" else if (tempEnviou) "enviada ✅ (este carro não devolve a leitura de confirmação)" else "❌"
            ).append(" · ventilação ").append(if (fanOk) "✅" else "❌")
        } else sb.append("(sem acionar — só leitura)")
        return sb.toString()
    }

    private fun arD5(ctx: Context): String =
        "DiLink5: o ar antigo (BYDAutoAcDevice) é negado nesta base.\nSondagem do serviço de propriedades abaixo (seção não escreve no carro):\n" +
            CarCtl5.sondar(ctx).second

    private fun travas(ctx: Context, atuar: Boolean): String {
        val sb = StringBuilder()
        sb.append("Estado inicial: ").append(resumoCmd(ctx, "state")).append('\n')
        if (atuar) {
            sb.append("• trancar: ").append(resumoCmd(ctx, "lock")).append('\n')
            Thread.sleep(900)
            val t1 = resumoCmd(ctx, "state"); sb.append("  leitura: ").append(t1).append('\n')
            sb.append("• destrancar: ").append(resumoCmd(ctx, "unlock")).append('\n')
            Thread.sleep(900)
            val t2 = resumoCmd(ctx, "state"); sb.append("  leitura: ").append(t2).append('\n')
            sb.append("• piscar faróis: ").append(resumoCmd(ctx, "flash")).append('\n')
            sb.append("Confirmação da trava: ").append(if (t1.contains("trava=") && t1 != t2) "estado mudou ✅" else "sem mudança clara ❌ (ver leituras)")
        } else sb.append("(sem acionar — só leitura)")
        return sb.toString()
    }

    private fun travasD5(ctx: Context): String =
        "DiLink5: trava antiga (setBuffer/BYDAuto*) é negada nesta base.\nSondagem do serviço de propriedades (não escreve no carro):\n" +
            CarCtl5.sondar(ctx).second

    private fun localizacao(ctx: Context): String {
        val sb = StringBuilder()
        val fine = temPerm(ctx, "android.permission.ACCESS_FINE_LOCATION")
        val bg = temPerm(ctx, "android.permission.ACCESS_BACKGROUND_LOCATION")
        sb.append("Permissão: fina=").append(if (fine) "✅" else "❌").append(" · segundo plano=").append(if (bg) "✅" else "❌").append('\n')
        sb.append(try { LivePos.diagnostico(ctx) } catch (t: Throwable) { "posição: ${t.javaClass.simpleName} ${t.message}" })
        sb.append('\n')
        sb.append(try { LivePos.satelites(ctx) } catch (t: Throwable) { "Satélites: ${t.javaClass.simpleName} ${t.message}" })
        return sb.toString()
    }

    /**
     * Estado do Device Owner, política de permissão, restrições e localização — para comparar o
     * diagnóstico COM e SEM Device Owner e cravar o que o DO altera e derruba a localização.
     * Quase tudo via API (funciona com ou sem DO); só o location_mode usa shell.
     */
    private fun doDiag(ctx: Context): String {
        val app = ctx.applicationContext
        val pm = app.packageManager
        val sb = StringBuilder()
        try {
            val dpm = app.getSystemService(Context.DEVICE_POLICY_SERVICE) as android.app.admin.DevicePolicyManager
            val isDO = dpm.isDeviceOwnerApp(app.packageName)
            sb.append("Device Owner (nosso app): ").append(if (isDO) "SIM ✅" else "NÃO").append("\n")
            sb.append("uid=").append(android.os.Process.myUid()).append(" (user ").append(android.os.Process.myUid() / 100000).append(")\n")
            if (isDO) {
                val admin = android.content.ComponentName(app, CatalogAdminReceiver::class.java)
                val pol = try { dpm.getPermissionPolicy(admin) } catch (_: Throwable) { -1 }
                sb.append("Política de permissão: ").append(when (pol) { 0 -> "PROMPT (perguntar)"; 1 -> "AUTO_GRANT (conceder)"; 2 -> "AUTO_DENY (NEGAR) ⚠️"; else -> "?($pol)" }).append("\n")
                val r = try { dpm.getUserRestrictions(admin) } catch (_: Throwable) { null }
                val ativos = r?.keySet()?.filter { r.getBoolean(it) }?.sorted() ?: emptyList()
                sb.append("Restrições de usuário ativas: ").append(if (ativos.isEmpty()) "nenhuma" else ativos.joinToString(", ")).append("\n")
            } else sb.append("(política e restrições só são legíveis com o DO ativo)\n")
        } catch (t: Throwable) { sb.append("dpm: ${t.message}\n") }
        // Serviço de localização do sistema (API, sem privilégio).
        try {
            val lm = app.getSystemService(Context.LOCATION_SERVICE) as android.location.LocationManager
            sb.append("Localização do sistema ligada: ").append(try { lm.isLocationEnabled } catch (_: Throwable) { "?" })
                .append(" · GPS=").append(try { lm.isProviderEnabled(android.location.LocationManager.GPS_PROVIDER) } catch (_: Throwable) { "?" })
                .append(" · rede=").append(try { lm.isProviderEnabled(android.location.LocationManager.NETWORK_PROVIDER) } catch (_: Throwable) { "?" }).append("\n")
        } catch (t: Throwable) { sb.append("lm: ${t.message}\n") }
        sb.append("location_mode(secure)=").append(try { AdbShell.run(app, "settings get secure location_mode", 8000).output.trim() } catch (_: Throwable) { "?" }).append("\n")
        // Estado da permissão de localização por app. Prioriza o NOSSO app + apps de navegação de
        // terceiro (Waze, RadarBot, Maps…), que são os que o cliente usa — não os apps de sistema BYD.
        sb.append("ACCESS_FINE_LOCATION por app (navegação/terceiros primeiro):\n")
        val refs = LinkedHashSet<String>()
        refs.add(app.packageName)
        // nomes conhecidos de navegação/radar
        for (k in listOf("com.waze", "com.google.android.apps.maps", "com.vialsoft.radarbot_free", "com.vialsoft.radarbot", "app.radarbot", "com.radarbot")) {
            try { pm.getPackageInfo(k, 0); refs.add(k) } catch (_: Throwable) {}
        }
        try {
            val todos = pm.getInstalledPackages(0)
            // 1º os de terceiro (não-sistema) que pedem localização
            for (p in todos) {
                val ai = p.applicationInfo ?: continue
                val sis = (ai.flags and (android.content.pm.ApplicationInfo.FLAG_SYSTEM or android.content.pm.ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)) != 0
                if (sis) continue
                val pede = p.requestedPermissions?.any { it == "android.permission.ACCESS_FINE_LOCATION" || it == "android.permission.ACCESS_COARSE_LOCATION" } ?: false
                if (pede) refs.add(p.packageName)
                if (refs.size >= 25) break
            }
        } catch (_: Throwable) {}
        for (pkg in refs.take(25)) {
            val decl = try { pm.getPackageInfo(pkg, PackageManager.GET_PERMISSIONS).requestedPermissions?.any { it == "android.permission.ACCESS_FINE_LOCATION" } ?: false } catch (_: Throwable) { false }
            val fine = try { pm.checkPermission("android.permission.ACCESS_FINE_LOCATION", pkg) == PackageManager.PERMISSION_GRANTED } catch (_: Throwable) { null }
            sb.append("  ").append(pkg).append(": ").append(if (!decl) "(não pede)" else if (fine == true) "CONCEDIDA" else "NEGADA").append("\n")
        }
        return sb.toString().take(3500)
    }

    /** Descobre como a launcher da BYD define o fundo (o WallpaperManager não afeta a tela inicial dela). */
    private fun wallpaperDiag(ctx: Context): String {
        val sb = StringBuilder()
        try {
            val pm = ctx.packageManager
            val home = android.content.Intent(android.content.Intent.ACTION_MAIN).addCategory(android.content.Intent.CATEGORY_HOME)
            val ri = pm.resolveActivity(home, android.content.pm.PackageManager.MATCH_DEFAULT_ONLY)
            sb.append("Launcher (tela inicial): ").append(ri?.activityInfo?.packageName ?: "?").append("/").append(ri?.activityInfo?.name ?: "?").append("\n")
            val todas = pm.queryIntentActivities(home, 0).joinToString(", ") { it.activityInfo.packageName }
            sb.append("Candidatas a HOME: ").append(todas).append("\n")
        } catch (t: Throwable) { sb.append("home: ${t.message}\n") }
        try {
            val wm = WallpaperManager.getInstance(ctx)
            sb.append("WallpaperManager: suportado=").append(wm.isWallpaperSupported).append(" setPermitido=").append(wm.isSetWallpaperAllowed).append(" id=").append(try { wm.getWallpaperId(WallpaperManager.FLAG_SYSTEM) } catch (_: Throwable) { -1 }).append("\n")
        } catch (t: Throwable) { sb.append("wm: ${t.message}\n") }
        // Configurações do sistema/BYD que possam apontar o fundo da launcher.
        try {
            val r = AdbShell.run(ctx, "for ns in system secure global; do echo \"-- \$ns --\"; settings list \$ns 2>/dev/null | grep -iE 'wall|paper|desktop|background|bg_|theme|launcher|桌面|壁纸'; done; echo '-- props --'; getprop | grep -iE 'theme|wallpaper|launcher' 2>/dev/null", 15000)
            sb.append(r.output.take(1500))
        } catch (t: Throwable) { sb.append("settings: ${t.message}") }
        // Estado REAL do papel de parede da BYD — para replicar o "aplicar foto" sem tela preta.
        // Aplique uma foto pela UI nativa da BYD e rode o diagnóstico: compara-se o antes/depois aqui.
        try {
            val q = AdbShell.run(ctx, "content query --uri content://com.byd.wallpaper/wallpaperState 2>&1", 10000)
            sb.append("\n-- wallpaperState (provider BYD) --\n").append(q.output.trim().take(1400))
        } catch (t: Throwable) { sb.append("\nwallpaperState: ${t.message}") }
        try {
            val cfg = AdbShell.run(ctx, "echo '-- pref.json --'; cat /data/launcher/wallpaper_config/pref.json 2>&1; echo; echo '-- /data/launcher/wallpaper --'; ls -la /data/launcher/wallpaper/ 2>&1", 10000)
            sb.append("\n").append(cfg.output.trim().take(1400))
        } catch (t: Throwable) { sb.append("\npref/arquivos: ${t.message}") }
        return sb.toString().take(5200)
    }

    private fun telemetria(ctx: Context): String = try {
        val o = Telemetry.read(ctx)
        "Leitura: $o\n12V (OTA): " + (try { Telemetry.v12Ota(ctx)?.let { "${it.first} V (${it.second})" } ?: "sem leitura" } catch (_: Throwable) { "—" }) +
        "\n\n" + (try { Telemetry.dumpStat(ctx) } catch (_: Throwable) { "dump do StatisticDevice falhou" })
    } catch (t: Throwable) { "telemetria falhou: ${t.javaClass.simpleName} ${t.message}" }

    private fun cluster(ctx: Context, d5: Boolean): String {
        return try {
            val full = ClusterCast.diagnose(ctx)
            // o dump do cluster é grande: no completo guardamos as primeiras linhas (o botão dedicado tem o resto).
            val linhas = full.lines()
            val resumo = linhas.take(22).joinToString("\n")
            resumo + (if (linhas.size > 22) "\n… (dump completo no botão \"Diagnóstico do cluster\")" else "") +
                (if (d5) "\nObs.: no DiLink5 o cluster é projeção no display #2 (ver seção plataforma); AutoContainer não existe aqui." else "")
        } catch (t: Throwable) { "cluster falhou: ${t.javaClass.simpleName} ${t.message}" }
    }

    private fun gerais(ctx: Context): String {
        val sb = StringBuilder()
        sb.append("Acessibilidade (início automático): ").append(try { if (AccDaemonHabilitado(ctx)) "ligada ✅" else "desligada ❌" } catch (_: Throwable) { "?" }).append('\n')
        sb.append("Pode instalar apps (loja): ").append(try { ctx.packageManager.canRequestPackageInstalls() } catch (_: Throwable) { "?" }).append('\n')
        sb.append("Versão instalada: v").append(vc(ctx))
        return sb.toString()
    }

    private fun AccDaemonHabilitado(ctx: Context): Boolean {
        val flat = android.provider.Settings.Secure.getString(ctx.contentResolver, "enabled_accessibility_services") ?: return false
        return flat.contains(ctx.packageName)
    }

    // ----------------- utilidades -----------------

    private fun resumoCmd(ctx: Context, args: String): String = try {
        val r = AdbShell.carCtl(ctx, args)
        (if (r.ok) "" else "❌ ") + r.output.ifBlank { r.reason }.take(300)
    } catch (t: Throwable) { "falhou: ${t.javaClass.simpleName} ${t.message}" }

    private fun temPerm(ctx: Context, perm: String): Boolean = try {
        ctx.checkPermission(perm, android.os.Process.myPid(), android.os.Process.myUid()) == android.content.pm.PackageManager.PERMISSION_GRANTED
    } catch (_: Throwable) { false }

    private fun vc(ctx: Context): Int = try {
        @Suppress("DEPRECATION") ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionCode
    } catch (_: Throwable) { 0 }
}
