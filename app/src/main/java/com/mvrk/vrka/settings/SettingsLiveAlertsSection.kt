package com.mvrk.vrka

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.mvrk.vrka.settings.SettingsRegistry
import com.mvrk.vrka.settings.SettingsTokens
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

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
    var showPanelStyleDialog by remember { mutableStateOf(false) }

    DisposableEffect(lifecycleOwner, supportsLiveAlerts, context) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                canPromote = DownloadNotifications.canPostPromotedNotifications(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val panelStyleLabel = when (settings.notificationPanelStyle) {
        NotificationPanelStyle.CLASSIC -> stringResource(R.string.notification_panel_style_classic)
        NotificationPanelStyle.LIVE_ALERT_CARD -> stringResource(R.string.notification_panel_style_live_card)
    }

    SettingsSectionLabel(stringResource(R.string.settings_label_notifications))

    SettingsGroupCard {
        row {
            val summaryText = when {
                !supportsLiveAlerts -> stringResource(R.string.desc_live_alerts_unavailable)
                !settings.android16LiveAlertsEnabled -> stringResource(R.string.desc_live_alerts_disabled)
                canPromote -> stringResource(R.string.desc_live_alerts_enabled_granted)
                else -> stringResource(R.string.desc_live_alerts_enabled_permission_needed)
            }
            SettingsToggleRow(
                title = stringResource(R.string.pref_live_alerts),
                summary = summaryText,
                checked = supportsLiveAlerts && settings.android16LiveAlertsEnabled,
                enabled = supportsLiveAlerts,
                highlighted = highlightedSettingId == SettingsRegistry.ID_ANDROID16_LIVE_ALERTS,
                onCheckedChange = { enabled ->
                    if (supportsLiveAlerts) {
                        scope.launch { repository.setAndroid16LiveAlertsEnabled(enabled) }
                    }
                },
            )
        }
        row {
            SettingsChoiceRow(
                title = stringResource(R.string.pref_notification_panel_style),
                summary = stringResource(R.string.desc_notification_panel_style),
                currentValue = panelStyleLabel,
                enabled = supportsLiveAlerts && settings.android16LiveAlertsEnabled,
                highlighted = highlightedSettingId == SettingsRegistry.ID_NOTIFICATION_PANEL_STYLE,
                onClick = { showPanelStyleDialog = true },
            )
        }
        row {
            if (supportsLiveAlerts) {
                SettingsActionRow(
                    title = stringResource(R.string.btn_live_alert_os_settings),
                    summary = stringResource(R.string.summary_live_alert_os_settings),
                    trailingText = if (canPromote) {
                        stringResource(R.string.status_active)
                    } else {
                        stringResource(R.string.settings_status_off)
                    },
                    highlighted = highlightedSettingId == SettingsRegistry.ID_LIVE_ALERT_OS_SETTINGS,
                    onClick = {
                        runCatching {
                            context.startActivity(DownloadNotifications.openPromotionSettingsIntent(context))
                        }
                    },
                )
            } else {
                SettingsInfoRow(
                    title = stringResource(R.string.btn_live_alert_os_settings),
                    summary = stringResource(R.string.desc_live_alerts_unavailable),
                    statusDotColor = SettingsTokens.StatusIdle,
                    highlighted = highlightedSettingId == SettingsRegistry.ID_LIVE_ALERT_OS_SETTINGS,
                )
            }
        }
    }

    if (showPanelStyleDialog) {
        SettingsChoiceSheet(
            title = stringResource(R.string.pref_notification_panel_style),
            options = listOf(
                SettingsRadioOption(
                    NotificationPanelStyle.CLASSIC,
                    stringResource(R.string.notification_panel_style_classic),
                ),
                SettingsRadioOption(
                    NotificationPanelStyle.LIVE_ALERT_CARD,
                    stringResource(R.string.notification_panel_style_live_card),
                ),
            ),
            selectedValue = settings.notificationPanelStyle,
            onSelect = { style -> scope.launch { repository.setNotificationPanelStyle(style) } },
            onDismiss = { showPanelStyleDialog = false },
        )
    }
}
