package com.mvrk.vrka

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mvrk.vrka.settings.SettingsRegistry
import com.mvrk.vrka.settings.SettingsTokens
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

@Composable
internal fun SettingsAppearanceSection(
    settings: AppSettings,
    repository: SettingsRepository,
    scope: CoroutineScope,
    highlightedSettingId: String?,
) {
    val context = LocalContext.current
    val configuration = LocalConfiguration.current
    var showThemeDialog by remember { mutableStateOf(false) }
    var showFontDialog by remember { mutableStateOf(false) }
    var showLanguageDialog by remember { mutableStateOf(false) }

    val themeLabel = when (settings.themeMode) {
        ThemeMode.SYSTEM -> stringResource(R.string.pref_system_default)
        ThemeMode.DARK -> stringResource(R.string.theme_dark)
        ThemeMode.LIGHT -> stringResource(R.string.theme_light)
    }
    val fontLabel = when (settings.fontPreference) {
        FontPreference.VRKA_FONT -> stringResource(R.string.font_vrka)
        FontPreference.SYSTEM_FONT -> stringResource(R.string.font_system)
    }
    val currentLanguage = remember(context, configuration) { LocaleHelper.getActiveLanguage(context) }
    val currentLanguageDisplay = if (currentLanguage.code.isEmpty()) {
        stringResource(R.string.pref_system_default)
    } else {
        currentLanguage.displayLabel
    }

    SettingsGroupCard {
        row {
            SettingsChoiceRow(
                title = stringResource(R.string.pref_theme_mode),
                currentValue = themeLabel,
                highlighted = highlightedSettingId == SettingsRegistry.ID_THEME_MODE,
                onClick = { showThemeDialog = true },
            )
        }
        row {
            SettingsToggleRow(
                title = stringResource(R.string.pref_amoled),
                summary = stringResource(R.string.desc_amoled),
                checked = settings.amoled,
                enabled = settings.themeMode != ThemeMode.LIGHT,
                highlighted = highlightedSettingId == SettingsRegistry.ID_AMOLED_BLACK,
                onCheckedChange = { enabled ->
                    scope.launch { repository.setAmoled(enabled) }
                },
            )
        }
        row {
            SettingsChoiceRow(
                title = stringResource(R.string.pref_font),
                currentValue = fontLabel,
                highlighted = highlightedSettingId == SettingsRegistry.ID_FONT_PREFERENCE,
                onClick = { showFontDialog = true },
            )
        }
        row {
            SettingsChoiceRow(
                title = stringResource(R.string.pref_app_language),
                currentValue = currentLanguageDisplay,
                highlighted = highlightedSettingId == SettingsRegistry.ID_APP_LANGUAGE,
                onClick = { showLanguageDialog = true },
            )
        }
    }

    if (showThemeDialog) {
        SettingsChoiceSheet(
            title = stringResource(R.string.pref_theme_mode),
            options = listOf(
                SettingsRadioOption(ThemeMode.SYSTEM, stringResource(R.string.pref_system_default)),
                SettingsRadioOption(ThemeMode.DARK, stringResource(R.string.theme_dark)),
                SettingsRadioOption(ThemeMode.LIGHT, stringResource(R.string.theme_light)),
            ),
            selectedValue = settings.themeMode,
            onSelect = { mode -> scope.launch { repository.setThemeMode(mode) } },
            onDismiss = { showThemeDialog = false },
        )
    }

    if (showFontDialog) {
        SettingsChoiceSheet(
            title = stringResource(R.string.pref_font),
            options = listOf(
                SettingsRadioOption(FontPreference.VRKA_FONT, stringResource(R.string.font_vrka)),
                SettingsRadioOption(FontPreference.SYSTEM_FONT, stringResource(R.string.font_system)),
            ),
            selectedValue = settings.fontPreference,
            onSelect = { pref -> scope.launch { repository.setFontPreference(pref) } },
            onDismiss = { showFontDialog = false },
        )
    }

    if (showLanguageDialog) {
        val currentLang = remember(context, configuration) { LocaleHelper.getActiveLanguage(context) }
        AlertDialog(
            onDismissRequest = { showLanguageDialog = false },
            shape = RoundedCornerShape(SettingsTokens.GroupCardCornerRadius),
            containerColor = SettingsTokens.GroupCardSurface,
            title = {
                Text(
                    text = stringResource(R.string.pref_app_language),
                    style = SettingsTokens.SubPageTitleStyle.copy(fontSize = 19.sp),
                )
            },
            text = {
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 400.dp),
                ) {
                    item {
                        val isSystemSelected = currentLang.code.isEmpty()
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .vrkaSelectable(
                                    shape = RoundedCornerShape(10.dp),
                                    selected = isSystemSelected,
                                    onClick = {
                                        showLanguageDialog = false
                                        LocaleHelper.setAppLanguage(context, "")
                                        context.findActivity()?.recreate()
                                    },
                                    role = Role.RadioButton,
                                )
                                .padding(horizontal = 8.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = stringResource(R.string.pref_system_default),
                                style = SettingsTokens.RowTitleStyle.copy(
                                    fontSize = 16.sp,
                                    color = if (isSystemSelected) SettingsTokens.Purple else SettingsTokens.TitleColor,
                                ),
                                modifier = Modifier
                                    .weight(1f)
                                    .widthIn(min = 0.dp)
                                    .padding(end = 12.dp),
                            )
                            Box(
                                modifier = Modifier.size(24.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                RadioButton(
                                    selected = isSystemSelected,
                                    onClick = null,
                                    colors = RadioButtonDefaults.colors(
                                        selectedColor = SettingsTokens.Purple,
                                        unselectedColor = SettingsTokens.ChevronColor,
                                    ),
                                )
                            }
                        }
                    }

                    item {
                        HorizontalDivider(
                            thickness = SettingsTokens.DividerThickness,
                            color = SettingsTokens.DividerColor,
                        )
                    }

                    items(LocaleHelper.sortedLanguages) { lang ->
                        val isSelected = currentLang.code.equals(lang.code, ignoreCase = true)
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .vrkaSelectable(
                                    shape = RoundedCornerShape(10.dp),
                                    selected = isSelected,
                                    onClick = {
                                        showLanguageDialog = false
                                        LocaleHelper.setAppLanguage(context, lang.code)
                                        context.findActivity()?.recreate()
                                    },
                                    role = Role.RadioButton,
                                )
                                .padding(horizontal = 8.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = lang.displayLabel,
                                style = SettingsTokens.RowTitleStyle.copy(
                                    fontSize = 16.sp,
                                    color = if (isSelected) SettingsTokens.Purple else SettingsTokens.TitleColor,
                                ),
                                modifier = Modifier
                                    .weight(1f)
                                    .widthIn(min = 0.dp)
                                    .padding(end = 12.dp),
                            )
                            Box(
                                modifier = Modifier.size(24.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                RadioButton(
                                    selected = isSelected,
                                    onClick = null,
                                    colors = RadioButtonDefaults.colors(
                                        selectedColor = SettingsTokens.Purple,
                                        unselectedColor = SettingsTokens.ChevronColor,
                                    ),
                                )
                            }
                        }
                    }
                }
            },
            confirmButton = {},
            dismissButton = {
                TextButton(onClick = { showLanguageDialog = false }) {
                    Text(
                        text = stringResource(R.string.fallback_cancel),
                        style = SettingsTokens.RowSummaryStyle,
                    )
                }
            },
        )
    }
}
