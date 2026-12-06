package com.euler.catalog.assistant

import com.euler.catalog.Store
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * Nomes e pacotes dos apps que o assistente pode abrir.
 *
 * A fonte da verdade é o MESMO catálogo da loja Upgrade Lab (/catalog.json no R2) —
 * então o pacote usado é sempre o real (ex.: o YouTube da loja é ReVanced,
 * app.revanced.android.youtube, não o do Google). Só reconhece o que está na loja;
 * o que o cliente instalar por fora não entra. Exceção: o Spotify, que é nativo do BYD.
 *
 * Carrega o catálogo em segundo plano e cacheia. Enquanto não carrega (ou offline),
 * usa uma lista mínima de reserva com os mesmos pacotes reais.
 */
object AppCatalog {

    // Apps nativos do próprio BYD (não vêm da loja), reconhecidos mesmo assim.
    private val nativos = linkedMapOf(
        "spotify" to "com.spotify.music"
    )

    // Reserva, caso o catálogo ainda não tenha carregado. Pacotes reais da loja.
    private val reserva = linkedMapOf(
        "youtube music" to "app.revanced.android.apps.youtube.music",
        "youtube" to "app.revanced.android.youtube",
        "waze" to "com.waze",
        "radarbot" to "com.vialsoft.radarbot_free",
        "velo play" to "com.global.veloplaytv",
        "cineverse" to "com.cineverse.app",
        "max net" to "com.exploudapps.maxnettv",
        "aurora store" to "com.aurora.store",
        "aurora" to "com.aurora.store"
    )

    @Volatile private var live: Map<String, String>? = null

    /** Dispara o carregamento do catálogo em segundo plano (chamar ao abrir a tela/serviço). */
    fun init() {
        if (live != null) return
        Thread({ carregar() }, "app-catalog").start()
    }

    private fun carregar() {
        try {
            val j = httpGet(Store.CATALOG_URL) ?: return
            val arr = JSONObject(j).optJSONArray("apps") ?: return
            val m = LinkedHashMap<String, String>()
            val orig = ArrayList<String>()
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val nome = o.optString("name").trim()
                if (nome.isNotEmpty() && o.optString("lock_url").trim().isEmpty()) orig += nome
                val pkg = o.optString("package").trim()
                // ignora o instalador do Android (entrada com lock_url)
                if (nome.isNotEmpty() && pkg.isNotEmpty() && o.optString("lock_url").trim().isEmpty()) {
                    m[CommandParser.normalizar(nome)] = pkg
                }
            }
            nativos.forEach { (n, p) -> m[n] = p }
            if (m.isNotEmpty()) live = m
            if (orig.isNotEmpty()) nomesOriginais = orig
        } catch (e: Exception) { /* fica com a reserva */ }
    }

    private fun mapa(): Map<String, String> {
        // Sempre mescla a reserva + nativos como base, e deixa o catálogo da loja por cima.
        // Assim os nomes falados comuns (waze, youtube, spotify) resolvem mesmo que a loja
        // nomeie o app de outro jeito; e o catálogo da loja tem prioridade quando existe.
        val m = LinkedHashMap<String, String>()
        m.putAll(reserva); m.putAll(nativos)
        live?.let { m.putAll(it) }
        return m
    }

    @Volatile private var nomesOriginais: List<String> = emptyList()
    /** v172: nomes como aparecem na loja (com maiúsculas/acentos) — contexto para o Whisper. */
    fun nomesParaPrompt(): List<String> = nomesOriginais.ifEmpty { listOf("Waze", "YouTube", "YouTube Music", "Spotify", "WhatsApp", "Netflix") }

    /** Todos os nomes de apps conhecidos (para alimentar a gramática do reconhecimento de voz). */
    fun nomes(): Set<String> = try { mapa().keys } catch (_: Throwable) { emptySet() }

    /** Pacotes reais dos apps da loja (catálogo). Usado pelo modo freeform dos carros Google. */
    fun pacotes(): Set<String> = try { mapa().values.toSet() } catch (_: Throwable) { emptySet() }

    /** Resolve um nome falado (ex.: "youtube") para o pacote real, ou null. */
    fun resolve(nome: String): String? {
        val n = CommandParser.normalizar(nome)
        val m = mapa()
        m[n]?.let { return it }
        // tenta por conter
        for ((k, v) in m) if (n == k) return v
        for ((k, v) in m) if (n.contains(k) || k.contains(n)) return v
        return null
    }

    /** Acha, dentro do texto do comando, o nome de app mais específico presente. */
    // Sinônimos/categorias: palavra falada -> um "token" que costuma aparecer no nome do app.
    private val sinonimos = linkedMapOf(
        "equalizador" to "equaliz", "equalizacao" to "equaliz", "equalize" to "equaliz",
        "jogos" to "emulad", "jogo" to "emulad", "games" to "emulad", "game" to "emulad",
        "emulador" to "emulad", "emuladores" to "emulad", "emulators" to "emulad", "emulacao" to "emulad",
        "melon" to "emulad", "videogame" to "emulad", "nintendo" to "emulad", "console" to "emulad",
        "barulho" to "motor", "ronco" to "motor", "evsound" to "motor", "escapamento" to "motor", "som" to "motor",
        "radar" to "radar", "radares" to "radar",
        "navegador" to "waze", "navegacao" to "waze", "gps" to "waze",
        // pronúncias aproximadas de nomes em inglês (modelo pt transcreve diferente) — palpites:
        "uais" to "waze", "uaiz" to "waze", "uaze" to "waze", "ueise" to "waze", "guais" to "waze", "oais" to "waze",
        "ueis" to "waze", "ueiz" to "waze", "weis" to "waze", "weiz" to "waze", "wais" to "waze", "ways" to "waze",
        "uase" to "waze", "oeis" to "waze", "vaze" to "waze", "veis" to "waze", "ueize" to "waze", "weize" to "waze",
        "cineverse" to "cinevers", "sineverse" to "cinevers", "cineversi" to "cinevers", "siniverse" to "cinevers", "cineves" to "cinevers",
        "yt" to "youtube", "video" to "youtube", "videos" to "youtube",
        "loja" to "aurora", "lojinha" to "aurora"
    )
    // Palavras genéricas que NÃO devem casar sozinhas (evita falso positivo).
    private val genericas = setOf(
        "o","a","os","as","de","do","da","no","na","em","store","play","app","apps","tv",
        "pro","free","mod","net","go","lite","plus","br","oficial","central","home","the","and","com"
    )

    private fun palavrasDoNome(nome: String) =
        nome.split(" ", "-", "_", ".", "+").map { it.trim() }.filter { it.length >= 3 }

    /** Dobra fonética (pt-BR): aproxima como o modelo pt transcreve nomes em inglês.
     *  Ex.: "waze"->"uase", "cineverse"->"sinevers", "youtube"->"ioutube". */
    private fun fold(s: String): String {
        var x = s.lowercase()
        x = x.replace("ph", "f").replace("qu", "c").replace("ch", "x")
        x = x.map { c ->
            when (c) {
                'h' -> ""; 'w' -> "u"; 'y' -> "i"; 'k' -> "c"; 'q' -> "c"
                'z' -> "s"; 'x' -> "s"; 'ß' -> "s"
                else -> c.toString()
            }
        }.joinToString("")
        x = Regex("(.)\\1+").replace(x) { it.groupValues[1] } // tira letras dobradas
        return x
    }

    private fun levenshtein(a: String, b: String): Int {
        val d = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            var prev = d[0]; d[0] = i
            for (j in 1..b.length) {
                val tmp = d[j]
                d[j] = minOf(d[j] + 1, d[j - 1] + 1, prev + if (a[i - 1] == b[j - 1]) 0 else 1)
                prev = tmp
            }
        }
        return d[b.length]
    }

    /** Vocabulário (nomes + palavras dos nomes + sinônimos) para alimentar a gramática do Vosk. */
    fun vocabulario(): Set<String> {
        val s = linkedSetOf<String>()
        try { mapa().keys.forEach { n -> s.add(n); palavrasDoNome(n).forEach { if (it !in genericas) s.add(it) } } } catch (_: Throwable) {}
        s.addAll(sinonimos.keys)
        return s
    }

    /**
     * Acha o app citado na frase, tolerante a variações:
     * 1) nome completo ("youtube music"); 2) palavra do nome ("aurora" -> Aurora Store,
     * "sapo" -> Sapo Central); 3) sinônimo/categoria ("equalizador", "jogos", "vídeo");
     * 4) aproximação por pronúncia (Levenshtein, p/ "radarbot" etc.).
     */
    fun findInText(texto: String): Pair<String, String>? {
        val m = mapa()
        val t = CommandParser.normalizar(texto)
        val palavras = t.split(Regex("\\s+")).filter { it.isNotBlank() }
        // 1) nome completo como frase (mais preciso), nomes mais longos primeiro
        for (nome in m.keys.sortedByDescending { it.length }) {
            if (Regex("\\b" + Regex.escape(nome) + "\\b").containsMatchIn(t)) return nome to m.getValue(nome)
        }
        // 2) palavra significativa do nome aparece na fala (pega a palavra casada mais longa)
        var melhor: Pair<String, String>? = null; var melhorLen = 0
        for ((nome, pkg) in m) for (w in palavrasDoNome(nome)) {
            if (w in genericas) continue
            if (palavras.any { it == w } && w.length > melhorLen) { melhor = nome to pkg; melhorLen = w.length }
        }
        if (melhor != null) return melhor
        // 3) sinônimos: palavra falada -> token que deve estar no nome de algum app
        for (p in palavras) sinonimos[p]?.let { token ->
            for ((nome, pkg) in m) if (nome.contains(token)) return nome to pkg
        }
        // 4) aproximação por pronúncia: distância pequena na forma crua OU na dobra fonética
        //    (a dobra ajuda nomes em inglês: cineverse~sineverse, waze~uase, etc.)
        for (p in palavras) {
            if (p.length < 4 || p in genericas) continue
            val pf = fold(p)
            for ((nome, pkg) in m) for (w in palavrasDoNome(nome)) {
                if (w.length < 4) continue
                if (levenshtein(p, w) <= 2) return nome to pkg
                if (levenshtein(pf, fold(w)) <= 1) return nome to pkg
            }
        }
        return null
    }

    /**
     * Resolve um app NATIVO do BYD pelo nome visível no carro (o pacote varia por modelo).
     * Ex.: "radio" acha o app cujo rótulo contém "radio"; "configurac" acha "Configurações".
     * Precisa do Context (roda no executor). Prefere pacotes do sistema/BYD.
     */
    fun resolveByLabel(ctx: android.content.Context, termo: String): String? {
        return try {
            val pm = ctx.packageManager
            val n = CommandParser.normalizar(termo)
            var fallback: String? = null
            for (ai in pm.getInstalledApplications(0)) {
                val label = try { CommandParser.normalizar(pm.getApplicationLabel(ai).toString()) } catch (e: Exception) { "" }
                if (label.isNotEmpty() && label.contains(n)) {
                    val p = ai.packageName
                    // prefere apps do sistema/BYD (rádio e configurações nativos)
                    if (p.startsWith("com.byd") || p.startsWith("com.android") || p.contains("radio") || p.contains("setting"))
                        return p
                    if (fallback == null) fallback = p
                }
            }
            fallback
        } catch (e: Exception) { null }
    }

    private fun httpGet(url: String): String? = try {
        val c = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 10000; readTimeout = 12000
        }
        c.inputStream.bufferedReader().use { it.readText() }.also { c.disconnect() }
    } catch (e: Exception) { null }
}
