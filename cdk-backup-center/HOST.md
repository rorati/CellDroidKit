# Integração com o Host — `cdk-backup-center`

## Contrato de API Utilizado
- **Módulo:** `backup-center` (`dev.celldroid.backupcenter.BackupCenterCdkModule`)
- **Versão do pacote:** `1.0.2` (`versionCode = 3`)
- **Versão de API:** `apiVersion = 2`, `minApiVersion = 2`, `maxApiVersion = 2`
- **Catálogo de Release:** `includeInReleaseCatalog = true`
- **Extensões suportadas:** `cdkbak`
- **Permissões declaradas:** `storage`
- **Ícone:** `archive`

## Serviços do Host Consumidos
- **`PagedModuleController`:** 3 páginas completas e estáveis renderizadas pelo `HorizontalPager` do host com deslize 1:1 e `beyondViewportPageCount = 2`:
  1. `Perfis` (`index = 0` — também exposta em `controller.state`, conforme contrato da API v2)
  2. `Histórico` (`index = 1`)
  3. `Restaurar` (`index = 2`)
- **`ModuleServicesV2.documents`:** seleção e manipulação por fluxo via SAF (`pick`, `list`, `open`, `create`, `writeNew`, `delete`, `importFile`), sem jamais converter URIs `content://` em `java.io.File`.
- **`HostServices`:**
  - `storage.defaultOutputDir`: diretório isolado de trabalho do módulo (`backup-center/` para índice persistente `backup-center-state.json`, staging transacional, pontos verificáveis de rollback e exportações).
  - `tasks.runProgressTask`: integração com o coordenador de tarefas em primeiro plano do host durante estimativas, backups, verificações, prévias de diferenças, restaurações e rollbacks.
  - `preferences`: persistência isolada de preferências leves da interface (`auto_retention_on_backup`, `last_selected_tab`).
  - `strings` e `localeTag`: traduções reativas em `pt-BR`, `en-US` e `es`.

## Dependências de ClassLoader (`FilteringApiClassLoader`) e Empacotamento
- **Nenhuma alteração em `FilteringApiClassLoader` é necessária** e **nenhuma classe de `core-pkg` é incluída**.
- O módulo embute exclusivamente `:save-kit` sem transitividade (`cdkEmbed(project(":save-kit")) { isTransitive = false }`), que depende apenas da biblioteca padrão Kotlin/JDK, `kotlinx.coroutines` e `kotlinx.serialization` (já permitidas em `FilteringApiClassLoader.ALLOWED_PREFIXES`).
- Zero importações de `android.*`, `java.awt.*`, `dev.celldroid.kit.*` ou `dev.celldroid.core.*`.

## Pontos para a Coordenação (Etapa 2)
- Incluir `:cdk-backup-center` em `settings.gradle.kts` caso ainda não esteja registrado na árvore principal.
- Quando o módulo for aberto via associação de arquivo `.cdkbak` (`launchUri`), o controlador já pré-carrega automaticamente o caminho/URI na aba de importação e restauração seletiva.
