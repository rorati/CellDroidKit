package dev.celldroid.kit.ui.components

import androidx.annotation.DrawableRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.celldroid.kit.ui.theme.expressivePressScale

object CellDroidCardTokens {
    val OuterCorner = 20.dp
    val InnerCorner = 4.dp
    val NestedCorner = 12.dp
    val SegmentGap = 2.dp
    val BorderWidth = 1.dp

    private val SingleSegmentShape = RoundedCornerShape(OuterCorner)
    private val TopSegmentShape = RoundedCornerShape(
        topStart = OuterCorner,
        topEnd = OuterCorner,
        bottomStart = InnerCorner,
        bottomEnd = InnerCorner,
    )
    private val BottomSegmentShape = RoundedCornerShape(
        topStart = InnerCorner,
        topEnd = InnerCorner,
        bottomStart = OuterCorner,
        bottomEnd = OuterCorner,
    )
    private val MiddleSegmentShape = RoundedCornerShape(InnerCorner)

    @Composable
    fun isDarkSurface(): Boolean {
        val bg = MaterialTheme.colorScheme.background
        return remember(bg) { bg.luminance() < 0.5f }
    }

    @Composable
    fun cardFill(alphaDark: Float = 0.92f, alphaLight: Float = 0.96f): Color {
        val alpha = if (isDarkSurface()) alphaDark else alphaLight
        return MaterialTheme.colorScheme.surfaceContainerLow.copy(alpha = alpha)
    }

    @Composable
    fun cardBorder(accent: Boolean = false): BorderStroke {
        val scheme = MaterialTheme.colorScheme
        val dark = isDarkSurface()
        val color = if (accent) {
            scheme.primary.copy(alpha = if (dark) 0.36f else 0.30f)
        } else {
            scheme.outlineVariant.copy(alpha = if (dark) 0.55f else 0.42f)
        }
        return BorderStroke(BorderWidth, color)
    }

    fun segmentShape(index: Int, count: Int): RoundedCornerShape = when {
        count <= 1 -> SingleSegmentShape
        index == 0 -> TopSegmentShape
        index == count - 1 -> BottomSegmentShape
        else -> MiddleSegmentShape
    }
}

@Composable
fun CellDroidHeaderIconButton(
    onClick: () -> Unit,
    icon: ImageVector,
    contentDescription: String,
    modifier: Modifier = Modifier,
    accent: Boolean = false,
    enabled: Boolean = true,
    tint: Color? = null,
) {
    val scheme = MaterialTheme.colorScheme
    val dark = CellDroidCardTokens.isDarkSurface()
    val interaction = remember { MutableInteractionSource() }
    val containerColor = if (accent) {
        scheme.primaryContainer.copy(alpha = if (dark) 0.78f else 0.88f)
    } else {
        scheme.onBackground.copy(alpha = if (dark) 0.09f else 0.06f)
    }
    val resolvedTint = tint ?: if (accent) scheme.onPrimaryContainer else scheme.onSurface
    val border = if (accent) {
        BorderStroke(1.dp, scheme.primary.copy(alpha = if (dark) 0.35f else 0.25f))
    } else {
        BorderStroke(1.dp, scheme.outlineVariant.copy(alpha = if (dark) 0.30f else 0.24f))
    }

    Box(
        modifier = modifier
            .minimumInteractiveComponentSize()
            .clip(CircleShape)
            .clickable(
                interactionSource = interaction,
                indication = LocalIndication.current,
                enabled = enabled,
                role = Role.Button,
                onClick = onClick,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Surface(
            shape = CircleShape,
            color = containerColor,
            contentColor = resolvedTint,
            border = border,
            modifier = Modifier
                .size(40.dp)
                .expressivePressScale(interactionSource = interaction, enabled = enabled, pressedScale = 0.92f),
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    imageVector = icon,
                    contentDescription = contentDescription,
                    tint = resolvedTint,
                    modifier = Modifier.size(20.dp),
                )
            }
        }
    }
}

@Composable
fun CellDroidSwitch(
    checked: Boolean,
    onCheckedChange: ((Boolean) -> Unit)?,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    Switch(
        checked = checked,
        onCheckedChange = onCheckedChange,
        enabled = enabled,
        modifier = modifier,
        thumbContent = {
            Icon(
                imageVector = if (checked) Icons.Rounded.Check else Icons.Rounded.Close,
                contentDescription = null,
                modifier = Modifier.size(SwitchDefaults.IconSize),
            )
        },
    )
}

@Composable
fun CellDroidSectionHeader(
    icon: ImageVector,
    title: String,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        modifier = modifier.padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 8.dp),
    ) {
        Box(
            modifier = Modifier.size(24.dp),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = scheme.primary,
                modifier = Modifier.size(20.dp),
            )
        }
        Text(
            text = title,
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
            color = scheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

data class CellDroidSettingsRowItem(
    val key: String,
    val icon: ImageVector? = null,
    @DrawableRes val painterRes: Int? = null,
    val tintIcon: Boolean = true,
    val title: String,
    val subtitle: String? = null,
    val enabled: Boolean = true,
    val onClick: (() -> Unit)? = null,
    val switchState: Pair<Boolean, (Boolean) -> Unit>? = null,
    val trailing: (@Composable () -> Unit)? = null,
)

@Composable
fun CellDroidSegmentedGroup(
    items: List<CellDroidSettingsRowItem>,
    modifier: Modifier = Modifier,
) {
    if (items.isEmpty()) return
    val scheme = MaterialTheme.colorScheme
    val haptics = LocalHapticFeedback.current

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(CellDroidCardTokens.SegmentGap),
    ) {
        items.forEachIndexed { index, item ->
            val shape = CellDroidCardTokens.segmentShape(index, items.size)
            val sw = item.switchState
            if (sw != null) {
                CellDroidSwitchSurface(
                    shape = shape,
                    icon = item.icon,
                    painterRes = item.painterRes,
                    tintIcon = item.tintIcon,
                    title = item.title,
                    subtitle = item.subtitle,
                    checked = sw.first,
                    enabled = item.enabled,
                    onCheckedChange = sw.second,
                )
            } else {
                val clickAction = item.onClick
                Surface(
                    shape = shape,
                    color = CellDroidCardTokens.cardFill(),
                    contentColor = scheme.onSurface,
                    border = CellDroidCardTokens.cardBorder(),
                    onClick = {
                        if (clickAction != null) {
                            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            clickAction()
                        }
                    },
                    enabled = item.enabled && clickAction != null,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    SettingsRowContent(
                        icon = item.icon,
                        painterRes = item.painterRes,
                        tintIcon = item.tintIcon,
                        title = item.title,
                        subtitle = item.subtitle,
                        enabled = item.enabled,
                        trailing = item.trailing ?: if (clickAction != null) {
                            {
                                Icon(
                                    imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                                    contentDescription = null,
                                    tint = scheme.primary,
                                    modifier = Modifier.size(20.dp),
                                )
                            }
                        } else {
                            null
                        },
                    )
                }
            }
        }
    }
}

@Composable
fun CellDroidSwitchSurface(
    shape: Shape,
    icon: ImageVector?,
    title: String,
    subtitle: String?,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    @DrawableRes painterRes: Int? = null,
    tintIcon: Boolean = true,
    enabled: Boolean = true,
) {
    val scheme = MaterialTheme.colorScheme
    val haptics = LocalHapticFeedback.current
    Surface(
        shape = shape,
        color = CellDroidCardTokens.cardFill(),
        contentColor = scheme.onSurface,
        border = CellDroidCardTokens.cardBorder(),
        modifier = modifier
            .fillMaxWidth()
            .toggleable(
                value = checked,
                enabled = enabled,
                role = Role.Switch,
                onValueChange = { next ->
                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    onCheckedChange(next)
                },
            ),
    ) {
        SettingsRowContent(
            icon = icon,
            painterRes = painterRes,
            tintIcon = tintIcon,
            title = title,
            subtitle = subtitle,
            enabled = enabled,
            trailing = {
                CellDroidSwitch(
                    checked = checked,
                    onCheckedChange = null,
                    enabled = enabled,
                )
            },
        )
    }
}

@Composable
private fun SettingsRowContent(
    icon: ImageVector?,
    @DrawableRes painterRes: Int?,
    tintIcon: Boolean,
    title: String,
    subtitle: String?,
    enabled: Boolean,
    trailing: (@Composable () -> Unit)?,
) {
    val scheme = MaterialTheme.colorScheme
    val iconTint = if (enabled) scheme.primary else scheme.onSurfaceVariant.copy(alpha = 0.5f)
    val titleColor = if (enabled) scheme.onSurface else scheme.onSurface.copy(alpha = 0.55f)
    val subtitleColor = if (enabled) scheme.onSurfaceVariant else scheme.onSurfaceVariant.copy(alpha = 0.55f)

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        if (painterRes != null) {
            Icon(
                painter = painterResource(painterRes),
                contentDescription = null,
                tint = if (tintIcon) iconTint else Color.Unspecified,
                modifier = Modifier.size(26.dp),
            )
        } else if (icon != null) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = iconTint,
                modifier = Modifier.size(24.dp),
            )
        }
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.Medium,
                color = titleColor,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (!subtitle.isNullOrBlank()) {
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodyMedium,
                    color = subtitleColor,
                    maxLines = 4,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        trailing?.invoke()
    }
}
