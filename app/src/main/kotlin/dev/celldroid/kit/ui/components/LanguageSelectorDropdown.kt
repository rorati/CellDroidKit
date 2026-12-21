package dev.celldroid.kit.ui.components

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowDropDown
import androidx.compose.material.icons.rounded.ArrowDropUp
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuAnchorType
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.celldroid.kit.R
import dev.celldroid.kit.model.AppLanguage
import dev.celldroid.kit.ui.i18n.CellDroidLocale
import java.text.Normalizer
import java.util.Locale

private data class LanguageOptionUi(
    val language: AppLanguage,
    val label: String,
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

/**
 * Seletor de idioma editável com busca e menu suspenso Material 3 (`ExposedDropdownMenuBox`),
 * compartilhado entre a primeira etapa de Boas-vindas e Configurações → Idioma.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LanguageSelectorDropdown(
    selectedLanguage: AppLanguage,
    onSelectLanguage: (AppLanguage) -> Unit,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    val config = LocalConfiguration.current
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val focusRequester = remember { FocusRequester() }

    val activeDisplayLocale = remember(config, selectedLanguage) {
        val locales = config.locales
        if (!locales.isEmpty && locales[0] != null) locales[0] else CellDroidLocale.resolveLocale(selectedLanguage)
    }
    val systemDeviceLanguageName = remember(config, activeDisplayLocale) {
        CellDroidLocale.formatSystemLanguageDisplayName(activeDisplayLocale)
    }

    val systemLabel = stringResource(R.string.language_selector_system_with_device, systemDeviceLanguageName)
    val ptBrLabel = stringResource(R.string.settings_language_pt_br)
    val enUsLabel = stringResource(R.string.language_selector_en_us_option)
    val esLabel = stringResource(R.string.settings_language_es)

    val options = remember(systemLabel, ptBrLabel, enUsLabel, esLabel, systemDeviceLanguageName) {
        listOf(
            LanguageOptionUi(
                language = AppLanguage.SYSTEM,
                label = systemLabel,
                normalizedSearchTerms = listOf(
                    systemLabel,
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
                label = ptBrLabel,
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
                label = enUsLabel,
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
                label = esLabel,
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

    val selectedLabel = remember(options, selectedLanguage) {
        options.firstOrNull { it.language == selectedLanguage }?.label ?: systemLabel
    }

    var expanded by remember { mutableStateOf(false) }
    var isFiltering by remember { mutableStateOf(false) }
    var fieldValue by remember { mutableStateOf(TextFieldValue(selectedLabel)) }

    LaunchedEffect(selectedLabel) {
        if (!expanded && !isFiltering) {
            fieldValue = TextFieldValue(selectedLabel)
        }
    }

    fun dismissAndRestore() {
        expanded = false
        isFiltering = false
        fieldValue = TextFieldValue(selectedLabel)
        keyboardController?.hide()
        focusManager.clearFocus()
    }

    BackHandler(enabled = expanded) {
        dismissAndRestore()
    }

    val normalizedQuery = remember(isFiltering, fieldValue.text) {
        if (isFiltering) normalizeLanguageQuery(fieldValue.text) else ""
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

    ExposedDropdownMenuBox(
        expanded = expanded,
        onExpandedChange = { /* Abertura controlada pelo toque na seta ou foco no campo editável. */ },
        modifier = modifier.fillMaxWidth(),
    ) {
        TextField(
            value = fieldValue,
            onValueChange = { next ->
                fieldValue = next
                isFiltering = true
                if (!expanded) {
                    expanded = true
                }
            },
            singleLine = true,
            label = { Text(stringResource(R.string.language_selector_label)) },
            trailingIcon = {
                IconButton(
                    onClick = {
                        if (expanded) {
                            dismissAndRestore()
                        } else {
                            isFiltering = false
                            fieldValue = TextFieldValue(selectedLabel)
                            expanded = true
                        }
                    },
                ) {
                    Icon(
                        imageVector = if (expanded) Icons.Rounded.ArrowDropUp else Icons.Rounded.ArrowDropDown,
                        contentDescription = stringResource(R.string.language_selector_toggle_cd),
                    )
                }
            },
            colors = ExposedDropdownMenuDefaults.textFieldColors(
                focusedContainerColor = scheme.surfaceContainerHighest,
                unfocusedContainerColor = scheme.surfaceContainerHigh,
                focusedIndicatorColor = scheme.primary,
                unfocusedIndicatorColor = scheme.outline,
                focusedLabelColor = scheme.primary,
                unfocusedLabelColor = scheme.onSurfaceVariant,
                focusedTextColor = scheme.onSurface,
                unfocusedTextColor = scheme.onSurface,
                focusedTrailingIconColor = scheme.primary,
                unfocusedTrailingIconColor = scheme.onSurfaceVariant,
            ),
            modifier = Modifier
                .fillMaxWidth()
                .menuAnchor(ExposedDropdownMenuAnchorType.PrimaryEditable, enabled = true)
                .focusRequester(focusRequester)
                .onFocusChanged { focusState ->
                    if (focusState.isFocused) {
                        if (!expanded) {
                            expanded = true
                        }
                        if (!isFiltering) {
                            fieldValue = TextFieldValue(
                                text = selectedLabel,
                                selection = TextRange(0, selectedLabel.length),
                            )
                        }
                    } else if (!expanded) {
                        isFiltering = false
                        fieldValue = TextFieldValue(selectedLabel)
                    }
                },
        )

        ExposedDropdownMenu(
            expanded = expanded,
            onDismissRequest = ::dismissAndRestore,
            containerColor = scheme.surfaceContainer,
        ) {
            if (filteredOptions.isEmpty()) {
                DropdownMenuItem(
                    text = {
                        Text(
                            text = stringResource(R.string.language_selector_no_results),
                            style = MaterialTheme.typography.bodyMedium,
                            color = scheme.onSurfaceVariant,
                        )
                    },
                    onClick = {},
                    enabled = false,
                )
            } else {
                filteredOptions.forEach { option ->
                    val isSelected = option.language == selectedLanguage
                    DropdownMenuItem(
                        text = {
                            Text(
                                text = option.label,
                                style = MaterialTheme.typography.bodyLarge,
                                fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        },
                        trailingIcon = if (isSelected) {
                            {
                                Icon(
                                    imageVector = Icons.Rounded.Check,
                                    contentDescription = null,
                                    tint = scheme.primary,
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                        } else {
                            null
                        },
                        colors = MenuDefaults.itemColors(
                            textColor = if (isSelected) scheme.onSecondaryContainer else scheme.onSurface,
                        ),
                        modifier = Modifier.background(
                            if (isSelected) scheme.secondaryContainer.copy(alpha = 0.65f) else Color.Transparent,
                        ),
                        onClick = {
                            expanded = false
                            isFiltering = false
                            fieldValue = TextFieldValue(option.label)
                            keyboardController?.hide()
                            focusManager.clearFocus()
                            if (option.language != selectedLanguage) {
                                onSelectLanguage(option.language)
                            }
                        },
                    )
                }
            }
        }
    }
}
