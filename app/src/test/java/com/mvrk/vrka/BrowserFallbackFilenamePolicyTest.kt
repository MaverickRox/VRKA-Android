package com.mvrk.vrka

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.mvrk.vrka.engine.CandidateKind
import com.mvrk.vrka.engine.CandidateStore
import com.mvrk.vrka.storage.JobJsonCodec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File

@RunWith(RobolectricTestRunner::class)
class BrowserFallbackFilenamePolicyTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun job(
        url: String = "https://video.example.test/watch/123",
        title: String = "",
        tabTitle: String = "",
        explicitFilename: String = "",
        fromBrowserFallback: Boolean = true,
        isPlaylist: Boolean = false,
        playlistTitle: String = "",
        playlistItemId: String? = null,
    ) = DownloadJob(
        id = "11111111-1111-4111-8111-111111111111",
        request = DownloadRequest(
            url = url,
            isPlaylist = isPlaylist,
            playlistTitle = playlistTitle,
            playlistItemId = playlistItemId,
            resolvedMediaUrl = if (fromBrowserFallback) "https://cdn.example.test/hls/master.m3u8" else null,
            fromBrowserFallback = fromBrowserFallback,
            browserTabTitle = tabTitle,
            explicitFilename = explicitFilename,
        ),
        title = title,
    )

    @Test
    fun singleMediaWithGenericManifestUsesBrowserTabTitleAndRetainsRealContainerExtension() {
        val stagingMp4 = File("media.mp4")
        val stagingM4a = File("media.m4a")

        for (generic in listOf("master", "playlist", "index", "manifest", "chunklist", "720p", "1234567890", "a0b1c2d3e4f50123456789ab")) {
            assertTrue("Expected generic: $generic", FallbackOutputNaming.isGenericMediaName(generic))
            val j = job(title = generic, tabTitle = "Space Documentary v2.0 - Official")
            val resolved = FallbackOutputNaming.resolveOutputName(j, stagingMp4, 0, 1)
            assertEquals("Space Documentary v2.0 - Official.mp4", resolved)
            assertFalse(FallbackOutputNaming.shouldAcceptExtractorTitle(j, generic))
        }

        // Actual container extension (.m4a) is retained, never overwritten by title text
        val audioJob = job(title = "master", tabTitle = "Concert Recording.mkv")
        assertEquals("Concert Recording.m4a", FallbackOutputNaming.resolveOutputName(audioJob, stagingM4a, 0, 1))
    }

    @Test
    fun validExtractorTitleBeatsGenericManifestWhenTabTitleAbsent() {
        val j = job(
            title = "Understanding Orbital Mechanics",
            tabTitle = "",
            fromBrowserFallback = false,
        )
        assertEquals(
            "Understanding Orbital Mechanics.mp4",
            FallbackOutputNaming.resolveOutputName(j, File("media.mp4"), 0, 1),
        )

        val fallbackNoTab = job(
            title = "master",
            tabTitle = "",
            fromBrowserFallback = false,
        )
        val out = FallbackOutputNaming.resolveOutputName(
            fallbackNoTab,
            File("media.mp4"),
            0,
            1,
            contentDispositionFilename = "Lecture_01.mp4",
        )
        assertEquals("Lecture_01.mp4", out)
    }

    @Test
    fun explicitUserFilenameWinsOverTabTitleContentDispositionAndExtractor() {
        val j = job(
            title = "Extractor Video Title",
            tabTitle = "Browser Tab Page Title",
            explicitFilename = "My Custom Output Name",
        )
        val out = FallbackOutputNaming.resolveOutputName(
            j,
            File("media.mkv"),
            0,
            1,
            contentDispositionFilename = "ServerHeaderName.mkv",
        )
        assertEquals("My Custom Output Name.mkv", out)
        assertFalse(FallbackOutputNaming.shouldAcceptExtractorTitle(j, "New Extractor Title"))
    }

    @Test
    fun actualPlaylistUsesUniquePerItemNamesAndNeverDuplicatesSingleTitleAcrossItems() {
        val j = job(
            title = "Ambient Mix Collection",
            tabTitle = "Ambient Mix Collection - Stream",
            isPlaylist = true,
            playlistTitle = "Ambient Mix Collection",
            fromBrowserFallback = false,
        )
        val item1 = FallbackOutputNaming.resolveOutputName(j, File("001-Dawn Over Mountains.mp4"), 0, 2)
        val item2 = FallbackOutputNaming.resolveOutputName(j, File("002-Night Rain in Kyoto.mp4"), 1, 2)
        assertEquals("Dawn Over Mountains.mp4", item1)
        assertEquals("Night Rain in Kyoto.mp4", item2)
        assertTrue(item1 != item2)

        // When staging files only have generic names, distinct index suffixes prevent collisions
        val g1 = FallbackOutputNaming.resolveOutputName(j, File("master.mp4"), 0, 2)
        val g2 = FallbackOutputNaming.resolveOutputName(j, File("master.mp4"), 1, 2)
        assertTrue(g1 != g2)
    }

    @Test
    fun sanitizesMaliciousEmptyDotReservedLongUnicodeEmojiAndDuplicateTitles() {
        // Malicious traversal & control / BiDi characters
        val dirty = "../../..\u202E/etc\\passwd:*?\"<>|\u0000\u007F...   "
        val cleanDirty = SafeOutputNames.sanitize(dirty, "mp4")
        assertTrue(cleanDirty.endsWith(".mp4"))
        assertFalse(cleanDirty.contains('/'))
        assertFalse(cleanDirty.contains('\\'))
        assertFalse(cleanDirty.contains('\u202E'))
        assertFalse(cleanDirty.contains(".."))

        // Dot segments & empty -> safe fallback
        val dotsOnly = SafeOutputNames.sanitize("...", "mp4")
        assertTrue(dotsOnly.startsWith("VRKA-"))
        assertTrue(dotsOnly.endsWith(".mp4"))

        // Reserved device names -> neutralized
        for (reserved in listOf("CON", "prn", "AUX", "nul", "COM1", "Lpt9")) {
            val res = SafeOutputNames.sanitize(reserved, "mp4")
            assertFalse("Reserved stem must not survive raw: $res", res.equals("$reserved.mp4", ignoreCase = true))
            assertTrue(res.endsWith(".mp4"))
        }

        // Long Unicode & emoji preserves valid UTF-8 and extension
        val longEmoji = "🎬 東京の夜景 Episode ✨ ".repeat(15)
        val truncated = SafeOutputNames.sanitize(longEmoji, "mp4")
        assertTrue(truncated.endsWith(".mp4"))
        val stem = truncated.removeSuffix(".mp4")
        assertTrue(stem.toByteArray(Charsets.UTF_8).size <= 120)
        assertTrue(stem.contains("🎬") && stem.contains("東京の夜景"))
        assertEquals(stem, String(stem.toByteArray(Charsets.UTF_8), Charsets.UTF_8))

        // Duplicate allocation appends suffix without overwriting
        val existing = mutableSetOf("Sample Video.mp4")
        val dup = OutputNameAllocator.next(existing, SafeOutputNames.sanitize("Sample Video", "mp4"))
        assertEquals("Sample Video (2).mp4", dup)
    }

    @Test
    fun candidateStoreJobJsonCodecAndResumeCredentialStorePersistTabTitleAcrossRestart() {
        val store = CandidateStore()
        val candidate = store.observe(
            url = "https://cdn.example.test/hls/master.m3u8",
            hintKind = CandidateKind.HLS,
            pageTitle = "Live Astronomy Broadcast 🔭",
        )!!
        assertEquals("Live Astronomy Broadcast 🔭", candidate.pageTitle)

        val request = DownloadRequestFactory.browserFallbackRequest(
            request = DownloadRequest(url = "https://site.example.test/watch"),
            mediaUrl = candidate.currentUrl,
            headers = emptyMap(),
            pageTitle = candidate.pageTitle,
        )
        assertEquals("Live Astronomy Broadcast 🔭", request.browserTabTitle)

        // JobJsonCodec round-trip simulates Room persistence across process death
        val decodedRequest = JobJsonCodec.decodeRequest(JobJsonCodec.encodeRequest(request))
        assertEquals("Live Astronomy Broadcast 🔭", decodedRequest.browserTabTitle)

        // ResumeCredentialStore round-trip
        val app = ApplicationProvider.getApplicationContext<Application>()
        val credDir = tempFolder.newFolder("creds")
        val noopCipher = object : ResumeCipherProvider {
            override fun encrypt(plaintext: ByteArray): ByteArray = plaintext
            override fun decrypt(ciphertext: ByteArray): ByteArray = ciphertext
        }
        val credStore = ResumeCredentialStore(credDir, cipherProvider = noopCipher)
        val jobId = "22222222-2222-4222-8222-222222222222"
        assertTrue(
            credStore.save(
                ResumeCredentialBundle(
                    jobId = jobId,
                    mediaUrl = candidate.currentUrl,
                    pageUrl = "https://site.example.test/watch",
                    mediaKind = "hls",
                    fromBrowserFallback = true,
                    pageTitle = "Live Astronomy Broadcast 🔭",
                ),
            ),
        )
        val loadedCreds = credStore.load(jobId)!!
        assertEquals("Live Astronomy Broadcast 🔭", loadedCreds.pageTitle)
    }
}
