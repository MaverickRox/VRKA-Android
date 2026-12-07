package com.mvrk.vrka.engine

import android.content.Context
import com.mvrk.vrka.AudioFormat
import com.mvrk.vrka.DiagnosticStore
import com.mvrk.vrka.HeaderValidation
import com.mvrk.vrka.MediaMode
import com.mvrk.vrka.NetworkTargetPolicy
import com.mvrk.vrka.PathGuards
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.net.URI
import java.security.MessageDigest
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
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
 * (`hls_checkpoint.json`), `<= 2s` checkpoint saves, origin-scoped redirect credentials,
 * `#EXT-X-MAP` / `#EXT-X-BYTERANGE` support, challenge/HTML rejection, and instant
 * `401/403/404/410` expiration signaling.
 */
internal class HlsDashResumableDownloader(
    private val context: Context? = null,
    client: OkHttpClient = MultiConnectionHttpDownloader.defaultClient(),
    private val clock: () -> Long = System::currentTimeMillis,
    private val sleeper: suspend (Long) -> Unit = { ms -> kotlinx.coroutines.delay(ms) },
    private val allowLoopbackForTest: Boolean = false,
    private val allowedPrivateHosts: Set<String> = emptySet(),
    private val dnsResolver: (String) -> List<InetAddress> = { InetAddress.getAllByName(it).toList() },
) {
    private val effectiveClient: OkHttpClient = client.newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .apply {
            if (client.dns !is NetworkTargetPolicy.PinningDns) {
                dns(
                    NetworkTargetPolicy.PinningDns(
                        resolver = dnsResolver,
                        allowLoopback = allowLoopbackForTest,
                        allowedPrivateHosts = allowedPrivateHosts,
                    )
                )
            }
        }
        .build()

    internal data class HlsByteRange(
        val start: Long,
        val end: Long,
    ) {
        val length: Long get() = end - start + 1L
        val cacheKey: String get() = "$start-$end"
    }

    internal data class HlsInitMapSpec(
        val url: String,
        val byteRange: HlsByteRange? = null,
    ) {
        val cacheKey: String get() = "$url@${byteRange?.cacheKey ?: "full"}"
    }

    internal data class HlsSegmentSpec(
        val url: String,
        val byteRange: HlsByteRange? = null,
        val initMap: HlsInitMapSpec? = null,
    )

    internal data class ParsedMediaPlaylist(
        val segments: List<HlsSegmentSpec>,
        val durationSignature: String,
    ) {
        val segmentUrls: List<String> get() = segments.map { it.url }
    }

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
        if (parsed.segments.isEmpty()) {
            return@withContext HlsResumeResult.FallbackToYtDlp("No media segments found in playlist")
        }

        val checkpointFile = PathGuards.requireInside(stagingDirectory, File(stagingDirectory, CHECKPOINT_FILE))
        val checkpoint = loadCheckpoint(checkpointFile)
        val sameStream = checkpoint == null ||
            (checkpoint.totalSegments == parsed.segments.size &&
                checkpoint.durationSignature == parsed.durationSignature)
        val completedIndices = if (sameStream && checkpoint != null) {
            checkpoint.completedIndices.toMutableSet()
        } else {
            mutableSetOf()
        }

        val segmentFiles = parsed.segments.indices.map { idx ->
            PathGuards.requireInside(stagingDirectory, File(stagingDirectory, "hls-seg-$idx.ts"))
        }

        var skippedSegments = 0
        var downloadedBytes = 0L
        parsed.segments.indices.forEach { idx ->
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
                    totalSegments = parsed.segments.size,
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
            val totalCount = parsed.segments.size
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

        val initialOrigin = HeaderValidation.originOf(manifestFetch.finalUrl)
        val initMapFiles = linkedMapOf<String, File>()

        // Fetch any required unique #EXT-X-MAP initialization sections (ignoring already-completed segments' maps if not needed)
        val uniqueMaps = parsed.segments
            .mapIndexedNotNull { idx, spec -> if (idx !in completedIndices) spec.initMap else null }
            .distinctBy { it.cacheKey }
        for ((mapIdx, initMap) in uniqueMaps.withIndex()) {
            val mapFile = PathGuards.requireInside(stagingDirectory, File(stagingDirectory, "hls-init-$mapIdx.bin"))
            if (mapFile.isFile && mapFile.length() > 0L) {
                initMapFiles[initMap.cacheKey] = mapFile
                continue
            }
            val mapOutcome = downloadBinaryWithRetry(
                url = initMap.url,
                initialHeaders = sanitizedHeaders,
                manifestOrigin = initialOrigin,
                byteRange = initMap.byteRange,
                handle = handle,
            )
            when (mapOutcome) {
                is BinaryOutcome.Success -> {
                    mapFile.writeBytes(mapOutcome.bytes)
                    initMapFiles[initMap.cacheKey] = mapFile
                }
                is BinaryOutcome.Stopped -> {
                    saveCheckpointNow()
                    return@withContext if (mapOutcome.paused) HlsResumeResult.Paused else HlsResumeResult.Cancelled
                }
                is BinaryOutcome.Expired -> {
                    saveCheckpointNow()
                    return@withContext HlsResumeResult.LinkExpired(mapOutcome.code, mapOutcome.reason)
                }
                is BinaryOutcome.Unsupported -> {
                    return@withContext HlsResumeResult.FallbackToYtDlp(mapOutcome.reason)
                }
                is BinaryOutcome.Failure -> {
                    return@withContext HlsResumeResult.Failed(mapOutcome.error, mapOutcome.reason)
                }
            }
        }
        // Also populate map references for already-completed segments during resume assembly
        val allMaps = parsed.segments.mapNotNull { it.initMap }.distinctBy { it.cacheKey }
        for ((mapIdx, initMap) in allMaps.withIndex()) {
            if (initMap.cacheKey in initMapFiles) continue
            val mapFile = PathGuards.requireInside(stagingDirectory, File(stagingDirectory, "hls-init-$mapIdx.bin"))
            if (mapFile.isFile && mapFile.length() > 0L) {
                initMapFiles[initMap.cacheKey] = mapFile
            } else {
                val mapOutcome = downloadBinaryWithRetry(
                    url = initMap.url,
                    initialHeaders = sanitizedHeaders,
                    manifestOrigin = initialOrigin,
                    byteRange = initMap.byteRange,
                    handle = handle,
                )
                if (mapOutcome is BinaryOutcome.Success) {
                    mapFile.writeBytes(mapOutcome.bytes)
                    initMapFiles[initMap.cacheKey] = mapFile
                }
            }
        }

        for ((idx, spec) in parsed.segments.withIndex()) {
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
            val segOutcome = downloadBinaryWithRetry(
                url = spec.url,
                initialHeaders = sanitizedHeaders,
                manifestOrigin = initialOrigin,
                byteRange = spec.byteRange,
                handle = handle,
            )
            when (segOutcome) {
                is BinaryOutcome.Stopped -> {
                    runCatching { tmpFile.delete() }
                    saveCheckpointNow()
                    return@withContext if (segOutcome.paused) HlsResumeResult.Paused else HlsResumeResult.Cancelled
                }
                is BinaryOutcome.Expired -> {
                    runCatching { tmpFile.delete() }
                    saveCheckpointNow()
                    return@withContext HlsResumeResult.LinkExpired(segOutcome.code, segOutcome.reason)
                }
                is BinaryOutcome.Unsupported -> {
                    runCatching { tmpFile.delete() }
                    return@withContext HlsResumeResult.FallbackToYtDlp(segOutcome.reason)
                }
                is BinaryOutcome.Failure -> {
                    runCatching { tmpFile.delete() }
                    saveCheckpointNow()
                    return@withContext HlsResumeResult.Failed(segOutcome.error, segOutcome.reason)
                }
                is BinaryOutcome.Success -> {
                    tmpFile.writeBytes(segOutcome.bytes)
                    if (!tmpFile.renameTo(segFile)) {
                        segFile.writeBytes(segOutcome.bytes)
                        tmpFile.delete()
                    }
                    downloadedBytes += segFile.length()
                    completedIndices += idx
                    emitProgress()
                    val now = clock()
                    if (now - lastCheckpointFlushAt >= CHECKPOINT_INTERVAL_MS ||
                        completedIndices.size == parsed.segments.size
                    ) {
                        saveCheckpointNow()
                    }
                }
            }
        }

        val combinedTs = PathGuards.requireInside(stagingDirectory, File(stagingDirectory, "media.ts"))
        combinedTs.outputStream().use { out ->
            var lastWrittenMapKey: String? = null
            parsed.segments.forEachIndexed { idx, spec ->
                val mapKey = spec.initMap?.cacheKey
                if (mapKey != null && mapKey != lastWrittenMapKey) {
                    val mapFile = initMapFiles[mapKey]
                    if (mapFile != null && mapFile.isFile) {
                        mapFile.inputStream().use { input -> input.copyTo(out) }
                        lastWrittenMapKey = mapKey
                    }
                }
                segmentFiles[idx].inputStream().use { input -> input.copyTo(out) }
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
        initMapFiles.values.forEach { runCatching { it.delete() } }
        runCatching { checkpointFile.delete() }

        HlsResumeResult.Completed(
            outputFile = finalOutput,
            totalBytes = finalOutput.length(),
            totalSegments = parsed.segments.size,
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

    private sealed class BinaryOutcome {
        data class Success(val bytes: ByteArray) : BinaryOutcome()
        data class Expired(val code: Int, val reason: String) : BinaryOutcome()
        data class Unsupported(val reason: String) : BinaryOutcome()
        data class Stopped(val paused: Boolean) : BinaryOutcome()
        data class Failure(val error: Throwable, val reason: String) : BinaryOutcome()
    }

    private suspend fun executeOriginScopedRedirectHop(
        initialUrl: String,
        initialHeaders: Map<String, String>,
        extraHeaders: Map<String, String>,
        handle: MultiConnectionCancellationHandle,
    ): Pair<Response, String>? {
        for (attempt in 0..MAX_TRANSIENT_RETRIES) {
            if (handle.isStopped) return null
            var currentUrl = initialUrl
            var activeHeaders = HeaderValidation.stripCredentialsForCleartext(initialHeaders, initialUrl)
            var credentialsAllowed = true
            var outcomeResponse: Pair<Response, String>? = null
            var retryDelayMs: Long? = null

            try {
                for (redirectCount in 0..MAX_REDIRECTS) {
                    if (handle.isStopped) return null
                    NetworkTargetPolicy.validateAndResolve(
                        rawUrl = currentUrl,
                        resolver = dnsResolver,
                        allowLoopback = allowLoopbackForTest,
                        allowedPrivateHosts = allowedPrivateHosts,
                    )
                    val reqHeaders = HeaderValidation.stripCredentialsForCleartext(activeHeaders, currentUrl)
                    val request = Request.Builder().url(currentUrl).apply {
                        reqHeaders.forEach { (k, v) -> header(k, v) }
                        HeaderValidation.stripCredentialsForCleartext(
                            extraHeaders,
                            currentUrl,
                            stripTransportControlledHeaders = false,
                        ).forEach { (k, v) -> header(k, v) }
                    }.build()
                    val call = effectiveClient.newCall(request)
                    handle.registerCall(call)
                    val resp = try {
                        call.execute()
                    } finally {
                        handle.unregisterCall(call)
                    }
                    if (resp.code in REDIRECT_STATUS_CODES) {
                        val location = resp.header("Location")
                        resp.close()
                        if (location.isNullOrBlank()) {
                            throw IOException("HLS HTTP ${resp.code} redirect missing Location")
                        }
                        if (redirectCount == MAX_REDIRECTS) {
                            throw IOException("Exceeded HLS redirect depth ($MAX_REDIRECTS)")
                        }
                        val nextUrl = HeaderValidation.resolveRedirectUrl(currentUrl, location)
                            ?: throw SecurityException("Rejected invalid HLS redirect target")
                        NetworkTargetPolicy.validateAndResolve(
                            rawUrl = nextUrl,
                            resolver = dnsResolver,
                            allowLoopback = allowLoopbackForTest,
                            allowedPrivateHosts = allowedPrivateHosts,
                        )
                        val (nextHeaders, nextCredsAllowed) = HeaderValidation.scopeHeadersForHop(
                            headers = activeHeaders,
                            fromUrl = currentUrl,
                            toUrl = nextUrl,
                            credentialsStillAllowed = credentialsAllowed,
                        )
                        activeHeaders = HeaderValidation.stripCredentialsForCleartext(nextHeaders, nextUrl)
                        credentialsAllowed = nextCredsAllowed
                        currentUrl = nextUrl
                        continue
                    }

                    if ((resp.code == 429 || resp.code in setOf(500, 502, 503, 504)) && attempt < MAX_TRANSIENT_RETRIES) {
                        val retryAfter = resp.header("Retry-After")
                        resp.close()
                        retryDelayMs = if (resp.code == 429 || retryAfter != null) {
                            parseRetryAfterMs(retryAfter, clock())
                        } else {
                            TRANSIENT_RETRY_BASE_MS shl attempt
                        }
                        break
                    }
                    outcomeResponse = resp to currentUrl
                    break
                }
            } catch (e: IOException) {
                if (handle.isStopped || attempt >= MAX_TRANSIENT_RETRIES) {
                    throw e
                }
                sleeper(TRANSIENT_RETRY_BASE_MS shl attempt)
                continue
            }

            if (outcomeResponse != null) return outcomeResponse
            if (retryDelayMs != null) {
                sleeper(retryDelayMs)
                continue
            }
            throw IOException("Exceeded HLS redirect depth ($MAX_REDIRECTS)")
        }
        return null
    }

    private suspend fun fetchTextOrError(
        url: String,
        headers: Map<String, String>,
        handle: MultiConnectionCancellationHandle,
    ): FetchOutcome {
        return try {
            val (resp, finalUrl) = executeOriginScopedRedirectHop(url, headers, emptyMap(), handle)
                ?: return FetchOutcome.Stopped(paused = handle.stopReason == TransferStopReason.PAUSED)
            resp.use { r ->
                if (handle.stopReason == TransferStopReason.PAUSED) return FetchOutcome.Stopped(paused = true)
                if (handle.stopReason == TransferStopReason.CANCELLED) return FetchOutcome.Stopped(paused = false)
                if (isChallengeOrHtmlResponse(r)) {
                    return FetchOutcome.Unsupported("HLS manifest returned challenge/HTML payload (HTTP ${r.code})")
                }
                if (r.code in setOf(401, 403, 404, 410)) {
                    return FetchOutcome.Expired(r.code, "HLS manifest returned HTTP ${r.code}")
                }
                if (!r.isSuccessful) {
                    return FetchOutcome.Unsupported("HLS manifest returned HTTP ${r.code}")
                }
                val body = r.body.string()
                if (looksLikeHtmlDocument(body)) {
                    return FetchOutcome.Unsupported("HLS manifest response body was HTML rather than #EXTM3U")
                }
                FetchOutcome.Success(finalUrl, body)
            }
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            if (handle.stopReason == TransferStopReason.PAUSED) return FetchOutcome.Stopped(paused = true)
            if (handle.stopReason == TransferStopReason.CANCELLED) return FetchOutcome.Stopped(paused = false)
            FetchOutcome.Failure(t, t.message ?: "Manifest request failed")
        }
    }

    private suspend fun downloadBinaryWithRetry(
        url: String,
        initialHeaders: Map<String, String>,
        manifestOrigin: String?,
        byteRange: HlsByteRange?,
        handle: MultiConnectionCancellationHandle,
    ): BinaryOutcome {
        val scopedInitialHeaders = if (manifestOrigin != null && HeaderValidation.originOf(url) == manifestOrigin) {
            initialHeaders
        } else {
            initialHeaders.filterKeys { name -> !HeaderValidation.isSensitiveHeader(name) }
        }
        val extra = if (byteRange != null) {
            mapOf("Range" to "bytes=${byteRange.start}-${byteRange.end}", "Accept-Encoding" to "identity")
        } else {
            emptyMap()
        }
        return try {
            val (resp, _) = executeOriginScopedRedirectHop(url, scopedInitialHeaders, extra, handle)
                ?: return BinaryOutcome.Stopped(paused = handle.stopReason == TransferStopReason.PAUSED)
            resp.use { r ->
                if (handle.stopReason == TransferStopReason.PAUSED) return BinaryOutcome.Stopped(paused = true)
                if (handle.stopReason == TransferStopReason.CANCELLED) return BinaryOutcome.Stopped(paused = false)
                if (isChallengeOrHtmlResponse(r)) {
                    return BinaryOutcome.Unsupported("HLS segment/map returned challenge/HTML payload (HTTP ${r.code})")
                }
                if (r.code in setOf(401, 403, 404, 410)) {
                    return BinaryOutcome.Expired(r.code, "HLS resource ${DiagnosticStore.sanitizeUrl(url)} returned HTTP ${r.code}")
                }
                if (byteRange != null && r.code == 206) {
                    val cr = MultiConnectionHttpDownloader.parseContentRange(r.header("Content-Range").orEmpty())
                    if (cr == null || cr.start != byteRange.start || cr.end != byteRange.end) {
                        return BinaryOutcome.Unsupported("HLS BYTERANGE Content-Range mismatch")
                    }
                } else if (byteRange != null && r.code == 200) {
                    return BinaryOutcome.Unsupported("Server ignored BYTERANGE request and returned HTTP 200")
                } else if (!r.isSuccessful) {
                    throw IOException("HLS segment failed with HTTP ${r.code}")
                }
                val bytes = r.body.bytes()
                if (byteRange != null && bytes.size.toLong() != byteRange.length) {
                    return BinaryOutcome.Unsupported("HLS BYTERANGE length mismatch (${bytes.size} != ${byteRange.length})")
                }
                BinaryOutcome.Success(bytes)
            }
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            if (handle.stopReason == TransferStopReason.PAUSED) return BinaryOutcome.Stopped(paused = true)
            if (handle.stopReason == TransferStopReason.CANCELLED) return BinaryOutcome.Stopped(paused = false)
            BinaryOutcome.Failure(t, t.message ?: "HLS segment download failed")
        }
    }

    private fun isChallengeOrHtmlResponse(response: Response): Boolean {
        val cfMitigated = response.header("cf-mitigated")?.lowercase(Locale.ROOT).orEmpty()
        if ("challenge" in cfMitigated) return true
        val mime = response.header("Content-Type")?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT).orEmpty()
        return mime == "text/html" || mime == "application/xhtml+xml"
    }

    private fun looksLikeHtmlDocument(body: String): Boolean {
        val head = body.trimStart().take(64).lowercase(Locale.ROOT)
        return head.startsWith("<!doctype html") || head.startsWith("<html")
    }

    internal fun parseMediaPlaylist(baseUrl: String, body: String): ParsedMediaPlaylist? {
        val lines = body.lines().map { it.trim() }.filter { it.isNotEmpty() }
        if (lines.none { it.startsWith("#EXTM3U") }) return null
        if (lines.any { it.startsWith("#EXT-X-STREAM-INF") }) {
            return null
        }
        val baseUri = runCatching { URI(baseUrl) }.getOrNull() ?: return null
        val specs = mutableListOf<HlsSegmentSpec>()
        val signatureParts = mutableListOf<String>()

        var currentMap: HlsInitMapSpec? = null
        var pendingRange: HlsByteRange? = null
        val lastRangeEndByUri = mutableMapOf<String, Long>()

        for (line in lines) {
            if (line.startsWith("#EXT-X-KEY:")) {
                val attrs = line.removePrefix("#EXT-X-KEY:")
                val method = Regex("""METHOD=([^,\s]+)""", RegexOption.IGNORE_CASE).find(attrs)?.groupValues?.getOrNull(1)
                if (!method.equals("NONE", ignoreCase = true)) {
                    // Encrypted HLS stream (#EXT-X-KEY != NONE): defer cleanly to yt-dlp without bypassing DRM/encryption.
                    return null
                }
                continue
            }
            if (line.startsWith("#EXT-X-MAP:")) {
                val attrs = line.removePrefix("#EXT-X-MAP:")
                val mapUriRaw = Regex("""URI="([^"]+)"""", RegexOption.IGNORE_CASE).find(attrs)?.groupValues?.getOrNull(1)
                    ?: return null
                val resolvedMapUrl = resolveHttpPlaylistRef(baseUri, mapUriRaw) ?: return null
                val mapRangeAttr = Regex("""BYTERANGE="([^"]+)"""", RegexOption.IGNORE_CASE).find(attrs)?.groupValues?.getOrNull(1)
                val mapRange = if (mapRangeAttr != null) {
                    parseHlsByteRange(mapRangeAttr, defaultOffset = 0L) ?: return null
                } else {
                    null
                }
                currentMap = HlsInitMapSpec(url = resolvedMapUrl, byteRange = mapRange)
                signatureParts += "MAP:${currentMap.cacheKey}"
                continue
            }
            if (line.startsWith("#EXT-X-BYTERANGE:")) {
                val attr = line.removePrefix("#EXT-X-BYTERANGE:").trim()
                val rawLen = attr.substringBefore('@').toLongOrNull() ?: return null
                if (rawLen <= 0L) return null
                val explicitOffset = if ('@' in attr) attr.substringAfter('@').toLongOrNull() else null
                // Defer exact offset resolution if omitted until the segment URI is read; store placeholder start=-1
                pendingRange = HlsByteRange(
                    start = explicitOffset ?: -1L,
                    end = if (explicitOffset != null) explicitOffset + rawLen - 1L else rawLen,
                )
                continue
            }
            if (line.startsWith("#EXTINF:")) {
                signatureParts += line.removePrefix("#EXTINF:").substringBefore(',').trim()
                continue
            }
            if (line.startsWith("#")) continue

            val resolved = resolveHttpPlaylistRef(baseUri, line) ?: return null
            val resolvedRange = pendingRange?.let { raw ->
                if (raw.start >= 0L) {
                    lastRangeEndByUri[resolved] = raw.end
                    raw
                } else {
                    val nextStart = (lastRangeEndByUri[resolved] ?: -1L) + 1L
                    val length = raw.end
                    val computed = HlsByteRange(start = nextStart, end = nextStart + length - 1L)
                    lastRangeEndByUri[resolved] = computed.end
                    computed
                }
            }
            pendingRange = null
            if (resolvedRange != null) {
                signatureParts += "BR:${resolvedRange.cacheKey}"
            }
            specs += HlsSegmentSpec(url = resolved, byteRange = resolvedRange, initMap = currentMap)
        }

        val sigHash = MessageDigest.getInstance("SHA-256")
            .digest(signatureParts.joinToString(",").toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(Locale.ROOT, it) }
        return ParsedMediaPlaylist(segments = specs, durationSignature = sigHash)
    }

    private fun resolveHttpPlaylistRef(baseUri: URI, rawRef: String): String? =
        runCatching {
            val resolved = baseUri.resolve(rawRef.trim())
            val scheme = resolved.scheme?.lowercase(Locale.ROOT)
            if (scheme !in setOf("http", "https") || resolved.rawUserInfo != null) null else resolved.toString()
        }.getOrNull()

    private fun parseHlsByteRange(raw: String, defaultOffset: Long): HlsByteRange? {
        val parts = raw.trim().split('@')
        val len = parts.getOrNull(0)?.toLongOrNull() ?: return null
        if (len <= 0L) return null
        val offset = if (parts.size > 1) parts[1].toLongOrNull() ?: return null else defaultOffset
        if (offset < 0L) return null
        return HlsByteRange(start = offset, end = offset + len - 1L)
    }

    private fun parseRetryAfterMs(headerValue: String?, nowMs: Long): Long {
        val raw = headerValue?.trim()
        if (raw.isNullOrBlank()) return DEFAULT_RATE_LIMIT_DELAY_MS
        raw.toLongOrNull()?.let { seconds ->
            return (seconds * 1000L).coerceIn(MIN_RETRY_DELAY_MS, MAX_RETRY_AFTER_MS)
        }
        val parsedDateMs = runCatching {
            ZonedDateTime.parse(raw, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli()
        }.getOrNull()
        if (parsedDateMs != null) {
            return (parsedDateMs - nowMs).coerceIn(MIN_RETRY_DELAY_MS, MAX_RETRY_AFTER_MS)
        }
        return DEFAULT_RATE_LIMIT_DELAY_MS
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
        private const val MAX_REDIRECTS = 5
        private const val MAX_TRANSIENT_RETRIES = 2
        private const val MIN_RETRY_DELAY_MS = 100L
        private const val DEFAULT_RATE_LIMIT_DELAY_MS = 500L
        private const val MAX_RETRY_AFTER_MS = 10_000L
        private const val TRANSIENT_RETRY_BASE_MS = 250L
        private val REDIRECT_STATUS_CODES = setOf(301, 302, 303, 307, 308)
    }
}
