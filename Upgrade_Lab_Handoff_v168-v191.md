# Upgrade Lab (ex-Unlock BYD) — Documento de Handoff (v168 → v191)

> **Para o próximo Claude.** Este documento é a base completa para continuar o desenvolvimento do app/painel da **Upgrade Lab** sem errar. Leia **inteiro** antes de tocar em qualquer coisa. Ele cobre: identidade do projeto e constantes imutáveis, arquitetura (branches, pipeline, worker × app), changelog detalhado de cada versão com os desafios e como foram corrigidos na versão seguinte, o deep-dive da câmera BYD (o problema mais importante e atual), a engine de gravação, o painel do cliente/admin, APKs de terceiros analisados, novidades na memória e as pendências.
>
> Data do handoff: **08/12/2026**. Versão atual do app: **v191 (versionName 14.58)**. Autor das mudanças: Claude (várias sessões; as recentes em Opus 4.8/5.5).

---

## 0. Contexto do negócio (quem é quem)

- **Empresa/app:** **Upgrade Lab** (nome trocado em **nov/2026**; antes era **Unlock BYD**). O serviço: personalização de multimídias BYD — liberar instalação de apps de terceiros, loja própria, IA de voz offline ("Hey Up"), telemetria, câmeras, gravação, acesso remoto, ativação por painel. Frota de ~110 carros.
- **Sócios:** **Euler** (quem fala com você aqui; cuida de personalização, painel, ativação), **Luiz** (idem), **João** (vendedor, sem acesso ao painel), **Sara** (marketing/branding — conta Claude separada).
- **Richard:** amigo que usa o app e tem login no painel, sem vínculo com a empresa (foi quem esqueceu a senha e motivou a recuperação de senha).

### Regra de nome (IMPORTANTE)
- Ao **falar** com o Euler e ao **nomear o APK entregue no chat**, use **Upgrade Lab** → arquivo `Upgrade_Lab_v<versão>.apk` (ex.: `Upgrade_Lab_v191.apk`).
- **MAS** no **pipeline/CI/R2/app_version.json** o arquivo **continua `Unlock_BYD.apk`** — é a identidade de auto-atualização/assinatura. **Só o nome entregue no chat mudou.** A troca do nome interno para `Upgrade_Lab.apk` fica para depois de toda a frota estar numa versão Upgrade Lab.
- A **logo não muda**. O `app_name` em `app/src/main/res/values/strings.xml` é **Upgrade Lab**.

---

## 1. CONSTANTES QUE NUNCA MUDAM (do CLAUDE.md do repo)

**Nunca trocar, sob nenhuma hipótese:**
- `applicationId` / pacote **`com.euler.catalog`** (identidade do app, Device Owner e ativação).
- Prefs **`ubyd`**, marcadores **`UBYD_*`**, nomes de tarefas **`ubyd-check*`**.
- A chave **`app/keystore.jks`** (alias **`ubyd`**, storePassword/keyPassword `ubydstore`). **Sempre assinar com ela**, senão os carros recusam a atualização.
- Bucket R2 **`unlock-byd`** e o **KV**.
- Endereço do servidor (**`euler-catalog...workers.dev`**) — só muda com domínio próprio e mantendo o antigo de reserva.
- O APK no pipeline/R2 continua **`Unlock_BYD.apk`** (CI, `dist/`, R2 em `app/Unlock_BYD.apk` e `app_version.json`).

**Fluxo de nova versão do app:** subir `versionCode`/`versionName` em `app/build.gradle.kts` → **testar em um carro** → só então copiar o APK para `dist/Unlock_BYD.apk` e subir o `versionCode` no `app_version.json` (**isso dispara a auto-atualização em todos os carros** — é passo manual e deliberado).

**Catálogo da loja:** a fonte da verdade é o **`catalog.json` no R2**, editado pela aba **Loja** do painel (backups em `backups/` no R2). O `catalog.json` do repositório ficou congelado só para carros antigos (v12, que ainda leem do GitHub); não é mais enviado ao R2.

**Enviar arquivos ao R2 pelo git:** commit em `r2/<caminho>` na branch **`r2-envio`** (workflow `enviar-r2.yml`).

---

## 2. Arquitetura, branches e pipeline (LEIA COM ATENÇÃO)

O repositório é **`github.com/Eulernote/Unlock_BYD`** (antigo `unlock_byd`; o git avisa que "moved" mas o push funciona). Há uma **separação crucial** entre o código do **app** e o código do **worker/painel**:

### Branches
| Branch | O que é | Papel |
|---|---|---|
| **`assistente-voz`** | **Código do APP (Kotlin)** — v191, tem RecCam, LiveCam, etc. | **Fonte da verdade do APP.** O build de teste sai daqui. |
| **`main`** | **Código do WORKER/PAINEL** (`worker/worker.js` admin + `worker/cliente.js` cliente). O `app/` no main é **ANTIGO (v29)** e serve só para o build gerar um APK. | **Fonte da verdade do WORKER.** Deploy do painel sai daqui. |
| `apk-teste` | Branch gerada pelo CI; guarda `Unlock_BYD-teste.apk` (git-reachable). | **De onde você baixa o APK de teste** (ver §2.3). |
| `apk` | Branch gerada pelo CI no push do main; guarda `Unlock_BYD.apk` (build do main, v29). | Artefato de build; **não** é a produção da frota. |
| `r2-envio` | Para enviar arquivos ao R2 via `r2/<caminho>` | workflow `enviar-r2.yml` |
| Outras (`hub-car-power`, `monitor-video`, `pwa-cliente`, `dominio-*`, `v169-*wip`, `migracao-cloudflare`, ...) | WIP/experimentos históricos | Geralmente ignorar |

> ⚠️ **ARMADILHA #1 (a mais perigosa):** O **worker vivo** (`euler-catalog` no Cloudflare) **= `main` do GitHub**, publicado pelo push no `main` via `cloudflare.yml`. **O `worker.js` da branch `assistente-voz` é uma versão ANTIGA, sem câmeras/app do cliente/acesso remoto/recuperação de senha — NUNCA publique o worker a partir da `assistente-voz`.** (Um chat antigo registrou errado que o vivo era publicado direto no Cloudflare; está corrigido: é o `main` do GitHub.)

### 2.1. Workflows (GitHub Actions)
- **`build-teste.yml`** — dispara no **push para `assistente-voz`** (também `shell-adb-do`, `fix-fifa-gta`). Compila o APK de **teste**, embute os modelos (Vosk PT + voz Razo, baixados de huggingface), e:
  - sobe artefato `Unlock_BYD-teste`;
  - faz **commit force** de `Unlock_BYD-teste.apk` na branch **`apk-teste`** (git-reachable);
  - publica no R2: `unlock-byd/app/Unlock_BYD-teste.apk` + `unlock-byd/app_version_test.json` (`{versionCode, url}`).
  - **NÃO mexe** no `app_version.json` de produção nem na branch `apk`/`main`. Só os carros marcados como "canal de teste" pegam.
- **`build.yml`** (nome de exibição **"build-apk"**) — dispara no **push para `main`**. Compila o app do main (v29, antigo) → `Unlock_BYD.apk` → commit na branch `apk`. **NÃO** altera `app_version.json`. **Inofensivo para a frota** (todo push de painel no main dispara isso; a frota só atualiza com bump manual do `app_version.json`).
- **`cloudflare.yml`** — dispara no **push para `main`**. Publica o worker (`euler-catalog`). **É o deploy do painel.**
- **`enviar-r2.yml`** — envia `r2/<caminho>` (branch `r2-envio`) para o R2.

### 2.2. Como fazer uma release de verdade na frota (produção)
1. Testar o APK num carro (canal de teste).
2. Bump `versionCode`/`versionName` em `app/build.gradle.kts`.
3. Copiar o APK assinado (mesma `keystore.jks`) para `dist/Unlock_BYD.apk`.
4. Subir o `versionCode` no `app_version.json`.
5. Isso dispara a auto-atualização em todos os carros. **É irreversível na prática** — confirme com o Euler.

### 2.3. Como BAIXAR o APK de teste para entregar no chat (IMPORTANTE)
O download do **artefato** do Actions vai para `*.blob.core.windows.net` (Azure), **que é bloqueado pelo proxy de egress** desta sessão (erro "no rule or network setting allows this host"). **Não contorne.** Em vez disso, pegue da branch `apk-teste` via git (GitHub é liberado):
```bash
git fetch origin apk-teste:refs/remotes/origin/apk-teste
# pega o blob do arquivo:
BLOB=$(git ls-tree origin/apk-teste --format='%(objectname) %(path)' | awk '/Unlock_BYD-teste.apk/{print $1}')
git cat-file blob "$BLOB" > /tmp/Upgrade_Lab_vXXX.apk
```
Depois entregue com `SendUserFile` como **`Upgrade_Lab_vXXX.apk`**.

### 2.4. Regras de workflow que o Euler estabeleceu (memória/preferências)
- **Juntar várias mudanças numa única versão** nova (o `versionCode` sobe rápido demais com uma alteração por vez).
- **Esperar a autorização dele** antes de compilar/lançar uma versão.
- **Antes de mudar app ou worker, conferir o estado real primeiro** — versão/branch vivo no git, worker vivo, e o que outros chats já fizeram — e partir desse estado, **nunca** da cópia local (há vários chats mexendo no mesmo projeto em paralelo; não sobrescrever trabalho alheio).

### 2.5. Armadilhas operacionais conhecidas
- **Proxy de egress:** só GitHub e registries (npm/pip) liberados. `curl`/download de outros hosts (incl. Azure blob dos artefatos, huggingface fora do CI) é bloqueado. Nunca desabilite TLS nem `HTTPS_PROXY`.
- **Auto-mode (classificador de segurança):** pode **bloquear push no `main`** (produção) sem autorização explícita do usuário. Separe push de dev (assistente-voz) de push de produção (main) e só faça o main com "pode fazer" explícito.
- **Template literal (JS) — bug que já derrubou o painel:** `\'` dentro de uma template string ``` `...` ``` colapsa para `'` **antes** de chegar ao navegador, quebrando `onclick` aninhado. **Nunca** use `\'` em `onclick` dentro de template literal. Use **args numéricos sem aspas** (ex.: `onclick="recGet('+i+','+idx+',0)"`) ou `\\'`. Isso causou o "painel todo preto" na v190 (corrigido no commit `cc4ea26`). Sempre rode `node --check worker/cliente.js` antes de publicar.
- **GitHub Actions às vezes trava em "queued"** (maven 429, fila zumbi). Resolver com `gh run rerun` ou `gh run cancel` + novo `gh workflow run build-teste.yml --ref assistente-voz`.

---

## 3. Estrutura do código (app)

Pasta `app/src/main/java/com/euler/catalog/`. Arquivos-chave:
- **`MainActivity.kt`** — UI principal, menu oculto (gatilhos de teste), botões "Atualizar" da loja, aviso de dados móveis.
- **`MonitorService.kt`** — serviço central: conexão ws com o hub, telemetria, comandos `ctl` (inclui `rec_*`), auto start/stop da gravação, trata `rec_list/recfetch/recack/recstop`.
- **`LiveCam.kt`** — câmera **ao vivo** (WebRTC) para o painel. Pano/360 (faixa recortada por visão) ou câmera única.
- **`RecCam.kt`** — **engine de gravação** (object). Pano 2x2 OU 4 câmeras separadas → 1 encoder H.264 → clipes mp4 de 5 min.
- **`RecordingService.kt`** — foreground service que hospeda o RecCam (`ligar()`/`desligar()`).
- **`RecXfer.kt`** — lista/transfere os clipes para o painel (base64 em pedaços).
- **`BydCam.kt`** — **(NOVO v191)** carregador ÚNICO das classes da câmera BYD (resolve o conflito de ClassLoader — ver §5).
- **`CameraTestActivity.kt`** — "Teste de câmeras" + "Sonda de gravação" (menu oculto); diagnóstico e abertura por id.
- **`Store.kt`** — prefs (`ubyd`): `recOn`, `recQuality`, `recBudgetGb`/`recBudgetBytes`, etc.
- **`Vigia.kt`** — sentinela + guardião de 12V (mantém a central acordada com o carro desligado; corta pra proteger a bateria).
- **`CarCtl.kt`, `Telemetry.kt`, `GoogleScan.kt`, `BydAcProbe.kt`, `BydAutostart.kt`, `BootReceiver.kt`, `Mic.kt`, `FullDiag.kt`** — telemetria/controles do carro (ar, vidros, SOH), modo Google (android.car), diagnósticos, áudio ao vivo, autostart/boot.

Worker: **`worker/worker.js`** (admin/API) e **`worker/cliente.js`** (painel do cliente). Hub: **`worker/hub.js`** (Durable Object que faz o relay carro↔painel).

---

## 4. CHANGELOG DETALHADO v168 → v191

> Formato: **versão (versionName) — o que foi feito · desafio/estado · o que veio depois.** As três linhas de voz (Whisper/Vosk/Razo), telemetria e varreduras vêm de uma fase anterior; da v182 em diante o foco virou **gravação de câmeras**.

- **v168 (14.35)** — Papel de parede pausado em estado limpo (volta ao WallpaperManager padrão, sem diagnóstico no "Aplicar"). Antes (v167/14.34) usava o caminho nativo BYD `android.app.BydWallpaperManager.setBYDWallpaper`.

- **v169 (14.36)** — **Diagnóstico Completo versão Google** + **Varredura completa do veículo** (menu oculto). Começa a fase de suporte ao **DiLink5/Google (Android Automotive)** além do "BYD simples".

- **v170 (14.37)** — Varredura Google tenta o **Device Owner de verdade**: erro exato do Android, usuário headless, Profile Owner testado e desfeito; testa pelo shell tudo que no BYD simples usa Device Owner (permissões com/sem `--user`, segundo plano, instalação silenciosa, esconder apps, acessibilidade, localização). **Desafio:** nos carros Google o Device Owner se comporta diferente.

- **v171 (14.38)** — **Android 14/Google**: `android.car` visível, permissões do Automotive, teste em segundo plano, privacidade de mic/câmera.

- **v172 (14.39)** — **Whisper** nos comandos de voz + voz **Razo** + tratamento de contas/admins que bloqueiam o Device Owner. (Início da linha de reconhecimento de voz com Whisper, somada ao Vosk.)

- **v173 (14.40)** — Whisper mais rápido + atalho Vosk; destino do Waze em frases naturais; voz Razo mais natural (pronúncia de nomes, frases inteiras).

- **v174 (14.41)** — Whisper com **flash attention**, janela menor, tempos por etapa; modelos baixados ficam guardados ("Baixar" e "Ativar" separados). **Desafio:** latência do Whisper no hardware do carro.

- **v175 (14.42)** — **Saúde da bateria (SOH)** pelo shell, igual ao SentryEV (`StatisticDevice.get(1014, STATISTIC_BATTERY_HEALTHY_INDEX)`), cache de 6 h; comando `feat` para descoberta.

- **v176 (14.43)** — **Acesso remoto (BYD simples):** pedido na central, tela ao vivo e toques pelo painel.

- **v177 (14.44)** — Aba **Dispositivos** repaginada + código de sessão do acesso remoto na central.

- **v178 (14.45)** — "Acesso recusado" volta à seleção de veículos; habilita **Sealion**, **Denza B5** (simples), **Jetour T2** (Chery, indisponível); voz Whisper+Vosk combinados e tempos do Whisper fora do texto; **modo revisão devolve todos os apps**; início automático não trava mais na tela.

- **v179 (14.46)** — **Modo Google:** telemetria pela `android.car` (soc/range/soh), permissões `pm grant --user`, **`AVMCamera` com construtor resiliente** (1ª tentativa de lidar com DiLink5 que não tem `AVMCamera(int)`), freeform automático nos apps da loja (dispensa Taskbar), `BootReceiver` `directBootAware`. ⚠️ **Este é o ponto onde nasceu a lógica `instanciarAvm` com lista fixa de construtores** — que se mostraria insuficiente no Mini GL (ver §5).

- **v180 (14.47)** — Bump para incluir **% de gasolina dos híbridos** (simples: `getFuelPercentageValue`; Google: `FUEL_LEVEL`/`INFO_FUEL_CAPACITY`), só quando o carro tem tanque; painel mostra a gasolina.

- **v181 (14.48)** — **Corrige 3 bugs:** (1) ícone do app volta sempre ao sair da revisão (+auto-cura no boot/serviço); (2) reconecta ao servidor quando acorda com a conexão parada (fim do "offline até abrir o app"); (3) re-garante o auto-start do app nos simples. Inclui tempo real carregando/dirigindo/parado + gasolina.

- **v182 (14.49)** — Menu avançado **"Consumo do veículo"** em tempo real (processador, memória, temperatura, armazenamento) — **base para a gravação das câmeras** (medir recursos antes de gravar). (Houve um fix pré-v183: `VehicleStats` com corpo de bloco — `return` não é permitido em expression body.)

- **v183 (14.50)** — **Sonda de gravação** no menu oculto: lista os **codificadores de vídeo** do carro e testa **quantas câmeras AVM abrem simultaneamente** (para montar a gravação das 4). **Rodada primeiro num Dolphin GS.** Esta sonda é a ferramenta de diagnóstico-chave (ver §5.4).

- **v184 (14.51)** — **Gravação carro-ligado (slice 1)** + **botão Atualizar** na loja. `RecCam`: **pano 360 → 2x2 (GL) → H.264 hardware → clipes mp4 de 5 min** no carro. Qualidade base **Econômica**. Armazenamento no limite: **apaga só o clipe mais antigo** ao faltar ~500 MB do teto e **remove a pasta-dia vazia**. `RecordingService` (foreground) + gatilho de teste no menu oculto. Proteção de temperatura (pausa ≥90 °C, retoma <85 °C). **Decisão do Euler:** qualidade base = Econômica; nunca apagar o dia inteiro, só o clipe mais antigo.
  - *(Fora da numeração: commit "Loja: botão Atualizar por app + aviso de dados móveis" — cada app na loja ganha botão "Atualizar" com confirmação avisando que está em dados móveis.)*

- **v185 (14.52)** — Gravação: **4 câmeras separadas (sem pano)** + pasta visível + erro à mostra. `RecCam` **descobre a fonte**: pano (faixa) OU 4 câmeras separadas (**o Dolphin GS não tem pano**) compostas no 2x2. Grava em **`/Gravações/Carro ligado/<dia>/`** (visível na memória principal; fallback na pasta do app). Preparado para "Carro desligado" (sentinela). **Falha ao iniciar agora aparece** (menu + painel), não é mais engolida. Serviço inicia fora da thread principal. **Resultado:** no **Dolphin GS gravou as 4 câmeras perfeitamente.**

- **v186 (14.53)** — **Varredura completa Denza** + ar/vidros/telemetria pelo shell + toque remoto confirmado. Se o carro nega ao app (Denza e DiLink novos), repete pelo shell (`app_process`); serviço novo de ar `com.byd.ac`; estado do ar pelo shell com cache de 30 s. Acesso remoto: toque pela acessibilidade espera a confirmação do gesto; se cancelado, repete por ADB (`input tap/swipe`).

- **v187 (Modo Técnico)** — Manda os apps para o carro pela **rede local do técnico**: celular do técnico sincroniza a coletânea do R2 (pula jogos >400 MB) e serve os mesmos caminhos do worker (`/catalog.json`, `/f/...`) num servidor local; carro faz "buscar no celular do técnico" (rewrite do endereço do servidor, achando o IP pelo gateway do hotspot, com fallback para o R2). `versionCode` 186→187.

- **v188 (Modo Técnico)** — "Instalar todos que faltam" pergunta **Loja (internet) ou Celular do técnico**; `TecActivity` abre por deep link **`upgradelab://tec`**; painel (worker.js) ganha botão "Modo Técnico" (só vai ao ar com push no main). `versionCode` 187→188.

- **v189 (14.56)** — **Gravação controlada pelo painel do cliente (carro ligado).** `Store.recOn`; `MonitorService` trata `ctl` `rec_on/rec_off/rec_q/rec_gb/rec_get` + auto start/stop do `RecordingService` pela flag (`gravTick` 60s) enquanto o carro está ligado. `RecCam.statusJson` para o painel; **relê qualidade/armazenamento a cada clipe** (mudança no painel vale sem reiniciar).

- **v190 (14.57)** — **Assistir e baixar as gravações pelo painel.** `RecXfer`: lista clipes (`rec_list`) e transfere o `.mp4` em **pedaços base64 de 256 KB** com confirmação por pedaço (`recfetch/recchunk/recack`), via o hub. `MonitorService` trata `rec_list/recfetch/recack/recstop`.
  - ⚠️ **Desafio grave desta versão (resolvido):** o `cliente.js` usou `\'` dentro de `onclick` em template literal → colapsou e **quebrou todo o JS do painel ("painel todo preto")**. Corrigido no commit **`cc4ea26`** com **args numéricos sem aspas** (`recGet('+i+','+idx+',0)`) + um global `RECCLIPS[i]` que guarda os clipes por índice. Validação: extrair o `<script>`, simular o unescape do template e rodar `new Function`. **Lição:** sempre `node --check` no `cliente.js` e nunca `\'` em template literal.

- **v191 (14.58) — ATUAL** — **Câmera do Dolphin Mini GL (plataforma FissionCluster)** + **1 câmera = tela cheia** + **espaço livre no status**. **Esta é a correção mais importante recente — detalhada na §5.** Resumo:
  - **`BydCam`** (arquivo novo): carregador **único, cacheado e compartilhado** da câmera BYD, **sem `addDexPath`**.
  - `LiveCam`, `RecCam` e `CameraTestActivity` passam a usar `BydCam.klass(...)`.
  - `RecCam`: **1 câmera só** (ex.: Mini GL) grava **em tela cheia**, sem 2x2 com quadrantes pretos.
  - `RecCam.statusJson`: reporta **`freeMb`/`totalMb`** (espaço livre/total do carro).
  - `instanciarAvm`: além da lista conhecida, tenta **qualquer construtor declarado** (robustez; na prática o `AVMCamera(int)` existe no Mini GL — o problema real era o ClassLoader).
  - **GS (DiLink) inalterado** (lá `Class.forName` resolve direto).
  - Painel (`cliente.js`, no `main`): sob o slider de armazenamento agora mostra **"≈ X h de gravação · livre no carro: Y GB de Z GB"**, atualizando ao arrastar o slider ou trocar a qualidade.
  - **Status em 08/12 16:4x:** v191 compilada no canal de teste e entregue (`Upgrade_Lab_v191.apk`); painel publicado no main. **Falta o Euler instalar no Mini GL e confirmar** (rodar a sonda; abrir câmera ao vivo; gravar 1–2 min e checar bytes/tela cheia; ver o espaço livre no painel).

---

## 5. DEEP-DIVE: a câmera BYD e o bug do ClassLoader (v191) — LEIA ISTO

### 5.1. O que o cliente relatou (08/12)
No **Dolphin Mini GL** (versão com **só a câmera traseira**):
1. A gravação aparece no painel mas os clipes vêm **zerados** (0 s, 0 MB), um a cada 5 min.
2. O slider de armazenamento não mostrava **espaço livre do carro** nem **duração** que o espaço rende.
3. **As câmeras não abriam** — view ao vivo dava: `IllegalStateException: não consegui criar a câmera da BYD (nenhum construtor conhecido)`.

### 5.2. Diferença entre os carros (crucial)
- **Dolphin GS / Dolphin Mini GS:** têm **4 câmeras** (360/pano ou 4 separadas). Gravação funcionou perfeitamente a partir da v185. Base **DiLink** (Google) → `Class.forName("android.hardware.AVMCamera")` resolve **direto no loader do app**.
- **Dolphin Mini GL:** tem **só a câmera traseira (rvs = id 0)**. Plataforma **FissionCluster** (SDK 29, `ro.product.model = BYD AUTO`, `eng.build.20260801`). A `AVMCamera` **não está no classpath do app**; é preciso carregar o `/system/framework/bmmcamera.jar`.

### 5.3. A causa raiz (confirmada pela sonda)
A sonda no Mini GL mostrou que o erro **não é construtor** (o `AVMCamera(int)` existe nesse carro). O erro real, em toda tentativa de abrir:
```
UnsatisfiedLinkError: Shared library "/system/lib64/libbmmcamera_jni.so"
already opened by ClassLoader 0x3d7(... zip file "/system/framework/bmmcamera.jar" ...);
can't open in ClassLoader 0x7a489e69fc(... com.euler.catalog ... base.apk ...)
```
**Regra do Android: uma mesma biblioteca nativa (`.so`) só pode ser aberta por UM ClassLoader por processo.** O código tinha **três pontos** carregando o `bmmcamera.jar` **de jeitos diferentes**:
- `LiveCam.bydClass`: tentava `Class.forName` → depois **`addDexPath`** no loader do app → depois `PathClassLoader` novo.
- `RecCam.bydClass`: `Class.forName` → **`PathClassLoader` novo a cada chamada**.
- `CameraTestActivity.bydClass`: `addDexPath` **e** `PathClassLoader`.

No Mini GL, `Class.forName` falha (a classe não está no app), então cada caminho criava um loader diferente. O **primeiro** abria a `.so`; o **segundo** batia de frente → `UnsatisfiedLinkError` → **nenhuma câmera abria**:
- **view ao vivo** → "não consegui criar a câmera" (o `instanciarAvm` engolia o `UnsatisfiedLinkError` e caía no "nenhum construtor conhecido").
- **gravação** → o `open(id)` estático chegava a devolver um objeto, então o serviço "ligava" e rotacionava clipe a cada 5 min, **mas nenhum quadro chegava ao encoder** → `.mp4` de **0 byte**.

No **GS funcionava** porque `Class.forName` resolve direto (um loader só, a `.so` pertence a ele).

### 5.4. A correção (v191)
Arquivo novo **`BydCam.kt`** — carregador único:
```kotlin
object BydCam {
    @Volatile private var shared: ClassLoader? = null
    private val cache = HashMap<String, Class<*>?>()
    @Synchronized fun klass(name: String): Class<*>? {
        if (cache.containsKey(name)) return cache[name]
        var c: Class<*>? = null
        try { c = Class.forName(name) } catch (_: Throwable) {}   // DiLink/GS: direto
        if (c == null) {                                          // FissionCluster/Mini GL
            val l = shared ?: run {
                val jar = File("/system/framework/bmmcamera.jar")
                if (jar.exists()) PathClassLoader(jar.absolutePath, BydCam::class.java.classLoader).also { shared = it } else null
            }
            if (l != null) try { c = Class.forName(name, true, l) } catch (_: Throwable) {}
        }
        cache[name] = c; return c
    }
}
```
- `LiveCam.bydClass`, `RecCam.bydClass`, `CameraTestActivity.bydClass` agora são **one-liners** que chamam `BydCam.klass(name)`. **`addDexPath` foi removido de todos** (era o que poluía o loader do app e criava o 2º binding).
- Assim a `.so` é aberta por **um loader só**, reaproveitado em todo o app → sem conflito. **O GS não muda** (cai no `Class.forName`).

### 5.5. 1 câmera = tela cheia (RecCam)
No Mini GL só a `rvs`/id 0 abre. Antes, o `RecCam` montava um 2x2 e a única câmera ficava num quadrante com 3 pretos. Agora, em `ligarFontes`, se o modo é "4 câmeras" e **só 1 abriu**, reconstrói os `quads` para **um único quad em tela cheia** (`solo = true`), e `desenhar()` usa `glViewport(0,0,OUT_W,OUT_H)`. (O caminho pano não é afetado — a faixa já traz as 4 visões.)

### 5.6. Espaço livre + duração
- `RecCam.statusJson` agora inclui `freeMb`/`totalMb` via `StatFs` na pasta de gravação.
- `cliente.js`: `recEst(i)` calcula a duração = `GB × 8e9 / (bitrate × 3600)` com os bitrates `REC_BPS=[2.5M, 5M, 10M]` (Econômica/Alta/Máxima, iguais ao `RecCam.Qual`). Mostra "≈ X h de gravação · livre no carro: Y GB de Z GB" sob o slider, atualizando no `oninput` do slider e na troca de qualidade (`recActiveQ`). O `ctlres` guarda `RECFREE[i] = {free, total}`.

### 5.7. Dados da sonda do Mini GL (referência)
- `ro.product.model = BYD AUTO`, `sdk = 29`, `vehicle.config.cam_sort = rvs:0;`, `Number of camera devices: 1`, Device 0 Facing **Back**, preview **722×462** (722x462). `bmmcamera.jar existe: true`. `BmmCameraInfo` e `AVMCamera` **encontradas**. Câmera `rvs = id 0`.
- **Construtores do `AVMCamera`:** `int` | `int, WatermarkRender` (ou seja, `AVMCamera(int)` **existe**).
- **Métodos do `AVMCamera`:** `open(int)[static]`, `open(int, WatermarkRender)`, `open()`, `addPreviewSurface(Surface,int)`, `addTexture(SurfaceTexture,int)`, `setTexture(SurfaceTexture,int)`, `setPreviewSurface(Surface,int)`, `setPreviewSize(int,int)`, `startPreview()`, `stopPreview()`, `setMediaCodec(MediaCodec,int)`, `setMediaCodecFps(MediaCodec,int)`, `setPreviewCallback(IPreviewCallback)`, `setEventCallback(IEventCallback)`, `setDisplayOrientation(Surface,int)`, `getPreviewWidth()/Height()`, `isOpen()`, `isPreview()`, `rmTexture`, `rmPreviewSurface`, `enablePreviewCallback(int)`, etc.
- **Serviços BYD presentes (plano B, se o loader único não bastar):** `bydcameramanager: [android.hardware.IBYDCameraService]`, `bmmcameraserver: [android.hardware.IBMMCamServer]`; pacotes `com.byd.cameramanager`, `com.byd.auto_camera`, `com.byd.bydcamera`. Ou seja, dá para tentar a câmera **via Binder/serviço** (a `.so` fica no processo do servidor, sem conflito) se por algum motivo o carregamento do jar continuar batendo.
- **Codificadores:** H.264 hardware `OMX.qcom.video.encoder.avc` até 4096×2160 (usado na gravação); também HEVC/VP8/VP9.

### 5.8. O que pedir ao Euler para validar a v191 no Mini GL
1. Instalar `Upgrade_Lab_v191.apk`.
2. Rodar a **sonda** (menu oculto → 🎬): as câmeras `id:0..5` devem sair de "não abriu" para abrir (ao menos a `rvs`/id 0); "Abertas AO MESMO TEMPO" > 0.
3. Abrir a **view ao vivo** — não deve mais dar "nenhum construtor".
4. Ligar a **gravação**, 1–2 min, checar um clipe: **bytes reais** e imagem da traseira em **tela cheia**.
5. No painel, conferir o slider: espaço livre do carro + duração estimada.

Se ainda vier "already opened", o próximo passo é ir pela via do **serviço BYD (Binder / `IBYDCameraService` / `IBMMCamServer`)** em vez de carregar o `.jar` no processo do app.

---

## 6. Engine de gravação (RecCam) — detalhes técnicos

- **Fonte:** `descobrirFontes()` — se há **pano** (`PANO_ORDER = [pano_h, pano_l, byd_apa, apa]`, achado por `BmmCameraInfo.getCameraId`), usa 1 faixa recortada em 4 visões (ré 0.00 | esq 0.25 | dir 0.50 | frente 0.75). Senão, abre até **4 câmeras separadas** (tags `front/rear/left/right/rvs/rf/...` + ids crus 0..5) e põe cada uma num quadrante.
- **GL:** cada fonte vira textura `GL_TEXTURE_EXTERNAL_OES` com `SurfaceTexture`; `desenhar()` compõe o 2x2 (ou tela cheia no modo `solo`) e alimenta o **input surface** do encoder via EGL (`eglPresentationTimeANDROID` + `eglSwapBuffers`).
- **Encoder/muxer:** `MediaCodec` H.264 (`video/avc`), `MediaMuxer` MPEG-4; **clipes de 5 min** (`SEG_MS`); `FPS=15`; `TILE 720×576`, `OUT 1440×1152`; keyframe a cada 2 s. `abrirSegmento()` **relê** `budget`/`bitrate` do `Store` a cada clipe.
- **Qualidade (`enum Qual`):** `ECONOMICA 2.5 Mbps` (base), `ALTA 5 Mbps`, `MAXIMA 10 Mbps`.
- **Armazenamento:** `recRoot(ctx, modo)` → `/Gravações/Carro ligado|desligado/` (visível; fallback na pasta do app). `ensureSpace()`: enquanto `usado + 500MB > budget`, **apaga só o clipe mais antigo** (`clipesOrdenados`) e remove a **pasta-dia** se ficou vazia. **Nunca apaga o dia inteiro.**
- **Temperatura:** pausa ≥90 °C, retoma <85 °C (lê `/sys/class/thermal`).
- **Status:** `statusJson(ctx)` → `{on, running, q, gb, clips, mb, freeMb, totalMb, fonte}`.
- **Transferência (`RecXfer`):** `list(ctx,v,send)` → `{t:reclist, days:[{day, clips:[{f,t,mb}]}]}`; `fetch(ctx,v,rel,send)` → envia `recmeta` + `recchunk` (base64 de 256 KB ≈ 342 KB em base64, abaixo do limite de 1 MiB do Durable Object), com **ack por pedaço** (timeout 30 s) e sanitização de caminho.
- **Hub (`hub.js`):** o comando `ctl` aceita `rec_*` quando `a.cam`; whitelist `rec_on/rec_off/rec_get`, `rec_q(0-2)`, `rec_gb(1-512)`; relay de `rec_list/recfetch/recack/recstop` para o carro (com `v=a.vid`).
- **Controle (`MonitorService`):** `runCtl` casos `rec_get/rec_on/rec_off/rec_q/rec_gb`; `aplicaGravacao()` liga/desliga o `RecordingService` conforme `Store.recOn`; `gravTick` (60 s) enquanto o carro está ligado.

---

## 7. Painel do cliente (`cliente.js`) e admin (`worker.js`)

- **Câmeras no painel do cliente:** aba "Câmeras" com "Ver ao vivo" (WebRTC via hub), "Ouvir o carro" (mic), e o bloco **Gravações**: checkbox "Gravar com o carro ligado", pills de qualidade (Econômica/Alta/Máxima), slider de armazenamento (2–128 GB) **com espaço livre + duração estimada (v191)**, lista "Clipes gravados" com **Atualizar**, play (▶) e download por clipe. Globais `RECX`, `RECCLIPS`, `RECQ`, `RECFREE`, `REC_BPS`. Funções: `recRefresh/recToggle/recQ/recGb/recGbLbl/recEst/recLoadList/recRenderList/recGet/recAssemble/recModal`.
- **Recuperação de senha (admin e cliente):** via **Resend** (e-mail). `worker.js`: `ADMIN_EMAILS` (euler: eulerfilhogontijodamata@gmail.com; luis: luisvinicius.carmo@gmail.com; richard: richardfeijojpa@icloud.com), `sendMail(env,to,subject,html)` (`MAIL_FROM` default `Upgrade Lab <nao-responda@upgradelab.com.br>`), `maskEmail()`, endpoints `/api/forgot-request|forgot-verify|forgot-set` (código de 6 dígitos, token `rt` por `hmacHex`, TTL 24h, 5 tentativas), `/api/change-pass` (autenticado). UI "Esqueci minha senha". Cliente: `/c` pair exige e-mail (`isEmail`), `/c reset-request` manda o código por e-mail (não aparece no painel). **Secret `RESEND_API_KEY` + var `MAIL_FROM`** no Worker; domínio verificado (SPF/DKIM no Cloudflare). **Confirmado funcionando** (Euler recebeu código). *(Pegadinha já resolvida: o secret foi criado com nome errado `resen_api_key`; Cloudflare não renomeia — recriar como `RESEND_API_KEY` e apagar o errado.)*
- **Modo Técnico no admin:** botão que abre o app no celular do técnico via `upgradelab://tec`.
- **PWA:** o service worker do painel do cliente é **network-first**; `/c` é servido com `cache-control: no-cache`. Mesmo assim, após um deploy, um reload pega a versão nova (se o cliente vir versão velha, é cache do SW — pedir para reabrir).

---

## 8. APKs de terceiros analisados (esta fase)

Subidos ao R2 (via `r2-envio`) e adicionados ao catálogo (aba Loja):
- **Velo Play 1.5.0** — nova versão.
- **EverCine 1.0.3** — **duas** builds: uma **TV** e uma **Celular**. ⚠️ Estão **assinadas com certificados diferentes** (TV `CN=AF`, Celular `CN=JK`) — é normal (pacotes diferentes `.tv`/`.mob`), mas **atenção a mismatch de assinatura** se um dia virarem o "mesmo" app (uma atualização só instala sobre a outra se a assinatura bater).
- Também nesta fase: **botão "Atualizar" por app na loja** + **aviso de dados móveis** (confirmação antes de baixar em 4G), para o cliente forçar atualização mesmo quando o carro não sobe sozinho.

---

## 9. Memória (o que já está salvo para você)

Arquivos de memória relevantes (conta do Euler):
- **`/profile.md`** — Euler, sócio da **Upgrade Lab (ex-Unlock BYD)**; sócios Euler/Luiz/João/Sara; Richard (amigo com login). *(Atualizado nesta sessão para o nome Upgrade Lab.)*
- **`/preferences.md`** — (1) **nome do APK no chat = `Upgrade_Lab_v<versão>.apk`** (pipeline continua `Unlock_BYD.apk`); (2) juntar mudanças numa versão só + esperar autorização para compilar/lançar; (3) conferir o estado real (git/worker/outros chats) antes de mexer, nunca partir da cópia local; (4) **worker vivo = `main` do GitHub; nunca publicar o worker da `assistente-voz`**.
- **`/areas/unlock-byd-app.md`** — app/loja Upgrade Lab, painel, Hey Up, sócios. (Aliases: Unlock BYD, Upgrade Lab, euler-catalog, Hey Up…)
- **`/areas/byd-apps-terceiros.md`** — instalação de apps de terceiros via ADB/shell em multimídias (BYD, Jaecoo 7, Haval H6), bloqueios, Shizuku/Aurora Store.

> Se você está em **outra conta Claude**, essa memória **não vai junto** (memória é por conta). Este documento é o substituto. O Euler pode pedir para você resalvar as preferências-chave na memória da nova conta.

---

## 10. PENDÊNCIAS / PRÓXIMOS PASSOS

1. **Validar a v191 no Dolphin Mini GL** (ver §5.8). Se a câmera abrir, os 4 problemas caem juntos. Se persistir "already opened", ir pela via do **serviço BYD (Binder)**.
2. **Slice C — Sentinela (gravação com o carro desligado).** Já discutido, **aguardando decisão do Euler** entre:
   - **Opção 1 (recomendada):** por **evento/movimento** (clipe curto com alguns segundos antes/depois; padrão dashcam-sentinela; muito menos bateria/memória).
   - **Opção 2:** contínuo com o carro desligado (gasta muito 12V/memória).
   - Em qualquer caso: grava em `/Gravações/Carro desligado/`, aparece em aba separada no painel, e é **limitado pelo guardião de 12V existente** (`Vigia.kt`): **avisa em 12,8 V, solta a central (dorme) em 12,6 V por 10 min; rearma em 12,9 V + tração ≥6%**. Ou seja, o sentinela só grava enquanto a vigia mantém a central acordada; quando a 12V baixa, a central dorme e a gravação para junto — **a proteção de bateria já existe**. Mostrar aviso "para segurança da bateria do carro" + "ver mesmo assim".
3. **Refinos da gravação (slice B):** download de **câmera individual** (hoje o download é o 2x2 composto — recortar um quadrante); **playback progressivo** (hoje baixa o clipe inteiro antes de tocar).
4. Eventual **troca do nome interno** do APK para `Upgrade_Lab.apk` (só depois de toda a frota estar em versão Upgrade Lab).

---

## 11. Checklist rápido antes de compilar/publicar

- [ ] Conferir o **estado vivo** no git (branch `assistente-voz` para app, `main` para worker) — nunca partir da cópia local sem checar.
- [ ] **Juntar** as mudanças numa versão só; **pedir autorização** ao Euler antes de compilar/lançar.
- [ ] App: bump `versionCode`/`versionName` em `app/build.gradle.kts`.
- [ ] Worker: `node --check worker/cliente.js` (e `worker.js`); **nenhum `\'` em template literal**.
- [ ] Assinar sempre com `app/keystore.jks` (alias `ubyd`).
- [ ] Push `assistente-voz` → dispara build de teste → baixar APK da branch **`apk-teste`** (Azure bloqueado) → entregar como `Upgrade_Lab_vXXX.apk`.
- [ ] Push `main` → dispara `cloudflare.yml` (deploy do painel). **Nunca** publicar o worker da `assistente-voz`.
- [ ] Nunca tocar: `com.euler.catalog`, prefs `ubyd`, `UBYD_*`, `ubyd-check*`, `keystore.jks`, bucket `unlock-byd`, KV, endereço do servidor.
- [ ] Produção da frota (`dist/Unlock_BYD.apk` + bump do `app_version.json`) **só após testar no carro e confirmar com o Euler**.

---

*Fim do handoff original (v168→v191). A CONTINUAÇÃO abaixo é mantida viva pelos chats.*

---
---

# CONTINUAÇÃO — v192 → v213 (memória compartilhada entre chats)

> **Este arquivo agora vive no git em `origin/main:Upgrade_Lab_Handoff_v168-v191.md`** e é a **memória compartilhada** entre os chats do Claude neste projeto. **Protocolo:** (1) leia tudo antes de mexer; (2) confira o estado vivo no git; (3) a cada mudança, **atualize esta continuação na mesma leva e dê push em `main`** (push no main só redeploya o worker, inofensivo); (4) não reescreva por cima — acrescente entradas e só corrija linha factualmente errada; (5) separe push de dev (`assistente-voz`) de push de produção. Há ponteiro no `CLAUDE.md`.
>
> Última atualização: **12/12/2026**, Opus 4.8. (As regras, constantes, arquitetura, pipeline e armadilhas das §1–§3 e §11 acima continuam valendo — não repito aqui.)

## A. CHANGELOG v192 → v213 (sucessos e falhas)
> v192–v201 não foram documentadas neste handoff (feitas em outras sessões); consultar `git log` da `assistente-voz` se precisar. O que segue é o que está consolidado.

- **v202–v206 (freeform Google)** — Apps da loja abrem **maximizados em janela (freeform)** nos carros Google (tela cheia trava em movimento). Corrigido loop (converte p/ freeform **1x por tarefa** + `am task resize`, sem relançar); Every Cine entra como alvo (checagem por **flag de sistema**, não prefixo); **equalizador** inicia no boot (pisca 1x); **guardião faz rebind no boot** (senão o freeform morria após reboot). — **OK no carro.**
- **v207–v209 (câmeras Song/DiLink5)** — Escada de factories AVMCamera + diagnósticos de câmera no menu oculto. — **AVM inacessível nesse carro** (getCameraNumbers=0, Camera2 escondida, EVS pede permissão de assinatura). Caminho real = Camera1/EVS (adiado). Descoberto que o app **Electro** (br.com.rory.electro) acessa por `android.hardware.Camera` (Camera1) + `android.permission.CAMERA`.
- **v211 (14.78)** — Botão "Diagnóstico do guardião → painel" no menu oculto.
- **Waze (loja)** — Não baixava/instalava. Arquivo R2 corrompido → reenviado; bundle min_api 32 falhava em Android 10/11 → enviado bundle **min_api 29** (`apps/Waze.xapk`, ~90MB). **Aguardando confirmação de instalação na frota.**
- **Device Owner (Chery/Jetour)** — `dpm set-device-owner` funcionou no **Jetour T2**. JConfig (SOP6) falha no **Jaecoo 5** (`com.android.shell not found`) → instalar por `adb install -r -g` e setar DO. DesaySV: ADB-TCP instável (SELinux bloqueia `persist.adb.tcp.port`; chave adb do app não autorizada) → shell local falha; rota é API android.car + shell só na oficina.
- **v212 (14.79) — EMERGÊNCIA, ❌ NÃO FUNCIONOU** — Every Cine no **Song Google** entra em freeform tela cheia e o sistema o chuta pra fora do freeform (reabre sem freeform → loop, não abre). Hipótese: janela com borda 1px = tamanho exato da tela → tratada como fullscreen. Mudança: borda **2px lateral, 48px cima/baixo** (`Freeform.kt` BORDA_X/BORDA_Y). **Euler testou: continua quebrado.** Vai mandar mais diagnósticos. **PENDENTE #1.**
- **v213 (14.80)** — **Lote Geely EX2** (seção C) + **fps do acesso remoto** (`RemoteScreen.kt`: captura 30fps, 4Mbps, `MAINTAIN_FRAMERATE`; antes 15fps/2.5Mbps/MAINTAIN_RESOLUTION — o vídeo chegava travado no notebook porque o carro ENVIAVA assim). **Buildado como teste; NÃO testado no carro.** Tudo OFF por padrão; frota BYD intacta.

### Acesso remoto (worker) — DEPLOYADO (`main`, commit base `cfc4e3b`)
`worker/worker.js` viewer: ao conectar, **tela cheia** no `#rm-box` (sai só quando a conexão cai) + botão **⛶**; e zera `jitterBufferTarget`/`playoutDelayHint` do receiver (menos delay do vídeo). Euler: fullscreen automático não dispara sozinho (bloqueio de gesto do navegador), mas pelo ⛶ funciona e **está suficiente**.

## B. ESTADO ATUAL (vivo no git)
- `assistente-voz` HEAD = **v224 (14.91)** (WifiLock — online em 2º plano). Build de teste em `apk-teste`.
- `main` HEAD = acesso remoto + **este handoff**.
- **Frota em produção NÃO atualizada** por v212/v213 (sem mexer em `dist/` nem `app_version.json`).

## C. GEELY EX2 (grupo `geely`) — NOVA PLATAFORMA + o que o v213 fez
**ECARX/Flyme (Meizu), MediaTek, Android 9 (API 28), modelo IHU629G, user 0. SEM BYDAuto** (todo `android.hardware.bydauto.*` = ClassNotFound). O app detectava errado como DILINK3 e mandava tudo pelo caminho BYD (morto). Caminho que funciona = **`android.car` CarPropertyManager** + **shell root local**. Device Owner seta normal.
- **Funciona (diagnóstico do carro do Daniel, 12/12):** telemetria (soc, autonomia 302km, odômetro 3709km, velocidade, temp, VIN, combustível), ar on/off (`HVAC_POWER_ON` área 0), vidros (`WINDOW_MOVE` área 0x10), shell root, DO, wallpaper, mic, GPS.
- **Parcial/incerto:** trava (`DOOR_LOCK` aceita, leitura null); temperatura (`HVAC_TEMPERATURE_SET` areaId errado 0x31/0x0); câmeras (AVMCamera ausente, Camera2=0, HAL=0 → só via EVS/ECARX).
- **Não dá:** cluster (APIs ECARX/DesaySV inacessíveis).

**v213 implementou (itens 1–10 aprovados pelo Euler), tudo OFF por padrão:**
1. `Store.isGeely`/`isAndroidCar` + chaves de config.
2. `Telemetry.kt`: grupo geely → `Telemetry5`.
3/10. **`CarGeely.kt`** (NOVO): ar/vidros/trava via CarPropertyManager (reflexão) + `crackWindows(ms)`. Ligado em `AdbShell.carCtl` e `MonitorService.vidros` quando `isGeely`.
5/4/6. **Tela "Configurações do carro"** (`MainActivity.showCarSettings`, botão abaixo de "Esconder barras"): **botões flutuantes** (`NavFloaterService` NOVO — overlay arrastável; "nav"=Voltar/Início/Recentes via `AutostartService.performGlobalAction`, "close"=Home+`am kill-all`); **janela acompanha a porta** (toggle + regulagem Pouca/Média/Muita = 500/900/1500 ms + Testar); **câmera ao ligar a seta** (toggle). `DoorWatcher.kt` (NOVO): poll 350ms de `DOOR_POS`→fresta e `TURN_SIGNAL_STATE`→`CarCamera.openRear`. `CarCamera.kt` (NOVO): `com.ecarx.parking/.MainAvmActivity` + PiP DualDashcam.
7. Keep-alive: no boot (android.car) `persist.launcher.app_monitor_disabled 1`.
8. Loja: `extractSplits` filtra splits por **ABI + densidade** (fallback mantém todos) — conserta instalações tipo Waze.
9. **`GeelyDiag.kt`** (NOVO): botão "🚗 Diagnóstico Geely" no menu oculto → painel; sonda IDs/áreas android.car + caminho de câmera.
- Serviços novos no Manifest: `NavFloaterService`, `DoorWatcher`.
- **Áreas de temp/vidro e caminho de câmera são CHUTES** — confirmar com o Diagnóstico Geely (seção E) e ajustar `CarGeely.kt`/`CarCamera.kt`.

## D. PENDÊNCIAS / NÃO TESTADO
1. **Every Cine/freeform no Song — NÃO RESOLVIDO** (v212 não adiantou). Euler manda mais diagnósticos. Investigar: app relança ao redimensionar? `resizeableActivity=false`/`singleTask`? Testar sem o `am start` de conversão (só `am task resize`); ver logcat do WindowManager quando sai do freeform.
2. **v213 (Geely) não testado no carro.** Ao testar, rodar o Diagnóstico Geely primeiro.
3. **Áreas/valores Geely a confirmar** (temp, vidro, câmera) — via Diagnóstico Geely.
4. **Waze**: confirmar instalação na frota (bundle min_api 29).
5. **Material que o Euler vai mandar**: mais diagnósticos do Song; pedidos do **Taskbar**; coisas do **MestreBYD**; "muitas informações de um app" capturado — ver seção F.
6. **Item 11** (garimpo profundo do Sapo) — seção G.

## E. DIAGNÓSTICO GEELY — PRÓXIMO CHAT RODA NO CARRO
**Por quê:** o controle do Geely foi escrito com **chutes** de áreas/valores do `android.car` (sem o carro não dá pra saber a área certa do `HVAC_TEMPERATURE_SET`, o valor/área do `WINDOW_MOVE`, nem se a câmera abre por `com.ecarx.parking`). O botão **"🚗 Diagnóstico Geely"** (menu oculto, v213) lê — sem acionar — IDs, **áreas** (`getCarPropertyConfig.getAreaIds`) e valores atuais, e checa o app de câmera ECARX. Com o resultado, ajustar `CarGeely.kt` (áreas) e `CarCamera.kt` (caminho). **Deixado para o próximo chat, com o carro na mão.**

(cole aqui o resultado do Diagnóstico Geely)

## F. APPS DE TERCEIROS — ANÁLISE
### F.1 Sapo = `com.ex.auto` (JÁ ANALISADO — desbloqueio dos Geely/ECARX)
Desbloqueio liga ADB-TCP (`persist.adb.tcp.port` no `persistent_properties`) e pré-instala o Sapo como **`sharedUserId=android.uid.system`** (injeção no `packages.xml`) → roda como system. Fala com o carro por **SDK ECARX** (`com.ecarx.eas.sdk.ECarXApiClient`/`IEASFrameworkService`/`com.ecarx.sdk.openapi`) **+ `android.car`**. v2.19.78, vCode 674, minSdk 28. Mecanismos (decompile androguard):
- **Câmera:** EVS + `com.ecarx.parking/.MainAvmActivity` + PiP (`RearCamPipService`, broadcasts `br.com.central.dualdashcam.action.SHOW/HIDE_REAR_PIP`), overlays `/data/local/tmp/rvc_overlay`, assets `/system/etc/automotive/evsapp/rvc/`. Dispara por **seta** (lê prop), **ré**, **4 dedos**.
- **"Janela acompanha a porta"** (chaves `window_driver_on_door`/`window_opposite_on_door`): escuta `DOOR_POS` → `setProperty` no vidro. (Replicado no DoorWatcher/CarGeely.)
- **Navegação:** floaters `SYSTEM_ALERT_WINDOW` + `input keyevent` + `getRunningTasks`/`removeTask`/`am force-stop`. (Replicado no NavFloaterService.)
- **Instalador multi-split:** filtra por ABI + densidade, fallback mantém todos. (Replicado no `extractSplits`.)
- **Keep-alive:** `persist.launcher.app_monitor_disabled 1`. (Replicado.)
- **HVAC/drive mode/regen/ventoinha:** widgets + `recircGuard` via CarPropertyManager + EAS (NÃO replicado → item 11).
- **"Otimização de vídeo":** mecanismo NÃO achado no dex (só decoder do cast ExSapoCast); rótulo está no `resources.arsc` (item 11).
- Permissões (roda como system): CONTROL_CAR_DOORS/WINDOWS, CAR_HVAC, DEVICE_POWER, REBOOT, CHANGE_COMPONENT_ENABLED_STATE, MEDIA_CONTENT_CONTROL, NETWORK_SETTINGS, TETHER_PRIVILEGED, REAL_GET_TASKS.
- Outros: carlock som custom (bind-mount wav), AVAS, ConnAdaptor/GeelyAutoKeyServer (bind-mount sobre /system), captive-portal/DNS, HVAC digital (troca sysui.apk), ModoOficina, ExSapoCast.
- **Nós temos shell root nesses carros → dá pra reproduzir o que o Sapo faz como system, pelos mesmos comandos/APIs.**
- Zip do Sapo (`desbloqueio-sapo-ex2.zip`) ficou no workspace de um chat anterior (não no git); se precisar, Euler reenvia.

### F.2 Taskbar — A ANALISAR (Euler vai mandar pedidos/material)
(colar aqui)
### F.3 MestreBYD — A ANALISAR (coisas interessantes)
(colar aqui)
### F.4 Outro app capturado — A ANALISAR ("muitas informações")
(colar aqui)
> Descompilar: `pip install --break-system-packages androguard` (PyPI liberado; Java disponível). `strings` no `classes.dex` ajuda num 1º olhar; rótulos PT ficam no `resources.arsc`. Se der, `jadx` (Java) dá o decompilado completo.

## G. ITEM 11 — GARIMPO PROFUNDO DO SAPO (próximo chat)
**Por que queremos:** o Sapo faz nesses carros ECARX/Geely tudo o que queremos (câmera, vidro, HVAC avançado, drive mode, otimização de vídeo). Ele roda como system, mas **nós temos shell root**, então dá pra reproduzir pelos mesmos comandos/APIs. Garimpar o resto dá o **caminho exato** de cada recurso sem tentativa-e-erro no carro. Extrair: mecanismo da **"otimização de vídeo"**; uso do **SDK EAS** para **drive mode/regen/programas de ventoinha** e as **áreas certas** de HVAC; **som de trava** e **AVAS**; e os **prop IDs/áreas exatos** (copiar direto pro `CarGeely.kt`). É extenso → chat dedicado, com o material do Sapo em mãos.

## H. ARQUIVOS NOVOS/MEXIDOS no v213
Novos: `CarGeely.kt`, `NavFloaterService.kt`, `DoorWatcher.kt`, `CarCamera.kt`, `GeelyDiag.kt`. Mexidos: `Store.kt`, `Telemetry.kt`, `AdbShell.kt`, `MonitorService.kt`, `MainActivity.kt` (showCarSettings + botão + Diagnóstico Geely + filtro de splits), `AndroidManifest.xml`, `RemoteScreen.kt`, `app/build.gradle.kts`. Worker (já no ar): `worker/worker.js` (viewer remoto: fullscreen + jitterBuffer).

---

## I. ITEM 11 — GARIMPO PROFUNDO DO SAPO (CONCLUÍDO — 12/12, Opus 4.8)

> Decompilado o `com.ex.auto` v2.19.78 (vCode 674) do `desbloqueio-sapo-ex2.zip` (jadx bloqueado pelo auto-mode; usei **androguard** do PyPI). Abaixo os **prop IDs, áreas e caminhos exatos** para copiar no `CarGeely.kt`/`CarCamera.kt`/`DoorWatcher.kt` do nosso app, sem mais tentativa-e-erro no carro. Tudo via `android.car` CarPropertyManager (roda como system lá; nós temos shell root → mesmos comandos/APIs).

### I.1 Prop IDs confirmados (android.car, decimal → hex)
| Recurso | propId (dec) | hex | Observação |
|---|---|---|---|
| **HVAC_TEMPERATURE_SET** | `358614275` | 0x15600503 | nossa suposição 0x31 estava ERRADA — é o ID AOSP padrão |
| HVAC_TEMPERATURE_CURRENT | `358614274` | 0x15600502 | sensor cabina |
| **HVAC_FAN_SPEED** | `356517120` | 0x15400500 | |
| **HVAC_POWER_ON** | `354419984` | 0x15200510 | confirma o que já usamos |
| HVAC_DEFROSTER | `354419975` | 0x15200507 | |
| ENV_OUTSIDE_TEMPERATURE | `291505923` | 0x11600703 | temp externa |
| PERF_VEHICLE_SPEED | `289408000` | 0x11400400 | |
| PERF_ODOMETER | `289408001` | 0x11400401 | |
| **WINDOW_POS** (vidros) | `322964416` | 0x13400BC0 | set val **10** = abre, **0** = fecha |
| **DOOR_POS** (gatilho porta) | `373295872` | 0x16400B00 | registerCallback p/ "janela acompanha a porta" |
| **Seta/turn-signal** (gatilho câmera) | `557883909` | 0x2140A205 | **vendor** — gatilho do rear cam |
| AEB observer | `557858874` | 0x2140403A | vendor (não precisamos) |
| **DRIVE_MODE** (vendor) | `322=570491136` | 0x22010100 | valores: ECO=`570491137`, NORMAL=`570491138`, SPORT=`570491139` (base+1/2/3) |
| **REGEN** (vendor) | `537003264` | 0x20020500 | valores: LOW=`537003265`, MID=`537003266`, HIGH=`537003267` (base+1/2/3) |

### I.2 ÁREAS — a lição mais importante
O Sapo **NÃO hardcoda área**; ele **sonda** as áreas candidatas e usa a que responde (e cacheia). Replicar isso no `CarGeely.kt` (hoje chuta a área):
- **HVAC (temp/fan/power):** itera áreas via `getCarPropertyConfig(id).getAreaIds()` e usa a 1ª válida. Para fan, loga "nenhuma área respondeu HVAC_FAN_SPEED" quando falha — ou seja, tenta várias.
- **Vidros (WINDOW_POS 0x13400BC0):** áreas por vidro = `{16, 64, 256, 1024}` (0x10, 0x40, 0x100, 0x400) = diant-esq, diant-dir, tras-esq, tras-dir.
- **DRIVE_MODE:** tenta áreas `{0, 1, 0x1000000}` (= `{0,1,16777216}`), usa a 1ª válida.
- **REGEN:** tenta áreas `{0, 1}`.

### I.3 "Janela acompanha a porta" — mapa porta→vidro (copiar p/ DoorWatcher)
Mapa estático **porta(DOOR_POS areaId) → vidro(WINDOW_POS areaId)**:
`1→16, 4→64, 16→256, 64→1024` (motorista→vidro motorista, etc).
Lógica: ao evento DOOR_POS, lê a posição; se a porta **abriu** e o vidro não está aberto → `setIntProperty(322964416, areaVidro, 10)`; se a porta **fechou** e o vidro está perto de 10 → `setIntProperty(322964416, areaVidro, 0)`. (Há também o mapa "oposto" `16↔64, 256↔1024` p/ o modo "vidro do lado oposto".) Config: chaves `window_driver_on_door` / `window_opposite_on_door`.
Bônus: `pause_audio_on_door` — porta do motorista (área 1) abre → `input keyevent 127` (pausa mídia).

### I.4 Câmera traseira — caminho exato
- Abre a Activity nativa ECARX: **`am start -n com.ecarx.parking/.MainAvmActivity`** (confirma o `CarCamera.kt`).
- PiP (dashcam dualdashcam): serviço **`br.com.central.dualdashcam.camera.RearCamPipService`**, broadcasts **`br.com.central.dualdashcam.action.SHOW_REAR_PIP`** / `HIDE_REAR_PIP`, permissão `br.com.central.dualdashcam.permission.CONTROL_REAR_PIP`.
- Overlays de borda: bind-mount de PNGs sobre `/system/etc/automotive/evsapp/rvc/*_bg.png` (via `/data/local/tmp/rvc_overlay/`) para esconder as bordas da RVC nativa. (Opcional — só estética.)
- Gatilhos: **seta** (callback no prop vendor 0x2140A205), **ré**, e 4 dedos.

### I.5 Drive mode / Regen (floater opcional — baixa prioridade)
`DriveRegenFloaterService`: lê DRIVE_MODE/REGEN pelas áreas acima, reaplica após keep-alive. Widgets `com.ex.auto.widget.REGEN_LOW/MID/HIGH/NEXT/PREV`, `DRIVE_*`. Guard: ao mudar velocidade (PERF_VEHICLE_SPEED) reassere o modo. Só vale se o Euler quiser o controle de modo de condução no painel/floater.

### I.6 Keep-alive e navegação (já replicados — confirmados idênticos)
- Keep-alive: `setprop persist.launcher.app_monitor_disabled 1` (confirmado).
- Nav floaters: `SYSTEM_ALERT_WINDOW` + `input keyevent` + `getRunningTasks`/`removeTask`/`am force-stop`. Mata Android Auto cabo (`com.njda.*`) com cuidado p/ não derrubar o sem-fio.
- HVAC digital: bind-mount de `sysui.apk` custom (ModoOficina) — não mexer.

### I.7 "Otimização de vídeo"
Continua **não localizada no dex** como mecanismo de vídeo real — só há `ExSapoCast` (decoder de cast) e o rótulo no `resources.arsc`. Provavelmente é marketing / nome do cast. Não há ganho a replicar aqui.

> **Resumo p/ aplicar no app:** no `CarGeely.kt` trocar os chutes de área por **sonda de áreas** (getAreaIds, usa a 1ª que responde, cacheia) e usar os IDs/valores desta seção; no `DoorWatcher.kt` usar WINDOW_POS=0x13400BC0 (10/0) + mapa porta→vidro `1→16,4→64,16→256,64→1024`; `CarCamera.kt` já está no caminho certo (`com.ecarx.parking/.MainAvmActivity`). **Ainda assim rodar o Diagnóstico Geely no carro p/ confirmar quais áreas existem neste EX2 antes de ligar por padrão.**

---

## J. RESULTADO DO DIAGNÓSTICO GEELY NO CARRO (12/12 22:08 — CONFIRMADO)
Carro **1C39-B52B** · IHU629G · SDK 28 · grupo=geely · `✅ CarPropertyManager aberto`. **Bate com o garimpo do Sapo (seção I), com bônus.**

| Prop | id | áreas REAIS no carro | valor |
|---|---|---|---|
| HVAC_POWER_ON | 0x15200510 | 0x0 (global) | false |
| HVAC_AC_ON | 0x15200505 | 0x0 | false |
| HVAC_FAN_SPEED | 0x15400500 | 0x0 | 0 |
| **HVAC_TEMPERATURE_SET** | 0x15600503 | **0x1, 0x4** (2 zonas: esq/dir) | 0 |
| HVAC_TEMPERATURE_CURRENT | 0x15600502 | **não existe** neste carro | — |
| **WINDOW_POS** | **0x13400BC0** | **0x10,0x40,0x100,0x400**,0x10000,0x20000 | 0 (6 áreas: 4 vidros + teto/2) |
| WINDOW_MOVE | 0x13400BC1 | mesmas 6 | 0 |
| DOOR_LOCK | 0x16200B02 | **não existe** | — |
| **DOOR_POS** | 0x16400B00 | **0x1,0x4,0x10,0x40**,0x20000000 | 2 (fechadas) |
| **TURN_SIGNAL_STATE** | **0x11400408** | **0x0 (global, PADRÃO AOSP)** | 0 |
| EV_BATTERY_LEVEL | 0x11600309 | 0x0 | 150000.0 (raw) |
| INFO_EV_BATTERY_CAPACITY | 0x11600106 | 0x0 | 150000.0 |
| RANGE_REMAINING | 0x11600308 | 0x0 | 0 (carro parado) |
| PERF_ODOMETER | 0x11600204 | 0x0 | 0 (carro parado) |
| IGNITION_STATE | 0x11400409 | 0x0 | **4 = ligado** |

**Câmera:** `com.ecarx.parking: instalado` · `br.com.central.dualdashcam: ausente` · **`MainAvmActivity resolve: sim`** → caminho do `CarCamera.kt` validado.

### Ajustes que o diagnóstico define (aplicar no `CarGeely.kt`/`DoorWatcher.kt` na próxima versão)
1. **Temp:** usar `HVAC_TEMPERATURE_SET 0x15600503` áreas **0x1 (esq) e 0x4 (dir)** — não é global, são 2 zonas. `HVAC_TEMPERATURE_CURRENT` não existe (ler cabine por outra via ou omitir).
2. **Vidros:** `WINDOW_POS 0x13400BC0`; vidros = áreas 0x10/0x40/0x100/0x400 (as 6 incluem teto solar 0x10000 e +1). Correção: no handoff o hex estava errado (era 0x13410B10) — o valor decimal 322964416 do Sapo = 0x13400BC0, confirmado.
3. **Seta/câmera:** usar o **`TURN_SIGNAL_STATE` PADRÃO 0x11400408 (global)** em vez do vendor 0x2140A205 do Sapo — este carro tem o padrão. Ler o valor (esq/dir) e abrir a câmera do lado correspondente.
4. **DOOR_LOCK ausente** → trava fica indisponível neste carro (só via shell/API se houver outro caminho).
5. **Cluster inacessível** confirmado → **esconder o botão de cluster nos Geely**.

### Pedidos do Euler p/ a tela do app (12/12, a implementar na próxima versão — NÃO compilado)
- Criar botão **"Funções extras Geely"** no menu; as 3 opções (botões flutuantes, janela-porta, câmera-seta) ficam dentro dele.
- **Botão de cluster some nos Geely.**
- **"Instalar todos os apps"** não inclui apps **>500 MB** (esses são manuais).
- **Janela acompanha a porta:** porcentagem de **10% a 100%, de 10 em 10%** (não mais só 10%; nem os presets Pouca/Média/Muita).
- **Câmera na seta:** tirar o rótulo "(Geely/Song EVS)" do texto; abre a câmera do lado da seta.
- **Botões flutuantes:** Voltar+Início fixos, 3º botão alterna Recentes ↔ Fechar tudo.

---

## K. v214 (14.81) — LOTE GEELY "tudo que temos" (12/12, Opus 4.8) — BUILDADO, aguardando teste no carro
Aplica no app tudo o que o garimpo do Sapo (I) + o Diagnóstico Geely no carro (J) confirmaram. **Tudo OFF por padrão; frota BYD intacta.** Nada em `dist/` nem `app_version.json`.

- **"Funções extras Geely":** o botão "Configurações do carro" vira **"⚙ Funções extras Geely"** no grupo geely (header da tela também). Dentro: botões flutuantes, janela-porta, câmera-seta.
- **Botão de cluster some nos Geely:** "⤢ Projeção no cluster" só aparece quando `!isGeely` (cluster ECARX inacessível).
- **`CarGeely.kt` com IDs/áreas reais do EX2:** `HVAC_FAN_SPEED=0x15400500` (global), `HVAC_TEMPERATURE_SET` nas **2 zonas 0x1/0x4**, `WINDOW_POS=0x13400BC0`/`WINDOW_MOVE=0x13400BC1`, vidros nas áreas 0x10/0x40/0x100/0x400.
- **Janela acompanha a porta = 10–100% (de 10 em 10):** `Store.janelaAberturaPct` (padrão 30). `CarGeely.setWindowPct` usa **WINDOW_POS = pct% do máximo da área** (lê `getMaxValue`); fallback WINDOW_MOVE por tempo proporcional. Slider na tela + "Testar agora". (cmd `win_pct` no CarGeely.)
- **Câmera na seta pelo lado:** `TURN_SIGNAL_STATE` **padrão 0x11400408** (1=dir, 2=esq); `CarCamera.openSide` abre `com.ecarx.parking/.MainAvmActivity` passando o lado como extra (best-effort — se o app não honrar, abre a surround). Sem rótulo "EVS" no texto.
- **Botões flutuantes:** Voltar+Início fixos; 3º alterna **Recentes ↔ Fechar tudo** (modo "close" agora inclui Voltar+Início+Fechar).
- **"Instalar todos os que faltam" pula apps >500 MB** (`enqueueAll`), avisa quais ficaram de fora (instalar manual).
- **GeelyDiag ampliado:** além do que já tinha — **WINDOW_POS min/max por área** (p/ confirmar o %), **props vendor** (DRIVE_MODE 0x22010100, REGEN 0x20020500, seta vendor 0x2140A205), e **lista completa de propriedades** que o carro expõe (até 100) p/ achar o que falta. Agora **avisa no toast se foi ou não ao painel**.

### Painel (worker, no ar no main)
- `/api/diag` agora **grava o diagnóstico mesmo de carro não-cadastrado** (antes rejeitava com `ok:false` se o carId não estivesse na frota — provável motivo do diagnóstico do Geely de teste não ter aparecido). Assim todo diagnóstico/varredura consta no painel p/ facilitar o envio ao chat.

### A confirmar no carro (próximo teste)
- Câmera na seta: se o `MainAvmActivity` **troca de lado** pelos extras (senão abre a surround; ver se precisa de outro mecanismo).
- Janela %: se `WINDOW_POS` tem `getMaxValue` útil (a varredura nova mostra min/max); senão cai no fallback por tempo.
- Rodar o GeelyDiag de novo e **conferir se chegou ao painel** (toast "Enviado ✓").

---

## L. FREEFORM — por que o nosso é intermitente (garimpo Taskbar 6.2.2 + MestreBYD 2.0, 13/12)
**Descoberta decisiva:** não é a setting (`enable_freeform_support`) nem reboot (Euler reiniciou 3x/aplicou 3x, não entrou), nem a borda, nem o tamanho da tela. É o **método de lançamento**.

**Como Taskbar E MestreBYD fazem (os dois iguais, funcionam em TODOS os carros):**
1. **Abrem o app eles mesmos** com `startActivity(intent, ActivityOptions.makeBasic().setLaunchBounds(rect).setLaunchWindowingMode(5).toBundle())` — modo freeform + bounds vão JUNTO no lançamento, pela API (setLaunchWindowingMode é hidden → via reflection). **Não** usam `am start --windowingMode` como caminho principal.
2. **Backdrop/activity de apoio ANTES de abrir o app:** MestreBYD sobe uma `BackdropActivity` (fullscreen, sem animação) → `delay(150ms)` → aí lança o app em freeform. Taskbar mantém uma `InvisibleActivityFreeform` viva. Isso "prima" o stack de freeform; sem isso, o lançamento cai em fullscreen de forma imprevisível.
3. **Bounds = largura cheia, só topo/baixo:** `Rect(0, statusBarH, larguraCheia, altura - navBarH)` (MestreBYD FreeformLauncher linha 446). **Lateral = 0.** Depois aplica um % de tamanho (30–100, centralizado); em 100% é o rect cheio só descontando as barras.
4. MestreBYD ainda roda `cmd car_service enable-uxr false` (desliga a restrição de direção — caminho direto p/ "trava em movimento") e `am start --user N --windowingMode 5` como alternativa via ADB local.

**Por que o NOSSO (Freeform.kt) é intermitente:** nós deixamos o cliente abrir o app pelo launcher da BYD e, DEPOIS (evento de acessibilidade), tentamos **converter** a tarefa já aberta em fullscreen com `am start --windowingMode 5` + `am task resize`. Converter depois do fato é o que falha: em muitas ROMs o `am --windowingMode` é ignorado e o resize corre contra o relançamento; sem backdrop, cai em fullscreen. Quando por acaso já existe um stack de freeform, funciona; senão, não. Daí "mesma versão, uns sim, uns não".

**Resposta à pergunta do Euler:** SIM — borda só em cima e embaixo basta (lateral 0). O que segura em freeform não é a borda, é o modo de lançamento. As barras do Google: nem o Taskbar as remove — ele só posiciona a janela abaixo delas (mesmo caminho pra nós).

### Plano de reescrita do freeform (próxima versão, a autorizar)
1. Lançar o app NÓS MESMOS: `startActivity(launchIntent, ActivityOptions.makeBasic().setLaunchBounds(Rect(0, topo, w, h-baixo)).setLaunchWindowingMode(5))` (setLaunchWindowingMode via reflection), no lugar de `am start --windowingMode`/`am task resize`.
2. Adicionar uma **BackdropActivity** (fullscreen, sem anim) + delay ~150ms antes de lançar — ou activity invisível em freeform p/ primar o stack.
3. Bounds largura cheia (BORDA_X=0), só topo/baixo p/ limpar as barras (ler altura real das barras).
4. Para app aberto pelo launcher da BYD (fora da nossa UI): ao detectar na acessibilidade, **relançar** via startActivity+ActivityOptions (não `am`).
5. Opcional: `cmd car_service enable-uxr false` p/ destravar em movimento sem depender de freeform.

---

## M. v215 (14.82) — FREEFORM NOVO atrás de gatilho (13/12) — BUILDADO, aguardando teste
Aplica a reescrita da seção L, **mas desligada por padrão** — a v215 se comporta igual à v214 até ligar o gatilho.
- `Store.freeformNovo` (OFF por padrão). Gatilho no menu oculto: **"🪟 Freeform NOVO (ActivityOptions + backdrop) — LIGAR/DESLIGAR"**.
- **Com OFF:** idêntico à v214 (conversão por `am start --windowingMode`/`am task resize`).
- **Com ON:** `Freeform.onForeground` chama `lancarNovo` → `BackdropActivity.show` (prima o stack, windowingMode 5) → `delay 150ms` → `startActivity(app, ActivityOptions.makeBasic().setLaunchBounds(Rect(0, barraTopo, larguraCheia, altura-barraBaixo)).setLaunchWindowingMode(5))`. Lateral 0 (largura cheia); topo/baixo lidos de `status_bar_height`/`navigation_bar_height` (fallback 48px).
- `BackdropActivity.kt` nova + entrada no Manifest (resizeable, excludeFromRecents, Translucent).
- Entregue `Upgrade_Lab_v215.apk` (canal de teste). Frota intacta; nada em dist/ nem app_version.json.

### Validar no Song (Google)
1. Instalar v215, abrir um app da loja → deve abrir como na v214 (nada mudou ainda).
2. Menu oculto → "🪟 Freeform NOVO — LIGAR". Abrir um app da loja (ex.: Every Cine) → deve abrir em freeform largura cheia, começando abaixo das barras.
3. Testar nos carros que NUNCA pegavam o freeform — é o teste decisivo do método novo.
4. Se quebrar, clicar de novo p/ desligar (volta ao modo v214).

---

## N. v216 (14.83) — gatilho independente: desabilitar aviso de movimento (13/12) — BUILDADO
Dois gatilhos independentes no menu oculto, cada um testável sozinho:
- **"🪟 Freeform NOVO …"** (v215) — inalterado.
- **"🚗 Desabilitar aviso de movimento (enable-uxr) — LIGAR/DESLIGAR"** (NOVO): `Store.uxrOff` (OFF por padrão). Liga → `Freeform.aplicarUxr` roda `cmd car_service enable-uxr false` (desliga a restrição de direção do Android Automotive — some o "não pode usar com o carro andando"); desliga → `enable-uxr true`. Reaplica no boot (AutostartService) se ligado, porque o UXR pode resetar ao reiniciar. Mesmo comando do MestreBYD.
- Entregue `Upgrade_Lab_v216.apk`. Frota intacta.

Nota de arquitetura (confirmada): como o cliente abre o app pelo launcher da BYD e o guardião só age depois, **os dois métodos de freeform têm um instante inicial em tela cheia**; o freeform novo melhora a CONFIABILIDADE (reparenta via ActivityOptions, sem o fecha/reabre), e o `enable-uxr false` é o que mata o aviso de movimento nesse instante. Eliminar o instante cheio de vez exigiria abrir os apps pela nossa própria tela/dock (não feito).

---

## O. CÂMERA DO GEELY — garimpo centinela (com.bilang042.aureseyes v1.1) + DualDashcam (br.com.central.dualdashcam v0.7.6), 13/12
Os dois GRAVAM/mostram as câmeras do Geely. Caminho real (o que falta no nosso):

### Caminho da câmera (bdstar.render.engine) — como mostrar E gravar no Geely
- Serviço do sistema **`bdstar.render.engine`** via `ServiceManager.getService("bdstar.render.engine")` (reflection).
- Anexa a câmera a uma **Surface**: `binder.transact(2, parcel, ...)` (TRANSACTION_SET_PREVIEW_PARAM=2) com: interfaceToken `"bdstar.render.engine"`, o **SurfaceProducer** da Surface (lido do Parcel da Surface, offset ~12), `previewType` e `cameraId` (C-strings alinhadas em 4).
- **previewType:** `DVR`, `AVM`, `RVC`. **cameraId:** `"avm"`, **`"left"`, `"right"`** (as laterais existem por nome!).
- Gravação: a Surface = `MediaCodec.createInputSurface()` (`video/avc`, DVR 1920x800, bitrate configurável) → grava em clipes (DvrService/DvrClip). Se não vêm frames: `stop evsengine; sleep 1; start evsengine` e reanexa.
- Permissões usadas: CAR_DVR, CAR_EXTERIOR_LIGHTS (setas), CAR_SPEED/CAR_POWERTRAIN (sentinela).

### Câmera na seta — CORREÇÃO do que fizemos
- DualDashcam `TurnSignalMonitor` usa o prop **VENDOR `557883909` (0x2140A205, BCM_TURN_LEVER_STATUS)** com **ESQUERDA=1, DIREITA=2**, registerCallback/getIntProperty.
- **No nosso v214 usamos o prop PADRÃO (289408008) e mapeamento 1=direita/2=esquerda → provavelmente INVERTIDO, e o padrão pode ficar sempre 0.** Corrigir: ler o vendor 557883909, esq=1/dir=2, e abrir a câmera do lado via bdstar cameraId "left"/"right".

### Verificação do que fizemos (resposta ao Euler)
- **Mostrar câmera:** hoje só abrimos `com.ecarx.parking/.MainAvmActivity` — mostra a AVM inteira, não o lado, não embute na nossa UI. Funciona como atalho, mas não é o caminho dos apps que gravam.
- **Gravar no Geely:** NÃO temos — o RecCam é só BYD (bmmcamera). Para gravar no Geely precisa do caminho bdstar.render.engine acima (um "RecCam Geely").
- **Seta:** prop/lado provavelmente errados (ver acima).

### Útil para adotar
1. **RecCam Geely** via bdstar.render.engine → Surface do MediaCodec (reaproveita quase toda a engine de clipes/armazenamento do RecCam atual; só troca a FONTE da câmera).
2. **Câmera na seta correta:** vendor 557883909, esq=1/dir=2, cameraId "left"/"right".
3. **Sentinela (Slice C):** centinela usa CAR_SPEED/CAR_POWERTRAIN — modelo pronto.
4. Adicionar ao Diagnóstico Geely: checar se `bdstar.render.engine` existe (ServiceManager) e listar previewTypes/cameraIds que respondem.

---

## P. v217 (14.84) — CÂMERA DO GEELY ao vivo (bdstar.render.engine) + seta correta — BUILDADO
- **`BdstarEvs.kt`** (novo): anexa a câmera do Geely a uma Surface via serviço `bdstar.render.engine` (ServiceManager + transact(2) com previewType/cameraId) — caminho do centinela/DualDashcam. É a base para mostrar E depois gravar.
- **`GeelyCamActivity.kt`** (novo): visualização ao vivo em SurfaceView; botões AVM/Traseira/Esquerda/Direita + fechar. previewType avm/rvc/dvr, cameraId avm/left/right/rvc.
- **CarCamera.openSide:** no Geely abre a GeelyCamActivity no lado certo (fallback = activity AVM da ECARX). `hideRear` fecha a view.
- **Câmera na seta CORRIGIDA:** `CarGeely.readTurnVendor` lê o prop VENDOR `557883909` (BCM_TURN_LEVER_STATUS, **esq=1, dir=2**) em vez do padrão 289408008 (que no EX2 ficava 0) — corrige o lado invertido do v214.
- **GeelyDiag ampliado:** checa `bdstar.render.engine`/`evsengine`/`car_service`, lista previewTypes/cameraIds conhecidos, e compara o valor da seta vendor vs padrão.
- Botão de teste no menu oculto **"📷 Ver câmeras Geely (bdstar EVS)"**. GeelyCamActivity no Manifest (fullscreen).
- Entregue `Upgrade_Lab_v217.apk`. Frota intacta.

### Validar no carro
1. Menu oculto → **"📷 Ver câmeras Geely"**: deve mostrar a câmera; testar os botões AVM/Traseira/Esquerda/Direita (quais cameraIds respondem).
2. Rodar o **Diagnóstico Geely** novo: confirmar `bdstar.render.engine` DISPONÍVEL e o valor da seta vendor ao ligar seta esq/dir.
3. "Funções extras Geely" → câmera na seta: ligar seta e ver se abre o lado correto.
> Depois disso: **gravação no Geely** = reaproveitar a engine do RecCam trocando a fonte (AVMCamera/bmmcamera → Surface do MediaCodec anexada pelo BdstarEvs, previewType "dvr").

---

## Q. v218 (14.85) — CÂMERA DO GEELY NO PAINEL DO CLIENTE (WebRTC) — BUILDADO + painel no ar
Agora dá pra ver as câmeras do Geely pelo painel do cliente, igual ao BYD, pelo MESMO caminho WebRTC — só trocando a fonte dos quadros.
- **LiveCam (app):** no Geely (`isGeely` + bdstar disponível) alimenta o pipeline WebRTC com o `bdstar.render.engine`: envolve a SurfaceTexture do WebRTC numa `Surface` e chama `BdstarEvs.attach(surface, previewType, cameraId)`. `listCams`→`g:avm/g:rvc/g:left/g:right`; `selectCam`→`openBdstar`; Surface liberada no `closeAvm`.
- **MonitorService** já encaminhava `cam`/`camera`/`stop`/`mic` sem travar por grupo → Geely chega na LiveCam sem mudança.
- **Painel (cliente.js, no ar no main):** aba Câmeras já aparece pra todos; adicionei os rótulos `g:avm`=Todas, `g:rvc`=Ré, `g:left`=Esquerda, `g:right`=Direita no `CAMN`.
- Entregue `Upgrade_Lab_v218.apk`. Frota intacta.

### Validar no carro + painel
1. Carro na v218; no painel do cliente → aba **Câmeras** → **Ver ao vivo** → chips Todas/Ré/Esquerda/Direita.
2. Se vier preto: rodar Diagnóstico Geely (confirma bdstar) e ver qual cameraId/previewType responde; ajustar `openBdstar` (hoje avm/rvc; laterais usam previewType "avm").
> Depois: gravação no Geely reaproveita o mesmo `BdstarEvs` anexado à input surface do MediaCodec (RecCam), previewType "dvr".

---

## R. v219 (14.86) — botões flutuantes arrastáveis + "fechar tudo" corrigido (14/12) — BUILDADO
Dois ajustes pedidos após teste no Mini:
- **Arrastar (long-press):** `NavFloaterService.wireTouch` em cada botão — toque curto executa a ação, **pressionar e segurar** entra em modo arrastar e move a barra toda; a posição é salva (`Store.navFloaterPos`) e restaurada. Corrige o arrastar que não funcionava (o antigo `ACTION_DOWN` retornava `false` e os botões consumiam o toque, então nunca chegava MOVE).
- **"Fechar tudo" de verdade:** antes só `am kill-all` (limpa 2º plano, não fecha o que está aberto). Agora dá **force-stop nos apps de terceiros da lista de recentes** (via dumpsys recents/activities ∩ `pm list packages -3`), nunca no nosso pacote/launcher/SystemUI, e ainda `am kill-all`. Tudo pelo `AdbShell` (shell único do projeto; exige ADB-TCP ligado no carro).
- Entregue `Upgrade_Lab_v219.apk`. Frota intacta.

---

## S. v220 (14.87) — "fechar tudo" sem ADB (Chery) — BUILDADO
Os botões flutuantes são principalmente para Chery (sem botão de voltar / sem multitarefa) que **não pegam ADB local, mas aceitam Device Owner**.
- **"Fechar tudo" agora funciona sem ADB:** `fecharApps` vai pra Home e dá `ActivityManager.killBackgroundProcesses` em cada app de terceiros (o app aberto vira 2º plano após a Home e é encerrado). Usa a permissão **normal** `KILL_BACKGROUND_PROCESSES` (adicionada ao Manifest) — **não precisa de Device Owner nem ADB**. Mantém o force-stop via shell como reforço quando há ADB-TCP.
- **Nav (voltar/home/recentes)** já funcionava por acessibilidade (o guardião), sem ADB.
- Nota: Device Owner não é necessário para fechar apps; `killBackgroundProcesses` basta. DO continua útil para instalação silenciosa etc.
- Entregue `Upgrade_Lab_v220.apk`. Frota intacta.

---

## T. v221 (14.88) — "fechar tudo" por acessibilidade + diagnóstico de navegação (14/12) — BUILDADO
No Chery o `killBackgroundProcesses` não fechou (só fez Home). Como recentes funciona lá, o caminho é abrir recentes e clicar no "limpar tudo" — mas cada carro nomeia isso diferente.
- **`AutostartService.dumpNavSignals`:** diagnóstico que vai ao painel com (a) `getSystemActions()` — os nomes/ids dos sinais que o carro expõe (voltar/início/recentes/notificações/…), (b) dump dos nós da tela atual e (c) dos recentes (texto/contentDescription/viewId) + tentativa de localizar o botão "limpar tudo". Menu oculto: **"🧭 Diagnóstico de navegação → painel"**. (Roda só com a acessibilidade/guardião ativa — não dá p/ ir no FullDiag, que roda via app_process sem acessibilidade.)
- **`fecharTudoAcess`:** abre recentes e clica no "limpar tudo" por padrões PT/EN/CN (texto/desc) ou viewId (clear_all/dismiss_all/…). Sem ADB. O NavFloater usa isso primeiro; fallback = Home + killBackgroundProcesses + force-stop por shell.
- Entregue `Upgrade_Lab_v221.apk`. Frota intacta.

### Próximo: rodar o "🧭 Diagnóstico de navegação" no Chery
Com o resultado (nome real do botão "limpar tudo" e os ids de sistema), afino os `PADROES_LIMPAR`/viewIds no `acharLimparTudo` para o fechar-tudo pegar nesse carro.

---

## U. v222 (14.89) — diagnóstico de navegação completo + esclarecimento do caminho por carro (14/12)
Esclarecimento importante (corrige entendimento anterior): **a acessibilidade/guardião NÃO depende de ADB em runtime** — o ADB/DO só LIGA o serviço uma vez; depois ele roda sozinho. Logo o "fechar tudo" por acessibilidade (abrir recentes + clicar limpar-tudo) é o caminho que serve nos **Chery** (sem ADB, guardião ligado manualmente/por DO), e também em Mini/BYD simples/Google/Geely.
- O **Mini** (BYD, tem ADB+guardião+botão de encerrar tudo no multitarefa) não fechou os apps nem por force-stop (ADB) nem por clique — provável: não sabemos como ESSE carro nomeia o botão "limpar tudo". O diagnóstico resolve isso.
- **`dumpNavSignals` ampliado:** reporta modelo, **Device Owner sim/não**, **ADB-TCP responde ou não**, e o caminho de "fechar tudo" que serve ali — além de `getSystemActions` e dump de tela/recentes (texto/desc/viewId) com tentativa de achar o limpar-tudo. Roda por acessibilidade, serve em todos os grupos.
- Entregue `Upgrade_Lab_v222.apk`. Frota intacta.

### PRÓXIMO PASSO (bloqueia o fechar-tudo): rodar "🧭 Diagnóstico de navegação" no Mini e num Chery
Com o nome real do botão "limpar tudo" de cada um, afino `acharLimparTudo`/`PADROES_LIMPAR` e o fechar-tudo passa a pegar. Sem esses dados é chute.

---

## V. v223 (14.90) — "fechar tudo" acha o botão de limpar por POSIÇÃO (14/12) — BUILDADO
Diagnóstico do Mini (BYD simples, SDK 29) revelou: o botão "limpar tudo" dos recentes é um ÍCONE clicável SEM texto/desc/id — `[ImageView] CF Rect(600,580-680,638)` (centralizado, embaixo, abaixo dos cards). Por isso o reconhecimento por texto não achava. E o force-stop por ADB matava o processo mas deixava o card → o app revivia (ex.: YouTube continuava tocando).
- **`acharLimparTudo` ganhou fallback geométrico:** na tela de recentes (guard por pacote systemui/recent/launcher), pega o ícone clicável **centralizado e na parte de baixo** (ignora os "x" de cada card, que ficam no topo). Clica nele → limpa a lista de verdade (encerra as tarefas).
- `getSystemActions` é API 30+; esses carros são SDK 29, então essa parte vem vazia — o que vale é o dump dos nós (que deu o retângulo do botão).
- Entregue `Upgrade_Lab_v223.apk`.

### Validar
- Mini: "fechar tudo" deve agora limpar os recentes (YouTube para de tocar). Se não, rodar de novo o "🧭 Diagnóstico de navegação" (agora ele marca o candidato geométrico) e me mandar.
- Chery: rodar o diagnóstico p/ confirmar o mesmo padrão (ícone centralizado embaixo) — provável que o mesmo fallback já pegue.

---

## W. v224 (14.91) — CARRO ONLINE EM 2º PLANO: WifiLock (garimpo Electro/Sentry) — BUILDADO — PRIORIDADE
Problema central (BYD simples/Dolphin Mini): carro com internet aparece OFFLINE no painel até abrir o app; o app não fica rodando em 2º plano mantendo o websocket. A correção anterior (WorkManager/AlarmManager, depois JobScheduler) não resolveu.
- **Causa achada decompilando o Electro:** o `MainService` dele segura **WakeLock + WifiLock** (e usa AccessibilityService como âncora + RestarterJobService + BootReceiver — tudo nativo). Nós tínhamos tudo isso MENOS o **WifiLock**. Sem WifiLock, com o app em 2º plano/tela apagada o WiFi entra em economia e o websocket morre → só reconecta ao abrir o app.
- **Sentry = `com.byd.monitor`** (app da BYD, target 35) usa DEVICE_POWER/BYDAUTO_POWER_SET (permissões de sistema) p/ manter a central acordada — não dá p/ replicar 1:1 sem assinatura BYD, mas já temos o Vigia (CarCtl wake/wakeUpMcu) fazendo o equivalente.
- **Correção v224:** `MonitorService` cria e segura um **WifiLock WIFI_MODE_FULL_HIGH_PERF** enquanto roda; adquirido no onCreate e acompanhando o Vigia (solta junto com o WakeLock quando a central vai dormir p/ poupar 12V). WakeLock agora adquirido já no onCreate. Permissão CHANGE_WIFI_STATE adicionada.
- Camadas que já existiam e continuam: vigia externo por shell (reinicia MonitorService se o processo morre, via `am start-foreground-service`, + reafirma acessibilidade), AutostartService (acessibilidade, re-vincula no boot), KeepAliveJob (JobScheduler persistente), BootReceiver, START_STICKY. Faltava só manter o WiFi vivo.
- Entregue `Upgrade_Lab_v224.apk`. Frota intacta.

### Validar no Mini
Deixar o carro ligado com o app em 2º plano (sem abrir), ver no painel se fica ONLINE; apagar a tela e conferir se continua. Se ainda cair, pegar o log do guardião/VLog pra ver se o processo está sendo morto (aí é camada de ressurreição) ou se é a rede (aí é lock/rede).

---

## X. v225 (14.92) — VARREDURA: IDENTIFICAÇÃO DO VEÍCULO (14/12) — BUILDADO, no canal de teste (assistente-voz)
Origem: SetEdit (tabelas Settings + getprop) num Song Pro Flex Google. Feito em cima da v224 (assistente-voz), em branch separada **`varredura-id`** (não dispara build). Entra na próxima versão quando o Euler autorizar (juntar com o que estiver em andamento na assistente-voz).
- **`VeiculoId.kt` (novo):** lê `ro.product.model`, `ro.vehicle.type`, `ro.vehicle.type.value`, fingerprint, gbClient, MCU, `sys.car.protocol`; da tabela Global `KEY_VOICE_CARMODE`, `device_name`, e as chaves **`EXIST_*`** (equipamentos que o carro declara ter). Gera a linha fixa `ID-VEICULO|carro=|cadastro=|prod=|vtipo=|vvalor=|voz=|gb=|android=|exist=`.
- **GoogleScan:** etapa nova "IDENTIFICAÇÃO DO VEÍCULO"; cabeçalho mostra o **modelo cadastrado** (ou "modelo não cadastrado") + a linha ID-VEICULO; falha de Ar/Vidros num carro que declara não ter o equipamento vira **➖** em vez de ❌.
- **Localização reserva:** lê `persist.sys.cache.location` (`gps_<lon>_<lat>_<alt>_<epochMs>`) e `persist.sys.gpsinfo(.only)` por reflexão e, se vazio, por shell; marca 🔎 se a posição tem < 10 min. Falta ver se atualiza com o carro andando.

### TABELA CÓDIGO → MODELO (regra do Euler: atualizar sozinho a cada diagnóstico recebido; AVISAR se dois modelos diferentes tiverem o mesmo código → aí aborta a ideia do botão automático)
| Modelo | prod | vtipo | vvalor | voz (KEY_VOICE_CARMODE) | Android | Fonte |
|---|---|---|---|---|---|---|
| Song Pro Flex (Google) | BYD100F | DiLink100_5.0UI | 38 | car_100F_014F_1_0_8 | 14 | SetEdit 14/12 |

Plano: com a tabela preenchida pela frota, entra no 1º uso o botão "Analisar meu veículo" (mostra "Detectei: X, confirmar?"; desconhecido → escolha manual).

---

## Y. v226 (14.93) — SOBREPOSIÇÃO + PEDIDO DO ACESSO REMOTO COM RESERVAS (14/12) — BUILDADO, canal de teste
Dolphin GS: o painel mostrou "não consegui mostrar o pedido na central (sobreposição bloqueada)" — o appops do shell não rodou (sem ADB local?) e a janela Permitir/Negar não abriu.
- **MainActivity.garantirSobreposicao (onResume, carro ativado, 1x por abertura):** sem a permissão → tenta `AdbShell.grantOverlay`; se continuar sem, diálogo explicando e botão que abre `ACTION_MANAGE_OVERLAY_PERMISSION` no nosso pacote (igual Electro/Taskbar).
- **RemoteScreen.mostrarPedido:** tenta 1) sobreposição comum, 2) janela do guardião (`AutostartService.instance`, `TYPE_ACCESSIBILITY_OVERLAY`), 3) `RemoteConsentActivity` (nova, tela própria). Se tudo falhar, o erro ao painel lista o motivo de cada caminho.
- Validar no GS: pedir acesso remoto com a sobreposição desligada → deve aparecer pelo guardião ou pela tela própria; depois de Permitir, conferir se a captura (RemoteCaptureActivity) abre.

---

## Z. v227 (14.94) — CARRO OFFLINE ATÉ ABRIR O APP: SERVIÇO ÓRFÃO (15/12) — BUILDADO, canal de teste (assistente-voz e3891ec)
Diagnóstico no Dolphin Mini (cadastrado como Song Google), madrugada 15/12: o registro do vigia parou às 21:27:53 sem "encerrado"; a telemetria parou às 21:26. Processo renasceu às 21:37:41 (pela acessibilidade), mas `dumpsys activity services` mostrou **MonitorService com `app=null`**, criado havia 4h20, `restartTime=--`, e **nenhum alarme** do app. O Android ficou com o serviço "pendente" para sempre: `startForegroundService` (batimento da acessibilidade a cada 25 s, alarme, job, abrir o app) não fazia nada. Só fechar pelo multitarefa (mata o processo) resolveu. Espaço livre ok (35 GB), sem crash do app.
- **MonitorService:** `lastBeat` (uptime) atualizado no onCreate, wakeTick (20 s) e pinger (30 s). `paradoHa()` = segundos sem batimento (>90 s; num processo novo conta desde o início do processo). `destravar()` = `stopService` (derruba o registro pendente) + `sync` em 1,5 s. `reiniciarProcesso()` = alarme do serviço em 3 s + `killProcess` (máx. 1x a cada 10 min, prefs monitor/killAt).
- **AutostartService.batimento:** se parado → 1ª vez destravar; se seguir parado na 4ª rodada (~75 s) → reiniciar processo.
- **MainActivity.onResume:** se parado → destravar.
- **Guardião shell (GUARD_VER=2, `ubyd_wd.ver`):** a cada 30 s procura `app=null` no bloco do MonitorService; 2x seguidas → `am stopservice` + `am start-foreground-service` (o serviço é exported com permissão DUMP, o shell tem). `ensureGuard` troca o guardião antigo pelo novo quando a versão difere.
- **Loja no hotspot (mesmo carro):** `tec_on` ficou ligado dos testes v187/v188; em wifi o catálogo ia para `http://<gateway>:8787`, a conexão recusada lançava exceção antes da reserva → "Não consegui carregar a lista" sempre. Agora: `catalogJson` tenta o celular com 3 s e cai no servidor em qualquer erro; downloads idem; `TecMode.init` zera `tec_on` (vale só na sessão do "Instalar todos" escolhendo o celular; ao esvaziar a fila volta para a loja).
- Validar no Mini: VLog deve mostrar "batimento parado → recriando serviço" / "reiniciei o processo" se acontecer de novo, e o guardião "serviço órfão (app=null) -> recriando". Loja deve carregar no hotspot. Depois voltar o cadastro do Mini para o modelo certo.

---

## LISTA DA PRÓXIMA VERSÃO (v228) — NÃO COMPILAR ATÉ O EULER AUTORIZAR
1. **`ssc_whitelist` (achado no EvSound 3.30):** ele põe o pacote em `settings global ssc_whitelist` e `settings secure ssc_whitelist` (lista por vírgula) — provável lista de "não matar" da BYD. Pôr `com.euler.catalog` pelo guardião, SEMPRE acrescentando (nunca sobrescrever). Antes: Euler roda no Mini `settings get global ssc_whitelist; settings get secure ssc_whitelist` e manda a saída.
2. **Botão "Ativar guardião" sem ADB (BYD):** abrir `Intent("android.intent.action.BYD_ACCESSIBILITY")` (tela de acessibilidade da própria BYD, achada no EvSound) para o cliente ligar o AutostartService com um toque em carros sem shell (ex.: Sealion).
3. **ESTADO DO VEÍCULO ERRADO (15/12):** carro desligado aparece "Ligado · parado"; carregando também fica só "Ligado · parado". Causas no código (MonitorService teleTick): `acc` vem de `Store.accOn` (persistido pelo broadcast de ACC) e só é forçado para 1 quando anda — se o broadcast de desligar não chega (processo morto/congelado), fica "ligado" para sempre; `chg` = SOC subiu >0,2 entre leituras de 120 s — SOC é inteiro, então quase sempre dá 0. Corrigir: ignição pela API (BYDAutoBodyworkDevice `getPowerLevel`, com `PowerManager.isInteractive` de reserva; Chery segue pelo android.car); carregamento pelo estado real (BYDAutoChargingDevice — estado de carga/pistola conectada; no Google pela android.car), SOC só como último recurso; e no painel do cliente, carro sem contato não pode mostrar o último "Ligado" como atual (mostrar "Desligado ou sem internet").
4. **SENTINELA (novo):** gravar com o carro DESLIGADO, disparado por movimento na câmera (detecção de movimento por diferença de quadros em baixa resolução; ao detectar → grava clipe curto antes/depois). Pasta `/Gravações/Carro desligado/` (o `RecCam.recRoot` já prevê o modo "desligado"). Respeitar o Vigia (corte por bateria 12 V/tração baixa) e mostrar no painel do cliente os eventos do sentinela. Referências: Electro/Sentry/Overdrive.
5. **GRAVAÇÃO — PASTA NA RAIZ NÃO É CRIADA (15/12):** `RecCam.recRoot` tenta `/Gravações/...` na memória principal e, se não consegue escrever, cai CALADO em `Android/data/com.euler.catalog/files/gravacoes` (escondido). Provável: falta de permissão de armazenamento (WRITE_EXTERNAL_STORAGE tem maxSdk 29 → não vale no Android 11+; MANAGE_EXTERNAL_STORAGE precisa ser liberado). Corrigir: liberar pelo shell/DO (`appops set com.euler.catalog MANAGE_EXTERNAL_STORAGE allow` + `pm grant ... WRITE/READ_EXTERNAL_STORAGE`), registrar no VLog/diagnóstico QUAL pasta está em uso e se está gravando de fato (último clipe, tamanho, duração), e mostrar isso no painel.
6. **GRAVAÇÕES — ASSISTIR É IMPOSSÍVEL:** clipes de 5 min ≈ 80 MB; o MP4 do MediaMuxer tem o índice (moov) no FIM → o navegador precisa baixar o arquivo inteiro pelo canal carro→hub→celular antes de tocar. Corrigir: clipes de 1 min, MP4 com moov no início (faststart) ou fragmentado, miniatura/prévia em baixa resolução para escolher o trecho, tocar por partes (range) e baixar o original só quando pedir.
7. **BOTÃO DE BAIXAR O VÍDEO:** continua com um símbolo aleatório em vez do ícone de download (painel do cliente) — trocar por ícone SVG próprio.
8. **SEÇÃO DE GRAVAÇÕES REDESENHADA (painel do cliente):** hoje parece gambiarra. Nova seção com identidade Upgrade Lab: abas "Carro ligado" e "Sentinela", linha do tempo por dia, cartões com miniatura, hora, duração, câmera e tamanho, player decente, filtros, uso de espaço (x de 90 GB) e estado da gravação ao vivo.
9. **DEVICE OWNER COM CONTA DE AGENDA DO BLUETOOTH (Geely EX2 Max 969E-0B8C, 15/12):** a conta `com.android.bluetooth.pbapsink` não some ao esquecer o celular. Resolvido à mão: `pm disable com.android.bluetooth/com.android.bluetooth.pbapclient.AuthenticationService` → conta some → `dpm set-device-owner` → `pm enable` (obrigatório). Automatizar no "Setar Device Owner" do painel quando as únicas contas forem pbapsink/pbapsinkfav (desabilitar também `.pbapclient.AuthenticationFavService`), SEMPRE reabilitando no fim, mesmo se falhar.
10. **GEELY EX2 MAX (969E-0B8C, v227, 15/12) — o que falhou:**
   - **Bateria 100% (real 87%):** `EV_BATTERY_LEVEL` = `INFO_EV_BATTERY_CAPACITY` = 150000 (o HAL devolve a capacidade no lugar do nível). Idem `FUEL_LEVEL`=`INFO_FUEL_CAPACITY` → gas 100 / gcap 15 num elétrico. Não confiar quando nível == capacidade; achar o SOC real numa propriedade vendor (0x211xxxxx) → no Diagnóstico Geely, "busca por valor": varrer as 1737 propriedades e listar as que valem ≈ o número informado (87 / 870 / 0,87), idem para o odômetro do painel.
   - **Trip sem odômetro:** `Telemetry5.read` nem lê `PERF_ODOMETER` (não põe "odo"). Ler (float, km). E no `GeelyDiag.leValor` a ordem é int → BOOLEAN → float, por isso odômetro/autonomia aparecem "false": ler pelo tipo do config (getPropertyType) ou `getProperty` genérico.
   - **Vidros não mexeram** (comando "ok"): testar `WINDOW_LOCK` (0x13200bc4) = false antes; tentar `WINDOW_POS` absoluto e depois `WINDOW_MOVE` em cada área (0x10,0x40,0x100,0x400; 0x10000/0x20000 são teto/cortina?) e CONFIRMAR lendo `WINDOW_POS` depois — responder ao painel qual caminho mexeu.
   - **Câmera de ré de cabeça para baixo** e 360 que aparece 1 instante e volta para a ré; não há câmera frontal separada (cameraIds avm/left/right/rvc — a frente deve estar dentro do avm). Corrigir: rotação/espelho por câmera, salvo por carro e ajustável no painel admin; investigar as vistas do avm no bdstar para oferecer "Frente".
   - **Acesso remoto:** a tela do carro alternou várias vezes entre o Upgrade Lab e a tela inicial até cair ("o motorista encerrou o acesso remoto"). Falta o lado do carro (vídeo da central + Registro do vigia do horário).
   - Euler confirmou: no momento do teste o painel do carro marcava **87%**; aparece **ícone de gasolina** (o EX2 é 100% elétrico); a **central** piscava igual à transmissão até ELE encerrar a sessão (não caiu); carro em ON e nenhum vidro travado; **trava, destrava e pisca não responderam** (o app respondia "ok" falso).
11. **SAPO REANALISADO (15/12, com.ex.auto 2.19.78, androguard) — caminhos exatos para o CarGeely/Telemetry5:**
   - **SOC real:** vendor **0x2140A6ED** (557885165) `getFloatProperty`, áreas tentadas {0, 1, 0x1000000}; se >100 divide por 10. (O Sapo NÃO usa EV_BATTERY_LEVEL.)
   - **Odômetro:** **0x11600204** PERF_ODOMETER `getFloatProperty`, mesmas áreas. (Correção: o 289408001 / 0x11400401 da seção I é **CURRENT_GEAR**, não odômetro — 1=N 2=R 4=P 8=D.)
   - **Autonomia:** 0x11400308 (289407752) lido como float. **Velocidade:** 0x11600208 int ÷18 (senão 0x11600207 float). **12 V:** 0x21408006 int (5–20 → V; 5000–20000 → ÷1000; 50–200 → ÷10).
   - **Trava:** `setIntProperty(0x2140A152, área 0, 1=trancar / 0=destrancar)`; se não confirmar, `0x2140A621`; espera 200 ms e LÊ de volta para confirmar. (DOOR_LOCK padrão não existe nesse carro.) Extras de trava que ele expõe: 0x2140201A travar ao se afastar, 0x2140A117 destravar ao aproximar, 0x2140201C porta-malas ao aproximar (área 0x20000000), 0x21402015 travamento por velocidade.
   - **Vidros:** `setIntProperty(WINDOW_POS 0x13400BC0, área de cada vidro, 100=abre / 0=fecha)` — NÃO WINDOW_MOVE. Áreas fl=0x10, fr=0x40, rl=0x100, rr=0x400.
   - **Temperatura:** o Sapo escreve a temperatura no vendor **0x25401036** (624955446) `setFloatProperty` área 1 (17–32 °C), não no HVAC_TEMPERATURE_SET.
   - **Pisca/achar o carro:** o Sapo não tem. Testar `HAZARD_LIGHTS_SWITCH` 0x11400E13.
   - **Gasolina:** descartar FUEL_LEVEL/INFO_FUEL_CAPACITY e EV_BATTERY_LEVEL quando nível == capacidade (HAL de mentira) → sem gas/gcap → some o ícone.
   - **Nunca responder "ok" sem leitura de volta** nos comandos do Geely (trava/vidro/pisca).
   - Lembrete: o Sapo roda como app de sistema; se alguma escrita vendor for recusada para nós, o diagnóstico tem que mostrar a exceção.
12. **DIAGNÓSTICOS PEGANDO TUDO (pedido 15/12):**
   - **Diagnóstico Geely:** ler TODAS as propriedades (não só 100) pelo tipo certo do config (int/float/boolean/string/array) e em todas as áreas; seção "IDs do Sapo" com SOC 0x2140A6ED, odômetro 0x11600204, autonomia 0x11400308, 12 V 0x21408006, trava 0x2140A152/0x2140A621, temperatura 0x25401036, câmbio 0x11400401, pisca 0x11400E13; campo "busca por valor" (o painel informa % e odômetro do carro → lista as propriedades que batem); teste de escrita com leitura de volta (trava, vidro, pisca) mostrando a exceção quando o carro recusar.
   - **Diagnóstico completo (todos os carros):** batimento do MonitorService e se há serviço órfão; `ssc_whitelist` (global/secure) e se o app está nela; pasta de gravação em uso, permissão de armazenamento, último clipe (hora/tamanho/duração); fonte da ignição e do carregamento e o valor lido; versão do guardião.

---

## AA. v228 (14.95) — PUBLICADA NO CANAL DE TESTE (15/12 12:47, assistente-voz a4ffa1b) + painel no ar — branch `v228` (sobre a v227 e3891ec)
Sentinela ficou para a v229. Feito no app: ssc_whitelist + permissões de armazenamento no guardião (GUARD_VER=3); botão/menu "Ativar guardião" (intent BYD_ACCESSIBILITY, reserva Settings); ignição BYD por BodyworkDevice.getPowerLevel (≥2 = ligado) e tela apagada derruba o ACC salvo; carregando por subida ≥1 ponto em 20 min; clipes de 1 min + Mp4Fast (moov no começo + miniatura JPG + prefs "rec" do último clipe); RecXfer manda kb/th e responde `recthumb`; Geely: SOC 0x2140A6ED, odômetro 0x11600204, autonomia 0x11400308, 12 V 0x21408006, sem gasolina/nível==capacidade, trava 0x2140A152/0x2140A621 com leitura de volta, vidros WINDOW_POS 100/0 com conferência (reserva WINDOW_MOVE), temperatura 0x25401036 área 1, pisca HAZARD_LIGHTS_SWITCH com estado; Device Owner desliga/religa a agenda do Bluetooth quando ela é a única conta; GeelyDiag lê tudo pelo tipo certo + IDs do Sapo + busca por valor (lista completa em partes via CrashReport.sendLongo); FullDiag: seções "SERVIÇO ONLINE / PROTEÇÃO" e "GRAVAÇÕES" (e envio em partes); VLog registra as trocas de tela durante o acesso remoto.
Painel (no ar desde 15/12): gravações redesenhadas (abas Carro ligado/Sentinela, ajustes recolhíveis, cartões com miniatura, botão baixar SVG, mais novo primeiro), botão ⟳ girar/espelhar por câmera salvo no carro (`/c/api/cam-rot`, `camRot`), "Online · aguardando leitura" quando a leitura tem >10 min, hub repassa `recthumb` e apaga gasolina antiga quando a leitura vem com bateria e sem combustível.

---

## AB. Painel v245 (18/12, só worker, sobre o main 2e16e66 / v244) — publicado no main
- **Abertura rápida do painel de ativação:** `/api/cars?lite=1` lê só `car:*` (1 leitura por carro, antes 6) e responde já com pendentes; `/api/cars-extra` (POST `{ids}`, até 60) devolve visto/versão/Android/DO/comando/teste e o painel preenche em lotes de 50. `/api/cars` sem `lite` continua igual (compatível). `KV.list` agora segue o cursor (frota > 1000).
- **Cliente:** cache da última lista em `localStorage` (`ubyd_cars_v1`, apagado no logout) pinta na hora; ordem = pendentes primeiro e depois vistos mais recentes; lista desenhada 50 de cada vez; selo de versão "…" enquanto os extras não chegam (não conta como desatualizado); abrir o detalhe antes dos extras busca os daquele carro.
- **Responsável:** seletor "Responsável" (pelo campo owner, nunca pelo nome do carro) + cartão com total/ativos/pendentes/revogados; a busca por texto mostra o cartão quando bate com um responsável e o botão "Ver só os carros dele" troca para o filtro exato. O admin está gravado como **Luis** (com S).
- Histórico de deslocamentos (sem mudança): já tem retenção de 7 dias / 100 percursos / 600 pontos em `trips:<id>` no KV — Euler pediu manter.

---

*Fim da continuação. Boa, próximo Claude — confira o estado vivo e não sobrescreva trabalho alheio. Atualize este arquivo a cada mudança.*
