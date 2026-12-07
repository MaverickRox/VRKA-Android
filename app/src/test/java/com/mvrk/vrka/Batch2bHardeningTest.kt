package com.mvrk.vrka

import android.content.Intent
import android.net.Uri
import android.os.Build
import com.mvrk.vrka.engine.HlsDashResumableDownloader
import com.mvrk.vrka.engine.HlsResumeResult
import com.mvrk.vrka.engine.MultiConnectionCancellationHandle
import com.mvrk.vrka.engine.OversizedPayloadException
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.mozilla.geckoview.WebExtension
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.UPSIDE_DOWN_CAKE])
class Batch2bHardeningTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val servers = mutableListOf<HttpServer>()

    @Before
    fun setup() {
        ExtensionPermissionPolicy.resetForTesting()
    }

    @After
    fun teardown() {
        servers.forEach { runCatching { it.stop(0) } }
        ExtensionPermissionPolicy.resetForTesting()
    }

    private fun startServer(): HttpServer =
        HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).also {
            it.executor = Executors.newCachedThreadPool()
            it.start()
            servers += it
        }

    @Test
    fun sec05_hlsDownloaderBoundsPlaylistSegmentsInitMapAndCleansPartials() = runBlocking {
        val server = startServer()
        server.createContext("/huge_seg.m3u8") { ex ->
            val body = "#EXTM3U\n#EXTINF:4.0,\n/seg0.ts\n#EXT-X-ENDLIST\n".toByteArray()
            ex.responseHeaders.add("Content-Type", "application/vnd.apple.mpegurl")
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.createContext("/seg0.ts") { ex ->
            val data = ByteArray(2048) { 7 }
            ex.sendResponseHeaders(200, data.size.toLong())
            ex.responseBody.use { it.write(data) }
        }
        server.createContext("/huge_init.m3u8") { ex ->
            val body = "#EXTM3U\n#EXT-X-MAP:URI=\"/init.bin\"\n#EXTINF:4.0,\n/seg0.ts\n#EXT-X-ENDLIST\n".toByteArray()
            ex.responseHeaders.add("Content-Type", "application/vnd.apple.mpegurl")
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.createContext("/init.bin") { ex ->
            val data = ByteArray(2048) { 9 }
            ex.sendResponseHeaders(200, data.size.toLong())
            ex.responseBody.use { it.write(data) }
        }

        val staging1 = tempFolder.newFolder("hls-seg-cap")
        val smallSegDownloader = HlsDashResumableDownloader(
            allowLoopbackForTest = true,
            maxSegmentBytes = 512L,
        )
        val segRes = smallSegDownloader.downloadMediaPlaylist(
            manifestUrl = "http://127.0.0.1:${server.address.port}/huge_seg.m3u8",
            headers = emptyMap(),
            stagingDirectory = staging1,
            mode = MediaMode.AUDIO,
            audioFormat = AudioFormat.MP3,
            handle = MultiConnectionCancellationHandle(),
            onProgress = {},
        )
        assertTrue("Expected Failed on oversized segment, got $segRes", segRes is HlsResumeResult.Failed)
        assertTrue((segRes as HlsResumeResult.Failed).error is OversizedPayloadException)
        assertTrue(staging1.listFiles()?.none { it.name.endsWith(".part") } == true)

        val staging2 = tempFolder.newFolder("hls-init-cap")
        val smallInitDownloader = HlsDashResumableDownloader(
            allowLoopbackForTest = true,
            maxInitMapBytes = 512L,
        )
        val initRes = smallInitDownloader.downloadMediaPlaylist(
            manifestUrl = "http://127.0.0.1:${server.address.port}/huge_init.m3u8",
            headers = emptyMap(),
            stagingDirectory = staging2,
            mode = MediaMode.AUDIO,
            audioFormat = AudioFormat.MP3,
            handle = MultiConnectionCancellationHandle(),
            onProgress = {},
        )
        assertTrue("Expected Failed on oversized init map, got $initRes", initRes is HlsResumeResult.Failed)
        assertTrue((initRes as HlsResumeResult.Failed).error is OversizedPayloadException)
        assertTrue(staging2.listFiles()?.none { it.name.endsWith(".tmp") } == true)

        // Excessive segment count rejected before scheduling HTTP calls
        val manySegmentsM3u8 = buildString {
            appendLine("#EXTM3U")
            repeat(50) { idx ->
                appendLine("#EXTINF:2.0,")
                appendLine("seg$idx.ts")
            }
            appendLine("#EXT-X-ENDLIST")
        }
        val cappedParserDownloader = HlsDashResumableDownloader(
            allowLoopbackForTest = true,
            maxTotalSegments = 10,
        )
        assertThrows(OversizedPayloadException::class.java) {
            cappedParserDownloader.parseMediaPlaylist("https://cdn.example.test/m.m3u8", manySegmentsM3u8)
        }
        Unit
    }

    @Test
    fun sec06_extensionMetaDataFailsClosedWhenNullAndRetriesOnce() = runBlocking {
        // Persistent null metadata must be denied (fail closed)
        val persistentNull = ExtensionPermissionPolicy.verifyExtensionMetaDataWithSingleRetry(
            extensionId = GeckoRuntimeManager.UBLOCK_ID,
            initialMetaData = null,
            requeryMetaData = { null },
        )
        assertFalse(persistentNull.allowed)
        assertTrue(persistentNull.reason.contains("unavailable"))

        // Direct call with null metadata fails closed
        assertFalse(ExtensionPermissionPolicy.verifyInstalledMetaData(GeckoRuntimeManager.MEDIA_DETECTOR_ID, null))

        // Transient null followed by valid metadata on retry succeeds
        val validMeta = allocateMetaData(
            requiredPermissions = arrayOf("webRequest", "webRequestBlocking", "tabs", "storage"),
            requiredOrigins = arrayOf("<all_urls>"),
        )
        val recovered = ExtensionPermissionPolicy.verifyExtensionMetaDataWithSingleRetry(
            extensionId = GeckoRuntimeManager.UBLOCK_ID,
            initialMetaData = null,
            requeryMetaData = { validMeta },
        )
        assertTrue(recovered.reason, recovered.allowed)

        // Unexpected permission rejected even after retry
        val elevatedMeta = allocateMetaData(
            requiredPermissions = arrayOf("webRequest", "tabs", "nativeMessaging", "downloads"),
            requiredOrigins = arrayOf("<all_urls>"),
        )
        val denied = ExtensionPermissionPolicy.verifyExtensionMetaDataWithSingleRetry(
            extensionId = GeckoRuntimeManager.MEDIA_DETECTOR_ID,
            initialMetaData = elevatedMeta,
            requeryMetaData = { elevatedMeta },
        )
        assertFalse(denied.allowed)
    }

    @Test
    fun sec08_and_sec15_geckoMediaBridgeBoundsSanitizesAndDeduplicatesSeenUrls() {
        val bridge = GeckoMediaBridge()
        val trustedSender = fakeTrustedSender()

        val unicodeTitle = "日本語タイトル \u0000\u0007\u007F\r\n  Épisode 1 — " + "x".repeat(700)
        val overlongPageUrl = "https://page.example.test/watch?" + "a=".repeat(5000)
        val payload1 = JSONObject().put("type", "MEDIA_DETECTED").put(
            "candidate",
            JSONObject()
                .put("url", "https://cdn.example.test/video.mp4")
                .put("pageUrl", overlongPageUrl)
                .put("title", unicodeTitle)
                .put("kind", "Video\nInjected" + "Z".repeat(50))
                .put("resolution", "1920x1080\u0000" + "9".repeat(50))
                .put("mimeType", "video/mp4\r\n;codecs=avc1." + "a".repeat(200))
                .put("source", "network\u007F" + "s".repeat(50)),
        )
        bridge.onMessage("browser", payload1, trustedSender)

        // Second identical payload must be deduplicated cleanly
        bridge.onMessage("browser", payload1, trustedSender)
        assertEquals(1, bridge.candidates.value.size)

        val cand = bridge.candidates.value.single()
        assertEquals("", cand.pageUrl) // overlong > 8 KiB pageUrl rejected cleanly
        assertTrue(cand.title.length <= GeckoMediaBridge.MAX_TITLE_CHARS)
        assertTrue("Valid Unicode must be preserved", cand.title.contains("日本語タイトル") && cand.title.contains("Épisode"))
        assertFalse(cand.title.any { it.code < 0x20 || it.code == 0x7F })
        assertTrue(cand.kind.length <= GeckoMediaBridge.MAX_KIND_CHARS)
        assertTrue(cand.resolution.length <= GeckoMediaBridge.MAX_RESOLUTION_CHARS)
        assertTrue(cand.mimeType.length <= GeckoMediaBridge.MAX_MIME_CHARS)
        assertTrue(cand.source.length <= GeckoMediaBridge.MAX_SOURCE_CHARS)
        assertFalse(cand.kind.contains('\n'))
        assertFalse(cand.mimeType.contains('\r'))

        // Valid Unicode pageUrl under 8 KiB is preserved
        val payload2 = JSONObject().put("type", "MEDIA_DETECTED").put(
            "candidate",
            JSONObject()
                .put("url", "https://cdn.example.test/video2.mp4")
                .put("pageUrl", "https://page.example.test/watch/2")
                .put("title", "Clip 2"),
        )
        bridge.onMessage("browser", payload2, trustedSender)
        assertEquals(2, bridge.candidates.value.size)
        assertEquals("https://page.example.test/watch/2", bridge.candidates.value[1].pageUrl)
    }

    @Test
    fun sec09_xpiVerifierRejectsExcessiveEntriesUncompressedBombsAndRatioBombs() {
        fun buildZip(entries: List<Pair<String, ByteArray>>): File {
            val file = tempFolder.newFile("bomb-${System.nanoTime()}.xpi")
            val out = ByteArrayOutputStream()
            ZipOutputStream(out).use { zos ->
                for ((name, data) in entries) {
                    zos.putNextEntry(ZipEntry(name))
                    zos.write(data)
                    zos.closeEntry()
                }
            }
            file.writeBytes(out.toByteArray())
            return file
        }

        // Excessive entries
        val manyEntriesZip = buildZip((1..25).map { "f$it.txt" to byteArrayOf(1, 2, 3) })
        val entryErr = assertThrows(SecurityException::class.java) {
            XpiSignatureVerifier.verifyXpi(
                xpiFile = manyEntriesZip,
                expectedId = SecureComponentUpdater.UBLOCK_EXTENSION_ID,
                expectedVersion = "1.74.0",
                installedGeckoVersion = "161.0",
                maxEntries = 10,
            )
        }
        assertTrue(entryErr.message.orEmpty().contains("entry count"))

        // Ratio / uncompressed size bomb
        val highlyCompressible = ByteArray(256 * 1024) { 'A'.code.toByte() }
        val bombZip = buildZip(listOf("bomb.txt" to highlyCompressible))
        val uncompressedErr = assertThrows(SecurityException::class.java) {
            XpiSignatureVerifier.verifyXpi(
                xpiFile = bombZip,
                expectedId = SecureComponentUpdater.UBLOCK_EXTENSION_ID,
                expectedVersion = "1.74.0",
                installedGeckoVersion = "161.0",
                maxTotalUncompressedBytes = 100 * 1024L,
                maxCompressionRatio = 10_000L,
            )
        }
        assertTrue(uncompressedErr.message.orEmpty().contains("uncompressed bytes"))

        val ratioErr = assertThrows(SecurityException::class.java) {
            XpiSignatureVerifier.verifyXpi(
                xpiFile = bombZip,
                expectedId = SecureComponentUpdater.UBLOCK_EXTENSION_ID,
                expectedVersion = "1.74.0",
                installedGeckoVersion = "161.0",
                maxCompressionRatio = 10L,
            )
        }
        assertTrue(ratioErr.message.orEmpty().contains("compression ratio"))
    }

    @Test
    fun sec15_2_shareReceiverValidatesSendAndViewIntentsStrictly() {
        val sendValid = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, "Watch https://media.example.test/video/123 now")
        }
        assertEquals("https://media.example.test/video/123", ShareReceiverActivity.extractValidatedUrl(sendValid))

        val viewValid = Intent(Intent.ACTION_VIEW, Uri.parse("https://cdn.example.test/video.mp4"))
        assertEquals("https://cdn.example.test/video.mp4", ShareReceiverActivity.extractValidatedUrl(viewValid))

        val evilScript = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, "javascript:alert(1)")
        }
        assertNull(ShareReceiverActivity.extractValidatedUrl(evilScript))

        val fileIntent = Intent(Intent.ACTION_VIEW, Uri.parse("file:///data/local/tmp/x.mp4"))
        assertNull(ShareReceiverActivity.extractValidatedUrl(fileIntent))

        val loopbackIntent = Intent(Intent.ACTION_VIEW, Uri.parse("http://127.0.0.1/internal.mp4"))
        assertNull(ShareReceiverActivity.extractValidatedUrl(loopbackIntent))
    }

    @Test
    fun sec15_1_geckoMediaBridgeDeduplicatesEvictsBoundsAndResetsConcurrently() {
        val bridge = GeckoMediaBridge()
        val sender = fakeTrustedSender()

        // 1) Duplicate arrival with richer title updates existing entry without growing list.
        bridge.onMessage(
            "browser",
            JSONObject().put("type", "MEDIA_DETECTED").put(
                "candidate",
                JSONObject().put("url", "https://cdn.example.test/enrich.mp4").put("title", ""),
            ),
            sender,
        )
        bridge.onMessage(
            "browser",
            JSONObject().put("type", "MEDIA_DETECTED").put(
                "candidate",
                JSONObject().put("url", "https://cdn.example.test/enrich.mp4").put("title", "Enriched Title"),
            ),
            sender,
        )
        assertEquals(1, bridge.candidates.value.size)
        assertEquals("Enriched Title", bridge.candidates.value.single().title)

        // 2) Session reset clears both candidates and seenUrls.
        bridge.clear()
        assertTrue(bridge.candidates.value.isEmpty())

        // 3) Parallel callbacks stay bounded at MAX_SEEN_URLS (500) and _candidates takeLast(50).
        val workers = (0 until 8).map { worker ->
            Thread {
                for (i in 0 until 80) {
                    val idx = worker * 80 + i
                    bridge.onMessage(
                        "browser",
                        JSONObject().put("type", "MEDIA_DETECTED").put(
                            "candidate",
                            JSONObject().put("url", "https://cdn.example.test/seg_$idx.mp4").put("title", "Seg $idx"),
                        ),
                        sender,
                    )
                }
            }
        }
        workers.forEach { it.start() }
        workers.forEach { it.join() }

        val seenUrlsField = GeckoMediaBridge::class.java.getDeclaredField("seenUrls").apply { isAccessible = true }
        val seenSize = (seenUrlsField.get(bridge) as Set<*>).size
        assertEquals(500, seenSize)
        assertEquals(50, bridge.candidates.value.size)
    }

    @Test
    fun sec12_pathGuardsEnforcesContainmentExclusiveCreateAtomicReplaceAndRaceSafety() {
        val root = tempFolder.newFolder("confined-root")
        val sibling = tempFolder.newFolder("confined-root2")
        val outsideFile = File(sibling, "secret.txt").apply { writeText("outside") }

        // 1) Traversal and prefix-sibling escape checks
        assertFalse(PathGuards.isInsideDirectory(root, root))
        assertFalse(PathGuards.isInsideDirectory(root, outsideFile))
        assertFalse(PathGuards.isInsideDirectory(root, File(root, "../confined-root2/secret.txt")))
        assertFalse(PathGuards.isSafeSingleSegmentId("../escape"))
        assertFalse(PathGuards.isSafeSingleSegmentId("a/b"))
        assertTrue(PathGuards.isInsideOrEqualDirectory(root, root))
        assertThrows(SecurityException::class.java) {
            PathGuards.requireInside(root, File(root, "../escape.bin"))
        }

        // 2) Pre-existing regular destination rejected by openPrivateFileExclusive, safely replaced by replaceFileAtomic
        val target = PathGuards.requireInside(root, File(root, "artifact.dat"))
        PathGuards.openPrivateFileExclusive(root, target).use { it.write("v1".toByteArray()) }
        assertThrows(Exception::class.java) {
            PathGuards.openPrivateFileExclusive(root, target).use { it.write("clobber".toByteArray()) }
        }
        assertEquals("v1", target.readText())

        val staged = PathGuards.requireInside(root, File(root, "artifact.dat.tmp"))
        PathGuards.openPrivateFileExclusive(root, staged).use { it.write("v2".toByteArray()) }
        PathGuards.replaceFileAtomic(root, staged, target)
        assertEquals("v2", target.readText())
        assertFalse(staged.exists())

        // 3) Symbolic link checks when OS permits symlink creation (Developer Mode / Linux CI)
        val linkPath = File(root, "link-out.dat").toPath()
        val symlinkCreated = runCatching {
            Files.createSymbolicLink(linkPath, outsideFile.toPath())
            true
        }.getOrDefault(false)
        if (symlinkCreated) {
            assertFalse(PathGuards.isInsideDirectory(root, linkPath.toFile()))
            assertThrows(SecurityException::class.java) {
                PathGuards.openPrivateFileExclusive(root, linkPath.toFile())
            }
            val newStage = PathGuards.requireInside(root, File(root, "stage2.tmp"))
            PathGuards.openPrivateFileExclusive(root, newStage).use { it.write("v3".toByteArray()) }
            assertThrows(SecurityException::class.java) {
                PathGuards.replaceFileAtomic(root, newStage, linkPath.toFile())
            }
            assertEquals("outside", outsideFile.readText())
        }

        // 4) Concurrent exclusive-creation race: strictly one thread succeeds
        val raceTarget = PathGuards.requireInside(root, File(root, "race.lock"))
        val startGate = CountDownLatch(1)
        val winners = AtomicInteger(0)
        val failures = AtomicInteger(0)
        val pool = Executors.newFixedThreadPool(8)
        val futures = (0 until 8).map { idx ->
            pool.submit {
                startGate.await()
                val ok = runCatching {
                    PathGuards.openPrivateFileExclusive(root, raceTarget).use { out ->
                        out.write("winner-$idx".toByteArray())
                    }
                }.isSuccess
                if (ok) winners.incrementAndGet() else failures.incrementAndGet()
            }
        }
        startGate.countDown()
        futures.forEach { it.get() }
        pool.shutdown()
        assertEquals("Exactly one racer must win CREATE_NEW", 1, winners.get())
        assertEquals(7, failures.get())
    }

    @Test
    fun sec12_downloadToFileBoundedCleansTmpAndPreservesExistingTargetOnFailure() {
        val dir = tempFolder.newFolder("updater-cleanup")
        val target = File(dir, "yt-dlp").apply { writeText("good-binary") }
        val tmp = File(dir, "yt-dlp.download.tmp")
        val transport = object : SecureComponentUpdater.HttpTransport {
            override fun fetchBytes(url: String, maxRedirects: Int): ByteArray = ByteArray(0)
            override fun downloadToFile(url: String, destination: File, maxRedirects: Int): String {
                val parent = destination.parentFile!!
                PathGuards.openPrivateFileExclusive(parent, destination).use { out ->
                    out.write(ByteArray(1024))
                }
                throw SecurityException("Simulated oversized failure")
            }
        }
        assertThrows(SecurityException::class.java) {
            transport.downloadToFileBounded("https://example.test/yt-dlp", tmp, maxBytes = 512L)
        }
        assertFalse("Failed download must clean temporary file", tmp.exists())
        assertEquals("good-binary", target.readText())
    }

    private fun allocateMetaData(
        requiredPermissions: Array<String>,
        requiredOrigins: Array<String>,
    ): WebExtension.MetaData {
        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val theUnsafe = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
        val allocate = unsafeClass.getMethod("allocateInstance", Class::class.java)
        val meta = allocate.invoke(theUnsafe, WebExtension.MetaData::class.java) as WebExtension.MetaData
        WebExtension.MetaData::class.java.getDeclaredField("requiredPermissions").apply { isAccessible = true }.set(meta, requiredPermissions)
        WebExtension.MetaData::class.java.getDeclaredField("requiredOrigins").apply { isAccessible = true }.set(meta, requiredOrigins)
        return meta
    }

    private fun fakeTrustedSender(): WebExtension.MessageSender {
        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val theUnsafe = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
        val allocate = unsafeClass.getMethod("allocateInstance", Class::class.java)
        val ext = allocate.invoke(theUnsafe, WebExtension::class.java) as WebExtension
        WebExtension::class.java.getDeclaredField("id").apply { isAccessible = true }.set(ext, GeckoRuntimeManager.MEDIA_DETECTOR_ID)
        val sender = allocate.invoke(theUnsafe, WebExtension.MessageSender::class.java) as WebExtension.MessageSender
        WebExtension.MessageSender::class.java.getDeclaredField("webExtension").apply { isAccessible = true }.set(sender, ext)
        WebExtension.MessageSender::class.java.getDeclaredField("environmentType").apply { isAccessible = true }.setInt(sender, WebExtension.MessageSender.ENV_TYPE_EXTENSION)
        return sender
    }
}
