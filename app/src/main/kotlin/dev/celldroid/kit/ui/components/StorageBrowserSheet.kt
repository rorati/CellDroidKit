package dev.celldroid.kit.ui.components

import android.os.Environment
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.snap
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.InsertDriveFile
import androidx.compose.material.icons.rounded.Archive
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.CreateNewFolder
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.celldroid.kit.R
import dev.celldroid.kit.model.formatByteSize
import dev.celldroid.kit.storage.StorageAccessManager
import dev.celldroid.kit.storage.StorageEntry
import dev.celldroid.kit.storage.isIsoPartSuffix
import dev.celldroid.kit.ui.theme.MdSpacing
import dev.celldroid.kit.ui.theme.rememberReducedMotion
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class StoragePickerMode(
    val titleRes: Int,
    val isFolderMode: Boolean,
) {
    PICK_FIRST(R.string.pick_first, false),
    PICK_SECOND(R.string.pick_second, false),
    PICK_FILE(R.string.pick_patch_file, false),
    PICK_PKG(R.string.pick_pkg, false),
    PICK_SFO(R.string.pick_sfo, false),
    PICK_SFO_XML(R.string.pick_sfo_xml, false),
    PICK_ELF(R.string.pick_elf, false),
    PICK_BINARY(R.string.pick_binary, false),
    PICK_PNG(R.string.pick_png, false),
    PICK_IMAGE(R.string.pick_image, false),
    PICK_ISO(R.string.pick_iso, false),
    PICK_DKEY(R.string.pick_key, false),
    PICK_ZIP(R.string.pick_zip, false),
    PICK_CDK(R.string.pick_cdk, false),
    PICK_USB_PREP_ITEM(R.string.pick_usb, false),
    PICK_ARCHIVE_SOURCE_FILE(R.string.pick_archive, false),
    PICK_FOLDER(R.string.pick_source_folder, true),
    PICK_OUTPUT_FOLDER(R.string.pick_output_folder, true),
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class, ExperimentalLayoutApi::class)
@Composable
fun StorageBrowserSheet(
    mode: StoragePickerMode,
    storageAccessManager: StorageAccessManager,
    defaultOutputDir: String,
    initialDirectory: File? = null,
    onSelectFile: (File) -> Unit,
    onSelectFolder: (File) -> Unit,
    onUseSystemPicker: () -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val uiScope = rememberCoroutineScope()
    val rootStorage = remember {
        runCatching { Environment.getExternalStorageDirectory() }.getOrNull() ?: File("/storage/emulated/0")
    }
    val downloadDir = remember(rootStorage) { File(rootStorage, "Download") }

    var currentDir by remember(initialDirectory, mode, defaultOutputDir) {
        mutableStateOf(initialDirectory ?: File(defaultOutputDir))
    }
    var hasResolvedInitial by remember(initialDirectory, mode, defaultOutputDir) { mutableStateOf(false) }
    var canGoUp by remember { mutableStateOf(false) }
    var hasDownloadDir by remember { mutableStateOf(false) }
    var hasDefaultOutputDir by remember { mutableStateOf(false) }
    var entries by remember { mutableStateOf<List<StorageEntry>>(emptyList()) }
    var listError by remember { mutableStateOf<String?>(null) }
    var refreshTick by remember { mutableIntStateOf(0) }
    var showNewFolderDialog by remember { mutableStateOf(false) }
    var newFolderName by remember { mutableStateOf("") }
    val reducedMotion = rememberReducedMotion()
    val motionScheme = MaterialTheme.motionScheme

    LaunchedEffect(initialDirectory, mode, defaultOutputDir) {
        if (!hasResolvedInitial) {
            val resolved = withContext(Dispatchers.IO) {
                listOfNotNull(
                    initialDirectory?.takeIf { it.isDirectory },
                    File(defaultOutputDir).takeIf { it.isDirectory },
                    downloadDir.takeIf { it.isDirectory },
                    rootStorage,
                ).first()
            }
            hasResolvedInitial = true
            if (resolved != currentDir) {
                currentDir = resolved
            }
        }
    }

    LaunchedEffect(currentDir, refreshTick, mode, hasResolvedInitial) {
        if (!hasResolvedInitial) return@LaunchedEffect
        listError = null
        val (upOk, dlOk, outOk, loaded) = withContext(Dispatchers.IO) {
            val up = currentDir.parentFile?.canRead() == true
            val dl = downloadDir.isDirectory
            val out = File(defaultOutputDir).isDirectory
            val res = runCatching {
                filterStorageEntries(storageAccessManager.listDirectory(currentDir), mode)
            }
            listOf(up, dl, out, res)
        }
        canGoUp = upOk as Boolean
        hasDownloadDir = dlOk as Boolean
        hasDefaultOutputDir = outOk as Boolean
        @Suppress("UNCHECKED_CAST")
        val listResult = loaded as Result<List<StorageEntry>>
        listResult.onSuccess { filtered ->
            entries = filtered
        }.onFailure { err ->
            entries = emptyList()
            listError = err.message ?: context.getString(R.string.browser_list_failed)
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = MdSpacing.md)
                .padding(bottom = MdSpacing.lg),
            verticalArrangement = Arrangement.spacedBy(MdSpacing.sm),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(text = stringResource(mode.titleRes), style = MaterialTheme.typography.titleLarge)
                    AnimatedContent(
                        targetState = currentDir.absolutePath,
                        transitionSpec = {
                            if (reducedMotion) {
                                fadeIn(snap()) togetherWith fadeOut(snap())
                            } else {
                                fadeIn(motionScheme.fastEffectsSpec()) togetherWith fadeOut(motionScheme.fastEffectsSpec())
                            }
                        },
                        label = "storageBrowserDirPath",
                    ) { path ->
                        Text(
                            text = path,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                Row {
                    IconButton(
                        onClick = {
                            currentDir.parentFile?.let { parent ->
                                currentDir = parent
                            }
                        },
                        enabled = canGoUp,
                    ) {
                        Icon(Icons.Rounded.ArrowUpward, contentDescription = stringResource(R.string.browser_up))
                    }
                    if (mode.isFolderMode) {
                        IconButton(onClick = { showNewFolderDialog = true }) {
                            Icon(Icons.Rounded.CreateNewFolder, contentDescription = stringResource(R.string.browser_new_folder))
                        }
                    }
                }
            }

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                verticalArrangement = Arrangement.spacedBy(MdSpacing.xs),
            ) {
                AssistChip(
                    onClick = { if (hasDownloadDir) currentDir = downloadDir },
                    enabled = hasDownloadDir,
                    label = { Text(stringResource(R.string.browser_downloads)) },
                )
                AssistChip(
                    onClick = { currentDir = rootStorage },
                    label = { Text(stringResource(R.string.browser_storage)) },
                )
                if (hasDefaultOutputDir) {
                    AssistChip(
                        onClick = { currentDir = File(defaultOutputDir) },
                        label = { Text(stringResource(R.string.browser_default)) },
                    )
                }
            }

            HorizontalDivider()

            if (listError != null) {
                Text(
                    text = listError!!,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }

            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 220.dp, max = 380.dp),
                verticalArrangement = Arrangement.spacedBy(MdSpacing.xs),
            ) {
                if (entries.isEmpty()) {
                    item {
                        Text(
                            text = if (storageAccessManager.hasAllFilesAccess()) {
                                stringResource(R.string.browser_empty)
                            } else {
                                stringResource(R.string.browser_permission)
                            },
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(vertical = MdSpacing.md),
                        )
                    }
                }
                items(
                    items = entries,
                    key = { it.path },
                    contentType = { if (it.isDirectory) "dir" else "file" },
                ) { entry ->
                    val isSelectableFile = !mode.isFolderMode && !entry.isDirectory
                    ListItem(
                        headlineContent = {
                            Text(entry.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        },
                        supportingContent = {
                            val desc = when {
                                entry.isDirectory -> stringResource(R.string.folder)
                                entry.isPkgSplitPart -> stringResource(R.string.browser_part, formatByteSize(entry.sizeBytes))
                                entry.isPkg -> stringResource(R.string.browser_package, formatByteSize(entry.sizeBytes))
                                else -> formatByteSize(entry.sizeBytes)
                            }
                            Text(desc)
                        },
                        leadingContent = {
                            val icon = when {
                                entry.isDirectory -> Icons.Rounded.Folder
                                entry.isPkg || entry.isPkgSplitPart || entry.name.endsWith(".zip", ignoreCase = true) -> Icons.Rounded.Archive
                                entry.name.endsWith(".sfo", ignoreCase = true) -> Icons.Rounded.Description
                                else -> Icons.AutoMirrored.Rounded.InsertDriveFile
                            }
                            Icon(icon, contentDescription = null)
                        },
                        colors = ListItemDefaults.colors(
                            containerColor = MaterialTheme.colorScheme.surfaceContainer,
                        ),
                        modifier = Modifier.clickable {
                            if (entry.isDirectory) {
                                currentDir = entry.file
                            } else if (isSelectableFile) {
                                onSelectFile(entry.file)
                            }
                        },
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm),
            ) {
                OutlinedButton(
                    onClick = onUseSystemPicker,
                    shapes = ButtonDefaults.shapes(),
                    modifier = Modifier.weight(1f),
                ) {
                    Text(stringResource(R.string.browser_picker), maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                if (mode.isFolderMode) {
                    Button(
                        onClick = { onSelectFolder(currentDir) },
                        shapes = ButtonDefaults.shapes(),
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(stringResource(R.string.browser_select), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
    }

    if (showNewFolderDialog) {
        AlertDialog(
            onDismissRequest = { showNewFolderDialog = false },
            title = { Text(stringResource(R.string.browser_create)) },
            text = {
                OutlinedTextField(
                    value = newFolderName,
                    onValueChange = { newFolderName = it },
                    label = { Text(stringResource(R.string.browser_folder_name)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val clean = newFolderName.trim()
                        newFolderName = ""
                        showNewFolderDialog = false
                        val validName = clean.isNotEmpty() &&
                            '/' !in clean &&
                            '\\' !in clean &&
                            clean != "." &&
                            clean != ".." &&
                            '\u0000' !in clean
                        if (!validName) {
                            listError = context.getString(R.string.browser_invalid)
                            return@TextButton
                        }
                        val baseDir = currentDir
                        uiScope.launch {
                            val created = withContext(Dispatchers.IO) {
                                val target = File(baseDir, clean)
                                if (target.mkdirs() || target.isDirectory) target else null
                            }
                            if (created != null) {
                                currentDir = created
                                refreshTick++
                            } else {
                                listError = context.getString(R.string.browser_create_failed, clean)
                            }
                        }
                    },
                ) {
                    Text(stringResource(R.string.action_create))
                }
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        newFolderName = ""
                        showNewFolderDialog = false
                    },
                ) {
                    Text(stringResource(R.string.action_cancel))
                }
            },
        )
    }
}

private fun filterStorageEntries(
    list: List<StorageEntry>,
    mode: StoragePickerMode,
): List<StorageEntry> = when (mode) {
    StoragePickerMode.PICK_FIRST, StoragePickerMode.PICK_SECOND, StoragePickerMode.PICK_PKG ->
        list.filter { it.isDirectory || it.isPkg || it.isPkgSplitPart }
    StoragePickerMode.PICK_SFO ->
        list.filter { it.isDirectory || it.name.equals("PARAM.SFO", true) || it.name.endsWith(".sfo", true) }
    StoragePickerMode.PICK_SFO_XML ->
        list.filter { it.isDirectory || it.name.endsWith(".xml", true) }
    StoragePickerMode.PICK_ELF -> list.filter {
        it.isDirectory ||
            it.name.endsWith(".elf", true) ||
            it.name.endsWith(".bin", true) ||
            !it.name.contains('.')
    }
    StoragePickerMode.PICK_BINARY -> list.filter {
        it.isDirectory ||
            it.name.endsWith(".self", true) ||
            it.name.endsWith(".elf", true) ||
            it.name.endsWith(".bin", true) ||
            it.name.endsWith(".sprx", true) ||
            it.name.endsWith(".prx", true) ||
            !it.name.contains('.')
    }
    StoragePickerMode.PICK_PNG ->
        list.filter { it.isDirectory || it.name.endsWith(".png", true) }
    StoragePickerMode.PICK_IMAGE -> list.filter {
        it.isDirectory ||
            it.name.endsWith(".png", true) ||
            it.name.endsWith(".jpg", true) ||
            it.name.endsWith(".jpeg", true) ||
            it.name.endsWith(".webp", true)
    }
    StoragePickerMode.PICK_ISO -> list.filter {
        it.isDirectory ||
            it.name.endsWith(".iso", true) ||
            isIsoPartSuffix(it.name)
    }
    StoragePickerMode.PICK_DKEY -> list.filter {
        it.isDirectory ||
            it.name.endsWith(".dkey", true) ||
            it.name.endsWith(".key", true) ||
            it.name.endsWith(".txt", true) ||
            it.name.endsWith(".bin", true)
    }
    StoragePickerMode.PICK_ZIP ->
        list.filter { it.isDirectory || it.name.endsWith(".zip", true) }
    StoragePickerMode.PICK_CDK ->
        list.filter { it.isDirectory || it.name.endsWith(".cdk", true) }
    StoragePickerMode.PICK_USB_PREP_ITEM -> list.filter {
        it.isDirectory ||
            it.isPkg ||
            it.name.endsWith(".iso", true) ||
            it.name.endsWith(".zip", true)
    }
    StoragePickerMode.PICK_FILE,
    StoragePickerMode.PICK_ARCHIVE_SOURCE_FILE,
    StoragePickerMode.PICK_FOLDER,
    StoragePickerMode.PICK_OUTPUT_FOLDER -> list
}
