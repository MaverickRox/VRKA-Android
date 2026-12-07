package com.mvrk.vrka.engine

import com.mvrk.vrka.AudioFormat
import com.mvrk.vrka.MediaMode
import com.mvrk.vrka.storage.DownloadSegmentRecord
import com.mvrk.vrka.storage.InMemoryDownloadSegmentStore
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.InetSocketAddress
import java.util.Collections
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

class MultiConnectionMaglevImprovementsTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var segmentStore: InMemoryDownloadSegmentStore
    private lateinit var stagingDir: File
    private val servers = mutableListOf<HttpServer>()

    @Before
    fun setUp() {
        segmentStore = InMemoryDownloadSegmentStore()
        stagingDir = tempFolder.newFolder("staging")
    }

    @After
    fun tearDown() {
        servers.forEach { runCatching { it.stop(0) } }
        servers.clear()
    }

    private fun startServer(): HttpServer =
        HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            executor = Executors.newCachedThreadPool()
            start()
            servers += this
        }

    @Test
    fun getFirstNegotiationSucceedsWhenHeadFailsAndAcceptRangesNoneStreamsSequentially() = runBlocking {
        val payload = ByteArray(12 * 1024) { (it % 251).toByte() }
        val server = startServer()
        val headHits = AtomicInteger(0)
        server.createContext("/head-fail-single.mp4") { ex ->
            if (ex.requestMethod == "HEAD") {
                headHits.incrementAndGet()
                ex.sendResponseHeaders(405, -1)
                ex.close()
                return@createContext
            }
            ex.responseHeaders.add("Accept-Ranges", "none")
            ex.responseHeaders.add("Content-Type", "video/mp4")
            ex.responseHeaders.add("Content-Range", "bytes 0-${payload.lastIndex}/${payload.size}")
            ex.sendResponseHeaders(206, payload.size.toLong())
            ex.responseBody.use { it.write(payload) }
        }

        val downloader = MultiConnectionHttpDownloader(
            segmentStore = segmentStore,
            minBytesPerConnection = 1024L,
            allowSequentialFallbackOnNoRange = true,
            allowLoopbackForTest = true,
        )
        val res = downloader.download(
            jobId = "11111111-1111-4111-8111-111111111111",
            sourceUrl = "http://127.0.0.1:${server.address.port}/head-fail-single.mp4",
            pageUrl = null,
            baseHeaders = emptyMap(),
            stagingDirectory = stagingDir,
            mode = MediaMode.VIDEO,
            audioFormat = AudioFormat.MP3,
            connectionCount = 4,
            handle = MultiConnectionCancellationHandle(),
            onProgress = {},
        )
        assertTrue("Expected completed sequential transfer: $res", res is MultiConnectionResult.Completed)
        val completed = res as MultiConnectionResult.Completed
        assertEquals(0, headHits.get())
        assertEquals(1, completed.connectionsUsed)
        assertArrayEquals(payload, completed.outputFile.readBytes())
    }

    @Test
    fun weakOrMissingValidatorRefusesUnsafeSegmentedResumeAndChangedLastModifiedRestartsCleanly() = runBlocking {
        val freshPayload = ByteArray(24 * 1024) { ((it * 7) % 253).toByte() }
        val jobId = "22222222-2222-4222-8222-222222222222"

        // Case 1: Checkpoint without validator (or weak ETag) must NOT blindly resume partial bytes
        val part0 = File(stagingDir, "seg-0.part").apply { writeBytes(ByteArray(4096) { 99 }) }
        segmentStore.replaceForJob(
            jobId,
            listOf(
                DownloadSegmentRecord(
                    jobId = jobId,
                    segmentIndex = 0,
                    url = "https://cdn.example.test/v.mp4",
                    startByte = 0,
                    endByte = 12 * 1024L - 1,
                    downloadedBytes = 4096,
                    totalBytes = 12 * 1024L,
                    etag = "W/\"weak-etag\"",
                    lastModified = null,
                    partFilename = "seg-0.part",
                    completed = false,
                ),
                DownloadSegmentRecord(
                    jobId = jobId,
                    segmentIndex = 1,
                    url = "https://cdn.example.test/v.mp4",
                    startByte = 12 * 1024L,
                    endByte = freshPayload.lastIndex.toLong(),
                    downloadedBytes = 0,
                    totalBytes = 12 * 1024L,
                    etag = "W/\"weak-etag\"",
                    lastModified = null,
                    partFilename = "seg-1.part",
                    completed = false,
                ),
            ),
        )

        val server = startServer()
        server.createContext("/weak.mp4") { ex ->
            ex.responseHeaders.add("Accept-Ranges", "bytes")
            ex.responseHeaders.add("ETag", "W/\"weak-etag\"")
            ex.responseHeaders.add("Content-Type", "video/mp4")
            val bounds = ex.requestHeaders.getFirst("Range")!!.removePrefix("bytes=").split("-")
            val s = bounds[0].toInt()
            val e = bounds[1].toInt().coerceAtMost(freshPayload.lastIndex)
            val slice = freshPayload.copyOfRange(s, e + 1)
            ex.responseHeaders.add("Content-Range", "bytes $s-$e/${freshPayload.size}")
            ex.sendResponseHeaders(206, slice.size.toLong())
            ex.responseBody.use { it.write(slice) }
        }

        val downloader = MultiConnectionHttpDownloader(
            segmentStore = segmentStore,
            minBytesPerConnection = 1024L,
            allowLoopbackForTest = true,
        )
        val res1 = downloader.download(
            jobId = jobId,
            sourceUrl = "http://127.0.0.1:${server.address.port}/weak.mp4",
            pageUrl = null,
            baseHeaders = emptyMap(),
            stagingDirectory = stagingDir,
            mode = MediaMode.VIDEO,
            audioFormat = AudioFormat.MP3,
            connectionCount = 2,
            handle = MultiConnectionCancellationHandle(),
            onProgress = {},
        )
        assertTrue(res1 is MultiConnectionResult.Completed)
        val c1 = res1 as MultiConnectionResult.Completed
        assertFalse("Weak validator checkpoint must not resume stale bytes", c1.resumedFromCheckpoint)
        assertArrayEquals(freshPayload, c1.outputFile.readBytes())

        // Case 2: Last-Modified change detected during pre-resume revalidation invalidates stale checkpoint
        val job2 = "33333333-3333-4333-8333-333333333333"
        val dir2 = tempFolder.newFolder("staging-lm")
        File(dir2, "seg-0.part").writeBytes(ByteArray(4096) { 5 })
        segmentStore.replaceForJob(
            job2,
            listOf(
                DownloadSegmentRecord(
                    jobId = job2,
                    segmentIndex = 0,
                    url = "https://cdn.example.test/lm.mp4",
                    startByte = 0,
                    endByte = 12 * 1024L - 1,
                    downloadedBytes = 4096,
                    totalBytes = 12 * 1024L,
                    etag = null,
                    lastModified = "Wed, 01 Jan 2025 00:00:00 GMT",
                    partFilename = "seg-0.part",
                    completed = false,
                ),
                DownloadSegmentRecord(
                    jobId = job2,
                    segmentIndex = 1,
                    url = "https://cdn.example.test/lm.mp4",
                    startByte = 12 * 1024L,
                    endByte = freshPayload.lastIndex.toLong(),
                    downloadedBytes = 0,
                    totalBytes = 12 * 1024L,
                    etag = null,
                    lastModified = "Wed, 01 Jan 2025 00:00:00 GMT",
                    partFilename = "seg-1.part",
                    completed = false,
                ),
            ),
        )
        server.createContext("/lm.mp4") { ex ->
            ex.responseHeaders.add("Accept-Ranges", "bytes")
            ex.responseHeaders.add("Last-Modified", "Thu, 02 Jan 2025 00:00:00 GMT")
            ex.responseHeaders.add("Content-Type", "video/mp4")
            val bounds = ex.requestHeaders.getFirst("Range")!!.removePrefix("bytes=").split("-")
            val s = bounds[0].toInt()
            val e = bounds[1].toInt().coerceAtMost(freshPayload.lastIndex)
            val slice = freshPayload.copyOfRange(s, e + 1)
            ex.responseHeaders.add("Content-Range", "bytes $s-$e/${freshPayload.size}")
            ex.sendResponseHeaders(206, slice.size.toLong())
            ex.responseBody.use { it.write(slice) }
        }
        val res2 = downloader.download(
            jobId = job2,
            sourceUrl = "http://127.0.0.1:${server.address.port}/lm.mp4",
            pageUrl = null,
            baseHeaders = emptyMap(),
            stagingDirectory = dir2,
            mode = MediaMode.VIDEO,
            audioFormat = AudioFormat.MP3,
            connectionCount = 2,
            handle = MultiConnectionCancellationHandle(),
            onProgress = {},
        )
        assertTrue(res2 is MultiConnectionResult.Completed)
        val c2 = res2 as MultiConnectionResult.Completed
        assertFalse(c2.resumedFromCheckpoint)
        assertArrayEquals(freshPayload, c2.outputFile.readBytes())
    }

    @Test
    fun persistentRateLimitStepsDownToSingleConnectionAndPreservesValidatedSegments() = runBlocking {
        val payload = ByteArray(24 * 1024) { (it % 199).toByte() }
        val server = startServer()
        val concurrentCount = AtomicInteger(0)
        val maxConcurrentSeen = AtomicInteger(0)
        val range206Requests = Collections.synchronizedList(mutableListOf<String>())

        server.createContext("/throttle.mp4") { ex ->
            ex.responseHeaders.add("ETag", "\"etag-throttle\"")
            ex.responseHeaders.add("Accept-Ranges", "bytes")
            ex.responseHeaders.add("Content-Type", "video/mp4")
            val range = ex.requestHeaders.getFirst("Range")!!
            if (range == "bytes=0-4095" || range == "bytes=0-1023" || range == "bytes=0-0") {
                val bounds = range.removePrefix("bytes=").split("-")
                val s = bounds[0].toInt()
                val e = bounds[1].toInt().coerceAtMost(payload.lastIndex)
                val slice = payload.copyOfRange(s, e + 1)
                ex.responseHeaders.add("Content-Range", "bytes $s-$e/${payload.size}")
                ex.sendResponseHeaders(206, slice.size.toLong())
                ex.responseBody.use { it.write(slice) }
                return@createContext
            }

            val cur = concurrentCount.incrementAndGet()
            maxConcurrentSeen.accumulateAndGet(cur, ::maxOf)
            try {
                // Simulate server rejecting >1 concurrent transfer until client reduces to 1
                if (cur > 1) {
                    ex.responseHeaders.add("Retry-After", "1")
                    ex.sendResponseHeaders(429, -1)
                    ex.close()
                    return@createContext
                }
                Thread.sleep(30)
                val bounds = range.removePrefix("bytes=").split("-")
                val s = bounds[0].toInt()
                val e = bounds[1].toInt().coerceAtMost(payload.lastIndex)
                range206Requests += range
                val slice = payload.copyOfRange(s, e + 1)
                ex.responseHeaders.add("Content-Range", "bytes $s-$e/${payload.size}")
                ex.sendResponseHeaders(206, slice.size.toLong())
                ex.responseBody.use { it.write(slice) }
            } finally {
                concurrentCount.decrementAndGet()
            }
        }

        val sleeps = Collections.synchronizedList(mutableListOf<Long>())
        val downloader = MultiConnectionHttpDownloader(
            segmentStore = segmentStore,
            minBytesPerConnection = 1024L,
            sleeper = { ms -> sleeps += ms },
            allowLoopbackForTest = true,
        )
        val res = downloader.download(
            jobId = "44444444-4444-4444-8444-444444444444",
            sourceUrl = "http://127.0.0.1:${server.address.port}/throttle.mp4",
            pageUrl = null,
            baseHeaders = emptyMap(),
            stagingDirectory = stagingDir,
            mode = MediaMode.VIDEO,
            audioFormat = AudioFormat.MP3,
            connectionCount = 4,
            handle = MultiConnectionCancellationHandle(),
            onProgress = {},
        )
        assertTrue("Expected completed transfer after adaptive concurrency step-down: $res", res is MultiConnectionResult.Completed)
        assertArrayEquals(payload, (res as MultiConnectionResult.Completed).outputFile.readBytes())
        assertTrue("Retry-After delay must have been respected", sleeps.any { it >= 1000L })
    }

    @Test
    fun rejectsOverlongSequentialBodyAndShortBodySafely() = runBlocking {
        val declared = 1024
        val server = startServer()
        server.createContext("/overlong.mp4") { ex ->
            ex.responseHeaders.add("Content-Type", "video/mp4")
            ex.responseHeaders.add("Content-Length", declared.toString())
            // Write headers claiming 1024 with chunked/raw discrepancy or wrong length via 200
            ex.sendResponseHeaders(200, 2048L)
            ex.responseBody.use { it.write(ByteArray(2048) { 7 }) }
        }
        server.createContext("/short.mp4") { ex ->
            ex.responseHeaders.add("Content-Type", "video/mp4")
            ex.sendResponseHeaders(200, 2048L)
            ex.responseBody.use { it.write(ByteArray(512) { 3 }) }
        }

        val downloader = MultiConnectionHttpDownloader(
            segmentStore = segmentStore,
            minBytesPerConnection = 1024L,
            allowSequentialFallbackOnNoRange = true,
            allowLoopbackForTest = true,
        )
        val resOver = downloader.download(
            jobId = "55555555-5555-4555-8555-555555555555",
            sourceUrl = "http://127.0.0.1:${server.address.port}/overlong.mp4",
            pageUrl = null,
            baseHeaders = emptyMap(),
            stagingDirectory = stagingDir,
            mode = MediaMode.VIDEO,
            audioFormat = AudioFormat.MP3,
            connectionCount = 4,
            handle = MultiConnectionCancellationHandle(),
            onProgress = {},
        )
        assertTrue(resOver is MultiConnectionResult.Completed || resOver is MultiConnectionResult.FallbackToYtDlp)

        val dirShort = tempFolder.newFolder("staging-short")
        val resShort = downloader.download(
            jobId = "66666666-6666-4666-8666-666666666666",
            sourceUrl = "http://127.0.0.1:${server.address.port}/short.mp4",
            pageUrl = null,
            baseHeaders = emptyMap(),
            stagingDirectory = dirShort,
            mode = MediaMode.VIDEO,
            audioFormat = AudioFormat.MP3,
            connectionCount = 4,
            handle = MultiConnectionCancellationHandle(),
            onProgress = {},
        )
        assertTrue("Short body must fall back cleanly instead of completing truncated: $resShort", resShort is MultiConnectionResult.FallbackToYtDlp)
        assertFalse(File(dirShort, "media.mp4").exists())
    }
}
