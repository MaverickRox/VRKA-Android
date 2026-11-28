package com.mvrk.vrka

import android.Manifest
import android.app.Application
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import com.mvrk.vrka.update.AppUpdateNotificationFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class MainActivityIntentSecurityTest {

    private lateinit var context: Application

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
    }

    @Test
    fun untrustedFallbackIntentWithNonUuidOrInactiveJobIsIgnoredAndStripped() {
        val activeUuid = UUID.randomUUID().toString()
        listOf("../staging/escape", "not-a-uuid", UUID.randomUUID().toString()).forEach { forgedId ->
            val intent = Intent(context, MainActivity::class.java).apply {
                putExtra(MainActivity.EXTRA_FALLBACK_JOB_ID, forgedId)
            }
            val decision = MainActivityIntentPolicy.evaluate(
                intent = intent,
                hasAnyJobs = true,
                hasRestorableUpdate = false,
                canShowFallback = { it == activeUuid },
            )
            assertNull("Forged or inactive fallback job ID must be ignored: $forgedId", decision.fallbackJobId)
            assertFalse(decision.openQueue)
            assertFalse(intent.hasExtra(MainActivity.EXTRA_FALLBACK_JOB_ID))
        }
    }

    @Test
    fun validFallbackUuidForActiveSessionOpensFallbackAndQueue() {
        val activeUuid = UUID.randomUUID().toString()
        val intent = Intent(context, MainActivity::class.java).apply {
            putExtra(MainActivity.EXTRA_FALLBACK_JOB_ID, activeUuid)
        }
        val decision = MainActivityIntentPolicy.evaluate(
            intent = intent,
            hasAnyJobs = true,
            hasRestorableUpdate = false,
            canShowFallback = { it == activeUuid },
        )
        assertEquals(activeUuid, decision.fallbackJobId)
        assertTrue(decision.openQueue)
        assertFalse(intent.hasExtra(MainActivity.EXTRA_FALLBACK_JOB_ID))
    }

    @Test
    fun openQueueExtraIsIgnoredWhenNoJobsExist() {
        val forgedIntent = Intent(context, MainActivity::class.java).apply {
            putExtra(MainActivity.EXTRA_OPEN_QUEUE, true)
        }
        val rejected = MainActivityIntentPolicy.evaluate(
            intent = forgedIntent,
            hasAnyJobs = false,
            hasRestorableUpdate = false,
            canShowFallback = { false },
        )
        assertFalse(rejected.openQueue)
        assertFalse(forgedIntent.hasExtra(MainActivity.EXTRA_OPEN_QUEUE))

        val validIntent = Intent(context, MainActivity::class.java).apply {
            putExtra(MainActivity.EXTRA_OPEN_QUEUE, true)
        }
        val accepted = MainActivityIntentPolicy.evaluate(
            intent = validIntent,
            hasAnyJobs = true,
            hasRestorableUpdate = false,
            canShowFallback = { false },
        )
        assertTrue(accepted.openQueue)
        assertFalse(validIntent.hasExtra(MainActivity.EXTRA_OPEN_QUEUE))
    }

    @Test
    fun openAppUpdateIntentRequiresRestorableUpdateAndClearsExtras() {
        val forged = Intent(MainActivity.ACTION_OPEN_APP_UPDATE).apply {
            putExtra(MainActivity.EXTRA_OPEN_APP_UPDATE, true)
        }
        val rejected = MainActivityIntentPolicy.evaluate(
            intent = forged,
            hasAnyJobs = false,
            hasRestorableUpdate = false,
            canShowFallback = { false },
        )
        assertFalse(rejected.restoreReadyUpdate)
        assertNull(forged.action)
        assertFalse(forged.hasExtra(MainActivity.EXTRA_OPEN_APP_UPDATE))

        val valid = Intent(MainActivity.ACTION_OPEN_APP_UPDATE).apply {
            putExtra(MainActivity.EXTRA_OPEN_APP_UPDATE, true)
        }
        val accepted = MainActivityIntentPolicy.evaluate(
            intent = valid,
            hasAnyJobs = false,
            hasRestorableUpdate = true,
            canShowFallback = { false },
        )
        assertTrue(accepted.restoreReadyUpdate)
        assertNull(valid.action)
        assertFalse(valid.hasExtra(MainActivity.EXTRA_OPEN_APP_UPDATE))
    }

    @Test
    fun notificationPendingIntentsAreExplicitAndImmutable() {
        Shadows.shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val job = DownloadJob(
            id = UUID.randomUUID().toString(),
            request = DownloadRequest(url = "https://example.com/v", mode = MediaMode.VIDEO),
            title = "Sample Video",
            state = JobState.DONE,
        )
        val completionNotification = DownloadNotifications.buildCompleted(context, job)
        val queuePending = completionNotification.contentIntent
        val shadowQueuePi = Shadows.shadowOf(queuePending)
        assertTrue((shadowQueuePi.flags and PendingIntent.FLAG_IMMUTABLE) != 0)
        assertEquals(MainActivity::class.java.name, shadowQueuePi.savedIntent.component?.className)

        AppUpdateNotificationFactory.notifyReady(context, "5.2.0")
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val posted = Shadows.shadowOf(nm).getNotification(AppUpdateNotificationFactory.READY_NOTIFICATION_ID)
        val shadowUpdatePi = Shadows.shadowOf(posted.contentIntent)
        assertTrue((shadowUpdatePi.flags and PendingIntent.FLAG_IMMUTABLE) != 0)
        assertEquals(MainActivity::class.java.name, shadowUpdatePi.savedIntent.component?.className)

        val downloadingJob = DownloadJob(
            id = UUID.randomUUID().toString(),
            request = DownloadRequest(url = "https://example.com/v2", mode = MediaMode.VIDEO),
            title = "Active Video",
            state = JobState.DOWNLOADING,
            progress = 42f,
        )
        val liveAlert = DownloadNotifications.build(context, downloadingJob, liveAlertsEnabled = true)
        val livePi = Shadows.shadowOf(liveAlert.contentIntent)
        assertTrue((livePi.flags and PendingIntent.FLAG_IMMUTABLE) != 0)
        assertEquals(MainActivity::class.java.name, livePi.savedIntent.component?.className)
        assertTrue(livePi.savedIntent.getBooleanExtra(MainActivity.EXTRA_OPEN_QUEUE, false))

        val queueSummary = DownloadNotifications.buildQueueSummary(
            context,
            listOf(downloadingJob, downloadingJob.copy(id = UUID.randomUUID().toString())),
        )
        val summaryPi = Shadows.shadowOf(queueSummary.contentIntent)
        assertTrue((summaryPi.flags and PendingIntent.FLAG_IMMUTABLE) != 0)
        assertEquals(MainActivity::class.java.name, summaryPi.savedIntent.component?.className)
        assertTrue(summaryPi.savedIntent.getBooleanExtra(MainActivity.EXTRA_OPEN_QUEUE, false))
    }
}
