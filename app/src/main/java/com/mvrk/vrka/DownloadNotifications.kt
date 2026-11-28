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
                percent = determinateProgressPercent(it.state, it.progress),
            )
        }
        val stateOrJobsChanged =
            lastSignature.size != current.size ||
                lastSignature.zip(current).any { (prev, next) ->
                    prev.id != next.id || prev.state != next.state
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
    )

    companion object {
        const val DEFAULT_INTERVAL_MS = 1_000L
    }
}

/**
 * Single source of truth for download notification content. Both the foreground service and
 * the user-initiated transfer worker render the same notification ID and content, so a
 * handoff after the six-hour FGS window does not produce a duplicate notification.
 *
 * On Android 16 (API 36+) when enabled in Settings, active progress builds a standard
 * determinate `Notification.Builder` with `shortCriticalText`, `EXTRA_REQUEST_PROMOTED_ONGOING`,
 * and the modern monochrome wolf icon (`R.drawable.ic_notification`), intentionally avoiding
 * `Notification.ProgressStyle` so OEM SystemUI does not render a default tracker arrow over
 * the progress bar. On Android below 16, it preserves the exact v5.1.5 notification layout.
 */
internal object DownloadNotifications {
    const val CHANNEL_ID = "vrka_downloads"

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

    internal fun completionTagFor(jobId: String): String = COMPLETION_TAG_PREFIX + jobId

    internal fun pausedTagFor(jobId: String): String = PAUSED_TAG_PREFIX + jobId

    fun ensureChannel(context: Context) {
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
    fun notifyCompleted(context: Context, job: DownloadJob) {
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

    fun buildCompleted(context: Context, job: DownloadJob): Notification {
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

    internal fun completionText(context: Context, job: DownloadJob): String {
        val size = job.actualFinalFileBytes?.takeIf { it > 0L }?.let(::formatDownloadBytes)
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

    fun canPostPromotedNotifications(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.BAKLAVA) return false
        return runCatching {
            context.getSystemService(NotificationManager::class.java)?.canPostPromotedNotifications() ?: false
        }.getOrDefault(false)
    }

    fun openPromotionSettingsIntent(context: Context): Intent {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA) {
            val promoIntent = Intent(Settings.ACTION_APP_NOTIFICATION_PROMOTION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (promoIntent.resolveActivity(context.packageManager) != null) {
                return promoIntent
            }
        }
        return Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
            .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    internal fun shouldUsePromotedQueueSummary(
        activeCount: Int,
        liveAlertsEnabled: Boolean,
        sdkInt: Int = Build.VERSION.SDK_INT,
    ): Boolean = sdkInt >= Build.VERSION_CODES.BAKLAVA && liveAlertsEnabled && activeCount > 1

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
        val percentages = jobs.mapNotNull { determinateProgressPercent(it.state, it.progress) }
        if (percentages.isEmpty()) return null
        return (percentages.sum() / percentages.size).coerceIn(0, 100)
    }

    internal fun sanitizeTitle(raw: String, fallback: String): String =
        raw.replace(Regex("[\\r\\n]+"), " ")
            .replace(Regex("\\s{2,}"), " ")
            .trim()
            .ifBlank { fallback }

    internal fun liveStatusWord(context: Context, job: DownloadJob): String = when (job.state) {
        JobState.DOWNLOADING -> ""
        JobState.POSTPROCESSING -> when {
            job.detail.contains("Validating", ignoreCase = true) ->
                context.getString(R.string.status_validating)
            job.detail.contains("Publishing", ignoreCase = true) ->
                context.getString(R.string.status_publishing)
            job.detail.contains("Converting", ignoreCase = true) ->
                context.getString(R.string.status_converting)
            job.request.trimStart.isNotBlank() || job.request.trimEnd.isNotBlank() ->
                context.getString(R.string.status_trimming)
            job.request.mode == MediaMode.AUDIO ->
                context.getString(R.string.status_processing)
            else -> context.getString(R.string.status_merging)
        }
        JobState.PAUSED -> context.getString(R.string.status_paused)
        JobState.WAITING_FOR_USER, JobState.BROWSER_FALLBACK ->
            context.getString(R.string.status_waiting)
        JobState.PREPARING -> context.getString(R.string.status_preparing)
        JobState.QUEUED -> context.getString(R.string.status_queued)
        JobState.DONE -> context.getString(R.string.status_complete)
        JobState.FAILED -> context.getString(R.string.status_failed)
        JobState.CANCELLED -> context.getString(R.string.status_cancelled)
    }

    internal fun buildLiveContentText(context: Context, job: DownloadJob?): String {
        if (job == null) {
            return context.getString(R.string.notification_preparing_download)
        }
        if (job.state == JobState.DOWNLOADING) {
            val parts = buildList {
                determinateProgressPercent(job.state, job.progress)?.let { add("${it}%") }
                normalizeDownloadSpeedText(job.speed).takeIf(String::isNotBlank)?.let(::add)
                job.etaSeconds?.takeIf { it >= 0L }?.let { add(formatEtaCompact(context, it)) }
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
                    if (job.progress > 0f && job.progress.isFinite()) {
                        add("${job.progress.toInt().coerceIn(0, 100)}%")
                    }
                    downloadSizeLabel(context, job)?.takeIf(String::isNotBlank)?.let(::add)
                }
                JobState.PREPARING, JobState.QUEUED -> {
                    add(requestSummary(context, job.request).replace(" • ", MIDDLE_DOT_SEPARATOR))
                }
                else -> Unit
            }
        }
        return parts.joinToString(MIDDLE_DOT_SEPARATOR)
    }

    internal fun shortAlertText(context: Context, job: DownloadJob?): String = when {
        job == null -> context.getString(R.string.live_alert_short_prep)
        job.state == JobState.DOWNLOADING -> {
            determinateProgressPercent(job.state, job.progress)?.let { "${it}%" }
                ?: context.getString(R.string.live_alert_short_prep)
        }
        job.state == JobState.PAUSED -> {
            if (job.progress > 0f && job.progress.isFinite()) {
                "${job.progress.toInt().coerceIn(0, 100)}%"
            } else {
                context.getString(R.string.live_alert_short_paused)
            }
        }
        job.state == JobState.POSTPROCESSING -> context.getString(R.string.live_alert_short_saving)
        job.state == JobState.BROWSER_FALLBACK -> context.getString(R.string.live_alert_short_web)
        job.state == JobState.WAITING_FOR_USER -> context.getString(R.string.live_alert_short_wait)
        else -> context.getString(R.string.live_alert_short_prep)
    }.take(MAX_SHORT_TEXT_LEN)

    fun build(
        context: Context,
        job: DownloadJob?,
        liveAlertsEnabled: Boolean = true,
    ): Notification {
        val openIntent = openQueueIntent(context)
        val title = job?.let {
            sanitizeTitle(it.title, context.getString(R.string.active_download_title))
        } ?: context.getString(R.string.app_name)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA) {
            val contentText = buildLiveContentText(context, job)
            if (liveAlertsEnabled) {
                return buildPromotedProgressNotification(context, job, title, contentText, openIntent)
            }
            return buildStandardApi36Notification(context, job, title, contentText, openIntent)
        }

        // Android below 16: preserve v5.1.5 notification layout, subText, and BigTextStyle.
        val status = job?.let { jobStatusLabel(context, it) } ?: context.getString(R.string.status_preparing)
        val summary = job?.let {
            val progress = jobProgressSummary(context, it)
            if (progress == it.detail) "$status • ${requestSummary(context, it.request)}"
            else "$status • $progress"
        } ?: context.getString(R.string.notification_preparing_download)
        return buildLegacyProgressNotification(context, job, title, status, summary, openIntent)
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
        val percent = job?.let { determinateProgressPercent(it.state, it.progress) }
        val shortText = shortAlertText(context, job)
        val extras = Bundle().apply {
            putBoolean(Notification.EXTRA_REQUEST_PROMOTED_ONGOING, true)
        }

        // Use standard determinate progress (no ProgressStyle) so OEM UI does not paint an
        // unwanted tracker arrow on the progress bar while keeping Android 16 promotion eligibility.
        val builder = Notification.Builder(context, CHANNEL_ID)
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

        if (job != null) {
            if (percent != null) {
                builder.setProgress(100, percent, false)
            } else {
                builder.setProgress(100, 0, true)
            }
            addPlatformActions(context, builder, job)
        }
        return builder.build()
    }

    @RequiresApi(Build.VERSION_CODES.BAKLAVA)
    internal fun buildQueueSummary(
        context: Context,
        activeJobs: List<DownloadJob>,
    ): Notification {
        val brandColor = ContextCompat.getColor(context, R.color.vrka_purple)
        val aggregatePercent = queueAggregatePercent(activeJobs)
        val title = if (aggregatePercent != null) {
            context.getString(R.string.notification_active_downloads_summary, activeJobs.size, aggregatePercent)
        } else {
            context.getString(R.string.notification_active_downloads_preparing, activeJobs.size)
        }
        val shortText = aggregatePercent?.let { "${it}%" }
            ?: context.getString(R.string.live_alert_short_prep).take(MAX_SHORT_TEXT_LEN)
        val extras = Bundle().apply {
            putBoolean(Notification.EXTRA_REQUEST_PROMOTED_ONGOING, true)
        }

        return Notification.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setColor(brandColor)
            .setContentTitle(title)
            .setContentText(context.getString(R.string.notification_tap_to_view_queue))
            .setShortCriticalText(shortText)
            .addExtras(extras)
            .setProgress(100, aggregatePercent ?: 0, aggregatePercent == null)
            .setContentIntent(openQueueIntent(context))
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setCategory(Notification.CATEGORY_PROGRESS)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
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

    private fun buildStandardApi36Notification(
        context: Context,
        job: DownloadJob?,
        title: String,
        contentText: String,
        openIntent: PendingIntent,
    ): Notification {
        val builder = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setColor(ContextCompat.getColor(context, R.color.vrka_purple))
            .setContentTitle(title)
            .setContentText(contentText)
            .setContentIntent(openIntent)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)

        if (job != null) {
            val percent = determinateProgressPercent(job.state, job.progress)
            if (percent != null) {
                builder.setProgress(100, percent, false)
            } else {
                builder.setProgress(100, 0, true)
            }
            addCompatActions(context, builder, job)
        }
        return builder.build()
    }

    /**
     * Legacy progress notification used on Android versions below 16, matching v5.1.5 while
     * keeping the modern monochrome wolf icon and Pause / Cancel actions.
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
            val percent = determinateProgressPercent(job.state, job.progress)
            if (percent != null) {
                builder.setProgress(100, percent, false)
            } else {
                builder.setProgress(100, 0, true)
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

    fun buildPaused(context: Context, job: DownloadJob): Notification {
        val openIntent = openQueueIntent(context)
        val title = sanitizeTitle(job.title, context.getString(R.string.active_download_title))
        val status = context.getString(R.string.status_paused)
        val sizeSummary = downloadSizeLabel(context, job)
        val separator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA) MIDDLE_DOT_SEPARATOR else " • "
        val summary = buildList {
            add(status)
            if (job.progress > 0f && job.progress.isFinite()) {
                add("${job.progress.toInt().coerceIn(0, 100)}%")
            }
            if (!sizeSummary.isNullOrBlank()) {
                add(sizeSummary)
            }
        }.joinToString(separator)

        val builder = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setColor(ContextCompat.getColor(context, R.color.vrka_purple))
            .setContentTitle(title)
            .setContentText(summary)
            .setContentIntent(openIntent)
            .setOnlyAlertOnce(true)
            .setOngoing(false)
            .setAutoCancel(false)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .addAction(
                R.drawable.ic_play_arrow,
                context.getString(R.string.btn_resume),
                resumeIntent(context, job),
            )
            .addAction(
                R.drawable.ic_close,
                context.getString(R.string.btn_cancel),
                cancelIntent(context, job),
            )
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.BAKLAVA) {
            builder.setSubText(status)
            builder.setStyle(NotificationCompat.BigTextStyle().bigText(summary))
        }
        if (job.progress > 0f && job.progress.isFinite()) {
            builder.setProgress(100, job.progress.toInt().coerceIn(0, 100), false)
        }
        return builder.build()
    }

    fun notifyPaused(context: Context, job: DownloadJob) {
        if (job.state != JobState.PAUSED || !canPostNotifications(context)) return
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        ensureChannel(context)
        runCatching {
            manager.notify(
                pausedTagFor(job.id),
                PAUSED_NOTIFICATION_ID,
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

    fun buildInterrupted(context: Context): Notification {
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
}
