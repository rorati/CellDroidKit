# Integração com o Host — `cdk-theme-editor`

## Contrato de API e Manifesto
- **Módulo:** `theme-editor` (`dev.celldroid.themeeditor.ThemeEditorCdkModule`)
- **Versão de API:** `apiVersion = 2`, `minApiVersion = 2`, `maxApiVersion = 2`
- **Catálogo de Release:** `includeInReleaseCatalog = true`
- **Ícone declarado:** `wallpaper`
- **Extensões suportadas (`launchUri`):** `p3t`, `p3tproj`
- **Permissões declaradas:** `storage`
- **Localização incluída:** `i18n/pt-BR.json`, `i18n/en-US.json`, `i18n/es.json` (151 chaves sincronizadas, zero marcas registradas).

## Arquivos de Produção (`src/main/kotlin/dev/celldroid/themeeditor/`)
1. `ThemeModels.kt` — Modelos serializáveis de metadados (`ThemeMetadata`), árvore CXML (`CxmlTreeModel`, `CxmlElementSnapshot`, `CxmlAttrSnapshot`), slots de recursos (`ThemeAssetSlot`, `ThemeAssetCategory`, `ThemeAssetState`), parâmetros de imagem (`ImageAdjustSpec`, `DimensionPreset`, `FitMode`, `CropAnchor`), manifesto de rascunhos (`ThemeDraftManifest`, `DraftHealthStatus`) e relatórios de inspeção/verificação/empacotamento.
2. `ThemeMediaCodec.kt` — Codec e transformador PNG 100% Kotlin/JVM puro (`PurePngCodec`: leitura de `colorType` 0/2/3/4/6 e filtros 0..4, codificação RGBA/RGB, recorte proporcional e ajuste com foco, margem, brilho, contraste, mesclagem de canal alfa em fundo opaco e geradores de modelos PNG RGBA/RGB e áudio VAG ADPCM) e validador de formatos (`ThemeAssetValidator`: PNG, JPEG, GIM e VAG, dimensões recomendadas/limites por papel e regras de transparência).
3. `P3tCxmlEngine.kt` — Motor CXML `P3TF` completo para criação de projeto estruturado em branco, inspeção sem abertura, extração segura para diretório, importação de P3T estruturado ou bruto (fallback por varredura linear convertido em árvore CXML), reconstrução binária preservando nós desconhecidos, `TYPE_ID`/`TYPE_ID_REF`, tabelas numéricas (`intArrayTable` e `floatArrayTable`) e recursos intocados, além de verificação pós-exportação por reabertura (`verifyRebuiltP3t`).
4. `ThemePkgInstallerBuilder.kt` — Valida o tema pronto ou reconstruído e delega a criação do pacote ao PKG Studio pelo contrato `ThemePackageService`. Nenhum material de assinatura é distribuído no módulo.
5. `ThemeWorkspaceManager.kt` — Pilha imutável de Desfazer/Refazer com coalescência por campo (`ThemeHistoryStack`), repositório atômico de rascunhos com detecção e recuperação de gravações interrompidas e recursos ausentes (`ThemeDraftStore`) e auditor de projeto e diferenças (`ThemeProjectAuditor`).
6. `ThemeEditorCdkModule.kt` — Ponto de entrada `CellModule` e controlador `ThemeEditorController` implementando `PagedModuleController` com 4 páginas estáveis (`0` Projeto, `1` Recursos, `2` Imagem, `3` Exportar), `state` apontando para a página `0` e `actionId`s distintos.

## Serviços do Host Consumidos
- `PagedModuleController` — 4 páginas estáveis renderizadas pelo `HorizontalPager` do `ModuleHostScreen`.
- `ModuleServicesV2.documents` — Seleção e gravação via SAF (`pick`, `list`, `importFile`, `create`, `writeNew`) para abrir `.p3t`, importar imagens/sons, extrair recursos em pasta SAF e salvar `.p3t` reconstruído.
- `ModuleServicesV2.resizePng` — Conversão auxiliar de imagens JPEG para PNG no Android antes da pipeline `PurePngCodec.transform` (PNGs funcionam 100% em Kotlin/JVM puro sem depender do host).
- `ModuleServicesV2.openPackage` — Encaminhamento do instalador `.pkg` gerado diretamente para o inspetor do PKG Studio.
- `HostServices` — `storage`, `tasks.runProgressTask`, `media.encodeBase64`, `crypto`, `preferences`, `strings` e `localeTag`.

## Dependências de ClassLoader (`FilteringApiClassLoader`)
- **Nenhuma classe extra de `core-pkg` precisa ser exposta em `FilteringApiClassLoader`**, e **nenhum `cdkEmbed` de `core-pkg` foi incluído** no `classes.dex` do módulo.
- O módulo importa exclusivamente pacotes liberados por padrão (`java.*`, `javax.crypto.*`, `kotlin.*`, `kotlinx.coroutines.*`, `kotlinx.serialization.*` e `dev.celldroid.api.*`), sem `android.*` e sem `java.awt.*`.
- Nos testes JVM (`testImplementation(project(":core-pkg"))`), os arquivos `.p3t` e `.pkg` produzidos pelo módulo são validados diretamente contra `P3tThemeTools`, `PkgArchive` e `PkgVerifier` do `core-pkg`.

## Limitações Conhecidas
- Recursos proprietários `GIM` e efeitos sonoros `VAG` têm formato binário, cabeçalho, tamanho e integridade validados e seus bytes preservados/substituídos/extraídos na reconstrução CXML, mas o editor visual de recorte/brilho/contraste na aba **Imagem** opera sobre imagens `PNG` (e `JPEG` quando `ModuleServicesV2.resizePng` está presente no host Android).
- A validação visual final de renderização do tema instalado na interface do sistema requer hardware real (Console físico indisponível nesta etapa).
