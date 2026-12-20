package dev.celldroid.backupcenter

import kotlinx.serialization.Serializable

/** Categorias de perfil suportadas pela Central de Backups. */
@Serializable
enum class BackupProfileKind {
    FOLDERS,
    SAVES,
    THEMES,
    SETTINGS,
}

/** Estratégia de captura de snapshot. */
@Serializable
enum class BackupMode {
    FULL,
    INCREMENTAL,
}

/** Estado relativo de uma entrada entre snapshots ou frente ao destino de restauração. */
@Serializable
enum class BackupChangeKind {
    ADDED,
    MODIFIED,
    UNCHANGED,
    REMOVED,
}

/** Códigos tipados de erro da Central de Backups (sem expor segredos ou caminhos internos sensíveis). */
@Serializable
enum class BackupErrorCode {
    INVALID_INPUT,
    INVALID_PATH,
    SYMLINK_REJECTED,
    OVERLAPPING_PATHS,
    EMPTY_SOURCE,
    UNSUPPORTED_THEME,
    INSUFFICIENT_SPACE,
    MISSING_BASE_SNAPSHOT,
    BASE_SNAPSHOT_PROTECTED,
    CORRUPTED_ARCHIVE,
    ZIP_SLIP,
    ZIP_BOMB,
    STALE_RESTORE_PREVIEW,
    CONFIRMATION_REQUIRED,
    CANCELLED,
    SAF_UNAVAILABLE,
    IO_ERROR,
}

class BackupCenterException(
    val code: BackupErrorCode,
    val detail: String? = null,
    cause: Throwable? = null,
) : Exception(if (detail.isNullOrBlank()) code.name else "${code.name}: $detail", cause)

fun interface BackupCancellationToken {
    fun isCancelled(): Boolean

    fun throwIfCancelled() {
        if (isCancelled()) {
            throw BackupCenterException(BackupErrorCode.CANCELLED)
        }
    }

    companion object {
        val NONE = BackupCancellationToken { false }
    }
}

fun interface BackupProgressListener {
    fun onProgress(fraction: Float?, detail: String)
}

/** Limites de segurança para leitura/gravação de pacotes `.cdkbak` e arquivos de configuração. */
data class BackupZipLimits(
    val maxEntries: Int = 16_384,
    val maxDepth: Int = 32,
    val maxFileBytes: Long = 512L shl 20,
    val maxTotalBytes: Long = 4L shl 30,
    val maxManifestBytes: Int = 8 shl 20,
    val maxSettingsFileBytes: Int = 4 shl 20,
)

/** Perfil persistente de backup configurado pelo usuário. */
@Serializable
data class BackupProfile(
    val id: String,
    val name: String,
    val kind: BackupProfileKind = BackupProfileKind.FOLDERS,
    val sourceUriOrPath: String = "",
    val destinationUriOrPath: String = "",
    val mode: BackupMode = BackupMode.FULL,
    /** Quantidade máxima de snapshots retidos por perfil (`0` = ilimitado). */
    val retentionMaxCount: Int = 5,
    /** Idade máxima em dias para retenção (`0` = ilimitado). */
    val retentionMaxDays: Int = 0,
    /** Padrões globais opcionais de exclusão definidos pelo usuário (ex.: `*.tmp`, `*.bak`). */
    val excludePatterns: List<String> = emptyList(),
    val createdAtEpochMs: Long = 0L,
    val updatedAtEpochMs: Long = 0L,
)

/** Metadados verificados de um arquivo lógico pertencente a um snapshot. */
@Serializable
data class BackupEntryRecord(
    val relativePath: String,
    val sizeBytes: Long,
    val sha256: String,
    val mtimeEpochMs: Long,
    val changeKind: BackupChangeKind = BackupChangeKind.ADDED,
    /** Identificador do snapshot onde o blob binário deste arquivo está fisicamente armazenado. */
    val storedInSnapshotId: String,
    /** Quantidade de campos sensíveis removidos ao sanitizar configurações exportáveis. */
    val sanitizedSecretsCount: Int = 0,
    /** Resumo não sensível opcional (ex.: título de save lido de `PARAM.SFO` ou cabeçalho de tema). */
    val metaSummary: String? = null,
)

/** Manifesto canônico gravado como `backup-manifest.json` dentro de cada pacote `.cdkbak`. */
@Serializable
data class BackupSnapshotManifest(
    val schemaVersion: Int = CURRENT_SCHEMA_VERSION,
    val snapshotId: String,
    val profileId: String,
    val profileName: String,
    val profileKind: BackupProfileKind,
    val mode: BackupMode,
    val createdAtEpochMs: Long,
    /** Snapshot `FULL` raiz da cadeia incremental, ou `null` quando este snapshot é `FULL`. */
    val baseSnapshotId: String? = null,
    /** Snapshot imediatamente anterior na cadeia incremental, ou `null` quando `FULL`. */
    val parentSnapshotId: String? = null,
    /** Todos os snapshots necessários (em ordem cronológica) para reconstruir a árvore completa. */
    val requiredSnapshotIds: List<String> = emptyList(),
    val fileCount: Int,
    val storedFileCount: Int,
    val totalLogicalBytes: Long,
    val storedPayloadBytes: Long,
    val excludedProtectedCount: Int = 0,
    val excludedPatternCount: Int = 0,
    val sanitizedFieldCount: Int = 0,
    /** Caminhos presentes no snapshot pai que foram removidos na origem neste ponto do tempo. */
    val deletedPaths: List<String> = emptyList(),
    val entries: List<BackupEntryRecord> = emptyList(),
    val isPreRestoreRollback: Boolean = false,
    val restoredFromSnapshotId: String? = null,
) {
    companion object {
        const val CURRENT_SCHEMA_VERSION: Int = 1
    }
}

/** Registro indexado no histórico local do módulo para consulta rápida e proteção de bases. */
@Serializable
data class BackupHistoryRecord(
    val snapshotId: String,
    val profileId: String,
    val profileName: String,
    val profileKind: BackupProfileKind,
    val mode: BackupMode,
    val createdAtEpochMs: Long,
    val archivePathOrUri: String,
    val archiveFileName: String,
    val archiveSizeBytes: Long,
    val archiveSha256: String,
    val baseSnapshotId: String? = null,
    val parentSnapshotId: String? = null,
    val requiredSnapshotIds: List<String> = emptyList(),
    val fileCount: Int,
    val storedFileCount: Int,
    val deletedCount: Int = 0,
    val totalLogicalBytes: Long,
    val storedPayloadBytes: Long,
    val excludedProtectedCount: Int = 0,
    val sanitizedFieldCount: Int = 0,
    val lastVerifiedAtEpochMs: Long? = null,
    val lastVerificationOk: Boolean? = null,
)

/** Ponto verificável de recuperação criado automaticamente antes de sobrescrever/excluir no destino. */
@Serializable
data class RollbackPointRecord(
    val rollbackId: String,
    val profileId: String,
    val targetPathOrUri: String,
    val createdAtEpochMs: Long,
    val restoredSnapshotId: String,
    val archivePath: String,
    val archiveSha256: String,
    val archiveSizeBytes: Long,
    val fileCount: Int,
    val totalBytes: Long,
)

/** Estado persistente completo da Central de Backups no diretório de trabalho do módulo. */
@Serializable
data class BackupCenterPersistentState(
    val schemaVersion: Int = 1,
    val activeProfileId: String? = null,
    val profiles: List<BackupProfile> = emptyList(),
    val snapshots: List<BackupHistoryRecord> = emptyList(),
    val rollbacks: List<RollbackPointRecord> = emptyList(),
)

/** Resultado detalhado da estimativa prévia de espaço e elegibilidade da origem. */
data class SpaceEstimateReport(
    val profileKind: BackupProfileKind,
    val effectiveMode: BackupMode,
    val baseSnapshotId: String?,
    val includedFiles: Int,
    val newOrModifiedFiles: Int,
    val unchangedSkippedFiles: Int,
    val deletedSinceBaseFiles: Int,
    val excludedProtectedFiles: Int,
    val excludedPatternFiles: Int,
    val sanitizedSettingsFields: Int,
    val totalLogicalBytes: Long,
    val bytesToStore: Long,
    val estimatedArchiveBytes: Long,
    val requiredBytesWithMargin: Long,
    val availableDestinationBytes: Long,
    val hasEnoughSpace: Boolean,
)

/** Relatório de verificação criptográfica e estrutural de um snapshot (e de sua cadeia base). */
data class SnapshotVerificationReport(
    val snapshotId: String,
    val archivePathOrUri: String,
    val mode: BackupMode,
    val verifiedChainIds: List<String>,
    val verifiedFiles: Int,
    val verifiedStoredBlobs: Int,
    val verifiedLogicalBytes: Long,
    val excludedProtectedCount: Int,
    val sanitizedFieldCount: Int,
    val isSaveToolsCompatibleZip: Boolean = false,
)

/** Diferença individual calculada antes da restauração. */
data class RestoreDiffItem(
    val relativePath: String,
    val changeKind: BackupChangeKind,
    val selectedForAction: Boolean,
    val targetSizeBytes: Long?,
    val targetSha256: String?,
    val snapshotSizeBytes: Long?,
    val snapshotSha256: String?,
    val metaSummary: String? = null,
)

/** Plano imutável e assinado por digest gerado pela etapa obrigatória de comparação pré-restauração. */
data class RestorePreviewPlan(
    val planDigest: String,
    val snapshotId: String,
    val profileId: String,
    val archivePathOrUri: String,
    val targetPathOrUri: String,
    /** Conjunto explícito de arquivos selecionados para restaurar. */
    val selectedPaths: Set<String>,
    val isSelectiveSubset: Boolean,
    val deleteExtraneous: Boolean,
    val totalSnapshotFiles: Int,
    val filesToWrite: Int,
    val filesToDelete: Int,
    val unchangedFiles: Int,
    val bytesToRestore: Long,
    val preRestoreBackupBytes: Long,
    val requiredBytesWithMargin: Long,
    val availableTargetBytes: Long,
    val availableWorkBytes: Long,
    val hasEnoughSpace: Boolean,
    val willModifyExistingTarget: Boolean,
    val verifiedChainIds: List<String>,
    val diffs: List<RestoreDiffItem>,
    val isSaveToolsCompatibleZip: Boolean = false,
)

/** Resultado de uma restauração concluída com sucesso. */
data class RestoreExecutionResult(
    val snapshotId: String,
    val targetPathOrUri: String,
    val restoredFiles: Int,
    val deletedFiles: Int,
    val restoredBytes: Long,
    val rollbackPoint: RollbackPointRecord?,
)

/** Resultado da aplicação da política de retenção configurável com proteção de bases incrementais. */
data class RetentionCleanupResult(
    val deletedSnapshotIds: List<String>,
    val protectedBaseSnapshotIds: List<String>,
    val keptSnapshotIds: List<String>,
    val reclaimedBytes: Long,
)
