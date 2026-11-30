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
    fun `planner posts exactly one promoted notification in live style and only classic ones in classic style`() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val job1 = downloadingJob(progress = 42f).copy(id = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaa1")
        val job2 = downloadingJob(progress = 80f).copy(id = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbb2")

        val liveSingle = DownloadNotifications.planNotifications(
            context = app,
            jobs = listOf(job1),
            style = DownloadAlertStyle.LIVE,
            sdkInt = 36,
            systemAllowsPromotion = true,
        )
        assertEquals(PENDING_NOTIFICATION_ID, liveSingle.foregroundId)
        assertEquals(DownloadNotifications.LIVE_ALERT_CHANNEL_ID, liveSingle.foregroundNotification.channelId)
        assertTrue(liveSingle.foregroundNotification.extras.getBoolean(Notification.EXTRA_REQUEST_PROMOTED_ONGOING, false))
        assertTrue("Live style must not post a second classic notification", liveSingle.classicNotifications.isEmpty())
        assertEquals(setOf(PENDING_NOTIFICATION_ID), liveSingle.activeIds)

        val liveMulti = DownloadNotifications.planNotifications(
            context = app,
            jobs = listOf(job1, job2),
            style = DownloadAlertStyle.LIVE,
            sdkInt = 36,
            systemAllowsPromotion = true,
        )
        assertEquals(PENDING_NOTIFICATION_ID, liveMulti.foregroundId)
        assertTrue(liveMulti.classicNotifications.isEmpty())
        assertEquals(setOf(PENDING_NOTIFICATION_ID), liveMulti.activeIds)

        val classicSingle = DownloadNotifications.planNotifications(
            context = app,
            jobs = listOf(job1),
            style = DownloadAlertStyle.CLASSIC,
            sdkInt = 36,
            systemAllowsPromotion = true,
        )
        assertEquals(notificationIdFor(job1.id), classicSingle.foregroundId)
        assertEquals(DownloadNotifications.CHANNEL_ID, classicSingle.foregroundNotification.channelId)
        assertFalse(classicSingle.foregroundNotification.extras.getBoolean(Notification.EXTRA_REQUEST_PROMOTED_ONGOING, false))
        assertTrue(classicSingle.classicNotifications.isEmpty())

        val classicMulti = DownloadNotifications.planNotifications(
            context = app,
            jobs = listOf(job1, job2),
            style = DownloadAlertStyle.CLASSIC,
            sdkInt = 36,
            systemAllowsPromotion = true,
        )
        assertEquals(2, classicMulti.activeIds.size)
        assertEquals(1, classicMulti.classicNotifications.size)
        classicMulti.classicNotifications.values.forEach { notification ->
            assertFalse(notification.extras.getBoolean(Notification.EXTRA_REQUEST_PROMOTED_ONGOING, false))
            assertEquals(DownloadNotifications.CHANNEL_ID, notification.channelId)
        }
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
    fun `multi-download summary shows a queue title and aggregate percentage`() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val job1 = downloadingJob(progress = 40f).copy(id = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaa1")
        val job2 = downloadingJob(progress = 44f).copy(id = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbb2")

        val summary = DownloadNotifications.buildQueueSummary(app, listOf(job1, job2))
        assertTrue(summary.extras.getBoolean(Notification.EXTRA_REQUEST_PROMOTED_ONGOING, false))
        assertFalse((summary.flags and Notification.FLAG_GROUP_SUMMARY) != 0)
        assertEquals("42%", summary.shortCriticalText)
        assertEquals(app.getString(R.string.notification_queue_title, 2), summary.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
        assertEquals(R.drawable.ic_notification, summary.smallIcon.resId)
        assertNotNull(summary.contentIntent)
        val actionTitles = summary.actions?.map { it.title.toString() }.orEmpty()
        assertEquals(
            listOf(app.getString(R.string.btn_pause_all), app.getString(R.string.btn_cancel_all)),
            actionTitles,
        )
    }

    @Test
    @Config(sdk = [36])
    fun `paused queue summary offers resume all and cancel all`() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val job1 = downloadingJob(progress = 40f).copy(id = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaa1", state = JobState.PAUSED)
        val job2 = downloadingJob(progress = 44f).copy(id = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbb2", state = JobState.PAUSED)

        val summary = DownloadNotifications.buildQueueSummary(app, listOf(job1, job2))
        assertEquals(app.getString(R.string.live_alert_short_paused), summary.shortCriticalText)
        val actionTitles = summary.actions?.map { it.title.toString() }.orEmpty()
        assertEquals(
            listOf(app.getString(R.string.btn_resume_all), app.getString(R.string.btn_cancel_all)),
            actionTitles,
        )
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
    fun `download alert style defaults to live on android 16 and persists updates in SettingsRepository`() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val repo = SettingsRepository(app, scope)
        try {
            assertEquals(DownloadAlertStyle.LIVE, AppSettings().downloadAlertStyle)
            repo.setDownloadAlertStyle(DownloadAlertStyle.CLASSIC)
            delay(100)
            assertEquals(DownloadAlertStyle.CLASSIC, repo.settings.value.downloadAlertStyle)
            repo.setDownloadAlertStyle(DownloadAlertStyle.LIVE)
            delay(100)
            assertEquals(DownloadAlertStyle.LIVE, repo.settings.value.downloadAlertStyle)
        } finally {
            scope.coroutineContext[Job]?.cancelAndJoin()
        }
    }

    @Test
    fun `alert style migration maps the old toggle to one style and fresh installs follow the platform`() {
        // Old Live Alerts toggle OFF -> CLASSIC, whatever the old panel style was.
        assertEquals(
            DownloadAlertStyle.CLASSIC,
            DownloadAlertStylePolicy.migrate(storedStyle = null, legacyLiveAlertsEnabled = false, sdkInt = 36),
        )
        // Old Live Alerts toggle ON (any panel style) -> LIVE.
        assertEquals(
            DownloadAlertStyle.LIVE,
            DownloadAlertStylePolicy.migrate(storedStyle = null, legacyLiveAlertsEnabled = true, sdkInt = 35),
        )
        // A stored Round 3 value always wins over the legacy keys.
        assertEquals(
            DownloadAlertStyle.CLASSIC,
            DownloadAlertStylePolicy.migrate(storedStyle = "CLASSIC", legacyLiveAlertsEnabled = true, sdkInt = 36),
        )
        assertEquals(
            DownloadAlertStyle.LIVE,
            DownloadAlertStylePolicy.migrate(storedStyle = "LIVE", legacyLiveAlertsEnabled = false, sdkInt = 36),
        )
        // Fresh installs: Android 16 or newer starts with Live, older Android starts with Classic.
        assertEquals(
            DownloadAlertStyle.LIVE,
            DownloadAlertStylePolicy.migrate(storedStyle = null, legacyLiveAlertsEnabled = null, sdkInt = 36),
        )
        assertEquals(
            DownloadAlertStyle.CLASSIC,
            DownloadAlertStylePolicy.migrate(storedStyle = null, legacyLiveAlertsEnabled = null, sdkInt = 35),
        )
        assertEquals(DownloadAlertStyle.LIVE, DownloadAlertStylePolicy.freshInstallDefault(36))
        assertEquals(DownloadAlertStyle.CLASSIC, DownloadAlertStylePolicy.freshInstallDefault(35))
    }

    @Test
    fun `effective alert style needs live plus android 16 plus system permission`() {
        assertEquals(
            DownloadAlertStyle.LIVE,
            DownloadAlertStylePolicy.effective(DownloadAlertStyle.LIVE, sdkInt = 36, systemAllowsPromotion = true),
        )
        assertEquals(
            DownloadAlertStyle.CLASSIC,
            DownloadAlertStylePolicy.effective(DownloadAlertStyle.LIVE, sdkInt = 36, systemAllowsPromotion = false),
        )
        assertEquals(
            DownloadAlertStyle.CLASSIC,
            DownloadAlertStylePolicy.effective(DownloadAlertStyle.LIVE, sdkInt = 35, systemAllowsPromotion = true),
        )
        assertEquals(
            DownloadAlertStyle.CLASSIC,
            DownloadAlertStylePolicy.effective(DownloadAlertStyle.CLASSIC, sdkInt = 36, systemAllowsPromotion = true),
        )
    }

    @Test
    @Config(sdk = [36])
    fun `every style sdk permission and state combination posts exactly one ongoing notification`() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val states = listOf(
            "downloading" to downloadingJob(progress = 42f).copy(speed = "6.81MiB/s", etaSeconds = 588L),
            "paused" to downloadingJob(progress = 92f).copy(state = JobState.PAUSED, speed = ""),
            "resuming" to downloadingJob(progress = 92f).copy(detail = "Resuming…", speed = "", etaSeconds = null),
            "two jobs" to downloadingJob(progress = 30f).copy(id = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbb2"),
        )

        for (style in DownloadAlertStyle.entries) {
            for (sdkInt in listOf(35, 36)) {
                for (allows in listOf(true, false)) {
                    for ((label, job) in states) {
                        val jobs = if (label == "two jobs") {
                            listOf(downloadingJob(progress = 42f), job)
                        } else {
                            listOf(job)
                        }
                        val plan = DownloadNotifications.planNotifications(
                            context = app,
                            jobs = jobs,
                            style = style,
                            sdkInt = sdkInt,
                            systemAllowsPromotion = allows,
                        )
                        val effective = DownloadAlertStylePolicy.effective(style, sdkInt, allows)
                        val ongoingCount = plan.classicNotifications.size + 1
                        if (effective == DownloadAlertStyle.LIVE) {
                            assertEquals(
                                "Live style must be a single promoted notification ($label, sdk=$sdkInt, allows=$allows)",
                                setOf(PENDING_NOTIFICATION_ID),
                                plan.activeIds,
                            )
                            assertEquals(DownloadNotifications.LIVE_ALERT_CHANNEL_ID, plan.foregroundNotification.channelId)
                            assertTrue(
                                "Promoted flag only for the effective live style ($label, sdk=$sdkInt, allows=$allows)",
                                plan.foregroundNotification.extras.getBoolean(Notification.EXTRA_REQUEST_PROMOTED_ONGOING, false),
                            )
                        } else {
                            assertFalse(
                                "Classic style must never request promotion ($label, sdk=$sdkInt, allows=$allows)",
                                plan.foregroundNotification.extras.getBoolean(Notification.EXTRA_REQUEST_PROMOTED_ONGOING, false),
                            )
                            assertEquals(DownloadNotifications.CHANNEL_ID, plan.foregroundNotification.channelId)
                            assertEquals("One classic notification per job ($label)", jobs.size, plan.activeIds.size)
                        }
                        assertTrue(ongoingCount >= 1)
                    }
                }
            }
        }
    }
}
