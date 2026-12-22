package dev.celldroid.kit.ui.screens.settings

import android.os.Environment
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.BugReport
import androidx.compose.material.icons.rounded.Build
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material.icons.rounded.Language
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.Notifications
import androidx.compose.material.icons.rounded.Palette
import androidx.compose.material.icons.rounded.Reorder
import androidx.compose.material.icons.rounded.Save
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.material.icons.rounded.SystemUpdate
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.VpnKey
import androidx.compose.material.icons.rounded.Widgets
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.celldroid.core.crypto.UserKeyVaultStatus
import dev.celldroid.kit.BuildConfig
import dev.celldroid.kit.R
import dev.celldroid.kit.console.ConsoleConnectionState
import dev.celldroid.kit.model.AppLanguage
import dev.celldroid.kit.model.AppPreferences
import dev.celldroid.kit.model.ColorPalettePreset
import dev.celldroid.kit.model.ConsoleProfile
import dev.celldroid.kit.model.PkgTaskUi
import dev.celldroid.kit.model.ThemeMode
import dev.celldroid.kit.service.ActiveTaskMetrics
import dev.celldroid.kit.storage.CellDroidWorkspaceDirs
import dev.celldroid.kit.ui.components.CellDroidAnimatedDialog
import dev.celldroid.kit.ui.components.CellDroidCardTokens
import dev.celldroid.kit.ui.components.CellDroidHeaderIconButton
import dev.celldroid.kit.ui.components.CellDroidSectionHeader
import dev.celldroid.kit.ui.components.CellDroidSegmentedGroup
import dev.celldroid.kit.ui.components.CellDroidSettingsRowItem
import dev.celldroid.kit.ui.components.ConsoleSelectorChip
import dev.celldroid.kit.ui.components.LanguageSelectorSheet
import dev.celldroid.kit.ui.components.TasksHeaderIconButton
import dev.celldroid.kit.ui.components.labelRes
import dev.celldroid.kit.ui.components.normalizeLanguageQuery
import dev.celldroid.kit.ui.components.rememberLanguageOptions
import dev.celldroid.kit.ui.theme.MdSpacing
import dev.celldroid.kit.ui.theme.PkgStudioMotion
import dev.celldroid.kit.ui.theme.rememberReducedMotion
import java.io.File
import kotlinx.coroutines.flow.StateFlow

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun SettingsScreen(
    preferences: AppPreferences,
    isWmanInstalled: Boolean,
    hasAllFilesAccess: Boolean,
    availableAppUpdateVersion: String?,
    showTechnicalDetails: Boolean = BuildConfig.DEBUG,
    privateTokenConfigured: Boolean,
    hardwareSummary: String,
    engineLabel: String,
    onOpenAppearance: () -> Unit,
    onOpenNotifications: () -> Unit,
    onOpenModuleOrder: () -> Unit = {},
    onOpenPerformance: () -> Unit,
    onOpenKeys: () -> Unit = {},
    keyVaultStatus: UserKeyVaultStatus = UserKeyVaultStatus(),
    saveKeysSummary: String? = null,
    onOpenAppUpdate: () -> Unit,
    onPickDefaultOutputDir: () -> Unit,
    onDefaultOutputDirChange: (String) -> Unit,
    onRestoreDefaultOutputDir: () -> Unit,
    onRequestAllFilesAccess: () -> Unit,
    onLanguageChange: (AppLanguage) -> Unit,
    onWmanShortcutChange: (Boolean) -> Unit,
    onBackupSfoChange: (Boolean) -> Unit,
    onSaveManifestChange: (Boolean) -> Unit,
    onOpenAbout: () -> Unit,
    onOpenPrivateTokenDialog: () -> Unit,
    activeConsole: ConsoleProfile? = null,
    consoleState: ConsoleConnectionState = ConsoleConnectionState.Disconnected,
    onOpenConsoleConnect: (() -> Unit)? = null,
    activeTaskFlow: StateFlow<PkgTaskUi?>? = null,
    activeMetricsFlow: StateFlow<ActiveTaskMetrics?>? = null,
    onOpenTasksPanel: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val reducedMotion = rememberReducedMotion()
    val motionScheme = MaterialTheme.motionScheme
    val scheme = MaterialTheme.colorScheme
    val isDark = CellDroidCardTokens.isDarkSurface()
    val isCompactHeader = LocalConfiguration.current.screenWidthDp < 380
    val activeTask = activeTaskFlow?.collectAsStateWithLifecycle()?.value
    val activeMetrics = activeMetricsFlow?.collectAsStateWithLifecycle()?.value

    var searchOpen by rememberSaveable { mutableStateOf(false) }
    var searchQuery by rememberSaveable { mutableStateOf("") }
    var showStorageDialog by rememberSaveable { mutableStateOf(false) }
    var showLanguageSheet by rememberSaveable { mutableStateOf(false) }

    val q = searchQuery.trim()
    val normalizedQ = remember(q) { normalizeLanguageQuery(q) }
    fun matches(vararg parts: String): Boolean =
        q.isEmpty() || parts.any { it.contains(q, ignoreCase = true) }

    val languageOptions = rememberLanguageOptions(preferences.appLanguage)
    val selectedLanguageOption = remember(languageOptions, preferences.appLanguage) {
        languageOptions.firstOrNull { it.language == preferences.appLanguage } ?: languageOptions.first()
    }
    val languageTitle = stringResource(R.string.settings_language_title)
    val languageSelectorLabel = stringResource(R.string.language_selector_label)
    val languageFallbackLabel = stringResource(preferences.appLanguage.labelRes())
    val languageMatchesSearch = matches(
        languageTitle,
        languageSelectorLabel,
        selectedLanguageOption.fullLabel,
        languageFallbackLabel,
    ) || (normalizedQ.isNotEmpty() && languageOptions.any { opt ->
        opt.normalizedSearchTerms.any { term -> term.contains(normalizedQ) }
    })

    val themeLabel = stringResource(preferences.themeMode.labelRes)
    val paletteLabel = stringResource(preferences.colorPalette.labelRes())
    val appearanceDesc = if (preferences.pureBlack && preferences.themeMode != ThemeMode.LIGHT) {
        stringResource(R.string.settings_appearance_desc_amoled, themeLabel)
    } else {
        stringResource(R.string.settings_appearance_desc, themeLabel, paletteLabel)
    }
    val readableOutputDir = remember(preferences.defaultOutputDir) {
        val root = runCatching { Environment.getExternalStorageDirectory().absolutePath }.getOrNull()
            ?: "/storage/emulated/0"
        val clean = preferences.defaultOutputDir
        when {
            clean == root -> root
            clean.startsWith("$root/") -> clean.removePrefix("$root/")
            else -> clean
        }
    }

    val personalizationRows = buildList {
        add(
            CellDroidSettingsRowItem(
                key = "appearance",
                icon = Icons.Rounded.Palette,
                title = stringResource(R.string.settings_appearance_title),
                subtitle = appearanceDesc,
                onClick = onOpenAppearance,
            ),
        )
        add(
            CellDroidSettingsRowItem(
                key = "notifications",
                icon = Icons.Rounded.Notifications,
                title = stringResource(R.string.settings_notifications_title),
                subtitle = if (preferences.completionNotificationsEnabled) {
                    stringResource(R.string.settings_notifications_desc_on)
                } else {
                    stringResource(R.string.settings_notifications_desc_off)
                },
                onClick = onOpenNotifications,
            ),
        )
        add(
            CellDroidSettingsRowItem(
                key = "module_order",
                icon = Icons.Rounded.Reorder,
                title = stringResource(R.string.settings_module_order_title),
                subtitle = if (preferences.moduleOrder.isNotEmpty()) {
                    stringResource(R.string.settings_module_order_desc_custom)
                } else {
                    stringResource(R.string.settings_module_order_desc_default)
                },
                onClick = onOpenModuleOrder,
            ),
        )
        if (languageMatchesSearch) {
            add(
                CellDroidSettingsRowItem(
                    key = "language",
                    icon = Icons.Rounded.Language,
                    title = languageTitle,
                    subtitle = selectedLanguageOption.fullLabel,
                    onClick = { showLanguageSheet = true },
                ),
            )
        }
    }.filter { item ->
        item.key == "language" || matches(item.title, item.subtitle.orEmpty())
    }

    val performanceRows = listOf(
        CellDroidSettingsRowItem(
            key = "performance",
            icon = Icons.Rounded.Speed,
            title = stringResource(R.string.perf_tab_title),
            subtitle = stringResource(
                R.string.settings_performance_desc,
                stringResource(preferences.performancePolicy.labelRes),
                preferences.nativeThreads,
            ),
            onClick = onOpenPerformance,
        ),
    ).filter { matches(it.title, it.subtitle.orEmpty()) }

    val filesRows = listOf(
        CellDroidSettingsRowItem(
            key = "storage",
            icon = Icons.Rounded.FolderOpen,
            title = stringResource(R.string.settings_storage_title),
            subtitle = readableOutputDir,
            onClick = { showStorageDialog = true },
        ),
        CellDroidSettingsRowItem(
            key = "user_keys",
            icon = Icons.Rounded.Key,
            title = stringResource(R.string.keys_screen_title),
            subtitle = when {
                keyVaultStatus.hasKeys && !saveKeysSummary.isNullOrBlank() ->
                    "${stringResource(R.string.keys_settings_subtitle_loaded, keyVaultStatus.scetoolEntryCount, keyVaultStatus.curveCount)} · $saveKeysSummary"
                keyVaultStatus.hasKeys ->
                    stringResource(R.string.keys_settings_subtitle_loaded, keyVaultStatus.scetoolEntryCount, keyVaultStatus.curveCount)
                !saveKeysSummary.isNullOrBlank() -> saveKeysSummary
                else -> stringResource(R.string.keys_settings_subtitle_empty)
            },
            onClick = onOpenKeys,
        ),
        CellDroidSettingsRowItem(
            key = "backup_sfo",
            icon = Icons.Rounded.Save,
            title = if (showTechnicalDetails) {
                stringResource(R.string.settings_backup)
            } else {
                stringResource(R.string.settings_backup_clean_title)
            },
            subtitle = if (showTechnicalDetails) {
                stringResource(R.string.settings_backup_hint)
            } else {
                stringResource(R.string.settings_backup_clean_hint)
            },
            switchState = preferences.backupSfoOnSave to onBackupSfoChange,
        ),
        CellDroidSettingsRowItem(
            key = "save_manifest",
            icon = Icons.Rounded.Build,
            title = if (showTechnicalDetails) {
                stringResource(R.string.settings_manifest)
            } else {
                stringResource(R.string.settings_manifest_clean_title)
            },
            subtitle = if (showTechnicalDetails) {
                stringResource(R.string.settings_manifest_hint)
            } else {
                stringResource(R.string.settings_manifest_clean_hint)
            },
            switchState = preferences.saveRepackManifest to onSaveManifestChange,
        ),
    ).filter { matches(it.title, it.subtitle.orEmpty()) }

    val integrationsRows = listOf(
        CellDroidSettingsRowItem(
            key = "wman_shortcut",
            painterRes = if (isDark) R.drawable.ic_wmandroid_symbol_dark else R.drawable.ic_wmandroid_symbol_light,
            tintIcon = false,
            title = stringResource(R.string.settings_wman_title),
            subtitle = when {
                !isWmanInstalled -> stringResource(R.string.settings_wman_desc_missing)
                preferences.showWmanShortcut -> stringResource(R.string.settings_wman_desc_on)
                else -> stringResource(R.string.settings_wman_desc_off)
            },
            enabled = isWmanInstalled,
            switchState = (isWmanInstalled && preferences.showWmanShortcut) to onWmanShortcutChange,
        ),
    ).filter { matches(it.title, it.subtitle.orEmpty()) }

    val updateBadgeVersion = availableAppUpdateVersion?.takeIf { it.isNotBlank() }
    val updatesRows = listOf(
        CellDroidSettingsRowItem(
            key = "app_update",
            icon = Icons.Rounded.SystemUpdate,
            title = stringResource(R.string.settings_app_update_title),
            subtitle = if (updateBadgeVersion != null) {
                stringResource(R.string.settings_app_update_available, updateBadgeVersion)
            } else {
                stringResource(R.string.settings_app_update_current, BuildConfig.VERSION_NAME)
            },
            onClick = onOpenAppUpdate,
            trailing = appUpdateBadge(updateBadgeVersion),
        ),
    ).filter { matches(it.title, it.subtitle.orEmpty()) }

    val aboutRows = listOf(
        CellDroidSettingsRowItem(
            key = "about_app",
            painterRes = R.drawable.ic_celldroidkit_logo,
            title = stringResource(R.string.settings_about_title),
            subtitle = if (updateBadgeVersion != null) {
                stringResource(R.string.settings_about_update_sub, BuildConfig.VERSION_NAME, updateBadgeVersion)
            } else {
                stringResource(R.string.settings_about_version_sub, BuildConfig.VERSION_NAME)
            },
            onClick = onOpenAbout,
        ),
    ).filter { matches(it.title, it.subtitle.orEmpty()) }

    val debugRows = if (showTechnicalDetails) {
        listOf(
            CellDroidSettingsRowItem(
                key = "debug_token",
                icon = Icons.Rounded.VpnKey,
                title = stringResource(R.string.settings_debug_token_title),
                subtitle = if (privateTokenConfigured) {
                    stringResource(R.string.modules_token_already_saved)
                } else {
                    stringResource(R.string.settings_debug_token_desc)
                },
                onClick = onOpenPrivateTokenDialog,
            ),
            CellDroidSettingsRowItem(
                key = "debug_hw",
                icon = Icons.Rounded.Memory,
                title = stringResource(R.string.settings_debug_hw_title),
                subtitle = stringResource(R.string.settings_debug_hw_summary, hardwareSummary, engineLabel),
            ),
        ).filter { matches(it.title, it.subtitle.orEmpty()) }
    } else {
        emptyList()
    }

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
                    Text(
                        text = stringResource(R.string.settings_screen_title),
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                },
                actions = {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(if (isCompactHeader) 0.dp else 4.dp),
                        modifier = Modifier.padding(end = if (isCompactHeader) 4.dp else 8.dp),
                    ) {
                        if (onOpenConsoleConnect != null) {
                            ConsoleSelectorChip(
                                activeConsole = activeConsole,
                                connectionState = consoleState,
                                onClick = onOpenConsoleConnect,
                                compact = true,
                            )
                        }
                        TasksHeaderIconButton(
                            activeTask = activeTask,
                            activeMetrics = activeMetrics,
                            onClick = onOpenTasksPanel,
                        )
                        CellDroidHeaderIconButton(
                            onClick = {
                                searchOpen = !searchOpen
                                if (!searchOpen) searchQuery = ""
                            },
                            icon = if (searchOpen) Icons.Rounded.Close else Icons.Rounded.Search,
                            contentDescription = stringResource(R.string.settings_search_hint),
                        )
                    }
                },
            )
        },
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .imePadding(),
            contentPadding = PaddingValues(
                start = MdSpacing.md,
                top = MdSpacing.xs,
                end = MdSpacing.md,
                bottom = 112.dp,
            ),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (searchOpen) {
                item(key = "settings_search", contentType = "search") {
                    AnimatedVisibility(
                        visible = searchOpen,
                        enter = PkgStudioMotion.revealEnter(reducedMotion, motionScheme),
                        exit = PkgStudioMotion.revealExit(reducedMotion, motionScheme),
                    ) {
                        OutlinedTextField(
                            value = searchQuery,
                            onValueChange = { searchQuery = it },
                            placeholder = { Text(stringResource(R.string.settings_search_hint)) },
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

            if (personalizationRows.isNotEmpty()) {
                item(key = "sec_personalization", contentType = "section") {
                    Column {
                        CellDroidSectionHeader(
                            icon = Icons.Rounded.Tune,
                            title = stringResource(R.string.settings_section_personalization),
                        )
                        CellDroidSegmentedGroup(personalizationRows)
                    }
                }
            }

            if (performanceRows.isNotEmpty()) {
                item(key = "sec_performance", contentType = "section") {
                    Column {
                        CellDroidSectionHeader(
                            icon = Icons.Rounded.Speed,
                            title = stringResource(R.string.perf_tab_title),
                        )
                        CellDroidSegmentedGroup(performanceRows)
                    }
                }
            }

            if (filesRows.isNotEmpty()) {
                item(key = "sec_files", contentType = "section") {
                    Column {
                        CellDroidSectionHeader(
                            icon = Icons.Rounded.FolderOpen,
                            title = stringResource(R.string.settings_section_files),
                        )
                        CellDroidSegmentedGroup(filesRows)
                    }
                }
            }

            if (integrationsRows.isNotEmpty()) {
                item(key = "sec_integrations", contentType = "section") {
                    Column {
                        CellDroidSectionHeader(
                            icon = Icons.Rounded.Widgets,
                            title = stringResource(R.string.settings_section_integrations),
                        )
                        CellDroidSegmentedGroup(integrationsRows)
                    }
                }
            }

            if (updatesRows.isNotEmpty()) {
                item(key = "sec_updates", contentType = "section") {
                    Column {
                        CellDroidSectionHeader(
                            icon = Icons.Rounded.SystemUpdate,
                            title = stringResource(R.string.settings_section_updates),
                        )
                        CellDroidSegmentedGroup(updatesRows)
                    }
                }
            }

            if (aboutRows.isNotEmpty()) {
                item(key = "sec_about", contentType = "section") {
                    Column {
                        CellDroidSectionHeader(
                            icon = Icons.Rounded.Info,
                            title = stringResource(R.string.settings_section_about),
                        )
                        CellDroidSegmentedGroup(aboutRows)
                    }
                }
            }

            if (debugRows.isNotEmpty()) {
                item(key = "sec_debug", contentType = "section") {
                    Column {
                        CellDroidSectionHeader(
                            icon = Icons.Rounded.BugReport,
                            title = stringResource(R.string.settings_section_debug),
                        )
                        CellDroidSegmentedGroup(debugRows)
                    }
                }
            }

            if (
                personalizationRows.isEmpty() &&
                performanceRows.isEmpty() &&
                filesRows.isEmpty() &&
                integrationsRows.isEmpty() &&
                updatesRows.isEmpty() &&
                aboutRows.isEmpty() &&
                debugRows.isEmpty()
            ) {
                item(key = "settings_empty", contentType = "empty") {
                    Surface(
                        shape = RoundedCornerShape(CellDroidCardTokens.OuterCorner),
                        color = CellDroidCardTokens.cardFill(),
                        contentColor = scheme.onSurface,
                        border = CellDroidCardTokens.cardBorder(),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Box(modifier = Modifier.padding(MdSpacing.lg), contentAlignment = Alignment.Center) {
                            Text(
                                text = stringResource(R.string.settings_empty_search, q),
                                style = MaterialTheme.typography.bodyMedium,
                                color = scheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        }
    }

    var dirDraft by rememberSaveable(preferences.defaultOutputDir) { mutableStateOf(preferences.defaultOutputDir) }
    LaunchedEffect(showStorageDialog, preferences.defaultOutputDir) {
        if (showStorageDialog) {
            dirDraft = preferences.defaultOutputDir
        }
    }
    CellDroidAnimatedDialog(
        visible = showStorageDialog,
        onDismissRequest = { showStorageDialog = false },
        title = { Text(stringResource(R.string.settings_storage_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(MdSpacing.sm)) {
                OutlinedTextField(
                    value = dirDraft,
                    onValueChange = { dirDraft = it },
                    label = { Text(stringResource(R.string.settings_output)) },
                    maxLines = 2,
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    text = stringResource(
                        R.string.settings_storage_root_note,
                        "${File(dirDraft).name}/${CellDroidWorkspaceDirs.PKG_STUDIO_DIR_NAME}",
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = scheme.onSurfaceVariant,
                )
                OutlinedButton(
                    onClick = {
                        showStorageDialog = false
                        onPickDefaultOutputDir()
                    },
                    shapes = ButtonDefaults.shapes(),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Icon(Icons.Rounded.FolderOpen, contentDescription = null, modifier = Modifier.size(18.dp))
                    Text(
                        text = stringResource(R.string.settings_pick),
                        modifier = Modifier.padding(start = 6.dp),
                    )
                }
                TextButton(
                    onClick = {
                        val rootDefault = CellDroidWorkspaceDirs.defaultRootDir().absolutePath
                        dirDraft = rootDefault
                        onRestoreDefaultOutputDir()
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(stringResource(R.string.settings_storage_restore_default))
                }
                if (!hasAllFilesAccess) {
                    OutlinedButton(
                        onClick = {
                            showStorageDialog = false
                            onRequestAllFilesAccess()
                        },
                        shapes = ButtonDefaults.shapes(),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(stringResource(R.string.settings_storage_grant_root))
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    onDefaultOutputDirChange(dirDraft.trim().ifBlank { preferences.defaultOutputDir })
                    showStorageDialog = false
                },
                shapes = ButtonDefaults.shapes(),
            ) {
                Text(stringResource(R.string.action_save))
            }
        },
        dismissButton = {
            TextButton(
                onClick = { showStorageDialog = false },
                shapes = ButtonDefaults.shapes(),
            ) {
                Text(stringResource(R.string.action_cancel))
            }
        },
    )

    if (showLanguageSheet) {
        LanguageSelectorSheet(
            selectedLanguage = preferences.appLanguage,
            onSelectLanguage = onLanguageChange,
            onDismiss = { showLanguageSheet = false },
        )
    }
}

internal fun AppLanguage.labelRes(): Int = when (this) {
    AppLanguage.SYSTEM -> R.string.settings_language_system
    AppLanguage.PT_BR -> R.string.settings_language_pt_br
    AppLanguage.EN_US -> R.string.settings_language_en_us
    AppLanguage.ES -> R.string.settings_language_es
}

internal fun ColorPalettePreset.labelRes(): Int = when (this) {
    ColorPalettePreset.CONSOLE -> R.string.palette_console
    ColorPalettePreset.TEAL -> R.string.palette_teal
    ColorPalettePreset.VIOLET -> R.string.palette_violet
    ColorPalettePreset.AMBER -> R.string.palette_amber
}

/**
 * O selo precisa ser criado fora da composição: uma lambda @Composable condicional dentro de
 * SettingsScreen desloca os slots do Compose quando a atualização é detectada e fecha o app.
 */
private fun appUpdateBadge(version: String?): (@Composable () -> Unit)? =
    version?.let { available -> { AppUpdateBadge(available) } }

@Composable
private fun AppUpdateBadge(version: String) {
    Surface(
        shape = CircleShape,
        color = MaterialTheme.colorScheme.tertiaryContainer,
        contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
    ) {
        Text(
            text = "v$version",
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
        )
    }
}
