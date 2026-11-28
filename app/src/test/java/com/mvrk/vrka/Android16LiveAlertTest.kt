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

@RunWith(RobolectricTestRunner::class)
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
    fun `api 36 builds promoted ongoing ProgressStyle notification with short text and actions`() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val job = downloadingJob(progress = 64f)

        val notification = DownloadNotifications.build(app, job, liveAlertsEnabled = true)

        assertTrue(DownloadNotifications.supportsLiveAlerts())
        assertTrue(
            "Android 16 live alert must request promoted ongoing placement",
            notification.extras.getBoolean(Notification.EXTRA_REQUEST_PROMOTED_ONGOING, false),
        )
        assertTrue((notification.flags and Notification.FLAG_ONGOING_EVENT) != 0)
        assertEquals("64%", notification.shortCriticalText)
        assertEquals(
            Notification.ProgressStyle::class.java.name,
            notification.extras.getString(Notification.EXTRA_TEMPLATE),
        )
        assertNotNull("Explicit contentIntent must remain set", notification.contentIntent)
        val actionTitles = notification.actions?.map { it.title.toString() }.orEmpty()
        assertEquals(
            listOf(app.getString(R.string.btn_pause), app.getString(R.string.btn_cancel)),
            actionTitles,
        )
    }

    @Test
    @Config(sdk = [36])
    fun `api 36 honors disabled live alerts setting and uses standard notification`() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val job = downloadingJob(progress = 50f)

        val notification = DownloadNotifications.build(app, job, liveAlertsEnabled = false)

        assertFalse(
            notification.extras.getBoolean(Notification.EXTRA_REQUEST_PROMOTED_ONGOING, false),
        )
        assertNull(notification.shortCriticalText)
        assertTrue((notification.flags and Notification.FLAG_ONGOING_EVENT) != 0)
    }

    @Test
    @Config(sdk = [34])
    fun `api below 36 cleanly falls back to standard notification without crashing`() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val job = downloadingJob(progress = 80f)

        assertFalse(DownloadNotifications.supportsLiveAlerts())
        assertFalse(DownloadNotifications.canPostPromotedNotifications(app))
        val notification = DownloadNotifications.build(app, job, liveAlertsEnabled = true)

        assertFalse(
            notification.extras.getBoolean("android.requestPromotedOngoing", false),
        )
        assertTrue((notification.flags and Notification.FLAG_ONGOING_EVENT) != 0)
        val fallbackSettings = DownloadNotifications.openPromotionSettingsIntent(app)
        assertEquals(Settings.ACTION_APP_NOTIFICATION_SETTINGS, fallbackSettings.action)
    }

    @Test
    @Config(sdk = [36])
    fun `live alert toggle defaults to true and persists updates in SettingsRepository`() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val repo = SettingsRepository(app, scope)
        try {
            assertTrue(AppSettings().android16LiveAlertsEnabled)
            repo.setAndroid16LiveAlertsEnabled(false)
            delay(100)
            assertFalse(repo.settings.value.android16LiveAlertsEnabled)
            repo.setAndroid16LiveAlertsEnabled(true)
            delay(100)
            assertTrue(repo.settings.value.android16LiveAlertsEnabled)
        } finally {
            scope.coroutineContext[Job]?.cancelAndJoin()
        }
    }
}
