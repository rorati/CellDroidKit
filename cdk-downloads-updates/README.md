# Módulo Opcional `downloads-updates` — Downloads e atualizações

Módulo dinâmico assinado (`.cdk`, **API v2**) para o **CellDroidKit** que integra duas áreas complementares em navegação horizontal (`PagedModuleController`) com fila de transferências persistente e verificada:

1. **Downloads** (`page(0)`): importação e pesquisa em listas públicas autorizadas (JSON, TSV, CSV, `.pkglist` e `.urls`), fontes públicas salvas, inspeção e download por link direto autorizado, filtros combinados por título/identificador, região e tipo, e painel de detalhes completos.
2. **Atualizações de jogos** (`page(1)`): consulta de pacotes de atualização por identificador digitado ou extraído em streaming O(1) de arquivos `PARAM.SFO` e pacotes `.PKG`, comparação semântica de versões, pré-requisitos conhecidos, cálculo de tamanho pendente/total e enfileiramento ordenado da sequência de pacotes.

---

## Política de Conteúdo Autorizado e Privacidade

- **Sem catálogo fictício:** o módulo inicia sem catálogo pré-populado; quando nenhuma fonte foi importada ou quando o servidor está indisponível, exibe estado vazio/erro claro sem inventar entradas.
- **Somente distribuição autorizada:** aceita links `https://` públicos e `http://` restritos à rede local privada (`localhost`, RFC 1918, link-local), sem `userInfo` (`usuario:senha@host`).
- **Zero credenciais e zero contorno de licenças:** nenhum login, senha, cookie, token de conta, IDPS, PSID, `act.dat`, `.rap`, `.rif`, `zRIF` ou chave de licença é solicitado, armazenado ou aceito. Em listas públicas mistas (JSON/CSV/TSV/URLs), qualquer entrada contendo chaves/licenças ou URLs de licença é automaticamente descartada e contabilizada em aviso ao usuário.
- **Logs sanitizados:** URLs registradas no painel de atividade removem parâmetros de consulta (`?query`) e fragmentos.

---

## Arquitetura do Módulo

| Arquivo | Responsabilidade |
|---|---|
| `src/main/kotlin/dev/celldroid/downloads/DownloadsModels.kt` | Modelos serializáveis de catálogo, inspeção de links, auditoria de atualizações, estados da fila, comparador semântico de versões (`VersionComparator`) e formatadores de tamanho/velocidade. |
| `src/main/kotlin/dev/celldroid/downloads/AuthorizedContentPolicyAndCatalog.kt` | Catálogo centralizado de regexes compatíveis com Android ICU (`DownloadsRegexCatalog`), sanitização de nomes (`SafeFileNames`), política de conteúdo autorizado (`AuthorizedContentPolicy`) e parser multiformato JSON/TSV/CSV/URLs (`AuthorizedCatalogParser`). |
| `src/main/kotlin/dev/celldroid/downloads/LocalPackageAndUpdateService.kt` | Leitor em streaming O(1) de `PARAM.SFO` e cabeçalhos `.PKG` Debug/Finalizado (`LocalPackageMetadataReader`) e serviço de consulta/comparação de atualizações sobre `TitleUpdateChecker` (`GameUpdateService`). |
| `src/main/kotlin/dev/celldroid/downloads/TransferQueueEngine.kt` | Cliente HTTP streaming (`ModuleServicesHttpClient`), isolamento de caminhos sem symlinks (`ModuleWorkspacePaths`), verificador criptográfico/estrutural (`PackageFileVerifier`), persistência atômica (`TransferQueuePersistence`) e motor de transferências com retomada `Range`, retry limitado, backup verificável e rollback (`DownloadQueueEngine`). |
| `src/main/kotlin/dev/celldroid/downloads/DownloadsUpdatesCdkModule.kt` | Ponto de entrada `CellModule` (`apiVersion = 2`) e controlador declarativo `DownloadsUpdatesController` (`PagedModuleController`) com `actionId`s disjuntos entre as páginas `0` e `1`, integração SAF e abertura no **PKG Studio**. |
| `src/main/resources/i18n/{pt-BR,en-US,es}.json` | Pacotes completos de localização nos três idiomas (176 chaves sincronizadas, zero marcas registradas). |

---

## Fila Persistente, Verificação e Proteção contra Sobrescrita

- **Retomada e consistência remota:** utiliza `Range: bytes=N-` sobre arquivos `.part` em `.downloads-state/staging/`.
  - Se o servidor responder `206 Partial Content` com `Content-Range` e `ETag`/`Last-Modified` compatíveis, retoma do ponto exato.
  - Se o servidor responder `200 OK` para o mesmo recurso (sem suporte a `Range`), reinicia o arquivo limpo do início sem duplicar bytes e informa na interface (`q.noResumeNotice`).
  - Se `ETag`, `Last-Modified`, `Content-Range` ou `HTTP 412` indicarem que o arquivo remoto mudou durante a pausa, interrompe com `REMOTE_CONTENT_CHANGED` e limpa o parcial antigo antes de nova tentativa.
- **Tentativas limitadas e espaço livre:** realiza até 3 tentativas automáticas em falhas transitórias de rede (`NETWORK_LOST` ao esgotar) e valida espaço livre com margem de segurança antes de gravar (`INSUFFICIENT_SPACE`).
- **Verificação do arquivo recebido:**
  - Pacotes de atualização oficial: valida tamanho exato e `sha1sum` sobre os primeiros `size - 32` bytes (`UpdateVerifyResult`).
  - Itens de catálogo e links diretos: valida SHA-256 ou SHA-1 esperado (quando informado) e geometria estrutural do cabeçalho `.pkg` (`0x7F504B47` e `totalSize == file.length()`), diferenciando truncamento (`INCOMPLETE_FILE`) de corrupção (`CONTENT_VERIFICATION_FAILED`).
- **Confirmação de sobrescrita com backup verificável e rollback:** quando `downloads/<arquivo>` já existe, o item verificado aguarda escolha explícita entre **Substituir com backup** (gera `.bak` em `.downloads-state/backups/`, confere seu SHA-256 antes de substituir e restaura automaticamente o original em caso de falha de gravação) ou **Salvar separado** (`arquivo (2).pkg`).
- **Pós-download:** itens `.pkg` concluídos oferecem **Abrir no PKG Studio** (`ModuleServicesV2.openPackage`), **Exportar cópia** via SAF (`ModuleServicesV2.documents`) e **Reverificar**.

---

## Limitações Conhecidas e Requisitos do Host

1. **Esquema HTTP e CA raiz em servidores legados de atualização:** alguns manifestos XML antigos de atualização referenciam URLs `<package url="http://...">` em CDN pública ou exigem a CA raiz legada na consulta HTTPS do `-ver.xml`. O módulo promove automaticamente `http://` para `https://` caso `streamHttp` recuse `http://` externo; se a CDN específica não responder em HTTPS ou exigir âncora TLS customizada, o host deve aplicar o suporte correspondente em `HostServicesImpl.streamHttp` (documentado em `HOST.md`).
2. **Pacotes `.pkg` finalizados na leitura local de versão:** em pacotes `.pkg` no modo finalizado (`revision = 0x8000`) sem TLV `0x08` em texto claro, o módulo extrai `CONTENT_ID` e `TITLE_ID` em O(1) do cabeçalho sem descriptografar a área cifrada; caso a versão local não conste nos TLVs abertos, o usuário pode informá-la manualmente no campo opcional de versão instalada.
3. **Execução em segundo plano:** a manutenção do serviço em primeiro plano durante downloads ativos é delegada ao host por meio de `host.tasks.runProgressTask`.
