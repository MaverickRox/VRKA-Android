package com.mvrk.vrka.engine

import android.content.Context
import com.mvrk.vrka.AudioFormat
import com.mvrk.vrka.HeaderValidation
import com.mvrk.vrka.MediaMode
import com.mvrk.vrka.PathGuards
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.URI
import java.security.MessageDigest
import java.util.Locale

internal sealed class HlsResumeResult {
    data class Completed(
        val outputFile: File,
        val totalBytes: Long,
        val totalSegments: Int,
        val skippedCompletedSegments: Int,
    ) : HlsResumeResult()

    data class FallbackToYtDlp(val reason: String) : HlsResumeResult()

    data class LinkExpired(val statusCode: Int, val reason: String) : HlsResumeResult()

    data class Failed(val error: Throwable, val detail: String) : HlsResumeResult()

    data object Paused : HlsResumeResult()

    data object Cancelled : HlsResumeResult()
}

internal data class HlsResumeProgress(
    val completedSegments: Int,
    val totalSegments: Int,
    val downloadedBytes: Long,
    val speedBytesPerSec: Long,
    val etaSeconds: Long?,
)

/**
 * Resumable direct HLS media-playlist downloader with persistent completed-segment tracking
 * (`hls_checkpoint.json`), `<= 2s` checkpoint saves, origin-scoped credentials, and instant
 * 401/403/404/410 expiration signaling so Tier 2 can refresh manifests without re-fetching
 * previously verified segments.
 */
internal class HlsDashResumableDownloader(
    private val context: Context? = null,
    private val client: OkHttpClient = MultiConnectionHttpDownloader.defaultClient(),
    private val clock: () -> Long = System::currentTimeMillis,
) {
    suspend fun downloadMediaPlaylist(
        manifestUrl: String,
        headers: Map<String, String>,
        stagingDirectory: File,
        mode: MediaMode,
        audioFormat: AudioFormat,
        handle: MultiConnectionCancellationHandle,
        onProgress: (HlsResumeProgress) -> Unit,
    ): HlsResumeResult = withContext(Dispatchers.IO) {
        if (handle.stopReason == TransferStopReason.PAUSED) return@withContext HlsResumeResult.Paused
        if (handle.stopReason == TransferStopReason.CANCELLED) return@withContext HlsResumeResult.Cancelled

        val sanitizedHeaders = HeaderValidation.sanitizeHeaders(headers, stripTransportControlledHeaders = true)
        val manifestFetch = fetchTextOrError(manifestUrl, sanitizedHeaders, handle)
        when (manifestFetch) {
            is FetchOutcome.Stopped -> {
                return@withContext if (manifestFetch.paused) HlsResumeResult.Paused else HlsResumeResult.Cancelled
            }
            is FetchOutcome.Expired -> {
                return@withContext HlsResumeResult.LinkExpired(manifestFetch.code, manifestFetch.reason)
            }
            is FetchOutcome.Unsupported -> {
                return@withContext HlsResumeResult.FallbackToYtDlp(manifestFetch.reason)
            }
            is FetchOutcome.Failure -> {
                return@withContext HlsResumeResult.Failed(manifestFetch.error, manifestFetch.reason)
            }
            is FetchOutcome.Success -> Unit
        }

        val parsed = parseMediaPlaylist(manifestFetch.finalUrl, manifestFetch.body)
            ?: return@withContext HlsResumeResult.FallbackToYtDlp(
                "Manifest is a master playlist, encrypted stream, or unsupported structure",
            )
        if (parsed.segmentUrls.isEmpty()) {
            return@withContext HlsResumeResult.FallbackToYtDlp("No media segments found in playlist")
        }

        val checkpointFile = PathGuards.requireInside(stagingDirectory, File(stagingDirectory, CHECKPOINT_FILE))
        val checkpoint = loadCheckpoint(checkpointFile)
        val sameStream = checkpoint == null ||
            (checkpoint.totalSegments == parsed.segmentUrls.size &&
                checkpoint.durationSignature == parsed.durationSignature)
        val completedIndices = if (sameStream && checkpoint != null) {
            checkpoint.completedIndices.toMutableSet()
        } else {
            mutableSetOf()
        }

        val segmentFiles = parsed.segmentUrls.indices.map { idx ->
            PathGuards.requireInside(stagingDirectory, File(stagingDirectory, "hls-seg-$idx.ts"))
        }

        var skippedSegments = 0
        var downloadedBytes = 0L
        parsed.segmentUrls.indices.forEach { idx ->
            val f = segmentFiles[idx]
            if (idx in completedIndices && f.isFile && f.length() > 0L) {
                skippedSegments++
                downloadedBytes += f.length()
            } else {
                completedIndices.remove(idx)
            }
        }

        var lastCheckpointFlushAt = clock()
        val startedAtMs = lastCheckpointFlushAt
        val sessionInitialBytes = downloadedBytes

        fun saveCheckpointNow() {
            saveCheckpoint(
                checkpointFile,
                HlsCheckpoint(
                    totalSegments = parsed.segmentUrls.size,
                    durationSignature = parsed.durationSignature,
                    completedIndices = completedIndices.toSet(),
                ),
            )
            lastCheckpointFlushAt = clock()
        }

        fun emitProgress() {
            val now = clock()
            val elapsedMs = (now - startedAtMs).coerceAtLeast(1L)
            val sessionBytes = (downloadedBytes - sessionInitialBytes).coerceAtLeast(0L)
            val speed = (sessionBytes * 1000L) / elapsedMs
            val doneCount = completedIndices.size
            val totalCount = parsed.segmentUrls.size
            val eta = if (doneCount > 0 && totalCount > doneCount && speed > 0L) {
                val avgSegBytes = downloadedBytes / doneCount
                val remBytes = (totalCount - doneCount) * avgSegBytes
                remBytes / speed
            } else {
                null
            }
            onProgress(HlsResumeProgress(doneCount, totalCount, downloadedBytes, speed, eta))
        }

        if (skippedSegments > 0) emitProgress()

        val initialOrigin = HeaderValidation.originOf(manifestUrl)
        for ((idx, segUrl) in parsed.segmentUrls.withIndex()) {
            if (handle.stopReason == TransferStopReason.PAUSED) {
                saveCheckpointNow()
                return@withContext HlsResumeResult.Paused
            }
            if (handle.stopReason == TransferStopReason.CANCELLED) {
                return@withContext HlsResumeResult.Cancelled
            }
            if (idx in completedIndices) continue

            val segFile = segmentFiles[idx]
            val tmpFile = PathGuards.requireInside(stagingDirectory, File(stagingDirectory, "hls-seg-$idx.ts.part"))
            val segHeaders = if (HeaderValidation.originOf(segUrl) == initialOrigin) {
                sanitizedHeaders
            } else {
                sanitizedHeaders.filterKeys { name -> !HeaderValidation.isSensitiveHeader(name) }
            }
            val request = Request.Builder().url(segUrl).apply {
                segHeaders.forEach { (k, v) -> header(k, v) }
            }.build()
            val call = client.newCall(request)
            handle.registerCall(call)
            try {
                call.execute().use { resp ->
                    if (handle.stopReason == TransferStopReason.PAUSED) {
                        saveCheckpointNow()
                        return@withContext HlsResumeResult.Paused
                    }
                    if (handle.stopReason == TransferStopReason.CANCELLED) {
                        return@withContext HlsResumeResult.Cancelled
                    }
                    if (resp.code in setOf(401, 403, 404, 410)) {
                        saveCheckpointNow()
                        return@withContext HlsResumeResult.LinkExpired(
                            resp.code,
                            "HLS segment $idx returned HTTP ${resp.code}",
                        )
                    }
                    if (!resp.isSuccessful) {
                        throw IOException("HLS segment $idx failed with HTTP ${resp.code}")
                    }
                    val bytes = resp.body.bytes()
                    tmpFile.writeBytes(bytes)
                    if (!tmpFile.renameTo(segFile)) {
                        segFile.writeBytes(bytes)
                        tmpFile.delete()
                    }
                    downloadedBytes += segFile.length()
                    completedIndices += idx
                    emitProgress()
                    val now = clock()
                    if (now - lastCheckpointFlushAt >= CHECKPOINT_INTERVAL_MS ||
                        completedIndices.size == parsed.segmentUrls.size
                    ) {
                        saveCheckpointNow()
                    }
                }
            } catch (t: Throwable) {
                if (handle.stopReason == TransferStopReason.PAUSED) {
                    saveCheckpointNow()
                    return@withContext HlsResumeResult.Paused
                }
                if (handle.stopReason == TransferStopReason.CANCELLED) {
                    return@withContext HlsResumeResult.Cancelled
                }
                saveCheckpointNow()
                return@withContext HlsResumeResult.Failed(t, t.message ?: "HLS segment download failed")
            } finally {
                handle.unregisterCall(call)
            }
        }

        val combinedTs = PathGuards.requireInside(stagingDirectory, File(stagingDirectory, "media.ts"))
        combinedTs.outputStream().use { out ->
            segmentFiles.forEach { seg ->
                seg.inputStream().use { input -> input.copyTo(out) }
            }
        }

        val finalOutput = if (context != null && mode == MediaMode.VIDEO) {
            val mp4 = PathGuards.requireInside(stagingDirectory, File(stagingDirectory, "media.mp4"))
            val cmd = MediaAssembly.buildRemuxCommand(context, combinedTs, mp4)
            val remuxed = MediaAssembly.executeFfmpeg(cmd, context)
            if (remuxed && mp4.isFile && mp4.length() > 0L) {
                combinedTs.delete()
                mp4
            } else {
                combinedTs
            }
        } else {
            combinedTs
        }

        segmentFiles.forEach { runCatching { it.delete() } }
        runCatching { checkpointFile.delete() }

        HlsResumeResult.Completed(
            outputFile = finalOutput,
            totalBytes = finalOutput.length(),
            totalSegments = parsed.segmentUrls.size,
            skippedCompletedSegments = skippedSegments,
        )
    }

    private sealed class FetchOutcome {
        data class Success(val finalUrl: String, val body: String) : FetchOutcome()
        data class Expired(val code: Int, val reason: String) : FetchOutcome()
        data class Unsupported(val reason: String) : FetchOutcome()
        data class Stopped(val paused: Boolean) : FetchOutcome()
        data class Failure(val error: Throwable, val reason: String) : FetchOutcome()
    }

    private fun fetchTextOrError(
        url: String,
        headers: Map<String, String>,
        handle: MultiConnectionCancellationHandle,
    ): FetchOutcome {
        val request = Request.Builder().url(url).apply {
            HeaderValidation.sanitizeHeaders(headers, stripTransportControlledHeaders = true)
                .forEach { (k, v) -> header(k, v) }
        }.build()
        val call = client.newCall(request)
        handle.registerCall(call)
        return try {
            call.execute().use { resp ->
                if (handle.stopReason == TransferStopReason.PAUSED) return FetchOutcome.Stopped(paused = true)
                if (handle.stopReason == TransferStopReason.CANCELLED) return FetchOutcome.Stopped(paused = false)
                if (resp.code in setOf(401, 403, 404, 410)) {
                    return FetchOutcome.Expired(resp.code, "HLS manifest returned HTTP ${resp.code}")
                }
                if (!resp.isSuccessful) {
                    return FetchOutcome.Unsupported("HLS manifest returned HTTP ${resp.code}")
                }
                FetchOutcome.Success(resp.request.url.toString(), resp.body.string())
            }
        } catch (t: Throwable) {
            if (handle.stopReason == TransferStopReason.PAUSED) return FetchOutcome.Stopped(paused = true)
            if (handle.stopReason == TransferStopReason.CANCELLED) return FetchOutcome.Stopped(paused = false)
            FetchOutcome.Failure(t, t.message ?: "Manifest request failed")
        } finally {
            handle.unregisterCall(call)
        }
    }

    internal data class ParsedMediaPlaylist(
        val segmentUrls: List<String>,
        val durationSignature: String,
    )

    internal fun parseMediaPlaylist(baseUrl: String, body: String): ParsedMediaPlaylist? {
        val lines = body.lines().map { it.trim() }.filter { it.isNotEmpty() }
        if (lines.none { it.startsWith("#EXTM3U") }) return null
        if (lines.any { it.startsWith("#EXT-X-STREAM-INF") || it.startsWith("#EXT-X-KEY") }) {
            // Master playlist or encrypted HLS: defer cleanly to yt-dlp before downloading bytes.
            return null
        }
        val baseUri = runCatching { URI(baseUrl) }.getOrNull() ?: return null
        val urls = mutableListOf<String>()
        val durations = mutableListOf<String>()
        for (line in lines) {
            if (line.startsWith("#EXTINF:")) {
                durations += line.removePrefix("#EXTINF:").substringBefore(',').trim()
                continue
            }
            if (line.startsWith("#")) continue
            val resolved = runCatching { baseUri.resolve(line).toString() }.getOrNull() ?: return null
            urls += resolved
        }
        val sigHash = MessageDigest.getInstance("SHA-256")
            .digest(durations.joinToString(",").toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(Locale.ROOT, it) }
        return ParsedMediaPlaylist(segmentUrls = urls, durationSignature = sigHash)
    }

    private data class HlsCheckpoint(
        val totalSegments: Int,
        val durationSignature: String,
        val completedIndices: Set<Int>,
    )

    private fun loadCheckpoint(file: File): HlsCheckpoint? {
        if (!file.isFile) return null
        return runCatching {
            val obj = JSONObject(file.readText(Charsets.UTF_8))
            val arr = obj.optJSONArray("completed") ?: JSONArray()
            val set = mutableSetOf<Int>()
            for (i in 0 until arr.length()) set += arr.getInt(i)
            HlsCheckpoint(
                totalSegments = obj.getInt("totalSegments"),
                durationSignature = obj.optString("durationSignature"),
                completedIndices = set,
            )
        }.getOrNull()
    }

    private fun saveCheckpoint(file: File, checkpoint: HlsCheckpoint) {
        runCatching {
            val obj = JSONObject().apply {
                put("totalSegments", checkpoint.totalSegments)
                put("durationSignature", checkpoint.durationSignature)
                put("completed", JSONArray(checkpoint.completedIndices.sorted()))
            }
            file.writeText(obj.toString(), Charsets.UTF_8)
        }
    }

    companion object {
        private const val CHECKPOINT_FILE = "hls_checkpoint.json"
        private const val CHECKPOINT_INTERVAL_MS = 2_000L
    }
}
