package com.mvrk.vrka

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.mvrk.vrka.settings.SettingsRegistry
import com.mvrk.vrka.settings.SettingsTokens
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * Round 3 Part C: one clear choice between the Android 16 Live alert and the classic progress
 * notification, plus the Android permission for Live alerts when that style is selected.
 */
@Composable
internal fun SettingsLiveAlertsSection(
    settings: AppSettings,
    repository: SettingsRepository,
    scope: CoroutineScope,
    highlightedSettingId: String?,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val supportsLiveAlerts = DownloadNotifications.supportsLiveAlerts()
    var canPromote by remember(supportsLiveAlerts) {
        mutableStateOf(DownloadNotifications.canPostPromotedNotifications(context))
    }

    DisposableEffect(lifecycleOwner, supportsLiveAlerts, context) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                canPromote = DownloadNotifications.canPostPromotedNotifications(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val storedStyle = settings.downloadAlertStyle
    val effectiveStyle = DownloadNotifications.effectiveAlertStyle(
        style = storedStyle,
        systemAllowsPromotion = canPromote,
    )
    val liveSelected = effectiveStyle == DownloadAlertStyle.LIVE
    val liveCardEnabled = supportsLiveAlerts

    Column(modifier = Modifier.fillMaxWidth()) {
        SettingsSectionLabel(stringResource(R.string.settings_label_download_alerts))
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            SettingsSelectableOptionCard(
                title = stringResource(R.string.alert_style_live_title),
                description = stringResource(R.string.alert_style_live_desc),
                selected = liveSelected,
                enabled = liveCardEnabled,
                unavailableNote = if (liveCardEnabled) null else stringResource(R.string.alert_style_unavailable_here),
                onClick = {
                    if (liveCardEnabled && storedStyle != DownloadAlertStyle.LIVE) {
                        scope.launch { repository.setDownloadAlertStyle(DownloadAlertStyle.LIVE) }
                    }
                },
            )
            SettingsSelectableOptionCard(
                title = stringResource(R.string.alert_style_classic_title),
                description = stringResource(R.string.alert_style_classic_desc),
                selected = !liveSelected,
                onClick = {
                    if (storedStyle != DownloadAlertStyle.CLASSIC) {
                        scope.launch { repository.setDownloadAlertStyle(DownloadAlertStyle.CLASSIC) }
                    }
                },
            )
        }

        if (liveSelected) {
            Spacer(Modifier.height(SettingsTokens.SectionGapBeforeLabel))
            SettingsSectionLabel(stringResource(R.string.settings_label_android_permission))
            if (!canPromote) {
                Text(
                    text = stringResource(R.string.live_alert_blocked_warning),
                    style = SettingsTokens.RowSummaryStyle.copy(color = SettingsTokens.StatusWarning),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 8.dp),
                )
            }
            SettingsGroupCard {
                row {
                    SettingsInfoRow(
                        title = stringResource(R.string.live_alert_permission_title),
                        summary = stringResource(R.string.live_alert_permission_summary),
                        highlighted = highlightedSettingId == SettingsRegistry.ID_LIVE_ALERT_OS_SETTINGS,
                        trailing = {
                            SettingsStatusChip(
                                text = if (canPromote) {
                                    stringResource(R.string.live_alert_permission_allowed)
                                } else {
                                    stringResource(R.string.live_alert_permission_blocked)
                                },
                                kind = if (canPromote) {
                                    SettingsStatusChipKind.Ok
                                } else {
                                    SettingsStatusChipKind.Error
                                },
                            )
                        },
                    )
                }
                row {
                    SettingsActionRow(
                        title = stringResource(R.string.btn_open_live_alert_settings),
                        leadingIconRes = R.drawable.ic_external_link,
                        trailingIconRes = R.drawable.ic_chevron_right,
                        onClick = {
                            runCatching {
                                context.startActivity(DownloadNotifications.openPromotionSettingsIntent(context))
                            }
                        },
                    )
                }
            }
        }
    }
}
