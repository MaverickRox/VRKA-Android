package com.mvrk.vrka

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HeaderValidationTest {

    @Test
    fun validHeaderNamesPassValidation() {
        val validNames = listOf(
            "Authorization",
            "Content-Type",
            "X-Custom-Header_1",
            "User-Agent",
            "Accept-Language",
            "Referer",
            "Origin",
            "X-API-Key",
        )
        for (name in validNames) {
            val result = HeaderValidation.validateHeaderName(name)
            assertTrue("Expected '$name' to be valid, but got: $result", result is HeaderValidationResult.Valid)
        }
    }

    @Test
    fun blankOrInvalidHeaderNamesFailValidation() {
        val invalidNames = listOf(
            "",
            "   ",
            "Header Name", // space not allowed in token
            "Header:Value", // colon not allowed
            "Header@Name", // @ not allowed
            "Header(Name)", // parens not allowed
            "Header/Name", // slash not allowed
        )
        for (name in invalidNames) {
            val result = HeaderValidation.validateHeaderName(name)
            assertTrue("Expected '$name' to be invalid", result is HeaderValidationResult.Invalid)
        }
    }

    @Test
    fun crlfInjectionInHeaderNameOrValueIsRejected() {
        val crlfNames = listOf(
            "Header\rName",
            "Header\nName",
            "Header\r\nName",
            "Header%0dName",
            "Header%0aName",
            "Header%0D%0AName",
        )
        for (name in crlfNames) {
            val result = HeaderValidation.validateHeaderName(name)
            assertTrue("Expected CRLF in name '$name' to be rejected", result is HeaderValidationResult.Invalid)
            assertTrue((result as HeaderValidationResult.Invalid).reason.contains("CRLF", ignoreCase = true))
        }

        val crlfValues = listOf(
            "Value\rInjected",
            "Value\nInjected",
            "Value\r\nInjected",
            "Value%0dInjected",
            "Value%0aInjected",
            "Value%0D%0AInjected",
        )
        for (value in crlfValues) {
            val result = HeaderValidation.validateHeaderValue(value)
            assertTrue("Expected CRLF in value '$value' to be rejected", result is HeaderValidationResult.Invalid)
            assertTrue((result as HeaderValidationResult.Invalid).reason.contains("CRLF", ignoreCase = true))
        }
    }

    @Test
    fun sensitiveHeadersAreCorrectlyIdentified() {
        assertTrue(HeaderValidation.isSensitiveHeader("Authorization"))
        assertTrue(HeaderValidation.isSensitiveHeader("authorization"))
        assertTrue(HeaderValidation.isSensitiveHeader("AUTHORIZATION"))
        assertTrue(HeaderValidation.isSensitiveHeader("Proxy-Authorization"))
        assertTrue(HeaderValidation.isSensitiveHeader("Cookie"))
        assertTrue(HeaderValidation.isSensitiveHeader("Set-Cookie"))
        assertTrue(HeaderValidation.isSensitiveHeader("X-API-Key"))
        assertTrue(HeaderValidation.isSensitiveHeader("Api-Key"))
        assertTrue(HeaderValidation.isSensitiveHeader("X-Auth-Token"))
        assertTrue(HeaderValidation.isSensitiveHeader("Secret-Token"))

        assertFalse(HeaderValidation.isSensitiveHeader("User-Agent"))
        assertFalse(HeaderValidation.isSensitiveHeader("Accept"))
        assertFalse(HeaderValidation.isSensitiveHeader("Content-Type"))
        assertFalse(HeaderValidation.isSensitiveHeader("Referer"))
        assertFalse(HeaderValidation.isSensitiveHeader("Origin"))
    }

    @Test
    fun precedenceResolutionRespectsHierarchy() {
        val request = DownloadRequest(
            url = "https://example.com/video",
            referer = "https://typed-referer.example",
            origin = "https://typed-origin.example",
            customHeaders = mapOf(
                "Referer" to "https://custom-referer.example",
                "Origin" to "https://custom-origin.example",
                "X-Custom-1" to "CustomValue1",
                "User-Agent" to "CustomUA",
            ),
            resolvedHeaders = mapOf(
                "REFERER" to "https://resolved-referer.example",
                "USER-AGENT" to "ResolvedUA",
                "Cookie" to "session=secret123",
            ),
            resolvedMediaUrl = "https://example.com/video",
            resolvedHeadersOrigin = "https://example.com/video",
        )

        val effective = HeaderValidation.resolveEffectiveHeaders(request)

        // Resolved headers win over everything else
        assertEquals("https://resolved-referer.example", effective["Referer"])
        assertEquals("ResolvedUA", effective["User-Agent"])
        assertFalse("Cookie must never appear in global effective headers", effective.containsKey("Cookie"))

        val scopedCookies = HeaderValidation.resolveScopedCookies(request)
        assertEquals(1, scopedCookies.size)
        assertEquals("session", scopedCookies[0].name)
        assertEquals("secret123", scopedCookies[0].value)
        assertEquals("example.com", scopedCookies[0].host)
        assertEquals("session=secret123", HeaderValidation.resolveNativeHttpHeaders(request)["Cookie"])

        // Origin was not in resolved, so typed origin wins over customHeaders
        assertEquals("https://typed-origin.example", effective["Origin"])

        // Custom header is preserved
        assertEquals("CustomValue1", effective["X-Custom-1"])
    }

    @Test
    fun capturedHeadersRequireMatchingOriginAndOnlyPassRedirectSafeSessionHeaders() {
        val request = DownloadRequest(
            url = "https://page.example/watch",
            resolvedMediaUrl = "https://cdn.example/video.m3u8?sig=1",
            resolvedHeadersOrigin = "https://cdn.example/video.m3u8?sig=1",
            resolvedHeaders = mapOf(
                "Authorization" to "Bearer token",
                "X-Custom-Session" to "opaque",
                "Cookie" to "sid=abc",
            ),
        )
        val resolved = HeaderValidation.resolveEffectiveHeaders(request)
        assertFalse(resolved.containsKey("Authorization"))
        assertFalse(resolved.containsKey("X-Custom-Session"))
        assertFalse("Cookie must use ScopedCookieJar instead of global effective headers", resolved.containsKey("Cookie"))
        val resolvedCookies = HeaderValidation.resolveScopedCookies(request)
        assertEquals(1, resolvedCookies.size)
        assertEquals("sid", resolvedCookies[0].name)
        assertEquals("abc", resolvedCookies[0].value)

        val mismatched = HeaderValidation.resolveEffectiveHeaders(
            request.copy(resolvedHeadersOrigin = "https://another.example/video"),
        )
        assertFalse(mismatched.containsKey("Authorization"))
        assertFalse(mismatched.containsKey("X-Custom-Session"))
        assertFalse(mismatched.containsKey("Cookie"))
        assertTrue(HeaderValidation.resolveScopedCookies(request.copy(resolvedHeadersOrigin = "https://another.example/video")).isEmpty())
    }

    @Test
    fun caseInsensitiveDeduplicationPreservesLastOrSpecific() {
        val pairs = listOf(
            "Content-Type" to "text/plain",
            "content-type" to "application/json",
            "X-Track" to "123",
            "x-track" to "456",
        )
        val parsed = HeaderValidation.parseHeaderPairs(pairs)
        assertEquals(2, parsed.size)
        assertEquals("application/json", parsed["content-type"])
        assertEquals("456", parsed["x-track"])
    }

    @Test
    fun textRedactionHidesSensitiveHeaderValues() {
        val input = "Header Dump:\nAuthorization: Bearer secret_jwt_payload_here\nCookie: session=abc12345; id=xyz\nAccept: */*"
        val redacted = HeaderValidation.redactSensitiveHeaderInText(input)

        assertFalse(redacted.contains("secret_jwt_payload_here"))
        assertFalse(redacted.contains("abc12345"))
        assertTrue(redacted.contains("[REDACTED]"))
        assertTrue(redacted.contains("Accept: */*"))
    }

    @Test
    fun redactedPlaceholderAndForbiddenHeadersAreDroppedAcrossSanitizationPaths() {
        val request = DownloadRequest(
            url = "https://cdn.example/video.mp4",
            referer = "[REDACTED]",
            origin = " ",
            customHeaders = mapOf(
                "User-Agent" to "[REDACTED]",
                "Cookie" to "sid=custom_ok",
                "Host" to "evil.example",
            ),
            resolvedMediaUrl = "https://cdn.example/video.mp4",
            resolvedHeadersOrigin = "https://cdn.example/video.mp4",
            resolvedHeaders = mapOf(
                "Authorization" to "[REDACTED]",
                "X-Auth-Token" to "[REDACTED]",
                "Referer" to "https://cdn.example/watch",
                "User-Agent" to "CleanAgent/1.0",
            ),
        )

        val effective = HeaderValidation.resolveEffectiveHeaders(request)
        assertFalse(effective.values.any { it.contains("[REDACTED]", ignoreCase = true) })
        assertFalse(effective.containsKey("Authorization"))
        assertFalse(effective.containsKey("X-Auth-Token"))
        assertFalse(effective.containsKey("Host"))
        assertFalse(effective.containsKey("Origin"))
        assertEquals("https://cdn.example/watch", effective["Referer"])
        assertEquals("CleanAgent/1.0", effective["User-Agent"])
        assertFalse(effective.containsKey("Cookie"))
        val sanitizedCookies = HeaderValidation.resolveScopedCookies(request)
        assertEquals(1, sanitizedCookies.size)
        assertEquals("sid", sanitizedCookies[0].name)
        assertEquals("custom_ok", sanitizedCookies[0].value)

        val sanitized = HeaderValidation.sanitizeHeaders(
            headers = mapOf(
                "Authorization" to "[REDACTED]",
                "X-Auth-Token" to "[REDACTED]",
                "Cookie" to "sid=1",
                "Range" to "bytes=0-1",
                "User-Agent" to "UA/1",
            ),
            allowedSessionOnly = true,
            stripTransportControlledHeaders = true,
        )
        assertEquals(mapOf("Cookie" to "sid=1", "User-Agent" to "UA/1"), sanitized)
    }
}
