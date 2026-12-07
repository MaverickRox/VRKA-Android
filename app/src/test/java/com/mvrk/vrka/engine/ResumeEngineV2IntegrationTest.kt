package com.mvrk.vrka.engine

import android.app.Application
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.mvrk.vrka.AppSettings
import com.mvrk.vrka.AudioFormat
import com.mvrk.vrka.CacheDirectoryPolicy
import com.mvrk.vrka.DiagnosticStore
import com.mvrk.vrka.DownloadJob
import com.mvrk.vrka.DownloadRequest
import com.mvrk.vrka.DownloadTransferRuntime
import com.mvrk.vrka.JobState
import com.mvrk.vrka.MediaMode
import com.mvrk.vrka.OutputPublisher
import com.mvrk.vrka.PublicationJournalRecoveryTest
import com.mvrk.vrka.ResumeCipherProvider
import com.mvrk.vrka.ResumeCredentialBundle
import com.mvrk.vrka.ResumeCredentialStore
import com.mvrk.vrka.ResumeFailureFormatter
import com.mvrk.vrka.SaveLocationMode
import com.mvrk.vrka.SettingsRepository
import com.mvrk.vrka.UrlExpirationPolicy
import com.mvrk.vrka.VideoQuality
import com.mvrk.vrka.VrkaDownloadManager
import com.mvrk.vrka.YtDlpInfoJsonPolicy
import com.mvrk.vrka.storage.InMemoryDownloadSegmentStore
import com.mvrk.vrka.storage.JobJsonCodec
import com.mvrk.vrka.storage.RoomStorageRepository
import com.mvrk.vrka.storage.VrkaDatabase
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.net.InetSocketAddress
import java.security.SecureRandom
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34])
class ResumeEngineV2IntegrationTest {

    private lateinit var context: Context
    private lateinit var testDir: File
    private val servers = CopyOnWriteArrayList<HttpServer>()

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        testDir = File(context.cacheDir, "resume-v2-${System.nanoTime()}").apply { mkdirs() }
        DownloadTransferRuntime.resetForTesting()
    }

    @After
    fun tearDown() {
        DownloadTransferRuntime.resetForTesting()
        servers.forEach { runCatching { it.stop(0) } }
        servers.clear()
        testDir.deleteRecursively()
    }

    private fun startServer(): HttpServer =
        HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).also {
            it.start()
            servers.add(it)
        }

    private fun samplePayload(size: Int, seed: Int = 17): ByteArray = ByteArray(size) { i ->
        ((i * 31 + seed) xor (i ushr 5)).toByte()
    }

    private class InProcessAesGcmCipherProvider : ResumeCipherProvider {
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
            require(ciphertext.size > 13 && ciphertext[0] == 1.toByte())
            val iv = ciphertext.copyOfRange(1, 13)
            val body = ciphertext.copyOfRange(13, ciphertext.size)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
            return cipher.doFinal(body)
        }
    }

    @Test
    fun `multi-connection resume requests 64 KiB overlap window, verifies disk tail, and flushes within 2 seconds`() = runBlocking {
        val payload = samplePayload(320 * 1024)
        val server = startServer()
        val pauseAfterChunk = CountDownLatch(1)
        val resumeRangeHeaders = CopyOnWriteArrayList<String>()
        val requestCount = AtomicInteger(0)

        val clockNow = AtomicLong(10_000L)
        server.createContext("/media.mp4") { exchange ->
            val method = exchange.requestMethod
            if (method == "HEAD") {
                exchange.responseHeaders.add("Accept-Ranges", "bytes")
                exchange.responseHeaders.add("ETag", "\"etag-overlap\"")
                exchange.responseHeaders.add("Content-Type", "video/mp4")
                exchange.responseHeaders.add("Content-Length", payload.size.toString())
                exchange.sendResponseHeaders(200, -1)
                exchange.close()
                return@createContext
            }
            val rangeHeader = exchange.requestHeaders.getFirst("Range").orEmpty()
            val match = Regex("""bytes=(\d+)-(\d+)""").find(rangeHeader)
            if (match == null) {
                exchange.sendResponseHeaders(400, -1)
                exchange.close()
                return@createContext
            }
            val start = match.groupValues[1].toInt()
            val end = match.groupValues[2].toInt().coerceAtMost(payload.size - 1)
            val reqIdx = requestCount.incrementAndGet()
            if (start == 0 && end == 0) {
                exchange.responseHeaders.add("Accept-Ranges", "bytes")
                exchange.responseHeaders.add("ETag", "\"etag-overlap\"")
                exchange.responseHeaders.add("Content-Range", "bytes 0-0/${payload.size}")
                exchange.sendResponseHeaders(206, 1L)
                exchange.responseBody.use { it.write(payload, 0, 1) }
                return@createContext
            }
            if (start > 0) resumeRangeHeaders += rangeHeader

            val totalSlice = end - start + 1
            exchange.responseHeaders.add("Content-Range", "bytes $start-$end/${payload.size}")
            exchange.responseHeaders.add("ETag", "\"etag-overlap\"")
            exchange.sendResponseHeaders(206, totalSlice.toLong())
            exchange.responseBody.use { out ->
                if (reqIdx == 1) {
                    val chunk1 = (48 * 1024).coerceAtMost(totalSlice)
                    val chunk2 = (48 * 1024).coerceAtMost(totalSlice - chunk1)
                    out.write(payload, start, chunk1)
                    out.flush()
                    Thread.sleep(40)
                    // Simulate > 2s elapsed before the next read so timed checkpoint flush fires under 256 KiB.
                    clockNow.set(12_500L)
                    if (chunk2 > 0) {
                        out.write(payload, start + chunk1, chunk2)
                        out.flush()
                    }
                    pauseAfterChunk.countDown()
                    Thread.sleep(600)
                } else {
                    out.write(payload, start, totalSlice)
                }
            }
        }

        val segmentStore = InMemoryDownloadSegmentStore()
        val downloader = MultiConnectionHttpDownloader(
            segmentStore = segmentStore,
            clock = { clockNow.get() },
            allowLoopbackForTest = true,
        )
        val staging = File(testDir, "stage-overlap").apply { mkdirs() }
        val url = "http://127.0.0.1:${server.address.port}/media.mp4"
        val jobId = "11111111-1111-4111-8111-111111111111"

        val handle1 = MultiConnectionCancellationHandle()
        val firstResult = coroutineScopeBlock@ run {
            val runner = async(Dispatchers.IO) {
                downloader.download(
                    jobId = jobId,
                    sourceUrl = url,
                    pageUrl = null,
                    baseHeaders = emptyMap(),
                    stagingDirectory = staging,
                    mode = MediaMode.VIDEO,
                    audioFormat = AudioFormat.MP3,
                    connectionCount = 1,
                    handle = handle1,
                    onProgress = {},
                )
            }
            assertTrue(pauseAfterChunk.await(5, TimeUnit.SECONDS))
            delay(150)
            val savedBeforePause = segmentStore.forJob(jobId)
            assertTrue(savedBeforePause.any { it.downloadedBytes in 1 until payload.size.toLong() })
            handle1.pause()
            runner.await()
        }
        assertTrue(firstResult is MultiConnectionResult.Paused)

        val partBytesOnPause = File(staging, "seg-0.part").length()
        assertTrue(partBytesOnPause > MultiConnectionHttpDownloader.OVERLAP_BYTES)

        val handle2 = MultiConnectionCancellationHandle()
        val secondResult = downloader.download(
            jobId = jobId,
            sourceUrl = url,
            pageUrl = null,
            baseHeaders = emptyMap(),
            stagingDirectory = staging,
            mode = MediaMode.VIDEO,
            audioFormat = AudioFormat.MP3,
            connectionCount = 1,
            handle = handle2,
            onProgress = {},
        )
        assertTrue(secondResult is MultiConnectionResult.Completed)
        val completed = secondResult as MultiConnectionResult.Completed
        assertTrue(completed.resumedFromCheckpoint)
        assertTrue(completed.overlapVerified)
        assertFalse(completed.overlapMismatchRestarted)
        assertArrayEquals(payload, completed.outputFile.readBytes())

        val expectedRangeStart = partBytesOnPause - MultiConnectionHttpDownloader.OVERLAP_BYTES
        assertTrue(
            "Expected overlap Range starting at $expectedRangeStart, got $resumeRangeHeaders",
            resumeRangeHeaders.any { it.startsWith("bytes=$expectedRangeStart-") },
        )
    }

    @Test
    fun `64 KiB overlap mismatch restarts corrupted segment cleanly instead of splicing corrupt bytes`() = runBlocking {
        val payload = samplePayload(220 * 1024, seed = 9)
        val server = startServer()
        val pauseSignal = CountDownLatch(1)

        server.createContext("/mismatch.mp4") { exchange ->
            val rangeHeader = exchange.requestHeaders.getFirst("Range").orEmpty()
            val match = Regex("""bytes=(\d+)-(\d+)""").find(rangeHeader)
            if (exchange.requestMethod == "HEAD") {
                exchange.responseHeaders.add("Accept-Ranges", "bytes")
                exchange.responseHeaders.add("Content-Length", payload.size.toString())
                exchange.sendResponseHeaders(200, -1)
                exchange.close()
                return@createContext
            }
            val start = match!!.groupValues[1].toInt()
            val end = match.groupValues[2].toInt().coerceAtMost(payload.size - 1)
            val len = end - start + 1
            exchange.responseHeaders.add("Accept-Ranges", "bytes")
            exchange.responseHeaders.add("Content-Range", "bytes $start-$end/${payload.size}")
            exchange.sendResponseHeaders(206, len.toLong())
            exchange.responseBody.use { out ->
                if (start == 0 && pauseSignal.count > 0) {
                    out.write(payload, 0, 96 * 1024)
                    out.flush()
                    pauseSignal.countDown()
                    Thread.sleep(500)
                } else {
                    out.write(payload, start, len)
                }
            }
        }

        val segmentStore = InMemoryDownloadSegmentStore()
        val downloader = MultiConnectionHttpDownloader(segmentStore = segmentStore, allowLoopbackForTest = true)
        val staging = File(testDir, "stage-mismatch").apply { mkdirs() }
        val url = "http://127.0.0.1:${server.address.port}/mismatch.mp4"
        val jobId = "22222222-2222-4222-8222-222222222222"

        val h1 = MultiConnectionCancellationHandle()
        val r1 = run {
            val job = async(Dispatchers.IO) {
                downloader.download(jobId, url, null, emptyMap(), staging, MediaMode.VIDEO, AudioFormat.MP3, 1, h1) {}
            }
            assertTrue(pauseSignal.await(5, TimeUnit.SECONDS))
            delay(100)
            h1.pause()
            job.await()
        }
        assertTrue(r1 is MultiConnectionResult.Paused)

        // Corrupt a single byte inside the 64 KiB overlap tail on disk.
        val partFile = File(staging, "seg-0.part")
        val diskBytes = partFile.readBytes()
        diskBytes[diskBytes.size - 128] = (diskBytes[diskBytes.size - 128].toInt() xor 0xFF).toByte()
        partFile.writeBytes(diskBytes)

        val h2 = MultiConnectionCancellationHandle()
        val r2 = downloader.download(jobId, url, null, emptyMap(), staging, MediaMode.VIDEO, AudioFormat.MP3, 1, h2) {}
        assertTrue(r2 is MultiConnectionResult.Completed)
        val done = r2 as MultiConnectionResult.Completed
        assertTrue(done.overlapMismatchRestarted)
        assertArrayEquals(payload, done.outputFile.readBytes())
    }

    @Test
    fun `http 403 or 410 expiration returns LinkExpired without deleting partial segments`() = runBlocking {
        val payload = samplePayload(128 * 1024)
        val server = startServer()
        val expiredNow = AtomicBoolean(false)

        server.createContext("/expiring.mp4") { exchange ->
            if (expiredNow.get()) {
                exchange.sendResponseHeaders(410, -1)
                exchange.close()
                return@createContext
            }
            if (exchange.requestMethod == "HEAD") {
                exchange.responseHeaders.add("Accept-Ranges", "bytes")
                exchange.responseHeaders.add("ETag", "\"exp-etag\"")
                exchange.responseHeaders.add("Content-Length", payload.size.toString())
                exchange.sendResponseHeaders(200, -1)
                exchange.close()
                return@createContext
            }
            val match = Regex("""bytes=(\d+)-(\d+)""").find(exchange.requestHeaders.getFirst("Range").orEmpty())!!
            val start = match.groupValues[1].toInt()
            val end = match.groupValues[2].toInt().coerceAtMost(payload.size - 1)
            exchange.responseHeaders.add("ETag", "\"exp-etag\"")
            exchange.responseHeaders.add("Content-Range", "bytes $start-$end/${payload.size}")
            exchange.sendResponseHeaders(206, (end - start + 1).toLong())
            exchange.responseBody.use { out ->
                out.write(payload, start, 64 * 1024)
                out.flush()
                Thread.sleep(400)
            }
        }

        val segmentStore = InMemoryDownloadSegmentStore()
        val downloader = MultiConnectionHttpDownloader(segmentStore = segmentStore, allowLoopbackForTest = true)
        val staging = File(testDir, "stage-410").apply { mkdirs() }
        val url = "http://127.0.0.1:${server.address.port}/expiring.mp4"
        val jobId = "33333333-3333-4333-8333-333333333333"

        val h1 = MultiConnectionCancellationHandle()
        val pauseRun = run {
            val t = async(Dispatchers.IO) {
                downloader.download(jobId, url, null, emptyMap(), staging, MediaMode.VIDEO, AudioFormat.MP3, 1, h1) {}
            }
            delay(150)
            h1.pause()
            t.await()
        }
        assertTrue(pauseRun is MultiConnectionResult.Paused)
        assertTrue(File(staging, "seg-0.part").length() > 0L)

        expiredNow.set(true)
        val h2 = MultiConnectionCancellationHandle()
        val expiredResult = downloader.download(jobId, url, null, emptyMap(), staging, MediaMode.VIDEO, AudioFormat.MP3, 1, h2) {}
        assertTrue(expiredResult is MultiConnectionResult.LinkExpired)
        assertEquals(410, (expiredResult as MultiConnectionResult.LinkExpired).statusCode)
        assertTrue("Partial file must stay preserved after 410 expiry", File(staging, "seg-0.part").length() > 0L)
    }

    @Test
    fun `hls manifest refresh skips already completed segments without re-fetching`() = runBlocking {
        val segs = Array(4) { idx -> samplePayload(8 * 1024, seed = idx + 1) }
        val hitCounts = Array(4) { AtomicInteger(0) }
        val manifestExpired = AtomicBoolean(false)
        val server = startServer()

        server.createContext("/stream/old.m3u8") { exchange ->
            if (manifestExpired.get()) {
                exchange.sendResponseHeaders(403, -1)
                exchange.close()
                return@createContext
            }
            val body = """
                #EXTM3U
                #EXT-X-VERSION:3
                #EXTINF:4.0,
                /stream/seg0.ts
                #EXTINF:4.0,
                /stream/seg1.ts
                #EXTINF:4.0,
                /stream/seg2.ts
                #EXTINF:4.0,
                /stream/seg3.ts
                #EXT-X-ENDLIST
            """.trimIndent().toByteArray()
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.createContext("/stream/refreshed.m3u8") { exchange ->
            val body = """
                #EXTM3U
                #EXT-X-VERSION:3
                #EXTINF:4.0,
                /stream/seg0.ts?tok=fresh
                #EXTINF:4.0,
                /stream/seg1.ts?tok=fresh
                #EXTINF:4.0,
                /stream/seg2.ts?tok=fresh
                #EXTINF:4.0,
                /stream/seg3.ts?tok=fresh
                #EXT-X-ENDLIST
            """.trimIndent().toByteArray()
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        for (i in 0..3) {
            server.createContext("/stream/seg$i.ts") { exchange ->
                hitCounts[i].incrementAndGet()
                exchange.sendResponseHeaders(200, segs[i].size.toLong())
                exchange.responseBody.use { it.write(segs[i]) }
            }
        }

        val hls = HlsDashResumableDownloader(allowLoopbackForTest = true)
        val staging = File(testDir, "stage-hls").apply { mkdirs() }
        val h1 = MultiConnectionCancellationHandle()
        val seg2Reached = CountDownLatch(1)

        val r1 = hls.downloadMediaPlaylist(
            manifestUrl = "http://127.0.0.1:${server.address.port}/stream/old.m3u8",
            headers = emptyMap(),
            stagingDirectory = staging,
            mode = MediaMode.AUDIO,
            audioFormat = AudioFormat.MP3,
            handle = h1,
            onProgress = { progress ->
                if (progress.completedSegments >= 2 && seg2Reached.count > 0) {
                    seg2Reached.countDown()
                    h1.pause()
                }
            },
        )
        assertTrue(r1 is HlsResumeResult.Paused)
        assertEquals(1, hitCounts[0].get())
        assertEquals(1, hitCounts[1].get())

        // Old manifest expires -> returns LinkExpired
        manifestExpired.set(true)
        val rExpired = hls.downloadMediaPlaylist(
            manifestUrl = "http://127.0.0.1:${server.address.port}/stream/old.m3u8",
            headers = emptyMap(),
            stagingDirectory = staging,
            mode = MediaMode.AUDIO,
            audioFormat = AudioFormat.MP3,
            handle = MultiConnectionCancellationHandle(),
            onProgress = {},
        )
        assertTrue(rExpired is HlsResumeResult.LinkExpired)

        // Tier 2 provides refreshed manifest URL -> skips segments 0 & 1 completely!
        val r2 = hls.downloadMediaPlaylist(
            manifestUrl = "http://127.0.0.1:${server.address.port}/stream/refreshed.m3u8",
            headers = emptyMap(),
            stagingDirectory = staging,
            mode = MediaMode.AUDIO,
            audioFormat = AudioFormat.MP3,
            handle = MultiConnectionCancellationHandle(),
            onProgress = {},
        )
        assertTrue(r2 is HlsResumeResult.Completed)
        val completed = r2 as HlsResumeResult.Completed
        assertEquals(2, completed.skippedCompletedSegments)
        assertEquals(1, hitCounts[0].get())
        assertEquals(1, hitCounts[1].get())
        assertEquals(1, hitCounts[2].get())
        assertEquals(1, hitCounts[3].get())
        val expected = segs[0] + segs[1] + segs[2] + segs[3]
        assertArrayEquals(expected, completed.outputFile.readBytes())
    }

    @Test
    fun `resume credential store encrypts cookies and headers, rejects tampering, honors 24h ttl, and deletes cleanly`() {
        val now = AtomicLong(1_700_000_000_000L)
        val storeDir = File(testDir, "cred-store")
        val cipher = InProcessAesGcmCipherProvider()
        val store = ResumeCredentialStore(storeDir, cipherProvider = cipher, clock = { now.get() })
        val jobId = "44444444-4444-4444-8444-444444444444"

        val saved = store.save(
            ResumeCredentialBundle(
                jobId = jobId,
                mediaUrl = "https://cdn.example.com/video.mp4?expire=1700086400",
                pageUrl = "https://example.com/watch",
                mediaKind = "direct",
                headers = mapOf("Referer" to "https://example.com/watch"),
                scopedTransferHeaders = mapOf("Cookie" to "sid=secret_session_value", "Authorization" to "Bearer topsecret"),
                createdAt = now.get(),
            )
        )
        assertTrue(saved)
        val rawOnDisk = File(storeDir, "$jobId.enc").readText(Charsets.ISO_8859_1)
        assertFalse("Plaintext secret must never exist on disk", rawOnDisk.contains("secret_session_value"))
        assertFalse("Plaintext auth must never exist on disk", rawOnDisk.contains("topsecret"))

        val loaded = store.load(jobId)!!
        assertEquals("sid=secret_session_value", loaded.scopedTransferHeaders["Cookie"])

        // Tamper ciphertext -> fails authentication and auto-deletes corrupt blob
        val file = File(storeDir, "$jobId.enc")
        val bytes = file.readBytes()
        bytes[bytes.size - 1] = (bytes[bytes.size - 1].toInt() xor 0x01).toByte()
        file.writeBytes(bytes)
        assertNull(store.load(jobId))
        assertFalse(file.exists())

        // Re-save and expire past 24h TTL
        store.save(
            ResumeCredentialBundle(
                jobId = jobId,
                mediaUrl = "https://cdn.example.com/video.mp4",
                pageUrl = "https://example.com/watch",
                mediaKind = "direct",
                createdAt = now.get(),
            )
        )
        now.addAndGet(ResumeCredentialStore.DEFAULT_TTL_MILLIS + 1L)
        assertNull(store.load(jobId))
        assertFalse(file.exists())
    }

    @Test
    fun `url expiration policy, persistent cache pruning, and info json policy enforce resume boundaries`() {
        val nowSec = 1_700_000_000L
        assertEquals(1_700_000_100L, UrlExpirationPolicy.extractExpiryEpochSeconds("https://example.com/v.mp4?expire=1700000100&sig=ok"))
        assertTrue(UrlExpirationPolicy.isExpiredOrNearExpiry("https://example.com/v.mp4?expire=${nowSec + 10}", nowSec))
        assertFalse(UrlExpirationPolicy.isExpiredOrNearExpiry("https://example.com/v.mp4?expire=${nowSec + 3600}", nowSec))

        val cacheDir = File(testDir, "ytdlp-cache-test").apply { mkdirs() }
        val f1 = File(cacheDir, "old.bin").apply { writeBytes(ByteArray(200)); setLastModified(1000L) }
        val f2 = File(cacheDir, "new.bin").apply { writeBytes(ByteArray(200)); setLastModified(2000L) }
        CacheDirectoryPolicy.pruneIfOversized(cacheDir, maxBytes = 250L, targetBytes = 200L)
        assertFalse("Oldest cache file must be pruned LRU", f1.exists())
        assertTrue("Newest cache file should survive under target", f2.exists())

        val staging = File(testDir, "info-json-test").apply { mkdirs() }
        val job = DownloadJob(
            id = "55555555-5555-4555-8555-555555555555",
            request = DownloadRequest(url = "https://example.com/watch", mode = MediaMode.VIDEO, quality = VideoQuality.BEST),
        )
        val infoFile = YtDlpInfoJsonPolicy.infoJsonFile(staging)
        infoFile.writeText("""{"url":"https://cdn.example.com/m.mp4?expire=${nowSec + 600}"}""")
        assertTrue(YtDlpInfoJsonPolicy.hasUsableInfoJson(job, staging, nowMillis = nowSec * 1000L))
        infoFile.writeText("""{"url":"https://cdn.example.com/m.mp4?expire=${nowSec + 5}"}""")
        assertFalse(YtDlpInfoJsonPolicy.hasUsableInfoJson(job, staging, nowMillis = nowSec * 1000L))
    }

    @Test
    fun `vrka download manager supports idempotent resume, process restart credential restore, retry preservation, and diagnostics cap`() = runBlocking {
        val payload = samplePayload(192 * 1024)
        val server = startServer()
        val failNextAsExpired = AtomicBoolean(false)
        val pauseSignal = CountDownLatch(1)

        server.createContext("/full.mp4") { exchange ->
            if (failNextAsExpired.get()) {
                exchange.sendResponseHeaders(403, -1)
                exchange.close()
                return@createContext
            }
            if (exchange.requestMethod == "HEAD") {
                exchange.responseHeaders.add("Accept-Ranges", "bytes")
                exchange.responseHeaders.add("ETag", "\"mgr-etag\"")
                exchange.responseHeaders.add("Content-Length", payload.size.toString())
                exchange.responseHeaders.add("Content-Type", "video/mp4")
                exchange.sendResponseHeaders(200, -1)
                exchange.close()
                return@createContext
            }
            val match = Regex("""bytes=(\d+)-(\d+)""").find(exchange.requestHeaders.getFirst("Range").orEmpty())!!
            val start = match.groupValues[1].toInt()
            val end = match.groupValues[2].toInt().coerceAtMost(payload.size - 1)
            exchange.responseHeaders.add("ETag", "\"mgr-etag\"")
            exchange.responseHeaders.add("Content-Range", "bytes $start-$end/${payload.size}")
            exchange.sendResponseHeaders(206, (end - start + 1).toLong())
            exchange.responseBody.use { out ->
                if (start == 0 && end > 0 && pauseSignal.count > 0) {
                    out.write(payload, 0, 80 * 1024)
                    out.flush()
                    pauseSignal.countDown()
                    Thread.sleep(600)
                } else {
                    out.write(payload, start, end - start + 1)
                }
            }
        }

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val db = Room.inMemoryDatabaseBuilder(context, VrkaDatabase::class.java).allowMainThreadQueries().build()
        try {
            val repo = RoomStorageRepository(db)
            val ops = PublicationJournalRecoveryTest.TestPublicationStorageOps(testDir)
            val stagingRoot = File(testDir, "mgr-staging").apply { mkdirs() }
            val settings = SettingsRepository(
                context,
                MutableStateFlow(
                    AppSettings(
                        saveLocationMode = SaveLocationMode.REMEMBER_LOCATION,
                        multiConnectionEnabled = true,
                        multiConnectionCount = 1,
                    ),
                ),
            )
            val publisher = OutputPublisher(context, settings, repo.publicationStore, ops)
            val diag = DiagnosticStore(File(testDir, "diag"), scope)
            val credStore = ResumeCredentialStore(File(testDir, "cred"), InProcessAesGcmCipherProvider())
            val jobId = "66666666-6666-4666-8666-666666666666"
            val url = "http://127.0.0.1:${server.address.port}/full.mp4"

            credStore.save(
                ResumeCredentialBundle(
                    jobId = jobId,
                    mediaUrl = url,
                    pageUrl = "https://example.com/watch",
                    mediaKind = "direct",
                    scopedTransferHeaders = mapOf("Cookie" to "tok=abc"),
                )
            )

            // Also verify JobJsonCodec omits credentials so plain JSON stays secret-free
            val encodedReq = JobJsonCodec.encodeRequest(
                DownloadRequest(
                    url = "https://example.com/watch",
                    mode = MediaMode.VIDEO,
                    quality = VideoQuality.BEST,
                    resolvedMediaUrl = url,
                    resolvedHeaders = mapOf("Cookie" to "tok=abc"),
                )
            )
            assertFalse(encodedReq.contains("tok=abc"))

            val pausedJob = DownloadJob(
                id = jobId,
                request = DownloadRequest(url = "https://example.com/watch", mode = MediaMode.VIDEO, quality = VideoQuality.BEST),
                title = "Sample Video",
                state = JobState.PAUSED,
                detail = "Paused",
                progress = 40f,
                downloadedBytes = 80 * 1024L,
                reportedTotalBytes = payload.size.toLong(),
            )
            // Seed a second partial FAILED job and queued PAUSED cancel job first so FK download_jobs exists before segments.
            val retryJobId = "77777777-7777-4777-8777-777777777777"
            val cancelJobId = "88888888-8888-4888-8888-888888888888"
            val failedRetryJob = DownloadJob(
                id = retryJobId,
                request = DownloadRequest(url = "https://example.com/watch2", mode = MediaMode.VIDEO, quality = VideoQuality.BEST),
                title = "Retry Partial Video",
                state = JobState.FAILED,
                detail = "Network timeout",
                progress = 40f,
                downloadedBytes = 80 * 1024L,
                reportedTotalBytes = payload.size.toLong(),
            )
            val queuedCancelJob = DownloadJob(
                id = cancelJobId,
                request = DownloadRequest(url = "https://example.com/watch3", mode = MediaMode.VIDEO, quality = VideoQuality.BEST),
                title = "Cancel Wipe Video",
                state = JobState.PAUSED,
                detail = "Paused",
            )
            assertTrue(repo.jobPersistence.save(listOf(pausedJob, failedRetryJob, queuedCancelJob), emptySet()).success)

            File(stagingRoot, jobId).apply { mkdirs() }
            val segFile = File(File(stagingRoot, jobId), "seg-0.part")
            segFile.writeBytes(payload.copyOfRange(0, 80 * 1024))
            repo.segmentStore.replaceForJob(
                jobId,
                listOf(
                    com.mvrk.vrka.storage.DownloadSegmentRecord(
                        jobId = jobId,
                        segmentIndex = 0,
                        url = url,
                        startByte = 0L,
                        endByte = (payload.size - 1).toLong(),
                        downloadedBytes = segFile.length(),
                        totalBytes = payload.size.toLong(),
                        etag = "\"mgr-etag\"",
                        partFilename = "seg-0.part",
                    )
                ),
            )

            File(stagingRoot, retryJobId).apply { mkdirs() }
            val retrySeg = File(File(stagingRoot, retryJobId), "seg-0.part")
            retrySeg.writeBytes(payload.copyOfRange(0, 80 * 1024))
            repo.segmentStore.replaceForJob(
                retryJobId,
                listOf(
                    com.mvrk.vrka.storage.DownloadSegmentRecord(
                        jobId = retryJobId,
                        segmentIndex = 0,
                        url = url,
                        startByte = 0L,
                        endByte = (payload.size - 1).toLong(),
                        downloadedBytes = retrySeg.length(),
                        totalBytes = payload.size.toLong(),
                        etag = "\"mgr-etag\"",
                        partFilename = "seg-0.part",
                    )
                ),
            )
            credStore.save(
                ResumeCredentialBundle(
                    jobId = retryJobId,
                    mediaUrl = url,
                    pageUrl = "https://example.com/watch2",
                    mediaKind = "direct",
                )
            )
            credStore.save(
                ResumeCredentialBundle(
                    jobId = cancelJobId,
                    mediaUrl = url,
                    pageUrl = "https://example.com/watch3",
                    mediaKind = "direct",
                )
            )

            val mgr2 = VrkaDownloadManager(
                context = context,
                settingsRepository = settings,
                scope = scope,
                customStore = repo.jobPersistence,
                customPublisher = publisher,
                customRepository = repo,
                customStagingRoot = stagingRoot,
                autoRecoverOnInit = false,
                runtimeInitOverride = {},
                streamValidationOverride = { _, _ -> },
                customDiagnosticStore = diag,
                customMultiConnectionDownloader = com.mvrk.vrka.engine.MultiConnectionHttpDownloader(
                    segmentStore = repo.segmentStore,
                    allowLoopbackForTest = true,
                ),
                customHlsResumableDownloader = HlsDashResumableDownloader(allowLoopbackForTest = true),
                customResumeCredentialStore = credStore,
            ).apply {
                allowLoopbackNetworkForTest = true
            }

            // Wait for initial load
            val deadline = System.currentTimeMillis() + 5_000L
            while (mgr2.jobs.value.none { it.id == jobId } && System.currentTimeMillis() < deadline) {
                delay(50)
            }

            // Idempotent rapid double resume()
            mgr2.resume(jobId)
            mgr2.resume(jobId)
            val afterResume = mgr2.jobs.value.first { it.id == jobId }
            assertEquals("Resuming…", afterResume.detail)

            val doneDeadline = System.currentTimeMillis() + 8_000L
            while (mgr2.jobs.value.first { it.id == jobId }.state != JobState.DONE && System.currentTimeMillis() < doneDeadline) {
                delay(50)
            }
            assertEquals(JobState.DONE, mgr2.jobs.value.first { it.id == jobId }.state)
            assertNull("Terminal DONE must wipe ResumeCredentialStore", credStore.load(jobId))

            // Retry FAILED partial job -> preserves .part and completes cleanly!
            mgr2.retry(retryJobId)
            assertTrue("Partial seg-0.part must be preserved across retry()", retrySeg.exists())
            val retryDeadline = System.currentTimeMillis() + 8_000L
            while (mgr2.jobs.value.first { it.id == retryJobId }.state != JobState.DONE && System.currentTimeMillis() < retryDeadline) {
                delay(50)
            }
            assertEquals(JobState.DONE, mgr2.jobs.value.first { it.id == retryJobId }.state)

            // Cancel wipes credentials immediately
            assertNotNull(credStore.load(cancelJobId))
            mgr2.cancel(cancelJobId)
            delay(200)
            assertNull(credStore.load(cancelJobId))

            // Verify no resume_events telemetry file is created and genuine resume failures format clearly
            delay(100)
            assertFalse(File(context.filesDir, "resume_events.json").exists())
            assertFalse(File(context.filesDir, "resume_events.json.tmp").exists())
            assertEquals(
                "Expired link",
                ResumeFailureFormatter.formatSummary("HTTP 403 link expired", isResumeContext = true),
            )
            assertEquals(
                "Server does not support resuming",
                ResumeFailureFormatter.formatSummary("Server does not support byte-range requests", isResumeContext = true),
            )
            assertEquals(
                "File changed",
                ResumeFailureFormatter.formatSummary("64 KiB overlap mismatch", isResumeContext = true),
            )
            assertEquals(
                "Page no longer offers the media",
                ResumeFailureFormatter.formatSummary("No playable media was observed", isResumeContext = true),
            )
            assertEquals(
                "Partial file missing",
                ResumeFailureFormatter.formatSummary("Partial file missing in staging", isResumeContext = true),
            )
        } finally {
            runCatching { scope.coroutineContext[Job]?.cancelAndJoin() }
            runCatching { db.close() }
        }
    }
}
