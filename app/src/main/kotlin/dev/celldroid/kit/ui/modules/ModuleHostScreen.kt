package dev.celldroid.kit.ui.modules

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material.icons.rounded.*
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.rememberCoroutineScope
import dev.celldroid.api.PagedModuleController
import dev.celldroid.kit.ui.components.CellDroidFloatingPillBar
import dev.celldroid.kit.ui.components.FloatingPillTabItem
import dev.celldroid.kit.ui.theme.rememberReducedMotion
import kotlinx.coroutines.launch
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.celldroid.api.ModuleScreenController
import dev.celldroid.kit.R
import dev.celldroid.kit.console.ConsoleConnectionState
import dev.celldroid.kit.model.ConsoleProfile
import dev.celldroid.kit.model.PkgTaskUi
import dev.celldroid.kit.service.ActiveTaskMetrics
import dev.celldroid.kit.ui.components.CellDroidHeaderIconButton
import dev.celldroid.kit.ui.components.ConsoleSelectorChip
import dev.celldroid.kit.ui.components.TasksHeaderIconButton
import dev.celldroid.kit.ui.theme.MdSpacing
import kotlinx.coroutines.flow.StateFlow

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun ModuleHostScreen(
    title: String,
    controller: ModuleScreenController,
    onBack: () -> Unit,
    activeConsole: ConsoleProfile? = null,
    consoleState: ConsoleConnectionState = ConsoleConnectionState.Disconnected,
    onOpenConsoleConnect: (() -> Unit)? = null,
    activeTaskFlow: StateFlow<PkgTaskUi?>? = null,
    activeMetricsFlow: StateFlow<ActiveTaskMetrics?>? = null,
    onOpenTasksPanel: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val activeTask = activeTaskFlow?.collectAsStateWithLifecycle()?.value
    val activeMetrics = activeMetricsFlow?.collectAsStateWithLifecycle()?.value
    val pages = controller as? PagedModuleController
    val titles = pages?.pageTitles.orEmpty()
    val pager = rememberPagerState { titles.size.coerceAtLeast(1) }
    val reduced = rememberReducedMotion()
    val scope = rememberCoroutineScope()
    val motion = MaterialTheme.motionScheme
    fun select(index: Int) {
        scope.launch {
            if (reduced) pager.scrollToPage(index)
            else pager.animateScrollToPage(index, animationSpec = motion.fastSpatialSpec())
        }
    }
    val back: () -> Unit = { if (pager.currentPage == 0) onBack() else select(0) }
    BackHandler(enabled = pager.currentPage != 0, onBack = back)
    LaunchedEffect(controller, pager.settledPage) {
        if (titles.isNotEmpty()) pages?.onPageSelected(pager.settledPage)
    }
    val spec by (if (pages != null && titles.isNotEmpty()) pages.page(pager.currentPage)
        else controller.state).collectAsStateWithLifecycle()

    DisposableEffect(controller) {
        onDispose {
            controller.onDispose()
        }
    }

    val resolvedTitle = spec.title.ifBlank { title }
    val showHostSubtitle = title.isNotBlank() && spec.title.isNotBlank() && spec.title != title

    Scaffold(
        modifier = modifier.fillMaxSize(),
        containerColor = MaterialTheme.colorScheme.background,
        contentColor = MaterialTheme.colorScheme.onBackground,
        bottomBar = {
            if (titles.size > 1) {
                val icons = listOf(Icons.Rounded.FolderOpen, Icons.Rounded.List, Icons.Rounded.Edit,
                    Icons.Rounded.Save, Icons.Rounded.Settings)
                CellDroidFloatingPillBar(
                    tabs = titles.mapIndexed { index, label ->
                        val icon = icons[index % icons.size]
                        FloatingPillTabItem(index.toString(), label, icon, icon)
                    },
                    selectedIndex = pager.currentPage,
                    pageOffsetProvider = { pager.currentPage + pager.currentPageOffsetFraction },
                    reducedMotion = reduced,
                    onSelectIndex = ::select,
                )
            }
        },
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = Color.Transparent,
                    scrolledContainerColor = MaterialTheme.colorScheme.surfaceContainer,
                ),
                title = {
                    Column {
                        Text(
                            text = resolvedTitle,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (showHostSubtitle) {
                            Text(
                                text = title,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                },
                navigationIcon = {
                    CellDroidHeaderIconButton(
                        onClick = back,
                        icon = Icons.AutoMirrored.Rounded.ArrowBack,
                        contentDescription = stringResource(R.string.action_back),
                        modifier = Modifier.padding(start = 8.dp, end = 4.dp),
                    )
                },
                actions = {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        modifier = Modifier.padding(end = 8.dp),
                    ) {
                        if (spec.isBusy) {
                            LoadingIndicator(
                                modifier = Modifier
                                    .padding(horizontal = MdSpacing.xs)
                                    .size(22.dp),
                            )
                        }
                        if (onOpenConsoleConnect != null) {
                            ConsoleSelectorChip(
                                activeConsole = activeConsole,
                                connectionState = consoleState,
                                onClick = onOpenConsoleConnect,
                                compact = true,
                            )
                        }
                        if (onOpenTasksPanel != null) {
                            TasksHeaderIconButton(
                                activeTask = activeTask,
                                activeMetrics = activeMetrics,
                                onClick = onOpenTasksPanel,
                            )
                        }
                    }
                },
            )
        },
    ) { innerPadding ->
        val body = Modifier.fillMaxSize().padding(innerPadding).consumeWindowInsets(innerPadding).imePadding()
        if (pages == null || titles.isEmpty()) {
            ModuleScreenRenderer(spec, controller::onAction, body.navigationBarsPadding())
        } else {
            HorizontalPager(
                state = pager,
                modifier = body,
                beyondViewportPageCount = if (titles.size <= 3) titles.lastIndex else 1,
            ) { index ->
                val page by pages.page(index).collectAsStateWithLifecycle()
                ModuleScreenRenderer(page, controller::onAction)
            }
        }
    }
}
