package com.mvrk.vrka.storage

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.mvrk.vrka.AppSettings
import com.mvrk.vrka.DownloadJob
import com.mvrk.vrka.DownloadRequest
import com.mvrk.vrka.DownloadRequestFactory
import com.mvrk.vrka.EnqueueResult
import com.mvrk.vrka.JobState
import com.mvrk.vrka.MediaMode
import com.mvrk.vrka.OutputPublisher
import com.mvrk.vrka.PublicationJournalRecoveryTest
import com.mvrk.vrka.ResumeCipherProvider
import com.mvrk.vrka.ResumeCredentialBundle
import com.mvrk.vrka.ResumeCredentialStore
import com.mvrk.vrka.SaveLocationMode
import com.mvrk.vrka.SettingsRepository
import com.mvrk.vrka.VideoQuality
import com.mvrk.vrka.VrkaDownloadManager
import com.mvrk.vrka.engine.MultiConnectionHttpDownloader
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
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
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class BrowserFallbackProvenanceRoutingTest {

    private class TestCipherProvider : ResumeCipherProvider {
        private val key: SecretKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        private val rng = SecureRandom()
        override fun encrypt(plaintext: ByteArray): ByteArray {
            val iv = ByteArray(12).also { rng.nextBytes(it) }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv))
            val body = cipher.doFinal(plaintext)
            return ByteArray(1 + 12 + body.size).apply {
                this[0] = 1
                System.arraycopy(iv, 0, this, 1, 12)
                System.arraycopy(body, 0, this, 13, body.size)
            }
        }
        override fun decrypt(ciphertext: ByteArray): ByteArray {
            val iv = ciphertext.copyOfRange(1, 13)
            val body = ciphertext.copyOfRange(13, ciphertext.size)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
            return cipher.doFinal(body)
        }
    }

    private lateinit var context: Context
    private lateinit var testDir: File
    private lateinit var database: VrkaDatabase
    private lateinit var repository: RoomStorageRepository
    private lateinit var ops: PublicationJournalRecoveryTest.TestPublicationStorageOps
    private lateinit var settingsState: MutableStateFlow<AppSettings>
    private lateinit var settings: SettingsRepository
    private lateinit var scope: CoroutineScope
    private lateinit var stagingRoot: File
    private lateinit var publisher: OutputPublisher
    private lateinit var credStore: ResumeCredentialStore

    @Before
    fun setup() {
        context = ApplicationProvider.getApplicationContext()
        testDir = File(context.cacheDir, "bf-routing-${System.nanoTime()}").apply { mkdirs() }
        database = Room.inMemoryDatabaseBuilder(context, VrkaDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        repository = RoomStorageRepository(database)
        ops = PublicationJournalRecoveryTest.TestPublicationStorageOps(testDir)
        settingsState = MutableStateFlow(
            AppSettings(
                saveLocationMode = SaveLocationMode.REMEMBER_LOCATION,
                multiConnectionEnabled = true,
                multiConnectionCount = 4,
            ),
        )
        settings = SettingsRepository(context, settingsState)
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        stagingRoot = File(testDir, "staging").apply { mkdirs() }
        publisher = OutputPublisher(context, settings, repository.publicationStore, ops)
        credStore = ResumeCredentialStore(File(testDir, "creds"), TestCipherProvider())
    }

    @After
    fun teardown() {
        scope.cancel()
        database.close()
        testDir.deleteRecursively()
    }

    private fun awaitCondition(timeoutMs: Long = 10_000L, predicate: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (predicate()) return true
            Thread.sleep(25)
        }
        return predicate()
    }

    private fun startRangeServer(): Triple<HttpServer, AtomicInteger, ByteArray> {
        val payload = ByteArray(16 * 1024) { (it % 251).toByte() }
        val rangeHits = AtomicInteger(0)
        val exec = Executors.newCachedThreadPool()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            executor = exec
            createContext("/direct.mp4") { ex ->
                ex.responseHeaders.add("Accept-Ranges", "bytes")
                ex.responseHeaders.add("Content-Type", "video/mp4")
                ex.responseHeaders.add("ETag", "\"bf-route-etag\"")
                if (ex.requestMethod == "HEAD") {
                    ex.sendResponseHeaders(200, payload.size.toLong())
                    ex.close()
                    return@createContext
                }
                rangeHits.incrementAndGet()
                val range = ex.requestHeaders.getFirst("Range")
                if (range != null && range.startsWith("bytes=")) {
                    val parts = range.removePrefix("bytes=").split("-")
                    val start = parts[0].toInt()
                    val end = parts[1].ifBlank { (payload.size - 1).toString() }.toInt()
                    val slice = payload.copyOfRange(start, end + 1)
                    ex.responseHeaders.add("Content-Range", "bytes $start-$end/${payload.size}")
                    ex.sendResponseHeaders(206, slice.size.toLong())
                    ex.responseBody.use { it.write(slice) }
                } else {
                    ex.sendResponseHeaders(200, payload.size.toLong())
                    ex.responseBody.use { it.write(payload) }
                }
            }
            createContext("/stream.m3u8") { ex ->
                rangeHits.incrementAndGet()
                val body = "#EXTM3U\n#EXT-X-TARGETDURATION:4\n#EXTINF:4.0,\nseg0.ts\n#EXT-X-ENDLIST\n".toByteArray()
                ex.responseHeaders.add("Content-Type", "application/vnd.apple.mpegurl")
                ex.sendResponseHeaders(200, body.size.toLong())
                ex.responseBody.use { it.write(body) }
            }
            createContext("/manifest.mpd") { ex ->
                rangeHits.incrementAndGet()
                val body = "<MPD/>".toByteArray()
                ex.responseHeaders.add("Content-Type", "application/dash+xml")
                ex.sendResponseHeaders(200, body.size.toLong())
                ex.responseBody.use { it.write(body) }
            }
            start()
        }
        return Triple(server, rangeHits, payload)
    }

    @Test
    fun browserFallbackDirectHlsAndDashRouteToYtDlpRegardlessOfMultiConnectionWhileDirectUrlKeepsFastPath() {
        val (server, httpHits, _) = startRangeServer()
        val ytdlpExecRequests = CopyOnWriteArrayList<DownloadRequest>()
        try {
            val port = server.address.port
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
                customDownloadExecutor = { job, dir ->
                    ytdlpExecRequests.add(job.request)
                    val out = File(dir, "media.mp4").apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }
                    listOf(out)
                },
                streamValidationOverride = { _, _ -> },
                customMultiConnectionDownloader = MultiConnectionHttpDownloader(
                    segmentStore = repository.segmentStore,
                    minBytesPerConnection = 1024L,
                    allowLoopbackForTest = true,
                ),
                customResumeCredentialStore = credStore,
                allowMultiConnectionWithCustomExecutorForTesting = true,
            ).apply {
                allowLoopbackNetworkForTest = true
            }

            // 1. Direct user-submitted HTTP URL keeps MultiConnectionHttpDownloader when ON
            settingsState.value = settingsState.value.copy(multiConnectionEnabled = true)
            val directId = (manager.enqueue(
                DownloadRequest(url = "http://127.0.0.1:$port/direct.mp4", mode = MediaMode.VIDEO),
            ) as EnqueueResult.Accepted).jobId
            assertTrue(awaitCondition { manager.jobs.value.first { it.id == directId }.state == JobState.DONE })
            assertEquals("OkHttp", manager.jobs.value.first { it.id == directId }.runtimeName)
            assertEquals(0, ytdlpExecRequests.size)
            val directHits = httpHits.get()
            assertTrue("Direct fast path must have performed HTTP requests", directHits > 0)

            // 2. Browser Fallback DIRECT, HLS, and DASH all route to yt-dlp even when multiConnectionEnabled = true (and false)
            val targets = listOf(
                "http://127.0.0.1:$port/direct.mp4",
                "http://127.0.0.1:$port/stream.m3u8",
                "http://127.0.0.1:$port/manifest.mpd",
            )
            for (enabled in listOf(true, false)) {
                settingsState.value = settingsState.value.copy(multiConnectionEnabled = enabled)
                for (mediaUrl in targets) {
                    val fbReq = DownloadRequestFactory.browserFallbackRequest(
                        request = DownloadRequest(url = "https://page.example.com/watch", mode = MediaMode.VIDEO),
                        mediaUrl = mediaUrl,
                        headers = mapOf("Cookie" to "sid=fb", "Referer" to "https://page.example.com/watch"),
                    )
                    val jobId = (manager.enqueue(fbReq) as EnqueueResult.Accepted).jobId
                    assertTrue(
                        "Browser Fallback $mediaUrl (multiConn=$enabled) must complete via yt-dlp",
                        awaitCondition { manager.jobs.value.first { it.id == jobId }.state == JobState.DONE },
                    )
                    assertEquals(mediaUrl, ytdlpExecRequests.last().resolvedMediaUrl)
                    assertTrue(ytdlpExecRequests.last().fromBrowserFallback)
                    assertEquals("http://127.0.0.1:$port", ytdlpExecRequests.last().resolvedHeadersOrigin)
                }
            }
            assertEquals("No Browser Fallback transfer may hit MultiConnectionHttpDownloader", directHits, httpHits.get())
            assertEquals(6, ytdlpExecRequests.size)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun browserFallbackProvenancePersistsAcrossCodecCredentialStoreProcessDeathAndRetry() {
        val baseReq = DownloadRequest(url = "https://page.example.com/v", mode = MediaMode.VIDEO)
        val fbReq = DownloadRequestFactory.browserFallbackRequest(
            request = baseReq,
            mediaUrl = "https://cdn.example.com/video.mp4",
            headers = mapOf("Cookie" to "sid=persist"),
        )
        val decoded = JobJsonCodec.decodeRequest(JobJsonCodec.encodeRequest(fbReq))
        assertTrue(decoded.fromBrowserFallback)
        assertFalse(JobJsonCodec.decodeRequest("""{"url":"https://example.com"}""").fromBrowserFallback)

        val (server, httpHits, _) = startRangeServer()
        val executedRequests = CopyOnWriteArrayList<DownloadRequest>()
        var manager: VrkaDownloadManager? = null
        try {
            val port = server.address.port
            val mediaUrl = "http://127.0.0.1:$port/direct.mp4"

            // Case A: Simulated process death mid-transfer
            val procDeathJobId = UUID.randomUUID().toString()
            credStore.save(
                ResumeCredentialBundle(
                    jobId = procDeathJobId,
                    mediaUrl = mediaUrl,
                    pageUrl = "https://page.example.com/v1",
                    mediaKind = "direct",
                    headers = mapOf("Cookie" to "sid=death"),
                    scopedTransferHeaders = mapOf("Cookie" to "sid=death"),
                    fromBrowserFallback = true,
                ),
            )
            val interruptedJob = DownloadJob(
                id = procDeathJobId,
                request = DownloadRequest(
                    url = "https://page.example.com/v1",
                    mode = MediaMode.VIDEO,
                    fromBrowserFallback = true,
                ),
                title = "Interrupted Fallback",
                state = JobState.DOWNLOADING,
                detail = "Downloading",
                downloadedBytes = 2048L,
            )

            // Case B: Failed partial job ready for retry()
            val retryJobId = UUID.randomUUID().toString()
            val retryStage = File(stagingRoot, retryJobId).apply { mkdirs() }
            File(retryStage, "media.mp4.part").writeBytes(ByteArray(1024) { 7 })
            credStore.save(
                ResumeCredentialBundle(
                    jobId = retryJobId,
                    mediaUrl = mediaUrl,
                    pageUrl = "https://page.example.com/v2",
                    mediaKind = "direct",
                    headers = mapOf("Cookie" to "sid=retry"),
                    scopedTransferHeaders = mapOf("Cookie" to "sid=retry"),
                    fromBrowserFallback = true,
                ),
            )
            val failedPartialJob = DownloadJob(
                id = retryJobId,
                request = DownloadRequest(
                    url = "https://page.example.com/v2",
                    mode = MediaMode.VIDEO,
                    fromBrowserFallback = true,
                ),
                title = "Retry Fallback",
                state = JobState.FAILED,
                detail = "Network timeout",
                progress = 25f,
                downloadedBytes = 1024L,
            )

            val pausedJobId = UUID.randomUUID().toString()
            credStore.save(
                ResumeCredentialBundle(
                    jobId = pausedJobId,
                    mediaUrl = mediaUrl,
                    pageUrl = "https://page.example.com/v3",
                    mediaKind = "direct",
                    headers = mapOf("Cookie" to "sid=paused"),
                    scopedTransferHeaders = mapOf("Cookie" to "sid=paused"),
                    fromBrowserFallback = true,
                ),
            )
            val pausedFallbackJob = DownloadJob(
                id = pausedJobId,
                request = DownloadRequest(
                    url = "https://page.example.com/v3",
                    mode = MediaMode.VIDEO,
                    fromBrowserFallback = true,
                ),
                title = "Paused Fallback",
                state = JobState.PAUSED,
                detail = "Paused",
                progress = 30f,
                downloadedBytes = 1024L,
            )

            assertTrue(repository.jobPersistence.save(listOf(interruptedJob, failedPartialJob, pausedFallbackJob), emptySet()).success)

            manager = VrkaDownloadManager(
                context = context,
                settingsRepository = settings,
                scope = scope,
                customStore = repository.jobPersistence,
                customPublisher = publisher,
                customRepository = repository,
                customStagingRoot = stagingRoot,
                autoRecoverOnInit = true,
                runtimeInitOverride = {},
                customDownloadExecutor = { job, dir ->
                    executedRequests.add(job.request)
                    val out = File(dir, "media.mp4").apply { writeBytes(byteArrayOf(5, 6, 7)) }
                    listOf(out)
                },
                streamValidationOverride = { _, _ -> },
                customMultiConnectionDownloader = MultiConnectionHttpDownloader(
                    segmentStore = repository.segmentStore,
                    minBytesPerConnection = 1024L,
                    allowLoopbackForTest = true,
                ),
                customResumeCredentialStore = credStore,
                allowMultiConnectionWithCustomExecutorForTesting = true,
                transferJobWasScheduledOverrideForTesting = true,
            ).apply {
                allowLoopbackNetworkForTest = true
            }

            assertTrue(
                "Process-death interrupted fallback job must recover and finish DONE via yt-dlp",
                awaitCondition { manager.jobs.value.firstOrNull { it.id == procDeathJobId }?.state == JobState.DONE },
            )
            val recoveredReq = executedRequests.first { it.url == "https://page.example.com/v1" }
            assertTrue(recoveredReq.fromBrowserFallback)
            assertEquals("http://127.0.0.1:$port", recoveredReq.resolvedHeadersOrigin)
            assertEquals("sid=death", recoveredReq.resolvedHeaders["Cookie"])

            runBlocking { manager.retry(retryJobId) }
            assertTrue(
                "Retried partial fallback job must keep provenance and finish DONE via yt-dlp",
                awaitCondition { manager.jobs.value.firstOrNull { it.id == retryJobId }?.state == JobState.DONE },
            )
            val retriedReq = executedRequests.first { it.url == "https://page.example.com/v2" }
            assertNotNull(retriedReq)
            assertTrue(retriedReq.fromBrowserFallback)
            assertEquals("sid=retry", retriedReq.resolvedHeaders["Cookie"])

            runBlocking { manager.resume(pausedJobId) }
            assertTrue(
                "Paused fallback job must resume with provenance and finish DONE via yt-dlp",
                awaitCondition { manager.jobs.value.firstOrNull { it.id == pausedJobId }?.state == JobState.DONE },
            )
            val resumedReq = executedRequests.first { it.url == "https://page.example.com/v3" }
            assertTrue(resumedReq.fromBrowserFallback)
            assertEquals("sid=paused", resumedReq.resolvedHeaders["Cookie"])
            assertEquals("MultiConnectionHttpDownloader must never be used", 0, httpHits.get())
        } finally {
            server.stop(0)
        }
    }
}
