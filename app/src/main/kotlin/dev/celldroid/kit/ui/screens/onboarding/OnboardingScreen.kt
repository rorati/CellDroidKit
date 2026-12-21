package dev.celldroid.kit.ui.screens.onboarding

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PagerDefaults
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Extension
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.Router
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import dev.celldroid.kit.R
import dev.celldroid.kit.console.ConsoleConnectionState
import dev.celldroid.kit.model.AppLanguage
import dev.celldroid.kit.ui.theme.MdSpacing
import dev.celldroid.kit.ui.theme.PkgStudioMotion
import dev.celldroid.kit.ui.theme.rememberReducedMotion
import kotlin.math.absoluteValue
import kotlinx.coroutines.launch

/**
 * Guia introdutório de primeira abertura no estilo do wMANdroid (4 páginas horizontais 1:1).
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun OnboardingScreen(
    consoleState: ConsoleConnectionState,
    hasAllFilesAccess: Boolean,
    onOpenConnectDialog: () -> Unit,
    onRequestAllFilesAccess: () -> Unit,
    onFinish: () -> Unit,
    selectedLanguage: AppLanguage = AppLanguage.SYSTEM,
    onSelectLanguage: (AppLanguage) -> Unit = {},
    isReplay: Boolean = false,
    onDismissReplay: () -> Unit = onFinish,
    modifier: Modifier = Modifier,
) {
    val pagerState = rememberPagerState(initialPage = 0, pageCount = { 4 })
    val scope = rememberCoroutineScope()
    val reducedMotion = rememberReducedMotion()
    val scheme = MaterialTheme.colorScheme

    BackHandler(enabled = pagerState.currentPage > 0 || isReplay) {
        if (pagerState.currentPage > 0) {
            scope.launch {
                val prev = (pagerState.currentPage - 1).coerceAtLeast(0)
                if (reducedMotion) {
                    pagerState.scrollToPage(prev)
                } else {
                    pagerState.animateScrollToPage(
                        page = prev,
                        animationSpec = PkgStudioMotion.pagerSnapSpec(),
                    )
                }
            }
        } else if (isReplay) {
            onDismissReplay()
        }
    }

    Surface(
        modifier = modifier.fillMaxSize(),
        color = scheme.background,
        contentColor = scheme.onBackground,
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding(),
            contentAlignment = Alignment.TopCenter,
        ) {
            Column(
                modifier = Modifier
                    .widthIn(max = 600.dp)
                    .fillMaxSize()
                    .padding(horizontal = MdSpacing.lg, vertical = MdSpacing.lg),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                HorizontalPager(
                    state = pagerState,
                    beyondViewportPageCount = 1,
                    flingBehavior = PagerDefaults.flingBehavior(
                        state = pagerState,
                        snapAnimationSpec = PkgStudioMotion.pagerSnapSpec(),
                    ),
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                ) { page ->
                    val pageOffset = ((pagerState.currentPage - page) + pagerState.currentPageOffsetFraction)
                        .absoluteValue
                        .coerceIn(0f, 1f)
                    val pageScale = if (reducedMotion) 1f else 1f - 0.06f * pageOffset
                    val pageAlpha = if (reducedMotion) 1f else 1f - 0.35f * pageOffset
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .graphicsLayer {
                                scaleX = pageScale
                                scaleY = pageScale
                                alpha = pageAlpha
                            },
                    ) {
                        when (page) {
                            0 -> WelcomeOnboardingPage(
                                selectedLanguage = selectedLanguage,
                                onSelectLanguage = onSelectLanguage,
                            )
                            1 -> ConsoleOnboardingPage(
                                consoleState = consoleState,
                                onOpenConnectDialog = onOpenConnectDialog,
                            )
                            2 -> ModulesOnboardingPage()
                            else -> StoragePerformanceOnboardingPage(
                                hasAllFilesAccess = hasAllFilesAccess,
                                onRequestAllFilesAccess = onRequestAllFilesAccess,
                            )
                        }
                    }
                }

                Row(
                    modifier = Modifier.padding(vertical = MdSpacing.md),
                    horizontalArrangement = Arrangement.spacedBy(MdSpacing.sm),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    repeat(4) { index ->
                        val active = pagerState.currentPage == index
                        val width by animateDpAsState(
                            targetValue = if (active) 28.dp else 8.dp,
                            animationSpec = if (reducedMotion) {
                                snap()
                            } else {
                                spring(
                                    dampingRatio = Spring.DampingRatioNoBouncy,
                                    stiffness = Spring.StiffnessMediumLow,
                                )
                            },
                            label = "onboardingDotWidth",
                        )
                        val dotColor by animateColorAsState(
                            targetValue = if (active) scheme.primary else scheme.surfaceContainerHighest,
                            animationSpec = if (reducedMotion) snap() else MaterialTheme.motionScheme.fastEffectsSpec(),
                            label = "onboardingDotColor",
                        )
                        Box(
                            modifier = Modifier
                                .height(8.dp)
                                .width(width)
                                .clip(CircleShape)
                                .background(dotColor),
                        )
                    }
                }

                val isLastPage = pagerState.currentPage == 3
                Button(
                    onClick = {
                        if (isLastPage) {
                            onFinish()
                        } else {
                            scope.launch {
                                if (reducedMotion) {
                                    pagerState.scrollToPage(pagerState.currentPage + 1)
                                } else {
                                    pagerState.animateScrollToPage(
                                        page = pagerState.currentPage + 1,
                                        animationSpec = PkgStudioMotion.pagerSnapSpec(),
                                    )
                                }
                            }
                        }
                    },
                    shapes = ButtonDefaults.shapes(),
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = MdSpacing.minTouchTarget),
                ) {
                    AnimatedContent(
                        targetState = isLastPage,
                        transitionSpec = {
                            if (reducedMotion) {
                                fadeIn(tween(80)) togetherWith fadeOut(tween(80))
                            } else {
                                fadeIn(tween(150)) togetherWith fadeOut(tween(120))
                            }
                        },
                        label = "onboardingBtnLabel",
                    ) { last ->
                        Text(
                            text = stringResource(if (last) R.string.onboarding_start else R.string.onboarding_next),
                            style = MaterialTheme.typography.titleMedium,
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun WelcomeOnboardingPage(
    selectedLanguage: AppLanguage,
    onSelectLanguage: (AppLanguage) -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = MdSpacing.md),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(
            painter = painterResource(id = R.drawable.ic_celldroidkit_logo),
            contentDescription = stringResource(R.string.app_name),
            tint = scheme.onBackground,
            modifier = Modifier.size(144.dp),
        )
        Spacer(modifier = Modifier.height(MdSpacing.lg))
        Text(
            text = stringResource(R.string.app_name),
            style = MaterialTheme.typography.displaySmall,
            fontWeight = FontWeight.Bold,
            color = scheme.onBackground,
            textAlign = TextAlign.Center,
        )
        Spacer(modifier = Modifier.height(MdSpacing.sm))
        Text(
            text = stringResource(R.string.onboarding_p0_subtitle),
            style = MaterialTheme.typography.titleMedium,
            color = scheme.primary,
            textAlign = TextAlign.Center,
        )
        Spacer(modifier = Modifier.height(MdSpacing.md))
        Text(
            text = stringResource(R.string.onboarding_p0_body),
            style = MaterialTheme.typography.bodyLarge,
            color = scheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        Spacer(modifier = Modifier.height(MdSpacing.lg))
        Text(
            text = stringResource(R.string.onboarding_language_label),
            style = MaterialTheme.typography.labelLarge,
            color = scheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        Spacer(modifier = Modifier.height(MdSpacing.xs))
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(MdSpacing.xs, Alignment.CenterHorizontally),
            verticalArrangement = Arrangement.spacedBy(MdSpacing.xs),
            modifier = Modifier.fillMaxWidth(),
        ) {
            listOf(
                AppLanguage.PT_BR to R.string.settings_language_pt_br_short,
                AppLanguage.EN_US to R.string.settings_language_en_us_short,
                AppLanguage.ES to R.string.settings_language_es,
            ).forEach { (lang, labelRes) ->
                FilterChip(
                    selected = selectedLanguage == lang,
                    onClick = { onSelectLanguage(lang) },
                    label = { Text(text = stringResource(labelRes), maxLines = 1) },
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun ConsoleOnboardingPage(
    consoleState: ConsoleConnectionState,
    onOpenConnectDialog: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = MdSpacing.md),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Surface(
            shape = MaterialTheme.shapes.extraLarge,
            color = scheme.primaryContainer,
            contentColor = scheme.onPrimaryContainer,
            modifier = Modifier.size(96.dp),
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    imageVector = Icons.Rounded.Router,
                    contentDescription = null,
                    modifier = Modifier.size(48.dp),
                )
            }
        }
        Spacer(modifier = Modifier.height(MdSpacing.lg))
        Text(
            text = stringResource(R.string.onboarding_p1_title),
            style = MaterialTheme.typography.headlineMedium,
            fontWeight = FontWeight.SemiBold,
            textAlign = TextAlign.Center,
        )
        Spacer(modifier = Modifier.height(MdSpacing.md))
        Text(
            text = stringResource(R.string.onboarding_p1_body),
            style = MaterialTheme.typography.bodyLarge,
            color = scheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        Spacer(modifier = Modifier.height(MdSpacing.lg))
        FilledTonalButton(
            onClick = onOpenConnectDialog,
            shapes = ButtonDefaults.shapes(),
            modifier = Modifier.heightIn(min = MdSpacing.minTouchTarget),
        ) {
            Icon(
                imageVector = if (consoleState is ConsoleConnectionState.Connected) {
                    Icons.Rounded.CheckCircle
                } else {
                    Icons.Rounded.Router
                },
                contentDescription = null,
                modifier = Modifier.size(20.dp),
            )
            Spacer(modifier = Modifier.width(MdSpacing.sm))
            val btnLabel = if (consoleState is ConsoleConnectionState.Connected) {
                stringResource(R.string.onboarding_p1_connected, consoleState.host)
            } else {
                stringResource(R.string.onboarding_p1_action)
            }
            Text(text = btnLabel)
        }
    }
}

@Composable
private fun ModulesOnboardingPage() {
    val scheme = MaterialTheme.colorScheme
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = MdSpacing.md),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Surface(
            shape = MaterialTheme.shapes.extraLarge,
            color = scheme.secondaryContainer,
            contentColor = scheme.onSecondaryContainer,
            modifier = Modifier.size(96.dp),
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    imageVector = Icons.Rounded.Extension,
                    contentDescription = null,
                    modifier = Modifier.size(48.dp),
                )
            }
        }
        Spacer(modifier = Modifier.height(MdSpacing.lg))
        Text(
            text = stringResource(R.string.onboarding_p2_title),
            style = MaterialTheme.typography.headlineMedium,
            fontWeight = FontWeight.SemiBold,
            textAlign = TextAlign.Center,
        )
        Spacer(modifier = Modifier.height(MdSpacing.md))
        Text(
            text = stringResource(R.string.onboarding_p2_body),
            style = MaterialTheme.typography.bodyLarge,
            color = scheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun StoragePerformanceOnboardingPage(
    hasAllFilesAccess: Boolean,
    onRequestAllFilesAccess: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = MdSpacing.md),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(MdSpacing.md)) {
            Surface(
                shape = MaterialTheme.shapes.large,
                color = scheme.tertiaryContainer,
                contentColor = scheme.onTertiaryContainer,
                modifier = Modifier.size(76.dp),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = Icons.Rounded.Folder,
                        contentDescription = null,
                        modifier = Modifier.size(36.dp),
                    )
                }
            }
            Surface(
                shape = MaterialTheme.shapes.large,
                color = scheme.primaryContainer,
                contentColor = scheme.onPrimaryContainer,
                modifier = Modifier.size(76.dp),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = Icons.Rounded.Speed,
                        contentDescription = null,
                        modifier = Modifier.size(36.dp),
                    )
                }
            }
        }
        Spacer(modifier = Modifier.height(MdSpacing.lg))
        Text(
            text = stringResource(R.string.onboarding_p3_title),
            style = MaterialTheme.typography.headlineMedium,
            fontWeight = FontWeight.SemiBold,
            textAlign = TextAlign.Center,
        )
        Spacer(modifier = Modifier.height(MdSpacing.md))
        Text(
            text = stringResource(R.string.onboarding_p3_body),
            style = MaterialTheme.typography.bodyLarge,
            color = scheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        Spacer(modifier = Modifier.height(MdSpacing.lg))
        if (!hasAllFilesAccess) {
            FilledTonalButton(
                onClick = onRequestAllFilesAccess,
                shapes = ButtonDefaults.shapes(),
                modifier = Modifier.heightIn(min = MdSpacing.minTouchTarget),
            ) {
                Icon(Icons.Rounded.Folder, contentDescription = null, modifier = Modifier.size(20.dp))
                Spacer(Modifier.width(MdSpacing.sm))
                Text(stringResource(R.string.onboarding_p3_grant_storage))
            }
        } else {
            Surface(
                shape = CircleShape,
                color = scheme.secondaryContainer,
                contentColor = scheme.onSecondaryContainer,
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(Icons.Rounded.CheckCircle, contentDescription = null, modifier = Modifier.size(18.dp))
                    Text(
                        text = stringResource(R.string.onboarding_p3_storage_ok),
                        style = MaterialTheme.typography.labelLarge,
                    )
                }
            }
        }
    }
}
