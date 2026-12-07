package com.mvrk.vrka

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.provider.Settings
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat

/**
 * Throttles active download notification refreshes to at most once per [minIntervalMs] and only
 * when either the active job set/state changes or at least one job's integer percentage advances.
 */
internal class NotificationUpdateThrottle(
    private val minIntervalMs: Long = DEFAULT_INTERVAL_MS,
) {
    private var lastPostedAtMs: Long = Long.MIN_VALUE
    private var lastSignature: List<JobSignature> = emptyList()

    fun shouldPost(
        jobs: List<DownloadJob>,
        nowMs: Long,
        force: Boolean = false,
    ): Boolean {
        val current = jobs.map {
            JobSignature(
                id = it.id,
                state = it.state,
                percent = determinateProgressPercent(it),
                resumingOrRefreshing = isResumingState(it) || isRefreshingLinkState(it),
                playlistIndex = it.playlistItemIndex,
                postProcessStage = postProcessStageKey(it),
            )
        }
        val stateOrJobsChanged =
            lastSignature.size != current.size ||
                lastSignature.zip(current).any { (prev, next) ->
                    prev.id != next.id ||
                        prev.state != next.state ||
                        prev.resumingOrRefreshing != next.resumingOrRefreshing ||
                        prev.playlistIndex != next.playlistIndex ||
                        prev.postProcessStage != next.postProcessStage
                }
        val percentChanged = current != lastSignature
        val elapsedOk = lastPostedAtMs == Long.MIN_VALUE || (nowMs - lastPostedAtMs) >= minIntervalMs
        val allow = force || stateOrJobsChanged || (elapsedOk && percentChanged)
        if (allow) {
            lastSignature = current
            lastPostedAtMs = nowMs
        }
        return allow
    }

    fun reset() {
        lastPostedAtMs = Long.MIN_VALUE
        lastSignature = emptyList()
    }

    private data class JobSignature(
        val id: String,
        val state: JobState,
        val percent: Int?,
        val resumingOrRefreshing: Boolean,
        val playlistIndex: Int?,
        val postProcessStage: String,
    )

    companion object {
        const val DEFAULT_INTERVAL_MS = 1_000L

        internal fun postProcessStageKey(job: DownloadJob): String {
            if (job.state != JobState.POSTPROCESSING) return ""
            val d = job.detail.lowercase()
            return when {
                d.contains("saving to downloads") || d.contains("publishing") -> "saving"
                d.contains("validating") -> "validating"
                d.contains("converting") -> "converting"
                d.contains("processing") -> "processing"
                else -> "merging"
            }
        }

        internal fun isResumingState(job: DownloadJob): Boolean =
            job.detail.contains("resuming", ignoreCase = true) ||
                (job.state == JobState.DOWNLOADING &&
                    (job.downloadedBytes ?: 0L) > 0L &&
                    normalizeDownloadSpeedText(job.speed).isBlank() &&
                    (job.etaSeconds == null || job.etaSeconds < 0L) &&
                    determinateProgressPercent(job) != null)

        internal fun isRefreshingLinkState(job: DownloadJob): Boolean =
            job.detail.contains("refreshing link", ignoreCase = true)
    }
}

internal data class DownloadNotificationPlan(
    val foregroundId: Int,
    val foregroundNotification: Notification,
    val classicNotifications: Map<Int, Notification>,
    val activeIds: Set<Int>,
)

/**
 * Single source of truth for download notification content. Both the foreground service and
 * the user-initiated transfer worker render the same notification IDs and content, so a
 * handoff after the six-hour FGS window does not produce duplicate notifications.
 *
 * In the default Classic mode on Android 16+, per-job classic notifications live in
 * `vrka_downloads` (not promoted) while a single queue-wide Live Alert lives in its own
 * `vrka_live_alerts` channel (`IMPORTANCE_LOW`, promoted) for the status-bar pill and Live card.
 */
internal object DownloadNotifications {
    const val CHANNEL_ID = "vrka_downloads"
    const val LIVE_ALERT_CHANNEL_ID = "vrka_live_alerts"

    /**
     * Completed downloads use their own channel and a tag-derived identity outside the
     * active-transfer ID range. Both notification owners (foreground service and transfer job)
     * delete only ids from [notificationIdFor], so this record survives their idle cleanup.
     */
    const val COMPLETION_CHANNEL_ID = "vrka_downloads_complete"
    // Outside the active-transfer range (4200..69735) and the reserved foreground ids, so no
    // cleanup path can address these records by accident.
    const val COMPLETION_NOTIFICATION_ID = 100_100
    const val PAUSED_NOTIFICATION_ID = 100_200
    internal const val MIDDLE_DOT_SEPARATOR = " \u00B7 "
    private const val COMPLETION_TAG_PREFIX = "completed:"
    private const val PAUSED_TAG_PREFIX = "paused:"
    private const val MAX_SHORT_TEXT_LEN = 7
    private val transparentTrackerBitmap: Bitmap by lazy {
        Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
    }

    internal fun completionTagFor(jobId: String): String = COMPLETION_TAG_PREFIX + jobId

    internal fun pausedTagFor(jobId: String): String = PAUSED_TAG_PREFIX + jobId

    fun ensureChannel(rawContext: Context) {
        val context = LocaleHelper.localizedContext(rawContext)
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            CHANNEL_ID,
            context.getString(R.string.notification_channel_active_downloads),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = context.getString(R.string.notification_channel_active_downloads_description)
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA) {
            val liveChannel = NotificationChannel(
                LIVE_ALERT_CHANNEL_ID,
                context.getString(R.string.notification_channel_live_alerts),
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = context.getString(R.string.notification_channel_live_alerts_description)
                setShowBadge(false)
            }
            manager.createNotificationChannel(liveChannel)
        }
        val completionChannel = NotificationChannel(
            COMPLETION_CHANNEL_ID,
            context.getString(R.string.notification_channel_completed_downloads),
            NotificationManager.IMPORTANCE_DEFAULT,
        ).apply {
            description = context.getString(
                R.string.notification_channel_completed_downloads_description,
            )
            setShowBadge(true)
        }
        manager.createNotificationChannel(completionChannel)
    }

    /**
     * Posts the post-transfer record for a job that already reached [JobState.DONE]. The job
     * state is the guard: a retry, a cancellation, or a failure can never post this.
     */
    fun notifyCompleted(rawContext: Context, job: DownloadJob) {
        val context = LocaleHelper.localizedContext(rawContext)
        val allowed = job.state == JobState.DONE &&
            job.outputUris.isNotEmpty() &&
            canPostNotifications(context)
        Log.d(
            "VRKA",
            "completion notification id=${job.id.take(8)} state=${job.state} " +
                "outputs=${job.outputUris.size} allowed=$allowed",
        )
        if (!allowed) {
            // The completed record stays in History; only the platform alert is skipped.
            return
        }
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        ensureChannel(context)
        runCatching {
            manager.notify(
                completionTagFor(job.id),
                COMPLETION_NOTIFICATION_ID,
                buildCompleted(context, job),
            )
        }.onFailure { error ->
            Log.w("VRKA", "Completion notification could not be posted: ${error::class.java.simpleName}")
        }
    }

    private fun canPostNotifications(context: Context): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS,
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            return false
        }
        return NotificationManagerCompat.from(context).areNotificationsEnabled()
    }

    fun buildCompleted(rawContext: Context, job: DownloadJob): Notification {
        val context = LocaleHelper.localizedContext(rawContext)
        val title = sanitizeTitle(job.title, context.getString(R.string.notification_default_title))
        val text = completionText(context, job)
        val fileIntent = completionOpenIntent(context, job)
        val builder = NotificationCompat.Builder(context, COMPLETION_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setColor(ContextCompat.getColor(context, R.color.vrka_purple))
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            // The platform drops a notification whose timestamp predates the enqueue (seen as
            // "Ignored enqueue for old ... notification"), and a UIDT handoff can post this
            // minutes after the job finished. The alert time is therefore the posting time.
            .setWhen(System.currentTimeMillis())
            .setShowWhen(true)
            .setAutoCancel(true)
            // A finished transfer is a dismissible record, not an ongoing operation.
            .setOngoing(false)
            .setOnlyAlertOnce(false)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setContentIntent(
                fileIntent?.let { viewFilePendingIntent(context, job, it) } ?: openQueueIntent(context),
            )
        if (fileIntent != null) {
            builder.addAction(
                R.drawable.ic_download,
                context.getString(R.string.btn_open),
                viewFilePendingIntent(context, job, fileIntent),
            )
        }
        return builder.build()
    }

    internal fun completionText(rawContext: Context, job: DownloadJob): String {
        val context = LocaleHelper.localizedContext(rawContext)
        val locale = LocaleHelper.activeLocale(context)
        val size = job.actualFinalFileBytes?.takeIf { it > 0L }?.let { formatDownloadBytes(it, locale) }
        return when {
            size == null -> context.getString(R.string.notification_download_completed)
            job.outputUris.size > 1 -> context.getString(
                R.string.notification_download_completed_files,
                job.outputUris.size,
                size,
            )
            else -> context.getString(R.string.notification_download_completed, size)
        }
    }

    /**
     * A content URI plus the provider's MIME type. Raw filesystem paths are never used: the
     * published document is the only thing a viewer can open.
     */
    internal fun completionViewIntent(context: Context, job: DownloadJob): Intent? {
        val uriText = job.outputUris.firstOrNull() ?: return null
        val uri = runCatching { Uri.parse(uriText) }.getOrNull() ?: return null
        if (uri.scheme != ContentResolver.SCHEME_CONTENT) return null
        val resolver = context.contentResolver
        val mime = runCatching { resolver.getType(uri) }.getOrNull()
            ?: OutputPublisher.guessMimeType(resolver.queryDisplayName(uri, uriText))
        return Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, mime)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    /** The viewer intent, but only when some installed activity can actually handle it. */
    internal fun completionOpenIntent(context: Context, job: DownloadJob): Intent? =
        completionViewIntent(context, job)
            ?.takeIf { it.resolveActivity(context.packageManager) != null }

    private fun ContentResolver.queryDisplayName(uri: Uri, fallback: String): String =
        runCatching {
            query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst() && !cursor.isNull(0)) cursor.getString(0) else null
            }
        }.getOrNull() ?: fallback

    private fun viewFilePendingIntent(
        context: Context,
        job: DownloadJob,
        intent: Intent,
    ): PendingIntent = PendingIntent.getActivity(
        context,
        job.id.hashCode(),
        intent,
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    fun supportsLiveAlerts(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA

    fun canPostPromotedNotifications(context: Context, sdkInt: Int = Build.VERSION.SDK_INT): Boolean {
        // The explicit parameter lets the planner and tests ask "what would SDK 36 do"; the real
        // device level is always checked too, so lint sees the API guard.
        if (sdkInt < Build.VERSION_CODES.BAKLAVA) return false
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.BAKLAVA) return false
        return runCatching {
            context.getSystemService(NotificationManager::class.java)?.canPostPromotedNotifications() ?: false
        }.getOrDefault(false)
    }

    fun openAppDetailsSettingsIntent(context: Context): Intent =
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
            .setData(Uri.fromParts("package", context.packageName, null))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    fun openAppNotificationSettingsIntent(context: Context): Intent {
        val appSettings = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
            .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (appSettings.resolveActivity(context.packageManager) != null) {
            return appSettings
        }
        val details = openAppDetailsSettingsIntent(context)
        return if (details.resolveActivity(context.packageManager) != null) details else appSettings
    }

    fun openChannelSettingsIntent(context: Context, channelId: String): Intent {
        val manager = context.getSystemService(NotificationManager::class.java)
        if (runCatching { manager?.getNotificationChannel(channelId) == null }.getOrDefault(false)) {
            ensureChannel(context)
        }
        val channelSettings = Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
            .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
            .putExtra(Settings.EXTRA_CHANNEL_ID, channelId)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (channelSettings.resolveActivity(context.packageManager) != null) {
            return channelSettings
        }
        return openAppNotificationSettingsIntent(context)
    }

    fun openPromotionSettingsIntent(context: Context): Intent {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA) {
            val manager = context.getSystemService(NotificationManager::class.java)
            if (runCatching { manager?.getNotificationChannel(LIVE_ALERT_CHANNEL_ID) == null }.getOrDefault(false)) {
                ensureChannel(context)
            }
            val promoIntent = Intent(Settings.ACTION_APP_NOTIFICATION_PROMOTION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (promoIntent.resolveActivity(context.packageManager) != null) {
                return promoIntent
            }
        }
        return openAppNotificationSettingsIntent(context)
    }

    internal fun openSettingsSafely(context: Context, primary: Intent, fallback: Intent? = null) {
        val candidates = listOfNotNull(
            primary,
            fallback,
            openAppNotificationSettingsIntent(context),
            openAppDetailsSettingsIntent(context),
        )
        for (candidate in candidates) {
            val started = runCatching {
                context.startActivity(candidate)
                true
            }.getOrDefault(false)
            if (started) return
        }
    }

    internal fun openSettingsForReadiness(
        context: Context,
        readiness: AlertReadiness,
        preference: DownloadAlertStyle,
        source: NotificationReadinessSource = AndroidNotificationReadinessSource(context),
    ) {
        when (readiness.action) {
            AlertReadinessAction.OPEN_APP_NOTIFICATION_SETTINGS ->
                openSettingsSafely(context, openAppNotificationSettingsIntent(context))
            AlertReadinessAction.OPEN_LIVE_ALERT_SETTINGS ->
                openSettingsSafely(
                    context,
                    openPromotionSettingsIntent(context),
                    openAppNotificationSettingsIntent(context),
                )
            AlertReadinessAction.OPEN_CHANNEL_SETTINGS -> {
                val channelId = source.blockedChannelId(preference) ?: CHANNEL_ID
                openSettingsSafely(context, openChannelSettingsIntent(context, channelId))
            }
            AlertReadinessAction.REQUEST_PERMISSION,
            AlertReadinessAction.NONE -> Unit
        }
    }

    internal fun effectiveAlertStyle(
        style: DownloadAlertStyle,
        sdkInt: Int = Build.VERSION.SDK_INT,
        systemAllowsPromotion: Boolean = true,
    ): DownloadAlertStyle = DownloadAlertStylePolicy.effective(style, sdkInt, systemAllowsPromotion)

    /**
     * Round 3 Part B3 contract: exactly one notification per running download.
     *
     * LIVE posts a single promoted notification for the whole queue (`Live alerts` channel) and no
     * per-job classic notifications at all. CLASSIC posts one classic notification per job in the
     * `Downloads` channel. Paused jobs keep the same single notification for the same job.
     */
    internal fun planNotifications(
        context: Context,
        jobs: List<DownloadJob>,
        style: DownloadAlertStyle,
        sdkInt: Int = Build.VERSION.SDK_INT,
        systemAllowsPromotion: Boolean = canPostPromotedNotifications(context, sdkInt),
    ): DownloadNotificationPlan {
        val visible = jobs.filter { it.state != JobState.DONE && it.state != JobState.CANCELLED }
        val effective = effectiveAlertStyle(style, sdkInt, systemAllowsPromotion)
        if (effective == DownloadAlertStyle.CLASSIC) {
            if (visible.isEmpty()) {
                return DownloadNotificationPlan(
                    foregroundId = PENDING_NOTIFICATION_ID,
                    foregroundNotification = buildClassic(context, null),
                    classicNotifications = emptyMap(),
                    activeIds = setOf(PENDING_NOTIFICATION_ID),
                )
            }
            val perJob = visible.associate { notificationIdFor(it.id) to classicNotificationFor(context, it) }
            val primary = visible.first()
            return DownloadNotificationPlan(
                foregroundId = notificationIdFor(primary.id),
                foregroundNotification = perJob.getValue(notificationIdFor(primary.id)),
                classicNotifications = perJob.filterKeys { it != notificationIdFor(primary.id) },
                activeIds = perJob.keys,
            )
        }
        val promoted = if (visible.size > 1) {
            @Suppress("NewApi")
            buildQueueSummary(context, visible)
        } else {
            build(context, visible.firstOrNull(), liveAlertsEnabled = true)
        }
        return DownloadNotificationPlan(
            foregroundId = PENDING_NOTIFICATION_ID,
            foregroundNotification = promoted,
            classicNotifications = emptyMap(),
            activeIds = setOf(PENDING_NOTIFICATION_ID),
        )
    }

    /** Paused jobs keep the exact same notification identity as running ones. */
    private fun classicNotificationFor(context: Context, job: DownloadJob): Notification =
        if (job.state == JobState.PAUSED) buildPaused(context, job) else buildClassic(context, job)


    internal fun queueAggregatePercent(jobs: List<DownloadJob>): Int? {
        val exactTotals = jobs.mapNotNull { job ->
            val dl = job.downloadedBytes
            val total = job.reportedTotalBytes
            if (dl != null && total != null && total > 0L) dl.coerceAtLeast(0L) to total else null
        }
        if (exactTotals.size == jobs.size && exactTotals.isNotEmpty()) {
            val dlSum = exactTotals.sumOf { it.first }
            val totalSum = exactTotals.sumOf { it.second }.coerceAtLeast(1L)
            return ((dlSum * 100L) / totalSum).toInt().coerceIn(0, 100)
        }
        val percentages = jobs.mapNotNull(::determinateProgressPercent)
        if (percentages.isEmpty()) return null
        return (percentages.sum() / percentages.size).coerceIn(0, 100)
    }

    internal fun sanitizeTitle(raw: String, fallback: String): String {
        val clean = raw.replace(Regex("[\\r\\n]+"), " ")
            .replace(Regex("\\s{2,}"), " ")
            .trim()
        if (clean.isBlank()) return fallback
        return if (clean.equals("playlist", ignoreCase = true)) "Playlist" else clean
    }

    internal fun formatNotificationTitle(context: Context, job: DownloadJob): String {
        val cleanJobTitle = sanitizeTitle(job.title, "")
        val itemIndex = job.playlistItemIndex
        val itemCount = job.playlistItemCount
        if (itemIndex != null && itemCount != null && itemIndex > 0 && itemCount > 0) {
            val playlistLabel = job.request.playlistTitle.trim()
                .takeIf { it.isNotBlank() && !it.equals("playlist", ignoreCase = true) }
                ?: context.getString(R.string.notification_playlist_title)
            return context.getString(
                R.string.notification_playlist_progress_title,
                playlistLabel,
                itemIndex,
                itemCount,
            )
        }
        if (job.request.isPlaylist) {
            return cleanJobTitle.takeUnless { it.equals("Playlist", ignoreCase = true) }
                ?: context.getString(R.string.notification_playlist_title)
        }
        return cleanJobTitle.ifBlank { context.getString(R.string.active_download_title) }
    }

    internal fun liveStatusWord(context: Context, job: DownloadJob): String = when (job.state) {
        JobState.DOWNLOADING -> when {
            NotificationUpdateThrottle.isRefreshingLinkState(job) ->
                context.getString(R.string.status_refreshing_link)
            NotificationUpdateThrottle.isResumingState(job) ->
                context.getString(R.string.status_resuming)
            else -> ""
        }
        JobState.POSTPROCESSING -> when {
            job.detail.contains("Validating", ignoreCase = true) ->
                context.getString(R.string.status_validating)
            job.detail.contains("Saving to Downloads", ignoreCase = true) ||
                job.detail.contains("Publishing", ignoreCase = true) ->
                context.getString(R.string.status_saving_to_downloads)
            job.detail.contains("Converting", ignoreCase = true) ->
                context.getString(R.string.status_converting)
            job.detail.contains("Processing", ignoreCase = true) ->
                context.getString(R.string.status_processing)
            job.request.trimStart.isNotBlank() || job.request.trimEnd.isNotBlank() ->
                context.getString(R.string.status_trimming)
            job.request.mode == MediaMode.AUDIO ->
                context.getString(R.string.status_processing)
            else -> context.getString(R.string.status_merging)
        }
        JobState.PAUSED -> context.getString(R.string.status_paused)
        JobState.WAITING_FOR_USER, JobState.BROWSER_FALLBACK ->
            context.getString(R.string.status_waiting)
        JobState.PREPARING -> when {
            NotificationUpdateThrottle.isRefreshingLinkState(job) ->
                context.getString(R.string.status_refreshing_link)
            NotificationUpdateThrottle.isResumingState(job) ->
                context.getString(R.string.status_resuming)
            else -> context.getString(R.string.status_preparing)
        }
        JobState.QUEUED -> when {
            NotificationUpdateThrottle.isRefreshingLinkState(job) ->
                context.getString(R.string.status_refreshing_link)
            NotificationUpdateThrottle.isResumingState(job) ->
                context.getString(R.string.status_resuming)
            else -> context.getString(R.string.status_queued)
        }
        JobState.DONE -> context.getString(R.string.status_complete)
        JobState.FAILED -> context.getString(R.string.status_failed)
        JobState.CANCELLED -> context.getString(R.string.status_cancelled)
    }

    internal fun buildLiveContentText(context: Context, job: DownloadJob?): String {
        if (job == null) {
            return context.getString(R.string.notification_preparing_download)
        }
        if (job.state == JobState.DOWNLOADING) {
            val speedText = normalizeDownloadSpeedText(job.speed)
            val etaValue = job.etaSeconds?.takeIf { it >= 0L }
            val percent = determinateProgressPercent(job.state, job.progress)
            if (speedText.isBlank() && etaValue == null) {
                if (NotificationUpdateThrottle.isRefreshingLinkState(job)) {
                    return context.getString(R.string.status_refreshing_link)
                }
                if (NotificationUpdateThrottle.isResumingState(job) || percent != null) {
                    return context.getString(R.string.status_resuming)
                }
                return requestSummary(context, job.request).replace(" • ", MIDDLE_DOT_SEPARATOR)
            }
            val parts = buildList {
                percent?.let { add("${it}%") }
                speedText.takeIf(String::isNotBlank)?.let(::add)
                etaValue?.let { add(formatEtaCompact(context, it)) }
            }
            if (parts.isNotEmpty()) {
                return parts.joinToString(MIDDLE_DOT_SEPARATOR)
            }
            return requestSummary(context, job.request).replace(" • ", MIDDLE_DOT_SEPARATOR)
        }

        val statusWord = liveStatusWord(context, job)
        val parts = buildList {
            if (statusWord.isNotBlank()) add(statusWord)
            when (job.state) {
                JobState.PAUSED -> {
                    val pct = pausedProgressPercent(job)
                    if (pct > 0) {
                        add("${pct}%")
                    }
                    downloadSizeLabel(context, job)?.takeIf(String::isNotBlank)?.let(::add)
                }
                JobState.POSTPROCESSING -> {
                    determinateProgressPercent(job)?.let { pct ->
                        add("${pct}%")
                        savingProgressBytesLabel(context, job)?.takeIf(String::isNotBlank)?.let(::add)
                    }
                }
                JobState.PREPARING, JobState.QUEUED -> {
                    if (!NotificationUpdateThrottle.isResumingState(job) &&
                        !NotificationUpdateThrottle.isRefreshingLinkState(job)
                    ) {
                        add(requestSummary(context, job.request).replace(" • ", MIDDLE_DOT_SEPARATOR))
                    }
                }
                else -> Unit
            }
        }
        return parts.joinToString(MIDDLE_DOT_SEPARATOR)
    }

    internal fun shortAlertText(context: Context, job: DownloadJob?): String = when {
        job == null -> context.getString(R.string.live_alert_short_prep)
        job.state == JobState.DOWNLOADING -> {
            determinateProgressPercent(job)?.let { "${it}%" }
                ?: context.getString(R.string.live_alert_short_prep)
        }
        job.state == JobState.PAUSED -> {
            val pct = pausedProgressPercent(job)
            if (pct > 0) {
                "${pct}%"
            } else {
                context.getString(R.string.live_alert_short_paused)
            }
        }
        job.state == JobState.POSTPROCESSING -> {
            determinateProgressPercent(job)?.let { "${it}%" }
                ?: context.getString(R.string.live_alert_short_saving)
        }
        job.state == JobState.BROWSER_FALLBACK -> context.getString(R.string.live_alert_short_web)
        job.state == JobState.WAITING_FOR_USER -> context.getString(R.string.live_alert_short_wait)
        else -> context.getString(R.string.live_alert_short_prep)
    }.take(MAX_SHORT_TEXT_LEN)

    fun buildClassic(
        context: Context,
        job: DownloadJob?,
    ): Notification {
        val openIntent = openQueueIntent(context)
        val title = job?.let { formatNotificationTitle(context, it) }
            ?: context.getString(R.string.app_name)
        val status = job?.let { classicStatusWord(context, it) }
            ?: context.getString(R.string.status_preparing)
        val summary = classicSummaryLine(context, job)
        return buildLegacyProgressNotification(context, job, title, status, summary, openIntent)
    }

    /**
     * Round 3 Part B5: the classic notification keeps the short status word in the header
     * (subText) and never repeats it inside the progress line.
     */
    internal fun classicStatusWord(context: Context, job: DownloadJob): String = when {
        NotificationUpdateThrottle.isRefreshingLinkState(job) ->
            context.getString(R.string.status_refreshing_link)
        NotificationUpdateThrottle.isResumingState(job) ->
            context.getString(R.string.status_resuming)
        job.state == JobState.DOWNLOADING -> context.getString(R.string.status_downloading)
        job.state == JobState.PAUSED -> context.getString(R.string.status_paused)
        else -> jobStatusLabel(context, job)
    }

    /**
     * Progress line for the classic notification: "42% · 6.81 MiB/s · 9:48 left" while running and
     * "92% · Downloaded 191.7 MiB / ~208.3 MiB" while paused.
     */
    internal fun classicSummaryLine(context: Context, job: DownloadJob?): String {
        if (job == null) return context.getString(R.string.notification_preparing_download)
        if (NotificationUpdateThrottle.isRefreshingLinkState(job)) {
            return context.getString(R.string.status_refreshing_link)
        }
        if (job.state == JobState.PAUSED) {
            val pct = pausedProgressPercent(job)
            val pausedParts = buildList {
                if (pct > 0) {
                    add("${pct}%")
                }
                downloadSizeLabel(context, job)?.takeIf(String::isNotBlank)?.let(::add)
            }
            return pausedParts.joinToString(MIDDLE_DOT_SEPARATOR)
                .ifBlank { context.getString(R.string.status_paused) }
        }
        val speedText = normalizeDownloadSpeedText(job.speed)
        val etaVal = job.etaSeconds?.takeIf { it >= 0L }
        val percent = determinateProgressPercent(job)
        if (job.state == JobState.POSTPROCESSING) {
            val postParts = buildList {
                percent?.let { add("$it%") }
                savingProgressBytesLabel(context, job)?.takeIf(String::isNotBlank)?.let(::add)
            }
            return postParts.joinToString(MIDDLE_DOT_SEPARATOR).ifBlank {
                classicStatusWord(context, job)
            }
        }
        if (speedText.isBlank() && etaVal == null &&
            NotificationUpdateThrottle.isResumingState(job)
        ) {
            return context.getString(R.string.status_resuming)
        }
        val parts = buildList {
            percent?.let { add("$it%") }
            speedText.takeIf(String::isNotBlank)?.let(::add)
            etaVal?.let { add(formatEtaCompact(context, it)) }
        }
        return parts.joinToString(MIDDLE_DOT_SEPARATOR).ifBlank {
            requestSummary(context, job.request).replace(" • ", MIDDLE_DOT_SEPARATOR)
        }
    }

    internal fun buildClassicSummaryText(
        context: Context,
        job: DownloadJob?,
        status: String,
    ): String {
        if (job == null) return context.getString(R.string.notification_preparing_download)
        return classicSummaryLine(context, job).ifBlank { status }
    }

    fun build(
        rawContext: Context,
        job: DownloadJob?,
        liveAlertsEnabled: Boolean = true,
    ): Notification {
        val context = LocaleHelper.localizedContext(rawContext)
        val openIntent = openQueueIntent(context)
        val title = job?.let { formatNotificationTitle(context, it) }
            ?: context.getString(R.string.app_name)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA && liveAlertsEnabled) {
            val contentText = buildLiveContentText(context, job)
            return buildPromotedProgressNotification(context, job, title, contentText, openIntent)
        }

        return buildClassic(context, job)
    }

    @RequiresApi(Build.VERSION_CODES.BAKLAVA)
    private fun applyLiveProgressStyle(
        context: Context,
        builder: Notification.Builder,
        percent: Int?,
        brandColor: Int,
    ) {
        val style = Notification.ProgressStyle()
            .setStyledByProgress(true)
            .addProgressSegment(Notification.ProgressStyle.Segment(100).setColor(brandColor))
        runCatching { Icon.createWithBitmap(transparentTrackerBitmap) }
            .getOrNull()
            ?.let { style.setProgressTrackerIcon(it) }
        if (percent != null) {
            style.setProgress(percent)
                .setProgressIndeterminate(false)
            builder.setProgress(100, percent, false)
        } else {
            style.setProgressIndeterminate(true)
            builder.setProgress(100, 0, true)
        }
        builder.setStyle(style)
    }

    @RequiresApi(Build.VERSION_CODES.BAKLAVA)
    internal fun buildPromotedProgressNotification(
        context: Context,
        job: DownloadJob?,
        title: String,
        contentText: String,
        openIntent: PendingIntent,
    ): Notification {
        val brandColor = ContextCompat.getColor(context, R.color.vrka_purple)
        val percent = job?.let(::determinateProgressPercent)
        val shortText = shortAlertText(context, job)
        val extras = Bundle().apply {
            putBoolean(Notification.EXTRA_REQUEST_PROMOTED_ONGOING, true)
        }

        val builder = Notification.Builder(context, LIVE_ALERT_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setColor(brandColor)
            .setContentTitle(title)
            .setContentText(contentText)
            .setShortCriticalText(shortText)
            .addExtras(extras)
            .setContentIntent(openIntent)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setCategory(Notification.CATEGORY_PROGRESS)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)

        applyLiveProgressStyle(context, builder, percent, brandColor)
        if (job != null) {
            addPlatformActions(context, builder, job)
        }
        return builder.build()
    }

    @RequiresApi(Build.VERSION_CODES.BAKLAVA)
    internal fun buildQueueSummary(
        rawContext: Context,
        activeJobs: List<DownloadJob>,
    ): Notification {
        val context = LocaleHelper.localizedContext(rawContext)
        val brandColor = ContextCompat.getColor(context, R.color.vrka_purple)
        val aggregatePercent = queueAggregatePercent(activeJobs)
        val allPaused = activeJobs.isNotEmpty() && activeJobs.all { it.state == JobState.PAUSED }
        val title = context.getString(R.string.notification_queue_title, activeJobs.size)
        val shortText = when {
            allPaused -> context.getString(R.string.live_alert_short_paused)
            aggregatePercent != null -> "$aggregatePercent%"
            else -> context.getString(R.string.live_alert_short_prep)
        }.take(MAX_SHORT_TEXT_LEN)
        val extras = Bundle().apply {
            putBoolean(Notification.EXTRA_REQUEST_PROMOTED_ONGOING, true)
        }
        val contentText = buildList {
            if (allPaused) add(context.getString(R.string.status_paused))
            aggregatePercent?.let { add("$it%") }
        }.joinToString(MIDDLE_DOT_SEPARATOR)
            .ifBlank { context.getString(R.string.notification_active_downloads_preparing, activeJobs.size) }

        val builder = Notification.Builder(context, LIVE_ALERT_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setColor(brandColor)
            .setContentTitle(title)
            .setContentText(contentText)
            .setShortCriticalText(shortText)
            .addExtras(extras)
            .setContentIntent(openQueueIntent(context))
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setCategory(Notification.CATEGORY_PROGRESS)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        applyLiveProgressStyle(context, builder, aggregatePercent, brandColor)
        if (allPaused) {
            builder.addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(context, R.drawable.ic_play_arrow),
                    context.getString(R.string.btn_resume_all),
                    bulkIntent(context, DownloadService.ACTION_RESUME_ALL),
                ).build(),
            )
        } else {
            builder.addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(context, R.drawable.ic_pause),
                    context.getString(R.string.btn_pause_all),
                    bulkIntent(context, DownloadService.ACTION_PAUSE_ALL),
                ).build(),
            )
        }
        builder.addAction(
            Notification.Action.Builder(
                Icon.createWithResource(context, R.drawable.ic_close),
                context.getString(R.string.btn_cancel_all),
                bulkIntent(context, DownloadService.ACTION_CANCEL_ALL),
            ).build(),
        )
        return builder.build()
    }

    @RequiresApi(Build.VERSION_CODES.O)
    private fun addPlatformActions(
        context: Context,
        builder: Notification.Builder,
        job: DownloadJob,
    ) {
        if (job.state == JobState.PAUSED) {
            builder.addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(context, R.drawable.ic_play_arrow),
                    context.getString(R.string.btn_resume),
                    resumeIntent(context, job),
                ).build(),
            )
        } else if (isPausable(job)) {
            builder.addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(context, R.drawable.ic_pause),
                    context.getString(R.string.btn_pause),
                    pauseIntent(context, job),
                ).build(),
            )
        }
        builder.addAction(
            Notification.Action.Builder(
                Icon.createWithResource(context, R.drawable.ic_close),
                context.getString(R.string.btn_cancel),
                cancelIntent(context, job),
            ).build(),
        )
    }

    /**
     * Classic progress notification matching v5.1.5 while keeping the modern monochrome wolf
     * icon and Pause / Resume / Cancel actions. Used both below Android 16 and as Role (a)
     * in Classic notification mode on Android 16+.
     */
    internal fun buildLegacyProgressNotification(
        context: Context,
        job: DownloadJob?,
        title: String,
        status: String,
        summary: String,
        openIntent: PendingIntent,
    ): Notification {
        val builder = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setColor(ContextCompat.getColor(context, R.color.vrka_purple))
            .setContentTitle(title)
            .setContentText(summary)
            .setSubText(status)
            .setStyle(NotificationCompat.BigTextStyle().bigText(summary))
            .setContentIntent(openIntent)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)

        if (job != null) {
            val percent = determinateProgressPercent(job)
            when {
                percent != null -> builder.setProgress(100, percent, false)
                job.state == JobState.PAUSED -> builder.setProgress(100, 0, false)
                else -> builder.setProgress(100, 0, true)
            }
            addCompatActions(context, builder, job)
        }
        return builder.build()
    }

    private fun isPausable(job: DownloadJob): Boolean =
        job.state != JobState.POSTPROCESSING &&
            job.state != JobState.PAUSED &&
            job.state != JobState.WAITING_FOR_USER &&
            !job.publishStarted

    private fun addCompatActions(
        context: Context,
        builder: NotificationCompat.Builder,
        job: DownloadJob,
    ) {
        if (job.state == JobState.PAUSED) {
            builder.addAction(
                R.drawable.ic_play_arrow,
                context.getString(R.string.btn_resume),
                resumeIntent(context, job),
            )
        } else if (isPausable(job)) {
            builder.addAction(
                R.drawable.ic_pause,
                context.getString(R.string.btn_pause),
                pauseIntent(context, job),
            )
        }
        builder.addAction(
            R.drawable.ic_close,
            context.getString(R.string.btn_cancel),
            cancelIntent(context, job),
        )
    }

    fun buildPaused(rawContext: Context, job: DownloadJob): Notification {
        val context = LocaleHelper.localizedContext(rawContext)
        val openIntent = openQueueIntent(context)
        val title = formatNotificationTitle(context, job)
        val status = context.getString(R.string.status_paused)
        val summary = classicSummaryLine(context, job)
        return buildLegacyProgressNotification(context, job, title, status, summary, openIntent)
    }

    /**
     * Reconciles paused notifications after process restart when neither [DownloadService] nor
     * [DownloadTransferJobService] is active. Always uses [notificationIdFor] (never an isolated
     * parallel ID/tag) and cancels any legacy [PAUSED_NOTIFICATION_ID] records so paused jobs
     * keep a single notification record.
     */
    internal fun reconcileIdlePausedNotifications(rawContext: Context, jobs: List<DownloadJob>) {
        val context = LocaleHelper.localizedContext(rawContext)
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        jobs.forEach { cancelPaused(context, it.id) }
        if (DownloadService.isRunning || DownloadTransferRuntime.isTransferJobRunning) return
        if (jobs.any { it.state.isForegroundWork }) return
        val paused = jobs.filter { it.state == JobState.PAUSED }
        if (paused.isEmpty() || !canPostNotifications(context)) return
        ensureChannel(context)
        paused.forEach { job ->
            runCatching {
                manager.notify(notificationIdFor(job.id), buildPaused(context, job))
            }
        }
    }

    fun notifyPaused(rawContext: Context, job: DownloadJob) {
        val context = LocaleHelper.localizedContext(rawContext)
        cancelPaused(context, job.id)
        if (job.state != JobState.PAUSED || !canPostNotifications(context)) return
        if (DownloadService.isRunning || DownloadTransferRuntime.isTransferJobRunning) return
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        ensureChannel(context)
        runCatching {
            manager.notify(
                notificationIdFor(job.id),
                buildPaused(context, job),
            )
        }
    }

    fun cancelPaused(context: Context, jobId: String) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        runCatching {
            manager.cancel(pausedTagFor(jobId), PAUSED_NOTIFICATION_ID)
        }
    }

    fun buildInterrupted(rawContext: Context): Notification {
        val context = LocaleHelper.localizedContext(rawContext)
        val openIntent = openQueueIntent(context)
        val text = context.getString(R.string.notification_downloads_interrupted_text)
        return NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setColor(ContextCompat.getColor(context, R.color.vrka_purple))
            .setContentTitle(context.getString(R.string.notification_downloads_interrupted_title))
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(openIntent)
            .setAutoCancel(true)
            .setOngoing(false)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .addAction(R.drawable.ic_download, context.getString(R.string.btn_open_queue), openIntent)
            .build()
    }

    private fun cancelIntent(context: Context, job: DownloadJob): PendingIntent = PendingIntent.getService(
        context,
        job.id.hashCode(),
        Intent(context, DownloadService::class.java)
            .setAction(DownloadService.ACTION_CANCEL)
            .putExtra(DownloadService.EXTRA_JOB_ID, job.id),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    private fun pauseIntent(context: Context, job: DownloadJob): PendingIntent = PendingIntent.getService(
        context,
        job.id.hashCode() xor 0x1010,
        Intent(context, DownloadService::class.java)
            .setAction(DownloadService.ACTION_PAUSE)
            .putExtra(DownloadService.EXTRA_JOB_ID, job.id),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    private fun resumeIntent(context: Context, job: DownloadJob): PendingIntent = PendingIntent.getService(
        context,
        job.id.hashCode() xor 0x2020,
        Intent(context, DownloadService::class.java)
            .setAction(DownloadService.ACTION_RESUME)
            .putExtra(DownloadService.EXTRA_JOB_ID, job.id),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    private fun openQueueIntent(context: Context): PendingIntent = PendingIntent.getActivity(
        context,
        0,
        Intent(context, MainActivity::class.java)
            .putExtra(MainActivity.EXTRA_OPEN_QUEUE, true)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    private fun bulkIntent(context: Context, action: String): PendingIntent = PendingIntent.getService(
        context,
        action.hashCode(),
        Intent(context, DownloadService::class.java).setAction(action),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )
}
