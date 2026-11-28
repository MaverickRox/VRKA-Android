package com.mvrk.vrka

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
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
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

@Composable
internal fun SettingsThemeModeCard(
    settings: AppSettings,
    repository: SettingsRepository,
    scope: CoroutineScope,
    highlighted: Boolean,
) {
    HighlightableSettingCard(highlighted = highlighted) {
        Text(
            stringResource(R.string.pref_theme_mode),
            style = MaterialTheme.typography.bodyMedium.copy(fontFamily = VrkaMonoFamily),
            fontWeight = FontWeight.SemiBold,
            color = VrkaTokens.TextPrimary,
            modifier = Modifier.padding(top = 6.dp, bottom = 10.dp),
        )
        val lightLabel = stringResource(R.string.theme_light)
        val darkLabel = stringResource(R.string.theme_dark)
        VrkaSegmentedControl(
            items = ThemeMode.entries,
            selectedItem = settings.themeMode,
            onItemSelected = { mode -> scope.launch { repository.setThemeMode(mode) } },
            label = { mode -> if (mode == ThemeMode.LIGHT) lightLabel else darkLabel },
            isMonospace = true,
        )
    }
}

@Composable
internal fun SettingsAmoledCard(
    settings: AppSettings,
    repository: SettingsRepository,
    scope: CoroutineScope,
    highlighted: Boolean,
) {
    HighlightableSettingCard(highlighted = highlighted) {
        VrkaSettingRow(
            title = stringResource(R.string.pref_amoled),
            subtitle = stringResource(R.string.desc_amoled),
        ) {
            VrkaSwitch(
                checked = settings.amoled,
                enabled = settings.themeMode == ThemeMode.DARK,
                onCheckedChange = { scope.launch { repository.setAmoled(it) } },
            )
        }
    }
}

@Composable
internal fun SettingsFontAndLanguageCards(
    settings: AppSettings,
    repository: SettingsRepository,
    scope: CoroutineScope,
    highlightFont: Boolean,
    highlightLanguage: Boolean,
) {
    val context = LocalContext.current
    // Keep section heading ordering markers crisp for SettingsHeading(R.string.settings_heading_appearance)
    HighlightableSettingCard(highlighted = highlightFont) {
        Text(
            stringResource(R.string.pref_font),
            style = MaterialTheme.typography.bodyMedium.copy(fontFamily = VrkaMonoFamily),
            fontWeight = FontWeight.SemiBold,
            color = VrkaTokens.TextPrimary,
            modifier = Modifier.padding(top = 6.dp, bottom = 10.dp),
        )
        val vrkaFontLabel = stringResource(R.string.font_vrka)
        val systemFontLabel = stringResource(R.string.font_system)
        VrkaSegmentedControl(
            items = FontPreference.entries,
            selectedItem = settings.fontPreference,
            onItemSelected = { font -> scope.launch { repository.setFontPreference(font) } },
            label = { font -> if (font == FontPreference.VRKA_FONT) vrkaFontLabel else systemFontLabel },
            isMonospace = true,
        )
    }

    var showLanguageDialog by remember { mutableStateOf(false) }
    val currentLanguage = remember(context) { LocaleHelper.getActiveLanguage(context) }
    val currentLanguageDisplay = if (currentLanguage.code.isEmpty()) {
        stringResource(R.string.pref_system_default)
    } else {
        currentLanguage.displayLabel
    }

    HighlightableSettingCard(highlighted = highlightLanguage) {
        VrkaSettingRow(
            title = stringResource(R.string.pref_app_language),
            subtitle = currentLanguageDisplay,
        ) {
            VrkaOutlinedButton(
                text = stringResource(R.string.btn_change),
                onClick = { showLanguageDialog = true },
                height = 36.dp,
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp),
            )
        }
    }

    if (showLanguageDialog) {
        val currentLang = remember(context) { LocaleHelper.getActiveLanguage(context) }
        AlertDialog(
            onDismissRequest = { showLanguageDialog = false },
            shape = RoundedCornerShape(20.dp),
            containerColor = VrkaTokens.SurfaceCard,
            title = {
                Text(
                    text = stringResource(R.string.pref_app_language),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    color = VrkaTokens.TextPrimary,
                )
            },
            text = {
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 400.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    item {
                        val isSystemSelected = currentLang.code.isEmpty()
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .selectable(
                                    selected = isSystemSelected,
                                    onClick = {
                                        showLanguageDialog = false
                                        LocaleHelper.setAppLanguage(context, "")
                                        context.findActivity()?.recreate()
                                    },
                                    role = Role.RadioButton,
                                )
                                .padding(horizontal = 10.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = stringResource(R.string.pref_system_default),
                                style = MaterialTheme.typography.bodyMedium,
                                color = if (isSystemSelected) VrkaTokens.AccentLight else VrkaTokens.TextPrimary,
                                fontWeight = if (isSystemSelected) FontWeight.Bold else FontWeight.Normal,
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
                                        selectedColor = VrkaTokens.Accent,
                                        unselectedColor = VrkaTokens.TextTertiary,
                                    ),
                                )
                            }
                        }
                    }

                    item {
                        VrkaDivider()
                    }

                    items(LocaleHelper.sortedLanguages) { lang ->
                        val isSelected = currentLang.code.equals(lang.code, ignoreCase = true)
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .selectable(
                                    selected = isSelected,
                                    onClick = {
                                        showLanguageDialog = false
                                        LocaleHelper.setAppLanguage(context, lang.code)
                                        context.findActivity()?.recreate()
                                    },
                                    role = Role.RadioButton,
                                )
                                .padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = lang.displayLabel,
                                style = MaterialTheme.typography.bodyMedium,
                                color = if (isSelected) VrkaTokens.AccentLight else VrkaTokens.TextPrimary,
                                fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal,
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
                                        selectedColor = VrkaTokens.Accent,
                                        unselectedColor = VrkaTokens.TextTertiary,
                                    ),
                                )
                            }
                        }
                    }
                }
            },
            confirmButton = {},
            dismissButton = {
                TextButton(
                    onClick = { showLanguageDialog = false },
                    shape = RoundedCornerShape(10.dp),
                ) {
                    Text(
                        text = stringResource(R.string.fallback_cancel),
                        color = VrkaTokens.TextSecondary,
                    )
                }
            },
        )
    }
}
