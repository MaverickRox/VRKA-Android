/**
 * URL analysis utilities for media candidate classification.
 * Functions: mediaKind(), isSegment(), isMasterManifest(), canonicalMediaIdentity().
 * Pure functions with no Android framework dependency.
 */
package com.mvrk.vrka.engine

import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.MessageDigest

// Volatile query parameter names stripped for canonical identity
private val VOLATILE_QUERY_NAMES = setOf(
    "auth", "authorization", "expires", "exp", "hdnts", "hmac", "jwt",
    "key", "policy", "signature", "sig", "token", "x-amz-credential",
    "x-amz-date", "x-amz-expires", "x-amz-security-token", "x-amz-signature",
)

// Segment suffixes
private val SEGMENT_SUFFIXES = listOf(".ts", ".m4s", ".m4a", ".cmfv", ".cmfa", ".aac")

// Segment detection regexes
private val SEGMENT_PATH_RE = Regex(
    """(?:^|[/_.-])(?:seg(?:ment)?|chunk|frag(?:ment)?|part)[-_]?\d+""",
    RegexOption.IGNORE_CASE,
)
private val SEGMENT_CODEC_RE = Regex(
    """(?:^|[_.-])(?:h264|h265|hevc|avc1?|aac|mp4a|mpeg4|vp9|opus|seg(?:ment)?|chunk|frag(?:ment)?|part|piece|slice)[_.-]?\d{1,6}(?:[_.-]|$)""",
    RegexOption.IGNORE_CASE,
)
private val SEGMENT_INIT_RE = Regex(
    """(?:^|[_.-])(?:h264|h265|hevc|avc1?|aac|mp4a|mpeg4|vp9|opus)[_.-]init[_.-]""",
    RegexOption.IGNORE_CASE,
)
private val SEGMENT_SEQUENCE_RE = Regex(
    """[_.-]\d{1,8}_[A-Za-z0-9]+_[A-Za-z0-9]""",
    RegexOption.IGNORE_CASE,
)
private val SEGMENT_RANGE_RE = Regex(
    """(?:^|[/_.-])\d{2,8}[-_]\d{2,8}(?:[_.-]|$)""",
    RegexOption.IGNORE_CASE,
)

// Generic master playlist stems
private val GENERIC_MASTER_STEMS = setOf("master", "playlist", "manifest", "index")

// Numeric stream id and widget suffix regexes for live/ad widget filtering
private val NUMERIC_STREAM_ID_RE = Regex("""\b\d{5,}\b""")
private val WIDGET_RENDITION_SUFFIX_RE = Regex("""_(\d{3,4})p(?:\.m3u8)?$""", RegexOption.IGNORE_CASE)

/**
 * True when a candidate URL has the generic sidebar live-widget signature.
 *
 * Sidebar/live-cam/ad HLS streams are addressed by a numeric stream id in the URL path
 * and a rendition suffix such as `_240p.m3u8`.
 */
fun looksLikeLiveWidgetUrl(url: String): Boolean {
    val path = try {
        URI(url).path ?: ""
    } catch (_: Exception) { return false }
    if (!NUMERIC_STREAM_ID_RE.containsMatchIn(path)) return false
    val leaf = path.substringAfterLast("/")
    return WIDGET_RENDITION_SUFFIX_RE.containsMatchIn(leaf)
}

/**
 * Classify a URL and optional content-type into a [CandidateKind].
 */
fun mediaKind(url: String, contentType: String = ""): CandidateKind {
    val path = try {
        URI(url).path?.lowercase() ?: ""
    } catch (_: Exception) { "" }
    val mime = contentType.lowercase().split(";", limit = 2).first().trim()

    if (mime in setOf(
            "text/html",
            "application/xhtml+xml",
            "text/plain",
            "application/javascript",
            "text/javascript",
            "text/css",
            "application/json",
            "text/json",
        ) || mime.startsWith("image/")
    ) {
        return CandidateKind.OTHER
    }

    if (path.endsWith(".m3u8") || mime in setOf(
            "application/vnd.apple.mpegurl",
            "application/x-mpegurl",
            "audio/mpegurl",
            "audio/x-mpegurl",
        )
    ) return CandidateKind.HLS

    if (path.endsWith(".mpd") || mime == "application/dash+xml") {
        return CandidateKind.DASH
    }

    if ((mime.startsWith("video/") && mime != "video/mp2t") ||
        mime.startsWith("audio/") ||
        mime == "application/mp4" ||
        path.endsWith(".mp4") || path.endsWith(".m4v") || path.endsWith(".webm") || path.endsWith(".mov") ||
        path.endsWith(".mkv") || path.endsWith(".flv") || path.endsWith(".3gp") ||
        path.endsWith(".mp3") || path.endsWith(".wav") || path.endsWith(".flac") ||
        path.endsWith(".m4a") || path.endsWith(".aac") || path.endsWith(".ogg") || path.endsWith(".opus")
    ) return CandidateKind.DIRECT

    return CandidateKind.OTHER
}

/**
 * True when a URL represents a segment (child of a manifest), not a standalone transfer candidate.
 * Uses suffix matching and regex heuristics.
 */
fun isSegment(url: String, contentType: String = ""): Boolean {
    val uri = try {
        URI(url)
    } catch (_: Exception) { return false }
    val path = uri.path?.lowercase() ?: ""
    val filename = path.substringAfterLast("/")
    val stem = if ("." in filename) filename.substringBeforeLast(".") else filename

    // Standalone manifest paths are playlists, not segments
    if (path.endsWith(".m3u8") || path.endsWith(".mpd")) return false
    if (GENERIC_MASTER_STEMS.any { path.contains("/$it/") } &&
        !SEGMENT_SUFFIXES.any { path.endsWith(it) } &&
        !SEGMENT_RANGE_RE.containsMatchIn(stem)) {
        return false
    }

    return SEGMENT_SUFFIXES.any { path.endsWith(it) } ||
            SEGMENT_PATH_RE.containsMatchIn(path) ||
            SEGMENT_CODEC_RE.containsMatchIn(path) ||
            SEGMENT_INIT_RE.containsMatchIn(path) ||
            SEGMENT_SEQUENCE_RE.containsMatchIn(stem) ||
            SEGMENT_RANGE_RE.containsMatchIn(stem)
}

/**
 * True when a manifest path is a generic master/rendition-selector name.
 * Preferring the master lets the downloader choose the best available quality instead of a fixed rendition.
 */
fun isMasterManifest(url: String): Boolean {
    val uri = try {
        URI(url)
    } catch (_: Exception) { return false }
    val path = uri.path?.lowercase() ?: ""
    val query = uri.query?.lowercase() ?: ""

    // Child renditions/variants specify explicit rendition/variant parameters
    if (query.contains("rendition=") || query.contains("variant=")) {
        return false
    }

    val filename = path.substringAfterLast("/")
    val stem = if ("." in filename) filename.substringBeforeLast(".") else filename
    return stem in GENERIC_MASTER_STEMS ||
            GENERIC_MASTER_STEMS.any { path.contains("/$it/") } ||
            path.endsWith("/master") || path.endsWith("/playlist")
}

/**
 * Build a stable logical identity without changing the transfer URL.
 *
 * Only well-known ephemeral authentication fields are removed. All other
 * query fields remain because they can distinguish genuinely different media.
 */
fun canonicalMediaIdentity(url: String, kind: CandidateKind? = null): String {
    val chosenKind = kind ?: mediaKind(url)
    return try {
        val parsed = URI(url)
        val host = normalizedHost(parsed.host)
        val port = if (parsed.port > 0) ":${parsed.port}" else ""
        val path = (parsed.path ?: "/").replace(Regex("/{2,}"), "/")

        // Parse query and strip volatile params
        val stableQuery = parseQueryParams(parsed.rawQuery)
            .filter { (name, _) -> name.lowercase() !in VOLATILE_QUERY_NAMES }
            .sortedWith(compareBy({ it.first.lowercase() }, { it.second }))

        val queryString = stableQuery.joinToString("&") { (name, value) ->
            "${URLEncoder.encode(name, "UTF-8")}=${URLEncoder.encode(value, "UTF-8")}"
        }

        val scheme = (parsed.scheme ?: "https").lowercase()
        val normalized = "$scheme://$host$port$path${if (queryString.isNotEmpty()) "?$queryString" else ""}"

        val input = "${chosenKind.value}|$normalized"
        val digest = MessageDigest.getInstance("SHA-256")
        val hash = digest.digest(input.toByteArray(Charsets.UTF_8))
        hash.joinToString("") { "%02x".format(it) }.take(24)
    } catch (_: Exception) {
        // Fallback for malformed URLs
        val input = "${chosenKind.value}|$url"
        val digest = MessageDigest.getInstance("SHA-256")
        val hash = digest.digest(input.toByteArray(Charsets.UTF_8))
        hash.joinToString("") { "%02x".format(it) }.take(24)
    }
}

/**
 * Normalize a hostname (lowercase, strip trailing dots, handle IP addresses).
 */
internal fun normalizedHost(host: String?): String {
    val value = (host ?: "").trim().lowercase().trimEnd('.')
    return if (value.isEmpty()) "" else value
}

/**
 * Parse a raw query string into (name, value) pairs.
 */
private fun parseQueryParams(query: String?): List<Pair<String, String>> {
    if (query.isNullOrEmpty()) return emptyList()
    return query.split("&").mapNotNull { param ->
        val parts = param.split("=", limit = 2)
        if (parts.isEmpty() || parts[0].isEmpty()) null
        else {
            val name = try { URLDecoder.decode(parts[0], "UTF-8") } catch (_: Exception) { parts[0] }
            val value = if (parts.size > 1) {
                try { URLDecoder.decode(parts[1], "UTF-8") } catch (_: Exception) { parts[1] }
            } else ""
            name to value
        }
    }
}
