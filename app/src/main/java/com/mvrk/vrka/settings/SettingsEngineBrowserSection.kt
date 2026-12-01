package com.mvrk.vrka

import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.mvrk.vrka.runtime.CustomRuntime
import com.mvrk.vrka.runtime.CustomRuntimeSource
import com.mvrk.vrka.runtime.YtDlpRuntimeManager
import com.mvrk.vrka.settings.SettingsRegistry
import com.mvrk.vrka.settings.SettingsTokens
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private sealed interface RuntimeConfirmation {
    data class Activate(val id: String, val repo: String, val owner: String, val label: String, val sha256: String) : RuntimeConfirmation
    data class Install(val repo: String, val owner: String, val expectedSha256: String) : RuntimeConfirmation
    data class Update(val id: String, val repo: String, val owner: String, val expectedSha256: String) : RuntimeConfirmation
}

internal enum class ComponentsFooterTone {
    NEUTRAL,
    ACCENT,
    OK,
    WARNING,
    ERROR,
}

internal data class ComponentsFooterStatusText(
    val text: String,
    val tone: ComponentsFooterTone,
)

internal fun shouldStackComponentFooterActions(
    checkTextWidthPx: Int,
    updateTextWidthPx: Int,
    chromePerButtonPx: Int,
    gapPx: Int,
    availableWidthPx: Int,
): Boolean = availableWidthPx > 0 && (
    checkTextWidthPx.toLong() + chromePerButtonPx + gapPx + updateTextWidthPx.toLong() + chromePerButtonPx >
        availableWidthPx.toLong()
    )

internal fun resolveComponentsFooterStatus(
    context: Context,
    uiState: UpdateAllUiState,
    componentMap: Map<String, ComponentStatus>,
): ComponentsFooterStatusText = when {
    uiState.availability == UpdateAllUiAvailability.UPDATING -> ComponentsFooterStatusText(
        text = context.getString(R.string.update_all_updating_status),
        tone = ComponentsFooterTone.ACCENT,
    )
    uiState.availability == UpdateAllUiAvailability.CHECKING -> ComponentsFooterStatusText(
        text = context.getString(R.string.update_all_checking_status),
        tone = ComponentsFooterTone.ACCENT,
    )
    uiState.lastBatchResult != null -> {
        val batch = uiState.lastBatchResult
        val updatedNames = batch.updatedIds.joinToString(", ") { componentMap[it]?.name ?: it }
        val failedNames = batch.failedIds.joinToString(", ") { componentMap[it]?.name ?: it }
        when {
            batch.isPartialFailure -> ComponentsFooterStatusText(
                text = context.getString(R.string.update_all_result_partial, updatedNames, failedNames),
                tone = ComponentsFooterTone.WARNING,
            )
            batch.failedIds.isNotEmpty() -> ComponentsFooterStatusText(
                text = context.getString(R.string.update_all_result_failed, failedNames),
                tone = ComponentsFooterTone.ERROR,
            )
            batch.updatedIds.isNotEmpty() && uiState.availability == UpdateAllUiAvailability.ALL_UP_TO_DATE ->
                ComponentsFooterStatusText(
                    text = context.getString(R.string.update_all_result_success, updatedNames),
                    tone = ComponentsFooterTone.OK,
                )
            else -> resolveAvailabilityStatusText(context, uiState, componentMap)
        }
    }
    else -> resolveAvailabilityStatusText(context, uiState, componentMap)
}

private fun resolveAvailabilityStatusText(
    context: Context,
    uiState: UpdateAllUiState,
    componentMap: Map<String, ComponentStatus>,
): ComponentsFooterStatusText = when (uiState.availability) {
    UpdateAllUiAvailability.READY_TO_UPDATE -> {
        val names = uiState.eligibleIds.joinToString(", ") { componentMap[it]?.name ?: it }
        ComponentsFooterStatusText(
            text = context.getString(R.string.update_all_ready_count, uiState.eligibleIds.size, names),
            tone = ComponentsFooterTone.ACCENT,
        )
    }
    UpdateAllUiAvailability.ALL_UP_TO_DATE -> ComponentsFooterStatusText(
        text = context.getString(R.string.update_all_up_to_date),
        tone = ComponentsFooterTone.NEUTRAL,
    )
    UpdateAllUiAvailability.CHECK_FAILED_RETRY_NEEDED -> ComponentsFooterStatusText(
        text = context.getString(R.string.update_all_check_failed),
        tone = ComponentsFooterTone.ERROR,
    )
    UpdateAllUiAvailability.NEED_CHECK_FIRST -> ComponentsFooterStatusText(
        text = context.getString(R.string.update_all_need_check),
        tone = ComponentsFooterTone.NEUTRAL,
    )
    UpdateAllUiAvailability.CHECKING -> ComponentsFooterStatusText(
        text = context.getString(R.string.update_all_checking_status),
        tone = ComponentsFooterTone.ACCENT,
    )
    UpdateAllUiAvailability.UPDATING -> ComponentsFooterStatusText(
        text = context.getString(R.string.update_all_updating_status),
        tone = ComponentsFooterTone.ACCENT,
    )
}

@Composable
internal fun ComponentsFooterActionsRow(
    checkActionText: String,
    updateActionText: String,
    checkEnabled: Boolean,
    updateEnabled: Boolean,
    isChecking: Boolean,
    isUpdating: Boolean,
    footerStatus: ComponentsFooterStatusText,
    highlighted: Boolean = false,
    onCheckAll: () -> Unit,
    onUpdateAll: () -> Unit,
) {
    val labelStyle = SettingsTokens.RowTitleStyle.copy(fontSize = 14.sp)
    val textMeasurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val buttonChromePx = with(density) { (36.dp + if (isChecking || isUpdating) 24.dp else 0.dp).roundToPx() }
    val gapPx = with(density) { 10.dp.roundToPx() }

    val statusColor = when (footerStatus.tone) {
        ComponentsFooterTone.OK -> SettingsTokens.StatusOk
        ComponentsFooterTone.WARNING -> SettingsTokens.StatusWarning
        ComponentsFooterTone.ERROR -> SettingsTokens.StatusError
        ComponentsFooterTone.ACCENT -> SettingsTokens.Purple
        ComponentsFooterTone.NEUTRAL -> SettingsTokens.SummaryColor
    }

    SettingsHighlightableRowBox(highlighted = highlighted) {
        Column(modifier = Modifier.fillMaxWidth()) {
            BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
                val checkTextWidthPx = textMeasurer.measure(
                    text = checkActionText,
                    style = labelStyle,
                    softWrap = false,
                    maxLines = 1,
                ).size.width
                val updateTextWidthPx = textMeasurer.measure(
                    text = updateActionText,
                    style = labelStyle,
                    softWrap = false,
                    maxLines = 1,
                ).size.width
                val stack = shouldStackComponentFooterActions(
                    checkTextWidthPx = checkTextWidthPx,
                    updateTextWidthPx = updateTextWidthPx,
                    chromePerButtonPx = buttonChromePx,
                    gapPx = gapPx,
                    availableWidthPx = constraints.maxWidth,
                )

                val checkButton: @Composable (Modifier) -> Unit = { mod ->
                    OutlinedButton(
                        onClick = onCheckAll,
                        enabled = checkEnabled,
                        shape = CircleShape,
                        border = BorderStroke(
                            1.dp,
                            if (checkEnabled) SettingsTokens.Purple else SettingsTokens.DividerColor,
                        ),
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                        modifier = mod.defaultMinSize(minHeight = 44.dp),
                    ) {
                        if (isChecking) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(16.dp),
                                strokeWidth = 2.dp,
                                color = SettingsTokens.Purple,
                            )
                            Spacer(Modifier.width(8.dp))
                        }
                        Text(
                            text = checkActionText,
                            style = labelStyle.copy(
                                color = if (checkEnabled) SettingsTokens.Purple else SettingsTokens.SummaryColor,
                            ),
                            maxLines = if (stack) 2 else 1,
                            softWrap = stack,
                            overflow = TextOverflow.Clip,
                            textAlign = TextAlign.Center,
                        )
                    }
                }

                val updateButton: @Composable (Modifier) -> Unit = { mod ->
                    Button(
                        onClick = onUpdateAll,
                        enabled = updateEnabled,
                        shape = CircleShape,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = SettingsTokens.PurplePrimary,
                            contentColor = MaterialTheme.colorScheme.onPrimary,
                            disabledContainerColor = SettingsTokens.DividerColor,
                            disabledContentColor = SettingsTokens.SummaryColor,
                        ),
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                        modifier = mod
                            .defaultMinSize(minHeight = 44.dp)
                            .semantics { stateDescription = footerStatus.text },
                    ) {
                        if (isUpdating) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(16.dp),
                                strokeWidth = 2.dp,
                                color = SettingsTokens.Purple,
                            )
                            Spacer(Modifier.width(8.dp))
                        }
                        Text(
                            text = updateActionText,
                            style = labelStyle.copy(
                                color = if (updateEnabled) {
                                    MaterialTheme.colorScheme.onPrimary
                                } else {
                                    SettingsTokens.SummaryColor
                                },
                            ),
                            maxLines = if (stack) 2 else 1,
                            softWrap = stack,
                            overflow = TextOverflow.Clip,
                            textAlign = TextAlign.Center,
                        )
                    }
                }

                if (stack) {
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        checkButton(Modifier.fillMaxWidth())
                        updateButton(Modifier.fillMaxWidth())
                    }
                } else {
                    val checkWeight = (checkTextWidthPx + buttonChromePx).toFloat().coerceAtLeast(1f)
                    val updateWeight = (updateTextWidthPx + buttonChromePx).toFloat().coerceAtLeast(1f)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        checkButton(Modifier.weight(checkWeight))
                        updateButton(Modifier.weight(updateWeight))
                    }
                }
            }
            Spacer(Modifier.height(8.dp))
            Text(
                text = footerStatus.text,
                style = SettingsTokens.RowSummaryStyle.copy(color = statusColor),
            )
        }
    }
}

@Composable
internal fun SettingsComponentsGroup(
    settings: AppSettings,
    repository: SettingsRepository,
    updateManager: ComponentUpdateManager,
    componentMap: Map<String, ComponentStatus>,
    batchState: BatchOperationState,
    batchUpdateResult: ComponentBatchResult? = null,
    scope: CoroutineScope,
    highlightedSettingId: String?,
) {
    val context = LocalContext.current
    var showChannelDialog by remember { mutableStateOf(false) }
    var showFrequencyDialog by remember { mutableStateOf(false) }

    val updateAllState = resolveUpdateAllUiState(
        componentMap = componentMap,
        batchState = batchState,
        lastBatchResult = batchUpdateResult,
    )
    val footerStatus = resolveComponentsFooterStatus(context, updateAllState, componentMap)
    val isChecking = updateAllState.availability == UpdateAllUiAvailability.CHECKING
    val isUpdating = updateAllState.availability == UpdateAllUiAvailability.UPDATING
    val isBusy = isChecking || isUpdating

    val checkActionText = if (isChecking) {
        stringResource(R.string.btn_checking_updates)
    } else {
        stringResource(R.string.btn_check_all_updates)
    }
    val updateActionText = if (isUpdating) {
        stringResource(R.string.btn_updating_components)
    } else {
        stringResource(R.string.btn_update_all)
    }

    val stableLabel = stringResource(R.string.channel_stable)
    val nightlyLabel = stringResource(R.string.channel_nightly)
    val channelValue = when (settings.updatePreference) {
        UpdatePreference.STABLE -> stableLabel
        UpdatePreference.NIGHTLY -> nightlyLabel
    }
    val frequencyLabel = updateCheckFrequencyLabel(settings.updateCheckFrequency)

    SettingsSectionLabel(stringResource(R.string.settings_label_components))

    SettingsGroupCard {
        componentMap.values.forEach { comp ->
            row {
                ComponentStatusRow(
                    comp = comp,
                    highlighted = highlightedSettingId == SettingsRegistry.ID_COMPONENTS_UPDATES,
                )
            }
            when (componentCardAction(comp)) {
                ComponentCardAction.RETRY -> row {
                    SettingsActionRow(
                        title = stringResource(R.string.settings_action_retry_component, comp.name),
                        trailingText = stringResource(R.string.action_retry),
                        enabled = !isBusy,
                        onClick = {
                            if (comp.updateState == ComponentUpdateState.UPDATE_FAILED) {
                                updateManager.applyUpdate(
                                    comp.id,
                                    settings.updatePreference,
                                    wifiOnly = settings.updateWifiOnly,
                                )
                            } else {
                                updateManager.checkUpdate(comp.id, settings.updatePreference)
                            }
                        },
                    )
                }
                ComponentCardAction.UPDATE -> row {
                    SettingsActionRow(
                        title = stringResource(R.string.settings_action_update_component, comp.name),
                        trailingText = comp.latestVersion,
                        enabled = !isBusy,
                        onClick = {
                            updateManager.applyUpdate(
                                comp.id,
                                settings.updatePreference,
                                wifiOnly = settings.updateWifiOnly,
                            )
                        },
                    )
                }
                ComponentCardAction.NONE -> Unit
            }
        }
        row {
            ComponentsFooterActionsRow(
                checkActionText = checkActionText,
                updateActionText = updateActionText,
                checkEnabled = !isBusy,
                updateEnabled = !isBusy && updateAllState.enabled,
                isChecking = isChecking,
                isUpdating = isUpdating,
                footerStatus = footerStatus,
                highlighted = highlightedSettingId == SettingsRegistry.ID_COMPONENTS_UPDATES,
                onCheckAll = { updateManager.checkAllUpdates(settings.updatePreference) },
                onUpdateAll = {
                    updateManager.applyAllUpdates(
                        channel = settings.updatePreference,
                        wifiOnly = settings.updateWifiOnly,
                    )
                },
            )
        }
    }

    Spacer(Modifier.height(SettingsTokens.SectionGapBeforeLabel))

    SettingsSectionLabel(stringResource(R.string.settings_label_update_prefs))

    SettingsGroupCard {
        row {
            SettingsChoiceRow(
                title = stringResource(R.string.pref_ytdlp_channel),
                currentValue = channelValue,
                summary = stringResource(R.string.summary_ytdlp_channel),
                highlighted = highlightedSettingId == SettingsRegistry.ID_YTDLP_CHANNEL,
                onClick = { showChannelDialog = true },
            )
        }
        row {
            SettingsChoiceRow(
                title = stringResource(R.string.pref_check_updates_frequency),
                currentValue = frequencyLabel,
                summary = stringResource(R.string.desc_check_updates_frequency),
                highlighted = highlightedSettingId == SettingsRegistry.ID_AUTO_CHECK_LAUNCH,
                onClick = { showFrequencyDialog = true },
            )
        }
        row {
            SettingsToggleRow(
                title = stringResource(R.string.pref_update_wifi_only),
                summary = stringResource(R.string.desc_update_wifi_only),
                checked = settings.updateWifiOnly,
                highlighted = highlightedSettingId == SettingsRegistry.ID_UPDATE_WIFI_ONLY,
                onCheckedChange = { wifiOnly ->
                    scope.launch { repository.setUpdateWifiOnly(wifiOnly) }
                },
            )
        }
    }

    if (showChannelDialog) {
        SettingsChoiceSheet(
            title = stringResource(R.string.pref_ytdlp_channel),
            options = listOf(
                SettingsRadioOption(UpdatePreference.STABLE, stableLabel),
                SettingsRadioOption(UpdatePreference.NIGHTLY, nightlyLabel),
            ),
            selectedValue = settings.updatePreference,
            onSelect = { item ->
                scope.launch {
                    repository.setUpdatePreference(item)
                    updateManager.onChannelChanged(item)
                }
            },
            onDismiss = { showChannelDialog = false },
        )
    }

    if (showFrequencyDialog) {
        SettingsUpdateFrequencyDialog(
            selected = settings.updateCheckFrequency,
            onSelect = { freq -> scope.launch { repository.setUpdateCheckFrequency(freq) } },
            onDismiss = { showFrequencyDialog = false },
        )
    }
}

@Composable
internal fun updateCheckFrequencyLabel(frequency: UpdateCheckFrequency): String = when (frequency) {
    UpdateCheckFrequency.EVERY_LAUNCH -> stringResource(R.string.update_freq_every_launch)
    UpdateCheckFrequency.DAILY -> stringResource(R.string.update_freq_daily)
    UpdateCheckFrequency.WEEKLY -> stringResource(R.string.update_freq_weekly)
    UpdateCheckFrequency.MANUAL_ONLY -> stringResource(R.string.update_freq_manual_only)
}

@Composable
internal fun SettingsUpdateFrequencyDialog(
    selected: UpdateCheckFrequency,
    onSelect: (UpdateCheckFrequency) -> Unit,
    onDismiss: () -> Unit,
) {
    SettingsChoiceSheet(
        title = stringResource(R.string.pref_check_updates_frequency),
        options = listOf(
            SettingsRadioOption(UpdateCheckFrequency.EVERY_LAUNCH, stringResource(R.string.update_freq_every_launch)),
            SettingsRadioOption(UpdateCheckFrequency.DAILY, stringResource(R.string.update_freq_daily)),
            SettingsRadioOption(UpdateCheckFrequency.WEEKLY, stringResource(R.string.update_freq_weekly)),
            SettingsRadioOption(UpdateCheckFrequency.MANUAL_ONLY, stringResource(R.string.update_freq_manual_only)),
        ),
        selectedValue = selected,
        onSelect = onSelect,
        onDismiss = onDismiss,
    )
}

@Composable
internal fun SettingsRuntimeSection(
    settings: AppSettings,
    repository: SettingsRepository,
    runtimeManager: YtDlpRuntimeManager,
    updateManager: ComponentUpdateManager,
    componentMap: Map<String, ComponentStatus>,
    lastAutoCheckTimestamp: Long = 0L,
    scope: CoroutineScope,
    highlightedSettingId: String?,
) {
    val context = LocalContext.current
    val runtimeState by runtimeManager.state.collectAsStateWithLifecycle()
    var showAddRuntimeDialog by remember { mutableStateOf(false) }
    var updatingRuntime by remember { mutableStateOf<CustomRuntime?>(null) }
    var activeActionRuntime by remember { mutableStateOf<CustomRuntime?>(null) }
    var runtimeRepoInput by remember { mutableStateOf("") }
    var runtimeExpectedSha256Input by remember { mutableStateOf("") }
    var runtimeDialogError by remember { mutableStateOf("") }
    var pendingRuntimeConfirmation by remember { mutableStateOf<RuntimeConfirmation?>(null) }

    val customActive = runtimeManager.isCustomActive()
    val stockVersion = runtimeManager.stockVersion()
        .takeIf { it.isNotBlank() }
        ?.let(ComponentUpdateManager::cleanVersionString)
        ?: stringResource(R.string.status_unavailable)
    val ytdlpComponent = componentMap[ComponentUpdateManager.ID_YTDLP]
    val ytdlpChecking = ytdlpComponent?.isChecking == true || ytdlpComponent?.isUpdating == true
    val ytdlpStatusText = when {
        ytdlpChecking -> stringResource(R.string.comp_status_checking)
        ytdlpComponent?.updateState == ComponentUpdateState.UPDATE_FAILED ||
            ytdlpComponent?.checkState == ComponentCheckState.CHECK_FAILED ->
            stringResource(R.string.comp_status_failed)
        customActive -> stringResource(R.string.ytdlp_source_custom)
        ytdlpComponent?.checkState == ComponentCheckState.UPDATE_AVAILABLE ->
            stringResource(R.string.comp_status_update_short)
        else -> stringResource(R.string.ytdlp_status_up_to_date)
    }
    val ytdlpStatusKind = when {
        ytdlpChecking -> SettingsStatusChipKind.Info
        ytdlpComponent?.updateState == ComponentUpdateState.UPDATE_FAILED ||
            ytdlpComponent?.checkState == ComponentCheckState.CHECK_FAILED ->
            SettingsStatusChipKind.Error
        customActive -> SettingsStatusChipKind.Info
        ytdlpComponent?.checkState == ComponentCheckState.UPDATE_AVAILABLE ->
            SettingsStatusChipKind.Warning
        else -> SettingsStatusChipKind.Ok
    }
    val activeVersion = ytdlpComponent?.installedVersion
        ?.takeIf { it.isNotBlank() && !it.equals("Unknown", ignoreCase = true) }
        ?.let { ComponentStatusPresentation.versionLabel(it, ComponentUpdateManager.ID_YTDLP) }
        ?: stockVersion
    val lastCheckedTimestamp = maxOf(ytdlpComponent?.lastChecked ?: 0L, lastAutoCheckTimestamp)

    SettingsSectionLabel(stringResource(R.string.settings_label_ytdlp_runtime))

    SettingsGroupCard {
        row {
            SettingsHighlightableRowBox(
                highlighted = highlightedSettingId == SettingsRegistry.ID_RUNTIME_ACTIVE,
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(SettingsTokens.RowChildGap),
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_terminal),
                        contentDescription = null,
                        tint = SettingsTokens.Purple,
                        modifier = Modifier
                            .align(Alignment.Top)
                            .padding(top = 2.dp)
                            .size(SettingsTokens.IconSize),
                    )
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.ytdlp_build_title),
                            style = SettingsTokens.RowTitleStyle,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = activeVersion,
                            style = SettingsTokens.MonoValueStyle,
                        )
                    }
                    SettingsStatusChip(text = ytdlpStatusText, kind = ytdlpStatusKind)
                }
            }
        }
        row {
            SettingsInfoRow(
                title = stringResource(R.string.ytdlp_build_channel_row),
                value = when (settings.updatePreference) {
                    UpdatePreference.STABLE -> stringResource(R.string.channel_stable)
                    UpdatePreference.NIGHTLY -> stringResource(R.string.channel_nightly)
                },
            )
        }
        row {
            SettingsInfoRow(
                title = stringResource(R.string.ytdlp_build_source_row),
                value = if (customActive) {
                    stringResource(R.string.ytdlp_source_custom)
                } else {
                    stringResource(R.string.ytdlp_source_official)
                },
            )
        }
        row {
            SettingsInfoRow(
                title = stringResource(R.string.ytdlp_build_verification_row),
                value = if (customActive) {
                    stringResource(R.string.ytdlp_build_sha_pinned)
                } else {
                    stringResource(R.string.ytdlp_build_verified)
                },
                valueColor = if (customActive) SettingsTokens.StatusWarning else SettingsTokens.StatusOk,
            )
        }
        if (lastCheckedTimestamp > 0L) {
            row {
                val activeLocaleTag = com.mvrk.vrka.LocaleHelper.activeLocale(context).toLanguageTag()
                val relative = remember(lastCheckedTimestamp, activeLocaleTag) {
                    formatRelativeTime(context, lastCheckedTimestamp)
                }
                SettingsInfoRow(
                    title = stringResource(R.string.ytdlp_build_last_checked_row),
                    value = relative,
                )
            }
        }
        if (customActive) {
            row {
                SettingsActionRow(
                    title = stringResource(R.string.settings_action_use_stock_runtime),
                    enabled = !runtimeState.working,
                    onClick = {
                        scope.launch {
                            runtimeManager.activateStock()
                                .onFailure { Toast.makeText(context, it.message, Toast.LENGTH_LONG).show() }
                        }
                    },
                )
            }
        }
        row {
            SettingsActionRow(
                title = stringResource(R.string.about_check_updates_title),
                showProgress = ytdlpChecking,
                enabled = !ytdlpChecking,
                onClick = { updateManager.checkUpdate(ComponentUpdateManager.ID_YTDLP, settings.updatePreference) },
            )
        }
    }

    Spacer(Modifier.height(SettingsTokens.SectionGapBeforeLabel))

    SettingsSectionLabel(stringResource(R.string.settings_label_custom_builds))

    SettingsGroupCard {
        row {
            SettingsToggleRow(
                title = stringResource(R.string.pref_developer_custom_runtimes),
                summary = stringResource(R.string.desc_developer_custom_runtimes),
                checked = settings.customRuntimesEnabled,
                highlighted = highlightedSettingId == SettingsRegistry.ID_CUSTOM_RUNTIMES,
                onCheckedChange = { enabled ->
                    scope.launch {
                        repository.setCustomRuntimesEnabled(enabled)
                        if (!enabled && runtimeManager.isCustomActive()) {
                            runtimeManager.activateStock()
                        }
                    }
                },
            )
        }
        if (settings.customRuntimesEnabled) {
            row {
                Text(
                    text = stringResource(R.string.custom_builds_trust_warning),
                    style = SettingsTokens.RowSummaryStyle.copy(color = SettingsTokens.StatusWarning),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(
                            start = SettingsTokens.RowStartPadding,
                            end = SettingsTokens.RowEndPadding,
                            top = SettingsTokens.RowVerticalPadding,
                            bottom = SettingsTokens.RowVerticalPadding,
                        ),
                )
            }
            runtimeState.snapshot.runtimes.forEach { runtime ->
                row {
                    val isActive = runtimeManager.isCustomActive() &&
                        runtimeState.snapshot.activeId == runtime.id
                    val owner = CustomRuntimeSource.ownerOf(runtime.repo) ?: runtime.repo
                    val chipText = when {
                        isActive -> stringResource(R.string.status_active)
                        runtime.verifiedAt > 0L -> stringResource(R.string.ytdlp_build_verified)
                        else -> stringResource(R.string.comp_status_ready)
                    }
                    val chipKind = when {
                        isActive -> SettingsStatusChipKind.Info
                        runtime.verifiedAt > 0L -> SettingsStatusChipKind.Ok
                        else -> SettingsStatusChipKind.Neutral
                    }
                    SettingsHighlightableRowBox(
                        highlighted = highlightedSettingId == SettingsRegistry.ID_CUSTOM_RUNTIMES && isActive,
                        onClick = { activeActionRuntime = runtime },
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(SettingsTokens.RowChildGap),
                        ) {
                            Column(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                Text(
                                    text = runtime.repo,
                                    style = SettingsTokens.RowTitleStyle,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                val ver = runtime.version.ifBlank { runtime.tag }
                                if (ver.isNotBlank()) {
                                    Text(
                                        text = ver,
                                        style = SettingsTokens.MonoValueStyle,
                                    )
                                }
                                Text(
                                    text = stringResource(R.string.runtime_owner_label, owner) +
                                        " \u00B7 SHA-256: ${runtime.sha256}",
                                    style = SettingsTokens.MonoValueStyle,
                                )
                            }
                            SettingsStatusChip(text = chipText, kind = chipKind)
                        }
                    }
                }
            }
            row {
                SettingsActionRow(
                    title = stringResource(R.string.runtime_add),
                    summary = if (runtimeState.working) {
                        runtimeState.message.ifBlank { stringResource(R.string.runtime_busy) }
                    } else {
                        stringResource(R.string.runtime_custom_warning)
                    },
                    enabled = !runtimeState.working,
                    highlighted = highlightedSettingId == SettingsRegistry.ID_CUSTOM_RUNTIMES,
                    onClick = {
                        runtimeRepoInput = ""
                        runtimeExpectedSha256Input = ""
                        runtimeDialogError = ""
                        showAddRuntimeDialog = true
                    },
                )
            }
        }
    }

    activeActionRuntime?.let { runtimeTarget ->
        val owner = CustomRuntimeSource.ownerOf(runtimeTarget.repo) ?: runtimeTarget.repo
        val isActive = runtimeManager.isCustomActive() && runtimeState.snapshot.activeId == runtimeTarget.id
        AlertDialog(
            onDismissRequest = { activeActionRuntime = null },
            shape = RoundedCornerShape(SettingsTokens.GroupCardCornerRadius),
            containerColor = SettingsTokens.GroupCardSurface,
            title = {
                Text(
                    text = runtimeTarget.repo,
                    style = SettingsTokens.SubPageTitleStyle.copy(fontSize = 18.sp),
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = stringResource(R.string.runtime_owner_label, owner),
                        style = SettingsTokens.MonoValueStyle,
                    )
                    Text(
                        text = stringResource(
                            R.string.runtime_version,
                            runtimeTarget.version.ifBlank { runtimeTarget.tag },
                        ),
                        style = SettingsTokens.MonoValueStyle,
                    )
                    Text(
                        text = "SHA-256: ${runtimeTarget.sha256}",
                        style = SettingsTokens.MonoValueStyle,
                    )
                }
            },
            confirmButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (!isActive) {
                        TextButton(
                            enabled = !runtimeState.working,
                            onClick = {
                                activeActionRuntime = null
                                pendingRuntimeConfirmation = RuntimeConfirmation.Activate(
                                    id = runtimeTarget.id,
                                    repo = runtimeTarget.repo,
                                    owner = owner,
                                    label = "${runtimeTarget.repo} ${runtimeTarget.tag}",
                                    sha256 = runtimeTarget.sha256,
                                )
                            },
                        ) {
                            Text(
                                text = stringResource(R.string.runtime_use),
                                style = SettingsTokens.RowTitleStyle.copy(
                                    fontSize = 15.sp,
                                    color = SettingsTokens.Purple,
                                ),
                            )
                        }
                    }
                    TextButton(
                        enabled = !runtimeState.working,
                        onClick = {
                            activeActionRuntime = null
                            updatingRuntime = runtimeTarget
                            runtimeExpectedSha256Input = ""
                            runtimeDialogError = ""
                        },
                    ) {
                        Text(
                            text = stringResource(R.string.runtime_update),
                            style = SettingsTokens.RowTitleStyle.copy(
                                fontSize = 15.sp,
                                color = SettingsTokens.Purple,
                            ),
                        )
                    }
                    if (!isActive) {
                        TextButton(
                            enabled = !runtimeState.working,
                            onClick = {
                                activeActionRuntime = null
                                scope.launch {
                                    runtimeManager.remove(runtimeTarget.id)
                                        .onFailure { Toast.makeText(context, it.message, Toast.LENGTH_LONG).show() }
                                }
                            },
                        ) {
                            Text(
                                text = stringResource(R.string.runtime_remove),
                                style = SettingsTokens.RowTitleStyle.copy(
                                    fontSize = 15.sp,
                                    color = SettingsTokens.StatusError,
                                ),
                            )
                        }
                    }
                }
            },
            dismissButton = {
                TextButton(onClick = { activeActionRuntime = null }) {
                    Text(
                        text = stringResource(R.string.fallback_cancel),
                        style = SettingsTokens.RowSummaryStyle,
                    )
                }
            },
        )
    }

    if (showAddRuntimeDialog) {
        val repoRequiredMessage = stringResource(R.string.runtime_repo_required)
        val shaRequiredMessage = stringResource(R.string.runtime_sha256_required)
        val parsedOwner = CustomRuntimeSource.ownerOf(runtimeRepoInput)
        AlertDialog(
            onDismissRequest = { if (!runtimeState.working) showAddRuntimeDialog = false },
            shape = RoundedCornerShape(SettingsTokens.GroupCardCornerRadius),
            containerColor = SettingsTokens.GroupCardSurface,
            title = {
                Text(
                    text = stringResource(R.string.runtime_add_title),
                    style = SettingsTokens.SubPageTitleStyle.copy(fontSize = 19.sp),
                )
            },
            text = {
                Column {
                    Text(
                        text = stringResource(R.string.runtime_add_desc),
                        style = SettingsTokens.RowSummaryStyle,
                    )
                    Spacer(Modifier.height(12.dp))
                    OutlinedTextField(
                        value = runtimeRepoInput,
                        onValueChange = {
                            runtimeRepoInput = it
                            runtimeDialogError = ""
                        },
                        singleLine = true,
                        enabled = !runtimeState.working,
                        label = { Text(stringResource(R.string.runtime_repo_hint), style = SettingsTokens.RowSummaryStyle) },
                        textStyle = SettingsTokens.MonoValueStyle.copy(color = SettingsTokens.TitleColor),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (parsedOwner != null) {
                        Text(
                            text = stringResource(R.string.runtime_owner_label, parsedOwner),
                            style = SettingsTokens.MonoValueStyle.copy(color = SettingsTokens.Purple),
                            modifier = Modifier.padding(top = 6.dp),
                        )
                    }
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = runtimeExpectedSha256Input,
                        onValueChange = {
                            runtimeExpectedSha256Input = it
                            runtimeDialogError = ""
                        },
                        singleLine = true,
                        enabled = !runtimeState.working,
                        label = { Text(stringResource(R.string.runtime_expected_sha256_hint), style = SettingsTokens.RowSummaryStyle) },
                        textStyle = SettingsTokens.MonoValueStyle.copy(color = SettingsTokens.TitleColor),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (runtimeDialogError.isNotBlank()) {
                        Text(
                            text = runtimeDialogError,
                            style = SettingsTokens.RowSummaryStyle.copy(color = SettingsTokens.StatusError),
                            modifier = Modifier.padding(top = 8.dp),
                        )
                    }
                    if (runtimeState.working) {
                        Text(
                            text = runtimeState.message.ifBlank { stringResource(R.string.runtime_busy) },
                            style = SettingsTokens.MonoValueStyle.copy(color = SettingsTokens.Purple),
                            modifier = Modifier.padding(top = 8.dp),
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val normalizedRepo = CustomRuntimeSource.normalizeRepo(runtimeRepoInput)
                        if (normalizedRepo == null) {
                            runtimeDialogError = repoRequiredMessage
                            return@TextButton
                        }
                        val normalizedSha = CustomRuntimeSource.normalizeSha256(runtimeExpectedSha256Input)
                        if (normalizedSha == null) {
                            runtimeDialogError = shaRequiredMessage
                            return@TextButton
                        }
                        val owner = CustomRuntimeSource.ownerOf(normalizedRepo) ?: normalizedRepo
                        showAddRuntimeDialog = false
                        pendingRuntimeConfirmation = RuntimeConfirmation.Install(
                            repo = normalizedRepo,
                            owner = owner,
                            expectedSha256 = normalizedSha,
                        )
                    },
                    enabled = !runtimeState.working,
                ) {
                    Text(
                        text = stringResource(R.string.runtime_install),
                        style = SettingsTokens.RowTitleStyle.copy(
                            fontSize = 15.sp,
                            color = SettingsTokens.Purple,
                        ),
                    )
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { showAddRuntimeDialog = false },
                    enabled = !runtimeState.working,
                ) {
                    Text(
                        text = stringResource(R.string.fallback_cancel),
                        style = SettingsTokens.RowSummaryStyle,
                    )
                }
            },
        )
    }

    updatingRuntime?.let { runtimeTarget ->
        val shaRequiredMessage = stringResource(R.string.runtime_sha256_required)
        val owner = CustomRuntimeSource.ownerOf(runtimeTarget.repo) ?: runtimeTarget.repo
        AlertDialog(
            onDismissRequest = { if (!runtimeState.working) updatingRuntime = null },
            shape = RoundedCornerShape(SettingsTokens.GroupCardCornerRadius),
            containerColor = SettingsTokens.GroupCardSurface,
            title = {
                Text(
                    text = stringResource(R.string.runtime_update_title),
                    style = SettingsTokens.SubPageTitleStyle.copy(fontSize = 19.sp),
                )
            },
            text = {
                Column {
                    Text(
                        text = stringResource(R.string.runtime_owner_label, owner),
                        style = SettingsTokens.MonoValueStyle.copy(color = SettingsTokens.Purple),
                    )
                    Text(
                        text = runtimeTarget.repo,
                        style = SettingsTokens.MonoValueStyle,
                        modifier = Modifier.padding(top = 2.dp),
                    )
                    Spacer(Modifier.height(10.dp))
                    OutlinedTextField(
                        value = runtimeExpectedSha256Input,
                        onValueChange = {
                            runtimeExpectedSha256Input = it
                            runtimeDialogError = ""
                        },
                        singleLine = true,
                        enabled = !runtimeState.working,
                        label = { Text(stringResource(R.string.runtime_expected_sha256_hint), style = SettingsTokens.RowSummaryStyle) },
                        textStyle = SettingsTokens.MonoValueStyle.copy(color = SettingsTokens.TitleColor),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (runtimeDialogError.isNotBlank()) {
                        Text(
                            text = runtimeDialogError,
                            style = SettingsTokens.RowSummaryStyle.copy(color = SettingsTokens.StatusError),
                            modifier = Modifier.padding(top = 8.dp),
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val normalizedSha = CustomRuntimeSource.normalizeSha256(runtimeExpectedSha256Input)
                        if (normalizedSha == null) {
                            runtimeDialogError = shaRequiredMessage
                            return@TextButton
                        }
                        updatingRuntime = null
                        pendingRuntimeConfirmation = RuntimeConfirmation.Update(
                            id = runtimeTarget.id,
                            repo = runtimeTarget.repo,
                            owner = owner,
                            expectedSha256 = normalizedSha,
                        )
                    },
                    enabled = !runtimeState.working,
                ) {
                    Text(
                        text = stringResource(R.string.runtime_update),
                        style = SettingsTokens.RowTitleStyle.copy(
                            fontSize = 15.sp,
                            color = SettingsTokens.Purple,
                        ),
                    )
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { updatingRuntime = null },
                    enabled = !runtimeState.working,
                ) {
                    Text(
                        text = stringResource(R.string.fallback_cancel),
                        style = SettingsTokens.RowSummaryStyle,
                    )
                }
            },
        )
    }

    pendingRuntimeConfirmation?.let { confirmation ->
        AlertDialog(
            onDismissRequest = { if (!runtimeState.working) pendingRuntimeConfirmation = null },
            shape = RoundedCornerShape(SettingsTokens.GroupCardCornerRadius),
            containerColor = SettingsTokens.GroupCardSurface,
            title = {
                Text(
                    text = stringResource(R.string.runtime_untrusted_title),
                    style = SettingsTokens.SubPageTitleStyle.copy(fontSize = 19.sp),
                )
            },
            text = {
                Column {
                    Text(
                        text = stringResource(R.string.runtime_untrusted_warning),
                        style = SettingsTokens.RowSummaryStyle,
                    )
                    Spacer(Modifier.height(8.dp))
                    val confirmationOwner = when (confirmation) {
                        is RuntimeConfirmation.Activate -> confirmation.owner
                        is RuntimeConfirmation.Install -> confirmation.owner
                        is RuntimeConfirmation.Update -> confirmation.owner
                    }
                    Text(
                        text = stringResource(R.string.runtime_owner_label, confirmationOwner),
                        style = SettingsTokens.MonoValueStyle.copy(color = SettingsTokens.StatusWarning),
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = when (confirmation) {
                            is RuntimeConfirmation.Activate -> "${confirmation.label}\nSHA-256: ${confirmation.sha256}"
                            is RuntimeConfirmation.Install -> "${confirmation.repo}\nSHA-256: ${confirmation.expectedSha256}"
                            is RuntimeConfirmation.Update -> "${confirmation.repo}\nSHA-256: ${confirmation.expectedSha256}"
                        },
                        style = SettingsTokens.MonoValueStyle.copy(color = SettingsTokens.StatusWarning),
                    )
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val action = confirmation
                        pendingRuntimeConfirmation = null
                        scope.launch {
                            val result = when (action) {
                                is RuntimeConfirmation.Activate -> runtimeManager.activateCustom(action.id)
                                    .map { "Custom runtime activated." }
                                is RuntimeConfirmation.Install -> runtimeManager.install(action.repo, action.expectedSha256)
                                is RuntimeConfirmation.Update -> runtimeManager.update(action.id, action.expectedSha256)
                            }
                            result.onSuccess { message ->
                                if (action is RuntimeConfirmation.Install) {
                                    runtimeRepoInput = ""
                                    runtimeExpectedSha256Input = ""
                                } else if (action is RuntimeConfirmation.Update) {
                                    runtimeExpectedSha256Input = ""
                                }
                                Toast.makeText(context, message, Toast.LENGTH_LONG).show()
                            }.onFailure { error ->
                                val message = error.message ?: installFailedMessageFallback(context)
                                if (action is RuntimeConfirmation.Install) {
                                    runtimeDialogError = message
                                    showAddRuntimeDialog = true
                                } else {
                                    Toast.makeText(context, message, Toast.LENGTH_LONG).show()
                                }
                            }
                        }
                    },
                    enabled = !runtimeState.working,
                ) {
                    Text(
                        text = stringResource(R.string.settings_action_continue),
                        style = SettingsTokens.RowTitleStyle.copy(
                            fontSize = 15.sp,
                            color = SettingsTokens.StatusWarning,
                        ),
                    )
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { pendingRuntimeConfirmation = null },
                    enabled = !runtimeState.working,
                ) {
                    Text(
                        text = stringResource(R.string.fallback_cancel),
                        style = SettingsTokens.RowSummaryStyle,
                    )
                }
            },
        )
    }
}

@Composable
internal fun SettingsBrowserFallbackSection(
    geckoReady: Boolean,
    uBlockActive: Boolean,
    uBlockInstalledVersion: String?,
    uBlockComponent: ComponentStatus? = null,
    mediaDetectorActive: Boolean,
    mediaDetectorBundled: Boolean,
    scope: CoroutineScope,
    highlightedSettingId: String?,
) {
    val context = LocalContext.current
    var showClearDialog by remember { mutableStateOf(false) }
    var isClearingSession by remember { mutableStateOf(false) }
    var sessionClearedCheck by remember { mutableStateOf(false) }
    var clearSessionMessage by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(sessionClearedCheck) {
        if (sessionClearedCheck) {
            delay(2_000L)
            sessionClearedCheck = false
        }
    }

    SettingsSectionLabel(stringResource(R.string.settings_label_runtime_subsystems))

    SettingsGroupCard {
        row {
            val engineState = BrowserSubsystemStatus.engine(geckoReady)
            val shortVer = remember { BrowserSubsystemStatus.shortGeckoVersion(BuildConfig.GECKOVIEW_VERSION) }
            BrowserComponentStatusRow(
                title = stringResource(R.string.pref_browser_engine),
                summary = "GeckoView $shortVer \u00B7 arm64-v8a",
                isSummaryMono = true,
                chipText = browserSubsystemChipLabel(engineState),
                chipKind = browserSubsystemChipKind(engineState),
                highlighted = highlightedSettingId == SettingsRegistry.ID_BROWSER_ENGINE,
            )
        }
        row {
            val adState = BrowserSubsystemStatus.adBlocker(uBlockActive, uBlockInstalledVersion, uBlockComponent)
            val versionSuffix = uBlockInstalledVersion
                ?.takeIf { it.isNotBlank() && !it.equals("Unknown", ignoreCase = true) }
                ?.let { ComponentStatusPresentation.versionLabel(it) }
            val adError = uBlockComponent?.error?.takeIf { it.isNotBlank() }
            val adSummary = when {
                adState == BrowserSubsystemState.FAILED ->
                    adError ?: stringResource(R.string.browser_ublock_unavailable)
                adState == BrowserSubsystemState.UPDATE_AVAILABLE && uBlockComponent?.latestVersion != null -> {
                    val installed = versionSuffix?.let { "uBlock Origin $it" } ?: "uBlock Origin"
                    val latest = ComponentStatusPresentation.versionLabel(uBlockComponent.latestVersion)
                    "$installed \u00B7 ${stringResource(R.string.comp_status_update_available)}: $latest"
                }
                versionSuffix != null -> "uBlock Origin $versionSuffix"
                else -> stringResource(R.string.desc_ad_blocking)
            }
            BrowserComponentStatusRow(
                title = stringResource(R.string.pref_ad_blocking),
                summary = adSummary,
                isErrorSummary = adState == BrowserSubsystemState.FAILED,
                chipText = browserSubsystemChipLabel(adState),
                chipKind = browserSubsystemChipKind(adState),
                highlighted = highlightedSettingId == SettingsRegistry.ID_AD_BLOCKING,
            )
        }
        row {
            val detectorState = BrowserSubsystemStatus.mediaDetection(mediaDetectorActive, mediaDetectorBundled)
            BrowserComponentStatusRow(
                title = stringResource(R.string.pref_media_detection),
                summary = stringResource(R.string.desc_media_detection),
                chipText = browserSubsystemChipLabel(detectorState),
                chipKind = browserSubsystemChipKind(detectorState),
                highlighted = highlightedSettingId == SettingsRegistry.ID_MEDIA_DETECTION,
            )
        }
    }

    Spacer(Modifier.height(SettingsTokens.SectionGapBeforeLabel))

    SettingsSectionLabel(stringResource(R.string.settings_label_session))

    SettingsGroupCard {
        row {
            SettingsHighlightableRowBox(
                highlighted = highlightedSettingId == SettingsRegistry.ID_BROWSER_SESSION,
                enabled = !isClearingSession,
                onClick = { showClearDialog = true },
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(SettingsTokens.RowChildGap),
                ) {
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Text(
                            text = if (isClearingSession) {
                                stringResource(R.string.btn_clearing)
                            } else {
                                stringResource(R.string.btn_clear_session)
                            },
                            style = SettingsTokens.RowTitleStyle.copy(
                                color = if (isClearingSession) SettingsTokens.SummaryColor else SettingsTokens.Purple,
                            ),
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = clearSessionMessage ?: stringResource(R.string.desc_browser_session_default),
                            style = SettingsTokens.RowSummaryStyle,
                        )
                    }
                    when {
                        isClearingSession -> androidx.compose.material3.CircularProgressIndicator(
                            modifier = Modifier.size(SettingsTokens.ChevronSize),
                            strokeWidth = 2.dp,
                            color = SettingsTokens.Purple,
                        )
                        sessionClearedCheck -> Icon(
                            painter = painterResource(R.drawable.ic_check),
                            contentDescription = null,
                            tint = SettingsTokens.StatusOk,
                            modifier = Modifier.size(SettingsTokens.ChevronSize),
                        )
                    }
                }
            }
        }
    }

    if (showClearDialog) {
        AlertDialog(
            onDismissRequest = { showClearDialog = false },
            shape = RoundedCornerShape(SettingsTokens.GroupCardCornerRadius),
            containerColor = SettingsTokens.GroupCardSurface,
            title = {
                Text(
                    text = stringResource(R.string.dialog_clear_browser_title),
                    style = SettingsTokens.SubPageTitleStyle.copy(fontSize = 19.sp),
                )
            },
            text = {
                Text(
                    text = stringResource(R.string.dialog_clear_browser_desc),
                    style = SettingsTokens.RowSummaryStyle.copy(fontSize = 14.sp),
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showClearDialog = false
                        isClearingSession = true
                        sessionClearedCheck = false
                        scope.launch {
                            val success = GeckoRuntimeManager.getInstance(context).clearBrowserSession()
                            isClearingSession = false
                            if (success) {
                                sessionClearedCheck = true
                                clearSessionMessage = null
                            } else {
                                clearSessionMessage = context.resources.getString(R.string.msg_session_clear_failed)
                            }
                        }
                    },
                ) {
                    Text(
                        text = stringResource(R.string.btn_clear),
                        style = SettingsTokens.RowTitleStyle.copy(
                            fontSize = 15.sp,
                            color = SettingsTokens.Purple,
                        ),
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { showClearDialog = false }) {
                    Text(
                        text = stringResource(R.string.fallback_cancel),
                        style = SettingsTokens.RowSummaryStyle,
                    )
                }
            },
        )
    }
}

@Composable
private fun BrowserComponentStatusRow(
    title: String,
    summary: String,
    isSummaryMono: Boolean = false,
    isErrorSummary: Boolean = false,
    chipText: String,
    chipKind: SettingsStatusChipKind,
    highlighted: Boolean,
) {
    SettingsHighlightableRowBox(highlighted = highlighted) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(SettingsTokens.RowChildGap),
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = title,
                    style = SettingsTokens.RowTitleStyle,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = summary,
                    style = when {
                        isErrorSummary -> SettingsTokens.RowSummaryStyle.copy(color = SettingsTokens.StatusError)
                        isSummaryMono -> SettingsTokens.MonoValueStyle
                        else -> SettingsTokens.RowSummaryStyle
                    },
                )
            }
            SettingsStatusChip(text = chipText, kind = chipKind)
        }
    }
}

@Composable
private fun browserSubsystemChipLabel(state: BrowserSubsystemState): String = when (state) {
    BrowserSubsystemState.BUNDLED -> stringResource(R.string.status_bundled)
    BrowserSubsystemState.ACTIVE -> stringResource(R.string.status_active)
    BrowserSubsystemState.READY -> stringResource(R.string.comp_status_ready)
    BrowserSubsystemState.UPDATING -> stringResource(R.string.status_updating_ellipsis)
    BrowserSubsystemState.UPDATE_AVAILABLE -> stringResource(R.string.comp_status_update_short)
    BrowserSubsystemState.FAILED -> stringResource(R.string.comp_status_failed)
}

private fun browserSubsystemChipKind(state: BrowserSubsystemState): SettingsStatusChipKind = when (state) {
    BrowserSubsystemState.BUNDLED -> SettingsStatusChipKind.Neutral
    BrowserSubsystemState.ACTIVE,
    BrowserSubsystemState.READY -> SettingsStatusChipKind.Ok
    BrowserSubsystemState.UPDATING -> SettingsStatusChipKind.Info
    BrowserSubsystemState.UPDATE_AVAILABLE -> SettingsStatusChipKind.Warning
    BrowserSubsystemState.FAILED -> SettingsStatusChipKind.Error
}

private fun installFailedMessageFallback(context: Context): String =
    context.getString(R.string.runtime_install_failed)
