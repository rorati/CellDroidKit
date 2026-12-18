# AGENTS.md — CellDroidKit (`pkg-studio-android`)

## 1. Visão Geral

Aplicativo Android modular **CellDroidKit** (`dev.celldroid.kit`) construído em **Kotlin + Jetpack Compose + Material 3 Expressive**, com núcleo de manipulação de pacotes/imagens e sistema de módulos opcionais assinados.

- **Idioma e fluxo de trabalho:** responda sempre em **português (pt-BR)**; mantenha strings sincronizadas em inglês (`values/strings.xml`) e português (`values-pt-rBR/strings.xml`). Toda edição, compilação, teste e depuração via ADB é feita pela IA via CLI/Gradle.

## 2. Regras Obrigatórias

1. **Navegação horizontal obrigatória entre abas (padrão wMANdroid):**
   - Toda navegação principal com abas neste app (e em futuros sub-apps embutidos com abas) **DEVE** usar `HorizontalPager` com deslize horizontal 1:1 acompanhando o dedo, seguindo o padrão de referência do `wMANdroid`.
   - Pré-componha páginas adjacentes (`beyondViewportPageCount = 2` para 3 abas principais) para evitar atraso ao trocar de aba.
   - Use amortecimento crítico sem balanço (`Spring.DampingRatioNoBouncy`) no `HorizontalPager` e na sincronização da barra inferior (`CellDroidFloatingPillBar`), sem `expressivePressScale` nos itens da barra inferior. Use a transição Shared Axis Z (Material Motion) para abertura e saída de telas detalhadas.
   - Sincronize indicadores (`CellDroidFloatingPillBar`) na fase de layout via `pageOffsetProvider` sem disparar recomposição por frame, use `animateScrollToPage` sem overshoot (ou `scrollToPage` com `reducedMotion`), e adicione `BackHandler` retornando à primeira aba. **Nunca** use `AnimatedContent` para abas principais.
2. **Zero marcas registradas visíveis ao usuário:**
   - **NUNCA** exiba nomes ou marcas registradas de fabricante/console em telas, strings, diálogos, erros ou comentários auditados (`TrademarkSafetyTest`). Use apenas **CellDroidKit**, **webMAN MOD**, **wMANdroid** e **Console**.
   - **Chaves e dados do Console são somente locais:** chaves de assinatura/criptografia, IDPS, PSID, `act.dat`, `.rap` e `.rif` ficam apenas dentro do app, no aparelho do usuário, criptografados com o Android Keystore. **Nunca** vão para o GitHub (repositório, releases, assets, issues ou CI), o APK, os testes ou os logs. O app não traz chaves embutidas; os testes usam só chaves falsas geradas para teste.
   - **Exceção autorizada pelo usuário:** somente no **PKG Studio** é permitido usar o nome original dos consoles, com a marca registrada, para identificar a plataforma do conteúdo dos PKGs (tipo, etiquetas e detalhes). O `TrademarkSafetyTest` deve ter uma lista de exceções restrita às telas e strings do PKG Studio.
3. **Material 3 Expressive obrigatório:**
   - Use `androidx.compose.material3:material3:1.5.0-alpha18` (ou compatível), `MaterialExpressiveTheme`, `MotionScheme.expressive()`, indicadores Expressive, *shape morphing* e `PkgStudioShapes` / `PkgStudioExpressiveShapes`.
4. **Compatibilidade de Regex com Android ICU:**
   - Escape `{`, `}` e `]` literais fora de quantificadores, evite `\x{...}`, e valide todas as regexes em `RegexIcuCompatibilityTest`.
5. **Builds Release, assinatura e proibições:**
   - Builds **Release** são assinadas com `$HOME/.local/share/celldroidkit/signing/release.p12` (não incluir chaves nem `SHA256SUMS.txt` / checksums no repositório ou releases).
   - **Repositório de módulos no Release:** manter `rorati/celldroidkit-modules` **privado** durante debug/desenvolvimento; ao compilar/publicar o **Release**, aguardar o aviso do usuário sobre o momento de transformar o repositório em público (ou usar o repositório público indicado), conectando sempre sem token em Release (`AppContainer.readCatalogToken()` retorna `null` fora de `BuildConfig.DEBUG`).
   - **Zero informações de depuração ("nerds") no Release:** retirar/ocultar completamente todas as informações técnicas/"nerds" de depuração quando `BuildConfig.DEBUG == false` — subtítulos `Debug · ...` (Hub e PKG Studio), tag de modo debug em Sobre, métricas/perfis técnicos de depuração em Desempenho, banner/diálogo de token privado em Módulos e qualquer diagnóstico de dev — confirmando no APK Release instalado antes de publicar.

## 3. Roadmap Registrado

- **Integração PKG Studio ↔ Desempenho:** Ao implementar/embutir o PKG Studio no CellDroidKit, ligar a tela **Configurações > Desempenho** (escolha entre **potência** e **leveza** e threads) diretamente ao motor de PKG.
- **Servir PKGs para o Console:** A função de servir PKGs locais para o Console pela rede local será adicionada em uma etapa posterior (mantendo serviço ativo em segundo plano somente enquanto estiver servindo).
