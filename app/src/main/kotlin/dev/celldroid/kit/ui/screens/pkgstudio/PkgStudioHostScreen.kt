package dev.celldroid.kit.ui.screens.pkgstudio

import android.content.Intent
import android.net.Uri
import android.os.Environment
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PageSize
import androidx.compose.foundation.pager.PagerDefaults
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.celldroid.core.crypto.KeyCapability
import dev.celldroid.core.crypto.UserKeyVaultStatus
import dev.celldroid.core.service.UnpackFolderNaming
import dev.celldroid.core.service.UnpackPreset
import dev.celldroid.kit.BuildConfig
import dev.celldroid.kit.R
import dev.celldroid.kit.console.ConsoleConnectionState
import dev.celldroid.kit.service.ActiveTaskMetrics
import dev.celldroid.kit.media.MediaScaleMode
import dev.celldroid.kit.media.PackageMediaPreset
import dev.celldroid.kit.model.AppPreferences
import dev.celldroid.kit.model.ConsoleProfile
import dev.celldroid.kit.model.PkgIntegrityState
import dev.celldroid.kit.model.PkgOutputMode
import dev.celldroid.kit.model.PkgTaskUi
import dev.celldroid.kit.storage.PkgStudioSubdir
import dev.celldroid.kit.storage.SafSourceOpener
import dev.celldroid.kit.storage.StorageAccessManager
import dev.celldroid.kit.ui.components.CellDroidAnimatedDialog
import dev.celldroid.kit.ui.components.CellDroidCardTokens
import dev.celldroid.kit.ui.components.CellDroidFloatingPillBar
import dev.celldroid.kit.ui.components.CellDroidHeaderIconButton
import dev.celldroid.kit.ui.components.ConsoleSelectorChip
import dev.celldroid.kit.ui.components.FloatingPillTabItem
import dev.celldroid.kit.ui.components.StorageBrowserSheet
import dev.celldroid.kit.ui.components.StoragePickerMode
import dev.celldroid.kit.ui.components.TasksHeaderIconButton
import dev.celldroid.kit.ui.components.labelRes
import dev.celldroid.kit.ui.screens.fat32.Fat32Screen
import dev.celldroid.kit.ui.screens.inspector.InspectorScreen
import dev.celldroid.kit.ui.screens.packer.PackerScreen
import dev.celldroid.kit.ui.theme.ExpressiveWavyProgress
import dev.celldroid.kit.ui.theme.MdSpacing
import dev.celldroid.kit.ui.theme.PkgStudioMotion
import dev.celldroid.kit.ui.theme.rememberReducedMotion
import java.io.File
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

private enum class PkgStudioPickerRequest(
    val mode: StoragePickerMode,
    val initialSubdir: PkgStudioSubdir? = null,
) {
    INSPECT_LOCAL_PKG(StoragePickerMode.PICK_PKG, PkgStudioSubdir.PACKAGES),
    INSPECT_SAF_PKG(StoragePickerMode.PICK_PKG),
    EXTRACT_SAF_TREE(StoragePickerMode.PICK_OUTPUT_FOLDER),
    EXPORT_MEDIA_SAF_TREE(StoragePickerMode.PICK_OUTPUT_FOLDER),
    CONVERT_PICK_LOCAL_PKG(StoragePickerMode.PICK_PKG, PkgStudioSubdir.PACKAGES),
    CONVERT_PICK_SAF_PKG(StoragePickerMode.PICK_PKG),
    CONVERT_SAF_OUTPUT_TREE(StoragePickerMode.PICK_OUTPUT_FOLDER),
    DIFF_FIRST_LOCAL_PKG(StoragePickerMode.PICK_FIRST, PkgStudioSubdir.PACKAGES),
    DIFF_FIRST_SAF_PKG(StoragePickerMode.PICK_FIRST),
    DIFF_SECOND_LOCAL_PKG(StoragePickerMode.PICK_SECOND, PkgStudioSubdir.PACKAGES),
    DIFF_SECOND_SAF_PKG(StoragePickerMode.PICK_SECOND),
    PATCH_PICK_BASE_PKG(StoragePickerMode.PICK_PKG, PkgStudioSubdir.PACKAGES),
    PATCH_PICK_FILE(StoragePickerMode.PICK_FILE),
    BATCH_CONVERT_SOURCE_DIR(StoragePickerMode.PICK_FOLDER, PkgStudioSubdir.PACKAGES),
    BATCH_CONVERT_OUTPUT_DIR(StoragePickerMode.PICK_OUTPUT_FOLDER, PkgStudioSubdir.PACKAGES),
    BATCH_UNPACK_SOURCE_DIR(StoragePickerMode.PICK_FOLDER, PkgStudioSubdir.PACKAGES),
    BATCH_UNPACK_OUTPUT_DIR(StoragePickerMode.PICK_OUTPUT_FOLDER, PkgStudioSubdir.EXTRACTED),
    PACKER_SOURCE_DIR(StoragePickerMode.PICK_FOLDER, PkgStudioSubdir.PROJECTS),
    PACKER_OUTPUT_DIR(StoragePickerMode.PICK_OUTPUT_FOLDER, PkgStudioSubdir.PACKAGES),
    PACKER_SAF_OUTPUT_TREE(StoragePickerMode.PICK_OUTPUT_FOLDER),
    PACKER_ATOMIC_FILE(StoragePickerMode.PICK_EDAT_OR_LICENSE, PkgStudioSubdir.LICENSES),
    PACKER_MEDIA_SOURCE_IMAGE(StoragePickerMode.PICK_IMAGE, PkgStudioSubdir.MEDIA),
    MERGE_ADD_PKG(StoragePickerMode.PICK_PKG, PkgStudioSubdir.PACKAGES),
    MERGE_OUTPUT_DIR(StoragePickerMode.PICK_OUTPUT_FOLDER, PkgStudioSubdir.PACKAGES),
    MERGE_SAF_OUTPUT_TREE(StoragePickerMode.PICK_OUTPUT_FOLDER),
    SFO_PICK_FILE(StoragePickerMode.PICK_SFO, PkgStudioSubdir.SFO),
    SFO_IMPORT_XML(StoragePickerMode.PICK_SFO_XML, PkgStudioSubdir.SFO),
    FAT32_PICK_LOCAL_FILE(StoragePickerMode.PICK_PKG, PkgStudioSubdir.PACKAGES),
    FAT32_PICK_LOCAL_OUTPUT_DIR(StoragePickerMode.PICK_OUTPUT_FOLDER, PkgStudioSubdir.FAT32),
    FAT32_PICK_SAF_FILE(StoragePickerMode.PICK_PKG),
    FAT32_PICK_SAF_JOIN_TREE(StoragePickerMode.PICK_OUTPUT_FOLDER),
    FAT32_PICK_SAF_OUTPUT_TREE(StoragePickerMode.PICK_OUTPUT_FOLDER),
    SIGN_CRYPTO_PICK_INPUT(StoragePickerMode.PICK_FILE),
}

private fun isWritablePrimaryLocalDir(
    storageAccessManager: StorageAccessManager,
    dir: File?,
): Boolean {
    if (dir == null || !storageAccessManager.hasAllFilesAccess()) return false
    if (!dir.isDirectory || !dir.canWrite()) return false
    val canonicalDir = runCatching { dir.canonicalPath }.getOrElse { dir.absolutePath }
    val primaryRoot = runCatching { Environment.getExternalStorageDirectory().canonicalPath }
        .getOrElse { "/storage/emulated/0" }
    return canonicalDir == primaryRoot ||
        canonicalDir.startsWith("$primaryRoot/") ||
        canonicalDir.startsWith("/storage/emulated/0/") ||
        canonicalDir == "/storage/emulated/0"
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class, ExperimentalLayoutApi::class)
@Composable
fun PkgStudioHostScreen(
    controller: PkgStudioController,
    storageAccessManager: StorageAccessManager,
    preferences: AppPreferences,
    activeConsole: ConsoleProfile?,
    consoleState: ConsoleConnectionState,
    wmanInstalled: Boolean,
    isWideScreen: Boolean,
    onOpenConsoleConnect: () -> Unit,
    onOpenPerformance: () -> Unit,
    onOpenKeysSettings: () -> Unit = {},
    onOpenTasksPanel: () -> Unit = onOpenPerformance,
    keyVaultStatus: UserKeyVaultStatus = UserKeyVaultStatus(),
    onRequestDirectStorage: () -> Unit,
    onBack: () -> Unit,
    onShowSnackbar: (String) -> Unit,
    onLaunchIntent: (Intent) -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val reducedMotion = rememberReducedMotion()
    val motionScheme = MaterialTheme.motionScheme
    val scheme = MaterialTheme.colorScheme

    val session by controller.session.collectAsStateWithLifecycle()
    val inspectionState by controller.repository.inspection.collectAsStateWithLifecycle()
    val integrityStates by controller.repository.integrityStates.collectAsStateWithLifecycle()
    val verificationsByPath by controller.repository.verificationsByPath.collectAsStateWithLifecycle()
    val compatibilityAudit by controller.repository.packageAudit.collectAsStateWithLifecycle()
    val hashesByPath by controller.repository.hashesByPath.collectAsStateWithLifecycle()
    val folderDraft by controller.repository.folderDraft.collectAsStateWithLifecycle()
    val sfoEditor by controller.repository.sfoEditor.collectAsStateWithLifecycle()
    val recentPackages by controller.repository.recentPackagePaths.collectAsStateWithLifecycle()
    val activeTask by controller.repository.activeTask.collectAsStateWithLifecycle()
    val activeMetrics by controller.repository.activeTaskMetrics.collectAsStateWithLifecycle()

    val lifecycleOwner = LocalLifecycleOwner.current
    var hasAllFilesAccess by remember { mutableStateOf(storageAccessManager.hasAllFilesAccess()) }
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                hasAllFilesAccess = storageAccessManager.hasAllFilesAccess()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val sourcePath = inspectionState?.sourcePath
    val integrityState = sourcePath?.let { integrityStates[it] } ?: PkgIntegrityState.UNCHECKED
    val verificationReport = sourcePath?.let { verificationsByPath[it] }
    val fileHashes = sourcePath?.let { hashesByPath[it] }
    val canOperateOnLocalFile = inspectionState != null &&
        session.safSourceDocUri == null &&
        !inspectionState!!.sourcePath.startsWith("content://")
    val consoleConnectedLabel = when (consoleState) {
        is ConsoleConnectionState.Connected -> consoleState.name.ifBlank { consoleState.host }
        else -> null
    }

    var modifyShowToolList by rememberSaveable { mutableStateOf(true) }
    var activePickerName by rememberSaveable { mutableStateOf<String?>(null) }
    var deferredPermissionReqName by rememberSaveable { mutableStateOf<String?>(null) }
    var pendingSystemPickerName by rememberSaveable { mutableStateOf<String?>(null) }

    var pendingExtractSelectedOnly by rememberSaveable { mutableStateOf(false) }
    var pendingExtractPresetName by rememberSaveable { mutableStateOf(UnpackPreset.ALL.name) }
    var pendingExtractNamingName by rememberSaveable { mutableStateOf(UnpackFolderNaming.PACKAGE_NAME.name) }
    var pendingConvertModeName by rememberSaveable { mutableStateOf(PkgOutputMode.FINALIZED_HAN.name) }
    var pendingConvertSplitFat32 by rememberSaveable { mutableStateOf(false) }
    var pendingMediaExportKind by rememberSaveable { mutableStateOf<String?>(null) }

    // Diff state across local and SAF picks
    var pendingDiffFirstRef by rememberSaveable { mutableStateOf<String?>(null) }
    var pendingDiffFirstLabel by rememberSaveable { mutableStateOf("") }
    var pendingDiffFirstTreeStr by rememberSaveable { mutableStateOf<String?>(null) }

    // Media generator dialog (PNG/JPG -> ICON0/PIC1/PIC0 for PKGs)
    var showMediaDialog by rememberSaveable { mutableStateOf(false) }
    var mediaImageFilePath by rememberSaveable { mutableStateOf<String?>(null) }
    var mediaImageUriStr by rememberSaveable { mutableStateOf<String?>(null) }
    var mediaImageLabel by rememberSaveable { mutableStateOf("") }
    var mediaPreset by rememberSaveable { mutableStateOf(PackageMediaPreset.ICON0) }
    var mediaFitMode by rememberSaveable { mutableStateOf(MediaScaleMode.CROP_CENTER) }
    var isGeneratingMedia by rememberSaveable { mutableStateOf(false) }

    val activePicker = activePickerName?.let { runCatching { PkgStudioPickerRequest.valueOf(it) }.getOrNull() }
    val deferredPermissionReq = deferredPermissionReqName?.let { runCatching { PkgStudioPickerRequest.valueOf(it) }.getOrNull() }

    fun handleDiffFirstPicked(ref: String, label: String, treeUri: Uri?) {
        pendingDiffFirstRef = ref
        pendingDiffFirstLabel = label
        pendingDiffFirstTreeStr = treeUri?.toString()
        val secondRef = session.diffSecondRef?.takeIf { it.isNotBlank() }
        if (secondRef != null && session.diffSecondLabel.isNotBlank()) {
            controller.startDiffRefs(
                firstRef = ref,
                secondRef = secondRef,
                firstLabel = label,
                secondLabel = session.diffSecondLabel,
                firstTreeUri = treeUri,
                secondTreeUri = session.diffSecondTreeUri,
            )
        } else {
            controller.setDiffFirstSelection(ref = ref, label = label, treeUri = treeUri)
        }
    }

    fun handleDiffSecondPicked(ref: String, label: String, treeUri: Uri?) {
        val firstRef = pendingDiffFirstRef?.takeIf { it.isNotBlank() }
            ?: session.diffFirstRef?.takeIf { it.isNotBlank() }
        val firstLabel = pendingDiffFirstLabel.ifBlank { session.diffFirstLabel }
        val firstTree = pendingDiffFirstTreeStr?.let(Uri::parse) ?: session.diffFirstTreeUri
        if (firstRef != null) {
            controller.startDiffRefs(
                firstRef = firstRef,
                secondRef = ref,
                firstLabel = firstLabel,
                secondLabel = label,
                firstTreeUri = firstTree,
                secondTreeUri = treeUri,
            )
        } else {
            controller.setDiffSecondSelection(ref = ref, label = label, treeUri = treeUri)
            onShowSnackbar(context.getString(R.string.pick_first))
        }
    }

    val openDocumentLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri: Uri? ->
        val req = pendingSystemPickerName?.let { runCatching { PkgStudioPickerRequest.valueOf(it) }.getOrNull() }
        pendingSystemPickerName = null
        if (uri == null || req == null) return@rememberLauncherForActivityResult
        storageAccessManager.tryPersistDocumentReadPermission(uri)
        val displayName = SafSourceOpener.queryDisplayName(context, uri)
        val sourceTree = SafSourceOpener.sourceTreeUri(context, uri)
        val resolvedFile = storageAccessManager.resolveFileFromUriOrNull(uri)
        val readableLocal = resolvedFile?.takeIf { it.isFile && it.canRead() }
        when (req) {
            PkgStudioPickerRequest.INSPECT_SAF_PKG ->
                controller.openSafPackage(uri, displayName, sourceTree)
            PkgStudioPickerRequest.INSPECT_LOCAL_PKG -> {
                if (readableLocal != null) controller.openLocalPackage(readableLocal)
                else controller.openSafPackage(uri, displayName, sourceTree)
            }
            PkgStudioPickerRequest.CONVERT_PICK_SAF_PKG ->
                controller.setConvertSafSource(uri, displayName, sourceTree)
            PkgStudioPickerRequest.CONVERT_PICK_LOCAL_PKG -> {
                if (readableLocal != null) controller.setConvertLocalFile(readableLocal)
                else controller.setConvertSafSource(uri, displayName, sourceTree)
            }
            PkgStudioPickerRequest.DIFF_FIRST_LOCAL_PKG, PkgStudioPickerRequest.DIFF_FIRST_SAF_PKG -> {
                if (readableLocal != null) handleDiffFirstPicked(readableLocal.absolutePath, readableLocal.name, null)
                else handleDiffFirstPicked(uri.toString(), displayName, sourceTree)
            }
            PkgStudioPickerRequest.DIFF_SECOND_LOCAL_PKG, PkgStudioPickerRequest.DIFF_SECOND_SAF_PKG -> {
                if (readableLocal != null) handleDiffSecondPicked(readableLocal.absolutePath, readableLocal.name, null)
                else handleDiffSecondPicked(uri.toString(), displayName, sourceTree)
            }
            PkgStudioPickerRequest.PATCH_PICK_BASE_PKG -> {
                if (readableLocal != null) controller.setPatchSourceFile(readableLocal)
                else onShowSnackbar(context.getString(R.string.saf_not_local))
            }
            PkgStudioPickerRequest.PATCH_PICK_FILE -> {
                val basePkg = session.patchDraft?.source ?: session.patchSourceFile
                if (readableLocal != null && basePkg != null) controller.openPatchWithFile(basePkg, readableLocal)
                else onShowSnackbar(context.getString(R.string.saf_not_local))
            }
            PkgStudioPickerRequest.PACKER_ATOMIC_FILE -> {
                if (readableLocal != null) controller.addAtomicSourceFile(readableLocal)
                else onShowSnackbar(context.getString(R.string.saf_not_local))
            }
            PkgStudioPickerRequest.PACKER_MEDIA_SOURCE_IMAGE -> {
                if (readableLocal != null) {
                    mediaImageFilePath = readableLocal.absolutePath
                    mediaImageUriStr = null
                    mediaImageLabel = readableLocal.name
                } else {
                    mediaImageFilePath = null
                    mediaImageUriStr = uri.toString()
                    mediaImageLabel = displayName
                }
            }
            PkgStudioPickerRequest.MERGE_ADD_PKG -> {
                if (readableLocal != null) controller.addMergePackage(readableLocal)
                else onShowSnackbar(context.getString(R.string.saf_not_local))
            }
            PkgStudioPickerRequest.SFO_PICK_FILE -> {
                if (readableLocal != null) controller.loadSfoFile(readableLocal)
                else controller.openSafSfoDocument(uri, displayName)
            }
            PkgStudioPickerRequest.SFO_IMPORT_XML -> {
                if (readableLocal != null) controller.importSfoXml(readableLocal)
                else controller.importSafSfoXml(uri, displayName)
            }
            PkgStudioPickerRequest.FAT32_PICK_SAF_FILE ->
                controller.setFat32SafSource(uri, displayName, sourceTree)
            PkgStudioPickerRequest.FAT32_PICK_LOCAL_FILE -> {
                if (readableLocal != null) controller.setFat32PickedFile(readableLocal)
                else controller.setFat32SafSource(uri, displayName, sourceTree)
            }
            PkgStudioPickerRequest.SIGN_CRYPTO_PICK_INPUT -> {
                if (readableLocal != null) controller.setSignCryptoInputFile(readableLocal)
                else onShowSnackbar(context.getString(R.string.saf_not_local))
            }
            else -> Unit
        }
    }

    val openTreeLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree(),
    ) { uri: Uri? ->
        val req = pendingSystemPickerName?.let { runCatching { PkgStudioPickerRequest.valueOf(it) }.getOrNull() }
        pendingSystemPickerName = null
        if (uri == null || req == null) return@rememberLauncherForActivityResult
        storageAccessManager.persistTreePermission(uri)
        val treeLabel = DocumentFile.fromTreeUri(context, uri)?.name
            ?: uri.lastPathSegment
            ?: "SAF"
        val resolvedDir = storageAccessManager.resolveFileFromUriOrNull(uri)
        val readableLocalDir = resolvedDir?.takeIf { it.isDirectory && it.canRead() }
        when (req) {
            PkgStudioPickerRequest.EXTRACT_SAF_TREE -> {
                val preset = runCatching { UnpackPreset.valueOf(pendingExtractPresetName) }.getOrDefault(UnpackPreset.ALL)
                val naming = runCatching { UnpackFolderNaming.valueOf(pendingExtractNamingName) }.getOrDefault(UnpackFolderNaming.PACKAGE_NAME)
                controller.extractCurrentToSaf(uri, pendingExtractSelectedOnly, preset, naming)
            }
            PkgStudioPickerRequest.CONVERT_SAF_OUTPUT_TREE -> {
                val targetMode = runCatching { PkgOutputMode.valueOf(pendingConvertModeName) }
                    .getOrDefault(PkgOutputMode.FINALIZED_HAN)
                controller.resignSafSourceToSaf(uri, targetMode, pendingConvertSplitFat32)
            }
            PkgStudioPickerRequest.EXPORT_MEDIA_SAF_TREE -> {
                val current = inspectionState
                val kind = pendingMediaExportKind
                pendingMediaExportKind = null
                if (current != null) {
                    if (kind == "PIC1" && current.pic1Bytes != null) {
                        controller.exportInspectionMedia(current.pic1Bytes, "PIC1.PNG", uri)
                    } else if (kind == "ICON0" && current.icon0Bytes != null) {
                        controller.exportInspectionMedia(current.icon0Bytes, "ICON0.PNG", uri)
                    }
                }
            }
            PkgStudioPickerRequest.PACKER_SAF_OUTPUT_TREE -> controller.setPackerSafTree(uri, treeLabel)
            PkgStudioPickerRequest.MERGE_SAF_OUTPUT_TREE -> controller.setMergeSafOutputTree(uri, treeLabel)
            PkgStudioPickerRequest.FAT32_PICK_SAF_JOIN_TREE -> controller.setFat32SafJoinTree(uri, treeLabel)
            PkgStudioPickerRequest.FAT32_PICK_SAF_OUTPUT_TREE -> controller.setFat32SafOutputTree(uri, treeLabel)
            PkgStudioPickerRequest.PACKER_SOURCE_DIR -> {
                if (readableLocalDir != null) controller.loadPackerSourceFolder(readableLocalDir)
                else onShowSnackbar(context.getString(R.string.saf_not_local))
            }
            PkgStudioPickerRequest.PACKER_OUTPUT_DIR -> controller.setPackerSafTree(uri, treeLabel)
            PkgStudioPickerRequest.MERGE_OUTPUT_DIR -> controller.setMergeSafOutputTree(uri, treeLabel)
            PkgStudioPickerRequest.BATCH_CONVERT_SOURCE_DIR -> {
                if (readableLocalDir != null) controller.setConvertBatchSourceDir(readableLocalDir)
                else onShowSnackbar(context.getString(R.string.saf_not_local))
            }
            PkgStudioPickerRequest.BATCH_CONVERT_OUTPUT_DIR -> {
                if (readableLocalDir != null && isWritablePrimaryLocalDir(storageAccessManager, readableLocalDir)) {
                    controller.setConvertBatchOutputDir(readableLocalDir)
                } else {
                    onShowSnackbar(context.getString(R.string.saf_not_local))
                }
            }
            PkgStudioPickerRequest.BATCH_UNPACK_SOURCE_DIR -> {
                if (readableLocalDir != null) controller.setBatchUnpackSourceDir(readableLocalDir)
                else onShowSnackbar(context.getString(R.string.saf_not_local))
            }
            PkgStudioPickerRequest.BATCH_UNPACK_OUTPUT_DIR -> {
                if (readableLocalDir != null && isWritablePrimaryLocalDir(storageAccessManager, readableLocalDir)) {
                    controller.setBatchUnpackOutputDir(readableLocalDir)
                } else {
                    onShowSnackbar(context.getString(R.string.saf_not_local))
                }
            }
            PkgStudioPickerRequest.FAT32_PICK_LOCAL_OUTPUT_DIR -> controller.setFat32SafOutputTree(uri, treeLabel)
            else -> Unit
        }
    }

    fun launchSystemPickerFor(request: PkgStudioPickerRequest) {
        pendingSystemPickerName = request.name
        if (request.mode.isFolderMode) {
            openTreeLauncher.launch(null)
        } else if (request == PkgStudioPickerRequest.PACKER_MEDIA_SOURCE_IMAGE) {
            openDocumentLauncher.launch(arrayOf("image/*"))
        } else {
            openDocumentLauncher.launch(arrayOf("*/*"))
        }
    }

    fun requestPicker(request: PkgStudioPickerRequest, preferSystemPicker: Boolean = false) {
        if (preferSystemPicker) {
            launchSystemPickerFor(request)
        } else if (storageAccessManager.hasAllFilesAccess()) {
            activePickerName = request.name
        } else {
            deferredPermissionReqName = request.name
        }
    }

    val pagerState = rememberPagerState(initialPage = session.activeTab.ordinal) {
        PkgStudioTab.entries.size
    }
    var beyondViewportCount by remember { mutableIntStateOf(0) }
    LaunchedEffect(Unit) {
        delay(420L)
        beyondViewportCount = 1
    }
    var isProgrammaticScroll by remember { mutableStateOf(false) }
    val activeTabIndex by remember(pagerState) {
        derivedStateOf { pagerState.targetPage.coerceIn(0, PkgStudioTab.entries.lastIndex) }
    }

    LaunchedEffect(Unit) {
        val target = controller.session.value.activeTab.ordinal
        if (pagerState.currentPage != target) {
            isProgrammaticScroll = true
            try {
                pagerState.scrollToPage(target)
            } finally {
                isProgrammaticScroll = false
            }
        }
    }

    LaunchedEffect(controller, pagerState, reducedMotion) {
        controller.tabSelectionRequests.collectLatest { tab ->
            val target = tab.ordinal
            if (pagerState.currentPage != target || pagerState.currentPageOffsetFraction != 0f) {
                isProgrammaticScroll = true
                try {
                    if (reducedMotion) {
                        pagerState.scrollToPage(target)
                    } else {
                        pagerState.animateScrollToPage(
                            page = target,
                            animationSpec = PkgStudioMotion.pagerSnapSpec(),
                        )
                    }
                } finally {
                    isProgrammaticScroll = false
                }
            }
        }
    }

    LaunchedEffect(pagerState) {
        snapshotFlow { pagerState.settledPage }
            .distinctUntilChanged()
            .collect { settled ->
                if (!isProgrammaticScroll) {
                    controller.onPagerSettled(PkgStudioTab.entries[settled])
                }
            }
    }

    fun handleBackAction() {
        when {
            activePicker != null -> activePickerName = null
            deferredPermissionReq != null -> deferredPermissionReqName = null
            showMediaDialog -> showMediaDialog = false
            pagerState.currentPage == PkgStudioTab.MODIFY.ordinal && !modifyShowToolList ->
                modifyShowToolList = true
            pagerState.currentPage != 0 ->
                controller.selectTab(PkgStudioTab.OPEN)
            else -> onBack()
        }
    }

    val shouldInterceptBack = activePicker != null ||
        deferredPermissionReq != null ||
        showMediaDialog ||
        (pagerState.currentPage == PkgStudioTab.MODIFY.ordinal && !modifyShowToolList) ||
        pagerState.currentPage != 0
    BackHandler(enabled = shouldInterceptBack, onBack = ::handleBackAction)

    val overlaysClear = activePicker == null &&
        deferredPermissionReq == null &&
        !showMediaDialog

    val pillTabs = remember(context.resources.configuration.locales) { PkgStudioTab.entries }
    val navBarBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    val bottomContentPadding = if (isWideScreen) 24.dp + navBarBottom else 112.dp

    Surface(
        modifier = modifier.fillMaxSize(),
        color = scheme.background,
        contentColor = scheme.onBackground,
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
        TopAppBar(
            colors = TopAppBarDefaults.topAppBarColors(
                containerColor = Color.Transparent,
                scrolledContainerColor = scheme.surfaceContainer,
            ),
            navigationIcon = {
                CellDroidHeaderIconButton(
                    onClick = ::handleBackAction,
                    icon = Icons.AutoMirrored.Rounded.ArrowBack,
                    contentDescription = stringResource(R.string.action_back),
                    modifier = Modifier.padding(start = 8.dp, end = 4.dp),
                )
            },
            title = {
                Column {
                    Text(
                        text = stringResource(R.string.pkg_studio_title),
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = if (BuildConfig.DEBUG) {
                            "${stringResource(preferences.performancePolicy.labelRes)} · ${preferences.nativeThreads}t"
                        } else {
                            stringResource(preferences.performancePolicy.labelRes)
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = scheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            },
            actions = {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    modifier = Modifier.padding(end = 8.dp),
                ) {
                    ConsoleSelectorChip(
                        activeConsole = activeConsole,
                        connectionState = consoleState,
                        onClick = onOpenConsoleConnect,
                        compact = !isWideScreen,
                    )
                    TasksHeaderIconButton(
                        activeTask = activeTask,
                        activeMetrics = activeMetrics,
                        onClick = onOpenTasksPanel,
                    )
                    CellDroidHeaderIconButton(
                        onClick = onOpenPerformance,
                        icon = Icons.Rounded.Speed,
                        contentDescription = stringResource(R.string.pkg_studio_perf_cd),
                    )
                }
            },
        )

        AnimatedVisibility(
            visible = activeTask != null,
            enter = PkgStudioMotion.revealEnter(reducedMotion, motionScheme),
            exit = PkgStudioMotion.revealExit(reducedMotion, motionScheme),
        ) {
            activeTask?.let { running ->
                PkgStudioActiveTaskBanner(
                    task = running,
                    onClick = onOpenTasksPanel,
                    onCancel = { controller.cancelActiveTask() },
                    modifier = Modifier.padding(horizontal = MdSpacing.md, vertical = 4.dp),
                )
            }
        }

        val pagerContent: @Composable (Modifier) -> Unit = { pagerModifier ->
            HorizontalPager(
                state = pagerState,
                key = { PkgStudioTab.entries[it].id },
                beyondViewportPageCount = beyondViewportCount,
                pageSize = PageSize.Fill,
                contentPadding = PaddingValues(0.dp),
                pageSpacing = 0.dp,
                userScrollEnabled = overlaysClear,
                flingBehavior = PagerDefaults.flingBehavior(
                    state = pagerState,
                    snapAnimationSpec = PkgStudioMotion.pagerSnapSpec(),
                ),
                modifier = pagerModifier.fillMaxSize(),
            ) { page ->
                when (PkgStudioTab.entries[page]) {
                    PkgStudioTab.OPEN -> InspectorScreen(
                        inspectionState = inspectionState,
                        isLoading = session.isInspectingPkg,
                        selectedPaths = session.selectedTreePaths,
                        integrityState = integrityState,
                        verificationReport = verificationReport,
                        canOperateOnLocalFile = canOperateOnLocalFile,
                        compatibilityAudit = compatibilityAudit,
                        fileHashes = fileHashes,
                        isComputingHashes = session.isComputingHashes,
                        recentPackages = recentPackages,
                        wmanInstalled = wmanInstalled,
                        consoleConnectedLabel = consoleConnectedLabel,
                        onComputeHashes = controller::computeCurrentHashes,
                        onExportMedia = { bytes, fileName, toSaf ->
                            if (toSaf) {
                                pendingMediaExportKind = if (fileName.contains("PIC1", ignoreCase = true)) "PIC1" else "ICON0"
                                requestPicker(PkgStudioPickerRequest.EXPORT_MEDIA_SAF_TREE, preferSystemPicker = true)
                            } else {
                                controller.exportInspectionMedia(bytes, fileName, safTreeUri = null)
                            }
                        },
                        onExtractLocal = { selOnly, preset, naming ->
                            controller.extractCurrentLocal(selOnly, preset, naming)
                        },
                        onExtractToSaf = { selOnly, preset, naming ->
                            pendingExtractSelectedOnly = selOnly
                            pendingExtractPresetName = preset.name
                            pendingExtractNamingName = naming.name
                            requestPicker(PkgStudioPickerRequest.EXTRACT_SAF_TREE, preferSystemPicker = true)
                        },
                        onPickPkg = { requestPicker(PkgStudioPickerRequest.INSPECT_LOCAL_PKG) },
                        onPickPkgViaSaf = { requestPicker(PkgStudioPickerRequest.INSPECT_SAF_PKG, preferSystemPicker = true) },
                        onOpenRecentEntry = controller::openRecentEntry,
                        onClosePackage = controller::closeInspectedPackage,
                        onTogglePath = controller::toggleTreePath,
                        onSelectAllFiles = controller::selectAllTreeFiles,
                        onClearSelection = controller::clearTreeSelection,
                        onVerifyIntegrity = { controller.verifyCurrentPackage(verifyHanSignature = true) },
                        onOpenConvertMode = {
                            modifyShowToolList = false
                            controller.openConvertForCurrentPackage()
                        },
                        onEditSfo = {
                            modifyShowToolList = false
                            controller.editInspectedPackageSfo()
                        },
                        onShareOrInstall = {
                            inspectionState?.let { controller.shareOrInstallSummary(it.summary) }
                        },
                        contentBottomPadding = bottomContentPadding,
                    )

                    PkgStudioTab.CREATE -> PackerScreen(
                        folderDraft = folderDraft,
                        defaultOutputDir = controller.defaultSubdir(PkgStudioSubdir.PACKAGES).absolutePath,
                        pickedOutputDir = session.packerPickedOutputDir,
                        onPickSourceFolder = { requestPicker(PkgStudioPickerRequest.PACKER_SOURCE_DIR) },
                        onPickOutputFolder = { requestPicker(PkgStudioPickerRequest.PACKER_OUTPUT_DIR) },
                        onLoadFolderPath = { raw -> controller.loadPackerSourceFolder(File(raw)) },
                        onOpenSfoFile = { file ->
                            modifyShowToolList = false
                            controller.openSfoFromPackerFolder(file)
                        },
                        onOpenMediaGenerator = { showMediaDialog = true },
                        onPreview = controller::previewPack,
                        onStartPack = controller::startPackLocal,
                        pickedSafTreeLabel = session.packerSafTreeLabel,
                        onPickSafOutputFolder = { requestPicker(PkgStudioPickerRequest.PACKER_SAF_OUTPUT_TREE, preferSystemPicker = true) },
                        onClearSafOutputFolder = controller::clearPackerSafTree,
                        onStartPackToSaf = controller::startPackToSaf,
                        atomicSourceFiles = session.atomicSourceFiles,
                        onPickAtomicFile = { requestPicker(PkgStudioPickerRequest.PACKER_ATOMIC_FILE) },
                        onClearAtomicFiles = controller::clearAtomicSourceFiles,
                        onStartPackAtomic = { files, outFile, kind, finalized ->
                            controller.startPackAtomicFiles(files, outFile, kind, finalized)
                        },
                        performancePolicy = preferences.performancePolicy,
                        nativeThreads = preferences.nativeThreads,
                        lastPackResult = session.lastPackResult,
                        lastMultiPackResult = session.lastMultiPackResult,
                        onInspectResult = { file -> controller.openLocalPackage(file) },
                        onShareResult = { file -> controller.shareOrInstallFile(file) },
                        canAutoSignExecutables = KeyCapability.SIGN_SELF in keyVaultStatus.capabilities,
                        contentBottomPadding = bottomContentPadding,
                    )

                    PkgStudioTab.MODIFY -> PkgModifyScreen(
                        showToolList = modifyShowToolList,
                        activeTool = session.activeModifyTool,
                        session = session,
                        sfoEditor = sfoEditor,
                        backupSfoOnSave = preferences.backupSfoOnSave,
                        defaultPackagesDir = controller.defaultSubdir(PkgStudioSubdir.PACKAGES).absolutePath,
                        activeTask = activeTask,
                        onSelectTool = { tool ->
                            modifyShowToolList = false
                            controller.openModifyTool(tool)
                        },
                        onBackToToolList = { modifyShowToolList = true },
                        onPickConvertLocal = { requestPicker(PkgStudioPickerRequest.CONVERT_PICK_LOCAL_PKG) },
                        onPickConvertSaf = { requestPicker(PkgStudioPickerRequest.CONVERT_PICK_SAF_PKG, preferSystemPicker = true) },
                        onConvertLocal = controller::resignLocalFile,
                        onConvertSafToSaf = { targetMode, split ->
                            pendingConvertModeName = targetMode.name
                            pendingConvertSplitFat32 = split
                            requestPicker(PkgStudioPickerRequest.CONVERT_SAF_OUTPUT_TREE, preferSystemPicker = true)
                        },
                        onAddMergePkg = { requestPicker(PkgStudioPickerRequest.MERGE_ADD_PKG) },
                        onRemoveMergePkg = controller::removeMergePackage,
                        onMoveMergeUp = controller::moveMergePackageUp,
                        onMoveMergeDown = controller::moveMergePackageDown,
                        onPickMergeOutputDir = { requestPicker(PkgStudioPickerRequest.MERGE_OUTPUT_DIR) },
                        onPickMergeSafOutputTree = { requestPicker(PkgStudioPickerRequest.MERGE_SAF_OUTPUT_TREE, preferSystemPicker = true) },
                        onClearMergeSafOutputTree = controller::clearMergeSafOutputTree,
                        planMerge = controller::planMerge,
                        mergePackages = controller::executeMerge,
                        onStartMerge = controller::startMerge,
                        onPickSfoFile = { requestPicker(PkgStudioPickerRequest.SFO_PICK_FILE) },
                        onLoadSfoPath = { raw -> controller.loadSfoFile(File(raw)) },
                        onImportSfoXml = { requestPicker(PkgStudioPickerRequest.SFO_IMPORT_XML) },
                        onExportSfoXml = controller::exportSfoXml,
                        onExportSfoReadableReport = controller::exportSfoReadableReport,
                        onCreateSfoFromPreset = controller::createSfoFromPreset,
                        onToggleSfoBackup = controller::toggleBackupSfoOnSave,
                        onSaveSfo = controller::saveSfoChanges,
                        onDismissSfoNotice = controller::dismissSfoNotice,
                        onPickPatchBasePkg = { requestPicker(PkgStudioPickerRequest.PATCH_PICK_BASE_PKG) },
                        onPickPatchInjectFile = { requestPicker(PkgStudioPickerRequest.PATCH_PICK_FILE) },
                        onStartPatch = { outFile, replacements, removals, clampFw ->
                            controller.applyPatch(outFile, replacements, removals, clampFw)
                        },
                        suggestUniquePatchName = controller::suggestUniquePatchName,
                        onPickDiffFirstLocal = { requestPicker(PkgStudioPickerRequest.DIFF_FIRST_LOCAL_PKG) },
                        onPickDiffFirstSaf = { requestPicker(PkgStudioPickerRequest.DIFF_FIRST_SAF_PKG, preferSystemPicker = true) },
                        onPickDiffSecondLocal = { requestPicker(PkgStudioPickerRequest.DIFF_SECOND_LOCAL_PKG) },
                        onPickDiffSecondSaf = { requestPicker(PkgStudioPickerRequest.DIFF_SECOND_SAF_PKG, preferSystemPicker = true) },
                        onCancelDiff = {
                            pendingDiffFirstRef = null
                            pendingDiffFirstLabel = ""
                            pendingDiffFirstTreeStr = null
                            controller.cancelOrClearDiff()
                        },
                        onPickBatchConvertSource = { requestPicker(PkgStudioPickerRequest.BATCH_CONVERT_SOURCE_DIR) },
                        onPickBatchConvertOutput = { requestPicker(PkgStudioPickerRequest.BATCH_CONVERT_OUTPUT_DIR) },
                        onRunBatchConvertOrVerify = controller::executeBatchConvertOrVerify,
                        onPickBatchUnpackSource = { requestPicker(PkgStudioPickerRequest.BATCH_UNPACK_SOURCE_DIR) },
                        onPickBatchUnpackOutput = { requestPicker(PkgStudioPickerRequest.BATCH_UNPACK_OUTPUT_DIR) },
                        onRunBatchUnpack = controller::executeBatchUnpack,
                        onInspectFile = { file -> controller.openLocalPackage(file) },
                        onShareFile = { file -> controller.shareOrInstallFile(file) },
                        keyVaultStatus = keyVaultStatus,
                        onOpenKeysSettings = onOpenKeysSettings,
                        onPickSignCryptoInput = { requestPicker(PkgStudioPickerRequest.SIGN_CRYPTO_PICK_INPUT) },
                        onRunSelfCrypto = controller::runSelfCrypto,
                        onRunEdatCrypto = controller::runEdatCrypto,
                        onRunCreateC00 = controller::runCreateC00Edat,
                        contentBottomPadding = bottomContentPadding,
                    )

                    PkgStudioTab.USB_FAT32 -> Fat32Screen(
                        defaultOutputDir = controller.defaultSubdir(PkgStudioSubdir.FAT32).absolutePath,
                        pickedFilePath = session.fat32PickedFilePath,
                        pickedOutputDirPath = session.fat32PickedOutputDir,
                        onPickFile = { requestPicker(PkgStudioPickerRequest.FAT32_PICK_LOCAL_FILE) },
                        onPickOutputDir = { requestPicker(PkgStudioPickerRequest.FAT32_PICK_LOCAL_OUTPUT_DIR) },
                        onExecuteFat32 = controller::executeFat32Local,
                        safSourceLabel = session.fat32SafSourceLabel,
                        safJoinTreeLabel = session.fat32SafJoinTreeLabel,
                        safOutputTreeLabel = session.fat32SafOutputTreeLabel,
                        onPickSafFile = { requestPicker(PkgStudioPickerRequest.FAT32_PICK_SAF_FILE, preferSystemPicker = true) },
                        onClearSafFile = controller::clearFat32SafSource,
                        onPickSafJoinTree = { requestPicker(PkgStudioPickerRequest.FAT32_PICK_SAF_JOIN_TREE, preferSystemPicker = true) },
                        onPickSafOutputTree = { requestPicker(PkgStudioPickerRequest.FAT32_PICK_SAF_OUTPUT_TREE, preferSystemPicker = true) },
                        onClearSafOutputTree = controller::clearFat32SafOutputTree,
                        onExecuteFat32Saf = controller::executeFat32Saf,
                        lastSplitParts = session.lastFat32SplitParts,
                        lastJoinedFile = session.lastFat32JoinFile,
                        lastSafDescription = session.lastFat32SafDescription,
                        onInspectOutputFile = { file -> controller.openLocalPackage(file) },
                        contentBottomPadding = bottomContentPadding,
                    )
                }
            }
        }

        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            if (isWideScreen) {
                Row(
                    modifier = Modifier
                        .fillMaxSize()
                        .windowInsetsPadding(
                            WindowInsets.navigationBars
                                .union(WindowInsets.displayCutout)
                                .only(WindowInsetsSides.Horizontal),
                        ),
                ) {
                    NavigationRail(modifier = Modifier.fillMaxHeight()) {
                        Spacer(Modifier.height(MdSpacing.md))
                        pillTabs.forEach { tab ->
                            val selected = activeTabIndex == tab.ordinal
                            val label = stringResource(tab.labelRes)
                            NavigationRailItem(
                                selected = selected,
                                onClick = {
                                    if (tab == PkgStudioTab.MODIFY) modifyShowToolList = true
                                    controller.selectTab(tab)
                                },
                                icon = {
                                    Icon(
                                        imageVector = if (selected) tab.selectedIcon else tab.unselectedIcon,
                                        contentDescription = null,
                                    )
                                },
                                label = { Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                            )
                        }
                    }
                    pagerContent(Modifier.weight(1f))
                }
            } else {
                pagerContent(Modifier.fillMaxSize())

                CellDroidFloatingPillBar(
                    tabs = pillTabs.map { tab ->
                        FloatingPillTabItem(
                            id = tab.id,
                            label = stringResource(tab.labelRes),
                            selectedIcon = tab.selectedIcon,
                            unselectedIcon = tab.unselectedIcon,
                        )
                    },
                    selectedIndex = activeTabIndex,
                    pageOffsetProvider = {
                        (pagerState.currentPage + pagerState.currentPageOffsetFraction)
                            .coerceIn(0f, pillTabs.lastIndex.toFloat())
                    },
                    reducedMotion = reducedMotion,
                    onSelectIndex = { idx ->
                        val tab = pillTabs[idx]
                        if (tab == PkgStudioTab.MODIFY) modifyShowToolList = true
                        controller.selectTab(tab)
                    },
                    maxBarWidth = 440.dp,
                    modifier = Modifier.align(Alignment.BottomCenter),
                )
            }
        }
        }
    }

    // ------------------------------------------------------------------ Seletor local + Diálogo sob demanda

    val pickerReq = activePicker
    if (pickerReq != null) {
        val initialDir = pickerReq.initialSubdir?.let { subdir ->
            controller.defaultSubdir(subdir).takeIf { it.isDirectory }
                ?: controller.defaultRootDir().takeIf { it.isDirectory }
        }
        StorageBrowserSheet(
            mode = pickerReq.mode,
            storageAccessManager = storageAccessManager,
            defaultOutputDir = controller.defaultRootDir().absolutePath,
            initialDirectory = initialDir,
            onSelectFile = { file ->
                activePickerName = null
                when (pickerReq) {
                    PkgStudioPickerRequest.INSPECT_LOCAL_PKG -> controller.openLocalPackage(file)
                    PkgStudioPickerRequest.CONVERT_PICK_LOCAL_PKG -> controller.setConvertLocalFile(file)
                    PkgStudioPickerRequest.DIFF_FIRST_LOCAL_PKG -> handleDiffFirstPicked(file.absolutePath, file.name, null)
                    PkgStudioPickerRequest.DIFF_SECOND_LOCAL_PKG -> handleDiffSecondPicked(file.absolutePath, file.name, null)
                    PkgStudioPickerRequest.PATCH_PICK_BASE_PKG -> controller.setPatchSourceFile(file)
                    PkgStudioPickerRequest.PATCH_PICK_FILE -> {
                        val basePkg = session.patchDraft?.source ?: session.patchSourceFile
                        if (basePkg != null) controller.openPatchWithFile(basePkg, file)
                    }
                    PkgStudioPickerRequest.PACKER_ATOMIC_FILE -> controller.addAtomicSourceFile(file)
                    PkgStudioPickerRequest.PACKER_MEDIA_SOURCE_IMAGE -> {
                        mediaImageFilePath = file.absolutePath
                        mediaImageUriStr = null
                        mediaImageLabel = file.name
                    }
                    PkgStudioPickerRequest.MERGE_ADD_PKG -> controller.addMergePackage(file)
                    PkgStudioPickerRequest.SFO_PICK_FILE -> controller.loadSfoFile(file)
                    PkgStudioPickerRequest.SFO_IMPORT_XML -> controller.importSfoXml(file)
                    PkgStudioPickerRequest.FAT32_PICK_LOCAL_FILE -> controller.setFat32PickedFile(file)
                    PkgStudioPickerRequest.SIGN_CRYPTO_PICK_INPUT -> controller.setSignCryptoInputFile(file)
                    else -> Unit
                }
            },
            onSelectFolder = { dir ->
                activePickerName = null
                when (pickerReq) {
                    PkgStudioPickerRequest.BATCH_CONVERT_SOURCE_DIR -> controller.setConvertBatchSourceDir(dir)
                    PkgStudioPickerRequest.BATCH_CONVERT_OUTPUT_DIR -> controller.setConvertBatchOutputDir(dir)
                    PkgStudioPickerRequest.BATCH_UNPACK_SOURCE_DIR -> controller.setBatchUnpackSourceDir(dir)
                    PkgStudioPickerRequest.BATCH_UNPACK_OUTPUT_DIR -> controller.setBatchUnpackOutputDir(dir)
                    PkgStudioPickerRequest.PACKER_SOURCE_DIR -> controller.loadPackerSourceFolder(dir)
                    PkgStudioPickerRequest.PACKER_OUTPUT_DIR -> controller.setPackerOutputDir(dir)
                    PkgStudioPickerRequest.MERGE_OUTPUT_DIR -> controller.setMergeOutputDir(dir)
                    PkgStudioPickerRequest.FAT32_PICK_LOCAL_OUTPUT_DIR -> controller.setFat32PickedOutputDir(dir)
                    else -> Unit
                }
            },
            onUseSystemPicker = {
                activePickerName = null
                launchSystemPickerFor(pickerReq)
            },
            onDismiss = { activePickerName = null },
        )
    }

    CellDroidAnimatedDialog(
        visible = deferredPermissionReq != null,
        onDismissRequest = { deferredPermissionReqName = null },
        title = { Text(stringResource(R.string.storage_ondemand_title)) },
        text = { Text(stringResource(R.string.storage_ondemand_body)) },
        confirmButton = {
            Button(
                onClick = {
                    deferredPermissionReqName = null
                    onRequestDirectStorage()
                },
                shapes = ButtonDefaults.shapes(),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
            ) {
                Text(
                    stringResource(R.string.storage_ondemand_grant),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        },
        dismissButton = {
            TextButton(
                onClick = {
                    val req = deferredPermissionReq
                    deferredPermissionReqName = null
                    if (req != null) launchSystemPickerFor(req)
                },
                shapes = ButtonDefaults.shapes(),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
            ) {
                Text(
                    stringResource(R.string.storage_pick_system_short),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        },
    )

    CellDroidAnimatedDialog(
        visible = showMediaDialog,
        onDismissRequest = { if (!isGeneratingMedia) showMediaDialog = false },
        title = { Text(stringResource(R.string.media_generator)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(MdSpacing.sm)) {
                Text(stringResource(R.string.media_hint), style = MaterialTheme.typography.bodySmall)
                OutlinedButton(
                    onClick = { requestPicker(PkgStudioPickerRequest.PACKER_MEDIA_SOURCE_IMAGE) },
                    enabled = !isGeneratingMedia,
                    shapes = ButtonDefaults.shapes(),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        mediaImageLabel.ifBlank { stringResource(R.string.pick_image) },
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs)) {
                    PackageMediaPreset.entries.forEach { preset ->
                        FilterChip(
                            selected = mediaPreset == preset,
                            onClick = { mediaPreset = preset },
                            label = { Text(stringResource(preset.labelRes)) },
                        )
                    }
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs)) {
                    MediaScaleMode.entries.forEach { fit ->
                        FilterChip(
                            selected = mediaFitMode == fit,
                            onClick = { mediaFitMode = fit },
                            label = { Text(stringResource(fit.labelRes)) },
                        )
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    isGeneratingMedia = true
                    scope.launch {
                        try {
                            val localFile = mediaImageFilePath?.let(::File)
                            val uri = mediaImageUriStr?.let(Uri::parse)
                            val targetDir = controller.ensureSubdir(PkgStudioSubdir.MEDIA)
                            val res = controller.repository.generatePackageMedia(
                                sourceFile = localFile,
                                sourceUri = uri,
                                preset = mediaPreset,
                                scaleMode = mediaFitMode,
                                localOutputDir = targetDir,
                                safTreeUri = null,
                            )
                            showMediaDialog = false
                            onShowSnackbar(context.getString(R.string.generated_image, mediaPreset.fileName, res.width, res.height))
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (t: Throwable) {
                            onShowSnackbar(t.message ?: context.getString(R.string.error_image))
                        } finally {
                            isGeneratingMedia = false
                        }
                    }
                },
                enabled = !isGeneratingMedia && (mediaImageFilePath != null || mediaImageUriStr != null),
                shapes = ButtonDefaults.shapes(),
            ) {
                Text(stringResource(R.string.media_generate, mediaPreset.fileName))
            }
        },
        dismissButton = {
            TextButton(
                onClick = { showMediaDialog = false },
                enabled = !isGeneratingMedia,
                shapes = ButtonDefaults.shapes(),
            ) {
                Text(stringResource(R.string.action_cancel))
            }
        },
    )
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun PkgStudioActiveTaskBanner(
    task: PkgTaskUi,
    onClick: () -> Unit,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(16.dp),
        color = CellDroidCardTokens.cardFill(),
        contentColor = scheme.onSurface,
        border = CellDroidCardTokens.cardBorder(accent = true),
        modifier = modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = task.title,
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    val speedSuffix = if (task.speedMbPerSec > 0.05f) {
                        " · ${String.format(Locale.US, "%.1f MB/s", task.speedMbPerSec)}"
                    } else {
                        ""
                    }
                    if (task.detail.isNotBlank() || speedSuffix.isNotEmpty()) {
                        Text(
                            text = (task.detail + speedSuffix).trim(),
                            style = MaterialTheme.typography.labelSmall,
                            color = scheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                TextButton(
                    onClick = onCancel,
                    shapes = ButtonDefaults.shapes(),
                ) {
                    Text(stringResource(R.string.action_cancel))
                }
            }
            ExpressiveWavyProgress(
                progress = if (task.totalBytes > 0L) task.progressFraction else null,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}
