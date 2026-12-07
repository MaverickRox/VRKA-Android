package com.mvrk.vrka.storage

import android.content.Context
import android.os.Build
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import com.mvrk.vrka.AppSettings
import com.mvrk.vrka.DownloadJob
import com.mvrk.vrka.DownloadRecovery
import com.mvrk.vrka.DownloadRecoveryAction
import com.mvrk.vrka.DownloadRequest
import com.mvrk.vrka.DownloadTransferRuntime
import com.mvrk.vrka.EnqueueResult
import com.mvrk.vrka.JobState
import com.mvrk.vrka.MediaMode
import com.mvrk.vrka.OutputPublisher
import com.mvrk.vrka.PublicationJournalRecoveryTest
import com.mvrk.vrka.SaveLocationMode
import com.mvrk.vrka.SettingsRepository
import com.mvrk.vrka.VideoQuality
import com.mvrk.vrka.VrkaDownloadManager
import com.mvrk.vrka.engine.MultiConnectionHttpDownloader
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CancellationException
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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.net.InetSocketAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.UPSIDE_DOWN_CAKE])
class PauseResumePersistenceTest {

    private lateinit var context: Context
    private lateinit var testDir: File
    private lateinit var ops: PublicationJournalRecoveryTest.TestPublicationStorageOps
    private lateinit var database: VrkaDatabase
    private lateinit var repository: RoomStorageRepository
    private lateinit var settingsState: MutableStateFlow<AppSettings>
    private lateinit var settings: SettingsRepository
    private lateinit var scope: CoroutineScope
    private lateinit var stagingRoot: File
    private lateinit var publisher: OutputPublisher
    private lateinit var dbName: String

    private fun deleteDb(name: String = dbName) {
        val base = context.getDatabasePath(name)
        listOf("", "-wal", "-shm").forEach { File(base.absolutePath + it).delete() }
    }

    private fun buildDb(name: String = dbName): VrkaDatabase =
        Room.databaseBuilder(context, VrkaDatabase::class.java, name)
            .addMigrations(VrkaDatabase.MIGRATION_1_2, VrkaDatabase.MIGRATION_2_3)
            .allowMainThreadQueries()
            .build()

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        dbName = "pause-resume-${System.nanoTime()}.db"
        deleteDb()
        DownloadTransferRuntime.resetForTesting()
        testDir = File(context.cacheDir, "pause-resume-${System.nanoTime()}").apply { mkdirs() }
        ops = PublicationJournalRecoveryTest.TestPublicationStorageOps(testDir)
        stagingRoot = File(testDir, "files/staging").apply { mkdirs() }
        settingsState = MutableStateFlow(
            AppSettings(
                outputTreeUri = "",
                saveLocationMode = SaveLocationMode.REMEMBER_LOCATION,
                concurrentDownloadsEnabled = false,
                maxConcurrentDownloads = 2,
                multiConnectionEnabled = false,
            ),
        )
        settings = SettingsRepository(context, settingsState)
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        database = buildDb()
        repository = RoomStorageRepository(database)
        publisher = OutputPublisher(context, settings, repository.publicationStore, ops)
    }

    @After
    fun tearDown() {
        DownloadTransferRuntime.resetForTesting()
        runBlocking { runCatching { scope.coroutineContext[Job]?.cancelAndJoin() } }
        runCatching { database.close() }
        deleteDb()
        testDir.deleteRecursively()
    }

    private fun buildManager(
        autoRecoverOnInit: Boolean = false,
        executor: suspend (DownloadJob, File) -> List<File>?,
    ): VrkaDownloadManager = VrkaDownloadManager(
        context = context,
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

    private suspend fun awaitCondition(timeoutMs: Long = 5_000L, predicate: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (predicate()) return true
            delay(25)
        }
        return predicate()
    }

    @Test
    fun `pause stops active job, retains staging, frees scheduler slot, and resumes to DONE`() = runBlocking {
        val jobAStarted = CountDownLatch(1)
        val allowFinish = AtomicBoolean(false)

        val manager = buildManager { job, dir ->
            if (job.request.url.contains("alpha")) {
                if (!allowFinish.get()) {
                    File(dir, "partial.bin.part").writeBytes(ByteArray(128))
                    jobAStarted.countDown()
                    while (!allowFinish.get()) {
                        delay(50)
                    }
                    throw CancellationException("paused")
                } else {
                    val out = File(dir, "media.mp4")
                    out.writeBytes(byteArrayOf(1, 2, 3, 4))
                    listOf(out)
                }
            } else {
                val out = File(dir, "media.mp4")
                out.writeBytes(byteArrayOf(5, 6, 7, 8))
                listOf(out)
            }
        }

        val resA = manager.enqueue(DownloadRequest("https://example.com/alpha", MediaMode.VIDEO, VideoQuality.P1080))
        val idA = (resA as EnqueueResult.Accepted).jobId
        assertTrue(jobAStarted.await(5, TimeUnit.SECONDS))

        val resB = manager.enqueue(DownloadRequest("https://example.com/beta", MediaMode.VIDEO, VideoQuality.P1080))
        val idB = (resB as EnqueueResult.Accepted).jobId

        // Job B is still QUEUED behind sequential Job A
        delay(100)
        assertEquals(JobState.QUEUED, manager.jobs.value.first { it.id == idB }.state)

        // Pause Job A -> state becomes PAUSED, staging remains, Job B finishes DONE
        manager.pause(idA)
        assertEquals(JobState.PAUSED, manager.jobs.value.first { it.id == idA }.state)
        assertTrue("Job B should complete after Job A pauses", awaitCondition {
            manager.jobs.value.first { it.id == idB }.state == JobState.DONE
        })
        assertTrue(File(stagingRoot, "$idA/partial.bin.part").exists())

        // Resume Job A -> transitions PAUSED -> QUEUED -> DONE
        allowFinish.set(true)
        manager.resume(idA)
        assertTrue("Job A should reach DONE on resume", awaitCondition {
            manager.jobs.value.first { it.id == idA }.state == JobState.DONE
        })
    }

    @Test
    fun `paused job survives process restart without auto-resuming or failing`() = runBlocking {
        val idA = "22222222-2222-4222-8222-222222222222"
        val pausedJob = DownloadJob(
            id = idA,
            request = DownloadRequest("https://example.com/paused", MediaMode.VIDEO, VideoQuality.P1080),
            state = JobState.PAUSED,
            title = "Paused Clip",
            detail = "Paused",
            progress = 42f,
            downloadedBytes = 1024L,
            reportedTotalBytes = 2048L,
            reportedTotalIsExact = true,
        )
        assertTrue(repository.saveJobs(listOf(pausedJob), setOf(idA)).success)
        val stagedPart = File(stagingRoot, "$idA/seg-0.part").apply {
            parentFile?.mkdirs()
            writeBytes(ByteArray(512))
        }
        assertEquals(DownloadRecoveryAction.KEEP_WAITING, DownloadRecovery.actionFor(pausedJob))

        DownloadTransferRuntime.markTransferJobInvoked()
        val manager = buildManager(autoRecoverOnInit = true) { _, _ -> emptyList() }
        delay(250)

        val restored = manager.jobs.value.firstOrNull { it.id == idA }
        assertNotNull(restored)
        assertEquals(JobState.PAUSED, restored!!.state)
        assertFalse(restored.state.isTerminal)
        assertFalse(restored.state.isForegroundWork)
        assertTrue("Staging part file must remain across restart while PAUSED", stagedPart.exists())
    }

    @Test
    fun `migration 2 to 3 adds download_segments table and cascades on job deletion`() = runBlocking {
        val v2DbName = "v2-upgrade-${System.nanoTime()}.db"
        deleteDb(v2DbName)
        try {
            val helper = FrameworkSQLiteOpenHelperFactory().create(
                SupportSQLiteOpenHelper.Configuration.builder(context)
                    .name(v2DbName)
                    .callback(object : SupportSQLiteOpenHelper.Callback(2) {
                        override fun onCreate(db: SupportSQLiteDatabase) {
                            db.execSQL("CREATE TABLE IF NOT EXISTS `jobs` (`id` TEXT NOT NULL, `request_json` TEXT NOT NULL, `state` TEXT NOT NULL, `title` TEXT NOT NULL, `detail` TEXT NOT NULL, `progress` REAL NOT NULL, `speed` TEXT NOT NULL, `eta_seconds` INTEGER, `downloaded_bytes` INTEGER, `estimated_total_bytes` INTEGER, `estimated_size_accuracy` TEXT NOT NULL, `reported_total_bytes` INTEGER, `reported_total_is_exact` INTEGER NOT NULL, `active_stream` TEXT, `playlist_item_index` INTEGER, `playlist_item_count` INTEGER, `actual_final_file_bytes` INTEGER, `created_at` INTEGER NOT NULL, `updated_at` INTEGER NOT NULL, `output_uris_json` TEXT NOT NULL, `error` TEXT NOT NULL, `attempt` INTEGER NOT NULL, `actual_resolution` TEXT, `runtime_name` TEXT NOT NULL, `runtime_version` TEXT NOT NULL, `subtitle_status` TEXT NOT NULL, `publish_started` INTEGER NOT NULL, `current_attempt_id` TEXT NOT NULL, `legacy_verification` TEXT NOT NULL, `recovery_required` INTEGER NOT NULL, `terminal_at` INTEGER, `commit_sequence` INTEGER NOT NULL, `version` INTEGER NOT NULL, `playlist_group_id` TEXT, PRIMARY KEY(`id`))")
                            db.execSQL("CREATE INDEX IF NOT EXISTS `index_jobs_state` ON `jobs` (`state`)")
                            db.execSQL("CREATE INDEX IF NOT EXISTS `index_jobs_updated_at` ON `jobs` (`updated_at`)")
                            db.execSQL("CREATE INDEX IF NOT EXISTS `index_jobs_recovery_required` ON `jobs` (`recovery_required`)")
                            db.execSQL("CREATE INDEX IF NOT EXISTS `index_jobs_playlist_group_id` ON `jobs` (`playlist_group_id`)")
                            db.execSQL("CREATE TABLE IF NOT EXISTS `attempts` (`attempt_id` TEXT NOT NULL, `job_id` TEXT NOT NULL, `attempt_number` INTEGER NOT NULL, `request_json` TEXT NOT NULL, `destination_tree_uri` TEXT, `status` TEXT NOT NULL, `started_at` INTEGER NOT NULL, `ended_at` INTEGER, `legacy_trust` TEXT NOT NULL, `version` INTEGER NOT NULL, PRIMARY KEY(`attempt_id`), FOREIGN KEY(`job_id`) REFERENCES `jobs`(`id`) ON UPDATE NO ACTION ON DELETE RESTRICT )")
                            db.execSQL("CREATE INDEX IF NOT EXISTS `index_attempts_job_id` ON `attempts` (`job_id`)")
                            db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_attempts_job_id_attempt_number` ON `attempts` (`job_id`, `attempt_number`)")
                            db.execSQL("CREATE TABLE IF NOT EXISTS `publication_batches` (`batch_id` TEXT NOT NULL, `job_id` TEXT NOT NULL, `attempt_id` TEXT NOT NULL, `total_outputs` INTEGER NOT NULL, `provider_type` TEXT NOT NULL, `destination_identity` TEXT NOT NULL, `status` TEXT NOT NULL, `legacy_ambiguous` INTEGER NOT NULL, `created_at` INTEGER NOT NULL, `updated_at` INTEGER NOT NULL, PRIMARY KEY(`batch_id`), FOREIGN KEY(`job_id`) REFERENCES `jobs`(`id`) ON UPDATE NO ACTION ON DELETE RESTRICT , FOREIGN KEY(`attempt_id`) REFERENCES `attempts`(`attempt_id`) ON UPDATE NO ACTION ON DELETE RESTRICT )")
                            db.execSQL("CREATE INDEX IF NOT EXISTS `index_publication_batches_job_id` ON `publication_batches` (`job_id`)")
                            db.execSQL("CREATE INDEX IF NOT EXISTS `index_publication_batches_attempt_id` ON `publication_batches` (`attempt_id`)")
                            db.execSQL("CREATE TABLE IF NOT EXISTS `publication_outputs` (`transaction_id` TEXT NOT NULL, `job_id` TEXT NOT NULL, `attempt_id` TEXT NOT NULL, `attempt_number` INTEGER NOT NULL, `batch_id` TEXT NOT NULL, `output_index` INTEGER NOT NULL, `total_outputs` INTEGER NOT NULL, `provider_type` TEXT NOT NULL, `destination_identity` TEXT NOT NULL, `pending_filename` TEXT NOT NULL, `final_filename` TEXT NOT NULL, `provider_uri` TEXT, `provider_document_id` TEXT, `staging_key` TEXT, `expected_size_bytes` INTEGER NOT NULL, `expected_sha256` TEXT, `observed_sha256` TEXT, `copied_bytes` INTEGER NOT NULL, `verification_level` TEXT NOT NULL, `provider_capabilities_json` TEXT, `phase` TEXT NOT NULL, `status` TEXT NOT NULL, `cleanup_state` TEXT NOT NULL, `error_message` TEXT, `created_at` INTEGER NOT NULL, `updated_at` INTEGER NOT NULL, `version` INTEGER NOT NULL, PRIMARY KEY(`transaction_id`), FOREIGN KEY(`job_id`) REFERENCES `jobs`(`id`) ON UPDATE NO ACTION ON DELETE RESTRICT , FOREIGN KEY(`attempt_id`) REFERENCES `attempts`(`attempt_id`) ON UPDATE NO ACTION ON DELETE RESTRICT , FOREIGN KEY(`batch_id`) REFERENCES `publication_batches`(`batch_id`) ON UPDATE NO ACTION ON DELETE RESTRICT )")
                            db.execSQL("CREATE INDEX IF NOT EXISTS `index_publication_outputs_job_id` ON `publication_outputs` (`job_id`)")
                            db.execSQL("CREATE INDEX IF NOT EXISTS `index_publication_outputs_attempt_id` ON `publication_outputs` (`attempt_id`)")
                            db.execSQL("CREATE INDEX IF NOT EXISTS `index_publication_outputs_batch_id` ON `publication_outputs` (`batch_id`)")
                            db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_publication_outputs_batch_id_output_index` ON `publication_outputs` (`batch_id`, `output_index`)")
                            db.execSQL("CREATE INDEX IF NOT EXISTS `index_publication_outputs_provider_uri` ON `publication_outputs` (`provider_uri`)")
                            db.execSQL("CREATE INDEX IF NOT EXISTS `index_publication_outputs_status` ON `publication_outputs` (`status`)")
                            db.execSQL("CREATE TABLE IF NOT EXISTS `cleanup_tasks` (`id` TEXT NOT NULL, `job_id` TEXT, `attempt_id` TEXT, `transaction_id` TEXT, `resource_type` TEXT NOT NULL, `resource_identity` TEXT NOT NULL, `stage` TEXT NOT NULL, `retry_count` INTEGER NOT NULL, `next_retry_at` INTEGER NOT NULL, `last_error_class` TEXT, `last_error` TEXT, `dead_letter` INTEGER NOT NULL, `created_at` INTEGER NOT NULL, `updated_at` INTEGER NOT NULL, PRIMARY KEY(`id`))")
                            db.execSQL("CREATE INDEX IF NOT EXISTS `index_cleanup_tasks_job_id` ON `cleanup_tasks` (`job_id`)")
                            db.execSQL("CREATE INDEX IF NOT EXISTS `index_cleanup_tasks_next_retry_at` ON `cleanup_tasks` (`next_retry_at`)")
                            db.execSQL("CREATE INDEX IF NOT EXISTS `index_cleanup_tasks_dead_letter` ON `cleanup_tasks` (`dead_letter`)")
                            db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_cleanup_tasks_resource_type_resource_identity` ON `cleanup_tasks` (`resource_type`, `resource_identity`)")
                            db.execSQL("CREATE TABLE IF NOT EXISTS `migration_ledger` (`source_key` TEXT NOT NULL, `source_tag` TEXT NOT NULL, `sha256` TEXT NOT NULL, `status` TEXT NOT NULL, `total_records` INTEGER NOT NULL, `imported_records` INTEGER NOT NULL, `detail` TEXT, `updated_at` INTEGER NOT NULL, PRIMARY KEY(`source_key`))")
                            db.execSQL("CREATE TABLE IF NOT EXISTS `migration_records` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `source_key` TEXT NOT NULL, `source_row` INTEGER NOT NULL, `reason` TEXT NOT NULL, `raw_json` TEXT NOT NULL, `created_at` INTEGER NOT NULL)")
                            db.execSQL("CREATE INDEX IF NOT EXISTS `index_migration_records_source_key` ON `migration_records` (`source_key`)")
                            db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_migration_records_source_key_source_row_reason` ON `migration_records` (`source_key`, `source_row`, `reason`)")
                            db.execSQL("INSERT INTO jobs (id, request_json, state, title, detail, progress, speed, eta_seconds, downloaded_bytes, estimated_total_bytes, estimated_size_accuracy, reported_total_bytes, reported_total_is_exact, active_stream, playlist_item_index, playlist_item_count, actual_final_file_bytes, created_at, updated_at, output_uris_json, error, attempt, actual_resolution, runtime_name, runtime_version, subtitle_status, publish_started, current_attempt_id, legacy_verification, recovery_required, terminal_at, commit_sequence, version, playlist_group_id) VALUES ('v2-paused-job', '{\"url\":\"https://example.com/a.mp4\"}', 'PAUSED', 'Paused v2', 'Paused', 50.0, '', NULL, 512, 1024, 'EXACT', 1024, 1, NULL, NULL, NULL, NULL, 1000, 2000, '[]', '', 1, NULL, '', '', 'NONE', 0, 'v2-paused-job:attempt:1', 'VERIFIED', 0, NULL, 1, 1, NULL)")
                        }

                        override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) {}
                    })
                    .build(),
            )
            helper.writableDatabase.close()
            helper.close()

            val upgraded = buildDb(v2DbName)
            try {
                assertEquals(3, upgraded.openHelper.readableDatabase.version)
                val segStore = RoomDownloadSegmentStore(upgraded)
                segStore.replaceForJob(
                    "v2-paused-job",
                    listOf(
                        DownloadSegmentRecord(
                            jobId = "v2-paused-job",
                            segmentIndex = 0,
                            url = "https://example.com/a.mp4",
                            startByte = 0,
                            endByte = 1023,
                            downloadedBytes = 512,
                            totalBytes = 1024,
                            partFilename = "seg-0.part",
                        ),
                    ),
                )
                assertEquals(1, segStore.forJob("v2-paused-job").size)
                upgraded.jobDao().delete("v2-paused-job")
                assertTrue(segStore.forJob("v2-paused-job").isEmpty())
            } finally {
                upgraded.close()
            }
        } finally {
            deleteDb(v2DbName)
        }
    }

    @Test
    fun `direct http link uses multi-connection engine and falls back to ytdlp when range unsupported`() = runBlocking {
        val execPool = Executors.newCachedThreadPool()
        val payload = ByteArray(16 * 1024) { (it * 5).toByte() }
        val rangeHttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            executor = execPool
            createContext("/direct.mp4") { ex ->
                ex.responseHeaders.add("Accept-Ranges", "bytes")
                ex.responseHeaders.add("ETag", "\"etag-mgr\"")
                ex.responseHeaders.add("Content-Type", "video/mp4")
                if (ex.requestMethod == "HEAD") {
                    ex.responseHeaders.add("Content-Length", payload.size.toString())
                    ex.sendResponseHeaders(200, -1)
                    ex.close()
                    return@createContext
                }
                val bounds = ex.requestHeaders.getFirst("Range")!!.removePrefix("bytes=").split("-")
                val start = bounds[0].toInt()
                val end = bounds[1].toInt().coerceAtMost(payload.lastIndex)
                val slice = payload.copyOfRange(start, end + 1)
                ex.responseHeaders.add("Content-Range", "bytes $start-$end/${payload.size}")
                ex.sendResponseHeaders(206, slice.size.toLong())
                ex.responseBody.use { it.write(slice) }
            }
            createContext("/norange.mp4") { ex ->
                ex.responseHeaders.add("Content-Type", "video/mp4")
                if (ex.requestMethod == "HEAD") {
                    ex.sendResponseHeaders(405, -1)
                    ex.close()
                    return@createContext
                }
                val bytes = ByteArray(1024) { 9 }
                ex.sendResponseHeaders(200, bytes.size.toLong())
                ex.responseBody.use { it.write(bytes) }
            }
            start()
        }

        try {
            settingsState.value = settingsState.value.copy(
                multiConnectionEnabled = true,
                multiConnectionCount = 4,
            )
            val ytdlpFallbackCount = AtomicInteger(0)
            val manager = VrkaDownloadManager(
                context = context,
                settingsRepository = settings,
                scope = scope,
                customStore = repository.jobPersistence,
                customPublisher = publisher,
                customRepository = repository,
                customStagingRoot = stagingRoot,
                autoRecoverOnInit = false,
                runtimeInitOverride = {},
                customDownloadExecutor = { _, dir ->
                    ytdlpFallbackCount.incrementAndGet()
                    val out = File(dir, "media.mp4").apply { writeBytes(byteArrayOf(9, 8, 7)) }
                    listOf(out)
                },
                streamValidationOverride = { _, _ -> },
                customMultiConnectionDownloader = MultiConnectionHttpDownloader(
                    segmentStore = repository.segmentStore,
                    minBytesPerConnection = 1024L,
                    allowLoopbackForTest = true,
                ),
                allowMultiConnectionWithCustomExecutorForTesting = true,
            ).apply {
                allowLoopbackNetworkForTest = true
            }

            val directRes = manager.enqueue(
                DownloadRequest(
                    url = "http://127.0.0.1:${rangeHttpServer.address.port}/direct.mp4",
                    mode = MediaMode.VIDEO,
                    quality = VideoQuality.P1080,
                ),
            )
            val directId = (directRes as EnqueueResult.Accepted).jobId
            assertTrue("Direct multi-connection job should finish DONE", awaitCondition {
                manager.jobs.value.first { it.id == directId }.state == JobState.DONE
            })
            assertEquals("OkHttp", manager.jobs.value.first { it.id == directId }.runtimeName)
            assertEquals(0, ytdlpFallbackCount.get())

            val fallbackRes = manager.enqueue(
                DownloadRequest(
                    url = "http://127.0.0.1:${rangeHttpServer.address.port}/norange.mp4",
                    mode = MediaMode.VIDEO,
                    quality = VideoQuality.P1080,
                ),
            )
            val fallbackId = (fallbackRes as EnqueueResult.Accepted).jobId
            assertTrue("No-range link must fall back to yt-dlp and finish DONE", awaitCondition {
                manager.jobs.value.first { it.id == fallbackId }.state == JobState.DONE
            })
            assertEquals(1, ytdlpFallbackCount.get())
        } finally {
            rangeHttpServer.stop(0)
            execPool.shutdownNow()
        }
    }
}
