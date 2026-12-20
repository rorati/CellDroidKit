# Requisitos de Integração no Host — `cdk-downloads-updates`

Este documento relaciona os pontos de integração esperados da coordenação para o módulo opcional **`downloads-updates`** (API v2), sem incorporar `core-pkg` completo no `.cdk`.

## 1. Classes Pontuais de `:core-pkg` Utilizadas (`compileOnly`)

Conforme `CONTRATOS_CDK_V2.md`, `:core-pkg` não foi incluído via `cdkEmbed`. Solicita-se à coordenação liberar no `FilteringApiClassLoader` (e manter em `app/proguard-rules.pro` com `-keep`) — ou extrair em artefato leve compartilhado — as seguintes classes já presentes no APK do host:

- **Consulta e verificação de atualizações (`dev.celldroid.core.updates.*`):**
  - `dev.celldroid.core.updates.TitleUpdateChecker`
  - `dev.celldroid.core.updates.TitleUpdateLookupResult` (e subclasses `TitleUpdateLookupResult$Available`, `TitleUpdateLookupResult$UpToDateOrNotFound`, `TitleUpdateLookupResult$Failure`)
  - `dev.celldroid.core.updates.TitleUpdateManifest`
  - `dev.celldroid.core.updates.TitleUpdatePackage`
  - `dev.celldroid.core.updates.UpdateVerifyResult`
- **Leitura de `PARAM.SFO` (`dev.celldroid.core.sfo.*`):**
  - `dev.celldroid.core.sfo.SfoParser`
  - `dev.celldroid.core.sfo.SfoDocument`
  - `dev.celldroid.core.sfo.SfoEntry` *(composto por `SfoDocument`)*
  - `dev.celldroid.core.sfo.SfoFormat` *(referenciado internamente por `SfoDocument`)*
  - `dev.celldroid.core.sfo.SfoFormatException`

> Nenhuma classe de `dev.celldroid.core.format.*`, `dev.celldroid.core.service.*`, `dev.celldroid.core.crypto.*` ou `dev.celldroid.core.project.*` é referenciada pelo módulo. A leitura em streaming de cabeçalhos `.pkg` e a verificação incremental SHA-1/SHA-256 são feitas localmente no módulo sobre `java.io.InputStream` e `java.security.MessageDigest`, mantendo o restante de `:core-pkg` isolado.

## 2. Serviços da API v2 (`ModuleServicesV2`) Utilizados

1. **`PagedModuleController`:**
   - O módulo retorna `DownloadsUpdatesController` implementando `PagedModuleController` com 2 páginas estáveis (`0` = Downloads, `1` = Atualizações de jogos), `state` apontando para `page(0)` e `actionId`s disjuntos entre as páginas (`dl.*` / `p0.q.*` vs `up.*` / `p1.q.*`).
   - O `ModuleHostScreen` deve detectar `controller is PagedModuleController` e renderizar as páginas em `HorizontalPager` com indicador sincronizado e `BackHandler` retornando à página `0`.
2. **`ModuleServicesV2.streamHttp`:**
   - Usado para consultas de fontes públicas, manifestos XML de atualizações e downloads em streaming com retomada (`Range: bytes=N-`).
   - Envia apenas cabeçalhos permitidos (`Range`, `Accept`, `User-Agent`) e lê cabeçalhos de resposta em minúsculas (`content-length`, `content-range`, `accept-ranges`, `etag`, `last-modified`, `content-disposition`).
   - **Observação de protocolo de CDN de atualizações:** no servidor oficial de atualizações (`-ver.xml`), o endpoint HTTPS do manifesto pode exigir a CA raiz legada tratada pelo host, e URLs de `<package url="http://b0.ww.np.dl....pkg">` em manifestos antigos podem vir com esquema `http://` em host público. Caso `HostServicesImpl.streamHttp` mantenha bloqueio estrito de `http://` externo, recomenda-se permitir `http://` somente quando o pacote possuir `sha1sum` verificável do manifesto oficial ou promover para `https://` quando suportado pela CDN.
3. **`ModuleServicesV2.documents`:**
   - Usado para seleção via SAF de listas públicas (`pick(directory = false)`), arquivos `PARAM.SFO` / `.PKG` (inspecionados em streaming via `open(uri)` sem copiar pacotes grandes) e exportação opcional de pacotes concluídos para pasta SAF (`pick(directory = true)` + `create` + `writeNew`).
4. **`ModuleServicesV2.openPackage`:**
   - Acionado pelo botão **Abrir no PKG Studio** nos itens `.pkg` concluídos e verificados salvos dentro de `File(host.storage.defaultOutputDir, "downloads")`.
5. **`HostTaskService.runProgressTask`:**
   - Todas as consultas e execuções ativas da fila de downloads rodam dentro de `host.tasks.runProgressTask`, permitindo ao host gerenciar o ciclo de vida em primeiro plano durante transferências ativas.
