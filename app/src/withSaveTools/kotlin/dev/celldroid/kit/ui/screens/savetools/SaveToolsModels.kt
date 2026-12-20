package dev.celldroid.kit.ui.screens.savetools

import android.graphics.Bitmap
import android.net.Uri
import androidx.annotation.StringRes
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ManageSearch
import androidx.compose.material.icons.automirrored.rounded.ManageSearch
import androidx.compose.material.icons.outlined.Archive
import androidx.compose.material.icons.outlined.Build
import androidx.compose.material.icons.outlined.SdCard
import androidx.compose.material.icons.rounded.Archive
import androidx.compose.material.icons.rounded.Build
import androidx.compose.material.icons.rounded.SdCard
import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.vector.ImageVector
import dev.celldroid.kit.R
import dev.celldroid.kit.net.ConsoleRemoteUser
import dev.celldroid.kit.net.FtpRemoteEntry
import dev.celldroid.kit.net.RemoteSaveCategory
import dev.celldroid.kit.net.RemoteSaveEntry
import dev.celldroid.save.Classic1CardInfo
import dev.celldroid.save.Classic1SingleFormat
import dev.celldroid.save.Classic2FsckReport
import dev.celldroid.save.Classic2ReadOnlyContainerInfo
import dev.celldroid.save.Classic2SaveDirectoryInfo
import dev.celldroid.save.HexChangedRange
import dev.celldroid.save.HexDataInspectorSnapshot
import dev.celldroid.save.PfdInspection
import dev.celldroid.save.PfdVerificationReport
import dev.celldroid.save.PortableSaveInspection
import dev.celldroid.save.PsvInspection
import dev.celldroid.save.SaveBackupManifest
import dev.celldroid.save.SaveEntryInfo
import dev.celldroid.save.SaveFormatKind
import dev.celldroid.save.SavePatch
import dev.celldroid.save.SavePatchDryRunResult
import dev.celldroid.save.SavePlatform
import dev.celldroid.save.SaveTransaction
import dev.celldroid.save.ValueScanComparison
import dev.celldroid.save.ValueScanEndian
import dev.celldroid.save.ValueScanMatch
import dev.celldroid.save.ValueScanType
import java.io.File

internal fun asciiCodes(vararg codes: Int): String =
    String(ByteArray(codes.size) { codes[it].toByte() }, Charsets.US_ASCII)

/** As 4 abas principais do Save Tools sincronizadas com HorizontalPager. */
enum class SaveToolsTab(
    val id: String,
    @StringRes val labelRes: Int,
    val selectedIcon: ImageVector,
    val unselectedIcon: ImageVector,
) {
    OPEN("open", R.string.save_tab_open, Icons.AutoMirrored.Rounded.ManageSearch, Icons.AutoMirrored.Outlined.ManageSearch),
    BACKUP("backup", R.string.save_tab_backup, Icons.Rounded.Archive, Icons.Outlined.Archive),
    CLASSICS("classics", R.string.save_tab_classics, Icons.Rounded.SdCard, Icons.Outlined.SdCard),
    EDIT("edit", R.string.save_tab_edit, Icons.Rounded.Build, Icons.Outlined.Build),
}

/** Sub-telas opacas com transição Shared Axis Z (zero conflito de gesto com o pager). */
enum class SaveSubScreen {
    NONE,
    SFO_EDITOR,
    HEX_EDITOR,
    VALUE_SCANNER,
}

/** Sub-modos da aba Clássicos. */
enum class SaveClassicsMode(
    @StringRes val labelRes: Int,
) {
    CLASSIC_1(R.string.save_classics_mode_c1),
    CLASSIC_2(R.string.save_classics_mode_c2),
    CONTAINERS(R.string.save_classics_mode_containers),
}

/** Estado verificado via HTTP sobre execução de jogo/aplicativo no Console. */
enum class ActiveGameState {
    RUNNING,
    IDLE,
    UNKNOWN,
}

/** Eventos efêmeros de UI emitidos pelo [SaveToolsController]. */
sealed interface SaveToolsEvent {
    data class ShowSnackbar(
        val message: String,
        val suggestOpenKeys: Boolean = false,
    ) : SaveToolsEvent

    data class LaunchIntent(val intent: android.content.Intent) : SaveToolsEvent
}

/** Confirmação obrigatória com auto-backup `.zip` antes de qualquer sobrescrita local ou restauração FTP. */
@Immutable
data class PendingOverwriteConfirmation(
    val id: Long,
    val targetLabel: String,
    val operationLabel: String,
    val isRemoteFtp: Boolean,
    val onConfirm: suspend () -> Unit,
)

/** Resumo seguro e mascarado de `PARAM.SFO` de dados salvos. */
@Immutable
data class SaveSfoSummaryUi(
    val title: String,
    val subTitle: String,
    val detail: String,
    val category: String,
    val savedataDirectory: String,
    val parentalLevel: Int,
    val hasAttribute: Boolean,
    val isCopyProtected: Boolean,
    val maskedUserId: String?,
    val maskedAccountId: String?,
    val maskedPsid: String?,
    val preservedSpecialKeys: List<String>,
    val isAccountBound: Boolean = maskedAccountId != null,
    val hasResidualParamsAccountId: Boolean = false,
)

/** Rascunho editável de `PARAM.SFO` preservando campos `0x0004` byte a byte. */
@Immutable
data class SaveSfoEditDraft(
    val title: String = "",
    val subTitle: String = "",
    val detail: String = "",
    val savedataDirectory: String = "",
    val parentalLevel: Int = 0,
    val hasParentalField: Boolean = false,
    val isCopyProtected: Boolean = false,
    val hasAttributeField: Boolean = false,
    val preservedSpecialKeys: List<String> = emptyList(),
)

/** Inspeção unificada do dado salvo ou contêiner aberto na Aba 1. */
@Immutable
data class OpenSaveInspectionUi(
    val displayName: String,
    val sourcePathLabel: String,
    val workingDir: File?,
    val sourceFile: File?,
    val isTemporaryStaging: Boolean,
    val platform: SavePlatform,
    val formatKind: SaveFormatKind,
    val isEncrypted: Boolean,
    val formatNotice: String?,
    val sfoSummary: SaveSfoSummaryUi? = null,
    val pfdInspection: PfdInspection? = null,
    val pfdVerification: PfdVerificationReport? = null,
    val portableInspection: PortableSaveInspection? = null,
    val psvInspection: PsvInspection? = null,
    val zipManifest: SaveBackupManifest? = null,
    val entries: List<SaveEntryInfo> = emptyList(),
    val icon0Bitmap: Bitmap? = null,
    val pic1Bitmap: Bitmap? = null,
)

/** Item listado na galeria de auto-backups `.zip` de segurança. */
@Immutable
data class SaveAutoBackupItemUi(
    val file: File,
    val name: String,
    val sizeBytes: Long,
    val modifiedEpochMs: Long,
)

/** Estado virtualizado do editor hexadecimal paginado. */
@Immutable
data class SaveHexEditorUiState(
    val targetFile: File? = null,
    val fileSize: Long = 0L,
    val selectedOffset: Long = 0L,
    val selectionLength: Int = 1,
    val windowStartRow: Long = 0L,
    val windowBytes: ByteArray = ByteArray(0),
    val changedRanges: List<HexChangedRange> = emptyList(),
    val inspector: HexDataInspectorSnapshot? = null,
    val canUndo: Boolean = false,
    val canRedo: Boolean = false,
    val lastSearchMatchOffset: Long? = null,
) {
    override fun toString(): String =
        "SaveHexEditorUiState(file=${targetFile?.name}, size=$fileSize, offset=$selectedOffset, changes=${changedRanges.size})"
}

/** Estado da sub-tela do scanner de valores multi-snapshot. */
@Immutable
data class SaveValueScannerUiState(
    val fileA: File? = null,
    val fileB: File? = null,
    val scanType: ValueScanType = ValueScanType.INT32,
    val endian: ValueScanEndian = ValueScanEndian.BE,
    val unsigned: Boolean = false,
    val comparison: ValueScanComparison = ValueScanComparison.EXACT,
    val queryValue: String = "",
    val deltaValue: String = "",
    val hasActiveSession: Boolean = false,
    val isScanning: Boolean = false,
    val totalMatchesShown: Int = 0,
    val matches: List<ValueScanMatch> = emptyList(),
    val remoteCaptureTargetEntry: RemoteSaveEntry? = null,
    val remoteCapturePayloadName: String = "",
)

/** Estado completo e imutável de sessão do Save Tools. */
@Immutable
data class SaveToolsSessionState(
    val activeTab: SaveToolsTab = SaveToolsTab.OPEN,
    val activeSubScreen: SaveSubScreen = SaveSubScreen.NONE,
    val classicsMode: SaveClassicsMode = SaveClassicsMode.CLASSIC_1,
    val isBusy: Boolean = false,
    val isInspecting: Boolean = false,
    val openSave: OpenSaveInspectionUi? = null,
    val hasManualTitleKey: Boolean = false,
    val maskedManualTitleKey: String? = null,
    val resignUnlockCopyLock: Boolean = true,
    val portableEncryptMode: Int = 3,
    val remoteXRegistryOptIn: Boolean = false,
    val remoteUsers: List<ConsoleRemoteUser> = emptyList(),
    val selectedRemoteUserId8: String? = null,
    val remoteSaves: List<RemoteSaveEntry> = emptyList(),
    val selectedRemoteCategory: RemoteSaveCategory = RemoteSaveCategory.CONSOLE,
    val isLoadingRemote: Boolean = false,
    val autoBackups: List<SaveAutoBackupItemUi> = emptyList(),
    val pendingTransactions: List<SaveTransaction> = emptyList(),
    val corruptedTransactionIds: List<String> = emptyList(),
    val lastVerifiedManifest: SaveBackupManifest? = null,
    val classic1File: File? = null,
    val classic1Info: Classic1CardInfo? = null,
    val classic1SingleSource: File? = null,
    val classic1TargetFormat: Classic1SingleFormat = Classic1SingleFormat.MCS,
    val classic2File: File? = null,
    val classic2Dirs: List<Classic2SaveDirectoryInfo> = emptyList(),
    val classic2FsckReport: Classic2FsckReport? = null,
    val classic2NewSizeMib: Int = 8,
    val classic2NewWithEcc: Boolean = true,
    val classic2SingleFile: File? = null,
    val classic2ReadOnlyInfo: Classic2ReadOnlyContainerInfo? = null,
    val remoteVmcs: List<FtpRemoteEntry> = emptyList(),
    val sfoDraft: SaveSfoEditDraft = SaveSfoEditDraft(),
    val mediaAutoResize: Boolean = true,
    val selectedPayloadForExport: String? = null,
    val loadedPatchFile: File? = null,
    val loadedPatch: SavePatch? = null,
    val selectedPatchNames: Set<String> = emptySet(),
    val selectedPatchChoices: Map<String, String> = emptyMap(),
    val injectPatchHostVars: Boolean = true,
    val patchDryRunResult: SavePatchDryRunResult? = null,
    val hexState: SaveHexEditorUiState = SaveHexEditorUiState(),
    val scannerState: SaveValueScannerUiState = SaveValueScannerUiState(),
    val pendingConfirmation: PendingOverwriteConfirmation? = null,
    val lastOutputFile: File? = null,
    val safUsbTreeUri: Uri? = null,
) {
    override fun toString(): String = buildString {
        append("SaveToolsSessionState(tab=").append(activeTab)
        append(", subScreen=").append(activeSubScreen)
        append(", classicsMode=").append(classicsMode)
        append(", busy=").append(isBusy)
        append(", inspecting=").append(isInspecting)
        append(", openSave=").append(openSave?.displayName ?: "none")
        append(", hasManualTitleKey=").append(hasManualTitleKey)
        append(", pendingTransactions=").append(pendingTransactions.size)
        append(", corruptedTransactions=").append(corruptedTransactionIds.size)
        append(", secrets=[REDACTED])")
    }
}
