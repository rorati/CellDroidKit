# Módulo `files-pkg-server` — Gerenciador de Arquivos e Servidor PKG

Módulo opcional assinado (`.cdk`, API v2) para o **CellDroidKit**, reunindo um gerenciador de arquivos de dois painéis e um servidor HTTP/1.1 local para compartilhamento controlado de pacotes `.pkg` na rede local.

## Estrutura do Módulo

- `src/main/kotlin/dev/celldroid/filespkg/FilesPkgServerModule.kt` — Ponto de entrada `CellModule` (`apiVersion = 2`) e controlador declarativo `PagedModuleController` com duas abas independentes (`Arquivos` e `Servidor PKG`).
- `src/main/kotlin/dev/celldroid/filespkg/DualPaneFileManager.kt` — Gerenciador de arquivos de dois painéis (`Painel A` e `Painel B`) sobre três origens: armazenamento local do módulo (`java.io.File` com `NOFOLLOW_LINKS`), unidades externas USB/SAF (`ModuleDocuments`) e FTP do Console (`FtpFileClient`).
- `src/main/kotlin/dev/celldroid/filespkg/FtpFileClient.kt` — Cliente FTP puro em JVM (`java.net.Socket`) restrito a endereços LAN/loopback, com limite de 1 sessão ativa por endereço do Console, modo binário (`TYPE I`), `EPSV` com fallback `PASV` anti-bounce, `MLSD` com fallback `LIST`, retomada `REST` e proteção a partições de sistema do Console.
- `src/main/kotlin/dev/celldroid/filespkg/LocalPkgHttpServer.kt` — Servidor HTTP/1.1 local em `java.net.ServerSocket` estritamente restrito aos pacotes `.pkg` autorizados pelo usuário na sessão atual.
- `src/main/resources/i18n/{pt-BR,en-US,es}.json` — Recursos completos e sincronizados nos três idiomas suportados, sem marcas registradas.

## Funcionalidades Principais

### 1. Gerenciador de Arquivos em Dois Painéis (`Arquivos`)
- **Três origens combináveis entre Painel A e Painel B:** armazenamento local confinado à pasta do módulo, USB/SAF via `ModuleDocuments` (sem converter `content://` em `File`) e FTP do Console na rede local.
- **Operações completas:** navegação por subpastas (`Abrir pasta`, `Subir`, `Raiz`), inversão de painéis, pesquisa/filtragem, ordenação por nome/tamanho/tipo, favoritos persistentes (sem gravar senhas), seleção múltipla, inspeção de propriedades (tamanho recursivo, data UTC, SHA-256 e auditoria anti-Zip-Slip em `.zip`), abertura de `.pkg` no PKG Studio, criação de pastas, renomeação e exclusão sempre precedida de confirmação explícita.
- **Transferência transacional e verificada:**
  - Antes de sobrescrever qualquer arquivo existente, exige confirmação do usuário, move o destino anterior para backup verificável (`.cdk_bak_*`) e executa rollback automático caso a promoção ou a verificação falhe.
  - Em operações de **Mover**, a origem só é removida **depois** que a cópia no destino foi gravada integralmente e validada (tamanho + SHA-256).

### 2. Servidor HTTP Local de Pacotes (`Servidor PKG`)
- **Lista autorizada por sessão:** nunca mapeia URLs para pastas do armazenamento. Apenas os arquivos `.pkg` explicitamente adicionados na sessão são servidos em `/pkg/<alias>`, com manifesto JSON em `/packages.json`. Qualquer tentativa de acesso a arquivos vizinhos não autorizados ou travessia de caminho (`..`, `%2e%2e`, `%2f`, `%5c`) retorna `403 Forbidden` e é registrada como acesso bloqueado.
- **Resolução automática de conflito de nomes:** pacotes com o mesmo nome vindos de pastas diferentes recebem aliases distintos na sessão (`arquivo.pkg`, `arquivo_2.pkg`, ...).
- **Protocolo HTTP/1.1 completo para pacotes grandes:** streaming em blocos de 64 KB sem carregar pacotes em memória, suporte a `GET`, `HEAD`, `ETag`, `If-Range` e intervalos parciais `Range: bytes=inicio-fim`, `bytes=inicio-` e `bytes=-sufixo` (`206 Partial Content` e `416 Range Not Satisfiable`).
- **Distinção clara entre rede e instalação:** a interface, os registros de transferência (`httpDeliveredOnly = true`, `consoleInstallConfirmed = false`) e o aviso fixo diferenciam explicitamente a conclusão do envio HTTP pela rede da confirmação/instalação final no Console.
- **Encerramento garantido:** clicar em **Parar**, fechar a tela (`onDispose`) ou atualizar/remover o módulo (`onUnload`) encerra imediatamente o `ServerSocket` e os sockets de clientes ativos.

## Testes Escritos (`src/test/kotlin/dev/celldroid/filespkg/`)

- `TestSupportFakes.kt` — Servidor FTP simulado realista (`SimulatedConsoleFtpServer`), provedor SAF em memória (`FakeModuleDocuments`) e host API v2 (`FakeModuleServicesV2`).
- `DualPaneAndFtpTest.kt` — Transferências cruzadas Local ↔ SAF ↔ FTP, preservação da origem em falha de verificação pós-escrita, conflito de nomes e rollback de backup no FTP, retomada `REST`, fallback `MLSD` → `LIST`, anti-bounce `PASV`, bloqueio de caminhos protegidos do Console, symlinks, auditoria ZIP e falta de espaço.
- `LocalPkgHttpServerTest.kt` — Cliente HTTP/1.1 independente em `Socket` validando `GET`, `HEAD`, `Range` (`206` / `416`), queda no meio da transferência seguida de retomada exata byte a byte, porta ocupada, conflito de nomes, bloqueio `403` fora da lista autorizada, distinção entre envio HTTP e instalação no Console e revogação em `stop()`.
- `FilesPkgServerModuleTest.kt` — Contrato `PagedModuleController` (API v2), disjunção de `actionId`s entre abas, fluxos completos de UI com confirmações obrigatórias, não persistência de senha FTP, encerramento automático do servidor em `onUnload()`, sincronização/segurança de marcas nos 3 idiomas e verificação do pacote assinado `.cdk` (`signedArchive`).

## Limitações Conhecidas

- **Confirmação de instalação no Console:** o servidor HTTP atua de forma passiva entregando os bytes solicitados pelo cliente; o protocolo HTTP não informa se o usuário concluiu ou cancelou a instalação posterior no sistema do Console.
- **Compartilhamento direto de itens remotos via FTP:** itens listados em um painel FTP remoto devem ser copiados para o armazenamento local antes de serem adicionados ao Servidor PKG local, evitando retransmissão dupla pela rede.
- **Validação em hardware físico pendente da etapa de QA:** os fluxos de FTP e HTTP foram projetados e cobertos com servidores/clientes reais de socket local, restando a validação em aparelho físico (Mi 9 Lite) e Console físico na etapa de integração/QA.
