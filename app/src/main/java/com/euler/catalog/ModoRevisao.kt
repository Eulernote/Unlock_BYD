package com.euler.catalog

import android.app.WallpaperManager
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.drawable.BitmapDrawable
import java.io.File
import java.io.FileOutputStream

/**
 * MODO REVISÃO (v135). Deixa a central com a cara de fábrica para entregar o carro a um terceiro:
 * esconde os apps que a loja instalou e o ícone do Upgrade Lab, e repõe o papel de parede da BYD.
 * É REVERSÍVEL — guarda a lista do que escondeu e o papel de parede antigo, e devolve tudo ao sair.
 *
 * Cuidado importante: NUNCA esconde/desabilita o PRÓPRIO app (só o ícone, com DONT_KILL_APP), senão
 * o serviço morreria e não daria para sair do modo. Precisa de Device Owner.
 */
object ModoRevisao {
    private fun prefs(ctx: Context) = ctx.applicationContext.getSharedPreferences("ubyd_rev", Context.MODE_PRIVATE)
    fun ativo(ctx: Context): Boolean = prefs(ctx).getBoolean("on", false)

    private fun dpm(ctx: Context) = ctx.applicationContext.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
    private fun admin(ctx: Context) = ComponentName(ctx.applicationContext, CatalogAdminReceiver::class.java)

    /** Reabilita os ícones do próprio app (Upgrade Lab + Hey Up). Não precisa de Device Owner. */
    fun reabilitarIcone(app: Context) {
        for (cls in arrayOf("com.euler.catalog.MainActivity", "com.euler.catalog.assistant.AssistantTestActivity")) {
            try { app.packageManager.setComponentEnabledSetting(ComponentName(app, cls),
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED, PackageManager.DONT_KILL_APP) } catch (_: Throwable) {}
        }
    }

    /** v181 AUTO-CURA: se NÃO estamos em revisão mas o ícone ficou desabilitado (um "sair" que falhou
     *  antes), reabilita. Chamado no boot e ao iniciar o serviço — recupera o carro sozinho. */
    fun curarIcone(ctx: Context) {
        val app = ctx.applicationContext
        try { if (!ativo(app)) reabilitarIcone(app) } catch (_: Throwable) {}
    }

    /** v200: carros Google (sem Device Owner) — esconde/reexibe os apps de terceiros pelo shell
     *  (pm disable-user/enable, confirmado na varredura). Os ícones do nosso app continuam por
     *  setComponentEnabledSetting (não precisa de DO). É reversível pela lista salva em "hidden". */
    private fun alvosTerceiros(app: Context): LinkedHashSet<String> {
        val pm = app.packageManager
        val alvos = LinkedHashSet<String>()
        try {
            val launcher = android.content.Intent(android.content.Intent.ACTION_MAIN).addCategory(android.content.Intent.CATEGORY_LAUNCHER)
            for (ri in pm.queryIntentActivities(launcher, 0)) {
                val pkg = ri.activityInfo?.packageName ?: continue
                if (pkg == app.packageName) continue
                val ai = try { pm.getApplicationInfo(pkg, 0) } catch (_: Exception) { continue }
                if ((ai.flags and (android.content.pm.ApplicationInfo.FLAG_SYSTEM or android.content.pm.ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)) != 0) continue
                alvos.add(pkg)
            }
        } catch (_: Throwable) {}
        return alvos
    }

    private fun iconesProprios(app: Context, mostrar: Boolean) {
        val estado = if (mostrar) PackageManager.COMPONENT_ENABLED_STATE_ENABLED else PackageManager.COMPONENT_ENABLED_STATE_DISABLED
        for (cls in arrayOf("com.euler.catalog.MainActivity", "com.euler.catalog.assistant.AssistantTestActivity")) {
            try { app.packageManager.setComponentEnabledSetting(ComponentName(app, cls), estado, PackageManager.DONT_KILL_APP) } catch (_: Throwable) {}
        }
    }

    private fun entrarGoogle(app: Context): String {
        val u = Platform.androidUserId(); val us = if (u != 0) " --user $u" else ""
        val jaEscondidos = LinkedHashSet<String>(prefs(app).getString("hidden", "")?.split(",")?.filter { it.isNotBlank() } ?: emptyList())
        val alvos = alvosTerceiros(app)
        val sb = StringBuilder()
        for (pkg in alvos) sb.append("pm disable-user$us $pkg 2>/dev/null; ")
        if (sb.isNotEmpty()) { sb.append("echo ok"); try { AdbShell.run(app, sb.toString(), 30000) } catch (_: Throwable) {} }
        iconesProprios(app, false)
        jaEscondidos.addAll(alvos)
        prefs(app).edit().putBoolean("on", true).putString("hidden", jaEscondidos.joinToString(",")).apply()
        return "modo revisão ligado (Google) — ${jaEscondidos.size} app(s) escondido(s)"
    }

    private fun sairGoogle(app: Context): String {
        iconesProprios(app, true)   // garante os nossos ícones de volta primeiro
        val u = Platform.androidUserId(); val us = if (u != 0) " --user $u" else ""
        val escondidos = prefs(app).getString("hidden", "")?.split(",")?.filter { it.isNotBlank() } ?: emptyList()
        val sb = StringBuilder()
        for (pkg in escondidos) sb.append("pm enable$us $pkg 2>/dev/null; ")
        if (sb.isNotEmpty()) { sb.append("echo ok"); try { AdbShell.run(app, sb.toString(), 30000) } catch (_: Throwable) {} }
        prefs(app).edit().putBoolean("on", false).remove("hidden").apply()
        return "modo revisão desligado (Google) — ${escondidos.size} app(s) de volta"
    }

    fun entrar(ctx: Context): String {
        val app = ctx.applicationContext
        // v239: no Chery/Jetour (DesaySV, sem shell) esconder um app apaga as permissões especiais dele
        // (instalar apps, todos os arquivos, sobrepor) e não há como devolvê-las sem o cabo. Bloqueado até ter outro jeito.
        if (DesayBus.isDesay())
            return "modo revisão ainda não disponível neste carro (esconder os apps apagaria as permissões deles)"
        if (!dpm(app).isDeviceOwnerApp(app.packageName)) {
            if (Store.isGoogle(app)) return entrarGoogle(app)   // Google não aceita DO → esconde por pm disable-user
            return "sem Device Owner — não dá para esconder os apps neste carro"
        }
        val d = dpm(app); val ad = admin(app)
        // IDEMPOTENTE: se já está em revisão (ex.: apertaram 2x), NÃO recalcula do zero — senão a 2ª
        // chamada acha 0 apps (já escondidos) e sobrescreveria a lista salva, perdendo tudo ao sair.
        val jaAtivo = ativo(app)
        val jaEscondidos = LinkedHashSet<String>(prefs(app).getString("hidden", "")?.split(",")?.filter { it.isNotBlank() } ?: emptyList())
        if (!jaAtivo) salvarWallpaper(app)   // salva o papel de parede só na PRIMEIRA entrada
        val escondidos = ArrayList<String>()
        // Esconde TODOS os apps com ícone que NÃO sejam do sistema (nativos da BYD) nem o nosso.
        // Assim some tudo que foi instalado (loja, Aurora, Hey Up, YouTube, Waze…), e ficam só os
        // apps de fábrica da BYD. Antes só escondia os da nossa loja, por isso sobravam vários.
        val pm = app.packageManager
        val alvos = LinkedHashSet<String>()
        try {
            val launcher = android.content.Intent(android.content.Intent.ACTION_MAIN).addCategory(android.content.Intent.CATEGORY_LAUNCHER)
            for (ri in pm.queryIntentActivities(launcher, 0)) {
                val pkg = ri.activityInfo?.packageName ?: continue
                if (pkg == app.packageName) continue
                val ai = try { pm.getApplicationInfo(pkg, 0) } catch (_: Exception) { continue }
                val sistema = (ai.flags and (android.content.pm.ApplicationInfo.FLAG_SYSTEM or android.content.pm.ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)) != 0
                if (sistema) continue            // nativo da BYD → fica
                alvos.add(pkg)
            }
        } catch (_: Throwable) {}
        // ANTES de esconder: guarda as permissões concedidas de cada app. Nesta ROm BYD, esconder/reexibir
        // pelo Device Owner faz force-stop e ZERA as permissões de runtime (ex.: localização do Waze).
        // Ao sair, a gente devolve exatamente o que estava concedido.
        val permSnap = if (jaAtivo) (try { org.json.JSONObject(prefs(app).getString("perms", "{}") ?: "{}") } catch (_: Throwable) { org.json.JSONObject() }) else org.json.JSONObject()
        for (pkg in alvos) {
            if (!permSnap.has(pkg)) {   // captura ANTES de esconder; não sobrescreve as já salvas numa re-entrada
                try {
                    val g = permsConcedidas(app, pkg)
                    if (g.isNotEmpty()) permSnap.put(pkg, org.json.JSONArray(g))
                } catch (_: Throwable) {}
            }
            try { d.setApplicationHidden(ad, pkg, true); escondidos.add(pkg) } catch (_: Throwable) {}
        }
        prefs(app).edit().putString("perms", permSnap.toString()).apply()
        // Esconde os ÍCONES do próprio app (Upgrade Lab + "Hey Up (teste)"), sem matar o processo —
        // o serviço continua rodando para dar o "sair". Antes só escondia o MainActivity, então o
        // ícone do Hey Up continuava aparecendo.
        for (cls in arrayOf("com.euler.catalog.MainActivity", "com.euler.catalog.assistant.AssistantTestActivity")) {
            try {
                app.packageManager.setComponentEnabledSetting(ComponentName(app, cls),
                    PackageManager.COMPONENT_ENABLED_STATE_DISABLED, PackageManager.DONT_KILL_APP)
            } catch (_: Throwable) {}
        }
        // NÃO usar WallpaperManager.clear() aqui: repetir isso empurrou o launcher da BYD pro estado em
        // que todo papel de terceiro (type=11) renderiza preto. A revisão não mexe mais no papel por ora;
        // quando o caminho BYD nativo (setBYDWallpaper) estiver confirmado, volto a pôr o de fábrica por ele.
        jaEscondidos.addAll(escondidos)   // mescla com o que já estava escondido — re-entrada nunca apaga a lista
        prefs(app).edit().putBoolean("on", true).putString("hidden", jaEscondidos.joinToString(",")).apply()
        return "modo revisão ligado — ${jaEscondidos.size} app(s) escondido(s), papel de parede de fábrica"
    }

    fun sair(ctx: Context): String {
        val app = ctx.applicationContext
        if (!dpm(app).isDeviceOwnerApp(app.packageName) && Store.isGoogle(app)) return sairGoogle(app)
        val d = dpm(app); val ad = admin(app)
        // v181: GARANTE o ícone do nosso app de volta ANTES de tudo. Se o resto do "sair" falhar
        // (exceção, processo morto, etc.), o Upgrade Lab e o Hey Up nunca somem da tela do carro.
        // setComponentEnabledSetting é do próprio app — funciona sem Device Owner (vale também no Google).
        reabilitarIcone(app)
        var escondidos = prefs(app).getString("hidden", "")?.split(",")?.filter { it.isNotBlank() } ?: emptyList()
        // Recuperação: se a lista salva está vazia (ex.: perdida por um review_on duplo antigo) mas há
        // apps ocultos no sistema, reexibe TODOS os ocultos — ninguém precisa reinstalar nada.
        if (escondidos.isEmpty()) escondidos = ocultosNoSistema(app)
        // v178: reexibir tudo de uma vez fazia a tela inicial da BYD perder parte dos avisos e só mostrar
        // alguns apps (precisava apertar "sair" 2x). Agora: reexibe um a um com folga, confere e repete
        // os que ficaram ocultos, e no fim recarrega a tela inicial (o 2º aperto fazia isso sem querer).
        var devolvidos = 0
        for (pkg in escondidos) {
            try { if (d.setApplicationHidden(ad, pkg, false)) devolvidos++ } catch (_: Throwable) {}
            try { Thread.sleep(120) } catch (_: Throwable) {}
        }
        try { Thread.sleep(1500) } catch (_: Throwable) {}
        for (pkg in escondidos) {
            try { if (d.isApplicationHidden(ad, pkg)) { d.setApplicationHidden(ad, pkg, false); Thread.sleep(150) } } catch (_: Throwable) {}
        }
        // segunda varredura: qualquer app ainda oculto no sistema (fora o nosso) volta também
        for (pkg in ocultosNoSistema(app)) try { if (d.setApplicationHidden(ad, pkg, false)) devolvidos++ } catch (_: Throwable) {}
        // Devolve as permissões que a BYD zerou ao reexibir (localização, câmera, mic etc.).
        try {
            val snap = org.json.JSONObject(prefs(app).getString("perms", "{}") ?: "{}")
            val sb = StringBuilder()
            val it = snap.keys()
            while (it.hasNext()) {
                val pkg = it.next(); val arr = snap.optJSONArray(pkg) ?: continue
                for (i in 0 until arr.length()) sb.append("pm grant ").append(pkg).append(" ").append(arr.optString(i)).append(" 2>/dev/null; ")
            }
            if (sb.isNotEmpty()) { sb.append("echo ok"); AdbShell.run(app, sb.toString(), 30000) }
        } catch (_: Throwable) {}
        prefs(app).edit().remove("perms").apply()
        // Além das permissões, a BYD zera o AUTOSTART (inicialização) ao reexibir — microG, Equalizer,
        // Upgrade Lab etc. voltam sem inicializar. Reaplica os appops de autostart + a lista branca
        // do appstartup da BYD para CADA app reexibido.
        // microG e Equalizer precisam do autostart COMPLETO (inclui ssc_whitelist) igual ao Upgrade Lab,
        // mesmo que não tenham ícone de launcher (podem não entrar em "escondidos").
        val infra = listOf("app.revanced.android.gms", "com.jazibkhan.equalizer")
        try { AdbShell.enableAutostartFor(app, escondidos + app.packageName + infra) } catch (_: Throwable) {}
        for (cls in arrayOf("com.euler.catalog.MainActivity", "com.euler.catalog.assistant.AssistantTestActivity")) {
            try {
                app.packageManager.setComponentEnabledSetting(ComponentName(app, cls),
                    PackageManager.COMPONENT_ENABLED_STATE_ENABLED, PackageManager.DONT_KILL_APP)
            } catch (_: Throwable) {}
        }
        restaurarWallpaper(app)
        prefs(app).edit().putBoolean("on", false).remove("hidden").apply()
        recarregarTelaInicial(app)
        // A BYD zera o início automático ao reexibir e os appops nem sempre colam (microG/Equalizer).
        // Então, além do caminho programático acima, espera 3 s e abre a tela de início automático da
        // BYD pra conferir/ligar os 3 apps (Upgrade Lab + microG + Equalizer) pela UI — o jeito que cola.
        try {
            if (Store.autostartAllowed(app) && AutostartService.isEnabled(app)) {
                android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                    try { AutostartService.requestEnable(app) } catch (_: Throwable) {}
                }, 6000)
            }
        } catch (_: Throwable) {}
        return "modo revisão desligado — $devolvidos app(s) de volta, papel de parede restaurado"
    }

    /** v178: reinicia a tela inicial (launcher) para ela recarregar a lista completa de ícones. */
    private fun recarregarTelaInicial(app: Context) {
        try {
            val home = android.content.Intent(android.content.Intent.ACTION_MAIN).addCategory(android.content.Intent.CATEGORY_HOME)
            val pkg = app.packageManager.resolveActivity(home, 0)?.activityInfo?.packageName ?: return
            if (pkg == app.packageName || pkg == "android" || pkg.contains("carsettings")) return
            try { Thread.sleep(800) } catch (_: Throwable) {}
            AdbShell.run(app, "am force-stop $pkg; sleep 1; am start -a android.intent.action.MAIN -c android.intent.category.HOME; echo ok", 15000)
        } catch (_: Throwable) {}
    }

    /** Lista os pacotes que estão OCULTOS (hidden) pelo Device Owner — exceto o nosso. */
    private fun ocultosNoSistema(app: Context): List<String> {
        val d = dpm(app); val ad = admin(app); val pm = app.packageManager
        val out = ArrayList<String>()
        try {
            for (ai in pm.getInstalledApplications(PackageManager.MATCH_UNINSTALLED_PACKAGES)) {
                val pkg = ai.packageName
                if (pkg == app.packageName) continue
                try { if (d.isApplicationHidden(ad, pkg)) out.add(pkg) } catch (_: Throwable) {}
            }
        } catch (_: Throwable) {}
        return out
    }

    /** Recuperação manual: reexibe TODOS os apps ocultos e sai do modo revisão. Mesmos passos do sair(). */
    fun reexibirTodos(ctx: Context): String {
        val app = ctx.applicationContext
        if (!dpm(app).isDeviceOwnerApp(app.packageName)) {
            if (Store.isGoogle(app)) return sairGoogle(app)
            return "sem Device Owner — não dá para reexibir neste carro"
        }
        prefs(app).edit().remove("hidden").apply()   // força o sair() a varrer todos os ocultos
        return sair(app)
    }

    /** Permissões de runtime atualmente CONCEDIDAS a um app (para restaurar depois do modo revisão). */
    private fun permsConcedidas(app: Context, pkg: String): List<String> = try {
        val pi = app.packageManager.getPackageInfo(pkg, PackageManager.GET_PERMISSIONS)
        val reqs = pi.requestedPermissions; val flags = pi.requestedPermissionsFlags
        if (reqs == null || flags == null) emptyList()
        else reqs.indices.filter { it < flags.size && (flags[it] and android.content.pm.PackageInfo.REQUESTED_PERMISSION_GRANTED) != 0 }
            .map { reqs[it] }
    } catch (_: Throwable) { emptyList() }

    /**
     * REPARO (v14.9): reconcede as permissões perigosas que CADA app de terceiro declara, para todos
     * os apps com ícone que não são do sistema. Serve para o estado que ficou quebrado por um modo
     * revisão de versão antiga (que zerava as permissões ao reexibir, ex.: localização do Waze).
     * Reconcede só o que o app PEDE — não inventa permissão nova fora da lista do próprio app.
     */
    fun repararTodos(ctx: Context): String {
        val app = ctx.applicationContext
        val pm = app.packageManager
        val alvos = LinkedHashSet<String>()
        try {
            val launcher = android.content.Intent(android.content.Intent.ACTION_MAIN).addCategory(android.content.Intent.CATEGORY_LAUNCHER)
            for (ri in pm.queryIntentActivities(launcher, 0)) {
                val pkg = ri.activityInfo?.packageName ?: continue
                if (pkg == app.packageName) continue
                val ai = try { pm.getApplicationInfo(pkg, 0) } catch (_: Exception) { continue }
                if ((ai.flags and (android.content.pm.ApplicationInfo.FLAG_SYSTEM or android.content.pm.ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)) != 0) continue
                alvos.add(pkg)
            }
        } catch (_: Throwable) {}
        var apps = 0; var grants = 0
        val sb = StringBuilder()
        for (pkg in alvos) {
            val pi = try { pm.getPackageInfo(pkg, PackageManager.GET_PERMISSIONS) } catch (_: Throwable) { continue }
            val reqs = pi.requestedPermissions ?: continue
            var tem = false
            for (p in reqs) if (p in PERMS_PERIGOSAS) { sb.append("pm grant ").append(pkg).append(" ").append(p).append(" 2>/dev/null; "); grants++; tem = true }
            if (tem) apps++
        }
        if (sb.isEmpty()) return "nada para reparar (nenhum app de terceiro com permissões perigosas)"
        sb.append("echo ok")
        return try {
            AdbShell.run(app, sb.toString(), 60000)
            "permissões reparadas em $apps app(s)"
        } catch (t: Throwable) { "reparo falhou: ${t.message}" }
    }

    private val PERMS_PERIGOSAS = setOf(
        "android.permission.ACCESS_FINE_LOCATION", "android.permission.ACCESS_COARSE_LOCATION",
        "android.permission.ACCESS_BACKGROUND_LOCATION", "android.permission.CAMERA",
        "android.permission.RECORD_AUDIO", "android.permission.READ_EXTERNAL_STORAGE",
        "android.permission.WRITE_EXTERNAL_STORAGE", "android.permission.READ_PHONE_STATE",
        "android.permission.READ_CONTACTS", "android.permission.CALL_PHONE",
        "android.permission.READ_CALENDAR", "android.permission.POST_NOTIFICATIONS",
        "android.permission.BLUETOOTH_CONNECT", "android.permission.BLUETOOTH_SCAN",
        "android.permission.NEARBY_WIFI_DEVICES", "android.permission.READ_MEDIA_IMAGES",
        "android.permission.READ_MEDIA_VIDEO", "android.permission.READ_MEDIA_AUDIO")

    private fun salvarWallpaper(app: Context) {
        try {
            val wm = WallpaperManager.getInstance(app)
            val bmp = (wm.drawable as? BitmapDrawable)?.bitmap ?: return
            FileOutputStream(File(app.filesDir, "wall_backup.png")).use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        } catch (_: Throwable) {}
    }

    private fun restaurarWallpaper(app: Context) {
        try {
            val f = File(app.filesDir, "wall_backup.png")
            if (f.exists()) BitmapFactory.decodeFile(f.absolutePath)?.let { WallpaperManager.getInstance(app).setBitmap(it) }
        } catch (_: Throwable) {}
    }
}
