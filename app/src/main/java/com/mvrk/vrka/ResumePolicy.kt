package com.mvrk.vrka

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.net.URI
import java.net.URLDecoder
import java.util.Locale

internal object ResumeFailureFormatter {
    private val HTTP_FORBIDDEN_PATTERN = Regex("""\b(?:http\s+(?:error\s+)?403|403\s+forbidden)\b""", RegexOption.IGNORE_CASE)
    private val HTTP_RATE_LIMIT_PATTERN = Regex("""\b(?:http\s+(?:error\s+)?429|429\s+too\s+many\s+requests|rate[- ]limited)\b""", RegexOption.IGNORE_CASE)

    fun formatSummary(rawMessage: String, isResumeContext: Boolean): String {
        val trimmed = rawMessage.trim()
        val lower = trimmed.lowercase(Locale.ROOT)
        return when {
            lower.contains("browser credential/custom header") ||
                lower.contains("withheld browser credential") ->
                "Browser credentials could not be scoped"
            lower.contains("cloudflare") ||
                lower.contains("cf-mitigated") ||
                lower.contains("cf_mitigated") ||
                lower.contains("verification challenge") ||
                lower.contains("site verification required") ||
                lower.contains("verification was not completed") ->
                "Site verification required"
            lower.contains("expired") ||
                lower.contains("linkexpiredexception") ||
                (isResumeContext && Regex("""\b(401|403|410)\b""").containsMatchIn(lower)) ->
                "Expired link"
            HTTP_RATE_LIMIT_PATTERN.containsMatchIn(lower) ->
                "Rate limited (HTTP 429)"
            HTTP_FORBIDDEN_PATTERN.containsMatchIn(lower) && !isResumeContext ->
                "Server rejected request (HTTP 403)"
            lower.contains("does not support byte-range") ||
                lower.contains("does not support resuming") ||
                lower.contains("accept-ranges") ||
                lower.contains("http 416") ||
                Regex("""\b416\b""").containsMatchIn(lower) ->
                "Server does not support resuming"
            lower.contains("file changed") ||
                lower.contains("overlap") ||
                lower.contains("etag") ||
                lower.contains("last-modified") ||
                lower.contains("content-range") ||
                (isResumeContext && Regex("""\b412\b""").containsMatchIn(lower)) ->
                "File changed"
            lower.contains("no playable media") ||
                lower.contains("no longer offers") ||
                lower.contains("requested media did not appear") ||
                (isResumeContext && (Regex("""\b404\b""").containsMatchIn(lower) || lower.contains("could not find a media stream"))) ->
                "Page no longer offers the media"
            lower.contains("partial file missing") ||
                lower.contains("part file missing") ||
                (isResumeContext && (lower.contains(".part") || lower.contains("nosuchfile") || lower.contains("filenotfound"))) ->
                "Partial file missing"
            else -> trimmed
        }
    }

    fun localizeSummary(context: Context, storedOrRaw: String): String {
        val localizedContext = LocaleHelper.localizedContext(context)
        val trimmed = storedOrRaw.trim()
        if (trimmed.isBlank()) return ""
        val lower = trimmed.lowercase(Locale.ROOT)
        return when {
            lower == "expired link" ||
                lower.contains("linkexpiredexception") ||
                (lower.contains("expired") && lower.contains("link")) ->
                localizedContext.getString(R.string.diag_reason_expired_link)
            lower == "server rejected request (http 403)" ||
                lower == "endpoint probe returned http 403" ||
                (HTTP_FORBIDDEN_PATTERN.containsMatchIn(lower) && !lower.contains("browser credential")) ->
                localizedContext.getString(R.string.diag_reason_http_forbidden)
            lower == "rate limited (http 429)" || HTTP_RATE_LIMIT_PATTERN.containsMatchIn(lower) ->
                localizedContext.getString(R.string.diag_reason_rate_limited)
            lower == "site verification required" ||
                lower.contains("cloudflare") ||
                lower.contains("cf-mitigated") ||
                lower.contains("cf_mitigated") ||
                lower.contains("verification was not completed") ->
                localizedContext.getString(R.string.diag_reason_verification_required)
            lower == "browser credentials could not be scoped" ||
                lower.contains("browser credential/custom header") ->
                localizedContext.getString(R.string.diag_reason_withheld_headers)
            lower == "server does not support resuming" ||
                lower.contains("does not support byte-range") ||
                lower.contains("does not support resuming") ->
                localizedContext.getString(R.string.diag_reason_no_range_support)
            lower == "file changed" ->
                localizedContext.getString(R.string.diag_reason_file_changed)
            lower == "page no longer offers the media" ||
                lower.contains("no longer offers") ->
                localizedContext.getString(R.string.diag_reason_no_playable_media)
            lower == "partial file missing" ||
                lower.contains("partial file missing") ->
                localizedContext.getString(R.string.diag_reason_partial_file_missing)
            else -> trimmed
        }
    }
}

/**
 * Parses URL expiration query parameters (`expire`, `exp`, `expires`) and HTTP link expiry codes
 * so VRKA refreshes expired links once without discarding partial files.
 */
internal object UrlExpirationPolicy {
    private val EXPIRY_PARAM_NAMES = setOf("expire", "exp", "expires")
    private val EXPIRED_STATUS_CODES = setOf(401, 403, 404, 410, 412)
    private val HTTP_ERROR_PATTERN = Regex("""\bHTTP\s+(?:Error\s+)?(401|403|404|410|412)\b""", RegexOption.IGNORE_CASE)
    private const val MILLIS_THRESHOLD = 10_000_000_000L

    fun extractExpiryEpochSeconds(rawUrl: String): Long? {
        if (rawUrl.isBlank()) return null
        return runCatching {
            val query = URI(rawUrl.trim()).rawQuery ?: return null
            for (pair in query.split('&')) {
                val sep = pair.indexOf('=')
                if (sep <= 0) continue
                val key = URLDecoder.decode(pair.substring(0, sep), "UTF-8")
                    .lowercase(Locale.ROOT)
                if (key !in EXPIRY_PARAM_NAMES) continue
                val rawVal = URLDecoder.decode(pair.substring(sep + 1), "UTF-8").trim()
                val numeric = rawVal.toLongOrNull() ?: continue
                return if (numeric > MILLIS_THRESHOLD) numeric / 1000L else numeric
            }
            null
        }.getOrNull()
    }

    fun isExpiredOrNearExpiry(
        rawUrl: String,
        nowEpochSeconds: Long = System.currentTimeMillis() / 1000L,
        bufferSeconds: Long = 30L,
    ): Boolean {
        val exp = extractExpiryEpochSeconds(rawUrl) ?: return false
        return (exp - nowEpochSeconds) <= bufferSeconds
    }

    fun isExpiredStatusCode(statusCode: Int?): Boolean =
        statusCode != null && statusCode in EXPIRED_STATUS_CODES

    fun isHttpLinkExpiredError(message: String): Boolean {
        if (message.isBlank()) return false
        val code = HTTP_ERROR_PATTERN.find(message)?.groupValues?.getOrNull(1)?.toIntOrNull()
        if (isExpiredStatusCode(code)) return true
        return message.contains("LinkExpired", ignoreCase = true) ||
            message.contains("expired", ignoreCase = true) && message.contains("403")
    }
}

/**
 * Resolves a persistent, size-capped extractor cache directory so yt-dlp does not lose
 * player/extractor caches to volatile Android `cacheDir` eviction.
 */
internal object CacheDirectoryPolicy {
    const val MAX_CACHE_BYTES: Long = 32L * 1024L * 1024L
    private const val PRUNE_TARGET_BYTES: Long = 24L * 1024L * 1024L

    fun resolvePersistentYtDlpCacheDir(context: Context): File {
        val base = runCatching { context.noBackupFilesDir }.getOrNull() ?: context.filesDir
        return File(base, "ytdlp-cache").apply {
            if (!exists()) mkdirs()
            pruneIfOversized(this)
        }
    }

    fun pruneIfOversized(
        cacheDir: File,
        maxBytes: Long = MAX_CACHE_BYTES,
        targetBytes: Long = PRUNE_TARGET_BYTES,
    ) {
        if (!cacheDir.isDirectory) return
        val files = cacheDir.walkTopDown().filter { it.isFile }.toList()
        var total = files.sumOf { it.length() }
        if (total <= maxBytes) return
        for (file in files.sortedBy { it.lastModified() }) {
            if (total <= targetBytes) break
            val len = file.length()
            if (file.delete()) total -= len
        }
    }
}

/**
 * Validates and locates internal per-job `.info.json` caches written by VRKA inside staging.
 */
internal object YtDlpInfoJsonPolicy {
    const val INFO_JSON_FILENAME = "media.info.json"
    private const val MAX_INFO_AGE_MS = 6L * 60L * 60L * 1000L
    private const val MAX_INFO_BYTES = 2 * 1024 * 1024L

    fun infoJsonFile(stagingDir: File): File =
        PathGuards.requireInside(stagingDir, File(stagingDir, INFO_JSON_FILENAME))

    fun hasUsableInfoJson(
        job: DownloadJob,
        stagingDir: File,
        nowMillis: Long = System.currentTimeMillis(),
    ): Boolean {
        val req = job.request
        if (req.resolvedMediaUrl != null || req.isPlaylist || !req.commandTemplateId.isNullOrBlank()) {
            return false
        }
        val file = infoJsonFile(stagingDir)
        if (!file.isFile || file.length() <= 2L || file.length() > MAX_INFO_BYTES) return false
        if (nowMillis - file.lastModified() > MAX_INFO_AGE_MS) return false

        val nowEpochSeconds = nowMillis / 1000L
        return runCatching {
            val json = JSONObject(file.readText(Charsets.UTF_8))
            val directUrl = json.optString("url")
            if (directUrl.isNotBlank() && UrlExpirationPolicy.isExpiredOrNearExpiry(directUrl, nowEpochSeconds)) {
                return@runCatching false
            }
            val requested = json.optJSONArray("requested_formats")
            if (requested != null) {
                for (i in 0 until requested.length()) {
                    val fmtUrl = requested.optJSONObject(i)?.optString("url").orEmpty()
                    if (fmtUrl.isNotBlank() && UrlExpirationPolicy.isExpiredOrNearExpiry(fmtUrl, nowEpochSeconds)) {
                        return@runCatching false
                    }
                }
            }
            true
        }.getOrDefault(false)
    }

    fun deleteInfoJson(stagingDir: File) {
        runCatching {
            val file = infoJsonFile(stagingDir)
            if (file.exists()) file.delete()
        }
    }
}
