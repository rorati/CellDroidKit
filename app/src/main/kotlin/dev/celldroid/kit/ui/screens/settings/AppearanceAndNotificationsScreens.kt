package dev.celldroid.kit.ui.screens.settings

import android.os.Build
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.snap
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.ColorLens
import androidx.compose.material.icons.rounded.DarkMode
import androidx.compose.material.icons.rounded.LightMode
import androidx.compose.material.icons.rounded.Notifications
import androidx.compose.material.icons.rounded.NotificationsActive
import androidx.compose.material.icons.rounded.NotificationsOff
import androidx.compose.material.icons.rounded.Palette
import androidx.compose.material.icons.rounded.SettingsApplications
import androidx.compose.material.icons.rounded.Smartphone
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ButtonGroupDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.ToggleButtonDefaults
import androidx.compose.material3.TonalToggleButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.celldroid.kit.R
import dev.celldroid.kit.model.AppPreferences
import dev.celldroid.kit.model.ColorPalettePreset
import dev.celldroid.kit.model.ThemeMode
import dev.celldroid.kit.ui.components.CellDroidCardTokens
import dev.celldroid.kit.ui.components.CellDroidHeaderIconButton
import dev.celldroid.kit.ui.components.CellDroidSectionHeader
import dev.celldroid.kit.ui.components.CellDroidSegmentedGroup
import dev.celldroid.kit.ui.components.CellDroidSettingsRowItem
import dev.celldroid.kit.ui.components.labelRes
import dev.celldroid.kit.ui.theme.MdSpacing
import dev.celldroid.kit.ui.theme.PkgStudioExpressiveShapes
import dev.celldroid.kit.ui.theme.PkgStudioMotion
import dev.celldroid.kit.ui.theme.rememberReducedMotion

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun AppearanceSettingsScreen(
    preferences: AppPreferences,
    onBack: () -> Unit,
    onThemeModeChange: (ThemeMode) -> Unit,
    onDynamicColorChange: (Boolean) -> Unit,
    onPureBlackChange: (Boolean) -> Unit,
    onColorPaletteChange: (ColorPalettePreset) -> Unit,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    val motionScheme = MaterialTheme.motionScheme
    val reducedMotion = rememberReducedMotion()
    val haptics = LocalHapticFeedback.current
    val isDark = CellDroidCardTokens.isDarkSurface()
    val showPureBlackOption = preferences.themeMode != ThemeMode.LIGHT
    val showPalettesGrid = !preferences.dynamicColor || Build.VERSION.SDK_INT < Build.VERSION_CODES.S

    Scaffold(
        modifier = modifier.fillMaxSize(),
        containerColor = scheme.background,
        contentColor = scheme.onBackground,
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = scheme.background,
                    scrolledContainerColor = scheme.surfaceContainer,
                ),
                title = { Text(stringResource(R.string.settings_appearance_title)) },
                navigationIcon = {
                    CellDroidHeaderIconButton(
                        onClick = onBack,
                        icon = Icons.AutoMirrored.Rounded.ArrowBack,
                        contentDescription = stringResource(R.string.action_back),
                        modifier = Modifier.padding(start = 8.dp, end = 4.dp),
                    )
                },
            )
        },
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            contentPadding = PaddingValues(
                start = MdSpacing.md,
                top = MdSpacing.xs,
                end = MdSpacing.md,
                bottom = 32.dp,
            ),
            verticalArrangement = Arrangement.spacedBy(MdSpacing.md),
        ) {
            item(key = "theme_preview", contentType = "preview") {
                val previewBrush = Brush.linearGradient(
                    colors = listOf(
                        scheme.primaryContainer.copy(alpha = if (isDark) 0.36f else 0.50f),
                        scheme.surfaceContainerLow.copy(alpha = if (isDark) 0.92f else 0.96f),
                    ),
                )
                Surface(
                    shape = RoundedCornerShape(CellDroidCardTokens.OuterCorner),
                    color = Color.Transparent,
                    contentColor = scheme.onSurface,
                    border = CellDroidCardTokens.cardBorder(accent = true),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(previewBrush)
                            .padding(horizontal = 16.dp, vertical = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(14.dp),
                    ) {
                        Surface(
                            shape = PkgStudioExpressiveShapes.cookie6Sided(),
                            color = scheme.primaryContainer,
                            modifier = Modifier.size(48.dp),
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_celldroidkit_logo),
                                    contentDescription = null,
                                    tint = scheme.onPrimaryContainer,
                                    modifier = Modifier.size(30.dp),
                                )
                            }
                        }
                        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = stringResource(R.string.appearance_preview_title),
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold,
                            )
                            Text(
                                text = stringResource(R.string.appearance_preview_card_sub),
                                style = MaterialTheme.typography.bodySmall,
                                color = scheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }

            item(key = "sec_theme", contentType = "section") {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    CellDroidSectionHeader(
                        icon = Icons.Rounded.Palette,
                        title = stringResource(R.string.appearance_section_theme),
                    )

                    Surface(
                        shape = RoundedCornerShape(CellDroidCardTokens.OuterCorner),
                        color = CellDroidCardTokens.cardFill(),
                        contentColor = scheme.onSurface,
                        border = CellDroidCardTokens.cardBorder(),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier.padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Text(
                                text = stringResource(R.string.settings_theme),
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                            )
                            val themes = ThemeMode.entries
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(ButtonGroupDefaults.ConnectedSpaceBetween),
                            ) {
                                themes.forEachIndexed { index, mode ->
                                    val selected = preferences.themeMode == mode
                                    val shapes = when (index) {
                                        0 -> ButtonGroupDefaults.connectedLeadingButtonShapes()
                                        themes.lastIndex -> ButtonGroupDefaults.connectedTrailingButtonShapes()
                                        else -> ButtonGroupDefaults.connectedMiddleButtonShapes()
                                    }
                                    TonalToggleButton(
                                        checked = selected,
                                        onCheckedChange = {
                                            if (it) {
                                                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                                onThemeModeChange(mode)
                                            }
                                        },
                                        shapes = shapes,
                                        colors = ToggleButtonDefaults.tonalToggleButtonColors(),
                                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 10.dp),
                                        modifier = Modifier
                                            .weight(1f)
                                            .heightIn(min = 54.dp),
                                    ) {
                                        Column(
                                            horizontalAlignment = Alignment.CenterHorizontally,
                                            verticalArrangement = Arrangement.spacedBy(3.dp),
                                        ) {
                                            Icon(
                                                imageVector = mode.icon(),
                                                contentDescription = null,
                                                modifier = Modifier.size(18.dp),
                                            )
                                            Text(
                                                text = stringResource(mode.labelRes),
                                                style = MaterialTheme.typography.labelMedium,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }

                    val switchItems = buildList {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                            add(
                                CellDroidSettingsRowItem(
                                    key = "dynamic_color",
                                    icon = Icons.Rounded.ColorLens,
                                    title = stringResource(R.string.settings_dynamic),
                                    subtitle = stringResource(R.string.settings_dynamic_hint),
                                    switchState = preferences.dynamicColor to onDynamicColorChange,
                                ),
                            )
                        }
                        if (showPureBlackOption) {
                            add(
                                CellDroidSettingsRowItem(
                                    key = "pure_black",
                                    icon = Icons.Rounded.DarkMode,
                                    title = stringResource(R.string.appearance_pure_black_title),
                                    subtitle = stringResource(R.string.appearance_pure_black_desc),
                                    switchState = preferences.pureBlack to onPureBlackChange,
                                ),
                            )
                        }
                    }
                    CellDroidSegmentedGroup(switchItems)

                    AnimatedVisibility(
                        visible = showPalettesGrid,
                        enter = PkgStudioMotion.revealEnter(reducedMotion, motionScheme),
                        exit = PkgStudioMotion.revealExit(reducedMotion, motionScheme),
                    ) {
                        Surface(
                            shape = RoundedCornerShape(CellDroidCardTokens.OuterCorner),
                            color = CellDroidCardTokens.cardFill(),
                            contentColor = scheme.onSurface,
                            border = CellDroidCardTokens.cardBorder(),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(
                                modifier = Modifier.padding(14.dp),
                                verticalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Text(
                                    text = stringResource(R.string.palette_section_title),
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold,
                                )
                                ColorPalettePreset.entries.chunked(2).forEach { pair ->
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        pair.forEach { preset ->
                                            val selected = preferences.colorPalette == preset
                                            val cornerRadius by animateDpAsState(
                                                targetValue = if (selected) 26.dp else 14.dp,
                                                animationSpec = if (reducedMotion) snap() else motionScheme.fastSpatialSpec(),
                                                label = "paletteCorner",
                                            )
                                            Surface(
                                                shape = RoundedCornerShape(cornerRadius),
                                                color = if (selected) {
                                                    scheme.primaryContainer.copy(alpha = if (isDark) 0.72f else 0.90f)
                                                } else {
                                                    scheme.surfaceContainerHigh
                                                },
                                                contentColor = if (selected) scheme.onPrimaryContainer else scheme.onSurface,
                                                border = BorderStroke(
                                                    width = if (selected) 2.dp else 1.dp,
                                                    color = if (selected) {
                                                        scheme.primary
                                                    } else {
                                                        scheme.outlineVariant.copy(alpha = 0.45f)
                                                    },
                                                ),
                                                onClick = {
                                                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                                    onColorPaletteChange(preset)
                                                },
                                                modifier = Modifier
                                                    .weight(1f)
                                                    .heightIn(min = 52.dp),
                                            ) {
                                                Row(
                                                    modifier = Modifier
                                                        .fillMaxWidth()
                                                        .padding(horizontal = 12.dp, vertical = 12.dp),
                                                    verticalAlignment = Alignment.CenterVertically,
                                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                                ) {
                                                    Box(
                                                        modifier = Modifier
                                                            .size(18.dp)
                                                            .clip(CircleShape)
                                                            .background(presetSwatchColor(preset)),
                                                    )
                                                    Text(
                                                        text = stringResource(preset.labelRes()),
                                                        style = MaterialTheme.typography.labelLarge,
                                                        fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                                                        maxLines = 1,
                                                        overflow = TextOverflow.Ellipsis,
                                                        modifier = Modifier.weight(1f),
                                                    )
                                                    if (selected) {
                                                        Icon(
                                                            Icons.Rounded.Check,
                                                            contentDescription = null,
                                                            modifier = Modifier.size(16.dp),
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
                }
            }
        }
    }
}

private fun ThemeMode.icon(): ImageVector = when (this) {
    ThemeMode.SYSTEM -> Icons.Rounded.Smartphone
    ThemeMode.LIGHT -> Icons.Rounded.LightMode
    ThemeMode.DARK -> Icons.Rounded.DarkMode
}

private fun presetSwatchColor(preset: ColorPalettePreset): Color = when (preset) {
    ColorPalettePreset.CONSOLE -> Color(0xFF1F5FA6)
    ColorPalettePreset.TEAL -> Color(0xFF006874)
    ColorPalettePreset.VIOLET -> Color(0xFF6750A4)
    ColorPalettePreset.AMBER -> Color(0xFF8B5000)
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun NotificationSettingsScreen(
    preferences: AppPreferences,
    onBack: () -> Unit,
    onCompletionNotificationsChange: (Boolean) -> Unit,
    onSilentNotificationsChange: (Boolean) -> Unit,
    onOpenSystemNotificationSettings: () -> Unit,
    onTestCompactNotification: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    Scaffold(
        modifier = modifier.fillMaxSize(),
        containerColor = scheme.background,
        contentColor = scheme.onBackground,
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = scheme.background,
                    scrolledContainerColor = scheme.surfaceContainer,
                ),
                title = { Text(stringResource(R.string.settings_notifications_title)) },
                navigationIcon = {
                    CellDroidHeaderIconButton(
                        onClick = onBack,
                        icon = Icons.AutoMirrored.Rounded.ArrowBack,
                        contentDescription = stringResource(R.string.action_back),
                        modifier = Modifier.padding(start = 8.dp, end = 4.dp),
                    )
                },
            )
        },
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            contentPadding = PaddingValues(
                start = MdSpacing.md,
                top = MdSpacing.xs,
                end = MdSpacing.md,
                bottom = 32.dp,
            ),
            verticalArrangement = Arrangement.spacedBy(MdSpacing.md),
        ) {
            item(key = "notif_alerts_group", contentType = "section") {
                Column {
                    CellDroidSectionHeader(
                        icon = Icons.Rounded.Notifications,
                        title = stringResource(R.string.notif_section_alerts),
                    )
                    val alertRows = buildList {
                        add(
                            CellDroidSettingsRowItem(
                                key = "completion_notifs",
                                icon = Icons.Rounded.NotificationsActive,
                                title = stringResource(R.string.notif_completion_title),
                                subtitle = stringResource(R.string.notif_completion_desc),
                                switchState = preferences.completionNotificationsEnabled to onCompletionNotificationsChange,
                            ),
                        )
                        if (preferences.completionNotificationsEnabled) {
                            add(
                                CellDroidSettingsRowItem(
                                    key = "silent_notifs",
                                    icon = Icons.Rounded.NotificationsOff,
                                    title = stringResource(R.string.notif_silent_title),
                                    subtitle = stringResource(R.string.notif_silent_desc),
                                    switchState = preferences.silentCompletionNotifications to onSilentNotificationsChange,
                                ),
                            )
                        }
                    }
                    CellDroidSegmentedGroup(alertRows)
                }
            }

            item(key = "notif_system_group", contentType = "section") {
                Column {
                    CellDroidSectionHeader(
                        icon = Icons.Rounded.SettingsApplications,
                        title = stringResource(R.string.notif_section_system),
                    )
                    CellDroidSegmentedGroup(
                        items = listOf(
                            CellDroidSettingsRowItem(
                                key = "system_channels",
                                icon = Icons.Rounded.SettingsApplications,
                                title = stringResource(R.string.notif_channels_title),
                                subtitle = stringResource(R.string.notif_channels_desc),
                                onClick = onOpenSystemNotificationSettings,
                                trailing = {
                                    Icon(
                                        imageVector = Icons.AutoMirrored.Rounded.OpenInNew,
                                        contentDescription = null,
                                        tint = scheme.primary,
                                        modifier = Modifier.size(18.dp),
                                    )
                                },
                            ),
                            CellDroidSettingsRowItem(
                                key = "test_compact_notif",
                                icon = Icons.Rounded.NotificationsActive,
                                title = stringResource(R.string.notif_test_row_title),
                                subtitle = stringResource(R.string.notif_test_row_desc),
                                trailing = {
                                    FilledTonalButton(
                                        onClick = onTestCompactNotification,
                                        shapes = ButtonDefaults.shapes(),
                                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                                        modifier = Modifier.height(36.dp),
                                    ) {
                                        Text(
                                            text = stringResource(R.string.notif_test_button),
                                            style = MaterialTheme.typography.labelLarge,
                                        )
                                    }
                                },
                            ),
                        ),
                    )
                }
            }
        }
    }
}
