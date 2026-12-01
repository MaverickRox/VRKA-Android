package com.mvrk.vrka

import android.Manifest
import android.app.Activity
import android.app.NotificationManager
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat

internal enum class AlertReadinessState {
    /** App notifications, channels, and (on SDK >= 36) Live alerts are ready. */
    OK,

    /** App notifications are off on SDK >= 33 and runtime dialog can still be shown. */
    N0,

    /** App notifications are off and Android blocks prompting again (open Settings). */
    N1,

    /** SDK >= 36: notifications are on, but Android blocks Live alerts (promotion). */
    L1,

    /** Required notification channel ("Live alerts" or "Downloads") has IMPORTANCE_NONE. */
    C1,
}

internal enum class AlertReadinessAction {
    NONE,
    REQUEST_PERMISSION,
    OPEN_APP_NOTIFICATION_SETTINGS,
    OPEN_LIVE_ALERT_SETTINGS,
    OPEN_CHANNEL_SETTINGS,
}

internal data class AlertReadiness(
    val state: AlertReadinessState,
    val action: AlertReadinessAction,
)

internal data class LiveAlertSelectionUiState(
    val liveCardEnabled: Boolean,
    val liveSelected: Boolean,
    val classicSelected: Boolean,
    val effectiveStyle: DownloadAlertStyle,
    val showStatusCard: Boolean,
    val showUsingClassicNote: Boolean,
)

internal fun resolveLiveAlertSelectionUiState(
    sdk: Int,
    storedStyle: DownloadAlertStyle,
    readiness: AlertReadiness,
): LiveAlertSelectionUiState {
    val supportsLiveAlerts = sdk >= Build.VERSION_CODES.BAKLAVA
    val liveSelected = supportsLiveAlerts && storedStyle == DownloadAlertStyle.LIVE
    val effectiveStyle = DownloadAlertStylePolicy.effective(
        style = storedStyle,
        sdkInt = sdk,
        systemAllowsPromotion = supportsLiveAlerts && readiness.state == AlertReadinessState.OK,
    )
    return LiveAlertSelectionUiState(
        liveCardEnabled = supportsLiveAlerts,
        liveSelected = liveSelected,
        classicSelected = !liveSelected,
        effectiveStyle = effectiveStyle,
        showStatusCard = readiness.state != AlertReadinessState.OK || supportsLiveAlerts,
        showUsingClassicNote = liveSelected && readiness.state != AlertReadinessState.OK,
    )
}

/**
 * Resolves system notification and Live Alert readiness into one deterministic state + fix action.
 */
internal fun resolveAlertReadiness(
    sdk: Int,
    notificationsEnabled: Boolean,
    permissionAsked: Boolean,
    canShowRationale: Boolean,
    promotedAllowed: Boolean,
    channelBlocked: Boolean,
): AlertReadiness {
    if (!notificationsEnabled) {
        return if (sdk >= Build.VERSION_CODES.TIRAMISU && (!permissionAsked || canShowRationale)) {
            AlertReadiness(AlertReadinessState.N0, AlertReadinessAction.REQUEST_PERMISSION)
        } else {
            AlertReadiness(AlertReadinessState.N1, AlertReadinessAction.OPEN_APP_NOTIFICATION_SETTINGS)
        }
    }
    if (sdk >= Build.VERSION_CODES.BAKLAVA && !promotedAllowed) {
        return AlertReadiness(AlertReadinessState.L1, AlertReadinessAction.OPEN_LIVE_ALERT_SETTINGS)
    }
    if (channelBlocked) {
        return AlertReadiness(AlertReadinessState.C1, AlertReadinessAction.OPEN_CHANNEL_SETTINGS)
    }
    return AlertReadiness(AlertReadinessState.OK, AlertReadinessAction.NONE)
}

internal object NotificationPermissionPolicy {
    fun shouldAskAutomaticallyOnDownload(
        sdkInt: Int,
        notificationsGranted: Boolean,
        permissionAsked: Boolean,
    ): Boolean =
        sdkInt >= Build.VERSION_CODES.TIRAMISU &&
            !notificationsGranted &&
            !permissionAsked
}

/** Minimal platform abstraction so readiness evaluation is directly testable on the JVM. */
internal interface NotificationReadinessSource {
    val sdkInt: Int
    fun areNotificationsEnabled(): Boolean
    fun canShowRequestPermissionRationale(): Boolean
    fun canPostPromotedNotifications(): Boolean
    fun blockedChannelId(preference: DownloadAlertStyle): String?
}

internal fun NotificationReadinessSource.evaluateReadiness(
    permissionAsked: Boolean,
    preference: DownloadAlertStyle = DownloadAlertStylePolicy.freshInstallDefault(sdkInt),
): AlertReadiness = resolveAlertReadiness(
    sdk = sdkInt,
    notificationsEnabled = areNotificationsEnabled(),
    permissionAsked = permissionAsked,
    canShowRationale = canShowRequestPermissionRationale(),
    promotedAllowed = canPostPromotedNotifications(),
    channelBlocked = blockedChannelId(preference) != null,
)

internal class AndroidNotificationReadinessSource(
    private val context: Context,
    override val sdkInt: Int = Build.VERSION.SDK_INT,
) : NotificationReadinessSource {
    private val notificationManager: NotificationManager?
        get() = context.getSystemService(NotificationManager::class.java)

    override fun areNotificationsEnabled(): Boolean {
        if (sdkInt >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS,
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            return false
        }
        return runCatching { NotificationManagerCompat.from(context).areNotificationsEnabled() }
            .getOrDefault(true)
    }

    override fun canShowRequestPermissionRationale(): Boolean {
        if (sdkInt < Build.VERSION_CODES.TIRAMISU) return false
        val activity = context.findHostActivity() ?: return false
        return runCatching {
            ActivityCompat.shouldShowRequestPermissionRationale(
                activity,
                Manifest.permission.POST_NOTIFICATIONS,
            )
        }.getOrDefault(false)
    }

    override fun canPostPromotedNotifications(): Boolean =
        DownloadNotifications.canPostPromotedNotifications(context, sdkInt)

    override fun blockedChannelId(preference: DownloadAlertStyle): String? {
        val manager = notificationManager ?: return null
        val orderedIds = buildList {
            if (preference == DownloadAlertStyle.LIVE && sdkInt >= Build.VERSION_CODES.BAKLAVA) {
                add(DownloadNotifications.LIVE_ALERT_CHANNEL_ID)
            }
            add(DownloadNotifications.CHANNEL_ID)
            if (preference != DownloadAlertStyle.LIVE && sdkInt >= Build.VERSION_CODES.BAKLAVA) {
                add(DownloadNotifications.LIVE_ALERT_CHANNEL_ID)
            }
        }
        val missingAny = orderedIds.any { id ->
            runCatching { manager.getNotificationChannel(id) == null }.getOrDefault(false)
        }
        if (missingAny) {
            DownloadNotifications.ensureChannel(context)
        }
        return orderedIds.firstOrNull { id ->
            runCatching {
                manager.getNotificationChannel(id)?.importance == NotificationManager.IMPORTANCE_NONE
            }.getOrDefault(false)
        }
    }

    private tailrec fun Context.findHostActivity(): Activity? = when (this) {
        is Activity -> this
        is ContextWrapper -> baseContext.findHostActivity()
        else -> null
    }
}
