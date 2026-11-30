package com.euler.catalog

import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import android.os.IBinder
import android.os.IInterface

/**
 * CONTROLES DO CARRO — DiLink5 / DiLink100 (Song "Google", Android Automotive) — v134.
 *
 * No DiLink5 a via antiga (BYDAuto* + setBuffer) é NEGADA ("BYDAutoBodyworkDevice: permission deny").
 * O caminho certo (visto no Overdrive) é o serviço de propriedades do carro:
 *
 *   provider  content://com.byd.car.server.provider.CarServiceProvider
 *             → o cursor devolve, nos extras, um Parcelable "binder"
 *             → binder.queryLocalInterface("com.byd.car.property.ICarPropertyService")
 *   fallback  ServiceManager.getService("byd_car_property" | "byd_car_service")
 *
 * A v134 faz SÓ a SONDAGEM (read-only): descobre se o serviço existe, lista as transações do
 * ICarPropertyService e os IDs de propriedade (trava, ar, etc.). Com esses dados, a v135 implementa
 * trancar/destrancar/ar no DiLink5 com segurança. Nada aqui escreve no carro, e nada lança exceção.
 */
object CarCtl5 {
    const val PROVIDER = "content://com.byd.car.server.provider.CarServiceProvider"
    const val IFACE = "com.byd.car.property.ICarPropertyService"

    /** Tenta obter o IBinder do ICarPropertyService pelo provider (via app). null se não conseguir. */
    private fun binderViaProvider(ctx: Context, log: StringBuilder): IBinder? {
        return try {
            val res = ctx.applicationContext.contentResolver
            val cur: Cursor? = try { res.query(Uri.parse(PROVIDER), null, null, null, null) }
                catch (t: Throwable) { log.append("query falhou: ${t.javaClass.simpleName} ${t.message}\n"); null }
            if (cur == null) { log.append("provider não devolveu cursor\n"); return null }
            cur.use { c ->
                val extras: Bundle? = try { c.extras } catch (_: Throwable) { null }
                if (extras == null) { log.append("cursor sem extras\n"); return null }
                try { extras.classLoader = CarCtl5::class.java.classLoader } catch (_: Throwable) {}
                log.append("extras: ").append(try { extras.keySet().joinToString(",") } catch (_: Throwable) { "?" }).append('\n')
                val p = try {
                    @Suppress("DEPRECATION")
                    extras.getParcelable<android.os.Parcelable>("binder")
                } catch (t: Throwable) { log.append("getParcelable(binder): ${t.javaClass.simpleName}\n"); null }
                if (p == null) { log.append("sem parcelable 'binder'\n"); return null }
                binderFromParcelable(p, log)
            }
        } catch (t: Throwable) { log.append("provider erro: ${t.javaClass.simpleName} ${t.message}\n"); null }
    }

    /** Extrai o IBinder de dentro do Parcelable que o provider devolve (campo mBinder ou qualquer IBinder). */
    private fun binderFromParcelable(p: android.os.Parcelable, log: StringBuilder): IBinder? {
        return try {
            val f = try { p.javaClass.getDeclaredField("mBinder") } catch (_: Throwable) { null }
            if (f != null) { f.isAccessible = true; (f.get(p) as? IBinder)?.let { return it } }
            for (ff in p.javaClass.declaredFields) {
                if (IBinder::class.java.isAssignableFrom(ff.type)) {
                    ff.isAccessible = true
                    (ff.get(p) as? IBinder)?.let { return it }
                }
            }
            log.append("Parcelable sem campo IBinder (classe=${p.javaClass.name})\n"); null
        } catch (t: Throwable) { log.append("binderFromParcelable: ${t.javaClass.simpleName}\n"); null }
    }

    /** Fallback: pega o serviço direto do ServiceManager. */
    private fun binderViaServiceManager(log: StringBuilder): IBinder? {
        return try {
            val sm = Class.forName("android.os.ServiceManager")
            val get = sm.getMethod("getService", String::class.java)
            for (name in listOf("byd_car_property", "byd_car_service", "car_property", "car_service")) {
                val b = try { get.invoke(null, name) as? IBinder } catch (_: Throwable) { null }
                if (b != null) { log.append("ServiceManager('$name') ✓\n"); return b }
            }
            log.append("ServiceManager: nenhum dos nomes conhecidos existe\n"); null
        } catch (t: Throwable) { log.append("ServiceManager erro: ${t.javaClass.simpleName}\n"); null }
    }

    /** Lista as transações do ICarPropertyService$Stub (= a API do serviço), se existir no sistema. */
    private fun dumpStub(log: StringBuilder) {
        try {
            val stub = Class.forName("$IFACE\$Stub")
            val txs = stub.declaredFields.filter { it.name.startsWith("TRANSACTION_") }
                .mapNotNull { f -> try { f.isAccessible = true; f.name.removePrefix("TRANSACTION_") + "=" + f.getInt(null) } catch (_: Throwable) { null } }
            log.append(if (txs.isEmpty()) "Stub sem transações legíveis\n" else "Transações: " + txs.joinToString(" ") + "\n")
        } catch (t: Throwable) { log.append("ICarPropertyService\$Stub não existe aqui (${t.javaClass.simpleName})\n") }
    }

    /** Procura classes de IDs de propriedade (trava, ar...) para a v135 saber os números certos. */
    private fun dumpPropertyIds(log: StringBuilder) {
        val classes = listOf(
            "com.byd.car.property.CarPropertyIds", "com.byd.car.hardware.property.CarPropertyIds",
            "com.byd.car.CarPropertyIds", "android.car.VehiclePropertyIds", "com.byd.car.VehiclePropertyIds")
        var achou = false
        for (cn in classes) {
            try {
                val c = Class.forName(cn)
                val campos = c.declaredFields.filter { java.lang.reflect.Modifier.isStatic(it.modifiers) &&
                    (it.type == Int::class.javaPrimitiveType || it.type == Int::class.javaObjectType) &&
                    Regex("(?i)door|lock|hvac|ac_|temp|fan|wind|light|flash|horn|window").containsMatchIn(it.name) }
                if (campos.isNotEmpty()) {
                    achou = true
                    log.append("IDs em $cn: ")
                    log.append(campos.take(24).joinToString(" ") { f -> try { f.isAccessible = true; f.name + "=" + f.getInt(null) } catch (_: Throwable) { f.name + "=?" } })
                    log.append('\n')
                }
            } catch (_: Throwable) {}
        }
        if (!achou) log.append("Nenhuma classe de IDs de propriedade conhecida encontrada\n")
    }

    /**
     * Sondagem completa do controle no DiLink5. Devolve (ok, texto). ok = conseguimos falar com o
     * ICarPropertyService (então a v135 consegue implementar os controles).
     */
    fun sondar(ctx: Context): Pair<Boolean, String> {
        val log = StringBuilder()
        var svc: IInterface? = null
        try {
            log.append("provider resolve: ").append(Platform.hasCarServiceProvider(ctx)).append('\n')
            var binder = binderViaProvider(ctx, log)
            if (binder == null) binder = binderViaServiceManager(log)
            if (binder != null) {
                log.append("IBinder vivo: ").append(try { binder.isBinderAlive } catch (_: Throwable) { "?" }).append('\n')
                log.append("descritor: ").append(try { binder.interfaceDescriptor ?: "?" } catch (_: Throwable) { "?" }).append('\n')
                svc = try { binder.queryLocalInterface(IFACE) } catch (_: Throwable) { null }
                log.append("queryLocalInterface($IFACE): ").append(if (svc != null) "✓ interface local" else "só remoto (transact)").append('\n')
            } else {
                log.append("Não consegui obter o IBinder do serviço de propriedades.\n")
            }
            dumpStub(log)
            dumpPropertyIds(log)
        } catch (t: Throwable) {
            log.append("ERRO na sondagem: ${t.javaClass.simpleName} ${t.message}\n")
        }
        // "ok" = o serviço é alcançável de alguma forma (provider ou ServiceManager deu binder).
        val ok = log.contains("IBinder vivo: true") || log.contains("✓") || log.contains("ServiceManager('")
        return ok to log.toString().trim()
    }
}
