package dev.celldroid.kit.ui.screens.sfo

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.FileOpen
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.SaveAlt
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ButtonGroupDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.ToggleButtonDefaults
import androidx.compose.material3.TonalToggleButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.celldroid.core.sfo.SfoCatalog
import dev.celldroid.core.sfo.SfoPresetKind
import dev.celldroid.core.sfo.SfoTemplateFactory
import dev.celldroid.kit.R
import dev.celldroid.kit.data.SfoEditorState
import dev.celldroid.kit.model.SfoFieldUi
import dev.celldroid.kit.model.SfoValueType
import dev.celldroid.kit.ui.components.labelRes
import dev.celldroid.kit.ui.components.safeSfoKey
import dev.celldroid.kit.ui.theme.ExpressiveIconContainer
import dev.celldroid.kit.ui.theme.MdSpacing
import dev.celldroid.kit.ui.theme.PkgStudioMotion
import dev.celldroid.kit.ui.theme.PkgStudioShapes
import dev.celldroid.kit.ui.theme.rememberReducedMotion
import java.io.File

private val GuidedCategoryChips = listOf(
    "HG" to R.string.category_hdd,
    "DG" to R.string.category_disc,
    "GD" to R.string.category_update,
    "2P" to R.string.category_classic_two,
    "1P" to R.string.category_classic_one,
    "PE" to R.string.engine_portable,
    "AT" to R.string.category_theme,
)

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class, ExperimentalLayoutApi::class)
@Composable
fun SfoEditorScreen(
    editorState: SfoEditorState?,
    backupEnabled: Boolean,
    savedNotice: String?,
    onBack: () -> Unit,
    onPickSfoFile: () -> Unit,
    onLoadSfoPath: (String) -> Unit,
    onImportSfoXml: () -> Unit,
    onExportSfoXml: (file: File, fields: List<SfoFieldUi>) -> Unit,
    onCreateFromPreset: (SfoPresetKind, String, String, String, String, String) -> Unit = { _, _, _, _, _, _ -> },
    onToggleBackup: (Boolean) -> Unit,
    onSaveSfo: (file: File, fields: List<SfoFieldUi>) -> Unit,
    onDismissNotice: () -> Unit,
    isSaving: Boolean = false,
    modifier: Modifier = Modifier,
) {
    var advancedMode by rememberSaveable { mutableStateOf(false) }
    var pathInput by rememberSaveable { mutableStateOf("") }
    var editableFields by rememberSaveable(editorState?.file?.absolutePath, stateSaver = SfoFieldsSaver) {
        mutableStateOf(emptyList())
    }
    var appliedSignature by rememberSaveable(editorState?.file?.absolutePath) { mutableStateOf("") }
    var newKey by rememberSaveable { mutableStateOf("") }
    var newVal by rememberSaveable { mutableStateOf("") }
    var newType by rememberSaveable { mutableStateOf(SfoValueType.UTF8) }
    var showPresetDialog by rememberSaveable { mutableStateOf(false) }
    var showOverflowMenu by remember { mutableStateOf(false) }
    var presetKind by rememberSaveable { mutableStateOf(SfoPresetKind.HOMEBREW_APP) }
    val defaultTitle = stringResource(R.string.sfo_default_title)
    var presetTitle by rememberSaveable { mutableStateOf(defaultTitle) }
    var presetTitleId by rememberSaveable { mutableStateOf("HOME00001") }
    var presetAppVer by rememberSaveable { mutableStateOf("01.00") }
    var presetVersion by rememberSaveable { mutableStateOf("01.00") }
    var presetSysVer by rememberSaveable { mutableStateOf(SfoTemplateFactory.DEFAULT_SYSTEM_VERSION) }
    val reducedMotion = rememberReducedMotion()
    val motionScheme = MaterialTheme.motionScheme
    var retainedEditorState by remember { mutableStateOf(editorState) }
    var retainedSavedNotice by remember { mutableStateOf(savedNotice) }
    if (editorState != null) {
        retainedEditorState = editorState
    }
    if (savedNotice != null) {
        retainedSavedNotice = savedNotice
    }

    LaunchedEffect(editorState) {
        if (editorState != null) {
            val sig = "${editorState.file.absolutePath}:${editorState.document.entries.hashCode()}"
            if (sig != appliedSignature) {
                pathInput = editorState.file.absolutePath
                editableFields = editorState.fields
                appliedSignature = sig
            }
        }
    }

    Scaffold(
        modifier = modifier.fillMaxSize(),
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        text = stringResource(R.string.sfo_title),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = stringResource(R.string.action_back))
                    }
                },
                actions = {
                    IconButton(onClick = onPickSfoFile) {
                        Icon(Icons.Rounded.FolderOpen, contentDescription = stringResource(R.string.sfo_open))
                    }
                    Box {
                        IconButton(onClick = { showOverflowMenu = true }) {
                            Icon(Icons.Rounded.MoreVert, contentDescription = stringResource(R.string.sfo_more_actions))
                        }
                        DropdownMenu(
                            expanded = showOverflowMenu,
                            onDismissRequest = { showOverflowMenu = false },
                        ) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.sfo_template)) },
                                leadingIcon = { Icon(Icons.Rounded.AutoAwesome, contentDescription = null) },
                                onClick = {
                                    showOverflowMenu = false
                                    showPresetDialog = true
                                },
                            )
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.sfo_import)) },
                                leadingIcon = { Icon(Icons.Rounded.FileOpen, contentDescription = null) },
                                onClick = {
                                    showOverflowMenu = false
                                    onImportSfoXml()
                                },
                            )
                            if (editorState != null) {
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.sfo_export)) },
                                    leadingIcon = { Icon(Icons.Rounded.SaveAlt, contentDescription = null) },
                                    onClick = {
                                        showOverflowMenu = false
                                        onExportSfoXml(editorState.file, editableFields)
                                    },
                                )
                            }
                        }
                    }
                },
            )
        },
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
        ) {
            AnimatedContent(
                targetState = editorState != null,
                transitionSpec = {
                    PkgStudioMotion.stateSwapTransform(reducedMotion, motionScheme)
                },
                modifier = Modifier.fillMaxSize(),
                label = "sfoEditorBodyState",
            ) { hasState ->
                val activeEditorState = if (hasState) retainedEditorState else null
                if (activeEditorState == null) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(MdSpacing.lg),
                        contentAlignment = Alignment.Center,
                    ) {
                        Card(
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                    ),
                ) {
                    Column(
                        modifier = Modifier.padding(MdSpacing.lg),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(MdSpacing.md),
                    ) {
                        ExpressiveIconContainer(
                            icon = Icons.Rounded.Description,
                            containerSize = 64.dp,
                            iconSize = 32.dp,
                        )
                        Text(stringResource(R.string.sfo_empty), style = MaterialTheme.typography.titleLarge)
                        Text(
                            text = stringResource(R.string.sfo_hint),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        OutlinedTextField(
                            value = pathInput,
                            onValueChange = { pathInput = it },
                            label = { Text(stringResource(R.string.sfo_path)) },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                        ) {
                            Button(
                                onClick = onPickSfoFile,
                                shapes = ButtonDefaults.shapes(),
                                modifier = Modifier.weight(1f),
                            ) {
                                Text(stringResource(R.string.action_pick_file))
                            }
                            OutlinedButton(
                                onClick = { if (pathInput.isNotBlank()) onLoadSfoPath(pathInput.trim()) },
                                enabled = pathInput.isNotBlank(),
                                shapes = ButtonDefaults.shapes(),
                                modifier = Modifier.weight(1f),
                            ) {
                                Text(stringResource(R.string.sfo_open_path))
                            }
                        }
                        OutlinedButton(
                            onClick = onImportSfoXml,
                            shapes = ButtonDefaults.shapes(),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Icon(Icons.Rounded.FileOpen, contentDescription = null)
                            Text(stringResource(R.string.sfo_import_file))
                        }
                        OutlinedButton(
                            onClick = { showPresetDialog = true },
                            shapes = ButtonDefaults.shapes(),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Icon(Icons.Rounded.AutoAwesome, contentDescription = null)
                            Text(stringResource(R.string.sfo_template_categories))
                        }
                    }
                }
            }
                } else {
                    val displayed = remember(editableFields, advancedMode) {
                        if (advancedMode) editableFields else editableFields.filter { it.isGuided }
                    }

                    LazyColumn(
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(MdSpacing.md),
                        verticalArrangement = Arrangement.spacedBy(MdSpacing.md),
                    ) {
                        item(key = "sfo_file_path_banner") {
                            Surface(
                                shape = PkgStudioShapes.medium,
                                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = MdSpacing.md, vertical = MdSpacing.sm),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.Description,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.primary,
                                    )
                                    Text(
                                        text = activeEditorState.file.absolutePath,
                                        style = MaterialTheme.typography.labelSmall,
                                        fontFamily = FontFamily.Monospace,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f),
                                    )
                                }
                            }
                        }

                        item(key = "sfo_mode_and_controls") {
                            Column(modifier = Modifier.fillMaxWidth()) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                                ) {
                                    TonalToggleButton(
                                        checked = !advancedMode,
                                        onCheckedChange = { if (it) advancedMode = false },
                                        shapes = ButtonGroupDefaults.connectedLeadingButtonShapes(),
                                        colors = ToggleButtonDefaults.tonalToggleButtonColors(),
                                        modifier = Modifier
                                            .weight(1f)
                                            .heightIn(min = MdSpacing.minTouchTarget),
                                    ) {
                                        Text(stringResource(R.string.sfo_guided))
                                    }
                                    TonalToggleButton(
                                        checked = advancedMode,
                                        onCheckedChange = { if (it) advancedMode = true },
                                        shapes = ButtonGroupDefaults.connectedTrailingButtonShapes(),
                                        colors = ToggleButtonDefaults.tonalToggleButtonColors(),
                                        modifier = Modifier
                                            .weight(1f)
                                            .heightIn(min = MdSpacing.minTouchTarget),
                                    ) {
                                        Text(stringResource(R.string.sfo_advanced))
                                    }
                                }

                                AnimatedVisibility(
                                    visible = savedNotice != null,
                                    enter = PkgStudioMotion.revealEnter(reducedMotion, motionScheme),
                                    exit = PkgStudioMotion.revealExit(reducedMotion, motionScheme),
                                ) {
                                    val notice = retainedSavedNotice.orEmpty()
                                    Column(modifier = Modifier.fillMaxWidth()) {
                                        Spacer(Modifier.height(MdSpacing.md))
                                        Card(
                                            colors = CardDefaults.cardColors(
                                                containerColor = MaterialTheme.colorScheme.secondaryContainer,
                                            ),
                                        ) {
                                            Row(
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .padding(MdSpacing.md),
                                                horizontalArrangement = Arrangement.SpaceBetween,
                                                verticalAlignment = Alignment.CenterVertically,
                                            ) {
                                                Text(
                                                    text = notice,
                                                    style = MaterialTheme.typography.bodySmall,
                                                    modifier = Modifier.weight(1f),
                                                )
                                                OutlinedButton(onClick = onDismissNotice, shapes = ButtonDefaults.shapes()) {
                                                    Text(stringResource(R.string.action_ok))
                                                }
                                            }
                                        }
                                    }
                                }

                                AnimatedVisibility(
                                    visible = !advancedMode,
                                    enter = PkgStudioMotion.revealEnter(reducedMotion, motionScheme),
                                    exit = PkgStudioMotion.revealExit(reducedMotion, motionScheme),
                                ) {
                                    val currentCategory = remember(editableFields) {
                                        editableFields.firstOrNull { it.key == "CATEGORY" }?.value.orEmpty()
                                    }
                                    Column(modifier = Modifier.fillMaxWidth()) {
                                        Spacer(Modifier.height(MdSpacing.md))
                                        Text(stringResource(R.string.sfo_category), style = MaterialTheme.typography.labelLarge)
                                        FlowRow(
                                            horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                                            verticalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                                        ) {
                                            GuidedCategoryChips.forEach { (code, label) ->
                                                FilterChip(
                                                    selected = currentCategory == code,
                                                    onClick = {
                                                        val hasCat = editableFields.any { it.key == "CATEGORY" }
                                                        editableFields = if (hasCat) {
                                                            editableFields.map { field ->
                                                                if (field.key == "CATEGORY") field.copy(value = code) else field
                                                            }
                                                        } else {
                                                            editableFields + SfoFieldUi(
                                                                key = "CATEGORY",
                                                                friendlyLabel = SfoCatalog.keyLabel("CATEGORY"),
                                                                value = code,
                                                                type = SfoValueType.UTF8,
                                                                maxLength = 4,
                                                                isGuided = true,
                                                            )
                                                        }
                                                    },
                                                    label = { Text(stringResource(R.string.sfo_code, stringResource(label), code)) },
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        items(displayed, key = { it.key }, contentType = { "sfo_field" }) { field ->
                            Card(
                                colors = CardDefaults.cardColors(
                                    containerColor = MaterialTheme.colorScheme.surfaceContainer,
                                ),
                            ) {
                                Column(
                                    modifier = Modifier.padding(MdSpacing.md),
                                    verticalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                                ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = if (advancedMode) stringResource(R.string.sfo_field_type, safeSfoKey(field.key), stringResource(field.type.labelRes)) else sfoLabel(field.key),
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.primary,
                            )
                            if (advancedMode) {
                                IconButton(
                                    onClick = {
                                        editableFields = editableFields.filterNot { it.key == field.key }
                                    },
                                ) {
                                    Icon(Icons.Rounded.Delete, contentDescription = stringResource(R.string.sfo_remove))
                                }
                            }
                        }
                        OutlinedTextField(
                            value = field.value,
                            onValueChange = { updated ->
                                editableFields = editableFields.map { cur ->
                                    if (cur.key == field.key) cur.copy(value = updated) else cur
                                }
                            },
                            supportingText = {
                                Text(
                                    if (advancedMode) stringResource(R.string.sfo_key_limit, safeSfoKey(field.key), field.maxLength)
                                    else stringResource(R.string.sfo_max, field.maxLength),
                                )
                            },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        val bitFlags = when (field.key) {
                            "RESOLUTION" -> SfoCatalog.RESOLUTION_FLAGS
                            "SOUND_FORMAT" -> SfoCatalog.SOUND_FORMAT_FLAGS
                            "ATTRIBUTE" -> SfoCatalog.ATTRIBUTE_FLAGS
                            else -> null
                        }
                        if (bitFlags != null) {
                            val currentMask = remember(field.value) { parseMaskInt(field.value) }
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                                verticalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                            ) {
                                bitFlags.forEach { flag ->
                                    val selected = (currentMask and flag.bit) != 0
                                    FilterChip(
                                        selected = selected,
                                        onClick = {
                                            val nextMask = if (selected) currentMask and flag.bit.inv() else currentMask or flag.bit
                                            editableFields = editableFields.map { cur ->
                                                if (cur.key == field.key) cur.copy(value = nextMask.toString()) else cur
                                            }
                                        },
                                        label = { Text(if (field.key == "ATTRIBUTE") attributeLabel(flag) else flag.label) },
                                    )
                                }
                            }
                        }
                    }
                }
            }

            item(key = "sfo_footer") {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(MdSpacing.md),
                ) {
                    AnimatedVisibility(
                        visible = advancedMode,
                        enter = PkgStudioMotion.revealEnter(reducedMotion, motionScheme),
                        exit = PkgStudioMotion.revealExit(reducedMotion, motionScheme),
                    ) {
                        Card(
                            colors = CardDefaults.cardColors(
                                containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                            ),
                        ) {
                            Column(
                                modifier = Modifier.padding(MdSpacing.md),
                                verticalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                            ) {
                                Text(stringResource(R.string.sfo_custom), style = MaterialTheme.typography.titleSmall)
                                OutlinedTextField(
                                    value = newKey,
                                    onValueChange = { newKey = it.uppercase() },
                                    label = { Text(stringResource(R.string.sfo_key_name)) },
                                    singleLine = true,
                                    modifier = Modifier.fillMaxWidth(),
                                )
                                OutlinedTextField(
                                    value = newVal,
                                    onValueChange = { newVal = it },
                                    label = { Text(stringResource(R.string.sfo_value)) },
                                    singleLine = true,
                                    modifier = Modifier.fillMaxWidth(),
                                )
                                FlowRow(horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs)) {
                                    SfoValueType.entries.forEach { t ->
                                        FilterChip(
                                            selected = newType == t,
                                            onClick = { newType = t },
                                            label = { Text(stringResource(t.labelRes)) },
                                        )
                                    }
                                }
                                OutlinedButton(
                                    onClick = {
                                        val cleanKey = newKey.trim().uppercase().replace(' ', '_')
                                        if (cleanKey.isNotEmpty()) {
                                            val nextField = SfoFieldUi(
                                                key = cleanKey,
                                                friendlyLabel = cleanKey,
                                                value = newVal,
                                                type = newType,
                                                maxLength = if (newType == SfoValueType.INT32) 4 else 128,
                                                isGuided = false,
                                            )
                                            editableFields = editableFields.filterNot { it.key == cleanKey } + nextField
                                            newKey = ""
                                            newVal = ""
                                        }
                                    },
                                    enabled = newKey.isNotBlank(),
                                    shapes = ButtonDefaults.shapes(),
                                ) {
                                    Icon(Icons.Rounded.Add, contentDescription = null)
                                    Text(stringResource(R.string.sfo_add))
                                }
                            }
                        }
                    }

                    if (activeEditorState.packageSource != null) {
                        Text(stringResource(R.string.sfo_preserve))
                    } else Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = stringResource(R.string.sfo_backup),
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.weight(1f),
                        )
                        Switch(checked = backupEnabled, onCheckedChange = onToggleBackup)
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                    ) {
                        OutlinedButton(
                            onClick = onImportSfoXml,
                            shapes = ButtonDefaults.shapes(),
                            modifier = Modifier.weight(1f),
                        ) {
                            Text(stringResource(R.string.sfo_import_xml), maxLines = 1)
                        }
                        OutlinedButton(
                            onClick = { onExportSfoXml(activeEditorState.file, editableFields) },
                            shapes = ButtonDefaults.shapes(),
                            modifier = Modifier.weight(1f),
                        ) {
                            Text(stringResource(R.string.sfo_export_xml), maxLines = 1)
                        }
                    }
                    Button(
                        onClick = { onSaveSfo(activeEditorState.file, editableFields) },
                        enabled = !isSaving,
                        shapes = ButtonDefaults.shapes(),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(if (activeEditorState.packageSource == null) stringResource(R.string.sfo_save) else stringResource(R.string.sfo_apply))
                    }
                }
            }
                    }
                }
            }
            if (showPresetDialog) {
                SfoPresetDialog(
                    selectedKind = presetKind,
                    title = presetTitle,
                    titleId = presetTitleId,
                    appVer = presetAppVer,
                    version = presetVersion,
                    systemVersion = presetSysVer,
                    onKindChange = { presetKind = it },
                    onTitleChange = { presetTitle = it },
                    onTitleIdChange = { presetTitleId = it },
                    onAppVerChange = { presetAppVer = it },
                    onVersionChange = { presetVersion = it },
                    onSystemVersionChange = { presetSysVer = it },
                    onConfirm = {
                        showPresetDialog = false
                        onCreateFromPreset(presetKind, presetTitle, presetTitleId, presetAppVer, presetVersion, presetSysVer)
                    },
                    onDismiss = { showPresetDialog = false },
                )
            }
        }
    }
}

private val SfoFieldsSaver: Saver<List<SfoFieldUi>, Any> = listSaver<List<SfoFieldUi>, String>(
    save = { list ->
        val out = ArrayList<String>(list.size * 6)
        for (f in list) {
            out += f.key
            out += f.friendlyLabel
            out += f.value
            out += f.type.name
            out += f.maxLength.toString()
            out += if (f.isGuided) "1" else "0"
        }
        out
    },
    restore = { flat ->
        val res = ArrayList<SfoFieldUi>(flat.size / 6)
        var i = 0
        while (i + 5 < flat.size) {
            res += SfoFieldUi(
                key = flat[i],
                friendlyLabel = flat[i + 1],
                value = flat[i + 2],
                type = runCatching { SfoValueType.valueOf(flat[i + 3]) }.getOrDefault(SfoValueType.UTF8),
                maxLength = flat[i + 4].toIntOrNull() ?: 128,
                isGuided = flat[i + 5] == "1",
            )
            i += 6
        }
        res
    },
)

private fun parseMaskInt(raw: String): Int {
    val t = raw.trim()
    return runCatching {
        if (t.startsWith("0x", ignoreCase = true)) t.substring(2).toLong(16).toInt() else t.toLong().toInt()
    }.getOrDefault(0)
}

@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun SfoPresetDialog(
    selectedKind: SfoPresetKind,
    title: String,
    titleId: String,
    appVer: String,
    version: String,
    systemVersion: String,
    onKindChange: (SfoPresetKind) -> Unit,
    onTitleChange: (String) -> Unit,
    onTitleIdChange: (String) -> Unit,
    onAppVerChange: (String) -> Unit,
    onVersionChange: (String) -> Unit,
    onSystemVersionChange: (String) -> Unit,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.sfo_create_template)) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(MdSpacing.xs),
            ) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                    verticalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                ) {
                    SfoPresetKind.entries.forEach { preset ->
                        FilterChip(
                            selected = selectedKind == preset,
                            onClick = { onKindChange(preset) },
                            label = { Text(stringResource(preset.labelRes)) },
                        )
                    }
                }
                OutlinedTextField(value = title, onValueChange = onTitleChange, label = { Text(stringResource(R.string.sfo_app_title)) }, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(value = titleId, onValueChange = onTitleIdChange, label = { Text(stringResource(R.string.sfo_title_id)) }, singleLine = true, modifier = Modifier.fillMaxWidth())
                Row(horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs)) {
                    OutlinedTextField(value = appVer, onValueChange = onAppVerChange, label = { Text(stringResource(R.string.sfo_app_ver)) }, singleLine = true, modifier = Modifier.weight(1f))
                    OutlinedTextField(value = version, onValueChange = onVersionChange, label = { Text(stringResource(R.string.sfo_version)) }, singleLine = true, modifier = Modifier.weight(1f))
                }
                OutlinedTextField(value = systemVersion, onValueChange = onSystemVersionChange, label = { Text(stringResource(R.string.sfo_system_version)) }, singleLine = true, modifier = Modifier.fillMaxWidth())
            }
        },
        confirmButton = {
            Button(onClick = onConfirm, enabled = title.isNotBlank() && titleId.isNotBlank(), shapes = ButtonDefaults.shapes()) {
                Text(stringResource(R.string.action_create))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) }
        },
    )
}

@Composable
private fun sfoLabel(key: String): String = when (key) {
    "TITLE" -> stringResource(R.string.sfo_field_title)
    "TITLE_ID" -> stringResource(R.string.sfo_field_title_id)
    "CATEGORY" -> stringResource(R.string.sfo_field_category)
    "APP_VER" -> stringResource(R.string.sfo_field_app_ver)
    "VERSION" -> stringResource(R.string.sfo_field_version)
    "PARENTAL_LEVEL" -> stringResource(R.string.sfo_field_parental_level)
    "RESOLUTION" -> stringResource(R.string.sfo_field_resolution)
    "SOUND_FORMAT" -> stringResource(R.string.sfo_field_sound_format)
    "ATTRIBUTE" -> stringResource(R.string.sfo_field_attribute)
    "BOOTABLE" -> stringResource(R.string.sfo_field_bootable)
    "LICENSE" -> stringResource(R.string.sfo_field_license)
    "CONTENT_ID" -> stringResource(R.string.sfo_field_content_id)
    "DETAIL" -> stringResource(R.string.sfo_field_detail)
    "SUB_TITLE" -> stringResource(R.string.sfo_field_sub_title)
    "SAVEDATA_DIRECTORY" -> stringResource(R.string.sfo_field_savedata_directory)
    "REGION_DENY" -> stringResource(R.string.sfo_field_region_deny)
    "NP_COMMUNICATION_ID" -> stringResource(R.string.sfo_field_np_communication_id)
    "TARGET_APP_VER" -> stringResource(R.string.sfo_field_target_app_ver)
    "PARAMS" -> stringResource(R.string.sfo_field_params)
    "PARAMS2" -> stringResource(R.string.sfo_field_params2)
    else -> if (key.startsWith("TITLE_")) {
        stringResource(R.string.sfo_language, key.removePrefix("TITLE_"))
    } else safeSfoKey(key)
}

@Composable
private fun attributeLabel(flag: SfoCatalog.SfoBitFlag): String = when (flag.bit) {
    (1 shl 0) -> stringResource(R.string.sfo_attribute_home)
    (1 shl 1) -> stringResource(R.string.sfo_attribute_internal)
    (1 shl 2) -> stringResource(R.string.sfo_attribute_custom)
    (1 shl 3) -> stringResource(R.string.sfo_attribute_default)
    (1 shl 4) -> stringResource(R.string.sfo_attribute_remote)
    (1 shl 5) -> stringResource(R.string.sfo_attribute_auto)
    (1 shl 6) -> stringResource(R.string.sfo_attribute_disc)
    (1 shl 7) -> stringResource(R.string.sfo_attribute_screenshot)
    else -> flag.label
}
