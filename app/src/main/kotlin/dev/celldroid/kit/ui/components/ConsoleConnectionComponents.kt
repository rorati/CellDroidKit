package dev.celldroid.kit.ui.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.Router
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.AlertDialog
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
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.celldroid.kit.R
import dev.celldroid.kit.console.ConsoleConnectionState
import dev.celldroid.kit.model.ConsoleProfile
import dev.celldroid.kit.ui.theme.MdSpacing
import dev.celldroid.kit.ui.theme.rememberReducedMotion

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
        animationSpec = MaterialTheme.motionScheme.fastEffectsSpec(),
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

    AssistChip(
        onClick = onClick,
        modifier = modifier
            .heightIn(min = 40.dp)
            .widthIn(max = 152.dp)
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

    consolePendingDeletion?.let { target ->
        val displayName = target.name.ifBlank { target.host }
        AlertDialog(
            onDismissRequest = { consolePendingDeletion = null },
            icon = {
                Icon(
                    imageVector = Icons.Rounded.Warning,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.error,
                )
            },
            title = { Text(stringResource(R.string.console_sheet_remove_title)) },
            text = { Text(stringResource(R.string.console_sheet_remove_message, displayName)) },
            confirmButton = {
                Button(
                    onClick = {
                        onDelete(target)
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
}
