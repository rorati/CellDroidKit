# Integração no Host — `cdk-files-pkg-server`

Este documento descreve os contratos utilizados pelo módulo opcional **`files-pkg-server`** (`Arquivos e Servidor PKG`) para integração pela coordenação.

## 1. Dependências e ClassLoader

- **Zero dependência de `:core-pkg`:** o módulo utiliza exclusivamente `:module-api` (`compileOnly(project(":module-api"))`) e a biblioteca padrão da JVM (`java.io`, `java.nio.file`, `java.net`, `java.security`, `java.time`, `java.util`), além de `kotlinx.coroutines` e `kotlinx.serialization.json` já permitidos por `FilteringApiClassLoader`.
- Nenhuma classe interna de `android.*`, `java.awt.*` ou `dev.celldroid.kit.*` / `dev.celldroid.core.*` é importada ou necessária em `FilteringApiClassLoader`.

## 2. Manifesto `.cdk` (`build.gradle.kts`)

- `id`: `"files-pkg-server"`
- `version`: `"1.0.2"` (`versionCode = 3`)
- `minApiVersion`: `2` / `maxApiVersion`: `2`
- `includeInReleaseCatalog`: `true`
- `entryClass`: `"dev.celldroid.filespkg.FilesPkgServerModule"`
- `permissions`: `["storage", "network"]`
- `supportedExtensions`: `[]` (não intercepta a abertura padrão de `.pkg` do PKG Studio)

## 3. Pontos de Integração da API v2 (`ModuleServicesV2`)

1. **`PagedModuleController`:**
   - `FilesPkgServerController` expõe duas páginas estáveis (`0` = **Arquivos**, `1` = **Servidor PKG**), com `state` apontando para `page(0)` e `actionId`s totalmente disjuntos (`fm.*` na página 0 e `srv.*` na página 1).
2. **`ModuleServicesV2.documents` (`ModuleDocuments`):**
   - Utilizado para seleção e navegação em pastas USB/SAF (`pick(directory = true)`, `list`, `open`, `create`, `writeNew`, `rename`, `delete`) e escolha avulsa de arquivos `.pkg` via SAF para o servidor local (`pick(directory = false)` + streaming por `open`, sem converter `content://` em `File` e sem carregar pacotes inteiros em RAM).
3. **`ModuleServicesV2.openPackage`:**
   - Acionado pela ação **Abrir no PKG Studio** (`fm.inspectPkg`) para arquivos `.pkg` locais dentro de `host.storage.defaultOutputDir` (ou cópia temporária `.cdk_part_inspect_*.pkg` removida em `onDispose` quando a origem é SAF).
4. **`HostTaskService.runProgressTask`:**
   - Operações de arquivo/FTP executam dentro de `host.tasks.runProgressTask`.
   - Enquanto o Servidor PKG está ativo, uma sessão de `host.tasks.runProgressTask` acompanha o servidor até `stop()` / cancelamento, permitindo ao host sustentar o serviço de primeiro plano durante transferências na rede local e liberá-lo assim que o servidor parar.
5. **Ciclo de vida e encerramento (`onDispose` e `CellModule.onUnload`):**
   - Parar o servidor (`srv.stop`), fechar a tela (`onDispose`) ou atualizar/remover o módulo (`FilesPkgServerModule.onUnload`) fecha imediatamente o `ServerSocket` e todos os sockets de clientes ativos, revogando os endpoints HTTP temporários.
