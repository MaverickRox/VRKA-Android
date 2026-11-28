package com.mvrk.vrka

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

@Composable
internal fun SettingsLiveAlertsCard(
    settings: AppSettings,
    repository: SettingsRepository,
    scope: CoroutineScope,
    highlighted: Boolean,
) {
    val context = LocalContext.current
    val supportsLiveAlerts = DownloadNotifications.supportsLiveAlerts()
    val canPromote = remember(supportsLiveAlerts) {
        DownloadNotifications.canPostPromotedNotifications(context)
    }

    HighlightableSettingCard(highlighted = highlighted) {
        VrkaSettingRow(
            title = stringResource(R.string.pref_live_alerts),
            subtitle = when {
                !supportsLiveAlerts -> stringResource(R.string.desc_live_alerts_unavailable)
                !settings.android16LiveAlertsEnabled -> stringResource(R.string.desc_live_alerts_disabled)
                canPromote -> stringResource(R.string.desc_live_alerts_enabled_granted)
                else -> stringResource(R.string.desc_live_alerts_enabled_permission_needed)
            },
        ) {
            VrkaSwitch(
                checked = supportsLiveAlerts && settings.android16LiveAlertsEnabled,
                enabled = supportsLiveAlerts,
                onCheckedChange = { enabled ->
                    if (supportsLiveAlerts) {
                        scope.launch { repository.setAndroid16LiveAlertsEnabled(enabled) }
                    }
                },
            )
        }
        if (supportsLiveAlerts && settings.android16LiveAlertsEnabled) {
            Spacer(Modifier.height(8.dp))
            VrkaOutlinedButton(
                text = stringResource(R.string.btn_live_alert_os_settings),
                onClick = {
                    runCatching {
                        context.startActivity(DownloadNotifications.openPromotionSettingsIntent(context))
                    }
                },
                height = 34.dp,
            )
        }
        Text(
            text = stringResource(R.string.desc_live_alerts_helper),
            style = MaterialTheme.typography.bodySmall.copy(fontFamily = VrkaMonoFamily),
            color = VrkaTokens.TextTertiary,
            modifier = Modifier.padding(top = 6.dp, bottom = 4.dp),
        )
    }
}
