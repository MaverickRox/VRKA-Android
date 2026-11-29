package com.mvrk.vrka

import android.app.Application
import android.app.Notification
import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

// Use plain Application so mixed SDK 34/36 notification tests do not spawn unawaited
// StorageRuntime background DB initialization across Robolectric native runtime sandboxes.
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class Android16LiveAlertTest {

    private fun downloadingJob(progress: Float = 64.4f) = DownloadJob(
        id = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa",
        request = DownloadRequest(
            url = "https://example.com/clip.mp4",
            mode = MediaMode.VIDEO,
            quality = VideoQuality.P1080,
        ),
        state = JobState.DOWNLOADING,
        title = "Sample Video",
        progress = progress,
        speed = "2.5 MB/s",
        etaSeconds = 12L,
    )

    @Test
    @Config(sdk = [36])
    fun `api 36 builds promoted ongoing ProgressStyle live alert with transparent tracker icon and purple segment`() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val job = downloadingJob(progress = 42.6f).copy(
            speed = "6.81MiB/s",
            etaSeconds = 588L,
        )

        val notification = DownloadNotifications.build(app, job, liveAlertsEnabled = true)

        assertTrue(DownloadNotifications.supportsLiveAlerts())
        assertEquals(DownloadNotifications.LIVE_ALERT_CHANNEL_ID, notification.channelId)
        assertTrue(
            "Android 16 live alert must request promoted ongoing placement",
            notification.extras.getBoolean(Notification.EXTRA_REQUEST_PROMOTED_ONGOING, false),
        )
        assertTrue((notification.flags and Notification.FLAG_ONGOING_EVENT) != 0)
        assertEquals("42%", notification.shortCriticalText)
        assertEquals(
            "ProgressStyle must be active so ColorOS renders the determinate progress bar",
            Notification.ProgressStyle::class.java.name,
            notification.extras.getString(Notification.EXTRA_TEMPLATE),
        )
        assertEquals(R.drawable.ic_notification, notification.smallIcon.resId)
        assertEquals("42% \u00B7 6.81 MiB/s \u00B7 9:48 left", notification.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
        assertNull(notification.extras.getCharSequence(Notification.EXTRA_SUB_TEXT))
        assertEquals(42, notification.extras.getInt(Notification.EXTRA_PROGRESS))
        assertFalse(notification.extras.getBoolean(Notification.EXTRA_PROGRESS_INDETERMINATE, true))
        assertNotNull("Explicit contentIntent must remain set", notification.contentIntent)
        val actionTitles = notification.actions?.map { it.title.toString() }.orEmpty()
        assertEquals(
            listOf(app.getString(R.string.btn_pause), app.getString(R.string.btn_cancel)),
            actionTitles,
        )
    }

    @Test
    @Config(sdk = [36])
    fun `api 36 honors disabled live alerts setting and uses classic non-promoted notification`() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val job = downloadingJob(progress = 50f)

        val notification = DownloadNotifications.build(app, job, liveAlertsEnabled = false)

        assertEquals(DownloadNotifications.CHANNEL_ID, notification.channelId)
        assertFalse(
            notification.extras.getBoolean(Notification.EXTRA_REQUEST_PROMOTED_ONGOING, false),
        )
        assertNull(notification.shortCriticalText)
        assertEquals(
            android.app.Notification.BigTextStyle::class.java.name,
            notification.extras.getString(Notification.EXTRA_TEMPLATE),
        )
        assertNotNull(notification.extras.getCharSequence(Notification.EXTRA_SUB_TEXT))
        assertTrue((notification.flags and Notification.FLAG_ONGOING_EVENT) != 0)
        assertEquals(R.drawable.ic_notification, notification.smallIcon.resId)
    }

    @Test
    @Config(sdk = [36])
    fun `two-role notification planner separates classic per-job shade items from promoted live alert by panel style`() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val job1 = downloadingJob(progress = 42f).copy(id = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaa1")
        val job2 = downloadingJob(progress = 80f).copy(id = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbb2")

        // Default Classic (recommended) mode posts 1 promoted live alert + classic v5.1.5 notification per job
        val classicPlanSingle = DownloadNotifications.planNotifications(
            context = app,
            activeJobs = listOf(job1),
            liveAlertsEnabled = true,
            panelStyle = NotificationPanelStyle.CLASSIC,
        )
        assertEquals(PENDING_NOTIFICATION_ID, classicPlanSingle.foregroundId)
        assertEquals(DownloadNotifications.LIVE_ALERT_CHANNEL_ID, classicPlanSingle.foregroundNotification.channelId)
        assertTrue(classicPlanSingle.foregroundNotification.extras.getBoolean(Notification.EXTRA_REQUEST_PROMOTED_ONGOING, false))
        assertEquals(1, classicPlanSingle.classicNotifications.size)
        val classicChild = classicPlanSingle.classicNotifications[notificationIdFor(job1.id)]!!
        assertEquals(DownloadNotifications.CHANNEL_ID, classicChild.channelId)
        assertFalse(classicChild.extras.getBoolean(Notification.EXTRA_REQUEST_PROMOTED_ONGOING, false))
        assertEquals(Notification.BigTextStyle::class.java.name, classicChild.extras.getString(Notification.EXTRA_TEMPLATE))

        // Live alert card mode avoids duplicate classic notification for a single active download
        val liveCardSingle = DownloadNotifications.planNotifications(
            context = app,
            activeJobs = listOf(job1),
            liveAlertsEnabled = true,
            panelStyle = NotificationPanelStyle.LIVE_ALERT_CARD,
        )
        assertEquals(PENDING_NOTIFICATION_ID, liveCardSingle.foregroundId)
        assertTrue(liveCardSingle.classicNotifications.isEmpty())

        // Multi-download always shows one promoted queue summary + per-job classic notifications
        val multiPlan = DownloadNotifications.planNotifications(
            context = app,
            activeJobs = listOf(job1, job2),
            liveAlertsEnabled = true,
            panelStyle = NotificationPanelStyle.LIVE_ALERT_CARD,
        )
        assertEquals(PENDING_NOTIFICATION_ID, multiPlan.foregroundId)
        assertEquals(2, multiPlan.classicNotifications.size)
    }

    @Test
    @Config(sdk = [34])
    fun `api below 36 preserves v5 1 5 notification layout with modern wolf icon and actions`() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val job = downloadingJob(progress = 80f)

        assertFalse(DownloadNotifications.supportsLiveAlerts())
        assertFalse(DownloadNotifications.canPostPromotedNotifications(app))
        val notification = DownloadNotifications.build(app, job, liveAlertsEnabled = true)

        assertFalse(
            notification.extras.getBoolean("android.requestPromotedOngoing", false),
        )
        assertEquals(
            android.app.Notification.BigTextStyle::class.java.name,
            notification.extras.getString(Notification.EXTRA_TEMPLATE),
        )
        assertEquals(R.drawable.ic_notification, notification.smallIcon.resId)
        assertNotNull(notification.extras.getCharSequence(Notification.EXTRA_SUB_TEXT))
        assertTrue((notification.flags and Notification.FLAG_ONGOING_EVENT) != 0)
        val actionTitles = notification.actions?.map { it.title.toString() }.orEmpty()
        assertEquals(
            listOf(app.getString(R.string.btn_pause), app.getString(R.string.btn_cancel)),
            actionTitles,
        )
        val fallbackSettings = DownloadNotifications.openPromotionSettingsIntent(app)
        assertEquals(Settings.ACTION_APP_NOTIFICATION_SETTINGS, fallbackSettings.action)
    }

    @Test
    @Config(sdk = [36])
    fun `live alert formatting uses space before unit, real middle dot, status only when non-downloading, and localized pill text`() {
        val app = ApplicationProvider.getApplicationContext<Application>()

        assertEquals("6.81 MiB/s", normalizeDownloadSpeedText("6.81MiB/s"))
        assertEquals("512 KiB/s", normalizeDownloadSpeedText("512KiB/s"))
        assertEquals("2.5 MB/s", normalizeDownloadSpeedText("2.5 MB/s"))

        val dlText = DownloadNotifications.buildLiveContentText(
            app,
            downloadingJob(progress = 42f).copy(speed = "6.81MiB/s", etaSeconds = 588L),
        )
        assertEquals("42% \u00B7 6.81 MiB/s \u00B7 9:48 left", dlText)
        assertFalse(dlText.contains("Downloading"))
        assertFalse(dlText.contains('\u2022'))

        val prep = downloadingJob(progress = 0f).copy(state = JobState.PREPARING, speed = "", etaSeconds = null)
        assertEquals(app.getString(R.string.live_alert_short_prep), DownloadNotifications.shortAlertText(app, prep))

        val paused = downloadingJob(progress = 37f).copy(state = JobState.PAUSED)
        assertEquals("37%", DownloadNotifications.shortAlertText(app, paused))
        assertTrue(DownloadNotifications.buildLiveContentText(app, paused).startsWith(app.getString(R.string.status_paused)))

        val pausedZero = downloadingJob(progress = 0f).copy(state = JobState.PAUSED)
        assertEquals(app.getString(R.string.live_alert_short_paused), DownloadNotifications.shortAlertText(app, pausedZero))

        val merging = downloadingJob(progress = 100f).copy(state = JobState.POSTPROCESSING, detail = "Merging")
        assertEquals(app.getString(R.string.status_merging), DownloadNotifications.buildLiveContentText(app, merging))

        val processing = downloadingJob(progress = 100f).copy(
            state = JobState.POSTPROCESSING,
            detail = "Processing",
            request = DownloadRequest(url = "https://example.com/a.mp3", mode = MediaMode.AUDIO),
        )
        assertEquals(app.getString(R.string.status_processing), DownloadNotifications.buildLiveContentText(app, processing))

        val waiting = downloadingJob(progress = 0f).copy(state = JobState.WAITING_FOR_USER)
        assertEquals(app.getString(R.string.status_waiting), DownloadNotifications.buildLiveContentText(app, waiting))

        val resumingAfterPause = downloadingJob(progress = 92f).copy(
            state = JobState.DOWNLOADING,
            detail = "Resuming…",
            speed = "",
            etaSeconds = null,
            downloadedBytes = 92_000L,
        )
        assertEquals(app.getString(R.string.status_resuming), DownloadNotifications.buildLiveContentText(app, resumingAfterPause))
        assertFalse(DownloadNotifications.buildLiveContentText(app, resumingAfterPause) == "92%")

        val playlistJob = downloadingJob(progress = 25f).copy(
            title = "playlist",
            playlistItemIndex = 3,
            playlistItemCount = 12,
        )
        assertEquals("Playlist \u00B7 3 of 12", DownloadNotifications.formatNotificationTitle(app, playlistJob))

        val namedPlaylistJob = playlistJob.copy(
            title = "Track Three",
            request = playlistJob.request.copy(playlistTitle = "Late Night Mix"),
        )
        assertEquals("Late Night Mix \u00B7 3 of 12", DownloadNotifications.formatNotificationTitle(app, namedPlaylistJob))
    }

    @Test
    @Config(sdk = [36])
    fun `multi-download summary promotes queue count and aggregate percentage while keeping per-job details`() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val job1 = downloadingJob(progress = 40f).copy(id = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaa1")
        val job2 = downloadingJob(progress = 44f).copy(id = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbb2")

        assertTrue(DownloadNotifications.shouldUsePromotedQueueSummary(activeCount = 2, liveAlertsEnabled = true))
        assertFalse(DownloadNotifications.shouldUsePromotedQueueSummary(activeCount = 1, liveAlertsEnabled = true))
        assertFalse(DownloadNotifications.shouldUsePromotedQueueSummary(activeCount = 2, liveAlertsEnabled = false))

        val summary = DownloadNotifications.buildQueueSummary(app, listOf(job1, job2))
        assertTrue(summary.extras.getBoolean(Notification.EXTRA_REQUEST_PROMOTED_ONGOING, false))
        assertFalse((summary.flags and Notification.FLAG_GROUP_SUMMARY) != 0)
        assertEquals("42%", summary.shortCriticalText)
        assertEquals("2 downloads \u00B7 42%", summary.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
        assertEquals(R.drawable.ic_notification, summary.smallIcon.resId)
        assertNotNull(summary.contentIntent)
    }

    @Test
    @Config(sdk = [36])
    fun `all VRKA notification builders use ic_notification modern wolf icon`() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val activeJob = downloadingJob(progress = 55f)
        val pausedJob = activeJob.copy(state = JobState.PAUSED)
        val doneJob = activeJob.copy(state = JobState.DONE, outputUris = listOf("content://media/external/downloads/99"))

        assertEquals(R.drawable.ic_notification, DownloadNotifications.build(app, activeJob, true).smallIcon.resId)
        assertEquals(R.drawable.ic_notification, DownloadNotifications.build(app, activeJob, false).smallIcon.resId)
        assertEquals(R.drawable.ic_notification, DownloadNotifications.buildPaused(app, pausedJob).smallIcon.resId)
        assertEquals(R.drawable.ic_notification, DownloadNotifications.buildCompleted(app, doneJob).smallIcon.resId)
        assertEquals(R.drawable.ic_notification, DownloadNotifications.buildInterrupted(app).smallIcon.resId)
        assertEquals(R.drawable.ic_notification, DownloadNotifications.buildQueueSummary(app, listOf(activeJob, pausedJob)).smallIcon.resId)
        assertEquals(
            R.drawable.ic_notification,
            com.mvrk.vrka.update.AppUpdateNotificationFactory.foregroundInfo(app, "5.2.0", 50).notification.smallIcon.resId,
        )
    }

    @Test
    fun `notification throttle limits updates to at most once per second on percent or state changes`() {
        val throttle = NotificationUpdateThrottle(minIntervalMs = 1_000L)
        val job10 = downloadingJob(progress = 10f)
        val job11 = downloadingJob(progress = 11f)
        val job11Later = downloadingJob(progress = 11.4f).copy(speed = "9.10 MiB/s")

        assertTrue("Initial notification always posts", throttle.shouldPost(listOf(job10), nowMs = 1_000L))
        assertFalse("Sub-second percent change is suppressed", throttle.shouldPost(listOf(job11), nowMs = 1_500L))
        assertTrue("Percent change at >=1s is allowed", throttle.shouldPost(listOf(job11), nowMs = 2_000L))
        assertFalse("Same integer percent at >=1s is suppressed", throttle.shouldPost(listOf(job11Later), nowMs = 3_500L))
        assertTrue("State change posts immediately", throttle.shouldPost(listOf(job11.copy(state = JobState.POSTPROCESSING)), nowMs = 3_600L))
    }

    @Test
    @Config(sdk = [36])
    fun `live alert toggle defaults to true and persists updates in SettingsRepository`() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val repo = SettingsRepository(app, scope)
        try {
            assertTrue(AppSettings().android16LiveAlertsEnabled)
            assertEquals(NotificationPanelStyle.CLASSIC, AppSettings().notificationPanelStyle)
            repo.setAndroid16LiveAlertsEnabled(false)
            repo.setNotificationPanelStyle(NotificationPanelStyle.LIVE_ALERT_CARD)
            delay(100)
            assertFalse(repo.settings.value.android16LiveAlertsEnabled)
            assertEquals(NotificationPanelStyle.LIVE_ALERT_CARD, repo.settings.value.notificationPanelStyle)
            repo.setAndroid16LiveAlertsEnabled(true)
            repo.setNotificationPanelStyle(NotificationPanelStyle.CLASSIC)
            delay(100)
            assertTrue(repo.settings.value.android16LiveAlertsEnabled)
            assertEquals(NotificationPanelStyle.CLASSIC, repo.settings.value.notificationPanelStyle)
        } finally {
            scope.coroutineContext[Job]?.cancelAndJoin()
        }
    }
}
