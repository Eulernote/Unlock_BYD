package com.euler.catalog

import android.content.Context
import android.provider.Settings

/**
 * v225 — IDENTIFICAÇÃO DO VEÍCULO (base para o futuro botão "Analisar meu veículo").
 *
 * Lê, sem acionar nada, os códigos que o próprio sistema do carro guarda e que podem dizer
 * QUAL carro é (não só a plataforma da central):
 *   • system properties: ro.product.model, ro.vehicle.type, ro.vehicle.type.value, fingerprint,
 *     gbClientVersion, versão do MCU, protocolo do carro;
 *   • tabela Global: KEY_VOICE_CARMODE (ex.: car_100F_014F_1_0_8), device_name e as chaves EXIST_*
 *     (quais equipamentos o carro TEM: ar, vidros, cortina, banco aquecido/ventilado, tela giratória…).
 *
 * A linha "ID-VEICULO|…" vai no relatório num formato fixo para montar a tabela código→modelo
 * cruzando com o modelo escolhido no cadastro (Store "model"). Nada aqui grava no carro.
 */
object VeiculoId {

    /** Props lidas (ordem = ordem no relatório). */
    val PROPS = listOf(
        "ro.product.model", "ro.product.device", "ro.product.name", "ro.vehicle.type", "ro.vehicle.type.value",
        "ro.build.fingerprint", "ro.build.display.id", "ro.build.version.release",
        "persist.sys.gbClientVersion", "persist.sys.mcu_version", "persist.sys.model_variant.model",
        "persist.sys.byd.theme", "persist.sys.byd.default_name", "sys.car.protocol", "ro.hardware.sensors")

    /** Chaves da tabela Global que identificam o carro (fora as EXIST_*). */
    val GLOBAL_ID = listOf("KEY_VOICE_CARMODE", "device_name", "CERENCE_SDK_VERSION", "sentrymode_feature")

    /** EXIST_* conhecidas (Song Pro Flex DiLink100). Pelo shell a lista vem completa. */
    val EXIST_CONHECIDAS = listOf(
        "EXIST_AC", "EXIST_AC_DEFROST", "EXIST_ATMOSPHERE_LIGHT", "EXIST_CAR_COMMAND_WINDOW", "EXIST_CAR_SETTINGS",
        "EXIST_CAR_WINDOW", "EXIST_DRIVER_SEAT_HEATING", "EXIST_DRIVER_SEAT_VENTILATION", "EXIST_FAN", "EXIST_LOOP",
        "EXIST_PASSENGER_SEAT_HEATING", "EXIST_PASSENGER_SEAT_VENTILATION", "EXIST_ROTATION", "EXIST_SEAT_HEATING",
        "EXIST_SEAT_VENTILATION", "EXIST_SPEED_LEVEL", "EXIST_SUNSHADE", "EXIST_SUNROOF")

    class Resultado(
        val props: LinkedHashMap<String, String>,
        val global: LinkedHashMap<String, String>,
        val exist: LinkedHashMap<String, String>,
        val existFonte: String,
        val cadastrado: String,
    ) {
        /** Linha fixa p/ a tabela código→modelo. Campos vazios ficam "-". */
        fun linhaId(carId: String): String {
            fun v(s: String?) = (s ?: "").replace('|', '/').ifBlank { "-" }
            return "ID-VEICULO|carro=${v(carId)}|cadastro=${v(cadastrado)}|prod=${v(props["ro.product.model"])}" +
                "|vtipo=${v(props["ro.vehicle.type"])}|vvalor=${v(props["ro.vehicle.type.value"])}" +
                "|voz=${v(global["KEY_VOICE_CARMODE"])}|gb=${v(props["persist.sys.gbClientVersion"])}" +
                "|android=${v(props["ro.build.version.release"])}" +
                "|exist=${exist.entries.joinToString(",") { "${it.key.removePrefix("EXIST_")}=${it.value}" }.ifBlank { "-" }}"
        }
    }

    private fun shellOut(ctx: Context, cmd: String): String =
        try { AdbShell.run(ctx, "$cmd 2>/dev/null", 10000).output.trim() } catch (_: Throwable) { "" }

    fun coletar(ctx: Context, shellOk: Boolean): Resultado {
        val app = ctx.applicationContext
        // props: reflexão primeiro (não precisa de shell); se vier vazio e houver shell, getprop
        val props = LinkedHashMap<String, String>()
        for (p in PROPS) {
            var v = Platform.prop(p)
            if (v.isBlank() && shellOk) v = shellOut(app, "getprop $p")
            props[p] = v
        }
        val global = LinkedHashMap<String, String>()
        for (k in GLOBAL_ID) {
            var v = try { Settings.Global.getString(app.contentResolver, k) ?: "" } catch (_: Throwable) { "" }
            if (v.isBlank() && shellOk) v = shellOut(app, "settings get global $k").let { if (it == "null") "" else it }
            global[k] = v
        }
        // EXIST_*: pelo shell vem a lista completa; sem shell, as conhecidas pela API (não precisa de permissão)
        val exist = LinkedHashMap<String, String>()
        var fonte = "API (lista conhecida)"
        if (shellOk) {
            val out = shellOut(app, "settings list global | grep '^EXIST_'")
            for (ln in out.lines()) {
                val i = ln.indexOf('='); if (i <= 0) continue
                exist[ln.substring(0, i).trim()] = ln.substring(i + 1).trim()
            }
            if (exist.isNotEmpty()) fonte = "shell (lista completa)"
        }
        if (exist.isEmpty()) for (k in EXIST_CONHECIDAS) {
            val v = try { Settings.Global.getString(app.contentResolver, k) } catch (_: Throwable) { null }
            if (v != null) exist[k] = v
        }
        val cad = try { Store.prefs(app).getString("model", "") ?: "" } catch (_: Throwable) { "" }
        return Resultado(props, global, exist, fonte, cad)
    }

    /** Nome legível de cada EXIST_* (o que o carro tem). */
    fun nomeEquip(k: String): String = when (k) {
        "EXIST_AC" -> "ar-condicionado"; "EXIST_AC_DEFROST" -> "desembaçador"; "EXIST_ATMOSPHERE_LIGHT" -> "luz ambiente"
        "EXIST_CAR_WINDOW", "EXIST_CAR_COMMAND_WINDOW" -> "vidros"; "EXIST_CAR_SETTINGS" -> "ajustes do carro"
        "EXIST_DRIVER_SEAT_HEATING" -> "banco do motorista aquecido"; "EXIST_DRIVER_SEAT_VENTILATION" -> "banco do motorista ventilado"
        "EXIST_PASSENGER_SEAT_HEATING" -> "banco do passageiro aquecido"; "EXIST_PASSENGER_SEAT_VENTILATION" -> "banco do passageiro ventilado"
        "EXIST_SEAT_HEATING" -> "bancos aquecidos"; "EXIST_SEAT_VENTILATION" -> "bancos ventilados"
        "EXIST_FAN" -> "ventilação"; "EXIST_LOOP" -> "recirculação"; "EXIST_ROTATION" -> "tela giratória"
        "EXIST_SPEED_LEVEL" -> "velocidade do ventilador"; "EXIST_SUNSHADE" -> "cortina do teto"; "EXIST_SUNROOF" -> "teto solar"
        else -> k.removePrefix("EXIST_").lowercase().replace('_', ' ')
    }

    /** O carro declara que TEM o equipamento? null = não informado (chave ausente). */
    fun tem(r: Resultado, vararg chaves: String): Boolean? {
        val vs = chaves.mapNotNull { r.exist[it] }
        if (vs.isEmpty()) return null
        return vs.any { it == "1" || it.equals("true", true) }
    }

    // ---------------------------------------------------------------- posição gravada pelo sistema

    /** Posição que o sistema grava em props (persist.sys.cache.location / gpsinfo). Não precisa da
     *  permissão de localização — reserva p/ o mapa ao vivo nos carros em que os provedores não entregam. */
    class PosProp(val fonte: String, val bruto: String, val canal: String, val lat: Double?, val lon: Double?, val idadeS: Long?)

    fun posicoesProp(ctx: Context, shellOk: Boolean): List<PosProp> {
        val app = ctx.applicationContext
        val out = ArrayList<PosProp>()
        for (p in listOf("persist.sys.cache.location", "persist.sys.gpsinfo", "persist.sys.gpsinfo.only")) {
            var canal = "app (reflexão)"
            var v = Platform.prop(p)
            if (v.isBlank() && shellOk) { v = shellOut(app, "getprop $p"); canal = "shell" }
            if (v.isBlank()) { out += PosProp(p, "", "nenhum", null, null, null); continue }
            out += interpretar(p, v, canal)
        }
        return out
    }

    /** cache.location = "gps_<lon>_<lat>_<alt>_<epochMs>" (visto: gps_-49.247…_-16.663…_735.6_1797099506000).
     *  gpsinfo = "<a>_<b>_…" sem sinal; a ordem/hemisfério não é garantida → só registramos o bruto. */
    private fun interpretar(fonte: String, v: String, canal: String): PosProp {
        val partes = v.removePrefix("gps_").split('_')
        val n = partes.mapNotNull { it.toDoubleOrNull() }
        if (fonte.endsWith("cache.location") && n.size >= 2) {
            val a = n[0]; val b = n[1]
            // longitude tem |valor| maior no Brasil (35–74) que latitude (0–34): escolhe pela magnitude
            val (lat, lon) = if (kotlin.math.abs(a) > kotlin.math.abs(b)) b to a else a to b
            val ts = partes.lastOrNull()?.toLongOrNull()?.takeIf { it > 1_600_000_000_000L }
            val idade = ts?.let { (System.currentTimeMillis() - it) / 1000 }
            return PosProp(fonte, v, canal, lat, lon, idade)
        }
        return PosProp(fonte, v, canal, null, null, null)
    }
}
