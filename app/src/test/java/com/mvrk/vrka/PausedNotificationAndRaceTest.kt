package com.mvrk.vrka

import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.mvrk.vrka.engine.JobStateGuard
import com.mvrk.vrka.storage.RoomStorageRepository
import com.mvrk.vrka.storage.VrkaDatabase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
class PausedNotificationAndRaceTest {

    private lateinit var app: Application
    private lateinit var testDir: File
    private lateinit var database: VrkaDatabase
    private lateinit var repository: RoomStorageRepository
    private lateinit var settingsState: MutableStateFlow<AppSettings>
    private lateinit var settings: SettingsRepository
    private lateinit var scope: CoroutineScope
    private lateinit var stagingRoot: File
    private lateinit var publisher: OutputPublisher
    private lateinit var dbName: String

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        Shadows.shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val nm = app.getSystemService(NotificationManager::class.java)
        Shadows.shadowOf(nm).setNotificationsEnabled(true)
        DownloadNotifications.ensureChannel(app)
        DownloadTransferRuntime.resetForTesting()

        dbName = "paused-notif-${System.nanoTime()}.db"
        testDir = File(app.cacheDir, "paused-notif-${System.nanoTime()}").apply { mkdirs() }
        val ops = PublicationJournalRecoveryTest.TestPublicationStorageOps(testDir)
        stagingRoot = File(testDir, "files/staging").apply { mkdirs() }
        settingsState = MutableStateFlow(
            AppSettings(
                outputTreeUri = "",
                saveLocationMode = SaveLocationMode.REMEMBER_LOCATION,
                concurrentDownloadsEnabled = false,
                multiConnectionEnabled = false,
                downloadAlertStyle = DownloadAlertStyle.LIVE,
            ),
        )
        settings = SettingsRepository(app, settingsState)
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        database = Room.databaseBuilder(app, VrkaDatabase::class.java, dbName)
            .addMigrations(VrkaDatabase.MIGRATION_1_2, VrkaDatabase.MIGRATION_2_3)
            .allowMainThreadQueries()
            .build()
        repository = RoomStorageRepository(database)
        publisher = OutputPublisher(app, settings, repository.publicationStore, ops)
    }

    @After
    fun tearDown() {
        DownloadTransferRuntime.resetForTesting()
        runBlocking { runCatching { scope.coroutineContext[Job]?.cancelAndJoin() } }
        runCatching { database.close() }
        val base = app.getDatabasePath(dbName)
        listOf("", "-wal", "-shm").forEach { File(base.absolutePath + it).delete() }
        testDir.deleteRecursively()
    }

    private fun buildManager(
        autoRecoverOnInit: Boolean = false,
        executor: suspend (DownloadJob, File) -> List<File>? = { _, _ -> emptyList() },
    ): VrkaDownloadManager = VrkaDownloadManager(
        context = app,
        settingsRepository = settings,
        scope = scope,
        customStore = repository.jobPersistence,
        customPublisher = publisher,
        customRepository = repository,
        customStagingRoot = stagingRoot,
        autoRecoverOnInit = autoRecoverOnInit,
        runtimeInitOverride = {},
        customDownloadExecutor = executor,
        streamValidationOverride = { _, _ -> },
    )

    private fun pausedSample(
        id: String = "11111111-1111-4111-8111-111111111111",
        progress: Float = 17.4f,
        downloadedBytes: Long? = 17_400_000L,
        reportedTotalBytes: Long? = 100_000_000L,
    ) = DownloadJob(
        id = id,
        request = DownloadRequest(
            url = "https://video.example.test/watch?v=17",
            mode = MediaMode.VIDEO,
            quality = VideoQuality.P1080,
        ),
        state = JobState.PAUSED,
        title = "Sample Paused Video",
        detail = "Paused",
        progress = progress,
        speed = "",
        etaSeconds = null,
        downloadedBytes = downloadedBytes,
        reportedTotalBytes = reportedTotalBytes,
    )

    @Test
    @Config(sdk = [36])
    fun pausedClassicAndLiveNotificationsAreDeterminateAndMatchPercentAt17AndZeroPercent() {
        val paused17 = pausedSample(progress = 17.4f)
        val live17 = DownloadNotifications.build(app, paused17, liveAlertsEnabled = true)
        assertEquals(17, live17.extras.getInt(Notification.EXTRA_PROGRESS))
        assertFalse(
            "Paused Live Alert must never be indeterminate",
            live17.extras.getBoolean(Notification.EXTRA_PROGRESS_INDETERMINATE, true),
        )
        assertEquals("17%", live17.shortCriticalText)
        assertTrue(live17.extras.getCharSequence(Notification.EXTRA_TEXT).toString().contains("17%"))

        val classic17 = DownloadNotifications.buildPaused(app, paused17)
        assertEquals(17, classic17.extras.getInt(Notification.EXTRA_PROGRESS))
        assertFalse(
            "Paused Classic notification must never use marquee indeterminate progress",
            classic17.extras.getBoolean(Notification.EXTRA_PROGRESS_INDETERMINATE, true),
        )
        assertEquals(app.getString(R.string.status_paused), classic17.extras.getCharSequence(Notification.EXTRA_SUB_TEXT).toString())
        assertTrue(classic17.extras.getCharSequence(Notification.EXTRA_TEXT).toString().contains("17%"))

        // Byte-derived percent when float progress is 0f
        val pausedBytesOnly = pausedSample(progress = 0f, downloadedBytes = 17L, reportedTotalBytes = 100L)
        assertEquals(17, pausedProgressPercent(pausedBytesOnly))
        assertEquals(17, DownloadNotifications.build(app, pausedBytesOnly, liveAlertsEnabled = true).extras.getInt(Notification.EXTRA_PROGRESS))
        assertEquals(17, DownloadNotifications.buildPaused(app, pausedBytesOnly).extras.getInt(Notification.EXTRA_PROGRESS))

        // Zero percent paused must still be static determinate (0/100, indeterminate=false)
        val pausedZero = pausedSample(progress = 0f, downloadedBytes = 0L, reportedTotalBytes = 0L)
        val liveZero = DownloadNotifications.build(app, pausedZero, liveAlertsEnabled = true)
        val classicZero = DownloadNotifications.buildPaused(app, pausedZero)
        assertEquals(0, liveZero.extras.getInt(Notification.EXTRA_PROGRESS))
        assertFalse(liveZero.extras.getBoolean(Notification.EXTRA_PROGRESS_INDETERMINATE, true))
        assertEquals(0, classicZero.extras.getInt(Notification.EXTRA_PROGRESS))
        assertFalse(classicZero.extras.getBoolean(Notification.EXTRA_PROGRESS_INDETERMINATE, true))
    }

    @Test
    @Config(sdk = [36])
    fun pauseCancelsLegacyPausedTagAndProducesSingleNotificationAccordingToStyle() {
        val nm = app.getSystemService(NotificationManager::class.java)
        val shadowNm = Shadows.shadowOf(nm)
        val pausedJob = pausedSample()

        // Simulate stale legacy PAUSED_NOTIFICATION_ID record leftover
        nm.notify(
            DownloadNotifications.pausedTagFor(pausedJob.id),
            DownloadNotifications.PAUSED_NOTIFICATION_ID,
            DownloadNotifications.buildPaused(app, pausedJob),
        )
        assertEquals(1, shadowNm.allNotifications.size)

        // When transfer job is running in LIVE mode, legacy paused record is cleaned up and
        // only the planned Live Alert exists.
        DownloadTransferRuntime.setTransferJobRunning(true)
        DownloadNotifications.reconcileIdlePausedNotifications(app, listOf(pausedJob))
        assertEquals(0, shadowNm.allNotifications.size)

        val livePlan = DownloadNotifications.planNotifications(
            context = app,
            jobs = listOf(pausedJob),
            style = DownloadAlertStyle.LIVE,
            sdkInt = 36,
            systemAllowsPromotion = true,
        )
        assertEquals(setOf(PENDING_NOTIFICATION_ID), livePlan.activeIds)
        assertTrue(livePlan.classicNotifications.isEmpty())
        assertEquals(DownloadNotifications.LIVE_ALERT_CHANNEL_ID, livePlan.foregroundNotification.channelId)

        // When idle (services stopped), reconcileIdlePausedNotifications posts single classic ID
        DownloadTransferRuntime.setTransferJobRunning(false)
        DownloadNotifications.reconcileIdlePausedNotifications(app, listOf(pausedJob))
        val posted = shadowNm.allNotifications
        assertEquals(1, posted.size)
        assertEquals(DownloadNotifications.CHANNEL_ID, posted.single().channelId)
        assertEquals(17, posted.single().extras.getInt(Notification.EXTRA_PROGRESS))
        assertFalse(posted.single().extras.getBoolean(Notification.EXTRA_PROGRESS_INDETERMINATE, true))
    }

    @Test
    fun delayedRunningOrProgressUpdatesCannotOverwritePausedState() = runBlocking {
        assertFalse(JobStateGuard.allowsStateChange(JobState.PAUSED, JobState.DOWNLOADING))
        assertFalse(JobStateGuard.allowsStateChange(JobState.PAUSED, JobState.PREPARING))
        assertFalse(JobStateGuard.allowsStateChange(JobState.PAUSED, JobState.POSTPROCESSING))
        assertFalse(JobStateGuard.allowsStateChange(JobState.PAUSED, JobState.FAILED))
        assertTrue(JobStateGuard.allowsStateChange(JobState.PAUSED, JobState.QUEUED))
        assertTrue(JobStateGuard.allowsStateChange(JobState.PAUSED, JobState.CANCELLED))

        val started = CountDownLatch(1)
        val allowContinue = CountDownLatch(1)
        val manager = buildManager { job, dir ->
            started.countDown()
            allowContinue.await(3, TimeUnit.SECONDS)
            listOf(File(dir, "unused-${job.id}.mp4"))
        }
        val enqueueResult = manager.enqueue(DownloadRequest(url = "https://video.example.test/race.mp4"))
        assertTrue(enqueueResult is EnqueueResult.Accepted)
        val jobId = (enqueueResult as EnqueueResult.Accepted).jobId
        assertTrue(started.await(5, TimeUnit.SECONDS))

        // Capture generation before pause and apply progress
        manager.mutate(persist = false) { list ->
            list.map { if (it.id == jobId) it.copy(state = JobState.DOWNLOADING, progress = 17f, speed = "4 MiB/s") else it }
        }
        val beforeGen = manager.jobs.value.first { it.id == jobId }.stateGeneration

        manager.pause(jobId)
        val pausedJob = manager.jobs.value.first { it.id == jobId }
        assertEquals(JobState.PAUSED, pausedJob.state)
        assertEquals(17f, pausedJob.progress)
        assertEquals("", pausedJob.speed)
        assertTrue(pausedJob.stateGeneration > beforeGen)
        allowContinue.countDown()

        // Simulate late asynchronous RUNNING / DOWNLOADING update guarded by JobStateGuard
        manager.mutate(persist = false) { list ->
            list.map { live ->
                if (live.id != jobId || !JobStateGuard.allowsStateChange(live.state, JobState.DOWNLOADING)) {
                    live
                } else {
                    live.copy(state = JobState.DOWNLOADING, progress = 88f, speed = "9 MiB/s")
                }
            }
        }
        delay(100)
        val afterRace = manager.jobs.value.first { it.id == jobId }
        assertEquals(JobState.PAUSED, afterRace.state)
        assertEquals(17f, afterRace.progress)
        assertEquals(pausedJob.stateGeneration, afterRace.stateGeneration)
        assertEquals("", afterRace.speed)
    }

    @Test
    @Config(sdk = [36])
    fun concurrentJobsKeepIndependentNotificationsWhenOneIsPausedAndRestored() = runBlocking {
        val pausedA = pausedSample(id = "aaaa1111-1111-4111-8111-111111111111", progress = 25f)
        val runningB = DownloadJob(
            id = "bbbb2222-2222-4222-8222-222222222222",
            request = DownloadRequest(url = "https://video.example.test/b.mp4"),
            state = JobState.DOWNLOADING,
            title = "Running Video B",
            progress = 75f,
            speed = "5 MiB/s",
            etaSeconds = 30L,
            downloadedBytes = 75_000_000L,
            reportedTotalBytes = 100_000_000L,
        )

        val classicPlan = DownloadNotifications.planNotifications(
            context = app,
            jobs = listOf(pausedA, runningB),
            style = DownloadAlertStyle.CLASSIC,
            sdkInt = 36,
            systemAllowsPromotion = true,
        )
        assertEquals(notificationIdFor(pausedA.id), classicPlan.foregroundId)
        assertEquals(setOf(notificationIdFor(pausedA.id), notificationIdFor(runningB.id)), classicPlan.activeIds)
        assertEquals(25, classicPlan.foregroundNotification.extras.getInt(Notification.EXTRA_PROGRESS))
        assertFalse(classicPlan.foregroundNotification.extras.getBoolean(Notification.EXTRA_PROGRESS_INDETERMINATE, true))
        val classicB = classicPlan.classicNotifications.getValue(notificationIdFor(runningB.id))
        assertEquals(75, classicB.extras.getInt(Notification.EXTRA_PROGRESS))
        assertEquals(app.getString(R.string.status_downloading), classicB.extras.getCharSequence(Notification.EXTRA_SUB_TEXT).toString())

        // Persist paused job A to Room and restore into fresh manager
        assertTrue(repository.saveJobs(listOf(pausedA), emptySet()).success)
        val restoredManager = buildManager(autoRecoverOnInit = true)
        val deadline = System.currentTimeMillis() + 5_000L
        while (restoredManager.jobs.value.isEmpty() && System.currentTimeMillis() < deadline) {
            delay(25)
        }
        val restored = restoredManager.jobs.value.firstOrNull { it.id == pausedA.id }
        assertEquals(JobState.PAUSED, restored?.state)
        assertEquals(25f, restored?.progress)
    }
}
