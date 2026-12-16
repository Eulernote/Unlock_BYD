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

    /** Tabela de IDs (vinda da SDK DesaySV que o JConfig usa). */
    val LEITURAS = listOf(
        Item("Bateria % (SOC)", M_NEW_ENERGY, 0),
        Item("Bateria % (mostrada)", M_NEW_ENERGY, 44),
        Item("Bateria % (BMS)", M_NEW_ENERGY, 10),
        Item("Odômetro total", M_NEW_ENERGY, 46),
        Item("Quilometragem elétrica", M_NEW_ENERGY, 54),
        Item("Quilometragem mostrada", M_NEW_ENERGY, 42),
        Item("Modo de força (HCU)", M_NEW_ENERGY, 9),
        Item("Regeneração", M_NEW_ENERGY, 64),
        Item("Velocidade", M_READONLY, 0),
        Item("Motor ligado", M_READONLY, 74),
        Item("Autonomia (km)", M_READONLY, 72),
        Item("Autonomia total", M_READONLY, 120),
        Item("Gasolina %", M_READONLY, 68),
        Item("Porta motorista", M_READONLY, 15),
        Item("Porta passageiro", M_READONLY, 16),
        Item("Porta traseira esq.", M_READONLY, 17),
        Item("Porta traseira dir.", M_READONLY, 18),
        Item("Porta-malas", M_READONLY, 19),
        Item("Pisca-alerta", M_READONLY, 79),
        Item("Freio", M_READONLY, 80),
        Item("Ar ligado", M_HVAC, 18),
        Item("Temperatura externa", M_HVAC, 19),
        Item("Temp. motorista", M_HVAC, 10),
        Item("Temp. definida motorista", M_HVAC, 76),
        Item("Ventilação", M_HVAC, 12),
        Item("Ventilação definida", M_HVAC, 77),
        Item("Trava (CAR_LOCK_ID)", M_CAR_SETTING, 57),
        Item("Trava da central (IVI_LOCK)", M_CAR_SETTING, 169),
        Item("Auto-trava", M_CAR_SETTING, 2),
        Item("Posição das portas", M_CAR_SETTING, 29),
        Item("Vidro diant. esq.", M_CAR_SETTING, 100),
        Item("Vidro diant. dir.", M_CAR_SETTING, 101),
        Item("Vidro tras. esq.", M_CAR_SETTING, 102),
        Item("Vidro tras. dir.", M_CAR_SETTING, 103),
        Item("Bloqueio de vidros", M_CAR_SETTING, 168)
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

    fun texto(v: IntArray?): String = when {
        v == null -> "sem resposta"
        v.isEmpty() -> "vazio"
        v.size == 1 -> v[0].toString()
        else -> v.joinToString(",", "[", "]")
    }

    // ---------- Cluster (CarLan) ----------

    /**
     * Pede ao cluster a área de navegação, como o JConfig faz antes de abrir um app na tela do painel.
     * Usa as classes da própria central (VDNaviDisplayCluster), por reflexão.
     * Devolve "ok" ou o motivo da falha.
     */
    fun clusterHandshake(ctx: Context, mostrar: Boolean): String = try {
        val cls = Class.forName("com.desaysv.ivi.vdb.event.id.carlan.bean.VDNaviDisplayCluster")
        val o = cls.getConstructor().newInstance()
        fun s(m: String, v: Any) {
            val mm = cls.methods.firstOrNull { it.name == m && it.parameterTypes.size == 1 } ?: return
            mm.invoke(o, if (mm.parameterTypes[0] == String::class.java) v.toString() else v)
        }
        s("setNaviFrontDeskStatus", "true")
        s("setDisplayCluster", if (mostrar) "true" else "false")
        s("setPerspective", 0)
        s("setPerspectiveResult", "false")
        s("setRequestDisplayNaviArea", if (mostrar) "false" else "true")
        val ev = cls.methods.first { it.name == "createEvent" && it.parameterTypes.size == 2 }
            .invoke(null, EV_NAVI_TO_CLUSTER, o) as Parcelable
        if (binder(ctx, Svc.CAR_LAN) == null) "CarLan indisponível"
        else { setParcelable(ctx, Svc.CAR_LAN, ev); "ok" }
    } catch (t: Throwable) { "${(t.cause ?: t).javaClass.simpleName}: ${(t.cause ?: t).message}" }
}

/** v232: telemetria do Chery pelo CarInfo — só preenche o que o android.car não trouxe. */
fun DesayBus.telemetria(ctx: Context, o: org.json.JSONObject) {
    if (!disponivel(ctx)) return
    fun pct(v: Int?): Double? = when {
        v == null -> null
        v in 0..100 -> v.toDouble()
        v in 101..1000 -> v / 10.0
        else -> null
    }
    if (!o.has("soc")) {
        val s = pct(lerInt(ctx, M_NEW_ENERGY, 44)) ?: pct(lerInt(ctx, M_NEW_ENERGY, 0)) ?: pct(lerInt(ctx, M_NEW_ENERGY, 10))
        s?.let { o.put("soc", it); o.put("socSrc", "desay") }
    }
    if (!o.has("odo")) lerInt(ctx, M_NEW_ENERGY, 46)?.let { if (it in 1 until 2_000_000) o.put("odo", it) }
    if (!o.has("range")) lerInt(ctx, M_READONLY, 72)?.let { if (it in 0 until 2000) o.put("range", it) }
    if (!o.has("rangeTot")) lerInt(ctx, M_READONLY, 120)?.let { if (it in 1 until 3000) o.put("rangeTot", it) }
    if (!o.has("gas")) pct(lerInt(ctx, M_READONLY, 68))?.let { o.put("gas", it) }
    if (!o.has("kmh")) lerInt(ctx, M_READONLY, 0)?.let { if (it in 0 until 300) o.put("kmh", it) }
    lerInt(ctx, M_HVAC, 18)?.let { o.put("ac", if (it > 0) 1 else 0) }
    o.put("via", (o.optString("via", "").let { if (it.isBlank()) "" else "$it+" }) + "desay")
}
