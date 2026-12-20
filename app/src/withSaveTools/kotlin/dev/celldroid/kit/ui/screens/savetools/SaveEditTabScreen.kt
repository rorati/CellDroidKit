package dev.celldroid.kit.ui.screens.savetools

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ManageSearch
import androidx.compose.material.icons.rounded.AutoFixHigh
import androidx.compose.material.icons.rounded.Code
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.FileDownload
import androidx.compose.material.icons.rounded.FileOpen
import androidx.compose.material.icons.rounded.FileUpload
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.celldroid.kit.R
import dev.celldroid.kit.save.SaveKeySlot
import dev.celldroid.kit.save.SaveVaultStatus
import dev.celldroid.kit.ui.components.CellDroidCardTokens
import dev.celldroid.kit.ui.theme.MdSpacing
import dev.celldroid.save.SavePatchLanguage
import dev.celldroid.save.SavePatchUnsupportedReason
import java.util.Locale

@OptIn(ExperimentalMaterial3ExpressiveApi::class, ExperimentalLayoutApi::class)
@Composable
fun SaveEditTabScreen(
    session: SaveToolsSessionState,
    vaultStatus: SaveVaultStatus,
    onOpenKeysSettings: () -> Unit = {},
    onOpenSfoEditor: () -> Unit,
    onOpenHexEditor: () -> Unit,
    onOpenValueScanner: () -> Unit,
    onToggleMediaAutoResize: (Boolean) -> Unit,
    onPickIcon0: () -> Unit,
    onPickPic1: () -> Unit,
    onSelectPayloadForExport: (String) -> Unit,
    onExportPayload: () -> Unit,
    onPickEditedPayload: () -> Unit,
    onPickSavePatch: () -> Unit,
    onToggleInjectHostVars: (Boolean) -> Unit,
    onTogglePatchEntry: (String) -> Unit,
    onSelectPatchOption: (tag: String, hexValue: String) -> Unit,
    onRunPatchDryRun: () -> Unit,
    onApplyPatch: () -> Unit,
    contentBottomPadding: Dp = 160.dp,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    val openSave = session.openSave
    val hasOpenFolder = openSave?.workingDir != null
    val pfd = openSave?.pfdInspection
    val hasProtectedEntries = pfd?.activeEntries?.any { it.isProtected } == true
    val openDirUpper = openSave?.workingDir?.name?.uppercase(Locale.ROOT)
    val hasMatchingTitleKey = session.hasManualTitleKey || (
        openDirUpper != null && vaultStatus.secureFileIdPrefixes.any { prefix ->
            val basePrefix = prefix.substringBefore(':').uppercase(Locale.ROOT)
            openDirUpper.startsWith(basePrefix)
        }
        )
    val showPfdKeysCallout = pfd != null && (
        !vaultStatus.hasCorePfdKeys ||
            !vaultStatus.presentKeySlots.contains(SaveKeySlot.PFD_DISC_HASH_20) ||
            (hasProtectedEntries && (!vaultStatus.presentKeySlots.contains(SaveKeySlot.PFD_ENTRY_PAD_4) || !hasMatchingTitleKey))
        )

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(
            start = MdSpacing.md,
            end = MdSpacing.md,
            top = MdSpacing.sm,
            bottom = maxOf(contentBottomPadding, 160.dp),
        ),
        verticalArrangement = Arrangement.spacedBy(MdSpacing.md),
    ) {
        if (showPfdKeysCallout) {
            item(key = "edit_pfd_keys_callout") {
                MissingRequirementCallout(
                    hint = stringResource(R.string.save_edit_pfd_keys_banner),
                    ctaLabel = stringResource(R.string.save_cta_open_keys),
                    onCta = onOpenKeysSettings,
                )
            }
        }

        // 1. Sub-telas dedicadas: Editor PARAM.SFO (#34), Editor Hexadecimal (#39) e Scanner Multi-Snapshot (#40 & #42)
        item(key = "edit_subscreens_card") {
            Surface(
                shape = RoundedCornerShape(CellDroidCardTokens.OuterCorner),
                color = CellDroidCardTokens.cardFill(),
                border = CellDroidCardTokens.cardBorder(accent = true),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(MdSpacing.md),
                    verticalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                ) {
                    Text(
                        text = stringResource(R.string.save_edit_tools_title),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )

                    EditToolLauncherTile(
                        icon = Icons.Rounded.Edit,
                        title = stringResource(R.string.save_edit_sfo_cta),
                        subtitle = stringResource(R.string.save_edit_sfo_desc),
                        enabled = openSave?.sfoSummary != null,
                        onClick = onOpenSfoEditor,
                    )
                    EditToolLauncherTile(
                        icon = Icons.Rounded.Code,
                        title = stringResource(R.string.save_edit_hex_cta),
                        subtitle = stringResource(R.string.save_edit_hex_desc),
                        enabled = true,
                        onClick = onOpenHexEditor,
                    )
                    EditToolLauncherTile(
                        icon = Icons.AutoMirrored.Rounded.ManageSearch,
                        title = stringResource(R.string.save_edit_scanner_cta),
                        subtitle = stringResource(R.string.save_edit_scanner_desc),
                        enabled = true,
                        onClick = onOpenValueScanner,
                    )
                }
            }
        }

        // 2. Motor de Cheats & Patches `.savepatch` + Dry-Run + Variáveis BSD (Funções #36, #37 e #41)
        item(key = "edit_patch_engine_card") {
            Surface(
                shape = RoundedCornerShape(CellDroidCardTokens.OuterCorner),
                color = CellDroidCardTokens.cardFill(),
                border = CellDroidCardTokens.cardBorder(),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(MdSpacing.md),
                    verticalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                ) {
                    Text(
                        text = stringResource(R.string.save_patch_card_title),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                        verticalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                    ) {
                        Button(
                            onClick = onPickSavePatch,
                            shapes = ButtonDefaults.shapes(),
                            modifier = Modifier.heightIn(min = MdSpacing.minTouchTarget),
                        ) {
                            Icon(Icons.Rounded.FileOpen, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(
                                text = stringResource(R.string.save_patch_import_cta),
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }

                    session.loadedPatchFile?.let { pf ->
                        Text(
                            text = pf.name,
                            style = MaterialTheme.typography.labelLarge,
                            color = scheme.primary,
                        )
                    }

                    val patch = session.loadedPatch
                    if (patch != null) {
                        if (patch.headers.isNotEmpty()) {
                            Text(
                                text = patch.headers.take(3).joinToString(" · "),
                                style = MaterialTheme.typography.bodySmall,
                                color = scheme.onSurfaceVariant,
                            )
                        }

                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                text = stringResource(R.string.save_patch_host_vars_toggle),
                                style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier.weight(1f),
                            )
                            Switch(
                                checked = session.injectPatchHostVars,
                                onCheckedChange = onToggleInjectHostVars,
                            )
                        }

                        if (patch.options.isNotEmpty()) {
                            HorizontalDivider()
                            patch.options.forEach { (tag, opts) ->
                                val cleanOptionHeader = tag.trim().removePrefix("{").removeSuffix("}").trim()
                                Text(
                                    text = cleanOptionHeader,
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    color = scheme.primary,
                                )
                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                                    verticalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                                ) {
                                    opts.forEach { opt ->
                                        FilterChip(
                                            selected = session.selectedPatchChoices[tag] == opt.hex,
                                            onClick = { onSelectPatchOption(tag, opt.hex) },
                                            label = { Text("${opt.label} (${opt.hex})") },
                                        )
                                    }
                                }
                            }
                        }

                        HorizontalDivider()
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            patch.entries.forEach { entry ->
                                val isUnsupported = entry.unsupportedReason == SavePatchUnsupportedReason.MICROPYTHON_V1
                                val checked = entry.required || entry.name in session.selectedPatchNames
                                Surface(
                                    shape = RoundedCornerShape(12.dp),
                                    color = scheme.surfaceContainerLow,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(12.dp))
                                        .clickable(enabled = !entry.required && !isUnsupported) {
                                            onTogglePatchEntry(entry.name)
                                        },
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = MdSpacing.xs, vertical = 6.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                                    ) {
                                        Checkbox(
                                            checked = checked && !isUnsupported,
                                            onCheckedChange = { onTogglePatchEntry(entry.name) },
                                            enabled = !entry.required && !isUnsupported,
                                        )
                                        Column(modifier = Modifier.weight(1f)) {
                                            val cleanGroup = entry.group
                                                ?.trim()
                                                ?.removePrefix("{")
                                                ?.removeSuffix("}")
                                                ?.trim()
                                                ?.takeIf { it.isNotEmpty() }
                                            val prefix = cleanGroup?.let { "$it · " }.orEmpty()
                                            Text(
                                                text = "$prefix${entry.name}",
                                                style = MaterialTheme.typography.bodyMedium,
                                                fontWeight = FontWeight.Medium,
                                            )
                                            Text(
                                                text = "${savePatchLanguageLabel(entry.language)} · ${entry.targetFile.ifBlank { "*" }}",
                                                style = MaterialTheme.typography.labelSmall,
                                                fontFamily = FontFamily.Monospace,
                                                color = scheme.onSurfaceVariant,
                                            )
                                        }
                                        if (entry.required) {
                                            SaveNeutralBadge(text = stringResource(R.string.save_patch_required_tag), accent = true)
                                        }
                                        if (isUnsupported) {
                                            SaveNeutralBadge(text = stringResource(R.string.save_patch_python_unsupported))
                                        }
                                    }
                                }
                            }
                        }

                        session.patchDryRunResult?.let { dry ->
                            Surface(
                                shape = RoundedCornerShape(MdSpacing.sm),
                                color = scheme.secondaryContainer,
                                contentColor = scheme.onSecondaryContainer,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Column(
                                    modifier = Modifier.padding(MdSpacing.sm),
                                    verticalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    Text(
                                        text = stringResource(
                                            R.string.save_patch_dryrun_summary,
                                            dry.changedBytes,
                                            dry.diffs.size,
                                        ),
                                        style = MaterialTheme.typography.labelLarge,
                                        fontWeight = FontWeight.SemiBold,
                                    )
                                    dry.diffs.take(8).forEach { d ->
                                        val beforeHex = d.before.take(8).joinToString("") { "%02X".format(it) }
                                        val afterHex = d.after.take(8).joinToString("") { "%02X".format(it) }
                                        Text(
                                            text = "${d.targetFile} @ 0x${d.offset.toString(16).uppercase()}: $beforeHex → $afterHex",
                                            style = MaterialTheme.typography.labelSmall,
                                            fontFamily = FontFamily.Monospace,
                                        )
                                    }
                                }
                            }
                        }

                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                            verticalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                        ) {
                            FilledTonalButton(
                                onClick = onRunPatchDryRun,
                                enabled = hasOpenFolder && !session.isBusy,
                                shapes = ButtonDefaults.shapes(),
                            ) {
                                Icon(Icons.Rounded.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text(stringResource(R.string.save_patch_dryrun_cta))
                            }
                            Button(
                                onClick = onApplyPatch,
                                enabled = hasOpenFolder && !session.isBusy,
                                shapes = ButtonDefaults.shapes(),
                            ) {
                                Icon(Icons.Rounded.AutoFixHigh, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text(stringResource(R.string.save_patch_apply_cta))
                            }
                        }
                    }
                }
            }
        }

        // 3. Substituição de mídia não criptografada ICON0.PNG / PIC1.PNG (Função #35)
        item(key = "edit_media_card") {
            Surface(
                shape = RoundedCornerShape(CellDroidCardTokens.OuterCorner),
                color = CellDroidCardTokens.cardFill(),
                border = CellDroidCardTokens.cardBorder(),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(MdSpacing.md),
                    verticalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                ) {
                    Text(
                        text = stringResource(R.string.save_edit_media_title),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = stringResource(R.string.save_edit_media_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = scheme.onSurfaceVariant,
                    )
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = stringResource(R.string.save_edit_media_autoresize),
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.weight(1f),
                        )
                        Switch(
                            checked = session.mediaAutoResize,
                            onCheckedChange = onToggleMediaAutoResize,
                        )
                    }
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                        verticalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                    ) {
                        FilledTonalButton(
                            onClick = onPickIcon0,
                            enabled = hasOpenFolder && !session.isBusy,
                            shapes = ButtonDefaults.shapes(),
                        ) {
                            Icon(Icons.Rounded.Image, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(stringResource(R.string.save_edit_media_icon0_cta))
                        }
                        FilledTonalButton(
                            onClick = onPickPic1,
                            enabled = hasOpenFolder && !session.isBusy,
                            shapes = ButtonDefaults.shapes(),
                        ) {
                            Icon(Icons.Rounded.Image, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(stringResource(R.string.save_edit_media_pic1_cta))
                        }
                    }
                }
            }
        }

        // 4. Modo Avançado: Exportar payload interno e reimportar editado (Função #38)
        item(key = "edit_adv_payload_card") {
            Surface(
                shape = RoundedCornerShape(CellDroidCardTokens.OuterCorner),
                color = CellDroidCardTokens.cardFill(),
                border = CellDroidCardTokens.cardBorder(),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(MdSpacing.md),
                    verticalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                ) {
                    Text(
                        text = stringResource(R.string.save_edit_adv_title),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = stringResource(R.string.save_edit_adv_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = scheme.onSurfaceVariant,
                    )
                    val fileEntries = openSave?.entries?.filter { !it.isDirectory }.orEmpty()
                    if (fileEntries.isNotEmpty()) {
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                            verticalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                        ) {
                            fileEntries.take(12).forEach { entry ->
                                FilterChip(
                                    selected = session.selectedPayloadForExport == entry.relativePath,
                                    onClick = { onSelectPayloadForExport(entry.relativePath) },
                                    label = {
                                        Text(
                                            text = entry.relativePath,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    },
                                )
                            }
                        }
                    }
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                        verticalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                    ) {
                        Button(
                            onClick = onExportPayload,
                            enabled = hasOpenFolder && fileEntries.isNotEmpty() && !session.isBusy,
                            shapes = ButtonDefaults.shapes(),
                        ) {
                            Icon(Icons.Rounded.FileDownload, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(stringResource(R.string.save_edit_adv_export_cta))
                        }
                        OutlinedButton(
                            onClick = onPickEditedPayload,
                            enabled = hasOpenFolder && fileEntries.isNotEmpty() && !session.isBusy,
                            shapes = ButtonDefaults.shapes(),
                        ) {
                            Icon(Icons.Rounded.FileUpload, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(stringResource(R.string.save_edit_adv_import_cta))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun EditToolLauncherTile(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    title: String,
    subtitle: String,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    Surface(
        onClick = onClick,
        enabled = enabled,
        shape = RoundedCornerShape(14.dp),
        color = scheme.surfaceContainerLow,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(MdSpacing.sm),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm),
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = if (enabled) scheme.primary else scheme.onSurfaceVariant,
                modifier = Modifier.size(24.dp),
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = scheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun savePatchLanguageLabel(lang: SavePatchLanguage): String = when (lang) {
    SavePatchLanguage.BSD -> stringResource(R.string.save_patch_lang_bsd)
    SavePatchLanguage.SW -> stringResource(R.string.save_patch_lang_sw)
    SavePatchLanguage.INFO -> stringResource(R.string.save_patch_lang_info)
    SavePatchLanguage.PYTHON -> stringResource(R.string.save_patch_lang_python)
}
