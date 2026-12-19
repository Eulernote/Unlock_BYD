package com.euler.catalog

import android.annotation.SuppressLint
import android.app.WallpaperManager
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.media.ImageReader
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * v169 — DIAGNÓSTICO COMPLETO VERSÃO GOOGLE + VARREDURA COMPLETA DO VEÍCULO.
 *
 * Feito para os carros "Google" (DiLink5 / DiLink100, Android Automotive, ex.: Song Plus), onde várias
 * funções que funcionam no DiLink3 não respondem. Duas ferramentas no menu oculto:
 *
 *  • DIAGNÓSTICO GOOGLE  — testa cada função pelo caminho que o app USA HOJE e diz ✅/❌ e o motivo.
 *  • VARREDURA COMPLETA  — além disso, para cada função, procura no sistema do carro OUTROS caminhos
 *    (serviço de propriedades do Android Automotive, API android.car, serviço da BYD, shell, cada câmera,
 *    cada provedor de localização…) e testa um a um, marcando qual o carro ACEITA. Também lista
 *    serviços, pacotes, provedores e classes da BYD/Automotive no sistema. Serve para a próxima versão
 *    trocar para o caminho que funciona naquele carro.
 *
 * Só aciona o carro (trava, vidro, ar) se [atuar] = true, sempre devolvendo ao estado anterior.
 * Nada aqui muda Device Owner, permissões do sistema ou configurações permanentes: o que for
 * "mudança de estado" (ex.: virar Device Owner) só é AVALIADO e relatado.
 * Nada lança exceção para fora. O relatório vai inteiro para a aba Diagnóstico (em partes).
 */
object GoogleScan {

    // IDs padrão do Android Automotive (VehiclePropertyIds). Usados se a classe não existir no carro.
    private val PROPS_PADRAO = linkedMapOf(
        "DOOR_LOCK" to 371198722, "WINDOW_POS" to 322964416, "WINDOW_MOVE" to 322964417, "WINDOW_LOCK" to 320867268,
        "HVAC_POWER_ON" to 354419984, "HVAC_AC_ON" to 354419973, "HVAC_TEMPERATURE_SET" to 358614275,
        "HVAC_FAN_SPEED" to 356517120, "EV_BATTERY_LEVEL" to 291504905, "PERF_ODOMETER" to 291504644,
        "PERF_VEHICLE_SPEED" to 291504647, "IGNITION_STATE" to 289408009, "RANGE_REMAINING" to 291504904,
        "INFO_EV_BATTERY_CAPACITY" to 291504390, "GEAR_SELECTION" to 289408000, "PARKING_BRAKE_ON" to 287310850,
        "HEADLIGHTS_STATE" to 289410560, "HAZARD_LIGHTS_SWITCH" to 289410872, "ENV_OUTSIDE_TEMPERATURE" to 291505923)

    private class Linha(val area: String, val item: String, val status: String, val detalhe: String)

    private class Rel(val app: Context) {
        val sb = StringBuilder()
        val resumo = ArrayList<Linha>()
        fun sec(t: String) { sb.append("\n──────── ").append(t).append(" ────────\n") }
        fun l(t: String) { sb.append(t).append('\n') }
        fun ok(area: String, item: String, det: String = "") { resumo += Linha(area, item, "✅", det); l("✅ $item${if (det.isNotBlank()) " — $det" else ""}") }
        fun no(area: String, item: String, det: String = "") { resumo += Linha(area, item, "❌", det); l("❌ $item${if (det.isNotBlank()) " — $det" else ""}") }
        fun av(area: String, item: String, det: String = "") { resumo += Linha(area, item, "⚠️", det); l("⚠️ $item${if (det.isNotBlank()) " — $det" else ""}") }
        fun achou(area: String, item: String, det: String = "") { resumo += Linha(area, item, "🔎", det); l("🔎 ALTERNATIVA QUE FUNCIONA: $item${if (det.isNotBlank()) " — $det" else ""}") }
    }

    // ---------------------------------------------------------------- entrada

    fun rodarEEnviar(ctx: Context, varredura: Boolean, atuar: Boolean, aoVivo: ((String) -> Unit)? = null, aoFim: ((String) -> Unit)? = null) {
        val app = ctx.applicationContext
        Thread {
            val txt = try { montar(app, varredura, atuar, aoVivo) } catch (t: Throwable) { "Falhou: ${t.javaClass.simpleName} ${t.message}" }
            enviarEmPartes(app, if (varredura) "VARREDURA COMPLETA" else "DIAGNÓSTICO GOOGLE", txt)
            aoFim?.invoke(txt)
            if (varredura) {
                // v171: repete microfone/câmera/localização com o app FORA da tela (uso real, Android 14)
                val ui = Handler(Looper.getMainLooper())
                ui.post { try { android.widget.Toast.makeText(app, "Varredura: aperte HOME agora (teste em segundo plano em 20 s)", android.widget.Toast.LENGTH_LONG).show() } catch (_: Throwable) {} }
                SystemClock.sleep(20000)
                val bg = try { testeSegundoPlano(app) } catch (t: Throwable) { "Teste em segundo plano falhou: ${t.javaClass.simpleName} ${t.message}" }
                enviarEmPartes(app, "VARREDURA — SEGUNDO PLANO", bg)
                ui.post { try { android.widget.Toast.makeText(app, "Teste em segundo plano enviado ao painel ✓", android.widget.Toast.LENGTH_LONG).show() } catch (_: Throwable) {} }
            }
        }.start()
    }

    fun enviarEmPartes(app: Context, titulo: String, txt: String) {
        val max = 8600
        val partes = ArrayList<String>()
        var i = 0
        while (i < txt.length) {
            var fim = minOf(txt.length, i + max)
            if (fim < txt.length) { val nl = txt.lastIndexOf('\n', fim); if (nl > i + 2000) fim = nl }
            partes += txt.substring(i, fim); i = fim
        }
        partes.forEachIndexed { k, p ->
            try { CrashReport.send(app, "completo", "[$titulo — parte ${k + 1}/${partes.size}]\n$p") } catch (_: Throwable) {}
            SystemClock.sleep(400)
        }
    }

    fun montar(ctx: Context, varredura: Boolean, atuar: Boolean, prog: ((String) -> Unit)? = null): String {
        val r = Rel(ctx.applicationContext)
        val ts = java.text.SimpleDateFormat("dd/MM/yyyy HH:mm:ss", java.util.Locale.US).format(java.util.Date())
        fun etapa(t: String, f: () -> Unit) {
            prog?.invoke(t); r.sec(t)
            try { f() } catch (e: Throwable) { r.l("ERRO na etapa: ${e.javaClass.simpleName} ${e.message}") }
        }
        val shellOk = BooleanArray(1)
        etapa("SISTEMA") { sistema(r) }
        etapa("SHELL (ADB LOCAL)") { shellOk[0] = shell(r) }
        var vid: VeiculoId.Resultado? = null
        etapa("IDENTIFICAÇÃO DO VEÍCULO (códigos do sistema)") { vid = identificacao(r, shellOk[0]) }
        etapa("DEVICE OWNER") { deviceOwner(r, shellOk[0], varredura, atuar) }
        etapa("FUNÇÕES QUE NO BYD SIMPLES USAM DEVICE OWNER — PELO SHELL") { semDono(r, shellOk[0], atuar) }
        val car = CarProps(r.app, shellOk[0])
        etapa("SERVIÇO DE PROPRIEDADES DO CARRO") { car.descobrir(r, varredura) }
        etapa("TRAVAS") { travas(r, car, atuar) }
        etapa("VIDROS") { vidros(r, car, atuar) }
        etapa("AR-CONDICIONADO") { ar(r, car, atuar) }
        etapa("TELEMETRIA") { telemetria(r, car) }
        etapa("CÂMERAS") { cameras(r, varredura, shellOk[0]) }
        etapa("PORTA DE CARREGAMENTO / TAMPA (sensor, v246)") { r.l(PortaVarredura.porNome(r.app)) }
        etapa("SENHA PARA DIRIGIR (v247, só leitura)") { r.l(SenhaVarredura.porNome(r.app)) }
        etapa("MICROFONE") { microfone(r) }
        etapa("LOCALIZAÇÃO (serve p/ mapa ao vivo?)") { localizacao(r, varredura, shellOk[0]) }
        etapa("CLUSTER / TELAS") { telas(r) }
        etapa("PAPEL DE PAREDE") { papel(r, shellOk[0]) }
        etapa("SEGUNDO PLANO / INÍCIO AUTOMÁTICO") { segundoPlano(r, shellOk[0]) }
        if (varredura) {
            etapa("DESCOBERTA: SERVIÇOS DO SISTEMA") { servicos(r, shellOk[0]) }
            etapa("DESCOBERTA: PACOTES E PROVEDORES DA BYD") { pacotes(r) }
            etapa("DESCOBERTA: MENU DESENVOLVEDOR / ADB (caça)") { menuDev(r) }
            etapa("DESCOBERTA: SONDA DE TRAVA (DiLink5 — OMS/IBydCar)") { sondaTrava(r) }
            etapa("DESCOBERTA: SONDA DE TRAVAS E PISCA (só leitura, v241)") { sondaTravaPisca(r, shellOk[0]) }
            etapa("DESCOBERTA: CLASSES DA BYD / AUTOMOTIVE NO SISTEMA") { classes(r) }
        }
        try { car.fechar() } catch (_: Throwable) {}
        // v225: função que falhou num carro que declara NÃO ter o equipamento não é defeito → ➖
        vid?.let { v ->
            val semAr = VeiculoId.tem(v, "EXIST_AC") == false
            val semVidro = VeiculoId.tem(v, "EXIST_CAR_WINDOW", "EXIST_CAR_COMMAND_WINDOW") == false
            for (i in r.resumo.indices) {
                val ln = r.resumo[i]
                if (ln.status == "❌" && ((ln.area == "Ar" && semAr) || (ln.area == "Vidros" && semVidro)))
                    r.resumo[i] = Linha(ln.area, ln.item, "➖", "carro informa que não tem este equipamento (EXIST_*)")
            }
        }

        val head = StringBuilder()
        head.append("================ ").append(if (varredura) "VARREDURA COMPLETA DO VEÍCULO" else "DIAGNÓSTICO COMPLETO — VERSÃO GOOGLE").append(" ================\n")
        val modeloCad = try { Store.prefs(r.app).getString("model", "") ?: "" } catch (_: Throwable) { "" }
        head.append("Carro ").append(Store.carId(r.app))
            .append(" · ").append(modeloCad.ifBlank { "modelo não cadastrado" })
            .append(" · ").append(ts).append(" · v").append(vc(r.app))
            .append(if (atuar) " · com acionamento" else " · só leitura").append('\n')
        vid?.let { head.append(it.linhaId(Store.carId(r.app))).append('\n') }
        head.append("\nRESUMO (✅ funciona · ❌ não funciona · ⚠️ parcial/sem confirmação · 🔎 alternativa achada · ➖ carro não tem)\n")
        for (a in r.resumo.map { it.area }.distinct()) {
            head.append("• ").append(a).append(": ")
            head.append(r.resumo.filter { it.area == a }.joinToString("  ") { "${it.status} ${it.item}" }).append('\n')
        }
        return head.toString() + r.sb.toString() + "\n================ FIM ================\n"
    }

    // ---------------------------------------------------------------- utilitários

    private fun sh(app: Context, cmd: String, ms: Int = 12000): String =
        try { AdbShell.run(app, "$cmd 2>&1", ms).output.trim() } catch (t: Throwable) { "ERRO ${t.javaClass.simpleName}" }

    private fun vc(ctx: Context): Long = try {
        val pi = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
        if (android.os.Build.VERSION.SDK_INT >= 28) pi.longVersionCode else @Suppress("DEPRECATION") pi.versionCode.toLong()
    } catch (_: Throwable) { 0 }

    private fun temPerm(ctx: Context, p: String) = try { ctx.checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED } catch (_: Throwable) { false }

    private fun err(t: Throwable): String { val c = (t as? java.lang.reflect.InvocationTargetException)?.targetException ?: t.cause ?: t; return "${c.javaClass.simpleName}: ${c.message?.take(160)}" }

    // ---------------------------------------------------------------- seções

    private fun sistema(r: Rel) {
        r.l(Platform.resumo(r.app))
        r.l("Usuário Android do app: ${Platform.androidUserId()} · uid ${android.os.Process.myUid()}")
        r.l("gbClientVersion: ${Platform.prop("persist.sys.gbClientVersion").ifBlank { "—" }}")
        r.l("Fabricante/produto: ${android.os.Build.MANUFACTURER} / ${android.os.Build.PRODUCT} / ${android.os.Build.DEVICE}")
        r.l("Android Automotive (FEATURE_AUTOMOTIVE): ${try { r.app.packageManager.hasSystemFeature("android.hardware.type.automotive") } catch (_: Throwable) { false }}")
        try {
            val um = r.app.getSystemService(Context.USER_SERVICE) as android.os.UserManager
            r.l("Usuários (visíveis ao app): ${try { um.userProfiles.size } catch (_: Throwable) { "?" }} · sistema=${try { um.isSystemUser } catch (_: Throwable) { "?" }}")
        } catch (_: Throwable) {}
    }

    private fun shell(r: Rel): Boolean {
        val out = sh(r.app, "id; echo ADBPORT=\$(getprop service.adb.tcp.port)/\$(getprop persist.adb.tcp.port); settings get global adb_enabled", 15000)
        r.l(out.take(400))
        if (android.os.Build.VERSION.SDK_INT >= 30) r.l("Android ${android.os.Build.VERSION.RELEASE}: o app fala com o ADB do próprio carro pela porta 5555 (modo TCP clássico). A \"Depuração sem fio\" com código de pareamento NÃO serve. Se o shell falhar: ligue a depuração, conecte um computador e rode  adb tcpip 5555  (e tente  adb shell setprop persist.adb.tcp.port 5555  para sobreviver ao reinício). Na 1ª vez o carro pergunta \"Permitir depuração?\" — marque \"sempre\".")
        return if (out.contains("uid=2000") || out.contains("uid=0")) { r.ok("Shell", "shell ADB local", "comandos do sistema disponíveis"); true }
        else { r.no("Shell", "shell ADB local", "sem shell: depuração desligada/porta 5555 fechada — tudo que depende de shell fica de fora"); false }
    }

    private fun deviceOwner(r: Rel, shellOk: Boolean, varredura: Boolean, atuar: Boolean) {
        val dpm = r.app.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
        val admin = ComponentName(r.app, CatalogAdminReceiver::class.java)
        val isDo = try { dpm.isDeviceOwnerApp(r.app.packageName) } catch (_: Throwable) { false }
        val isPo = try { dpm.isProfileOwnerApp(r.app.packageName) } catch (_: Throwable) { false }
        val adm = try { dpm.isAdminActive(admin) } catch (_: Throwable) { false }
        r.l("Device Owner: $isDo · Profile Owner: $isPo · admin ativo: $adm")
        if (isDo) r.ok("Device Owner", "Device Owner") else if (isPo) r.av("Device Owner", "Device Owner", "não, mas é Profile Owner (dá parte das funções)") else r.no("Device Owner", "Device Owner", "não está definido")
        if (!shellOk) { r.l("Sem shell: não dá para avaliar o motivo pelo sistema."); return }
        val users = sh(r.app, "pm list users", 8000)
        r.l("pm list users:\n$users")
        val contas = sh(r.app, "dumpsys account | grep -iE 'Account \\{|Accounts:' | head -12", 9000)
        try {
            val inv = AdbShell.inventarioDono(r.app)
            r.l("Contas no carro (${inv.contas.size}):" + (if (inv.contas.isEmpty()) " nenhuma" else "\n" + inv.contas.joinToString("\n") { "  • " + it.longo }))
            r.l("Administradores ativos (${inv.admins.size}):" + (if (inv.admins.isEmpty()) " nenhum" else "\n" + inv.admins.joinToString("\n") { "  • $it" }))
            if (inv.donos.isNotEmpty()) r.l("Donos já definidos:\n" + inv.donos.joinToString("\n") { "  • $it" })
        } catch (_: Throwable) { r.l("Contas no aparelho:\n${contas.ifBlank { "(nenhuma listada)" }}") }
        r.l("Provisionado: device_provisioned=${sh(r.app, "settings get global device_provisioned", 5000)} · user_setup_complete=${sh(r.app, "settings get secure user_setup_complete", 5000)}")
        val dono = sh(r.app, "dumpsys device_policy | grep -iE 'Device Owner|Profile Owner|admin=|ComponentInfo|mUserId|user [0-9]' | head -20", 9000)
        r.l("Device policy atual:\n${dono.ifBlank { "(nenhum dono)" }}")
        if (!isDo) {
            val nUsers = Regex("UserInfo\\{").findAll(users).count()
            val nContas = Regex("Account \\{").findAll(contas).count()
            val motivos = ArrayList<String>()
            if (nUsers > 1) motivos += "$nUsers usuários no carro (Device Owner exige 1 só, ou só o usuário 0 sem contas)"
            if (nContas > 0) motivos += "$nContas conta(s) cadastrada(s) (Google/BYD) — o Android recusa Device Owner com conta"
            if (dono.contains("Device Owner", true)) motivos += "já existe OUTRO Device Owner no carro"
            val meu = Platform.androidUserId()
            val headless = sh(r.app, "getprop ro.fw.mu.headless_system_user", 5000)
            val noUser0 = sh(r.app, "pm list packages --user 0 ${r.app.packageName}", 6000)
            r.l("Usuário do sistema 'sem tela' (headless, típico do Android Automotive): ${headless.ifBlank { "não informado" }}")
            r.l("App instalado no usuário 0: ${if (noUser0.contains(r.app.packageName)) "sim" else "NÃO (o Device Owner fica no usuário 0; sem o app lá o dpm recusa)"} · app roda no usuário $meu")
            if (headless.contains("true")) motivos += "Android Automotive com usuário 0 'sem tela': o Device Owner precisa ficar no usuário 0 e o app roda no $meu"
            r.l("Por que não dá Device Owner aqui: " + (if (motivos.isEmpty()) "nenhum bloqueio óbvio — veja o erro real abaixo" else motivos.joinToString("; ")))
            if (atuar) {
                // TENTATIVA REAL (é o que queremos que funcione). Guarda o erro exato do Android.
                val comp = admin.flattenToShortString()
                val t1 = sh(r.app, "dpm set-device-owner $comp", 20000)
                r.l("Tentativa 1 — dpm set-device-owner $comp:\n  ${t1.take(400)}")
                var virou = try { dpm.isDeviceOwnerApp(r.app.packageName) } catch (_: Throwable) { false }
                if (!virou && meu != 0) {
                    val t2 = sh(r.app, "dpm set-device-owner --user $meu $comp", 20000)
                    r.l("Tentativa 2 — no usuário do motorista ($meu):\n  ${t2.take(400)}")
                    virou = try { dpm.isDeviceOwnerApp(r.app.packageName) } catch (_: Throwable) { false }
                }
                if (virou) r.achou("Device Owner", "Device Owner definido agora pela varredura")
                else {
                    r.no("Device Owner", "tentativa real de Device Owner", t1.lines().firstOrNull { it.contains("Exception", true) || it.contains("Error", true) || it.contains("not", true) }?.take(160) ?: t1.take(160))
                    // Profile Owner: testa se o carro ACEITARIA e desfaz na hora (só para saber se é alternativa).
                    val t3 = sh(r.app, "dpm set-profile-owner --user $meu $comp", 20000)
                    val po = try { dpm.isProfileOwnerApp(r.app.packageName) } catch (_: Throwable) { false }
                    r.l("Teste Profile Owner (usuário $meu):\n  ${t3.take(300)}")
                    if (po) {
                        @Suppress("DEPRECATION") try { dpm.clearProfileOwner(admin) } catch (_: Throwable) {}
                        val ainda = try { dpm.isProfileOwnerApp(r.app.packageName) } catch (_: Throwable) { false }
                        r.achou("Device Owner", "Profile Owner é ACEITO neste carro", if (ainda) "ficou definido (não consegui desfazer)" else "testado e desfeito — dá ocultar apps e conceder permissões no usuário do motorista")
                    } else r.no("Device Owner", "Profile Owner", t3.take(140))
                }
            } else r.l("(só leitura: não tentei definir o Device Owner — use \"Testar tudo\" para ver o erro real do Android)")
            if (varredura) {
                val meuUser = Platform.androidUserId()
                r.l("Alternativas avaliadas (NÃO aplicadas):")
                r.l("  • Profile Owner no usuário $meuUser: 'dpm set-profile-owner --user $meuUser ${admin.flattenToShortString()}' — dá ocultar apps (modo revisão) e conceder permissões DENTRO do usuário do motorista, sem precisar ser o único usuário. ${if (nContas > 0) "Pode ser recusado por haver contas." else "Sem contas: tende a aceitar."}")
                r.l("  • Device Owner no usuário 0 após remover contas: possível só se o carro tiver 1 usuário.")
                r.l("  • Sem dono: permissões por 'pm grant' (shell) e 'appops' — o que funcionar fica listado nas seções abaixo.")
            }
        }
    }

    /**
     * O que no BYD simples depende de Device Owner, testado aqui pelo SHELL (ADB), que é o que o carro
     * Google tem. Também confere o detalhe do Android multiusuário: comando de shell sem "--user N"
     * vale para o usuário 0, e o app no carro Google roda no usuário 10.
     */
    private fun semDono(r: Rel, shellOk: Boolean, atuar: Boolean) {
        if (!shellOk) { r.no("Sem Device Owner", "testes pelo shell", "sem shell"); return }
        val pkg = r.app.packageName
        val u = Platform.androidUserId()
        val us = if (u != 0) " --user $u" else ""
        r.l("App no usuário $u — os comandos abaixo usam$us${if (us.isBlank()) " (usuário 0)" else ""}")

        // 1) Conceder permissões (no BYD simples: setPermissionGrantState do Device Owner)
        val perms = listOf("android.permission.ACCESS_FINE_LOCATION", "android.permission.RECORD_AUDIO", "android.permission.CAMERA") +
            CarCtl.PERMS.map { "android.permission.$it" }.filter { it.contains("BYDAUTO") } +
            listOf("CAR_ENERGY", "CAR_SPEED", "CAR_POWERTRAIN", "CAR_INFO", "CAR_EXTERIOR_ENVIRONMENT", "CAR_MILEAGE", "CONTROL_CAR_DOORS", "CONTROL_CAR_WINDOWS", "CONTROL_CAR_CLIMATE").map { "android.car.permission.$it" }
        val antes = perms.count { temPerm(r.app, it) }
        val semUser = sh(r.app, perms.joinToString("; ") { "pm grant $pkg $it" }, 20000)
        val depois1 = perms.count { temPerm(r.app, it) }
        val comUser = if (us.isNotBlank()) sh(r.app, perms.joinToString("; ") { "pm grant$us $pkg $it" }, 20000) else ""
        val depois2 = perms.count { temPerm(r.app, it) }
        r.l("Permissões concedidas ao app: antes $antes/${perms.size} · após pm grant sem --user $depois1 · com --user $depois2")
        val negadas = perms.filter { !temPerm(r.app, it) }
        if (negadas.isNotEmpty()) r.l("Ainda negadas: ${negadas.joinToString { it.substringAfterLast('.') }}\nErros do pm: ${(semUser + "\n" + comUser).lines().filter { it.isNotBlank() }.distinct().take(6).joinToString(" | ").take(500)}")
        if (depois2 > depois1 && us.isNotBlank()) r.achou("Sem Device Owner", "conceder permissões pelo shell COM --user $u", "sem o --user o comando caía no usuário 0 (o app atual não usa o --user)")
        else if (depois2 > antes || negadas.isEmpty()) r.ok("Sem Device Owner", "conceder permissões pelo shell")
        else r.no("Sem Device Owner", "conceder permissões pelo shell", "nenhuma nova concedida")

        // 2) AppOps / segundo plano / início automático
        val ops = sh(r.app, "cmd appops set$us $pkg RUN_ANY_IN_BACKGROUND allow; cmd appops set$us $pkg RUN_IN_BACKGROUND allow; dumpsys deviceidle whitelist +$pkg; cmd appops get$us $pkg RUN_ANY_IN_BACKGROUND", 12000)
        r.l("appops/segundo plano: ${ops.replace("\n", " | ").take(300)}")
        if (ops.contains("allow", true)) r.ok("Sem Device Owner", "liberar segundo plano (appops/deviceidle)") else r.av("Sem Device Owner", "liberar segundo plano", ops.take(100))

        // 3) Instalar/atualizar apps em silêncio (no BYD simples: PackageInstaller do Device Owner)
        val cria = sh(r.app, "pm install-create$us -r", 10000)
        val sid = Regex("\\[(\\d+)\\]").find(cria)?.groupValues?.get(1)
        if (sid != null) { sh(r.app, "pm install-abandon $sid", 8000); r.ok("Sem Device Owner", "instalar/atualizar apps em silêncio pelo shell", "sessão de instalação criada e descartada (pm install)") }
        else r.no("Sem Device Owner", "instalar apps pelo shell", cria.take(120))

        // 4) Modo revisão (no BYD simples: setApplicationHidden do Device Owner) — alternativa: pm disable-user
        val alvo = try { Store.catalogPackages().firstOrNull { it != pkg && r.app.packageManager.getLaunchIntentForPackage(it) != null && !it.contains("gms") && !it.contains("equalizer") } } catch (_: Throwable) { null }
        if (alvo == null) r.av("Sem Device Owner", "esconder apps (modo revisão)", "nenhum app da loja instalado para testar")
        else if (!atuar) r.l("Esconder apps: teste em '$alvo' só no modo \"Testar tudo\"")
        else {
            val d = sh(r.app, "pm disable-user$us $alvo", 10000)
            SystemClock.sleep(600)
            val oculto = try { !r.app.packageManager.getApplicationInfo(alvo, 0).enabled } catch (_: Throwable) { false }
            val e = sh(r.app, "pm enable$us $alvo", 10000)
            val voltou = try { r.app.packageManager.getApplicationInfo(alvo, 0).enabled } catch (_: Throwable) { false }
            r.l("pm disable-user $alvo → ${d.take(120)} · sumiu=$oculto · pm enable → ${e.take(80)} · voltou=$voltou")
            if (oculto && voltou) r.achou("Sem Device Owner", "esconder/reexibir apps pelo shell (pm disable-user/enable)", "serve para o modo revisão sem Device Owner")
            else if (!voltou) r.no("Sem Device Owner", "esconder apps", "ATENÇÃO: '$alvo' pode ter ficado desativado — reexiba pelo menu oculto")
            else r.no("Sem Device Owner", "esconder apps pelo shell", d.take(120))
        }

        // 5) Acessibilidade (guardião: mantém o carro online com o app fechado)
        val a0 = try { AutostartService.isEnabled(r.app) } catch (_: Throwable) { false }
        if (!a0 && atuar) {
            val comp = ComponentName(r.app, AutostartService::class.java).flattenToString()
            sh(r.app, "CUR=\$(settings$us get secure enabled_accessibility_services); [ \"\$CUR\" = null ] && CUR=; case \":\$CUR:\" in *:$comp:*) ;; *) settings$us put secure enabled_accessibility_services \"\${CUR:+\$CUR:}$comp\" ;; esac; settings$us put secure accessibility_enabled 1", 10000)
            SystemClock.sleep(1500)
        }
        val a1 = try { AutostartService.isEnabled(r.app) } catch (_: Throwable) { false }
        if (a1) r.ok("Sem Device Owner", "acessibilidade (guardião online)", if (a0) "já estava ligada" else "ligada agora pelo shell") else r.no("Sem Device Owner", "acessibilidade (guardião online)", if (atuar) "o shell não conseguiu ligar" else "desligada (teste em \"Testar tudo\")")

        // 6) Localização do sistema ligada (no BYD simples a autocura usa o shell também)
        val loc = sh(r.app, "settings$us get secure location_mode; cmd location is-location-enabled$us", 8000)
        r.l("Localização do sistema: ${loc.replace("\n", " | ")}")

        // 7) Ligar/desligar a tela/central, câmeras e cluster pelo shell (o que dá para chamar)
        r.l("input/am/wm disponíveis: " + sh(r.app, "which input am wm cmd settings dpm pm appops 2>/dev/null | tr '\\n' ' '", 6000))
    }

    // ---------------------------------------------------------------- serviço de propriedades

    /**
     * Acesso às propriedades do carro por TODOS os caminhos conhecidos, com leitura e escrita:
     *  A) API android.car no próprio app (CarPropertyManager)
     *  B) Serviço da BYD (ICarPropertyService) pelo provider, via Stub/Proxy por reflexão
     *  C) Shell: cmd car_service get-/set-property-value
     */
    private class CarProps(val app: Context, val shellOk: Boolean) {
        var ids: Map<String, Int> = PROPS_PADRAO
        var carObj: Any? = null
        var cpm: Any? = null
        var bydSvc: Any? = null
        val caminhosLeitura = LinkedHashMap<String, Boolean>()
        var carSvc = false   // v186: só usa "shell car_service" se o serviço existir (senão marcava OK falso)
        val log = StringBuilder()

        fun descobrir(r: Rel, varredura: Boolean) {
            // IDs reais, se a classe existir
            try {
                val c = Class.forName("android.car.VehiclePropertyIds")
                val m = LinkedHashMap<String, Int>()
                for (k in PROPS_PADRAO.keys) try { m[k] = c.getField(k).getInt(null) } catch (_: Throwable) { m[k] = PROPS_PADRAO[k]!! }
                ids = m; r.l("android.car.VehiclePropertyIds: presente")
            } catch (_: Throwable) { r.l("android.car.VehiclePropertyIds: ausente (uso os IDs padrão do Android Automotive)") }

            // A) android.car
            try {
                val carCls = Class.forName("android.car.Car")
                val create = carCls.getMethod("createCar", Context::class.java)
                carObj = create.invoke(null, app)
                cpm = carCls.getMethod("getCarManager", String::class.java).invoke(carObj, "property")
                if (cpm != null) {
                    r.ok("Propriedades", "API android.car no app", "CarPropertyManager aberto")
                    try {
                        val lista = cpm!!.javaClass.getMethod("getPropertyList").invoke(cpm) as? List<*>
                        r.l("Propriedades que o app ENXERGA pela API android.car: ${lista?.size ?: 0}")
                        if (varredura && lista != null) r.l("  " + lista.take(120).joinToString(" ") { p -> try { "0x" + Integer.toHexString(p!!.javaClass.getMethod("getPropertyId").invoke(p) as Int) } catch (_: Throwable) { "?" } })
                    } catch (t: Throwable) { r.l("getPropertyList: ${err(t)}") }
                } else r.no("Propriedades", "API android.car no app", "getCarManager(property) devolveu null")
            } catch (t: Throwable) { r.no("Propriedades", "API android.car no app", err(t)) }

            // B) serviço da BYD pelo provider
            try {
                val (ok, txt) = CarCtl5.sondar(app)
                r.l("Serviço BYD (CarServiceProvider):\n" + txt.lines().joinToString("\n") { "  $it" })
                val b = binderBYD()
                if (b != null) {
                    try {
                        val stub = Class.forName(CarCtl5.IFACE + "\$Stub")
                        bydSvc = stub.getMethod("asInterface", IBinder::class.java).invoke(null, b)
                    } catch (_: Throwable) {}
                    if (bydSvc != null) {
                        r.ok("Propriedades", "serviço BYD ICarPropertyService", "interface montada (${bydSvc!!.javaClass.name})")
                        if (varredura) r.l("  métodos: " + bydSvc!!.javaClass.methods.filter { it.declaringClass.name.contains("car", true) }
                            .joinToString(" | ") { m -> m.name + "(" + m.parameterTypes.joinToString(",") { it.simpleName } + ")" }.take(2500))
                    } else if (ok) r.av("Propriedades", "serviço BYD ICarPropertyService", "binder existe, mas a classe de interface não está no sistema (só transact cru)")
                    else r.no("Propriedades", "serviço BYD ICarPropertyService")
                } else r.no("Propriedades", "serviço BYD ICarPropertyService", "sem binder")
            } catch (t: Throwable) { r.no("Propriedades", "serviço BYD ICarPropertyService", err(t)) }

            // C) shell
            if (shellOk) {
                val help = sh(app, "cmd car_service help | grep -iE 'property' | head -8", 9000)
                if (help.contains("property", true)) {
                    carSvc = true
                    r.ok("Propriedades", "shell: cmd car_service", "disponível")
                    r.l(help)
                    if (varredura) {
                        val tudo = sh(app, "cmd car_service get-property-value | head -c 6000", 20000)
                        r.l("Todas as propriedades (cmd car_service get-property-value, até 6 KB):\n$tudo")
                    }
                } else r.no("Propriedades", "shell: cmd car_service", help.take(160).ifBlank { "sem resposta" })
            }
        }

        private fun binderBYD(): IBinder? {
            try {
                val cur = app.contentResolver.query(android.net.Uri.parse(CarCtl5.PROVIDER), null, null, null, null)
                cur?.use { c ->
                    val ex = c.extras ?: return@use
                    try { ex.classLoader = GoogleScan::class.java.classLoader } catch (_: Throwable) {}
                    @Suppress("DEPRECATION") val p = ex.getParcelable<android.os.Parcelable>("binder") ?: return@use
                    for (f in p.javaClass.declaredFields) if (IBinder::class.java.isAssignableFrom(f.type)) { f.isAccessible = true; (f.get(p) as? IBinder)?.let { return it } }
                }
            } catch (_: Throwable) {}
            return try {
                val get = Class.forName("android.os.ServiceManager").getMethod("getService", String::class.java)
                listOf("byd_car_property", "byd_car_service", "car_property").firstNotNullOfOrNull { n -> try { get.invoke(null, n) as? IBinder } catch (_: Throwable) { null } }
            } catch (_: Throwable) { null }
        }

        fun fechar() { try { carObj?.javaClass?.getMethod("disconnect")?.invoke(carObj) } catch (_: Throwable) {} }

        /** Lê uma propriedade por todos os caminhos. Devolve (caminho -> valor ou erro). */
        fun ler(nome: String, area: Int = 0): LinkedHashMap<String, String> {
            val id = ids[nome] ?: return linkedMapOf("?" to "id desconhecido")
            val out = LinkedHashMap<String, String>()
            cpm?.let { m ->
                out["android.car"] = try {
                    val v = m.javaClass.getMethod("getProperty", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType).invoke(m, id, area)
                    val valor = v?.javaClass?.getMethod("getValue")?.invoke(v)
                    "OK " + valorStr(valor)
                } catch (t: Throwable) { "ERRO " + err(t) }
            }
            bydSvc?.let { s ->
                val gm = s.javaClass.methods.firstOrNull { it.name.equals("getProperty", true) && it.parameterTypes.size == 2 && it.parameterTypes.all { p -> p == Int::class.javaPrimitiveType } }
                if (gm != null) out["serviço BYD"] = try {
                    val v = gm.invoke(s, id, area)
                    "OK " + valorStr(try { v?.javaClass?.getMethod("getValue")?.invoke(v) } catch (_: Throwable) { v })
                } catch (t: Throwable) { "ERRO " + err(t) }
            }
            if (shellOk) {
                val o = sh(app, "cmd car_service get-property-value $id $area | head -c 600", 9000)
                out["shell car_service"] = if (o.contains("value", true) && !o.contains("exception", true) && !o.contains("error", true)) "OK " + o.replace("\n", " ").take(220) else "ERRO " + o.replace("\n", " ").take(160)
            }
            for ((k, v) in out) caminhosLeitura[k] = (caminhosLeitura[k] ?: false) || v.startsWith("OK")
            return out
        }

        /** Áreas declaradas da propriedade (pela saída do shell), para portas/vidros. */
        fun areas(nome: String): List<Int> {
            val id = ids[nome] ?: return listOf(0)
            val set = LinkedHashSet<Int>()
            if (shellOk) {
                val o = sh(app, "cmd car_service get-property-value $id | head -c 3000", 9000)
                Regex("(?i)area(?:Id)?\\s*[:=]\\s*(0x[0-9a-f]+|\\d+)").findAll(o).forEach { m ->
                    val s = m.groupValues[1]; try { set += if (s.startsWith("0x", true)) Integer.parseInt(s.substring(2), 16) else s.toInt() } catch (_: Throwable) {}
                }
            }
            cpm?.let { m ->
                try {
                    val cfgs = m.javaClass.getMethod("getPropertyList").invoke(m) as? List<*>
                    cfgs?.firstOrNull { c -> try { c!!.javaClass.getMethod("getPropertyId").invoke(c) == id } catch (_: Throwable) { false } }?.let { c ->
                        (c.javaClass.getMethod("getAreaIds").invoke(c) as? IntArray)?.forEach { set += it }
                    }
                } catch (_: Throwable) {}
            }
            if (set.isEmpty()) set += 0
            return set.toList()
        }

        /** Escreve por um caminho específico. Devolve "OK ..." ou "ERRO ...". */
        fun escrever(caminho: String, nome: String, area: Int, valor: Any): String {
            val id = ids[nome] ?: return "ERRO id desconhecido"
            return try {
                when (caminho) {
                    "android.car" -> {
                        val m = cpm ?: return "ERRO API indisponível"
                        when (valor) {
                            is Boolean -> m.javaClass.getMethod("setBooleanProperty", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, Boolean::class.javaPrimitiveType).invoke(m, id, area, valor)
                            is Float -> m.javaClass.getMethod("setFloatProperty", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, Float::class.javaPrimitiveType).invoke(m, id, area, valor)
                            else -> m.javaClass.getMethod("setIntProperty", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType).invoke(m, id, area, (valor as Number).toInt())
                        }
                        "OK enviado"
                    }
                    "serviço BYD" -> {
                        val s = bydSvc ?: return "ERRO serviço indisponível"
                        val cpv = Class.forName("android.car.hardware.CarPropertyValue")
                        val ctor = cpv.getConstructor(Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, Any::class.java)
                        val v = ctor.newInstance(id, area, valor)
                        val sm = s.javaClass.methods.firstOrNull { it.name.equals("setProperty", true) && it.parameterTypes.isNotEmpty() && it.parameterTypes[0] == cpv }
                            ?: return "ERRO sem setProperty(CarPropertyValue)"
                        val args = arrayOfNulls<Any>(sm.parameterTypes.size); args[0] = v
                        for (i in 1 until args.size) args[i] = if (sm.parameterTypes[i] == Int::class.javaPrimitiveType) 0 else null
                        sm.invoke(s, *args); "OK enviado"
                    }
                    "shell car_service" -> {
                        val dado = when (valor) { is Boolean -> if (valor) "true" else "false"; else -> valor.toString() }
                        val o = sh(app, "cmd car_service set-property-value $id $area $dado", 9000)
                        if (o.contains("exception", true) || o.contains("error", true) || o.contains("denied", true) || o.contains("unknown", true) || o.contains("can't find", true) || o.contains("not found", true) || o.startsWith("ERRO")) "ERRO " + o.take(160) else "OK " + o.take(80).ifBlank { "sem erro" }
                    }
                    else -> "ERRO caminho desconhecido"
                }
            } catch (t: Throwable) { "ERRO " + err(t) }
        }

        fun caminhosEscrita(): List<String> = buildList { if (cpm != null) add("android.car"); if (bydSvc != null) add("serviço BYD"); if (shellOk && carSvc) add("shell car_service") }

        private fun valorStr(v: Any?): String = when (v) {
            null -> "null"
            is Array<*> -> v.joinToString(",", "[", "]")
            is IntArray -> v.joinToString(",", "[", "]")
            is FloatArray -> v.joinToString(",", "[", "]")
            else -> v.toString()
        }
    }

    private fun leituraResumo(m: Map<String, String>): String = m.entries.joinToString(" · ") { "${it.key}: ${it.value.take(90)}" }
    private fun primeiroValor(m: Map<String, String>): String? = m.values.firstOrNull { it.startsWith("OK") }

    // ---------------------------------------------------------------- funções do carro

    private fun caminhoAtual(r: Rel, cmd: String): String = try { AdbShell.carCtl(r.app, cmd).output.trim().take(200) } catch (t: Throwable) { "ERRO ${err(t)}" }

    private fun travas(r: Rel, car: CarProps, atuar: Boolean) {
        val leitura0 = car.ler("DOOR_LOCK", car.areas("DOOR_LOCK").first())
        r.l("Leitura DOOR_LOCK: ${leituraResumo(leitura0)}")
        if (primeiroValor(leitura0) != null) r.ok("Travas", "ler estado da trava") else r.no("Travas", "ler estado da trava", "nenhum caminho leu")
        r.l("Caminho ATUAL do app (BYDAuto, DiLink3) — estado: ${caminhoAtual(r, "state")}")
        if (!atuar) { r.l("(só leitura: não acionei as travas)"); return }
        // 1) caminho atual
        val a1 = caminhoAtual(r, "lock"); SystemClock.sleep(1500)
        val l1 = car.ler("DOOR_LOCK", car.areas("DOOR_LOCK").first())
        val a2 = caminhoAtual(r, "unlock"); SystemClock.sleep(1200)
        r.l("Caminho atual: trancar → $a1 · leitura depois: ${leituraResumo(l1)} · destrancar → $a2")
        val atualOk = a1.contains("=0") && !a1.contains("ERRO")
        if (atualOk) r.av("Travas", "trancar/destrancar (caminho atual)", "comando aceito (=0); este carro não devolve confirmação — confira se trancou")
        else r.no("Travas", "trancar/destrancar (caminho atual)", a1.take(120))
        // 2) alternativas (propriedade DOOR_LOCK por cada caminho, em cada área)
        val areas = car.areas("DOOR_LOCK")
        r.l("Áreas de porta: ${areas.joinToString { "0x" + Integer.toHexString(it) }}")
        for (cam in car.caminhosEscrita()) {
            val res = areas.map { ar -> car.escrever(cam, "DOOR_LOCK", ar, true) }
            SystemClock.sleep(1500)
            val depois = car.ler("DOOR_LOCK", areas.first())
            val volta = areas.map { ar -> car.escrever(cam, "DOOR_LOCK", ar, false) }
            SystemClock.sleep(800)
            val okEnvio = res.any { it.startsWith("OK") }
            val confirmou = primeiroValor(depois)?.contains("true", true) == true
            r.l("• DOOR_LOCK via $cam: trancar=${res.joinToString("/").take(160)} · leitura=${leituraResumo(depois).take(160)} · destrancar=${volta.joinToString("/").take(100)}")
            when {
                okEnvio && confirmou -> r.achou("Travas", "trancar via $cam", "confirmado pela leitura (DOOR_LOCK=true)")
                okEnvio -> r.av("Travas", "trancar via $cam", "aceito, sem confirmação de leitura — confira no carro")
                else -> r.no("Travas", "trancar via $cam", res.firstOrNull()?.take(120) ?: "")
            }
        }
    }

    private fun vidros(r: Rel, car: CarProps, atuar: Boolean) {
        val areas = car.areas("WINDOW_POS")
        val pos0 = car.ler("WINDOW_POS", areas.first())
        r.l("Leitura WINDOW_POS: ${leituraResumo(pos0)} · áreas ${areas.joinToString { "0x" + Integer.toHexString(it) }}")
        if (primeiroValor(pos0) != null) r.ok("Vidros", "ler posição dos vidros") else r.no("Vidros", "ler posição dos vidros")
        if (!atuar) { r.l("(só leitura: não mexi nos vidros)"); return }
        // caminho atual: abrir 1 s, parar, fechar 1,3 s, parar
        val a = caminhoAtual(r, "win 1 0"); SystemClock.sleep(1000); caminhoAtual(r, "win 3 0")
        caminhoAtual(r, "win 2 0"); SystemClock.sleep(1300); caminhoAtual(r, "win 3 0")
        r.l("Caminho atual (setBodyWindowCtrlState): $a")
        if (a.contains("=0") && !a.contains("ERRO")) r.av("Vidros", "vidros (caminho atual)", "aceito — confira se o vidro mexeu") else r.no("Vidros", "vidros (caminho atual)", a.take(120))
        // alternativas: WINDOW_MOVE (+1 abre, -1 fecha, 0 para) na 1ª área (janela do motorista)
        val ar = car.areas("WINDOW_MOVE").first()
        for (cam in car.caminhosEscrita()) {
            val ab = car.escrever(cam, "WINDOW_MOVE", ar, 1); SystemClock.sleep(900); car.escrever(cam, "WINDOW_MOVE", ar, 0)
            val meio = car.ler("WINDOW_POS", ar)
            car.escrever(cam, "WINDOW_MOVE", ar, -1); SystemClock.sleep(1200); car.escrever(cam, "WINDOW_MOVE", ar, 0)
            r.l("• WINDOW_MOVE via $cam (área 0x${Integer.toHexString(ar)}): abrir=${ab.take(120)} · posição no meio=${leituraResumo(meio).take(140)}")
            val mudou = primeiroValor(meio) != null && primeiroValor(meio) != primeiroValor(pos0)
            when {
                ab.startsWith("OK") && mudou -> r.achou("Vidros", "vidro via $cam", "posição mudou na leitura")
                ab.startsWith("OK") -> r.av("Vidros", "vidro via $cam", "aceito, sem confirmação — confira se mexeu")
                else -> r.no("Vidros", "vidro via $cam", ab.take(120))
            }
        }
    }

    private fun ar(r: Rel, car: CarProps, atuar: Boolean) {
        r.l("Caminho ATUAL (BYDAuto) — estado do ar: ${try { CarCtl.acState(r.app)?.toString() ?: "sem leitura" } catch (t: Throwable) { err(t) }}")
        val l0 = car.ler("HVAC_POWER_ON", car.areas("HVAC_POWER_ON").first())
        r.l("Leitura HVAC_POWER_ON: ${leituraResumo(l0)}")
        r.l("Leitura HVAC_TEMPERATURE_SET: ${leituraResumo(car.ler("HVAC_TEMPERATURE_SET", car.areas("HVAC_TEMPERATURE_SET").first()))}")
        r.l("Leitura HVAC_FAN_SPEED: ${leituraResumo(car.ler("HVAC_FAN_SPEED", car.areas("HVAC_FAN_SPEED").first()))}")
        if (primeiroValor(l0) != null) r.ok("Ar", "ler estado do ar") else if (CarCtl.acState(r.app) != null) r.ok("Ar", "ler estado do ar (caminho atual)") else r.no("Ar", "ler estado do ar")
        if (!atuar) { r.l("(só leitura: não liguei o ar)"); return }
        val a = caminhoAtual(r, "ac_on"); SystemClock.sleep(1500)
        val depois = try { CarCtl.acState(r.app)?.toString() } catch (_: Throwable) { null }
        caminhoAtual(r, "ac_off")
        r.l("Caminho atual: ligar → $a · leitura: ${depois ?: "—"}")
        if (a.contains("=0") && !a.contains("ERRO")) r.ok("Ar", "ligar ar (caminho atual)") else r.no("Ar", "ligar ar (caminho atual)", a.take(120))
        val area = car.areas("HVAC_POWER_ON").first()
        val antes = primeiroValor(l0)?.contains("true", true) == true
        for (cam in car.caminhosEscrita()) {
            val on = car.escrever(cam, "HVAC_POWER_ON", area, !antes); SystemClock.sleep(1500)
            val lido = car.ler("HVAC_POWER_ON", area)
            car.escrever(cam, "HVAC_POWER_ON", area, antes)   // volta ao que estava
            r.l("• HVAC_POWER_ON via $cam: ${if (!antes) "ligar" else "desligar"}=${on.take(120)} · leitura=${leituraResumo(lido).take(140)}")
            val conf = primeiroValor(lido)?.contains((!antes).toString(), true) == true
            when {
                on.startsWith("OK") && conf -> r.achou("Ar", "ar via $cam", "confirmado pela leitura")
                on.startsWith("OK") -> r.av("Ar", "ar via $cam", "aceito, sem confirmação")
                else -> r.no("Ar", "ar via $cam", on.take(120))
            }
        }
    }

    private fun telemetria(r: Rel, car: CarProps) {
        val t = try { Telemetry.read(r.app) } catch (e: Throwable) { null }
        r.l("Caminho ATUAL (Telemetry.read): ${t?.toString()?.take(500) ?: "sem leitura"}")
        if (t != null && (t.has("soc") || t.has("odo"))) r.ok("Telemetria", "telemetria (caminho atual)", "soc=${t.opt("soc")} odo=${t.opt("odo")}") else r.no("Telemetria", "telemetria (caminho atual)")
        for (p in listOf("EV_BATTERY_LEVEL", "PERF_ODOMETER", "RANGE_REMAINING", "PERF_VEHICLE_SPEED", "IGNITION_STATE", "GEAR_SELECTION", "INFO_EV_BATTERY_CAPACITY", "ENV_OUTSIDE_TEMPERATURE")) {
            val l = car.ler(p)
            r.l("• $p: ${leituraResumo(l)}")
            if (primeiroValor(l) != null && (t == null || !(t.has("soc") && t.has("odo")))) {
                val cam = l.entries.first { it.value.startsWith("OK") }.key
                r.achou("Telemetria", "$p via $cam")
            }
        }
    }

    // ---------------------------------------------------------------- câmeras

    private fun cameras(r: Rel, varredura: Boolean, shellOk: Boolean) {
        r.l("AVMCamera da BYD (caminho atual): " + try { Class.forName("android.hardware.AVMCamera"); "classe presente" } catch (t: Throwable) { "ausente (${t.javaClass.simpleName})" })
        val temAvm = try { Class.forName("android.hardware.AVMCamera"); true } catch (_: Throwable) { false }
        // v232: sem a classe AVMCamera a lista vem dos ids genéricos — não é "OK pelo caminho atual" (falso ✅ no Chery)
        val avm = if (!temAvm) emptyList<Any>() else try { LiveCam.listCams() } catch (_: Throwable) { emptyList<Any>() }
        if (avm.isNotEmpty()) r.ok("Câmeras", "câmeras pelo caminho atual (AVMCamera)", "${avm.size}: ${avm.joinToString()}") else r.no("Câmeras", "câmeras pelo caminho atual (AVMCamera)")
        if (!temPerm(r.app, android.Manifest.permission.CAMERA)) r.av("Câmeras", "permissão CAMERA", "não concedida")
        val cm = r.app.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val ids = try { cm.cameraIdList.toList() } catch (t: Throwable) { r.l("Camera2: ${err(t)}"); emptyList() }
        r.l("Camera2 (padrão Android): ${ids.size} câmera(s): ${ids.joinToString()}")
        for (id in ids) {
            val ch = try { cm.getCameraCharacteristics(id) } catch (_: Throwable) { null }
            val face = when (ch?.get(CameraCharacteristics.LENS_FACING)) { CameraCharacteristics.LENS_FACING_BACK -> "traseira"; CameraCharacteristics.LENS_FACING_FRONT -> "frontal"; CameraCharacteristics.LENS_FACING_EXTERNAL -> "externa"; else -> "?" }
            val sz = try { ch?.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)?.getOutputSizes(ImageFormat.YUV_420_888)?.take(4)?.joinToString() } catch (_: Throwable) { null }
            r.l("  id $id ($face) tamanhos: ${sz ?: "?"}")
            if (varredura || avm.isEmpty()) {
                val res = testaCamera2(r.app, cm, id)
                r.l("    teste de imagem: $res")
                if (res.startsWith("OK")) r.achou("Câmeras", "Camera2 id $id ($face)", res.removePrefix("OK ").take(80))
                else r.no("Câmeras", "Camera2 id $id", res.take(100))
            }
        }
        if (varredura && shellOk) {
            r.l("Serviços de câmera/EVS no sistema:\n" + sh(r.app, "service list | grep -iE 'camera|evs|avm|panoram|360' | head -20", 9000))
            r.l("Provedores de câmera (HAL):\n" + sh(r.app, "dumpsys media.camera | grep -iE 'Device [0-9]|Camera ID|facing|Number of camera' | head -24", 12000))
        }
    }

    /** Abre a câmera, pega 1 quadro e mede o brilho (quadro todo preto = câmera "abre" mas não entrega imagem). */
    @SuppressLint("MissingPermission")
    private fun testaCamera2(ctx: Context, cm: CameraManager, id: String): String {
        val ht = HandlerThread("scan-cam-$id").apply { start() }
        val h = Handler(ht.looper)
        var dev: CameraDevice? = null; var sess: CameraCaptureSession? = null; var reader: ImageReader? = null
        val fim = CountDownLatch(1)
        var res = "ERRO tempo esgotado (8 s) sem quadro"
        try {
            val ch = cm.getCameraCharacteristics(id)
            val tam = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)?.getOutputSizes(ImageFormat.YUV_420_888)?.minByOrNull { Math.abs(it.width - 640) }
                ?: return "ERRO sem tamanho YUV"
            reader = ImageReader.newInstance(tam.width, tam.height, ImageFormat.YUV_420_888, 2)
            reader.setOnImageAvailableListener({ rd ->
                try {
                    val img = rd.acquireLatestImage()
                    if (img != null) try {
                        val y = img.planes[0].buffer; var soma = 0L; var n = 0; var i = 0
                        while (i < y.remaining()) { soma += (y.get(i).toInt() and 0xff); n++; i += 97 }
                        val brilho = if (n > 0) soma / n else 0
                        res = if (brilho < 6) "ERRO quadro chegou, mas PRETO (brilho $brilho) — câmera ocupada/bloqueada" else "OK imagem ${img.width}x${img.height}, brilho $brilho"
                        fim.countDown()
                    } finally { img.close() }
                } catch (_: Throwable) {}
            }, h)
            cm.openCamera(id, object : CameraDevice.StateCallback() {
                override fun onOpened(d: CameraDevice) {
                    dev = d
                    try {
                        @Suppress("DEPRECATION")
                        d.createCaptureSession(listOf(reader!!.surface), object : CameraCaptureSession.StateCallback() {
                            override fun onConfigured(s: CameraCaptureSession) {
                                sess = s
                                try { val rq = d.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW); rq.addTarget(reader!!.surface); s.setRepeatingRequest(rq.build(), null, h) }
                                catch (t: Throwable) { res = "ERRO requisição: ${err(t)}"; fim.countDown() }
                            }
                            override fun onConfigureFailed(s: CameraCaptureSession) { res = "ERRO sessão não configurou"; fim.countDown() }
                        }, h)
                    } catch (t: Throwable) { res = "ERRO sessão: ${err(t)}"; fim.countDown() }
                }
                override fun onDisconnected(d: CameraDevice) { res = "ERRO desconectada (outro app usando?)"; fim.countDown() }
                override fun onError(d: CameraDevice, e: Int) { res = "ERRO ao abrir (código $e${if (e == 1) " em uso" else if (e == 2) " máximo de câmeras" else if (e == 3) " desativada por política" else ""})"; fim.countDown() }
            }, h)
            fim.await(8, TimeUnit.SECONDS)
        } catch (t: Throwable) { res = "ERRO ${err(t)}" }
        finally {
            try { sess?.close() } catch (_: Throwable) {}
            try { dev?.close() } catch (_: Throwable) {}
            try { reader?.close() } catch (_: Throwable) {}
            try { ht.quitSafely() } catch (_: Throwable) {}
        }
        return res
    }

    private fun microfone(r: Rel) {
        r.l("Permissão RECORD_AUDIO: ${temPerm(r.app, android.Manifest.permission.RECORD_AUDIO)}")
        if (android.os.Build.VERSION.SDK_INT >= 31) privacidade(r)
        val tap = MicHub.open(r.app, "varredura")
        if (tap == null) { r.no("Microfone", "microfone (caminho atual)", MicHub.lastInfo.take(140)); return }
        var amostras = 0; var pico = 0
        val ate = SystemClock.elapsedRealtime() + 1800
        try {
            while (SystemClock.elapsedRealtime() < ate) {
                val b = tap.read(200) ?: continue
                amostras += b.size; for (s in b) { val a = Math.abs(s.toInt()); if (a > pico) pico = a }
            }
        } finally { tap.close() }
        r.l("${MicHub.status()} · amostras=$amostras pico=$pico")
        when {
            amostras == 0 -> r.no("Microfone", "microfone (caminho atual)", "abriu, mas não chegou áudio")
            pico == 0 -> r.no("Microfone", "microfone (caminho atual)", "só zeros: o sistema está silenciando o app")
            pico < 300 -> r.av("Microfone", "microfone (caminho atual)", "áudio muito baixo (pico $pico) — fale perto no teste")
            else -> r.ok("Microfone", "microfone (caminho atual)", "pico $pico")
        }
    }

    /** Android 12+: chave de privacidade do microfone/câmera (no carro Google pode estar desligada e o app recebe silêncio/preto). */
    private fun privacidade(r: Rel) {
        val o = sh(r.app, "dumpsys sensor_privacy | grep -iE 'enabled|sensor|toggle|user' | head -16", 8000)
        r.l("Privacidade de microfone/câmera do sistema:\n" + o.ifBlank { "(sem informação)" })
        if (Regex("(?i)(microphone|camera).{0,40}enabled[=: ]+true").containsMatchIn(o)) r.no("Microfone", "chave de privacidade do sistema", "microfone/câmera BLOQUEADOS nas configurações de privacidade do carro")
    }

    /**
     * Teste em SEGUNDO PLANO: no uso real (câmera/áudio pelo celular, mapa ao vivo) o app está fechado.
     * No Android 14 o sistema pode cortar microfone/câmera/localização de app em segundo plano — então
     * repete os testes com o app fora da tela e compara.
     */
    @SuppressLint("MissingPermission")
    fun testeSegundoPlano(ctx: Context): String {
        val r = Rel(ctx.applicationContext)
        val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager
        val imp = try { am.runningAppProcesses?.firstOrNull { it.pid == android.os.Process.myPid() }?.importance ?: -1 } catch (_: Throwable) { -1 }
        val fundo = imp > android.app.ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
        r.l("Importância do processo agora: $imp (${if (fundo) "app FORA da tela ✓" else "app ainda NA TELA — o teste de segundo plano não vale; aperte Home da próxima vez"})")
        r.sec("MICROFONE (segundo plano)"); try { microfone(r) } catch (t: Throwable) { r.l(err(t)) }
        r.sec("CÂMERA (segundo plano)")
        try {
            val cm = ctx.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val avm = try { LiveCam.listCams() } catch (_: Throwable) { emptyList<String>() }
            r.l("AVMCamera: ${if (avm.isEmpty()) "nenhuma" else avm.joinToString()}")
            cm.cameraIdList.firstOrNull()?.let { id -> val res = testaCamera2(ctx, cm, id); r.l("Camera2 id $id: $res"); if (res.startsWith("OK")) r.ok("2º plano", "câmera $id em segundo plano") else r.no("2º plano", "câmera $id em segundo plano", res.take(100)) }
        } catch (t: Throwable) { r.l(err(t)) }
        r.sec("LOCALIZAÇÃO (segundo plano)")
        try {
            val lm = ctx.getSystemService(Context.LOCATION_SERVICE) as LocationManager
            val n = intArrayOf(0); val ht = HandlerThread("bg-loc").apply { start() }
            val lst = object : LocationListener {
                override fun onLocationChanged(l: Location) { n[0]++ }
                @Deprecated("") override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
                override fun onProviderEnabled(provider: String) {}
                override fun onProviderDisabled(provider: String) {}
            }
            val prov = if (lm.allProviders.contains(LocationManager.GPS_PROVIDER)) LocationManager.GPS_PROVIDER else lm.allProviders.first()
            lm.requestLocationUpdates(prov, 1000L, 0f, lst, ht.looper); SystemClock.sleep(12000); lm.removeUpdates(lst); ht.quitSafely()
            r.l("$prov: ${n[0]} posição(ões) em 12 s com o app fora da tela")
            if (n[0] >= 3) r.ok("2º plano", "localização em segundo plano") else r.no("2º plano", "localização em segundo plano", "${n[0]} posições")
        } catch (t: Throwable) { r.l(err(t)) }
        val head = "================ TESTE EM SEGUNDO PLANO (app fora da tela) ================\n" +
            r.resumo.joinToString("\n") { "${it.status} ${it.item}${if (it.detalhe.isNotBlank()) " — ${it.detalhe}" else ""}" } + "\n"
        return head + r.sb.toString()
    }

    // ---------------------------------------------------------------- identificação (v225)

    private fun identificacao(r: Rel, shellOk: Boolean): VeiculoId.Resultado {
        val v = VeiculoId.coletar(r.app, shellOk)
        r.l("Modelo no cadastro do app: ${v.cadastrado.ifBlank { "(não cadastrado)" }}")
        for ((k, x) in v.props) r.l("  $k = ${x.ifBlank { "—" }.take(160)}")
        for ((k, x) in v.global) r.l("  global $k = ${x.ifBlank { "—" }.take(160)}")
        val codigo = listOf(v.props["ro.vehicle.type.value"], v.global["KEY_VOICE_CARMODE"]).any { !it.isNullOrBlank() }
        if (codigo) r.ok("Identificação", "código do modelo", "ro.vehicle.type.value=${v.props["ro.vehicle.type.value"].orEmpty().ifBlank { "—" }} · voz=${v.global["KEY_VOICE_CARMODE"].orEmpty().ifBlank { "—" }}")
        else r.no("Identificação", "código do modelo", "nem ro.vehicle.type.value nem KEY_VOICE_CARMODE — só a plataforma (${v.props["ro.product.model"].orEmpty().ifBlank { "?" }})")
        r.l("Equipamentos declarados (EXIST_*, via ${v.existFonte}):")
        if (v.exist.isEmpty()) r.av("Identificação", "equipamentos (EXIST_*)", "o carro não publica essas chaves")
        else {
            for ((k, x) in v.exist) r.l("  ${if (x == "1" || x.equals("true", true)) "tem" else "NÃO tem"}: ${VeiculoId.nomeEquip(k)} ($k=$x)")
            r.ok("Identificação", "equipamentos (EXIST_*)", "${v.exist.size} chaves")
        }
        r.l(v.linhaId(Store.carId(r.app)))
        return v
    }

    // ---------------------------------------------------------------- localização

    @SuppressLint("MissingPermission")
    private fun localizacao(r: Rel, varredura: Boolean, shellOk: Boolean = false) {
        // v225: posição gravada pelo sistema em props (não precisa de permissão) — reserva p/ mapa ao vivo
        try {
            r.l("Posição gravada pelo sistema (getprop):")
            var achouProp = false
            for (p in VeiculoId.posicoesProp(r.app, shellOk)) {
                if (p.bruto.isBlank()) { r.l("  ${p.fonte}: vazio/inacessível"); continue }
                r.l("  ${p.fonte} [${p.canal}] = ${p.bruto.take(120)}" +
                    (if (p.lat != null) " → ${"%.5f".format(p.lat)},${"%.5f".format(p.lon)}" else "") +
                    (p.idadeS?.let { " · gravada há ${it}s" } ?: ""))
                if (p.lat != null && p.idadeS != null && p.idadeS in 0L..600L) {
                    achouProp = true
                    r.achou("Localização", "posição pelo getprop (${p.fonte}, canal ${p.canal})", "atualizada há ${p.idadeS}s — repetir andando p/ ver se acompanha")
                }
            }
            if (!achouProp) r.l("  nenhuma posição recente nas props (pode só gravar ao desligar; repetir com o carro andando)")
        } catch (t: Throwable) { r.l("getprop posição: ${err(t)}") }
        val fine = temPerm(r.app, android.Manifest.permission.ACCESS_FINE_LOCATION)
        r.l("Permissão de localização precisa: $fine · segundo plano: ${temPerm(r.app, "android.permission.ACCESS_BACKGROUND_LOCATION")}")
        if (!fine) { r.no("Localização", "permissão de localização", "não concedida — sem ela nenhum provedor entrega posição"); return }
        val lm = r.app.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        r.l("Localização do sistema ligada: ${try { if (android.os.Build.VERSION.SDK_INT >= 28) lm.isLocationEnabled else true } catch (_: Throwable) { "?" }}")
        val provs = try { lm.allProviders } catch (_: Throwable) { emptyList<String>() }
        r.l("Provedores: ${provs.joinToString()}")
        // escuta TODOS ao mesmo tempo por 20 s e conta as posições — é isso que diz se serve p/ mapa ao vivo
        val ht = HandlerThread("scan-loc").apply { start() }
        val cont = HashMap<String, MutableList<Location>>()
        val ls = HashMap<String, LocationListener>()
        for (p in provs) {
            if (p == "passive") continue
            val lst = object : LocationListener {
                override fun onLocationChanged(l: Location) { synchronized(cont) { cont.getOrPut(p) { ArrayList() } += l } }
                @Deprecated("") override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
                override fun onProviderEnabled(provider: String) {}
                override fun onProviderDisabled(provider: String) {}
            }
            try { lm.requestLocationUpdates(p, 1000L, 0f, lst, ht.looper); ls[p] = lst } catch (t: Throwable) { r.l("  $p: não aceitou pedido de posição (${err(t)})") }
        }
        SystemClock.sleep(if (varredura) 25000 else 15000)
        for ((_, l) in ls) try { lm.removeUpdates(l) } catch (_: Throwable) {}
        try { ht.quitSafely() } catch (_: Throwable) {}
        var algumUtil = false
        for (p in provs) {
            if (p == "passive") continue
            val lista = synchronized(cont) { cont[p]?.toList() } ?: emptyList()
            val ult = try { lm.getLastKnownLocation(p) } catch (_: Throwable) { null }
            val idade = ult?.let { (System.currentTimeMillis() - it.time) / 1000 }
            val prec = lista.lastOrNull()?.accuracy
            val intervalo = if (lista.size >= 2) (lista.last().time - lista.first().time) / 1000.0 / (lista.size - 1) else null
            val util = lista.size >= 3 && (prec == null || prec <= 60f)
            r.l("  $p: ${lista.size} posição(ões) em ${if (varredura) 25 else 15}s" + (intervalo?.let { " · a cada ${"%.1f".format(it)}s" } ?: "") +
                (prec?.let { " · precisão ±${it.toInt()} m" } ?: "") + (lista.lastOrNull()?.let { " · ${"%.5f".format(it.latitude)},${"%.5f".format(it.longitude)}" } ?: "") +
                " · última conhecida: ${idade?.let { "há ${it}s" } ?: "nenhuma"}")
            if (util) { algumUtil = true; r.ok("Localização", "provedor '$p' (serve p/ mapa ao vivo)", "${lista.size} posições, ±${prec?.toInt() ?: "?"} m") }
            else if (lista.isNotEmpty()) r.av("Localização", "provedor '$p'", "deu posição, mas pouca/imprecisa p/ mapa ao vivo")
            else r.no("Localização", "provedor '$p'", "nenhuma posição")
        }
        if (!algumUtil) r.l("Nenhum provedor deu posição contínua (pode ser carro parado em local coberto). Repita com céu aberto antes de concluir.")
        // satélites
        if (android.os.Build.VERSION.SDK_INT >= 24) {
            val sats = intArrayOf(-1, -1)
            val ht2 = HandlerThread("scan-gnss").apply { start() }
            val cb = object : android.location.GnssStatus.Callback() {
                override fun onSatelliteStatusChanged(s: android.location.GnssStatus) { var u = 0; for (i in 0 until s.satelliteCount) if (s.usedInFix(i)) u++; sats[0] = s.satelliteCount; sats[1] = u }
            }
            try { lm.registerGnssStatusCallback(cb, Handler(ht2.looper)); SystemClock.sleep(4000); lm.unregisterGnssStatusCallback(cb) } catch (t: Throwable) { r.l("GNSS: ${err(t)}") }
            try { ht2.quitSafely() } catch (_: Throwable) {}
            r.l("Satélites: ${if (sats[0] < 0) "sem dados de GNSS" else "${sats[0]} à vista, ${sats[1]} usados no fix"}")
        }
    }

    // ---------------------------------------------------------------- telas / papel / fundo

    private fun telas(r: Rel) {
        try {
            val dm = r.app.getSystemService(Context.DISPLAY_SERVICE) as android.hardware.display.DisplayManager
            for (d in dm.displays) {
                val p = android.graphics.Point(); try { @Suppress("DEPRECATION") d.getRealSize(p) } catch (_: Throwable) {}
                r.l("  tela #${d.displayId} '${d.name}' ${p.x}x${p.y}")
            }
            if (dm.displays.size > 1) r.ok("Cluster", "segunda tela visível ao app", "${dm.displays.size} telas") else r.av("Cluster", "segunda tela", "só a tela principal agora (o cluster pode aparecer só ao projetar)")
        } catch (t: Throwable) { r.l("Telas: ${err(t)}") }
    }

    private fun papel(r: Rel, shellOk: Boolean) {
        val wm = WallpaperManager.getInstance(r.app)
        val sup = try { wm.isWallpaperSupported } catch (_: Throwable) { false }
        val perm = try { wm.isSetWallpaperAllowed } catch (_: Throwable) { false }
        r.l("WallpaperManager: suportado=$sup · permitido=$perm · permissão SET_WALLPAPER=${temPerm(r.app, android.Manifest.permission.SET_WALLPAPER)}")
        if (sup && perm) r.ok("Papel de parede", "papel de parede padrão do Android", "disponível (falta confirmar se o launcher exibe)") else r.no("Papel de parede", "papel de parede padrão do Android")
        val pm = r.app.packageManager
        val cand = try { pm.getInstalledPackages(PackageManager.GET_PROVIDERS).filter { pi -> Regex("(?i)wallpaper|theme|launcher|home").containsMatchIn(pi.packageName) } } catch (_: Throwable) { emptyList() }
        for (pi in cand.take(15)) r.l("  ${pi.packageName}: provedores=${pi.providers?.joinToString { it.authority ?: "?" } ?: "—"}")
        if (shellOk) r.l("Launcher padrão: " + sh(r.app, "cmd package resolve-activity -a android.intent.action.MAIN -c android.intent.category.HOME | grep -iE 'packageName|name=' | head -3", 8000))
    }

    private fun segundoPlano(r: Rel, shellOk: Boolean) {
        val pmw = r.app.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
        val isento = try { pmw.isIgnoringBatteryOptimizations(r.app.packageName) } catch (_: Throwable) { false }
        r.l("Isento de economia de bateria: $isento")
        r.l("Acessibilidade (guardião) ligada: ${try { AutostartService.isEnabled(r.app) } catch (_: Throwable) { false }}")
        if (isento) r.ok("Segundo plano", "isento de economia de bateria") else r.av("Segundo plano", "economia de bateria", "o sistema pode matar o app em segundo plano")
        if (shellOk) r.l("appops: " + sh(r.app, "cmd appops get ${r.app.packageName} | grep -iE 'RUN_|BOOT|START|BACKGROUND|CAMERA|RECORD|LOCATION' | head -12", 8000))
    }

    // ---------------------------------------------------------------- descoberta

    private fun servicos(r: Rel, shellOk: Boolean) {
        if (shellOk) {
            r.l(sh(r.app, "service list | grep -iE 'byd|car|auto|vehicle|hvac|door|window|body|evs|avm|camera|location|gnss|wallpaper|theme|cluster|display|power|acc' | head -80", 15000))
        } else {
            try {
                val sm = Class.forName("android.os.ServiceManager")
                @Suppress("UNCHECKED_CAST") val lista = (sm.getMethod("listServices").invoke(null) as? Array<String>)?.toList() ?: emptyList()
                r.l(lista.filter { Regex("(?i)byd|car|auto|vehicle|hvac|evs|avm|camera|location|wallpaper|cluster").containsMatchIn(it) }.joinToString("\n"))
            } catch (t: Throwable) { r.l("Sem shell e sem acesso à lista de serviços (${err(t)})") }
        }
    }

    private fun pacotes(r: Rel) {
        val pm = r.app.packageManager
        val pk = try { pm.getInstalledPackages(PackageManager.GET_PROVIDERS or PackageManager.GET_SERVICES or PackageManager.GET_PERMISSIONS) } catch (_: Throwable) { emptyList() }
        val alvo = pk.filter { Regex("(?i)byd|car|auto|avm|camera|vehicle|hvac|cluster|xdja|desay|wallpaper").containsMatchIn(it.packageName) }
        r.l("${alvo.size} pacote(s) de interesse:")
        for (p in alvo.take(60)) {
            val prov = p.providers?.filter { it.exported }?.joinToString { it.authority ?: "?" }
            val svc = p.services?.filter { it.exported }?.take(6)?.joinToString { it.name.substringAfterLast('.') }
            r.l("• ${p.packageName}" + (if (!prov.isNullOrBlank()) " · provedores: $prov" else "") + (if (!svc.isNullOrBlank()) " · serviços: $svc" else ""))
        }
        // permissões próprias da BYD declaradas no sistema (o que dá para pedir)
        try {
            val perms = pm.getAllPermissionGroups(0).flatMap { g -> try { pm.queryPermissionsByGroup(g.name, 0) } catch (_: Throwable) { emptyList() } } +
                (try { pm.queryPermissionsByGroup(null, 0) } catch (_: Throwable) { emptyList() })
            val byd = perms.filter { Regex("(?i)byd|car\\.permission").containsMatchIn(it.name) }.distinctBy { it.name }
            r.l("\nPermissões BYD/Automotive declaradas: ${byd.size}")
            for (p in byd.take(80)) {
                val nivel = when (p.protectionLevel and 0xf) { 0 -> "normal"; 1 -> "perigosa"; 2 -> "assinatura"; 3 -> "assin./sistema"; else -> "?" }
                r.l("  ${p.name} [$nivel]${if (temPerm(r.app, p.name)) " ✓ temos" else ""}")
            }
        } catch (t: Throwable) { r.l("permissões: ${err(t)}") }
    }

    /** Caça ao menu de desenvolvedor/ADB no sistema Google: lista as activities EXPORTADAS dos pacotes
     *  candidatos (dev/engenharia/fábrica/verificação/inspeção/teste), pra achar qual abre a Depuração USB —
     *  o equivalente ao com.byd.byddevelopmenttools do BYD simples (que NÃO existe no Google/DiLink5). */
    private fun menuDev(r: Rel) {
        val pm = r.app.packageManager
        val conhecidos = listOf("com.byd.byddevelopmenttools", "com.android.car.developeroptions",
            "com.android.settings", "com.android.car.settings")
        val rx = Regex("(?i)develop|engineer|factory|verif|inspection|spotinspection|logswitch|datacheck|vehicleconfig|vehicledialog|diagnos|byddatacheck|\\beol\\b|\\bdebug\\b|\\btest\\b")
        r.l("Pacote com.byd.byddevelopmenttools (o do BYD simples) existe aqui? " +
            (try { pm.getPackageInfo("com.byd.byddevelopmenttools", 0); "SIM" } catch (_: Throwable) { "NÃO (por isso o botão de ADB do BYD simples não funciona)" }))
        val pks = try { pm.getInstalledPackages(PackageManager.GET_ACTIVITIES) } catch (_: Throwable) { emptyList() }
        val alvo = pks.filter { it.packageName in conhecidos || rx.containsMatchIn(it.packageName) }
        r.l("${alvo.size} pacote(s) candidato(s):")
        for (p in alvo.take(40)) {
            val acts = p.activities?.filter { it.exported }?.map { it.name }?.take(16)
            r.l("• ${p.packageName}" + (if (!acts.isNullOrEmpty()) "\n    activities exportadas:\n" + acts.joinToString("\n") { "      $it" } else " (sem activity exportada — só por 'am start' com --user/pkg)"))
        }
        try {
            val i = android.content.Intent(android.provider.Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)
            val ri = pm.resolveActivity(i, 0)
            r.l("\nACTION_APPLICATION_DEVELOPMENT_SETTINGS resolve para: " +
                (ri?.activityInfo?.let { "${it.packageName}/${it.name}" } ?: "nada"))
        } catch (t: Throwable) { r.l("resolve dev settings: ${err(t)}") }
    }

    /** Sonda de TRAVA no DiLink5: a via antiga (setBuffer/BYDAuto) não atua e android.car pede permissão
     *  de assinatura. Aqui listamos os serviços candidatos (OMS/IBydCar), seus descritores e, se a interface
     *  estiver no classpath, os métodos de porta/trava — pra achar a chamada certa. */
    private fun sondaTrava(r: Rel) {
        val cand = listOf(
            "oms_vehicle_service" to "com.byd.oms.aidl.vehicle.IVehicleService",
            "byd_car_service" to "com.byd.drivingrestrictionlib.IBydCar",
            "oms_setting_service" to "com.byd.oms.aidl.setting.ISettingService",
            "full_oms_setting_service" to "com.byd.oms.aidl.setting.IFullSettingService",
            "crossservice" to "android.gui.BYDCrossServer",
            "autoservice" to "android.gui.BYDAutoServer")
        for ((svc, iface) in cand) {
            val b = try { Class.forName("android.os.ServiceManager").getMethod("getService", String::class.java).invoke(null, svc) as? IBinder } catch (_: Throwable) { null }
            if (b == null) { r.l("• $svc: sem binder"); continue }
            val desc = try { b.interfaceDescriptor } catch (_: Throwable) { null }
            r.l("• $svc  vivo=${b.isBinderAlive}  descritor=${desc ?: "?"}")
            val cls = try { Class.forName(iface) } catch (_: Throwable) { null }
            if (cls != null) {
                val ms = cls.methods.filter { Regex("(?i)lock|door|trava|window|vidro|body|set").containsMatchIn(it.name) }
                    .map { it.name + "(" + it.parameterTypes.joinToString(",") { p -> p.simpleName } + ")" }.distinct().take(24)
                r.l("    métodos de interesse: " + (if (ms.isEmpty()) "(nenhum)" else ms.joinToString("; ")))
            } else r.l("    interface $iface não está no nosso classpath — precisa decompilar o app da BYD que tranca (ex.: com.byd.carsettings)")
        }
    }

    /** v241: sonda de TRAVAS e PISCA do DiLink5 — SÓ LEITURA (não aciona nada). Três fontes:
     *  1) métodos dos aparelhos BYDAuto de trava/luz pelo shell; 2) as interfaces OMS/IBydCar achadas
     *  dentro dos APKs da BYD (carrega o APK só para listar os métodos); 3) propriedades android.car de
     *  porta/trava/pisca que o carro declara (id, áreas e se é de escrita). */
    private fun sondaTravaPisca(r: Rel, shellOk: Boolean) {
        if (shellOk) {
            val m = try { AdbShell.carCtlShell(r.app, "metodos").output } catch (t: Throwable) { "ERRO ${err(t)}" }
            r.l("BYDAuto (pelo shell):"); m.split(" || ").forEach { r.l("  • " + it.take(900)) }
        } else r.l("BYDAuto: sem shell")
        val ifaces = listOf("com.byd.oms.aidl.vehicle.IVehicleService", "com.byd.drivingrestrictionlib.IBydCar",
            "com.byd.oms.aidl.setting.ISettingService", "com.byd.oms.aidl.setting.IFullSettingService")
        val pastas = listOf("/system/app", "/system/priv-app", "/product/app", "/product/priv-app", "/system_ext/app", "/system_ext/priv-app", "/vendor/app")
        val apks = pastas.flatMap { d -> java.io.File(d).listFiles()?.toList() ?: emptyList() }
            .flatMap { f -> if (f.isDirectory) (f.listFiles()?.filter { it.name.endsWith(".apk") } ?: emptyList()) else listOf(f) }
            .filter { Regex("(?i)byd|oms|car|vehicle|setting|body|light").containsMatchIn(it.absolutePath) }
        r.l("APKs da BYD vasculhados: ${apks.size}")
        val rx = Regex("(?i)lock|door|light|flash|hazard|blink|emerg|turn|warn|lamp|find")
        val achou = HashSet<String>()
        for (apk in apks) {
            if (achou.size == ifaces.size) break
            val nomes = try { @Suppress("DEPRECATION") val df = dalvik.system.DexFile(apk.absolutePath); val e = df.entries(); val l = ArrayList<String>(); while (e.hasMoreElements()) l += e.nextElement(); df.close(); l } catch (_: Throwable) { continue }
            for (i in ifaces) {
                if (i in achou || i !in nomes) continue
                achou += i
                val cl = try { dalvik.system.PathClassLoader(apk.absolutePath, GoogleScan::class.java.classLoader) } catch (_: Throwable) { null }
                val c = try { cl?.let { Class.forName(i, false, it) } } catch (_: Throwable) { null }
                val ms = c?.methods?.filter { rx.containsMatchIn(it.name) }?.map { it.name + "(" + it.parameterTypes.joinToString(",") { p -> p.simpleName } + ")" }?.distinct()?.sorted() ?: emptyList()
                r.l("• $i  [${apk.name}]\n    " + (if (ms.isEmpty()) "(sem métodos de trava/luz)" else ms.joinToString("; ").take(1500)))
            }
        }
        ifaces.filter { it !in achou }.forEach { r.l("• $it: não achada nos APKs") }
        try {
            val carCls = Class.forName("android.car.Car")
            val car = carCls.getMethod("createCar", Context::class.java).invoke(null, r.app)
            val cpm = car?.let { carCls.getMethod("getCarManager", String::class.java).invoke(it, "property") }
            val lst = cpm?.javaClass?.getMethod("getPropertyList")?.invoke(cpm) as? List<*>
            val pid = try { Class.forName("android.car.VehiclePropertyIds") } catch (_: Throwable) { null }
            var n = 0
            lst?.forEach { cfg0 ->
                val cfg = cfg0 ?: return@forEach
                val id = (cfg.javaClass.getMethod("getPropertyId").invoke(cfg) as? Int) ?: return@forEach
                val nome = try { pid?.getMethod("toString", Int::class.javaPrimitiveType)?.invoke(null, id) as? String } catch (_: Throwable) { null } ?: "0x" + Integer.toHexString(id)
                if (!Regex("(?i)DOOR|LOCK|HAZARD|TURN_SIGNAL|LIGHT|HORN").containsMatchIn(nome)) return@forEach
                val acc = try { cfg.javaClass.getMethod("getAccess").invoke(cfg) } catch (_: Throwable) { "?" }
                val areas = try { (cfg.javaClass.getMethod("getAreaIds").invoke(cfg) as? IntArray)?.joinToString(",") { "0x" + Integer.toHexString(it) } } catch (_: Throwable) { "?" }
                r.l("  android.car $nome (0x${Integer.toHexString(id)}) acesso=$acc (1 leitura · 2 escrita · 3 ambos) áreas=$areas"); n++
            }
            if (n == 0) r.l("android.car: nenhuma propriedade de porta/trava/pisca declarada")
            try { car?.javaClass?.getMethod("disconnect")?.invoke(car) } catch (_: Throwable) {}
        } catch (t: Throwable) { r.l("android.car: ${err(t)}") }
    }

    /** Vasculha os .jar do sistema atrás de classes da BYD/Automotive e lista os métodos úteis. */
    private fun classes(r: Rel) {
        val pastas = listOf("/system/framework", "/system_ext/framework", "/vendor/framework", "/product/framework")
        val jars = pastas.flatMap { d -> (java.io.File(d).listFiles()?.filter { it.name.endsWith(".jar") || it.name.endsWith(".apk") } ?: emptyList()) }
        val rx = Regex("(?i)(bydauto|\\.byd\\.|avm|carproperty|vehicleprop|hvac|doorlock|bodywork|window|wallpaper|carservice|icar)")
        val achadas = ArrayList<String>()
        for (j in jars) {
            try {
                @Suppress("DEPRECATION") val df = dalvik.system.DexFile(j.absolutePath)
                val e = df.entries()
                while (e.hasMoreElements()) { val n = e.nextElement(); if (rx.containsMatchIn(n) && !n.contains('$') ) achadas += "$n  [${j.name}]" }
                df.close()
            } catch (_: Throwable) {}
            if (achadas.size > 400) break
        }
        r.l("${jars.size} arquivos do framework vasculhados · ${achadas.size} classe(s) de interesse:")
        achadas.take(160).forEach { r.l("  $it") }
        // métodos das classes-chave (o que dá para chamar)
        val chave = achadas.map { it.substringBefore("  [") }.filter { Regex("(?i)(Device|Manager|Service)$").containsMatchIn(it) }.take(25)
        for (cn in chave) {
            try {
                val c = Class.forName(cn)
                val ms = c.methods.filter { it.declaringClass == c && Regex("(?i)^(set|get|open|start|stop|lock|unlock|ctrl|control)").containsMatchIn(it.name) }
                    .map { it.name + "(" + it.parameterTypes.joinToString(",") { p -> p.simpleName } + ")" }.distinct().sorted()
                if (ms.isNotEmpty()) r.l("\n[$cn] " + ms.joinToString(" ").take(1200))
            } catch (_: Throwable) {}
        }
    }
}
