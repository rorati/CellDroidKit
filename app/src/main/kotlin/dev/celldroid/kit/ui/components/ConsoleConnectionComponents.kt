package dev.celldroid.kit.ui.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Air
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.PowerSettingsNew
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Router
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.SportsEsports
import androidx.compose.material.icons.rounded.Storage
import androidx.compose.material.icons.rounded.SwapHoriz
import androidx.compose.material.icons.rounded.Thermostat
import androidx.compose.material.icons.rounded.Verified
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.AssistChip
import androidx.compose.material3.AssistChipDefaults
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import dev.celldroid.core.net.ConsoleFanMode
import dev.celldroid.core.net.ConsoleProbeResult
import dev.celldroid.kit.R
import dev.celldroid.kit.console.ConsoleConnectionState
import dev.celldroid.kit.model.ConsoleProfile
import dev.celldroid.kit.ui.theme.MdSpacing
import dev.celldroid.kit.ui.theme.rememberReducedMotion
import java.util.Locale
import kotlinx.coroutines.delay

/**
 * Chip clicável da barra superior espelhando exatamente o `ConsoleSelectorChip` do wMANdroid.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun ConsoleSelectorChip(
    activeConsole: ConsoleProfile?,
    connectionState: ConsoleConnectionState,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    compact: Boolean = false,
) {
    val isDark = MaterialTheme.colorScheme.surface.luminance() < 0.5f
    val hasProfile = activeConsole != null
    val isConnected = connectionState is ConsoleConnectionState.Connected
    val isBusy = (hasProfile && connectionState is ConsoleConnectionState.Connecting) ||
        connectionState is ConsoleConnectionState.Scanning

    val targetDotColor = when {
        isConnected -> if (isDark) Color(0xFF22C55E) else Color(0xFF16A34A)
        isBusy -> if (isDark) Color(0xFFFB923C) else Color(0xFFEA580C)
        else -> if (isDark) Color(0xFFEF4444) else Color(0xFFDC2626)
    }
    val statusWord = when {
        isConnected -> stringResource(R.string.console_chip_status_connected)
        isBusy -> stringResource(R.string.console_chip_status_connecting)
        else -> stringResource(R.string.console_chip_status_disconnected)
    }

    val labelText = when {
        activeConsole != null -> activeConsole.name.ifBlank { activeConsole.host }
        connectionState is ConsoleConnectionState.Connected -> connectionState.name.ifBlank { connectionState.host }
        connectionState is ConsoleConnectionState.Scanning -> stringResource(R.string.console_chip_scanning)
        else -> stringResource(R.string.console_chip_connect)
    }

    val reducedMotion = rememberReducedMotion()
    val animatedDotColor by animateColorAsState(
        targetValue = targetDotColor,
        animationSpec = if (reducedMotion) snap() else MaterialTheme.motionScheme.fastEffectsSpec(),
        label = "consoleSelectorDotColor",
    )
    val dotAlpha = if (isBusy && !reducedMotion) {
        val pulseTransition = rememberInfiniteTransition(label = "consoleSelectorPulse")
        val pulsed by pulseTransition.animateFloat(
            initialValue = 1f,
            targetValue = 0.4f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 700),
                repeatMode = RepeatMode.Reverse,
            ),
            label = "consoleSelectorDotAlpha",
        )
        pulsed
    } else {
        1f
    }

    val accessibilityStatus = if (!hasProfile && !isConnected && !isBusy) {
        stringResource(R.string.console_chip_none_cd)
    } else {
        stringResource(R.string.console_chip_active_cd, labelText, statusWord)
    }

    if (compact) {
        val scheme = MaterialTheme.colorScheme
        Box(
            modifier = modifier
                .minimumInteractiveComponentSize()
                .clip(CircleShape)
                .clickable(role = Role.Button, onClick = onClick)
                .semantics { contentDescription = accessibilityStatus },
            contentAlignment = Alignment.Center,
        ) {
            Surface(
                shape = CircleShape,
                color = scheme.onBackground.copy(alpha = if (isDark) 0.09f else 0.06f),
                contentColor = scheme.onSurface,
                border = BorderStroke(1.dp, scheme.outlineVariant.copy(alpha = if (isDark) 0.30f else 0.24f)),
                modifier = Modifier.size(40.dp),
            ) {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = Icons.Rounded.SportsEsports,
                        contentDescription = null,
                        modifier = Modifier.size(20.dp),
                    )
                    Box(
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .padding(top = 6.dp, end = 6.dp)
                            .size(8.dp)
                            .clip(CircleShape)
                            .background(animatedDotColor.copy(alpha = dotAlpha)),
                    )
                }
            }
        }
        return
    }

    AssistChip(
        onClick = onClick,
        modifier = modifier
            .heightIn(min = 40.dp)
            .widthIn(max = 124.dp)
            .semantics { contentDescription = accessibilityStatus },
        shape = CircleShape,
        leadingIcon = {
            Box(
                modifier = Modifier
                    .size(10.dp)
                    .clip(CircleShape)
                    .background(animatedDotColor.copy(alpha = dotAlpha)),
            )
        },
        label = {
            Text(
                text = labelText,
                style = MaterialTheme.typography.labelLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.clearAndSetSemantics {},
            )
        },
        trailingIcon = {
            Icon(
                imageVector = Icons.Rounded.KeyboardArrowDown,
                contentDescription = null,
                modifier = Modifier.size(18.dp),
            )
        },
        colors = AssistChipDefaults.assistChipColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
            labelColor = MaterialTheme.colorScheme.onSurface,
            trailingIconContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
        ),
        border = AssistChipDefaults.assistChipBorder(
            enabled = true,
            borderColor = MaterialTheme.colorScheme.outlineVariant,
        ),
    )
}

/**
 * Folha modal Material 3 Expressive idêntica à `ConsoleSwitcherSheet` do wMANdroid
 * para alternar, editar, remover ou adicionar consoles salvos.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun ConsoleSwitcherSheet(
    consoles: List<ConsoleProfile>,
    activeConsoleId: String?,
    onSelect: (ConsoleProfile) -> Unit,
    onAddNew: () -> Unit,
    onEdit: (ConsoleProfile) -> Unit,
    onDelete: (ConsoleProfile) -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var consolePendingDeletion by remember { mutableStateOf<ConsoleProfile?>(null) }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        shape = MaterialTheme.shapes.extraLarge,
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .imePadding()
                .padding(horizontal = MdSpacing.md)
                .padding(bottom = MdSpacing.lg),
        ) {
            Text(
                text = stringResource(R.string.console_sheet_title),
                style = MaterialTheme.typography.titleLarge,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Spacer(modifier = Modifier.height(MdSpacing.xs))
            Text(
                text = stringResource(R.string.console_sheet_subtitle),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(modifier = Modifier.height(MdSpacing.md))

            if (consoles.isEmpty()) {
                Surface(
                    shape = MaterialTheme.shapes.medium,
                    color = MaterialTheme.colorScheme.surfaceContainer,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = stringResource(R.string.console_sheet_empty),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(MdSpacing.md),
                    )
                }
            } else {
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f, fill = false),
                    verticalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                ) {
                    items(consoles, key = { it.id }) { console ->
                        val isActive = console.id == activeConsoleId
                        val containerColor = if (isActive) {
                            MaterialTheme.colorScheme.secondaryContainer
                        } else {
                            MaterialTheme.colorScheme.surfaceContainer
                        }
                        val contentColor = if (isActive) {
                            MaterialTheme.colorScheme.onSecondaryContainer
                        } else {
                            MaterialTheme.colorScheme.onSurface
                        }
                        val displayName = console.name.ifBlank { console.host }

                        Surface(
                            shape = MaterialTheme.shapes.medium,
                            color = containerColor,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(MaterialTheme.shapes.medium)
                                .clickable {
                                    onSelect(console)
                                    onDismiss()
                                },
                        ) {
                            ListItem(
                                colors = ListItemDefaults.colors(
                                    containerColor = containerColor,
                                    headlineColor = contentColor,
                                    supportingColor = if (isActive) {
                                        MaterialTheme.colorScheme.onSecondaryContainer
                                    } else {
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                    },
                                ),
                                leadingContent = {
                                    Icon(
                                        imageVector = if (isActive) Icons.Rounded.CheckCircle else Icons.Rounded.Router,
                                        contentDescription = if (isActive) {
                                            stringResource(R.string.console_sheet_active_cd)
                                        } else {
                                            stringResource(R.string.console_sheet_saved_cd)
                                        },
                                        tint = if (isActive) {
                                            MaterialTheme.colorScheme.primary
                                        } else {
                                            MaterialTheme.colorScheme.onSurfaceVariant
                                        },
                                    )
                                },
                                headlineContent = {
                                    Text(
                                        text = displayName,
                                        style = MaterialTheme.typography.titleMedium,
                                        fontWeight = if (isActive) FontWeight.SemiBold else FontWeight.Normal,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                },
                                supportingContent = {
                                    val endpoint = if (console.port == ConsoleProfile.DEFAULT_PORT) {
                                        console.host
                                    } else {
                                        "${console.host}:${console.port}"
                                    }
                                    val suffix = if (console.adminPassword.isNotBlank()) " • Admin" else ""
                                    Text(
                                        text = "$endpoint$suffix",
                                        style = MaterialTheme.typography.bodySmall,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                },
                                trailingContent = {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        IconButton(
                                            onClick = { onEdit(console) },
                                            modifier = Modifier.size(MdSpacing.minTouchTarget),
                                        ) {
                                            Icon(
                                                imageVector = Icons.Rounded.Edit,
                                                contentDescription = stringResource(R.string.console_sheet_edit_cd, displayName),
                                                tint = contentColor,
                                            )
                                        }
                                        IconButton(
                                            onClick = { consolePendingDeletion = console },
                                            modifier = Modifier.size(MdSpacing.minTouchTarget),
                                        ) {
                                            Icon(
                                                imageVector = Icons.Rounded.Delete,
                                                contentDescription = stringResource(R.string.console_sheet_remove_cd, displayName),
                                                tint = MaterialTheme.colorScheme.error,
                                            )
                                        }
                                    }
                                },
                            )
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(MdSpacing.md))
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            Spacer(modifier = Modifier.height(MdSpacing.md))

            FilledTonalButton(
                onClick = {
                    onDismiss()
                    onAddNew()
                },
                shapes = ButtonDefaults.shapes(),
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = MdSpacing.minTouchTarget),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Add,
                    contentDescription = null,
                    modifier = Modifier.size(20.dp),
                )
                Spacer(modifier = Modifier.width(MdSpacing.sm))
                Text(text = stringResource(R.string.console_sheet_add_another))
            }
        }
    }

    val heldDeleteTarget = rememberHeldValue(consolePendingDeletion != null, consolePendingDeletion)
    CellDroidAnimatedDialog(
        visible = consolePendingDeletion != null && heldDeleteTarget != null,
        onDismissRequest = { consolePendingDeletion = null },
        useWindowDialog = true,
        icon = {
            Icon(
                imageVector = Icons.Rounded.Warning,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.error,
            )
        },
        title = { Text(stringResource(R.string.console_sheet_remove_title)) },
        text = {
            val target = heldDeleteTarget ?: return@CellDroidAnimatedDialog
            val displayName = target.name.ifBlank { target.host }
            Text(stringResource(R.string.console_sheet_remove_message, displayName))
        },
        confirmButton = {
            Button(
                onClick = {
                    val target = heldDeleteTarget
                    if (target != null) {
                        onDelete(target)
                    }
                    consolePendingDeletion = null
                },
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.error,
                    contentColor = MaterialTheme.colorScheme.onError,
                ),
                shapes = ButtonDefaults.shapes(),
            ) {
                Text(stringResource(R.string.action_remove))
            }
        },
        dismissButton = {
            TextButton(
                onClick = { consolePendingDeletion = null },
                shapes = ButtonDefaults.shapes(),
            ) {
                Text(stringResource(R.string.action_cancel))
            }
        },
    )
}

/**
 * Folha modal com status em tempo real do Console conectado (polling de 5s apenas aberta e RESUMED).
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun ConsoleStatusBottomSheet(
    connected: ConsoleConnectionState.Connected,
    wmanInstalled: Boolean,
    onRefresh: suspend () -> Result<ConsoleProbeResult>,
    onDisconnect: () -> Unit,
    onSwitchConsole: () -> Unit,
    onOpenInWman: () -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scheme = MaterialTheme.colorScheme
    val isDark = scheme.surface.luminance() < 0.5f
    val lifecycleOwner = LocalLifecycleOwner.current
    var isRefreshing by remember { mutableStateOf(false) }
    var hasRefreshError by remember { mutableStateOf(false) }
    var retryNonce by remember { mutableIntStateOf(0) }

    LaunchedEffect(lifecycleOwner, connected.host, connected.port, retryNonce) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                isRefreshing = true
                val res = onRefresh()
                isRefreshing = false
                hasRefreshError = res.isFailure
                delay(5_000L)
            }
        }
    }

    val endpoint = if (connected.port == ConsoleProfile.DEFAULT_PORT) {
        connected.host
    } else {
        "${connected.host}:${connected.port}"
    }
    val subtitle = buildString {
        append(endpoint)
        if (!connected.webmanVersion.isNullOrBlank()) {
            append(" · webMAN MOD ")
            append(connected.webmanVersion)
        }
        if (connected.isLiteEdition) {
            append(" (Lite)")
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        shape = MaterialTheme.shapes.extraLarge,
        containerColor = scheme.surfaceContainerLow,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .navigationBarsPadding()
                .padding(horizontal = MdSpacing.md)
                .padding(bottom = MdSpacing.lg),
            verticalArrangement = Arrangement.spacedBy(MdSpacing.md),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm),
            ) {
                Box(
                    modifier = Modifier
                        .size(12.dp)
                        .clip(CircleShape)
                        .background(if (isDark) Color(0xFF22C55E) else Color(0xFF16A34A)),
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = connected.name.ifBlank { connected.host },
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = scheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (isRefreshing) {
                    LoadingIndicator(modifier = Modifier.size(24.dp))
                }
            }

            if (hasRefreshError) {
                Surface(
                    shape = MaterialTheme.shapes.medium,
                    color = scheme.errorContainer,
                    contentColor = scheme.onErrorContainer,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = MdSpacing.md, vertical = MdSpacing.sm),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Warning,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Text(
                            text = stringResource(R.string.console_status_refresh_failed),
                            style = MaterialTheme.typography.bodySmall,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(
                            onClick = { retryNonce++ },
                            shapes = ButtonDefaults.shapes(),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Refresh,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp),
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                            Text(stringResource(R.string.console_status_retry))
                        }
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm),
            ) {
                ConsoleTempCard(
                    label = stringResource(R.string.console_status_cpu),
                    tempC = connected.cpuTempC,
                    isDark = isDark,
                    modifier = Modifier.weight(1f),
                )
                ConsoleTempCard(
                    label = stringResource(R.string.console_status_rsx),
                    tempC = connected.rsxTempC,
                    isDark = isDark,
                    modifier = Modifier.weight(1f),
                )
            }

            val fanText = formatFanSummary(connected.fanPercent, connected.fanMode, connected.fanTargetValue)
            val memText = connected.freeRamKb?.let(::formatRamKb)
            val hddDisplay = connected.freeHddText?.trim()?.let { raw ->
                if (raw.endsWith(" free", ignoreCase = true)) raw.dropLast(5).trim() else raw
            }?.takeIf { it.isNotEmpty() }
            val uptimeDisplay = connected.uptime?.trim()?.let { raw ->
                if (raw.startsWith("Up ", ignoreCase = true)) raw.drop(3).trim() else raw
            }?.takeIf { it.isNotEmpty() }
            val hasDetails = fanText != null ||
                hddDisplay != null ||
                memText != null ||
                uptimeDisplay != null ||
                !connected.firmware.isNullOrBlank()

            if (hasDetails) {
                Surface(
                    shape = MaterialTheme.shapes.large,
                    color = scheme.surfaceContainer,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = MdSpacing.md, vertical = MdSpacing.sm),
                        verticalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                    ) {
                        if (fanText != null) {
                            ConsoleStatusDetailRow(
                                icon = Icons.Rounded.Air,
                                label = stringResource(R.string.console_status_fan),
                                value = fanText,
                            )
                        }
                        if (hddDisplay != null) {
                            ConsoleStatusDetailRow(
                                icon = Icons.Rounded.Storage,
                                label = stringResource(R.string.console_status_hdd),
                                value = hddDisplay,
                            )
                        }
                        if (memText != null) {
                            ConsoleStatusDetailRow(
                                icon = Icons.Rounded.Memory,
                                label = stringResource(R.string.console_status_ram),
                                value = memText,
                            )
                        }
                        if (uptimeDisplay != null) {
                            ConsoleStatusDetailRow(
                                icon = Icons.Rounded.Schedule,
                                label = stringResource(R.string.console_status_uptime),
                                value = uptimeDisplay,
                            )
                        }
                        if (!connected.firmware.isNullOrBlank()) {
                            ConsoleStatusDetailRow(
                                icon = Icons.Rounded.Verified,
                                label = stringResource(R.string.console_status_firmware),
                                value = connected.firmware,
                            )
                        }
                    }
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(MdSpacing.xs)) {
                FilledTonalButton(
                    onClick = {
                        onDismiss()
                        onSwitchConsole()
                    },
                    shapes = ButtonDefaults.shapes(),
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = MdSpacing.minTouchTarget),
                ) {
                    Icon(Icons.Rounded.SwapHoriz, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(MdSpacing.sm))
                    Text(stringResource(R.string.console_status_switch))
                }
                if (wmanInstalled) {
                    OutlinedButton(
                        onClick = {
                            onDismiss()
                            onOpenInWman()
                        },
                        shapes = ButtonDefaults.shapes(),
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = MdSpacing.minTouchTarget),
                    ) {
                        Icon(Icons.AutoMirrored.Rounded.OpenInNew, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(MdSpacing.sm))
                        Text(stringResource(R.string.console_status_open_wman))
                    }
                }
                TextButton(
                    onClick = {
                        onDismiss()
                        onDisconnect()
                    },
                    shapes = ButtonDefaults.shapes(),
                    colors = ButtonDefaults.textButtonColors(contentColor = scheme.error),
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = MdSpacing.minTouchTarget),
                ) {
                    Icon(Icons.Rounded.PowerSettingsNew, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(MdSpacing.sm))
                    Text(stringResource(R.string.console_status_disconnect))
                }
            }
        }
    }
}

@Composable
private fun ConsoleTempCard(
    label: String,
    tempC: Int?,
    isDark: Boolean,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    val accentColor = when {
        tempC == null -> scheme.onSurfaceVariant
        tempC < 65 -> if (isDark) Color(0xFF4ADE80) else Color(0xFF166534)
        tempC <= 74 -> if (isDark) Color(0xFFFBBF24) else Color(0xFF92400E)
        else -> if (isDark) Color(0xFFFCA5A5) else Color(0xFFB91C1C)
    }
    val rangeLabel = when {
        tempC == null -> stringResource(R.string.console_status_unavailable)
        tempC < 65 -> stringResource(R.string.console_status_temp_normal)
        tempC <= 74 -> stringResource(R.string.console_status_temp_warm)
        else -> stringResource(R.string.console_status_temp_hot)
    }

    Surface(
        shape = MaterialTheme.shapes.large,
        color = if (tempC != null) accentColor.copy(alpha = if (isDark) 0.14f else 0.10f) else scheme.surfaceContainer,
        modifier = modifier,
    ) {
        Column(
            modifier = Modifier.padding(MdSpacing.md),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Thermostat,
                    contentDescription = null,
                    tint = accentColor,
                    modifier = Modifier.size(18.dp),
                )
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelLarge,
                    color = scheme.onSurfaceVariant,
                )
            }
            Text(
                text = if (tempC != null) "${tempC}°C" else "--",
                style = MaterialTheme.typography.headlineMedium,
                fontWeight = FontWeight.Bold,
                color = accentColor,
            )
            Text(
                text = rangeLabel,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold,
                color = accentColor,
            )
        }
    }
}

@Composable
private fun ConsoleStatusDetailRow(
    icon: ImageVector,
    label: String,
    value: String,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(18.dp),
        )
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.Medium,
            textAlign = TextAlign.End,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun formatFanSummary(
    fanPercent: Int?,
    fanMode: ConsoleFanMode?,
    fanTarget: Int?,
): String? {
    val modeLabel = when (fanMode) {
        ConsoleFanMode.DYNAMIC -> if (fanTarget != null) {
            stringResource(R.string.console_status_fan_dynamic_target, fanTarget)
        } else {
            stringResource(R.string.console_status_fan_dynamic)
        }
        ConsoleFanMode.MANUAL -> if (fanTarget != null) {
            stringResource(R.string.console_status_fan_manual_target, fanTarget)
        } else {
            stringResource(R.string.console_status_fan_manual)
        }
        ConsoleFanMode.AUTO -> stringResource(R.string.console_status_fan_auto)
        ConsoleFanMode.SYSCON -> stringResource(R.string.console_status_fan_syscon)
        ConsoleFanMode.LEGACY -> stringResource(R.string.console_status_fan_legacy)
        null -> null
    }
    return when {
        fanPercent != null && modeLabel != null -> "$fanPercent% · $modeLabel"
        fanPercent != null -> "$fanPercent%"
        modeLabel != null -> modeLabel
        else -> null
    }
}

private fun formatRamKb(kb: Long): String =
    if (kb >= 1024L) {
        String.format(Locale.US, "%.1f MB", kb / 1024.0)
    } else {
        "$kb KB"
    }
