# HANDOFF / MEMÓRIA COMPARTILHADA — Upgrade Lab (app `com.euler.catalog`)

> Documento vivo. É a **memória compartilhada entre os chats do Claude** que trabalham neste projeto.
> Serve para qualquer chat **continuar de onde o outro parou** sabendo tudo: versões, mudanças,
> o que deu certo, o que falhou e o que ainda falta testar.

## COMO USAR ESTE DOCUMENTO (protocolo entre chats)
1. **Leia este arquivo primeiro** (`origin/main:upgrade_lab_handoff_v168-v191.md`) antes de mexer no app ou no worker.
2. **Confira o estado real** no git antes de editar (branch/versão viva, worker vivo), nunca parta da cópia local — pode haver mudança de outro chat.
3. **Atualize este documento em tempo real**: ao fazer qualquer alteração (nova versão, deploy, descoberta, falha), acrescente/edite aqui **na mesma leva** e dê push. Assim nenhum chat sobrescreve o outro e todos sabem o que mudou, em qual versão e por quê.
4. **Não reescreva por cima**: acrescente entradas novas no histórico; só corrija uma linha antiga se ela ficou factualmente errada.
5. Este arquivo (`upgrade_lab_handoff_v168-v191.md`) mora na branch **`main`**. Edite-o aqui e dê push em `main` (dispara só o redeploy do worker, inofensivo). Obs.: o nome segue a série do handoff anterior (v168–v191); o conteúdo abaixo já cobre até a v213 — renomeie a faixa quando fizer sentido.

---

## 1. FATOS DO PROJETO (invariantes — ver também `CLAUDE.md`)
- Marca **Upgrade Lab** (ex-Unlock BYD, trocada em 28/11/2026). `app_name` em `strings.xml`. Logo não muda.
- **Nunca trocar**: pacote `com.euler.catalog`, prefs `ubyd`, marcadores `UBYD_*`, tarefas `ubyd-check*`, chave `app/keystore.jks` (alias `ubyd`), bucket R2 `unlock-byd`, KV, servidor `euler-catalog...workers.dev`.
- **APK** ainda se chama `Unlock_BYD.apk` no CI/`dist/`/R2/`app_version.json`. **Ao entregar no chat**, renomear para `Upgrade_Lab_v<versão>.apk`.
- **Branches**: `assistente-voz` = fonte do APP (build-teste.yml → força `Unlock_BYD-teste.apk` na branch `apk-teste`); `main` = WORKER/painel (cloudflare.yml deploya a cada push). `apk-teste` = artefato de build.
- **Pipeline de teste**: push em `assistente-voz` → CI builda → pega com:
  `git fetch -f origin apk-teste:refs/remotes/origin/apk-teste` e `git cat-file blob origin/apk-teste:Unlock_BYD-teste.apk`.
- **Release pra frota**: só depois de testar num carro — copiar APK pra `dist/Unlock_BYD.apk` e subir `versionCode` em `app_version.json` (dispara auto-update em ~110 carros). **Hoje a frota NÃO foi atualizada além do que já estava**; v212/v213 são só builds de teste.
- **R2 via git**: commit em `r2/<caminho>` na branch `r2-envio` (enviar-r2.yml). Limite 100MB/arquivo no GitHub.
- **Catálogo da loja**: fonte da verdade é `catalog.json` no R2, editado pela aba **Loja** do painel.

### Preferências do Euler (dono)
- Juntar várias mudanças numa única versão (versionCode sobe rápido demais).
- **Esperar autorização dele antes de compilar/lançar.**
- Conferir estado real (git/worker/outros chats) antes de mexer.

### Plataformas da frota
- **BYD simples**: DiLink3, Android 10 (API 29), BYDAuto. Device Owner no user 0.
- **BYD Google**: DiLink5/BYD100F, Android 14 (API 34), Android Automotive headless (app no user 10), arm64. Controle por `android.car` (CarCtl5 via provider BYD) + telemetria Telemetry5.
- **Chery/Jaecoo/Jetour (DesaySV)**: SA8155, Android 11 (API 30), arm64. Telemetria por `android.car` (Telemetry5). ADB TCP instável (SELinux bloqueia `persist.adb.tcp.port`; chave adb do app não autorizada).
- **Geely EX2 (NOVO)**: ECARX/Flyme (Meizu), MediaTek, **Android 9 (API 28)**, modelo IHU629G, user 0. **Sem BYDAuto.** Controle/telemetria por `android.car` + shell root local. Ver seção 5.

### Ambiente de trabalho do Claude (este chat)
- Rede do Bash normalmente OFF, mas **PyPI liberado** → `pip install --break-system-packages androguard` funciona (usado pra descompilar APKs). Java disponível.
- Sem SDK Android local: **não dá pra compilar aqui**; quem valida é a CI. Buildar = push em `assistente-voz`, acompanhar `gh run list`, corrigir erros, repetir até verde.

---

## 2. HISTÓRICO DE VERSÕES (sucessos e falhas)
> Formato: vN (versionName) — o que mudou — resultado.

- **v202–v206** — Freeform nos carros Google (DiLink5): abrir apps maximizados em janela (não tela cheia, que trava em movimento). Corrigido loop (converte p/ freeform 1x por tarefa + `am task resize`, sem relançar). Every Cine passou a ser alvo (checagem por flag de sistema, não prefixo). Equalizador (`com.jazibkhan.equalizer`) inicia no boot (pisca 1x). Guardião (AutostartService) volta a fazer rebind no boot (senão freeform morria após reboot). — **OK, confirmado no carro.**
- **v207–v209** — Câmeras no Song (DiLink5): escada de factories AVMCamera, botões de diagnóstico de câmera e "tentar ligar pipeline" no menu oculto. — **AVM inacessível nesse carro** (getCameraNumbers=0, Camera2 escondida, EVS pede permissão de assinatura). Conclusão: caminho real é Camera1/EVS (adiado).
- **v211 (14.78)** — Botão "Diagnóstico do guardião → painel" no menu oculto. — OK.
- **Waze (loja)** — Não instalava/baixava. Causa 1: arquivo no R2 corrompido → reenviado. Causa 2: bundle min_api 32 falhava em Android 10/11 (`INSTALL_FAILED_OLDER_SDK`). Enviado bundle **min_api 29** (`apps/Waze.xapk`, ~90MB). — **Aguardando confirmação de instalação na frota.**
- **v212 (14.79)** — **EMERGÊNCIA**: Every Cine no Song entrava em freeform tela cheia e o sistema o chutava pra fora (reabria sem freeform, loop, não abria). Hipótese: janela com borda 1px = tamanho exato da tela → tratada como fullscreen. Mudança: borda **2px lateral, 48px em cima/embaixo** (`Freeform.kt` BORDA_X/BORDA_Y). — **❌ NÃO FUNCIONOU** (Every Cine continua quebrado no Song). Euler vai mandar mais diagnósticos. **PENDENTE — ver seção 4.**
- **v213 (14.80)** — **Lote Geely EX2** (ver seção 5) + fps do acesso remoto. — **Buildado como teste; NÃO testado no carro.** Tudo desligado por padrão; frota BYD intacta.

### Acesso remoto (worker + app) — já no ar / no lote
- Worker/painel (branch `main`, commit `cfc4e3b`, **DEPLOYADO**): no viewer (`worker/worker.js`), ao conectar o vídeo entra em **tela cheia** no `#rm-box` (sai só quando a conexão cai) + botão ⛶; e zera `jitterBufferTarget`/`playoutDelayHint` do receiver pra reduzir o delay do vídeo. — Euler: a tela cheia automática não entrou sozinha (bloqueio de gesto) mas pelo ⛶ funciona e **está suficiente**.
- App (v213, `RemoteScreen.kt`): captura **30fps**, maxBitrate **4Mbps**, `MAINTAIN_FRAMERATE` (antes 15fps/2.5Mbps/MAINTAIN_RESOLUTION). Motivo: o vídeo chegava travado/baixo fps no notebook porque o carro **enviava** assim. — NÃO testado no carro ainda.

---

## 3. ESTADO ATUAL (vivo no git)
- `assistente-voz` HEAD = **v213 (14.80)**, commit `530d80a` (lote Geely). Build de teste em `apk-teste`.
- `main` HEAD = acesso remoto (`cfc4e3b`) + este HANDOFF.md.
- Frota em produção: **não atualizada** por v212/v213 (sem mexer em `dist/` nem `app_version.json`).

---

## 4. PENDÊNCIAS / NÃO TESTADO (o que o próximo chat precisa fechar)
1. **Every Cine no Song (freeform) — NÃO RESOLVIDO.** v212 (borda 48px) não adiantou. Euler vai mandar **mais diagnósticos**. Investigar: o app relança sozinho ao ser redimensionado? É `resizeableActivity=false`/`singleTask`? O `am start --windowingMode 5` o relança e ele cai de volta em fullscreen? Testar: (a) só `am task resize` sem o `am start` de conversão; (b) `am stack`/`am task` alternativos; (c) ver logcat do WindowManager no momento em que ele sai do freeform.
2. **v213 (Geely) inteiro — não testado no carro.** Ao testar, rodar o **Diagnóstico Geely** (menu oculto) primeiro — ver seção 6.
3. **Áreas/valores a confirmar no Geely** (chutes razoáveis hoje): área do `HVAC_TEMPERATURE_SET`, valor/área do `WINDOW_MOVE` (quanto/como abre), caminho real da câmera (EVS/`com.ecarx.parking`). O Diagnóstico Geely revela; ajustar `CarGeely.kt` depois.
4. **Waze**: confirmar se o bundle min_api 29 instala na frota.
5. **Apps pra Euler mandar/analisar** (ele disse que vem): mais diagnósticos do Song; pedidos do app **Taskbar**; coisas do **MestreBYD**; e "muitas informações de um app" capturado. Ver seção 7 — deixar lugar pra colar e analisar.
6. **Item 11** (garimpo profundo do Sapo) — ver seção 8. Fica para o próximo chat.

---

## 5. GEELY EX2 — CONHECIMENTO E O QUE FOI FEITO (v213)
**Resumo**: ECARX/Flyme, Android 9, sem BYDAuto. `android.car` (CarPropertyManager) funciona pra quase tudo (confirmado no diagnóstico do carro do Daniel, 12/12). Shell ADB local = **root**. Device Owner seta normal.

### O que funciona (comprovado no diagnóstico v211)
- Telemetria: `EV_BATTERY_LEVEL`/`INFO_EV_BATTERY_CAPACITY` (soc), `RANGE_REMAINING` (302 km), `PERF_ODOMETER` (3709 km), velocidade, temp externa, VIN, `FUEL_LEVEL`, ignição.
- Ar on/off: `HVAC_POWER_ON` (área global 0) — confirmado.
- Vidros: `WINDOW_MOVE` (área 0x10 mexeu).
- Shell root, Device Owner, wallpaper, microfone, GPS (inclusive 2º plano).
### Parcial / incerto
- Trava `DOOR_LOCK`: aceita, mas leitura volta null (sem confirmar).
- Temperatura/ventilação: liga/desliga OK, mas `HVAC_TEMPERATURE_SET` deu areaId errado (0x31/0x0).
- Câmeras: diag lista "6 câmeras" mas AVMCamera ausente, Camera2=0, HAL=0 → provavelmente só via EVS/ECARX.
### Não dá
- Cluster (2ª tela): APIs ECARX/DesaySV de cluster inacessíveis.

### O que o v213 implementou (itens 1–10 aprovados pelo Euler)
- **Store**: `isGeely`/`isAndroidCar` + chaves de config (`win_door`, `win_door_ms`, `cam_signal`, `nav_floater`, `nav_modo`).
- **Telemetry.kt**: grupo `geely` → `Telemetry5`.
- **CarGeely.kt** (NOVO): ar/vidros/trava via CarPropertyManager por reflexão (setBool/Int/Float, getInt) + `crackWindows(ms)`. Áreas/valores são chutes a confirmar.
- **AdbShell.carCtl / MonitorService.vidros**: se `isGeely`, vão por `CarGeely`.
- **Tela "Configurações do carro"** (MainActivity `showCarSettings`, botão abaixo de "Esconder barras"):
  - **Botões flutuantes** (`NavFloaterService` NOVO): overlay arrastável; modo "nav" (Voltar/Início/Recentes via `AutostartService.performGlobalAction`) ou "close" (Home + `am kill-all`). Serve Geely e Jetour T2 (sem botões físicos).
  - **Janela acompanha a porta**: toggle + regulagem Pouca/Média/Muita (500/900/1500 ms) + "Testar agora".
  - **Câmera ao ligar a seta**: toggle.
- **DoorWatcher.kt** (NOVO): polling (350ms) de `DOOR_POS` (porta abriu → `crackWindows`) e `TURN_SIGNAL_STATE` (seta → `CarCamera.openRear`). Só em `isAndroidCar` e com alguma opção ligada.
- **CarCamera.kt** (NOVO): câmera via `com.ecarx.parking/.MainAvmActivity`, fallback broadcast DualDashcam.
- **Keep-alive**: no boot (android.car) aplica `persist.launcher.app_monitor_disabled 1`.
- **Loja**: `extractSplits` filtra splits por ABI + densidade (fallback mantém todos) — conserta instalações tipo Waze.
- **GeelyDiag.kt** (NOVO): botão menu oculto → painel; sonda IDs/áreas android.car + caminho de câmera.
- Serviços novos no Manifest (`NavFloaterService`, `DoorWatcher`). Tudo OFF por padrão.

---

## 6. DIAGNÓSTICO GEELY — PARA O PRÓXIMO CHAT RODAR NO CARRO
**Por quê**: o controle do Geely (ar/temp/vidro/trava/câmera) foi escrito com **chutes** de áreas e valores do `android.car` porque sem o carro não dá pra saber a área certa do `HVAC_TEMPERATURE_SET`, o valor/área do `WINDOW_MOVE` nem se a câmera abre por `com.ecarx.parking`. O botão **"🚗 Diagnóstico Geely"** (menu oculto, v213) lê, sem acionar nada, os IDs, as **áreas** (`getCarPropertyConfig.getAreaIds`) e os valores atuais dessas propriedades, e checa se o app de câmera ECARX existe. Com o resultado colado aqui, ajustar `CarGeely.kt` (áreas certas) e `CarCamera.kt` (caminho certo). **Deixado para o próximo chat fazer com o carro na mão.**

(cole aqui o resultado do Diagnóstico Geely quando rodar)

---

## 7. APPS DE TERCEIROS — ANÁLISE (fila; Euler vai mandar material)
### 7.1 Sapo = `com.ex.auto` (JÁ ANALISADO — desbloqueio dos Geely/ECARX)
Desbloqueio liga ADB-TCP (`persist.adb.tcp.port` no `persistent_properties`) e pré-instala o Sapo como **`sharedUserId=android.uid.system`** (injeção no `packages.xml`) → roda como system. Fala com o carro por **SDK ECARX** (`com.ecarx.eas.sdk.ECarXApiClient` / `IEASFrameworkService` / `com.ecarx.sdk.openapi`) **+ `android.car`**. versionName 2.19.78, vCode 674, minSdk 28.
**Mecanismos úteis descobertos** (decompile androguard):
- **Câmera**: EVS + `com.ecarx.parking/.MainAvmActivity` + PiP (`RearCamPipService`, broadcasts `br.com.central.dualdashcam.action.SHOW/HIDE_REAR_PIP`), overlays em `/data/local/tmp/rvc_overlay`, assets `/system/etc/automotive/evsapp/rvc/`. Dispara por **seta** (lê prop do carro), **ré** e **4 dedos**.
- **"Janela acompanha a porta"** (chaves `window_driver_on_door`/`window_opposite_on_door`): escuta `DOOR_POS` → `setProperty` no vidro. (Replicado por nós no DoorWatcher/CarGeely.)
- **Navegação**: floaters `SYSTEM_ALERT_WINDOW` + `input keyevent` + `getRunningTasks`/`removeTask`/`am force-stop`. (Replicado no NavFloaterService.)
- **Instalador multi-split**: filtra por ABI + bucket de densidade, fallback mantém todos. (Replicado no `extractSplits`.)
- **Keep-alive**: `persist.launcher.app_monitor_disabled 1`. (Replicado.)
- **HVAC/drive mode/regen/ventoinha**: widgets + `recircGuard` via CarPropertyManager + EAS (NÃO replicado — item 11).
- Permissões (roda como system): CONTROL_CAR_DOORS, CONTROL_CAR_WINDOWS, CAR_HVAC, DEVICE_POWER, REBOOT, CHANGE_COMPONENT_ENABLED_STATE, MEDIA_CONTENT_CONTROL, NETWORK_SETTINGS, TETHER_PRIVILEGED, REAL_GET_TASKS.
- **"Otimização de vídeo"**: mecanismo NÃO achado no dex (só decoder do cast ExSapoCast). Nome do recurso existe; falta mapear o resource. (item 11.)
- Outros: carlock som custom (bind-mount wav), AVAS, ConnAdaptor/GeelyAutoKeyServer (bind-mount sobre /system), captive-portal/DNS, HVAC digital (troca sysui.apk), ModoOficina, ExSapoCast (espelhar celular).
- **APK e artefatos do Sapo** ficaram em `/home/claude/sapo` **deste chat** (não no git) — se o próximo chat precisar, Euler reenvia o zip `desbloqueio-sapo-ex2.zip`.

### 7.2 Taskbar — A ANALISAR (Euler vai mandar pedidos/material)
(colar aqui o que o Euler pedir e os achados)

### 7.3 MestreBYD — A ANALISAR (coisas interessantes, Euler disse)
(colar aqui)

### 7.4 Outro app capturado — A ANALISAR ("muitas informações")
(colar aqui)

> Para descompilar: `pip install --break-system-packages androguard` (PyPI liberado). Extrair o dex do APK e usar `APK`/`DEX` do androguard; `strings` no `classes.dex` ajuda num primeiro olhar; rótulos de Ut em PT ficam no `resources.arsc` (não no dex).

---

## 8. ITEM 11 — GARIMPO PROFUNDO DO SAPO (para o próximo chat)
**Por que queremos**: o Sapo é o app de referência que faz nesses carros ECARX/Geely tudo o que a gente quer no nosso app (câmera, vidro, HVAC avançado, drive mode, otimização de vídeo). Ele roda como system, mas **nós temos shell root** nesses carros, então conseguimos reproduzir os mesmos truques pelos mesmos comandos/APIs. Garimpar o resto do Sapo nos dá o **caminho exato** de cada recurso sem tentativa-e-erro no carro.
**O que falta extrair** (decompile completo — recomendo instalar `jadx` se possível, senão androguard + leitura de smali):
- **"Otimização de vídeo"**: achar o mecanismo (setprop/bind-mount/`media_codecs`?) que faz os filmes rodarem bem. O rótulo está no `resources.arsc`; achar o código que o botão dispara.
- **SDK EAS** (`ECarXApiClient`/`IEASFrameworkService`): como ele faz **drive mode**, **regen**, **programas de ventoinha** (`AcProgramEditActivity`), e a leitura/escrita de HVAC com as áreas certas.
- **Som de trava custom** (carlock) e **AVAS** — como monta.
- Confirmar os **prop IDs e áreas** exatos que o Sapo usa (dá pra copiar direto pro `CarGeely.kt`).
É extenso — por isso fica para um chat dedicado, com o material do Sapo em mãos.

---

## 9. ARQUIVOS NOVOS/MEXIDOS NO v213 (mapa rápido)
Novos: `CarGeely.kt`, `NavFloaterService.kt`, `DoorWatcher.kt`, `CarCamera.kt`, `GeelyDiag.kt`.
Mexidos: `Store.kt`, `Telemetry.kt`, `AdbShell.kt`, `MonitorService.kt`, `MainActivity.kt` (showCarSettings + botão + Diagnóstico Geely + filtro de splits), `AndroidManifest.xml`, `RemoteScreen.kt`, `app/build.gradle.kts`.
Worker (v-acesso-remoto, já no ar): `worker/worker.js` (viewer remoto: fullscreen + jitterBuffer).
