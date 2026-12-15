package com.euler.catalog

import android.content.Context
import android.net.wifi.WifiManager
import java.net.Inet4Address
import java.net.NetworkInterface

/**
 * Modo Técnico (v187).
 *
 * Objetivo: no serviço em campo, não baixar os ~GB de apps pela internet em cada carro.
 * O celular do técnico baixa a coletânea uma vez (em casa, no Wi-Fi) e serve os arquivos
 * na rede local (hotspot). O carro, com o Modo Técnico ligado, troca o endereço do servidor
 * (worker/R2) pelo endereço do celular e baixa tudo pela rede local — a instalação (extras,
 * trava FIFA×GTA etc.) continua exatamente igual, só muda DE ONDE o arquivo vem.
 *
 * Papel CARRO: liga "buscar no celular do técnico" e detecta o IP do celular. Quando o carro
 * está no hotspot do celular, o celular é o gateway da rede, então o IP é automático.
 *
 * Papel CELULAR: ver TecServer (serve os arquivos) e TecSync (baixa do R2). PORT é a porta usada.
 */
object TecMode {

    /** Porta do servidor local no celular do técnico. */
    const val PORT = 8787

    /**
     * Base ativa do celular do técnico (ex.: "http://192.168.43.1:8787") quando o Modo Técnico
     * está ligado NESTE carro; null quando desligado. Estático para o rewrite não depender de
     * Context (o download acontece em vários lugares). Preenchido no onCreate do app e ao ligar.
     */
    @Volatile
    var activeBase: String? = null

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("ubyd", Context.MODE_PRIVATE)

    // ---------- lado CARRO ----------

    /** Neste carro, buscar os arquivos no celular do técnico? */
    fun isOn(ctx: Context): Boolean = prefs(ctx).getBoolean("tec_on", false)

    /** IP do celular digitado à mão (vazio = detectar automático pelo gateway do hotspot). */
    fun manualIp(ctx: Context): String = (prefs(ctx).getString("tec_ip", "") ?: "").trim()

    fun setManualIp(ctx: Context, ip: String) {
        prefs(ctx).edit().putString("tec_ip", ip.trim()).apply()
        if (isOn(ctx)) activeBase = resolveBase(ctx)
    }

    /** Liga/desliga o Modo Técnico neste carro e recalcula a base ativa. */
    fun enableCar(ctx: Context, on: Boolean) {
        prefs(ctx).edit().putBoolean("tec_on", on).apply()
        activeBase = if (on) resolveBase(ctx) else null
    }

    /** Define a fonte da PRÓXIMA instalação sem persistir (usado pela escolha no botão "Instalar todos").
     *  true = celular do técnico (resolve o IP agora); false = loja/R2. */
    fun setSessionSource(ctx: Context, useTec: Boolean) {
        activeBase = if (useTec) resolveBase(ctx) else null
    }

    /** Recalcula a base (ex.: depois de conectar no hotspot). Retorna a base ou null. */
    fun refresh(ctx: Context): String? {
        activeBase = if (isOn(ctx)) resolveBase(ctx) else null
        return activeBase
    }

    /** Chamar no onCreate do app: restaura a base ativa a partir das prefs. */
    fun init(ctx: Context) {
        // v227: o "buscar no celular do técnico" não fica mais ligado para sempre (num hotspot comum
        // quebrava a loja). Vale só para a sessão do "Instalar todos" em que o técnico escolheu o celular.
        try { if (isOn(ctx)) prefs(ctx).edit().putBoolean("tec_on", false).apply() } catch (_: Throwable) {}
        activeBase = null
    }

    /** IP a usar: o manual, se houver; senão o gateway da rede atual (o celular no hotspot). */
    fun resolvedIp(ctx: Context): String? {
        val m = manualIp(ctx)
        if (m.isNotEmpty()) return m
        return gatewayIp(ctx)
    }

    private fun resolveBase(ctx: Context): String? {
        val ip = resolvedIp(ctx) ?: return null
        return "http://$ip:$PORT"
    }

    /** IP do gateway da rede Wi-Fi atual. No hotspot do celular, o gateway é o próprio celular. */
    @Suppress("DEPRECATION")
    fun gatewayIp(ctx: Context): String? {
        return try {
            val wm = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            val gw = wm.dhcpInfo?.gateway ?: 0
            if (gw == 0) null
            else "${gw and 0xff}.${(gw shr 8) and 0xff}.${(gw shr 16) and 0xff}.${(gw shr 24) and 0xff}"
        } catch (e: Throwable) { null }
    }

    /**
     * Troca o endereço do servidor (worker/R2) pelo do celular do técnico, mantendo o caminho.
     * Só age quando o Modo Técnico está ligado neste carro (activeBase != null) e a URL é do servidor.
     * Estático e sem Context de propósito (chamado nos vários pontos de download).
     */
    fun rewrite(url: String): String {
        val base = activeBase ?: return url
        return if (url.startsWith(Store.SERVER)) base + url.substring(Store.SERVER.length) else url
    }

    /** true se a URL foi reescrita para o celular (para o chamador saber que há fallback pro R2). */
    fun isRewritten(url: String): Boolean {
        val base = activeBase ?: return false
        return url.startsWith(base)
    }

    // ---------- lado CELULAR ----------

    /** IPs IPv4 locais deste aparelho (para mostrar na tela do técnico). Prioriza a rede do hotspot. */
    fun localIps(): List<String> {
        val out = ArrayList<String>()
        try {
            for (ni in NetworkInterface.getNetworkInterfaces()) {
                if (!ni.isUp || ni.isLoopback) continue
                for (addr in ni.inetAddresses) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        val h = addr.hostAddress ?: continue
                        // Hotspot do Android costuma ser 192.168.43.x / 192.168.x.x
                        if (h.startsWith("192.168") || h.startsWith("172.") || h.startsWith("10.")) out.add(0, h)
                        else out.add(h)
                    }
                }
            }
        } catch (_: Throwable) {}
        return out.distinct()
    }
}
