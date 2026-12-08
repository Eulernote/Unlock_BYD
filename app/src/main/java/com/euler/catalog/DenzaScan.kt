package com.euler.catalog

import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.SystemClock

/**
 * v186 — VARREDURA COMPLETA DENZA.
 *
 * No Denza B5 (DiLink5/6, Android 12, NÃO é Android Automotive) já funcionam: shell, Device Owner,
 * loja silenciosa, travas/pisca/achar (setBuffer pelo shell), câmeras (AVMCamera) e localização.
 * NÃO funcionam pelo app: ar-condicionado, vidros e telemetria — o BYDAuto nega ao app porque as
 * permissões BYDAUTO_*_GET/SET são de assinatura. Esta varredura testa, para cada um, todos os
 * caminhos que achamos no carro e diz qual funcionou e o valor lido:
 *
 *  • cada aparelho BYDAuto pelo APP e pelo SHELL (app_process — mesmo caminho da trava e do SOH)
 *  • permissões que o shell tem (dumpsys package com.android.shell)
 *  • telemetria: caminho do app × shell (bateria %, odômetro, autonomia, SOH, temperatura, 12 V)
 *  • ar: BYDAuto no app × shell × serviço novo com.byd.ac (byd_airconditioning), no app e no shell
 *  • vidros: setAllWindowState e setBodyWindowCtrlState no app × shell
 *  • provedores de dados da BYD (vehicle.data.shared, carStatus, carsettings, mycar…) no app × shell
 *
 * Com [atuar] liga/desliga o ar e mexe ~1 s no vidro do motorista, sempre voltando ao estado anterior.
 * O que funcionar fica registrado para o app usar sozinho (ar/vidros/telemetria pelo shell).
 */
object DenzaScan {
    private class Rel {
        val sb = StringBuilder()
        val resumo = LinkedHashMap<String, MutableList<String>>()
        fun sec(t: String) { sb.append("\n──────── ").append(t).append(" ────────\n") }
        fun l(t: String) { sb.append(t).append('\n') }
        fun marca(area: String, st: String, item: String, det: String = "") {
            resumo.getOrPut(area) { ArrayList() } += "$st $item"
            l("$st $item${if (det.isNotBlank()) " — $det" else ""}")
        }
    }

    fun rodarEEnviar(ctx: Context, atuar: Boolean, aoVivo: ((String) -> Unit)? = null, aoFim: ((String) -> Unit)? = null) {
        val app = ctx.applicationContext
        Thread {
            val txt = try { montar(app, atuar, aoVivo) } catch (t: Throwable) { "Falhou: ${t.javaClass.simpleName} ${t.message}" }
            enviarEmPartes(app, "VARREDURA DENZA", txt)
            aoFim?.invoke(txt)
        }.start()
    }

    private fun enviarEmPartes(app: Context, titulo: String, txt: String) {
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

    private fun sh(app: Context, cmd: String, ms: Int = 12000): String =
        try { AdbShell.run(app, "$cmd 2>&1", ms).output.trim() } catch (t: Throwable) { "ERRO ${t.javaClass.simpleName}" }

    private fun shellCtl(app: Context, args: String): String =
        try { AdbShell.carCtlShell(app, args).output.trim() } catch (t: Throwable) { "ERRO ${t.javaClass.simpleName} ${t.message}" }

    private fun localCtl(app: Context, args: String): String = try { CarCtl.local(app, args) } catch (t: Throwable) { "ERRO ${t.message}" }

    private fun falhou(s: String) = s.isBlank() || s.startsWith("ERRO") || s.contains("Security") || s.contains("aparelho não abriu") || s.contains("não existe") || s.contains("Exception") || s.contains("permission", true)

    fun montar(ctx: Context, atuar: Boolean, prog: ((String) -> Unit)? = null): String {
        val app = ctx.applicationContext
        val r = Rel()
        val ts = java.text.SimpleDateFormat("dd/MM/yyyy HH:mm:ss", java.util.Locale.US).format(java.util.Date())
        fun etapa(t: String, f: () -> Unit) { prog?.invoke(t); r.sec(t); try { f() } catch (e: Throwable) { r.l("ERRO na etapa: ${e.javaClass.simpleName} ${e.message}") } }

        var shellOk = false
        etapa("SISTEMA") {
            r.l(Platform.resumo(app))
            r.l("Modelo no cadastro: ${Store.displayName(app)} · Build.MODEL=${android.os.Build.MODEL} · Denza detectado: ${Store.isDenza(app)}")
            r.l("gbClientVersion: ${Platform.prop("persist.sys.gbClientVersion").ifBlank { "—" }}")
            r.l("Comandos do carro pelo shell (aprendido): ${AdbShell.ctlViaShell(app)} · telemetria pelo shell (aprendido): ${app.getSharedPreferences("ubyd", Context.MODE_PRIVATE).getBoolean("tele_shell", false)}")
        }
        etapa("SHELL (ADB LOCAL)") {
            val id = sh(app, "id", 10000)
            shellOk = id.contains("uid=2000") || id.contains("uid=0")
            r.l(id.take(200))
            if (shellOk) r.marca("Shell", "✅", "shell ADB local") else r.marca("Shell", "❌", "shell ADB local", "sem shell — quase tudo desta varredura depende dele")
            if (shellOk) {
                val cc = shellCtl(app, "perm stat")
                r.l("CarCtl no shell (app_process): $cc")
                if (cc.startsWith("get=")) r.marca("Shell", "✅", "CarCtl roda no shell") else r.marca("Shell", "❌", "CarCtl no shell", cc.take(120))
            }
        }
        etapa("PERMISSÕES DA BYD (app × shell)") {
            val pm = app.packageManager
            val minhas = try { pm.getPackageInfo(app.packageName, PackageManager.GET_PERMISSIONS).let { pi ->
                pi.requestedPermissions?.indices?.filter { (pi.requestedPermissionsFlags[it] and android.content.pm.PackageInfo.REQUESTED_PERMISSION_GRANTED) != 0 }
                    ?.map { pi.requestedPermissions[it] }?.filter { it.contains("BYD", true) } } } catch (_: Throwable) { null }
            r.l("App tem: ${minhas?.joinToString { it.substringAfterLast('.') }?.ifBlank { "nenhuma" } ?: "?"}")
            if (shellOk) {
                val s = sh(app, "dumpsys package com.android.shell | grep -ioE 'android.permission.BYD[A-Z_]+: granted=true' | sed 's/android.permission.//;s/: granted=true//' | sort -u | tr '\\n' ' '", 15000)
                r.l("Shell tem: ${s.ifBlank { "(nenhuma BYDAUTO listada — o shell pode ter por outro meio; veja os testes abaixo)" }}")
            }
        }
        etapa("APARELHOS BYDAuto — APP × SHELL") {
            for (k in CarCtl.DEV_KEYS) {
                val la = localCtl(app, "dump $k")
                val ls = if (shellOk) shellCtl(app, "dump $k") else "—"
                val perm = if (shellOk) shellCtl(app, "perm $k") else localCtl(app, "perm $k")
                r.l("• $k  [$perm]")
                r.l("   app:   ${resumoDump(la)}")
                r.l("   shell: ${resumoDump(ls)}")
            }
        }
        etapa("TELEMETRIA (bateria, odômetro, autonomia, saúde)") {
            val loc = try { Telemetry.readLocal(app) } catch (t: Throwable) { org.json.JSONObject().put("err", t.message) }
            r.l("App:   $loc")
            val sht = if (shellOk) shellCtl(app, "tele") else "—"
            r.l("Shell: $sht")
            val js = try { org.json.JSONObject(sht) } catch (_: Throwable) { null }
            val nomes = linkedMapOf("soc" to "bateria %", "odo" to "odômetro (km)", "range" to "autonomia (km)", "soh" to "saúde da bateria (SOH)",
                "btemp" to "temperatura da bateria", "kwh" to "kWh acumulado", "v12" to "bateria 12 V", "gas" to "gasolina %", "chg" to "carregando")
            for ((k, n) in nomes) {
                when {
                    loc.has(k) && loc.optString("via") != "shell" -> r.marca("Telemetria", "✅", "$n pelo app", loc.opt(k).toString())
                    js?.has(k) == true -> r.marca("Telemetria", "🔎", "$n pelo SHELL", js.opt(k).toString())
                    k in setOf("gas", "chg", "v12", "kwh", "btemp") -> r.l("· $n: sem leitura (pode não existir neste carro)")
                    else -> r.marca("Telemetria", "❌", n)
                }
            }
            if (js?.has("soc") == true) r.l("→ O app vai completar a telemetria pelo shell sozinho (painel e app do cliente). Confira o odômetro com o do painel do carro.")
            if (shellOk) r.l("SOH pelo caminho do SentryEV (shell): ${shellCtl(app, "soh")}")
        }
        etapa("AR-CONDICIONADO") {
            val la = localCtl(app, "acjson"); val sa = if (shellOk) shellCtl(app, "acjson") else "—"
            r.l("Estado (BYDAuto) app: $la")
            r.l("Estado (BYDAuto) shell: $sa")
            if (!falhou(la)) r.marca("Ar", "✅", "ler estado pelo app") else if (!falhou(sa)) r.marca("Ar", "🔎", "ler estado pelo SHELL", sa.take(80)) else r.marca("Ar", "❌", "ler estado (BYDAuto)")
            r.l("\nServiço novo com.byd.ac (byd_airconditioning) — leitura:")
            val pa = try { BydAcProbe.probe(app, null) } catch (t: Throwable) { "ERRO ${t.message}" }
            r.l("  app:   ${pa.take(1500)}")
            val ps = if (shellOk) shellCtl(app, "bydac") else "—"
            r.l("  shell: ${ps.replace(" ⏎ ", "\n         ").take(1500)}")
            if (!atuar) { r.l("(só leitura: não liguei o ar)"); return@etapa }
            val ligado = try { org.json.JSONObject(if (!falhou(sa)) sa else la).optBoolean("on", false) } catch (_: Throwable) { false }
            if (ligado) { r.l("O ar já estava LIGADO: testo desligar e religar."); }
            val (cmdA, cmdB) = if (ligado) "ac_off" to "ac_on" else "ac_on" to "ac_off"
            fun testa(nome: String, f: (String) -> String) {
                val a = f(cmdA); SystemClock.sleep(2500)
                val est = if (shellOk) shellCtl(app, "acjson") else localCtl(app, "acjson")
                val b = f(cmdB); SystemClock.sleep(1200)
                r.l("• $nome: $cmdA → ${a.take(140)} · estado depois: ${est.take(100)} · volta ($cmdB) → ${b.take(80)}")
                val conf = try { org.json.JSONObject(est).optBoolean("on", ligado) != ligado } catch (_: Throwable) { false }
                when { falhou(a) -> r.marca("Ar", "❌", "ligar/desligar $nome", a.take(100))
                       conf -> r.marca("Ar", "🔎", "ligar/desligar $nome", "CONFIRMADO pela leitura")
                       else -> r.marca("Ar", "⚠️", "ligar/desligar $nome", "aceito, sem confirmação — confira se o ar mexeu") }
            }
            testa("pelo app (BYDAuto)") { localCtl(app, it) }
            if (shellOk) testa("pelo SHELL (BYDAuto)") { shellCtl(app, it) }
            // serviço novo (só se a leitura dele funcionou)
            for ((onde, ok) in listOf("app" to !pa.startsWith("ERRO"), "shell" to (shellOk && !ps.startsWith("ERRO")))) {
                if (!ok) continue
                val liga = !ligado
                val a = if (onde == "app") BydAcProbe.probe(app, liga) else shellCtl(app, "bydac ${if (liga) 1 else 0}")
                SystemClock.sleep(1500)
                val b = if (onde == "app") BydAcProbe.probe(app, !liga) else shellCtl(app, "bydac ${if (!liga) 1 else 0}")
                val acao = Regex("AÇÃO[^⏎\\n]*").find(a)?.value ?: a.takeLast(160)
                r.l("• com.byd.ac pelo $onde: $acao · volta: ${Regex("AÇÃO[^⏎\\n]*").find(b)?.value ?: b.takeLast(100)}")
                if (acao.contains("=0") || acao.contains("=true") || acao.contains("=null")) r.marca("Ar", "⚠️", "ligar pelo serviço com.byd.ac ($onde)", "aceito — confira se o ar mexeu")
                else r.marca("Ar", "❌", "ligar pelo serviço com.byd.ac ($onde)", acao.take(100))
            }
            r.l("Temperatura/ventilação pelo shell (sem mudar nada de verdade: reenvio o valor atual):")
            val atual = try { org.json.JSONObject(if (!falhou(sa)) sa else la) } catch (_: Throwable) { null }
            atual?.optInt("temp", -1)?.takeIf { it in 17..33 }?.let { r.l("  temp $it → ${if (shellOk) shellCtl(app, "temp $it") else localCtl(app, "temp $it")}") }
            atual?.optInt("fan", -1)?.takeIf { it in 1..7 }?.let { r.l("  fan $it → ${if (shellOk) shellCtl(app, "fan $it") else localCtl(app, "fan $it")}") }
        }
        etapa("VIDROS") {
            if (!atuar) { r.l("(só leitura: não mexi nos vidros)"); return@etapa }
            r.l("Teste no vidro do MOTORISTA: abre ~1 s, para, fecha ~1,3 s, para (os outros recebem 'parar').")
            fun testa(nome: String, f: (String) -> String) {
                val a = f("winall 1 3 3 3"); SystemClock.sleep(1000); f("winall 3 3 3 3")
                val b = f("winall 2 3 3 3"); SystemClock.sleep(1300); f("winall 3 3 3 3")
                r.l("• setAllWindowState $nome: abrir → ${a.take(120)} · fechar → ${b.take(80)}")
                if (falhou(a)) r.marca("Vidros", "❌", "vidros $nome (setAllWindowState)", a.take(100))
                else r.marca("Vidros", "⚠️", "vidros $nome (setAllWindowState)", "aceito — confira se o vidro do motorista mexeu")
            }
            testa("pelo app") { localCtl(app, it) }
            if (shellOk) testa("pelo SHELL") { shellCtl(app, it) }
            if (shellOk) {
                val a = shellCtl(app, "win 1 1"); SystemClock.sleep(1000); shellCtl(app, "win 3 1"); shellCtl(app, "win 2 1"); SystemClock.sleep(1300); shellCtl(app, "win 3 1")
                r.l("• setBodyWindowCtrlState pelo shell (área 1): ${a.take(160)}")
                if (falhou(a)) r.marca("Vidros", "❌", "vidros pelo shell (setBodyWindowCtrlState)", a.take(100))
                else r.marca("Vidros", "⚠️", "vidros pelo shell (setBodyWindowCtrlState)", "aceito — confira se mexeu")
            }
        }
        etapa("PROVEDORES DE DADOS DA BYD (app × shell)") { provedores(app, r, shellOk) }
        if (shellOk) etapa("SERVIÇOS DO CARRO (shell)") {
            r.l(sh(app, "service list | grep -iE 'byd|auto|car|ac' | head -40", 12000))
        }

        val head = StringBuilder()
        head.append("================ VARREDURA COMPLETA DENZA ================\n")
        head.append("Carro ").append(Store.carId(app)).append(" · ").append(ts).append(" · v").append(vc(app)).append(if (atuar) " · com acionamento" else " · só leitura").append('\n')
        head.append("\nRESUMO (✅ funciona · ❌ não funciona · ⚠️ aceito sem confirmação · 🔎 caminho achado)\n")
        for ((a, itens) in r.resumo) head.append("• ").append(a).append(": ").append(itens.joinToString("  ")).append('\n')
        head.append("\nO que o app já faz sozinho neste carro (v186): ar, vidros e telemetria tentam o app e, se o carro negar, vão pelo shell e o app lembra disso.\n")
        return head.toString() + r.sb.toString() + "\n================ FIM ================\n"
    }

    private fun resumoDump(s: String): String {
        if (!s.startsWith("OK[")) return s.take(200)
        val ok = s.substringAfter("OK[").substringBeforeLast("] ERROS")
        val n = if (ok.isBlank()) 0 else ok.split(' ').size
        val erros = s.substringAfterLast("ERROS")
        return "$n leituras ok${if (n > 0) ": " + ok.take(700) else ""} · falhas $erros"
    }

    private fun provedores(app: Context, r: Rel, shellOk: Boolean) {
        val pkgs = listOf("com.byd.cota", "com.byd.providers.carstatus", "com.byd.providers.carsettings", "com.byd.mycar", "com.byd.carsettings",
            "com.byd.vehicleconfig", "com.byd.acservice", "com.byd.yisanfang", "com.byd.automap.provider")
        val auts = LinkedHashMap<String, String>()
        for (p in pkgs) try {
            val pi = app.packageManager.getPackageInfo(p, PackageManager.GET_PROVIDERS)
            pi.providers?.forEach { pv -> pv.authority?.split(';')?.forEach { a -> auts[a] = "$p · exportado=${pv.exported} · leitura=${pv.readPermission ?: "livre"}" } }
        } catch (_: Throwable) {}
        listOf("com.byd.yqzx.vehicle.data.shared", "com.byd.carStatusProvider", "carsettings").forEach { if (it !in auts) auts[it] = "(autoridade da varredura anterior)" }
        r.l("Autoridades encontradas: ${auts.size}")
        val caminhos = listOf("", "/vehicle", "/data", "/status", "/carstatus", "/battery", "/mileage", "/all")
        var achou = 0
        for ((a, info) in auts) {
            if (a.contains("DynaConfig", true) || a.contains("fileprovider", true) || a.contains("androidx-startup", true)) continue
            r.l("• $a — $info")
            for (c in caminhos) {
                val uri = "content://$a$c"
                val res = try {
                    app.contentResolver.query(Uri.parse(uri), null, null, null, null)?.use { cur ->
                        val cols = cur.columnNames.joinToString(",")
                        val linhas = StringBuilder()
                        var n = 0
                        while (cur.moveToNext() && n < 4) {
                            linhas.append(" {"); for (i in 0 until cur.columnCount) linhas.append(cur.getColumnName(i)).append('=').append(try { cur.getString(i) } catch (_: Throwable) { "?" }?.take(40)).append(' '); linhas.append('}'); n++
                        }
                        "OK ${cur.count} linhas · colunas [$cols]$linhas"
                    } ?: "sem cursor"
                } catch (t: Throwable) { "ERRO ${t.javaClass.simpleName}: ${t.message?.take(80)}" }
                if (res.startsWith("OK")) { achou++; r.l("   app  $uri → ${res.take(600)}") }
                else if (c.isEmpty()) r.l("   app  $uri → $res")
            }
            if (shellOk) {
                val s = sh(app, "content query --uri content://$a 2>&1 | head -6", 8000)
                if (s.contains("Row:", true)) { achou++; r.l("   shell content://$a → ${s.replace("\n", " | ").take(600)}") }
                else r.l("   shell content://$a → ${s.replace("\n", " ").take(120)}")
            }
        }
        if (achou > 0) r.marca("Provedores", "🔎", "provedor com dados", "$achou consulta(s) devolveram linhas — veja acima")
        else r.marca("Provedores", "❌", "nenhum provedor devolveu dados")
    }

    private fun vc(ctx: Context): Long = try {
        val pi = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
        if (android.os.Build.VERSION.SDK_INT >= 28) pi.longVersionCode else @Suppress("DEPRECATION") pi.versionCode.toLong()
    } catch (_: Throwable) { 0 }
}
