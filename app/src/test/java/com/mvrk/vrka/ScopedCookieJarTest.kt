package com.mvrk.vrka

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ScopedCookieJarTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun parseRawCookieHeaderRequiresHttpsOriginAndDropsInvalidPairs() {
        assertTrue(
            ScopedCookieJar.parseRawCookieHeader(
                originUrl = "http://media.example.test/video.mp4",
                rawCookieHeader = "session=secret",
            ).isEmpty(),
        )

        val parsed = ScopedCookieJar.parseRawCookieHeader(
            originUrl = "https://cdn-a.example.test:8443/stream.m3u8",
            rawCookieHeader = "sid=abc123; token=xyz=1; bad\rname=1; empty=",
            nowEpochSec = 1000L,
        )
        assertEquals(
            listOf(
                ScopedCookie(host = "cdn-a.example.test", expiresEpochSec = 4600L, name = "sid", value = "abc123"),
                ScopedCookie(host = "cdn-a.example.test", expiresEpochSec = 4600L, name = "token", value = "xyz=1"),
            ),
            parsed,
        )
    }

    @Test
    fun netscapeCookieFileScopesExactHostAndIsCleanedUpAfterSuccessAndFailure() {
        val dir = tempFolder.newFolder("cookies")
        val targetUrl = "https://origin-a.example.test/watch"
        val cookies = listOf(
            ScopedCookie(host = "origin-a.example.test", expiresEpochSec = 0L, name = "session_id", value = "secret_cookie_value"),
        )

        var observedJarContent = ""
        var createdFile: File? = null
        val okResult = ScopedCookieJar.withScopedCookieJar(dir, targetUrl, cookies) { jar ->
            assertNotNull(jar)
            createdFile = jar
            observedJarContent = jar!!.readText(Charsets.UTF_8)
            42
        }
        assertEquals(42, okResult)
        assertFalse("Cookie jar must be deleted after completion", createdFile!!.exists())
        assertTrue(observedJarContent.contains("origin-a.example.test\tFALSE\t/\tTRUE\t0\tsession_id\tsecret_cookie_value"))

        var leakedFile: File? = null
        val failure = runCatching {
            ScopedCookieJar.withScopedCookieJar(dir, targetUrl, cookies) { jar ->
                leakedFile = jar
                throw IllegalStateException("simulated abort")
            }
        }.exceptionOrNull()
        assertNotNull(failure)
        assertFalse("Cookie jar must be deleted even on exception", leakedFile!!.exists())
    }

    @Test
    fun globalYtDlpArgsNeverContainCookieAuthorizationOrApiKeysAcrossBuildersAndDiagnostics() {
        val dir = tempFolder.newFolder("staging")
        val cookieDir = tempFolder.newFolder("jars")
        val cookieFile = File(cookieDir, "scoped.txt").apply { writeText("# Netscape HTTP Cookie File\n") }
        val request = DownloadRequest(
            url = "https://origin-a.example.test/video",
            customHeaders = mapOf(
                "Cookie" to "sid=supersecret",
                "Authorization" to "Bearer secretjwt",
                "Proxy-Authorization" to "Basic proxycred",
                "X-Api-Key" to "key123",
                "X-Custom" to "allowed",
            ),
            resolvedMediaUrl = "https://origin-a.example.test/video",
            resolvedHeadersOrigin = "https://origin-a.example.test/video",
            resolvedHeaders = mapOf(
                "Cookie" to "resolved_sid=topsecret",
                "Authorization" to "Bearer resolvedtok",
            ),
        )
        val job = DownloadJob(id = "job-sec-01", request = request)

        val requests = listOf(
            DownloadRequestFactory.download(
                job = job,
                stagingDirectory = dir,
                cookieJarFile = cookieFile,
                cookieJarRoot = cookieDir,
                egressProxyUrl = "http://proxyuser:proxypass@127.0.0.1:44444",
            ),
            DownloadRequestFactory.info(
                request = request,
                cookieJarFile = cookieFile,
                cookieJarRoot = cookieDir,
                egressProxyUrl = "http://proxyuser:proxypass@127.0.0.1:44444",
            ),
            DownloadRequestFactory.sizeEstimate(
                request = request,
                cookieJarFile = cookieFile,
                cookieJarRoot = cookieDir,
                egressProxyUrl = "http://proxyuser:proxypass@127.0.0.1:44444",
            ),
        )

        for (ytdlReq in requests) {
            val args = ytdlReq.buildCommand().toList()
            for (i in args.indices) {
                if (args[i] == "--add-header") {
                    val hdrVal = args.getOrNull(i + 1).orEmpty()
                    assertFalse("Cookie leaked into --add-header: $hdrVal", hdrVal.startsWith("Cookie:", true))
                    assertFalse("Authorization leaked into --add-header: $hdrVal", hdrVal.startsWith("Authorization:", true))
                    assertFalse("Proxy-Authorization leaked: $hdrVal", hdrVal.startsWith("Proxy-Authorization:", true))
                    assertFalse("X-Api-Key leaked: $hdrVal", hdrVal.startsWith("X-Api-Key:", true))
                }
            }
            val diag = DownloadRequestFactory.diagnosticCommand(ytdlReq)
            assertFalse(diag.contains("supersecret"))
            assertFalse(diag.contains("topsecret"))
            assertFalse(diag.contains("proxypass"))
            assertTrue(diag.contains("--cookies <redacted>"))
            assertTrue(diag.contains("--proxy <redacted>"))
        }
    }

    @Test
    fun headerValidationEnforcesControlCharValueBudgetAndAggregateCaps() {
        assertTrue(HeaderValidation.validateHeaderValue("abc\u007Fdef") is HeaderValidationResult.Invalid)
        assertTrue(HeaderValidation.validateHeaderValue("abc\u0085def") is HeaderValidationResult.Invalid)
        val tooLong = "a".repeat(HeaderValidation.MAX_HEADER_VALUE_LENGTH + 1)
        val longResult = HeaderValidation.validateHeaderValue(tooLong) as HeaderValidationResult.Invalid
        assertFalse("Invalid reason must not echo secret payload", longResult.reason.contains("aaaa"))

        val manyHeaders = (1..40).associate { i -> "X-Header-$i" to "v$i" }
        val sanitized = HeaderValidation.sanitizeHeaders(manyHeaders)
        assertEquals(HeaderValidation.MAX_HEADER_COUNT, sanitized.size)

        val largeHeaders = (1..12).associate { i -> "X-Big-$i" to "x".repeat(7000) }
        val aggregateSanitized = HeaderValidation.sanitizeHeaders(largeHeaders)
        val totalBytes = aggregateSanitized.entries.sumOf { (k, v) -> k.length + v.length + 2 }
        assertTrue("Aggregate header budget exceeded: $totalBytes", totalBytes <= HeaderValidation.MAX_AGGREGATE_HEADER_BYTES)
    }

    @Test
    fun customCommandTemplateRejectsSensitiveHeadersAndInternalCookiesOrProxyFlags() {
        val validatorErr = CustomCommandPolicy.validateAssembledCommand(
            argv = listOf("--add-header", "Authorization:Bearer abc", "--", "https://example.test/v"),
            expectedUrls = listOf("https://example.test/v"),
            expectedStagingDirectory = tempFolder.newFolder("staging2"),
        )
        assertNotNull(validatorErr)
        val cookieInjectionErr = CustomCommandPolicy.validateAssembledCommand(
            argv = listOf("--add-header", "Cookie:a=b", "--", "https://example.test/v"),
            expectedUrls = listOf("https://example.test/v"),
            expectedStagingDirectory = tempFolder.newFolder("staging3"),
        )
        assertNotNull(cookieInjectionErr)
    }
}
