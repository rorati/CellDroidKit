# Central de Backups (`cdk-backup-center`)

Módulo opcional dinâmico (`.cdk`, API v2) do **CellDroidKit** para criação, verificação criptográfica, retenção segura e restauração seletiva de backups completos e incrementais.

## Estrutura do Módulo

- `build.gradle.kts` — Configuração do plugin `dev.celldroid.cdk-module` (`id = "backup-center"`, API v2, `includeInReleaseCatalog = true`, `cdkEmbed(":save-kit")` não transitivo).
- `src/main/kotlin/dev/celldroid/backupcenter/BackupModels.kt` — Modelos serializáveis de perfis, manifestos `.cdkbak`, histórico, pontos de rollback, relatórios de espaço, auditoria de verificação, prévia de diferenças e códigos tipados de erro.
- `src/main/kotlin/dev/celldroid/backupcenter/BackupSecurityAndStorage.kt` — Validação estrita contra *path traversal*, links simbólicos, sobreposição entre origem e destino, filtro obrigatório de segredos/cofre (`BackupSecurityFilter`), higienização estruturada de configurações exportáveis (JSON, XML, INI/CFG/TOML/YAML/properties) e gateway unificado `java.io.File` + SAF (`ModuleDocuments`).
- `src/main/kotlin/dev/celldroid/backupcenter/BackupCenterEngine.kt` — Motor transacional de estimativa de espaço, geração de snapshots completos e incrementais encadeados, proteção de bases incrementais, retenção configurável, verificação SHA-256 + CRC32 de cadeia completa, prévia de diferenças assinada por digest, restauração seletiva/completa com rollback automático em falha e interoperabilidade com ZIPs do Save Tools.
- `src/main/kotlin/dev/celldroid/backupcenter/BackupCenterCdkModule.kt` — `CellModule` (API v2) e `BackupCenterController` (`PagedModuleController`) com 3 abas estáveis (`Perfis`, `Histórico`, `Restaurar`), IDs de ação globalmente distintos e suporte a cancelamento cooperativo.
- `src/main/resources/i18n/{pt-BR,en-US,es}.json` — Recursos completos de localização nos três idiomas do aplicativo.
- `src/test/kotlin/dev/celldroid/backupcenter/CdkBackupCenterTest.kt` — Suíte de testes unitários e de integração JVM cobrindo fluxos completos, SAF simulado, falhas controladas, UI paginada, traduções e verificação de pacote `.cdk` assinado.

## Funcionalidades e Garantias de Segurança

1. **Perfis tipados (`FOLDERS`, `SAVES`, `THEMES`, `SETTINGS`):**
   - Seleção de origem e destino por caminho absoluto local ou via SAF (`ModuleServicesV2.documents`).
   - Validação de cabeçalho `P3TF` em temas `.p3t` compilados e leitura somente-leitura de metadados públicos de `PARAM.SFO` / `PARAM.PFD` em saves.
2. **Exclusão obrigatória de segredos e material do cofre:**
   - Bloqueio automático e não desativável de licenças, identificadores privados do Console, chaves criptográficas, keystores, tokens e arquivos de cofre.
   - Remoção automática de chaves sensíveis dentro de arquivos de configurações exportáveis antes de calcular hashes ou gravar no pacote `.cdkbak`.
3. **Backups completos e incrementais com bases protegidas:**
   - Pacotes `.cdkbak` contêm `backup-manifest.json` e blobs verificados em `payload/<caminho>`.
   - Snapshots incrementais deduplicam arquivos inalterados referenciando o `snapshotId` ancestral onde o blob está armazenado e registram `deletedPaths`.
   - Qualquer snapshot exigido por um descendente incremental é marcado somente-leitura em armazenamento local, bloqueado contra exclusão manual (`BASE_SNAPSHOT_PROTECTED`) e preservado automaticamente pelas limpezas de retenção.
4. **Integração com o Save Tools sem duplicar seu editor:**
   - Importa, verifica, compara diferenças e restaura seletivamente pacotes `.zip` gerados pelo `SaveZipBackupEngine` do Save Tools.
   - Exporta snapshots de saves (ou slots individuais) para pacotes `.zip` compatíveis com o Save Tools.
   - Não expõe edição de `PARAM.SFO`, cartões de memória ou patches (responsabilidade exclusiva do Save Tools incluído no aplicativo).
5. **Comparação prévia, confirmação, rollback verificável e recuperação em falha:**
   - Antes de restaurar, `previewRestore` verifica toda a cadeia de origem e calcula um plano imutável assinado por SHA-256 (`ADDED`, `MODIFIED`, `REMOVED`, `UNCHANGED`).
   - Alterações concorrentes no destino entre a prévia e a execução abortam com `STALE_RESTORE_PREVIEW`.
   - Quando arquivos existentes serão sobrescritos ou removidos, exige confirmação explícita, grava e verifica previamente um ponto de recuperação `.cdkbak` (`RollbackPointRecord`), reverte automaticamente o destino caso ocorra erro de E/S ou cancelamento durante a gravação e permite acionar **Recuperar versão anterior** a qualquer momento.

## Amostras de QA e Limitações Conhecidas

- **Amostras para QA offline (sem Console físico):**
  - Pastas comuns com subdiretórios aninhados e arquivos binários/texto;
  - Pastas de save contendo `PARAM.SFO` e arquivos de dados (ou pacotes `.zip` gerados pelo próprio Save Tools);
  - Arquivos `.p3t` válidos (cabeçalho `P3TF`) e truncados/inválidos para validar `UNSUPPORTED_THEME`;
  - Arquivos `.json`, `.xml` e `.properties` com campos mistos de configuração e tokens fictícios para validar a higienização.
- **Limitações conhecidas:**
  - **Transferência direta via FTP do Console:** este módulo opera sobre armazenamento local e provedores SAF/USB (`ModuleDocuments`); transferências diretas por FTP pertencem ao módulo `files-pkg-server`.
  - **Estimativa de espaço livre em provedores SAF externos:** como `ModuleDocuments` não expõe descritores nativos de `StatFs` para árvores `content://` arbitrárias, a estimativa em destinos exclusivamente SAF utiliza o volume de trabalho do módulo como referência conservadora de espaço livre para staging e empacotamento.
  - **Contêineres criptografados (`.vme`):** são copiados, verificados por SHA-256 e restaurados integralmente como arquivos binários opacos, sem descriptografia.
