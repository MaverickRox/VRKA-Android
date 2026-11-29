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

class DownloadService : Service() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val manager by lazy { applicationContext.vrkaApplication.downloads }
    private val notificationManager by lazy { getSystemService(NotificationManager::class.java) }
    private val postedJobNotifications = mutableSetOf<Int>()
    private val postedPausedJobIds = mutableSetOf<String>()
    private var foregroundNotificationId: Int? = null
    private val notificationThrottle = NotificationUpdateThrottle(NOTIFICATION_THROTTLE_MS)
    private var foregroundTimedOut = false
    private var handingOffToTransferJob = false

    override fun onCreate() {
        super.onCreate()
        DownloadNotifications.ensureChannel(this)
        val initialActive = manager.jobs.value.filter { it.state.isForegroundWork }
        showForegroundForActive(
            initialActive,
            manager.settingsRepository.settings.value.android16LiveAlertsEnabled,
            manager.settingsRepository.settings.value.notificationPanelStyle,
        )
        serviceScope.launch {
            manager.jobs.collectLatest { syncNotifications(it) }
        }
        serviceScope.launch {
            var lastLive = manager.settingsRepository.settings.value.android16LiveAlertsEnabled
            var lastStyle = manager.settingsRepository.settings.value.notificationPanelStyle
            manager.settingsRepository.settings.collect { next ->
                if (next.android16LiveAlertsEnabled != lastLive || next.notificationPanelStyle != lastStyle) {
                    lastLive = next.android16LiveAlertsEnabled
                    lastStyle = next.notificationPanelStyle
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
            ACTION_STOP_IF_IDLE -> {
                if (manager.storageStatus.value.readiness != com.mvrk.vrka.storage.StorageReadiness.READY) {
                    return START_NOT_STICKY
                }
                if (manager.jobs.value.none { it.state.isForegroundWork }) {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    clearJobNotifications()
                    stopSelf()
                } else {
                    syncNotifications(manager.jobs.value, force = true)
                }
                return START_NOT_STICKY
            }
            else -> showForegroundForActive(
                manager.jobs.value.filter { it.state.isForegroundWork },
                manager.settingsRepository.settings.value.android16LiveAlertsEnabled,
                manager.settingsRepository.settings.value.notificationPanelStyle,
            )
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
        serviceScope.cancel()
        if (!handingOffToTransferJob) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            clearJobNotifications()
        }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun syncNotifications(jobs: List<DownloadJob>, force: Boolean = false) {
        val paused = jobs.filter { it.state == JobState.PAUSED }
        val currentPausedIds = paused.mapTo(mutableSetOf()) { it.id }
        postedPausedJobIds.filterNot(currentPausedIds::contains).forEach { id ->
            DownloadNotifications.cancelPaused(this, id)
        }
        paused.forEach { DownloadNotifications.notifyPaused(this, it) }
        postedPausedJobIds.clear()
        postedPausedJobIds.addAll(currentPausedIds)

        if (foregroundTimedOut) return
        val active = jobs.filter { it.state.isForegroundWork }
        if (active.isEmpty()) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            clearJobNotifications()
            notificationThrottle.reset()
            stopSelf()
            return
        }
        val now = SystemClock.elapsedRealtime()
        if (!notificationThrottle.shouldPost(active, now, force = force)) {
            return
        }

        val currentSettings = manager.settingsRepository.settings.value
        val plan = DownloadNotifications.planNotifications(
            context = this,
            activeJobs = active,
            liveAlertsEnabled = currentSettings.android16LiveAlertsEnabled,
            panelStyle = currentSettings.notificationPanelStyle,
        )
        applyPlanAsForeground(plan)
        plan.classicNotifications.forEach { (id, notification) ->
            notificationManager.notify(id, notification)
        }
        postedJobNotifications.filterNot(plan.activeIds::contains).forEach(notificationManager::cancel)
        postedJobNotifications.clear()
        postedJobNotifications.addAll(plan.activeIds)
    }

    private fun clearJobNotifications() {
        postedJobNotifications.forEach(notificationManager::cancel)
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
            notificationManager.notify(
                INTERRUPTED_NOTIFICATION_ID,
                DownloadNotifications.buildInterrupted(this),
            )
        }
        stopSelf()
    }

    private fun showForegroundForActive(
        active: List<DownloadJob>,
        liveAlertsEnabled: Boolean,
        panelStyle: NotificationPanelStyle = NotificationPanelStyle.CLASSIC,
    ) {
        val plan = DownloadNotifications.planNotifications(
            context = this,
            activeJobs = active,
            liveAlertsEnabled = liveAlertsEnabled,
            panelStyle = panelStyle,
        )
        applyPlanAsForeground(plan)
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
        private const val NOTIFICATION_THROTTLE_MS = NotificationUpdateThrottle.DEFAULT_INTERVAL_MS
        const val ACTION_PAUSE = "com.mvrk.vrka.PAUSE"
        const val ACTION_RESUME = "com.mvrk.vrka.RESUME"
        const val ACTION_CANCEL = "com.mvrk.vrka.CANCEL"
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
