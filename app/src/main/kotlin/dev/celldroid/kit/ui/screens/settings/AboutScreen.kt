package dev.celldroid.kit.ui.screens.settings

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.Article
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.BugReport
import androidx.compose.material.icons.rounded.Code
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Devices
import androidx.compose.material.icons.rounded.Explore
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Public
import androidx.compose.material.icons.rounded.VerifiedUser
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.celldroid.kit.BuildConfig
import dev.celldroid.kit.R
import dev.celldroid.kit.ui.components.CellDroidCardTokens
import dev.celldroid.kit.ui.components.CellDroidHeaderIconButton
import dev.celldroid.kit.ui.components.CellDroidSectionHeader
import dev.celldroid.kit.ui.components.CellDroidSegmentedGroup
import dev.celldroid.kit.ui.components.CellDroidSettingsRowItem
import dev.celldroid.kit.ui.theme.MdSpacing
import dev.celldroid.kit.ui.theme.PkgStudioExpressiveShapes
import dev.celldroid.kit.ui.theme.expressivePressScale

private const val URL_GITHUB_REPO = "https://github.com/rorati/CellDroidKit"
private const val URL_GITHUB_ISSUES = "https://github.com/rorati/CellDroidKit/issues"

@OptIn(
    ExperimentalMaterial3Api::class,
    ExperimentalMaterial3ExpressiveApi::class,
    ExperimentalLayoutApi::class,
)
@Composable
fun AboutScreen(
    releaseChangelog: String?,
    engineLabel: String,
    onBack: () -> Unit,
    onReplayOnboarding: () -> Unit,
    onOpenUrl: (String) -> Unit,
    onDiagnosticsCopied: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val haptics = LocalHapticFeedback.current
    val scheme = MaterialTheme.colorScheme
    val isDark = CellDroidCardTokens.isDarkSurface()

    var versionTapCount by rememberSaveable { mutableIntStateOf(0) }
    var showBuildDetailsDialog by rememberSaveable { mutableStateOf(false) }
    var showChangelogSheet by rememberSaveable { mutableStateOf(false) }

    val channelLabel = remember {
        val v = BuildConfig.VERSION_NAME.lowercase()
        when {
            BuildConfig.DEBUG -> R.string.settings_debug_mode_tag
            "alpha" in v || "beta" in v || "rc" in v -> R.string.about_channel_preview
            else -> R.string.about_channel_stable
        }
    }

    val abi = remember { Build.SUPPORTED_ABIS.firstOrNull().orEmpty().ifBlank { "arm64" } }
    val buildDetailsText = stringResource(
        R.string.about_build_details_body,
        BuildConfig.VERSION_NAME,
        BuildConfig.VERSION_CODE,
        abi,
        Build.VERSION.RELEASE,
        Build.VERSION.SDK_INT,
        engineLabel,
    )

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
                title = { Text(stringResource(R.string.about_screen_title)) },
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
                top = MdSpacing.sm,
                end = MdSpacing.md,
                bottom = 32.dp,
            ),
            verticalArrangement = Arrangement.spacedBy(MdSpacing.md),
        ) {
            item(key = "about_hero", contentType = "hero") {
                val heroGradient = Brush.linearGradient(
                    colors = listOf(
                        scheme.primaryContainer.copy(alpha = if (isDark) 0.34f else 0.48f),
                        scheme.surfaceContainerLow.copy(alpha = if (isDark) 0.94f else 0.98f),
                    ),
                )
                Surface(
                    shape = RoundedCornerShape(24.dp),
                    color = Color.Transparent,
                    contentColor = scheme.onSurface,
                    border = CellDroidCardTokens.cardBorder(accent = true),
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                        ) {
                            versionTapCount++
                            if (versionTapCount >= 7) {
                                versionTapCount = 0
                                haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                showBuildDetailsDialog = true
                            }
                        },
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(heroGradient)
                            .padding(horizontal = 20.dp, vertical = 24.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Surface(
                            shape = PkgStudioExpressiveShapes.cookie6Sided(),
                            color = scheme.primaryContainer,
                            border = BorderStroke(1.5.dp, scheme.primary.copy(alpha = 0.38f)),
                            modifier = Modifier.size(78.dp),
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_celldroidkit_logo),
                                    contentDescription = stringResource(R.string.app_name),
                                    tint = scheme.onPrimaryContainer,
                                    modifier = Modifier.size(46.dp),
                                )
                            }
                        }

                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Text(
                                text = stringResource(R.string.app_name),
                                style = MaterialTheme.typography.headlineSmall,
                                fontWeight = FontWeight.Bold,
                            )
                            Text(
                                text = stringResource(R.string.about_tagline),
                                style = MaterialTheme.typography.bodyMedium,
                                color = scheme.onSurfaceVariant,
                                textAlign = TextAlign.Center,
                            )
                        }

                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            AboutBadgeChip(
                                label = "v${BuildConfig.VERSION_NAME}",
                                containerColor = scheme.primaryContainer,
                                contentColor = scheme.onPrimaryContainer,
                                monospace = true,
                            )
                            AboutBadgeChip(
                                label = stringResource(channelLabel),
                                containerColor = scheme.secondaryContainer,
                                contentColor = scheme.onSecondaryContainer,
                            )
                            AboutBadgeChip(
                                label = stringResource(R.string.about_chip_design),
                                containerColor = scheme.surfaceContainerHigh,
                                contentColor = scheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }

            item(key = "about_community", contentType = "community") {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    CellDroidSectionHeader(
                        icon = Icons.Rounded.Public,
                        title = stringResource(R.string.about_section_community),
                    )

                    val repoInteraction = remember { MutableInteractionSource() }
                    Surface(
                        onClick = { onOpenUrl(URL_GITHUB_REPO) },
                        interactionSource = repoInteraction,
                        shape = RoundedCornerShape(18.dp),
                        color = scheme.primary.copy(alpha = if (isDark) 0.14f else 0.10f),
                        contentColor = scheme.onSurface,
                        border = BorderStroke(1.dp, scheme.primary.copy(alpha = if (isDark) 0.34f else 0.25f)),
                        modifier = Modifier
                            .fillMaxWidth()
                            .expressivePressScale(repoInteraction, pressedScale = 0.985f),
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(14.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Code,
                                contentDescription = null,
                                tint = scheme.primary,
                                modifier = Modifier.size(24.dp),
                            )
                            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(
                                    text = stringResource(R.string.about_repo_title),
                                    style = MaterialTheme.typography.bodyLarge,
                                    fontWeight = FontWeight.Medium,
                                )
                                Text(
                                    text = stringResource(R.string.about_repo_subtitle),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = scheme.onSurfaceVariant,
                                )
                            }
                            Icon(
                                imageVector = Icons.AutoMirrored.Rounded.OpenInNew,
                                contentDescription = null,
                                tint = scheme.primary,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        AboutLinkTile(
                            icon = Icons.AutoMirrored.Rounded.Article,
                            label = stringResource(R.string.about_tile_changelog),
                            onClick = { showChangelogSheet = true },
                            modifier = Modifier.weight(1f),
                        )
                        AboutLinkTile(
                            icon = Icons.Rounded.BugReport,
                            label = stringResource(R.string.about_tile_issues),
                            onClick = { onOpenUrl(URL_GITHUB_ISSUES) },
                            modifier = Modifier.weight(1f),
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        AboutLinkTile(
                            icon = Icons.Rounded.Explore,
                            label = stringResource(R.string.about_tile_onboarding),
                            onClick = onReplayOnboarding,
                            modifier = Modifier.weight(1f),
                        )
                        AboutLinkTile(
                            icon = Icons.Rounded.ContentCopy,
                            label = stringResource(R.string.about_tile_copy_diag),
                            onClick = {
                                copyDiagnosticsToClipboard(context, buildDetailsText)
                                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                onDiagnosticsCopied()
                            },
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }

            item(key = "about_principles", contentType = "principles") {
                Column {
                    CellDroidSectionHeader(
                        icon = Icons.Rounded.VerifiedUser,
                        title = stringResource(R.string.about_section_principles),
                    )
                    CellDroidSegmentedGroup(
                        items = listOf(
                            CellDroidSettingsRowItem(
                                key = "verified_core",
                                icon = Icons.Rounded.Lock,
                                title = stringResource(R.string.about_principle_verified_title),
                                subtitle = stringResource(R.string.about_principle_verified_desc),
                            ),
                            CellDroidSettingsRowItem(
                                key = "local_first",
                                icon = Icons.Rounded.Devices,
                                title = stringResource(R.string.about_principle_local_title),
                                subtitle = stringResource(R.string.about_principle_local_desc),
                            ),
                            CellDroidSettingsRowItem(
                                key = "open_source",
                                icon = Icons.Rounded.Code,
                                title = stringResource(R.string.about_principle_oss_title),
                                subtitle = stringResource(R.string.about_principle_oss_desc),
                            ),
                        ),
                    )
                }
            }

            item(key = "about_footer", contentType = "footer") {
                Text(
                    text = stringResource(R.string.about_footer),
                    style = MaterialTheme.typography.labelSmall,
                    color = scheme.onSurfaceVariant.copy(alpha = 0.72f),
                    textAlign = TextAlign.Center,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 8.dp),
                )
            }
        }
    }

    if (showBuildDetailsDialog) {
        AlertDialog(
            onDismissRequest = { showBuildDetailsDialog = false },
            title = { Text(stringResource(R.string.about_build_details_title)) },
            text = {
                Text(
                    text = buildDetailsText,
                    style = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                )
            },
            confirmButton = {
                Button(
                    onClick = { showBuildDetailsDialog = false },
                    shapes = ButtonDefaults.shapes(),
                ) {
                    Text(stringResource(R.string.action_close))
                }
            },
        )
    }

    if (showChangelogSheet) {
        ModalBottomSheet(
            onDismissRequest = { showChangelogSheet = false },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = MdSpacing.lg)
                    .padding(bottom = MdSpacing.lg),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    text = stringResource(R.string.about_changelog_sheet_title, BuildConfig.VERSION_NAME),
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold,
                )
                Text(
                    text = releaseChangelog?.takeIf { it.isNotBlank() }
                        ?: stringResource(R.string.about_changelog_default),
                    style = MaterialTheme.typography.bodyMedium,
                    color = scheme.onSurfaceVariant,
                )
                Button(
                    onClick = { showChangelogSheet = false },
                    shapes = ButtonDefaults.shapes(),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(stringResource(R.string.action_close))
                }
            }
        }
    }
}

@Composable
private fun AboutBadgeChip(
    label: String,
    containerColor: Color,
    contentColor: Color,
    monospace: Boolean = false,
) {
    Surface(
        shape = CircleShape,
        color = containerColor,
        contentColor = contentColor,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f)),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium.copy(
                fontFamily = if (monospace) FontFamily.Monospace else FontFamily.Default,
            ),
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
        )
    }
}

@Composable
private fun AboutLinkTile(
    icon: ImageVector,
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    val interaction = remember { MutableInteractionSource() }
    Surface(
        onClick = onClick,
        interactionSource = interaction,
        shape = RoundedCornerShape(16.dp),
        color = CellDroidCardTokens.cardFill(),
        contentColor = scheme.onSurface,
        border = CellDroidCardTokens.cardBorder(),
        modifier = modifier
            .heightIn(min = 56.dp)
            .expressivePressScale(interaction, pressedScale = 0.97f),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = scheme.primary,
                modifier = Modifier.size(20.dp),
            )
            Text(
                text = label,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

private fun copyDiagnosticsToClipboard(context: Context, text: String) {
    runCatching {
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        clipboard.setPrimaryClip(ClipData.newPlainText("CellDroidKit", text))
    }
}
