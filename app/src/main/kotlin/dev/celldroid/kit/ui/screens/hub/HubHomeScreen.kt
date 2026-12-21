package dev.celldroid.kit.ui.screens.hub

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.CloudDownload
import androidx.compose.material.icons.rounded.Extension
import androidx.compose.material.icons.rounded.Notifications
import androidx.compose.material.icons.rounded.Router
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.SystemUpdate
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.celldroid.kit.BuildConfig
import dev.celldroid.kit.R
import dev.celldroid.kit.console.ConsoleConnectionState
import dev.celldroid.kit.model.ConsoleProfile
import dev.celldroid.kit.model.ModuleOrderRules
import dev.celldroid.kit.model.PkgTaskUi
import dev.celldroid.kit.service.ActiveTaskMetrics
import dev.celldroid.kit.ui.components.ConsoleSelectorChip
import dev.celldroid.kit.ui.components.TasksHeaderIconButton
import dev.celldroid.kit.ui.modules.ModuleCardStatus
import dev.celldroid.kit.ui.modules.ModuleHubItemUi
import dev.celldroid.kit.ui.modules.resolveModuleIcon
import dev.celldroid.kit.ui.theme.ExpressiveIconContainer
import dev.celldroid.kit.ui.theme.ExpressiveWavyProgress
import dev.celldroid.kit.ui.theme.MdSpacing
import dev.celldroid.kit.ui.theme.PkgStudioExpressiveShapes
import dev.celldroid.kit.ui.theme.PkgStudioMotion
import dev.celldroid.kit.ui.theme.PkgStudioShapes
import dev.celldroid.kit.ui.theme.expressiveItemModifier
import dev.celldroid.kit.ui.theme.expressivePressScale
import dev.celldroid.kit.ui.theme.rememberReducedMotion
import kotlinx.coroutines.flow.StateFlow

data class HubEmbeddedApp(
    val id: String,
    val title: String,
    val subtitle: String,
    val icon: ImageVector,
    val onOpen: () -> Unit,
)

private object HubLaunchCardTokens {
    val CardMinHeight = 100.dp
    val CardCompactMinHeight = 92.dp
    val HorizontalPadding = 18.dp
    val VerticalPadding = 18.dp
    val ContentGap = 16.dp
    val TextGap = 5.dp
    val BadgeSize = 56.dp
    val BadgeCompactSize = 52.dp
    val BadgeIconSize = 28.dp
    val BadgeCompactIconSize = 26.dp
    val BadgeLogoSize = 36.dp
    val TitleFontSize = 18.sp
    val TitleLineHeight = 23.sp
    val SubtitleFontSize = 14.sp
    val SubtitleLineHeight = 19.sp
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun HubHomeScreen(
    embeddedApps: List<HubEmbeddedApp>,
    installedModules: List<ModuleHubItemUi>,
    isWmanInstalled: Boolean,
    wmanShortcutEnabled: Boolean,
    activeConsole: ConsoleProfile?,
    consoleState: ConsoleConnectionState,
    availableAppUpdateVersion: String?,
    activeTaskFlow: StateFlow<PkgTaskUi?>,
    debugEngineLabel: String,
    onOpenWmanShortcut: () -> Unit,
    onOpenConsoleConnect: () -> Unit,
    onOpenModule: (String) -> Unit,
    onOpenMoreModules: () -> Unit,
    onOpenAppUpdate: () -> Unit,
    onOpenTaskProgress: () -> Unit,
    moduleOrder: List<String> = emptyList(),
    activeMetricsFlow: StateFlow<ActiveTaskMetrics?>? = null,
    onOpenTasksPanel: () -> Unit = onOpenTaskProgress,
    modifier: Modifier = Modifier,
) {
    val reducedMotion = rememberReducedMotion()
    val motionScheme = MaterialTheme.motionScheme
    val scheme = MaterialTheme.colorScheme
    val isDark = scheme.background.luminance() < 0.5f
    val activeTask by activeTaskFlow.collectAsStateWithLifecycle()
    val activeMetrics = activeMetricsFlow?.collectAsStateWithLifecycle()?.value

    var searchOpen by rememberSaveable { mutableStateOf(false) }
    var searchQuery by rememberSaveable { mutableStateOf("") }
    var snoozedAppVersion by rememberSaveable { mutableStateOf<String?>(null) }
    var snoozedModuleKey by rememberSaveable { mutableStateOf<String?>(null) }
    var snoozedTaskId by rememberSaveable { mutableStateOf<String?>(null) }

    val q = searchQuery.trim()
    val moduleUpdateItem = installedModules.firstOrNull { it.status == ModuleCardStatus.UPDATE_AVAILABLE }
    val currentModuleKey = moduleUpdateItem?.let {
        "${it.id}:${it.catalogVersion ?: it.installedVersion.orEmpty()}"
    }

    val snoozedCount = listOf(
        activeTask != null && snoozedTaskId == activeTask?.id,
        !availableAppUpdateVersion.isNullOrBlank() && snoozedAppVersion == availableAppUpdateVersion,
        currentModuleKey != null && snoozedModuleKey == currentModuleKey,
    ).count { it }

    val filteredEmbedded = remember(embeddedApps, q) {
        if (q.isEmpty()) embeddedApps else embeddedApps.filter {
            it.title.contains(q, ignoreCase = true) || it.subtitle.contains(q, ignoreCase = true)
        }
    }
    val wmanTitle = stringResource(R.string.wman_shortcut_title)
    val wmanSub = stringResource(R.string.wman_shortcut_subtitle)
    val showWmanCard = isWmanInstalled && wmanShortcutEnabled && (
        q.isEmpty() || wmanTitle.contains(q, ignoreCase = true) || wmanSub.contains(q, ignoreCase = true)
        )
    val filteredInstalled = remember(installedModules, q) {
        val installedOnly = installedModules.filter {
            it.status == ModuleCardStatus.INSTALLED || it.status == ModuleCardStatus.UPDATE_AVAILABLE
        }
        if (q.isEmpty()) installedOnly else installedOnly.filter {
            it.title.contains(q, ignoreCase = true) || it.description.contains(q, ignoreCase = true)
        }
    }
    val hasCustomOrder = moduleOrder.isNotEmpty()
    val customOrderedCards = remember(hasCustomOrder, moduleOrder, filteredEmbedded, filteredInstalled) {
        if (!hasCustomOrder) {
            emptyList()
        } else {
            val combined = buildList<Any>(filteredEmbedded.size + filteredInstalled.size) {
                addAll(filteredEmbedded)
                addAll(filteredInstalled)
            }
            ModuleOrderRules.sortBySavedOrder(combined, moduleOrder) { entry ->
                when (entry) {
                    is HubEmbeddedApp -> entry.id
                    is ModuleHubItemUi -> entry.id
                    else -> ""
                }
            }
        }
    }
    val moreTitle = stringResource(R.string.hub_more_modules_title)
    val moreSub = stringResource(R.string.hub_more_modules_subtitle)
    val showMoreCard = q.isEmpty() || moreTitle.contains(q, ignoreCase = true) || moreSub.contains(q, ignoreCase = true)

    Scaffold(
        modifier = modifier.fillMaxSize(),
        containerColor = Color.Transparent,
        contentColor = scheme.onBackground,
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = Color.Transparent,
                    scrolledContainerColor = scheme.surfaceContainer,
                ),
                title = {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_celldroidkit_logo),
                            contentDescription = null,
                            tint = scheme.onBackground,
                            modifier = Modifier.size(30.dp),
                        )
                        Text(
                            text = stringResource(R.string.app_name),
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                },
                actions = {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier.padding(end = 8.dp),
                    ) {
                        if (snoozedCount > 0) {
                            IconButton(
                                onClick = {
                                    snoozedAppVersion = null
                                    snoozedModuleKey = null
                                    snoozedTaskId = null
                                },
                            ) {
                                BadgedBox(badge = { Badge { Text(snoozedCount.toString()) } }) {
                                    Icon(
                                        imageVector = Icons.Rounded.Notifications,
                                        contentDescription = stringResource(R.string.hub_restore_alerts),
                                    )
                                }
                            }
                        }

                        ConsoleSelectorChip(
                            activeConsole = activeConsole,
                            connectionState = consoleState,
                            onClick = onOpenConsoleConnect,
                            compact = true,
                        )

                        TasksHeaderIconButton(
                            activeTask = activeTask,
                            activeMetrics = activeMetrics,
                            onClick = onOpenTasksPanel,
                        )

                        IconButton(
                            onClick = {
                                searchOpen = !searchOpen
                                if (!searchOpen) searchQuery = ""
                            },
                        ) {
                            Icon(
                                imageVector = if (searchOpen) Icons.Rounded.Close else Icons.Rounded.Search,
                                contentDescription = stringResource(R.string.hub_search_hint),
                            )
                        }
                    }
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
                bottom = 104.dp,
            ),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (searchOpen) {
                item(key = "hub_search", contentType = "search") {
                    AnimatedVisibility(
                        visible = searchOpen,
                        enter = PkgStudioMotion.revealEnter(reducedMotion, motionScheme),
                        exit = PkgStudioMotion.revealExit(reducedMotion, motionScheme),
                    ) {
                        OutlinedTextField(
                            value = searchQuery,
                            onValueChange = { searchQuery = it },
                            placeholder = { Text(stringResource(R.string.hub_search_hint)) },
                            leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null) },
                            trailingIcon = {
                                if (searchQuery.isNotEmpty()) {
                                    IconButton(onClick = { searchQuery = "" }) {
                                        Icon(Icons.Rounded.Close, contentDescription = stringResource(R.string.action_clear))
                                    }
                                }
                            },
                            singleLine = true,
                            shape = CircleShape,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }

            item(key = "hub_hero", contentType = "hero") {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = stringResource(R.string.hub_hero_title),
                        style = MaterialTheme.typography.headlineSmall,
                        fontWeight = FontWeight.Bold,
                        color = scheme.onBackground,
                    )
                    Text(
                        text = if (BuildConfig.DEBUG) {
                            stringResource(R.string.hub_hero_subtitle_debug, debugEngineLabel)
                        } else {
                            stringResource(R.string.hub_hero_subtitle)
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = scheme.onSurfaceVariant,
                    )
                }
            }

            // No máximo 1 banner de alerta na tela inicial para manter os cards legíveis acima do dock.
            val currentTask = activeTask
            val appUpdateVer = availableAppUpdateVersion?.takeIf { it.isNotBlank() }

            if (currentTask != null && snoozedTaskId != currentTask.id) {
                item(key = "hub_alert_task", contentType = "alert") {
                    Card(
                        onClick = onOpenTaskProgress,
                        shape = PkgStudioShapes.medium,
                        colors = CardDefaults.cardColors(
                            containerColor = scheme.tertiaryContainer,
                            contentColor = scheme.onTertiaryContainer,
                        ),
                    ) {
                        Column(
                            modifier = Modifier.padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = currentTask.title,
                                        style = MaterialTheme.typography.labelLarge,
                                        fontWeight = FontWeight.Bold,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        text = stringResource(
                                            R.string.hub_task_banner_sub,
                                            (currentTask.progressFraction * 100f).toInt().coerceIn(0, 100),
                                        ),
                                        style = MaterialTheme.typography.bodySmall,
                                    )
                                }
                                IconButton(
                                    onClick = { snoozedTaskId = currentTask.id },
                                ) {
                                    Icon(
                                        Icons.Rounded.Close,
                                        contentDescription = stringResource(R.string.hub_dismiss_alert),
                                        modifier = Modifier.size(16.dp),
                                    )
                                }
                            }
                            ExpressiveWavyProgress(
                                progress = if (currentTask.totalBytes > 0L) currentTask.progressFraction else null,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }
                }
            } else if (appUpdateVer != null && snoozedAppVersion != appUpdateVer) {
                item(key = "hub_alert_app_update", contentType = "alert") {
                    HubAlertBannerCard(
                        icon = Icons.Rounded.SystemUpdate,
                        title = stringResource(R.string.hub_app_update_banner_title),
                        body = stringResource(R.string.hub_app_update_banner_body, appUpdateVer),
                        onClick = onOpenAppUpdate,
                        onDismiss = { snoozedAppVersion = appUpdateVer },
                    )
                }
            } else if (moduleUpdateItem != null && currentModuleKey != null && snoozedModuleKey != currentModuleKey) {
                item(key = "hub_alert_module_update", contentType = "alert") {
                    HubAlertBannerCard(
                        icon = Icons.Rounded.CloudDownload,
                        title = stringResource(R.string.hub_module_update_banner_title, moduleUpdateItem.title),
                        body = stringResource(R.string.hub_module_update_banner_body),
                        onClick = onOpenMoreModules,
                        onDismiss = { snoozedModuleKey = currentModuleKey },
                    )
                }
            }

            if (hasCustomOrder) {
                if (customOrderedCards.isNotEmpty()) {
                    items(
                        items = customOrderedCards,
                        key = { entry ->
                            when (entry) {
                                is HubEmbeddedApp -> "embedded_${entry.id}"
                                is ModuleHubItemUi -> "hub_mod_${entry.id}"
                                else -> entry.hashCode()
                            }
                        },
                        contentType = { entry ->
                            if (entry is HubEmbeddedApp) "embedded_app" else "hub_module"
                        },
                    ) { entry ->
                        when (entry) {
                            is HubEmbeddedApp -> HubEmbeddedToolCard(
                                app = entry,
                                modifier = expressiveItemModifier(Modifier.fillMaxWidth()),
                            )
                            is ModuleHubItemUi -> HubInstalledModuleCard(
                                mod = entry,
                                onOpen = { onOpenModule(entry.id) },
                                modifier = expressiveItemModifier(Modifier.fillMaxWidth()),
                            )
                        }
                    }
                } else if (!showWmanCard && q.isEmpty()) {
                    item(key = "hub_no_tools_yet", contentType = "empty_home") {
                        Card(
                            shape = PkgStudioShapes.large,
                            colors = CardDefaults.cardColors(
                                containerColor = scheme.surfaceContainer,
                                contentColor = scheme.onSurface,
                            ),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(
                                modifier = Modifier.padding(MdSpacing.md),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Text(
                                    text = stringResource(R.string.hub_empty_installed_title),
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.Bold,
                                )
                                Text(
                                    text = stringResource(R.string.hub_empty_installed_body),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = scheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }

                if (showWmanCard) {
                    item(key = "hub_wman_shortcut", contentType = "wman_shortcut") {
                        HubWmanShortcutCard(
                            isDark = isDark,
                            title = wmanTitle,
                            subtitle = wmanSub,
                            onClick = onOpenWmanShortcut,
                            modifier = expressiveItemModifier(Modifier.fillMaxWidth()),
                        )
                    }
                }
            } else {
                if (filteredEmbedded.isNotEmpty()) {
                    items(
                        items = filteredEmbedded,
                        key = { "embedded_${it.id}" },
                        contentType = { "embedded_app" },
                    ) { app ->
                        HubEmbeddedToolCard(
                            app = app,
                            modifier = expressiveItemModifier(Modifier.fillMaxWidth()),
                        )
                    }
                }

                if (showWmanCard) {
                    item(key = "hub_wman_shortcut", contentType = "wman_shortcut") {
                        HubWmanShortcutCard(
                            isDark = isDark,
                            title = wmanTitle,
                            subtitle = wmanSub,
                            onClick = onOpenWmanShortcut,
                            modifier = expressiveItemModifier(Modifier.fillMaxWidth()),
                        )
                    }
                }

                if (filteredInstalled.isNotEmpty()) {
                    item(key = "hub_modules_header", contentType = "section_header") {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            modifier = Modifier.padding(top = 2.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Extension,
                                contentDescription = null,
                                tint = scheme.primary,
                                modifier = Modifier.size(16.dp),
                            )
                            Text(
                                text = stringResource(R.string.hub_installed_modules, filteredInstalled.size),
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.Bold,
                                color = scheme.primary,
                            )
                        }
                    }

                    items(
                        items = filteredInstalled,
                        key = { "hub_mod_${it.id}" },
                        contentType = { "hub_module" },
                    ) { mod ->
                        HubInstalledModuleCard(
                            mod = mod,
                            onOpen = { onOpenModule(mod.id) },
                            modifier = expressiveItemModifier(Modifier.fillMaxWidth()),
                        )
                    }
                } else if (filteredEmbedded.isEmpty() && !showWmanCard && q.isEmpty()) {
                    item(key = "hub_no_tools_yet", contentType = "empty_home") {
                        Card(
                            shape = PkgStudioShapes.large,
                            colors = CardDefaults.cardColors(
                                containerColor = scheme.surfaceContainer,
                                contentColor = scheme.onSurface,
                            ),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(
                                modifier = Modifier.padding(MdSpacing.md),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Text(
                                    text = stringResource(R.string.hub_empty_installed_title),
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.Bold,
                                )
                                Text(
                                    text = stringResource(R.string.hub_empty_installed_body),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = scheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            }

            if (showMoreCard) {
                item(key = "hub_more_modules", contentType = "more_modules") {
                    val interaction = remember { MutableInteractionSource() }
                    Card(
                        onClick = onOpenMoreModules,
                        interactionSource = interaction,
                        shape = PkgStudioShapes.large,
                        colors = CardDefaults.cardColors(
                            containerColor = scheme.surfaceContainerLow,
                            contentColor = scheme.onSurface,
                        ),
                        border = BorderStroke(1.dp, scheme.outline.copy(alpha = 0.7f)),
                        modifier = expressiveItemModifier(
                            Modifier
                                .fillMaxWidth()
                                .expressivePressScale(interaction),
                        ),
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = HubLaunchCardTokens.CardCompactMinHeight)
                                .padding(
                                    horizontal = HubLaunchCardTokens.HorizontalPadding,
                                    vertical = HubLaunchCardTokens.VerticalPadding,
                                ),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(HubLaunchCardTokens.ContentGap),
                        ) {
                            ExpressiveIconContainer(
                                icon = Icons.Rounded.Add,
                                containerColor = scheme.secondaryContainer,
                                contentColor = scheme.onSecondaryContainer,
                                shape = RoundedCornerShape(16.dp),
                                containerSize = HubLaunchCardTokens.BadgeCompactSize,
                                iconSize = HubLaunchCardTokens.BadgeCompactIconSize,
                            )
                            Column(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(HubLaunchCardTokens.TextGap),
                            ) {
                                Text(
                                    text = moreTitle,
                                    style = MaterialTheme.typography.titleMedium.copy(
                                        fontSize = HubLaunchCardTokens.TitleFontSize,
                                        lineHeight = HubLaunchCardTokens.TitleLineHeight,
                                    ),
                                    fontWeight = FontWeight.Bold,
                                )
                                Text(
                                    text = moreSub,
                                    style = MaterialTheme.typography.bodyMedium.copy(
                                        fontSize = HubLaunchCardTokens.SubtitleFontSize,
                                        lineHeight = HubLaunchCardTokens.SubtitleLineHeight,
                                    ),
                                    color = scheme.onSurfaceVariant,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            Icon(
                                imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                                contentDescription = null,
                                tint = scheme.onSurfaceVariant,
                                modifier = Modifier.size(24.dp),
                            )
                        }
                    }
                }
            }

            if (filteredEmbedded.isEmpty() && !showWmanCard && filteredInstalled.isEmpty() && !showMoreCard && q.isNotEmpty()) {
                item(key = "hub_empty_search", contentType = "empty_search") {
                    Surface(
                        shape = PkgStudioShapes.large,
                        color = scheme.surfaceContainer,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Box(modifier = Modifier.padding(MdSpacing.lg), contentAlignment = Alignment.Center) {
                            Text(
                                text = stringResource(R.string.hub_empty_search, q),
                                style = MaterialTheme.typography.bodyMedium,
                                color = scheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun HubAlertBannerCard(
    icon: ImageVector,
    title: String,
    body: String,
    onClick: () -> Unit,
    onDismiss: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    Card(
        onClick = onClick,
        shape = PkgStudioShapes.medium,
        colors = CardDefaults.cardColors(
            containerColor = scheme.secondaryContainer,
            contentColor = scheme.onSecondaryContainer,
        ),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                modifier = Modifier.size(20.dp),
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = body,
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            IconButton(
                onClick = onDismiss,
            ) {
                Icon(
                    imageVector = Icons.Rounded.Close,
                    contentDescription = stringResource(R.string.hub_dismiss_alert),
                    modifier = Modifier.size(16.dp),
                )
            }
        }
    }
}

@Composable
private fun HubEmbeddedToolCard(
    app: HubEmbeddedApp,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    val interaction = remember { MutableInteractionSource() }
    Card(
        onClick = app.onOpen,
        interactionSource = interaction,
        shape = PkgStudioShapes.large,
        colors = CardDefaults.cardColors(
            containerColor = scheme.primaryContainer,
            contentColor = scheme.onPrimaryContainer,
        ),
        modifier = modifier.expressivePressScale(interaction),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = HubLaunchCardTokens.CardMinHeight)
                .padding(
                    horizontal = HubLaunchCardTokens.HorizontalPadding,
                    vertical = HubLaunchCardTokens.VerticalPadding,
                ),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(HubLaunchCardTokens.ContentGap),
        ) {
            ExpressiveIconContainer(
                icon = app.icon,
                containerColor = scheme.onPrimaryContainer.copy(alpha = 0.14f),
                contentColor = scheme.onPrimaryContainer,
                shape = PkgStudioExpressiveShapes.cookie6Sided(),
                containerSize = HubLaunchCardTokens.BadgeSize,
                iconSize = HubLaunchCardTokens.BadgeIconSize,
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(HubLaunchCardTokens.TextGap),
            ) {
                Text(
                    text = app.title,
                    style = MaterialTheme.typography.titleMedium.copy(
                        fontSize = HubLaunchCardTokens.TitleFontSize,
                        lineHeight = HubLaunchCardTokens.TitleLineHeight,
                    ),
                    fontWeight = FontWeight.Bold,
                )
                Text(
                    text = app.subtitle,
                    style = MaterialTheme.typography.bodyMedium.copy(
                        fontSize = HubLaunchCardTokens.SubtitleFontSize,
                        lineHeight = HubLaunchCardTokens.SubtitleLineHeight,
                    ),
                    color = scheme.onPrimaryContainer.copy(alpha = 0.86f),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Icon(
                imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                contentDescription = null,
                tint = scheme.onPrimaryContainer.copy(alpha = 0.8f),
                modifier = Modifier.size(24.dp),
            )
        }
    }
}

@Composable
private fun HubWmanShortcutCard(
    isDark: Boolean,
    title: String,
    subtitle: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    val interaction = remember { MutableInteractionSource() }
    Card(
        onClick = onClick,
        interactionSource = interaction,
        shape = PkgStudioShapes.large,
        colors = CardDefaults.cardColors(
            containerColor = scheme.surfaceContainerHigh,
            contentColor = scheme.onSurface,
        ),
        border = BorderStroke(1.dp, scheme.outlineVariant.copy(alpha = 0.7f)),
        modifier = modifier.expressivePressScale(interaction),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = HubLaunchCardTokens.CardMinHeight)
                .padding(
                    horizontal = HubLaunchCardTokens.HorizontalPadding,
                    vertical = HubLaunchCardTokens.VerticalPadding,
                ),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(HubLaunchCardTokens.ContentGap),
        ) {
            Surface(
                shape = RoundedCornerShape(18.dp),
                color = scheme.surfaceContainerHighest,
                border = BorderStroke(1.dp, scheme.outlineVariant.copy(alpha = 0.55f)),
                modifier = Modifier.size(HubLaunchCardTokens.BadgeSize),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Image(
                        painter = painterResource(
                            if (isDark) R.drawable.ic_wmandroid_symbol_dark else R.drawable.ic_wmandroid_symbol_light,
                        ),
                        contentDescription = null,
                        modifier = Modifier.size(HubLaunchCardTokens.BadgeLogoSize),
                    )
                }
            }
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(HubLaunchCardTokens.TextGap),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleMedium.copy(
                            fontSize = HubLaunchCardTokens.TitleFontSize,
                            lineHeight = HubLaunchCardTokens.TitleLineHeight,
                        ),
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.weight(1f),
                    )
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = scheme.tertiaryContainer,
                        contentColor = scheme.onTertiaryContainer,
                    ) {
                        Text(
                            text = stringResource(R.string.wman_shortcut_badge),
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                        )
                    }
                }
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodyMedium.copy(
                        fontSize = HubLaunchCardTokens.SubtitleFontSize,
                        lineHeight = HubLaunchCardTokens.SubtitleLineHeight,
                    ),
                    color = scheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Icon(
                imageVector = Icons.AutoMirrored.Rounded.OpenInNew,
                contentDescription = null,
                tint = scheme.onSurfaceVariant,
                modifier = Modifier.size(22.dp),
            )
        }
    }
}

@Composable
private fun HubInstalledModuleCard(
    mod: ModuleHubItemUi,
    onOpen: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    val interaction = remember { MutableInteractionSource() }
    val isUpdate = mod.status == ModuleCardStatus.UPDATE_AVAILABLE
    Card(
        onClick = onOpen,
        interactionSource = interaction,
        shape = PkgStudioShapes.large,
        colors = CardDefaults.cardColors(
            containerColor = scheme.surfaceContainerHigh,
            contentColor = scheme.onSurface,
        ),
        border = BorderStroke(1.dp, scheme.outlineVariant.copy(alpha = 0.65f)),
        modifier = modifier.expressivePressScale(interaction),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = HubLaunchCardTokens.CardMinHeight)
                .padding(
                    horizontal = HubLaunchCardTokens.HorizontalPadding,
                    vertical = HubLaunchCardTokens.VerticalPadding,
                ),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(HubLaunchCardTokens.ContentGap),
        ) {
            ExpressiveIconContainer(
                icon = resolveModuleIcon(mod.iconName),
                containerColor = scheme.primaryContainer,
                contentColor = scheme.onPrimaryContainer,
                shape = if (isUpdate) PkgStudioExpressiveShapes.slanted() else PkgStudioExpressiveShapes.cookie6Sided(),
                containerSize = HubLaunchCardTokens.BadgeSize,
                iconSize = HubLaunchCardTokens.BadgeIconSize,
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(HubLaunchCardTokens.TextGap),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = mod.title,
                        style = MaterialTheme.typography.titleMedium.copy(
                            fontSize = HubLaunchCardTokens.TitleFontSize,
                            lineHeight = HubLaunchCardTokens.TitleLineHeight,
                        ),
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.weight(1f),
                    )
                    if (isUpdate) {
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = scheme.tertiaryContainer,
                            contentColor = scheme.onTertiaryContainer,
                        ) {
                            Text(
                                text = stringResource(R.string.modules_status_update),
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                            )
                        }
                    }
                }
                if (mod.description.isNotBlank()) {
                    Text(
                        text = mod.description,
                        style = MaterialTheme.typography.bodyMedium.copy(
                            fontSize = HubLaunchCardTokens.SubtitleFontSize,
                            lineHeight = HubLaunchCardTokens.SubtitleLineHeight,
                        ),
                        color = scheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Icon(
                imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                contentDescription = null,
                tint = scheme.onSurfaceVariant,
                modifier = Modifier.size(24.dp),
            )
        }
    }
}
