package com.mvrk.vrka

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.net.URI
import java.net.URLDecoder
import java.util.Locale

internal enum class ResumeStrategy(val code: String) {
    FRESH_START("FRESH_START"),
    INFO_JSON_FAST_PATH("INFO_JSON_FAST_PATH"),
    YTDLP_PART_CONTINUE("YTDLP_PART_CONTINUE"),
    MULTI_CONN_RANGE_OVERLAP("MULTI_CONN_RANGE_OVERLAP"),
    HLS_SEGMENT_RESUME("HLS_SEGMENT_RESUME"),
    BROWSER_SILENT_REACQUIRE("BROWSER_SILENT_REACQUIRE"),
    BROWSER_INTERACTIVE_REACQUIRE("BROWSER_INTERACTIVE_REACQUIRE"),
}

internal enum class ResumeReasonCode(
    val code: String,
    val labelResId: Int,
) {
    INFO_JSON_FAST_PATH("INFO_JSON_FAST_PATH", R.string.resume_reason_info_json),
    INFO_JSON_EXPIRED_REFRESHED("INFO_JSON_EXPIRED_REFRESHED", R.string.resume_reason_info_json_expired),
    YTDLP_PART_RESUMED("YTDLP_PART_RESUMED", R.string.resume_reason_ytdlp_part),
    RANGE_OVERLAP_VERIFIED("RANGE_OVERLAP_VERIFIED", R.string.resume_reason_range_overlap),
    OVERLAP_MISMATCH_RESTART("OVERLAP_MISMATCH_RESTART", R.string.resume_reason_overlap_mismatch),
    LINK_EXPIRED_REFRESHED("LINK_EXPIRED_REFRESHED", R.string.resume_reason_link_refreshed),
    BROWSER_REACQUIRED("BROWSER_REACQUIRED", R.string.resume_reason_browser_reacquired),
    HLS_SEGMENTS_RESUMED("HLS_SEGMENTS_RESUMED", R.string.resume_reason_hls_segments),
    RECOVERABLE_PART_PRESERVED("RECOVERABLE_PART_PRESERVED", R.string.resume_reason_recoverable_preserved),
}

internal data class ResumeEvent(
    val timestamp: Long = System.currentTimeMillis(),
    val jobId: String,
    val backend: String,
    val strategy: String,
    val reasonCode: String,
    val resumeMs: Long = 0L,
    val preservedBytes: Long = 0L,
    val totalBytes: Long = 0L,
)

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
