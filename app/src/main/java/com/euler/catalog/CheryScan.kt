package com.euler.catalog

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import android.os.SystemClock
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * v192 — VARREDURA CHERY (DesaySV / DiLink3 Android 11).
 *
 * Os Chery/Jaecoo/Omoda testados são DesaySV (NÃO têm os BYDAuto*Device; por isso dão ClassNotFound).
 * Têm android.car (CarPropertyManager) e serviços vendor DesaySV. E NÃO têm shell (ADB só por cabo),
 * então esta varredura não depende de shell — só reflexão, android.car e bind nos serviços DesaySV.
 *
 * Objetivo: descobrir os caminhos para deixar o Chery igual ao BYD simples —
 *  • IDENTIDADE: productID / VIN / serial / props de projeto (p/ a calculadora de senha de engenharia)
 *  • DEVICE OWNER: estado atual
 *  • TELEMETRIA: android.car (bateria, autonomia, velocidade, ignição, marcha, temp, VIN, odômetro, gás)
 *  • SERVIÇOS DESAYSV: lista + bind (pega o descritor AIDL do ar/travas/vidros/engenharia p/ controlar)
 *  • LOCALIZAÇÃO: provedores + se o nosso app e os apps da loja têm ACCESS_FINE_LOCATION + se somos DO
 *  • CÂMERAS (AVMCamera), CLUSTER (telas), PAPEL DE PAREDE (launcher DesaySV)
 */
object CheryScan {
    private class Rel {
        val sb = StringBuilder()
        fun sec(t: String) { sb.append("\n──────── ").append(t).append(" ────────\n") }
        fun l(t: String) { sb.append(t).append('\n') }
    }

    fun rodarEEnviar(ctx: Context, atuar: Boolean, aoVivo: ((String) -> Unit)? = null, aoFim: ((String) -> Unit)? = null) {
        val app = ctx.applicationContext
        Thread {
            val txt = try { montar(app, atuar) } catch (t: Throwable) { "Falhou: ${t.javaClass.simpleName} ${t.message}" }
            enviarEmPartes(app, "VARREDURA CHERY", txt)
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

    private fun err(t: Throwable) = "${t.javaClass.simpleName}: ${t.message}"

    private fun montar(app: Context, atuar: Boolean): String {
        val r = Rel()
        r.l("================ VARREDURA CHERY (DesaySV) ================")
        r.l("Carro ${Store.carId(app)} · v${Store.ownVersionCode(app)} · " + (if (atuar) "com acionamento" else "só leitura"))
        r.l("Modelo cadastrado: ${app.getSharedPreferences("ubyd", Context.MODE_PRIVATE).getString("model", "").orEmpty().ifBlank { "nenhum" }} · grupo ${Store.grupo(app)}")

        // ───── SISTEMA / IDENTIDADE ─────
        r.sec("SISTEMA / IDENTIDADE")
        r.l("Plataforma: ${Platform.prop("ro.product.device")} · Android ${android.os.Build.VERSION.RELEASE} (SDK ${android.os.Build.VERSION.SDK_INT})")
        r.l("Fabricante/modelo: ${Platform.prop("ro.product.manufacturer")} / ${Platform.prop("ro.product.model")} · ${Platform.prop("ro.build.product")}")
        r.l("Firmware: ${Platform.prop("ro.build.display.id")}")
        // productID / VIN / serial / props de projeto — candidatos (p/ a calculadora de senha de engenharia)
        val props = listOf(
            "ro.serialno","ro.boot.serialno","persist.sys.product.id","ro.product.id","sys.product.id",
            "persist.sys.productid","ro.vendor.product.id","persist.vendor.product.id",
            "vehicle.persist.hardware.serial.number","persist.sys.vehicle.vin","persist.sys.vin","ro.vehicle.vin",
            "persist.sys.navi.activation.code","vehicle.persist.project.ext.configs","vehicle.persist.project.ext.configs2",
            "vehicle.persist.project.ext.configs3","persist.sys.gbClientVersion","ro.svaudio.product",
            "persist.sys.desaysv.vin","persist.desaysv.vin","ro.desaysv.product","persist.sys.engmode"
        )
        r.l("Props de identidade (só as não-vazias):")
        var achouProp = false
        for (p in props) { val v = Platform.prop(p); if (v.isNotBlank()) { r.l("  $p = $v"); achouProp = true } }
        if (!achouProp) r.l("  (nenhuma das candidatas tinha valor — productID/VIN provavelmente só via android.car INFO_VIN ou menu de engenharia)")

        // ───── DEVICE OWNER ─────
        r.sec("DEVICE OWNER")
        try {
            val dpm = app.getSystemService(Context.DEVICE_POLICY_SERVICE) as android.app.admin.DevicePolicyManager
            r.l("isDeviceOwnerApp(${app.packageName}): ${dpm.isDeviceOwnerApp(app.packageName)}")
            r.l("isAdminActive: " + try { dpm.isAdminActive(ComponentName(app, CatalogAdminReceiver::class.java)) } catch (_: Throwable) { "?" })
        } catch (t: Throwable) { r.l("DevicePolicyManager: ${err(t)}") }

        // ───── v232: AUTOCURA (shell, guardião, permissões) ─────
        r.sec("SHELL (ADB LOCAL) / GUARDIÃO / GRAVAÇÃO DE TELA")
        try {
            val sh = AdbShell.run(app, "echo UBYD_OK; getprop persist.adb.tcp.port; getprop service.adb.tcp.port", 6000)
            if (sh.output.contains("UBYD_OK")) {
                val l = sh.output.lines().map { it.trim() }
                r.l("✅ shell responde · persist.adb.tcp.port=${l.getOrNull(1).orEmpty().ifBlank { "(vazio)" }} · service.adb.tcp.port=${l.getOrNull(2).orEmpty().ifBlank { "(vazio)" }}")
                r.l("   configuração automática pelo shell: " + Autocura.configurarPeloShell(app))
            } else r.l("❌ sem shell: ${sh.reason} → no cabo: adb tcpip 5555 (e aceitar \"Permitir depuração\" no carro)")
        } catch (t: Throwable) { r.l("shell: ${err(t)}") }
        r.l(Autocura.estado(app).trimEnd())
        if (!Autocura.guardiaoLigadoNasConfig(app)) r.l("Ligar guardião sem shell agora: " + Autocura.ligarGuardiaoSemShell(app))
        r.l("Guardião conectado (serviço vivo): " + if (AutostartService.instance != null) "sim ✅" else "não ❌")
        r.l("Gravação de tela (PROJECT_MEDIA): " + RemoteScreen.modoProjectMedia(app))
        r.l("Fora da economia de bateria: " + try { (app.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager).isIgnoringBatteryOptimizations(app.packageName) } catch (_: Throwable) { "?" })

        r.sec("PERMISSÕES DOS APPS (aplicadas agora)")
        try { r.l(Permissoes.aplicarTodos(app).texto.trimEnd()) } catch (t: Throwable) { r.l("permissões: ${err(t)}") }

        // ───── TELEMETRIA via android.car ─────
        r.sec("TELEMETRIA (android.car)")
        lerAndroidCar(app, r)

        // ───── v232: barramento DesaySV (CarInfo) — o caminho do JConfig ─────
        r.sec("BARRAMENTO DESAYSV (CarInfo · IVDBus)")
        lerDesay(app, r, atuar)

        // ───── SERVIÇOS DESAYSV (ServiceManager) ─────
        r.sec("PORTA DE CARREGAMENTO / TAMPA (sensor, v246)")
        try { r.l(PortaVarredura.porNome(app)) } catch (e: Throwable) { r.l("falhou: ${e.message}") }
        r.sec("SENHA PARA DIRIGIR (v247, só leitura)")
        try { r.l(SenhaVarredura.porNome(app)) } catch (e: Throwable) { r.l("falhou: ${e.message}") }
        r.sec("SERVIÇOS NO ServiceManager (filtro desaysv/hvac/car/vehicle/engineering)")
        try {
            val sm = Class.forName("android.os.ServiceManager")
            @Suppress("UNCHECKED_CAST")
            val nomes = (sm.getMethod("listServices").invoke(null) as? Array<String>)?.toList() ?: emptyList()
            val get = sm.getMethod("getService", String::class.java)
            val alvo = nomes.filter { n -> listOf("desaysv","hvac","car","vehicle","engineer","vds","sdvc","cluster","meter","sv_").any { n.lowercase().contains(it) } }
            r.l("serviços de interesse: ${alvo.size} (de ${nomes.size})")
            for (n in alvo.take(40)) {
                val desc = try { (get.invoke(null, n) as? IBinder)?.interfaceDescriptor ?: "—" } catch (t: Throwable) { "err ${t.javaClass.simpleName}" }
                r.l("  • $n  →  $desc")
            }
        } catch (t: Throwable) { r.l("ServiceManager: ${err(t)}") }

        // ───── BIND nos serviços vendor DesaySV (pega o AIDL p/ ar/travas/vidros/engenharia) ─────
        r.sec("BIND DOS SERVIÇOS VENDOR DESAYSV (descritor AIDL p/ controlar)")
        val pacotesVendor = listOf(
            "com.desaysv.svhvac","com.desaysv.ivi.adapterservice","com.desaysv.ivi.vds.carstate",
            "com.desaysv.ivi.vds.carinfo","com.desaysv.ivi.vds.engineering","com.desaysv.ivi.vds.vehicle",
            "com.android.car"
        )
        for (pkg in pacotesVendor) bindarEServicos(app, pkg, r)

        // ───── LOCALIZAÇÃO (gating Waze) ─────
        r.sec("LOCALIZAÇÃO — gating dos apps da loja")
        try {
            val lm = app.getSystemService(Context.LOCATION_SERVICE) as android.location.LocationManager
            r.l("provedores: ${lm.allProviders.joinToString(", ")}")
            r.l("sistema ligado: " + try { lm.isLocationEnabled } catch (_: Throwable) { "?" })
        } catch (t: Throwable) { r.l("LocationManager: ${err(t)}") }
        val pm = app.packageManager
        fun grant(pkg: String): String = try {
            if (pm.getPackageInfo(pkg, 0) == null) "não instalado"
            else when (pm.checkPermission("android.permission.ACCESS_FINE_LOCATION", pkg)) {
                PackageManager.PERMISSION_GRANTED -> "CONCEDIDA"; else -> "NEGADA" }
        } catch (_: PackageManager.NameNotFoundException) { "não instalado" } catch (t: Throwable) { "err ${t.javaClass.simpleName}" }
        r.l("ACCESS_FINE_LOCATION por app:")
        for (p in listOf(app.packageName, "com.waze", "com.google.android.apps.maps", "br.com.radarbot", "com.google.android.apps.mapslite")) r.l("  $p: ${grant(p)}")
        r.l("→ como Device Owner, setPermissionGrantState(FINE_LOCATION, GRANTED) resolve o bloqueio (nosso app + apps da loja).")

        // ───── CÂMERAS (Camera2 — o Chery não tem AVMCamera) ─────
        r.sec("CÂMERAS (Camera2)")
        try {
            val cm = app.getSystemService(Context.CAMERA_SERVICE) as android.hardware.camera2.CameraManager
            val ids = cm.cameraIdList
            r.l("Camera2: ${ids.size} câmera(s): ${ids.joinToString(", ")}")
            for (id in ids) {
                val ch = cm.getCameraCharacteristics(id)
                val face = when (ch.get(android.hardware.camera2.CameraCharacteristics.LENS_FACING)) { 0 -> "frente"; 1 -> "trás"; 2 -> "externa"; else -> "?" }
                r.l("  id $id ($face)")
                // v236: todas as resoluções — uma bem larga (ex.: 4× a altura) pode ser o 360 com as 4 câmeras juntas
                try {
                    val map = ch.get(android.hardware.camera2.CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                    val st = map?.getOutputSizes(android.graphics.SurfaceTexture::class.java)?.joinToString(" ") { "${it.width}x${it.height}" } ?: "—"
                    val yuv = map?.getOutputSizes(android.graphics.ImageFormat.YUV_420_888)?.joinToString(" ") { "${it.width}x${it.height}" } ?: "—"
                    r.l("     tela: $st")
                    r.l("     YUV:  $yuv")
                    val hw = ch.get(android.hardware.camera2.CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)
                    val phys = try { if (android.os.Build.VERSION.SDK_INT >= 28) ch.physicalCameraIds.joinToString(",") else "" } catch (_: Throwable) { "" }
                    r.l("     nível=$hw${if (phys.isNotEmpty()) " · câmeras físicas: $phys" else ""}")
                } catch (t: Throwable) { r.l("     resoluções: ${err(t)}") }
            }
            // v236: ids que o sistema esconde da lista — tenta ler (e, em "Varrer e testar", abrir) 0..15
            val escondidas = ArrayList<String>()
            for (i in 0..15) {
                val id = i.toString(); if (id in ids) continue
                try { cm.getCameraCharacteristics(id); escondidas += id } catch (_: Throwable) {}
            }
            r.l("Ids escondidos com características: ${if (escondidas.isEmpty()) "nenhum" else escondidas.joinToString(", ")}")
            if (atuar) for (i in 0..15) {
                val id = i.toString(); if (id in ids) continue
                r.l("  abrir id $id à força: ${abrirCamera(cm, id)}")
            }
        } catch (t: Throwable) { r.l("Camera2: ${err(t)}") }
        r.l("AVMCamera da BYD: " + if (BydCam.klass("android.hardware.AVMCamera") == null) "ausente (normal no Chery)" else "presente")

        // ───── CLUSTER / TELAS (flags, dono — decide nativo × API DesaySV) ─────
        r.sec("CLUSTER / TELAS")
        try {
            val dm = app.getSystemService(Context.DISPLAY_SERVICE) as android.hardware.display.DisplayManager
            val pres = try { dm.getDisplays("android.hardware.display.category.PRESENTATION").map { it.displayId }.toSet() } catch (_: Throwable) { emptySet<Int>() }
            for (d in dm.displays) {
                val pt = android.graphics.Point(); @Suppress("DEPRECATION") d.getRealSize(pt)
                val f = d.flags
                val fl = StringBuilder()
                if (f and 8 != 0) fl.append("PRESENTATION ")
                if (f and 4 != 0) fl.append("PRIVATE ")
                if (f and 2 != 0) fl.append("SECURE ")
                if (f and 1 != 0) fl.append("PROTECTED ")
                val owner = try { d.javaClass.getMethod("getOwnerPackageName").invoke(d) as? String } catch (_: Throwable) { null }
                val cat = if (pres.contains(d.displayId)) " [cat PRESENTATION]" else ""
                r.l("  tela #${d.displayId} '${d.name}' ${pt.x}x${pt.y}${if (pt.x >= pt.y) " paisagem" else " retrato"}$cat")
                r.l("     flags=0x${Integer.toHexString(f)} ${fl.toString().trim()}${if (owner != null) " · dono=$owner" else ""}")
            }
            r.l("→ se a 2ª tela (cluster) for PRIVATE e o dono não for ${app.packageName}, o launch nativo (setLaunchDisplayId) é negado → precisa da API DesaySV.")
        } catch (t: Throwable) { r.l("DisplayManager: ${err(t)}") }

        // API de cluster da DesaySV (o caminho do JConfig): as classes da SDK estão no classpath do app?
        r.sec("API DE CLUSTER DESAYSV")
        val clsCluster = listOf(
            "com.desaysv.ivi.vdb.event.id.carlan.bean.VDNaviDisplayCluster",
            "com.desaysv.ivi.vdb.event.id.cabin.bean.VDCLDisplayRequestInfo",
            "com.desaysv.ivi.vdb.event.id.cabin.VDValueCabinLan",
            "com.desaysv.ivi.vds.cluster.ClusterManager",
            "com.desaysv.ivi.vds.display.DisplayManager",
            "android.car.cluster.ClusterHomeManager"
        )
        var algum = false
        for (c in clsCluster) {
            val ok = try { Class.forName(c); true } catch (_: Throwable) { false }
            r.l((if (ok) "  ✓ " else "  ✗ ") + c); if (ok) algum = true
        }
        if (!algum) r.l("→ nenhuma classe DesaySV de cluster acessível: o caminho DesaySV precisaria da SDK deles (vem embutida no APK do JConfig).")

        r.l("Música no cluster: " + try { ClusterMusica.iniciar(app); SystemClock.sleep(800); ClusterMusica.ultimoEstado } catch (t: Throwable) { err(t) })
        r.l("Aviso ao cluster pela CarLan (bind): " + (if (DesayBus.disponivel(app, DesayBus.Svc.CAR_LAN)) "conecta ✅" else "não conecta ❌"))
        if (atuar) {
            val a = DesayBus.clusterHandshake(app, true); SystemClock.sleep(1500)
            val b = DesayBus.clusterHandshake(app, false)
            r.l("Teste do aviso ao cluster: mostrar=$a · esconder=$b (olhe se o painel mudou para a área de navegação por ~1,5 s)")
        }

        // ───── PAPEL DE PAREDE ─────
        r.sec("PAPEL DE PAREDE")
        try {
            val wm = android.app.WallpaperManager.getInstance(app)
            r.l("WallpaperManager: suportado=${wm.isWallpaperSupported} · permitido=${wm.isSetWallpaperAllowed}")
        } catch (t: Throwable) { r.l("WallpaperManager: ${err(t)}") }
        try {
            val lp = pm.resolveActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME), 0)
            r.l("launcher: ${lp?.activityInfo?.packageName ?: "?"}")
        } catch (t: Throwable) { r.l("launcher: ${err(t)}") }

        r.l("\n================ FIM ================")
        return r.sb.toString()
    }

    /** v235: lê os itens conhecidos (com decodificação), varre os módulos 0..255 comparando com a última
     *  varredura (para achar trava/vidros: mude algo no carro e rode de novo) e, com [atuar], testa ar e teto/vidro. */
    private fun lerDesay(app: Context, r: Rel, atuar: Boolean) {
        val ok = DesayBus.disponivel(app)
        r.l("CarInfo (com.desaysv.ivi.vds.carinfo): " + if (ok) "conectado ✅" else "NÃO conectou ❌")
        if (!ok) return
        for (it in DesayBus.LEITURAS) {
            val v = DesayBus.ler(app, it.modulo, it.id)
            r.l("  ${it.nome} [${it.modulo - 327680}/${it.id}]: ${DesayBus.texto(v)}${DesayDec.legivel(it.modulo, it.id, v)}")
        }
        val tele = org.json.JSONObject().put("t", "tele")
        try { DesayBus.telemetria(app, tele) } catch (_: Throwable) {}
        r.l("→ telemetria que vai ao painel: $tele")

        // ── varredura completa 0..255, só o que não é zero, e o que MUDOU desde a última ──
        r.l("")
        r.l("VARREDURA DOS MÓDULOS (0..255, só diferente de zero; ★ = mudou desde a varredura anterior):")
        val arq = java.io.File(app.filesDir, "desay_varredura.txt")
        val antes = HashMap<String, String>()
        try { if (arq.exists()) arq.readLines().forEach { l -> val i = l.indexOf('='); if (i > 0) antes[l.substring(0, i)] = l.substring(i + 1) } } catch (_: Throwable) {}
        val agora = LinkedHashMap<String, String>()
        val mods = listOf("CAR_SETTING" to DesayBus.M_CAR_SETTING, "NEW_ENERGY" to DesayBus.M_NEW_ENERGY,
            "READONLY" to DesayBus.M_READONLY, "HVAC" to DesayBus.M_HVAC, "VR" to DesayBus.M_VR)
        val mudou = ArrayList<String>()
        for ((nome, m) in mods) {
            val linha = StringBuilder()
            var n = 0
            val fim = if (m == DesayBus.M_CAR_SETTING || m == DesayBus.M_READONLY) 511 else 255   // v236: trava pode estar acima de 255
            for (id in 0..fim) {
                val v = DesayBus.ler(app, m, id) ?: continue
                if (v.isEmpty() || v.all { it == 0 }) { val k = "$nome/$id"; if (antes.containsKey(k)) mudou += "$k: ${antes[k]} → 0"; continue }
                val t = DesayBus.texto(v); val k = "$nome/$id"
                agora[k] = t; n++
                val marca = if (antes.isNotEmpty() && antes[k] != t) { mudou += "$k: ${antes[k] ?: "0"} → $t"; "★" } else ""
                linha.append("$marca$id=$t ")
            }
            r.l("  $nome ($n itens): ${linha.toString().trim()}")
        }
        if (antes.isEmpty()) r.l("  (primeira varredura neste carro — rode de novo depois de mudar algo: trancar, abrir um vidro…)")
        else if (mudou.isEmpty()) r.l("  ★ nada mudou desde a varredura anterior")
        else { r.l("  ★ MUDOU desde a anterior (${mudou.size}):"); mudou.take(80).forEach { r.l("     $it") } }
        try { arq.writeText(agora.entries.joinToString("\n") { "${it.key}=${it.value}" }) } catch (_: Throwable) {}

        // v236: CarState (com.desaysv.ivi.vds.carstate) — estado de energia/tela da central
        r.l("")
        r.l("CARSTATE (energia/tela; a SDK só tem esses eventos — a trava não está aqui):")
        val evCs = listOf("POWER_STATUS" to 196609, "SCREEN_LIGHT_STATUS" to 196610, "SCREEN_OFF_STATE" to 196612,
            "TRANS_MODE" to 196615, "INENERGY_MODE" to 196616, "ENERGY_MODE_LEVEL" to 196617, "TOD_STATUS" to 196621)
        if (!DesayBus.disponivel(app, DesayBus.Svc.CAR_STATE)) r.l("  não conectou")
        else for ((nome, ev) in evCs) {
            val b = try { DesayBus.get(app, DesayBus.Svc.CAR_STATE, ev, null) } catch (t: Throwable) { r.l("  $nome: ${err(t)}"); continue }
            val txt = b?.let { bb -> bb.keySet().joinToString(" ") { k -> "$k=" + (bb.get(k)?.let { x -> if (x is IntArray) x.joinToString(",", "[", "]") else x.toString() } ?: "null") } } ?: "sem resposta"
            r.l("  $nome: $txt")
        }

        if (!atuar) { r.l("(só leitura — \"Varrer e testar\" aciona o ar, testa teto/vidro do motorista com o carro parado em P e tenta abrir câmeras escondidas)"); return }

        r.l("")
        r.l("ACIONAMENTO (sempre volta ao estado anterior):")
        val marcha = DesayBus.lerInt(app, DesayBus.M_READONLY, 26)
        val vel = DesayBus.lerInt(app, DesayBus.M_READONLY, 0)
        val parado = marcha == 1 && (vel ?: 1) == 0
        r.l("  Carro: marcha=${DesayDec.marcha(marcha) ?: marcha} · velocidade=$vel km/h → ${if (parado) "parado em P ✅" else "NÃO está parado em P — testes de teto/vidro pulados"}")
        // AR: item 18 — comando 1 liga / 2 desliga. Leitura: Jaecoo 1 = ligado; Jetour 0 = ligado (invertida).
        try {
            val r0 = DesayBus.lerInt(app, DesayBus.M_HVAC, 18)
            val ligado = DesayBus.arLigado(app)
            if (ligado == null) r.l("  Ar: leitura $r0 desconhecida — teste pulado")
            else {
                r.l("  Ar: leitura=$r0 → ${if (ligado) "LIGADO" else "desligado"}${if (DesayBus.isJetour(app)) " (Jetour: 0 = ligado)" else ""}")
                val res1 = DesayBus.ar(app, !ligado)
                r.l("     mandei ${if (ligado) "desligar (2)" else "ligar (1)"} → ${if (res1 == "ok") "✅ obedeceu" else res1}")
                SystemClock.sleep(1500)
                val res2 = DesayBus.ar(app, ligado)
                r.l("     voltei a ${if (ligado) "ligar" else "desligar"} → ${if (res2 == "ok") "✅ voltou" else res2} · leitura agora ${DesayBus.lerInt(app, DesayBus.M_HVAC, 18)}")
            }
        } catch (t: Throwable) { r.l("  Ar: ${err(t)}") }
        if (!parado) return
        // VIDROS 162..165: 2 abre, 1 fecha (motorista confirmado). Testa os quatro, um de cada vez.
        val nomes = mapOf(162 to "motorista", 163 to "vidro 2", 164 to "vidro 3", 165 to "vidro 4")
        for ((id, nome) in nomes) try {
            val v0 = DesayBus.lerInt(app, DesayBus.M_CAR_SETTING, id)
            if (v0 != 1 && v0 != 2) { r.l("  Vidro $nome ($id): leitura=$v0 — pulado"); continue }
            val alvo = if (v0 == 1) 2 else 1
            DesayBus.escrever(app, DesayBus.M_CAR_SETTING, id, alvo); SystemClock.sleep(5000)
            val v1 = DesayBus.lerInt(app, DesayBus.M_CAR_SETTING, id)
            DesayBus.escrever(app, DesayBus.M_CAR_SETTING, id, v0); SystemClock.sleep(6000)
            val v2 = DesayBus.lerInt(app, DesayBus.M_CAR_SETTING, id)
            r.l("  Vidro $nome ($id): antes=$v0 → mandei $alvo → $v1 ${if (v1 == alvo) "✅" else "❌"} → voltei $v0 → $v2")
        } catch (t: Throwable) { r.l("  Vidro $nome: ${err(t)}") }
        r.l("     (anote qual vidro se mexeu em cada linha: 163, 164 e 165 ainda não sabemos qual é qual)")
        // v238: TETO SOLAR — VR 123: 11 abre / 1 fecha (confirmado). CORTINA — VR 124: 5 abre / 6 fecha (testando).
        // Termina SEMPRE com o vidro do teto e a cortina fechados.
        try {
            val teto = DesayBus.lerInt(app, DesayBus.M_CAR_SETTING, 6)
            if (teto == null || teto == 255 || teto == 0) r.l("  Teto solar: carro sem teto (posição=$teto) — pulado")
            else {
                val pos = { "teto(CS6)=${DesayBus.lerInt(app, DesayBus.M_CAR_SETTING, 6)} CS5=${DesayBus.texto(DesayBus.ler(app, DesayBus.M_CAR_SETTING, 5))} CS10=${DesayBus.texto(DesayBus.ler(app, DesayBus.M_CAR_SETTING, 10))} VR124=${DesayBus.texto(DesayBus.ler(app, DesayBus.M_VR, 124))} VR131=${DesayBus.texto(DesayBus.ler(app, DesayBus.M_VR, 131))}" }
                r.l("  Teto solar e cortina — OLHE O TETO e anote o que acontece em cada passo:")
                r.l("     antes: ${pos()}")
                if (DesayBus.tetoAberto(app) == true) {
                    DesayBus.escrever(app, DesayBus.M_VR, 123, 1); SystemClock.sleep(18000)
                    r.l("     passo 0 — o vidro do teto estava aberto: fechar (123=1), 18 s: ${pos()}")
                }
                // v239: no Jetour T2 o 124=6 ABRE a cortina e o 5 fechou só ~10%. Procura o comando de FECHAR:
                // abre (6) e tenta 5 (com mais tempo), 1, 2, 3, 4, 7 e 8, um de cada vez.
                DesayBus.escrever(app, DesayBus.M_VR, 124, 6); SystemClock.sleep(20000)
                r.l("     passo 1 — ABRIR CORTINA (124=6), 20 s: ${pos()}")
                for (v in listOf(5, 1, 2, 3, 4, 7, 8)) {
                    DesayBus.escrever(app, DesayBus.M_VR, 124, v); SystemClock.sleep(if (v == 5) 30000 else 20000)
                    r.l("     tentativa de FECHAR CORTINA: 124=$v (${if (v == 5) 30 else 20} s): ${pos()}  ← anote se a cortina fechou")
                }
                // também pelo item 10 do CAR_SETTING (estado da cortina): 1 era o valor com ela fechada
                DesayBus.escrever(app, DesayBus.M_CAR_SETTING, 10, 1); SystemClock.sleep(20000)
                r.l("     tentativa de FECHAR CORTINA: CS10=1 (20 s): ${pos()}  ← anote se a cortina fechou")
                DesayBus.escrever(app, DesayBus.M_VR, 123, 11); SystemClock.sleep(18000)
                r.l("     passo 4 — ABRIR VIDRO DO TETO (123=11), 18 s: ${pos()}")
                DesayBus.escrever(app, DesayBus.M_VR, 123, 1); SystemClock.sleep(18000)
                r.l("     passo 5 — FECHAR VIDRO DO TETO (123=1), 18 s: ${pos()}")
                // garantia: vidro fechado e cortina fechada no fim
                if (DesayBus.tetoAberto(app) == true) { DesayBus.escrever(app, DesayBus.M_VR, 123, 1); SystemClock.sleep(18000) }
                r.l("     fim (vidro do teto mandado fechar): ${pos()}")
            }
        } catch (t: Throwable) { r.l("  Teto solar: ${err(t)}") }
        // v238: TEMPERATURA (escreve no 76) e VELOCIDADE DO AR (escreve no 77) — jconfig-carbus; lê de volta 10 e 12.
        try {
            val t0 = DesayBus.lerInt(app, DesayBus.M_HVAC, 10); val f0 = DesayBus.lerInt(app, DesayBus.M_HVAC, 12)
            r.l("  Ar: temp(10)=$t0 (${DesayDec.tempCabine(t0)} °C) · ventilação(12)=$f0")
            val c0 = DesayDec.tempCabine(t0)
            if (t0 != null && c0 != null) {
                val alvo = Math.round(c0).toInt() + 1
                // formato A (Jaecoo): °C − 15
                DesayBus.escrever(app, DesayBus.M_HVAC, 76, alvo - 15); SystemClock.sleep(2500)
                val ta = DesayBus.lerInt(app, DesayBus.M_HVAC, 10)
                r.l("     temp formato A: 76=${alvo - 15} (°C−15 → $alvo °C) → leitura $ta ${if (ta != t0) "✅ mudou" else "❌"}")
                // formato B (Jetour lê ÷2): °C × 2
                DesayBus.escrever(app, DesayBus.M_HVAC, 76, alvo * 2); SystemClock.sleep(2500)
                val tb = DesayBus.lerInt(app, DesayBus.M_HVAC, 10)
                r.l("     temp formato B: 76=${alvo * 2} (°C×2 → $alvo °C) → leitura $tb ${if (tb != t0 && tb != ta) "✅ mudou" else "—"}")
                // volta
                DesayBus.escrever(app, DesayBus.M_HVAC, 76, t0); SystemClock.sleep(1500)   // a leitura usa o mesmo formato da escrita
                if (DesayBus.lerInt(app, DesayBus.M_HVAC, 10) != t0) { DesayBus.escrever(app, DesayBus.M_HVAC, 76, Math.round(c0).toInt() - 15); SystemClock.sleep(1500) }
                r.l("     temp voltou: leitura ${DesayBus.lerInt(app, DesayBus.M_HVAC, 10)} (antes $t0)")
            }
            if (f0 != null && f0 in 1..9) {
                DesayBus.escrever(app, DesayBus.M_HVAC, 77, f0 + 1); SystemClock.sleep(2500)
                val f1 = DesayBus.lerInt(app, DesayBus.M_HVAC, 12)
                DesayBus.escrever(app, DesayBus.M_HVAC, 77, f0); SystemClock.sleep(2000)
                r.l("     ventilação: 77=${f0 + 1} → leitura $f1 ${if (f1 == f0 + 1) "✅ obedeceu" else "❌"} → voltei $f0 → ${DesayBus.lerInt(app, DesayBus.M_HVAC, 12)}")
            }
            r.l("     painel do ar: " + DesayBus.fecharPainelAr(app))
        } catch (t: Throwable) { r.l("  Ar temp/ventilação: ${err(t)}") }
    }

    /** v236: tenta abrir uma câmera por 1,5 s e fecha. Devolve "abriu ✅" ou o motivo. */
    @android.annotation.SuppressLint("MissingPermission")
    private fun abrirCamera(cm: android.hardware.camera2.CameraManager, id: String): String {
        val th = android.os.HandlerThread("ubyd-probe").also { it.start() }
        val latch = CountDownLatch(1)
        var res = "sem resposta"
        try {
            cm.openCamera(id, object : android.hardware.camera2.CameraDevice.StateCallback() {
                override fun onOpened(d: android.hardware.camera2.CameraDevice) { res = "abriu ✅"; try { d.close() } catch (_: Throwable) {}; latch.countDown() }
                override fun onDisconnected(d: android.hardware.camera2.CameraDevice) { res = "desconectou"; try { d.close() } catch (_: Throwable) {}; latch.countDown() }
                override fun onError(d: android.hardware.camera2.CameraDevice, e: Int) { res = "erro $e"; try { d.close() } catch (_: Throwable) {}; latch.countDown() }
            }, android.os.Handler(th.looper))
            latch.await(1500, TimeUnit.MILLISECONDS)
        } catch (t: Throwable) { res = err(t) } finally { th.quitSafely() }
        return res
    }

    /** Lê as propriedades do carro pelo android.car (CarPropertyManager), uma a uma. */
    private fun lerAndroidCar(app: Context, r: Rel) {
        var car: Any? = null
        try {
            val carCls = Class.forName("android.car.Car")
            val create = carCls.methods.firstOrNull { it.name == "createCar" && it.parameterTypes.size == 1 && it.parameterTypes[0] == Context::class.java }
            car = create?.invoke(null, app)
            val cpm = carCls.getMethod("getCarManager", String::class.java).invoke(car, "property")
            if (cpm == null) { r.l("CarPropertyManager: null"); return }
            val getPropM = cpm.javaClass.methods.firstOrNull { it.name == "getProperty" && it.parameterTypes.size == 2 && it.parameterTypes.all { p -> p == Int::class.javaPrimitiveType } }
            val vpi = Class.forName("android.car.VehiclePropertyIds")
            fun pid(name: String): Int? = try { vpi.getField(name).getInt(null) } catch (_: Throwable) { null }
            val alvos = listOf(
                "EV_BATTERY_LEVEL","INFO_EV_BATTERY_CAPACITY","RANGE_REMAINING","PERF_VEHICLE_SPEED",
                "IGNITION_STATE","GEAR_SELECTION","ENV_OUTSIDE_TEMPERATURE","PERF_ODOMETER","INFO_VIN",
                "FUEL_LEVEL","INFO_FUEL_CAPACITY","HVAC_POWER_ON","HVAC_TEMPERATURE_SET","DOOR_LOCK","WINDOW_POS"
            )
            for (nome in alvos) {
                val id = pid(nome)
                if (id == null) { r.l("  $nome: (id desconhecido nesta versão)"); continue }
                try {
                    val cv = getPropM!!.invoke(cpm, id, 0)
                    val v = cv?.javaClass?.getMethod("getValue")?.invoke(cv)
                    r.l("  $nome: OK ${v}")
                } catch (t: Throwable) {
                    val msg = (t.cause ?: t).let { "${it.javaClass.simpleName}: ${it.message}" }
                    r.l("  $nome: $msg")
                }
            }
        } catch (t: Throwable) {
            r.l("android.car indisponível: ${err(t)}")
        } finally {
            try { car?.javaClass?.getMethod("disconnect")?.invoke(car) } catch (_: Throwable) {}
        }
    }

    /** Faz bind em cada serviço exportado do pacote e reporta o descritor AIDL (a interface p/ controlar). */
    private fun bindarEServicos(app: Context, pkg: String, r: Rel) {
        val pm = app.packageManager
        val servicos = try {
            pm.getPackageInfo(pkg, PackageManager.GET_SERVICES).services?.toList() ?: emptyList()
        } catch (_: PackageManager.NameNotFoundException) { r.l("• $pkg: não instalado"); return } catch (t: Throwable) { r.l("• $pkg: ${err(t)}"); return }
        if (servicos.isEmpty()) { r.l("• $pkg: sem serviços"); return }
        r.l("• $pkg (${servicos.size} serviço(s)):")
        for (si in servicos.take(10)) {
            val cls = si.name
            val latch = CountDownLatch(1)
            var binder: IBinder? = null
            val conn = object : ServiceConnection {
                override fun onServiceConnected(name: ComponentName?, service: IBinder?) { binder = service; latch.countDown() }
                override fun onServiceDisconnected(name: ComponentName?) {}
            }
            var bindOk = false
            try {
                val intent = Intent().setComponent(ComponentName(pkg, cls))
                bindOk = app.bindService(intent, conn, Context.BIND_AUTO_CREATE)
                if (bindOk) latch.await(1500, TimeUnit.MILLISECONDS)
                val desc = try { binder?.interfaceDescriptor } catch (_: Throwable) { null }
                val linha = when {
                    !bindOk -> "bind negado (exported=false ou permissão)"
                    binder == null -> "bind aceito, sem binder em 1,5 s"
                    else -> "AIDL: ${desc ?: "sem descritor"}"
                }
                r.l("   - ${cls.substringAfterLast('.')}: $linha")
            } catch (t: Throwable) {
                r.l("   - ${cls.substringAfterLast('.')}: ${err(t)}")
            } finally {
                if (bindOk) try { app.unbindService(conn) } catch (_: Throwable) {}
            }
        }
    }
}
