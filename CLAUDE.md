# Upgrade Lab (antiga Unlock BYD) — regras do projeto

> **Memória compartilhada entre os chats**: leia `origin/main:Upgrade_Lab_Handoff_v168-v191.md` ANTES de mexer — handoff original (v168→v191) + continuação viva (v192→v213): histórico de versões, o que deu certo/errado, pendências e o que cada chat está fazendo. Atualize-o em tempo real a cada mudança.

- A marca é **Upgrade Lab** (antes Unlock BYD; trocada em 28/11/2026). O nome do app no carro é **Upgrade Lab** (`app_name` em `app/src/main/res/values/strings.xml`). A logo não muda.
- Nunca trocar: `applicationId`/pacote `com.euler.catalog` (identidade do app, Device Owner e ativação), prefs `ubyd`, marcadores `UBYD_*`, nomes de tarefas `ubyd-check*`, a chave `app/keystore.jks` (alias `ubyd`), o bucket R2 `unlock-byd` e o KV. Endereço do servidor (`euler-catalog...workers.dev`) só muda com domínio próprio e o antigo mantido de reserva.
- O APK do app ainda se chama **`Unlock_BYD.apk`** (troca para `Upgrade_Lab.apk` fica para depois da frota estar na versão Upgrade Lab) (CI, `dist/`, R2 em `app/Unlock_BYD.apk` e `app_version.json`).
- Nova versão do app: aumentar `versionCode`/`versionName` em `app/build.gradle.kts`, testar em um carro, e só então copiar o APK para `dist/Unlock_BYD.apk` e subir o `versionCode` no `app_version.json` (isso dispara a auto-atualização em todos os carros).
- Assinatura: sempre com `app/keystore.jks` (mesma chave), senão os carros recusam a atualização.
- Worker (painel/API) fica em `worker/worker.js`; publicado pelo workflow `cloudflare.yml` a cada push no `main`.
- **Catálogo:** a fonte da verdade é o `catalog.json` no R2, editado pela aba **Loja** do painel (backups em `backups/` no R2). O `catalog.json` do repositório ficou congelado só para carros na v12 (que ainda leem do GitHub); não é mais enviado ao R2.
- Para enviar arquivos ao R2 pelo git: commit em `r2/<caminho>` na branch `r2-envio` (workflow `enviar-r2.yml`).
