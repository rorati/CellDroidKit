package dev.celldroid.kit.ui.screens.savetools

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
import androidx.compose.material.icons.rounded.Archive
import androidx.compose.material.icons.rounded.CloudDownload
import androidx.compose.material.icons.rounded.CloudUpload
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Restore
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material.icons.rounded.Usb
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.celldroid.kit.R
import dev.celldroid.kit.model.ConsoleProfile
import dev.celldroid.kit.model.formatByteSize
import dev.celldroid.kit.net.RemoteSaveCategory
import dev.celldroid.kit.save.SaveVaultStatus
import dev.celldroid.kit.ui.components.CellDroidCardTokens
import dev.celldroid.kit.ui.theme.MdSpacing

@OptIn(ExperimentalMaterial3ExpressiveApi::class, ExperimentalLayoutApi::class)
@Composable
fun SaveBackupTabScreen(
    session: SaveToolsSessionState,
    vaultStatus: SaveVaultStatus,
    activeConsole: ConsoleProfile?,
    consoleOnline: Boolean,
    onOpenKeysSettings: () -> Unit,
    onOpenConsoleConnect: () -> Unit,
    onDismissPendingTransactions: () -> Unit,
    onBackupOpenSave: () -> Unit,
    onPickFolderToBackup: () -> Unit,
    onPickZipToVerify: () -> Unit,
    onPickZipToRestore: () -> Unit,
    onExportAnonymousZip: () -> Unit,
    onRestoreAutoBackup: (SaveAutoBackupItemUi) -> Unit,
    onPickBulkBackupFolder: () -> Unit,
    onPickBulkResignFolder: () -> Unit,
    onExportUsbSaf: () -> Unit,
    onLoadRemoteUsers: () -> Unit,
    onSelectRemoteUser: (String) -> Unit,
    onSelectRemoteCategory: (RemoteSaveCategory) -> Unit,
    onFtpBulkBackupUser: () -> Unit,
    onFtpRestoreOpenSave: () -> Unit,
    contentBottomPadding: Dp = 160.dp,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    val hasOpenFolder = session.openSave?.workingDir != null
    val hasOpenAny = session.openSave != null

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
        // Banner de transações pendentes e registros corrompidos do SaveTransactionJournal (M10)
        if (session.pendingTransactions.isNotEmpty()) {
            item(key = "backup_pending_tx") {
                Surface(
                    shape = RoundedCornerShape(CellDroidCardTokens.OuterCorner),
                    color = scheme.secondaryContainer,
                    contentColor = scheme.onSecondaryContainer,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(MdSpacing.md),
                        verticalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                        ) {
                            Icon(Icons.Rounded.Warning, contentDescription = null, modifier = Modifier.size(18.dp))
                            Text(
                                text = stringResource(R.string.save_tx_pending_title, session.pendingTransactions.size),
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.weight(1f),
                            )
                            TextButton(onClick = onDismissPendingTransactions, shapes = ButtonDefaults.shapes()) {
                                Text(stringResource(R.string.save_tx_dismiss_all))
                            }
                        }
                        Text(
                            text = stringResource(R.string.save_tx_pending_body),
                            style = MaterialTheme.typography.bodySmall,
                        )
                        session.pendingTransactions.take(4).forEach { tx ->
                            val cleanTarget = SaveToolsController.sanitizeInternalStoragePaths(tx.targetIdentifier)
                            Text(
                                text = "${tx.kind} · ${tx.phase} · $cleanTarget",
                                style = MaterialTheme.typography.labelSmall,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        }

        if (session.corruptedTransactionIds.isNotEmpty()) {
            item(key = "backup_corrupted_tx") {
                Surface(
                    shape = RoundedCornerShape(CellDroidCardTokens.OuterCorner),
                    color = scheme.errorContainer,
                    contentColor = scheme.onErrorContainer,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(MdSpacing.md),
                        verticalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                        ) {
                            Icon(Icons.Rounded.Warning, contentDescription = null, modifier = Modifier.size(18.dp))
                            Text(
                                text = stringResource(
                                    R.string.save_backup_corrupted_tx_banner,
                                    session.corruptedTransactionIds.size,
                                    session.corruptedTransactionIds.take(3).joinToString(", "),
                                ),
                                style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier.weight(1f),
                            )
                            TextButton(onClick = onDismissPendingTransactions, shapes = ButtonDefaults.shapes()) {
                                Text(stringResource(R.string.save_tx_dismiss_all))
                            }
                        }
                    }
                }
            }
        }

        // 1. Backup `.zip` Verificado com SHA-256 + Restauração (Funções #15 e #16)
        item(key = "backup_zip_card") {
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
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = stringResource(R.string.save_backup_zip_card_title),
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.weight(1f),
                        )
                        SaveNeutralBadge(text = stringResource(R.string.save_req_no_key), accent = true)
                    }
                    Text(
                        text = stringResource(R.string.save_backup_zip_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = scheme.onSurfaceVariant,
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                        verticalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                    ) {
                        Button(
                            onClick = onBackupOpenSave,
                            enabled = hasOpenFolder && !session.isBusy,
                            shapes = ButtonDefaults.shapes(),
                            modifier = Modifier.heightIn(min = MdSpacing.minTouchTarget),
                        ) {
                            Icon(Icons.Rounded.Archive, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(stringResource(R.string.save_backup_create_now_cta))
                        }
                        FilledTonalButton(
                            onClick = onPickFolderToBackup,
                            enabled = !session.isBusy,
                            shapes = ButtonDefaults.shapes(),
                            modifier = Modifier.heightIn(min = MdSpacing.minTouchTarget),
                        ) {
                            Icon(Icons.Rounded.FolderOpen, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(stringResource(R.string.save_backup_pick_folder_cta))
                        }
                        OutlinedButton(
                            onClick = onPickZipToVerify,
                            enabled = !session.isBusy,
                            shapes = ButtonDefaults.shapes(),
                            modifier = Modifier.heightIn(min = MdSpacing.minTouchTarget),
                        ) {
                            Icon(Icons.Rounded.Security, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(stringResource(R.string.save_backup_verify_zip_cta))
                        }
                        OutlinedButton(
                            onClick = onPickZipToRestore,
                            enabled = !session.isBusy,
                            shapes = ButtonDefaults.shapes(),
                            modifier = Modifier.heightIn(min = MdSpacing.minTouchTarget),
                        ) {
                            Icon(Icons.Rounded.Restore, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(stringResource(R.string.save_backup_restore_zip_cta))
                        }
                    }

                    session.lastVerifiedManifest?.let { manifest ->
                        Text(
                            text = stringResource(
                                R.string.save_msg_backup_verified,
                                manifest.fileCount,
                                formatByteSize(manifest.totalBytes),
                            ),
                            style = MaterialTheme.typography.labelMedium,
                            color = scheme.primary,
                        )
                    }
                }
            }
        }

        // 2. Exportação Anônima + Pendrive USB OTG FAT32 via SAF (Funções #18 e #19)
        item(key = "backup_usb_anon_card") {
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
                        text = stringResource(R.string.save_backup_usb_title),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = stringResource(R.string.save_backup_usb_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = scheme.onSurfaceVariant,
                    )
                    Button(
                        onClick = onExportUsbSaf,
                        enabled = hasOpenAny && !session.isBusy,
                        shapes = ButtonDefaults.shapes(),
                        modifier = Modifier.heightIn(min = MdSpacing.minTouchTarget),
                    ) {
                        Icon(Icons.Rounded.Usb, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(stringResource(R.string.save_backup_usb_export_cta))
                    }

                    Text(
                        text = stringResource(R.string.save_backup_anon_title),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = stringResource(R.string.save_backup_anon_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = scheme.onSurfaceVariant,
                    )
                    FilledTonalButton(
                        onClick = onExportAnonymousZip,
                        enabled = hasOpenFolder && !session.isBusy,
                        shapes = ButtonDefaults.shapes(),
                        modifier = Modifier.heightIn(min = MdSpacing.minTouchTarget),
                    ) {
                        Text(stringResource(R.string.save_backup_anon_cta))
                    }
                }
            }
        }

        // 3. Operações em lote: Bulk Backup & Bulk Resign (Funções #17 e #20)
        item(key = "backup_bulk_card") {
            val canBulkResign = vaultStatus.hasCorePfdKeys && vaultStatus.activeProfile != null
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
                        text = stringResource(R.string.save_backup_bulk_title),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = stringResource(R.string.save_backup_bulk_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = scheme.onSurfaceVariant,
                    )
                    if (!canBulkResign) {
                        MissingRequirementCallout(
                            hint = stringResource(R.string.save_missing_keys_hint),
                            ctaLabel = stringResource(R.string.save_cta_open_keys),
                            onCta = onOpenKeysSettings,
                        )
                    }
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                        verticalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                    ) {
                        Button(
                            onClick = onPickBulkBackupFolder,
                            enabled = !session.isBusy,
                            shapes = ButtonDefaults.shapes(),
                            modifier = Modifier.heightIn(min = MdSpacing.minTouchTarget),
                        ) {
                            Text(stringResource(R.string.save_backup_bulk_zip_cta))
                        }
                        FilledTonalButton(
                            onClick = onPickBulkResignFolder,
                            enabled = canBulkResign && !session.isBusy,
                            shapes = ButtonDefaults.shapes(),
                            modifier = Modifier.heightIn(min = MdSpacing.minTouchTarget),
                        ) {
                            Text(stringResource(R.string.save_backup_bulk_resign_cta))
                        }
                    }
                }
            }
        }

        // 4. Sincronia FTP em lote e Restauração Atômica com Staging (Funções #21 e #22)
        item(key = "backup_ftp_card") {
            Surface(
                shape = RoundedCornerShape(CellDroidCardTokens.OuterCorner),
                color = CellDroidCardTokens.cardFill(),
                border = CellDroidCardTokens.cardBorder(accent = consoleOnline),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(MdSpacing.md),
                    verticalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = stringResource(R.string.save_backup_ftp_title),
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.weight(1f),
                        )
                        SaveNeutralBadge(
                            text = activeConsole?.host?.takeIf { it.isNotBlank() }
                                ?: stringResource(R.string.save_req_console_online),
                            accent = consoleOnline,
                        )
                    }
                    Text(
                        text = stringResource(R.string.save_backup_ftp_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = scheme.onSurfaceVariant,
                    )

                    if (activeConsole == null || activeConsole.host.isBlank()) {
                        MissingRequirementCallout(
                            hint = stringResource(R.string.save_missing_console_hint),
                            ctaLabel = stringResource(R.string.save_cta_connect_console),
                            onCta = onOpenConsoleConnect,
                        )
                    } else {
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                            verticalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                        ) {
                            OutlinedButton(
                                onClick = onLoadRemoteUsers,
                                enabled = !session.isLoadingRemote && !session.isBusy,
                                shapes = ButtonDefaults.shapes(),
                            ) {
                                Icon(Icons.Rounded.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(4.dp))
                                Text(stringResource(R.string.save_remote_list_users_cta))
                            }
                            session.remoteUsers.forEach { u ->
                                FilterChip(
                                    selected = session.selectedRemoteUserId8 == u.userId8,
                                    onClick = { onSelectRemoteUser(u.userId8) },
                                    label = { Text("${u.localUsername} (${u.userId8})") },
                                )
                            }
                        }

                        Text(
                            text = stringResource(R.string.save_backup_ftp_target_cat),
                            style = MaterialTheme.typography.labelMedium,
                        )
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                            verticalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                        ) {
                            RemoteSaveCategory.entries.forEach { cat ->
                                FilterChip(
                                    selected = session.selectedRemoteCategory == cat,
                                    onClick = { onSelectRemoteCategory(cat) },
                                    label = { Text(remoteCategoryLabel(cat)) },
                                )
                            }
                        }

                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                            verticalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                        ) {
                            Button(
                                onClick = onFtpBulkBackupUser,
                                enabled = !session.isBusy,
                                shapes = ButtonDefaults.shapes(),
                                modifier = Modifier.heightIn(min = MdSpacing.minTouchTarget),
                            ) {
                                Icon(Icons.Rounded.CloudDownload, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text(stringResource(R.string.save_backup_ftp_bulk_pull_cta))
                            }
                            FilledTonalButton(
                                onClick = onFtpRestoreOpenSave,
                                enabled = hasOpenFolder && !session.isBusy,
                                shapes = ButtonDefaults.shapes(),
                                modifier = Modifier.heightIn(min = MdSpacing.minTouchTarget),
                            ) {
                                Icon(Icons.Rounded.CloudUpload, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text(stringResource(R.string.save_backup_ftp_restore_cta))
                            }
                        }
                    }
                }
            }
        }

        // 5. Galeria de Auto-Backups de Segurança com Restauração em 1 Toque (Função #16)
        item(key = "backup_auto_gallery") {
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
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                    ) {
                        Icon(Icons.Rounded.History, contentDescription = null, tint = scheme.primary)
                        Text(
                            text = stringResource(R.string.save_backup_auto_title),
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                    if (session.autoBackups.isEmpty()) {
                        Text(
                            text = stringResource(R.string.save_backup_auto_empty),
                            style = MaterialTheme.typography.bodySmall,
                            color = scheme.onSurfaceVariant,
                        )
                    } else {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            session.autoBackups.forEach { item ->
                                Surface(
                                    shape = RoundedCornerShape(12.dp),
                                    color = scheme.surfaceContainerLow,
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = MdSpacing.sm, vertical = 8.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs),
                                    ) {
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(
                                                text = item.name,
                                                style = MaterialTheme.typography.bodySmall,
                                                fontWeight = FontWeight.Medium,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                            Text(
                                                text = formatByteSize(item.sizeBytes),
                                                style = MaterialTheme.typography.labelSmall,
                                                color = scheme.onSurfaceVariant,
                                            )
                                        }
                                        FilledTonalButton(
                                            onClick = { onRestoreAutoBackup(item) },
                                            enabled = !session.isBusy,
                                            shapes = ButtonDefaults.shapes(),
                                        ) {
                                            Text(stringResource(R.string.save_backup_restore_1tap))
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
