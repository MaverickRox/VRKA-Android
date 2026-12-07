package com.mvrk.vrka.engine

import android.content.Context
import android.os.Build
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.mvrk.vrka.AudioFormat
import com.mvrk.vrka.JobState
import com.mvrk.vrka.MediaMode
import com.mvrk.vrka.R
import com.mvrk.vrka.SettingsRepository
import com.mvrk.vrka.TestHttpsServerSupport
import com.mvrk.vrka.VideoQuality
import com.mvrk.vrka.storage.JobEntity
import com.mvrk.vrka.storage.RoomDownloadSegmentStore
import com.mvrk.vrka.storage.VrkaDatabase
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.net.InetSocketAddress
import java.security.MessageDigest
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.UPSIDE_DOWN_CAKE])
class MultiConnectionHttpDownloaderTest {

    private lateinit var context: Context
    private lateinit var database: VrkaDatabase
    private lateinit var segmentStore: RoomDownloadSegmentStore
    private lateinit var stagingDir: File
    private val servers = mutableListOf<HttpServer>()
    private val serverExecutors = mutableListOf<ExecutorService>()

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        database = Room.inMemoryDatabaseBuilder(context, VrkaDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        segmentStore = RoomDownloadSegmentStore(database)
        stagingDir = File(context.cacheDir, "mc-test-${System.nanoTime()}").apply { mkdirs() }
        insertDummyJob("11111111-1111-4111-8111-111111111111")
    }

    @After
    fun tearDown() {
        servers.forEach { runCatching { it.stop(0) } }
        serverExecutors.forEach { runCatching { it.shutdownNow() } }
        runCatching { database.close() }
        stagingDir.deleteRecursively()
    }

    private fun insertDummyJob(jobId: String) {
        val now = System.currentTimeMillis()
        database.jobDao().upsert(
            JobEntity(
                id = jobId,
                requestJson = """{"url":"https://example.com/clip.mp4","mode":"VIDEO","quality":"BEST"}""",
                state = JobState.DOWNLOADING.name,
                title = "Sample",
                detail = "Downloading",
                progress = 0f,
                speed = "",
                etaSeconds = null,
                downloadedBytes = null,
                estimatedTotalBytes = null,
                estimatedSizeAccuracy = "UNAVAILABLE",
                reportedTotalBytes = null,
                reportedTotalIsExact = false,
                activeStream = null,
                playlistItemIndex = null,
                playlistItemCount = null,
                actualFinalFileBytes = null,
                createdAt = now,
                updatedAt = now,
                outputUrisJson = "[]",
                error = "",
                attempt = 1,
                actualResolution = null,
                runtimeName = "",
                runtimeVersion = "",
                subtitleStatus = "NONE",
                publishStarted = false,
                currentAttemptId = "$jobId:attempt:1",
                legacyVerification = "",
                recoveryRequired = false,
                terminalAt = null,
                commitSequence = 0L,
                version = 1L,
            ),
        )
    }

    private fun startServer(): HttpServer =
        HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).also {
            val exec = Executors.newCachedThreadPool()
            it.executor = exec
            serverExecutors += exec
            it.start()
            servers += it
        }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    @Test
    fun `downloads 8 parallel byte ranges and reassembles exact file`() = runBlocking {
        val jobId = "11111111-1111-4111-8111-111111111111"
        val payload = ByteArray(128 * 1024) { ((it * 31) xor (it ushr 5)).toByte() }
        val rangeHeaders = Collections.synchronizedList(mutableListOf<String>())

        val server = startServer()
        server.createContext("/clip.mp4") { ex ->
            ex.responseHeaders.add("Accept-Ranges", "bytes")
            ex.responseHeaders.add("ETag", "\"etag-128k\"")
            ex.responseHeaders.add("Content-Type", "video/mp4")
            if (ex.requestMethod == "HEAD") {
                ex.responseHeaders.add("Content-Length", payload.size.toString())
                ex.sendResponseHeaders(200, -1)
                ex.close()
                return@createContext
            }
            val range = ex.requestHeaders.getFirst("Range")
            if (range == null) {
                ex.sendResponseHeaders(200, payload.size.toLong())
                ex.responseBody.use { it.write(payload) }
                return@createContext
            }
            rangeHeaders += range
            val bounds = range.removePrefix("bytes=").split("-")
            val start = bounds[0].toInt()
            val end = bounds[1].toInt().coerceAtMost(payload.lastIndex)
            val slice = payload.copyOfRange(start, end + 1)
            ex.responseHeaders.add("Content-Range", "bytes $start-$end/${payload.size}")
            ex.sendResponseHeaders(206, slice.size.toLong())
            ex.responseBody.use { it.write(slice) }
        }

        val downloader = MultiConnectionHttpDownloader(
            segmentStore = segmentStore,
            minBytesPerConnection = 1024L,
            allowLoopbackForTest = true,
        )
        val url = "http://127.0.0.1:${server.address.port}/clip.mp4"
        val result = downloader.download(
            jobId = jobId,
            sourceUrl = url,
            pageUrl = null,
            baseHeaders = emptyMap(),
            stagingDirectory = stagingDir,
            mode = MediaMode.VIDEO,
            audioFormat = AudioFormat.MP3,
            connectionCount = 8,
            handle = MultiConnectionCancellationHandle(),
            onProgress = {},
        )

        assertTrue("Expected Completed, got $result", result is MultiConnectionResult.Completed)
        val completed = result as MultiConnectionResult.Completed
        assertEquals(payload.size.toLong(), completed.totalBytes)
        assertEquals(8, completed.connectionsUsed)
        assertFalse(completed.resumedFromCheckpoint)
        assertEquals(8, rangeHeaders.size)
        assertArrayEquals(payload, completed.outputFile.readBytes())
        assertEquals(sha256(payload), sha256(completed.outputFile.readBytes()))
        assertTrue(segmentStore.forJob(jobId).isEmpty())
    }

    @Test
    fun `pause preserves segments and resume continues using If-Range without re-downloading`() = runBlocking {
        val jobId = "11111111-1111-4111-8111-111111111111"
        val payload = ByteArray(64 * 1024) { (it * 17).toByte() }
        val firstChunkWrittenLatch = CountDownLatch(1)
        val allowFinish = AtomicBoolean(false)
        val seenIfRanges = Collections.synchronizedList(mutableListOf<String>())
        val resumedStartOffsets = Collections.synchronizedList(mutableListOf<Long>())

        val server = startServer()
        server.createContext("/resume.mp4") { ex ->
            ex.responseHeaders.add("Accept-Ranges", "bytes")
            ex.responseHeaders.add("ETag", "\"etag-resume\"")
            ex.responseHeaders.add("Content-Type", "video/mp4")
            if (ex.requestMethod == "HEAD") {
                ex.responseHeaders.add("Content-Length", payload.size.toString())
                ex.sendResponseHeaders(200, -1)
                ex.close()
                return@createContext
            }
            val range = ex.requestHeaders.getFirst("Range").orEmpty()
            ex.requestHeaders.getFirst("If-Range")?.let { seenIfRanges += it }
            val bounds = range.removePrefix("bytes=").split("-")
            val start = bounds[0].toInt()
            val end = bounds[1].toInt().coerceAtMost(payload.lastIndex)
            if (allowFinish.get()) {
                resumedStartOffsets += start.toLong()
            }
            val slice = payload.copyOfRange(start, end + 1)
            ex.responseHeaders.add("Content-Range", "bytes $start-$end/${payload.size}")
            ex.sendResponseHeaders(206, slice.size.toLong())
            runCatching {
                ex.responseBody.use { out ->
                    if (!allowFinish.get() && range != "bytes=0-0") {
                        val firstHalf = (slice.size / 2).coerceAtLeast(1)
                        out.write(slice, 0, firstHalf)
                        out.flush()
                        firstChunkWrittenLatch.countDown()
                        while (!allowFinish.get()) {
                            Thread.sleep(25)
                        }
                    } else {
                        out.write(slice)
                    }
                }
            }
        }

        val downloader = MultiConnectionHttpDownloader(
            segmentStore = segmentStore,
            minBytesPerConnection = 4096L,
            allowLoopbackForTest = true,
        )
        val url = "http://127.0.0.1:${server.address.port}/resume.mp4"
        val progressBytesSeen = AtomicBoolean(false)
        val handle1 = MultiConnectionCancellationHandle()
        val deferred1 = launch(Dispatchers.IO) {
            val res = downloader.download(
                jobId = jobId,
                sourceUrl = url,
                pageUrl = null,
                baseHeaders = emptyMap(),
                stagingDirectory = stagingDir,
                mode = MediaMode.VIDEO,
                audioFormat = AudioFormat.MP3,
                connectionCount = 4,
                handle = handle1,
                onProgress = { snap ->
                    if (snap.downloadedBytes > 0L) {
                        progressBytesSeen.set(true)
                    }
                },
            )
            assertTrue("First pass should pause cleanly: $res", res is MultiConnectionResult.Paused)
        }
        assertTrue(firstChunkWrittenLatch.await(5, TimeUnit.SECONDS))
        val deadline = System.currentTimeMillis() + 5_000L
        while (!progressBytesSeen.get() && System.currentTimeMillis() < deadline) {
            delay(20)
        }
        assertTrue("Client must receive partial bytes before pause", progressBytesSeen.get())
        handle1.pause()
        allowFinish.set(true)
        deferred1.join()

        val savedSegments = segmentStore.forJob(jobId)
        assertEquals(4, savedSegments.size)
        assertTrue(savedSegments.any { it.downloadedBytes > 0L })

        allowFinish.set(true)
        val handle2 = MultiConnectionCancellationHandle()
        val res2 = downloader.download(
            jobId = jobId,
            sourceUrl = url,
            pageUrl = null,
            baseHeaders = emptyMap(),
            stagingDirectory = stagingDir,
            mode = MediaMode.VIDEO,
            audioFormat = AudioFormat.MP3,
            connectionCount = 4,
            handle = handle2,
            onProgress = {},
        )
        assertTrue("Second pass should complete: $res2", res2 is MultiConnectionResult.Completed)
        val completed = res2 as MultiConnectionResult.Completed
        assertTrue(completed.resumedFromCheckpoint)
        assertTrue("Expected non-zero resume offsets, got $resumedStartOffsets", resumedStartOffsets.any { it > 0L })
        assertTrue(seenIfRanges.all { it == "\"etag-resume\"" })
        assertArrayEquals(payload, completed.outputFile.readBytes())
    }

    @Test
    fun `falls back to ytdlp when server has no range support before first byte`() = runBlocking {
        val jobId = "11111111-1111-4111-8111-111111111111"
        val server = startServer()
        server.createContext("/norange.mp4") { ex ->
            ex.responseHeaders.add("Content-Type", "video/mp4")
            if (ex.requestMethod == "HEAD") {
                ex.sendResponseHeaders(405, -1)
                ex.close()
                return@createContext
            }
            // Server ignores Range and replies 200 OK
            val body = ByteArray(1024) { 7 }
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }

        val downloader = MultiConnectionHttpDownloader(segmentStore = segmentStore, allowLoopbackForTest = true)
        val url = "http://127.0.0.1:${server.address.port}/norange.mp4"
        val res = downloader.download(
            jobId = jobId,
            sourceUrl = url,
            pageUrl = null,
            baseHeaders = emptyMap(),
            stagingDirectory = stagingDir,
            mode = MediaMode.VIDEO,
            audioFormat = AudioFormat.MP3,
            connectionCount = 8,
            handle = MultiConnectionCancellationHandle(),
            onProgress = {},
        )
        assertTrue("Expected FallbackToYtDlp, got $res", res is MultiConnectionResult.FallbackToYtDlp)
        val reason = (res as MultiConnectionResult.FallbackToYtDlp).reason
        assertTrue(reason.contains("200") || reason.contains("range", ignoreCase = true))
    }

    @Test
    fun `strips sensitive credentials across cross-origin redirects`() = runBlocking {
        val jobId = "11111111-1111-4111-8111-111111111111"
        val payload = ByteArray(16 * 1024) { it.toByte() }
        val originBSawAuth = AtomicBoolean(false)
        val originBSawCookie = AtomicBoolean(false)

        val originB = TestHttpsServerSupport.startHttpsServer().also { servers += it }
        originB.createContext("/cdn/video.mp4") { ex ->
            if (ex.requestHeaders.getFirst("Authorization") != null) originBSawAuth.set(true)
            if (ex.requestHeaders.getFirst("Cookie") != null) originBSawCookie.set(true)
            ex.responseHeaders.add("Accept-Ranges", "bytes")
            ex.responseHeaders.add("Content-Type", "video/mp4")
            if (ex.requestMethod == "HEAD") {
                ex.responseHeaders.add("Content-Length", payload.size.toString())
                ex.sendResponseHeaders(200, -1)
                ex.close()
                return@createContext
            }
            val bounds = ex.requestHeaders.getFirst("Range")!!.removePrefix("bytes=").split("-")
            val start = bounds[0].toInt()
            val end = bounds[1].toInt()
            val slice = payload.copyOfRange(start, end + 1)
            ex.responseHeaders.add("Content-Range", "bytes $start-$end/${payload.size}")
            ex.sendResponseHeaders(206, slice.size.toLong())
            ex.responseBody.use { it.write(slice) }
        }

        val originA = TestHttpsServerSupport.startHttpsServer().also { servers += it }
        val originASawAuth = AtomicBoolean(false)
        originA.createContext("/redirect.mp4") { ex ->
            if (ex.requestHeaders.getFirst("Authorization") != null) originASawAuth.set(true)
            ex.responseHeaders.add("Location", "https://127.0.0.1:${originB.address.port}/cdn/video.mp4")
            ex.sendResponseHeaders(302, -1)
            ex.close()
        }

        val downloader = TestHttpsServerSupport.testMultiDownloader(
            segmentStore = segmentStore,
            minBytesPerConnection = 1024L,
            allowLoopback = true,
        )
        val res = downloader.download(
            jobId = jobId,
            sourceUrl = "https://127.0.0.1:${originA.address.port}/redirect.mp4",
            pageUrl = null,
            baseHeaders = mapOf(
                "Authorization" to "Bearer secret-token",
                "Cookie" to "session=xyz",
                "User-Agent" to "VRKA-Test",
            ),
            stagingDirectory = stagingDir,
            mode = MediaMode.VIDEO,
            audioFormat = AudioFormat.MP3,
            connectionCount = 4,
            handle = MultiConnectionCancellationHandle(),
            onProgress = {},
        )
        assertTrue("Expected Completed after scoped redirect, got $res", res is MultiConnectionResult.Completed)
        assertTrue("Origin A should receive initial auth", originASawAuth.get())
        assertFalse("Cross-origin CDN must not receive Authorization", originBSawAuth.get())
        assertFalse("Cross-origin CDN must not receive Cookie", originBSawCookie.get())
    }

    @Test
    fun `etag change restarts cleanly when remote file changes`() = runBlocking {
        val jobId = "11111111-1111-4111-8111-111111111111"
        val payloadV2 = ByteArray(32 * 1024) { 42 }
        // Seed incompatible v1 checkpoint in Room
        val partFile = File(stagingDir, "seg-0.part").apply { writeBytes(ByteArray(4096) { 1 }) }
        assertTrue(partFile.exists())
        segmentStore.replaceForJob(
            jobId,
            listOf(
                com.mvrk.vrka.storage.DownloadSegmentRecord(
                    jobId = jobId,
                    segmentIndex = 0,
                    url = "https://example.com/file.mp4",
                    startByte = 0,
                    endByte = payloadV2.lastIndex.toLong(),
                    downloadedBytes = 4096,
                    totalBytes = payloadV2.size.toLong(),
                    etag = "\"etag-old-v1\"",
                    lastModified = null,
                    partFilename = "seg-0.part",
                    completed = false,
                ),
            ),
        )

        val server = startServer()
        server.createContext("/file.mp4") { ex ->
            ex.responseHeaders.add("Accept-Ranges", "bytes")
            ex.responseHeaders.add("ETag", "\"etag-new-v2\"")
            ex.responseHeaders.add("Content-Type", "video/mp4")
            if (ex.requestMethod == "HEAD") {
                ex.responseHeaders.add("Content-Length", payloadV2.size.toString())
                ex.sendResponseHeaders(200, -1)
                ex.close()
                return@createContext
            }
            val bounds = ex.requestHeaders.getFirst("Range")!!.removePrefix("bytes=").split("-")
            val start = bounds[0].toInt()
            val end = bounds[1].toInt()
            val slice = payloadV2.copyOfRange(start, end + 1)
            ex.responseHeaders.add("Content-Range", "bytes $start-$end/${payloadV2.size}")
            ex.sendResponseHeaders(206, slice.size.toLong())
            ex.responseBody.use { it.write(slice) }
        }

        val downloader = MultiConnectionHttpDownloader(
            segmentStore = segmentStore,
            minBytesPerConnection = 1024L,
            allowLoopbackForTest = true,
        )
        val res = downloader.download(
            jobId = jobId,
            sourceUrl = "http://127.0.0.1:${server.address.port}/file.mp4",
            pageUrl = null,
            baseHeaders = emptyMap(),
            stagingDirectory = stagingDir,
            mode = MediaMode.VIDEO,
            audioFormat = AudioFormat.MP3,
            connectionCount = 4,
            handle = MultiConnectionCancellationHandle(),
            onProgress = {},
        )
        assertTrue(res is MultiConnectionResult.Completed)
        val completed = res as MultiConnectionResult.Completed
        assertFalse("Changed ETag must not resume stale checkpoint", completed.resumedFromCheckpoint)
        assertArrayEquals(payloadV2, completed.outputFile.readBytes())
    }

    @Test
    fun `settings repository defaults connection count to 8 and clamps 1 to 16`() = runBlocking {
        val testScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val repo = SettingsRepository(context, testScope)
        try {
            repo.setMultiConnectionEnabled(true)
            repo.setMultiConnectionCount(32)
            delay(100)
            assertTrue(repo.settings.value.multiConnectionEnabled)
            assertEquals(16, repo.settings.value.multiConnectionCount)

            repo.setMultiConnectionCount(0)
            delay(100)
            assertEquals(1, repo.settings.value.multiConnectionCount)

            repo.setMultiConnectionCount(SettingsRepository.DEFAULT_MULTI_CONNECTION_COUNT)
            delay(100)
            assertEquals(8, repo.settings.value.multiConnectionCount)
        } finally {
            testScope.coroutineContext[Job]?.cancelAndJoin()
        }
    }

    @Test
    fun `direct link classifier excludes playlists, pages, and manifests`() {
        assertTrue(DirectHttpLinkClassifier.isDirectHttpFileCandidate("https://example.com/media/video.mp4", MediaMode.VIDEO))
        assertTrue(DirectHttpLinkClassifier.isDirectHttpFileCandidate("https://example.com/audio/track.mp3?token=abc", MediaMode.AUDIO))
        assertFalse(DirectHttpLinkClassifier.isDirectHttpFileCandidate("https://example.com/watch?v=dQw4w9WgXcQ", MediaMode.VIDEO))
        assertFalse(DirectHttpLinkClassifier.isDirectHttpFileCandidate("https://example.com/stream/master.m3u8", MediaMode.VIDEO))
        assertFalse(DirectHttpLinkClassifier.isDirectHttpFileCandidate("https://example.com/stream/manifest.mpd", MediaMode.VIDEO))
        assertFalse(DirectHttpLinkClassifier.isDirectHttpFileCandidate("https://example.com/index.html", MediaMode.VIDEO))
    }

    @Test
    fun `getFirst negotiation downloads exact file without HEAD or duplicate initial bytes`() = runBlocking {
        val jobId = "11111111-1111-4111-8111-111111111111"
        val payload = ByteArray(32 * 1024) { (it * 13).toByte() }
        val headCount = AtomicInteger(0)
        val totalServedBytes = AtomicInteger(0)

        val server = startServer()
        server.createContext("/getfirst.mp4") { ex ->
            if (ex.requestMethod == "HEAD") {
                headCount.incrementAndGet()
                ex.sendResponseHeaders(405, -1)
                ex.close()
                return@createContext
            }
            val range = ex.requestHeaders.getFirst("Range")!!
            val bounds = range.removePrefix("bytes=").split("-")
            val start = bounds[0].toInt()
            val end = bounds[1].toInt().coerceAtMost(payload.lastIndex)
            val slice = payload.copyOfRange(start, end + 1)
            totalServedBytes.addAndGet(slice.size)
            ex.responseHeaders.add("Content-Type", "video/mp4")
            ex.responseHeaders.add("Content-Range", "bytes $start-$end/${payload.size}")
            ex.sendResponseHeaders(206, slice.size.toLong())
            ex.responseBody.use { it.write(slice) }
        }

        val downloader = MultiConnectionHttpDownloader(
            segmentStore = segmentStore,
            minBytesPerConnection = 1024L,
            allowLoopbackForTest = true,
        )
        val res = downloader.download(
            jobId = jobId,
            sourceUrl = "http://127.0.0.1:${server.address.port}/getfirst.mp4",
            pageUrl = null,
            baseHeaders = emptyMap(),
            stagingDirectory = stagingDir,
            mode = MediaMode.VIDEO,
            audioFormat = AudioFormat.MP3,
            connectionCount = 4,
            handle = MultiConnectionCancellationHandle(),
            onProgress = {},
        )
        assertTrue(res is MultiConnectionResult.Completed)
        val completed = res as MultiConnectionResult.Completed
        assertEquals(0, headCount.get())
        assertEquals(payload.size, totalServedBytes.get())
        assertArrayEquals(payload, completed.outputFile.readBytes())
    }

    @Test
    fun `sequential downgrade streams single 200 response directly without second request and cleans partials`() = runBlocking {
        val jobId = "11111111-1111-4111-8111-111111111111"
        val payload = ByteArray(12 * 1024) { (it * 7).toByte() }
        val getCount = AtomicInteger(0)

        val server = startServer()
        server.createContext("/seq200.mp4") { ex ->
            getCount.incrementAndGet()
            ex.responseHeaders.add("Content-Type", "video/mp4")
            ex.sendResponseHeaders(200, payload.size.toLong())
            ex.responseBody.use { it.write(payload) }
        }

        val downloader = MultiConnectionHttpDownloader(
            segmentStore = segmentStore,
            minBytesPerConnection = 1024L,
            allowSequentialFallbackOnNoRange = true,
            allowLoopbackForTest = true,
        )
        val res = downloader.download(
            jobId = jobId,
            sourceUrl = "http://127.0.0.1:${server.address.port}/seq200.mp4",
            pageUrl = null,
            baseHeaders = emptyMap(),
            stagingDirectory = stagingDir,
            mode = MediaMode.VIDEO,
            audioFormat = AudioFormat.MP3,
            connectionCount = 4,
            handle = MultiConnectionCancellationHandle(),
            onProgress = {},
        )
        assertTrue("Expected Completed sequential stream, got $res", res is MultiConnectionResult.Completed)
        val completed = res as MultiConnectionResult.Completed
        assertEquals(1, getCount.get())
        assertEquals(1, completed.connectionsUsed)
        assertArrayEquals(payload, completed.outputFile.readBytes())
        assertTrue(stagingDir.listFiles()?.none { it.name.endsWith(".part") || it.name.endsWith(".seqpart") } == true)
    }

    @Test
    fun `malformed content range and mid-transfer html fallback cleanly without leaving part files`() = runBlocking {
        val jobId = "11111111-1111-4111-8111-111111111111"
        val payload = ByteArray(16 * 1024) { 3 }
        val server = startServer()
        server.createContext("/badmid.mp4") { ex ->
            val range = ex.requestHeaders.getFirst("Range").orEmpty()
            if (range.startsWith("bytes=0-")) {
                val end = range.removePrefix("bytes=0-").toInt().coerceAtMost(payload.lastIndex)
                val slice = payload.copyOfRange(0, end + 1)
                ex.responseHeaders.add("Content-Type", "video/mp4")
                ex.responseHeaders.add("Content-Range", "bytes 0-$end/${payload.size}")
                ex.sendResponseHeaders(206, slice.size.toLong())
                ex.responseBody.use { it.write(slice) }
            } else {
                val html = "<html>challenge</html>".toByteArray()
                ex.responseHeaders.add("Content-Type", "text/html")
                ex.responseHeaders.add("Content-Range", "bytes 1024-1043/${payload.size}")
                ex.sendResponseHeaders(206, html.size.toLong())
                ex.responseBody.use { it.write(html) }
            }
        }

        val downloader = MultiConnectionHttpDownloader(
            segmentStore = segmentStore,
            minBytesPerConnection = 1024L,
            allowLoopbackForTest = true,
        )
        val res = downloader.download(
            jobId = jobId,
            sourceUrl = "http://127.0.0.1:${server.address.port}/badmid.mp4",
            pageUrl = null,
            baseHeaders = emptyMap(),
            stagingDirectory = stagingDir,
            mode = MediaMode.VIDEO,
            audioFormat = AudioFormat.MP3,
            connectionCount = 4,
            handle = MultiConnectionCancellationHandle(),
            onProgress = {},
        )
        assertTrue("Expected FallbackToYtDlp, got $res", res is MultiConnectionResult.FallbackToYtDlp)
        assertTrue(stagingDir.listFiles()?.none { it.name.endsWith(".part") } == true)
        assertTrue(segmentStore.forJob(jobId).isEmpty())
    }

    @Test
    fun `bounded 429 Retry-After and 503 retries succeed while 401 403 404 410 do not loop`() = runBlocking {
        val jobId = "11111111-1111-4111-8111-111111111111"
        val payload = ByteArray(16 * 1024) { 11 }
        val sleeps = Collections.synchronizedList(mutableListOf<Long>())
        val attempt429 = AtomicInteger(0)
        val errHits = Collections.synchronizedMap(mutableMapOf<Int, AtomicInteger>())

        val server = startServer()
        server.createContext("/retry429.mp4") { ex ->
            val count = attempt429.incrementAndGet()
            if (count == 1) {
                ex.responseHeaders.add("Retry-After", "2")
                ex.sendResponseHeaders(429, -1)
                ex.close()
                return@createContext
            }
            if (count == 2) {
                ex.sendResponseHeaders(503, -1)
                ex.close()
                return@createContext
            }
            val range = ex.requestHeaders.getFirst("Range")!!
            val bounds = range.removePrefix("bytes=").split("-")
            val start = bounds[0].toInt()
            val end = bounds[1].toInt().coerceAtMost(payload.lastIndex)
            val slice = payload.copyOfRange(start, end + 1)
            ex.responseHeaders.add("Content-Type", "video/mp4")
            ex.responseHeaders.add("Content-Range", "bytes $start-$end/${payload.size}")
            ex.sendResponseHeaders(206, slice.size.toLong())
            ex.responseBody.use { it.write(slice) }
        }
        for (code in listOf(401, 403, 404, 410)) {
            val counter = AtomicInteger(0)
            errHits[code] = counter
            server.createContext("/err$code.mp4") { ex ->
                counter.incrementAndGet()
                ex.sendResponseHeaders(code, -1)
                ex.close()
            }
        }

        val downloader = MultiConnectionHttpDownloader(
            segmentStore = segmentStore,
            minBytesPerConnection = 1024L,
            sleeper = { ms -> sleeps += ms },
            allowLoopbackForTest = true,
        )
        val okRes = downloader.download(
            jobId = jobId,
            sourceUrl = "http://127.0.0.1:${server.address.port}/retry429.mp4",
            pageUrl = null,
            baseHeaders = emptyMap(),
            stagingDirectory = stagingDir,
            mode = MediaMode.VIDEO,
            audioFormat = AudioFormat.MP3,
            connectionCount = 4,
            handle = MultiConnectionCancellationHandle(),
            onProgress = {},
        )
        assertTrue(okRes is MultiConnectionResult.Completed)
        assertTrue(sleeps.any { it == 2000L })

        for (code in listOf(401, 403, 404, 410)) {
            val errRes = downloader.download(
                jobId = jobId,
                sourceUrl = "http://127.0.0.1:${server.address.port}/err$code.mp4",
                pageUrl = null,
                baseHeaders = emptyMap(),
                stagingDirectory = stagingDir,
                mode = MediaMode.VIDEO,
                audioFormat = AudioFormat.MP3,
                connectionCount = 4,
                handle = MultiConnectionCancellationHandle(),
                onProgress = {},
            )
            assertTrue("Expected Failed on initial HTTP $code, got $errRes", errRes is MultiConnectionResult.Failed)
            assertEquals("Must not retry HTTP $code", 1, errHits[code]!!.get())
        }
    }

    @Test
    fun `settings helper text accurately reflects direct links without claiming browser captures`() {
        val helper = context.getString(R.string.desc_multi_connection_helper)
        assertFalse(helper.contains("browser progressive capture", ignoreCase = true))
        assertTrue(helper.contains("direct", ignoreCase = true))
    }
}
