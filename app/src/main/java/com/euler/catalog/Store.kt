package com.euler.catalog

import android.app.PendingIntent
import android.app.admin.DevicePolicyManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/** Resultado do registro/heartbeat no servidor.
 *  cmd = comando pendente do painel (ex.: "set-do"); testVc/testUrl = versão de teste direcionada a este carro. */
data class RegResult(val status: String, val wipe: Boolean, val plan: String, val grupo: String,
                     val cmd: String = "", val testVc: Int = 0, val testUrl: String = "")

/** Lógica compartilhada: ativação no servidor + catálogo + remoção de apps. */
object Store {

    // Servidor de ativação (Cloudflare Worker) da Upgrade Lab.
    const val SERVER = "https://euler-catalog.eulerfilhogontijodamata.workers.dev"
    // Desde a v13 o catálogo e a versão do app vêm do Worker (arquivos no R2), não mais do GitHub.
    const val CATALOG_URL = "$SERVER/catalog.json"
    const val SELF_VERSION_URL = "$SERVER/app_version.json"

    /** Catálogo: no Modo Técnico (v187) tenta o celular do técnico e cai no R2 se não achar. */
    fun catalogJson(): String? {
        val r = TecMode.rewrite(CATALOG_URL)
        if (r != CATALOG_URL) {
            // v227: celular do técnico fora do ar (porta fechada/sem resposta) lançava exceção e pulava
            // a reserva → "Não consegui carregar a lista" para sempre no hotspot. Agora: 3 s e cai no servidor.
            val j = try { httpGet(r, 3000, 5000) } catch (_: Exception) { null }
            if (j != null) return j
        }
        return httpGet(CATALOG_URL)
    }

    /** versionCode instalado deste app (enviado no heartbeat pro painel). */
    fun ownVersionCode(ctx: Context): Int = try {
        val pi = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
        if (Build.VERSION.SDK_INT >= 28) pi.longVersionCode.toInt() else @Suppress("DEPRECATION") pi.versionCode
    } catch (e: Exception) { 0 }

    /** Última versão publicada do próprio app (versionCode, url do apk). */
    fun selfVersion(): Pair<Int, String> {
        return try {
            val j = httpGet(SELF_VERSION_URL) ?: return Pair(0, "")
            val o = JSONObject(j)
            Pair(o.optInt("versionCode", 0), o.optString("url", ""))
        } catch (e: Exception) { Pair(0, "") }
    }

    /** ID estável e curto do carro (derivado do ANDROID_ID). Ex.: A7F3-2901 */
    fun carId(ctx: Context): String {
        val aid = try { Settings.Secure.getString(ctx.contentResolver, Settings.Secure.ANDROID_ID) } catch (e: Exception) { null } ?: "unknown"
        val h = sha256hex(aid).uppercase()
        val s = if (h.length >= 8) h.substring(0, 8) else (h + "00000000").substring(0, 8)
        return s.substring(0, 4) + "-" + s.substring(4, 8)
    }

    private fun sha256hex(s: String): String {
        val b = MessageDigest.getInstance("SHA-256").digest(s.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder()
        for (x in b) sb.append(((x.toInt() and 0xff) + 0x100).toString(16).substring(1))
        return sb.toString()
    }

    // ---- onboarding (modelo + primeiro nome) ----
    internal fun prefs(ctx: Context) = ctx.getSharedPreferences("ubyd", Context.MODE_PRIVATE)
    fun isOnboarded(ctx: Context): Boolean = !(prefs(ctx).getString("firstname", "") ?: "").isNullOrEmpty()
    fun saveOnboarding(ctx: Context, model: String, name: String, grupo: String, ask: Boolean) {
        prefs(ctx).edit().putString("model", model).putString("firstname", name)
            .putString("grupo", grupo).putBoolean("ask", ask).apply()
    }
    fun clearOnboarding(ctx: Context) { prefs(ctx).edit().remove("model").remove("firstname").remove("grupo").remove("ask").apply() }

    // ---- vínculo (convite pós-ativação): true depois que o usuário já respondeu Sim/Não uma vez ----
    fun vinculoAsked(ctx: Context): Boolean = prefs(ctx).getBoolean("vinc_asked", false)
    fun setVinculoAsked(ctx: Context, v: Boolean) { prefs(ctx).edit().putBoolean("vinc_asked", v).apply() }

    /** Segredo por carro (emitido no register, v150+). Autentica as rotas de vínculo (/api/car-*). */
    fun carSecret(ctx: Context): String = prefs(ctx).getString("car_secret", "") ?: ""

    // ---- trava FIFA 26 x GTA ----
    /** Fica true quando o GTA é instalado sem o FIFA 26 antes: o FIFA 26 fica indisponível neste carro. */
    fun fifaBlocked(ctx: Context): Boolean = prefs(ctx).getBoolean("fifaBlocked", false)
    fun setFifaBlocked(ctx: Context, v: Boolean) { prefs(ctx).edit().putBoolean("fifaBlocked", v).apply() }

    // ---- projeção no cluster ----
    fun clusterEnabled(ctx: Context): Boolean = prefs(ctx).getBoolean("clusterEnabled", false)
    fun setClusterEnabled(ctx: Context, v: Boolean) { prefs(ctx).edit().putBoolean("clusterEnabled", v).apply() }
    /** Modo de acionamento: "icon" (ícone flutuante) ou "gesture" (gesto — em breve). */
    fun clusterMode(ctx: Context): String = prefs(ctx).getString("clusterMode", "icon") ?: "icon"
    fun setClusterMode(ctx: Context, m: String) { prefs(ctx).edit().putString("clusterMode", m).apply() }

    fun barsHidden(ctx: Context): Boolean = prefs(ctx).getBoolean("barsHidden", false)
    fun setBarsHidden(ctx: Context, v: Boolean) { prefs(ctx).edit().putBoolean("barsHidden", v).apply() }

    /** App do catálogo (para auto-atualização): pacote, url e número de build. */
    data class CatApp(val pkg: String, val url: String, val build: Int)
    /** v229: variante para Android 9 ou menor (ex.: Geely). Se o item do catálogo tiver "url_a9", carros com
     *  SDK ≤ 28 baixam esse APK no lugar do "url" (mesmo pacote; "build_a9" controla a atualização dele). */
    fun usaA9(o: JSONObject): Boolean = Build.VERSION.SDK_INT <= 28 && o.optString("url_a9").trim().isNotEmpty()
    fun urlDe(o: JSONObject): String = if (usaA9(o)) o.optString("url_a9").trim() else o.optString("url").trim()
    fun buildDe(o: JSONObject): Int = if (usaA9(o)) o.optInt("build_a9", o.optInt("build", 0)) else o.optInt("build", 0)

    fun catalogApps(): List<CatApp> {
        val out = ArrayList<CatApp>()
        try {
            val arr = JSONObject(catalogJson() ?: return out).optJSONArray("apps") ?: return out
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val p = o.optString("package").trim(); val u = urlDe(o)
                // O instalador do Android (lock_url) nunca é atualizado sozinho: só pela loja ou pela trava.
                if (p.isNotEmpty() && u.isNotEmpty() && o.optString("lock_url").trim().isEmpty()) out.add(CatApp(p, u, buildDe(o)))
            }
        } catch (e: Exception) {}
        return out
    }
    fun getBuild(ctx: Context, pkg: String): Int = prefs(ctx).getInt("b_$pkg", 0)
    fun setBuild(ctx: Context, pkg: String, n: Int) { prefs(ctx).edit().putInt("b_$pkg", n).apply() }

    // ---- Gravação das câmeras (v184) ----
    /** Qualidade de gravação; base = Econômica. */
    fun recQuality(ctx: Context): RecCam.Qual = try {
        RecCam.Qual.valueOf(prefs(ctx).getString("rec_q", RecCam.Qual.ECONOMICA.name) ?: RecCam.Qual.ECONOMICA.name)
    } catch (_: Throwable) { RecCam.Qual.ECONOMICA }
    fun setRecQuality(ctx: Context, q: RecCam.Qual) { prefs(ctx).edit().putString("rec_q", q.name).apply() }
    /** Teto de armazenamento escolhido pelo cliente (GB); padrão 16 GB. */
    fun recBudgetGb(ctx: Context): Int = prefs(ctx).getInt("rec_gb", 16)
    fun setRecBudgetGb(ctx: Context, gb: Int) { prefs(ctx).edit().putInt("rec_gb", gb.coerceIn(1, 512)).apply() }

    // Ignição do carro (ACC). Persistido pra sobreviver a restart (ex.: central reinicia carregando com o carro desligado).
    fun accOn(ctx: Context): Boolean = prefs(ctx).getBoolean("acc_on", true)
    fun setAccOn(ctx: Context, v: Boolean) { prefs(ctx).edit().putBoolean("acc_on", v).apply() }
    /** v241: o sentinela só vale com o carro DESLIGADO de verdade: ignição desligada E tela da central apagada.
     *  (Antes bastava o ACC salvo, que às vezes ficava "desligado" com o carro ligado → avisava movimento rodando.) */
    fun carroDesligado(ctx: Context): Boolean {
        if (accOn(ctx)) return false
        val tela = try { (ctx.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager).isInteractive } catch (_: Throwable) { false }
        return !tela
    }
    fun recBudgetBytes(ctx: Context): Long = recBudgetGb(ctx).toLong() * 1024L * 1024L * 1024L
    /** Gravação com o carro ligado (contínua) habilitada pelo cliente no painel. v189. */
    fun recOn(ctx: Context): Boolean = prefs(ctx).getBoolean("rec_on", false)
    // v234: sentinela (grava com o carro desligado quando há movimento) · sensibilidade 0 baixa · 1 média · 2 alta
    fun sentOn(ctx: Context): Boolean = prefs(ctx).getBoolean("sent_on", false)
    fun setSentOn(ctx: Context, on: Boolean) { prefs(ctx).edit().putBoolean("sent_on", on).apply() }
    fun sentSens(ctx: Context): Int = prefs(ctx).getInt("sent_sens", 1)
    fun setSentSens(ctx: Context, n: Int) { prefs(ctx).edit().putInt("sent_sens", n.coerceIn(0, 2)).apply() }
    fun setRecOn(ctx: Context, on: Boolean) { prefs(ctx).edit().putBoolean("rec_on", on).apply() }
    // v244: áudio da cabine nas gravações (padrão ligado) e duração de cada clipe (1 a 10 min, padrão 1)
    fun recAudio(ctx: Context): Boolean = prefs(ctx).getBoolean("rec_audio", true)
    fun setRecAudio(ctx: Context, on: Boolean) { prefs(ctx).edit().putBoolean("rec_audio", on).apply() }
    fun recSegMin(ctx: Context): Int = prefs(ctx).getInt("rec_seg", 1).coerceIn(1, 10)
    fun setRecSegMin(ctx: Context, n: Int) { prefs(ctx).edit().putInt("rec_seg", n.coerceIn(1, 10)).apply() }
    fun getTries(ctx: Context, pkg: String, build: Int): Int = prefs(ctx).getInt("t_${pkg}_$build", 0)
    fun setTries(ctx: Context, pkg: String, build: Int, n: Int) { prefs(ctx).edit().putInt("t_${pkg}_$build", n).apply() }

    /** Guarda as últimas atualizações automáticas (pacote + hora), enviadas ao painel no heartbeat. */
    fun logAuto(ctx: Context, pkg: String) {
        val list = (prefs(ctx).getString("autolog", "") ?: "").split(';').filter { it.isNotBlank() }.toMutableList()
        list.add(0, pkg + "@" + System.currentTimeMillis())
        prefs(ctx).edit().putString("autolog", list.take(6).joinToString(";")).apply()
    }
    private fun autoLogJson(ctx: Context): String {
        val items = (prefs(ctx).getString("autolog", "") ?: "").split(';').filter { it.contains('@') }
        return items.joinToString(",", "[", "]") { val p = it.substringBefore('@'); val t = it.substringAfter('@')
            "{\"p\":\"" + p.replace("\"", "") + "\",\"t\":" + (t.toLongOrNull() ?: 0L) + "}" }
    }
    fun displayName(ctx: Context): String {
        val m = prefs(ctx).getString("model", "") ?: ""
        val n = prefs(ctx).getString("firstname", "") ?: ""
        return if (m.isNotEmpty() && n.isNotEmpty()) "$m — $n" else (Build.MODEL ?: "Veículo")
    }

    /** Registra/pinga o servidor. firstTime=true só no onboarding (cria o cadastro).
     *  status: active | pending | revoked | deleted | error */
    fun register(ctx: Context, firstTime: Boolean = false): RegResult {
        return try {
            val id = carId(ctx)
            val nome = displayName(ctx).replace("\"", "")
            val grupo = prefs(ctx).getString("grupo", "byd_simples")
            val ask = prefs(ctx).getBoolean("ask", false)
            val extra = if (firstTime) ",\"register\":true,\"grupo\":\"$grupo\",\"ask\":$ask" else ""
            val dev = ",\"do\":${AdbShell.isDeviceOwner(ctx)}"
            val ver = ",\"vc\":${ownVersionCode(ctx)},\"sdk\":${Build.VERSION.SDK_INT},\"au\":${autoLogJson(ctx)}"
            val body = "{\"id\":\"$id\",\"nome\":\"$nome\"$extra$dev$ver}"
            val resp = httpPostJson(SERVER + "/api/register", body) ?: return RegResult("error", false, "basico", grupo ?: "byd_simples")
            val o = JSONObject(resp)
            val serverGrupo = o.optString("grupo", grupo ?: "byd_simples")
            // Mantém o grupo local em dia com o painel (a trava do início automático depende dele).
            if (serverGrupo.isNotBlank()) prefs(ctx).edit().putString("grupo", serverGrupo).apply()
            // Segredo por carro (v150+): emitido só na 1ª vez; guardado pra autenticar as rotas de vínculo.
            val sec = o.optString("secret", "")
            if (sec.isNotBlank()) prefs(ctx).edit().putString("car_secret", sec).apply()
            // Câmeras ao vivo: liga/desliga a conexão com o hub conforme o painel (só com resposta válida).
            val st = o.optString("status", "error")
            // v233: uma resposta isolada "sem monitoramento" não desliga mais o serviço (o painel chegou a perder
            // essa marca e o Mini ficava offline com o Monitoramento ligado). Desliga com 2 seguidas, ou se o
            // carro não estiver ativo.
            if (st != "error") {
                val mon = st == "active" && o.optBoolean("mon", false)
                val pm = ctx.getSharedPreferences("monitor", Context.MODE_PRIVATE)
                if (mon || st != "active") { pm.edit().putInt("sem_mon", 0).apply(); MonitorService.sync(ctx, mon) }
                else {
                    val n = pm.getInt("sem_mon", 0) + 1
                    pm.edit().putInt("sem_mon", n).apply()
                    if (n >= 2 || !MonitorService.enabled(ctx)) MonitorService.sync(ctx, false)
                }
            }
            RegResult(o.optString("status", "error"), o.optBoolean("wipe", false), o.optString("plan", "basico"), serverGrupo,
                o.optString("cmd", ""), o.optInt("tvc", 0), o.optString("turl", ""))
        } catch (e: Exception) { RegResult("error", false, "basico", "byd_simples") }
    }

    /** O grupo deste carro, como o painel definiu (byd_simples, byd_google, chery, geely). */
    fun grupo(ctx: Context): String = prefs(ctx).getString("grupo", "byd_simples") ?: "byd_simples"

    /** Início automático é só pra BYD simples. Carros Google/Chery/Geely ficam de fora. */
    fun autostartAllowed(ctx: Context): Boolean = grupo(ctx) == "byd_simples"

    /** v186: Denza (ex.: B5, DiLink5/6 Android 12 "não Automotive"): o app não tem as permissões da BYD,
     *  então ar, vidros e telemetria vão pelo shell desde o início. Pelo modelo escolhido no cadastro. */
    fun isDenza(ctx: Context): Boolean = (prefs(ctx).getString("model", "") ?: "").contains("denza", true)

    /** Carro marcado como BYD Google (DiLink5) no painel. */
    fun isGoogle(ctx: Context): Boolean = grupo(ctx) == "byd_google"

    /** Chery/Jaecoo/Omoda (DesaySV, Android 11): telemetria pela API android.car (igual ao Google). */
    fun isChery(ctx: Context): Boolean = grupo(ctx) == "chery"

    /** Geely EX2 (ECARX/Flyme, Android 9): sem BYDAuto. Telemetria e controle pela API android.car
     *  (CarPropertyManager), igual ao Google/Chery. Caminho em CarGeely/Telemetry5. */
    fun isGeely(ctx: Context): Boolean = grupo(ctx) == "geely"
    /** Grupos cujo controle/telemetria passam pela API padrão android.car (não BYDAuto). */
    fun isAndroidCar(ctx: Context): Boolean = isGoogle(ctx) || isChery(ctx) || isGeely(ctx)

    // ───────── Configurações do carro (menu de configurações) ─────────
    /** "Janela acompanha a porta": abrir uma fresta ao abrir/destravar, pra aliviar pressão. */
    fun janelaPorta(ctx: Context): Boolean = prefs(ctx).getBoolean("win_door", false)
    fun setJanelaPorta(ctx: Context, v: Boolean) { prefs(ctx).edit().putBoolean("win_door", v).apply() }
    /** v219: posição salva dos botões flutuantes (offset do canto inferior-direito, em px). */
    fun navFloaterX(ctx: Context): Int = prefs(ctx).getInt("navf_x", (16 * ctx.resources.displayMetrics.density).toInt())
    fun navFloaterY(ctx: Context): Int = prefs(ctx).getInt("navf_y", (90 * ctx.resources.displayMetrics.density).toInt())
    fun setNavFloaterPos(ctx: Context, x: Int, y: Int) { prefs(ctx).edit().putInt("navf_x", x).putInt("navf_y", y).apply() }

    /** v216: desabilitar o aviso de "não pode usar com o carro andando" (UXR). OFF por padrão —
     *  liga pelo gatilho do menu oculto, independente do freeform novo. */
    fun uxrOff(ctx: Context): Boolean = prefs(ctx).getBoolean("uxr_off", false)
    fun setUxrOff(ctx: Context, v: Boolean) { prefs(ctx).edit().putBoolean("uxr_off", v).apply() }

    /** v215: freeform NOVO (ActivityOptions + backdrop). OFF por padrão — liga pelo gatilho do menu oculto.
     *  Com OFF, o comportamento é idêntico ao da v214 (conversão por am start/task resize). */
    fun freeformNovo(ctx: Context): Boolean = prefs(ctx).getBoolean("freeform_novo", false)
    fun setFreeformNovo(ctx: Context, v: Boolean) { prefs(ctx).edit().putBoolean("freeform_novo", v).apply() }

    /** Quanto o vidro abre (ms de movimento ≈ tamanho da fresta). 300..3000, padrão 900. (legado/fallback) */
    fun janelaAberturaMs(ctx: Context): Int = prefs(ctx).getInt("win_door_ms", 900).coerceIn(300, 3000)
    fun setJanelaAberturaMs(ctx: Context, ms: Int) { prefs(ctx).edit().putInt("win_door_ms", ms.coerceIn(300, 3000)).apply() }
    /** Quanto o vidro abre, em % (10..100, de 10 em 10). Padrão 30%. */
    fun janelaAberturaPct(ctx: Context): Int = prefs(ctx).getInt("win_door_pct", 30).coerceIn(10, 100).let { (it / 10) * 10 }
    fun setJanelaAberturaPct(ctx: Context, pct: Int) { prefs(ctx).edit().putInt("win_door_pct", pct.coerceIn(10, 100).let { (it / 10) * 10 }).apply() }
    /** Câmera traseira/lateral automática ao ligar a seta. */
    fun camSeta(ctx: Context): Boolean = prefs(ctx).getBoolean("cam_signal", false)
    fun setCamSeta(ctx: Context, v: Boolean) { prefs(ctx).edit().putBoolean("cam_signal", v).apply() }
    /** Botões flutuantes de navegação ligados. */
    fun navFloater(ctx: Context): Boolean = prefs(ctx).getBoolean("nav_floater", false)
    fun setNavFloater(ctx: Context, v: Boolean) { prefs(ctx).edit().putBoolean("nav_floater", v).apply() }
    /** Conjunto de botões: "nav" (voltar+home+multitarefas) ou "close" (fechar apps abertos). */
    fun navModo(ctx: Context): String = prefs(ctx).getString("nav_modo", "nav") ?: "nav"
    fun setNavModo(ctx: Context, m: String) { prefs(ctx).edit().putString("nav_modo", m).apply() }
    /** v239: tamanho dos botões flutuantes em % (60..180) e cor de fundo (ARGB). */
    fun navTam(ctx: Context): Int = prefs(ctx).getInt("nav_tam", 100).coerceIn(60, 180)
    fun setNavTam(ctx: Context, v: Int) { prefs(ctx).edit().putInt("nav_tam", v.coerceIn(60, 180)).apply() }
    fun navCor(ctx: Context): Int = prefs(ctx).getInt("nav_cor", 0xCC1C2430.toInt())
    fun setNavCor(ctx: Context, v: Int) { prefs(ctx).edit().putInt("nav_cor", v).apply() }

    /** Pede ao servidor permissão pra remover o Device Owner. true se autorizado (uso único). */
    fun requestRemoval(ctx: Context): Boolean {
        return try {
            val resp = httpPostJson(SERVER + "/api/removal", "{\"id\":\"${carId(ctx)}\"}") ?: return false
            JSONObject(resp).optBoolean("allowed", false)
        } catch (e: Exception) { false }
    }

    /** Reporta ao painel o resultado de um comando (ex.: set-do) e o estado atual de Device Owner. */
    fun reportCmdResult(ctx: Context, type: String, ok: Boolean, detail: String, info: String = ""): Boolean {
        return try {
            val o = JSONObject()
            o.put("id", carId(ctx)); o.put("type", type); o.put("ok", ok); o.put("do", AdbShell.isDeviceOwner(ctx))
            o.put("detail", detail.replace("\n", " ").take(400))
            if (info.isNotBlank()) o.put("info", info.take(3000))
            val body = o.toString()
            httpPostJson(SERVER + "/api/cmd-result", body) != null
        } catch (e: Exception) { false }
    }

    /**
     * O BYD zera a whitelist de inicialização automática a cada instalação, então, depois que o app
     * se atualiza, ele some do auto-start. Isto re-habilita sozinho (silencioso, via ADB) uma vez por
     * versão nova. Em carro sem depuração (ex.: Sealion) desiste após algumas tentativas, sem travar.
     */
    fun ensureAutostartAfterUpdate(ctx: Context) {
        try {
            if (!autostartAllowed(ctx)) return   // só BYD simples

            // Garante o serviço de acessibilidade ligado (idempotente): é ele que, uma vez ativo,
            // religa o início automático sozinho a cada atualização futura (sobrevive ao update).
            if (!AutostartService.isEnabled(ctx)) AdbShell.enableAccessibilityService(ctx)

            val vc = ownVersionCode(ctx)
            if (prefs(ctx).getInt("autostartVc", -1) == vc) return      // já re-habilitado nesta versão
            val tries = prefs(ctx).getInt("autostartTries_$vc", 0)
            if (tries >= 4) return                                       // desiste nesta versão
            prefs(ctx).edit().putInt("autostartTries_$vc", tries + 1).apply()
            val shellOk = AdbShell.enableAutostart(ctx).ok               // reforço por whitelist
            BydAutostart.trySet(ctx, true)                               // reforço por API de hardware
            if (shellOk) prefs(ctx).edit().putInt("autostartVc", vc).apply()
        } catch (e: Exception) {}
    }

    /**
     * Executa um comando vindo do painel. Hoje: "set-do" (setar Device Owner via ADB local).
     * Roda em thread de fundo; sempre reporta o resultado ao painel.
     */
    fun runCommand(ctx: Context, cmd: String) {
        when (cmd) {
            "set-do" -> {
                val r = AdbShell.setDeviceOwner(ctx)
                // Só BYD simples: liga a acessibilidade (que religa o início automático).
                if (r.ok && autostartAllowed(ctx)) AdbShell.enableAccessibilityService(ctx)
                reportCmdResult(ctx, "set-do", r.ok, if (r.ok) "" else r.reason, r.info)
                // v172: registra a tentativa no Diagnóstico (com as contas/administradores que bloquearam)
                if (!r.ok && r.info.isNotBlank()) try { CrashReport.send(ctx, "info", "DEVICE OWNER — tentativa pelo painel FALHOU\n${r.info}") } catch (_: Throwable) {}
            }
            "remove-do" -> {
                // Auto-remoção do Device Owner (clearDeviceOwnerApp). dpm remove-active-admin não serve
                // num app de release. Útil nos Chery: tira o nosso DO pra instalar o JConfig pelo site deles.
                val r = DoCtl.clear(ctx)
                reportCmdResult(ctx, "remove-do", r.startsWith("device owner removido"), if (r.startsWith("device owner removido")) "" else r)
            }
            "enable-autostart" -> {
                if (!autostartAllowed(ctx)) {
                    reportCmdResult(ctx, "enable-autostart", false, "não aplicável: ${grupo(ctx)} (só BYD simples)")
                } else {
                    val a = AdbShell.enableAccessibilityService(ctx)
                    val s = AdbShell.enableAutostart(ctx)
                    BydAutostart.trySet(ctx, true)
                    if (AutostartService.isEnabled(ctx)) AutostartService.requestEnable(ctx)
                    val ok = a.ok || s.ok
                    reportCmdResult(ctx, "enable-autostart", ok,
                        if (ok) "a11y=${a.ok} shell=${s.ok}" else a.reason.ifBlank { s.reason })
                }
            }
        }
    }

    /** Pacotes listados no catálogo (os apps da loja). Não inclui o instalador do Android (entrada com lock_url). */
    fun catalogPackages(): List<String> {
        return try {
            val json = catalogJson() ?: return emptyList()
            val arr = JSONObject(json).optJSONArray("apps") ?: return emptyList()
            val out = ArrayList<String>()
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val p = o.optString("package").trim()
                if (p.isNotEmpty() && o.optString("lock_url").trim().isEmpty()) out.add(p)
            }
            out
        } catch (e: Exception) { emptyList() }
    }

    // ---- troca do instalador do Android (Unlock <-> Package Installer Lock) ----
    /** Entrada do catálogo que tem "lock_url": pacote, link do Unlock (destrava) e do Lock (instalador original da BYD). */
    data class InstallerSwap(val pkg: String, val unlockUrl: String, val lockUrl: String)
    fun installerSwap(): InstallerSwap? {
        return try {
            val arr = JSONObject(catalogJson() ?: return null).optJSONArray("apps") ?: return null
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val lock = o.optString("lock_url").trim()
                if (lock.isNotEmpty()) return InstallerSwap(o.optString("package").trim(), o.optString("url").trim(), lock)
            }
            null
        } catch (e: Exception) { null }
    }

    /** Tamanho do APK instalado de um pacote (-1 se não instalado). */
    fun installedApkSize(ctx: Context, pkg: String): Long = try {
        java.io.File(ctx.packageManager.getApplicationInfo(pkg, 0).sourceDir).length()
    } catch (e: Exception) { -1L }

    /** Tamanho de um arquivo no servidor (HEAD). -1 se falhar. */
    fun remoteSize(urlStr: String): Long {
        var url = urlStr; var redirects = 0
        return try {
            while (redirects < 6) {
                val c = (URL(url).openConnection() as HttpURLConnection).apply {
                    requestMethod = "HEAD"; instanceFollowRedirects = false; connectTimeout = 15000; readTimeout = 20000
                }
                val code = c.responseCode
                if (code in 300..399) { val loc = c.getHeaderField("Location"); c.disconnect(); if (loc.isNullOrBlank()) return -1; url = loc; redirects++; continue }
                val n = if (code == 200) c.contentLengthLong else -1L
                c.disconnect(); return n
            }
            -1L
        } catch (e: Exception) { -1L }
    }

    /** true se o instalador instalado hoje é o Unlock (o que libera apps de terceiros). null = não deu pra saber. */
    fun installerUnlocked(ctx: Context, swap: InstallerSwap): Boolean? {
        val cur = installedApkSize(ctx, swap.pkg); if (cur <= 0) return null
        val unlock = remoteSize(swap.unlockUrl); if (unlock <= 0) return null
        return cur == unlock
    }

    /**
     * Carro travado: se o instalador atual é o Unlock, instala por cima o Package Installer Lock (o da BYD, que bloqueia
     * apps de terceiros). Só com Device Owner. Se já está travado (ou é outro instalador), não faz nada.
     */
    fun lockInstallerIfUnlocked(ctx: Context): Boolean {
        val dpm = ctx.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
        if (!dpm.isDeviceOwnerApp(ctx.packageName)) return false
        val swap = installerSwap() ?: return false
        if (installerUnlocked(ctx, swap) != true) return false
        return Updater.installFromUrl(ctx, swap.lockUrl, swap.pkg)
    }

    /** Aplica o bloqueio de um carro revogado: troca o instalador pelo Lock e, se pedido, apaga os apps da loja. */
    fun applyRevoke(ctx: Context, wipe: Boolean) {
        try { lockInstallerIfUnlocked(ctx) } catch (e: Exception) {}
        if (wipe) try { uninstallAll(ctx) } catch (e: Exception) {}
    }

    /** Remove do carro os apps da loja já instalados (requer Device Owner). */
    fun uninstallAll(ctx: Context) {
        val dpm = ctx.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
        if (!dpm.isDeviceOwnerApp(ctx.packageName)) return
        val pm = ctx.packageManager
        for (pkg in catalogPackages()) {
            if (pkg == ctx.packageName) continue
            val installed = try { pm.getPackageInfo(pkg, 0); true } catch (e: Exception) { false }
            if (!installed) continue
            try {
                val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                    (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
                val pi = PendingIntent.getBroadcast(ctx, pkg.hashCode(),
                    Intent("com.euler.catalog.UNINSTALL_RESULT").setPackage(ctx.packageName), flags)
                pm.packageInstaller.uninstall(pkg, pi.intentSender)
            } catch (e: Exception) { /* ignora */ }
        }
    }

    // ---- HTTP ----
    fun httpGet(urlStr: String, connectMs: Int = 15000, readMs: Int = 20000): String? {
        var url = urlStr; var redirects = 0
        while (redirects < 6) {
            val c = (URL(url).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false; connectTimeout = connectMs; readTimeout = readMs
            }
            val code = c.responseCode
            if (code in 300..399) { val loc = c.getHeaderField("Location"); c.disconnect(); if (loc.isNullOrBlank()) return null; url = loc; redirects++; continue }
            try { return if (code == 200) c.inputStream.bufferedReader().use { it.readText() } else null } finally { c.disconnect() }
        }
        return null
    }

    fun httpPostJson(urlStr: String, body: String): String? {
        return try {
            val c = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"; doOutput = true; instanceFollowRedirects = true
                connectTimeout = 15000; readTimeout = 20000
                setRequestProperty("Content-Type", "application/json")
            }
            c.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val code = c.responseCode
            val txt = (if (code in 200..299) c.inputStream else c.errorStream)?.bufferedReader()?.use { it.readText() }
            c.disconnect()
            if (code in 200..299) txt else null
        } catch (e: Exception) { null }
    }
}
