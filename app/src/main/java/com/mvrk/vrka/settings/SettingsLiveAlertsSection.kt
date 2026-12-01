package com.mvrk.vrka

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.mvrk.vrka.settings.SettingsRegistry
import com.mvrk.vrka.settings.SettingsTokens
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * Download alert style selector (Live Alert vs Classic) paired with a live Android readiness
 * status card that checks notification permission, Live Alert promotion, and channel state.
 */
@Composable
internal fun SettingsLiveAlertsSection(
    settings: AppSettings,
    repository: SettingsRepository,
    scope: CoroutineScope,
    highlightedSettingId: String?,
    onShowMessage: (String) -> Unit = {},
    readinessSource: NotificationReadinessSource? = null,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val source = remember(context, readinessSource) {
        readinessSource ?: AndroidNotificationReadinessSource(context)
    }
    val supportsLiveAlerts = source.sdkInt >= Build.VERSION_CODES.BAKLAVA
    val storedStyle = settings.downloadAlertStyle

    var readiness by remember(source, settings.notificationPermissionAsked, storedStyle) {
        mutableStateOf(
            source.evaluateReadiness(
                permissionAsked = settings.notificationPermissionAsked,
                preference = storedStyle,
            ),
        )
    }
    var blockedChannelId by remember(source, settings.notificationPermissionAsked, storedStyle) {
        mutableStateOf(source.blockedChannelId(storedStyle))
    }
    var inlineMessage by remember { mutableStateOf<String?>(null) }

    fun refreshReadiness(askedOverride: Boolean = settings.notificationPermissionAsked) {
        readiness = source.evaluateReadiness(
            permissionAsked = askedOverride,
            preference = storedStyle,
        )
        blockedChannelId = source.blockedChannelId(storedStyle)
        if (readiness.state == AlertReadinessState.OK) {
            inlineMessage = null
        }
    }

    LaunchedEffect(source, settings.notificationPermissionAsked, storedStyle) {
        refreshReadiness()
    }

    DisposableEffect(lifecycleOwner, source, settings.notificationPermissionAsked, storedStyle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                refreshReadiness()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { _ ->
        scope.launch {
            repository.setNotificationPermissionAsked(true)
        }
        refreshReadiness(askedOverride = true)
    }

    val explainNotifications = stringResource(R.string.alert_explain_enable_notifications)
    val explainLive = stringResource(R.string.alert_explain_enable_live_alerts)
    val explainChannel = stringResource(R.string.alert_explain_enable_channel)

    fun triggerFix(showExplanation: Boolean) {
        when (readiness.action) {
            AlertReadinessAction.REQUEST_PERMISSION -> {
                inlineMessage = null
                scope.launch { repository.setNotificationPermissionAsked(true) }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    permissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                } else {
                    DownloadNotifications.openSettingsSafely(
                        context,
                        DownloadNotifications.openAppNotificationSettingsIntent(context),
                    )
                }
            }
            AlertReadinessAction.OPEN_APP_NOTIFICATION_SETTINGS -> {
                if (showExplanation) {
                    inlineMessage = explainNotifications
                    onShowMessage(explainNotifications)
                }
                DownloadNotifications.openSettingsSafely(
                    context,
                    DownloadNotifications.openAppNotificationSettingsIntent(context),
                )
            }
            AlertReadinessAction.OPEN_LIVE_ALERT_SETTINGS -> {
                if (showExplanation) {
                    inlineMessage = explainLive
                    onShowMessage(explainLive)
                }
                DownloadNotifications.openSettingsSafely(
                    context,
                    DownloadNotifications.openPromotionSettingsIntent(context),
                    DownloadNotifications.openAppNotificationSettingsIntent(context),
                )
            }
            AlertReadinessAction.OPEN_CHANNEL_SETTINGS -> {
                if (showExplanation) {
                    inlineMessage = explainChannel
                    onShowMessage(explainChannel)
                }
                val targetChannel = blockedChannelId ?: DownloadNotifications.CHANNEL_ID
                DownloadNotifications.openSettingsSafely(
                    context,
                    DownloadNotifications.openChannelSettingsIntent(context, targetChannel),
                )
            }
            AlertReadinessAction.NONE -> {
                inlineMessage = null
            }
        }
    }

    val uiState = resolveLiveAlertSelectionUiState(
        sdk = source.sdkInt,
        storedStyle = storedStyle,
        readiness = readiness,
    )
    val liveSelected = uiState.liveSelected
    val classicSelected = uiState.classicSelected
    val liveCardEnabled = uiState.liveCardEnabled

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
                    if (liveCardEnabled) {
                        if (storedStyle != DownloadAlertStyle.LIVE) {
                            scope.launch { repository.setDownloadAlertStyle(DownloadAlertStyle.LIVE) }
                        }
                        if (readiness.state != AlertReadinessState.OK) {
                            triggerFix(showExplanation = readiness.state != AlertReadinessState.N0)
                        } else {
                            inlineMessage = null
                        }
                    }
                },
            )
            SettingsSelectableOptionCard(
                title = stringResource(R.string.alert_style_classic_title),
                description = stringResource(R.string.alert_style_classic_desc),
                selected = classicSelected,
                onClick = {
                    inlineMessage = null
                    if (storedStyle != DownloadAlertStyle.CLASSIC) {
                        scope.launch { repository.setDownloadAlertStyle(DownloadAlertStyle.CLASSIC) }
                    }
                },
            )
        }

        if (uiState.showStatusCard) {
            Spacer(Modifier.height(SettingsTokens.SectionGapBeforeLabel))
            SettingsSectionLabel(stringResource(R.string.settings_label_android_permission))

            SettingsGroupCard {
                row {
                    SettingsHighlightableRowBox(
                        highlighted = highlightedSettingId == SettingsRegistry.ID_LIVE_ALERT_OS_SETTINGS,
                    ) {
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            val isOk = readiness.state == AlertReadinessState.OK
                            SettingsStatusChip(
                                text = stringResource(
                                    if (isOk) {
                                        R.string.comp_status_ready
                                    } else {
                                        R.string.notification_status_action_needed
                                    },
                                ),
                                kind = if (isOk) SettingsStatusChipKind.Ok else SettingsStatusChipKind.Warning,
                            )

                            val sentenceRes = when (readiness.state) {
                                AlertReadinessState.N0 -> R.string.alert_status_notifications_off_never_asked
                                AlertReadinessState.N1 -> R.string.alert_status_notifications_blocked
                                AlertReadinessState.L1 -> R.string.alert_status_live_blocked
                                AlertReadinessState.C1 -> R.string.alert_status_channel_blocked
                                AlertReadinessState.OK -> R.string.alert_status_live_ready
                            }
                            Text(
                                text = stringResource(sentenceRes),
                                style = SettingsTokens.RowTitleStyle,
                            )

                            if (uiState.showUsingClassicNote) {
                                Text(
                                    text = stringResource(R.string.alert_status_using_classic_fallback),
                                    style = SettingsTokens.RowSummaryStyle,
                                )
                            }

                            val extraExplanation = inlineMessage
                            if (!extraExplanation.isNullOrBlank() && !isOk) {
                                Text(
                                    text = extraExplanation,
                                    style = SettingsTokens.RowSummaryStyle.copy(color = SettingsTokens.Purple),
                                )
                            }

                            if (!isOk) {
                                val buttonRes = when (readiness.state) {
                                    AlertReadinessState.N0 -> R.string.btn_allow_notifications
                                    AlertReadinessState.N1 -> R.string.btn_open_notification_settings
                                    AlertReadinessState.L1 -> R.string.btn_open_live_alert_settings
                                    AlertReadinessState.C1 -> R.string.btn_open_channel_settings
                                    AlertReadinessState.OK -> R.string.btn_open_live_alert_settings
                                }
                                Button(
                                    onClick = { triggerFix(showExplanation = false) },
                                    shape = CircleShape,
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = SettingsTokens.PurplePrimary,
                                        contentColor = MaterialTheme.colorScheme.onPrimary,
                                    ),
                                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .defaultMinSize(minHeight = 40.dp),
                                ) {
                                    Text(
                                        text = stringResource(buttonRes),
                                        style = SettingsTokens.RowTitleStyle.copy(color = MaterialTheme.colorScheme.onPrimary),
                                        textAlign = TextAlign.Center,
                                        maxLines = 3,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                    }
                }

                if (readiness.state == AlertReadinessState.OK && supportsLiveAlerts) {
                    row {
                        SettingsActionRow(
                            title = stringResource(R.string.btn_open_live_alert_settings),
                            leadingIconRes = R.drawable.ic_external_link,
                            trailingIconRes = R.drawable.ic_chevron_right,
                            onClick = {
                                DownloadNotifications.openSettingsSafely(
                                    context,
                                    DownloadNotifications.openPromotionSettingsIntent(context),
                                    DownloadNotifications.openAppNotificationSettingsIntent(context),
                                )
                            },
                        )
                    }
                }
            }
        }
    }
}
