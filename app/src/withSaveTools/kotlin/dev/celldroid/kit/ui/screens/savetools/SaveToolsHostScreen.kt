package dev.celldroid.kit.ui.screens.savetools

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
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
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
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
import androidx.compose.runtime.DisposableEffect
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
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.celldroid.kit.BuildConfig
import dev.celldroid.kit.R
import dev.celldroid.kit.console.ConsoleConnectionState
import dev.celldroid.kit.model.AppPreferences
import dev.celldroid.kit.model.ConsoleProfile
import dev.celldroid.kit.model.PkgTaskUi
import dev.celldroid.kit.storage.SafSourceOpener
import dev.celldroid.kit.storage.SaveToolsSubdir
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
import dev.celldroid.kit.ui.theme.ExpressiveWavyProgress
import dev.celldroid.kit.ui.theme.MdSpacing
import dev.celldroid.kit.ui.theme.PkgStudioMotion
import dev.celldroid.kit.ui.theme.rememberReducedMotion
import java.io.File
import java.util.Locale
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged

internal enum class SavePickerRequest(
    val mode: StoragePickerMode,
    val initialSubdir: SaveToolsSubdir? = null,
    val extensions: Set<String>? = null,
) {
    OPEN_LOCAL_FOLDER(StoragePickerMode.PICK_FOLDER, SaveToolsSubdir.EXPORTED),
    OPEN_LIBRARY_LOCAL_FOLDER(StoragePickerMode.PICK_FOLDER, SaveToolsSubdir.EXPORTED),
    OPEN_LOCAL_FILE(StoragePickerMode.PICK_FILE, SaveToolsSubdir.BACKUPS),
    OPEN_SAF_FOLDER(StoragePickerMode.PICK_FOLDER),
    OPEN_SAF_FILE(StoragePickerMode.PICK_FILE),
    OPEN_TEMPLATE_SFO(StoragePickerMode.PICK_SFO, SaveToolsSubdir.EXPORTED),
    OPEN_ELF_FOR_KEY(StoragePickerMode.PICK_FILE, SaveToolsSubdir.EXPORTED, setOf("elf", "bin")),
    OPEN_FUSE_ID_BIN(StoragePickerMode.PICK_FILE, SaveToolsSubdir.EXPORTED, setOf("bin")),
    BACKUP_PICK_FOLDER(StoragePickerMode.PICK_FOLDER, SaveToolsSubdir.EXPORTED),
    BACKUP_VERIFY_ZIP(StoragePickerMode.PICK_FILE, SaveToolsSubdir.BACKUPS, setOf("zip")),
    BACKUP_RESTORE_ZIP(StoragePickerMode.PICK_FILE, SaveToolsSubdir.BACKUPS, setOf("zip")),
    BACKUP_BULK_ZIP_FOLDER(StoragePickerMode.PICK_FOLDER, SaveToolsSubdir.EXPORTED),
    BACKUP_BULK_RESIGN_FOLDER(StoragePickerMode.PICK_FOLDER, SaveToolsSubdir.EXPORTED),
    BACKUP_EXPORT_USB_SAF(StoragePickerMode.PICK_OUTPUT_FOLDER),
    C1_OPEN_CARD(StoragePickerMode.PICK_FILE, SaveToolsSubdir.CARDS, setOf("mcr", "mcd", "mc", "srm", "gme", "vm1", "bin")),
    C1_INJECT_MCS(StoragePickerMode.PICK_FILE, SaveToolsSubdir.EXPORTED, setOf("mcs", "mcb")),
    C1_SINGLE_CONVERT(StoragePickerMode.PICK_FILE, SaveToolsSubdir.EXPORTED),
    C2_OPEN_CARD(StoragePickerMode.PICK_FILE, SaveToolsSubdir.CARDS, setOf("vm2", "mc2", "bin", "mcd")),
    C2_INJECT_PSU(StoragePickerMode.PICK_FILE, SaveToolsSubdir.EXPORTED, setOf("psu")),
    C2_SINGLE_OPEN(StoragePickerMode.PICK_FILE, SaveToolsSubdir.EXPORTED, setOf("psu", "max", "xps", "sps", "cbs", "npo")),
    CONT_EXTRACT_PSV_VMP(StoragePickerMode.PICK_FILE, SaveToolsSubdir.EXPORTED, setOf("psv", "vmp")),
    CONT_SIGN_MCS_TO_PSV(StoragePickerMode.PICK_FILE, SaveToolsSubdir.EXPORTED, setOf("mcs")),
    CONT_SIGN_PSU_TO_PSV(StoragePickerMode.PICK_FILE, SaveToolsSubdir.EXPORTED, setOf("psu")),
    CONT_SIGN_MCR_TO_VMP(StoragePickerMode.PICK_FILE, SaveToolsSubdir.CARDS, setOf("mcr", "vm1", "gme")),
    CONT_DECRYPT_VME(StoragePickerMode.PICK_FILE, SaveToolsSubdir.CARDS, setOf("vme")),
    CONT_ENCRYPT_VM2(StoragePickerMode.PICK_FILE, SaveToolsSubdir.CARDS, setOf("vm2", "mc2", "bin")),
    CONT_UPLOAD_VMC_FTP(StoragePickerMode.PICK_FILE, SaveToolsSubdir.CARDS, setOf("vm1", "vm2", "vme", "mcr", "mc2", "bin")),
    EDIT_REPLACE_ICON0(StoragePickerMode.PICK_IMAGE),
    EDIT_REPLACE_PIC1(StoragePickerMode.PICK_IMAGE),
    EDIT_REIMPORT_PAYLOAD(StoragePickerMode.PICK_FILE, SaveToolsSubdir.EXPORTED),
    EDIT_IMPORT_PATCH(StoragePickerMode.PICK_FILE, SaveToolsSubdir.PATCHES, setOf("savepatch", "bsdpatch", "txt")),
    HEX_PICK_FILE(StoragePickerMode.PICK_FILE, SaveToolsSubdir.EXPORTED),
    SCAN_PICK_FILE_A(StoragePickerMode.PICK_FILE, SaveToolsSubdir.EXPORTED),
    SCAN_PICK_FILE_B(StoragePickerMode.PICK_FILE, SaveToolsSubdir.EXPORTED),
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun SaveToolsHostScreen(
    controller: SaveToolsController,
    storageAccessManager: StorageAccessManager,
    preferences: AppPreferences,
    activeConsole: ConsoleProfile?,
    consoleState: ConsoleConnectionState,
    @Suppress("UNUSED_PARAMETER") wmanInstalled: Boolean,
    isWideScreen: Boolean,
    onOpenConsoleConnect: () -> Unit,
    onOpenPerformance: () -> Unit,
    onOpenKeysSettings: () -> Unit,
    onOpenTasksPanel: () -> Unit,
    onRequestDirectStorage: () -> Unit,
    onBack: () -> Unit,
    onShowSnackbar: (String) -> Unit,
    onLaunchIntent: (Intent) -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val reducedMotion = rememberReducedMotion()
    val motionScheme = MaterialTheme.motionScheme
    val scheme = MaterialTheme.colorScheme

    val session by controller.session.collectAsStateWithLifecycle()
    val vaultStatus by controller.vaultStatus.collectAsStateWithLifecycle()
    val recentSaves by controller.recentSavePaths.collectAsStateWithLifecycle()
    val activeTask by controller.activeTask.collectAsStateWithLifecycle()
    val activeMetrics by controller.activeTaskMetrics.collectAsStateWithLifecycle()

    var keysCtaPromptMessage by remember { mutableStateOf<String?>(null) }

    DisposableEffect(controller) {
        onDispose {
            controller.clearManualTitleKey()
        }
    }

    LaunchedEffect(controller) {
        controller.events.collect { event ->
            when (event) {
                is SaveToolsEvent.ShowSnackbar -> {
                    onShowSnackbar(event.message)
                    if (event.suggestOpenKeys) {
                        keysCtaPromptMessage = event.message
                    }
                }
                is SaveToolsEvent.LaunchIntent -> onLaunchIntent(event.intent)
            }
        }
    }

    var activePickerName by rememberSaveable { mutableStateOf<String?>(null) }
    var deferredPermissionReqName by rememberSaveable { mutableStateOf<String?>(null) }
    var pendingSystemPickerName by rememberSaveable { mutableStateOf<String?>(null) }

    val activePicker = activePickerName?.let { runCatching { SavePickerRequest.valueOf(it) }.getOrNull() }
    val deferredPermissionReq = deferredPermissionReqName?.let { runCatching { SavePickerRequest.valueOf(it) }.getOrNull() }

    fun handleLocalFileSelected(req: SavePickerRequest, file: File) {
        when (req) {
            SavePickerRequest.OPEN_LOCAL_FILE, SavePickerRequest.OPEN_SAF_FILE ->
                controller.openLocalSaveFile(file)
            SavePickerRequest.OPEN_TEMPLATE_SFO ->
                controller.extractOwnerProfileFromSfoFile(file)
            SavePickerRequest.OPEN_ELF_FOR_KEY ->
                controller.discoverSecureFileIdFromElf(file)
            SavePickerRequest.OPEN_FUSE_ID_BIN ->
                controller.importFuseIdBinToActiveProfile(file)
            SavePickerRequest.BACKUP_VERIFY_ZIP ->
                controller.verifyBackupZipFile(file)
            SavePickerRequest.BACKUP_RESTORE_ZIP ->
                controller.restoreBackupZipToFolder(file)
            SavePickerRequest.C1_OPEN_CARD ->
                controller.openClassic1Card(file)
            SavePickerRequest.C1_INJECT_MCS ->
                controller.injectClassic1SlotMcs(file)
            SavePickerRequest.C1_SINGLE_CONVERT ->
                controller.convertClassic1SingleSave(file)
            SavePickerRequest.C2_OPEN_CARD ->
                controller.openClassic2Card(file)
            SavePickerRequest.C2_INJECT_PSU ->
                controller.injectPsuIntoClassic2Card(file)
            SavePickerRequest.C2_SINGLE_OPEN ->
                controller.openClassic2SingleSave(file)
            SavePickerRequest.CONT_EXTRACT_PSV_VMP ->
                controller.extractPsvOrVmpPlain(file)
            SavePickerRequest.CONT_SIGN_MCS_TO_PSV ->
                controller.signMcsToPsv(file)
            SavePickerRequest.CONT_SIGN_PSU_TO_PSV ->
                controller.signPsuToPsv(file)
            SavePickerRequest.CONT_SIGN_MCR_TO_VMP ->
                controller.signMcrToVmp(file)
            SavePickerRequest.CONT_DECRYPT_VME ->
                controller.decryptVmeFileToVm2(file)
            SavePickerRequest.CONT_ENCRYPT_VM2 ->
                controller.encryptVm2FileToVme(file)
            SavePickerRequest.CONT_UPLOAD_VMC_FTP ->
                controller.uploadVmcToConsole(activeConsole, file)
            SavePickerRequest.EDIT_REPLACE_ICON0 ->
                controller.replaceSaveMediaImage(isPic1 = false, imageFile = file)
            SavePickerRequest.EDIT_REPLACE_PIC1 ->
                controller.replaceSaveMediaImage(isPic1 = true, imageFile = file)
            SavePickerRequest.EDIT_REIMPORT_PAYLOAD ->
                controller.reimportEditedInternalPayload(file)
            SavePickerRequest.EDIT_IMPORT_PATCH ->
                controller.importSavePatchFile(file)
            SavePickerRequest.HEX_PICK_FILE ->
                controller.openHexEditorSubScreen(file, initialOffset = 0L)
            SavePickerRequest.SCAN_PICK_FILE_A ->
                controller.setScannerFileA(file)
            SavePickerRequest.SCAN_PICK_FILE_B ->
                controller.setScannerFileB(file)
            else -> Unit
        }
    }

    fun handleLocalFolderSelected(req: SavePickerRequest, dir: File) {
        when (req) {
            SavePickerRequest.OPEN_LOCAL_FOLDER -> controller.openLocalSaveFolder(dir)
            SavePickerRequest.OPEN_LIBRARY_LOCAL_FOLDER -> controller.openSaveLibraryFolder(dir)
            SavePickerRequest.BACKUP_PICK_FOLDER -> controller.backupFolderToZip(dir)
            SavePickerRequest.BACKUP_BULK_ZIP_FOLDER -> controller.bulkBackupParentFolder(dir)
            SavePickerRequest.BACKUP_BULK_RESIGN_FOLDER -> controller.bulkResignParentFolder(dir)
            else -> Unit
        }
    }

    val openLibrarySafLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree(),
    ) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        storageAccessManager.persistTreePermission(uri)
        controller.openSaveLibrarySafTree(uri)
    }

    val openDocumentLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri: Uri? ->
        val req = pendingSystemPickerName?.let { runCatching { SavePickerRequest.valueOf(it) }.getOrNull() }
        pendingSystemPickerName = null
        if (uri == null || req == null) return@rememberLauncherForActivityResult
        storageAccessManager.tryPersistDocumentReadPermission(uri)
        val displayName = SafSourceOpener.queryDisplayName(context, uri)
        val resolvedFile = storageAccessManager.resolveFileFromUriOrNull(uri)
        val readableLocal = resolvedFile?.takeIf { it.isFile && it.canRead() }
        if (req == SavePickerRequest.OPEN_SAF_FILE || req == SavePickerRequest.OPEN_LOCAL_FILE) {
            if (readableLocal != null) controller.openLocalSaveFile(readableLocal)
            else controller.openSafDocument(uri, displayName)
        } else if (readableLocal != null) {
            handleLocalFileSelected(req, readableLocal)
        } else {
            val maxSafPickBytes = 96L * 1024L * 1024L
            var exceededLimit = false
            val staged = runCatching {
                val cleanName = displayName.substringAfterLast('/').substringAfterLast('\\')
                    .map { ch -> if (ch.isLetterOrDigit() || ch == '.' || ch == '_' || ch == '-') ch else '_' }
                    .joinToString("")
                    .take(80)
                    .ifBlank { "picked.bin" }
                val baseCache = SaveToolsController.canonicalAppDir(context.cacheDir)
                val out = File(baseCache, "savetools/pick_${System.currentTimeMillis()}_$cleanName")
                out.parentFile?.mkdirs()
                context.contentResolver.openInputStream(uri)?.use { input ->
                    out.outputStream().buffered().use { output ->
                        val buf = ByteArray(65_536)
                        var total = 0L
                        while (true) {
                            val r = input.read(buf)
                            if (r < 0) break
                            total += r
                            if (total > maxSafPickBytes) {
                                exceededLimit = true
                                error("SIZE_LIMIT_EXCEEDED")
                            }
                            output.write(buf, 0, r)
                        }
                    }
                }
                out.takeIf { it.isFile }
            }.getOrNull()
            if (staged != null) {
                handleLocalFileSelected(req, staged)
            } else if (exceededLimit) {
                onShowSnackbar(context.getString(R.string.save_err_size_limit))
            } else {
                onShowSnackbar(context.getString(R.string.saf_not_local))
            }
        }
    }

    val openTreeLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree(),
    ) { uri: Uri? ->
        val req = pendingSystemPickerName?.let { runCatching { SavePickerRequest.valueOf(it) }.getOrNull() }
        pendingSystemPickerName = null
        if (uri == null || req == null) return@rememberLauncherForActivityResult
        storageAccessManager.persistTreePermission(uri)
        val resolvedDir = storageAccessManager.resolveFileFromUriOrNull(uri)
        val readableLocalDir = resolvedDir?.takeIf { it.isDirectory && it.canRead() }
        when (req) {
            SavePickerRequest.OPEN_SAF_FOLDER -> controller.openSafTree(uri)
            SavePickerRequest.BACKUP_EXPORT_USB_SAF -> controller.exportOpenSaveToUsbSaf(uri)
            SavePickerRequest.OPEN_LIBRARY_LOCAL_FOLDER -> {
                if (readableLocalDir != null) controller.openSaveLibraryFolder(readableLocalDir)
                else controller.openSaveLibrarySafTree(uri)
            }
            SavePickerRequest.OPEN_LOCAL_FOLDER -> {
                if (readableLocalDir != null) controller.openLocalSaveFolder(readableLocalDir)
                else controller.openSafTree(uri)
            }
            else -> {
                if (readableLocalDir != null) {
                    handleLocalFolderSelected(req, readableLocalDir)
                } else {
                    onShowSnackbar(context.getString(R.string.saf_not_local))
                }
            }
        }
    }

    fun launchSystemPickerFor(request: SavePickerRequest) {
        pendingSystemPickerName = request.name
        if (request.mode.isFolderMode) {
            openTreeLauncher.launch(null)
        } else if (request == SavePickerRequest.EDIT_REPLACE_ICON0 || request == SavePickerRequest.EDIT_REPLACE_PIC1) {
            openDocumentLauncher.launch(arrayOf("image/*"))
        } else {
            openDocumentLauncher.launch(arrayOf("*/*"))
        }
    }

    fun requestPicker(request: SavePickerRequest, preferSystemPicker: Boolean = false) {
        if (preferSystemPicker) {
            launchSystemPickerFor(request)
        } else if (storageAccessManager.hasAllFilesAccess()) {
            activePickerName = request.name
        } else {
            deferredPermissionReqName = request.name
        }
    }

    val pagerState = rememberPagerState(initialPage = session.activeTab.ordinal) {
        SaveToolsTab.entries.size
    }
    var beyondViewportCount by remember { mutableIntStateOf(0) }
    LaunchedEffect(Unit) {
        delay(420L)
        beyondViewportCount = 1
    }
    var isProgrammaticScroll by remember { mutableStateOf(false) }
    val activeTabIndex by remember(pagerState) {
        derivedStateOf { pagerState.targetPage.coerceIn(0, SaveToolsTab.entries.lastIndex) }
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
                    controller.onPagerSettled(SaveToolsTab.entries[settled])
                }
            }
    }

    fun handleBackAction() {
        executeSaveToolsBackAction(
            hasKeysCtaDialog = keysCtaPromptMessage != null,
            hasPendingConfirmation = session.pendingConfirmation != null,
            hasActivePicker = activePicker != null,
            hasDeferredPermissionDialog = deferredPermissionReq != null,
            activeSubScreen = session.activeSubScreen,
            currentPage = pagerState.currentPage,
            hasOpenSave = session.openSave != null,
            isLibraryLoaded = session.library.isLoaded,
            onDismissKeysCtaDialog = { keysCtaPromptMessage = null },
            onDismissOverwriteConfirmation = controller::dismissOverwriteConfirmation,
            onDismissActivePicker = { activePickerName = null },
            onDismissDeferredPermissionDialog = { deferredPermissionReqName = null },
            onCloseSubScreen = controller::closeSubScreen,
            onSelectOpenTab = { controller.selectTab(SaveToolsTab.OPEN) },
            onCloseOpenSave = controller::closeOpenSave,
            onEndSessionAndLeave = {
                controller.endSession()
                onBack()
            },
        )
    }

    BackHandler(enabled = true, onBack = ::handleBackAction)

    val overlaysClear = session.pendingConfirmation == null &&
        activePicker == null &&
        deferredPermissionReq == null &&
        session.activeSubScreen == SaveSubScreen.NONE

    val pillTabs = remember(context.resources.configuration.locales) { SaveToolsTab.entries }
    val navBarBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    val bottomContentPadding = if (isWideScreen) 96.dp + navBarBottom else 160.dp + navBarBottom
    val consoleOnline = consoleState is ConsoleConnectionState.Connected

    Surface(
        modifier = modifier.fillMaxSize(),
        color = scheme.background,
        contentColor = scheme.onBackground,
    ) {
        Box(modifier = Modifier.fillMaxSize()) {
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
                                text = stringResource(R.string.save_tools_title),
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
                                contentDescription = stringResource(R.string.save_perf_cd),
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
                        SaveToolsActiveTaskBanner(
                            task = running,
                            onClick = onOpenTasksPanel,
                            onCancel = controller::cancelActiveTask,
                            modifier = Modifier.padding(horizontal = MdSpacing.md, vertical = 4.dp),
                        )
                    }
                }

                val pagerContent: @Composable (Modifier) -> Unit = { pagerModifier ->
                    HorizontalPager(
                        state = pagerState,
                        key = { SaveToolsTab.entries[it].id },
                        beyondViewportPageCount = beyondViewportCount,
                        pageSize = PageSize.Fill,
                        contentPadding = PaddingValues(0.dp),
                        pageSpacing = 0.dp,
                        userScrollEnabled = overlaysClear,
                        flingBehavior = PagerDefaults.flingBehavior(
                            state = pagerState,
                            snapAnimationSpec = PkgStudioMotion.pagerSnapSpec(),
                        ),
                        modifier = pagerModifier
                            .fillMaxSize()
                            .semantics { if (!overlaysClear) hideFromAccessibility() },
                    ) { page ->
                        when (SaveToolsTab.entries[page]) {
                            SaveToolsTab.OPEN -> SaveOpenTabScreen(
                                session = session,
                                vaultStatus = vaultStatus,
                                recentSaves = recentSaves,
                                activeConsole = activeConsole,
                                consoleOnline = consoleOnline,
                                onOpenFolder = { requestPicker(SavePickerRequest.OPEN_LOCAL_FOLDER) },
                                onOpenFile = { requestPicker(SavePickerRequest.OPEN_LOCAL_FILE) },
                                onOpenSafFolder = { requestPicker(SavePickerRequest.OPEN_SAF_FOLDER, preferSystemPicker = true) },
                                onOpenSafFile = { requestPicker(SavePickerRequest.OPEN_SAF_FILE, preferSystemPicker = true) },
                                onPickTemplateSfo = { requestPicker(SavePickerRequest.OPEN_TEMPLATE_SFO) },
                                onOpenRecent = controller::openRecentSavePath,
                                onRemoveRecent = controller::removeRecentSavePath,
                                onClearRecents = controller::clearRecentSaves,
                                onCloseSave = controller::closeOpenSave,
                                onOpenKeysSettings = onOpenKeysSettings,
                                onOpenConsoleConnect = onOpenConsoleConnect,
                                onExtractProfileFromOpenSfo = controller::extractOwnerProfileFromOpenSfo,
                                onOpenSfoEditor = controller::openSfoEditorSubScreen,
                                onManualTitleKeyChange = controller::setManualTitleKeyHex,
                                onVerifyPfd = controller::verifyOpenPfd,
                                onDecryptPfd = controller::decryptOpenPfdFiles,
                                onEncryptPfd = controller::encryptAndSignOpenPfd,
                                onUnlockCopyLock = controller::unlockOpenSaveCopyProtection,
                                onRebuildPfd = controller::rebuildOpenPfd,
                                onPickElfForKey = { requestPicker(SavePickerRequest.OPEN_ELF_FOR_KEY) },
                                onToggleResignUnlock = controller::setResignUnlockCopyLock,
                                onResignSave = controller::resignOpenSave,
                                onReRegionSave = controller::reRegionOpenSave,
                                onSelectPortableMode = controller::setPortableEncryptMode,
                                onDecryptPortable = controller::decryptOpenPortableSave,
                                onEncryptPortable = { controller.encryptOpenPortableSave() },
                                onRebindFuseId = controller::rebindOpenPortableFuseId,
                                onPickFuseIdBin = { requestPicker(SavePickerRequest.OPEN_FUSE_ID_BIN) },
                                onVerifyOpenZip = { f -> controller.verifyBackupZipFile(f) },
                                onRestoreOpenZip = { f -> controller.restoreBackupZipToFolder(f) },
                                onExtractOpenPsvVmp = { f -> controller.extractPsvOrVmpPlain(f) },
                                onDecryptOpenVme = { f -> controller.decryptVmeFileToVm2(f) },
                                onOpenEntryInHex = { f -> controller.openHexEditorSubScreen(f, 0L) },
                                onToggleXRegistryOptIn = controller::setRemoteXRegistryOptIn,
                                onLoadRemoteUsers = { controller.loadRemoteConsoleUsers(activeConsole) },
                                onSelectRemoteUser = { uid -> controller.selectRemoteUserAndLoadSaves(activeConsole, uid) },
                                onCaptureRemoteProfile = { controller.captureConsoleProfileOverNetwork(activeConsole) },
                                onDownloadAndOpenRemoteSave = { entry -> controller.downloadAndOpenRemoteSave(activeConsole, entry) },
                                onPickLibraryLocalFolder = { requestPicker(SavePickerRequest.OPEN_LIBRARY_LOCAL_FOLDER) },
                                onPickLibrarySafFolder = { openLibrarySafLauncher.launch(null) },
                                onRefreshLibrary = controller::refreshSaveLibrary,
                                onCancelLibraryScan = controller::cancelLibraryScan,
                                onClearLibrary = controller::clearSaveLibrary,
                                onLibrarySearchQueryChange = controller::setLibrarySearchQuery,
                                onSelectLibraryFilter = controller::setLibraryFilter,
                                onSelectLibrarySort = controller::setLibrarySort,
                                onToggleLibrarySelection = controller::toggleLibrarySelection,
                                onSelectVisibleLibraryItems = controller::selectVisibleLibraryItems,
                                onClearLibrarySelection = controller::clearLibrarySelection,
                                onOpenLibrarySave = controller::openLibrarySave,
                                loadLibraryThumbnail = controller::loadLibraryThumbnail,
                                onBatchResignSelected = controller::batchResignSelectedLibrarySaves,
                                onBatchUnlockSelected = controller::batchUnlockCopyLockSelectedLibrarySaves,
                                onBatchVerifySelected = controller::batchVerifyPfdSelectedLibrarySaves,
                                onBatchBackupSelected = controller::batchBackupZipSelectedLibrarySaves,
                                contentBottomPadding = bottomContentPadding,
                            )

                            SaveToolsTab.BACKUP -> SaveBackupTabScreen(
                                session = session,
                                vaultStatus = vaultStatus,
                                activeConsole = activeConsole,
                                consoleOnline = consoleOnline,
                                onOpenKeysSettings = onOpenKeysSettings,
                                onOpenConsoleConnect = onOpenConsoleConnect,
                                onDismissPendingTransactions = controller::dismissPendingTransactions,
                                onBackupOpenSave = controller::backupOpenSaveToZip,
                                onPickFolderToBackup = { requestPicker(SavePickerRequest.BACKUP_PICK_FOLDER) },
                                onPickZipToVerify = { requestPicker(SavePickerRequest.BACKUP_VERIFY_ZIP) },
                                onPickZipToRestore = { requestPicker(SavePickerRequest.BACKUP_RESTORE_ZIP) },
                                onExportAnonymousZip = controller::exportAnonymousSaveZip,
                                onRestoreAutoBackup = controller::restoreAutoBackupOneTap,
                                onPickBulkBackupFolder = { requestPicker(SavePickerRequest.BACKUP_BULK_ZIP_FOLDER) },
                                onPickBulkResignFolder = { requestPicker(SavePickerRequest.BACKUP_BULK_RESIGN_FOLDER) },
                                onExportUsbSaf = { requestPicker(SavePickerRequest.BACKUP_EXPORT_USB_SAF, preferSystemPicker = true) },
                                onLoadRemoteUsers = { controller.loadRemoteConsoleUsers(activeConsole) },
                                onSelectRemoteUser = { uid -> controller.selectRemoteUserAndLoadSaves(activeConsole, uid) },
                                onSelectRemoteCategory = controller::setSelectedRemoteCategory,
                                onFtpBulkBackupUser = { controller.ftpBulkBackupRemoteUser(activeConsole) },
                                onFtpRestoreOpenSave = { controller.ftpRestoreOpenSaveToConsole(activeConsole) },
                                contentBottomPadding = bottomContentPadding,
                            )

                            SaveToolsTab.CLASSICS -> SaveClassicsTabScreen(
                                session = session,
                                vaultStatus = vaultStatus,
                                activeConsole = activeConsole,
                                consoleOnline = consoleOnline,
                                onSelectMode = controller::setClassicsMode,
                                onOpenKeysSettings = onOpenKeysSettings,
                                onOpenConsoleConnect = onOpenConsoleConnect,
                                onPickClassic1Card = { requestPicker(SavePickerRequest.C1_OPEN_CARD) },
                                onCreateClassic1Card = controller::createClassic1Card,
                                onConvertClassic1McrGme = controller::convertOpenClassic1McrGme,
                                onPickMcsToInject = { requestPicker(SavePickerRequest.C1_INJECT_MCS) },
                                onExtractClassic1Slot = controller::extractClassic1SlotMcs,
                                onDeleteClassic1Slot = controller::deleteClassic1Slot,
                                onUndeleteClassic1Slot = controller::undeleteClassic1Slot,
                                onEditClassic1Header = controller::editClassic1SlotHeader,
                                onSelectClassic1SingleFormat = controller::setClassic1SingleTargetFormat,
                                onPickClassic1SingleToConvert = { requestPicker(SavePickerRequest.C1_SINGLE_CONVERT) },
                                onPickClassic2Card = { requestPicker(SavePickerRequest.C2_OPEN_CARD) },
                                onSetClassic2CreateParams = controller::setClassic2NewCardParams,
                                onCreateClassic2Card = { controller.createClassic2Card() },
                                onRunClassic2Fsck = controller::runClassic2Fsck,
                                onToggleClassic2Ecc = controller::toggleClassic2CardEcc,
                                onPickPsuToInject = { requestPicker(SavePickerRequest.C2_INJECT_PSU) },
                                onExtractClassic2Dir = controller::extractClassic2DirToPsu,
                                onDeleteClassic2Dir = controller::deleteClassic2Dir,
                                onPickClassic2Single = { requestPicker(SavePickerRequest.C2_SINGLE_OPEN) },
                                onConvertClassic2SingleTo = controller::convertClassic2SingleTo,
                                onPickPsvOrVmpToExtract = { requestPicker(SavePickerRequest.CONT_EXTRACT_PSV_VMP) },
                                onPickMcsToSignPsv = { requestPicker(SavePickerRequest.CONT_SIGN_MCS_TO_PSV) },
                                onPickPsuToSignPsv = { requestPicker(SavePickerRequest.CONT_SIGN_PSU_TO_PSV) },
                                onPickMcrToSignVmp = { requestPicker(SavePickerRequest.CONT_SIGN_MCR_TO_VMP) },
                                onPickVmeToDecrypt = { requestPicker(SavePickerRequest.CONT_DECRYPT_VME) },
                                onPickVm2ToEncrypt = { requestPicker(SavePickerRequest.CONT_ENCRYPT_VM2) },
                                onCreateBlankVme = controller::createBlankEncryptedVme,
                                onListRemoteVmcs = { controller.listRemoteConsoleVmcs(activeConsole) },
                                onDownloadRemoteVmc = { entry -> controller.downloadRemoteVmc(activeConsole, entry) },
                                onPickVmcToUpload = { requestPicker(SavePickerRequest.CONT_UPLOAD_VMC_FTP) },
                                contentBottomPadding = bottomContentPadding,
                            )

                            SaveToolsTab.EDIT -> SaveEditTabScreen(
                                session = session,
                                vaultStatus = vaultStatus,
                                onOpenKeysSettings = onOpenKeysSettings,
                                onOpenSfoEditor = controller::openSfoEditorSubScreen,
                                onOpenHexEditor = { controller.openHexEditorSubScreen(null, 0L) },
                                onOpenValueScanner = { controller.openValueScannerSubScreen(null) },
                                onToggleMediaAutoResize = controller::setMediaAutoResize,
                                onPickIcon0 = { requestPicker(SavePickerRequest.EDIT_REPLACE_ICON0) },
                                onPickPic1 = { requestPicker(SavePickerRequest.EDIT_REPLACE_PIC1) },
                                onSelectPayloadForExport = controller::selectPayloadForAdvancedExport,
                                onExportPayload = controller::exportInternalPayloadForExternalEdit,
                                onPickEditedPayload = { requestPicker(SavePickerRequest.EDIT_REIMPORT_PAYLOAD) },
                                onPickSavePatch = { requestPicker(SavePickerRequest.EDIT_IMPORT_PATCH) },
                                onToggleInjectHostVars = controller::setInjectPatchHostVars,
                                onTogglePatchEntry = controller::togglePatchEntrySelection,
                                onSelectPatchOption = controller::selectPatchOptionChoice,
                                onRunPatchDryRun = controller::runSavePatchDryRun,
                                onApplyPatch = controller::applyLoadedSavePatch,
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
                                        onClick = { controller.selectTab(tab) },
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
                                controller.selectTab(pillTabs[idx])
                            },
                            maxBarWidth = 440.dp,
                            modifier = Modifier.align(Alignment.BottomCenter),
                        )
                    }
                }
            }

            // Sub-telas opacas com transição Shared Axis Z (zero conflito de gesto com HorizontalPager)
            var retainedSubScreen by remember { mutableStateOf(SaveSubScreen.NONE) }
            if (session.activeSubScreen != SaveSubScreen.NONE) {
                retainedSubScreen = session.activeSubScreen
            }
            AnimatedVisibility(
                visible = session.activeSubScreen != SaveSubScreen.NONE,
                enter = PkgStudioMotion.sharedAxisZEnter(reducedMotion, motionScheme),
                exit = PkgStudioMotion.sharedAxisZPopExit(reducedMotion, motionScheme),
                modifier = Modifier.fillMaxSize(),
            ) {
                val blocker = remember { MutableInteractionSource() }
                Surface(
                    color = scheme.background,
                    contentColor = scheme.onBackground,
                    modifier = Modifier
                        .fillMaxSize()
                        .clickable(interactionSource = blocker, indication = null) {},
                ) {
                    when (retainedSubScreen) {
                        SaveSubScreen.SFO_EDITOR -> SaveSfoEditorScreen(
                            draft = session.sfoDraft,
                            onUpdateDraft = controller::updateSfoDraft,
                            onSave = controller::saveEditedSfo,
                            onBack = controller::closeSubScreen,
                            bottomPadding = 96.dp + navBarBottom,
                        )
                        SaveSubScreen.HEX_EDITOR -> SaveHexEditorScreen(
                            hexState = session.hexState,
                            onPickFile = { requestPicker(SavePickerRequest.HEX_PICK_FILE) },
                            onSelectOffset = controller::selectHexOffset,
                            onLoadWindowRow = controller::hexLoadWindowForRow,
                            onGotoHex = controller::hexGotoOffsetHex,
                            onFindPattern = controller::hexFindPattern,
                            onWriteBytesHex = controller::hexWriteBytesAt,
                            onUndo = controller::hexUndo,
                            onRedo = controller::hexRedo,
                            onExportSavePatch = controller::hexExportSelectionAsSavePatch,
                            onSaveCopy = controller::hexSaveToCopy,
                            onSaveInPlace = controller::hexSaveInPlace,
                            onBack = controller::closeSubScreen,
                            bottomPadding = 96.dp + navBarBottom,
                        )
                        SaveSubScreen.VALUE_SCANNER -> SaveValueScannerScreen(
                            scannerState = session.scannerState,
                            consoleOnline = consoleOnline,
                            onPickFileA = { requestPicker(SavePickerRequest.SCAN_PICK_FILE_A) },
                            onPickFileB = { requestPicker(SavePickerRequest.SCAN_PICK_FILE_B) },
                            onFtpCaptureA = { controller.captureRemoteSnapshotForScanner(activeConsole, isSnapshotB = false) },
                            onFtpCaptureB = { controller.captureRemoteSnapshotForScanner(activeConsole, isSnapshotB = true) },
                            onUpdateConfig = controller::updateScannerConfig,
                            onRunFirstScan = controller::runFirstValueScan,
                            onRunNextScan = controller::runNextValueScan,
                            onReset = controller::resetValueScanner,
                            onJumpToHex = controller::jumpFromScannerToHex,
                            onBack = controller::closeSubScreen,
                            bottomPadding = 96.dp + navBarBottom,
                        )
                        SaveSubScreen.NONE -> Unit
                    }
                }
            }
        }
    }

    // Seletor local de arquivos/pastas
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
            customExtensions = pickerReq.extensions,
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

    // Diálogo sob demanda de acesso direto ao armazenamento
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

    // Diálogo obrigatório de confirmação + auto-backup SHA-256 `.zip` antes de sobrescrever/restaurar
    val pendingConfirm = session.pendingConfirmation
    CellDroidAnimatedDialog(
        visible = pendingConfirm != null,
        onDismissRequest = controller::dismissOverwriteConfirmation,
        title = {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
            ) {
                Icon(Icons.Rounded.Warning, contentDescription = null, tint = scheme.primary)
                Text(stringResource(R.string.save_confirm_overwrite_title))
            }
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(MdSpacing.sm)) {
                Text(
                    text = stringResource(
                        R.string.save_confirm_overwrite_body,
                        pendingConfirm?.targetLabel.orEmpty(),
                        pendingConfirm?.operationLabel.orEmpty(),
                    ),
                    style = MaterialTheme.typography.bodyMedium,
                )
                if (pendingConfirm?.isRemoteFtp == true) {
                    Surface(
                        shape = RoundedCornerShape(MdSpacing.sm),
                        color = scheme.secondaryContainer,
                        contentColor = scheme.onSecondaryContainer,
                    ) {
                        Text(
                            text = stringResource(R.string.save_confirm_ftp_xmb_note),
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.padding(MdSpacing.sm),
                        )
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = controller::confirmPendingOverwrite,
                shapes = ButtonDefaults.shapes(),
            ) {
                Text(stringResource(R.string.save_confirm_proceed))
            }
        },
        dismissButton = {
            TextButton(
                onClick = controller::dismissOverwriteConfirmation,
                shapes = ButtonDefaults.shapes(),
            ) {
                Text(stringResource(R.string.action_cancel))
            }
        },
    )

    val missingKeysMsg = keysCtaPromptMessage
    CellDroidAnimatedDialog(
        visible = missingKeysMsg != null,
        onDismissRequest = { keysCtaPromptMessage = null },
        title = { Text(stringResource(R.string.save_keys_section_title)) },
        text = { Text(missingKeysMsg.orEmpty()) },
        confirmButton = {
            Button(
                onClick = {
                    keysCtaPromptMessage = null
                    onOpenKeysSettings()
                },
                shapes = ButtonDefaults.shapes(),
            ) {
                Text(stringResource(R.string.save_cta_open_keys))
            }
        },
        dismissButton = {
            TextButton(
                onClick = { keysCtaPromptMessage = null },
                shapes = ButtonDefaults.shapes(),
            ) {
                Text(stringResource(R.string.action_cancel))
            }
        },
    )
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun SaveToolsActiveTaskBanner(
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

internal fun executeSaveToolsBackAction(
    hasKeysCtaDialog: Boolean,
    hasPendingConfirmation: Boolean,
    hasActivePicker: Boolean,
    hasDeferredPermissionDialog: Boolean,
    activeSubScreen: SaveSubScreen,
    currentPage: Int,
    hasOpenSave: Boolean,
    isLibraryLoaded: Boolean,
    onDismissKeysCtaDialog: () -> Unit,
    onDismissOverwriteConfirmation: () -> Unit,
    onDismissActivePicker: () -> Unit,
    onDismissDeferredPermissionDialog: () -> Unit,
    onCloseSubScreen: () -> Unit,
    onSelectOpenTab: () -> Unit,
    onCloseOpenSave: () -> Unit,
    onEndSessionAndLeave: () -> Unit,
) {
    when {
        hasKeysCtaDialog -> onDismissKeysCtaDialog()
        hasPendingConfirmation -> onDismissOverwriteConfirmation()
        hasActivePicker -> onDismissActivePicker()
        hasDeferredPermissionDialog -> onDismissDeferredPermissionDialog()
        activeSubScreen != SaveSubScreen.NONE -> onCloseSubScreen()
        currentPage != 0 -> onSelectOpenTab()
        hasOpenSave && isLibraryLoaded -> onCloseOpenSave()
        else -> onEndSessionAndLeave()
    }
}
