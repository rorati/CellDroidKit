package dev.celldroid.kit.ui.screens.studio

import android.net.Uri
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Album
import androidx.compose.material.icons.rounded.ContentCut
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.LockOpen
import androidx.compose.material.icons.rounded.SystemUpdateAlt
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ButtonGroupDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ContainedLoadingIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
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
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.celldroid.kit.R
import dev.celldroid.kit.data.RealIsoInspectionState
import dev.celldroid.kit.media.MediaGenerateResult
import dev.celldroid.kit.media.MediaScaleMode
import dev.celldroid.kit.media.PackageMediaPreset
import dev.celldroid.kit.model.formatByteSize
import dev.celldroid.kit.ui.components.decodeImageBitmapSampledOrNull
import dev.celldroid.kit.ui.components.labelRes
import dev.celldroid.kit.ui.theme.ExpressiveIconContainer
import dev.celldroid.kit.ui.theme.ExpressiveTabContent
import dev.celldroid.kit.ui.theme.MdSpacing
import dev.celldroid.kit.ui.theme.PkgStudioMotion
import dev.celldroid.kit.ui.theme.rememberReducedMotion
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class, ExperimentalLayoutApi::class)
@Composable
fun MediaAndFormatsScreen(
    initialTab: Int,
    defaultOutputDir: String,
    mediaSourceLabel: String?,
    mediaSourceFile: File?,
    mediaSourceUri: Uri?,
    mediaOutputDirPath: String?,
    mediaOutputSafLabel: String?,
    mediaOutputSafUri: Uri?,
    isGeneratingMedia: Boolean,
    lastMediaResult: MediaGenerateResult?,
    isoInspection: RealIsoInspectionState?,
    isInspectingIso: Boolean,
    isoFilePath: String?,
    isoSafDocLabel: String?,
    isoSafDocUri: Uri?,
    isoSafPartTreeLabel: String?,
    isoSafPartTreeUri: Uri?,
    isoBuildFolderPath: String?,
    isoOutDirPath: String?,
    isoOutSafLabel: String?,
    isoOutSafUri: Uri?,
    isoDkeyLabel: String?,
    isoDkeyFile: File?,
    isoDkeyUri: Uri?,
    onBack: () -> Unit,
    onPickMediaImageLocal: () -> Unit,
    onPickMediaImageSaf: () -> Unit,
    onPickMediaOutputDirLocal: () -> Unit,
    onPickMediaOutputDirSaf: () -> Unit,
    onClearMediaOutputSaf: () -> Unit,
    onGenerateMedia: (
        sourceFile: File?,
        sourceUri: Uri?,
        preset: PackageMediaPreset,
        scaleMode: MediaScaleMode,
        localOutDir: File?,
        safOutUri: Uri?,
    ) -> Unit,
    onPickIsoLocal: () -> Unit,
    onPickIsoSafDoc: () -> Unit,
    onPickIsoSafTree: () -> Unit,
    onInspectIso: (
        file: File?,
        uri: Uri?,
        name: String,
        treeUri: Uri?,
        keyInput: String?,
        keyFile: File?,
        keyUri: Uri?,
    ) -> Unit,
    onPickIsoBuildFolder: () -> Unit,
    onPickIsoOutDirLocal: () -> Unit,
    onPickIsoOutDirSaf: () -> Unit,
    onClearIsoOutSaf: () -> Unit,
    onBuildIso: (
        sourceDir: File,
        localOutFile: File?,
        safOutUri: Uri?,
        safOutName: String?,
        splitFat32: Boolean,
    ) -> Unit,
    onExtractIso: (
        isoFile: File?,
        isoUri: Uri?,
        isoTreeUri: Uri?,
        localOutDir: File?,
        safOutUri: Uri?,
        safFolderName: String?,
        keyInput: String?,
        keyFile: File?,
        keyUri: Uri?,
    ) -> Unit,
    onSplitIso: (isoFile: File?, isoUri: Uri?, sourceName: String, localBase: File?, safOutUri: Uri?) -> Unit,
    onJoinIso: (firstPart: File?, safTreeUri: Uri?, firstPartName: String?, localDest: File?, safOutUri: Uri?, safName: String?) -> Unit,
    onPatchIsoVersion: (
        isoFile: File?,
        isoUri: Uri?,
        isoTreeUri: Uri?,
        targetVersion: String,
        localCopyOut: File?,
        safOutUri: Uri?,
        safName: String?,
    ) -> Unit,
    onPickDkeyLocal: () -> Unit,
    onPickDkeySaf: () -> Unit,
    onClearDkey: () -> Unit,
    onTransformIsoCrypto: (
        isoFile: File?,
        isoUri: Uri?,
        isoTreeUri: Uri?,
        localOutFile: File?,
        safOutUri: Uri?,
        safName: String?,
        splitFat32: Boolean,
        keyInput: String?,
        keyFile: File?,
        keyUri: Uri?,
        encrypt: Boolean,
    ) -> Unit,
    modifier: Modifier = Modifier,
) {
    var selectedTab by rememberSaveable(initialTab) { mutableIntStateOf(initialTab.coerceIn(0, 1)) }
    val reducedMotion = rememberReducedMotion()
    val motionScheme = MaterialTheme.motionScheme

    Scaffold(
        modifier = modifier.fillMaxSize(),
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(stringResource(R.string.media_title))
                        AnimatedContent(
                            targetState = selectedTab,
                            transitionSpec = {
                                PkgStudioMotion.stateSwapTransform(reducedMotion, motionScheme)
                            },
                            label = "mediaIsoSubtitle",
                        ) { tab ->
                            Text(
                                text = if (tab == 0) stringResource(R.string.media_generator) else stringResource(R.string.media_iso),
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
                TonalToggleButton(
                    checked = selectedTab == 0,
                    onCheckedChange = { if (it) selectedTab = 0 },
                    shapes = ButtonGroupDefaults.connectedLeadingButtonShapes(),
                    colors = ToggleButtonDefaults.tonalToggleButtonColors(),
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = MdSpacing.minTouchTarget),
                ) {
                    Text(stringResource(R.string.media_tab), maxLines = 1)
                }
                TonalToggleButton(
                    checked = selectedTab == 1,
                    onCheckedChange = { if (it) selectedTab = 1 },
                    shapes = ButtonGroupDefaults.connectedTrailingButtonShapes(),
                    colors = ToggleButtonDefaults.tonalToggleButtonColors(),
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = MdSpacing.minTouchTarget),
                ) {
                    Text(stringResource(R.string.iso_tab), maxLines = 1)
                }
            }

            ExpressiveTabContent(
                selectedIndex = selectedTab,
                modifier = Modifier.weight(1f),
                label = "mediaIsoStudioTab",
            ) { tab ->
                if (tab == 0) {
                    MediaStudioTab(
                        defaultOutputDir = defaultOutputDir,
                        mediaSourceLabel = mediaSourceLabel,
                        mediaSourceFile = mediaSourceFile,
                        mediaSourceUri = mediaSourceUri,
                        mediaOutputDirPath = mediaOutputDirPath,
                        mediaOutputSafLabel = mediaOutputSafLabel,
                        mediaOutputSafUri = mediaOutputSafUri,
                        isGeneratingMedia = isGeneratingMedia,
                        lastMediaResult = lastMediaResult,
                        onPickMediaImageLocal = onPickMediaImageLocal,
                        onPickMediaImageSaf = onPickMediaImageSaf,
                        onPickMediaOutputDirLocal = onPickMediaOutputDirLocal,
                        onPickMediaOutputDirSaf = onPickMediaOutputDirSaf,
                        onClearMediaOutputSaf = onClearMediaOutputSaf,
                        onGenerateMedia = onGenerateMedia,
                    )
                } else {
                    IsoStudioTab(
                        defaultOutputDir = defaultOutputDir,
                        isoInspection = isoInspection,
                        isInspectingIso = isInspectingIso,
                        isoFilePath = isoFilePath,
                        isoSafDocLabel = isoSafDocLabel,
                        isoSafDocUri = isoSafDocUri,
                        isoSafPartTreeLabel = isoSafPartTreeLabel,
                        isoSafPartTreeUri = isoSafPartTreeUri,
                        isoBuildFolderPath = isoBuildFolderPath,
                        isoOutDirPath = isoOutDirPath,
                        isoOutSafLabel = isoOutSafLabel,
                        isoOutSafUri = isoOutSafUri,
                        isoDkeyLabel = isoDkeyLabel,
                        isoDkeyFile = isoDkeyFile,
                        isoDkeyUri = isoDkeyUri,
                        onPickIsoLocal = onPickIsoLocal,
                        onPickIsoSafDoc = onPickIsoSafDoc,
                        onPickIsoSafTree = onPickIsoSafTree,
                        onInspectIso = onInspectIso,
                        onPickIsoBuildFolder = onPickIsoBuildFolder,
                        onPickIsoOutDirLocal = onPickIsoOutDirLocal,
                        onPickIsoOutDirSaf = onPickIsoOutDirSaf,
                        onClearIsoOutSaf = onClearIsoOutSaf,
                        onBuildIso = onBuildIso,
                        onExtractIso = onExtractIso,
                        onSplitIso = onSplitIso,
                        onJoinIso = onJoinIso,
                        onPatchIsoVersion = onPatchIsoVersion,
                        onPickDkeyLocal = onPickDkeyLocal,
                        onPickDkeySaf = onPickDkeySaf,
                        onClearDkey = onClearDkey,
                        onTransformIsoCrypto = onTransformIsoCrypto,
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class, ExperimentalLayoutApi::class)
@Composable
private fun MediaStudioTab(
    defaultOutputDir: String,
    mediaSourceLabel: String?,
    mediaSourceFile: File?,
    mediaSourceUri: Uri?,
    mediaOutputDirPath: String?,
    mediaOutputSafLabel: String?,
    mediaOutputSafUri: Uri?,
    isGeneratingMedia: Boolean,
    lastMediaResult: MediaGenerateResult?,
    onPickMediaImageLocal: () -> Unit,
    onPickMediaImageSaf: () -> Unit,
    onPickMediaOutputDirLocal: () -> Unit,
    onPickMediaOutputDirSaf: () -> Unit,
    onClearMediaOutputSaf: () -> Unit,
    onGenerateMedia: (File?, Uri?, PackageMediaPreset, MediaScaleMode, File?, Uri?) -> Unit,
) {
    var selectedPreset by rememberSaveable { mutableStateOf(PackageMediaPreset.ICON0) }
    var selectedScale by rememberSaveable { mutableStateOf(MediaScaleMode.CROP_CENTER) }
    var localOutPath by rememberSaveable(mediaOutputDirPath) {
        mutableStateOf(mediaOutputDirPath ?: defaultOutputDir)
    }
    val reducedMotion = rememberReducedMotion()
    val motionScheme = MaterialTheme.motionScheme
    var retainedMediaResult by remember { mutableStateOf(lastMediaResult) }
    if (lastMediaResult != null) {
        retainedMediaResult = lastMediaResult
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(MdSpacing.md),
        verticalArrangement = Arrangement.spacedBy(MdSpacing.md),
    ) {
        item(key = "media_studio_main") {
            Column(modifier = Modifier.fillMaxWidth()) {
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
                ) {
                    Column(
                        modifier = Modifier.padding(MdSpacing.md),
                        verticalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                    ) {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            ExpressiveIconContainer(icon = Icons.Rounded.Image)
                            Column {
                                Text(stringResource(R.string.media_local), style = MaterialTheme.typography.titleMedium)
                            Text(
                                stringResource(R.string.media_hint),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }

                    Text(
                        text = mediaSourceLabel?.let { stringResource(R.string.media_image, it) } ?: stringResource(R.string.media_empty),
                        style = MaterialTheme.typography.bodyMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                    ) {
                        FilledTonalButton(
                            onClick = onPickMediaImageLocal,
                            shapes = ButtonDefaults.shapes(),
                            modifier = Modifier.weight(1f),
                        ) {
                            Icon(Icons.Rounded.FolderOpen, contentDescription = null, modifier = Modifier.size(18.dp))
                            Text(stringResource(R.string.local_folder))
                        }
                        OutlinedButton(
                            onClick = onPickMediaImageSaf,
                            shapes = ButtonDefaults.shapes(),
                            modifier = Modifier.weight(1f),
                        ) {
                            Text(stringResource(R.string.media_gallery))
                        }
                    }

                    Text(stringResource(R.string.media_format), style = MaterialTheme.typography.labelLarge)
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                        verticalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                    ) {
                        PackageMediaPreset.entries.forEach { preset ->
                            FilterChip(
                                selected = selectedPreset == preset,
                                onClick = { selectedPreset = preset },
                                label = { Text(stringResource(preset.labelRes)) },
                            )
                        }
                    }

                    Text(stringResource(R.string.media_frame), style = MaterialTheme.typography.labelLarge)
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                        verticalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                    ) {
                        MediaScaleMode.entries.forEach { mode ->
                            FilterChip(
                                selected = selectedScale == mode,
                                onClick = { selectedScale = mode },
                                label = { Text(stringResource(mode.labelRes)) },
                            )
                        }
                    }

                    Text(stringResource(R.string.media_destination), style = MaterialTheme.typography.labelLarge)
                    if (mediaOutputSafUri != null) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(
                                stringResource(R.string.saf_destination, mediaOutputSafLabel ?: mediaOutputSafUri.toString()),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.weight(1f),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            TextButton(onClick = onClearMediaOutputSaf) { Text(stringResource(R.string.action_local)) }
                        }
                    } else {
                        OutlinedTextField(
                            value = localOutPath,
                            onValueChange = { localOutPath = it },
                            label = { Text(stringResource(R.string.output_folder)) },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                    ) {
                        OutlinedButton(
                            onClick = onPickMediaOutputDirLocal,
                            shapes = ButtonDefaults.shapes(),
                            modifier = Modifier.weight(1f),
                        ) {
                            Text(stringResource(R.string.local_folder))
                        }
                        OutlinedButton(
                            onClick = onPickMediaOutputDirSaf,
                            shapes = ButtonDefaults.shapes(),
                            modifier = Modifier.weight(1f),
                        ) {
                            Text(stringResource(R.string.action_saf_usb))
                        }
                    }

                    Button(
                        onClick = {
                            val dir = if (mediaOutputSafUri == null) File(localOutPath.trim().ifEmpty { defaultOutputDir }) else null
                            onGenerateMedia(mediaSourceFile, mediaSourceUri, selectedPreset, selectedScale, dir, mediaOutputSafUri)
                        },
                        enabled = !isGeneratingMedia && (mediaSourceFile != null || mediaSourceUri != null),
                        shapes = ButtonDefaults.shapes(),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        if (isGeneratingMedia) {
                            ContainedLoadingIndicator(modifier = Modifier.size(20.dp))
                            Spacer(Modifier.size(MdSpacing.sm))
                        }
                        Text(stringResource(R.string.media_generate, selectedPreset.fileName))
                    }
                }
            }

                AnimatedVisibility(
                    visible = lastMediaResult != null,
                    enter = PkgStudioMotion.revealEnter(reducedMotion, motionScheme),
                    exit = PkgStudioMotion.revealExit(reducedMotion, motionScheme),
                ) {
                    val result = retainedMediaResult
                    if (result != null) {
                        Column(modifier = Modifier.fillMaxWidth()) {
                            Spacer(Modifier.height(MdSpacing.md))
                            Card(
                                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer),
                            ) {
                                Column(
                                    modifier = Modifier.padding(MdSpacing.md),
                                    verticalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                                ) {
                                    Text(
                                        stringResource(R.string.media_generated, result.preset.fileName),
                                        style = MaterialTheme.typography.titleSmall,
                                    )
                                    Text(
                                        "${result.width}×${result.height} px • ${formatByteSize(result.bytesWritten)}",
                                        style = MaterialTheme.typography.bodySmall,
                                    )
                                    Text(
                                        result.outputPath,
                                        style = MaterialTheme.typography.labelSmall,
                                        fontFamily = FontFamily.Monospace,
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

@OptIn(ExperimentalMaterial3ExpressiveApi::class, ExperimentalLayoutApi::class)
@Composable
private fun IsoStudioTab(
    defaultOutputDir: String,
    isoInspection: RealIsoInspectionState?,
    isInspectingIso: Boolean,
    isoFilePath: String?,
    isoSafDocLabel: String?,
    isoSafDocUri: Uri?,
    isoSafPartTreeLabel: String?,
    isoSafPartTreeUri: Uri?,
    isoBuildFolderPath: String?,
    isoOutDirPath: String?,
    isoOutSafLabel: String?,
    isoOutSafUri: Uri?,
    isoDkeyLabel: String?,
    isoDkeyFile: File?,
    isoDkeyUri: Uri?,
    onPickIsoLocal: () -> Unit,
    onPickIsoSafDoc: () -> Unit,
    onPickIsoSafTree: () -> Unit,
    onInspectIso: (File?, Uri?, String, Uri?, String?, File?, Uri?) -> Unit,
    onPickIsoBuildFolder: () -> Unit,
    onPickIsoOutDirLocal: () -> Unit,
    onPickIsoOutDirSaf: () -> Unit,
    onClearIsoOutSaf: () -> Unit,
    onBuildIso: (File, File?, Uri?, String?, Boolean) -> Unit,
    onExtractIso: (File?, Uri?, Uri?, File?, Uri?, String?, String?, File?, Uri?) -> Unit,
    onSplitIso: (File?, Uri?, String, File?, Uri?) -> Unit,
    onJoinIso: (File?, Uri?, String?, File?, Uri?, String?) -> Unit,
    onPatchIsoVersion: (File?, Uri?, Uri?, String, File?, Uri?, String?) -> Unit,
    onPickDkeyLocal: () -> Unit,
    onPickDkeySaf: () -> Unit,
    onClearDkey: () -> Unit,
    onTransformIsoCrypto: (File?, Uri?, Uri?, File?, Uri?, String?, Boolean, String?, File?, Uri?, Boolean) -> Unit,
) {
    val context = LocalContext.current
    val defaultIso = stringResource(R.string.default_iso)
    var localIsoInput by rememberSaveable(isoFilePath) { mutableStateOf(isoFilePath.orEmpty()) }
    var buildFolderInput by rememberSaveable(isoBuildFolderPath) { mutableStateOf(isoBuildFolderPath.orEmpty()) }
    var buildOutName by rememberSaveable { mutableStateOf(defaultIso) }
    var buildSplitFat32 by rememberSaveable { mutableStateOf(false) }
    var outDirInput by rememberSaveable(isoOutDirPath) { mutableStateOf(isoOutDirPath ?: defaultOutputDir) }
    var keyHexInput by rememberSaveable { mutableStateOf("") }
    var patchVerInput by rememberSaveable { mutableStateOf("03.5500") }
    var encryptMode by rememberSaveable { mutableStateOf(false) }
    var cryptoSplitFat32 by rememberSaveable { mutableStateOf(false) }
    var isJoinMode by rememberSaveable { mutableStateOf(false) }
    var showAllEntries by rememberSaveable(isoInspection?.sourcePath) { mutableStateOf(false) }

    LaunchedEffect(buildFolderInput) {
        val name = File(buildFolderInput.trim()).name
        if (name.isNotBlank() && buildOutName == defaultIso) {
            buildOutName = "$name.iso"
        }
    }

    val activeLocalFile = remember(localIsoInput, isoSafDocUri) {
        if (isoSafDocUri == null) localIsoInput.trim().takeIf { it.isNotEmpty() }?.let(::File) else null
    }
    val activeSourceName = remember(isoSafDocLabel, activeLocalFile) {
        isoSafDocLabel ?: activeLocalFile?.name ?: defaultIso
    }
    val reducedMotion = rememberReducedMotion()
    val motionScheme = MaterialTheme.motionScheme
    var retainedIsoInspection by remember { mutableStateOf(isoInspection) }
    if (isoInspection != null) {
        retainedIsoInspection = isoInspection
    }
    val activeIsoEntries = isoInspection?.inspection?.entries.orEmpty()
    val listedIsoEntries = remember(activeIsoEntries, showAllEntries) {
        if (showAllEntries) activeIsoEntries.take(150) else activeIsoEntries.take(10)
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(MdSpacing.md),
        verticalArrangement = Arrangement.spacedBy(MdSpacing.md),
    ) {
        // 1) Seleção e Inspeção O(1) de ISO
        item(key = "iso_inspect_main") {
            Column(modifier = Modifier.fillMaxWidth()) {
                Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh)) {
                    Column(
                        modifier = Modifier.padding(MdSpacing.md),
                        verticalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                    ) {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            ExpressiveIconContainer(icon = Icons.Rounded.Album)
                            Column {
                                Text(stringResource(R.string.iso_inspect_title), style = MaterialTheme.typography.titleMedium)
                            Text(
                                stringResource(R.string.iso_hint),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }

                    if (isoSafDocUri != null) {
                        Text(
                            stringResource(R.string.iso_file_saf, isoSafDocLabel ?: isoSafDocUri),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        if (isoSafPartTreeUri != null) {
                            Text(
                                stringResource(R.string.iso_parts_saf, isoSafPartTreeLabel ?: isoSafPartTreeUri),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    } else {
                        OutlinedTextField(
                            value = localIsoInput,
                            onValueChange = { localIsoInput = it },
                            label = { Text(stringResource(R.string.iso_path)) },
                            singleLine = false,
                            maxLines = 2,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }

                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                        verticalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                    ) {
                        OutlinedButton(onClick = onPickIsoLocal, shapes = ButtonDefaults.shapes()) {
                            Text(stringResource(R.string.iso_local))
                        }
                        OutlinedButton(onClick = onPickIsoSafDoc, shapes = ButtonDefaults.shapes()) {
                            Text(stringResource(R.string.iso_open_saf))
                        }
                        OutlinedButton(onClick = onPickIsoSafTree, shapes = ButtonDefaults.shapes()) {
                            Text(stringResource(R.string.fat_parts_saf))
                        }
                    }

                    Button(
                        onClick = {
                            onInspectIso(
                                activeLocalFile,
                                isoSafDocUri,
                                activeSourceName,
                                isoSafPartTreeUri,
                                keyHexInput.trim().ifBlank { null },
                                isoDkeyFile,
                                isoDkeyUri,
                            )
                        },
                        enabled = !isInspectingIso && (activeLocalFile != null || isoSafDocUri != null),
                        shapes = ButtonDefaults.shapes(),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        if (isInspectingIso) {
                            ContainedLoadingIndicator(modifier = Modifier.size(20.dp))
                            Spacer(Modifier.size(MdSpacing.sm))
                        }
                        Text(stringResource(R.string.iso_inspect))
                    }
                }
            }

                // Card de resultado da inspeção ISO + ações rápidas (Extrair / Patch)
                AnimatedVisibility(
                    visible = isoInspection != null,
                    enter = PkgStudioMotion.revealEnter(reducedMotion, motionScheme),
                    exit = PkgStudioMotion.revealExit(reducedMotion, motionScheme),
                ) {
                    val activeIso = retainedIsoInspection
                    if (activeIso != null) {
                        val ins = activeIso.inspection
                        val iconBitmap by produceState<ImageBitmap?>(null, ins.icon0) {
                            value = withContext(Dispatchers.Default) {
                                decodeImageBitmapSampledOrNull(ins.icon0, 320, 176)
                            }
                        }
                        val pic1Bitmap by produceState<ImageBitmap?>(null, ins.pic1) {
                            value = withContext(Dispatchers.Default) {
                                decodeImageBitmapSampledOrNull(ins.pic1, 960, 540)
                            }
                        }
                        var retainedPic1Bitmap by remember { mutableStateOf(pic1Bitmap) }
                        if (pic1Bitmap != null) {
                            retainedPic1Bitmap = pic1Bitmap
                        }

                        Column(modifier = Modifier.fillMaxWidth()) {
                            Spacer(Modifier.height(MdSpacing.md))
                            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)) {
                                Column(
                                    modifier = Modifier.padding(MdSpacing.md),
                                    verticalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                                ) {
                                    AnimatedVisibility(
                                        visible = pic1Bitmap != null,
                                        enter = PkgStudioMotion.revealEnter(reducedMotion, motionScheme),
                                        exit = PkgStudioMotion.revealExit(reducedMotion, motionScheme),
                                    ) {
                                        val banner = retainedPic1Bitmap
                                        if (banner != null) {
                                            Image(
                                                bitmap = banner,
                                                contentDescription = stringResource(R.string.iso_banner),
                                                contentScale = ContentScale.Crop,
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .aspectRatio(16f / 9f)
                                                    .clip(RoundedCornerShape(12.dp)),
                                            )
                                        }
                                    }
                                    Row(
                                        horizontalArrangement = Arrangement.spacedBy(MdSpacing.md),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        iconBitmap?.let { icon ->
                                            Surface(
                                                shape = RoundedCornerShape(10.dp),
                                                modifier = Modifier.size(width = 80.dp, height = 44.dp),
                                            ) {
                                                Image(bitmap = icon, contentDescription = null, contentScale = ContentScale.Crop)
                                            }
                                        }
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(
                                                ins.sfo?.title?.ifBlank { null } ?: ins.volumeId.ifBlank { activeIso.sourceName },
                                                style = MaterialTheme.typography.titleMedium,
                                            )
                                            Text(
                                                stringResource(R.string.iso_summary, ins.discId.ifBlank { stringResource(R.string.no_disc_id) }, stringResource(if (ins.isEncrypted) R.string.iso_encrypted else R.string.iso_plain)),
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                        }
                                    }
                                    FlowRow(
                                        horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                                        verticalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                                    ) {
                                        AssistChip(onClick = {}, label = { Text(formatByteSize(ins.totalSize)) })
                                        AssistChip(onClick = {}, label = { Text(stringResource(R.string.file_count, ins.fileCount)) })
                                        if (ins.partCount > 1) AssistChip(onClick = {}, label = { Text(stringResource(R.string.iso_parts, ins.partCount)) })
                                        ins.sfo?.systemVer?.let { AssistChip(onClick = {}, label = { Text(stringResource(R.string.iso_system, it)) }) }
                                        if (ins.hasJoliet) AssistChip(onClick = {}, label = { Text(stringResource(R.string.iso_joliet)) })
                                    }

                                    HorizontalDivider()
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Text(stringResource(R.string.iso_files, ins.entries.size), style = MaterialTheme.typography.labelLarge)
                                        TextButton(onClick = { showAllEntries = !showAllEntries }) {
                                            Text(if (showAllEntries) stringResource(R.string.iso_summary_action) else stringResource(R.string.iso_all))
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        if (listedIsoEntries.isNotEmpty()) {
            itemsIndexed(
                items = listedIsoEntries,
                key = { idx, e -> "iso_entry:$idx:${e.path}" },
                contentType = { _, _ -> "iso_entry" },
            ) { _, entry ->
                Surface(
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    shape = RoundedCornerShape(8.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = if (entry.isDirectory) stringResource(R.string.iso_folder, entry.path) else "${entry.path} (${formatByteSize(entry.size)})",
                        style = MaterialTheme.typography.labelSmall,
                        fontFamily = FontFamily.Monospace,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(horizontal = MdSpacing.sm, vertical = 4.dp),
                    )
                }
            }
            if (activeIsoEntries.size > listedIsoEntries.size) {
                item(key = "iso_entries_truncated", contentType = "iso_entries_notice") {
                    Text(
                        text = stringResource(R.string.iso_count, listedIsoEntries.size, activeIsoEntries.size),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }

        // 2) Pasta de destino compartilhada para saídas ISO
        item {
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)) {
                Column(
                    modifier = Modifier.padding(MdSpacing.md),
                    verticalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                ) {
                    Text(stringResource(R.string.iso_output), style = MaterialTheme.typography.titleSmall)
                    if (isoOutSafUri != null) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                stringResource(R.string.saf_destination, isoOutSafLabel ?: isoOutSafUri),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.weight(1f),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            TextButton(onClick = onClearIsoOutSaf) { Text(stringResource(R.string.action_local)) }
                        }
                    } else {
                        OutlinedTextField(
                            value = outDirInput,
                            onValueChange = { outDirInput = it },
                            label = { Text(stringResource(R.string.iso_local_output)) },
                            singleLine = false,
                            maxLines = 2,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                    ) {
                        OutlinedButton(
                            onClick = onPickIsoOutDirLocal,
                            shapes = ButtonDefaults.shapes(),
                            modifier = Modifier.weight(1f),
                        ) { Text(stringResource(R.string.local_folder)) }
                        OutlinedButton(
                            onClick = onPickIsoOutDirSaf,
                            shapes = ButtonDefaults.shapes(),
                            modifier = Modifier.weight(1f),
                        ) { Text(stringResource(R.string.action_saf_usb)) }
                    }

                    Button(
                        onClick = {
                            val localDir = if (isoOutSafUri == null) {
                                File(outDirInput.trim().ifEmpty { defaultOutputDir }, context.getString(R.string.default_iso_extracted, activeSourceName.substringBeforeLast('.')))
                            } else null
                            onExtractIso(
                                activeLocalFile,
                                isoSafDocUri,
                                isoSafPartTreeUri,
                                localDir,
                                isoOutSafUri,
                                context.getString(R.string.default_iso_extracted, activeSourceName.substringBeforeLast('.')),
                                keyHexInput.trim().ifBlank { null },
                                isoDkeyFile,
                                isoDkeyUri,
                            )
                        },
                        enabled = activeLocalFile != null || isoSafDocUri != null,
                        shapes = ButtonDefaults.shapes(),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(stringResource(R.string.iso_extract))
                    }
                }
            }
        }

        // 3) Pasta -> ISO
        item {
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)) {
                Column(
                    modifier = Modifier.padding(MdSpacing.md),
                    verticalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                ) {
                    Text(stringResource(R.string.iso_build), style = MaterialTheme.typography.titleMedium)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        OutlinedTextField(
                            value = buildFolderInput,
                            onValueChange = { buildFolderInput = it },
                            label = { Text(stringResource(R.string.iso_content)) },
                            singleLine = false,
                            maxLines = 2,
                            modifier = Modifier.weight(1f),
                        )
                        OutlinedButton(onClick = onPickIsoBuildFolder, shapes = ButtonDefaults.shapes()) {
                            Text(stringResource(R.string.folder))
                        }
                    }
                    OutlinedTextField(
                        value = buildOutName,
                        onValueChange = { buildOutName = it },
                        label = { Text(stringResource(R.string.iso_file_name)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            stringResource(R.string.iso_split),
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.weight(1f),
                        )
                        Switch(checked = buildSplitFat32, onCheckedChange = { buildSplitFat32 = it })
                    }
                    Button(
                        onClick = {
                            val outName = buildOutName.trim().let { if (it.endsWith(".iso", true)) it else "$it.iso" }
                            val localOut = if (isoOutSafUri == null) File(outDirInput.trim().ifEmpty { defaultOutputDir }, outName) else null
                            onBuildIso(File(buildFolderInput.trim()), localOut, isoOutSafUri, outName, buildSplitFat32)
                        },
                        enabled = buildFolderInput.isNotBlank() && buildOutName.isNotBlank(),
                        shapes = ButtonDefaults.shapes(),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(stringResource(R.string.iso_create))
                    }
                }
            }
        }

        // 4) Dividir / Juntar FAT32 (.iso.0+) e Patch de versão mínima PARAM.SFO
        item {
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)) {
                Column(
                    modifier = Modifier.padding(MdSpacing.md),
                    verticalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                ) {
                    Row(horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm), verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Rounded.ContentCut, contentDescription = null)
                        Text(stringResource(R.string.iso_fat), style = MaterialTheme.typography.titleMedium)
                    }
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs)) {
                        TonalToggleButton(
                            checked = !isJoinMode,
                            onCheckedChange = { if (it) isJoinMode = false },
                            shapes = ButtonGroupDefaults.connectedLeadingButtonShapes(),
                            modifier = Modifier.weight(1f),
                        ) { Text(stringResource(R.string.iso_split_action), maxLines = 1, overflow = TextOverflow.Ellipsis) }
                        TonalToggleButton(
                            checked = isJoinMode,
                            onCheckedChange = { if (it) isJoinMode = true },
                            shapes = ButtonGroupDefaults.connectedTrailingButtonShapes(),
                            modifier = Modifier.weight(1f),
                        ) { Text(stringResource(R.string.iso_join_action), maxLines = 1, overflow = TextOverflow.Ellipsis) }
                    }
                    OutlinedButton(
                        onClick = {
                            if (!isJoinMode) {
                                val base = if (isoOutSafUri == null) File(outDirInput.trim().ifEmpty { defaultOutputDir }, activeSourceName) else null
                                onSplitIso(activeLocalFile, isoSafDocUri, activeSourceName, base, isoOutSafUri)
                            } else {
                                val outName = activeSourceName.substringBeforeLast('.')
                                    .let { if (it.endsWith(".iso", true)) it else context.getString(R.string.default_iso_joined, activeSourceName) }
                                val dest = if (isoOutSafUri == null) File(outDirInput.trim().ifEmpty { defaultOutputDir }, outName) else null
                                val safTreeForJoin = if (isoSafDocUri != null) isoSafPartTreeUri else null
                                onJoinIso(activeLocalFile, safTreeForJoin, activeSourceName, dest, isoOutSafUri, outName)
                            }
                        },
                        enabled = (activeLocalFile != null || isoSafDocUri != null),
                        shapes = ButtonDefaults.shapes(),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(if (!isJoinMode) stringResource(R.string.iso_start_split) else stringResource(R.string.iso_start_join))
                    }

                    HorizontalDivider()
                    Row(horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm), verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Rounded.SystemUpdateAlt, contentDescription = null)
                        Text(stringResource(R.string.iso_patch), style = MaterialTheme.typography.titleSmall)
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs)) {
                        listOf("03.5500", "04.2100", "04.8000").forEach { v ->
                            FilterChip(selected = patchVerInput == v, onClick = { patchVerInput = v }, label = { Text(v) })
                        }
                    }
                    OutlinedTextField(
                        value = patchVerInput,
                        onValueChange = { patchVerInput = it },
                        label = { Text(stringResource(R.string.iso_target)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm)) {
                        OutlinedButton(
                            onClick = { onPatchIsoVersion(activeLocalFile, null, null, patchVerInput.trim(), null, null, null) },
                            enabled = activeLocalFile != null && patchVerInput.isNotBlank(),
                            shapes = ButtonDefaults.shapes(),
                            modifier = Modifier.weight(1f),
                        ) { Text(stringResource(R.string.iso_apply)) }
                        Button(
                            onClick = {
                                val outName = "${activeSourceName.substringBeforeLast('.')}_v${patchVerInput.trim()}.iso"
                                val localCopy = if (isoOutSafUri == null) File(outDirInput.trim().ifEmpty { defaultOutputDir }, outName) else null
                                onPatchIsoVersion(activeLocalFile, isoSafDocUri, isoSafPartTreeUri, patchVerInput.trim(), localCopy, isoOutSafUri, outName)
                            },
                            enabled = (activeLocalFile != null || isoSafDocUri != null) && patchVerInput.isNotBlank(),
                            shapes = ButtonDefaults.shapes(),
                            modifier = Modifier.weight(1f),
                        ) { Text(stringResource(R.string.iso_save)) }
                    }
                }
            }
        }

        // 5) Criptografar / Descriptografar ISO com chave externa (.dkey / 32 hex)
        item {
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh)) {
                Column(
                    modifier = Modifier.padding(MdSpacing.md),
                    verticalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                ) {
                    Row(horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm), verticalAlignment = Alignment.CenterVertically) {
                        Icon(if (encryptMode) Icons.Rounded.Lock else Icons.Rounded.LockOpen, contentDescription = null)
                        Text(stringResource(R.string.iso_cipher), style = MaterialTheme.typography.titleMedium)
                    }
                    Text(
                        stringResource(R.string.iso_key_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs)) {
                        TonalToggleButton(
                            checked = !encryptMode,
                            onCheckedChange = { if (it) encryptMode = false },
                            shapes = ButtonGroupDefaults.connectedLeadingButtonShapes(),
                            modifier = Modifier.weight(1f),
                        ) { Text(stringResource(R.string.iso_decrypt), maxLines = 1, overflow = TextOverflow.Ellipsis) }
                        TonalToggleButton(
                            checked = encryptMode,
                            onCheckedChange = { if (it) encryptMode = true },
                            shapes = ButtonGroupDefaults.connectedTrailingButtonShapes(),
                            modifier = Modifier.weight(1f),
                        ) { Text(stringResource(R.string.iso_encrypt), maxLines = 1, overflow = TextOverflow.Ellipsis) }
                    }
                    OutlinedTextField(
                        value = keyHexInput,
                        onValueChange = { keyHexInput = it },
                        label = { Text(stringResource(R.string.iso_key)) },
                        leadingIcon = { Icon(Icons.Rounded.Key, contentDescription = null) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        OutlinedButton(onClick = onPickDkeyLocal, shapes = ButtonDefaults.shapes()) {
                            Text(stringResource(R.string.iso_local_key))
                        }
                        OutlinedButton(onClick = onPickDkeySaf, shapes = ButtonDefaults.shapes()) {
                            Text(stringResource(R.string.iso_saf_key))
                        }
                        if (isoDkeyLabel != null) {
                            Text(
                                text = isoDkeyLabel,
                                style = MaterialTheme.typography.labelSmall,
                                modifier = Modifier.weight(1f),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            TextButton(onClick = onClearDkey) { Text(stringResource(R.string.action_clear)) }
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            stringResource(R.string.iso_split_output),
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.weight(1f),
                        )
                        Switch(checked = cryptoSplitFat32, onCheckedChange = { cryptoSplitFat32 = it })
                    }
                    Button(
                        onClick = {
                            val suffix = context.getString(if (encryptMode) R.string.default_iso_encrypted else R.string.default_iso_decrypted)
                            val outName = "${activeSourceName.substringBeforeLast('.')}$suffix"
                            val localOut = if (isoOutSafUri == null) File(outDirInput.trim().ifEmpty { defaultOutputDir }, outName) else null
                            onTransformIsoCrypto(
                                activeLocalFile,
                                isoSafDocUri,
                                isoSafPartTreeUri,
                                localOut,
                                isoOutSafUri,
                                outName,
                                cryptoSplitFat32,
                                keyHexInput.trim().ifBlank { null },
                                isoDkeyFile,
                                isoDkeyUri,
                                encryptMode,
                            )
                        },
                        enabled = (activeLocalFile != null || isoSafDocUri != null) &&
                            (keyHexInput.isNotBlank() || isoDkeyFile != null || isoDkeyUri != null),
                        shapes = ButtonDefaults.shapes(),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(if (encryptMode) stringResource(R.string.iso_encrypt_action) else stringResource(R.string.iso_decrypt_action))
                    }
                }
            }
        }
    }
}
