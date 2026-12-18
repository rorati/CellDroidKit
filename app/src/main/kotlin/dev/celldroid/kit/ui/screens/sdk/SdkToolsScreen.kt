package dev.celldroid.kit.ui.screens.sdk

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.Build
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ClearAll
import androidx.compose.material.icons.rounded.CreateNewFolder
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Save
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ButtonGroupDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ContainedLoadingIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.ToggleButtonDefaults
import androidx.compose.material3.TonalToggleButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.celldroid.core.net.LanLoaderClient
import dev.celldroid.core.net.LanLogEntry
import dev.celldroid.core.net.LanLogReceiver
import dev.celldroid.core.net.LanSendResult
import dev.celldroid.core.project.ContentIdGenerator
import dev.celldroid.core.self.BinaryInspection
import dev.celldroid.core.self.BinaryKind
import dev.celldroid.core.self.FselfExtractResult
import dev.celldroid.core.service.TaskProgress
import dev.celldroid.kit.R
import dev.celldroid.kit.data.HomebrewProjectRequest
import dev.celldroid.kit.model.ContentIdValidator
import dev.celldroid.kit.model.formatByteSize
import dev.celldroid.kit.ui.components.contentIdError
import dev.celldroid.kit.ui.components.labelRes
import dev.celldroid.kit.ui.theme.ExpressiveIconContainer
import dev.celldroid.kit.ui.theme.ExpressiveTabContent
import dev.celldroid.kit.ui.theme.ExpressiveWavyProgress
import dev.celldroid.kit.ui.theme.MdSpacing
import dev.celldroid.kit.ui.theme.PkgStudioMotion
import dev.celldroid.kit.ui.theme.rememberReducedMotion
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext

enum class SdkToolsTab(val labelRes: Int) {
    FSELF_PROJECT(R.string.sdk_tab_fself),
    BINARY_INSPECT(R.string.sdk_tab_binary),
    LAN_LOADER(R.string.sdk_tab_lan),
    LAN_LOGS(R.string.sdk_tab_logs),
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class, ExperimentalLayoutApi::class)
@Composable
fun SdkToolsScreen(
    initialTab: Int,
    defaultOutputDir: String,
    savedConsoleHost: String,
    savedLoaderPort: Int,
    savedLogPort: Int,
    fselfElfPath: String?,
    fselfResult: Pair<String, BinaryInspection>?,
    isBuildingFself: Boolean,
    projectDirPath: String?,
    projectExecPath: String?,
    projectIconPath: String?,
    isCreatingProject: Boolean,
    inspectedBinaryPath: String?,
    inspectedBinaryResult: BinaryInspection?,
    isInspectingBinary: Boolean,
    lanFilePath: String?,
    lanSendProgress: TaskProgress?,
    isSendingLan: Boolean,
    lanSendResult: LanSendResult?,
    lanLogsFlow: StateFlow<List<LanLogEntry>>,
    isLanLogRunningFlow: StateFlow<Boolean>,
    lanLogBoundPortFlow: StateFlow<Int>,
    lanLogErrorFlow: StateFlow<String?>,
    onBack: () -> Unit,
    onPickFselfElf: () -> Unit,
    onBuildFself: (elfFile: File, outputFile: File, npdrm: Boolean, contentId: String?) -> Unit,
    onPickProjectDir: () -> Unit,
    onPickProjectExec: () -> Unit,
    onPickProjectIcon: () -> Unit,
    onClearProjectIcon: () -> Unit,
    onCreateHomebrewProject: (HomebrewProjectRequest) -> Unit,
    onPickBinaryToInspect: () -> Unit,
    onInspectBinaryPath: (File) -> Unit,
    extractedElfResult: Pair<String, FselfExtractResult>? = null,
    isExtractingElf: Boolean = false,
    onPickFselfToExtract: () -> Unit = {},
    onPickFselfToExtractSaf: () -> Unit = {},
    onExtractFselfToElf: (File, File) -> Unit = { _, _ -> },
    onPickLanFile: () -> Unit,
    onSendOverLan: (host: String, port: Int, file: File, rawArgs: String, compress: Boolean) -> Unit,
    onCancelLanSend: () -> Unit,
    onStartLanLogs: (port: Int) -> Unit,
    onStopLanLogs: () -> Unit,
    onClearLanLogs: () -> Unit,
    onExportLanLogs: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var selectedTabIndex by rememberSaveable(initialTab) {
        mutableIntStateOf(initialTab.coerceIn(0, SdkToolsTab.entries.lastIndex))
    }
    val selectedTab = SdkToolsTab.entries[selectedTabIndex]
    val reducedMotion = rememberReducedMotion()
    val motionScheme = MaterialTheme.motionScheme

    Scaffold(
        modifier = modifier.fillMaxSize(),
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(stringResource(R.string.sdk_title))
                        AnimatedContent(
                            targetState = stringResource(selectedTab.labelRes),
                            transitionSpec = {
                                PkgStudioMotion.stateSwapTransform(reducedMotion, motionScheme)
                            },
                            label = "sdkToolsSubtitle",
                        ) { subtitle ->
                            Text(
                                text = subtitle,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = stringResource(R.string.action_back))
                    }
                },
            )
        },
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = MdSpacing.md, vertical = MdSpacing.xs),
                horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
            ) {
                SdkToolsTab.entries.forEachIndexed { idx, tab ->
                    val shapes = when (idx) {
                        0 -> ButtonGroupDefaults.connectedLeadingButtonShapes()
                        SdkToolsTab.entries.lastIndex -> ButtonGroupDefaults.connectedTrailingButtonShapes()
                        else -> ButtonGroupDefaults.connectedMiddleButtonShapes()
                    }
                    TonalToggleButton(
                        checked = selectedTabIndex == idx,
                        onCheckedChange = { checked -> if (checked) selectedTabIndex = idx },
                        shapes = shapes,
                        colors = ToggleButtonDefaults.tonalToggleButtonColors(),
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = MdSpacing.minTouchTarget),
                    ) {
                        Text(stringResource(tab.labelRes), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }

            ExpressiveTabContent(
                selectedIndex = selectedTabIndex,
                modifier = Modifier.weight(1f),
                label = "sdkToolsTab",
            ) { tabIndex ->
                when (SdkToolsTab.entries[tabIndex]) {
                    SdkToolsTab.FSELF_PROJECT -> FselfAndHomebrewTab(
                        defaultOutputDir = defaultOutputDir,
                        fselfElfPath = fselfElfPath,
                        fselfResult = fselfResult,
                        isBuildingFself = isBuildingFself,
                        projectDirPath = projectDirPath,
                        projectExecPath = projectExecPath,
                        projectIconPath = projectIconPath,
                        isCreatingProject = isCreatingProject,
                        onPickFselfElf = onPickFselfElf,
                        onBuildFself = onBuildFself,
                        onPickProjectDir = onPickProjectDir,
                        onPickProjectExec = onPickProjectExec,
                        onPickProjectIcon = onPickProjectIcon,
                        onClearProjectIcon = onClearProjectIcon,
                        onCreateHomebrewProject = onCreateHomebrewProject,
                    )

                    SdkToolsTab.BINARY_INSPECT -> BinaryInspectorTab(
                        defaultOutputDir = defaultOutputDir,
                        inspectedBinaryPath = inspectedBinaryPath,
                        inspectedBinaryResult = inspectedBinaryResult,
                        isInspectingBinary = isInspectingBinary,
                        extractedElfResult = extractedElfResult,
                        isExtractingElf = isExtractingElf,
                        onPickBinary = onPickBinaryToInspect,
                        onInspectPath = onInspectBinaryPath,
                        onPickFselfToExtract = onPickFselfToExtract,
                        onPickFselfToExtractSaf = onPickFselfToExtractSaf,
                        onExtractFselfToElf = onExtractFselfToElf,
                    )

                    SdkToolsTab.LAN_LOADER -> LanLoaderTab(
                        savedConsoleHost = savedConsoleHost,
                        savedLoaderPort = savedLoaderPort,
                        lanFilePath = lanFilePath,
                        lanSendProgress = lanSendProgress,
                        isSendingLan = isSendingLan,
                        lanSendResult = lanSendResult,
                        reducedMotion = reducedMotion,
                        onPickLanFile = onPickLanFile,
                        onSendOverLan = onSendOverLan,
                        onCancelLanSend = onCancelLanSend,
                    )

                    SdkToolsTab.LAN_LOGS -> LanLogsTab(
                        savedLogPort = savedLogPort,
                        lanLogsFlow = lanLogsFlow,
                        isLanLogRunningFlow = isLanLogRunningFlow,
                        lanLogBoundPortFlow = lanLogBoundPortFlow,
                        lanLogErrorFlow = lanLogErrorFlow,
                        onStartLanLogs = onStartLanLogs,
                        onStopLanLogs = onStopLanLogs,
                        onClearLanLogs = onClearLanLogs,
                        onExportLanLogs = onExportLanLogs,
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class, ExperimentalLayoutApi::class)
@Composable
private fun FselfAndHomebrewTab(
    defaultOutputDir: String,
    fselfElfPath: String?,
    fselfResult: Pair<String, BinaryInspection>?,
    isBuildingFself: Boolean,
    projectDirPath: String?,
    projectExecPath: String?,
    projectIconPath: String?,
    isCreatingProject: Boolean,
    onPickFselfElf: () -> Unit,
    onBuildFself: (elfFile: File, outputFile: File, npdrm: Boolean, contentId: String?) -> Unit,
    onPickProjectDir: () -> Unit,
    onPickProjectExec: () -> Unit,
    onPickProjectIcon: () -> Unit,
    onClearProjectIcon: () -> Unit,
    onCreateHomebrewProject: (HomebrewProjectRequest) -> Unit,
) {
    var outFileName by rememberSaveable { mutableStateOf("EBOOT.BIN") }
    var useNpdrm by rememberSaveable { mutableStateOf(true) }
    var fselfContentId by rememberSaveable { mutableStateOf("") }

    var projTitle by rememberSaveable { mutableStateOf("") }
    var projTitleId by rememberSaveable { mutableStateOf("HB0000001") }
    var projAppVer by rememberSaveable { mutableStateOf("01.00") }
    var projCategory by rememberSaveable { mutableStateOf("HG") }
    var projNpdrm by rememberSaveable { mutableStateOf(true) }
    var projFinalized by rememberSaveable { mutableStateOf(false) }

    val fselfCidError = remember(fselfContentId, useNpdrm) {
        val trimmed = fselfContentId.trim()
        if (!useNpdrm || trimmed.isEmpty()) null else ContentIdValidator.validateContentId(trimmed).errorMessage
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(MdSpacing.md),
        verticalArrangement = Arrangement.spacedBy(MdSpacing.md),
    ) {
        item {
            Card(
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                ),
            ) {
                Column(
                    modifier = Modifier.padding(MdSpacing.md),
                    verticalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                ) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        ExpressiveIconContainer(icon = Icons.Rounded.Build, containerSize = 40.dp, iconSize = 20.dp)
                        Column(Modifier.weight(1f)) {
                            Text(stringResource(R.string.sdk_convert), style = MaterialTheme.typography.titleMedium)
                            Text(
                                stringResource(R.string.sdk_convert_hint),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }

                    OutlinedButton(
                        onClick = onPickFselfElf,
                        shapes = ButtonDefaults.shapes(),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Icon(Icons.Rounded.FolderOpen, contentDescription = null)
                        Text(
                            text = if (fselfElfPath != null) stringResource(R.string.sdk_elf, File(fselfElfPath).name) else stringResource(R.string.pick_elf),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }

                    OutlinedTextField(
                        value = outFileName,
                        onValueChange = { outFileName = it },
                        label = { Text(stringResource(R.string.sdk_name)) },
                        supportingText = { Text(stringResource(R.string.saved_at, defaultOutputDir)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(stringResource(R.string.sdk_header), style = MaterialTheme.typography.bodyMedium)
                            Text(
                                stringResource(R.string.sdk_header_hint),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Switch(checked = useNpdrm, onCheckedChange = { useNpdrm = it })
                    }

                    if (useNpdrm) {
                        OutlinedTextField(
                            value = fselfContentId,
                            onValueChange = { fselfContentId = it.uppercase() },
                            label = { Text(stringResource(R.string.sdk_content_id)) },
                            placeholder = { Text(stringResource(R.string.sdk_example)) },
                            isError = fselfCidError != null,
                            supportingText = { fselfCidError?.let { Text(contentIdError(fselfContentId)) } },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }

                    Button(
                        onClick = {
                            val elf = File(fselfElfPath ?: return@Button)
                            val cleanName = outFileName.trim().ifEmpty { "EBOOT.BIN" }
                            val dest = File(defaultOutputDir, cleanName)
                            onBuildFself(elf, dest, useNpdrm, fselfContentId.trim().ifEmpty { null })
                        },
                        enabled = !isBuildingFself && fselfElfPath != null && fselfCidError == null,
                        shapes = ButtonDefaults.shapes(),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        if (isBuildingFself) {
                            ContainedLoadingIndicator(modifier = Modifier.size(20.dp))
                            Spacer(Modifier.size(MdSpacing.sm))
                        }
                        Text(stringResource(R.string.sdk_fself))
                    }
                }
            }
        }

        if (fselfResult != null) {
            item {
                BinaryInspectionContent(
                    inspection = fselfResult.second,
                    fileLabel = stringResource(R.string.sdk_created, fselfResult.first),
                )
            }
        }

        item {
            Card(
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainer,
                ),
            ) {
                Column(
                    modifier = Modifier.padding(MdSpacing.md),
                    verticalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                ) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        ExpressiveIconContainer(icon = Icons.Rounded.CreateNewFolder, containerSize = 40.dp, iconSize = 20.dp)
                        Column(Modifier.weight(1f)) {
                            Text(stringResource(R.string.sdk_wizard), style = MaterialTheme.typography.titleMedium)
                            Text(
                                stringResource(R.string.sdk_wizard_hint),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }

                    OutlinedTextField(
                        value = projTitle,
                        onValueChange = { projTitle = it },
                        label = { Text(stringResource(R.string.sdk_app_title)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )

                    Row(horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm)) {
                        OutlinedTextField(
                            value = projTitleId,
                            onValueChange = { projTitleId = it.uppercase().take(9) },
                            label = { Text(stringResource(R.string.sfo_title_id)) },
                            singleLine = true,
                            modifier = Modifier.weight(1.4f),
                        )
                        OutlinedTextField(
                            value = projAppVer,
                            onValueChange = { projAppVer = it.take(5) },
                            label = { Text(stringResource(R.string.sdk_version)) },
                            singleLine = true,
                            modifier = Modifier.weight(1f),
                        )
                    }

                    Text(stringResource(R.string.sdk_category), style = MaterialTheme.typography.labelLarge)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs)) {
                        listOf("HG" to stringResource(R.string.sdk_hdd), "AP" to stringResource(R.string.sdk_app), "HM" to stringResource(R.string.sdk_home)).forEach { (code, label) ->
                            FilterChip(
                                selected = projCategory == code,
                                onClick = { projCategory = code },
                                label = { Text(label) },
                            )
                        }
                    }

                    OutlinedButton(
                        onClick = onPickProjectExec,
                        shapes = ButtonDefaults.shapes(),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Icon(Icons.Rounded.Terminal, contentDescription = null)
                        Text(
                            text = if (projectExecPath != null) stringResource(R.string.sdk_executable, File(projectExecPath).name) else stringResource(R.string.sdk_pick_exec),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        OutlinedButton(
                            onClick = onPickProjectIcon,
                            shapes = ButtonDefaults.shapes(),
                            modifier = Modifier.weight(1f),
                        ) {
                            Icon(Icons.Rounded.Image, contentDescription = null)
                            Text(
                                text = if (projectIconPath != null) " ${File(projectIconPath).name}" else stringResource(R.string.sdk_optional_icon),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        if (projectIconPath != null) {
                            TextButton(onClick = onClearProjectIcon) { Text(stringResource(R.string.action_clear)) }
                        }
                    }

                    OutlinedButton(
                        onClick = onPickProjectDir,
                        shapes = ButtonDefaults.shapes(),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Icon(Icons.Rounded.FolderOpen, contentDescription = null)
                        Text(
                            text = projectDirPath?.let { stringResource(R.string.sdk_folder, it) } ?: stringResource(R.string.sdk_auto_folder, defaultOutputDir),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            stringResource(R.string.sdk_npdrm),
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.weight(1f),
                        )
                        Switch(checked = projNpdrm, onCheckedChange = { projNpdrm = it })
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            stringResource(R.string.sdk_finalized),
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.weight(1f),
                        )
                        Switch(checked = projFinalized, onCheckedChange = { projFinalized = it })
                    }

                    val resolvedTitleId = remember(projTitleId) { ContentIdGenerator.sanitizeTitleId(projTitleId) }
                    val previewDir = remember(projectDirPath, defaultOutputDir, resolvedTitleId) {
                        projectDirPath?.let(::File) ?: File(defaultOutputDir, "${resolvedTitleId}_homebrew")
                    }
                    Button(
                        onClick = {
                            val execFile = File(projectExecPath ?: return@Button)
                            onCreateHomebrewProject(
                                HomebrewProjectRequest(
                                    projectDir = previewDir,
                                    title = projTitle,
                                    titleId = projTitleId,
                                    appVer = projAppVer,
                                    category = projCategory,
                                    executableFile = execFile,
                                    icon0File = projectIconPath?.let(::File),
                                    npdrmFself = projNpdrm,
                                    finalizedPackage = projFinalized,
                                ),
                            )
                        },
                        enabled = !isCreatingProject && projTitle.isNotBlank() && projectExecPath != null,
                        shapes = ButtonDefaults.shapes(),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        if (isCreatingProject) {
                            ContainedLoadingIndicator(modifier = Modifier.size(20.dp))
                            Spacer(Modifier.size(MdSpacing.sm))
                        }
                        Text(stringResource(R.string.sdk_create))
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun BinaryInspectorTab(
    defaultOutputDir: String,
    inspectedBinaryPath: String?,
    inspectedBinaryResult: BinaryInspection?,
    isInspectingBinary: Boolean,
    extractedElfResult: Pair<String, FselfExtractResult>?,
    isExtractingElf: Boolean,
    onPickBinary: () -> Unit,
    onInspectPath: (File) -> Unit,
    onPickFselfToExtract: () -> Unit,
    onPickFselfToExtractSaf: () -> Unit,
    onExtractFselfToElf: (File, File) -> Unit,
) {
    var manualPath by rememberSaveable(inspectedBinaryPath) { mutableStateOf(inspectedBinaryPath.orEmpty()) }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(MdSpacing.md),
        verticalArrangement = Arrangement.spacedBy(MdSpacing.md),
    ) {
        item {
            Card(
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                ),
            ) {
                Column(
                    modifier = Modifier.padding(MdSpacing.md),
                    verticalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                ) {
                    Text(stringResource(R.string.sdk_inspector), style = MaterialTheme.typography.titleMedium)
                    Text(
                        stringResource(R.string.sdk_inspect_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    OutlinedTextField(
                        value = manualPath,
                        onValueChange = { manualPath = it },
                        label = { Text(stringResource(R.string.sdk_path)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm)) {
                        Button(
                            onClick = onPickBinary,
                            shapes = ButtonDefaults.shapes(),
                            modifier = Modifier.weight(1f),
                        ) {
                            Icon(Icons.Rounded.FolderOpen, contentDescription = null)
                            Text(stringResource(R.string.action_pick_file))
                        }
                        OutlinedButton(
                            onClick = { if (manualPath.isNotBlank()) onInspectPath(File(manualPath.trim())) },
                            enabled = manualPath.isNotBlank() && !isInspectingBinary,
                            shapes = ButtonDefaults.shapes(),
                            modifier = Modifier.weight(1f),
                        ) {
                            Text(stringResource(R.string.sdk_inspect))
                        }
                    }
                }
            }
        }

        item {
            Card(
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainer,
                ),
            ) {
                Column(
                    modifier = Modifier.padding(MdSpacing.md),
                    verticalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                ) {
                    Text(stringResource(R.string.sdk_extract), style = MaterialTheme.typography.titleMedium)
                    Text(
                        stringResource(R.string.sdk_extract_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm)) {
                        Button(
                            onClick = {
                                val src = File(manualPath.trim())
                                val outName = "${src.nameWithoutExtension.ifBlank { "EBOOT" }}.elf"
                                onExtractFselfToElf(src, File(defaultOutputDir, outName))
                            },
                            enabled = manualPath.isNotBlank() && !isExtractingElf,
                            shapes = ButtonDefaults.shapes(),
                            modifier = Modifier.weight(1f),
                        ) {
                            if (isExtractingElf) {
                                ContainedLoadingIndicator(modifier = Modifier.size(18.dp))
                                Spacer(Modifier.size(MdSpacing.xs))
                            }
                            Text(stringResource(R.string.sdk_extract_file))
                        }
                        OutlinedButton(
                            onClick = onPickFselfToExtract,
                            shapes = ButtonDefaults.shapes(),
                        ) {
                            Text(stringResource(R.string.sdk_local))
                        }
                        OutlinedButton(
                            onClick = onPickFselfToExtractSaf,
                            shapes = ButtonDefaults.shapes(),
                        ) {
                            Text(stringResource(R.string.sdk_saf))
                        }
                    }
                    if (extractedElfResult != null) {
                        val (outPath, res) = extractedElfResult
                        Text(
                            text = if (res.usedZlib) {
                                stringResource(R.string.sdk_zlib, formatByteSize(res.elfSize), res.decompressedSections, outPath)
                            } else {
                                stringResource(R.string.sdk_extracted, formatByteSize(res.elfSize), outPath)
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                }
            }
        }

        if (isInspectingBinary) {
            item {
                Card(Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier.padding(MdSpacing.lg),
                        horizontalArrangement = Arrangement.spacedBy(MdSpacing.md),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        ContainedLoadingIndicator(modifier = Modifier.size(36.dp))
                        Text(stringResource(R.string.sdk_reading), style = MaterialTheme.typography.bodyMedium)
                    }
                }
            }
        } else if (inspectedBinaryResult != null) {
            item {
                BinaryInspectionContent(
                    inspection = inspectedBinaryResult,
                    fileLabel = inspectedBinaryPath,
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun LanLoaderTab(
    savedConsoleHost: String,
    savedLoaderPort: Int,
    lanFilePath: String?,
    lanSendProgress: TaskProgress?,
    isSendingLan: Boolean,
    lanSendResult: LanSendResult?,
    reducedMotion: Boolean,
    onPickLanFile: () -> Unit,
    onSendOverLan: (host: String, port: Int, file: File, rawArgs: String, compress: Boolean) -> Unit,
    onCancelLanSend: () -> Unit,
) {
    var host by rememberSaveable { mutableStateOf(savedConsoleHost) }
    var portText by rememberSaveable { mutableStateOf(savedLoaderPort.toString()) }
    var rawArgs by rememberSaveable { mutableStateOf("") }
    var compress by rememberSaveable { mutableStateOf(true) }
    val motionScheme = MaterialTheme.motionScheme
    var retainedSendProgress by remember { mutableStateOf(lanSendProgress) }
    var retainedSendResult by remember { mutableStateOf(lanSendResult) }
    if (lanSendProgress != null) {
        retainedSendProgress = lanSendProgress
    }
    if (lanSendResult != null) {
        retainedSendResult = lanSendResult
    }

    LaunchedEffect(savedConsoleHost) {
        if (host.isBlank() && savedConsoleHost.isNotBlank()) host = savedConsoleHost
    }

    val parsedPort = portText.trim().toIntOrNull()
    val portValid = parsedPort != null && parsedPort in 1..65535
    val lanFileSize by produceState<Long?>(null, lanFilePath) {
        value = lanFilePath?.let { p ->
            withContext(Dispatchers.IO) { File(p).takeIf { it.isFile }?.length() }
        }
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(MdSpacing.md),
        verticalArrangement = Arrangement.spacedBy(MdSpacing.md),
    ) {
        item(key = "lan_loader_main") {
            Column(modifier = Modifier.fillMaxWidth()) {
                Card(
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                    ),
                ) {
                    Column(
                        modifier = Modifier.padding(MdSpacing.md),
                        verticalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                    ) {
                        Text(stringResource(R.string.sdk_lan_title), style = MaterialTheme.typography.titleMedium)
                    Text(
                        stringResource(R.string.sdk_lan_hint, LanLoaderClient.DEFAULT_PORT),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )

                    Row(horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm)) {
                        OutlinedTextField(
                            value = host,
                            onValueChange = { host = it },
                            label = { Text(stringResource(R.string.sdk_ip)) },
                            placeholder = { Text(stringResource(R.string.sdk_ip_sample)) },
                            singleLine = true,
                            modifier = Modifier.weight(2f),
                        )
                        OutlinedTextField(
                            value = portText,
                            onValueChange = { portText = it.filter(Char::isDigit).take(5) },
                            label = { Text(stringResource(R.string.sdk_tcp)) },
                            isError = portText.isNotEmpty() && !portValid,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            singleLine = true,
                            modifier = Modifier.weight(1f),
                        )
                    }

                    OutlinedButton(
                        onClick = onPickLanFile,
                        shapes = ButtonDefaults.shapes(),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Icon(Icons.Rounded.FolderOpen, contentDescription = null)
                        Text(
                            text = if (lanFilePath != null) {
                                val name = lanFilePath.substringAfterLast('/')
                                if (lanFileSize != null) " $name (${formatByteSize(lanFileSize!!)})" else " $name"
                            } else {
                                stringResource(R.string.sdk_pick_send)
                            },
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }

                    OutlinedTextField(
                        value = rawArgs,
                        onValueChange = { rawArgs = it },
                        label = { Text(stringResource(R.string.sdk_args)) },
                        placeholder = { Text(stringResource(R.string.sdk_example_args)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(stringResource(R.string.sdk_compress), style = MaterialTheme.typography.bodyMedium)
                            Text(
                                stringResource(R.string.sdk_compress_hint),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Switch(checked = compress, onCheckedChange = { compress = it })
                    }

                    Button(
                        onClick = {
                            val file = File(lanFilePath ?: return@Button)
                            onSendOverLan(host.trim(), parsedPort ?: LanLoaderClient.DEFAULT_PORT, file, rawArgs, compress)
                        },
                        enabled = !isSendingLan && host.isNotBlank() && portValid && lanFilePath != null,
                        shapes = ButtonDefaults.shapes(),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Icon(Icons.AutoMirrored.Rounded.Send, contentDescription = null)
                        Text(stringResource(R.string.sdk_send))
                    }
                }
            }

                AnimatedVisibility(
                    visible = isSendingLan,
                    enter = PkgStudioMotion.revealEnter(reducedMotion, motionScheme),
                    exit = PkgStudioMotion.revealExit(reducedMotion, motionScheme),
                ) {
                    val activeProgress = if (isSendingLan) lanSendProgress else retainedSendProgress
                    Column(modifier = Modifier.fillMaxWidth()) {
                        Spacer(Modifier.height(MdSpacing.md))
                        Card(
                            colors = CardDefaults.cardColors(
                                containerColor = MaterialTheme.colorScheme.tertiaryContainer,
                            ),
                        ) {
                            Column(
                                modifier = Modifier.padding(MdSpacing.md),
                                verticalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                            ) {
                                Text(stringResource(R.string.sdk_transfer), style = MaterialTheme.typography.titleSmall)
                                ExpressiveWavyProgress(
                                    progress = activeProgress?.fraction,
                                    modifier = Modifier.fillMaxWidth(),
                                )
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    val progressLabel = activeProgress?.let {
                                        stringResource(R.string.sdk_progress, (it.fraction * 100).toInt(), formatByteSize(it.bytesProcessed), formatByteSize(it.totalBytes))
                                    } ?: stringResource(R.string.sdk_connecting)
                                    Text(
                                        text = progressLabel,
                                        style = MaterialTheme.typography.labelMedium,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f),
                                    )
                                    OutlinedButton(onClick = onCancelLanSend, shapes = ButtonDefaults.shapes()) {
                                        Text(stringResource(R.string.action_cancel))
                                    }
                                }
                            }
                        }
                    }
                }

                AnimatedVisibility(
                    visible = lanSendResult != null,
                    enter = PkgStudioMotion.revealEnter(reducedMotion, motionScheme),
                    exit = PkgStudioMotion.revealExit(reducedMotion, motionScheme),
                ) {
                    val result = retainedSendResult
                    if (result != null) {
                        Column(modifier = Modifier.fillMaxWidth()) {
                            Spacer(Modifier.height(MdSpacing.md))
                            Card(
                                colors = CardDefaults.cardColors(
                                    containerColor = MaterialTheme.colorScheme.secondaryContainer,
                                ),
                            ) {
                                Column(
                                    modifier = Modifier.padding(MdSpacing.md),
                                    verticalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                                ) {
                                    Text(stringResource(R.string.sdk_sent, result.fileName), style = MaterialTheme.typography.titleSmall)
                                    val modeDesc = if (result.compressed) {
                                        stringResource(R.string.sdk_compressed, formatByteSize(result.originalBytes), formatByteSize(result.sentBytes))
                                    } else {
                                        stringResource(R.string.sdk_uncompressed, formatByteSize(result.sentBytes))
                                    }
                                    Text(
                                        "${result.host}:${result.port} · $modeDesc · ${result.elapsedMs} ms",
                                        style = MaterialTheme.typography.bodySmall,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun LanLogsTab(
    savedLogPort: Int,
    lanLogsFlow: StateFlow<List<LanLogEntry>>,
    isLanLogRunningFlow: StateFlow<Boolean>,
    lanLogBoundPortFlow: StateFlow<Int>,
    lanLogErrorFlow: StateFlow<String?>,
    onStartLanLogs: (port: Int) -> Unit,
    onStopLanLogs: () -> Unit,
    onClearLanLogs: () -> Unit,
    onExportLanLogs: () -> Unit,
) {
    val lanLogs by lanLogsFlow.collectAsStateWithLifecycle()
    val isLanLogRunning by isLanLogRunningFlow.collectAsStateWithLifecycle()
    val lanLogBoundPort by lanLogBoundPortFlow.collectAsStateWithLifecycle()
    val lanLogError by lanLogErrorFlow.collectAsStateWithLifecycle()
    var portText by rememberSaveable { mutableStateOf(savedLogPort.toString()) }
    var searchFilter by rememberSaveable { mutableStateOf("") }
    val timeFormatter = remember { DateTimeFormatter.ofPattern("HH:mm:ss", Locale.ROOT) }
    val zoneId = remember { ZoneId.systemDefault() }
    val filteredLogs = remember(lanLogs, searchFilter) {
        val q = searchFilter.trim()
        val matching = if (q.isEmpty()) lanLogs else lanLogs.filter {
            it.message.contains(q, ignoreCase = true) || it.sourceAddress.contains(q, ignoreCase = true)
        }
        matching.asReversed()
    }
    val parsedPort = portText.trim().toIntOrNull()
    val portValid = parsedPort != null && parsedPort in 1..65535

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(MdSpacing.md),
        verticalArrangement = Arrangement.spacedBy(MdSpacing.sm),
    ) {
        item {
            Card(
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                ),
            ) {
                Column(
                    modifier = Modifier.padding(MdSpacing.md),
                    verticalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(stringResource(R.string.sdk_udp), style = MaterialTheme.typography.titleMedium)
                            Text(
                                text = if (isLanLogRunning) stringResource(R.string.sdk_listen, lanLogBoundPort) else stringResource(R.string.sdk_inactive, LanLogReceiver.DEFAULT_PORT),
                                style = MaterialTheme.typography.bodySmall,
                                color = if (isLanLogRunning) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        AssistChip(onClick = {}, label = { Text(stringResource(R.string.sdk_lines, lanLogs.size)) })
                    }

                    Row(
                        horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        OutlinedTextField(
                            value = portText,
                            onValueChange = { portText = it.filter(Char::isDigit).take(5) },
                            label = { Text(stringResource(R.string.sdk_udp_port)) },
                            enabled = !isLanLogRunning,
                            isError = portText.isNotEmpty() && !portValid,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            singleLine = true,
                            modifier = Modifier.weight(1f),
                        )
                        Button(
                            onClick = {
                                if (isLanLogRunning) onStopLanLogs()
                                else onStartLanLogs(parsedPort ?: LanLogReceiver.DEFAULT_PORT)
                            },
                            enabled = isLanLogRunning || portValid,
                            shapes = ButtonDefaults.shapes(),
                            modifier = Modifier.weight(1.4f),
                        ) {
                            Icon(if (isLanLogRunning) Icons.Rounded.Stop else Icons.Rounded.PlayArrow, contentDescription = null)
                            Text(if (isLanLogRunning) stringResource(R.string.sdk_stop) else stringResource(R.string.sdk_start))
                        }
                    }

                    OutlinedTextField(
                        value = searchFilter,
                        onValueChange = { searchFilter = it },
                        label = { Text(stringResource(R.string.sdk_filter)) },
                        leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )

                    Row(horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm)) {
                        OutlinedButton(
                            onClick = onClearLanLogs,
                            enabled = lanLogs.isNotEmpty(),
                            shapes = ButtonDefaults.shapes(),
                            modifier = Modifier.weight(1f),
                        ) {
                            Icon(Icons.Rounded.ClearAll, contentDescription = null)
                            Text(stringResource(R.string.action_clear))
                        }
                        OutlinedButton(
                            onClick = onExportLanLogs,
                            enabled = lanLogs.isNotEmpty(),
                            shapes = ButtonDefaults.shapes(),
                            modifier = Modifier.weight(1f),
                        ) {
                            Icon(Icons.Rounded.Save, contentDescription = null)
                            Text(stringResource(R.string.sdk_export))
                        }
                    }

                    lanLogError?.let { err ->
                        Text(
                            text = err,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
            }
        }

        if (filteredLogs.isEmpty()) {
            item {
                Card(Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier.padding(MdSpacing.lg),
                        horizontalArrangement = Arrangement.spacedBy(MdSpacing.md),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(Icons.Rounded.Info, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(
                            text = if (isLanLogRunning) {
                                stringResource(R.string.sdk_waiting, lanLogBoundPort)
                            } else {
                                stringResource(R.string.sdk_udp_hint)
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        } else {
            items(
                items = filteredLogs,
                key = { it.id },
                contentType = { "lan_log" },
            ) { entry ->
                val formattedTime = remember(entry.id) {
                    Instant.ofEpochMilli(entry.timestampMs).atZone(zoneId).format(timeFormatter)
                }
                Card(
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.surfaceContainer,
                    ),
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = MdSpacing.md, vertical = MdSpacing.sm),
                    ) {
                        Text(
                            text = "$formattedTime · ${entry.sourceAddress}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                            fontFamily = FontFamily.Monospace,
                        )
                        Text(
                            text = entry.message,
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun BinaryInspectionContent(
    inspection: BinaryInspection,
    fileLabel: String? = null,
    modifier: Modifier = Modifier,
) {
    Card(
        modifier = modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        ),
    ) {
        Column(
            modifier = Modifier.padding(MdSpacing.md),
            verticalArrangement = Arrangement.spacedBy(MdSpacing.sm),
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                ExpressiveIconContainer(icon = Icons.Rounded.Memory, containerSize = 44.dp, iconSize = 22.dp)
                Column(Modifier.weight(1f)) {
                    Text(stringResource(inspection.kind.labelRes), style = MaterialTheme.typography.titleMedium)
                    if (!fileLabel.isNullOrBlank()) {
                        Text(
                            text = fileLabel,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }

            if (!inspection.isValidBinary) {
                Text(
                    text = stringResource(R.string.sdk_invalid),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
                return@Column
            }

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                verticalArrangement = Arrangement.spacedBy(MdSpacing.xs),
            ) {
                AssistChip(onClick = {}, label = { Text(inspection.elfMachineLabel) })
                AssistChip(onClick = {}, label = { Text(inspection.elfTypeLabel) })
                AssistChip(onClick = {}, label = { Text(formatByteSize(inspection.totalSize)) })
                if (inspection.isNpdrm) {
                    AssistChip(onClick = {}, label = { Text(stringResource(R.string.sdk_npdrm_label)) })
                }
                if (inspection.isTruncatedPrefix) {
                    AssistChip(onClick = {}, label = { Text(stringResource(R.string.sdk_header_constant)) })
                }
            }

            inspection.elfDigestHex?.let { digestHex ->
                val (icon, tint, statusText) = when (inspection.elfDigestVerified) {
                    true -> Triple(Icons.Rounded.CheckCircle, MaterialTheme.colorScheme.primary, stringResource(R.string.sdk_digest_ok))
                    false -> Triple(Icons.Rounded.ErrorOutline, MaterialTheme.colorScheme.error, stringResource(R.string.sdk_digest_failed))
                    null -> Triple(Icons.Rounded.WarningAmber, MaterialTheme.colorScheme.onSurfaceVariant, stringResource(R.string.sdk_digest_present))
                }
                Row(
                    horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(18.dp))
                    Text(statusText, style = MaterialTheme.typography.labelMedium, color = tint)
                }
                BinaryMetaRow(stringResource(R.string.sdk_block), digestHex, monospace = true)
            }

            HorizontalDivider()

            inspection.npdrmContentId?.let { BinaryMetaRow(stringResource(R.string.sdk_npdrm_id), it, monospace = true) }
            inspection.selfTypeLabel?.let { BinaryMetaRow(stringResource(R.string.sdk_self_type), it) }
            inspection.entryPoint?.let { BinaryMetaRow(stringResource(R.string.sdk_entry), "0x${it.toULong().toString(16)}", monospace = true) }
            inspection.flags?.let { BinaryMetaRow(stringResource(R.string.sdk_flags), "0x${it.toString(16).padStart(4, '0')}", monospace = true) }
            inspection.authId?.let { BinaryMetaRow(stringResource(R.string.sdk_auth), "0x${it.toULong().toString(16)}", monospace = true) }
            inspection.vendorId?.let { BinaryMetaRow(stringResource(R.string.sdk_vendor), "0x${it.toUInt().toString(16)}", monospace = true) }
            inspection.headerLength?.let { BinaryMetaRow(stringResource(R.string.sdk_header_size), "${formatByteSize(it)} ($it B)") }
            inspection.elfFileSize?.let { BinaryMetaRow(stringResource(R.string.sdk_elf_size), "${formatByteSize(it)} ($it B)") }
            BinaryMetaRow(stringResource(R.string.sdk_segments), stringResource(R.string.sdk_section_counts, inspection.programHeaderCount, inspection.sectionHeaderCount))

            if (inspection.sections.isNotEmpty()) {
                HorizontalDivider()
                Text(stringResource(R.string.sdk_sections, inspection.sections.size), style = MaterialTheme.typography.labelLarge)
                inspection.sections.take(8).forEach { sec ->
                    val attrs = buildList {
                        add(if (sec.compressed) stringResource(R.string.sdk_zlib_label) else stringResource(R.string.sdk_plain))
                        if (sec.encrypted) add(stringResource(R.string.sdk_encrypted))
                    }.joinToString(" · ")
                    BinaryMetaRow(
                        label = stringResource(R.string.sdk_section, sec.index),
                        value = stringResource(R.string.sdk_offset, sec.offset.toString(16), formatByteSize(sec.size), attrs),
                        monospace = true,
                    )
                }
                if (inspection.sections.size > 8) {
                    Text(
                        text = stringResource(R.string.sdk_more, inspection.sections.size - 8),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

@Composable
private fun BinaryMetaRow(
    label: String,
    value: String,
    monospace: Boolean = false,
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodySmall,
            fontFamily = if (monospace) FontFamily.Monospace else FontFamily.Default,
        )
    }
}
