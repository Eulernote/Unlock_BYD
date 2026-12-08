package com.euler.catalog

import android.app.Activity
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.text.InputType
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import kotlin.concurrent.thread

/**
 * Modo Técnico (v187) — tela única com os dois papéis.
 * CELULAR do técnico: sincroniza a coletânea do R2 e serve na rede local (hotspot).
 * CARRO: liga "buscar no celular do técnico" e detecta o IP do celular (gateway do hotspot).
 */
class TecActivity : Activity() {

    @Volatile private var syncing = false
    @Volatile private var cancelReq = false
    private lateinit var syncStatus: TextView
    private lateinit var serverStatus: TextView
    private lateinit var btnSync: Button
    private lateinit var btnServer: Button
    private lateinit var carInfo: TextView

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(18), dp(18), dp(28))
        }

        root.addView(title("Modo Técnico"))
        root.addView(hint("Mande os apps pro carro pela rede local, sem gastar a internet. O celular baixa a coletânea uma vez; o carro pega dele no hotspot."))

        // ---------------- CELULAR DO TÉCNICO ----------------
        root.addView(section("📲 Este celular (técnico)"))
        root.addView(hint("Faça isto no Wi-Fi de casa: sincronize a coletânea e deixe o servidor ligado quando for atender o carro."))

        btnSync = button("Sincronizar coletânea") { onSync() }
        root.addView(btnSync)
        syncStatus = mono("")
        root.addView(syncStatus)

        btnServer = button(serverLabel()) { onToggleServer() }
        root.addView(btnServer)
        serverStatus = mono("")
        root.addView(serverStatus)

        // ---------------- NO CARRO ----------------
        root.addView(section("🚗 Neste carro"))
        root.addView(hint("Ligue para o carro buscar os apps no celular do técnico. Se não achar o celular, ele baixa do servidor normal."))

        val sw = Switch(this).apply {
            text = "Buscar no celular do técnico"
            setTextColor(Color.WHITE)
            isChecked = TecMode.isOn(this@TecActivity)
            setOnCheckedChangeListener { _, checked ->
                TecMode.enableCar(applicationContext, checked)
                refreshCar()
            }
        }
        root.addView(sw)

        root.addView(hint("IP do celular (deixe vazio para detectar sozinho pelo hotspot):"))
        val ipField = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_PHONE
            hint = "automático"
            setTextColor(Color.WHITE)
            setHintTextColor(Color.parseColor("#9AA0A6"))
            setText(TecMode.manualIp(this@TecActivity))
        }
        root.addView(ipField)

        root.addView(button("Salvar IP e detectar") {
            TecMode.setManualIp(applicationContext, ipField.text.toString())
            TecMode.refresh(applicationContext)
            refreshCar()
        })
        root.addView(button("Testar conexão com o celular") { onTest() })

        carInfo = mono("")
        root.addView(carInfo)
        refreshCar()
        refreshServerStatus()

        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#0E1117"))
            addView(root)
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT)
        }
        setContentView(scroll)
    }

    // ---------------- ações ----------------

    private fun onSync() {
        if (syncing) { cancelReq = true; btnSync.text = "Cancelando…"; return }
        syncing = true; cancelReq = false
        btnSync.text = "Cancelar sincronização"
        syncStatus.text = "Iniciando…"
        thread {
            val r = try {
                TecSync.sync(applicationContext, cancel = { cancelReq }) { msg ->
                    runOnUiThread { syncStatus.text = msg }
                }
            } catch (e: Throwable) {
                TecSync.Result(0, 0, 0, 0, "Erro: ${e.message}")
            }
            runOnUiThread {
                syncing = false
                btnSync.text = "Sincronizar coletânea"
                syncStatus.text = r.detalhe
            }
        }
    }

    private fun onToggleServer() {
        if (TecServer.isRunning()) {
            TecServerService.stop(applicationContext)
        } else {
            TecServerService.start(applicationContext)
        }
        // pequena espera para o estado estabilizar
        btnServer.postDelayed({ btnServer.text = serverLabel(); refreshServerStatus() }, 400)
    }

    private fun onTest() {
        val ip = TecMode.resolvedIp(applicationContext)
        if (ip.isNullOrBlank()) { carInfo.text = "Sem IP. Conecte o carro no hotspot do celular ou digite o IP."; return }
        carInfo.text = "Testando $ip…"
        thread {
            val url = "http://$ip:${TecMode.PORT}/catalog.json"
            val ok = try { Store.httpGet(url) != null } catch (_: Throwable) { false }
            runOnUiThread {
                carInfo.text = if (ok) "✅ Conectado no celular ($ip). O carro vai baixar daqui."
                else "❌ Não respondeu em $ip:${TecMode.PORT}. Ligue o servidor no celular e confira o hotspot."
            }
        }
    }

    private fun refreshCar() {
        val on = TecMode.isOn(applicationContext)
        val ip = TecMode.resolvedIp(applicationContext)
        val sb = StringBuilder()
        sb.append(if (on) "Modo Técnico: LIGADO neste carro\n" else "Modo Técnico: desligado\n")
        sb.append("IP do celular: ").append(ip ?: "(não detectado — conecte no hotspot)")
        carInfo.text = sb.toString()
    }

    private fun refreshServerStatus() {
        val ips = TecMode.localIps()
        val sb = StringBuilder()
        sb.append(if (TecServer.isRunning()) "Servidor: LIGADO\n" else "Servidor: desligado\n")
        if (ips.isNotEmpty()) {
            sb.append("Endereço deste celular:\n")
            for (ip in ips) sb.append("  http://$ip:${TecMode.PORT}\n")
        } else sb.append("Ligue o hotspot para aparecer o endereço.")
        serverStatus.text = sb.toString()
    }

    private fun serverLabel(): String = if (TecServer.isRunning()) "Desligar servidor" else "Ligar servidor"

    // ---------------- helpers de UI ----------------

    private fun title(t: String) = TextView(this).apply {
        text = t; textSize = 22f; setTypeface(typeface, Typeface.BOLD)
        setTextColor(Color.WHITE); setPadding(0, 0, 0, dp(6))
    }

    private fun section(t: String) = TextView(this).apply {
        text = t; textSize = 17f; setTypeface(typeface, Typeface.BOLD)
        setTextColor(Color.parseColor("#8AB4F8")); setPadding(0, dp(18), 0, dp(6))
    }

    private fun hint(t: String) = TextView(this).apply {
        text = t; textSize = 13f; setTextColor(Color.parseColor("#9AA0A6")); setPadding(0, 0, 0, dp(8))
    }

    private fun mono(t: String) = TextView(this).apply {
        text = t; textSize = 13f; typeface = Typeface.MONOSPACE
        setTextColor(Color.parseColor("#E8EAED")); setPadding(dp(4), dp(6), dp(4), dp(10))
    }

    private fun button(t: String, onClick: () -> Unit) = Button(this).apply {
        text = t
        layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(6) }
        setOnClickListener { onClick() }
    }
}
