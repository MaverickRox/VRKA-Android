package com.mvrk.vrka

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File

class DownloadRequestFactoryTest {
    private val staging = File("build/request-factory-test")

    @Before
    fun configureCacheDir() {
        DownloadRequestFactory.initCacheDir(CACHE_DIR)
    }

    @After
    fun resetCacheDir() {
        DownloadRequestFactory.initCacheDir(null)
    }

    @Test
    fun pipelineRequestsReuseTheAppPrivateCacheDirectory() {
        val requests = listOf(
            DownloadRequestFactory.info(DownloadRequest(url = URL)),
            DownloadRequestFactory.sizeEstimate(DownloadRequest(url = URL)),
            built(DownloadRequest(url = URL)),
        )

        requests.forEach { request ->
            // ytdl-android only keeps its forced --no-cache-dir when no cache path is supplied.
            assertEquals(CACHE_DIR, request.getOption("--cache-dir"))
            assertFalse(request.hasOption("--remote-components"))
        }
    }

    @Test
    fun customTemplatesKeepTheirOwnCachePolicy() {
        val request = DownloadRequestFactory.customCommand(
            DownloadJob(
                id = "custom-job",
                request = DownloadRequest(
                    url = URL,
                    commandTemplateId = "template-1",
                    commandTemplateName = "Rate limit",
                    commandTemplateArguments = listOf("--limit-rate", "2M"),
                ),
            ),
            staging,
        )

        assertNull(request.getOption("--cache-dir"))
    }

    @Test
    fun transfersKeepBoundedFragmentConcurrency() {
        val video = built(DownloadRequest(url = URL, quality = VideoQuality.P1080))
        val audio = built(DownloadRequest(url = URL, mode = MediaMode.AUDIO, audioFormat = AudioFormat.MP3))

        assertEquals("4", video.getOption("--concurrent-fragments"))
        assertEquals("4", audio.getOption("--concurrent-fragments"))
    }

    @Test
    fun audioProfilesMapToHonestFfmpegOptions() {
        val profiles = listOf(
            Triple(AudioFormat.MP3, 320, "320K"),
            Triple(AudioFormat.MP3, 192, "192K"),
            Triple(AudioFormat.WAV, 320, null),
            Triple(AudioFormat.OPUS, 320, null),
        )

        profiles.forEach { (format, bitrate, expectedQuality) ->
            val request = built(
                DownloadRequest(
                    url = URL,
                    mode = MediaMode.AUDIO,
                    audioFormat = format,
                    mp3Bitrate = bitrate,
                ),
            )
            assertTrue(request.hasOption("--extract-audio"))
            assertEquals(format.codec, request.getOption("--audio-format"))
            assertEquals(expectedQuality, request.getOption("--audio-quality"))
            if (format == AudioFormat.OPUS) {
                assertEquals("bestaudio[acodec^=opus]/bestaudio/best", request.getOption("-f"))
            } else {
                assertEquals("bestaudio/best", request.getOption("-f"))
            }
        }
    }

    @Test
    fun playlistRangeSubtitlesAndTrimArePreservedTogether() {
        val request = built(
            DownloadRequest(
                url = URL,
                isPlaylist = true,
                playlistStart = 2,
                playlistEnd = 4,
                downloadSubtitles = true,
                automaticCaptions = true,
                subtitleLanguages = "en.*,hi",
                trimStart = "00:00:03",
                trimEnd = "00:00:08",
            ),
        )

        assertFalse(request.hasOption("--no-playlist"))
        assertEquals("2", request.getOption("--playlist-start"))
        assertEquals("4", request.getOption("--playlist-end"))
        assertTrue(request.hasOption("--write-subs"))
        assertTrue(request.hasOption("--write-auto-subs"))
        assertTrue(request.hasOption("--embed-subs"))
        assertEquals("en.*,hi", request.getOption("--sub-langs"))
        assertEquals("*00:00:03-00:00:08", request.getOption("--download-sections"))
        assertTrue(request.hasOption("--force-keyframes-at-cuts"))
    }

    @Test
    fun videoQualitySponsorBlockAndSessionHeadersUseOneBuilder() {
        val request = built(
            DownloadRequest(
                url = URL,
                quality = VideoQuality.P1080,
                sponsorBlock = true,
                sponsorCategories = "sponsor,selfpromo",
                resolvedHeaders = mapOf(
                    "Cookie" to "session=private",
                    "Referer" to "https://example.test/watch",
                    "X-Forwarded-For" to "ignored",
                ),
                resolvedMediaUrl = URL,
                resolvedHeadersOrigin = URL,
            ),
        )

        assertEquals(
            "bestvideo[height<=1080]+bestaudio/best[height<=1080]/best",
            request.getOption("-f"),
        )
        assertFalse(request.hasOption("-S"))
        assertEquals("mp4", request.getOption("--merge-output-format"))
        assertEquals("sponsor,selfpromo", request.getOption("--sponsorblock-remove"))
        val command = request.buildCommand()
        assertFalse("Cookie must never appear in --add-header", command.any { it.startsWith("Cookie:", ignoreCase = true) })
        assertTrue(command.any { it == "Referer:https://example.test/watch" })
        assertFalse(command.any { "X-Forwarded-For" in it })
    }

    @Test
    fun videoSelectorsRequireVideoAndTreatQualityAsAnUpperBound() {
        val best = built(DownloadRequest(url = URL, quality = VideoQuality.BEST))
        val capped = built(DownloadRequest(url = URL, quality = VideoQuality.P2160))

        assertEquals(
            "bestvideo+bestaudio/best",
            best.getOption("-f"),
        )
        assertEquals(
            "bestvideo[height<=2160]+bestaudio/best[height<=2160]/best",
            capped.getOption("-f"),
        )
        assertEquals("mp4", best.getOption("--merge-output-format"))
    }

    @Test
    fun optional60FpsSortKeepsResolutionFirst() {
        val best = built(
            DownloadRequest(url = URL, prefer60Fps = true),
        )
        val capped = built(
            DownloadRequest(
                url = URL,
                quality = VideoQuality.P1080,
                prefer60Fps = true,
            ),
        )

        assertEquals("res,fps", best.getOption("-S"))
        assertEquals("bestvideo[fps>=60]+bestaudio/bestvideo+bestaudio/best", best.getOption("-f"))
        assertEquals("res,fps", capped.getOption("-S"))
        assertEquals("bestvideo[height<=1080][fps>=60]+bestaudio/bestvideo[height<=1080]+bestaudio/best[height<=1080]/best", capped.getOption("-f"))
    }

    @Test
    fun youtubeRequestsDoNotForcePlayerClients() {
        val ytUrl = "https://www.youtube.com/watch?v=aqz-KE-bpKQ"
        val infoReq = DownloadRequestFactory.info(DownloadRequest(url = ytUrl))
        assertFalse(infoReq.hasOption("--extractor-args"))

        val dlReq = built(DownloadRequest(url = ytUrl))
        assertFalse(dlReq.hasOption("--extractor-args"))
        assertFalse(dlReq.hasOption("--impersonate"))
    }

    @Test
    fun buildVideoFormatHandlesAllTiersCorrectly() {
        assertEquals("bestvideo+bestaudio/best", DownloadRequestFactory.buildVideoFormat(null, prefer60Fps = false))
        assertEquals("bestvideo[fps>=60]+bestaudio/bestvideo+bestaudio/best", DownloadRequestFactory.buildVideoFormat(null, prefer60Fps = true))
        assertEquals("bestvideo[height<=720]+bestaudio/best[height<=720]/best", DownloadRequestFactory.buildVideoFormat(720, prefer60Fps = false))
        assertEquals("bestvideo[height<=1080][fps>=60]+bestaudio/bestvideo[height<=1080]+bestaudio/best[height<=1080]/best", DownloadRequestFactory.buildVideoFormat(1080, prefer60Fps = true))
    }

    @Test
    fun subtitleEmbeddingCanBeDisabledWithoutDisablingDownload() {
        val request = built(
            DownloadRequest(
                url = URL,
                downloadSubtitles = true,
                embedSubtitles = false,
            ),
        )

        assertTrue(request.hasOption("--write-subs"))
        assertFalse(request.hasOption("--embed-subs"))
    }

    @Test
    fun videoCustomArgumentsCannotOverrideVideoModeWithAudioOnly() {
        val request = built(
            DownloadRequest(
                url = URL,
                customArguments = listOf(
                    "-f", "bestaudio", "--extract-audio", "--audio-format=mp3",
                    "--limit-rate", "2M",
                ),
            ),
        )

        val command = request.buildCommand()
        assertFalse(command.any { it == "bestaudio" || it == "--extract-audio" })
        assertFalse(command.any { it == "--audio-format=mp3" })
        assertTrue(command.any { it == "--limit-rate" })
    }

    @Test
    fun stagingAndPublishedNamesStayBounded() {
        val request = built(
            DownloadRequest(
                url = URL,
                resolvedMediaUrl = "https://cdn.example.test/video.mp4?token=" + "x".repeat(2_000),
            ),
        )
        val output = request.getOption("-o").orEmpty().replace('\\', '/')
        assertTrue(output.endsWith("/media.%(ext)s"))
        assertFalse("token=" in output)

        val safe = SafeOutputNames.sanitize(
            "A".repeat(1_000) + "/signed?token=" + "z".repeat(1_000),
            "mp4",
        )
        assertTrue(safe.toByteArray(Charsets.UTF_8).size <= 164)
        assertTrue(safe.endsWith(".mp4"))
        assertFalse('/' in safe)
        assertFalse('?' in safe)
    }

    @Test
    fun browserCandidateUsesAndroidCompatibleHeaders() {
        val candidate = DownloadRequestFactory.download(
            DownloadJob(
                id = "test-job",
                request = DownloadRequest(
                    url = URL,
                    resolvedMediaUrl = "https://cdn.example.test/media.mp4",
                ),
            ),
            staging,
        )

        assertEquals(null, candidate.getOption("--impersonate"))
        assertFalse(candidate.hasOption("--extractor-args"))
        assertEquals(URL, candidate.getOption("--referer"))
        assertTrue(candidate.getOption("--user-agent").orEmpty().contains("Chrome/"))
    }

    @Test
    fun dedicatedRefererAndOriginArePassedViaCommandLine() {
        val request = built(
            DownloadRequest(
                url = URL,
                referer = "https://specific-source.test/page",
                origin = "https://specific-source.test",
                customHeaders = mapOf("Authorization" to "Bearer token123"),
            ),
        )
        val command = request.buildCommand()
        assertTrue(command.any { it == "Referer:https://specific-source.test/page" })
        assertTrue(command.any { it == "Origin:https://specific-source.test" })
        assertFalse(command.any { it.startsWith("Authorization:", ignoreCase = true) })
    }

    @Test
    fun caseInsensitiveHeaderPrecedenceRespectsResolvedOverCustom() {
        val request = built(
            DownloadRequest(
                url = URL,
                referer = "https://typed-referer.test",
                customHeaders = mapOf("REFERER" to "https://custom-header.test"),
                resolvedHeaders = mapOf("Referer" to "https://resolved-browser.test"),
                resolvedMediaUrl = "https://cdn.test/video.m3u8",
                resolvedHeadersOrigin = "https://cdn.test/video.m3u8",
            ),
        )
        val command = request.buildCommand()
        assertTrue(command.any { it == "Referer:https://resolved-browser.test" })
        assertFalse(command.any { it.contains("typed-referer.test") })
        assertFalse(command.any { it.contains("custom-header.test") })
    }

    @Test
    fun customCommandUsesSeparateValidatedUrlAndPreservesTemplateArgv() {
        val url = "https://example.test/video?label=--exec"
        val request = DownloadRequestFactory.customCommand(
            DownloadJob(
                id = "custom-job",
                request = DownloadRequest(
                    url = url,
                    commandTemplateId = "template-1",
                    commandTemplateName = "Rate limit",
                    commandTemplateArguments = listOf("--limit-rate", "2M"),
                ),
            ),
            staging,
        )

        val argv = request.buildCommand()
        assertTrue(argv.contains(url))
        assertEquals(1, argv.count { it == url })
        assertTrue(argv.contains("--ignore-config"))
        assertTrue(argv.contains("--no-update"))
        assertTrue(argv.contains("--no-playlist"))
        assertTrue(argv.contains("--limit-rate"))
        assertTrue(argv.contains("2M"))
        assertTrue(argv.contains("--progress"))
        val outputIndex = argv.lastIndexOf("-o")
        assertTrue(outputIndex > argv.indexOf("--limit-rate"))
        assertEquals(argv.size - 3, outputIndex)
        assertTrue(argv.any { it.startsWith("-o") || it == "-o" })
    }

    @Test
    fun customCommandRejectsOptparsePrefixBypassInAssembledValidation() {
        val error = org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            DownloadRequestFactory.customCommand(
                DownloadJob(
                    id = "bad-custom",
                    request = DownloadRequest(
                        url = URL,
                        commandTemplateId = "template-bad",
                        commandTemplateName = "Abbrev",
                        commandTemplateArguments = listOf("--no-check-c"),
                    ),
                ),
                staging,
            )
        }
        assertTrue(error.message.orEmpty().contains("allowlist"))

        val assembledError = CustomCommandPolicy.validateAssembledCommand(
            argv = listOf("--ignore-config", "--no-update", "--pat=/sdcard/escape", "-o", File(staging, "out.mp4").absolutePath, URL),
            expectedUrls = listOf(URL),
            expectedStagingDirectory = staging,
            requireOutputLast = true,
        )
        assertTrue(assembledError.orEmpty().contains("unapproved option"))
    }

    @Test
    fun eligibleFailureUsesBrowserFallbackWithCustomModeEitherWayAndHonorsCancellation() {
        val normal = DownloadRequest(url = URL)
        val custom = DownloadRequest(
            url = URL,
            commandTemplateId = "template-1",
            commandTemplateName = "Rate limit",
            commandTemplateArguments = listOf("--limit-rate", "2M"),
        )

        listOf(normal, custom).forEach { request ->
            assertTrue(DownloadRequestFactory.shouldAttemptBrowserFallback(request, hasFailure = true, cancelled = false))
            assertFalse(DownloadRequestFactory.shouldAttemptBrowserFallback(request, hasFailure = true, cancelled = true))
            assertFalse(DownloadRequestFactory.shouldAttemptBrowserFallback(request, hasFailure = false, cancelled = false))
        }
    }

    @Test
    fun browserFallbackRequestKeepsPublicPageAndDropsCustomTemplateState() {
        val privateCandidate = "https://cdn.example.test/private/session-token/stream.m3u8?sig=temporary"
        val request = DownloadRequest(
            url = URL,
            referer = "https://typed.example.test/",
            origin = "https://typed.example.test",
            customHeaders = mapOf("X-User-Header" to "must-not-leak"),
            customArguments = listOf("--limit-rate", "2M"),
            commandTemplateId = "template-1",
            commandTemplateName = "Custom template",
            commandTemplateArguments = listOf("--exec", "echo unsafe"),
        )

        val fallback = DownloadRequestFactory.browserFallbackRequest(
            request = request,
            mediaUrl = privateCandidate,
            headers = mapOf("Referer" to "https://site.example.test/watch"),
        )

        assertEquals(URL, fallback.url)
        assertEquals(privateCandidate, fallback.resolvedMediaUrl)
        assertNull(fallback.commandTemplateId)
        assertEquals(emptyList<String>(), fallback.commandTemplateArguments)
        assertEquals(emptyList<String>(), fallback.customArguments)
        assertEquals("", fallback.referer)
        assertEquals("", fallback.origin)
        assertTrue(fallback.customHeaders.isEmpty())

        val argv = built(fallback).buildCommand()
        assertTrue(argv.contains(privateCandidate))
        assertFalse(argv.contains("--exec"))
        assertFalse(argv.contains("echo unsafe"))
        assertFalse(argv.contains("--limit-rate"))
        assertFalse(argv.contains("must-not-leak"))
    }

    @Test
    fun impersonationArgumentsAreStrippedInAllModes() {
        val videoReq = built(
            DownloadRequest(
                url = URL,
                mode = MediaMode.VIDEO,
                customArguments = listOf("--impersonate", "chrome", "--impersonate=safari", "--geo-bypass"),
            ),
        )
        val videoCmd = videoReq.buildCommand()
        assertFalse(videoCmd.any { it.contains("impersonate", ignoreCase = true) })
        assertTrue(videoCmd.any { it == "--geo-bypass" })

        val audioReq = built(
            DownloadRequest(
                url = URL,
                mode = MediaMode.AUDIO,
                customArguments = listOf("--impersonate", "chrome", "--impersonate=safari", "--no-cache-dir"),
            ),
        )
        val audioCmd = audioReq.buildCommand()
        assertFalse(audioCmd.any { it.contains("impersonate", ignoreCase = true) })
        assertTrue(audioCmd.any { it == "--no-cache-dir" })
        assertFalse(audioCmd.contains("--cache-dir"))
    }

    @Test
    fun customArgumentsEnforceCaseInsensitivePolicyAndIsolateUrlArgv() {
        val req = built(
            DownloadRequest(
                url = "$URL?next=--exec%20id",
                mode = MediaMode.VIDEO,
                customArguments = listOf(
                    "--EXEC", "touch /sdcard/pwn",
                    "--Downloader=curl",
                    "--Config", "/tmp/yt.conf",
                    "--Proxy", "http://proxy.invalid:8080",
                    "--Netrc",
                    "--No-Check-Certificates",
                    "--add-header", "Cookie:secret=1",
                    "--add-header=Authorization:Bearer topsecret",
                    "--add-header", "X-Untrusted: blocked",
                    "-HCookie:attached=1",
                    "--bad\nflag",
                    "--add-header", "X-Requested-With: VRKA",
                    "--limit-rate", "2M",
                    "--no-cache-dir",
                ),
            ),
        )
        val cmd = req.buildCommand()
        assertFalse(cmd.any { it.equals("--exec", ignoreCase = true) })
        assertFalse(cmd.any { it.contains("pwn") })
        assertFalse(cmd.any { it.contains("downloader", ignoreCase = true) })
        assertFalse(cmd.any { it.contains("--config", ignoreCase = true) })
        assertFalse(cmd.any { it.contains("/tmp/yt.conf") })
        assertFalse(cmd.any { it.contains("--proxy", ignoreCase = true) })
        assertFalse(cmd.any { it.contains("proxy.invalid") })
        assertFalse(cmd.any { it.equals("--netrc", ignoreCase = true) })
        assertFalse(cmd.any { it.contains("check-certificates", ignoreCase = true) })
        assertFalse(cmd.any { it.contains("secret=1") || it.contains("topsecret") || it.contains("attached=1") || it.contains("X-Untrusted") })
        assertFalse(cmd.any { it.contains("bad\nflag") })
        assertTrue(cmd.contains("--add-header"))
        assertTrue(cmd.contains("X-Requested-With: VRKA"))
        assertTrue(cmd.contains("--limit-rate"))
        assertTrue(cmd.contains("2M"))
        assertTrue(cmd.contains("--no-cache-dir"))
        assertTrue(cmd.contains("$URL?next=--exec%20id"))
    }

    @Test
    fun wavAudioModeOmitsEmbedThumbnailEvenIfRequested() {
        val wavRequest = built(
            DownloadRequest(
                url = URL,
                mode = MediaMode.AUDIO,
                audioFormat = AudioFormat.WAV,
                embedThumbnail = true,
            ),
        )
        assertFalse(wavRequest.hasOption("--embed-thumbnail"))

        val mp3Request = built(
            DownloadRequest(
                url = URL,
                mode = MediaMode.AUDIO,
                audioFormat = AudioFormat.MP3,
                embedThumbnail = true,
            ),
        )
        assertTrue(mp3Request.hasOption("--embed-thumbnail"))
        assertEquals("jpg", mp3Request.getOption("--convert-thumbnails"))

        val opusRequest = built(
            DownloadRequest(
                url = URL,
                mode = MediaMode.AUDIO,
                audioFormat = AudioFormat.OPUS,
                embedThumbnail = true,
            ),
        )
        assertTrue(opusRequest.hasOption("--embed-thumbnail"))
        assertEquals("jpg", opusRequest.getOption("--convert-thumbnails"))

        val videoRequest = built(
            DownloadRequest(
                url = URL,
                mode = MediaMode.VIDEO,
                quality = VideoQuality.P1080,
                embedThumbnail = true,
            ),
        )
        assertTrue(videoRequest.hasOption("--embed-thumbnail"))
        assertEquals("jpg", videoRequest.getOption("--convert-thumbnails"))

        val videoNoThumbRequest = built(
            DownloadRequest(
                url = URL,
                mode = MediaMode.VIDEO,
                quality = VideoQuality.P1080,
                embedThumbnail = false,
            ),
        )
        assertFalse(videoNoThumbRequest.hasOption("--embed-thumbnail"))
    }

    @Test
    fun diagnosticCommandRecordsTheRealFlagsAndRedactsHeaderValues() {
        val cookieRoot = File(staging, "cookies").apply { mkdirs() }
        val cookieFile = File(cookieRoot, "sample.txt").apply { writeText("# Netscape HTTP Cookie File\n") }
        val request = DownloadRequestFactory.sizeEstimate(
            DownloadRequest(
                url = URL,
                customHeaders = mapOf(
                    "Cookie" to "session=super-secret-token",
                    "Accept-Language" to "en-US",
                ),
            ),
            cookieJarFile = cookieFile,
            cookieJarRoot = cookieRoot,
            egressProxyUrl = "http://user:pass@127.0.0.1:43210",
        )

        val command = DownloadRequestFactory.diagnosticCommand(request)

        assertTrue(command.startsWith("yt-dlp "))
        assertTrue(command.contains("--simulate"))
        assertTrue(command.contains("--dump-single-json"))
        assertTrue(command.contains("--socket-timeout 10"))
        assertTrue(command.contains("--retries 2"))
        assertFalse(command.contains("Cookie:", ignoreCase = true))
        assertTrue(command.contains("Accept-Language:<redacted>"))
        assertFalse(command.contains("super-secret-token"))
        assertFalse(command.contains("en-US"))
        assertTrue(command.contains("--cookies <redacted>"))
        assertTrue(command.contains("--proxy <redacted>"))
        assertFalse(command.contains("user:pass"))
        assertTrue(command.contains(URL))
    }

    @Test
    fun playlistSizeEstimateIncludesFlatPlaylist() {
        val playlistReq = DownloadRequest(
            url = "https://youtube.com/playlist?list=OLAK5uy_lj1KcaPJYjA1n29DoIF68QMbDehOplyEI",
            isPlaylist = true,
        )
        val playlistEstimateCommand = DownloadRequestFactory.sizeEstimate(playlistReq)
        assertTrue(playlistEstimateCommand.hasOption("--flat-playlist"))
        assertFalse(playlistEstimateCommand.hasOption("--no-playlist"))

        val singleReq = DownloadRequest(
            url = "https://youtube.com/watch?v=dQw4w9WgXcQ",
            isPlaylist = false,
        )
        val singleEstimateCommand = DownloadRequestFactory.sizeEstimate(singleReq)
        assertFalse(singleEstimateCommand.hasOption("--flat-playlist"))
        assertTrue(singleEstimateCommand.hasOption("--no-playlist"))
    }

    @Test
    fun safeOutputNamesSanitizesTikTokSyntheticFixtures() {
        // Multi-line TikTok caption with emojis, hashtags, CJK, Cyrillic, and control characters (> 300 chars)
        val longTikTokCaption = """
            🔥 Amazing Dance Performance! 🕺💃 #trending #viral #fyp
            Check out this incredible choreography by @dancer_official! ✨🌟
            한국어 댄스 챌린지 🎵 Русские субтитры 🇷🇺
            Special thanks to all fans who supported this video! ❤️❤️❤️
            Line 2 with \ / : * ? " < > | invalid chars and \t tabs
        """.trimIndent()

        val sanitized = SafeOutputNames.sanitize(longTikTokCaption, "mp4")
        assertTrue(sanitized.endsWith(".mp4"))
        assertFalse(sanitized.contains('\n'))
        assertFalse(sanitized.contains('\r'))
        assertFalse(sanitized.contains('\t'))
        assertFalse(sanitized.contains('\\'))
        assertFalse(sanitized.contains('/'))
        assertFalse(sanitized.contains(':'))
        assertFalse(sanitized.contains('*'))
        assertFalse(sanitized.contains('?'))
        assertFalse(sanitized.contains('"'))
        assertFalse(sanitized.contains('<'))
        assertFalse(sanitized.contains('>'))
        assertFalse(sanitized.contains('|'))

        val stem = sanitized.substringBeforeLast(".mp4")
        val stemUtf8Bytes = stem.toByteArray(Charsets.UTF_8).size
        assertTrue("Stem UTF-8 bytes ($stemUtf8Bytes) must be <= 120 bytes", stemUtf8Bytes <= 120)
        // Ensure NFC normalization
        val isNfc = java.text.Normalizer.isNormalized(stem, java.text.Normalizer.Form.NFC)
        assertTrue("Stem must be valid NFC normalized Unicode", isNfc)
    }

    @Test
    fun browserFallbackRequestSetsProvenanceOriginScopeAndYtDlpCommandArgs() {
        val base = DownloadRequest(
            url = "https://page.example.com/watch/42",
            mode = MediaMode.VIDEO,
            quality = VideoQuality.P1080,
            isPlaylist = false,
            customHeaders = mapOf("X-Custom" to "user-only"),
        )
        val fallbackReq = DownloadRequestFactory.browserFallbackRequest(
            request = base,
            mediaUrl = "https://cdn.example.com/media/video.mp4?token=abc",
            headers = mapOf(
                "User-Agent" to "FallbackAgent/1.0",
                "Referer" to "https://page.example.com/watch/42",
                "Cookie" to "sid=ok",
                "Authorization" to "[REDACTED]",
            ),
        )
        assertTrue(fallbackReq.fromBrowserFallback)
        assertEquals("https://cdn.example.com:443", fallbackReq.resolvedHeadersOrigin)
        assertFalse(fallbackReq.resolvedHeaders.values.any { it.contains("[REDACTED]") })
        assertFalse(fallbackReq.resolvedHeaders.containsKey("Authorization"))
        assertEquals("sid=ok", fallbackReq.resolvedHeaders["Cookie"])

        val cmd = built(fallbackReq).buildCommand()
        assertEquals("https://cdn.example.com/media/video.mp4?token=abc", cmd.last())
        assertTrue(cmd.contains("--no-playlist"))
        assertFalse("Cookie must never appear in --add-header", cmd.any { it.startsWith("Cookie:", ignoreCase = true) })
        assertTrue(cmd.any { it == "User-Agent:FallbackAgent/1.0" })
        assertTrue(cmd.any { it == "Referer:https://page.example.com/watch/42" })
        assertFalse(cmd.any { it.contains("[REDACTED]") })
    }

    private fun built(request: DownloadRequest) =
        DownloadRequestFactory.download(
            DownloadJob(id = "test-job", request = request),
            staging,
        )

    private companion object {
        const val URL = "https://example.test/video"
        const val CACHE_DIR = "/data/user/0/com.mvrk.vrka/cache/yt-dlp"
    }
}
