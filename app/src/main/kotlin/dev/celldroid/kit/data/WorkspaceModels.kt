package dev.celldroid.kit.data

import android.net.Uri
import dev.celldroid.kit.model.PkgOutputMode
import dev.celldroid.kit.model.PkgPackProfile
import dev.celldroid.kit.model.PkgSummaryUi
import dev.celldroid.kit.model.SfoFieldUi
import dev.celldroid.core.crypto.PkgCryptoConstants
import dev.celldroid.core.project.FolderProfile
import dev.celldroid.core.project.FolderValidationResult
import dev.celldroid.core.project.InferredFolderPkgMetadata
import dev.celldroid.core.project.RepackManifest
import dev.celldroid.core.self.BinaryInspection
import dev.celldroid.core.service.LibraryItemKind
import dev.celldroid.core.service.PkgExecutionProfile
import dev.celldroid.core.service.PkgInspection
import dev.celldroid.core.service.PkgPackPlan
import dev.celldroid.core.service.PkgWorkloadStats
import dev.celldroid.core.sfo.SfoDocument
import dev.celldroid.isokit.IsoInspection
import java.io.File

enum class AtomicPackageKind {
    AVATAR_EDAT,
    THEME_EDAT,
    LICENSE_NATIVE,
    LICENSE_CUSTOM_EXDATA,
}

data class LocalLicenseMatch(
    val found: Boolean,
    val fileName: String? = null,
    val path: String? = null,
    val kind: String = "",
)

/** Resultado da inspeção de um Pacote PKG, pronto para a tela do inspetor. */
class RealPkgInspectionState(
    val summary: PkgSummaryUi,
    val icon0Bytes: ByteArray?,
    val pic1Bytes: ByteArray?,
    val sfo: SfoDocument?,
    val inspection: PkgInspection,
    val sourcePath: String,
    val engineLabel: String,
    val licenseMatch: LocalLicenseMatch = LocalLicenseMatch(found = false),
)

/** Rascunho de empacotamento obtido de uma pasta de origem. */
data class PkgFolderDraft(
    val sourceDir: File,
    val folderProfile: FolderProfile,
    val packProfile: PkgPackProfile,
    val validation: FolderValidationResult,
    val manifest: RepackManifest?,
    val sfo: SfoDocument?,
    val suggestedContentId: String?,
    val title: String,
    val titleId: String,
    val appVersion: String,
    val categoryLabel: String,
    val suggestedOutputMode: PkgOutputMode,
    val hasIcon0: Boolean,
    val plan: PkgPackPlan? = null,
    val workload: PkgWorkloadStats? = null,
    val executionProfile: PkgExecutionProfile? = null,
    val inferredMetadata: InferredFolderPkgMetadata? = null,
) {
    val isValid: Boolean get() = validation.isValid
    val totalBytes: Long get() = validation.totalBytes
    val fileCount: Int get() = validation.fileCount
}

/** Opções de empacotamento expostas à interface. Campos nulos usam o manifesto ou os padrões. */
data class PkgPackRequest(
    val contentId: String? = null,
    val outputMode: PkgOutputMode? = null,
    val packProfile: PkgPackProfile? = null,
    val splitFat32: Boolean = false,
    val maxPartBytes: Long = PkgCryptoConstants.FAT32_SAFE_SPLIT_SIZE,
    val useManifest: Boolean = true,
    val itemFlags: Map<String, Int> = emptyMap(),
    val installDirectory: String? = null,
    val clampMinSystemVersion: String? = null,
    val customHddTargetPath: String? = null,
    val multiPkgFat32Parts: Boolean = false,
    val autoSignExecutables: Boolean = false,
    val fileOverrides: Map<String, File> = emptyMap(),
)

/** Estado do editor de PARAM.SFO. */
data class SfoEditorState(
    val file: File,
    val document: SfoDocument,
    val fields: List<SfoFieldUi>,
    val packageSource: File? = null,
    val safUri: Uri? = null,
)

data class SfoSaveResult(
    val file: File,
    val backupFile: File?,
    val bytesWritten: Int,
)

data class HomebrewProjectRequest(
    val projectDir: File,
    val title: String,
    val titleId: String,
    val appVer: String = "01.00",
    val category: String = "HG",
    val executableFile: File,
    val icon0File: File? = null,
    val npdrmFself: Boolean = true,
    val contentId: String? = null,
    val finalizedPackage: Boolean = false,
)

class RealIsoInspectionState(
    val inspection: IsoInspection,
    val sourceName: String,
    val sourcePath: String,
    val sourceUri: Uri? = null,
    val treeUri: Uri? = null,
)

data class HomebrewProjectResult(
    val projectDir: File,
    val sfoFile: File,
    val ebootFile: File,
    val contentId: String,
    val binaryInspection: BinaryInspection,
)

data class UsbPrepItem(
    val id: String,
    val sourceFile: File,
    val kind: LibraryItemKind,
    val sizeBytes: Long,
    val subfolder: String,
    val autoSplitFat32: Boolean,
)

data class UsbPrepResult(
    val copiedCount: Int,
    val splitCount: Int,
    val totalBytesWritten: Long,
    val outputLabels: List<String>,
)

data class CatalogExportResult(
    val catalogLabel: String,
    val sourcesLabel: String,
    val entriesCount: Int,
    val coversExported: Int,
)
