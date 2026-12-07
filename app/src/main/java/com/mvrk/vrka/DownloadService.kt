package com.mvrk.vrka

import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

// Reserved foreground id used before the first job is visible to the service.
internal const val PENDING_NOTIFICATION_ID = 4107

// Fallback notification posted when Android ends the data-sync foreground window.
internal const val INTERRUPTED_NOTIFICATION_ID = 4108

internal const val NOTIFICATION_ID_BASE = 4200

internal fun notificationIdFor(jobId: String): Int =
    NOTIFICATION_ID_BASE + (jobId.hashCode() and 0xFFFF)

internal fun determinateProgressPercent(state: JobState, progress: Float): Int? =
    if (state == JobState.DOWNLOADING && progress > 0f && progress.isFinite()) {
        progress.toInt().coerceIn(0, 100)
    } else {
        null
    }

internal fun isSavingToDownloadsDetail(detail: String): Boolean =
    detail.contains("Saving to Downloads", ignoreCase = true)

internal fun isDeterminatePostProcessing(job: DownloadJob): Boolean {
    if (job.state != JobState.POSTPROCESSING) return false
    if (!job.progress.isFinite() || job.progress < 0f) return false
    val d = job.detail.lowercase()
    return when {
        d.contains("saving to downloads") ->
            (job.reportedTotalBytes != null && job.reportedTotalBytes > 0L) || job.progress > 0f
        d.contains("converting") && d.contains("%") -> true
        d.contains("processing") && d.contains("%") -> true
        else -> false
    }
}

internal fun pausedProgressPercent(job: DownloadJob): Int {
    if (job.progress.isFinite() && job.progress > 0f) {
        return job.progress.toInt().coerceIn(0, 100)
    }
    val downloaded = job.downloadedBytes
    val total = job.reportedTotalBytes
    if (downloaded != null && downloaded > 0L && total != null && total > 0L) {
        return ((downloaded * 100L) / total).toInt().coerceIn(0, 100)
    }
    return 0
}

internal fun determinateProgressPercent(job: DownloadJob): Int? = when {
    job.state == JobState.DOWNLOADING -> determinateProgressPercent(job.state, job.progress)
    job.state == JobState.PAUSED -> pausedProgressPercent(job)
    isDeterminatePostProcessing(job) -> job.progress.toInt().coerceIn(0, 100)
    else -> null
}

class DownloadService : Service() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val manager by lazy { applicationContext.vrkaApplication.downloads }
    private val notificationManager by lazy { getSystemService(NotificationManager::class.java) }
    private val postedJobNotifications = mutableSetOf<Int>()
    private var foregroundNotificationId: Int? = null
    private var pausedDemoteJob: kotlinx.coroutines.Job? = null
    private val notificationThrottle = NotificationUpdateThrottle(NOTIFICATION_THROTTLE_MS)
    private var foregroundTimedOut = false
    private var handingOffToTransferJob = false

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(LocaleHelper.applyLocale(newBase))
    }

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        DownloadNotifications.ensureChannel(this)
        val initialActive = manager.jobs.value.filter { it.state.isForegroundWork || it.state == JobState.PAUSED }
        syncNotifications(initialActive, force = true)
        serviceScope.launch {
            manager.jobs.collectLatest { syncNotifications(it) }
        }
        serviceScope.launch {
            var lastStyle = manager.settingsRepository.settings.value.downloadAlertStyle
            manager.settingsRepository.settings.collect { next ->
                if (next.downloadAlertStyle != lastStyle) {
                    lastStyle = next.downloadAlertStyle
                    syncNotifications(manager.jobs.value, force = true)
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_PAUSE -> {
                intent.getStringExtra(EXTRA_JOB_ID)?.let(manager::pause)
                syncNotifications(manager.jobs.value, force = true)
            }
            ACTION_RESUME -> {
                val jobId = intent.getStringExtra(EXTRA_JOB_ID)
                if (jobId != null) {
                    DownloadNotifications.cancelPaused(this, jobId)
                    manager.resume(jobId)
                }
                syncNotifications(manager.jobs.value, force = true)
            }
            ACTION_CANCEL -> {
                val jobId = intent.getStringExtra(EXTRA_JOB_ID)
                if (jobId != null) {
                    DownloadNotifications.cancelPaused(this, jobId)
                    manager.cancel(jobId)
                }
                syncNotifications(manager.jobs.value, force = true)
            }
            ACTION_PAUSE_ALL -> {
                manager.pauseAll()
                syncNotifications(manager.jobs.value, force = true)
            }
            ACTION_RESUME_ALL -> {
                manager.jobs.value
                    .filter { it.state == JobState.PAUSED }
                    .forEach { DownloadNotifications.cancelPaused(this, it.id) }
                manager.resumeAll()
                syncNotifications(manager.jobs.value, force = true)
            }
            ACTION_CANCEL_ALL -> {
                manager.jobs.value
                    .filter { it.state.isForegroundWork || it.state == JobState.PAUSED }
                    .forEach {
                        DownloadNotifications.cancelPaused(this, it.id)
                        manager.cancel(it.id)
                    }
                syncNotifications(manager.jobs.value, force = true)
            }
            ACTION_STOP_IF_IDLE -> {
                if (manager.storageStatus.value.readiness != com.mvrk.vrka.storage.StorageReadiness.READY) {
                    return START_NOT_STICKY
                }
                if (manager.jobs.value.none { it.state.isForegroundWork || it.state == JobState.PAUSED }) {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    clearJobNotifications()
                    stopSelf()
                } else {
                    syncNotifications(manager.jobs.value, force = true)
                }
                return START_NOT_STICKY
            }
            else -> syncNotifications(manager.jobs.value, force = true)
        }
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int) {
        handleForegroundTimeout()
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        handleForegroundTimeout()
    }

    override fun onDestroy() {
        isRunning = false
        serviceScope.cancel()
        if (!handingOffToTransferJob) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            clearJobNotifications()
        }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun syncNotifications(jobs: List<DownloadJob>, force: Boolean = false) {
        if (foregroundTimedOut) return
        jobs.forEach { DownloadNotifications.cancelPaused(this, it.id) }
        val running = jobs.filter { it.state.isForegroundWork }
        val paused = jobs.filter { it.state == JobState.PAUSED }
        val visible = running + paused
        if (visible.isEmpty()) {
            pausedDemoteJob?.cancel()
            stopForeground(STOP_FOREGROUND_REMOVE)
            clearJobNotifications(jobs)
            notificationThrottle.reset()
            stopSelf()
            return
        }
        val now = SystemClock.elapsedRealtime()
        if (!notificationThrottle.shouldPost(visible, now, force = force)) {
            return
        }

        val style = manager.settingsRepository.settings.value.downloadAlertStyle
        val plan = DownloadNotifications.planNotifications(
            context = this,
            jobs = visible,
            style = style,
        )
        applyPlanAsForeground(plan)
        plan.classicNotifications.forEach { (id, notification) ->
            runCatching { notificationManager.notify(id, notification) }
        }
        val knownIds = postedJobNotifications + jobs.map { notificationIdFor(it.id) } + PENDING_NOTIFICATION_ID
        knownIds.filterNot(plan.activeIds::contains).forEach { id ->
            runCatching { notificationManager.cancel(id) }
        }
        postedJobNotifications.clear()
        postedJobNotifications.addAll(plan.activeIds)
        if (running.isEmpty()) {
            schedulePausedDemotion()
        } else {
            pausedDemoteJob?.cancel()
            pausedDemoteJob = null
        }
    }

    /**
     * Round 3 Part B4: a queue that stays paused for more than fifteen minutes stops showing a
     * status bar pill. The same notification IDs are re-posted as classic, non-promoted records and
     * the foreground session ends; resuming promotes them again through the normal path.
     */
    private fun schedulePausedDemotion() {
        if (pausedDemoteJob?.isActive == true) return
        pausedDemoteJob = serviceScope.launch {
            delay(PAUSED_DEMOTE_AFTER_MS)
            val allJobs = manager.jobs.value
            val stillPaused = allJobs.filter { it.state == JobState.PAUSED }
            if (stillPaused.isEmpty() || allJobs.any { it.state.isForegroundWork }) return@launch
            stillPaused.forEach { DownloadNotifications.cancelPaused(this@DownloadService, it.id) }
            val demoted = DownloadNotifications.planNotifications(
                context = this@DownloadService,
                jobs = stillPaused,
                style = DownloadAlertStyle.CLASSIC,
            )
            stopForeground(STOP_FOREGROUND_REMOVE)
            val knownIds = postedJobNotifications + allJobs.map { notificationIdFor(it.id) } + PENDING_NOTIFICATION_ID
            knownIds.filterNot(demoted.activeIds::contains).forEach { id ->
                runCatching { notificationManager.cancel(id) }
            }
            runCatching { notificationManager.notify(demoted.foregroundId, demoted.foregroundNotification) }
            demoted.classicNotifications.forEach { (id, notification) ->
                runCatching { notificationManager.notify(id, notification) }
            }
            postedJobNotifications.clear()
            postedJobNotifications.addAll(demoted.activeIds)
            foregroundNotificationId = null
            stopSelf()
        }
    }

    private fun clearJobNotifications(jobs: List<DownloadJob> = emptyList()) {
        val allIds = (postedJobNotifications + jobs.map { notificationIdFor(it.id) } + PENDING_NOTIFICATION_ID).toSet()
        allIds.forEach { runCatching { notificationManager.cancel(it) } }
        jobs.forEach { DownloadNotifications.cancelPaused(this, it.id) }
        postedJobNotifications.clear()
        foregroundNotificationId = null
    }

    private fun handleForegroundTimeout() {
        foregroundTimedOut = true
        val action = DownloadRecovery.foregroundTimeoutAction(
            DownloadTransferRuntime.isTransferJobRunning,
        )
        if (action == ForegroundTimeoutAction.HANDOFF) {
            // Keep the current notification: the user-initiated transfer job takes ownership
            // of progress and cancellation without reporting a false interruption.
            handingOffToTransferJob = true
            stopForeground(STOP_FOREGROUND_DETACH)
            DownloadTransferRuntime.requestNotificationRefresh()
        } else {
            stopForeground(STOP_FOREGROUND_REMOVE)
            clearJobNotifications()
            runCatching {
                notificationManager.notify(
                    INTERRUPTED_NOTIFICATION_ID,
                    DownloadNotifications.buildInterrupted(this),
                )
            }
        }
        stopSelf()
    }

    private fun applyPlanAsForeground(plan: DownloadNotificationPlan) {
        val id = plan.foregroundId
        if (foregroundNotificationId != null && foregroundNotificationId != id) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(id, plan.foregroundNotification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(id, plan.foregroundNotification)
        }
        foregroundNotificationId = id
        postedJobNotifications.add(id)
    }

    companion object {
        @Volatile
        internal var isRunning: Boolean = false
            private set

        private const val NOTIFICATION_THROTTLE_MS = NotificationUpdateThrottle.DEFAULT_INTERVAL_MS

        /** Round 3 Part B4: how long a paused queue may keep its promoted status bar pill. */
        internal const val PAUSED_DEMOTE_AFTER_MS = 15L * 60L * 1000L
        const val ACTION_PAUSE = "com.mvrk.vrka.PAUSE"
        const val ACTION_RESUME = "com.mvrk.vrka.RESUME"
        const val ACTION_CANCEL = "com.mvrk.vrka.CANCEL"
        const val ACTION_PAUSE_ALL = "com.mvrk.vrka.PAUSE_ALL"
        const val ACTION_RESUME_ALL = "com.mvrk.vrka.RESUME_ALL"
        const val ACTION_CANCEL_ALL = "com.mvrk.vrka.CANCEL_ALL"
        const val ACTION_STOP_IF_IDLE = "com.mvrk.vrka.STOP_IF_IDLE"
        const val EXTRA_JOB_ID = "job_id"

        fun start(context: Context) {
            val intent = Intent(context, DownloadService::class.java)
            ContextCompat.startForegroundService(context, intent)
        }

        fun stopIfIdle(context: Context) {
            context.startService(
                Intent(context, DownloadService::class.java).setAction(ACTION_STOP_IF_IDLE),
            )
        }
    }
}
