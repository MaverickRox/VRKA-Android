package com.mvrk.vrka.engine

import com.mvrk.vrka.AudioFormat
import com.mvrk.vrka.MediaMode
import com.mvrk.vrka.TestHttpsServerSupport
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.Collections
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class HlsDashResumableDownloaderTest {

    private lateinit var stagingDir: File
    private val servers = mutableListOf<HttpServer>()
    private val executors = mutableListOf<ExecutorService>()

    @Before
    fun setup() {
        stagingDir = Files.createTempDirectory("vrka_hls_unit_").toFile()
    }

    @After
    fun teardown() {
        servers.forEach { runCatching { it.stop(0) } }
        executors.forEach { runCatching { it.shutdownNow() } }
        stagingDir.deleteRecursively()
    }

    private fun startServer(): HttpServer =
        HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).also {
            val exec = Executors.newCachedThreadPool()
            it.executor = exec
            executors += exec
            it.start()
            servers += it
        }

    @Test
    fun `parses and downloads EXT-X-MAP and EXT-X-BYTERANGE with origin-scoped redirects`() = runBlocking {
        val blob = ByteArray(1024) { (it % 199).toByte() }
        // [0..127] = init map, [128..383] = seg 0, [384..639] = seg 1
        val initSlice = blob.copyOfRange(0, 128)
        val seg0Slice = blob.copyOfRange(128, 384)
        val seg1Slice = blob.copyOfRange(384, 640)

        val cdnB = TestHttpsServerSupport.startHttpsServer().also { servers += it }
        val cdnBSawCookie = AtomicBoolean(false)
        val cdnBSawAuth = AtomicBoolean(false)
        cdnB.createContext("/media/pack.mp4") { ex ->
            if (ex.requestHeaders.getFirst("Cookie") != null) cdnBSawCookie.set(true)
            if (ex.requestHeaders.getFirst("Authorization") != null) cdnBSawAuth.set(true)
            val range = ex.requestHeaders.getFirst("Range")!!
            val bounds = range.removePrefix("bytes=").split("-")
            val start = bounds[0].toInt()
            val end = bounds[1].toInt()
            val slice = blob.copyOfRange(start, end + 1)
            ex.responseHeaders.add("Content-Type", "video/mp4")
            ex.responseHeaders.add("Content-Range", "bytes $start-$end/${blob.size}")
            ex.sendResponseHeaders(206, slice.size.toLong())
            ex.responseBody.use { it.write(slice) }
        }

        val originA = TestHttpsServerSupport.startHttpsServer().also { servers += it }
        val originASawCookie = AtomicBoolean(false)
        originA.createContext("/stream/index.m3u8") { ex ->
            if (ex.requestHeaders.getFirst("Cookie") == "sid=hls") originASawCookie.set(true)
            val m3u8 = """
                #EXTM3U
                #EXT-X-VERSION:7
                #EXT-X-KEY:METHOD=NONE
                #EXT-X-MAP:URI="/stream/init_redir",BYTERANGE="128@0"
                #EXTINF:4.0,
                #EXT-X-BYTERANGE:256@128
                seg_redir
                #EXTINF:4.0,
                #EXT-X-BYTERANGE:256
                seg_redir
                #EXT-X-ENDLIST
            """.trimIndent().toByteArray()
            ex.responseHeaders.add("Content-Type", "application/vnd.apple.mpegurl")
            ex.sendResponseHeaders(200, m3u8.size.toLong())
            ex.responseBody.use { it.write(m3u8) }
        }
        originA.createContext("/stream/init_redir") { ex ->
            ex.responseHeaders.add("Location", "https://127.0.0.1:${cdnB.address.port}/media/pack.mp4")
            ex.sendResponseHeaders(302, -1)
            ex.close()
        }
        originA.createContext("/stream/seg_redir") { ex ->
            ex.responseHeaders.add("Location", "https://127.0.0.1:${cdnB.address.port}/media/pack.mp4")
            ex.sendResponseHeaders(302, -1)
            ex.close()
        }

        val downloader = TestHttpsServerSupport.testHlsDownloader(allowLoopback = true)
        val res = downloader.downloadMediaPlaylist(
            manifestUrl = "https://127.0.0.1:${originA.address.port}/stream/index.m3u8",
            headers = mapOf(
                "Cookie" to "sid=hls",
                "Authorization" to "Bearer secret",
                "User-Agent" to "VRKA-HLS/1.0",
            ),
            stagingDirectory = stagingDir,
            mode = MediaMode.AUDIO,
            audioFormat = AudioFormat.MP3,
            handle = MultiConnectionCancellationHandle(),
            onProgress = {},
        )

        assertTrue("Expected Completed, got $res", res is HlsResumeResult.Completed)
        val completed = res as HlsResumeResult.Completed
        assertArrayEquals(initSlice + seg0Slice + seg1Slice, completed.outputFile.readBytes())
        assertTrue(originASawCookie.get())
        assertFalse("Cross-origin redirect must strip Cookie", cdnBSawCookie.get())
        assertFalse("Cross-origin redirect must strip Authorization", cdnBSawAuth.get())
    }

    @Test
    fun `rejects encrypted EXT-X-KEY and challenge HTML payloads cleanly via FallbackToYtDlp`() = runBlocking {
        val downloader = HlsDashResumableDownloader(allowLoopbackForTest = true)

        val encryptedM3u8 = """
            #EXTM3U
            #EXT-X-KEY:METHOD=AES-128,URI="https://keys.example.com/key.bin"
            #EXTINF:5.0,
            seg0.ts
            #EXT-X-ENDLIST
        """.trimIndent()
        assertNull(downloader.parseMediaPlaylist("https://cdn.example.com/enc/index.m3u8", encryptedM3u8))

        val server = startServer()
        server.createContext("/challenge.m3u8") { ex ->
            val html = "<html><title>Just a moment...</title></html>".toByteArray()
            ex.responseHeaders.add("Content-Type", "text/html; charset=utf-8")
            ex.responseHeaders.add("cf-mitigated", "challenge")
            ex.sendResponseHeaders(200, html.size.toLong())
            ex.responseBody.use { it.write(html) }
        }
        server.createContext("/htmlseg.m3u8") { ex ->
            val m3u8 = "#EXTM3U\n#EXTINF:4.0,\n/blocked.ts\n#EXT-X-ENDLIST\n".toByteArray()
            ex.responseHeaders.add("Content-Type", "application/vnd.apple.mpegurl")
            ex.sendResponseHeaders(200, m3u8.size.toLong())
            ex.responseBody.use { it.write(m3u8) }
        }
        server.createContext("/blocked.ts") { ex ->
            val html = "<html>Access denied</html>".toByteArray()
            ex.responseHeaders.add("Content-Type", "text/html")
            ex.sendResponseHeaders(200, html.size.toLong())
            ex.responseBody.use { it.write(html) }
        }

        val challengeRes = downloader.downloadMediaPlaylist(
            manifestUrl = "http://127.0.0.1:${server.address.port}/challenge.m3u8",
            headers = emptyMap(),
            stagingDirectory = stagingDir,
            mode = MediaMode.AUDIO,
            audioFormat = AudioFormat.MP3,
            handle = MultiConnectionCancellationHandle(),
            onProgress = {},
        )
        assertTrue(challengeRes is HlsResumeResult.FallbackToYtDlp)

        val segHtmlRes = downloader.downloadMediaPlaylist(
            manifestUrl = "http://127.0.0.1:${server.address.port}/htmlseg.m3u8",
            headers = emptyMap(),
            stagingDirectory = stagingDir,
            mode = MediaMode.AUDIO,
            audioFormat = AudioFormat.MP3,
            handle = MultiConnectionCancellationHandle(),
            onProgress = {},
        )
        assertTrue(segHtmlRes is HlsResumeResult.FallbackToYtDlp)
        assertFalse(File(stagingDir, "media.ts").exists())
    }

    @Test
    fun `respects bounded 429 Retry-After and stops immediately without looping on 403`() = runBlocking {
        val sleeps = Collections.synchronizedList(mutableListOf<Long>())
        val retryAttempts = AtomicInteger(0)
        val forbiddenAttempts = AtomicInteger(0)
        val segData = ByteArray(512) { 42 }

        val server = startServer()
        server.createContext("/rate.m3u8") { ex ->
            val m3u8 = "#EXTM3U\n#EXTINF:4.0,\n/seg-ok.ts\n#EXT-X-ENDLIST\n".toByteArray()
            ex.responseHeaders.add("Content-Type", "application/vnd.apple.mpegurl")
            ex.sendResponseHeaders(200, m3u8.size.toLong())
            ex.responseBody.use { it.write(m3u8) }
        }
        server.createContext("/seg-ok.ts") { ex ->
            if (retryAttempts.incrementAndGet() == 1) {
                ex.responseHeaders.add("Retry-After", "1")
                ex.sendResponseHeaders(429, -1)
                ex.close()
                return@createContext
            }
            ex.responseHeaders.add("Content-Type", "video/mp2t")
            ex.sendResponseHeaders(200, segData.size.toLong())
            ex.responseBody.use { it.write(segData) }
        }
        server.createContext("/forbidden.m3u8") { ex ->
            forbiddenAttempts.incrementAndGet()
            ex.sendResponseHeaders(403, -1)
            ex.close()
        }

        val downloader = HlsDashResumableDownloader(sleeper = { ms -> sleeps += ms }, allowLoopbackForTest = true)
        val ok = downloader.downloadMediaPlaylist(
            manifestUrl = "http://127.0.0.1:${server.address.port}/rate.m3u8",
            headers = emptyMap(),
            stagingDirectory = stagingDir,
            mode = MediaMode.AUDIO,
            audioFormat = AudioFormat.MP3,
            handle = MultiConnectionCancellationHandle(),
            onProgress = {},
        )
        assertTrue(ok is HlsResumeResult.Completed)
        assertEquals(listOf(1000L), sleeps)
        assertArrayEquals(segData, (ok as HlsResumeResult.Completed).outputFile.readBytes())

        val expired = downloader.downloadMediaPlaylist(
            manifestUrl = "http://127.0.0.1:${server.address.port}/forbidden.m3u8",
            headers = emptyMap(),
            stagingDirectory = stagingDir,
            mode = MediaMode.AUDIO,
            audioFormat = AudioFormat.MP3,
            handle = MultiConnectionCancellationHandle(),
            onProgress = {},
        )
        assertTrue(expired is HlsResumeResult.LinkExpired)
        assertEquals(403, (expired as HlsResumeResult.LinkExpired).statusCode)
        assertEquals(1, forbiddenAttempts.get())
    }
}
