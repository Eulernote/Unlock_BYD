package com.euler.catalog.assistant

import java.text.Normalizer

/**
 * Interpretador de comandos de voz (pt-BR) do assistente "Hey Up".
 *
 * Recebe a frase JÁ TRANSCRITA pelo reconhecimento de voz e devolve a ação a executar.
 * Não precisa de internet nem de modelo de IA: é um casador de frases por regras.
 *
 * Portado do protótipo Python validado (20/21 frases de teste). O executor
 * (AssistantExecutor) é quem transforma cada Action no comando real do carro:
 *   OPEN_APP   -> abre app por pacote (startActivity / launchIntent)
 *   WAZE       -> intent waze://?q=...&navigate=yes
 *   MEDIA      -> busca+play no Spotify / busca no YouTube
 *   AC         -> API android.hardware.bydauto.ac.BYDAutoAcDevice (via AdbShell/reflection)
 *   WINDOWS    -> bodywork.setAllWindowState(df,pf,dt,pt)
 *   REMOTE_KEY -> chave remota setBuffer(1034,-1442840572,frame) byte[22]=code
 *   INFO       -> resposta falada, sem ação no carro
 *   UNKNOWN    -> não entendeu; pede pra repetir
 */

enum class ActionType { OPEN_APP, WAZE, MEDIA, AC, WINDOWS, REMOTE_KEY, INFO, UNKNOWN }

data class Action(
    val type: ActionType,
    val speak: String,                 // o que o assistente fala de volta
    val pkg: String? = null,           // pacote do app alvo
    val method: String? = null,        // método bydauto (ac/janela)
    val args: List<Int> = emptyList(), // argumentos do método
    val remoteCode: Int? = null,       // código da chave remota
    val query: String? = null,         // busca de mídia
    val destination: String? = null,   // destino do Waze
    val appLabel: String? = null,      // nativo do BYD a resolver pelo nome visível (rádio, configurações)
    val note: String? = null           // observação técnica (ex.: sequência power-on)
)

object CommandParser {

    val remoteKey = mapOf(
        "ligar_carro" to 1, "desligar_carro" to 9,
        "travar" to 7, "destravar" to 5, "porta_malas" to 10, "pisca" to 22
    )

    private val extenso = linkedMapOf(
        "vinte e um" to 21, "vinte e dois" to 22, "vinte e tres" to 23, "vinte e quatro" to 24,
        "vinte e cinco" to 25, "vinte e seis" to 26, "vinte e sete" to 27, "vinte e oito" to 28,
        "vinte e nove" to 29, "dezesseis" to 16, "dezessete" to 17, "dezoito" to 18,
        "dezenove" to 19, "vinte" to 20, "trinta" to 30, "um" to 1, "dois" to 2, "tres" to 3,
        "quatro" to 4, "cinco" to 5, "seis" to 6, "sete" to 7
    )

    fun normalizar(texto: String): String {
        var t = texto.lowercase().trim()
        t = Normalizer.normalize(t, Normalizer.Form.NFD).replace(Regex("\\p{Mn}+"), "")
        t = t.replace(Regex("[^\\w\\s]"), " ").replace(Regex("\\s+"), " ").trim()
        return t
    }

    private fun numero(t: String): Int? {
        Regex("\\b(\\d{1,2})\\b").find(t)?.let { return it.groupValues[1].toInt() }
        for ((ext, n) in extenso.entries.sortedByDescending { it.key.length }) {
            if (Regex("\\b" + ext.replace(" ", "\\s+") + "\\b").containsMatchIn(t)) return n
        }
        return null
    }

    // Resolve nome falado -> (nome, pacote) usando o catálogo real da loja (AppCatalog).
    private fun acharApp(t: String): Pair<String, String>? = AppCatalog.findInText(t)

    private fun depoisDe(t: String, gatilhos: List<String>): String? {
        for (g in gatilhos) {
            Regex("$g\\s+(.*)$").find(t)?.let {
                var alvo = it.groupValues[1].trim()
                alvo = alvo.replace(Regex("\\b(por favor|pra mim|para mim|ai|agora|no carro)\\b"), "").trim()
                if (alvo.isNotEmpty()) return alvo
            }
        }
        return null
    }

    private fun limparQuery(bruto: String): String {
        var a = bruto
        a = a.replace(Regex("\\b(no|na|pelo|pela)\\s+(spotify|youtube( music)?)\\b"), "")
        a = a.replace(Regex("\\b(spotify|youtube( music)?)\\b"), "")
        a = a.replace(Regex("^\\s*(e\\s+)?(coloca|coloque|toca|tocar|procura|pesquisa|poe|bota|com)\\b"), "").trim()
        a = a.replace(Regex("^(?:(?:um|uma|uns|umas|o|a)\\s+)?(?:videos?|musica|cancao|playlist|som)\\b(?:\\s+d[eoa]s?)?\\b"), "").trim()
        a = a.replace(Regex("^(do|da|de|o|a|um|uma)\\s+"), "").trim()
        return a
    }

    // v131: o modelo pt-BR não conhece a palavra "waze" e escreve como ouve. Toda forma que já vimos
    // (e as prováveis) vira "waze" ANTES de interpretar — assim a rota ("waze pro shopping") também
    // funciona, não só o "abrir". O botão "Testar pronúncia" do Hey Up mostra a forma nova pra entrar aqui.
    private val WAZE_FALAS = setOf(
        "waze", "wase", "waz", "wayz", "ways", "weis", "weiz", "weys", "weize", "wais",
        "uais", "uaiz", "uaze", "uase", "uays", "ueis", "ueiz", "ueise", "ueize", "ueys", "uezi", "ueizi", "ueiss",
        "oais", "oeis", "oeiz", "guais", "gueis", "vaze", "veis", "veiz", "weise", "wayse", "waise", "weisi", "uaise", "ueisi"
    )
    private fun canonWaze(t0: String): String {
        var t = t0
        // duas palavras: "u ais", "u eis", "uh eis"
        t = t.replace(Regex("\\b(u|uh|w)\\s+(ais|aiz|eis|eiz|eys|ays)\\b"), "waze")
        // "quais"/"cais" só quando vem como nome ("o quais", "no quais", "pelo quais")
        t = t.replace(Regex("\\b(o|no|pelo|pro|pra|do)\\s+(quais|cais|gueis)\\b"), "$1 waze")
        // v134: no DiLink5 "abre o waze" vira "abre o ex" / "dos o ex". Só vira waze quando vem como nome.
        t = t.replace(Regex("\\b(o|no|pelo|pro|pra|do|dos|ao)\\s+(ex|eks|hex|éx)\\b"), "$1 waze")
        return t.split(" ").joinToString(" ") { if (it in WAZE_FALAS) "waze" else it }
    }

    /** v134: apelidos que o reconhecedor troca em alguns carros (Song Google). Mídia e verbo "abrir". */
    private fun canonApps(t0: String): String {
        var t = t0
        // "abril" (mês) no lugar do verbo "abrir"
        t = t.replace(Regex("\\babril\\b"), "abrir")
        // v178: "abro" (Whisper) no lugar de "abre"
        t = t.replace(Regex("\\babro\\b"), "abre")
        // YouTube: "outubro", "o tubo", "o tubu", "yo tube"
        t = t.replace(Regex("\\boutubro\\b"), "youtube")
        t = t.replace(Regex("\\b(o|no|yo|y)\\s+(tubo|tubu|tube|tiube)\\b"), "youtube")
        // Spotify: "pote pai", "spote pai", "pote fai", "pote pay", "esporte pai"
        t = t.replace(Regex("\\b(e?s?pote|esporte)\\s+(pai|fai|pay|fay|pah)\\b"), "spotify")
        return t
    }

    fun interpretar(frase: String): Action {
        var t = normalizar(frase)
        t = t.replace(Regex("^(hey up|ei up|e up|ok up|up)\\b"), "").trim()
        t = canonWaze(t)
        t = canonApps(t)

        // 1. Ligar/desligar veículo
        if (Regex("\\b(liga|ligar|ligue)\\b.*\\bcarro\\b|\\bda\\s+partida\\b").containsMatchIn(t))
            return Action(ActionType.REMOTE_KEY, "Ligando o carro.", remoteCode = remoteKey["ligar_carro"],
                note = "mandar 9, esperar 2s, mandar 1")
        if (Regex("\\b(desliga|desligar|desligue)\\b.*\\bcarro\\b").containsMatchIn(t))
            return Action(ActionType.REMOTE_KEY, "Desligando o carro.", remoteCode = remoteKey["desligar_carro"])

        // 2. Travas / porta-malas
        if (Regex("\\bdestrav").containsMatchIn(t))
            return Action(ActionType.REMOTE_KEY, "Destravando.", remoteCode = remoteKey["destravar"])
        if (Regex("\\btrav").containsMatchIn(t))
            return Action(ActionType.REMOTE_KEY, "Travando.", remoteCode = remoteKey["travar"])
        if (Regex("\\bporta\\s*mala").containsMatchIn(t))
            return Action(ActionType.REMOTE_KEY, "Abrindo o porta-malas.", remoteCode = remoteKey["porta_malas"])

        // 3. Vidros
        if (Regex("\\bvidro|\\bjanela").containsMatchIn(t)) {
            val soMotorista = Regex("motorista").containsMatchIn(t)
            if (Regex("\\bfecha").containsMatchIn(t)) {
                val est = if (soMotorista) listOf(2, 1, 1, 1) else listOf(2, 2, 2, 2)
                return Action(ActionType.WINDOWS, "Fechando os vidros.", method = "setAllWindowState", args = est)
            }
            if (Regex("\\bventila|\\bentreabre").containsMatchIn(t))
                return Action(ActionType.WINDOWS, "Ventilando os vidros.", method = "setAllWindowState(ventilar)")
            if (Regex("\\babre|\\babrir|\\babra|\\bbaixa|\\bbaixar").containsMatchIn(t)) {
                val est = if (soMotorista) listOf(1, 2, 2, 2) else listOf(1, 1, 1, 1)
                val fala = if (soMotorista) "Abrindo o vidro do motorista." else "Abrindo os vidros."
                return Action(ActionType.WINDOWS, fala, method = "setAllWindowState", args = est)
            }
        }

        // 4. Ar-condicionado
        if (Regex("\\bar\\b|ar condicionado|climatiz|temperatura|ventila").containsMatchIn(t)) {
            if (Regex("\\b(desliga|desligar|desligue)\\b").containsMatchIn(t))
                return Action(ActionType.AC, "Desligando o ar.", method = "stop")
            if (Regex("temperatura|graus?").containsMatchIn(t)) {
                numero(t)?.let { n ->
                    val c = n.coerceIn(16, 33)
                    return Action(ActionType.AC, "Temperatura em $c graus.", method = "setAcTemperature", args = listOf(0, c))
                }
            }
            if (Regex("\\bno\\b|\\bnivel|ventila").containsMatchIn(t)) {
                numero(t)?.let { n ->
                    if (n in 1..7) return Action(ActionType.AC, "Ventilacao no $n.", method = "setAcWindLevel", args = listOf(0, n))
                }
            }
            if (Regex("\\b(liga|ligar|ligue)\\b").containsMatchIn(t))
                return Action(ActionType.AC, "Ar ligado.", method = "start")
        }

        // 5. Waze
        if (t.contains("waze") || Regex("\\b(navega|rota|como chego|me leva|destino)\\b").containsMatchIn(t)) {
            // v172: frases naturais (Whisper): "abra o waze e coloque para o shopping X",
            // "coloca o destino X no waze", "vai pro X pelo waze", "me leva pro X"
            val sem = t.replace(Regex("\\s+(no|pelo|com o|usando o)\\s+waze\\b"), "").trim()
            val prep = "(?:pro|pra|para o|para a|para|ate o|ate a|ate|ao|no|na|em)"
            val verbo = "(?:coloca|coloque|colocar|bota|bote|botar|poe|ponha|por|leva|me leva|navega|navegar|vai|va|ir|traca|tracar|faz|faca|marca|marcar|seta|setar)"
            var dest = depoisDe(t, listOf(
                "waze\\s+(?:e\\s+)?(?:$verbo\\s+)?(?:a\\s+|o\\s+)?(?:rota\\s+|destino\\s+)?$prep",
                "waze\\s+(?:e\\s+)?$verbo\\s+(?:o\\s+)?(?:destino|endereco)(?:\\s+(?:de|do|da))?",
                "(?:destino|endereco)(?:\\s+(?:pro|pra|para|ate|de|do|da))?",
                "(?:navega|rota|me leva|como chego|vai|va|ir)\\s*$prep?"
            ))
            if (dest == null) dest = depoisDe(sem, listOf("(?:me leva|vai|va|ir|navega|navegar|rota)\\s+$prep"))
            dest = dest?.replace(Regex("\\s+(no|pelo|com o|usando o)\\s+waze\\b.*$"), "")?.trim()?.takeIf { it.isNotEmpty() && it != "waze" }
            if (dest != null)
                return Action(ActionType.WAZE, "Beleza, traçando a rota no Waze.", pkg = "com.waze", destination = dest)
        }

        // 6. Mídia (Spotify / YouTube): tocar / procurar algo. Só se houver verbo de mídia E sobrar
        //    uma busca real depois de tirar o nome do serviço e as palavras de comando — senão é
        //    "abrir o app" (tratado na seção 9).
        val app = acharApp(t)
        val servico = when {
            app?.first?.startsWith("youtube") == true -> "youtube"
            app?.first == "spotify" -> "spotify"
            t.contains("youtube") -> "youtube"
            t.contains("spotify") -> "spotify"
            else -> null
        }
        val verboMidia = Regex("\\b(toca|tocar|coloca|colocar|coloque|poe|poem|ponha|bota|botar|procura|procurar|pesquisa|pesquisar|busca|buscar|escuta|escutar|ouvir|roda|rodar)\\b").containsMatchIn(t)
        if (servico != null && verboMidia) {
            var q = t
            q = q.replace(Regex("\\b(no|na|pro|pra|para|em|do|da)?\\s*(youtube music|youtube|spotify)\\b"), " ")
            q = q.replace(Regex("\\b(toca|tocar|coloca|colocar|coloque|poe|poem|ponha|bota|botar|procura|procurar|pesquisa|pesquisar|busca|buscar|escuta|escutar|ouvir|roda|rodar|abre|abrir|abra|uma|um|o|a|os|as|de|do|da|no|na|em|minha|tela|musica|música|video|clipe|som|por favor|pra mim|para mim|ai|agora)\\b"), " ")
            q = q.replace(Regex("\\s+"), " ").trim()
            if (q.isNotEmpty()) {
                return if (servico == "youtube")
                    Action(ActionType.MEDIA, "Abrindo o YouTube com $q.",
                        pkg = AppCatalog.resolve("youtube") ?: "app.revanced.android.youtube",
                        query = q, note = "busca YouTube")
                else
                    Action(ActionType.MEDIA, "Tocando $q no Spotify.",
                        pkg = AppCatalog.resolve("spotify") ?: "com.spotify.music",
                        query = q, note = "Spotify search+play")
            }
            // sem busca real -> cai pro "abrir app" abaixo
        }

        // 7. Câmeras (função interna do app)
        if (Regex("\\bcamera").containsMatchIn(t))
            return Action(ActionType.OPEN_APP, "Abrindo as cameras.", note = "funcao interna Unlock/Update Lab")

        // 8. Trânsito (resposta por suposição)
        if (Regex("transito|movimentad|congestion").containsMatchIn(t)) {
            val cidade = depoisDe(t, listOf("(?:em|no|na|de)")) ?: "a cidade"
            return Action(ActionType.INFO,
                "Costuma ter transito carregado nas avenidas principais de $cidade neste horario. Quer que eu abra o Waze?")
        }

        // 9. Abrir app (muitas variações: abra, coloca, põe na tela, bota, manda, chama, quero...)
        if (Regex("\\b(abre|abrir|abra|inicia|iniciar|chama|chamar|liga|poe|poem|ponha|coloca|colocar|coloque|bota|botar|manda|mandar|joga|jogar|quero|entra|entrar|roda|rodar|vai)\\b").containsMatchIn(t)
            || t.contains("na tela")) {
            // apps da loja (pacote real do catálogo)
            acharApp(t)?.let { (nome, pkg) ->
                return Action(ActionType.OPEN_APP, "Abrindo o $nome.", pkg = pkg)
            }
            // nativos do BYD, resolvidos pelo nome visível no carro (pacote varia por modelo)
            if (Regex("\\bradio\\b").containsMatchIn(t))
                return Action(ActionType.OPEN_APP, "Abrindo o radio.", appLabel = "radio")
            if (Regex("\\bconfigurac|\\bajuste").containsMatchIn(t))
                return Action(ActionType.OPEN_APP, "Abrindo as configuracoes.", appLabel = "configurac")
        }

        return Action(ActionType.UNKNOWN, "Nao entendi. Pode repetir?")
    }
}
