# Trophy Tools (`cdk-trophy-tools`)

Módulo dinâmico opcional assinado (`.cdk`, API 2) do **CellDroidKit** para inspeção, validação, tradução, autoria de ícones e reconstrução de projetos próprios de troféus (`TROPHY.TRP` e `TROPCONF.SFM` / `TROP.SFM` / `TROP_XX.SFM`).

## Escopo e Segurança

- **Exclusivo para projetos próprios:** trabalha somente com pacotes `.TRP` e configurações `.SFM` de autoria de projetos próprios.
- **Zero modificação de conquistas de contas:** bloqueia explicitamente a abertura, importação, sanitização de entradas ou gravação de arquivos de estado/desbloqueio de conta (`TROPUSR.DAT`, `TROPTRNS.DAT`, `TROPCONF.SYSM`, `TROPSTATE.DAT`) por meio de `TrophyAccountFileForbiddenException`.
- **Proteção a configurações binárias assinadas:** arquivos `.SFM` assinados em formato binário (`ESFM` / cabeçalho opaco) são abertos automaticamente em modo **somente leitura** (`readOnlySignedConfig = true`), permitindo inspeção, validação de cabeçalho SHA-1 e extração sem corromper assinaturas.
- **Sobrescrita protegida com backup verificável:** a reconstrução prioriza um novo arquivo `.TRP`; caso o usuário habilite explicitamente a sobrescrita de um arquivo existente, `TrpArchiveEngine` gera uma cópia `.bak` sincronizada em disco (`fd.sync()`), confere o hash SHA-256 antes de gravar e restaura automaticamente o original em caso de falha.

## Estrutura do Módulo

- `TrophyToolsCdkModule.kt` — Ponto de entrada `CellModule` (`id = "trophy-tools"`, `apiVersion = 2`) e controlador `TrophyToolsController` (`PagedModuleController`) com suporte a SAF (`ModuleServicesV2.documents`), tarefas com progresso (`runProgressTask`) e histórico Desfazer/Refazer.
- `TrophyToolsUiBuilder.kt` — Montagem declarativa das 4 páginas do `HorizontalPager`:
  1. **Projeto:** criação de projeto em branco, abertura via SAF ou caminho local, resumo estrutural e SHA-1, edição de `ICON0.PNG` (`320×176`), metadados (`NPCommID`, versão `NN.NN`, nível parental, grupo base `000`, padding de 3 dígitos) e adição/remoção de traduções `TROP_XX.SFM`.
  2. **Troféus:** filtros combinados por idioma, grau (`Todos`, `Platina`, `Ouro`, `Prata`, `Bronze`, `Ocultos`) e grupo (`Base 000` e `GRxxx`), árvore de grupos e inspeção visual detalhada de cada troféu (`TROPxxx.PNG` + atributos).
  3. **Editor:** edição de títulos, descrições e traduções por idioma, adição, remoção, reordenação e renumeração contígua (`0..N-1`) de troféus e grupos com remapeamento automático de ícones e `pid` de Platina, além de importação, geração e redimensionamento de PNGs.
  4. **Exportar:** auditoria completa (`AuditDiffViewSlot`), seleção múltipla para extração parcial ou integral (local e SAF), reconstrução em novo `.TRP` (local e SAF) e reabertura com comparação estrutural e binária SHA-256 entrada por entrada (`reopenAndCompare`).
- `TrpArchiveEngine.kt` — Leitor, extrator e construtor `TROPHY.TRP` (`0xDCA24D00` Big-Endian, alinhamento de 16 bytes, cálculo/verificação de SHA-1 no offset `0x1C` para TRP v2/v3 e preservação byte a byte de entradas desconhecidas em memória ou staging temporário).
- `TrophySfmCodec.kt` — Parser e codificador XML seguro (anti-XXE, compatível com Android JAXP) com suporte a UTF-8 acentuado, grupos, vínculo `pid` de Platina e preservação de elementos XML desconhecidos.
- `PngTools.kt` — Validador estrutural PNG (assinatura, `IHDR`, CRC-32 de chunks, stream zlib `IDAT` e `IEND`), gerador e redimensionador bilinear puro JVM sem `java.awt`.
- `TrophyValidationAndDiff.kt` — Regras de validação de IDs (`0..127`), duplicatas, unicidade de Platina, integridade referencial de grupos, limites UTF-8 (`128 B` títulos / `1024 B` descrições), dimensões PNG e comparação pós-reconstrução.
- `TrophyModels.kt` — Modelos imutáveis do projeto, catálogo de idiomas (`00`..`20`) e mutações validadas.
- `src/main/resources/i18n/{pt-BR,en-US,es}.json` — Traduções sincronizadas nos três idiomas do aplicativo.
- `src/test/kotlin/dev/celldroid/trophytools/TrophyToolsModuleTest.kt` — Suíte de testes unitários e de interoperabilidade com `TrophyTrpTools`.

## Limitações Conhecidas

- Arquivos `.SFM` criptografados/assinados em formato binário (`ESFM`) não são convertidos para XML editável; permanecem em modo somente leitura com preservação integral dos bytes originais na extração.
- O redimensionamento puro JVM (`PngTools.resizePngPureJvm`, usado como fallback fora de `ModuleServicesV2.resizePng`) opera sobre imagens PNG de 8 bits por canal não entrelaçadas (Grayscale, RGB, Grayscale+Alpha e RGBA); no host Android, `ModuleServicesV2.resizePng` cobre também demais variantes decodificadas pelo `BitmapFactory`.
