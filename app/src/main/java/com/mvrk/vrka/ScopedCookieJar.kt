package com.mvrk.vrka

import java.io.File
import java.net.URI
import java.util.Locale
import java.util.UUID

/**
 * Exact-origin cookie record written to a short-lived Netscape cookie jar file for yt-dlp
 * `--cookies` isolation. Never passed via global `--add-header`.
 */
internal data class ScopedCookie(
    val host: String,
    val path: String = "/",
    val secure: Boolean = true,
    val expiresEpochSec: Long,
    val name: String,
    val value: String,
)

internal object ScopedCookieJar {
    private const val DEFAULT_TTL_SECONDS = 3600L

    /**
     * Parses a raw Cookie header strictly for the exact HTTPS host of [originUrl].
     * Returns empty for cleartext HTTP URLs (`SEC-14`), invalid hosts, or malformed pairs.
     */
    fun parseRawCookieHeader(
        originUrl: String,
        rawCookieHeader: String,
        nowEpochSec: Long = System.currentTimeMillis() / 1000L,
    ): List<ScopedCookie> {
        if (rawCookieHeader.isBlank()) return emptyList()
        val uri = runCatching { URI(originUrl) }.getOrNull() ?: return emptyList()
        val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return emptyList()
        if (scheme != "https" || uri.rawUserInfo != null) return emptyList()
        val host = uri.host?.lowercase(Locale.ROOT)?.takeIf { it.isNotBlank() } ?: return emptyList()

        val expires = nowEpochSec + DEFAULT_TTL_SECONDS
        val cookies = mutableListOf<ScopedCookie>()
        for (rawPair in rawCookieHeader.split(';')) {
            val pair = rawPair.trim()
            if (pair.isEmpty()) continue
            val eqIdx = pair.indexOf('=')
            if (eqIdx <= 0) continue
            val name = pair.substring(0, eqIdx).trim()
            val value = pair.substring(eqIdx + 1).trim()
            if (name.isEmpty() || value.isEmpty()) continue
            if (hasForbiddenCookieChars(name) || hasForbiddenCookieChars(value)) continue
            cookies += ScopedCookie(
                host = host,
                path = "/",
                secure = true,
                expiresEpochSec = expires,
                name = name,
                value = value,
            )
        }
        return cookies
    }

    /**
     * Writes [cookies] into an exclusive, owner-only (`0600`) Netscape HTTP Cookie File inside [directory].
     */
    fun writeCookieJarFile(
        directory: File,
        targetUrl: String,
        cookies: List<ScopedCookie>,
    ): File? {
        if (cookies.isEmpty()) return null
        val targetOriginHost = runCatching {
            val u = URI(targetUrl)
            if (u.scheme?.equals("https", ignoreCase = true) == true) u.host?.lowercase(Locale.ROOT) else null
        }.getOrNull() ?: return null

        val exactOriginCookies = cookies.filter {
            it.host.equals(targetOriginHost, ignoreCase = true) &&
                it.secure &&
                !hasForbiddenCookieChars(it.host) &&
                !hasForbiddenCookieChars(it.path) &&
                !hasForbiddenCookieChars(it.name) &&
                !hasForbiddenCookieChars(it.value)
        }
        if (exactOriginCookies.isEmpty()) return null

        val fileName = "${UUID.randomUUID()}.cookies"
        val jarFile = PathGuards.requireInside(directory, File(directory, fileName))
        val payload = buildString {
            append("# Netscape HTTP Cookie File\n")
            for (cookie in exactOriginCookies) {
                // FALSE in column 2 enforces host-only exact domain matching (no sibling/subdomain leak).
                append(cookie.host).append('\t')
                append("FALSE").append('\t')
                append(cookie.path.ifBlank { "/" }).append('\t')
                append("TRUE").append('\t')
                append(cookie.expiresEpochSec).append('\t')
                append(cookie.name).append('\t')
                append(cookie.value).append('\n')
            }
        }
        return try {
            PathGuards.openPrivateFileExclusive(directory, jarFile).use { out ->
                out.write(payload.toByteArray(Charsets.UTF_8))
                out.flush()
            }
            jarFile
        } catch (t: Throwable) {
            runCatching { jarFile.delete() }
            throw t
        }
    }

    inline fun <T> withScopedCookieJar(
        directory: File?,
        targetUrl: String,
        cookies: List<ScopedCookie>,
        block: (File?) -> T,
    ): T {
        val jarFile = if (directory != null && cookies.isNotEmpty()) {
            writeCookieJarFile(directory, targetUrl, cookies)
        } else {
            null
        }
        return try {
            block(jarFile)
        } finally {
            if (jarFile != null) {
                runCatching { jarFile.delete() }
            }
        }
    }

    private fun hasForbiddenCookieChars(value: String): Boolean =
        value.any { ch ->
            val code = ch.code
            code < 32 || code == 127 || code in 0x80..0x9F || ch == '\t' || ch == '\r' || ch == '\n'
        }
}
