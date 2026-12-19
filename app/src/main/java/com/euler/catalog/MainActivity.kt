package com.euler.catalog

import android.app.Activity
import android.app.PendingIntent
import android.app.admin.DevicePolicyManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.TimeUnit
import java.util.zip.ZipFile

/** pedido de sobreposição já feito nesta abertura do app (v226) */
@Volatile private var sobreposicaoPedida = false

class MainActivity : Activity() {

    private val ACTION_INSTALL = "com.euler.catalog.INSTALL_STATUS"
    private lateinit var dpm: DevicePolicyManager
    private lateinit var admin: ComponentName
    private lateinit var container: LinearLayout
    private val iconCache = HashMap<String, Bitmap>()
    private val poller = Handler(Looper.getMainLooper())
    private var currentStatus: String? = null
    private val installQueue = ArrayDeque<AppEntry>()
    private var installing = false
    private var current: AppEntry? = null
    private val statusViews = HashMap<String, TextView>()
    private val buttonViews = HashMap<String, Button>()
    private val uninstallViews = HashMap<String, Button>()
    private val entriesByPkg = HashMap<String, AppEntry>()
    private val pendingManual = HashMap<String, String>()   // instruções de passo manual (pasta data/obb) a mostrar após instalar
    private var permWaiting: AppEntry? = null
    private val lockedInstaller = HashSet<String>()   // instalador do Android travado (Lock/original) neste carro
    private val ACTION_UNINSTALL = "com.euler.catalog.UNINSTALL_STATUS"
    private lateinit var swipe: androidx.swiperefreshlayout.widget.SwipeRefreshLayout
    private var selfLatestVc = 0
    private var selfUrl = ""
    private var selfAutoTried = false
    @Volatile private var cmdRunning = false
    @Volatile private var cancelPkg: String? = null   // pacote cujo download o usuário pediu pra cancelar
    private var currentPlan = "basico"
    private var currentGrupo = "byd_simples"
    private var selectedModel: String? = null
    private var continueBtn: Button? = null
    private val modelCards = ArrayList<Pair<LinearLayout, String>>()
    private data class Model(val name: String, val avail: Boolean, val grupo: String, val ask: Boolean)
    private val MODELS = listOf(
        Model("Dolphin Mini", true, "byd_simples", false),
        Model("Dolphin GS", true, "byd_simples", false),
        Model("Dolphin SE", true, "byd_google", false),
        Model("Dolphin Plus", true, "byd_simples", false),
        Model("King", true, "byd_simples", false),
        Model("Yuan Pro", true, "byd_simples", true),
        Model("Yuan Plus", true, "byd_simples", true),
        Model("Song Pro", true, "byd_simples", true),
        Model("Song Plus", true, "byd_simples", true),
        Model("Song Premium", true, "byd_simples", true),
        Model("Atto 2", true, "byd_google", false),
        Model("Atto 8", true, "byd_google", false),
        Model("Shark", true, "byd_simples", false),
        Model("Seal", true, "byd_simples", false),
        Model("Sealion", true, "byd_simples", false),
        Model("Denza B5", true, "byd_simples", false),
        Model("Geely EX2 Pro", true, "geely", false),
        Model("Geely EX2 Max", true, "geely", false),
        Model("Tiggo 7", true, "chery", false),
        Model("Tiggo 8", true, "chery", false),
        Model("Omoda 5", true, "chery", false),
        Model("Omoda E5", true, "chery", false),
        Model("Jaecoo 7", true, "chery", false),
        Model("Jetour T2", true, "chery", false),
        Model("Jetour S06", true, "chery", false)
    )

    /** v234: foto de cada modelo no card da ativação (res/drawable-nodpi/car_*.webp, fundo transparente). */
    private fun fotoModelo(name: String): Int = when (name) {
        "Dolphin Mini" -> R.drawable.car_dolphin_mini; "Dolphin GS" -> R.drawable.car_dolphin_gs
        "Dolphin SE" -> R.drawable.car_dolphin_se; "Dolphin Plus" -> R.drawable.car_dolphin_plus
        "King" -> R.drawable.car_king; "Yuan Pro" -> R.drawable.car_yuan_pro; "Yuan Plus" -> R.drawable.car_yuan_plus
        "Song Pro" -> R.drawable.car_song_pro; "Song Plus" -> R.drawable.car_song_plus; "Song Premium" -> R.drawable.car_song_premium
        "Atto 2" -> R.drawable.car_atto_2; "Atto 8" -> R.drawable.car_atto_8; "Shark" -> R.drawable.car_shark
        "Seal" -> R.drawable.car_seal; "Sealion" -> R.drawable.car_sealion; "Denza B5" -> R.drawable.car_denza_b5
        "Geely EX2 Pro", "Geely EX2 Max" -> R.drawable.car_geely_ex2
        "Tiggo 7" -> R.drawable.car_tiggo_7; "Tiggo 8" -> R.drawable.car_tiggo_8
        "Omoda 5" -> R.drawable.car_omoda_5; "Omoda E5" -> R.drawable.car_omoda_e5; "Jaecoo 7" -> R.drawable.car_jaecoo_7
        "Jetour T2" -> R.drawable.car_jetour_t2; "Jetour S06" -> R.drawable.car_jetour_s06
        else -> 0
    }
    private fun fotoFundo(c: Int) = GradientDrawable().apply { setColor(c); val r = dp(16).toFloat(); cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f) }
    private val modelPhotoBoxes = HashMap<String, android.widget.FrameLayout>()
    private val modelNames = HashMap<String, TextView>()
    private val modelChecks = HashMap<String, TextView>()

    // paleta
    private val BG = 0xFF0A0C10.toInt(); private val SURFACE = 0xFF141922.toInt()
    private val SURFACE2 = 0xFF1A2029.toInt(); private val BORDER = 0xFF232B38.toInt()
    private val TEXT = 0xFFE8ECF3.toInt(); private val MUTED = 0xFF8793A6.toInt()
    private val ACCENT = 0xFF2BB0A6.toInt(); private val GREEN = 0xFF27C08A.toInt(); private val RED = 0xFFEF5350.toInt()

    private data class AppEntry(val name: String, val pkg: String, val url: String, val icon: String, val desc: String, val plano: String = "basico", val grupos: List<String> = emptyList(), val build: Int = 0,
                                val extras: List<Extras.Extra> = emptyList(), val tutorial: String = "", val lockUrl: String = "", val size: Long = 0L)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        dpm = getSystemService(DEVICE_POLICY_SERVICE) as DevicePolicyManager
        admin = ComponentName(this, CatalogAdminReceiver::class.java)

        val scroll = ScrollView(this); scroll.setBackgroundColor(BG)
        container = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(18), dp(22), dp(18), dp(40)) }
        scroll.addView(container)
        swipe = androidx.swiperefreshlayout.widget.SwipeRefreshLayout(this)
        swipe.setColorSchemeColors(ACCENT); swipe.setProgressBackgroundColorSchemeColor(SURFACE)
        swipe.addView(scroll)
        swipe.setOnRefreshListener {
            if (!Store.isOnboarded(this)) { swipe.isRefreshing = false; return@setOnRefreshListener }
            Thread {
                val r = Store.register(this)
                // Puxar a tela também procura atualização do próprio Upgrade Lab (canal de teste ou produção).
                val own = ownVersionCode()
                val sv = try { Store.selfVersion() } catch (e: Exception) { Pair(0, "") }
                var tgtVc = 0; var tgtUrl = ""
                if (r.testVc > own && r.testUrl.isNotEmpty()) { tgtVc = r.testVc; tgtUrl = r.testUrl }
                else if (sv.first > own && sv.second.isNotEmpty()) { tgtVc = sv.first; tgtUrl = sv.second }
                runOnUiThread {
                    currentPlan = r.plan; currentGrupo = r.grupo; swipe.isRefreshing = false; applyStatus(r.status, r.wipe, true)
                    if (tgtVc > own && tgtUrl.isNotEmpty() && r.status == "active") {
                        toast("Atualização do Upgrade Lab encontrada (v$tgtVc) — instalando…")
                        selfLatestVc = maxOf(selfLatestVc, tgtVc); selfUrl = tgtUrl
                        enqueue(AppEntry("Upgrade Lab", packageName, tgtUrl, "", ""))
                    }
                }
            }.start()
        }
        setContentView(swipe)

        if (Build.VERSION.SDK_INT >= 33) registerReceiver(statusReceiver, IntentFilter(ACTION_INSTALL), Context.RECEIVER_NOT_EXPORTED)
        else @Suppress("UnspecifiedRegisterReceiverFlag") registerReceiver(statusReceiver, IntentFilter(ACTION_INSTALL))
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(uninstallReceiver, IntentFilter(ACTION_UNINSTALL), Context.RECEIVER_NOT_EXPORTED)
        else @Suppress("UnspecifiedRegisterReceiverFlag") registerReceiver(uninstallReceiver, IntentFilter(ACTION_UNINSTALL))

        cleanTemps()
        scheduleDailyCheck()
        if (Store.isOnboarded(this)) {
            checkGate(); startPolling()
            // Se o app acabou de ser atualizado, o BYD apagou o auto-start: re-habilita sozinho.
            Thread { Store.ensureAutostartAfterUpdate(applicationContext) }.start()
            // Se o cluster estiver habilitado, liga o ícone flutuante.
            applyClusterOverlay()
        } else showOnboarding()
    }

    private val pollRunnable = object : Runnable {
        override fun run() {
            Thread {
                val r = Store.register(this@MainActivity)
                runOnUiThread { currentPlan = r.plan; currentGrupo = r.grupo; applyStatus(r.status, r.wipe, false); handleCmd(r.cmd) }
            }.start()
            poller.postDelayed(this, 30_000)
        }
    }
    private fun startPolling() { poller.removeCallbacks(pollRunnable); poller.postDelayed(pollRunnable, 30_000) }
    private fun stopPolling() { poller.removeCallbacks(pollRunnable) }

    override fun onResume() {
        super.onResume()
        if (Store.isOnboarded(this)) { startPolling(); garantirSobreposicao() }
        refreshInstalledStates()
        // v227: abrir o app não pode só "achar que o serviço está ligado" — se não há batimento, recria.
        try { if (MonitorService.paradoHa(this) > 0L) MonitorService.destravar(this, "app aberto") } catch (_: Throwable) {}
    }

    /** v226: a sobreposição (exibir sobre outros apps) é necessária p/ o pedido do acesso remoto, botões
     *  flutuantes e cluster. 1º tenta liberar sozinho pelo shell (appops); se não der, abre a tela do
     *  Android já no Upgrade Lab — igual ao Electro/Taskbar. Uma vez por abertura do app. */
    private fun garantirSobreposicao() {
        if (canOverlay() || sobreposicaoPedida) return
        sobreposicaoPedida = true
        Thread {
            try { AdbShell.grantOverlay(applicationContext) } catch (_: Throwable) {}
            runOnUiThread {
                if (canOverlay() || isFinishing) return@runOnUiThread
                try {
                    android.app.AlertDialog.Builder(this)
                        .setTitle("Permitir exibição sobre outros apps")
                        .setMessage("O Upgrade Lab precisa aparecer sobre outros aplicativos para o suporte remoto (pedido de Permitir/Negar), os botões flutuantes e o cluster.\n\nNa próxima tela, ligue \"Permitir exibição em outros aplicativos\" e volte.")
                        .setPositiveButton("Abrir") { _, _ ->
                            try { startActivity(Intent(android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION, android.net.Uri.parse("package:$packageName"))) }
                            catch (_: Throwable) { try { startActivity(Intent(android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION)) } catch (_: Throwable) { toast("Abra Configurações › Apps › Upgrade Lab › Sobrepor outros apps") } }
                        }
                        .setNegativeButton("Agora não", null).show()
                } catch (_: Throwable) {}
            }
        }.start()
    }
    override fun onPause() { super.onPause(); stopPolling(); pararVinc() }

    // ---------- helpers de UI ----------
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun rounded(color: Int, r: Int, stroke: Int = 0, strokeColor: Int = 0): GradientDrawable {
        val g = GradientDrawable(); g.setColor(color); g.cornerRadius = dp(r).toFloat()
        if (stroke > 0) g.setStroke(dp(stroke), strokeColor); return g
    }
    private fun tv(text: String, size: Float, color: Int, bold: Boolean = false): TextView {
        val t = TextView(this); t.text = text; t.textSize = size; t.setTextColor(color)
        if (bold) t.setTypeface(null, Typeface.BOLD); return t
    }
    private var logoTaps = 0
    private var lastLogoTap = 0L

    private fun headerView(subtitle: String, right: View? = null): LinearLayout {
        val h = LinearLayout(this); h.orientation = LinearLayout.HORIZONTAL; h.gravity = Gravity.CENTER_VERTICAL
        h.setPadding(0, 0, 0, dp(18))
        val logo = ImageView(this); logo.layoutParams = LinearLayout.LayoutParams(dp(46), dp(46))
        logo.background = rounded(0xFFFFFFFF.toInt(), 12); logo.setPadding(dp(5), dp(5), dp(5), dp(5)); logo.setImageResource(R.mipmap.ic_launcher)
        // Atalho escondido: tocar 5× na logo abre o menu de ferramentas (ADB, diagnósticos, testes).
        // Mantém a tela inicial limpa; só aparece pra quem sabe.
        logo.setOnClickListener {
            val now = System.currentTimeMillis()
            logoTaps = if (now - lastLogoTap > 1500) 1 else logoTaps + 1
            lastLogoTap = now
            if (logoTaps >= 5) { logoTaps = 0; showHiddenToolsMenu() }
        }
        val col = LinearLayout(this); col.orientation = LinearLayout.VERTICAL; col.setPadding(dp(12), 0, 0, 0)
        // Título + versão instalada (ex.: "v15"), para conferir no carro qual versão está rodando.
        val titleRow = LinearLayout(this); titleRow.orientation = LinearLayout.HORIZONTAL; titleRow.gravity = Gravity.CENTER_VERTICAL
        titleRow.addView(tv("Upgrade Lab", 17f, TEXT, true))
        val ver = tv("v${ownVersionCode()}", 11f, ACCENT, true).apply {
            background = rounded(SURFACE2, 99, 1, ACCENT); setPadding(dp(8), dp(2), dp(8), dp(2))
            val vlp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT); vlp.leftMargin = dp(8); layoutParams = vlp
        }
        titleRow.addView(ver)
        col.addView(titleRow); col.addView(tv(subtitle, 12f, MUTED))
        h.addView(logo); h.addView(col)
        if (right != null) {
            col.layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            h.addView(right)
        }
        return h
    }
    private fun styleBtn(b: Button, bg: Int, fg: Int) {
        b.background = rounded(bg, 9); b.setTextColor(fg); b.isAllCaps = false; b.textSize = 13f
        b.setPadding(dp(16), dp(8), dp(16), dp(8)); b.minHeight = 0; b.minimumHeight = 0
    }

    private fun scheduleDailyCheck() {
        // Abrir o app dispara uma checagem/atualização agora (a periódica roda no MonitorService).
        try {
            BootReceiver.schedule(applicationContext, now = true)
        } catch (e: Exception) {}
    }

    private fun checkGate(firstTime: Boolean = false) {
        container.removeAllViews()
        container.addView(headerView("Verificando ativação…"))
        Thread {
            val r = Store.register(this, firstTime)
            runOnUiThread { currentPlan = r.plan; currentGrupo = r.grupo; applyStatus(r.status, r.wipe, true); handleCmd(r.cmd) }
        }.start()
    }

    /** Executa um comando pedido pelo painel (ex.: setar Device Owner via ADB). Opcional — nunca trava a loja. */
    private fun handleCmd(cmd: String) {
        if (cmd.isEmpty() || cmdRunning) return
        cmdRunning = true
        if (cmd == "set-do") toast("Setando Device Owner… se o carro pedir, toque em \"Sempre permitir\".")
        if (cmd == "enable-autostart") toast("Reativando o início automático…")
        Thread {
            try {
                Store.runCommand(applicationContext, cmd)
                Store.register(applicationContext)   // re-registra na hora pra o painel atualizar rápido
            } catch (e: Exception) {
            } finally { cmdRunning = false }
            runOnUiThread {
                if (cmd == "set-do") toast(if (AdbShell.isDeviceOwner(this)) "Device Owner ativo ✓" else "Não consegui setar o Device Owner")
                refreshInstalledStates()
            }
        }.start()
    }

    /** v228: o guardião (acessibilidade do Upgrade Lab) está ligado? */
    private fun guardiaoLigado(): Boolean = try {
        (android.provider.Settings.Secure.getString(contentResolver, "enabled_accessibility_services") ?: "")
            .contains("$packageName/")
    } catch (_: Throwable) { false }

    /** v228: abre a tela de acessibilidade da própria BYD (achada no EvSound) — liga o guardião com um
     *  toque em carros sem shell/ADB (ex.: Sealion). Reserva: a tela de acessibilidade do Android. */
    private fun abrirTelaAcessibilidade() {
        val abriu = try { startActivity(Intent("android.intent.action.BYD_ACCESSIBILITY").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); true } catch (_: Throwable) { false }
        if (!abriu) try { startActivity(Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (_: Throwable) {}
        toast("Ligue \"Upgrade Lab\" na lista e volte")
    }

    /** v228: guardião desligado e sem shell para ligá-lo sozinho → oferece a tela da BYD (1x por abertura). */
    private var ofereceuGuardiao = false
    private fun oferecerGuardiaoSeFaltar() {
        if (ofereceuGuardiao || guardiaoLigado()) return
        ofereceuGuardiao = true
        Thread {
            val temShell = try { AdbShell.run(applicationContext, "echo UBYD_SH", 6000).output.contains("UBYD_SH") } catch (_: Throwable) { false }
            if (temShell || guardiaoLigado()) return@Thread
            runOnUiThread {
                try {
                    android.app.AlertDialog.Builder(this)
                        .setTitle("Ativar o guardião")
                        .setMessage("Para o carro ficar sempre online e o app voltar sozinho, ligue \"Upgrade Lab\" na tela de acessibilidade que vai abrir.")
                        .setPositiveButton("Abrir") { _, _ -> abrirTelaAcessibilidade() }
                        .setNegativeButton("Agora não", null).show()
                } catch (_: Throwable) {}
            }
        }.start()
    }

    /** Aplica o status vindo do servidor. force=true sempre renderiza; senão só quando muda. */
    private fun applyStatus(status: String, wipe: Boolean, force: Boolean) {
        if (status == "error") {
            if (force) { currentStatus = null; showLocked("Sem conexão", "Não foi possível verificar a ativação. Confira a internet do carro e tente de novo.") }
            return
        }
        if (!force && status == currentStatus) return
        currentStatus = status
        when (status) {
            "active" -> { enterActive()
                // Abrir o app uma vez já arma o serviço de acessibilidade (sem popup) pro início
                // automático se auto-curar nas próximas atualizações.
                Thread { try { Store.ensureAutostartAfterUpdate(applicationContext) } catch (e: Exception) {} }.start()
                oferecerGuardiaoSeFaltar() }
            "revoked" -> { Thread { Store.applyRevoke(applicationContext, wipe) }.start()
                showLocked("Acesso revogado", "Este catálogo foi desativado para este veículo. Fale com a Upgrade Lab para reativar.") }
            "pending" -> showLocked("Aguardando ativação", "Envie o código abaixo para a Upgrade Lab liberar este veículo.")
            "deleted" -> { Store.clearOnboarding(this); stopPolling(); currentStatus = null; showOnboarding() }
            // v178: o admin recusou o acesso → avisa e volta para a seleção de veículos
            "rejected" -> {
                Store.clearOnboarding(this); stopPolling(); currentStatus = null
                showLocked("Acesso recusado", "Seu acesso foi recusado pela Upgrade Lab. Entre em contato com a Upgrade Lab para mais informações.")
                try {
                    android.app.AlertDialog.Builder(this)
                        .setTitle("Acesso recusado")
                        .setMessage("Seu acesso foi recusado pela Upgrade Lab. Entre em contato com a Upgrade Lab para mais informações.")
                        .setCancelable(false)
                        .setPositiveButton("Voltar à seleção de veículos") { _, _ -> showOnboarding() }
                        .show()
                } catch (_: Throwable) { showOnboarding() }
            }
        }
    }

    private fun showLocked(title: String, msg: String) {
        container.removeAllViews()
        container.addView(headerView("Loja do veículo"))
        val card = LinearLayout(this); card.orientation = LinearLayout.VERTICAL; card.gravity = Gravity.CENTER_HORIZONTAL
        card.background = rounded(SURFACE, 16, 1, BORDER); card.setPadding(dp(22), dp(30), dp(22), dp(30))
        val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT); lp.topMargin = dp(24); card.layoutParams = lp
        card.addView(tv(title, 20f, TEXT, true).apply { gravity = Gravity.CENTER })
        card.addView(tv(msg, 13.5f, MUTED).apply { gravity = Gravity.CENTER; setPadding(0, dp(8), 0, dp(24)) })
        card.addView(tv("Código do veículo", 12f, MUTED))
        card.addView(tv(Store.carId(this), 30f, ACCENT, true).apply { setTypeface(Typeface.MONOSPACE, Typeface.BOLD); setPadding(0, dp(4), 0, dp(26)) })
        val b = Button(this); b.text = "Verificar novamente"; styleBtn(b, ACCENT, 0xFF04201D.toInt()); b.setOnClickListener { checkGate() }
        card.addView(b)

        // BYD simples: atalho pra abrir a depuração USB (menu oculto da BYD, direto, sem QR Code),
        // enquanto aguarda a ativação — pra o instalador liberar o ADB e setar o Device Owner.
        if (Store.grupo(this) == "byd_simples") {
            val adb = Button(this); adb.text = "Abrir depuração USB (ADB)"; styleBtn(adb, SURFACE2, TEXT)
            adb.background = rounded(SURFACE2, 10, 1, BORDER); adb.setTextColor(TEXT)
            val alp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT); alp.topMargin = dp(10); adb.layoutParams = alp
            adb.setOnClickListener { openBydDevTools() }
            card.addView(adb)
        }

        container.addView(card)
    }

    /**
     * Abre o menu oculto de desenvolvedor da BYD DIRETO, sem passar pelo QR Code de verificação.
     * O segredo (confirmado nos apps de referência) é o extra "Development.verify.requestCode"=1
     * no intent pra com.byd.byddevelopmenttools. Cai no menu onde se ativa a Depuração USB.
     */
    /** Procura atualização do próprio Upgrade Lab na hora (teste ou produção) e instala se achar. */
    private fun checkUpdatesNow() {
        toast("Procurando atualização…")
        Thread {
            val own = ownVersionCode()
            val r = try { Store.register(applicationContext) } catch (e: Exception) { null }   // testVc/testUrl frescos
            val sv = Store.selfVersion()                                                        // produção (vc, url)
            var tgtVc = 0; var tgtUrl = ""
            if (r != null && r.testVc > own && r.testUrl.isNotEmpty()) { tgtVc = r.testVc; tgtUrl = r.testUrl }
            else if (sv.first > own && sv.second.isNotEmpty()) { tgtVc = sv.first; tgtUrl = sv.second }
            runOnUiThread {
                if (tgtVc > own && tgtUrl.isNotEmpty()) {
                    toast("Atualização encontrada (v$tgtVc) — instalando…")
                    selfLatestVc = maxOf(selfLatestVc, tgtVc); selfUrl = tgtUrl
                    enqueue(AppEntry("Upgrade Lab", packageName, tgtUrl, "", ""))
                } else {
                    toast("Você já está na versão mais recente (v$own)")
                }
            }
        }.start()
    }

    /** Extrator de APK: lista os apps do carro e envia o APK escolhido (base + splits) ao painel (R2). */
    private fun showApkExtract() {
        toast("Listando apps…")
        Thread {
            val apps = try { ApkExtract.listApps(applicationContext) } catch (_: Throwable) { emptyList() }
            runOnUiThread {
                if (apps.isEmpty()) { toast("Nenhum app listável"); return@runOnUiThread }
                val labels = apps.map { "${it.label}  ·  ${it.pkg}  (${it.size / 1048576} MB${if (it.files.size > 1) ", ${it.files.size} apk" else ""})" }.toTypedArray()
                android.app.AlertDialog.Builder(this)
                    .setTitle("Extrair APK → painel (${apps.size})")
                    .setItems(labels) { _, which ->
                        val app = apps[which]
                        toast("Enviando ${app.label}…")
                        Thread {
                            val r = try { ApkExtract.upload(applicationContext, app) { txt -> runOnUiThread { toast(txt) } } } catch (t: Throwable) { "falhou: ${t.message}" }
                            runOnUiThread { android.app.AlertDialog.Builder(this).setTitle(app.label).setMessage(r + "\n\n(${app.pkg})").setPositiveButton("OK", null).show() }
                        }.start()
                    }
                    .setNegativeButton("Fechar", null)
                    .show()
            }
        }.start()
    }

    /** Testador de códigos de ADAS: com o app já projetado no cluster, toca cada um e vê qual esconde
     *  o ADAS (o gráfico de carro/faixa). Me diga qual funcionou que eu fixo na sequência. */
    private fun showAdasTestMenu() {
        // code → rótulo (do dicionário do clusterdebug)
        val candidates = listOf(
            13 to "13 · fechar Adas",
            58 to "58 · esconder navegação inteligente (SR)",
            33 to "33 · 3D ADAS auto-refresh OFF",
            55 to "55 · esconder faixa de pedestre",
            53 to "53 · alternar 2D ADAS",
            48 to "48 · ADAS debug OFF",
            46 to "46 · fechar resultado self-learning",
            32 to "32 · 3D ADAS auto-refresh ON",
            12 to "12 · RESTAURAR Adas (voltar)"
        )
        val labels = candidates.map { it.second }.toTypedArray()
        android.app.AlertDialog.Builder(this)
            .setTitle("Testar códigos ADAS (projete antes)")
            .setItems(labels) { _, which ->
                val code = candidates[which].first
                toast("Enviando código $code…")
                Thread { val ok = ClusterCast.sendCode(applicationContext, code); runOnUiThread { toast("Código $code " + if (ok) "enviado ✓ — veja o cluster" else "falhou") } }.start()
            }
            .setNegativeButton("Fechar", null)
            .show()
    }

    /** Menu escondido (5 toques na logo): ADB, diagnósticos e testes — fora da tela inicial. */
    /** Teste da vigia: segura a multimídia acordada por um tempo, pra ver se dá pra assistir com o carro desligado. */
    private fun showCarCtlTest() {
        val items = listOf(
            "🔒 Trancar" to "lock", "🔓 Destrancar" to "unlock", "💡 Piscar faróis" to "flash", "📣 Achar o carro (pisca + buzina)" to "find",
            "❄ Ar: ligar" to "ac_on", "❄ Ar: desligar" to "ac_off", "🌡 Temperatura 22 °C" to "temp 22", "🌡 Temperatura 18 °C" to "temp 18",
            "🌀 Ventilação 3" to "fan 3", "🌀 Ventilação 6" to "fan 6",
            "⬇ Abrir janelas" to "win 1 0", "⬆ Fechar janelas" to "win 2 0", "■ Parar janelas" to "win 3 0",
            "🛡 Sentinela BYD: ligar" to "sentry 1", "🛡 Sentinela BYD: desligar" to "sentry 0", "🔎 Diagnóstico (bateria / ACC)" to "diag", "⚡ Acordar módulo de energia (como o Electro)" to "wake",
            "ℹ Estado atual" to "state", "📋 Métodos do ar" to "methods ac", "📋 Métodos da carroceria" to "methods body", "📋 Métodos das janelas" to "methods window",
            "⌨ Comando livre…" to "")
        android.app.AlertDialog.Builder(this).setTitle("Controles do carro (teste)").setItems(items.map { it.first }.toTypedArray()) { _, w ->
            val run: (String) -> Unit = { args ->
                toast("Enviando…")
                Thread {
                    val r = AdbShell.carCtl(applicationContext, args)
                    runOnUiThread { android.app.AlertDialog.Builder(this).setTitle(items[w].first).setMessage((if (r.ok) "" else "✕ ") + r.output.ifBlank { r.reason } + "\n\nAconteceu algo no carro? Me mande um print desta tela.").setPositiveButton("OK", null).show() }
                }.start()
            }
            if (items[w].second.isNotEmpty()) run(items[w].second)
            else {
                val input = android.widget.EditText(this).apply { hint = "ex.: call ac setAcWindLevel 0 4" }
                android.app.AlertDialog.Builder(this).setTitle("Comando livre").setView(input).setPositiveButton("Enviar") { _, _ -> run(input.text.toString().replace(Regex("[^A-Za-z0-9_ .-]"), "")) }.setNegativeButton("Cancelar", null).show()
            }
        }.show()
    }

    private fun showVigiaTest() {
        val opts = arrayOf("▶ Iniciar vigia por 10 min", "▶ Iniciar vigia por 60 min", "ℹ Estado + bateria 12V", "■ Parar vigia", "🔐 Trava de ACC pelo próprio app (teste)")
        android.app.AlertDialog.Builder(this).setTitle("Vigia (teste)").setItems(opts) { _, w ->
            toast("Aguarde…")
            Thread {
                val ub = BydUnlock.apply(applicationContext)
                if (w == 4) { val r4 = BydUnlock.appAccLock(); runOnUiThread { android.app.AlertDialog.Builder(this).setTitle("Vigia (teste)").setMessage("$ub\n\n$r4\nBateria 12V: ${battery12v()}").setPositiveButton("OK", null).show() }; return@Thread }
                val g = AdbShell.run(applicationContext, CarCtl.PERMS.joinToString("; ") { "pm grant${AdbShell.userArg(applicationContext)} $packageName android.permission.$it 2>&1 | head -1" } + "; echo UBYD_OK", 20000)
                val r = when (w) {
                    0 -> AdbShell.startVigia(applicationContext, 10)
                    1 -> AdbShell.startVigia(applicationContext, 60)
                    2 -> AdbShell.vigiaStatus(applicationContext)
                    else -> AdbShell.stopVigia(applicationContext)
                }
                val txt = (if (w <= 1) (if (r.ok) "Vigia LIGADA ✓\n\nAgora desligue o carro, tranque e espere 2–3 min. Depois abra o app do cliente: o carro deve continuar \"Online agora\" e as câmeras devem abrir.\n\n" else "Vigia NÃO ligou ✕\n\n") else "") +
                    "Liberações BYD:\n$ub\n\nPermissões: ${g.output.replace("UBYD_OK", "").lines().filter { it.isNotBlank() }.take(3).joinToString(" / ").ifBlank { "ok" }}\nBateria 12V: ${battery12v()}\nTelemetria: ${try { Telemetry.read(applicationContext).toString() } catch (e: Exception) { e.message }}\n\n" + r.output.ifBlank { r.reason }
                runOnUiThread { android.app.AlertDialog.Builder(this).setTitle("Vigia (teste)").setMessage(txt).setPositiveButton("OK", null).show() }
            }.start()
        }.show()
    }

    /** Tenta ler a tensão da bateria de 12V pela API da BYD (igual o Overdrive). */
    private fun battery12v(): String {
        return try {
            val cls = Class.forName("android.hardware.bydauto.bodywork.BYDAutoBodyworkDevice")
            val dev = cls.getMethod("getInstance", android.content.Context::class.java).invoke(null, applicationContext)
            for (m in listOf("getBatteryVoltage", "getBatteryPowerVoltage")) {
                val v = try { cls.getMethod(m).invoke(dev) } catch (_: Throwable) { null }
                if (v != null) return "$v ($m)"
            }
            "não disponível"
        } catch (t: Throwable) { val c = t.cause ?: t; "não disponível (${c.javaClass.simpleName}: ${c.message})" }
    }

    private fun showHiddenToolsMenu() {
        val items = listOf(
            "🔐 SENHA PARA DIRIGIR: achar a função no carro (só leitura)" to {
                val opc = arrayOf("Procurar pelo nome (manda ao painel)", "Diferença 1: senha DESLIGADA — ler tudo", "Diferença 2: senha LIGADA — comparar e mandar ao painel")
                android.app.AlertDialog.Builder(this).setTitle("Senha para dirigir").setItems(opc) { _, w ->
                    val app = applicationContext
                    when (w) {
                        0 -> { toast("Procurando… leva até 2 min"); Thread {
                            val t = try { SenhaVarredura.porNome(app) } catch (e: Throwable) { "falhou: ${e.javaClass.simpleName} ${e.message}" }
                            GoogleScan.enviarEmPartes(app, "SENHA PARA DIRIGIR — POR NOME", t)
                            runOnUiThread { showDiagnostic(t, true) } }.start() }
                        1 -> { toast("Lendo tudo 2 vezes (senha desligada)… não mexa em nada"); Thread {
                            val a = SenhaVarredura.coletar(app); Thread.sleep(3000); val b = SenhaVarredura.coletar(app)
                            SenhaVarredura.leituraDesligada1 = a; SenhaVarredura.leituraDesligada2 = b
                            runOnUiThread { toast("Pronto (${a.size} sinais). Agora LIGUE a senha para dirigir na multimídia e rode a Diferença 2.") } }.start() }
                        else -> { toast("Lendo com a senha ligada…"); Thread {
                            val t = try { SenhaVarredura.comparar(SenhaVarredura.coletar(app)) } catch (e: Throwable) { "falhou: ${e.message}" }
                            GoogleScan.enviarEmPartes(app, "SENHA PARA DIRIGIR — DIFERENÇA", t)
                            runOnUiThread { showDiagnostic(t, true) } }.start() }
                    }
                }.show()
                Unit
            },
            "🔌 PORTA DE CARREGAMENTO: registrar tampa fechada/aberta do modelo" to {
                startActivity(android.content.Intent(this, TampaCalibActivity::class.java))
            },
            "🧪 DIAGNÓSTICO COMPLETO (testa tudo e manda ao painel)" to {
                android.app.AlertDialog.Builder(this)
                    .setTitle("Diagnóstico completo")
                    .setMessage("Vai testar tudo (plataforma, microfone, câmeras, ar, travas, localização, telemetria, cluster) e mandar o relatório inteiro para o painel adm.\n\nIsso ACIONA o ar e as travas no carro. Leva ~30s. Continuar?")
                    .setPositiveButton("Testar tudo") { _, _ ->
                        toast("Rodando diagnóstico completo…")
                        FullDiag.rodarEEnviar(applicationContext, true,
                            aoFim = { t -> runOnUiThread { toast("Enviado ao painel ✓"); showDiagnostic(t, true) } })
                    }
                    .setNeutralButton("Só ler (não aciona)") { _, _ ->
                        toast("Rodando diagnóstico completo (leitura)…")
                        FullDiag.rodarEEnviar(applicationContext, false,
                            aoFim = { t -> runOnUiThread { toast("Enviado ao painel ✓"); showDiagnostic(t, true) } })
                    }
                    .setNegativeButton("Cancelar", null).show()
                Unit
            },
            "🎙 Whisper — reconhecimento de voz (modelo / baixar)" to { abrirWhisper(); Unit },
            "🎥 SONDA DE GRAVAÇÃO (4 câmeras — rode com o carro em P)" to {
                android.app.AlertDialog.Builder(this)
                    .setTitle("Sonda de gravação")
                    .setMessage("Descobre quais codificadores de vídeo o carro tem e quantas câmeras abrem ao mesmo tempo (e o tamanho de cada uma), para eu montar a gravação das 4 câmeras. Abre e fecha as câmeras rapidinho, sem exibir nada.\n\nFaça com o carro parado, em P. Leva alguns segundos.")
                    .setPositiveButton("Rodar sonda") { _, _ ->
                        toast("Rodando sonda de gravação…")
                        Thread {
                            val t = try { LiveCam.probeGravacao(applicationContext) } catch (e: Throwable) { "erro na sonda: ${e.message}" }
                            try { CrashReport.teste(applicationContext, "Sonda de gravação (4 câmeras)", true, t) } catch (_: Throwable) {}
                            runOnUiThread { toast("Enviado ao painel ✓"); showDiagnostic(t, true) }
                        }.start()
                    }
                    .setNegativeButton("Cancelar", null).show()
                Unit
            },
            "🎬 GRAVAÇÃO (carro ligado) — iniciar / parar teste" to {
                val gravando = RecCam.isRunning()
                val root = RecCam.recRoot(applicationContext, "ligado")
                val mb = try { pastaMb(root) } catch (_: Throwable) { 0L }
                val gb = Store.recBudgetGb(applicationContext)
                val q = Store.recQuality(applicationContext).label
                val msg = if (gravando)
                    "Status: ${RecCam.resumo()}\n\nAs câmeras estão sendo gravadas num 2x2, em clipes de 5 min, no carro."
                else
                    "Qualidade: $q · teto ~$gb GB · já usados ~$mb MB\nPasta: ${root.absolutePath}\n\nInicia a gravação das câmeras (2x2, clipes de 5 min). Faça o teste com o carro em P. Ao encher o teto, apaga só o clipe mais antigo." +
                    (if (RecCam.lastError.isNotEmpty()) "\n\nÚltimo erro: ${RecCam.lastError}" else "")
                val b = android.app.AlertDialog.Builder(this).setTitle("Gravação das câmeras").setMessage(msg)
                if (gravando) b.setPositiveButton("Parar gravação") { _, _ -> RecordingService.desligar(applicationContext); toast("Parando gravação…") }
                else b.setPositiveButton("Iniciar gravação") { _, _ ->
                    RecordingService.ligar(applicationContext); toast("Iniciando gravação…")
                    window.decorView.postDelayed({
                        try { android.app.AlertDialog.Builder(this).setTitle("Gravação").setMessage(RecCam.resumo()).setPositiveButton("OK", null).show() } catch (_: Throwable) {}
                    }, 3500)
                }
                b.setNegativeButton("Fechar", null).show()
                Unit
            },
            "🚗 DIAGNÓSTICO COMPLETO — VERSÃO GOOGLE" to {
                android.app.AlertDialog.Builder(this)
                    .setTitle("Diagnóstico completo — versão Google")
                    .setMessage("Testa cada função pelo caminho que o app usa hoje (Device Owner, shell, travas, vidros, ar, telemetria, câmeras, microfone, localização, cluster, papel de parede, segundo plano) e manda tudo para a aba Diagnóstico do painel.\n\n\"Testar tudo\" ACIONA o carro: tranca e destranca, mexe um pouco no vidro do motorista (abre ~1 s e fecha) e liga/desliga o ar. Fique dentro do carro. Leva ~1 min.")
                    .setPositiveButton("Testar tudo") { _, _ ->
                        toast("Rodando diagnóstico Google…")
                        GoogleScan.rodarEEnviar(applicationContext, varredura = false, atuar = true,
                            aoFim = { t -> runOnUiThread { toast("Enviado ao painel ✓"); showDiagnostic(t, true) } })
                    }
                    .setNeutralButton("Só ler (não aciona)") { _, _ ->
                        toast("Rodando diagnóstico Google (leitura)…")
                        GoogleScan.rodarEEnviar(applicationContext, varredura = false, atuar = false,
                            aoFim = { t -> runOnUiThread { toast("Enviado ao painel ✓"); showDiagnostic(t, true) } })
                    }
                    .setNegativeButton("Cancelar", null).show()
                Unit
            },
            "🔎 VARREDURA COMPLETA DO VEÍCULO (acha o que funciona)" to {
                android.app.AlertDialog.Builder(this)
                    .setTitle("Varredura completa do veículo")
                    .setMessage("Para cada função (travas, vidros, ar, telemetria, câmeras, microfone, localização, Device Owner, papel de parede…) testa o caminho atual E procura no sistema do carro outros caminhos, testando um a um até achar o que o carro aceita. Também lista serviços, pacotes, permissões e classes da BYD. O relatório vai em partes para a aba Diagnóstico.\n\n\"Varrer e testar\" ACIONA o carro várias vezes (trava, vidro do motorista um pouco, ar) e sempre volta ao estado anterior. Fique dentro do carro, de preferência em céu aberto (teste de GPS). Leva 2–4 min.")
                    .setPositiveButton("Varrer e testar") { _, _ ->
                        toast("Varredura iniciada — aguarde 2–4 min…")
                        GoogleScan.rodarEEnviar(applicationContext, varredura = true, atuar = true,
                            aoFim = { t -> runOnUiThread { toast("Varredura enviada ao painel ✓"); showDiagnostic(t, true) } })
                    }
                    .setNeutralButton("Só varrer (não aciona)") { _, _ ->
                        toast("Varredura (leitura) iniciada…")
                        GoogleScan.rodarEEnviar(applicationContext, varredura = true, atuar = false,
                            aoFim = { t -> runOnUiThread { toast("Varredura enviada ao painel ✓"); showDiagnostic(t, true) } })
                    }
                    .setNegativeButton("Cancelar", null).show()
                Unit
            },
            "🚘 VARREDURA COMPLETA DENZA (ar, vidros, telemetria)" to {
                android.app.AlertDialog.Builder(this)
                    .setTitle("Varredura completa Denza")
                    .setMessage("Para o ar-condicionado, os vidros e a telemetria (bateria, odômetro, autonomia, saúde da bateria), testa o caminho do app e o do SHELL, o serviço novo de ar da BYD (com.byd.ac) e os provedores de dados do carro, e diz qual funcionou e o valor lido. O relatório vai em partes para a aba Diagnóstico.\n\n\"Varrer e testar\" ACIONA o carro: liga e desliga o ar (volta como estava) e mexe ~1 s no vidro do motorista. Fique dentro do carro. Leva 2–3 min.")
                    .setPositiveButton("Varrer e testar") { _, _ ->
                        toast("Varredura Denza iniciada — aguarde 2–3 min…")
                        DenzaScan.rodarEEnviar(applicationContext, atuar = true,
                            aoFim = { t -> runOnUiThread { toast("Varredura Denza enviada ao painel ✓"); showDiagnostic(t, true) } })
                    }
                    .setNeutralButton("Só ler (não aciona)") { _, _ ->
                        toast("Varredura Denza (leitura) iniciada…")
                        DenzaScan.rodarEEnviar(applicationContext, atuar = false,
                            aoFim = { t -> runOnUiThread { toast("Varredura Denza enviada ao painel ✓"); showDiagnostic(t, true) } })
                    }
                    .setNegativeButton("Cancelar", null).show()
                Unit
            },
            "🟠 VARREDURA CHERY / DesaySV (ar, travas, vidros, android.car, identidade)" to {
                android.app.AlertDialog.Builder(this)
                    .setTitle("Varredura Chery (DesaySV)")
                    .setMessage("Para os Chery/Jaecoo/Omoda (DesaySV, Android 11). Lê identidade, Device Owner, permissões de todos os apps (e tenta liberar), guardião, shell (ADB local), gravação de tela, telemetria pelo android.car E pelo barramento DesaySV (bateria, odômetro, autonomia, gasolina, portas, ar, trava, vidros), câmeras, cluster e papel de parede. O relatório vai em partes para a aba Diagnóstico.\n\nTambém varre todos os itens (até 511) e mostra o que MUDOU desde a última varredura: para achar a trava ou os vidros, rode \"Só ler\", tranque (ou abra um vidro) e rode de novo.\n\n\"Varrer e testar\" ACIONA o carro: liga/desliga o ar e, só com o carro parado em P, testa abrir/fechar os 4 vidros, um de cada vez, a cortina e o vidro do teto (termina com os dois fechados) e a temperatura e a velocidade do ar — sempre voltando ao estado anterior. Também tenta abrir as câmeras que o sistema esconde. Fique dentro do carro e olhe o teto e os vidros. Leva ~5 min.")
                    .setPositiveButton("Varrer e testar") { _, _ ->
                        toast("Varredura Chery (com teste) iniciada — aguarde 1–2 min…")
                        CheryScan.rodarEEnviar(applicationContext, atuar = true,
                            aoFim = { t -> runOnUiThread { toast("Varredura Chery enviada ao painel ✓"); showDiagnostic(t, true) } })
                    }
                    .setNeutralButton("Só ler") { _, _ ->
                        toast("Varredura Chery (leitura) iniciada — aguarde ~1 min…")
                        CheryScan.rodarEEnviar(applicationContext, atuar = false,
                            aoFim = { t -> runOnUiThread { toast("Varredura Chery enviada ao painel ✓"); showDiagnostic(t, true) } })
                    }
                    .setNegativeButton("Cancelar", null).show()
                Unit
            },
            "🚗 Diagnóstico Geely (android.car: áreas de ar/janela/porta/seta + câmera + varredura)" to {
                // v228: busca por valor — o técnico informa a % e o odômetro que aparecem no painel do carro
                // e o diagnóstico marca quais propriedades batem (é assim que se acha o ID certo).
                val campo = android.widget.EditText(this).apply { hint = "Ex.: 87 42765  (% da bateria e odômetro do painel)"; inputType = android.text.InputType.TYPE_CLASS_TEXT }
                android.app.AlertDialog.Builder(this).setTitle("Diagnóstico Geely")
                    .setMessage("Opcional: digite os números que o painel do carro mostra agora (bateria %, odômetro km…), separados por espaço.")
                    .setView(campo)
                    .setPositiveButton("Rodar") { _, _ ->
                val alvos = campo.text.toString().split(Regex("[^0-9.,]+")).mapNotNull { it.replace(',', '.').toDoubleOrNull() }
                toast("Diagnóstico Geely iniciado…")
                Thread {
                    val tudo = try { GeelyDiag.rodar(applicationContext, alvos) } catch (e: Throwable) { "Diagnóstico Geely falhou: ${e.message}" }
                    val t = tudo.substringBefore(GeelyDiag.LISTA_MARCA)
                    val lista = tudo.substringAfter(GeelyDiag.LISTA_MARCA, "")
                    val ok = try { CrashReport.sendLongo(applicationContext, "info", t, lista, "DIAGNÓSTICO GEELY · lista de propriedades") } catch (_: Throwable) { false }
                    runOnUiThread { toast(if (ok) "Enviado ao painel ✓ (aba Diagnóstico)" else "NÃO foi ao painel ✗ — mostrando aqui"); showDiagnostic(t, ok) }
                }.start() }
                    .setNegativeButton("Cancelar", null).show()
                Unit
            },
            "🖼 Testar papel de parede (prova + manda ao painel)" to {
                toast("Testando papel de parede…")
                Thread {
                    val t = try { Wallpaper.prova(applicationContext) } catch (e: Throwable) { "prova falhou: ${e.message}" }
                    try { CrashReport.send(applicationContext, "info", t) } catch (_: Throwable) {}
                    runOnUiThread { toast("Enviado ao painel ✓"); showDiagnostic(t, true) }
                }.start(); Unit
            },
            "🪟 Freeform NOVO (ActivityOptions + backdrop) — LIGAR/DESLIGAR" to {
                val novo = !Store.freeformNovo(this)
                Store.setFreeformNovo(this, novo)
                val msg = if (novo)
                    "Freeform NOVO LIGADO.\n\nAgora os apps da loja abrem em freeform pelo método do Taskbar/MestreBYD (ActivityOptions + backdrop + borda só em cima/embaixo). Abra um app para testar.\n\nSe algo der errado, clique de novo para voltar ao modo da v214."
                else
                    "Freeform NOVO DESLIGADO — voltou ao modo da v214 (conversão por am/resize)."
                android.app.AlertDialog.Builder(this).setTitle("Freeform novo").setMessage(msg).setPositiveButton("OK", null).show(); Unit
            },
            "🧭 Diagnóstico de navegação (voltar/início/recentes/fechar tudo) → painel" to {
                val svc = AutostartService.instance
                if (svc == null) { toast("Acessibilidade (guardião) não está ativa — ligue antes"); }
                else {
                    toast("Lendo os sinais de navegação…")
                    Thread {
                        val t = try { svc.dumpNavSignals() } catch (e: Throwable) { "falhou: ${e.message}" }
                        val ok = try { CrashReport.send(applicationContext, "info", t) } catch (_: Throwable) { false }
                        runOnUiThread { toast(if (ok) "Enviado ao painel ✓" else "NÃO foi ao painel ✗"); showDiagnostic(t, ok) }
                    }.start()
                }; Unit
            },
            "📷 Ver câmeras Geely (bdstar EVS: AVM/traseira/laterais)" to {
                if (!BdstarEvs.isAvailable())
                    toast("bdstar.render.engine indisponível neste carro — rode o Diagnóstico Geely")
                GeelyCamActivity.open(applicationContext, "avm", "avm"); Unit
            },
            "🚗 Desabilitar aviso de movimento (enable-uxr) — LIGAR/DESLIGAR" to {
                val off = !Store.uxrOff(this)
                Store.setUxrOff(this, off)
                toast(if (off) "Desabilitando aviso de movimento…" else "Reativando aviso de movimento…")
                Thread {
                    val r = try { Freeform.aplicarUxr(applicationContext) } catch (e: Throwable) { "erro: ${e.message}" }
                    val msg = (if (off) "Aviso de movimento DESLIGADO (enable-uxr false)." else "Aviso de movimento RELIGADO (enable-uxr true).") +
                        "\n\nResposta do carro:\n$r"
                    runOnUiThread { android.app.AlertDialog.Builder(this).setTitle("Aviso de movimento").setMessage(msg).setPositiveButton("OK", null).show() }
                }.start(); Unit
            },
            "♻ Reexibir TODOS os apps (recuperar ocultos)" to {
                toast("Reexibindo todos os apps ocultos…")
                Thread {
                    val r = try { ModoRevisao.reexibirTodos(applicationContext) } catch (e: Throwable) { "falhou: ${e.message}" }
                    runOnUiThread { android.app.AlertDialog.Builder(this).setTitle("Reexibir apps").setMessage(r).setPositiveButton("OK", null).show() }
                }.start(); Unit
            },
            "⬆ Procurar atualização do Upgrade Lab agora" to { checkUpdatesNow() },
            "📷 Teste de câmeras" to { startActivity(Intent(this, CameraTestActivity::class.java)); Unit },
            "📷 Diagnóstico de câmeras → painel" to {
                toast("Rodando diagnóstico de câmeras… ~1 min")
                Thread {
                    val t = try { CamDiag.rodar(applicationContext) } catch (e: Throwable) { "diagnóstico de câmera falhou: ${e.message}" }
                    try { CrashReport.send(applicationContext, "info", t) } catch (_: Throwable) {}
                    runOnUiThread { toast("Enviado ao painel ✓"); showDiagnostic(t, true) }
                }.start(); Unit
            },
            "🛡️ Diagnóstico do guardião → painel" to {
                toast("Rodando diagnóstico do guardião…")
                Thread {
                    val t = try { GuardDiag.rodar(applicationContext) } catch (e: Throwable) { "diagnóstico do guardião falhou: ${e.message}" }
                    try { CrashReport.send(applicationContext, "info", t) } catch (_: Throwable) {}
                    runOnUiThread { toast("Enviado ao painel ✓"); showDiagnostic(t, true) }
                }.start(); Unit
            },
            "📷 Tentar LIGAR câmera (pano/AVM) → painel" to {
                toast("Tentando ligar o pipeline da câmera…")
                Thread {
                    val t = try { CamDiag.tentarLigar(applicationContext) } catch (e: Throwable) { "falhou: ${e.message}" }
                    try { CrashReport.send(applicationContext, "info", t) } catch (_: Throwable) {}
                    runOnUiThread { toast("Enviado ao painel ✓"); showDiagnostic(t, true) }
                }.start(); Unit
            },
            "🛡 Vigia (teste): manter acordada com o carro desligado" to { showVigiaTest() },
            "🎛 Controles do carro (teste): trancar, ar, janelas" to { showCarCtlTest() },
            ("🗣 Hey Up sempre ligado: " + (if (com.euler.catalog.assistant.HeyUp.habilitado(this)) "DESLIGAR" else "LIGAR")) to {
                val novo = !com.euler.catalog.assistant.HeyUp.habilitado(this)
                com.euler.catalog.assistant.HeyUp.setHabilitado(applicationContext, novo)
                toast(if (novo) "Hey Up sempre ligado ✓ — diga \"Hey Up\"" else "Hey Up sempre ligado desligado")
                Unit
            },
            "🎤 Teste de microfone (SEM câmera)" to {
                toast("Testando o microfone… fale perto do microfone do teto")
                Thread { val r = AudioMic.probe(applicationContext); runOnUiThread { android.app.AlertDialog.Builder(this).setTitle("Microfone sem câmera").setMessage(r).setPositiveButton("OK", null).show() } }.start()
            },
            "🛡 Ativar guardião pela tela de acessibilidade" to { abrirTelaAcessibilidade() },
            "📷 Geely: destravar as câmeras (reinicia o motor de câmeras do carro)" to {
                // v229: o mesmo que o DualDashcam faz quando a imagem trava — sem reiniciar a central.
                toast("Reiniciando as câmeras…")
                Thread { val r = try { AdbShell.run(applicationContext, "stop evsengine; sleep 1; start evsengine; echo UBYD_OK", 20000).output } catch (e: Throwable) { "erro ${e.message}" }
                    runOnUiThread { toast(if (r.contains("UBYD_OK")) "Câmeras reiniciadas ✓" else "Não consegui reiniciar: $r") } }.start(); Unit
            },
            "📜 Registro do vigia (o que aconteceu ao desligar)" to {
                toast("Aguarde…")
                Thread {
                    val g = try { AdbShell.guardLog(applicationContext) } catch (e: Exception) { e.message ?: "" }
                    runOnUiThread {
                        android.app.AlertDialog.Builder(this).setTitle("Registro do vigia").setMessage(VLog.read(this) + "\n\n— Guardião (shell) —\n" + g)
                            .setPositiveButton("OK", null).setNeutralButton("Limpar") { _, _ -> VLog.clear(this); toast("Registro limpo") }.show()
                    }
                }.start()
            },
            "ADAS: testar códigos p/ esconder (Shark)" to { showAdasTestMenu() },
            "Liberar ADB (menu de depuração BYD)" to { openBydDevTools() },
            "📲 Modo Técnico (mandar apps pelo celular)" to { startActivity(Intent(this, TecActivity::class.java)); Unit },
            "Início automático (religar / diagnóstico)" to { showAutostart() },
            "Diagnóstico do cluster" to {
                toast("Rodando diagnóstico…")
                Thread { val t = ClusterCast.diagnose(applicationContext); runOnUiThread { showDiagnostic(t) } }.start(); Unit
            },
            "Reativação completa do cluster" to {
                toast("Tentando reativar o cluster (~1 min)…")
                Thread { val t = ClusterCast.deepReactivate(applicationContext); runOnUiThread { showDiagnostic("Reativação completa do cluster\n\n$t") } }.start(); Unit
            },
            (if (ClusterCast.halfScreen) "Modo cluster: meia-tela (17) → trocar p/ tela cheia" else "Modo cluster: tela cheia (16) → trocar p/ meia-tela") to {
                ClusterCast.halfScreen = !ClusterCast.halfScreen
                toast(if (ClusterCast.halfScreen) "Meia-tela (17) — projete de novo" else "Tela cheia (16) — projete de novo"); Unit
            },
            "Tela limpa (esconder dock) · teste" to {
                PipActivity.open(this); toast("Abrindo tela limpa… espere ~3s. Feche o X pra voltar o dock."); Unit
            },
            "📦 Extrair qualquer APK → painel" to { showApkExtract(); Unit },
            "Extrair APK do launcher" to {
                toast("Extraindo…")
                Thread { val r = AdbShell.extractLauncher(applicationContext); runOnUiThread { showDiagnostic("Extração do APK do launcher\n\n" + r.output.ifBlank { r.reason.ifBlank { "sem saída" } }) } }.start(); Unit
            },
            "Extrair APKs do cluster" to {
                toast("Extraindo…")
                Thread { val r = AdbShell.extractClusterApks(applicationContext); runOnUiThread { showDiagnostic("Extração dos APKs do cluster\n\n" + r.output.ifBlank { r.reason.ifBlank { "sem saída" } }) } }.start(); Unit
            },
            "📤 Extrair APK da galeria / papel de parede" to {
                toast("Procurando e extraindo…")
                Thread {
                    val pkgs = LinkedHashSet<String>()
                    val its = listOf(
                        Intent(Intent.ACTION_ATTACH_DATA).apply { type = "image/jpeg" },
                        Intent("android.intent.action.SET_WALLPAPER"),
                        Intent(Intent.ACTION_VIEW).apply { type = "image/jpeg" }
                    )
                    for (it in its) try { packageManager.queryIntentActivities(it, 0).forEach { ri -> pkgs.add(ri.activityInfo.packageName) } } catch (_: Throwable) {}
                    val r = AdbShell.extractByPackages(applicationContext, pkgs.toList())
                    runOnUiThread { showDiagnostic("Extração (galeria / papel de parede)\nPacotes: ${pkgs.joinToString(", ")}\n\n" + r.output.ifBlank { r.reason.ifBlank { "sem saída" } }) }
                }.start(); Unit
            },
            "📤 Extrair APK (digitar pacote)" to {
                val input = EditText(this); input.hint = "ex.: com.byd.mediacenter"
                android.app.AlertDialog.Builder(this).setTitle("Extrair APK por pacote").setView(input)
                    .setPositiveButton("Extrair") { _, _ ->
                        val pkg = input.text.toString().trim()
                        if (pkg.isNotEmpty()) { toast("Extraindo $pkg…"); Thread { val r = AdbShell.extractByPackages(applicationContext, listOf(pkg)); runOnUiThread { showDiagnostic("Extração de $pkg\n\n" + r.output.ifBlank { r.reason.ifBlank { "sem saída" } }) } }.start() }
                    }.setNegativeButton("Cancelar", null).show()
                Unit
            }
        )
        val labels = items.map { it.first }.toTypedArray()
        android.app.AlertDialog.Builder(this)
            .setTitle("Ferramentas (escondido)")
            .setItems(labels) { _, which -> items[which].second.invoke() }
            .setNegativeButton("Fechar", null)
            .show()
    }

    private fun openBydDevTools() {
        val pkg = "com.byd.byddevelopmenttools"
        for (cls in listOf("$pkg.MainActivity", "$pkg.VerificationActivity")) {
            try {
                startActivity(Intent().apply {
                    component = ComponentName(pkg, cls)
                    putExtra("Development.verify.requestCode", 1)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                })
                return
            } catch (e: Exception) {}
        }
        // Fallback: opções de desenvolvedor padrão do Android.
        try {
            startActivity(Intent(android.provider.Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            toast("Ative a Depuração USB nesta tela.")
            return
        } catch (e: Exception) {}
        toast("Não foi possível abrir a tela de ADB neste veículo.")
    }

    // ---------- Onboarding (primeiro uso) ----------
    private fun showOnboarding() {
        container.removeAllViews(); modelCards.clear(); modelPhotoBoxes.clear(); modelNames.clear(); modelChecks.clear(); selectedModel = null
        container.addView(headerView("Bem-vindo"))
        container.addView(tv("Informe o modelo do seu veículo", 17f, TEXT, true).apply { setPadding(0, dp(10), 0, dp(4)) })
        container.addView(tv("Deslize para o lado e toque no modelo.", 12.5f, MUTED).apply { setPadding(0, 0, 0, dp(14)) })

        val sc = HorizontalScrollView(this); sc.isHorizontalScrollBarEnabled = false
        val row = LinearLayout(this); row.orientation = LinearLayout.HORIZONTAL
        for (m in MODELS) row.addView(modelCard(m.name, m.avail))
        sc.addView(row); container.addView(sc)

        val cont = Button(this); cont.text = "Continuar"; styleBtn(cont, ACCENT, 0xFF04201D.toInt()); cont.isEnabled = false; cont.alpha = 0.45f
        val clp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT); clp.topMargin = dp(22); cont.layoutParams = clp
        cont.setOnClickListener { selectedModel?.let { showNameStep(it) } }
        continueBtn = cont; container.addView(cont)
    }

    private fun modelCard(name: String, avail: Boolean): LinearLayout {
        // v234: card com foto do modelo em cima, nome + ✓ e a marca embaixo.
        val card = LinearLayout(this); card.orientation = LinearLayout.VERTICAL
        val lp = LinearLayout.LayoutParams(dp(180), LinearLayout.LayoutParams.WRAP_CONTENT); lp.rightMargin = dp(12); card.layoutParams = lp
        card.background = rounded(SURFACE, 16, 1, BORDER); card.clipToOutline = true
        val box = android.widget.FrameLayout(this)
        box.layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(100))
        box.background = fotoFundo(0xFF1B2426.toInt())
        val foto = fotoModelo(name)
        if (foto != 0) box.addView(android.widget.ImageView(this).apply {
            setImageResource(foto); scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
            setPadding(dp(6), dp(6), dp(6), dp(4))
            layoutParams = android.widget.FrameLayout.LayoutParams(android.widget.FrameLayout.LayoutParams.MATCH_PARENT, android.widget.FrameLayout.LayoutParams.MATCH_PARENT)
        })
        card.addView(box)
        val linha = LinearLayout(this); linha.orientation = LinearLayout.HORIZONTAL; linha.gravity = Gravity.CENTER_VERTICAL
        linha.setPadding(dp(12), dp(10), dp(12), 0)
        val nome = tv(name, 15f, if (avail) TEXT else MUTED, true)
        nome.layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        val ck = tv("✓", 16f, ACCENT, true); ck.visibility = View.INVISIBLE
        linha.addView(nome); linha.addView(ck); card.addView(linha)
        val grupo = MODELS.firstOrNull { it.name == name }?.grupo ?: ""
        val (marca, cor, fundo) = when {
            !avail -> Triple("Em breve", 0xFFF09595.toInt(), 0xFF3A1A1A.toInt())
            grupo == "geely" -> Triple("Geely", 0xFF9FC4FF.toInt(), 0xFF17263F.toInt())
            grupo == "chery" -> Triple("Chery", 0xFFF0B27A.toInt(), 0xFF3A2A1A.toInt())
            else -> Triple("BYD", 0xFF7FE3CC.toInt(), 0xFF0F3A33.toInt())
        }
        val tag = tv(marca, 12f, cor).apply { background = rounded(fundo, 6, 0, 0); setPadding(dp(8), dp(1), dp(8), dp(1)) }
        val tlp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        tlp.setMargins(dp(12), dp(6), dp(12), dp(12)); tag.layoutParams = tlp; card.addView(tag)
        if (avail) {
            card.setOnClickListener { selectModel(name) }
            modelCards.add(card to name); modelPhotoBoxes[name] = box; modelNames[name] = nome; modelChecks[name] = ck
        } else card.alpha = 0.45f
        return card
    }

    private fun selectModel(name: String) {
        selectedModel = name
        for ((v, n) in modelCards) {
            val on = n == name
            v.background = if (on) rounded(0xFF16302B.toInt(), 16, 2, ACCENT) else rounded(SURFACE, 16, 1, BORDER)
            modelPhotoBoxes[n]?.background = fotoFundo(if (on) 0xFF1E3A35.toInt() else 0xFF1B2426.toInt())
            modelChecks[n]?.visibility = if (on) View.VISIBLE else View.INVISIBLE
        }
        continueBtn?.isEnabled = true; continueBtn?.alpha = 1f
    }

    private fun showNameStep(model: String) {
        container.removeAllViews()
        container.addView(headerView("Bem-vindo"))
        container.addView(tv("Modelo selecionado", 12f, MUTED).apply { setPadding(0, dp(8), 0, dp(2)) })
        container.addView(tv(model, 16f, ACCENT, true).apply { setPadding(0, 0, 0, dp(18)) })
        container.addView(tv("Digite o seu primeiro nome", 15f, TEXT, true))
        val et = EditText(this); et.hint = "Seu primeiro nome"; et.setHintTextColor(MUTED); et.setTextColor(TEXT)
        et.background = rounded(SURFACE, 10, 1, BORDER); et.setPadding(dp(12), dp(12), dp(12), dp(12)); et.setSingleLine()
        val elp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT); elp.topMargin = dp(8); et.layoutParams = elp
        container.addView(et)
        val send = Button(this); send.text = "Enviar solicitação"; styleBtn(send, ACCENT, 0xFF04201D.toInt())
        val slp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT); slp.topMargin = dp(18); send.layoutParams = slp
        send.setOnClickListener {
            val nm = et.text.toString().trim()
            if (nm.isEmpty()) { toast("Digite seu primeiro nome"); return@setOnClickListener }
            val m = MODELS.firstOrNull { it.name == model }
            Store.saveOnboarding(this, model, nm, m?.grupo ?: "byd_simples", m?.ask ?: false)
            checkGate(true); startPolling()
        }
        container.addView(send)
        val back = Button(this); back.text = "Voltar"; styleBtn(back, SURFACE2, MUTED); back.background = rounded(SURFACE2, 9, 1, BORDER); back.setTextColor(MUTED)
        val blp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT); blp.topMargin = dp(10); back.layoutParams = blp
        back.setOnClickListener { showOnboarding() }
        container.addView(back)
    }

    // ---------- Catálogo (ATIVO) ----------
    // ====================== VÍNCULO DE CELULARES (nasce no carro) ======================
    private val vincPoller = Handler(Looper.getMainLooper())
    private var vincActive = false
    private var vincCode = ""
    private var vincCodeView: TextView? = null
    private var vincCodeSub: TextView? = null
    private var vincMonBtn: Button? = null
    private var vincCtlBtn: Button? = null
    private var vincDevBox: LinearLayout? = null
    private fun enc(s: String) = try { java.net.URLEncoder.encode(s, "UTF-8") } catch (e: Exception) { s }
    private val vincPollRun = object : Runnable {
        override fun run() { if (!vincActive) return; atualizarDispositivos(); vincPoller.postDelayed(this, 4000) }
    }
    private fun pararVinc() { vincActive = false; vincPoller.removeCallbacks(vincPollRun) }

    /** Após ativar: decide entre o convite de vínculo e a loja (só convida uma vez). */
    private fun enterActive() {
        if (Store.vinculoAsked(this)) { showCatalog(); return }
        container.removeAllViews(); container.addView(headerView("Loja do veículo"))
        container.addView(tv("Carregando…", 14f, MUTED).apply { setPadding(0, dp(12), 0, 0) })
        Thread {
            val linked = try {
                val r = Store.httpGet(Store.SERVER + "/api/car-devices?id=" + enc(Store.carId(this)) + "&secret=" + enc(Store.carSecret(this)))
                val arr = JSONObject(r ?: "{}").optJSONArray("clients"); (arr?.length() ?: 0) > 0
            } catch (e: Exception) { null }
            runOnUiThread {
                when (linked) {
                    false -> showVinculoPrompt()
                    true -> { Store.setVinculoAsked(applicationContext, true); showCatalog() }
                    else -> showCatalog()
                }
            }
        }.start()
    }

    /** Convite mostrado uma vez após a ativação. */
    private fun showVinculoPrompt() {
        pararVinc(); container.removeAllViews()
        container.addView(headerView("Loja do veículo"))
        val card = LinearLayout(this); card.orientation = LinearLayout.VERTICAL; card.gravity = Gravity.CENTER_HORIZONTAL
        card.background = rounded(SURFACE, 16, 1, BORDER); card.setPadding(dp(24), dp(30), dp(24), dp(30))
        val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT); lp.topMargin = dp(24); card.layoutParams = lp
        card.addView(tv("Este carro ainda não está vinculado a nenhum celular", 19f, TEXT, true).apply { gravity = Gravity.CENTER })
        card.addView(tv("Vincule o seu para controlar ar, travas e câmeras, e acompanhar a localização e os percursos à distância.", 13.5f, MUTED).apply { gravity = Gravity.CENTER; setPadding(0, dp(10), 0, dp(26)) })
        val sim = Button(this); sim.text = "Sim, vincular meu celular"; styleBtn(sim, ACCENT, 0xFF04201D.toInt())
        sim.layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        sim.setOnClickListener { Store.setVinculoAsked(this, true); showVinculo() }
        card.addView(sim)
        val nao = Button(this); nao.text = "Agora não"; styleBtn(nao, SURFACE2, TEXT)
        nao.background = rounded(SURFACE2, 9, 1, BORDER); nao.setTextColor(TEXT)
        val nlp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT); nlp.topMargin = dp(10); nao.layoutParams = nlp
        nao.setOnClickListener { Store.setVinculoAsked(this, true); showCatalog() }
        card.addView(nao)
        container.addView(card)
    }

    /**
     * v177: tela "Dispositivos e vínculo" repaginada (cara Upgrade Lab), em grade 2×2 na central:
     * vincular celular · suporte remoto (código de sessão) · permissões do app do celular · celulares vinculados.
     */
    private val AMBER = 0xFFE9B949.toInt()
    private var rmCodeBox: LinearLayout? = null
    private var rmTimer: Runnable? = null

    private fun cartao(titulo: String, icone: String, corIcone: Int): LinearLayout {
        val c = LinearLayout(this); c.orientation = LinearLayout.VERTICAL
        c.background = rounded(SURFACE, 16, 1, BORDER); c.setPadding(dp(18), dp(16), dp(18), dp(16))
        val h = LinearLayout(this); h.orientation = LinearLayout.HORIZONTAL; h.gravity = Gravity.CENTER_VERTICAL
        h.addView(tv(icone, 16f, corIcone).apply {
            gravity = Gravity.CENTER; background = rounded(SURFACE2, 10); layoutParams = LinearLayout.LayoutParams(dp(34), dp(34)).apply { marginEnd = dp(10) } })
        h.addView(tv(titulo, 15f, TEXT, true))
        c.addView(h)
        return c
    }

    private fun linhaDupla(a: View, b: View, topo: Int): LinearLayout {
        val r = LinearLayout(this); r.orientation = LinearLayout.HORIZONTAL
        r.layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = topo }
        r.addView(a, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f).apply { marginEnd = dp(7) })
        r.addView(b, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f).apply { marginStart = dp(7) })
        return r
    }

    private fun showVinculo() {
        vincActive = true
        container.removeAllViews()
        val back = Button(this); back.text = "‹ Loja"; styleBtn(back, SURFACE2, TEXT)
        back.background = rounded(SURFACE2, 99, 1, BORDER); back.setTextColor(TEXT); back.textSize = 12f
        back.setOnClickListener { showCatalog() }
        container.addView(headerView("Dispositivos e vínculo", back))

        // 1) Vincular celular
        val codeCard = cartao("Vincular celular", "📱", ACCENT)
        vincCodeView = tv("····", 32f, ACCENT, true).apply { gravity = Gravity.CENTER; setTypeface(Typeface.MONOSPACE, Typeface.BOLD); letterSpacing = 0.15f; setPadding(0, dp(12), 0, 0) }
        codeCard.addView(vincCodeView)
        vincCodeSub = tv("gerando…", 11.5f, MUTED).apply { gravity = Gravity.CENTER; setPadding(0, dp(4), 0, dp(6)) }
        codeCard.addView(vincCodeSub)
        codeCard.addView(tv("Digite no app Upgrade Lab do celular para vincular.", 12f, MUTED).apply { gravity = Gravity.CENTER; setPadding(0, 0, 0, dp(12)) })
        val novo = Button(this); novo.text = "Gerar novo código"; styleBtn(novo, SURFACE2, TEXT)
        novo.background = rounded(SURFACE2, 10, 1, BORDER); novo.setTextColor(TEXT)
        novo.setOnClickListener { gerarCodigo() }
        codeCard.addView(novo)

        // 2) Suporte remoto
        val rmCard = cartao("Suporte remoto", "🎧", AMBER)
        rmCard.addView(tv("Gere um código de sessão para a Upgrade Lab acessar a central e te ajudar à distância. Ele vale para uma sessão e expira assim que ela acabar.", 12.5f, MUTED).apply { setPadding(0, dp(10), 0, dp(12)) })
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        rmCodeBox = box
        rmCard.addView(box)
        rmMostrarBotao()

        container.addView(linhaDupla(codeCard, rmCard, 0))

        // 3) Permissões do app do celular
        val permCard = cartao("Permissões do app do celular", "🛡", ACCENT)
        vincMonBtn = toggleRow(permCard, "📍  Monitoramento", "localização e câmeras ao vivo") { setMonitor("on", !it) }
        vincCtlBtn = toggleRow(permCard, "🎛  Controles do veículo", "ar, temperatura, travas e vidros") { setMonitor("ctl", !it) }

        // 4) Celulares vinculados
        val devCard = cartao("Celulares vinculados", "👥", ACCENT)
        (devCard.getChildAt(0) as LinearLayout).addView(tv("● ao vivo", 11f, GREEN).apply {
            gravity = Gravity.END; layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f) })
        vincDevBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, dp(6), 0, 0) }
        devCard.addView(vincDevBox)

        container.addView(linhaDupla(permCard, devCard, dp(14)))

        gerarCodigo(); atualizarDispositivos()
        vincPoller.removeCallbacks(vincPollRun); vincPoller.postDelayed(vincPollRun, 4000)
    }

    // ---- suporte remoto (código de sessão gerado na central) ----
    private fun rmMostrarBotao() {
        val box = rmCodeBox ?: return; box.removeAllViews()
        rmTimer?.let { vincPoller.removeCallbacks(it) }; rmTimer = null
        val b = Button(this); b.text = "Gerar código de sessão"; styleBtn(b, ACCENT, 0xFF04201D.toInt())
        b.background = rounded(ACCENT, 10); b.setTextColor(0xFF04201D.toInt())
        b.setOnClickListener {
            android.app.AlertDialog.Builder(this)
                .setTitle("📲 Acesso remoto")
                .setMessage("Permite que a equipe Upgrade Lab veja a tela da central e toque nela à distância, para dar suporte sem precisar ir até você.\n\nAo continuar, aparece um código de uso único. Passe esse código para a Upgrade Lab: ele vale só para uma sessão e expira assim que ela acabar. Antes de começar, a central pergunta se você permite.")
                .setPositiveButton("Continuar") { _, _ -> rmGerar() }
                .setNegativeButton("Sair", null).show()
        }
        box.addView(b)
    }

    private fun rmGerar() {
        val box = rmCodeBox ?: return; box.removeAllViews()
        box.addView(tv("Gerando código…", 12.5f, MUTED).apply { gravity = Gravity.CENTER })
        Thread {
            val r = try { Store.httpPostJson(Store.SERVER + "/api/car-remote-code", "{\"id\":\"${Store.carId(this)}\",\"secret\":\"${Store.carSecret(this)}\"}") } catch (e: Exception) { null }
            val o = try { JSONObject(r ?: "{}") } catch (e: Exception) { JSONObject() }
            val code = o.optString("code", ""); val ttl = o.optInt("ttl", 600)
            runOnUiThread {
                if (!vincActive) return@runOnUiThread
                val bx = rmCodeBox ?: return@runOnUiThread; bx.removeAllViews()
                if (code.length != 6) { bx.addView(tv("Não consegui gerar o código. Verifique a internet.", 12.5f, RED)); val t = Button(this); t.text = "Tentar de novo"; styleBtn(t, SURFACE2, TEXT); t.setOnClickListener { rmGerar() }; bx.addView(t); return@runOnUiThread }
                bx.addView(tv("Informe este código à Upgrade Lab", 12f, MUTED).apply { gravity = Gravity.CENTER })
                bx.addView(tv(code.substring(0, 3) + " " + code.substring(3), 32f, AMBER, true).apply { gravity = Gravity.CENTER; setTypeface(Typeface.MONOSPACE, Typeface.BOLD); letterSpacing = 0.12f; setPadding(0, dp(4), 0, dp(2)) })
                val exp = tv("", 11.5f, MUTED).apply { gravity = Gravity.CENTER; setPadding(0, 0, 0, dp(8)) }
                bx.addView(exp)
                val c = Button(this); c.text = "Cancelar código"; styleBtn(c, SURFACE2, TEXT); c.background = rounded(SURFACE2, 10, 1, BORDER); c.setTextColor(TEXT)
                c.setOnClickListener {
                    Thread { try { Store.httpPostJson(Store.SERVER + "/api/car-remote-cancel", "{\"id\":\"${Store.carId(this)}\",\"secret\":\"${Store.carSecret(this)}\"}") } catch (_: Exception) {} }.start()
                    rmMostrarBotao()
                }
                bx.addView(c)
                val fim = System.currentTimeMillis() + ttl * 1000L
                val tick = object : Runnable { override fun run() {
                    if (!vincActive) return
                    val s = ((fim - System.currentTimeMillis()) / 1000).toInt()
                    if (s <= 0) { rmMostrarBotao(); return }
                    exp.text = "Vale para uma sessão · expira em ${s / 60}:${"%02d".format(s % 60)} se não for usado"
                    vincPoller.postDelayed(this, 1000)
                } }
                rmTimer = tick; tick.run()
            }
        }.start()
    }

    /** Linha com chave (pílula ligada/desligada). onToggle recebe o estado ATUAL e deve inverter. */
    private fun toggleRow(parent: LinearLayout, titulo: String, desc: String, onToggle: (Boolean) -> Unit): Button {
        val row = LinearLayout(this); row.orientation = LinearLayout.HORIZONTAL; row.gravity = Gravity.CENTER_VERTICAL; row.setPadding(0, dp(12), 0, dp(6))
        val col = LinearLayout(this); col.orientation = LinearLayout.VERTICAL; col.layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        col.addView(tv(titulo, 13.5f, TEXT, true)); col.addView(tv(desc, 11.5f, MUTED))
        row.addView(col)
        val b = Button(this); b.text = "○"; styleBtn(b, SURFACE2, MUTED); b.minWidth = dp(92); b.minimumWidth = dp(92)
        b.setOnClickListener { onToggle(b.tag == true) }
        row.addView(b)
        parent.addView(row)
        return b
    }
    private fun atualizarToggle(b: Button?, on: Boolean) {
        b ?: return; b.tag = on
        b.text = if (on) "Ligado  ●" else "○  Desligado"
        b.background = rounded(if (on) ACCENT else SURFACE2, 99, if (on) 0 else 1, BORDER); b.setTextColor(if (on) 0xFF04201D.toInt() else MUTED)
    }

    private fun gerarCodigo() {
        vincCodeView?.text = "····"; vincCodeSub?.text = "gerando…"
        Thread {
            val r = try { Store.httpPostJson(Store.SERVER + "/api/car-pair-code", "{\"id\":\"${Store.carId(this)}\",\"secret\":\"${Store.carSecret(this)}\"}") } catch (e: Exception) { null }
            val code = try { JSONObject(r ?: "{}").optString("code", "") } catch (e: Exception) { "" }
            runOnUiThread {
                if (!vincActive) return@runOnUiThread
                if (code.isNotEmpty()) { vincCode = code; vincCodeView?.text = code; vincCodeSub?.text = "vale por 10 min · uso único" }
                else { vincCodeView?.text = "erro"; vincCodeSub?.text = "não consegui gerar — toque em gerar novo" }
            }
        }.start()
    }

    private fun atualizarDispositivos() {
        Thread {
            val r = try { Store.httpGet(Store.SERVER + "/api/car-devices?id=" + enc(Store.carId(this)) + "&secret=" + enc(Store.carSecret(this))) } catch (e: Exception) { null }
            val o = try { JSONObject(r ?: "{}") } catch (e: Exception) { JSONObject() }
            val on = o.optBoolean("on", false); val ctl = o.optBoolean("ctl", false)
            val arr = o.optJSONArray("clients"); val list = ArrayList<String>()
            if (arr != null) for (i in 0 until arr.length()) list.add(arr.optString(i))
            runOnUiThread {
                if (!vincActive) return@runOnUiThread
                atualizarToggle(vincMonBtn, on); atualizarToggle(vincCtlBtn, ctl)
                renderDispositivos(list)
            }
        }.start()
    }

    private fun renderDispositivos(list: List<String>) {
        val box = vincDevBox ?: return; box.removeAllViews()
        if (list.isEmpty()) { box.addView(tv("Nenhum celular vinculado ainda. Informe o código acima no app do celular.", 12.5f, MUTED).apply { setPadding(0, dp(6), 0, dp(2)) }); return }
        for (u in list) {
            val row = LinearLayout(this); row.orientation = LinearLayout.HORIZONTAL; row.gravity = Gravity.CENTER_VERTICAL; row.setPadding(0, dp(9), 0, dp(9))
            val ini = u.filter { it.isLetterOrDigit() }.take(2).uppercase().ifEmpty { "?" }
            row.addView(tv(ini, 12f, ACCENT, true).apply { gravity = Gravity.CENTER; background = rounded(0xFF103A36.toInt(), 99)
                layoutParams = LinearLayout.LayoutParams(dp(34), dp(34)).apply { marginEnd = dp(10) } })
            val col = LinearLayout(this); col.orientation = LinearLayout.VERTICAL; col.layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            col.addView(tv(u, 13.5f, TEXT).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END })
            col.addView(tv("vinculado", 11f, MUTED))
            row.addView(col)
            val del = Button(this); del.text = "🗑 Excluir"; styleBtn(del, SURFACE2, RED); del.background = rounded(SURFACE2, 8, 1, 0xFF5A2330.toInt()); del.setTextColor(RED); del.textSize = 12f
            del.setOnClickListener { confirmarExcluir(u) }
            row.addView(del)
            box.addView(row)
        }
    }

    private fun confirmarExcluir(u: String) {
        android.app.AlertDialog.Builder(this)
            .setTitle("Excluir dispositivo")
            .setMessage("Remover \"$u\" deste veículo? Ele perde o acesso ao monitoramento e aos controles.")
            .setPositiveButton("Excluir") { _, _ ->
                Thread {
                    try { Store.httpPostJson(Store.SERVER + "/api/car-device-remove", "{\"id\":\"${Store.carId(this)}\",\"secret\":\"${Store.carSecret(this)}\",\"user\":${JSONObject.quote(u)}}") } catch (e: Exception) {}
                    runOnUiThread { if (vincActive) atualizarDispositivos() }
                }.start()
            }
            .setNegativeButton("Cancelar", null).show()
    }

    private fun setMonitor(key: String, value: Boolean) {
        Thread {
            try { Store.httpPostJson(Store.SERVER + "/api/car-monitor", "{\"id\":\"${Store.carId(this)}\",\"secret\":\"${Store.carSecret(this)}\",\"$key\":$value}") } catch (e: Exception) {}
            runOnUiThread { if (vincActive) atualizarDispositivos() }
        }.start()
    }

    private fun showCatalog() {
        pararVinc()
        container.removeAllViews()
        container.addView(headerView("Loja do veículo"))
        container.addView(tv("Carregando apps…", 14f, MUTED).apply { setPadding(0, dp(12), 0, 0) })
        Thread {
            val entries = try { parseCatalog(Store.catalogJson() ?: "") } catch (e: Exception) { null }
            val sv = Store.selfVersion()
            runOnUiThread {
                selfLatestVc = sv.first; selfUrl = sv.second; renderCatalog(entries)
                // Versão nova do Upgrade Lab: com Device Owner, atualiza sozinho assim que a loja abre.
                if (!selfAutoTried && selfLatestVc > ownVersionCode() && selfUrl.isNotEmpty() && dpm.isDeviceOwnerApp(packageName)) {
                    selfAutoTried = true
                    enqueue(AppEntry("Upgrade Lab", packageName, selfUrl, "", ""))
                }
            }
        }.start()
    }

    private fun renderCatalog(entries: List<AppEntry>?) {
        container.removeAllViews(); statusViews.clear(); buttonViews.clear(); uninstallViews.clear(); entriesByPkg.clear()
        val devBtn = Button(this); devBtn.text = "Dispositivos"; styleBtn(devBtn, SURFACE2, ACCENT)
        devBtn.background = rounded(SURFACE2, 99, 1, ACCENT); devBtn.setTextColor(ACCENT); devBtn.textSize = 12f
        devBtn.setOnClickListener { showVinculo() }
        container.addView(headerView("Loja do veículo", devBtn))
        container.addView(selfCard())
        if (entries == null) {
            container.addView(tv("Não consegui carregar a lista. Verifique a internet.", 14f, MUTED).apply { setPadding(0, dp(10), 0, dp(12)) })
            val b = Button(this); b.text = "Tentar de novo"; styleBtn(b, ACCENT, 0xFF04201D.toInt()); b.setOnClickListener { showCatalog() }; container.addView(b); return
        }
        if (entries.isEmpty()) { container.addView(tv("Catálogo vazio.", 14f, MUTED)); return }
        // Se o GTA já está instalado e o FIFA 26 não, o FIFA 26 fica bloqueado neste carro.
        if (isInstalled(PKG_GTA) && !isInstalled(PKG_FIFA)) Store.setFifaBlocked(this, true)

        val visible = entries.filter { (it.grupos.isEmpty() || it.grupos.contains(currentGrupo)) && planRank(it.plano) <= planRank(currentPlan) }
        container.addView(tv("${grupoLabel(currentGrupo)} · Plano ${planLabel(currentPlan)} · ${visible.size} ${if (visible.size == 1) "app" else "apps"}", 12f, ACCENT, true).apply { setPadding(0, dp(2), 0, dp(10)) })
        if (visible.isEmpty()) container.addView(tv("Nenhum app liberado para este plano ainda.", 14f, MUTED).apply { setPadding(0, dp(6), 0, dp(6)) })

        val all = Button(this); all.text = "Instalar todos os que faltam"; styleBtn(all, SURFACE2, TEXT)
        all.background = rounded(SURFACE2, 10, 1, BORDER); all.setTextColor(TEXT)
        val alp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT); alp.topMargin = dp(4); all.layoutParams = alp
        all.setOnClickListener {
            // v241: o "Instalar todos" também liga o guardião (acessibilidade) — antes só a ativação/boot ligavam
            val app = applicationContext
            Thread { try { val g = LiberarTudo.ligarGuardiao(app); VLog.add(app, "instalar todos → $g") } catch (_: Throwable) {} }.start()
            askInstallSource(visible)
        }
        container.addView(all)

        // v241: em TODOS os carros — libera tudo que o app precisa (usuários 0 e 10), conforme o grupo.
        run {
            val lib = Button(this); lib.text = "✓ Liberar todas as permissões para este aplicativo"; styleBtn(lib, SURFACE2, TEXT)
            lib.background = rounded(SURFACE2, 10, 1, BORDER); lib.setTextColor(TEXT)
            val liblp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT); liblp.topMargin = dp(8); lib.layoutParams = liblp
            lib.setOnClickListener {
                toast("Liberando todas as permissões… (até 1 minuto)")
                lib.isEnabled = false
                Thread {
                    val r = try { LiberarTudo.rodar(applicationContext) } catch (t: Throwable) { "Erro: ${t.message}" }
                    runOnUiThread { lib.isEnabled = true; if (!isFinishing && !isDestroyed) showDiagnostic(r, jaEnviado = true) }
                }.start()
            }
            container.addView(lib)
            // v241: limpar dados de apps desinstalados (todos os usuários)
            val lz = Button(this); lz.text = "🧹 Limpar dados de apps desinstalados"; styleBtn(lz, SURFACE2, TEXT)
            lz.background = rounded(SURFACE2, 10, 1, BORDER); lz.setTextColor(TEXT)
            val lzlp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT); lzlp.topMargin = dp(8); lz.layoutParams = lzlp
            lz.setOnClickListener {
                toast("Procurando restos de apps desinstalados…")
                lz.isEnabled = false
                Thread {
                    val r = try { Limpeza.orfaos(applicationContext) } catch (t: Throwable) { "Erro: ${t.message}" }
                    runOnUiThread { lz.isEnabled = true; if (!isFinishing && !isDestroyed) showDiagnostic(r, jaEnviado = true) }
                }.start()
            }
            container.addView(lz)
        }

        // Projeção no cluster (opcional, via ADB). Abre a tela de configuração.
        // Nos Geely (ECARX) o cluster não é acessível — esconde o botão.
        if (!Store.isGeely(this)) {
            val cl = Button(this); cl.text = "⤢ Projeção no cluster"; styleBtn(cl, SURFACE2, TEXT)
            cl.background = rounded(SURFACE2, 10, 1, BORDER); cl.setTextColor(TEXT)
            val clp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT); clp.topMargin = dp(8); cl.layoutParams = clp
            cl.setOnClickListener { showClusterSettings() }
            container.addView(cl)
        }

        // Esconder/mostrar barras (superior e inferior) da multimídia — modo imersivo, via ADB.
        val barsHidden = Store.barsHidden(this)
        val bars = Button(this); bars.text = if (barsHidden) "☰ Mostrar barras" else "⊠ Esconder barras"; styleBtn(bars, SURFACE2, TEXT)
        bars.background = rounded(SURFACE2, 10, 1, BORDER); bars.setTextColor(TEXT)
        val barlp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT); barlp.topMargin = dp(8); bars.layoutParams = barlp
        bars.setOnClickListener {
            val hide = !Store.barsHidden(this)
            toast(if (hide) "Escondendo barras…" else "Mostrando barras…")
            Thread {
                val r = if (hide) AdbShell.hideBars(applicationContext) else AdbShell.showBars(applicationContext)
                if (r.ok) Store.setBarsHidden(applicationContext, hide)
                runOnUiThread {
                    toast(if (r.ok) (if (hide) "Barras escondidas (arraste da borda pra ver)" else "Barras restauradas") else "Falha: ${r.reason}")
                    showCatalog()
                }
            }.start()
        }
        container.addView(bars)

        // Funções extras do carro (botões flutuantes, janela acompanha a porta, câmera na seta…)
        val cfg = Button(this); cfg.text = if (Store.isGeely(this)) "⚙ Funções extras Geely" else "⚙ Configurações do carro"; styleBtn(cfg, SURFACE2, TEXT)
        cfg.background = rounded(SURFACE2, 10, 1, BORDER); cfg.setTextColor(TEXT)
        val cfglp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT); cfglp.topMargin = dp(8); cfg.layoutParams = cfglp
        cfg.setOnClickListener { showCarSettings() }
        container.addView(cfg)

        for (e in visible) container.addView(appCard(e))

        if (dpm.isDeviceOwnerApp(packageName)) {
            val rm = Button(this); rm.text = "Aplicativo bloqueado para desinstalação"; styleBtn(rm, SURFACE2, MUTED)
            rm.background = rounded(SURFACE2, 9, 1, BORDER); rm.setTextColor(MUTED)
            val rlp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT); rlp.topMargin = dp(30); rm.layoutParams = rlp
            rm.setOnClickListener { requestRemoval() }
            container.addView(rm)
        }
    }

    private fun requestRemoval() {
        Thread {
            val allowed = Store.requestRemoval(this)
            runOnUiThread {
                if (allowed) {
                    try { dpm.clearDeviceOwnerApp(packageName); toast("Bloqueio removido. O app já pode ser desinstalado."); checkGate() }
                    catch (e: Exception) { toast("Não foi possível remover agora: ${e.message}") }
                } else {
                    android.app.AlertDialog.Builder(this)
                        .setTitle("Aplicativo bloqueado")
                        .setMessage("Este aplicativo não pode ser desinstalado da multimídia. Para desinstalá-lo, solicite à Upgrade Lab a retirada do bloqueio.")
                        .setPositiveButton("Entendi", null)
                        .show()
                }
            }
        }.start()
    }

    private fun appCard(e: AppEntry): LinearLayout {
        // Cartão externo (vertical): linha do app + tutorial que abre ao tocar no nome.
        val outer = LinearLayout(this); outer.orientation = LinearLayout.VERTICAL
        outer.background = rounded(SURFACE, 14, 1, BORDER); outer.setPadding(dp(14), dp(12), dp(14), dp(12))
        val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT); lp.topMargin = dp(10); outer.layoutParams = lp
        val card = LinearLayout(this); card.orientation = LinearLayout.HORIZONTAL; card.gravity = Gravity.CENTER_VERTICAL

        val icon = ImageView(this); icon.layoutParams = LinearLayout.LayoutParams(dp(48), dp(48))
        icon.background = rounded(SURFACE2, 12, 1, BORDER); icon.setPadding(dp(8), dp(8), dp(8), dp(8)); setIcon(icon, e)

        val info = LinearLayout(this); info.orientation = LinearLayout.VERTICAL
        val ilp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f); ilp.leftMargin = dp(12); ilp.rightMargin = dp(10); info.layoutParams = ilp
        info.addView(tv(e.name, 14.5f, TEXT, true))
        if (e.desc.isNotEmpty()) info.addView(tv(e.desc, 12f, MUTED).apply { setPadding(0, dp(3), 0, 0) })
        var tutView: TextView? = null
        if (e.tutorial.isNotEmpty()) {
            val hint = tv("Toque no nome para ver como instalar ▾", 11.5f, ACCENT, true).apply { setPadding(0, dp(4), 0, 0) }
            info.addView(hint)
            val t = tv(e.tutorial, 13f, TEXT).apply {
                setLineSpacing(dp(3).toFloat(), 1f); visibility = View.GONE
                background = rounded(SURFACE2, 10, 1, BORDER); setPadding(dp(12), dp(10), dp(12), dp(10))
                val tlp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT); tlp.topMargin = dp(10); layoutParams = tlp
            }
            tutView = t
            info.setOnClickListener {
                val open = t.visibility != View.VISIBLE
                t.visibility = if (open) View.VISIBLE else View.GONE
                hint.text = if (open) "Ocultar instruções ▴" else "Toque no nome para ver como instalar ▾"
            }
        }
        val inst = isInstalled(e.pkg)
        val upd = inst && updateAvailable(e)
        val st = tv(if (upd) "Atualização disponível" else stateText(e, inst), 11f, if (upd) ACCENT else if (inst) GREEN else MUTED).apply { setPadding(0, dp(4), 0, 0) }
        statusViews[e.pkg] = st
        info.addView(st)

        val btn = Button(this); btn.text = if (upd) "Atualizar" else if (inst) "Reinstalar" else "Instalar"
        if (upd) styleBtn(btn, ACCENT, 0xFF04201D.toInt())
        else { styleBtn(btn, if (inst) SURFACE2 else ACCENT, if (inst) TEXT else 0xFF04201D.toInt()); if (inst) btn.background = rounded(SURFACE2, 9, 1, BORDER) }
        btn.setOnClickListener { onAppButton(e) }
        buttonViews[e.pkg] = btn
        entriesByPkg[e.pkg] = e
        // FIFA 26 bloqueado (GTA instalado antes): botão "Indisponível".
        if (e.pkg == PKG_FIFA && Store.fifaBlocked(this) && !inst) {
            btn.text = "Indisponível"; styleBtn(btn, SURFACE, MUTED); btn.background = rounded(SURFACE, 9, 1, BORDER); btn.alpha = 0.6f
            st.text = "Indisponível neste carro"; st.setTextColor(MUTED)
        }

        // Coluna de botões: Instalar/Reinstalar + Desinstalar (só aparece se o app estiver instalado).
        val col = LinearLayout(this); col.orientation = LinearLayout.VERTICAL; col.gravity = Gravity.CENTER_HORIZONTAL
        val un = Button(this); un.text = "Desinstalar"; styleBtn(un, SURFACE, RED); un.background = rounded(SURFACE, 9, 1, RED)
        val ulp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT); ulp.topMargin = dp(6); un.layoutParams = ulp
        un.visibility = if (inst && e.lockUrl.isEmpty()) View.VISIBLE else View.GONE
        un.setOnClickListener { confirmUninstall(e) }
        uninstallViews[e.pkg] = un
        btn.layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        col.addView(btn); col.addView(un)

        card.addView(icon); card.addView(info); card.addView(col)
        if (e.lockUrl.isNotEmpty()) checkInstallerState(e)
        outer.addView(card); tutView?.let { outer.addView(it) }
        return outer
    }

    private fun setIcon(iv: ImageView, e: AppEntry) {
        if (isInstalled(e.pkg)) { try { iv.setImageDrawable(packageManager.getApplicationIcon(e.pkg)); iv.setPadding(dp(4), dp(4), dp(4), dp(4)); return } catch (ex: Exception) {} }
        iv.setImageResource(R.drawable.ic_app)
        val url = e.icon
        if (url.isNotEmpty()) {
            iconCache[url]?.let { iv.setImageBitmap(it); iv.setPadding(dp(4), dp(4), dp(4), dp(4)); return }
            Thread {
                try {
                    val b = downloadBytes(url)
                    if (b != null) { val bmp = BitmapFactory.decodeByteArray(b, 0, b.size)
                        if (bmp != null) { iconCache[url] = bmp; runOnUiThread { iv.setImageBitmap(bmp); iv.setPadding(dp(4), dp(4), dp(4), dp(4)) } } }
                } catch (ex: Exception) {}
            }.start()
        }
    }

    private fun isInstalled(pkg: String): Boolean = try { packageManager.getPackageInfo(pkg, 0); true } catch (e: Exception) { false }

    /** App do catálogo instalado cujo build no catálogo é maior que o já instalado (mesma regra do auto-update). */
    private fun updateAvailable(e: AppEntry): Boolean {
        if (e.pkg == packageName || e.lockUrl.isNotEmpty()) return false
        if (!isInstalled(e.pkg)) return false
        val stored = Store.getBuild(this, e.pkg)
        return stored > 0 && e.build > stored
    }

    /** Rede atual é limitada (dados móveis / hotspot)? Mesma medida usada no auto-update (só roda sozinho no Wi-Fi). */
    private fun onMobileData(): Boolean = try {
        (getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager).isActiveNetworkMetered
    } catch (e: Exception) { false }

    /** Bytes de uma pasta (recursivo). */
    private fun pastaBytes(f: java.io.File): Long {
        var s = 0L
        f.listFiles()?.forEach { s += if (it.isDirectory) pastaBytes(it) else it.length() }
        return s
    }
    /** Tamanho de uma pasta em MB. */
    private fun pastaMb(f: java.io.File): Long = pastaBytes(f) / (1024 * 1024)

    /** Aviso antes de atualizar gastando dados móveis do carro. */
    private fun avisoDadosMoveis(e: AppEntry) {
        android.app.AlertDialog.Builder(this)
            .setTitle("Você está usando dados móveis")
            .setMessage("Atualizar o ${e.name} agora vai usar a internet dos dados móveis do carro. Tem certeza que deseja atualizar?")
            .setPositiveButton("Atualizar assim mesmo") { _, _ -> enqueue(e) }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun planRank(p: String): Int = when (p.lowercase()) { "premium" -> 3; "intermediario", "intermediário" -> 2; else -> 1 }
    private fun planLabel(p: String): String = when (p.lowercase()) { "premium" -> "Premium"; "intermediario", "intermediário" -> "Intermediário"; else -> "Básico" }
    private fun grupoLabel(g: String): String = when (g.lowercase()) { "byd_google" -> "BYD · Google"; "chery" -> "Chery"; "geely" -> "Geely"; else -> "BYD · Simples" }

    private fun parseCatalog(json: String): List<AppEntry> {
        val arr = JSONObject(json).optJSONArray("apps") ?: return emptyList()
        val out = ArrayList<AppEntry>()
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            val n = o.optString("name").trim(); val p = o.optString("package").trim(); val u = Store.urlDe(o)   // v229: variante Android 9
            if (n.isNotEmpty() && p.isNotEmpty() && u.isNotEmpty()) {
                val g = ArrayList<String>()
                o.optJSONArray("grupos")?.let { for (k in 0 until it.length()) { val v = it.optString(k).trim().lowercase(); if (v.isNotEmpty()) g.add(v) } }
                out.add(AppEntry(n, p, u, o.optString("icon").trim(), o.optString("desc").trim(), o.optString("plano", "basico").trim().ifEmpty { "basico" }, g, Store.buildDe(o),
                    Extras.parse(o), o.optString("tutorial").trim(), o.optString("lock_url").trim(), o.optLong("tamanho", 0L)))
            }
        }
        return out
    }

    // ---------- auto-atualização do próprio app ----------
    private fun ownVersionCode(): Int = try {
        val pi = packageManager.getPackageInfo(packageName, 0)
        if (Build.VERSION.SDK_INT >= 28) pi.longVersionCode.toInt() else @Suppress("DEPRECATION") pi.versionCode
    } catch (e: Exception) { 0 }

    private fun selfCard(): LinearLayout {
        val updatable = selfLatestVc > ownVersionCode() && selfUrl.isNotEmpty()
        val card = LinearLayout(this); card.orientation = LinearLayout.HORIZONTAL; card.gravity = Gravity.CENTER_VERTICAL
        card.background = rounded(SURFACE, 14, if (updatable) 2 else 1, if (updatable) ACCENT else BORDER); card.setPadding(dp(14), dp(12), dp(14), dp(12))
        val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT); lp.topMargin = dp(4); lp.bottomMargin = dp(6); card.layoutParams = lp
        val icon = ImageView(this); icon.layoutParams = LinearLayout.LayoutParams(dp(48), dp(48))
        icon.background = rounded(0xFFFFFFFF.toInt(), 12); icon.setPadding(dp(6), dp(6), dp(6), dp(6)); icon.setImageResource(R.mipmap.ic_launcher)
        val info = LinearLayout(this); info.orientation = LinearLayout.VERTICAL
        val ilp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f); ilp.leftMargin = dp(12); ilp.rightMargin = dp(10); info.layoutParams = ilp
        info.addView(tv("Upgrade Lab", 14.5f, TEXT, true))
        info.addView(tv("Aplicativo da loja", 12f, MUTED).apply { setPadding(0, dp(3), 0, 0) })
        val st = tv(if (updatable) "Atualização disponível" else "Instalado · atualizado", 11f, if (updatable) ACCENT else GREEN).apply { setPadding(0, dp(4), 0, 0) }
        statusViews[packageName] = st; info.addView(st)
        card.addView(icon); card.addView(info)
        if (updatable) {
            val btn = Button(this); btn.text = "Atualizar"; styleBtn(btn, ACCENT, 0xFF04201D.toInt())
            btn.setOnClickListener { enqueue(AppEntry("Upgrade Lab", packageName, selfUrl, "", "")) }
            card.addView(btn)
        }
        return card
    }

    // ---------- fila de download/instalação (um por vez) ----------
    /** Modo Técnico (v188): pergunta de onde instalar — Loja (internet) ou Celular do técnico (rede local). */
    private fun askInstallSource(entries: List<AppEntry>) {
        val faltam = entries.count { !isInstalled(it.pkg) || lockedInstaller.contains(it.pkg) }
        if (faltam == 0) { toast("Nada faltando pra instalar."); return }
        val opts = arrayOf("Loja (internet)", "Celular do técnico (rede local)")
        android.app.AlertDialog.Builder(this)
            .setTitle("Instalar $faltam app(s) — de onde?")
            .setItems(opts) { _, which ->
                if (which == 1) {
                    TecMode.setSessionSource(applicationContext, true)
                    val ip = TecMode.resolvedIp(applicationContext)
                    if (ip == null) {
                        TecMode.setSessionSource(applicationContext, false)
                        toast("Celular do técnico não encontrado. Conecte o carro no hotspot do celular.")
                        return@setItems
                    }
                    toast("Baixando pela rede local ($ip)…")
                } else {
                    TecMode.setSessionSource(applicationContext, false)
                }
                enqueueAll(entries)
            }
            .setNegativeButton("Cancelar", null).show()
    }

    private fun enqueueAll(entries: List<AppEntry>) {
        // "Instalar todos" não baixa apps grandes (>500 MB) — esses são instalados manualmente, um a um.
        val LIMITE_AUTO = 500_000_000L
        val faltantes = entries.filter { !isInstalled(it.pkg) || lockedInstaller.contains(it.pkg) }
        val grandes = faltantes.filter { it.size > LIMITE_AUTO }
        // Garante o FIFA 26 antes do GTA na fila (evita o bug de gráficos) e não interrompe o "Instalar todos" com aviso.
        faltantes.filter { it.size <= LIMITE_AUTO }
            .sortedBy { when (it.pkg) { PKG_FIFA -> 0; PKG_GTA -> 2; else -> 1 } }
            .forEach { enqueue(it, true) }
        if (grandes.isNotEmpty())
            toast("${grandes.size} app(s) grande(s) (>500 MB) ficam de fora — instale manualmente: ${grandes.joinToString(", ") { it.name }}")
    }

    /** Instalador do Android: mostra "Liberado" (Unlock instalado) ou "Travado" (instalador da BYD). */
    private fun checkInstallerState(e: AppEntry) {
        setStatus(e.pkg, "Verificando…", MUTED)
        Thread {
            val unlocked = Store.installerUnlocked(applicationContext, Store.InstallerSwap(e.pkg, e.url, e.lockUrl))
            runOnUiThread {
                when (unlocked) {
                    true -> { lockedInstaller.remove(e.pkg); setStatus(e.pkg, "Liberado", GREEN) }
                    false -> { lockedInstaller.add(e.pkg); setStatus(e.pkg, "Travado · toque em Instalar para liberar", MUTED)
                        buttonViews[e.pkg]?.let { b -> b.text = "Instalar"; styleBtn(b, ACCENT, 0xFF04201D.toInt()) } }
                    null -> setStatus(e.pkg, "Instalado", GREEN)
                }
            }
        }.start()
    }

    // Trava específica: instalar o GTA antes do FIFA 26 faz o FIFA abrir com gráficos ruins ("FIFA 14").
    private val PKG_FIFA = "com.ea.gp.fifaworld"
    private val PKG_GTA = "com.rockstargames.gtasa"
    /** FIFA 26 já instalado, instalando agora ou na fila à frente? */
    private fun fifaPronto(): Boolean =
        isInstalled(PKG_FIFA) || current?.pkg == PKG_FIFA || installQueue.any { it.pkg == PKG_FIFA }

    private fun avisoGtaFifa(e: AppEntry) {
        val temFifaNoCatalogo = entriesByPkg.containsKey(PKG_FIFA)
        val b = android.app.AlertDialog.Builder(this)
            .setTitle("Instale o FIFA 26 primeiro")
            .setMessage("Atenção: instalar o GTA antes do FIFA 26 faz o FIFA 26 abrir com gráficos ruins (parece um FIFA 14). O certo é instalar o FIFA 26 primeiro.\n\nComo deseja continuar?")
        if (temFifaNoCatalogo) b.setPositiveButton("Instalar o FIFA 26 primeiro") { _, _ ->
            entriesByPkg[PKG_FIFA]?.let { enqueue(it, true) }; enqueue(e, true)
        }
        b.setNegativeButton("Continuar assim mesmo") { _, _ -> enqueue(e, true) }
        b.setNeutralButton("Cancelar", null)
        b.show()
    }

    private fun enqueue(e: AppEntry, ignorarAviso: Boolean = false) {
        // Aviso só no GTA e só quando o FIFA 26 ainda não veio antes.
        if (!ignorarAviso && e.pkg == PKG_GTA && !fifaPronto()) { avisoGtaFifa(e); return }
        if (current?.pkg == e.pkg || installQueue.any { it.pkg == e.pkg }) return
        if (Extras.needsStoragePermission(e.extras) && !hasStorage()) {
            // Android 10: precisa de acesso ao armazenamento para gravar em Android/obb e Android/data.
            try { dpm.setPermissionGrantState(admin, packageName, android.Manifest.permission.WRITE_EXTERNAL_STORAGE, DevicePolicyManager.PERMISSION_GRANT_STATE_GRANTED) } catch (_: Exception) {}
            if (!hasStorage()) { permWaiting = e; requestPermissions(arrayOf(android.Manifest.permission.WRITE_EXTERNAL_STORAGE, android.Manifest.permission.READ_EXTERNAL_STORAGE), 77); return }
        }
        installQueue.addLast(e); setStatus(e.pkg, "Na fila…", MUTED); btnToCancel(e.pkg)
        if (!installing) processNext()
    }

    /** Cancela o download em andamento (deste app) ou tira o app da fila. */
    private fun cancelInstall(e: AppEntry) {
        when {
            current?.pkg == e.pkg -> { cancelPkg = e.pkg; setStatus(e.pkg, "Cancelando…", MUTED) }
            installQueue.any { it.pkg == e.pkg } -> {
                installQueue.removeAll { it.pkg == e.pkg }
                setStatus(e.pkg, stateText(e, isInstalled(e.pkg)), MUTED); btnToDefault(e.pkg)
            }
        }
    }

    /** Botão vira "Cancelar" (download/fila em andamento). */
    private fun btnToCancel(pkg: String) = buttonViews[pkg]?.let { b ->
        b.text = "Cancelar"; styleBtn(b, SURFACE, RED); b.background = rounded(SURFACE, 9, 1, RED); b.alpha = 1f
    }

    /** Botão volta ao normal (Instalar/Reinstalar), respeitando a trava do FIFA 26. */
    private fun btnToDefault(pkg: String) {
        if (pkg == PKG_FIFA && Store.fifaBlocked(this) && !isInstalled(pkg)) { aplicaTravaFifa(); return }
        val upd = entriesByPkg[pkg]?.let { updateAvailable(it) } == true
        buttonViews[pkg]?.let { b ->
            val inst = isInstalled(pkg); b.alpha = 1f
            when {
                upd -> { b.text = "Atualizar"; styleBtn(b, ACCENT, 0xFF04201D.toInt()) }
                inst -> { b.text = "Reinstalar"; styleBtn(b, SURFACE2, TEXT); b.background = rounded(SURFACE2, 9, 1, BORDER) }
                else -> { b.text = "Instalar"; styleBtn(b, ACCENT, 0xFF04201D.toInt()) }
            }
        }
        if (upd) setStatus(pkg, "Atualização disponível", ACCENT)
    }

    private fun setStatus(pkg: String, text: String, color: Int) {
        statusViews[pkg]?.let { it.text = text; it.setTextColor(color) }
    }

    /** Marca como instalado em tempo real: status verde + botão vira "Reinstalar". */
    /** "Disponível · ~1,3 GB" / "Instalado · ~1,3 GB" (tamanho aproximado: APK + extras). */
    private fun stateText(e: AppEntry?, inst: Boolean): String {
        val base = if (inst) "Instalado" else "Disponível"
        return if (e != null && e.size > 0) "$base · ~${Extras.sizeText(e.size)}" else base
    }

    private fun markInstalled(pkg: String) {
        setStatus(pkg, if (entriesByPkg[pkg]?.lockUrl.isNullOrEmpty()) stateText(entriesByPkg[pkg], true) else "Liberado", GREEN)
        buttonViews[pkg]?.let { b -> b.text = "Reinstalar"; styleBtn(b, SURFACE2, TEXT); b.background = rounded(SURFACE2, 9, 1, BORDER); b.alpha = 1f }
        if (entriesByPkg[pkg]?.lockUrl.isNullOrEmpty()) uninstallViews[pkg]?.visibility = View.VISIBLE else lockedInstaller.remove(pkg)
        // Registra o build do catálogo agora instalado, para o botão sair de "Atualizar" e o auto-update não repetir.
        entriesByPkg[pkg]?.let { Store.setBuild(this, pkg, it.build) }
        // GTA instalado sem o FIFA 26 antes: trava o FIFA 26 neste carro.
        if (pkg == PKG_GTA && !isInstalled(PKG_FIFA)) { Store.setFifaBlocked(this, true); aplicaTravaFifa() }
    }

    /** Reflete a trava do FIFA 26 no botão, se o card estiver na tela. */
    private fun aplicaTravaFifa() {
        if (Store.fifaBlocked(this) && !isInstalled(PKG_FIFA)) buttonViews[PKG_FIFA]?.let { b ->
            b.text = "Indisponível"; styleBtn(b, SURFACE, MUTED); b.background = rounded(SURFACE, 9, 1, BORDER); b.alpha = 0.6f
            setStatus(PKG_FIFA, "Indisponível neste carro", MUTED)
        }
    }

    private fun onAppButton(e: AppEntry) {
        if (e.pkg == PKG_FIFA && Store.fifaBlocked(this) && !isInstalled(PKG_FIFA)) { avisoFifaBloqueado(); return }
        if (current?.pkg == e.pkg || installQueue.any { it.pkg == e.pkg }) { cancelInstall(e); return }
        if (updateAvailable(e) && onMobileData()) { avisoDadosMoveis(e); return }
        enqueue(e)
    }

    private fun avisoFifaBloqueado() {
        android.app.AlertDialog.Builder(this)
            .setTitle("FIFA 26 indisponível")
            .setMessage("O FIFA 26 é incompatível com o GTA. Antes era oferecida a opção de instalar o FIFA 26 primeiro e depois o GTA, para os dois funcionarem. Como o GTA foi instalado primeiro, não é mais possível baixar o FIFA 26.\n\nQualquer dúvida, entre em contato com a Upgrade Lab.")
            .setPositiveButton("Entendi", null)
            .show()
    }

    private fun processNext() {
        val e = installQueue.removeFirstOrNull()
        if (e == null) { installing = false; current = null; try { TecMode.setSessionSource(applicationContext, false) } catch (_: Throwable) {}; return }
        installing = true; current = e
        setStatus(e.pkg, "Baixando…  0%", MUTED)
        Thread {
            // 1) Arquivos extras (ex.: discos) — vão para Download/<pasta>/ antes do APK.
            val steps = e.extras.size + 1
            val manuals = ArrayList<String>()
            for ((idx, ex) in e.extras.withIndex()) {
                if (cancelPkg == e.pkg) { finishCancel(e); return@Thread }
                val tag = "(${idx + 1}/$steps)"
                runOnUiThread { setStatus(e.pkg, "$tag Baixando ${ex.nome}…", MUTED) }
                val res = try { Extras.fetch(applicationContext, ex, e.pkg, { cancelPkg == e.pkg }) { txt -> runOnUiThread { setStatus(e.pkg, "$tag $txt", MUTED) } } }
                          catch (x: Exception) { Extras.Result(false) }
                if (cancelPkg == e.pkg) { finishCancel(e); return@Thread }
                if (!res.ok) { val why = res.erro?.let { ": $it" } ?: ""
                    runOnUiThread { setStatus(e.pkg, "Falha em ${ex.nome}$why", RED); btnToDefault(e.pkg); current = null; processNext() }; return@Thread }
                res.manual?.let { if (!manuals.contains(it)) manuals.add(it) }
            }
            if (manuals.isNotEmpty()) pendingManual[e.pkg] = manuals.joinToString("\n\n— — —\n\n")
            // 2) APK
            val pre = if (steps > 1) "($steps/$steps) " else ""
            val dl = File(cacheDir, e.pkg + ".dl")
            val ok = try { download(e.url, dl, { cancelPkg == e.pkg }) { pct, bytes -> runOnUiThread {
                setStatus(e.pkg, if (pct >= 0) "Baixando ${pre}APK…  $pct%" else "Baixando ${pre}APK…  ${bytes / 1_000_000} MB", MUTED)
            } } } catch (ex: Exception) { false }
            if (cancelPkg == e.pkg) { finishCancel(e); return@Thread }
            if (!ok || dl.length() == 0L) { runOnUiThread { setStatus(e.pkg, "Falha no download", RED); btnToDefault(e.pkg); current = null; processNext() }; return@Thread }
            val splits = try { extractSplits(dl, e.pkg) } catch (ex: Exception) { null }
            if (splits != null) try { dl.delete() } catch (_: Exception) {}  // .dl já extraído, libera espaço
            runOnUiThread { setStatus(e.pkg, "Instalando…", ACCENT) }
            // A cópia dos bytes para a sessão roda AQUI, na thread de fundo — não trava a tela.
            try {
                when {
                    splits == null -> installSession(listOf(dl))
                    splits.isEmpty() -> { runOnUiThread { setStatus(e.pkg, "Pacote inválido", RED); cleanTemps(); current = null; processNext() }; return@Thread }
                    else -> installSession(splits)
                }
            } catch (ex: Exception) {
                runOnUiThread { setStatus(e.pkg, "Falha: ${ex.message}", RED); cleanTemps(); current = null; processNext() }
            }
        }.start()
    }

    /** Encerra um download cancelado: limpa o .dl, reseta o botão e segue a fila. */
    private fun finishCancel(e: AppEntry) {
        try { File(cacheDir, e.pkg + ".dl").delete() } catch (_: Exception) {}
        try { cleanTemps() } catch (_: Exception) {}
        cancelPkg = null; current = null
        runOnUiThread { setStatus(e.pkg, stateText(e, isInstalled(e.pkg)), MUTED); btnToDefault(e.pkg) }
        processNext()
    }

    // Modo Técnico (v187): tenta baixar do celular do técnico (rewrite) e cai no R2 se não achar.
    private fun download(urlStr: String, dest: File, cancel: () -> Boolean = { false }, onProgress: (Int, Long) -> Unit): Boolean {
        val primary = TecMode.rewrite(urlStr)
        if (primary == urlStr) return try { downloadRaw(urlStr, dest, cancel, onProgress) } catch (_: Exception) { false }
        // v227: celular do técnico sem resposta (exceção/timeout) não pode travar — cai no servidor.
        if (try { downloadRaw(primary, dest, cancel, onProgress) } catch (_: Exception) { false }) return true
        if (cancel()) return false
        return try { downloadRaw(urlStr, dest, cancel, onProgress) } catch (_: Exception) { false }
    }

    private fun downloadRaw(urlStr: String, dest: File, cancel: () -> Boolean = { false }, onProgress: (Int, Long) -> Unit): Boolean {
        var url = urlStr; var redirects = 0
        while (redirects < 6) {
            if (cancel()) return false
            val c = (URL(url).openConnection() as HttpURLConnection).apply { instanceFollowRedirects = false; connectTimeout = 15000; readTimeout = 300000 }
            val code = c.responseCode
            if (code in 300..399) { val loc = c.getHeaderField("Location"); c.disconnect(); if (loc.isNullOrBlank()) return false; url = loc; redirects++; continue }
            if (code != 200) { c.disconnect(); return false }
            try {
                val total = c.contentLengthLong
                c.inputStream.use { inp ->
                    dest.outputStream().use { out ->
                        val buf = ByteArray(64 * 1024); var readTotal = 0L; var lastPct = -1; var lastMark = 0L
                        while (true) {
                            if (cancel()) { return false }
                            val r = inp.read(buf); if (r < 0) break
                            out.write(buf, 0, r); readTotal += r
                            if (total > 0) { val pct = ((readTotal * 100) / total).toInt(); if (pct != lastPct) { lastPct = pct; onProgress(pct, readTotal) } }
                            else if (readTotal - lastMark >= 1_000_000) { lastMark = readTotal; onProgress(-1, readTotal) }
                        }
                        out.flush()
                    }
                }
                return true
            } catch (e: Exception) { return false } finally { c.disconnect() }
        }
        return false
    }

    private fun downloadBytes(urlStr: String): ByteArray? {
        val primary = TecMode.rewrite(urlStr)
        (try { downloadBytesRaw(primary) } catch (_: Exception) { null })?.let { return it }
        if (primary != urlStr) return try { downloadBytesRaw(urlStr) } catch (_: Exception) { null }
        return null
    }

    private fun downloadBytesRaw(urlStr: String): ByteArray? {
        var url = urlStr; var redirects = 0
        while (redirects < 6) {
            val c = (URL(url).openConnection() as HttpURLConnection).apply { instanceFollowRedirects = false; connectTimeout = 12000; readTimeout = 20000 }
            val code = c.responseCode
            if (code in 300..399) { val loc = c.getHeaderField("Location"); c.disconnect(); if (loc.isNullOrBlank()) return null; url = loc; redirects++; continue }
            if (code != 200) { c.disconnect(); return null }
            try { return c.inputStream.use { it.readBytes() } } finally { c.disconnect() }
        }
        return null
    }

    private fun extractSplits(file: File, pkg: String): List<File>? {
        ZipFile(file).use { zf ->
            val entries = zf.entries().toList().filter { !it.isDirectory }
            // Já é um APK normal (AndroidManifest.xml na raiz)? Instala direto — .apk dentro de assets/ são recursos, não splits.
            if (entries.any { it.name == "AndroidManifest.xml" }) return null
            // Pacote (xapk/apks): considera só os .apk do topo do zip; nunca os de dentro de assets/.
            var apkEntries = entries.filter { it.name.endsWith(".apk", true) && !it.name.contains("/") }
            if (apkEntries.isEmpty())
                apkEntries = entries.filter { it.name.endsWith(".apk", true) && !it.name.contains("assets/") && !it.name.contains("standalones/") }
            if (apkEntries.isEmpty()) return null
            val outDir = File(cacheDir, "sp_$pkg").apply { deleteRecursively(); mkdirs() }
            var universal: File? = null; val splits = ArrayList<File>()
            for (entry in apkEntries) {
                val base = entry.name.substringAfterLast('/'); val out = File(outDir, base)
                zf.getInputStream(entry).use { inp -> out.outputStream().use { inp.copyTo(it) } }
                if (base.equals("universal.apk", true)) universal = out
                splits.add(out)
            }
            return if (universal != null) listOf(universal!!) else filtrarSplits(splits)
        }
    }

    /** Filtra splits por ABI e densidade do aparelho (item 8), espelhando o instalador do Sapo.
     *  Mantém: base + abi do device + densidade do device + idiomas + features. Se um filtro de abi
     *  ou densidade não casar com NENHUM split, mantém todos daquele tipo (fallback — o Android escala). */
    private fun filtrarSplits(splits: List<File>): List<File> {
        if (splits.size <= 1) return splits
        fun nome(f: File) = f.name.lowercase()
        val abisDev = (Build.SUPPORTED_ABIS ?: arrayOf()).map { it.lowercase() }
        val abisTodos = listOf("arm64-v8a", "armeabi-v7a", "armeabi", "x86_64", "x86")
        val densNomes = listOf("ldpi", "mdpi", "tvdpi", "hdpi", "xxxhdpi", "xxhdpi", "xhdpi") // xxx/xx antes de x p/ match específico
        val dpi = resources.displayMetrics.densityDpi
        val bucket = when { dpi <= 140 -> "mdpi"; dpi <= 200 -> "hdpi"; dpi <= 280 -> "xhdpi"; dpi <= 400 -> "xxhdpi"; else -> "xxxhdpi" }

        fun ehAbi(n: String) = abisTodos.any { n.contains(it.replace("-", "_")) || n.contains(it) }
        fun ehDens(n: String) = densNomes.any { n.contains(it) }

        val base = splits.filter { val n = nome(it); !ehAbi(n) && !ehDens(n) }           // base + idiomas + features
        var abi = splits.filter { val n = nome(it); ehAbi(n) && abisDev.any { a -> n.contains(a.replace("-", "_")) || n.contains(a) } }
        if (abi.isEmpty()) abi = splits.filter { ehAbi(nome(it)) }                        // fallback: todas as abi
        var dens = splits.filter { val n = nome(it); ehDens(n) && n.contains(bucket) }
        if (dens.isEmpty()) dens = splits.filter { ehDens(nome(it)) }                     // fallback: todas as densidades

        val sel = LinkedHashSet<File>(); sel.addAll(base); sel.addAll(abi); sel.addAll(dens)
        return if (sel.isEmpty()) splits else sel.toList()
    }

    private fun installSession(apks: List<File>) {
        val pi = packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        val total = apks.sumOf { it.length() }
        if (total > 0) try { params.setSize(total) } catch (_: Exception) {}
        val sessionId = pi.createSession(params)
        val session = pi.openSession(sessionId); var i = 0
        for (f in apks) { session.openWrite("split_$i.apk", 0, f.length()).use { out -> f.inputStream().use { it.copyTo(out) }; session.fsync(out) }; i++ }
        // Os bytes já estão na sessão: apaga os temporários agora pra liberar espaço antes da cópia final.
        for (f in apks) { try { f.delete(); f.parentFile?.let { if (it.name.startsWith("sp_")) it.delete() } } catch (_: Exception) {} }
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
        val pending = PendingIntent.getBroadcast(this, sessionId, Intent(ACTION_INSTALL).setPackage(packageName), flags)
        session.commit(pending.intentSender); session.close()
    }

    /** Apaga downloads (.dl) e extrações (sp_*) acumulados na pasta de cache. */
    private fun cleanTemps() {
        try { cacheDir.listFiles()?.forEach { if (it.name.endsWith(".dl") || it.name.startsWith("sp_")) it.deleteRecursively() } } catch (_: Exception) {}
    }

    private fun hasStorage(): Boolean = Build.VERSION.SDK_INT > 29 ||
        checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != 77) return
        val e = permWaiting ?: return; permWaiting = null
        // Mesmo se negar, segue: o que não puder ir direto vai para a pasta Download com instruções.
        installQueue.addLast(e); setStatus(e.pkg, "Na fila…", MUTED); btnToCancel(e.pkg)
        if (!installing) processNext()
    }

    /** Depois de instalar: mostra como terminar à mão (pasta data/obb que o Android não deixou colocar sozinho). */
    private fun showManual(e: AppEntry) {
        val msg = pendingManual.remove(e.pkg) ?: return
        setStatus(e.pkg, "Instalado · falta mover a pasta (veja o aviso)", ACCENT)
        try {
            android.app.AlertDialog.Builder(this)
                .setTitle("${e.name}: falta um passo")
                .setMessage(msg)
                .setPositiveButton("Entendi", null)
                .show()
        } catch (_: Exception) {}
    }

    // ---------- desinstalação ----------
    private fun confirmUninstall(e: AppEntry) {
        if (current?.pkg == e.pkg || installQueue.any { it.pkg == e.pkg }) { toast("Aguarde terminar a instalação"); return }
        val extra = if (e.extras.isNotEmpty()) "\n\nOs arquivos extras deste app (${e.extras.joinToString { it.nome }}) também serão apagados da pasta Download." else ""
        android.app.AlertDialog.Builder(this)
            .setTitle("Desinstalar ${e.name}?")
            .setMessage("O app será removido do carro.$extra")
            .setPositiveButton("Desinstalar") { _, _ -> uninstall(e) }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun uninstall(e: AppEntry) {
        setStatus(e.pkg, "Desinstalando…", MUTED)
        if (e.extras.isNotEmpty()) Thread { for (x in e.extras) try { Extras.remove(applicationContext, x) } catch (_: Exception) {} }.start()
        if (dpm.isDeviceOwnerApp(packageName)) {
            // Device Owner: remove em silêncio.
            try {
                val flags = PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
                val pi = PendingIntent.getBroadcast(this, e.pkg.hashCode(), Intent(ACTION_UNINSTALL).setPackage(packageName).putExtra("pkg", e.pkg), flags)
                packageManager.packageInstaller.uninstall(e.pkg, pi.intentSender)
            } catch (ex: Exception) { setStatus(e.pkg, "Falha ao desinstalar", RED) }
        } else {
            // Sem Device Owner: abre a confirmação do Android.
            try { startActivity(Intent(Intent.ACTION_DELETE, android.net.Uri.parse("package:" + e.pkg)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            catch (ex: Exception) { setStatus(e.pkg, "Falha ao desinstalar", RED) }
        }
    }

    /** Marca como não instalado em tempo real. */
    private fun markUninstalled(pkg: String) {
        setStatus(pkg, stateText(entriesByPkg[pkg], false), MUTED)
        buttonViews[pkg]?.let { b -> b.text = "Instalar"; styleBtn(b, ACCENT, 0xFF04201D.toInt()) }
        uninstallViews[pkg]?.visibility = View.GONE
        try { Store.setBuild(applicationContext, pkg, 0) } catch (_: Exception) {}
    }

    private val uninstallReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context?, i: Intent?) {
            val pkg = i?.getStringExtra("pkg") ?: return
            when (i.getIntExtra(PackageInstaller.EXTRA_STATUS, -999)) {
                PackageInstaller.STATUS_SUCCESS -> markUninstalled(pkg)
                PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                    val confirm: Intent? = if (Build.VERSION.SDK_INT >= 33) i.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                    else @Suppress("DEPRECATION") i.getParcelableExtra(Intent.EXTRA_INTENT)
                    confirm?.let { startActivity(it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                }
                else -> setStatus(pkg, "Falha ao desinstalar", RED)
            }
        }
    }

    // Ao voltar da tela de confirmação do Android (sem Device Owner), atualiza o que foi removido.
    private fun refreshInstalledStates() {
        for ((pkg, _) in entriesByPkg) if (!isInstalled(pkg) && uninstallViews[pkg]?.visibility == View.VISIBLE) markUninstalled(pkg)
    }

    private val statusReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context?, i: Intent?) {
            when (i?.getIntExtra(PackageInstaller.EXTRA_STATUS, -999)) {
                PackageInstaller.STATUS_SUCCESS -> {
                    val pkg = i.getStringExtra(PackageInstaller.EXTRA_PACKAGE_NAME)
                    if (pkg != null) Thread {
                        grantAll(pkg)
                        // Carros com sistema Google (sem Device Owner): libera instalação pelo shell e,
                        // se for o Taskbar, injeta os ajustes de janela flutuante (vídeo em movimento).
                        if (Store.grupo(applicationContext) == "byd_google") {
                            AdbShell.grantInstallPermission(applicationContext, pkg)
                            if (pkg.contains("taskbar", true) || pkg.startsWith("com.farmerbb.taskbar")) {
                                AdbShell.enableTaskbarFreeform(applicationContext)
                            }
                        }
                    }.start()
                    val cur = current
                    if (cur != null) { markInstalled(cur.pkg); Store.setBuild(applicationContext, cur.pkg, cur.build); showManual(cur); current = null; processNext() }
                }
                PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                    val confirm: Intent? = if (Build.VERSION.SDK_INT >= 33) i.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                    else @Suppress("DEPRECATION") i.getParcelableExtra(Intent.EXTRA_INTENT)
                    confirm?.let { startActivity(it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                    val cur = current; if (cur != null) { setStatus(cur.pkg, "Confirme na tela…", MUTED); current = null; processNext() }
                }
                else -> {
                    val msg = i?.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
                    val cur = current
                    if (cur != null) {
                        val low = (msg ?: "").lowercase()
                        val txt = when {
                            low.contains("storage") || low.contains("insufficient") -> "Falha: sem espaço no carro"
                            msg.isNullOrEmpty() -> "Falha na instalação"
                            else -> "Falha: ${msg.take(50)}"
                        }
                        setStatus(cur.pkg, txt, RED); cleanTemps(); current = null; processNext()
                    } else if (!msg.isNullOrEmpty()) toast("Erro: $msg")
                }
            }
        }
    }

    /** v232: comuns pelo Device Owner (AUTO_GRANT) + especiais pelo shell. Sem shell, abre a tela de ajuste
     *  do sistema para o que faltar (instalar apps / todos os arquivos / sobrepor) e avisa. Roda fora da UI. */
    private fun grantAll(pkg: String) {
        val falta = try { Permissoes.aplicarUm(applicationContext, pkg) } catch (_: Throwable) { emptyList() }
        if (falta.isEmpty()) return
        val lbl = try { packageManager.getApplicationLabel(packageManager.getApplicationInfo(pkg, 0)).toString() } catch (_: Throwable) { pkg }
        // v242: carro COM shell (BYD simples/Google/Geely) nunca abre tela de confirmação — só relata ao painel.
        if (Permissoes.ultimoShellOk) {
            try { CrashReport.send(applicationContext, "info", "PERMISSÃO ESPECIAL recusada pelo sistema após instalar $lbl ($pkg): ${falta.joinToString(", ") { Permissoes.nome(it) }} — o shell liberou mas não colou (sem tela de confirmação).") } catch (_: Throwable) {}
            return
        }
        try { CrashReport.send(applicationContext, "info", "PERMISSÃO ESPECIAL FALTANDO após instalar $lbl ($pkg): ${falta.joinToString(", ") { Permissoes.nome(it) }} — carro sem shell (ADB local). Ligar no carro ou configurar o shell pelo cabo.") } catch (_: Throwable) {}
        runOnUiThread {
            val abriu = Permissoes.abrirAjuste(this, pkg, falta.first())
            toast(if (abriu) "$lbl: ative \"${Permissoes.nome(falta.first())}\" nesta tela" else "$lbl ficou sem: ${falta.joinToString(", ") { Permissoes.nome(it) }}")
        }
    }

    private fun toast(m: String) = Toast.makeText(this, m, Toast.LENGTH_SHORT).show()

    // ---------- Projeção no cluster ----------

    private fun canOverlay(): Boolean = Build.VERSION.SDK_INT < 23 || android.provider.Settings.canDrawOverlays(this)

    /** Liga/desliga o ícone flutuante conforme as configurações e a permissão. */
    private fun applyClusterOverlay() {
        // Gesto de 4 dedos desativado por enquanto: se algum carro tiver esse modo salvo, volta p/ ícone.
        if (Store.clusterMode(this) == "gesture4") Store.setClusterMode(this, "icon")
        val m = Store.clusterMode(this)
        if (Store.clusterEnabled(this) && canOverlay() && m == "icon")
            ClusterOverlayService.start(this)   // só ícone flutuante
        else
            ClusterOverlayService.stop(this)
    }

    private fun showCarSettings() {
        container.removeAllViews()
        container.addView(headerView(if (Store.isGeely(this)) "Funções extras Geely" else "Configurações do carro"))

        fun card(): LinearLayout {
            val c = LinearLayout(this); c.orientation = LinearLayout.VERTICAL
            c.background = rounded(SURFACE, 14, 1, BORDER); c.setPadding(dp(18), dp(16), dp(18), dp(16))
            val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT); lp.topMargin = dp(10); c.layoutParams = lp
            return c
        }
        fun botao(txt: String, on: Boolean, full: Boolean = true): Button {
            val b = Button(this); b.text = txt
            styleBtn(b, if (on) GREEN else SURFACE2, if (on) 0xFF04231A.toInt() else TEXT)
            b.background = rounded(if (on) GREEN else SURFACE2, 10, 1, if (on) GREEN else BORDER); b.setTextColor(if (on) 0xFF04231A.toInt() else TEXT)
            if (full) b.layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            return b
        }

        // ───── Botões flutuantes de navegação ─────
        val c1 = card()
        c1.addView(tv("Botões flutuantes", 14.5f, TEXT, true))
        c1.addView(tv("Voltar e Início ficam sempre na tela, para centrais sem esses botões. O terceiro botão você escolhe.", 12.5f, MUTED).apply { setPadding(0, dp(4), 0, dp(12)) })
        val navOn = Store.navFloater(this)
        val navToggle = botao(if (navOn) "✓ Botões flutuantes ligados" else "Ligar botões flutuantes", navOn)
        navToggle.setOnClickListener {
            val now = !Store.navFloater(this)
            Store.setNavFloater(this, now)
            if (now && !canOverlay()) {
                toast("Preciso da permissão de sobreposição…")
                Thread { AdbShell.grantOverlay(applicationContext); runOnUiThread {
                    if (!canOverlay()) startActivity(Intent(android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION, android.net.Uri.parse("package:$packageName")))
                    NavFloaterService.aplicar(this); showCarSettings() } }.start()
            } else { NavFloaterService.aplicar(this); showCarSettings() }
        }
        c1.addView(navToggle)
        if (navOn) {
            c1.addView(tv("O terceiro botão", 12f, MUTED, true).apply { setPadding(0, dp(16), 0, dp(8)) })
            val modo = Store.navModo(this)
            val bNav = botao(if (modo == "nav") "● Voltar · Início · Recentes" else "Voltar · Início · Recentes", modo == "nav")
            bNav.setOnClickListener { Store.setNavModo(this, "nav"); NavFloaterService.aplicar(this); showCarSettings() }
            c1.addView(bNav)
            val bClose = botao(if (modo == "close") "● Voltar · Início · Fechar tudo" else "Voltar · Início · Fechar tudo", modo == "close").apply { (layoutParams as LinearLayout.LayoutParams).topMargin = dp(8) }
            bClose.setOnClickListener { Store.setNavModo(this, "close"); NavFloaterService.aplicar(this); showCarSettings() }
            c1.addView(bClose)
            c1.addView(tv("\"Fechar tudo\" encerra todos os apps abertos de uma vez.", 11.5f, MUTED).apply { setPadding(0, dp(10), 0, 0) })

            // v239: tamanho e cor (RGB + transparência) dos botões flutuantes
            fun linhaSlider(titulo: String, min: Int, max: Int, atual: Int, fmt: (Int) -> String, mudou: (Int) -> Unit, soltou: (Int) -> Unit) {
                val row = LinearLayout(this); row.orientation = LinearLayout.HORIZONTAL
                row.layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(12) }
                val l = tv(titulo, 12f, MUTED, true); l.layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                val v = tv(fmt(atual), 13f, GREEN, true)
                row.addView(l); row.addView(v); c1.addView(row)
                val sb = android.widget.SeekBar(this); sb.max = max - min; sb.progress = atual - min
                sb.layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(4) }
                sb.setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(s: android.widget.SeekBar?, p: Int, fromUser: Boolean) { v.text = fmt(p + min); if (fromUser) mudou(p + min) }
                    override fun onStartTrackingTouch(s: android.widget.SeekBar?) {}
                    override fun onStopTrackingTouch(s: android.widget.SeekBar?) { soltou(s!!.progress + min) }
                })
                c1.addView(sb)
            }
            c1.addView(tv("Aparência", 12f, MUTED, true).apply { setPadding(0, dp(18), 0, 0) })
            val amostra = TextView(this).apply {
                text = "◀   ⌂   ✕"; textSize = 18f; gravity = android.view.Gravity.CENTER
                setPadding(dp(14), dp(10), dp(14), dp(10))
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) }
            }
            fun pintar() {
                val cor = Store.navCor(this)
                val claro = (android.graphics.Color.red(cor) * 299 + android.graphics.Color.green(cor) * 587 + android.graphics.Color.blue(cor) * 114) / 1000 > 160 && android.graphics.Color.alpha(cor) > 120
                amostra.setTextColor(if (claro) android.graphics.Color.parseColor("#111111") else android.graphics.Color.WHITE)
                amostra.background = android.graphics.drawable.GradientDrawable().apply { setColor(cor); cornerRadius = dp(14).toFloat() }
                amostra.textSize = 18f * Store.navTam(this) / 100f
            }
            c1.addView(amostra); pintar()
            val aplicarBarra = { _: Int -> NavFloaterService.aplicar(this) }
            linhaSlider("Tamanho", 60, 180, Store.navTam(this), { "$it%" }, { Store.setNavTam(this, it); pintar() }, aplicarBarra)
            val c0 = Store.navCor(this)
            fun mudaCor(a: Int = android.graphics.Color.alpha(Store.navCor(this)), r: Int = android.graphics.Color.red(Store.navCor(this)), g: Int = android.graphics.Color.green(Store.navCor(this)), b: Int = android.graphics.Color.blue(Store.navCor(this))) {
                Store.setNavCor(this, android.graphics.Color.argb(a, r, g, b)); pintar()
            }
            linhaSlider("Vermelho (R)", 0, 255, android.graphics.Color.red(c0), { "$it" }, { mudaCor(r = it) }, aplicarBarra)
            linhaSlider("Verde (G)", 0, 255, android.graphics.Color.green(c0), { "$it" }, { mudaCor(g = it) }, aplicarBarra)
            linhaSlider("Azul (B)", 0, 255, android.graphics.Color.blue(c0), { "$it" }, { mudaCor(b = it) }, aplicarBarra)
            linhaSlider("Opacidade", 20, 100, android.graphics.Color.alpha(c0) * 100 / 255, { "$it%" }, { mudaCor(a = it * 255 / 100) }, aplicarBarra)
            val padrao = botao("Voltar ao padrão", false).apply { (layoutParams as LinearLayout.LayoutParams).topMargin = dp(12) }
            padrao.setOnClickListener { Store.setNavTam(this, 100); Store.setNavCor(this, 0xCC1C2430.toInt()); NavFloaterService.aplicar(this); showCarSettings() }
            c1.addView(padrao)
        }
        container.addView(c1)

        // ───── Janela acompanha a porta ─────
        val c2 = card()
        c2.addView(tv("Janela acompanha a porta", 14.5f, TEXT, true))
        c2.addView(tv("Ao destrancar/abrir a porta, o vidro abre para aliviar a pressão e o calor.", 12.5f, MUTED).apply { setPadding(0, dp(4), 0, dp(12)) })
        val jpOn = Store.janelaPorta(this)
        val jpToggle = botao(if (jpOn) "✓ Ligado" else "Ligar", jpOn)
        jpToggle.setOnClickListener { Store.setJanelaPorta(this, !Store.janelaPorta(this)); DoorWatcher.aplicar(this); showCarSettings() }
        c2.addView(jpToggle)
        if (jpOn) {
            val lblRow = LinearLayout(this); lblRow.orientation = LinearLayout.HORIZONTAL
            lblRow.layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(16) }
            val lbl = tv("Abertura do vidro", 12f, MUTED, true)
            lbl.layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            val pctLbl = tv("${Store.janelaAberturaPct(this)}%", 14f, GREEN, true)
            lblRow.addView(lbl); lblRow.addView(pctLbl)
            c2.addView(lblRow)
            val sb = android.widget.SeekBar(this)
            sb.max = 9  // 10 passos: 10..100%
            sb.progress = (Store.janelaAberturaPct(this) / 10) - 1
            sb.layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(6) }
            sb.setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: android.widget.SeekBar?, p: Int, fromUser: Boolean) { pctLbl.text = "${(p + 1) * 10}%" }
                override fun onStartTrackingTouch(s: android.widget.SeekBar?) {}
                override fun onStopTrackingTouch(s: android.widget.SeekBar?) { Store.setJanelaAberturaPct(this@MainActivity, (s!!.progress + 1) * 10) }
            })
            c2.addView(sb)
            val teste = Button(this); teste.text = "Testar agora"; styleBtn(teste, SURFACE2, TEXT); teste.background = rounded(SURFACE2, 9, 1, BORDER)
            teste.layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(10) }
            teste.setOnClickListener { val pct = (sb.progress + 1) * 10; Store.setJanelaAberturaPct(this, pct); toast("Abrindo o vidro $pct%…"); Thread { try { CarGeely.setWindowPct(applicationContext, pct) } catch (_: Throwable) {} }.start() }
            c2.addView(teste)
        }
        container.addView(c2)

        // ───── Câmera ao ligar a seta ─────
        val c3 = card()
        c3.addView(tv("Câmera ao ligar a seta", 14.5f, TEXT, true))
        c3.addView(tv("Ao acionar a seta, mostra a câmera do lado correspondente — seta à direita abre a câmera direita; seta à esquerda, a esquerda.", 12.5f, MUTED).apply { setPadding(0, dp(4), 0, dp(12)) })
        val csOn = Store.camSeta(this)
        val csToggle = botao(if (csOn) "✓ Ligado" else "Ligar", csOn)
        csToggle.setOnClickListener { Store.setCamSeta(this, !Store.camSeta(this)); DoorWatcher.aplicar(this); showCarSettings() }
        c3.addView(csToggle)
        container.addView(c3)
    }

    private fun showClusterSettings() {
        container.removeAllViews()
        container.addView(headerView("Projeção no cluster"))

        val card = LinearLayout(this); card.orientation = LinearLayout.VERTICAL
        card.background = rounded(SURFACE, 14, 1, BORDER); card.setPadding(dp(18), dp(18), dp(18), dp(18))
        val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT); lp.topMargin = dp(8); card.layoutParams = lp

        card.addView(tv("Enviar apps da loja para o painel de instrumentos (cluster) do veículo.", 13f, MUTED).apply { setPadding(0, 0, 0, dp(14)) })

        val enabled = Store.clusterEnabled(this)
        val toggle = Button(this)
        toggle.text = if (enabled) "✓ Cluster habilitado" else "Habilitar cluster"
        styleBtn(toggle, if (enabled) GREEN else ACCENT, if (enabled) 0xFF04231A.toInt() else 0xFF04201D.toInt())
        toggle.layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        toggle.setOnClickListener {
            val now = !Store.clusterEnabled(this)
            Store.setClusterEnabled(this, now)
            if (now && !canOverlay()) {
                toast("Preciso da permissão de sobreposição…")
                Thread {
                    val g = AdbShell.grantOverlay(applicationContext)
                    runOnUiThread {
                        if (!canOverlay()) startActivity(Intent(android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                            android.net.Uri.parse("package:$packageName")))
                        applyClusterOverlay(); showClusterSettings()
                    }
                }.start()
            } else { applyClusterOverlay(); showClusterSettings() }
        }
        card.addView(toggle)

        if (enabled) {
            // Permissão de sobreposição
            if (!canOverlay()) {
                card.addView(tv("Falta a permissão de sobrepor outras telas.", 12.5f, 0xFFF2C25B.toInt()).apply { setPadding(0, dp(14), 0, dp(6)) })
                val perm = Button(this); perm.text = "Permitir sobreposição"; styleBtn(perm, SURFACE2, TEXT); perm.background = rounded(SURFACE2, 9, 1, BORDER)
                perm.setOnClickListener {
                    Thread { AdbShell.grantOverlay(applicationContext); runOnUiThread {
                        if (!canOverlay()) startActivity(Intent(android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION, android.net.Uri.parse("package:$packageName")))
                        applyClusterOverlay(); showClusterSettings() } }.start()
                }
                card.addView(perm)
            }

            // Modo de acionamento
            card.addView(tv("Como acionar", 12f, MUTED, true).apply { setPadding(0, dp(18), 0, dp(8)) })
            val mode = Store.clusterMode(this)
            val icon = Button(this); icon.text = if (mode == "icon") "● Ícone flutuante" else "Ícone flutuante"
            styleBtn(icon, if (mode == "icon") SURFACE2 else SURFACE, if (mode == "icon") ACCENT else MUTED)
            icon.background = rounded(if (mode == "icon") SURFACE2 else SURFACE, 9, 1, if (mode == "icon") ACCENT else BORDER)
            icon.layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            icon.setOnClickListener { Store.setClusterMode(this, "icon"); applyClusterOverlay(); showClusterSettings() }
            card.addView(icon)

            // Gesto de 4 dedos DESATIVADO por enquanto (ainda não testado) — botão fora do ar.

            if (Store.clusterMode(this) == "icon" && canOverlay())
                card.addView(tv("O ícone ⤢ fica na tela. Toque para enviar o app atual ao cluster; toque de novo para trazer de volta.", 12f, MUTED).apply { setPadding(0, dp(12), 0, 0) })

            // Diagnóstico, reativação completa e modo de projeção (teste) foram para o menu escondido
            // (5 toques na logo), pra deixar esta tela limpa.
        }

        container.addView(card)
        val back = Button(this); back.text = "Voltar"; styleBtn(back, SURFACE2, MUTED); back.background = rounded(SURFACE2, 9, 1, BORDER)
        val blp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT); blp.topMargin = dp(16); back.layoutParams = blp
        back.setOnClickListener { showCatalog() }
        container.addView(back)
    }

    private fun showAutostart() {
        android.app.AlertDialog.Builder(this)
            .setTitle("Início automático")
            .setMessage("Religa o início automático do Upgrade Lab — necessário para a loja continuar atualizando os apps sozinha depois de cada versão. Abre a tela da BYD e liga o botão do app automaticamente.")
            .setPositiveButton("Reativar agora") { _, _ ->
                if (!Store.autostartAllowed(applicationContext)) { toast("Início automático é só para BYD simples (este carro é ${Store.grupo(applicationContext)})"); return@setPositiveButton }
                toast("Reativando…")
                Thread {
                    val a = AdbShell.enableAccessibilityService(applicationContext)
                    val s = AdbShell.enableAutostart(applicationContext)
                    BydAutostart.trySet(applicationContext, true)
                    if (AutostartService.isEnabled(applicationContext)) AutostartService.requestEnable(applicationContext)
                    runOnUiThread { toast(if (a.ok || s.ok) "Comando enviado" else "Falha: ${a.reason.ifBlank { s.reason }}") }
                }.start()
            }
            .setNeutralButton("Diagnóstico") { _, _ ->
                toast("Lendo estado…")
                Thread {
                    val sb = StringBuilder()
                    sb.append("Serviço de acessibilidade ligado: ")
                      .append(if (AutostartService.isEnabled(applicationContext)) "sim" else "não").append("\n")
                    sb.append("Serviço conectado pelo sistema: ").append(if (AutostartService.instance != null) "sim" else "NÃO (vou reconectar ao reativar)").append("\n")
                    sb.append("Última ação do serviço: ").append(AutostartService.lastResult).append("\n\n")
                    sb.append("Estado do início automático:\n").append(AdbShell.autostartState(applicationContext)).append("\n")
                    if (AutostartService.lastDump.isNotBlank())
                        sb.append("\nTextos lidos na tela de início automático:\n").append(AutostartService.lastDump)
                    runOnUiThread { showDiagnostic(sb.toString()) }
                }.start()
            }
            .setNegativeButton("Fechar", null)
            .show()
    }

    /** v174: modelos do Whisper — BAIXAR e ATIVAR separados (o que já foi baixado fica guardado). */
    private fun abrirWhisper() {
        val W = com.euler.catalog.assistant.Whisper
        val ms = W.MODELOS
        val atual = W.escolhido(this)
        val nomes = ms.map { m ->
            m.nome + " — " + m.mb + " MB · " + m.nota +
                (if (W.baixando == m.id) "  ⏳ baixando ${W.progresso}%" else if (W.baixado(this, m)) "  ✓ baixado" else "  (não baixado)") +
                (if (m.id == atual.id) "  ★ ATIVO" else "")
        }.toTypedArray()
        var sel = ms.indexOfFirst { it.id == atual.id }.coerceAtLeast(0)
        android.app.AlertDialog.Builder(this)
            .setTitle("Whisper · ativo: ${atual.nome}")
            .setSingleChoiceItems(nomes, sel) { _, w -> sel = w }
            .setPositiveButton("Ativar") { _, _ ->
                val m = ms[sel]
                if (!W.baixado(this, m)) { toast("${m.nome} ainda não foi baixado — toque em Baixar primeiro"); return@setPositiveButton }
                if (m.id != W.escolhido(this).id) { W.liberar(); W.escolher(this, m.id) }
                W.preCarregar(this)
                toast("${m.nome} ativado ✓")
            }
            .setNeutralButton("Baixar") { _, _ ->
                val m = ms[sel]
                if (W.baixado(this, m)) { toast("${m.nome} já está baixado — é só ativar"); return@setNeutralButton }
                toast("Baixando ${m.nome} (${m.mb} MB)…")
                W.baixar(this, m) { err -> runOnUiThread { if (err == null) toast("${m.nome} baixado ✓ — toque em Ativar para usar") else toast("Falhou: $err") } }
            }
            .setNegativeButton("Mais…") { _, _ ->
                val m = ms[sel]
                android.app.AlertDialog.Builder(this)
                    .setTitle(m.nome)
                    .setItems(arrayOf("Status / tempos / CPU", "Apagar este modelo (liberar espaço)")) { _, w ->
                        if (w == 0) showDiagnostic(W.status(this) + "\n\nVoz de resposta: " +
                            (if (try { assets.list("voz")?.isNotEmpty() == true } catch (_: Throwable) { false }) "Razo embutida ✓" else "Razo ausente (usa a voz do sistema)") +
                            "\n\nCPU (whisper.cpp):\n" + W.infoSistema())
                        else { W.apagar(this, m); toast("${m.nome} apagado") }
                    }.setNegativeButton("Fechar", null).show()
            }
            .show()
    }

    /** v232: TODO diagnóstico/varredura/extração mostrado aqui também vai ao painel (aba Diagnóstico).
     *  [jaEnviado]=true quando quem chamou já mandou (evita duplicar). */
    private fun showDiagnostic(text: String, jaEnviado: Boolean = false) {
        if (!jaEnviado) {
            val app = applicationContext
            val titulo = text.lineSequence().firstOrNull { it.isNotBlank() }?.trim()?.trim('=', ' ')?.take(60) ?: "Diagnóstico"
            Thread {
                val ok = try { CrashReport.sendTexto(app, "info", titulo, text) } catch (_: Throwable) { false }
                runOnUiThread { try { toast(if (ok) "Enviado ao painel ✓" else "NÃO foi ao painel ✗ (sem internet?)") } catch (_: Throwable) {} }
            }.start()
        }
        // v230: o diagnóstico de navegação abre os recentes/volta — a tela pode já ter fechado quando o
        // resultado chega (no Geely isso derrubava o app com BadTokenException). Aí só fica no painel.
        if (isFinishing || isDestroyed) return
        // Fundo branco e texto preto vibrante e em negrito, pra ler/fotografar sem precisar selecionar.
        val tvv = TextView(this); tvv.text = text
        tvv.setTextColor(0xFF000000.toInt()); tvv.textSize = 13f
        tvv.setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
        tvv.setBackgroundColor(0xFFFFFFFF.toInt())
        tvv.setPadding(dp(16), dp(16), dp(16), dp(16)); tvv.setTextIsSelectable(true)
        val sv = ScrollView(this); sv.setBackgroundColor(0xFFFFFFFF.toInt()); sv.addView(tvv)
        android.app.AlertDialog.Builder(this).setTitle("Diagnóstico").setView(sv)
            .setPositiveButton("Fechar", null).show()
    }
    override fun onDestroy() { super.onDestroy(); stopPolling(); try { unregisterReceiver(statusReceiver) } catch (e: Exception) {}; try { unregisterReceiver(uninstallReceiver) } catch (e: Exception) {} }
}
