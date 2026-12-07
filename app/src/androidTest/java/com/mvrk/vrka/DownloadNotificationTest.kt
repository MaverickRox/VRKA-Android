package com.mvrk.vrka

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.ParcelFileDescriptor
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.mvrk.vrka.engine.JobStateGuard
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Runtime contract for download notifications on the connected emulator. Verifies what the
 * platform [NotificationManager] stores for both Classic and Android 16+ Live Alert modes,
 * as well as pause/resume determinism and per-job notification isolation.
 */
@RunWith(AndroidJUnit4::class)
class DownloadNotificationTest {
    private val context: Context
        get() = InstrumentationRegistry.getInstrumentation().targetContext

    private fun job(
        progress: Float,
        state: JobState,
        id: String = "notification-contract",
        title: String = "Test clip",
        downloadedBytes: Long = 16L * 1024 * 1024,
        totalBytes: Long = 48L * 1024 * 1024,
        speed: String = if (state == JobState.DOWNLOADING) "2.5 MB/s" else "",
        stateGeneration: Long = 1L,
    ) = DownloadJob(
        id = id,
        request = DownloadRequest(url = "https://example.test/video.mp4"),
        state = state,
        title = title,
        progress = progress,
        downloadedBytes = downloadedBytes,
        reportedTotalBytes = totalBytes,
        reportedTotalIsExact = true,
        speed = speed,
        stateGeneration = stateGeneration,
    )

    @Test
    fun downloadingNotificationIsDeterminateAndOngoing() {
        DownloadNotifications.ensureChannel(context)
        val classic = DownloadNotifications.build(
            context,
            job(33f, JobState.DOWNLOADING),
            liveAlertsEnabled = false,
        )

        assertEquals(DownloadNotifications.CHANNEL_ID, classic.channelId)
        assertEquals("Test clip", classic.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
        assertEquals(
            localizedJobStateLabel(context, JobState.DOWNLOADING),
            classic.extras.getCharSequence(Notification.EXTRA_SUB_TEXT).toString(),
        )
        assertEquals(Notification.CATEGORY_PROGRESS, classic.category)
        assertTrue(classic.flags and Notification.FLAG_ONGOING_EVENT != 0)
        assertEquals(33, classic.extras.getInt(Notification.EXTRA_PROGRESS))
        assertEquals(100, classic.extras.getInt(Notification.EXTRA_PROGRESS_MAX))
        assertFalse(classic.extras.getBoolean(Notification.EXTRA_PROGRESS_INDETERMINATE))
        assertNull(classic.contentView)
        assertNull(classic.getGroup())
        assertNotNull(classic.smallIcon)
        assertEquals("Pause and Cancel actions must stay available", 2, classic.actions.size)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA) {
            val live = DownloadNotifications.build(
                context,
                job(33f, JobState.DOWNLOADING),
                liveAlertsEnabled = true,
            )
            assertEquals(DownloadNotifications.LIVE_ALERT_CHANNEL_ID, live.channelId)
            assertEquals("Test clip", live.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
            assertTrue(live.extras.getBoolean(Notification.EXTRA_REQUEST_PROMOTED_ONGOING, false))
            assertEquals("33%", live.shortCriticalText.toString())
            assertEquals(33, live.extras.getInt(Notification.EXTRA_PROGRESS))
            assertFalse(live.extras.getBoolean(Notification.EXTRA_PROGRESS_INDETERMINATE))
            assertEquals(Notification.ProgressStyle::class.java.name, live.extras.getString(Notification.EXTRA_TEMPLATE))
            assertEquals("Live alert keeps Pause and Cancel actions", 2, live.actions.size)
        }
    }

    @Test
    fun channelIsVisibleButQuiet() {
        DownloadNotifications.ensureChannel(context)
        val manager = context.getSystemService(NotificationManager::class.java)
        val channel = manager.getNotificationChannel(DownloadNotifications.CHANNEL_ID)
        assertNotNull(channel)
        assertTrue(channel!!.importance > NotificationManager.IMPORTANCE_MIN)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val liveChannel = manager.getNotificationChannel(DownloadNotifications.LIVE_ALERT_CHANNEL_ID)
            assertNotNull(liveChannel)
            assertTrue(liveChannel!!.importance > NotificationManager.IMPORTANCE_MIN)
        }
    }

    @Test
    fun unknownProgressIsIndeterminateInsteadOfFakePercent() {
        DownloadNotifications.ensureChannel(context)
        val classicPreparing = DownloadNotifications.build(
            context,
            job(0f, JobState.PREPARING),
            liveAlertsEnabled = false,
        )
        assertTrue(classicPreparing.extras.getBoolean(Notification.EXTRA_PROGRESS_INDETERMINATE))

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA) {
            val livePreparing = DownloadNotifications.build(
                context,
                job(0f, JobState.PREPARING),
                liveAlertsEnabled = true,
            )
            assertTrue(livePreparing.extras.getBoolean(Notification.EXTRA_PROGRESS_INDETERMINATE))
        }
    }

    @Test
    fun classicStyleNeverRequestsPromotionAndLiveStyleRequestsItOnlyOnAndroid16Plus() {
        DownloadNotifications.ensureChannel(context)
        val classic = DownloadNotifications.build(
            context,
            job(33f, JobState.DOWNLOADING),
            liveAlertsEnabled = false,
        )

        assertFalse(classic.extras.containsKey("android.requestPromotedOngoing"))
        assertFalse(classic.extras.getBoolean(Notification.EXTRA_COLORIZED))
        assertEquals(0, classic.flags and Notification.FLAG_PROMOTED_ONGOING)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA) {
            assertFalse(
                "Classic notification opt-out must not expose promotable characteristics",
                classic.hasPromotableCharacteristics(),
            )
            val live = DownloadNotifications.build(
                context,
                job(33f, JobState.DOWNLOADING),
                liveAlertsEnabled = true,
            )
            assertTrue(live.extras.getBoolean(Notification.EXTRA_REQUEST_PROMOTED_ONGOING, false))
        }
    }

    @Test
    fun classicCarriesNoTrackerAndLiveUsesProgressStyleTracker() {
        DownloadNotifications.ensureChannel(context)
        val classic = DownloadNotifications.build(
            context,
            job(33f, JobState.DOWNLOADING),
            liveAlertsEnabled = false,
        )
        val classicKeys = classic.extras.keySet()
        Log.i(QA_TAG, "classic extras: $classicKeys")
        assertNull(
            "Classic notification must carry no tracker extra, got $classicKeys",
            classicKeys.firstOrNull { it.contains("tracker", ignoreCase = true) },
        )

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA) {
            val live = DownloadNotifications.build(
                context,
                job(33f, JobState.DOWNLOADING),
                liveAlertsEnabled = true,
            )
            val liveKeys = live.extras.keySet()
            Log.i(QA_TAG, "live extras: $liveKeys")
            assertTrue(
                "Live Alert ProgressStyle carries explicit transparent tracker icon",
                liveKeys.any { it.contains("tracker", ignoreCase = true) },
            )
        }
    }

    @Test
    fun promotionPermissionIsDeclaredForAndroid16AndClassicModeStaysUnpromoted() {
        val info = context.packageManager.getPackageInfo(
            context.packageName,
            PackageManager.GET_PERMISSIONS,
        )
        val requested = info.requestedPermissions?.toList().orEmpty()
        assertTrue(
            "POST_PROMOTED_NOTIFICATIONS must be declared for Android 16 Live Alerts, got $requested",
            requested.contains("android.permission.POST_PROMOTED_NOTIFICATIONS"),
        )
        val classicPlan = DownloadNotifications.planNotifications(
            context = context,
            jobs = listOf(job(45f, JobState.DOWNLOADING)),
            style = DownloadAlertStyle.CLASSIC,
            sdkInt = Build.VERSION_CODES.BAKLAVA,
            systemAllowsPromotion = true,
        )
        assertFalse(
            classicPlan.foregroundNotification.extras.getBoolean(Notification.EXTRA_REQUEST_PROMOTED_ONGOING, false),
        )
        assertEquals(DownloadNotifications.CHANNEL_ID, classicPlan.foregroundNotification.channelId)
    }

    @Test
    fun postingClassicPerJobKeepsIndependenceAndNeverPromotes() {
        assumeTrue(Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA)
        grantPostNotifications()
        val manager = context.getSystemService(NotificationManager::class.java)
        assumeTrue(
            "notifications are disabled for this test package",
            manager.areNotificationsEnabled(),
        )
        DownloadNotifications.ensureChannel(context)

        val jobA = job(40f, JobState.DOWNLOADING, id = "promotion-alpha")
        val jobB = job(60f, JobState.DOWNLOADING, id = "promotion-beta")
        val idA = notificationIdFor(jobA.id)
        val idB = notificationIdFor(jobB.id)
        assertTrue(idA != idB)

        try {
            manager.notify(idA, DownloadNotifications.build(context, jobA, liveAlertsEnabled = false))
            manager.notify(idB, DownloadNotifications.build(context, jobB, liveAlertsEnabled = false))

            val active = awaitActive(manager, idA, idB)
            assertEquals(40, active.getValue(idA).extras.getInt(Notification.EXTRA_PROGRESS))
            assertEquals(60, active.getValue(idB).extras.getInt(Notification.EXTRA_PROGRESS))

            for ((id, notification) in active) {
                Log.i(
                    QA_TAG,
                    "posted id=$id promotedFlag=${notification.flags and Notification.FLAG_PROMOTED_ONGOING}",
                )
                assertEquals(0, notification.flags and Notification.FLAG_PROMOTED_ONGOING)
                assertFalse(notification.extras.containsKey("android.requestPromotedOngoing"))
            }

            // Selected Live style aggregates active work under the single Live foreground ID without
            // spawning duplicate classic notifications when only one promoted summary is planned.
            val livePlan = DownloadNotifications.planNotifications(
                context = context,
                jobs = listOf(jobA, jobB),
                style = DownloadAlertStyle.LIVE,
                sdkInt = Build.VERSION_CODES.BAKLAVA,
                systemAllowsPromotion = true,
            )
            assertEquals(PENDING_NOTIFICATION_ID, livePlan.foregroundId)
            assertEquals(setOf(PENDING_NOTIFICATION_ID), livePlan.activeIds)
            assertTrue(livePlan.classicNotifications.isEmpty())
        } finally {
            manager.cancel(idA)
            manager.cancel(idB)
        }
    }

    @Test
    fun pausingSingleDownloadPostsOneDeterminateNotificationAndClearsDuplicateIds() {
        grantPostNotifications()
        val manager = context.getSystemService(NotificationManager::class.java)
        assumeTrue("notifications are disabled for this test package", manager.areNotificationsEnabled())
        DownloadNotifications.ensureChannel(context)

        val pausedJob = job(
            progress = 17f,
            state = JobState.PAUSED,
            id = "pause-single-contract",
            title = "Paused Clip",
            downloadedBytes = 17_000_000L,
            totalBytes = 100_000_000L,
            stateGeneration = 2L,
        )
        val expectedId = notificationIdFor(pausedJob.id)

        try {
            // Simulate a stale legacy paused tag + live alert ID before idle reconciliation runs.
            manager.notify(
                DownloadNotifications.pausedTagFor(pausedJob.id),
                DownloadNotifications.PAUSED_NOTIFICATION_ID,
                DownloadNotifications.buildPaused(context, pausedJob),
            )
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA) {
                manager.notify(
                    PENDING_NOTIFICATION_ID,
                    DownloadNotifications.build(context, pausedJob, liveAlertsEnabled = true),
                )
            }

            DownloadNotifications.reconcileIdlePausedNotifications(context, listOf(pausedJob))
            manager.cancel(PENDING_NOTIFICATION_ID)

            val active = awaitActive(manager, expectedId)
            val pausedNotif = active.getValue(expectedId)
            assertEquals(17, pausedNotif.extras.getInt(Notification.EXTRA_PROGRESS))
            assertEquals(100, pausedNotif.extras.getInt(Notification.EXTRA_PROGRESS_MAX))
            assertFalse(
                "Paused notification must stay determinate rather than indeterminate marquee",
                pausedNotif.extras.getBoolean(Notification.EXTRA_PROGRESS_INDETERMINATE),
            )
            val summaryText = pausedNotif.extras.getCharSequence(Notification.EXTRA_TEXT).toString()
            assertEquals(DownloadNotifications.classicSummaryLine(context, pausedJob), summaryText)
            assertTrue("Paused summary should begin with 17%, got $summaryText", summaryText.startsWith("17%"))
            assertFalse(
                "Duplicate PAUSED_NOTIFICATION_ID must be cancelled",
                manager.activeNotifications.any { it.id == DownloadNotifications.PAUSED_NOTIFICATION_ID },
            )
            assertFalse(
                "Queue Live Alert must not stay orphaned when no active transfer remains",
                manager.activeNotifications.any { it.id == PENDING_NOTIFICATION_ID },
            )
        } finally {
            manager.cancel(expectedId)
            manager.cancel(DownloadNotifications.pausedTagFor(pausedJob.id), DownloadNotifications.PAUSED_NOTIFICATION_ID)
            manager.cancel(PENDING_NOTIFICATION_ID)
        }
    }

    @Test
    fun pausedGuardRejectsLateDownloadingUpdateAndResumeRestoresActiveDeterminateProgress() {
        assertFalse(
            "Late worker progress update must not revert PAUSED back to DOWNLOADING",
            JobStateGuard.allowsStateChange(JobState.PAUSED, JobState.DOWNLOADING),
        )
        assertTrue(JobStateGuard.allowsStateChange(JobState.PAUSED, JobState.QUEUED))
        assertTrue(JobStateGuard.allowsStateChange(JobState.QUEUED, JobState.DOWNLOADING))

        val resumed = job(
            progress = 17f,
            state = JobState.DOWNLOADING,
            id = "pause-resume-contract",
            stateGeneration = 3L,
        )
        val classic = DownloadNotifications.build(context, resumed, liveAlertsEnabled = false)
        assertEquals(17, classic.extras.getInt(Notification.EXTRA_PROGRESS))
        assertFalse(classic.extras.getBoolean(Notification.EXTRA_PROGRESS_INDETERMINATE))

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA) {
            val live = DownloadNotifications.build(context, resumed, liveAlertsEnabled = true)
            assertEquals(17, live.extras.getInt(Notification.EXTRA_PROGRESS))
            assertEquals("17%", live.shortCriticalText.toString())
            assertFalse(live.extras.getBoolean(Notification.EXTRA_PROGRESS_INDETERMINATE))
        }
    }

    @Test
    fun completionAndCancellationUpdateOrRemoveOnlyTargetNotification() {
        grantPostNotifications()
        val manager = context.getSystemService(NotificationManager::class.java)
        assumeTrue("notifications are disabled for this test package", manager.areNotificationsEnabled())
        DownloadNotifications.ensureChannel(context)

        val jobA = job(40f, JobState.DOWNLOADING, id = "concurrent-a", title = "Clip A")
        val jobB = job(75f, JobState.DOWNLOADING, id = "concurrent-b", title = "Clip B")
        val idA = notificationIdFor(jobA.id)
        val idB = notificationIdFor(jobB.id)
        val completedTagA = DownloadNotifications.completionTagFor(jobA.id)

        try {
            manager.notify(idA, DownloadNotifications.build(context, jobA, liveAlertsEnabled = false))
            manager.notify(idB, DownloadNotifications.build(context, jobB, liveAlertsEnabled = false))
            awaitActive(manager, idA, idB)

            // Complete job A: cancel its active notification and post completion under completionTagFor.
            manager.cancel(idA)
            manager.notify(
                completedTagA,
                DownloadNotifications.COMPLETION_NOTIFICATION_ID,
                DownloadNotifications.buildCompleted(context, jobA.copy(state = JobState.DONE, progress = 100f)),
            )

            val deadline = System.currentTimeMillis() + 3_000L
            while (System.currentTimeMillis() < deadline) {
                val all = manager.activeNotifications
                val hasActiveA = all.any { it.id == idA }
                val hasCompletedA = all.any { it.id == DownloadNotifications.COMPLETION_NOTIFICATION_ID && it.tag == completedTagA }
                val activeB = all.firstOrNull { it.id == idB }?.notification
                if (!hasActiveA && hasCompletedA && activeB != null) {
                    assertEquals(75, activeB.extras.getInt(Notification.EXTRA_PROGRESS))
                    return
                }
                Thread.sleep(25L)
            }
            throw AssertionError("Expected job A completed and job B preserved; got ${manager.activeNotifications.map { it.id to it.tag }}")
        } finally {
            manager.cancel(idA)
            manager.cancel(idB)
            manager.cancel(completedTagA, DownloadNotifications.COMPLETION_NOTIFICATION_ID)
        }
    }

    @Test
    fun everyDownloadNotificationShowsOnlyTheLeftAppIcon() {
        DownloadNotifications.ensureChannel(context)
        val progressClassic = DownloadNotifications.build(context, job(33f, JobState.DOWNLOADING), liveAlertsEnabled = false)
        val completed = DownloadNotifications.buildCompleted(context, job(100f, JobState.DONE))
        val interrupted = DownloadNotifications.buildInterrupted(context)

        val variants = buildList {
            add("progressClassic" to progressClassic)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA) {
                add("progressLive" to DownloadNotifications.build(context, job(33f, JobState.DOWNLOADING), liveAlertsEnabled = true))
            }
            add("completed" to completed)
            add("interrupted" to interrupted)
        }
        variants.forEach { (label, notification) ->
            assertNull("$label: no right-side large logo", notification.getLargeIcon())
            assertNotNull("$label: the small icon must stay", notification.smallIcon)
            assertNull("$label: no custom RemoteViews", notification.contentView)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                assertEquals(
                    "$label: the small icon must be the static VRKA notification icon",
                    R.drawable.ic_notification,
                    notification.smallIcon.resId,
                )
            }
        }
    }

    /** [NotificationManager.notify] is asynchronous on some builds. */
    private fun awaitActive(
        manager: NotificationManager,
        vararg ids: Int,
    ): Map<Int, Notification> {
        val deadline = System.currentTimeMillis() + 3_000L
        while (true) {
            val active = manager.activeNotifications
                .filter { it.id in ids }
                .associate { it.id to it.notification }
            if (active.size == ids.size) return active
            if (System.currentTimeMillis() > deadline) {
                throw AssertionError("notifications $ids did not become active, got ${active.keys}")
            }
            Thread.sleep(25L)
        }
    }

    private fun grantPostNotifications() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        val permission = Manifest.permission.POST_NOTIFICATIONS
        if (context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED) return
        val descriptor = InstrumentationRegistry.getInstrumentation().uiAutomation
            .executeShellCommand("pm grant ${context.packageName} $permission")
        ParcelFileDescriptor.AutoCloseInputStream(descriptor).use { it.readBytes() }
    }

    private companion object {
        const val QA_TAG = "LiveUpdateQA"
    }
}
