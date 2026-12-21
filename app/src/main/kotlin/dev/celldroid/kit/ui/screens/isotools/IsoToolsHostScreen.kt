package dev.celldroid.kit.ui.screens.isotools

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.hideFromAccessibility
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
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
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.NavigationRailItemDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.celldroid.core.crypto.UserKeyVaultStatus
import dev.celldroid.isokit.IsoPlatformHint
import dev.celldroid.isokit.IsoSplitFiles
import dev.celldroid.kit.BuildConfig
import dev.celldroid.kit.R
import dev.celldroid.kit.console.ConsoleConnectionState
import dev.celldroid.kit.model.AppPreferences
import dev.celldroid.kit.model.ConsoleProfile
import dev.celldroid.kit.model.PkgTaskUi
import dev.celldroid.kit.model.SfoFieldUi
import dev.celldroid.kit.storage.IsoToolsSubdir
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
import dev.celldroid.kit.ui.screens.sfo.SfoEditorScreen
import dev.celldroid.kit.ui.theme.ExpressiveWavyProgress
import dev.celldroid.kit.ui.theme.MdSpacing
import dev.celldroid.kit.ui.theme.PkgStudioMotion
import dev.celldroid.kit.ui.theme.rememberReducedMotion
import java.io.File
import java.util.Locale
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged

private enum class IsoPickerRequest(
    val mode: StoragePickerMode,
    val initialSubdir: IsoToolsSubdir? = null,
) {
    INSPECT_LOCAL_ISO(StoragePickerMode.PICK_ISO_IMAGE, IsoToolsSubdir.ISOS),
    INSPECT_SAF_ISO(StoragePickerMode.PICK_ISO_IMAGE),
    INSPECT_KEY_LOCAL(StoragePickerMode.PICK_SIDECAR, IsoToolsSubdir.SIDECARS),
    INSPECT_KEY_SAF(StoragePickerMode.PICK_SIDECAR),
    EXTRACT_SAF_TREE(StoragePickerMode.PICK_OUTPUT_FOLDER),
    INSPECT_IRD_VERIFY(StoragePickerMode.PICK_IRD, IsoToolsSubdir.SIDECARS),
    INSPECT_CUE_HASHES(StoragePickerMode.PICK_DISC_OR_CLASSIC, IsoToolsSubdir.ISOS),
    INSPECT_REDUMP_DAT(StoragePickerMode.PICK_HASH_DAT, IsoToolsSubdir.SIDECARS),
    CLASSIC_INSPECTOR_FILE(StoragePickerMode.PICK_DISC_OR_CLASSIC, IsoToolsSubdir.ISOS),
    DIFF_FIRST_ISO(StoragePickerMode.PICK_ISO_IMAGE, IsoToolsSubdir.ISOS),
    DIFF_SECOND_ISO(StoragePickerMode.PICK_ISO_IMAGE, IsoToolsSubdir.ISOS),
    SFO_IMPORT_XML(StoragePickerMode.PICK_SFO_XML, IsoToolsSubdir.SIDECARS),
    SFO_SAF_OUT_TREE(StoragePickerMode.PICK_OUTPUT_FOLDER),
    CREATE_SOURCE_FOLDER(StoragePickerMode.PICK_FOLDER, IsoToolsSubdir.EXTRACTED),
    CREATE_LOCAL_OUTPUT_DIR(StoragePickerMode.PICK_OUTPUT_FOLDER, IsoToolsSubdir.ISOS),
    CREATE_SAF_OUTPUT_TREE(StoragePickerMode.PICK_OUTPUT_FOLDER),
    CREATE_TREE_ADD_FILE(StoragePickerMode.PICK_FILE),
    CREATE_TREE_ADD_FOLDER(StoragePickerMode.PICK_FOLDER, IsoToolsSubdir.EXTRACTED),
    CREATE_IRD_SOURCE_FOLDER(StoragePickerMode.PICK_FOLDER, IsoToolsSubdir.EXTRACTED),
    CREATE_IRD_FILE(StoragePickerMode.PICK_IRD, IsoToolsSubdir.SIDECARS),
    CREATE_GEN_IRD_ISO(StoragePickerMode.PICK_ISO_IMAGE, IsoToolsSubdir.ISOS),
    CREATE_BATCH_FOLDER(StoragePickerMode.PICK_FOLDER, IsoToolsSubdir.EXTRACTED),
    CRYPTO_LOCAL_ISO(StoragePickerMode.PICK_ISO_IMAGE, IsoToolsSubdir.ISOS),
    CRYPTO_SAF_ISO(StoragePickerMode.PICK_ISO_IMAGE),
    CRYPTO_KEY_LOCAL(StoragePickerMode.PICK_SIDECAR, IsoToolsSubdir.SIDECARS),
    CRYPTO_KEY_SAF(StoragePickerMode.PICK_SIDECAR),
    CRYPTO_SAF_OUT_TREE(StoragePickerMode.PICK_OUTPUT_FOLDER),
    STREAMING_SOURCE_ISO(StoragePickerMode.PICK_ISO_IMAGE, IsoToolsSubdir.ISOS),
    STREAMING_INJECT_FILE(StoragePickerMode.PICK_FILE),
    STREAMING_SAF_OUT_TREE(StoragePickerMode.PICK_OUTPUT_FOLDER),
    GAME_PATCHER_FOLDER(StoragePickerMode.PICK_FOLDER, IsoToolsSubdir.EXTRACTED),
    RENAME_SOURCE_ISO(StoragePickerMode.PICK_ISO_IMAGE, IsoToolsSubdir.ISOS),
    SIDECAR_TARGET_IMAGE(StoragePickerMode.PICK_DISC_OR_CLASSIC, IsoToolsSubdir.ISOS),
    SIDECAR_CANDIDATE_FILE(StoragePickerMode.PICK_SIDECAR, IsoToolsSubdir.SIDECARS),
    CLASSIC_CONVERT_SOURCE(StoragePickerMode.PICK_DISC_OR_CLASSIC, IsoToolsSubdir.ISOS),
    CLASSIC_CONVERT_SECOND(StoragePickerMode.PICK_FILE, IsoToolsSubdir.ISOS),
    CLASSIC_LOAD_M3U(StoragePickerMode.PICK_DISC_OR_CLASSIC, IsoToolsSubdir.CONVERTED),
    CONTAINER_SOURCE_PSARC(StoragePickerMode.PICK_FILE, IsoToolsSubdir.EXTRACTED),
    CONTAINER_SOURCE_MSELF(StoragePickerMode.PICK_FILE, IsoToolsSubdir.EXTRACTED),
    CONTAINER_PACK_DIR(StoragePickerMode.PICK_FOLDER, IsoToolsSubdir.EXTRACTED),
    CONTAINER_MANIFEST_JSON(StoragePickerMode.PICK_FILE, IsoToolsSubdir.EXTRACTED),
    CLASSIC2_SOURCE(StoragePickerMode.PICK_DISC_OR_CLASSIC, IsoToolsSubdir.ISOS),
    CLASSIC2_CONFIG(StoragePickerMode.PICK_SIDECAR, IsoToolsSubdir.SIDECARS),
    CLASSIC2_ICON(StoragePickerMode.PICK_PNG),
    CLASSIC2_PIC1(StoragePickerMode.PICK_PNG),
    CLASSIC2_KEY_FILE(StoragePickerMode.PICK_SIDECAR, IsoToolsSubdir.SIDECARS),
    CLASSIC2_SAF_OUT_TREE(StoragePickerMode.PICK_OUTPUT_FOLDER),
    DISC_TO_PKG_SOURCE_ISO(StoragePickerMode.PICK_ISO_IMAGE, IsoToolsSubdir.ISOS),
    DISC_TO_PKG_SOURCE_FOLDER(StoragePickerMode.PICK_FOLDER, IsoToolsSubdir.EXTRACTED),
    DISC_TO_PKG_UPDATE_PKG(StoragePickerMode.PICK_PKG),
    DISC_TO_PKG_UPDATE_FOLDER(StoragePickerMode.PICK_FOLDER),
    SPLIT_LOCAL_FILE(StoragePickerMode.PICK_DISC_OR_CLASSIC, IsoToolsSubdir.ISOS),
    SPLIT_LOCAL_OUTPUT_DIR(StoragePickerMode.PICK_OUTPUT_FOLDER, IsoToolsSubdir.FAT32),
    SPLIT_SAF_FILE(StoragePickerMode.PICK_ISO_IMAGE),
    SPLIT_SAF_JOIN_TREE(StoragePickerMode.PICK_OUTPUT_FOLDER),
    SPLIT_SAF_OUTPUT_TREE(StoragePickerMode.PICK_OUTPUT_FOLDER),
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class, ExperimentalLayoutApi::class)
@Composable
fun IsoToolsHostScreen(
    controller: IsoToolsController,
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
    onLaunchIntent: (Intent) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val reducedMotion = rememberReducedMotion()
    val motionScheme = MaterialTheme.motionScheme
    val scheme = MaterialTheme.colorScheme

    val session by controller.session.collectAsStateWithLifecycle()
    val inspectionState by controller.repository.isoInspection.collectAsStateWithLifecycle()
    val recentIsos by controller.repository.recentIsoPaths.collectAsStateWithLifecycle()
    val activeTask by controller.repository.activeTask.collectAsStateWithLifecycle()
    val activeMetrics by controller.repository.activeTaskMetrics.collectAsStateWithLifecycle()

    val consoleConnectedLabel = when (consoleState) {
        is ConsoleConnectionState.Connected -> consoleState.name.ifBlank { consoleState.host }
        else -> null
    }

    var convertShowToolList by rememberSaveable { mutableStateOf(true) }
    var activePickerName by rememberSaveable { mutableStateOf<String?>(null) }
    var deferredPermissionReqName by rememberSaveable { mutableStateOf<String?>(null) }
    var pendingSystemPickerName by rememberSaveable { mutableStateOf<String?>(null) }

    var pendingExtractSelectedOnly by rememberSaveable { mutableStateOf(false) }
    var pendingExtractSplitBig666 by rememberSaveable { mutableStateOf(false) }
    var pendingSfoFieldsToSave by remember { mutableStateOf<List<SfoFieldUi>?>(null) }

    val activePicker = activePickerName?.let { runCatching { IsoPickerRequest.valueOf(it) }.getOrNull() }
    val deferredPermissionReq = deferredPermissionReqName?.let { runCatching { IsoPickerRequest.valueOf(it) }.getOrNull() }

    fun handleLocalFileSelected(req: IsoPickerRequest, file: File) {
        when (req) {
            IsoPickerRequest.INSPECT_LOCAL_ISO, IsoPickerRequest.INSPECT_SAF_ISO ->
                controller.openLocalIso(file)
            IsoPickerRequest.INSPECT_KEY_LOCAL, IsoPickerRequest.INSPECT_KEY_SAF ->
                controller.setExternalKeyFile(file)
            IsoPickerRequest.INSPECT_IRD_VERIFY ->
                controller.loadAndVerifyIrd(file)
            IsoPickerRequest.INSPECT_CUE_HASHES ->
                controller.computeCueTrackHashes(file)
            IsoPickerRequest.INSPECT_REDUMP_DAT ->
                controller.verifyAgainstRedumpDat(file)
            IsoPickerRequest.CLASSIC_INSPECTOR_FILE ->
                controller.openClassicInspector(file, IsoToolsController.inferClassicKind(file))
            IsoPickerRequest.DIFF_FIRST_ISO ->
                controller.setDiffFirstIso(file)
            IsoPickerRequest.DIFF_SECOND_ISO ->
                controller.setDiffSecondIso(file)
            IsoPickerRequest.SFO_IMPORT_XML ->
                controller.importIsoSfoXml(file)
            IsoPickerRequest.CREATE_TREE_ADD_FILE ->
                controller.addTreeDraftFile(file)
            IsoPickerRequest.CREATE_IRD_FILE ->
                controller.loadCreateIrdFile(file)
            IsoPickerRequest.CREATE_GEN_IRD_ISO ->
                controller.setCreateGenIrdSourceIso(file)
            IsoPickerRequest.CRYPTO_LOCAL_ISO, IsoPickerRequest.CRYPTO_SAF_ISO ->
                controller.setCryptoLocalSource(file)
            IsoPickerRequest.CRYPTO_KEY_LOCAL, IsoPickerRequest.CRYPTO_KEY_SAF ->
                controller.setCryptoKeyFile(file)
            IsoPickerRequest.STREAMING_SOURCE_ISO ->
                controller.setStreamingSourceIso(file)
            IsoPickerRequest.STREAMING_INJECT_FILE ->
                controller.setStreamingInjectFile(file)
            IsoPickerRequest.RENAME_SOURCE_ISO ->
                controller.setRenameSourceIso(file)
            IsoPickerRequest.SIDECAR_TARGET_IMAGE ->
                controller.setSidecarTargetImage(file)
            IsoPickerRequest.SIDECAR_CANDIDATE_FILE ->
                controller.setSidecarCandidateFile(file)
            IsoPickerRequest.CLASSIC_CONVERT_SOURCE ->
                controller.setClassicConvertSource(file)
            IsoPickerRequest.CLASSIC_CONVERT_SECOND ->
                controller.setClassicConvertSecondFile(file)
            IsoPickerRequest.CLASSIC_LOAD_M3U ->
                controller.loadM3uFile(file)
            IsoPickerRequest.CONTAINER_SOURCE_PSARC ->
                controller.inspectGameContainer(file, isMself = false)
            IsoPickerRequest.CONTAINER_SOURCE_MSELF ->
                controller.inspectGameContainer(file, isMself = true)
            IsoPickerRequest.CONTAINER_MANIFEST_JSON ->
                controller.setContainerManifestFile(file)
            IsoPickerRequest.CLASSIC2_SOURCE ->
                controller.setClassic2SourceFile(file)
            IsoPickerRequest.CLASSIC2_CONFIG ->
                controller.setClassic2ConfigFile(file)
            IsoPickerRequest.CLASSIC2_ICON ->
                controller.setClassic2IconFile(file)
            IsoPickerRequest.CLASSIC2_PIC1 ->
                controller.setClassic2Pic1File(file)
            IsoPickerRequest.CLASSIC2_KEY_FILE ->
                controller.setClassic2KeyFile(file)
            IsoPickerRequest.DISC_TO_PKG_SOURCE_ISO ->
                controller.setDiscToPkgSource(file)
            IsoPickerRequest.DISC_TO_PKG_UPDATE_PKG ->
                controller.setDiscToPkgUpdate(file)
            IsoPickerRequest.SPLIT_LOCAL_FILE, IsoPickerRequest.SPLIT_SAF_FILE ->
                controller.setSplitPickedFile(file)
            else -> Unit
        }
    }

    fun handleLocalFolderSelected(req: IsoPickerRequest, dir: File) {
        when (req) {
            IsoPickerRequest.CREATE_SOURCE_FOLDER -> controller.loadCreateSourceFolder(dir)
            IsoPickerRequest.CREATE_LOCAL_OUTPUT_DIR -> controller.setCreateLocalOutputDir(dir)
            IsoPickerRequest.CREATE_TREE_ADD_FOLDER -> controller.addTreeDraftFolderContents(dir)
            IsoPickerRequest.CREATE_IRD_SOURCE_FOLDER -> controller.setCreateIrdSourceFolder(dir)
            IsoPickerRequest.CREATE_BATCH_FOLDER -> controller.addBatchGameFolder(dir)
            IsoPickerRequest.GAME_PATCHER_FOLDER -> controller.setGamePatcherFolder(dir)
            IsoPickerRequest.CONTAINER_PACK_DIR -> controller.setContainerPackDir(dir)
            IsoPickerRequest.DISC_TO_PKG_SOURCE_FOLDER -> controller.setDiscToPkgSource(dir)
            IsoPickerRequest.DISC_TO_PKG_UPDATE_FOLDER -> controller.setDiscToPkgUpdate(dir)
            IsoPickerRequest.SPLIT_LOCAL_OUTPUT_DIR -> controller.setSplitPickedOutputDir(dir)
            else -> Unit
        }
    }

    val openDocumentLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri: Uri? ->
        val req = pendingSystemPickerName?.let { runCatching { IsoPickerRequest.valueOf(it) }.getOrNull() }
        pendingSystemPickerName = null
        if (uri == null || req == null) return@rememberLauncherForActivityResult
        storageAccessManager.tryPersistDocumentReadPermission(uri)
        val displayName = SafSourceOpener.queryDisplayName(context, uri)
        val sourceTree = SafSourceOpener.sourceTreeUri(context, uri)
        val resolvedFile = storageAccessManager.resolveFileFromUriOrNull(uri)
        val readableLocal = resolvedFile?.takeIf { it.isFile && it.canRead() }
        when (req) {
            IsoPickerRequest.INSPECT_SAF_ISO ->
                controller.openSafIso(uri, displayName, sourceTree)
            IsoPickerRequest.INSPECT_LOCAL_ISO -> {
                if (readableLocal != null) controller.openLocalIso(readableLocal)
                else controller.openSafIso(uri, displayName, sourceTree)
            }
            IsoPickerRequest.INSPECT_KEY_LOCAL, IsoPickerRequest.INSPECT_KEY_SAF -> {
                if (readableLocal != null) controller.setExternalKeyFile(readableLocal)
                else controller.setExternalKeySaf(uri, displayName)
            }
            IsoPickerRequest.CRYPTO_SAF_ISO ->
                controller.setCryptoSafSource(uri, displayName, sourceTree)
            IsoPickerRequest.CRYPTO_LOCAL_ISO -> {
                if (readableLocal != null) controller.setCryptoLocalSource(readableLocal)
                else controller.setCryptoSafSource(uri, displayName, sourceTree)
            }
            IsoPickerRequest.CRYPTO_KEY_LOCAL, IsoPickerRequest.CRYPTO_KEY_SAF -> {
                if (readableLocal != null) controller.setCryptoKeyFile(readableLocal)
                else controller.setCryptoKeySaf(uri, displayName)
            }
            IsoPickerRequest.SPLIT_SAF_FILE ->
                controller.setSplitSafSource(uri, displayName, sourceTree)
            IsoPickerRequest.SPLIT_LOCAL_FILE -> {
                if (readableLocal != null) controller.setSplitPickedFile(readableLocal)
                else controller.setSplitSafSource(uri, displayName, sourceTree)
            }
            else -> {
                if (readableLocal != null) {
                    handleLocalFileSelected(req, readableLocal)
                } else {
                    onShowSnackbar(context.getString(R.string.saf_not_local))
                }
            }
        }
    }

    val openTreeLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree(),
    ) { uri: Uri? ->
        val req = pendingSystemPickerName?.let { runCatching { IsoPickerRequest.valueOf(it) }.getOrNull() }
        pendingSystemPickerName = null
        if (uri == null || req == null) return@rememberLauncherForActivityResult
        storageAccessManager.persistTreePermission(uri)
        val treeLabel = DocumentFile.fromTreeUri(context, uri)?.name
            ?: uri.lastPathSegment
            ?: "SAF"
        val resolvedDir = storageAccessManager.resolveFileFromUriOrNull(uri)
        val readableLocalDir = resolvedDir?.takeIf { it.isDirectory && it.canRead() }
        when (req) {
            IsoPickerRequest.EXTRACT_SAF_TREE ->
                controller.extractCurrentIsoToSaf(uri, pendingExtractSelectedOnly, pendingExtractSplitBig666)
            IsoPickerRequest.SFO_SAF_OUT_TREE -> {
                val fields = pendingSfoFieldsToSave
                pendingSfoFieldsToSave = null
                if (fields != null) controller.saveInspectedIsoSfo(fields, safOutTreeUri = uri)
            }
            IsoPickerRequest.CREATE_SAF_OUTPUT_TREE, IsoPickerRequest.CREATE_LOCAL_OUTPUT_DIR ->
                controller.setCreateSafOutputTree(uri, treeLabel)
            IsoPickerRequest.CRYPTO_SAF_OUT_TREE ->
                controller.setCryptoSafOutputTree(uri, treeLabel)
            IsoPickerRequest.STREAMING_SAF_OUT_TREE ->
                controller.setStreamingSafOutTree(uri, treeLabel)
            IsoPickerRequest.CLASSIC2_SAF_OUT_TREE ->
                controller.setClassic2SafOutTree(uri, treeLabel)
            IsoPickerRequest.SPLIT_SAF_JOIN_TREE ->
                controller.setSplitSafJoinTree(uri, treeLabel)
            IsoPickerRequest.SPLIT_SAF_OUTPUT_TREE, IsoPickerRequest.SPLIT_LOCAL_OUTPUT_DIR ->
                controller.setSplitSafOutTree(uri, treeLabel)
            else -> {
                if (readableLocalDir != null) {
                    handleLocalFolderSelected(req, readableLocalDir)
                } else {
                    onShowSnackbar(context.getString(R.string.saf_not_local))
                }
            }
        }
    }

    fun launchSystemPickerFor(request: IsoPickerRequest) {
        pendingSystemPickerName = request.name
        if (request.mode.isFolderMode) {
            openTreeLauncher.launch(null)
        } else if (request == IsoPickerRequest.CLASSIC2_ICON || request == IsoPickerRequest.CLASSIC2_PIC1) {
            openDocumentLauncher.launch(arrayOf("image/*"))
        } else {
            openDocumentLauncher.launch(arrayOf("*/*"))
        }
    }

    fun requestPicker(request: IsoPickerRequest, preferSystemPicker: Boolean = false) {
        if (preferSystemPicker) {
            launchSystemPickerFor(request)
        } else if (storageAccessManager.hasAllFilesAccess()) {
            activePickerName = request.name
        } else {
            deferredPermissionReqName = request.name
        }
    }

    val pagerState = rememberPagerState(initialPage = session.activeTab.ordinal) {
        IsoToolsTab.entries.size
    }
    var beyondViewportCount by remember { mutableIntStateOf(0) }
    LaunchedEffect(Unit) {
        delay(420L)
        beyondViewportCount = 1
    }
    var isProgrammaticScroll by remember { mutableStateOf(false) }
    val activeTabIndex by remember(pagerState) {
        derivedStateOf { pagerState.targetPage.coerceIn(0, IsoToolsTab.entries.lastIndex) }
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
                    controller.onPagerSettled(IsoToolsTab.entries[settled])
                }
            }
    }

    fun handleBackAction() {
        when {
            activePicker != null -> activePickerName = null
            deferredPermissionReq != null -> deferredPermissionReqName = null
            session.showDiffSheet -> controller.closeDiffSheet()
            session.showFtpUploadSheet -> controller.closeFtpUploadSheet()
            session.showClassicInspectorSheet -> controller.closeClassicInspectorSheet()
            session.isEditingIsoSfo -> controller.closeIsoSfoEditor()
            pagerState.currentPage == IsoToolsTab.CONVERT.ordinal && !convertShowToolList ->
                convertShowToolList = true
            pagerState.currentPage != 0 ->
                controller.selectTab(IsoToolsTab.OPEN)
            else -> onBack()
        }
    }

    val shouldInterceptBack = activePicker != null ||
        deferredPermissionReq != null ||
        session.showDiffSheet ||
        session.showFtpUploadSheet ||
        session.showClassicInspectorSheet ||
        session.isEditingIsoSfo ||
        (pagerState.currentPage == IsoToolsTab.CONVERT.ordinal && !convertShowToolList) ||
        pagerState.currentPage != 0
    BackHandler(enabled = shouldInterceptBack, onBack = ::handleBackAction)

    val overlaysClear = activePicker == null &&
        deferredPermissionReq == null &&
        !session.showDiffSheet &&
        !session.showFtpUploadSheet &&
        !session.showClassicInspectorSheet &&
        !session.isEditingIsoSfo

    val pillTabs = remember(context.resources.configuration.locales) { IsoToolsTab.entries }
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
                            text = stringResource(R.string.iso_tools_title),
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
                            contentDescription = stringResource(R.string.iso_tools_perf_cd),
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
                    IsoToolsActiveTaskBanner(
                        task = running,
                        onClick = onOpenTasksPanel,
                        onCancel = { controller.cancelActiveTask() },
                        modifier = Modifier.padding(horizontal = MdSpacing.md, vertical = 4.dp),
                    )
                }
            }

            if (session.isEditingIsoSfo) {
                val localIso = controller.currentLocalIsoFile()
                val canInPlace = localIso != null &&
                    !IsoSplitFiles.isPartName(localIso.name) &&
                    inspectionState?.inspection?.isEncrypted == false
                Column(modifier = Modifier.weight(1f).fillMaxWidth()) {
                    FlowRow(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = MdSpacing.md, vertical = MdSpacing.xs),
                        horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                        verticalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                    ) {
                        FilledTonalButton(
                            onClick = controller::closeIsoSfoEditor,
                            shapes = ButtonDefaults.shapes(),
                            modifier = Modifier.heightIn(min = MdSpacing.minTouchTarget),
                        ) {
                            Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(stringResource(R.string.action_back))
                        }
                        if (canInPlace) {
                            FilterChip(
                                selected = session.isoSfoSaveInPlace,
                                onClick = { controller.setIsoSfoSaveInPlace(true) },
                                label = { Text(stringResource(R.string.iso_sfo_mode_inplace)) },
                            )
                            FilterChip(
                                selected = !session.isoSfoSaveInPlace,
                                onClick = { controller.setIsoSfoSaveInPlace(false) },
                                label = { Text(stringResource(R.string.iso_sfo_mode_copy)) },
                            )
                        }
                    }

                    SfoEditorScreen(
                        editorState = session.isoSfoEditor,
                        backupEnabled = preferences.backupSfoOnSave,
                        savedNotice = session.isoSfoSavedNotice,
                        onPickSfoFile = controller::openInspectedIsoSfoEditor,
                        onLoadSfoPath = {},
                        onImportSfoXml = { requestPicker(IsoPickerRequest.SFO_IMPORT_XML) },
                        onExportSfoXml = { _, fields -> controller.exportIsoSfoXml(fields) },
                        onCreateFromPreset = controller::createIsoSfoPreset,
                        onToggleBackup = controller::toggleBackupSfoOnSave,
                        onSaveSfo = { _, fields ->
                            if (localIso != null) {
                                controller.saveInspectedIsoSfo(fields, safOutTreeUri = null)
                            } else {
                                pendingSfoFieldsToSave = fields
                                requestPicker(IsoPickerRequest.SFO_SAF_OUT_TREE, preferSystemPicker = true)
                            }
                        },
                        onDismissNotice = controller::dismissIsoSfoNotice,
                        onExportReadableReport = controller::exportIsoSfoReadableReport,
                        isSaving = session.isSavingIsoSfo,
                        contentBottomPadding = 32.dp + navBarBottom,
                        modifier = Modifier.weight(1f).fillMaxWidth(),
                    )
                }
            } else {
                val pagerContent: @Composable (Modifier) -> Unit = { pagerModifier ->
                    HorizontalPager(
                        state = pagerState,
                        key = { IsoToolsTab.entries[it].id },
                        beyondViewportPageCount = beyondViewportCount,
                        pageSize = PageSize.Fill,
                        contentPadding = PaddingValues(0.dp),
                        pageSpacing = 0.dp,
                        userScrollEnabled = overlaysClear,
                        flingBehavior = PagerDefaults.flingBehavior(
                            state = pagerState,
                            snapAnimationSpec = PkgStudioMotion.pagerSnapSpec(),
                        ),
                        modifier = pagerModifier.fillMaxSize().semantics { if (!overlaysClear) hideFromAccessibility() },
                    ) { page ->
                        when (IsoToolsTab.entries[page]) {
                            IsoToolsTab.OPEN -> IsoOpenTabScreen(
                                inspectionState = inspectionState,
                                session = session,
                                recentIsos = recentIsos,
                                storageAccessManager = storageAccessManager,
                                wmanInstalled = wmanInstalled,
                                consoleConnectedLabel = consoleConnectedLabel,
                                onPickLocalIso = { requestPicker(IsoPickerRequest.INSPECT_LOCAL_ISO) },
                                onPickSafIso = { requestPicker(IsoPickerRequest.INSPECT_SAF_ISO, preferSystemPicker = true) },
                                onOpenRecentEntry = controller::openRecentIsoEntry,
                                onRemoveRecentEntry = controller::removeRecentIso,
                                onClearRecentEntries = controller::clearRecentIsos,
                                onCloseIso = controller::closeInspectedIso,
                                onExternalKeyHexChange = controller::setExternalKeyHex,
                                onPickKeyLocal = { requestPicker(IsoPickerRequest.INSPECT_KEY_LOCAL) },
                                onPickKeySaf = { requestPicker(IsoPickerRequest.INSPECT_KEY_SAF, preferSystemPicker = true) },
                                onClearKey = controller::clearExternalKey,
                                onReloadWithKey = controller::reloadCurrentIsoWithKey,
                                onRunAudit = controller::runPreMountAudit,
                                onTogglePath = controller::toggleTreePath,
                                onSelectAllFiles = controller::selectAllTreeFiles,
                                onClearSelection = controller::clearTreeSelection,
                                onExtractLocal = controller::extractCurrentIsoLocal,
                                onExtractToSaf = { selOnly, split666 ->
                                    pendingExtractSelectedOnly = selOnly
                                    pendingExtractSplitBig666 = split666
                                    requestPicker(IsoPickerRequest.EXTRACT_SAF_TREE, preferSystemPicker = true)
                                },
                                onEditSfo = controller::openInspectedIsoSfoEditor,
                                onExportSidecars = controller::exportInspectedSidecars,
                                onPickIrdToVerify = { requestPicker(IsoPickerRequest.INSPECT_IRD_VERIFY) },
                                onOpenDiffSheet = { controller.openDiffSheet(preloadCurrentAsFirst = true) },
                                onComputeIsoHashes = controller::computeCurrentIsoHashes,
                                onPickCueForHashes = { requestPicker(IsoPickerRequest.INSPECT_CUE_HASHES) },
                                onPickRedumpDat = { requestPicker(IsoPickerRequest.INSPECT_REDUMP_DAT) },
                                onOpenClassicInspector = { controller.openClassicInspectorSheet(controller.currentLocalIsoFile()) },
                                onShareIso = controller::shareCurrentIso,
                                onOpenFtpSheet = { controller.openFtpUploadSheet() },
                                contentBottomPadding = bottomContentPadding,
                            )

                            IsoToolsTab.CREATE -> IsoCreateTabScreen(
                                session = session,
                                defaultOutputDir = controller.defaultSubdir(IsoToolsSubdir.ISOS).absolutePath,
                                onSelectMode = controller::setCreateMode,
                                onPickSourceFolder = { requestPicker(IsoPickerRequest.CREATE_SOURCE_FOLDER) },
                                onLoadSourceFolderPath = { raw -> controller.loadCreateSourceFolder(File(raw)) },
                                onPickLocalOutputDir = { requestPicker(IsoPickerRequest.CREATE_LOCAL_OUTPUT_DIR) },
                                onPickSafOutputTree = { requestPicker(IsoPickerRequest.CREATE_SAF_OUTPUT_TREE, preferSystemPicker = true) },
                                onClearSafOutputTree = controller::clearCreateSafOutputTree,
                                onBuildFromFolder = { srcDir, outName, opts, splitFat, sanitize, extAscii ->
                                    controller.buildIsoFromFolderAction(
                                        sourceDir = srcDir,
                                        requestedFileName = outName,
                                        options = opts,
                                        splitFat32 = splitFat,
                                        sanitizeForWebman = sanitize,
                                        allowExtendedAscii = extAscii,
                                    )
                                },
                                onPickTreeFile = { requestPicker(IsoPickerRequest.CREATE_TREE_ADD_FILE) },
                                onPickTreeFolder = { requestPicker(IsoPickerRequest.CREATE_TREE_ADD_FOLDER) },
                                onAddGeneratedLicToTree = controller::addGeneratedLicToTreeDraft,
                                onUpdateTreeItemPath = controller::updateTreeDraftPath,
                                onRemoveTreeItem = controller::removeTreeDraftItem,
                                onClearTreeItems = controller::clearTreeDraft,
                                onBuildFromTree = { outName, splitFat, volId ->
                                    controller.buildIsoFromTreeDraft(outName, splitFat, volId)
                                },
                                onPickIrdRebuildFolder = { requestPicker(IsoPickerRequest.CREATE_IRD_SOURCE_FOLDER) },
                                onPickIrdFile = { requestPicker(IsoPickerRequest.CREATE_IRD_FILE) },
                                onRebuildWithIrd = controller::rebuildIsoWithIrdAction,
                                onPickGenIrdIso = { requestPicker(IsoPickerRequest.CREATE_GEN_IRD_ISO) },
                                onGenerateIrd = controller::generateIrdFromIsoAction,
                                onPickBatchFolder = { requestPicker(IsoPickerRequest.CREATE_BATCH_FOLDER) },
                                onRemoveBatchFolder = controller::removeBatchFolder,
                                onClearBatchFolders = controller::clearBatchFolders,
                                onRunBatchBuild = controller::runBatchBuildIsos,
                                onInspectOutputFile = { file -> controller.openLocalIso(file) },
                                onShareOutputFile = controller::shareIsoOrPkgFile,
                                contentBottomPadding = bottomContentPadding,
                            )

                            IsoToolsTab.CONVERT -> IsoConvertTabScreen(
                                showToolList = convertShowToolList,
                                activeTool = session.activeConvertTool,
                                session = session,
                                keyVaultStatus = keyVaultStatus,
                                onSelectTool = { tool ->
                                    convertShowToolList = false
                                    controller.openConvertTool(tool)
                                },
                                onBackToToolList = { convertShowToolList = true },
                                onOpenKeysSettings = onOpenKeysSettings,
                                onPickCryptoLocalIso = { requestPicker(IsoPickerRequest.CRYPTO_LOCAL_ISO) },
                                onPickCryptoSafIso = { requestPicker(IsoPickerRequest.CRYPTO_SAF_ISO, preferSystemPicker = true) },
                                onCryptoKeyHexChange = controller::setCryptoKeyHex,
                                onPickCryptoKeyLocal = { requestPicker(IsoPickerRequest.CRYPTO_KEY_LOCAL) },
                                onPickCryptoKeySaf = { requestPicker(IsoPickerRequest.CRYPTO_KEY_SAF, preferSystemPicker = true) },
                                onPickCryptoSafOutTree = { requestPicker(IsoPickerRequest.CRYPTO_SAF_OUT_TREE, preferSystemPicker = true) },
                                onClearCryptoSafOutTree = controller::clearCryptoSafOutputTree,
                                onRunTransformCrypto = controller::runTransformIsoEncryption,
                                onDetectHeader = { controller.detectThreeK3yHeader() },
                                onStripHeader = controller::stripThreeK3yWatermarkAction,
                                onPickStreamingSourceIso = { requestPicker(IsoPickerRequest.STREAMING_SOURCE_ISO) },
                                onPickStreamingInjectFile = { requestPicker(IsoPickerRequest.STREAMING_INJECT_FILE) },
                                onClearStreamingInjectFile = { controller.setStreamingInjectFile(null) },
                                onPickStreamingSafOutTree = { requestPicker(IsoPickerRequest.STREAMING_SAF_OUT_TREE, preferSystemPicker = true) },
                                onClearStreamingSafOutTree = controller::clearStreamingSafOutTree,
                                onRunStreamingPatch = { targetPath, removals ->
                                    controller.runStreamingPatchIso(targetPath, removals)
                                },
                                onRunShrinkRemoveUpdate = { controller.runShrinkRemoveUpdate() },
                                onRunInjectOrExportLic = { titleId, standalone ->
                                    controller.runInjectOrExportLicDat(titleId, standalone)
                                },
                                onRunPatchMinFirmware = controller::runPatchMinFirmwareIso,
                                onPickGamePatcherFolder = { requestPicker(IsoPickerRequest.GAME_PATCHER_FOLDER) },
                                onRunGamePatcher = controller::runFolderGamePatcher,
                                onPickRenameSourceIso = { requestPicker(IsoPickerRequest.RENAME_SOURCE_ISO) },
                                previewWebmanRename = controller::previewWebmanRename,
                                onApplyWebmanRename = controller::applyWebmanRename,
                                onPickSidecarTargetImage = { requestPicker(IsoPickerRequest.SIDECAR_TARGET_IMAGE) },
                                onPickSidecarCandidateFile = { requestPicker(IsoPickerRequest.SIDECAR_CANDIDATE_FILE) },
                                onPairSidecar = controller::pairSelectedSidecar,
                                onPickClassicSourceFile = { requestPicker(IsoPickerRequest.CLASSIC_CONVERT_SOURCE) },
                                onPickClassicSecondFile = { requestPicker(IsoPickerRequest.CLASSIC_CONVERT_SECOND) },
                                onClearClassicSecondFile = { controller.setClassicConvertSecondFile(null) },
                                onRunBinCueToIso = controller::runConvertBinCueToIso,
                                onRunMergeMultiTrackBinCue = controller::runMergeMultiTrackBinCue,
                                onRunCsoConversion = controller::runCsoConversion,
                                onRunChdConversion = controller::runChdConversion,
                                onRunApplyPpf = controller::runApplyPpfPatch,
                                onRunLegacyConversion = controller::runLegacyDiscConversion,
                                onPickM3uFile = { requestPicker(IsoPickerRequest.CLASSIC_LOAD_M3U) },
                                onAddM3uDiscEntry = controller::addM3uDiscEntry,
                                onRemoveM3uDiscEntry = controller::removeM3uDiscEntry,
                                onClearM3uEntries = controller::clearM3uEntries,
                                onSaveM3uPlaylist = controller::saveM3uPlaylist,
                                onPickContainerFile = { isMself ->
                                    requestPicker(
                                        if (isMself) IsoPickerRequest.CONTAINER_SOURCE_MSELF
                                        else IsoPickerRequest.CONTAINER_SOURCE_PSARC,
                                    )
                                },
                                onToggleContainerEntryPath = controller::toggleContainerEntryPath,
                                onClearContainerSelection = controller::clearContainerSelection,
                                onExtractContainer = controller::extractGameContainer,
                                onPickContainerPackDir = { requestPicker(IsoPickerRequest.CONTAINER_PACK_DIR) },
                                onPickContainerManifestFile = { requestPicker(IsoPickerRequest.CONTAINER_MANIFEST_JSON) },
                                onClearContainerManifestFile = { controller.setContainerManifestFile(null) },
                                onPackContainer = controller::packGameContainer,
                                onPickClassic2Source = { requestPicker(IsoPickerRequest.CLASSIC2_SOURCE) },
                                onPickClassic2Config = { requestPicker(IsoPickerRequest.CLASSIC2_CONFIG) },
                                onClearClassic2Config = { controller.setClassic2ConfigFile(null) },
                                onPickClassic2Icon = { requestPicker(IsoPickerRequest.CLASSIC2_ICON) },
                                onPickClassic2Pic1 = { requestPicker(IsoPickerRequest.CLASSIC2_PIC1) },
                                onClassic2KeyHexChange = controller::setClassic2KeyHex,
                                onPickClassic2KeyFile = { requestPicker(IsoPickerRequest.CLASSIC2_KEY_FILE) },
                                onPickClassic2SafOutTree = { requestPicker(IsoPickerRequest.CLASSIC2_SAF_OUT_TREE, preferSystemPicker = true) },
                                onClearClassic2SafOutTree = controller::clearClassic2SafOutTree,
                                onRunClassic2EncTransform = controller::runClassic2EncTransform,
                                onRunBuildClassic2Pkg = controller::runBuildClassic2Pkg,
                                onPickDiscToPkgSourceIso = { requestPicker(IsoPickerRequest.DISC_TO_PKG_SOURCE_ISO) },
                                onPickDiscToPkgSourceFolder = { requestPicker(IsoPickerRequest.DISC_TO_PKG_SOURCE_FOLDER) },
                                onPickDiscToPkgUpdateFile = { requestPicker(IsoPickerRequest.DISC_TO_PKG_UPDATE_PKG) },
                                onPickDiscToPkgUpdateFolder = { requestPicker(IsoPickerRequest.DISC_TO_PKG_UPDATE_FOLDER) },
                                onClearDiscToPkgUpdate = { controller.setDiscToPkgUpdate(null) },
                                onResignDigitalEbootChange = controller::setResignDigitalEboot,
                                onRunConvertDiscToDigitalPkg = controller::runConvertDiscToDigitalPkg,
                                onInspectOutputFile = { file -> controller.openLocalIso(file) },
                                onShareOutputFile = controller::shareIsoOrPkgFile,
                                contentBottomPadding = bottomContentPadding,
                            )

                            IsoToolsTab.SPLIT -> IsoSplitTabScreen(
                                session = session,
                                defaultOutputDir = controller.defaultSubdir(IsoToolsSubdir.FAT32).absolutePath,
                                onSelectMode = controller::setSplitMode,
                                onPickLocalFile = { requestPicker(IsoPickerRequest.SPLIT_LOCAL_FILE) },
                                onPickLocalOutputDir = { requestPicker(IsoPickerRequest.SPLIT_LOCAL_OUTPUT_DIR) },
                                onPickSafFile = { requestPicker(IsoPickerRequest.SPLIT_SAF_FILE, preferSystemPicker = true) },
                                onClearSafFile = controller::clearSplitSafSource,
                                onPickSafJoinTree = { requestPicker(IsoPickerRequest.SPLIT_SAF_JOIN_TREE, preferSystemPicker = true) },
                                onPickSafOutputTree = { requestPicker(IsoPickerRequest.SPLIT_SAF_OUTPUT_TREE, preferSystemPicker = true) },
                                onClearSafOutputTree = controller::clearSplitSafOutTree,
                                onExecuteSplitIso = controller::executeSplitIso,
                                onExecuteJoinIso = controller::executeJoinIso,
                                onExecuteBigFile666 = controller::executeBigFile666,
                                onValidateSequence = { controller.validateSelectedSequence() },
                                onSyncRenameSequence = controller::syncRenamePartSequence,
                                onInspectOutputFile = { file -> controller.openLocalIso(file) },
                                onShareOutputFile = controller::shareIsoOrPkgFile,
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
                            NavigationRail(
                                windowInsets = WindowInsets(0, 0, 0, 0),
                                modifier = Modifier.fillMaxHeight(),
                            ) {
                                Spacer(Modifier.weight(1f))
                                pillTabs.forEach { tab ->
                                    val selected = activeTabIndex == tab.ordinal
                                    val label = stringResource(tab.labelRes)
                                    NavigationRailItem(
                                        selected = selected,
                                        onClick = {
                                            if (tab == IsoToolsTab.CONVERT) convertShowToolList = true
                                            controller.selectTab(tab)
                                        },
                                        colors = NavigationRailItemDefaults.colors(
                                            indicatorColor = scheme.primaryContainer,
                                            selectedIconColor = scheme.onPrimaryContainer,
                                            selectedTextColor = scheme.primary,
                                            unselectedIconColor = scheme.onSurfaceVariant,
                                            unselectedTextColor = scheme.onSurfaceVariant,
                                        ),
                                        icon = {
                                            Icon(
                                                imageVector = if (selected) tab.selectedIcon else tab.unselectedIcon,
                                                contentDescription = null,
                                            )
                                        },
                                        label = { Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                                    )
                                }
                                Spacer(Modifier.weight(1f))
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
                                if (tab == IsoToolsTab.CONVERT) convertShowToolList = true
                                controller.selectTab(tab)
                            },
                            maxBarWidth = 440.dp,
                            modifier = Modifier.align(Alignment.BottomCenter),
                        )
                    }
                }
            }
        }
    }

    // ------------------------------------------------------------------ Sheets modais

    if (session.showDiffSheet) {
        IsoDiffSheet(
            firstFile = session.diffFirstFile,
            secondFile = session.diffSecondFile,
            isComparing = session.isComparingDiff,
            report = session.diffReport,
            onPickFirstIso = { requestPicker(IsoPickerRequest.DIFF_FIRST_ISO) },
            onPickSecondIso = { requestPicker(IsoPickerRequest.DIFF_SECOND_ISO) },
            onRunCompare = { controller.runIsoDiff() },
            onDismiss = controller::closeDiffSheet,
        )
    }

    if (session.showFtpUploadSheet) {
        IsoFtpUploadSheet(
            targetFile = session.ftpTargetFile,
            platformHint = inspectionState?.inspection?.isoPlatformHint ?: IsoPlatformHint.NATIVE,
            consoleState = consoleState,
            isUploading = session.isUploadingFtp,
            lastResult = session.lastFtpResult,
            onConnectConsole = onOpenConsoleConnect,
            onUpload = { folder, includeSidecars, port, user, pass ->
                controller.uploadIsoViaFtp(folder, includeSidecars, port, user, pass)
            },
            onDismiss = controller::closeFtpUploadSheet,
        )
    }

    if (session.showClassicInspectorSheet) {
        ClassicDiscInspectorSheet(
            file = session.classicInspectorFile,
            selectedKind = session.classicInspectorKind,
            isInspecting = session.isInspectingClassic,
            report = session.classicReport,
            onPickClassicFile = { requestPicker(IsoPickerRequest.CLASSIC_INSPECTOR_FILE) },
            onSelectKind = { kind ->
                val f = session.classicInspectorFile
                if (f != null) controller.openClassicInspector(f, kind)
            },
            onComputeCueHashes = controller::computeCueTrackHashes,
            onDismiss = controller::closeClassicInspectorSheet,
        )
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
                handleLocalFileSelected(pickerReq, file)
            },
            onSelectFolder = { dir ->
                activePickerName = null
                handleLocalFolderSelected(pickerReq, dir)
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
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun IsoToolsActiveTaskBanner(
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
