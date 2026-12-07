package com.mvrk.vrka

import java.util.Locale
import java.util.TreeMap

internal sealed class HeaderValidationResult {
    object Valid : HeaderValidationResult()
    data class Invalid(val reason: String) : HeaderValidationResult()
}

internal object HeaderValidation {
    private val HEADER_NAME_REGEX = Regex("""^[A-Za-z0-9!#$%&'*+\-.^_`|~]+$""")

    internal const val REDACTED_PLACEHOLDER = "[REDACTED]"
    internal const val MAX_HEADER_VALUE_LENGTH = 8_192
    internal const val MAX_HEADER_COUNT = 32
    internal const val MAX_AGGREGATE_HEADER_BYTES = 64 * 1024

    private val TRANSPORT_CONTROLLED_HEADERS = setOf(
        "host",
        "range",
        "if-range",
        "content-length",
        "accept-encoding",
    )

    private val ALLOWED_SESSION_HEADERS = setOf(
        "cookie",
        "origin",
        "referer",
        "user-agent",
        "accept",
        "accept-language",
        "x-requested-with",
    )
    private val FORBIDDEN_CAPTURED_HEADERS = setOf(
        "host", "content-length", "connection", "proxy-authorization", "proxy-connection",
        "set-cookie", "transfer-encoding", "upgrade",
    )

    private val SENSITIVE_HEADER_NAMES = setOf(
        "authorization",
        "proxy-authorization",
        "cookie",
        "set-cookie",
        "x-api-key",
        "api-key",
        "apikey",
        "x-auth-token",
        "session",
        "session-token",
    )

    private val SENSITIVE_KEYWORD_PATTERNS = listOf(
        "token", "secret", "auth", "password", "session", "key",
    )

    fun isValidHeaderName(name: String): Boolean =
        validateHeaderName(name) is HeaderValidationResult.Valid

    fun validateHeaderName(name: String): HeaderValidationResult {
        val trimmed = name.trim()
        if (trimmed.isBlank()) {
            return HeaderValidationResult.Invalid("Header name cannot be empty.")
        }
        if (trimmed.contains('\r') || trimmed.contains('\n') || trimmed.contains("%0d", true) || trimmed.contains("%0a", true)) {
            return HeaderValidationResult.Invalid("Header name contains forbidden CRLF characters (CRLF injection rejected).")
        }
        if (!HEADER_NAME_REGEX.matches(trimmed)) {
            return HeaderValidationResult.Invalid("Header name '$trimmed' contains invalid characters. Must follow RFC 7230 token specification.")
        }
        return HeaderValidationResult.Valid
    }

    /**
     * Validates an HTTP header value against RFC 7230/9110 constraints while keeping valid
     * Unicode metadata (> U+009F) intact: rejects CR/LF, percent-encoded CRLF, NUL, DEL (0x7F),
     * C0 controls (except HTAB), C1 controls (0x80..0x9F), and values exceeding 8 KiB.
     * Never echoes the rejected value in failure diagnostics.
     */
    fun validateHeaderValue(value: String): HeaderValidationResult {
        if (value.contains('\r') || value.contains('\n') || value.contains("%0d", true) || value.contains("%0a", true)) {
            return HeaderValidationResult.Invalid("Header value contains forbidden CRLF characters (CRLF injection rejected).")
        }
        val trimmed = value.trim()
        if (trimmed.length > MAX_HEADER_VALUE_LENGTH) {
            return HeaderValidationResult.Invalid("Header value exceeds maximum allowed length ($MAX_HEADER_VALUE_LENGTH bytes).")
        }
        for (char in trimmed) {
            val code = char.code
            if ((code < 32 && code != 9) || code == 127 || code in 0x80..0x9F) {
                return HeaderValidationResult.Invalid("Header value contains forbidden control character (code $code).")
            }
        }
        return HeaderValidationResult.Valid
    }

    fun canonicalHeaderName(name: String): String = when (name.lowercase(Locale.ROOT)) {
        "referer" -> "Referer"
        "origin" -> "Origin"
        "user-agent" -> "User-Agent"
        "cookie" -> "Cookie"
        "authorization" -> "Authorization"
        "proxy-authorization" -> "Proxy-Authorization"
        "content-type" -> "Content-Type"
        "accept" -> "Accept"
        "accept-language" -> "Accept-Language"
        "x-requested-with" -> "X-Requested-With"
        "range" -> "Range"
        else -> name
    }

    fun isPlaceholderOrBlankValue(value: String?): Boolean =
        value.isNullOrBlank() || value.trim().equals(REDACTED_PLACEHOLDER, ignoreCase = true)

    fun isForbiddenCapturedHeader(name: String): Boolean =
        name.trim().lowercase(Locale.ROOT) in FORBIDDEN_CAPTURED_HEADERS

    fun sanitizeHeaders(
        headers: Map<String, String>,
        allowedSessionOnly: Boolean = false,
        stripTransportControlledHeaders: Boolean = false,
    ): Map<String, String> {
        if (headers.isEmpty()) return emptyMap()
        val sanitized = LinkedHashMap<String, String>(minOf(headers.size, MAX_HEADER_COUNT))
        var aggregateBytes = 0
        for ((rawName, rawValue) in headers) {
            val trimmedName = rawName.trim()
            val lowerName = trimmedName.lowercase(Locale.ROOT)
            if (trimmedName.isBlank() || isPlaceholderOrBlankValue(rawValue)) continue
            if (lowerName in FORBIDDEN_CAPTURED_HEADERS) continue
            if (allowedSessionOnly && !isAllowedSessionHeader(lowerName)) continue
            if (stripTransportControlledHeaders && lowerName in TRANSPORT_CONTROLLED_HEADERS) continue
            if (validateHeaderName(trimmedName) is HeaderValidationResult.Valid &&
                validateHeaderValue(rawValue) is HeaderValidationResult.Valid
            ) {
                val canonical = canonicalHeaderName(trimmedName)
                val trimmedValue = rawValue.trim()
                val entryBytes = canonical.length + trimmedValue.length
                if (!sanitized.containsKey(canonical) && sanitized.size >= MAX_HEADER_COUNT) break
                val existingBytes = sanitized[canonical]?.let { canonical.length + it.length } ?: 0
                if (aggregateBytes - existingBytes + entryBytes > MAX_AGGREGATE_HEADER_BYTES) continue
                sanitized[canonical] = trimmedValue
                aggregateBytes = aggregateBytes - existingBytes + entryBytes
            }
        }
        return sanitized
    }

    fun isSensitiveHeader(headerName: String): Boolean {
        val lower = headerName.trim().lowercase(Locale.ROOT)
        if (lower in SENSITIVE_HEADER_NAMES) return true
        return SENSITIVE_KEYWORD_PATTERNS.any { lower.contains(it) }
    }

    fun isAllowedSessionHeader(name: String): Boolean {
        val lower = name.trim().lowercase(Locale.ROOT)
        return lower in ALLOWED_SESSION_HEADERS && lower !in FORBIDDEN_CAPTURED_HEADERS
    }

    fun originOf(url: String): String? = runCatching {
        val uri = java.net.URI(url)
        val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return@runCatching null
        if (scheme !in setOf("http", "https") || uri.rawUserInfo != null) return@runCatching null
        val host = uri.host?.lowercase(Locale.ROOT) ?: return@runCatching null
        if (host.isBlank() || (uri.port != -1 && uri.port !in 1..65535)) return@runCatching null
        val port = if (uri.port < 0) if (scheme == "https") 443 else 80 else uri.port
        "$scheme://$host:$port"
    }.getOrNull()

    fun redactValueIfSensitive(headerName: String, value: String): String =
        if (isSensitiveHeader(headerName)) "[REDACTED]" else value

    fun parseHeaderPairs(pairs: List<Pair<String, String>>): Map<String, String> {
        val map = TreeMap<String, String>(String.CASE_INSENSITIVE_ORDER)
        for ((name, value) in pairs) {
            val trimmedName = name.trim()
            val trimmedValue = value.trim()
            if (trimmedName.isNotBlank() &&
                !isPlaceholderOrBlankValue(trimmedValue) &&
                validateHeaderName(trimmedName) is HeaderValidationResult.Valid &&
                validateHeaderValue(trimmedValue) is HeaderValidationResult.Valid
            ) {
                map[canonicalHeaderName(trimmedName)] = trimmedValue
            }
        }
        return map
    }

    /**
     * Resolves non-credential HTTP headers safe to pass globally via `--add-header` to yt-dlp/FFmpeg.
     *
     * SECURITY (`SEC-01`, `SEC-14`): yt-dlp applies `--add-header` globally to initial URLs,
     * cross-origin redirects, HLS/DASH manifests, keys, and segments without origin scoping.
     * Therefore `Cookie`, `Authorization`, `Proxy-Authorization`, API keys, and all other
     * sensitive headers are NEVER emitted here. Cookies must travel via an exact-origin HTTPS
     * [ScopedCookieJar] (`--cookies`), never via `--add-header`.
     *
     * For cleartext `http://` targets (`SEC-14`), HTTPS-origin `Referer` and `Origin` values are
     * stripped so HTTPS page context is not leaked in cleartext.
     */
    fun resolveEffectiveHeaders(request: DownloadRequest): Map<String, String> {
        val result = TreeMap<String, String>(String.CASE_INSENSITIVE_ORDER)
        val targetUrl = request.resolvedMediaUrl ?: request.url
        val targetIsCleartextHttp = targetUrl.trim().startsWith("http://", ignoreCase = true)

        // 1. User custom headers (non-credential RFC 7230/9110 headers only; bounded)
        request.customHeaders.forEach { (name, value) ->
            val trimmedName = name.trim()
            if (!isSensitiveHeader(trimmedName) &&
                !isForbiddenCapturedHeader(trimmedName) &&
                !isPlaceholderOrBlankValue(value) &&
                validateHeaderName(trimmedName) is HeaderValidationResult.Valid &&
                validateHeaderValue(value) is HeaderValidationResult.Valid
            ) {
                result[canonicalHeaderName(trimmedName)] = value.trim()
            }
        }

        // 2. Dedicated Origin field overrides custom Origin
        if (!isPlaceholderOrBlankValue(request.origin) &&
            validateHeaderValue(request.origin) is HeaderValidationResult.Valid
        ) {
            result["Origin"] = request.origin.trim()
        }

        // 3. Dedicated Referer field overrides custom Referer
        if (!isPlaceholderOrBlankValue(request.referer) &&
            validateHeaderValue(request.referer) is HeaderValidationResult.Valid
        ) {
            result["Referer"] = request.referer.trim()
        }

        // 4. Resolved session headers from browser fallback (non-credential session headers only)
        val browserContextMatches = request.resolvedHeadersOrigin.isNotBlank() &&
            originOf(request.resolvedHeadersOrigin) != null &&
            originOf(request.resolvedHeadersOrigin) == originOf(targetUrl)
        if (browserContextMatches) {
            sanitizeHeaders(request.resolvedHeaders, allowedSessionOnly = true)
                .filterKeys { !isSensitiveHeader(it) }
                .forEach { (name, value) ->
                    result[name] = value
                }
        }

        if (targetIsCleartextHttp) {
            // Do not leak HTTPS Origin/Referer or any credential on cleartext HTTP requests.
            val originVal = result["Origin"]
            if (originVal != null && originVal.startsWith("https://", ignoreCase = true)) {
                result.remove("Origin")
            }
            val refererVal = result["Referer"]
            if (refererVal != null && refererVal.startsWith("https://", ignoreCase = true)) {
                result.remove("Referer")
            }
        }

        return sanitizeHeaders(result)
    }

    /**
     * Strips sensitive credentials (`Cookie`, `Authorization`, `Proxy-Authorization`, API keys)
     * and HTTPS `Referer`/`Origin` headers whenever [targetUrl] uses cleartext `http://` (`SEC-14`).
     */
    fun stripCredentialsForCleartext(
        headers: Map<String, String>,
        targetUrl: String,
        stripTransportControlledHeaders: Boolean = true,
    ): Map<String, String> {
        val clean = sanitizeHeaders(headers, stripTransportControlledHeaders = stripTransportControlledHeaders)
        if (!targetUrl.trim().startsWith("http://", ignoreCase = true)) {
            return clean
        }
        val filtered = LinkedHashMap<String, String>(clean.size)
        for ((name, value) in clean) {
            if (isSensitiveHeader(name)) continue
            if ((name.equals("Referer", ignoreCase = true) || name.equals("Origin", ignoreCase = true)) &&
                value.trim().startsWith("https://", ignoreCase = true)
            ) {
                continue
            }
            filtered[name] = value
        }
        return filtered
    }

    /**
     * Resolves exact-origin HTTPS cookies for [targetUrl] so they can be isolated in a short-lived
     * [ScopedCookieJar] (`--cookies`) instead of global `--add-header`. Returns empty on cleartext HTTP.
     */
    fun resolveScopedCookies(
        request: DownloadRequest,
        targetUrl: String = request.resolvedMediaUrl ?: request.url,
    ): List<ScopedCookie> {
        val targetOrigin = originOf(targetUrl) ?: return emptyList()
        if (!targetOrigin.startsWith("https://", ignoreCase = true)) return emptyList()

        val rawCookieParts = mutableListOf<String>()
        if (request.resolvedHeadersOrigin.isNotBlank() &&
            originOf(request.resolvedHeadersOrigin) == targetOrigin
        ) {
            request.resolvedHeaders.entries
                .firstOrNull { it.key.equals("Cookie", ignoreCase = true) }
                ?.value
                ?.takeIf { !isPlaceholderOrBlankValue(it) }
                ?.let { rawCookieParts += it }
        }
        request.customHeaders.entries
            .firstOrNull { it.key.equals("Cookie", ignoreCase = true) }
            ?.value
            ?.takeIf { !isPlaceholderOrBlankValue(it) && validateHeaderValue(it) is HeaderValidationResult.Valid }
            ?.let { rawCookieParts += it }

        if (rawCookieParts.isEmpty()) return emptyList()
        val combined = LinkedHashMap<String, ScopedCookie>()
        for (raw in rawCookieParts) {
            for (cookie in ScopedCookieJar.parseRawCookieHeader(targetUrl, raw)) {
                combined[cookie.name] = cookie
            }
        }
        return combined.values.toList()
    }

    /**
     * Resolves headers for origin-scoped native OkHttp transports ([MultiConnectionHttpDownloader]),
     * which enforce [scopeHeadersForHop] on every redirect and strip credentials on cleartext HTTP.
     */
    fun resolveNativeHttpHeaders(request: DownloadRequest, targetUrl: String = request.url): Map<String, String> {
        val result = TreeMap<String, String>(String.CASE_INSENSITIVE_ORDER)
        result.putAll(resolveEffectiveHeaders(request))
        val targetOrigin = originOf(targetUrl)
        if (targetOrigin != null && targetOrigin.startsWith("https://", ignoreCase = true)) {
            if (request.resolvedHeadersOrigin.isNotBlank() &&
                originOf(request.resolvedHeadersOrigin) == targetOrigin
            ) {
                val resolvedCookie = request.resolvedHeaders.entries
                    .firstOrNull { it.key.equals("Cookie", ignoreCase = true) }
                    ?.value
                if (!isPlaceholderOrBlankValue(resolvedCookie) &&
                    validateHeaderValue(resolvedCookie!!) is HeaderValidationResult.Valid
                ) {
                    result["Cookie"] = resolvedCookie.trim()
                }
            }
            val userCookie = request.customHeaders.entries
                .firstOrNull { it.key.equals("Cookie", ignoreCase = true) }
                ?.value
            if (!isPlaceholderOrBlankValue(userCookie) && validateHeaderValue(userCookie!!) is HeaderValidationResult.Valid) {
                result["Cookie"] = userCookie.trim()
            }
        }
        return sanitizeHeaders(result)
    }

    /**
     * Redacts sensitive header values from command lines, error strings, and diagnostic dumps.
     */
    fun redactSensitiveHeaderInText(text: String): String {
        if (text.isBlank()) return text
        var result = text

        // 1. Redact CLI arguments: --add-header "Cookie: xyz" or --add-header Cookie:xyz or -H "Cookie: xyz"
        val cliHeaderRegex = Regex("(?i)(--(?:add-)?header\\s+[\"']?|-H\\s+[\"']?)([A-Za-z0-9!#$%&'*+\\-.^_`|~]+)\\s*:\\s*([^\"'\\r\\n]+)([\"']?)")
        result = cliHeaderRegex.replace(result) { match ->
            val prefix = match.groupValues[1]
            val name = match.groupValues[2]
            val suffix = match.groupValues[4]
            if (isSensitiveHeader(name)) {
                "${prefix}${name}:[REDACTED]${suffix}"
            } else {
                match.value
            }
        }

        // 2. Redact line-by-line headers: Name: Value
        result = result.lines().joinToString("\n") { line ->
            val colonIndex = line.indexOf(':')
            if (colonIndex > 0) {
                val candidateName = line.substring(0, colonIndex).trim()
                if (isSensitiveHeader(candidateName) && isValidHeaderName(candidateName)) {
                    val prefix = line.substring(0, colonIndex + 1)
                    val value = line.substring(colonIndex + 1).trim()
                    if (value.startsWith("[REDACTED]")) {
                        line
                    } else {
                        "$prefix [REDACTED]"
                    }
                } else {
                    line
                }
            } else {
                line
            }
        }

        return result
    }

    fun isSameOrigin(urlA: String, urlB: String): Boolean {
        val originA = originOf(urlA) ?: return false
        val originB = originOf(urlB) ?: return false
        return originA == originB
    }

    fun resolveRedirectUrl(currentUrl: String, location: String): String? = runCatching {
        val trimmed = location.trim()
        if (trimmed.isEmpty()) return@runCatching null
        val resolved = java.net.URI(currentUrl).resolve(trimmed)
        val scheme = resolved.scheme?.lowercase(Locale.ROOT) ?: return@runCatching null
        if (scheme !in setOf("http", "https") || resolved.rawUserInfo != null) return@runCatching null
        val host = resolved.host?.lowercase(Locale.ROOT) ?: return@runCatching null
        if (host.isBlank()) return@runCatching null
        resolved.toString()
    }.getOrNull()

    /**
     * Scopes request headers across an HTTP redirect hop.
     * Once a redirect leaves the originating origin, sensitive credentials are stripped
     * and never re-attached on later hops (even if redirected back). Scheme downgrades
     * from HTTPS to HTTP also strip Referer and Origin.
     */
    fun scopeHeadersForHop(
        headers: Map<String, String>,
        fromUrl: String,
        toUrl: String,
        credentialsStillAllowed: Boolean,
    ): Pair<Map<String, String>, Boolean> {
        val stillSameOrigin = credentialsStillAllowed && isSameOrigin(fromUrl, toUrl)
        val downgradedToHttp = fromUrl.startsWith("https://", ignoreCase = true) &&
            toUrl.startsWith("http://", ignoreCase = true)
        val filtered = LinkedHashMap<String, String>(headers.size)
        for ((name, value) in headers) {
            val trimmedName = name.trim()
            val lower = trimmedName.lowercase(Locale.ROOT)
            if (isPlaceholderOrBlankValue(value)) continue
            if (lower in FORBIDDEN_CAPTURED_HEADERS) continue
            if (validateHeaderName(trimmedName) !is HeaderValidationResult.Valid ||
                validateHeaderValue(value) !is HeaderValidationResult.Valid
            ) {
                continue
            }
            if (!stillSameOrigin && isSensitiveHeader(lower)) continue
            if (downgradedToHttp && (lower == "referer" || lower == "origin")) continue
            filtered[canonicalHeaderName(trimmedName)] = value.trim()
        }
        return filtered to stillSameOrigin
    }

    /** Binds credentials to the exact origin on which they were observed. */
    fun bindHeadersToHost(headers: Map<String, String>, targetUrl: String, contextUrl: String?): Map<String, String> {
        val cleanHeaders = sanitizeHeaders(headers)
        if (contextUrl.isNullOrBlank()) return cleanHeaders.filterNot { (name, _) -> isSensitiveHeader(name) }
        val targetOrigin = originOf(targetUrl)
        val contextOrigin = originOf(contextUrl)
        return if (targetOrigin != null && targetOrigin == contextOrigin) cleanHeaders else
            cleanHeaders.filterNot { (name, _) -> isSensitiveHeader(name) }
    }
}
