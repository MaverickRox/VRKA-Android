package com.mvrk.vrka

import android.annotation.SuppressLint
import android.app.NotificationManager
import android.app.job.JobParameters
import android.app.job.JobService
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import androidx.annotation.RequiresApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/**
 * User-initiated data transfer job (Android 14+). It keeps the process alive for transfers
 * that outlive the dataSync foreground-service window, owns the notification after handoff,
 * and provides the durable recovery trigger after process death.
 */
// The transfer anchor uses a fixed VRKA job id. A theoretical WorkManager collision only
// delays one scheduler (both retry), and transfers still fall back to the foreground service.
@SuppressLint("SpecifyJobSchedulerIdRange")
class DownloadTransferJobService : JobService() {
    // Recreated per job: a JobService instance may be reused after jobFinished().
    private var jobScope: CoroutineScope? = null
    private var jobParameters: JobParameters? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var activeNotificationIds: List<Int> = emptyList()
    private var postedNotificationIds = mutableSetOf<Int>()
    private val notificationThrottle = NotificationUpdateThrottle(REFRESH_INTERVAL_MS)

    override fun attachBaseContext(newBase: android.content.Context) {
        super.attachBaseContext(LocaleHelper.applyLocale(newBase))
    }

    override fun onCreate() {
        super.onCreate()
        DownloadNotifications.ensureChannel(this)
    }

    override fun onStartJob(params: JobParameters): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            jobFinished(params, false)
            return false
        }
        jobParameters = params
        DownloadTransferRuntime.setTransferJobRunning(true)
        DownloadTransferRuntime.markTransferJobInvoked()
        acquireWakeLock()
        val manager = applicationContext.vrkaApplication.downloads
        // A user-initiated transfer job must associate a notification immediately, even if
        // recovery decides that the remaining job only needs user input.
        runCatching {
            setNotification(
                params,
                PENDING_NOTIFICATION_ID,
                DownloadNotifications.build(
                    this,
                    null,
                    liveAlertsEnabled = DownloadNotifications.effectiveAlertStyle(
                        manager.settingsRepository.settings.value.downloadAlertStyle,
                        systemAllowsPromotion = DownloadNotifications.canPostPromotedNotifications(this),
                    ) == DownloadAlertStyle.LIVE,
                ),
                JOB_END_NOTIFICATION_POLICY_REMOVE,
            )
        }
        jobScope?.cancel()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        jobScope = scope
        scope.launch {
            manager.awaitStorageReady()
            postNotification(params, manager.jobs.value, force = true)
        }
        scope.launch {
            manager.jobs.collectLatest { jobs ->
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return@collectLatest
                if (jobs.none { it.state.isForegroundWork || it.state == JobState.PAUSED }) {
                    finish(params, jobs)
                    return@collectLatest
                }
                postNotification(params, jobs, force = false)
            }
        }
        scope.launch {
            DownloadTransferRuntime.notificationRefreshRequests.collect {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    postNotification(params, manager.jobs.value, force = true)
                }
            }
        }
        scope.launch {
            var lastStyle = manager.settingsRepository.settings.value.downloadAlertStyle
            manager.settingsRepository.settings.collect { next ->
                if (next.downloadAlertStyle != lastStyle) {
                    lastStyle = next.downloadAlertStyle
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                        postNotification(params, manager.jobs.value, force = true)
                    }
                }
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        DownloadTransferRuntime.setTransferJobRunning(false)
        releaseWakeLock()
        jobParameters = null
        jobScope?.cancel()
        jobScope = null
        // Ask the system to bring the anchor back if downloads are still logically active.
        return runCatching {
            val manager = applicationContext.vrkaApplication.downloads
            if (manager.storageStatus.value.readiness != com.mvrk.vrka.storage.StorageReadiness.READY) {
                true
            } else {
                manager.jobs.value.any { it.state.isForegroundWork }
            }
        }.getOrDefault(false)
    }

    override fun onDestroy() {
        jobScope?.cancel()
        jobScope = null
        DownloadTransferRuntime.setTransferJobRunning(false)
        releaseWakeLock()
        super.onDestroy()
    }

    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private fun postNotification(
        params: JobParameters,
        jobs: List<DownloadJob>,
        force: Boolean,
    ) {
        val visible = jobs.filter { it.state.isForegroundWork || it.state == JobState.PAUSED }
        if (visible.isEmpty()) return
        jobs.forEach { DownloadNotifications.cancelPaused(this, it.id) }
        val now = SystemClock.elapsedRealtime()
        if (!notificationThrottle.shouldPost(visible, now, force = force)) return

        val currentSettings = applicationContext.vrkaApplication.downloads.settingsRepository.settings.value
        val plan = DownloadNotifications.planNotifications(
            context = this,
            jobs = visible,
            style = currentSettings.downloadAlertStyle,
        )
        runCatching {
            setNotification(
                params,
                plan.foregroundId,
                plan.foregroundNotification,
                JOB_END_NOTIFICATION_POLICY_REMOVE,
            )
        }
        val notificationManager = getSystemService(NotificationManager::class.java)
        plan.classicNotifications.forEach { (id, notification) ->
            runCatching {
                notificationManager?.notify(id, notification)
            }
        }
        val activeIds = plan.activeIds.toList().sorted()
        val staleIds = (postedNotificationIds + jobs.map { notificationIdFor(it.id) } + PENDING_NOTIFICATION_ID) - plan.activeIds
        staleIds.forEach { notificationManager?.cancel(it) }
        postedNotificationIds.clear()
        postedNotificationIds.addAll(activeIds)
        activeNotificationIds = activeIds
    }

    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private fun finish(params: JobParameters, jobs: List<DownloadJob>) {
        if (jobParameters !== params) return
        jobParameters = null
        releaseWakeLock()
        DownloadTransferRuntime.setTransferJobRunning(false)
        val notificationManager = getSystemService(NotificationManager::class.java)
        jobs.forEach { DownloadNotifications.cancelPaused(this, it.id) }
        val paused = jobs.filter { it.state == JobState.PAUSED }
        val allKnownIds = (postedNotificationIds + jobs.map { notificationIdFor(it.id) } + PENDING_NOTIFICATION_ID).toSet()
        allKnownIds.forEach { notificationManager?.cancel(it) }
        // If a job paused concurrently as the transfer job stopped, keep one classic notification per paused job.
        paused.forEach { job ->
            runCatching {
                notificationManager?.notify(notificationIdFor(job.id), DownloadNotifications.buildPaused(this, job))
            }
        }
        postedNotificationIds.clear()
        postedNotificationIds.addAll(paused.map { notificationIdFor(it.id) })
        activeNotificationIds = emptyList()
        notificationThrottle.reset()
        jobFinished(params, false)
        jobScope?.cancel()
        jobScope = null
    }

    // A fixed timeout would cut off long transfers; the lock is bounded by job end instead
    // and always released in onStopJob/onDestroy.
    @SuppressLint("WakelockTimeout")
    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        wakeLock = getSystemService(PowerManager::class.java)
            ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG)
            ?.apply {
                setReferenceCounted(false)
                acquire()
            }
    }

    private fun releaseWakeLock() {
        runCatching {
            wakeLock?.takeIf { it.isHeld }?.release()
        }
        wakeLock = null
    }

    private companion object {
        const val WAKE_LOCK_TAG = "VRKA:downloadTransfer"
        const val REFRESH_INTERVAL_MS = NotificationUpdateThrottle.DEFAULT_INTERVAL_MS
    }
}
