package dev.celldroid.kit.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Language
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.SearchOff
import androidx.compose.material.icons.rounded.Smartphone
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.celldroid.kit.R
import dev.celldroid.kit.model.AppLanguage
import dev.celldroid.kit.ui.i18n.CellDroidLocale
import dev.celldroid.kit.ui.theme.ExpressiveIconContainer
import dev.celldroid.kit.ui.theme.MdSpacing
import dev.celldroid.kit.ui.theme.PkgStudioExpressiveShapes
import dev.celldroid.kit.ui.theme.PkgStudioMotion
import dev.celldroid.kit.ui.theme.expressiveItemModifier
import dev.celldroid.kit.ui.theme.expressivePressScale
import dev.celldroid.kit.ui.theme.rememberReducedMotion
import java.text.Normalizer
import java.util.Locale

internal data class LanguageOptionUi(
    val language: AppLanguage,
    val title: String,
    val subtitle: String?,
    val fullLabel: String,
    val badgeCode: String?,
    val normalizedSearchTerms: List<String>,
)

internal fun normalizeLanguageQuery(input: String): String {
    if (input.isBlank()) return ""
    val decomposed = Normalizer.normalize(input.trim(), Normalizer.Form.NFD)
    val sb = StringBuilder(decomposed.length)
    for (ch in decomposed) {
        if (Character.getType(ch) != Character.NON_SPACING_MARK.toInt()) {
            sb.append(ch)
        }
    }
    return sb.toString().lowercase(Locale.ROOT)
}

@Composable
internal fun rememberLanguageOptions(selectedLanguage: AppLanguage): List<LanguageOptionUi> {
    val config = LocalConfiguration.current
    val activeDisplayLocale = remember(config, selectedLanguage) {
        val locales = config.locales
        if (!locales.isEmpty && locales[0] != null) locales[0] else CellDroidLocale.resolveLocale(selectedLanguage)
    }
    val systemDeviceLanguageName = remember(config, activeDisplayLocale) {
        CellDroidLocale.formatSystemLanguageDisplayName(activeDisplayLocale)
    }

    val systemTitle = stringResource(R.string.language_selector_system_title)
    val systemFullLabel = stringResource(R.string.language_selector_system_with_device, systemDeviceLanguageName)
    val ptBrLabel = stringResource(R.string.settings_language_pt_br)
    val enUsLabel = stringResource(R.string.language_selector_en_us_option)
    val esLabel = stringResource(R.string.settings_language_es)

    return remember(systemTitle, systemFullLabel, ptBrLabel, enUsLabel, esLabel, systemDeviceLanguageName) {
        listOf(
            LanguageOptionUi(
                language = AppLanguage.SYSTEM,
                title = systemTitle,
                subtitle = systemDeviceLanguageName,
                fullLabel = systemFullLabel,
                badgeCode = null,
                normalizedSearchTerms = listOf(
                    systemTitle,
                    systemFullLabel,
                    systemDeviceLanguageName,
                    "padrao",
                    "sistema",
                    "system",
                    "default",
                    "predeterminado",
                ).map(::normalizeLanguageQuery),
            ),
            LanguageOptionUi(
                language = AppLanguage.PT_BR,
                title = ptBrLabel,
                subtitle = null,
                fullLabel = ptBrLabel,
                badgeCode = "PT",
                normalizedSearchTerms = listOf(
                    ptBrLabel,
                    "portugues",
                    "portuguese",
                    "brasil",
                    "brazil",
                    "pt-br",
                ).map(::normalizeLanguageQuery),
            ),
            LanguageOptionUi(
                language = AppLanguage.EN_US,
                title = enUsLabel,
                subtitle = null,
                fullLabel = enUsLabel,
                badgeCode = "EN",
                normalizedSearchTerms = listOf(
                    enUsLabel,
                    "english",
                    "ingles",
                    "united states",
                    "estados unidos",
                    "en-us",
                ).map(::normalizeLanguageQuery),
            ),
            LanguageOptionUi(
                language = AppLanguage.ES,
                title = esLabel,
                subtitle = null,
                fullLabel = esLabel,
                badgeCode = "ES",
                normalizedSearchTerms = listOf(
                    esLabel,
                    "espanol",
                    "espanhol",
                    "spanish",
                    "es",
                ).map(::normalizeLanguageQuery),
            ),
        )
    }
}

/**
 * Cartão seletor de idioma no padrão visual do CellDroidKit que abre o
 * [LanguageSelectorSheet] compartilhado com pesquisa e opções Material 3 Expressive.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun LanguageSelectorDropdown(
    selectedLanguage: AppLanguage,
    onSelectLanguage: (AppLanguage) -> Unit,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    val reducedMotion = rememberReducedMotion()
    val motionScheme = MaterialTheme.motionScheme
    val haptics = LocalHapticFeedback.current
    val interaction = remember { MutableInteractionSource() }

    val options = rememberLanguageOptions(selectedLanguage)
    val selectedOption = remember(options, selectedLanguage) {
        options.firstOrNull { it.language == selectedLanguage } ?: options.first()
    }
    var showSheet by rememberSaveable { mutableStateOf(false) }

    val chevronRotation by animateFloatAsState(
        targetValue = if (showSheet) 180f else 0f,
        animationSpec = if (reducedMotion) snap() else motionScheme.fastSpatialSpec(),
        label = "languageSelectorChevron",
    )
    val cardShape = remember { RoundedCornerShape(CellDroidCardTokens.OuterCorner) }
    val fieldLabel = stringResource(R.string.language_selector_label)
    val toggleLabel = stringResource(R.string.language_selector_toggle_cd)
    val fieldContentDescription = "$fieldLabel, ${selectedOption.fullLabel}"

    Surface(
        shape = cardShape,
        color = CellDroidCardTokens.cardFill(),
        contentColor = scheme.onSurface,
        border = CellDroidCardTokens.cardBorder(accent = showSheet),
        modifier = modifier
            .fillMaxWidth()
            .expressivePressScale(interactionSource = interaction, pressedScale = 0.985f)
            .clip(cardShape)
            .clickable(
                interactionSource = interaction,
                indication = LocalIndication.current,
                role = Role.Button,
                onClickLabel = toggleLabel,
                onClick = {
                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    showSheet = true
                },
            )
            .semantics(mergeDescendants = true) {
                contentDescription = fieldContentDescription
            },
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 68.dp)
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Surface(
                shape = CircleShape,
                color = scheme.primaryContainer,
                contentColor = scheme.onPrimaryContainer,
                modifier = Modifier.size(40.dp),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = Icons.Rounded.Language,
                        contentDescription = null,
                        modifier = Modifier.size(20.dp),
                    )
                }
            }

            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = stringResource(R.string.language_selector_label),
                    style = MaterialTheme.typography.labelMedium,
                    color = scheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = selectedOption.title,
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = scheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (!selectedOption.subtitle.isNullOrBlank()) {
                    Text(
                        text = selectedOption.subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = scheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            Icon(
                imageVector = Icons.Rounded.ExpandMore,
                contentDescription = null,
                tint = scheme.primary,
                modifier = Modifier
                    .size(22.dp)
                    .graphicsLayer { rotationZ = chevronRotation },
            )
        }
    }

    if (showSheet) {
        LanguageSelectorSheet(
            selectedLanguage = selectedLanguage,
            onSelectLanguage = onSelectLanguage,
            onDismiss = { showSheet = false },
        )
    }
}

/**
 * Folha modal compartilhada de seleção de idioma com pesquisa instantânea e
 * cartões segmentados Material 3 Expressive, utilizada em Boas-vindas e Configurações.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun LanguageSelectorSheet(
    selectedLanguage: AppLanguage,
    onSelectLanguage: (AppLanguage) -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scheme = MaterialTheme.colorScheme
    val reducedMotion = rememberReducedMotion()
    val motionScheme = MaterialTheme.motionScheme
    val haptics = LocalHapticFeedback.current
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current

    val options = rememberLanguageOptions(selectedLanguage)
    val selectedOption = remember(options, selectedLanguage) {
        options.firstOrNull { it.language == selectedLanguage } ?: options.first()
    }
    var searchQuery by rememberSaveable { mutableStateOf("") }

    val normalizedQuery = remember(searchQuery) {
        normalizeLanguageQuery(searchQuery)
    }
    val filteredOptions = remember(options, normalizedQuery) {
        if (normalizedQuery.isEmpty()) {
            options
        } else {
            options.filter { opt ->
                opt.normalizedSearchTerms.any { term -> term.contains(normalizedQuery) }
            }
        }
    }

    ModalBottomSheet(
        onDismissRequest = {
            keyboardController?.hide()
            focusManager.clearFocus()
            onDismiss()
        },
        sheetState = sheetState,
        shape = MaterialTheme.shapes.extraLarge,
        containerColor = scheme.surfaceContainerLow,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .imePadding()
                .padding(horizontal = MdSpacing.md)
                .padding(bottom = MdSpacing.lg),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                ExpressiveIconContainer(
                    icon = Icons.Rounded.Language,
                    contentDescription = null,
                    shape = PkgStudioExpressiveShapes.cookie6Sided(),
                    containerColor = scheme.primaryContainer,
                    contentColor = scheme.onPrimaryContainer,
                    containerSize = 44.dp,
                    iconSize = 22.dp,
                )
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = stringResource(R.string.settings_language_title),
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold,
                        color = scheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = selectedOption.fullLabel,
                        style = MaterialTheme.typography.bodySmall,
                        color = scheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            OutlinedTextField(
                value = searchQuery,
                onValueChange = { searchQuery = it },
                placeholder = { Text(stringResource(R.string.language_selector_search_hint)) },
                leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null) },
                trailingIcon = {
                    if (searchQuery.isNotEmpty()) {
                        IconButton(onClick = { searchQuery = "" }) {
                            Icon(
                                imageVector = Icons.Rounded.Close,
                                contentDescription = stringResource(R.string.action_clear),
                            )
                        }
                    }
                },
                singleLine = true,
                shape = CircleShape,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(
                    onSearch = {
                        keyboardController?.hide()
                        focusManager.clearFocus()
                    },
                ),
                modifier = Modifier.fillMaxWidth(),
            )

            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 360.dp)
                    .selectableGroup(),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                if (filteredOptions.isEmpty()) {
                    item(key = "language_empty", contentType = "empty") {
                        Surface(
                            shape = RoundedCornerShape(CellDroidCardTokens.OuterCorner),
                            color = scheme.surfaceContainer,
                            contentColor = scheme.onSurfaceVariant,
                            border = CellDroidCardTokens.cardBorder(),
                            modifier = expressiveItemModifier(Modifier.fillMaxWidth()),
                        ) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = MdSpacing.md, vertical = MdSpacing.lg),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.SearchOff,
                                    contentDescription = null,
                                    tint = scheme.onSurfaceVariant,
                                    modifier = Modifier.size(28.dp),
                                )
                                Text(
                                    text = stringResource(R.string.language_selector_no_results),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = scheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                } else {
                    itemsIndexed(
                        items = filteredOptions,
                        key = { _, opt -> opt.language.name },
                        contentType = { _, _ -> "language_option" },
                    ) { index, option ->
                        LanguageOptionCard(
                            option = option,
                            index = index,
                            count = filteredOptions.size,
                            selected = option.language == selectedLanguage,
                            reducedMotion = reducedMotion,
                            onClick = {
                                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                keyboardController?.hide()
                                focusManager.clearFocus()
                                onDismiss()
                                if (option.language != selectedLanguage) {
                                    onSelectLanguage(option.language)
                                }
                            },
                            modifier = expressiveItemModifier(),
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun LanguageOptionCard(
    option: LanguageOptionUi,
    index: Int,
    count: Int,
    selected: Boolean,
    reducedMotion: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    val motionScheme = MaterialTheme.motionScheme
    val isDark = CellDroidCardTokens.isDarkSurface()
    val interaction = remember { MutableInteractionSource() }

    val targetTopCorner = if (selected || index == 0) CellDroidCardTokens.OuterCorner else CellDroidCardTokens.InnerCorner
    val targetBottomCorner = if (selected || index == count - 1) CellDroidCardTokens.OuterCorner else CellDroidCardTokens.InnerCorner
    val cornerSpec = if (reducedMotion) snap() else PkgStudioMotion.pagerSnapSpec<Dp>()
    val topCorner by animateDpAsState(targetValue = targetTopCorner, animationSpec = cornerSpec, label = "langTopCorner")
    val bottomCorner by animateDpAsState(targetValue = targetBottomCorner, animationSpec = cornerSpec, label = "langBottomCorner")
    val shape = RoundedCornerShape(
        topStart = topCorner,
        topEnd = topCorner,
        bottomStart = bottomCorner,
        bottomEnd = bottomCorner,
    )

    val colorSpec = if (reducedMotion) snap() else motionScheme.fastEffectsSpec<Color>()
    val containerColor by animateColorAsState(
        targetValue = if (selected) {
            scheme.primaryContainer.copy(alpha = if (isDark) 0.72f else 0.90f)
        } else {
            CellDroidCardTokens.cardFill()
        },
        animationSpec = colorSpec,
        label = "langContainerColor",
    )
    val contentColor by animateColorAsState(
        targetValue = if (selected) scheme.onPrimaryContainer else scheme.onSurface,
        animationSpec = colorSpec,
        label = "langContentColor",
    )
    val borderColor by animateColorAsState(
        targetValue = if (selected) {
            scheme.primary
        } else {
            scheme.outlineVariant.copy(alpha = if (isDark) 0.55f else 0.42f)
        },
        animationSpec = colorSpec,
        label = "langBorderColor",
    )
    val badgeContainerColor by animateColorAsState(
        targetValue = if (selected) scheme.primary else scheme.surfaceContainerHighest,
        animationSpec = colorSpec,
        label = "langBadgeContainerColor",
    )
    val badgeContentColor by animateColorAsState(
        targetValue = if (selected) scheme.onPrimary else scheme.onSurfaceVariant,
        animationSpec = colorSpec,
        label = "langBadgeContentColor",
    )

    Surface(
        shape = shape,
        color = containerColor,
        contentColor = contentColor,
        border = BorderStroke(
            width = if (selected) 1.5.dp else CellDroidCardTokens.BorderWidth,
            color = borderColor,
        ),
        modifier = modifier
            .fillMaxWidth()
            .expressivePressScale(interactionSource = interaction, pressedScale = 0.985f)
            .clip(shape)
            .selectable(
                selected = selected,
                interactionSource = interaction,
                indication = LocalIndication.current,
                role = Role.RadioButton,
                onClick = onClick,
            )
            .semantics(mergeDescendants = true) {
                contentDescription = option.fullLabel
            },
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 60.dp)
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Surface(
                shape = CircleShape,
                color = badgeContainerColor,
                contentColor = badgeContentColor,
                modifier = Modifier.size(38.dp),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    if (option.badgeCode == null) {
                        Icon(
                            imageVector = Icons.Rounded.Smartphone,
                            contentDescription = null,
                            modifier = Modifier.size(20.dp),
                        )
                    } else {
                        Text(
                            text = option.badgeCode,
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.Bold,
                        )
                    }
                }
            }

            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = option.title,
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                    color = contentColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (!option.subtitle.isNullOrBlank()) {
                    Text(
                        text = option.subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (selected) {
                            scheme.onPrimaryContainer.copy(alpha = 0.84f)
                        } else {
                            scheme.onSurfaceVariant
                        },
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            AnimatedVisibility(
                visible = selected,
                enter = if (reducedMotion) fadeIn(snap()) else fadeIn(motionScheme.fastEffectsSpec()) + scaleIn(
                    initialScale = 0.72f,
                    animationSpec = motionScheme.fastSpatialSpec(),
                ),
                exit = if (reducedMotion) fadeOut(snap()) else fadeOut(motionScheme.fastEffectsSpec()) + scaleOut(
                    targetScale = 0.72f,
                    animationSpec = motionScheme.fastSpatialSpec(),
                ),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Check,
                    contentDescription = null,
                    tint = scheme.primary,
                    modifier = Modifier.size(22.dp),
                )
            }
        }
    }
}
