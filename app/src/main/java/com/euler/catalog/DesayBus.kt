package com.euler.catalog

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import android.os.Parcelable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * v232 — Cliente do barramento da DesaySV (Chery / Jaecoo / Omoda, Android 11).
 *
 * Os serviços de carro da DesaySV (CarInfo, CarLan, CarState…) falam a interface
 * "com.desaysv.ivi.vdb.IVDBus":  get = transação 1, set = transação 2.
 * Cada mensagem é um VDEvent: (int id, Bundle payload, int threadType, long time).
 *
 * CarInfo (ar, trava, vidros, bateria, odômetro…):
 *   ler     → get(VDEvent(MÓDULO, {CMD_ID: id}))           → payload "VALUE" (int[])
 *   escrever→ set(VDEvent(MÓDULO, {CMD_ID: id, VALUE: [v]}))
 *
 * Não usa nenhum código da DesaySV: o protocolo é montado à mão no Parcel.
 * Nunca chamar da thread principal (o bind espera o onServiceConnected, que chega nela).
 */
object DesayBus {
    const val DESCRIPTOR = "com.desaysv.ivi.vdb.IVDBus"
    private const val TX_GET = 1
    private const val TX_SET = 2

    // Módulos do CarInfo (VDEventCarInfo.MODULE_*)
    const val M_CAR_SETTING = 327681
    const val M_NEW_ENERGY = 327682
    const val M_READONLY = 327684
    const val M_HVAC = 327690

    // Evento da CarLan que pede ao painel de instrumentos (cluster) a área de navegação
    const val EV_NAVI_TO_CLUSTER = 721699

    enum class Svc(val pkg: String, val action: String) {
        CAR_INFO("com.desaysv.ivi.vds.carinfo", "action.desaysv.ivi.vds.carinfo.SERVICE"),
        CAR_LAN("com.desaysv.ivi.vds.carlan", "action.desaysv.ivi.vds.carlan.SERVICE"),
        CAR_STATE("com.desaysv.ivi.vds.carstate", "action.desaysv.ivi.vds.carstate.SERVICE")
    }

    /** Um item conhecido do CarInfo (nome amigável, módulo, id). */
    data class Item(val nome: String, val modulo: Int, val id: Int)

    const val M_VR = 327696
    const val M_METER_FAULT = 327697

    /**
     * v235: Tabela de itens (fonte: github.com/filpgame/jconfig-carbus, docs/carinfo-items.md —
     * confirmados num Jaecoo 7 PHEV SOP6; o nosso pode ser outro firmware, por isso a varredura mostra o cru).
     * Muitos itens têm VÁRIOS BYTES: ler o vetor inteiro (o 1º elemento sozinho é só o byte alto).
     */
    val LEITURAS = listOf(
        Item("Bateria % (2 bytes ÷100 no Jetour T2; 1 byte em outros)", M_NEW_ENERGY, 10),
        Item("Bateria % do painel (2 bytes ÷100)", M_NEW_ENERGY, 44),
        Item("Autonomia elétrica km (2 bytes)", M_NEW_ENERGY, 42),
        Item("Autonomia elétrica km (2 bytes, Jetour T2)", M_READONLY, 152),
        Item("Saúde da bateria %", M_NEW_ENERGY, 25),
        Item("Cabo de carga (0 solto, 1 plugado)", M_NEW_ENERGY, 26),
        Item("Modo de condução (0 Eco,1 Normal,2 Sport)", M_NEW_ENERGY, 4),
        Item("Fluxo de energia (0..20)", M_NEW_ENERGY, 8),
        Item("Km elétricos (4 bytes)", M_NEW_ENERGY, 54),
        Item("Km híbridos (4 bytes)", M_NEW_ENERGY, 50),
        Item("Limite de carga %", M_NEW_ENERGY, 61),
        Item("Regeneração (status)", M_NEW_ENERGY, 37),
        Item("Potência entrando na bateria (0,1 kW)", M_NEW_ENERGY, 108),
        Item("Velocidade km/h", M_READONLY, 0),
        Item("Ignição (1 desl,2 ACC,4 pronto)", M_READONLY, 13),
        Item("Marcha (1P 2R 3N 4D)", M_READONLY, 26),
        Item("Freio de mão (1 puxado)", M_READONLY, 75),
        Item("Motor ligado (1)", M_READONLY, 74),
        Item("Autonomia gasolina km (2 bytes)", M_READONLY, 72),
        Item("Gasolina % (2 bytes ÷10)", M_READONLY, 68),
        Item("Odômetro km (4 bytes)", M_READONLY, 71),
        Item("Bateria 12 V (2 bytes)", M_READONLY, 110),
        Item("Pneus (4 bytes × 1,373 kPa)", M_READONLY, 140),
        Item("Revisão km (bytes)", M_READONLY, 93),
        Item("Revisão dias (bytes)", M_READONLY, 94),
        Item("Velocímetro (2 bytes)", M_READONLY, 119),
        Item("Porta motorista", M_READONLY, 15),
        Item("Porta passageiro", M_READONLY, 16),
        Item("Porta traseira esq.", M_READONLY, 17),
        Item("Porta traseira dir.", M_READONLY, 18),
        Item("Porta-malas", M_READONLY, 19),
        Item("Pisca-alerta", M_READONLY, 79),
        Item("Ar: sistema (Jaecoo 1 = ligado; Jetour 0 = ligado)", M_HVAC, 18),
        Item("Ar: compressor A/C (1 ligado)", M_HVAC, 1),
        Item("Ar: automático (1)", M_HVAC, 4),
        Item("Ar: recirculação (0 = recircula)", M_HVAC, 8),
        Item("Ar: painel do ar aberto (bit 0)", M_HVAC, 9),
        Item("Temp. motorista (cru +15, ou ÷2 se > 31)", M_HVAC, 10),
        Item("Temp. passageiro (cru +15, ou ÷2 se > 31)", M_HVAC, 13),
        Item("Ventilação (1..10)", M_HVAC, 12),
        Item("Temp. externa ((cru÷2)−40)", M_HVAC, 19),
        Item("Vidro motorista (1 fechado, 2 aberto)", M_CAR_SETTING, 162),
        Item("Vidro 2 (1 fechado, 2 aberto)", M_CAR_SETTING, 163),
        Item("Vidro 3 (1 fechado, 2 aberto)", M_CAR_SETTING, 164),
        Item("Vidro 4 (1 fechado, 2 aberto)", M_CAR_SETTING, 165),
        Item("Chave em uso (1..4)", M_CAR_SETTING, 57),
        Item("Auto-trava (config.)", M_CAR_SETTING, 2),
        Item("Posição das portas", M_CAR_SETTING, 29),
        Item("Bloqueio de vidros", M_CAR_SETTING, 168),
        Item("Vidros combinados (175)", M_CAR_SETTING, 175),
        Item("Vidro diant. esq. (100)", M_CAR_SETTING, 100),
        Item("Vidro diant. dir. (101)", M_CAR_SETTING, 101),
        Item("Vidro tras. esq. (102)", M_CAR_SETTING, 102),
        Item("Vidro tras. dir. (103)", M_CAR_SETTING, 103),
        Item("Teto solar posição (1 fechado, 255 não tem)", M_CAR_SETTING, 6),
        Item("Tração (177: 2WD/4WD)", M_CAR_SETTING, 177),
        Item("Banco motorista: aquecimento", M_CAR_SETTING, 95),
        Item("Banco motorista: ventilação", M_CAR_SETTING, 93),
        Item("Voz: janela (VR 120)", M_VR, 120),
        Item("Voz: porta-malas (VR 121)", M_VR, 121),
        Item("Voz: teto solar posição (VR 123)", M_VR, 123)
    )

    private val binders = ConcurrentHashMap<Svc, IBinder>()
    private val conns = ConcurrentHashMap<Svc, ServiceConnection>()

    /** É uma central DesaySV (Chery/Jaecoo/Omoda)? */
    fun isDesay(): Boolean =
        android.os.Build.MANUFACTURER.contains("desay", true) || android.os.Build.MODEL.contains("desay", true) ||
        Platform.prop("ro.product.manufacturer").contains("desay", true)

    fun disponivel(ctx: Context, s: Svc = Svc.CAR_INFO): Boolean = binder(ctx, s) != null

    /** Liga (uma vez) e devolve o binder do serviço, ou null. */
    @Synchronized
    fun binder(ctx: Context, s: Svc, esperaMs: Long = 2500): IBinder? {
        binders[s]?.let { if (it.isBinderAlive) return it else binders.remove(s) }
        if (Looper.myLooper() == Looper.getMainLooper()) return null
        val app = ctx.applicationContext
        val latch = CountDownLatch(1)
        val conn = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                if (service != null) binders[s] = service
                latch.countDown()
            }
            override fun onServiceDisconnected(name: ComponentName?) { binders.remove(s) }
            override fun onBindingDied(name: ComponentName?) { binders.remove(s); conns.remove(s) }
        }
        val ok = try {
            app.bindService(Intent(s.action).setPackage(s.pkg), conn, Context.BIND_AUTO_CREATE)
        } catch (_: Throwable) { false }
        if (!ok) { try { app.unbindService(conn) } catch (_: Throwable) {}; return null }
        conns[s]?.let { old -> try { app.unbindService(old) } catch (_: Throwable) {} }
        conns[s] = conn
        latch.await(esperaMs, TimeUnit.MILLISECONDS)
        return binders[s]
    }

    private fun escreverEvento(p: Parcel, id: Int, payload: Bundle?) {
        p.writeInterfaceToken(DESCRIPTOR)
        p.writeInt(1)                 // VDEvent != null
        p.writeInt(id)                // mId
        p.writeBundle(payload)        // mPayload
        p.writeInt(0)                 // mThreadType = MAIN_THREAD
        p.writeLong(System.currentTimeMillis())
    }

    /** get cru: devolve o payload da resposta (ou null). */
    fun get(ctx: Context, s: Svc, id: Int, payload: Bundle?): Bundle? {
        val b = binder(ctx, s) ?: return null
        val data = Parcel.obtain(); val reply = Parcel.obtain()
        return try {
            escreverEvento(data, id, payload)
            b.transact(TX_GET, data, reply, 0)
            reply.readException()
            if (reply.readInt() == 0) null else {
                reply.readInt()                                  // id
                val bundle = reply.readBundle(DesayBus::class.java.classLoader)
                bundle
            }
        } finally { data.recycle(); reply.recycle() }
    }

    /** set cru. */
    fun set(ctx: Context, s: Svc, id: Int, payload: Bundle?) {
        val b = binder(ctx, s) ?: throw IllegalStateException("serviço ${s.pkg} indisponível")
        val data = Parcel.obtain(); val reply = Parcel.obtain()
        try {
            escreverEvento(data, id, payload)
            b.transact(TX_SET, data, reply, 0)
            reply.readException()
        } finally { data.recycle(); reply.recycle() }
    }

    /** set de um VDEvent já montado (objeto Parcelable de uma classe da própria central). */
    fun setParcelable(ctx: Context, s: Svc, evento: Parcelable) {
        val b = binder(ctx, s) ?: throw IllegalStateException("serviço ${s.pkg} indisponível")
        val data = Parcel.obtain(); val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(DESCRIPTOR)
            data.writeInt(1)
            evento.writeToParcel(data, 0)
            b.transact(TX_SET, data, reply, 0)
            reply.readException()
        } finally { data.recycle(); reply.recycle() }
    }

    // ---------- CarInfo ----------

    /** Lê um item do CarInfo. Devolve o vetor VALUE, ou null se o serviço não respondeu. */
    fun ler(ctx: Context, modulo: Int, id: Int): IntArray? = try {
        val p = Bundle().apply { putInt("CMD_ID", id) }
        get(ctx, Svc.CAR_INFO, modulo, p)?.getIntArray("VALUE")
    } catch (_: Throwable) { null }

    fun lerInt(ctx: Context, modulo: Int, id: Int): Int? = ler(ctx, modulo, id)?.firstOrNull()

    /** Escreve um item do CarInfo. Lança exceção se falhar. */
    fun escrever(ctx: Context, modulo: Int, id: Int, vararg valor: Int) {
        val p = Bundle().apply { putInt("CMD_ID", id); putIntArray("VALUE", valor) }
        set(ctx, Svc.CAR_INFO, modulo, p)
    }

    /** v235: o carro pode abrir o painel do ar dele depois de uma escrita; fecha gravando 2 no HVAC 9. */
    fun fecharPainelAr(ctx: Context): String = try {
        var fechou = false
        repeat(6) {
            val raw = lerInt(ctx, M_HVAC, 9)
            if (raw != null && raw and 1 == 1) { escrever(ctx, M_HVAC, 9, 2); fechou = true }
            Thread.sleep(500)
        }
        if (fechou) "fechei" else "não abriu"
    } catch (t: Throwable) { "erro ${t.javaClass.simpleName}" }

    // ---------- v237: controles (vidros, ar) ----------

    /** Jetour (T2…): a leitura do ar é invertida (HVAC 18: 0 = ligado, 1 = desligado). */
    fun isJetour(ctx: Context): Boolean =
        ctx.getSharedPreferences("ubyd", Context.MODE_PRIVATE).getString("model", "").orEmpty().contains("jetour", true)

    /** Ar ligado? Jaecoo: 18 = 1 ligado. Jetour: 18 = 0 ligado, 1 desligado. */
    fun arLigado(ctx: Context): Boolean? {
        val r = lerInt(ctx, M_HVAC, 18) ?: return null
        return if (isJetour(ctx)) when (r) { 0 -> true; 1 -> false; else -> null } else r == 1
    }

    /** Liga (true) ou desliga o ar: HVAC 18 = 1 liga, 2 desliga (igual nos dois carros). */
    fun ar(ctx: Context, ligar: Boolean): String = try {
        escrever(ctx, M_HVAC, 18, if (ligar) 1 else 2)
        Thread.sleep(2500)
        val agora = arLigado(ctx)
        fecharPainelAr(ctx)
        if (agora == ligar) "ok" else "ERRO o ar não mudou (leitura ${lerInt(ctx, M_HVAC, 18)})"
    } catch (t: Throwable) { "ERRO ${t.javaClass.simpleName}: ${t.message}" }

    /** Estado do ar para o painel (mesmo formato do BYD). */
    fun acJson(ctx: Context): org.json.JSONObject? {
        if (!disponivel(ctx)) return null
        val on = arLigado(ctx) ?: return null
        val o = org.json.JSONObject().put("t", "ac").put("on", on)
        DesayDec.tempCabine(lerInt(ctx, M_HVAC, 10))?.let { o.put("temp", Math.round(it).toInt()) }
        lerInt(ctx, M_HVAC, 12)?.takeIf { it in 0..10 }?.let { o.put("fan", it) }
        return o
    }

    /** Vidros (CAR_SETTING 162..165): escrever 2 abre, 1 fecha (motorista confirmado no Jetour T2). Não há "parar". */
    fun vidros(ctx: Context, abrir: Boolean): String = try {
        val alvo = if (abrir) 2 else 1
        val antes = (162..165).map { lerInt(ctx, M_CAR_SETTING, it) }
        if (antes.none { it == 1 || it == 2 }) "ERRO este carro não tem os itens de vidro"
        else {
            for ((k, id) in (162..165).withIndex()) if (antes[k] == 1 || antes[k] == 2) { escrever(ctx, M_CAR_SETTING, id, alvo); Thread.sleep(150) }
            "ok"
        }
    } catch (t: Throwable) { "ERRO ${t.javaClass.simpleName}: ${t.message}" }

    // ---------- v238: teto solar e cortina ----------
    /** Vidro do teto: CAR_SETTING 6 = 1 fechado, 11 aberto (255/0 = carro sem teto). */
    fun tetoAberto(ctx: Context): Boolean? = when (lerInt(ctx, M_CAR_SETTING, 6)) { 1 -> false; 11 -> true; else -> null }

    /** Vidro do teto: VR 123 = 11 abre, 1 fecha (confirmado no Jetour T2). Não mandar outro comando com ele andando. */
    fun teto(ctx: Context, abrir: Boolean): String = try {
        if (tetoAberto(ctx) == null) "ERRO este carro não tem teto solar"
        else { escrever(ctx, M_VR, 123, if (abrir) 11 else 1); "ok" }
    } catch (t: Throwable) { "ERRO ${t.javaClass.simpleName}: ${t.message}" }

    /** Cortina do teto: no Jetour T2 o VR 124 = 6 ABRE (ao contrário do jconfig-carbus); o 5 fechou só ~10% e
     *  parou — o comando de fechar ainda está sendo descoberto (estado em CAR_SETTING 10). */
    fun cortina(ctx: Context, abrir: Boolean): String = try {
        if (tetoAberto(ctx) == null) "ERRO este carro não tem teto solar"
        else { escrever(ctx, M_VR, 124, if (abrir) 6 else 5); "ok" }
    } catch (t: Throwable) { "ERRO ${t.javaClass.simpleName}: ${t.message}" }

    fun texto(v: IntArray?): String = when {
        v == null -> "sem resposta"
        v.isEmpty() -> "vazio"
        v.size == 1 -> v[0].toString()
        else -> v.joinToString(",", "[", "]")
    }

    // ---------- Cluster (CarLan) ----------

    /**
     * v235: Entrega (ou devolve) a área de navegação do painel de instrumentos, na mesma sequência do
     * JConfig/jconfig-carbus: esconder → área 10 (NAVIGATION_DISPLAY_AREA) → mostrar. Para devolver: área 0.
     * Usa as classes da própria central (VDNaviDisplayCluster/VDNaviDisplayArea), por reflexão.
     * Devolve "ok" ou o motivo da falha.
     */
    const val EV_NAVI_AREA = 721702
    const val AREA_CENTRO = 0
    const val AREA_CLUSTER = 10

    private fun evento(cls: String, id: Int, setters: Map<String, Any>): Parcelable {
        val c = Class.forName(cls)
        val o = c.getConstructor().newInstance()
        for ((m, v) in setters) {
            val mm = c.methods.firstOrNull { it.name == m && it.parameterTypes.size == 1 } ?: continue
            mm.invoke(o, if (mm.parameterTypes[0] == String::class.java) v.toString() else v)
        }
        return c.methods.first { it.name == "createEvent" && it.parameterTypes.size == 2 }.invoke(null, id, o) as Parcelable
    }

    private fun sinalCluster(ctx: Context, mostrar: Boolean) = setParcelable(ctx, Svc.CAR_LAN, evento(
        "com.desaysv.ivi.vdb.event.id.carlan.bean.VDNaviDisplayCluster", EV_NAVI_TO_CLUSTER, mapOf(
            "setNaviFrontDeskStatus" to "true", "setDisplayCluster" to mostrar.toString(),
            "setPerspective" to 0, "setPerspectiveResult" to "false", "setRequestDisplayNaviArea" to (!mostrar).toString())))

    private fun sinalArea(ctx: Context, area: Int) = setParcelable(ctx, Svc.CAR_LAN, evento(
        "com.desaysv.ivi.vdb.event.id.carlan.bean.VDNaviDisplayArea", EV_NAVI_AREA, mapOf(
            "setNaviDisplayArea" to area, "setNaviDisplayAreaResult" to "true")))

    @Volatile private var clusterAnunciado = false

    fun clusterHandshake(ctx: Context, mostrar: Boolean): String = try {
        if (binder(ctx, Svc.CAR_LAN) == null) "CarLan indisponível"
        else {
            if (mostrar) {
                if (!clusterAnunciado) sinalCluster(ctx, false)
                sinalArea(ctx, AREA_CLUSTER)
                sinalCluster(ctx, true)
                clusterAnunciado = true
            } else {
                sinalArea(ctx, AREA_CENTRO)
            }
            "ok"
        }
    } catch (t: Throwable) { "${(t.cause ?: t).javaClass.simpleName}: ${(t.cause ?: t).message}" }
}

/** v235: decodificadores dos itens de vários bytes (mesma regra do jconfig-carbus). */
object DesayDec {
    private fun b(v: Int) = v and 0xFF
    /** 2 primeiros bytes big-endian; 1 elemento = ele mesmo. */
    fun w16(v: IntArray?): Int? = when { v == null || v.isEmpty() -> null; v.size == 1 -> v[0]; else -> (b(v[0]) shl 8) or b(v[1]) }
    /** todos os bytes big-endian (até 8); null se todos 0xFF (sem valor). */
    fun tudo(v: IntArray?): Long? {
        if (v == null || v.isEmpty() || v.size > 8) return null
        if (v.all { b(it) == 0xFF }) return null
        return v.fold(0L) { acc, x -> (acc shl 8) or b(x).toLong() }
    }
    fun socPainel(v: IntArray?): Double? = v?.takeIf { it.size >= 2 }?.let { w16(it) }?.takeIf { it in 0..10000 }?.let { it / 100.0 }
    fun autonomiaGas(v: IntArray?): Int? = w16(v)?.takeIf { it != 0xF000 && it in 1..5000 }
    fun autonomiaEle(v: IntArray?): Int? = w16(v)?.takeIf { it in 0 until 1023 }
    fun gasPct(v: IntArray?): Double? = when {
        v == null || v.isEmpty() -> null
        v.size >= 2 -> w16(v)?.takeIf { it in 0..1000 }?.let { it / 10.0 }
        else -> v[0].takeIf { it in 0..100 }?.toDouble()
    }
    fun odometro(v: IntArray?): Long? = v?.takeIf { it.size >= 4 }?.let { tudo(it.copyOf(4)) }?.takeIf { it in 1..2_000_000 }
    fun v12(v: IntArray?): Double? = v?.takeIf { it.size == 2 }?.let { (b(it[0]) * 256 + b(it[1])) }?.takeIf { it != 0xFFFF }
        ?.let { it / 1024.0 + 3.0 }?.takeIf { it in 6.0..20.0 }
    /** v236: ÷2 − 40 (Jetour T2: cru 137 = 28,5 °C, conferido no painel). */
    fun tempExterna(raw: Int?): Double? = raw?.takeIf { it in 1..254 }?.let { it / 2.0 - 40 }?.takeIf { it in -40.0..70.0 }
    /** v236: dois formatos — Jaecoo 7: cru+15 (cru 1..16); Jetour T2: cru÷2 (38 = 19 °C, 41 = 20,5 °C). */
    fun tempCabine(raw: Int?): Double? = when {
        raw == null -> null
        raw in 32..64 -> raw / 2.0
        raw in 0..16 -> (raw + 15).toDouble()
        else -> null
    }
    /** v236: bateria — 2 bytes ÷100 (Jetour T2: [23,199] = 60,9 %, painel 61 %) ou 1 byte já em %. */
    fun socBms(v: IntArray?): Double? = when {
        v == null || v.isEmpty() -> null
        v.size >= 2 -> w16(v)?.takeIf { it in 1..10000 }?.let { Math.round(it / 10.0) / 10.0 }
        else -> v[0].takeIf { it in 1..100 }?.toDouble()
    }
    /** v236: vidros (CAR_SETTING 162..165): 1 fechado, 2 aberto. */
    fun vidro(raw: Int?): String? = when (raw) { 1 -> "fechado"; 2 -> "aberto"; else -> null }
    fun pneusKpa(v: IntArray?): List<Double?>? = v?.takeIf { it.size >= 4 }?.take(4)?.map { r -> b(r).takeIf { it in 1..254 }?.let { Math.round(it * 1.373 * 10) / 10.0 } }
    fun marcha(raw: Int?): String? = when (raw) { 1 -> "P"; 2 -> "R"; 3 -> "N"; 4 -> "D"; else -> null }
    fun ignicao(raw: Int?): String? = when (raw) { 1 -> "desligado"; 2 -> "ACC"; 4 -> "pronto"; else -> null }

    /** Texto amigável de um item (para a varredura). */
    fun legivel(modulo: Int, id: Int, v: IntArray?): String {
        if (v == null) return ""
        val r = v.firstOrNull()
        return when (modulo to id) {
            DesayBus.M_NEW_ENERGY to 44 -> socPainel(v)?.let { "= $it %" }
            DesayBus.M_NEW_ENERGY to 42, DesayBus.M_READONLY to 152 -> autonomiaEle(v)?.let { "= $it km" }
            DesayBus.M_NEW_ENERGY to 10 -> socBms(v)?.let { "= $it %" }
            DesayBus.M_HVAC to 13 -> tempCabine(r)?.let { "= $it °C" }
            DesayBus.M_CAR_SETTING to 162, DesayBus.M_CAR_SETTING to 163, DesayBus.M_CAR_SETTING to 164, DesayBus.M_CAR_SETTING to 165 -> vidro(r)?.let { "= $it" }
            DesayBus.M_READONLY to 72 -> autonomiaGas(v)?.let { "= $it km" }
            DesayBus.M_READONLY to 68 -> gasPct(v)?.let { "= $it %" }
            DesayBus.M_READONLY to 71 -> odometro(v)?.let { "= $it km" }
            DesayBus.M_NEW_ENERGY to 54, DesayBus.M_NEW_ENERGY to 50 -> tudo(v)?.let { "= $it km" }
            DesayBus.M_READONLY to 93 -> tudo(v)?.let { "= $it km" }
            DesayBus.M_READONLY to 94 -> tudo(v)?.let { "= $it dias" }
            DesayBus.M_READONLY to 110 -> v12(v)?.let { "= ${Math.round(it * 100) / 100.0} V" }
            DesayBus.M_READONLY to 140 -> pneusKpa(v)?.let { "= ${it.joinToString(" / ") { k -> k?.toString() ?: "—" }} kPa (DE/DD/TE/TD)" }
            DesayBus.M_READONLY to 119 -> w16(v)?.let { "= $it km/h" }
            DesayBus.M_READONLY to 26 -> marcha(r)?.let { "= $it" }
            DesayBus.M_READONLY to 13 -> ignicao(r)?.let { "= $it" }
            DesayBus.M_HVAC to 10 -> tempCabine(r)?.let { "= $it °C" }
            DesayBus.M_HVAC to 19 -> tempExterna(r)?.let { "= $it °C" }
            DesayBus.M_NEW_ENERGY to 108 -> w16(v)?.takeIf { it != 0xFFFF }?.let { "= ${it / 10.0} kW" }
            else -> null
        }?.let { " $it" } ?: ""
    }
}

/**
 * v235: telemetria do Chery/Jaecoo/Omoda pelo CarInfo, com os bytes decodificados.
 * O CarInfo é a fonte do próprio painel do carro, então os valores dele SOBRESCREVEM os do android.car.
 */
fun DesayBus.telemetria(ctx: Context, o: org.json.JSONObject) {
    if (!disponivel(ctx)) return
    val d = DesayDec
    (d.socBms(ler(ctx, M_NEW_ENERGY, 10)) ?: d.socPainel(ler(ctx, M_NEW_ENERGY, 44)))
        ?.let { o.put("soc", it); o.put("socSrc", "desay") }
    // v236: autonomia elétrica — NE 42 (Jaecoo) ou READONLY 152 (Jetour T2: 88 km, conferido no painel)
    val r42 = d.autonomiaEle(ler(ctx, M_NEW_ENERGY, 42)); val r152 = d.autonomiaEle(ler(ctx, M_READONLY, 152))
    (r42?.takeIf { it > 0 } ?: r152?.takeIf { it > 0 } ?: r42 ?: r152)?.let { o.put("range", it) }
    d.autonomiaGas(ler(ctx, M_READONLY, 72))?.let { o.put("grange", it) }
    d.gasPct(ler(ctx, M_READONLY, 68))?.let { o.put("gas", Math.round(it * 10) / 10.0) }
    d.odometro(ler(ctx, M_READONLY, 71))?.let { o.put("odo", it) }
        ?: run {   // reserva: km elétricos + híbridos = odômetro (confirmado no carro do autor)
            val e = d.tudo(ler(ctx, M_NEW_ENERGY, 54)); val h = d.tudo(ler(ctx, M_NEW_ENERGY, 50))
            if (e != null && h != null && e + h in 1..2_000_000) o.put("odo", e + h)
        }
    lerInt(ctx, M_READONLY, 0)?.let { if (it in 0 until 300) o.put("kmh", it) }
    lerInt(ctx, M_NEW_ENERGY, 25)?.let { if (it in 1..100) o.put("soh", it) }
    lerInt(ctx, M_NEW_ENERGY, 26)?.let { if (it in 0..3) o.put("chg", if (it > 0) 1 else 0) }
    d.v12(ler(ctx, M_READONLY, 110))?.let { o.put("v12", Math.round(it * 100) / 100.0) }
    d.tempExterna(lerInt(ctx, M_HVAC, 19))?.let { o.put("otemp", it) }
    val ign = lerInt(ctx, M_READONLY, 13)
    if (ign in listOf(1, 2, 4)) { o.put("pwr", ign); o.put("acc", if (ign == 2 || ign == 4) 1 else 0); o.put("accSrc", "desay") }
    else lerInt(ctx, M_READONLY, 74)?.takeIf { it == 0 || it == 1 }?.let { o.put("acc", it); o.put("accSrc", "desay74") }   // v236: Jetour T2 não tem o 13
    // v236: vidros (só leitura) — [motorista, 2, 3, 4]: 1 fechado, 2 aberto
    val vid = (162..165).map { lerInt(ctx, M_CAR_SETTING, it) }
    if (vid.all { it == 1 || it == 2 }) o.put("vidros", org.json.JSONArray(vid.map { if (it == 2) 1 else 0 }))
    tetoAberto(ctx)?.let { o.put("teto", if (it) 1 else 0) }   // v238
    d.marcha(lerInt(ctx, M_READONLY, 26))?.let { o.put("gear", it) }
    arLigado(ctx)?.let { o.put("ac", if (it) 1 else 0) }   // v237: Jetour lê invertido
    d.tempCabine(lerInt(ctx, M_HVAC, 10))?.let { o.put("actemp", it) }
    d.pneusKpa(ler(ctx, M_READONLY, 140))?.let { p -> if (p.any { it != null }) o.put("tpms", org.json.JSONArray(p.map { it ?: org.json.JSONObject.NULL })) }
    val sk = d.tudo(ler(ctx, M_READONLY, 93)); val sd = d.tudo(ler(ctx, M_READONLY, 94))
    if (sk != null && sd != null && !(sk == 1000L && sd == 0L) && sk in 0..50_000 && sd in 0..1_500) { o.put("revKm", sk); o.put("revDias", sd) }
    o.put("via", (o.optString("via", "").let { if (it.isBlank()) "" else "$it+" }) + "desay")
}
