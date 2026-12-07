package com.mvrk.vrka

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DownloadNotificationTest {
    @Test
    fun notificationIdsAreStablePerJob() {
        val id = notificationIdFor("job-alpha")

        assertEquals(id, notificationIdFor("job-alpha"))
        assertTrue(id in NOTIFICATION_ID_BASE..(NOTIFICATION_ID_BASE + 0xFFFF))
        assertNotEquals(PENDING_NOTIFICATION_ID, id)
        assertNotEquals(INTERRUPTED_NOTIFICATION_ID, id)
        assertNotEquals(DOWNLOAD_TRANSFER_JOB_ID, id)
    }

    @Test
    fun differentJobsGetDifferentNotificationIds() {
        val ids = listOf("job-alpha", "job-beta", "job-gamma", "share-42")
            .map(::notificationIdFor)

        assertEquals(ids.size, ids.toSet().size)
    }

    @Test
    fun completionNotificationIdentityIsOutsideTheActiveTransferIds() {
        val id = DownloadNotifications.COMPLETION_NOTIFICATION_ID

        assertTrue(id !in NOTIFICATION_ID_BASE..(NOTIFICATION_ID_BASE + 0xFFFF))
        assertNotEquals(PENDING_NOTIFICATION_ID, id)
        assertNotEquals(INTERRUPTED_NOTIFICATION_ID, id)
        assertNotEquals(DOWNLOAD_TRANSFER_JOB_ID, id)
        assertNotEquals(DownloadNotifications.CHANNEL_ID, DownloadNotifications.COMPLETION_CHANNEL_ID)
    }

    @Test
    fun completionTagsAreStableAndDistinctPerJob() {
        val alpha = DownloadNotifications.completionTagFor("job-alpha")

        assertEquals(alpha, DownloadNotifications.completionTagFor("job-alpha"))
        assertNotEquals(alpha, DownloadNotifications.completionTagFor("job-beta"))
        assertTrue(alpha.isNotBlank())
    }

    @Test
    fun progressIsDeterminateOnlyWhileTransferring() {
        assertEquals(42, determinateProgressPercent(JobState.DOWNLOADING, 42.7f))
        assertEquals(100, determinateProgressPercent(JobState.DOWNLOADING, 150f))
        assertEquals(0, determinateProgressPercent(JobState.DOWNLOADING, 0.4f))
        assertEquals(null, determinateProgressPercent(JobState.DOWNLOADING, 0f))
        assertEquals(null, determinateProgressPercent(JobState.PREPARING, 30f))
        assertEquals(null, determinateProgressPercent(JobState.POSTPROCESSING, 99f))
        assertEquals(null, determinateProgressPercent(JobState.DOWNLOADING, -5f))
        assertEquals(null, determinateProgressPercent(JobState.DOWNLOADING, Float.NaN))
        assertEquals(null, determinateProgressPercent(JobState.DOWNLOADING, Float.POSITIVE_INFINITY))
    }

    @Test
    fun pausedJobAlwaysProducesDeterminateStaticProgressPercent() {
        val pausedProgress = DownloadJob(
            id = "paused-17",
            request = DownloadRequest(url = "https://video.example.test/v.mp4"),
            state = JobState.PAUSED,
            progress = 17.8f,
        )
        assertEquals(17, determinateProgressPercent(pausedProgress))

        val pausedBytes = DownloadJob(
            id = "paused-bytes",
            request = DownloadRequest(url = "https://video.example.test/v2.mp4"),
            state = JobState.PAUSED,
            progress = 0f,
            downloadedBytes = 170L,
            reportedTotalBytes = 1000L,
        )
        assertEquals(17, determinateProgressPercent(pausedBytes))

        val pausedZero = DownloadJob(
            id = "paused-zero",
            request = DownloadRequest(url = "https://video.example.test/v3.mp4"),
            state = JobState.PAUSED,
            progress = 0f,
        )
        assertEquals(0, determinateProgressPercent(pausedZero))
    }
}
