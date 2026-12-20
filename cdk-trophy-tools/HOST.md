# Integração com o Host — `cdk-trophy-tools`

## Contrato de API Utilizado
- **Módulo:** `trophy-tools` (`dev.celldroid.trophytools.TrophyToolsCdkModule`)
- **Versão de API:** `apiVersion = 2`, `minApiVersion = 2`, `maxApiVersion = 2`
- **Catálogo de Release:** `includeInReleaseCatalog = true`
- **Extensões suportadas:** `trp`, `sfm`
- **Permissões declaradas:** `storage`

## Serviços do Host Consumidos
- `PagedModuleController`: 4 páginas estáveis (`Projeto`, `Troféus`, `Editor` e `Exportar`) renderizadas no `HorizontalPager` do host, com `state` apontando para a página `0` e todos os `actionId`s distintos.
- `ModuleServicesV2.documents`: seleção via SAF (`pick`), importação por fluxo para armazenamento de trabalho do módulo (`importFile`) e criação/gravação de pastas extraídas e pacotes `.trp` (`list`, `create`, `writeNew`, `delete`).
- `ModuleServicesV2.resizePng`: redimensionamento assistido pelo host para as dimensões recomendadas (`320×176` em `ICON0.PNG`/`GRxxx.PNG` e `240×240` em `TROPxxx.PNG`), com fallback puro Kotlin/JVM em `PngTools.resizePngPureJvm` (sem `java.awt` e sem `android.*`).
- `HostServices`: `storage`, `tasks.runProgressTask`, `media`, `strings` (`i18n/pt-BR.json`, `i18n/en-US.json`, `i18n/es.json`) e `localeTag`.

## Dependências de ClassLoader (`FilteringApiClassLoader`)
- **Nenhuma classe de `core-pkg` precisa ser adicionada a `FilteringApiClassLoader`** e **nenhum `cdkEmbed` foi utilizado**:
  - Todo o motor `TROPHY.TRP` (`TrpArchiveEngine`), parser/codificador XML SFM seguro (`TrophySfmCodec`), validador/redimensionador PNG puro JVM (`PngTools`) e auditor de integridade/comparação (`TrophyValidationAndDiff`) usam exclusivamente `java.*`, `javax.xml.*`, `org.w3c.dom.*`, `org.xml.sax.*`, `kotlin.*`, `kotlinx.coroutines.*` e `dev.celldroid.api.*`.
  - Em `src/test`, `testImplementation(project(":core-pkg"))` valida interoperabilidade direta de ida e volta com `dev.celldroid.core.trophy.TrophyTrpTools`.
