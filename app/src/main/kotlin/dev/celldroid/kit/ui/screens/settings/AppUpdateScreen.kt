package dev.celldroid.kit.ui.screens.settings

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.Crossfade
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.CloudDownload
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.SystemUpdate
import androidx.compose.material.icons.rounded.WifiOff
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ContainedLoadingIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.celldroid.kit.R
import dev.celldroid.kit.model.formatByteSize
import dev.celldroid.kit.ui.components.CellDroidCardTokens
import dev.celldroid.kit.ui.components.CellDroidHeaderIconButton
import dev.celldroid.kit.ui.components.CellDroidSectionHeader
import dev.celldroid.kit.ui.components.CellDroidSwitchSurface
import dev.celldroid.kit.ui.theme.ExpressiveWavyProgress
import dev.celldroid.kit.ui.theme.MdSpacing
import dev.celldroid.kit.ui.theme.PkgStudioShapes
import dev.celldroid.kit.ui.theme.rememberReducedMotion
import dev.celldroid.kit.update.AppReleaseInfo
import dev.celldroid.kit.update.AppUpdateCheckResult
import java.io.File
import kotlin.math.roundToInt

enum class AppUpdateCheckStatus {
    IDLE,
    NO_INTERNET,
    SERVER_ERROR,
    UP_TO_DATE,
    UPDATE_AVAILABLE,
}

data class AppUpdateUiState(
    val isChecking: Boolean = false,
    val checkStatus: AppUpdateCheckStatus = AppUpdateCheckStatus.IDLE,
    val result: AppUpdateCheckResult? = null,
    val isDownloading: Boolean = false,
    val downloadProgress: Float? = null,
    val downloadedApkFile: File? = null,
    val errorMessage: String? = null,
)

private enum class AppUpdatePhase {
    IDLE,
    CHECKING,
    UP_TO_DATE,
    NO_INTERNET,
    SERVER_ERROR,
    UPDATE_AVAILABLE,
    DOWNLOADING,
    READY,
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun AppUpdateScreen(
    currentVersion: String,
    state: AppUpdateUiState,
    autoCheckEnabled: Boolean,
    onBack: () -> Unit,
    onCheckNow: () -> Unit,
    onDownloadUpdate: (AppReleaseInfo) -> Unit,
    onCancelDownload: () -> Unit,
    onInstallApk: (File) -> Unit,
    onOpenReleasePage: (String) -> Unit,
    onAutoCheckChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    val reducedMotion = rememberReducedMotion()
    val motionScheme = MaterialTheme.motionScheme
    val release = state.result?.latestRelease
    val hasUpdate = state.checkStatus == AppUpdateCheckStatus.UPDATE_AVAILABLE &&
        state.result?.hasUpdate == true &&
        release != null

    var heldRelease by remember { mutableStateOf(release) }
    if (release != null) {
        heldRelease = release
    }
    var heldApkFile by remember { mutableStateOf(state.downloadedApkFile) }
    if (state.downloadedApkFile != null) {
        heldApkFile = state.downloadedApkFile
    }

    val phase = when {
        state.isChecking -> AppUpdatePhase.CHECKING
        state.isDownloading -> AppUpdatePhase.DOWNLOADING
        state.downloadedApkFile != null -> AppUpdatePhase.READY
        hasUpdate -> AppUpdatePhase.UPDATE_AVAILABLE
        state.checkStatus == AppUpdateCheckStatus.NO_INTERNET -> AppUpdatePhase.NO_INTERNET
        state.checkStatus == AppUpdateCheckStatus.SERVER_ERROR -> AppUpdatePhase.SERVER_ERROR
        state.checkStatus == AppUpdateCheckStatus.UP_TO_DATE -> AppUpdatePhase.UP_TO_DATE
        else -> AppUpdatePhase.IDLE
    }
    val hasPrimaryCtaAbove = phase == AppUpdatePhase.UPDATE_AVAILABLE ||
        phase == AppUpdatePhase.DOWNLOADING ||
        phase == AppUpdatePhase.READY

    LaunchedEffect(Unit) {
        if (!state.isChecking &&
            !state.isDownloading &&
            state.downloadedApkFile == null &&
            state.checkStatus == AppUpdateCheckStatus.IDLE
        ) {
            onCheckNow()
        }
    }

    Scaffold(
        modifier = modifier.fillMaxSize(),
        containerColor = scheme.background,
        contentColor = scheme.onBackground,
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = Color.Transparent,
                    scrolledContainerColor = scheme.surfaceContainer,
                ),
                title = {
                    Column {
                        Text(stringResource(R.string.app_update_title))
                        Text(
                            text = stringResource(R.string.app_update_current_version, currentVersion),
                            style = MaterialTheme.typography.labelSmall,
                            color = scheme.onSurfaceVariant,
                        )
                    }
                },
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
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(rememberScrollState())
                .padding(MdSpacing.md),
            verticalArrangement = Arrangement.spacedBy(MdSpacing.md),
        ) {
            Card(
                shape = RoundedCornerShape(CellDroidCardTokens.OuterCorner),
                colors = CardDefaults.cardColors(
                    containerColor = CellDroidCardTokens.cardFill(),
                    contentColor = scheme.onSurface,
                ),
                border = CellDroidCardTokens.cardBorder(accent = hasUpdate || state.downloadedApkFile != null),
                modifier = Modifier
                    .fillMaxWidth()
                    .animateContentSize(
                        animationSpec = if (reducedMotion) snap() else motionScheme.defaultSpatialSpec(),
                    ),
            ) {
                Column(
                    modifier = Modifier.padding(MdSpacing.md),
                    verticalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                ) {
                    AnimatedContent(
                        targetState = phase,
                        transitionSpec = {
                            val enterSpec = if (reducedMotion) {
                                fadeIn(animationSpec = snap())
                            } else {
                                fadeIn(animationSpec = tween(durationMillis = 220))
                            }
                            val exitSpec = if (reducedMotion) {
                                fadeOut(animationSpec = snap())
                            } else {
                                fadeOut(animationSpec = tween(durationMillis = 180))
                            }
                            (enterSpec togetherWith exitSpec).using(SizeTransform(clip = false))
                        },
                        contentAlignment = Alignment.CenterStart,
                        label = "appUpdatePhaseTransition",
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 32.dp),
                    ) { targetPhase ->
                        when (targetPhase) {
                            AppUpdatePhase.IDLE -> {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(min = 32.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.SystemUpdate,
                                        contentDescription = null,
                                        tint = scheme.onSurfaceVariant,
                                        modifier = Modifier.size(22.dp),
                                    )
                                    Text(
                                        text = stringResource(R.string.app_update_current_version, currentVersion),
                                        style = MaterialTheme.typography.titleSmall,
                                        color = scheme.onSurfaceVariant,
                                    )
                                }
                            }

                            AppUpdatePhase.CHECKING -> {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(min = 32.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    ContainedLoadingIndicator(modifier = Modifier.size(24.dp))
                                    Text(
                                        text = stringResource(R.string.app_update_checking),
                                        style = MaterialTheme.typography.titleSmall,
                                    )
                                }
                            }

                            AppUpdatePhase.UP_TO_DATE -> {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(min = 32.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.CheckCircle,
                                        contentDescription = null,
                                        tint = scheme.primary,
                                        modifier = Modifier.size(22.dp),
                                    )
                                    Text(
                                        text = stringResource(R.string.app_update_up_to_date_simple),
                                        style = MaterialTheme.typography.titleSmall,
                                        fontWeight = FontWeight.Bold,
                                    )
                                }
                            }

                            AppUpdatePhase.NO_INTERNET -> {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(min = 32.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.WifiOff,
                                        contentDescription = null,
                                        tint = scheme.error,
                                        modifier = Modifier.size(22.dp),
                                    )
                                    Text(
                                        text = stringResource(R.string.app_update_no_internet),
                                        style = MaterialTheme.typography.titleSmall,
                                        fontWeight = FontWeight.Bold,
                                    )
                                }
                            }

                            AppUpdatePhase.SERVER_ERROR -> {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(min = 32.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.ErrorOutline,
                                        contentDescription = null,
                                        tint = scheme.error,
                                        modifier = Modifier.size(22.dp),
                                    )
                                    Text(
                                        text = stringResource(R.string.app_update_server_error),
                                        style = MaterialTheme.typography.titleSmall,
                                        fontWeight = FontWeight.Bold,
                                    )
                                }
                            }

                            AppUpdatePhase.DOWNLOADING -> {
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(min = 32.dp),
                                    verticalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                                ) {
                                    val pctText = state.downloadProgress?.let {
                                        val pct = (it.coerceIn(0f, 1f) * 100f).roundToInt().coerceIn(0, 100)
                                        stringResource(R.string.app_update_downloading_pct, pct)
                                    } ?: stringResource(R.string.app_update_downloading_plain)
                                    Text(
                                        text = pctText,
                                        style = MaterialTheme.typography.titleSmall,
                                        fontWeight = FontWeight.Bold,
                                    )
                                    ExpressiveWavyProgress(
                                        progress = state.downloadProgress,
                                        modifier = Modifier.fillMaxWidth(),
                                    )
                                    OutlinedButton(onClick = onCancelDownload, shapes = ButtonDefaults.shapes()) {
                                        Text(stringResource(R.string.action_cancel))
                                    }
                                }
                            }

                            AppUpdatePhase.READY -> {
                                val targetRelease = release ?: heldRelease
                                val targetApk = state.downloadedApkFile ?: heldApkFile
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(min = 32.dp),
                                    verticalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                                ) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        Icon(
                                            Icons.Rounded.CheckCircle,
                                            contentDescription = null,
                                            tint = scheme.primary,
                                        )
                                        Text(
                                            text = stringResource(
                                                R.string.app_update_ready_title,
                                                targetRelease?.versionName ?: currentVersion,
                                            ),
                                            style = MaterialTheme.typography.titleSmall,
                                            fontWeight = FontWeight.Bold,
                                        )
                                    }
                                    Text(
                                        text = stringResource(R.string.app_update_ready_body),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = scheme.onSurfaceVariant,
                                    )
                                    if (targetApk != null) {
                                        Button(
                                            onClick = { onInstallApk(targetApk) },
                                            shapes = ButtonDefaults.shapes(),
                                            modifier = Modifier.fillMaxWidth(),
                                        ) {
                                            Icon(
                                                Icons.Rounded.SystemUpdate,
                                                contentDescription = null,
                                                modifier = Modifier.size(18.dp),
                                            )
                                            Spacer(Modifier.width(MdSpacing.xs))
                                            Text(
                                                stringResource(
                                                    R.string.app_update_install_action,
                                                    targetRelease?.versionName ?: currentVersion,
                                                ),
                                            )
                                        }
                                    }
                                }
                            }

                            AppUpdatePhase.UPDATE_AVAILABLE -> {
                                val targetRelease = release ?: heldRelease
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(min = 32.dp),
                                    verticalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                                ) {
                                    if (targetRelease != null) {
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        ) {
                                            Icon(
                                                Icons.Rounded.SystemUpdate,
                                                contentDescription = null,
                                                tint = scheme.primary,
                                            )
                                            Column(modifier = Modifier.weight(1f)) {
                                                Text(
                                                    text = stringResource(
                                                        R.string.app_update_available_title,
                                                        targetRelease.versionName,
                                                    ),
                                                    style = MaterialTheme.typography.titleMedium,
                                                    fontWeight = FontWeight.Bold,
                                                )
                                                Text(
                                                    text = if (targetRelease.apkSizeBytes > 0L) {
                                                        stringResource(
                                                            R.string.app_update_release_meta,
                                                            formatByteSize(targetRelease.apkSizeBytes),
                                                        )
                                                    } else {
                                                        stringResource(R.string.app_update_release_meta_no_size)
                                                    },
                                                    style = MaterialTheme.typography.bodySmall,
                                                    color = scheme.onSurfaceVariant,
                                                )
                                            }
                                        }

                                        Surface(
                                            shape = PkgStudioShapes.medium,
                                            color = scheme.surfaceContainerHigh,
                                            modifier = Modifier.fillMaxWidth(),
                                        ) {
                                            Column(
                                                modifier = Modifier.padding(12.dp),
                                                verticalArrangement = Arrangement.spacedBy(4.dp),
                                            ) {
                                                Text(
                                                    text = stringResource(R.string.app_update_changelog_title),
                                                    style = MaterialTheme.typography.labelMedium,
                                                    fontWeight = FontWeight.Bold,
                                                    color = scheme.primary,
                                                )
                                                SelectionContainer {
                                                    Text(
                                                        text = targetRelease.changelog.ifBlank {
                                                            stringResource(R.string.app_update_no_notes)
                                                        },
                                                        style = MaterialTheme.typography.bodySmall,
                                                        color = scheme.onSurfaceVariant,
                                                    )
                                                }
                                            }
                                        }

                                        if (!targetRelease.apkDownloadUrl.isNullOrBlank()) {
                                            Button(
                                                onClick = { onDownloadUpdate(targetRelease) },
                                                shapes = ButtonDefaults.shapes(),
                                                modifier = Modifier.fillMaxWidth(),
                                            ) {
                                                Icon(
                                                    Icons.Rounded.CloudDownload,
                                                    contentDescription = null,
                                                    modifier = Modifier.size(18.dp),
                                                )
                                                Spacer(Modifier.width(MdSpacing.xs))
                                                Text(
                                                    text = if (targetRelease.apkSizeBytes > 0L) {
                                                        stringResource(
                                                            R.string.app_update_download_action,
                                                            formatByteSize(targetRelease.apkSizeBytes),
                                                        )
                                                    } else {
                                                        stringResource(R.string.app_update_download_action_plain)
                                                    },
                                                )
                                            }
                                        } else {
                                            Text(
                                                text = stringResource(R.string.app_update_no_apk),
                                                style = MaterialTheme.typography.bodySmall,
                                                color = scheme.onSurfaceVariant,
                                            )
                                        }

                                        OutlinedButton(
                                            onClick = onBack,
                                            shapes = ButtonDefaults.shapes(),
                                            modifier = Modifier.fillMaxWidth(),
                                        ) { Text(stringResource(R.string.app_update_later)) }

                                        if (!targetRelease.releasePageUrl.isNullOrBlank()) {
                                            OutlinedButton(
                                                onClick = { onOpenReleasePage(targetRelease.releasePageUrl) },
                                                shapes = ButtonDefaults.shapes(),
                                                modifier = Modifier.fillMaxWidth(),
                                            ) {
                                                Icon(
                                                    Icons.AutoMirrored.Rounded.OpenInNew,
                                                    contentDescription = null,
                                                    modifier = Modifier.size(16.dp),
                                                )
                                                Spacer(Modifier.width(MdSpacing.xs))
                                                Text(stringResource(R.string.app_update_open_release_page))
                                            }
                                        }
                                    }

                                    if (!state.errorMessage.isNullOrBlank()) {
                                        Surface(
                                            shape = PkgStudioShapes.medium,
                                            color = scheme.errorContainer,
                                            contentColor = scheme.onErrorContainer,
                                            modifier = Modifier.fillMaxWidth(),
                                        ) {
                                            Row(
                                                modifier = Modifier.padding(10.dp),
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                            ) {
                                                Icon(
                                                    Icons.Rounded.ErrorOutline,
                                                    contentDescription = null,
                                                    modifier = Modifier.size(18.dp),
                                                )
                                                Text(
                                                    text = state.errorMessage,
                                                    style = MaterialTheme.typography.bodySmall,
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }

                    Button(
                        onClick = onCheckNow,
                        enabled = !state.isChecking && !state.isDownloading,
                        shapes = ButtonDefaults.shapes(),
                        colors = if (hasPrimaryCtaAbove) {
                            ButtonDefaults.buttonColors(
                                containerColor = scheme.secondaryContainer,
                                contentColor = scheme.onSecondaryContainer,
                            )
                        } else {
                            ButtonDefaults.buttonColors()
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Box(
                            modifier = Modifier.size(18.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Crossfade(
                                targetState = state.isChecking,
                                animationSpec = if (reducedMotion) snap() else tween(durationMillis = 220),
                                label = "appUpdateCheckNowIcon",
                            ) { checking ->
                                Box(
                                    modifier = Modifier.size(18.dp),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    if (checking) {
                                        CircularProgressIndicator(
                                            modifier = Modifier.size(18.dp),
                                            strokeWidth = 2.dp,
                                            color = LocalContentColor.current,
                                        )
                                    } else {
                                        Icon(
                                            imageVector = Icons.Rounded.Refresh,
                                            contentDescription = null,
                                            modifier = Modifier.size(18.dp),
                                        )
                                    }
                                }
                            }
                        }
                        Spacer(Modifier.width(MdSpacing.xs))
                        Text(stringResource(R.string.app_update_check_now))
                    }
                }
            }

            Column {
                CellDroidSectionHeader(
                    icon = Icons.Rounded.SystemUpdate,
                    title = stringResource(R.string.settings_section_updates),
                )
                CellDroidSwitchSurface(
                    shape = RoundedCornerShape(CellDroidCardTokens.OuterCorner),
                    icon = Icons.Rounded.SystemUpdate,
                    title = stringResource(R.string.app_update_auto_title),
                    subtitle = stringResource(R.string.app_update_auto_desc),
                    checked = autoCheckEnabled,
                    onCheckedChange = onAutoCheckChange,
                )
            }
        }
    }
}
