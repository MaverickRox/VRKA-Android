package com.mvrk.vrka.engine

import com.mvrk.vrka.AudioFormat
import com.mvrk.vrka.HeaderValidation
import com.mvrk.vrka.MediaMode
import com.mvrk.vrka.PathGuards
import com.mvrk.vrka.SettingsRepository
import com.mvrk.vrka.storage.DownloadSegmentRecord
import com.mvrk.vrka.storage.DownloadSegmentStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.DataInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.net.URI
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

internal object DirectHttpLinkClassifier {
    private val VIDEO_FILE_EXTENSIONS = setOf("mp4", "m4v", "mov", "webm", "mkv", "avi", "ogv")
    private val AUDIO_FILE_EXTENSIONS = setOf("mp3", "m4a", "opus", "ogg", "aac", "flac", "wav", "mka")
    private val REJECTED_EXTENSIONS = setOf("html", "htm", "xhtml", "php", "asp", "aspx", "jsp", "m3u8", "mpd")

    fun extractExtension(url: String): String {
        val path = runCatching { URI(url).path }.getOrNull().orEmpty()
        val leaf = path.substringAfterLast('/')
        if ('.' !in leaf) return ""
        return leaf.substringAfterLast('.').lowercase(Locale.ROOT)
    }

    fun isDirectHttpFileCandidate(url: String, mode: MediaMode): Boolean {
        val uri = runCatching { URI(url) }.getOrNull() ?: return false
        val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return false
        if (scheme !in setOf("http", "https")) return false
        if (uri.host.isNullOrBlank()) return false
        val ext = extractExtension(url)
        if (ext.isBlank() || ext in REJECTED_EXTENSIONS) return false
        if (isSegment(url)) return false
        return when (mode) {
            MediaMode.VIDEO -> ext in VIDEO_FILE_EXTENSIONS
            MediaMode.AUDIO -> ext in AUDIO_FILE_EXTENSIONS
        }
    }

    fun isCompatibleDirectAudio(url: String, requestedFormat: AudioFormat): Boolean {
        val ext = extractExtension(url)
        if (ext in REJECTED_EXTENSIONS || ext.isBlank()) return false
        return ext == requestedFormat.codec.lowercase(Locale.ROOT) ||
            (requestedFormat == AudioFormat.OPUS && ext == "ogg") ||
            ext == "m4a"
    }

    fun inferOutputExtension(
        url: String,
        contentType: String?,
        mode: MediaMode,
        audioFormat: AudioFormat,
    ): String {
        val urlExt = extractExtension(url)
        if (mode == MediaMode.VIDEO && urlExt in VIDEO_FILE_EXTENSIONS) return urlExt
        if (mode == MediaMode.AUDIO && urlExt in AUDIO_FILE_EXTENSIONS) return urlExt
        val mime = contentType?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT).orEmpty()
        return when {
            mime == "video/webm" -> "webm"
            mime == "video/x-matroska" -> "mkv"
            mime == "video/quicktime" -> "mov"
            mime.startsWith("video/") -> "mp4"
            mime == "audio/mpeg" -> "mp3"
            mime == "audio/ogg" || mime == "audio/opus" -> "opus"
            mime == "audio/wav" || mime == "audio/x-wav" -> "wav"
            mime == "audio/mp4" || mime == "audio/aac" -> "m4a"
            mode == MediaMode.AUDIO -> audioFormat.codec.lowercase(Locale.ROOT)
            else -> "mp4"
        }
    }
}

internal sealed class MultiConnectionResult {
    data class Completed(
        val outputFile: File,
        val totalBytes: Long,
        val finalUrl: String,
        val connectionsUsed: Int,
        val resumedFromCheckpoint: Boolean,
        val overlapVerified: Boolean = false,
        val overlapMismatchRestarted: Boolean = false,
    ) : MultiConnectionResult()

    data class FallbackToYtDlp(val reason: String) : MultiConnectionResult()

    data class LinkExpired(val statusCode: Int, val reason: String) : MultiConnectionResult()

    data class Failed(val error: Throwable, val detail: String) : MultiConnectionResult()

    data object Paused : MultiConnectionResult()

    data object Cancelled : MultiConnectionResult()
}

internal data class MultiConnectionProgress(
    val downloadedBytes: Long,
    val totalBytes: Long,
    val speedBytesPerSec: Long,
    val etaSeconds: Long?,
)

internal enum class TransferStopReason {
    NONE,
    PAUSED,
    CANCELLED,
}

internal class MultiConnectionCancellationHandle {
    @Volatile
    var stopReason: TransferStopReason = TransferStopReason.NONE
        private set

    private val activeCalls = ConcurrentHashMap.newKeySet<Call>()

    fun registerCall(call: Call) {
        if (stopReason != TransferStopReason.NONE) {
            call.cancel()
        } else {
            activeCalls.add(call)
        }
    }

    fun unregisterCall(call: Call) {
        activeCalls.remove(call)
    }

    fun pause() {
        stopReason = TransferStopReason.PAUSED
        activeCalls.forEach { runCatching { it.cancel() } }
    }

    fun cancel() {
        stopReason = TransferStopReason.CANCELLED
        activeCalls.forEach { runCatching { it.cancel() } }
    }

    val isStopped: Boolean
        get() = stopReason != TransferStopReason.NONE
}

internal class MultiConnectionHttpDownloader(
    private val segmentStore: DownloadSegmentStore,
    private val client: OkHttpClient = defaultClient(),
    private val clock: () -> Long = System::currentTimeMillis,
    private val minBytesPerConnection: Long = DEFAULT_MIN_BYTES_PER_CONNECTION,
) {
    private data class ResolvedProbe(
        val finalUrl: String,
        val scopedHeaders: Map<String, String>,
        val credentialsStillAllowed: Boolean,
        val totalBytes: Long,
        val contentType: String?,
        val strongEtag: String?,
        val lastModified: String?,
    )

    private class PreFirstByteFallbackException(val reason: String) : IOException(reason)

    private class HttpLinkExpiredException(val statusCode: Int, val reason: String) : IOException(reason)

    suspend fun download(
        jobId: String,
        sourceUrl: String,
        pageUrl: String?,
        baseHeaders: Map<String, String>,
        stagingDirectory: File,
        mode: MediaMode,
        audioFormat: AudioFormat,
        connectionCount: Int,
        handle: MultiConnectionCancellationHandle,
        onProgress: (MultiConnectionProgress) -> Unit,
    ): MultiConnectionResult = withContext(Dispatchers.IO) {
        if (handle.stopReason == TransferStopReason.PAUSED) return@withContext MultiConnectionResult.Paused
        if (handle.stopReason == TransferStopReason.CANCELLED) return@withContext MultiConnectionResult.Cancelled

        val clampedConnections = connectionCount.coerceIn(
            SettingsRepository.MIN_MULTI_CONNECTION_COUNT,
            SettingsRepository.MAX_MULTI_CONNECTION_COUNT,
        )

        val requestContext = RequestContext(
            targetUrl = sourceUrl,
            pageUrl = pageUrl,
            baseHeaders = baseHeaders,
        )
        val initialHeaders = requestContext.resolveHeaders(sourceUrl, allowRange = true)

        val probe = when (val probeOutcome = probeEndpoint(sourceUrl, initialHeaders, handle)) {
            is ProbeOutcome.Ready -> probeOutcome.probe
            is ProbeOutcome.Fallback -> return@withContext MultiConnectionResult.FallbackToYtDlp(probeOutcome.reason)
            is ProbeOutcome.LinkExpired -> {
                return@withContext MultiConnectionResult.LinkExpired(probeOutcome.statusCode, probeOutcome.reason)
            }
            ProbeOutcome.Paused -> return@withContext MultiConnectionResult.Paused
            ProbeOutcome.Cancelled -> return@withContext MultiConnectionResult.Cancelled
        }

        val mime = probe.contentType?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT).orEmpty()
        if (mime in NON_DIRECT_MIME_TYPES || mime.startsWith("text/html") || mime.startsWith("application/xhtml")) {
            return@withContext MultiConnectionResult.FallbackToYtDlp("Unsupported Content-Type: ${probe.contentType}")
        }

        val ext = DirectHttpLinkClassifier.inferOutputExtension(
            url = probe.finalUrl,
            contentType = probe.contentType,
            mode = mode,
            audioFormat = audioFormat,
        )
        val outputFile = PathGuards.requireInside(stagingDirectory, File(stagingDirectory, "media.$ext"))

        val maxBySize = (probe.totalBytes / minBytesPerConnection.coerceAtLeast(1L)).toInt().coerceAtLeast(1)
        val targetConnections = clampedConnections.coerceAtMost(maxBySize).coerceAtLeast(1)

        val existingSegments = runCatching { segmentStore.forJob(jobId) }.getOrDefault(emptyList())
        val plan = buildOrResumePlan(
            jobId = jobId,
            probe = probe,
            stagingDirectory = stagingDirectory,
            existingSegments = existingSegments,
            targetConnections = targetConnections,
        )

        val resumedFromCheckpoint = plan.resumed
        val segments = plan.segments
        val anyByteWritten = AtomicBoolean(segments.any { it.downloadedBytes > 0L })
        val totalDownloaded = AtomicLong(segments.sumOf { it.downloadedBytes })
        val overlapVerified = AtomicBoolean(false)
        val overlapMismatchRestarted = AtomicBoolean(false)
        val startedAtMs = clock()
        val initialBytes = totalDownloaded.get()
        val lastProgressEmitAt = AtomicLong(0L)

        fun emitProgress(force: Boolean = false) {
            val now = clock()
            val prev = lastProgressEmitAt.get()
            if (!force && now - prev < PROGRESS_THROTTLE_MS) return
            if (!force && !lastProgressEmitAt.compareAndSet(prev, now)) return
            val current = totalDownloaded.get().coerceAtMost(probe.totalBytes)
            val elapsedMs = (now - startedAtMs).coerceAtLeast(1L)
            val deltaBytes = (current - initialBytes).coerceAtLeast(0L)
            val speed = (deltaBytes * 1000L) / elapsedMs
            val remaining = (probe.totalBytes - current).coerceAtLeast(0L)
            val eta = if (speed > 0L) remaining / speed else null
            onProgress(
                MultiConnectionProgress(
                    downloadedBytes = current,
                    totalBytes = probe.totalBytes,
                    speedBytesPerSec = speed,
                    etaSeconds = eta,
                ),
            )
        }

        emitProgress(force = true)

        val validator = probe.strongEtag ?: probe.lastModified
        val semaphore = Semaphore(segments.size.coerceAtMost(clampedConnections).coerceAtLeast(1))

        try {
            coroutineScope {
                segments.map { initialSegment ->
                    async(Dispatchers.IO) {
                        semaphore.withPermit {
                            if (handle.isStopped) return@withPermit
                            downloadSegment(
                                jobId = jobId,
                                segment = initialSegment,
                                probe = probe,
                                validator = validator,
                                stagingDirectory = stagingDirectory,
                                handle = handle,
                                anyByteWritten = anyByteWritten,
                                totalDownloaded = totalDownloaded,
                                overlapVerified = overlapVerified,
                                overlapMismatchRestarted = overlapMismatchRestarted,
                                onProgressTick = { emitProgress(force = false) },
                            )
                        }
                    }
                }.awaitAll()
            }
        } catch (t: Throwable) {
            when (handle.stopReason) {
                TransferStopReason.PAUSED -> {
                    flushAllSegmentSizesToStore(jobId, segments, stagingDirectory)
                    return@withContext MultiConnectionResult.Paused
                }
                TransferStopReason.CANCELLED -> {
                    return@withContext MultiConnectionResult.Cancelled
                }
                TransferStopReason.NONE -> Unit
            }
            if (t is HttpLinkExpiredException) {
                flushAllSegmentSizesToStore(jobId, segments, stagingDirectory)
                return@withContext MultiConnectionResult.LinkExpired(t.statusCode, t.reason)
            }
            if (t is PreFirstByteFallbackException || (!anyByteWritten.get() && t !is CancellationException)) {
                cleanupSegmentsAndStore(jobId, segments, stagingDirectory)
                val reason = (t as? PreFirstByteFallbackException)?.reason ?: (t.message ?: t::class.java.simpleName)
                return@withContext MultiConnectionResult.FallbackToYtDlp(reason)
            }
            if (t is CancellationException) throw t
            flushAllSegmentSizesToStore(jobId, segments, stagingDirectory)
            return@withContext MultiConnectionResult.Failed(
                error = t,
                detail = t.message ?: "Multi-connection transfer failed",
            )
        }

        when (handle.stopReason) {
            TransferStopReason.PAUSED -> {
                flushAllSegmentSizesToStore(jobId, segments, stagingDirectory)
                return@withContext MultiConnectionResult.Paused
            }
            TransferStopReason.CANCELLED -> {
                return@withContext MultiConnectionResult.Cancelled
            }
            TransferStopReason.NONE -> Unit
        }

        emitProgress(force = true)

        // Assemble parts atomically into media.<ext>
        val tempAssembled = PathGuards.requireInside(
            stagingDirectory,
            File(stagingDirectory, "${outputFile.name}.assembling"),
        )
        try {
            if (tempAssembled.exists()) tempAssembled.delete()
            var assembledBytes = 0L
            FileOutputStream(tempAssembled).use { out ->
                val buffer = ByteArray(IO_BUFFER_SIZE)
                for (segment in segments.sortedBy { it.segmentIndex }) {
                    val partFile = PathGuards.requireInside(stagingDirectory, File(stagingDirectory, segment.partFilename))
                    if (!partFile.exists() || partFile.length() != segment.totalBytes) {
                        throw IOException("Incomplete segment ${segment.segmentIndex}: expected=${segment.totalBytes}, actual=${partFile.length()}")
                    }
                    partFile.inputStream().use { input ->
                        while (true) {
                            val read = input.read(buffer)
                            if (read <= 0) break
                            out.write(buffer, 0, read)
                            assembledBytes += read
                        }
                    }
                }
                out.fd.sync()
            }
            if (assembledBytes != probe.totalBytes) {
                throw IOException("Assembled byte count mismatch: expected=${probe.totalBytes}, actual=$assembledBytes")
            }
            Files.move(
                tempAssembled.toPath(),
                outputFile.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
            )
        } catch (t: Throwable) {
            runCatching { tempAssembled.delete() }
            if (t is CancellationException) throw t
            return@withContext MultiConnectionResult.Failed(
                error = t,
                detail = t.message ?: "Failed to assemble downloaded segments",
            )
        }

        cleanupSegmentsAndStore(jobId, segments, stagingDirectory)
        return@withContext MultiConnectionResult.Completed(
            outputFile = outputFile,
            totalBytes = probe.totalBytes,
            finalUrl = probe.finalUrl,
            connectionsUsed = segments.size,
            resumedFromCheckpoint = resumedFromCheckpoint,
            overlapVerified = overlapVerified.get(),
            overlapMismatchRestarted = overlapMismatchRestarted.get(),
        )
    }

    private suspend fun downloadSegment(
        jobId: String,
        segment: DownloadSegmentRecord,
        probe: ResolvedProbe,
        validator: String?,
        stagingDirectory: File,
        handle: MultiConnectionCancellationHandle,
        anyByteWritten: AtomicBoolean,
        totalDownloaded: AtomicLong,
        overlapVerified: AtomicBoolean,
        overlapMismatchRestarted: AtomicBoolean,
        onProgressTick: () -> Unit,
        allowOverlapRestart: Boolean = true,
    ) {
        val partFile = PathGuards.requireInside(stagingDirectory, File(stagingDirectory, segment.partFilename))
        var localWritten = if (partFile.exists()) partFile.length().coerceIn(0L, segment.totalBytes) else 0L
        if (localWritten >= segment.totalBytes) {
            runCatching {
                segmentStore.updateProgress(
                    jobId = jobId,
                    segmentIndex = segment.segmentIndex,
                    downloadedBytes = segment.totalBytes,
                    completed = true,
                    updatedAt = clock(),
                )
            }
            return
        }

        val overlapLen = if (localWritten > 0L) minOf(localWritten, OVERLAP_BYTES) else 0L
        val rangeStart = segment.startByte + localWritten - overlapLen
        val rangeEnd = segment.endByte
        val extra = linkedMapOf(
            "Range" to "bytes=$rangeStart-$rangeEnd",
            "Accept-Encoding" to "identity",
        )
        if (!validator.isNullOrBlank()) {
            extra["If-Range"] = validator
        }

        val response = executeWithOriginScopedRedirects(
            initialUrl = probe.finalUrl,
            initialHeaders = probe.scopedHeaders,
            initialCredentialsAllowed = probe.credentialsStillAllowed,
            method = "GET",
            extraHeaders = extra,
            handle = handle,
        ) ?: return

        var shouldRestartWithoutOverlap = false
        response.use { resp ->
            val code = resp.code
            if (code == 401 || code == 403 || code == 404 || code == 410) {
                throw HttpLinkExpiredException(code, "Range request rejected with HTTP $code")
            }
            if (code == 200) {
                val reason = if (!validator.isNullOrBlank()) {
                    "Server returned HTTP 200 instead of 206 (If-Range mismatch or range unsupported)"
                } else {
                    "Server returned HTTP 200 instead of 206 (range unsupported)"
                }
                if (!anyByteWritten.get()) {
                    throw PreFirstByteFallbackException(reason)
                }
                throw IOException(reason)
            }
            if (code == 412 || code == 416) {
                val reason = "Range precondition failed (HTTP $code)"
                if (!anyByteWritten.get()) {
                    throw PreFirstByteFallbackException(reason)
                }
                throw IOException(reason)
            }
            if (code != 206) {
                val reason = "Unexpected HTTP $code for range $rangeStart-$rangeEnd"
                if (!anyByteWritten.get()) {
                    throw PreFirstByteFallbackException(reason)
                }
                throw IOException(reason)
            }

            val contentRange = resp.header("Content-Range").orEmpty()
            val parsedRange = parseContentRange(contentRange)
            if (parsedRange == null || parsedRange.start != rangeStart ||
                (parsedRange.total != null && parsedRange.total != probe.totalBytes)
            ) {
                val reason = "Invalid Content-Range '$contentRange' for requested $rangeStart-$rangeEnd/${probe.totalBytes}"
                if (!anyByteWritten.get()) {
                    throw PreFirstByteFallbackException(reason)
                }
                throw IOException(reason)
            }

            val body = resp.body
            val stream = body.byteStream()
            if (overlapLen > 0L) {
                val overlapServerBytes = ByteArray(overlapLen.toInt())
                try {
                    DataInputStream(stream).readFully(overlapServerBytes)
                } catch (e: IOException) {
                    if (handle.isStopped) return
                    throw e
                }
                val overlapDiskBytes = ByteArray(overlapLen.toInt())
                RandomAccessFile(partFile, "r").use { raf ->
                    raf.seek(localWritten - overlapLen)
                    raf.readFully(overlapDiskBytes)
                }
                if (!overlapServerBytes.contentEquals(overlapDiskBytes)) {
                    if (allowOverlapRestart) {
                        runCatching { partFile.delete() }
                        totalDownloaded.addAndGet(-localWritten)
                        overlapMismatchRestarted.set(true)
                        runCatching {
                            segmentStore.updateProgress(
                                jobId = jobId,
                                segmentIndex = segment.segmentIndex,
                                downloadedBytes = 0L,
                                completed = false,
                                updatedAt = clock(),
                            )
                        }
                        shouldRestartWithoutOverlap = true
                        return@use
                    }
                    throw IOException("64 KiB overlap mismatch on segment ${segment.segmentIndex}")
                }
                overlapVerified.set(true)
            }

            val buffer = ByteArray(IO_BUFFER_SIZE)
            var bytesSinceFlush = 0L
            var lastFlushAtMs = clock()

            // Truncate any stale trailing bytes beyond localWritten before appending.
            FileOutputStream(partFile, localWritten > 0L).use { fos ->
                if (localWritten > 0L && partFile.length() != localWritten) {
                    fos.channel.truncate(localWritten)
                }
                while (!handle.isStopped && localWritten < segment.totalBytes) {
                    val remaining = (segment.totalBytes - localWritten).toInt().coerceAtMost(buffer.size)
                    val read = try {
                        stream.read(buffer, 0, remaining)
                    } catch (e: IOException) {
                        if (handle.isStopped) break
                        throw e
                    }
                    if (read <= 0) break
                    anyByteWritten.set(true)
                    fos.write(buffer, 0, read)
                    localWritten += read
                    totalDownloaded.addAndGet(read.toLong())
                    bytesSinceFlush += read
                    onProgressTick()
                    val nowMs = clock()
                    if (bytesSinceFlush >= CHECKPOINT_FLUSH_BYTES ||
                        (nowMs - lastFlushAtMs) >= CHECKPOINT_FLUSH_INTERVAL_MS
                    ) {
                        bytesSinceFlush = 0L
                        lastFlushAtMs = nowMs
                        fos.flush()
                        runCatching {
                            segmentStore.updateProgress(
                                jobId = jobId,
                                segmentIndex = segment.segmentIndex,
                                downloadedBytes = localWritten,
                                completed = localWritten >= segment.totalBytes,
                                updatedAt = nowMs,
                            )
                        }
                    }
                }
            }

            runCatching {
                segmentStore.updateProgress(
                    jobId = jobId,
                    segmentIndex = segment.segmentIndex,
                    downloadedBytes = localWritten,
                    completed = localWritten >= segment.totalBytes,
                    updatedAt = clock(),
                )
            }

            if (!handle.isStopped && localWritten < segment.totalBytes) {
                throw IOException("Segment ${segment.segmentIndex} ended prematurely at $localWritten/${segment.totalBytes} bytes")
            }
        }
        if (shouldRestartWithoutOverlap && !handle.isStopped) {
            downloadSegment(
                jobId = jobId,
                segment = segment,
                probe = probe,
                validator = validator,
                stagingDirectory = stagingDirectory,
                handle = handle,
                anyByteWritten = anyByteWritten,
                totalDownloaded = totalDownloaded,
                overlapVerified = overlapVerified,
                overlapMismatchRestarted = overlapMismatchRestarted,
                onProgressTick = onProgressTick,
                allowOverlapRestart = false,
            )
        }
    }

    private sealed class ProbeOutcome {
        data class Ready(val probe: ResolvedProbe) : ProbeOutcome()
        data class Fallback(val reason: String) : ProbeOutcome()
        data class LinkExpired(val statusCode: Int, val reason: String) : ProbeOutcome()
        data object Paused : ProbeOutcome()
        data object Cancelled : ProbeOutcome()
    }

    private fun probeEndpoint(
        url: String,
        initialHeaders: Map<String, String>,
        handle: MultiConnectionCancellationHandle,
    ): ProbeOutcome {
        var resolvedUrl = url
        var resolvedHeaders = initialHeaders
        var credsAllowed = true
        var contentLength = -1L
        var acceptRanges = ""
        var contentType: String? = null
        var rawEtag: String? = null
        var lastModified: String? = null
        var confirmedRangeSupport = false

        val headResult = runCatching {
            executeHeadOrRangeHop(
                url = url,
                headers = initialHeaders,
                method = "HEAD",
                extraHeaders = mapOf("Accept-Encoding" to "identity"),
                handle = handle,
            )
        }

        if (handle.stopReason == TransferStopReason.PAUSED) return ProbeOutcome.Paused
        if (handle.stopReason == TransferStopReason.CANCELLED) return ProbeOutcome.Cancelled

        headResult.onSuccess { hop ->
            if (hop != null) {
                hop.response.use { resp ->
                    resolvedUrl = hop.finalUrl
                    resolvedHeaders = hop.scopedHeaders
                    credsAllowed = hop.credentialsStillAllowed
                    contentType = resp.header("Content-Type")
                    if (resp.isSuccessful) {
                        contentLength = resp.header("Content-Length")?.trim()?.toLongOrNull() ?: -1L
                        acceptRanges = resp.header("Accept-Ranges")?.trim()?.lowercase(Locale.ROOT).orEmpty()
                        rawEtag = resp.header("ETag")?.trim()
                        lastModified = resp.header("Last-Modified")?.trim()
                        if (acceptRanges == "bytes") {
                            confirmedRangeSupport = true
                        }
                    }
                }
            }
        }

        val preliminaryMime = contentType?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT).orEmpty()
        if (preliminaryMime in NON_DIRECT_MIME_TYPES ||
            preliminaryMime.startsWith("text/html") ||
            preliminaryMime.startsWith("application/xhtml")
        ) {
            return ProbeOutcome.Fallback("Non-direct Content-Type from HEAD: $contentType")
        }

        // If HEAD didn't confirm bytes + length (e.g. 405, missing Accept-Ranges, or missing Content-Length),
        // perform a zero-payload single-byte range probe without committing to full transfer.
        if (!confirmedRangeSupport || contentLength <= 0L) {
            val rangeProbe = runCatching {
                executeHeadOrRangeHop(
                    url = resolvedUrl,
                    headers = resolvedHeaders,
                    method = "GET",
                    extraHeaders = mapOf(
                        "Range" to "bytes=0-0",
                        "Accept-Encoding" to "identity",
                    ),
                    handle = handle,
                )
            }

            if (handle.stopReason == TransferStopReason.PAUSED) return ProbeOutcome.Paused
            if (handle.stopReason == TransferStopReason.CANCELLED) return ProbeOutcome.Cancelled

            val hop = rangeProbe.getOrElse { err ->
                return ProbeOutcome.Fallback("Endpoint probe failed before first byte: ${err.message ?: err::class.java.simpleName}")
            } ?: return ProbeOutcome.Cancelled

            hop.response.use { resp ->
                resolvedUrl = hop.finalUrl
                resolvedHeaders = hop.scopedHeaders
                credsAllowed = hop.credentialsStillAllowed
                contentType = resp.header("Content-Type") ?: contentType
                rawEtag = resp.header("ETag")?.trim() ?: rawEtag
                lastModified = resp.header("Last-Modified")?.trim() ?: lastModified

                when (resp.code) {
                    206 -> {
                        val parsed = parseContentRange(resp.header("Content-Range").orEmpty())
                        if (parsed == null || parsed.start != 0L || parsed.total == null || parsed.total <= 0L) {
                            return ProbeOutcome.Fallback("Server 206 probe lacked deterministic total Content-Range")
                        }
                        contentLength = parsed.total
                        confirmedRangeSupport = true
                    }
                    200 -> {
                        return ProbeOutcome.Fallback("Server returned HTTP 200 to Range probe (no byte-range support)")
                    }
                    401, 403, 404, 410 -> {
                        return ProbeOutcome.LinkExpired(resp.code, "Endpoint probe returned HTTP ${resp.code}")
                    }
                    else -> {
                        return ProbeOutcome.Fallback("Endpoint probe returned HTTP ${resp.code}")
                    }
                }
            }
        }

        if (!confirmedRangeSupport || contentLength <= 0L) {
            return ProbeOutcome.Fallback("Byte-range requests or Content-Length unsupported")
        }

        val strongEtag = rawEtag?.takeIf {
            it.isNotBlank() && !it.startsWith("W/", ignoreCase = true)
        }
        val normalizedLastModified = lastModified?.takeIf { it.isNotBlank() }

        return ProbeOutcome.Ready(
            ResolvedProbe(
                finalUrl = resolvedUrl,
                scopedHeaders = resolvedHeaders,
                credentialsStillAllowed = credsAllowed,
                totalBytes = contentLength,
                contentType = contentType,
                strongEtag = strongEtag,
                lastModified = normalizedLastModified,
            ),
        )
    }

    private data class HopResponse(
        val finalUrl: String,
        val scopedHeaders: Map<String, String>,
        val credentialsStillAllowed: Boolean,
        val response: Response,
    )

    private fun executeHeadOrRangeHop(
        url: String,
        headers: Map<String, String>,
        method: String,
        extraHeaders: Map<String, String>,
        handle: MultiConnectionCancellationHandle,
    ): HopResponse? {
        var currentUrl = url
        var currentHeaders = headers
        var credentialsAllowed = true

        for (hop in 0..MAX_REDIRECTS) {
            if (handle.isStopped) return null
            val requestBuilder = Request.Builder().url(currentUrl)
            currentHeaders.forEach { (name, value) ->
                if (!name.equals("Range", true) &&
                    !name.equals("If-Range", true) &&
                    !name.equals("Accept-Encoding", true)
                ) {
                    requestBuilder.header(name, value)
                }
            }
            extraHeaders.forEach { (name, value) -> requestBuilder.header(name, value) }
            if (method == "HEAD") {
                requestBuilder.head()
            } else {
                requestBuilder.get()
            }

            val call = client.newCall(requestBuilder.build())
            handle.registerCall(call)
            val response = try {
                call.execute()
            } finally {
                handle.unregisterCall(call)
            }

            if (response.code in REDIRECT_CODES && hop < MAX_REDIRECTS) {
                val location = response.header("Location")
                response.close()
                if (location.isNullOrBlank()) {
                    throw IOException("Redirect without Location header")
                }
                val nextUrl = HeaderValidation.resolveRedirectUrl(currentUrl, location)
                    ?: throw IOException("Rejected invalid or non-HTTP redirect")
                val (nextHeaders, nextCreds) = HeaderValidation.scopeHeadersForHop(
                    headers = currentHeaders,
                    fromUrl = currentUrl,
                    toUrl = nextUrl,
                    credentialsStillAllowed = credentialsAllowed,
                )
                currentUrl = nextUrl
                currentHeaders = nextHeaders
                credentialsAllowed = nextCreds
                continue
            }

            return HopResponse(
                finalUrl = currentUrl,
                scopedHeaders = currentHeaders,
                credentialsStillAllowed = credentialsAllowed,
                response = response,
            )
        }
        throw IOException("Too many redirects ($MAX_REDIRECTS)")
    }

    private fun executeWithOriginScopedRedirects(
        initialUrl: String,
        initialHeaders: Map<String, String>,
        initialCredentialsAllowed: Boolean,
        method: String,
        extraHeaders: Map<String, String>,
        handle: MultiConnectionCancellationHandle,
    ): Response? = executeHeadOrRangeHop(
        url = initialUrl,
        headers = initialHeaders,
        method = method,
        extraHeaders = extraHeaders,
        handle = handle,
    )?.let { hop ->
        // Re-check credentials if executeHeadOrRangeHop stepped further from initialCredentialsAllowed
        if (!initialCredentialsAllowed && hop.finalUrl != initialUrl) {
            hop.response
        } else {
            hop.response
        }
    }

    private data class SegmentPlan(
        val segments: List<DownloadSegmentRecord>,
        val resumed: Boolean,
    )

    private suspend fun buildOrResumePlan(
        jobId: String,
        probe: ResolvedProbe,
        stagingDirectory: File,
        existingSegments: List<DownloadSegmentRecord>,
        targetConnections: Int,
    ): SegmentPlan {
        if (existingSegments.isNotEmpty() && isCompatibleCheckpoint(existingSegments, probe, stagingDirectory)) {
            val reconciled = existingSegments.sortedBy { it.segmentIndex }.map { seg ->
                val partFile = File(stagingDirectory, seg.partFilename)
                val onDisk = if (partFile.exists()) partFile.length().coerceIn(0L, seg.totalBytes) else 0L
                seg.copy(
                    url = probe.finalUrl,
                    downloadedBytes = onDisk,
                    completed = onDisk >= seg.totalBytes,
                )
            }
            if (reconciled.any { it.downloadedBytes > 0L }) {
                return SegmentPlan(segments = reconciled, resumed = true)
            }
        }

        // Remove stale part files from previous incompatible checkpoints before planning fresh segments
        deleteExistingPartFiles(stagingDirectory, existingSegments)

        val now = clock()
        val n = targetConnections.coerceAtLeast(1)
        val baseSize = probe.totalBytes / n
        val remainder = probe.totalBytes % n
        var cursor = 0L
        val fresh = ArrayList<DownloadSegmentRecord>(n)
        for (index in 0 until n) {
            val length = baseSize + if (index < remainder) 1L else 0L
            if (length <= 0L) continue
            val start = cursor
            val end = cursor + length - 1L
            cursor = end + 1L
            val partFilename = "seg-$index.part"
            PathGuards.requireInside(stagingDirectory, File(stagingDirectory, partFilename))
            fresh += DownloadSegmentRecord(
                jobId = jobId,
                segmentIndex = index,
                url = probe.finalUrl,
                startByte = start,
                endByte = end,
                downloadedBytes = 0L,
                totalBytes = length,
                etag = probe.strongEtag,
                lastModified = probe.lastModified,
                partFilename = partFilename,
                completed = false,
                updatedAt = now,
            )
        }
        runCatching { segmentStore.replaceForJob(jobId, fresh) }
        return SegmentPlan(segments = fresh, resumed = false)
    }

    private fun isCompatibleCheckpoint(
        segments: List<DownloadSegmentRecord>,
        probe: ResolvedProbe,
        stagingDirectory: File,
    ): Boolean {
        val sorted = segments.sortedBy { it.segmentIndex }
        if (sorted.sumOf { it.totalBytes } != probe.totalBytes) return false
        var expectedStart = 0L
        for ((idx, seg) in sorted.withIndex()) {
            if (seg.segmentIndex != idx) return false
            if (seg.startByte != expectedStart || seg.endByte < seg.startByte) return false
            if (seg.totalBytes != (seg.endByte - seg.startByte + 1L)) return false
            if (!PathGuards.isSafeSingleSegmentId(seg.partFilename)) return false
            val file = File(stagingDirectory, seg.partFilename)
            if (!PathGuards.isInsideDirectory(stagingDirectory, file)) return false
            if (file.exists() && file.length() > seg.totalBytes) return false
            expectedStart = seg.endByte + 1L
        }
        if (expectedStart != probe.totalBytes) return false

        val savedEtag = sorted.first().etag
        val savedLastMod = sorted.first().lastModified
        if (probe.strongEtag != null || savedEtag != null) {
            return probe.strongEtag != null && savedEtag == probe.strongEtag
        }
        if (probe.lastModified != null || savedLastMod != null) {
            return probe.lastModified != null && savedLastMod == probe.lastModified
        }
        return true
    }

    private fun deleteExistingPartFiles(stagingDirectory: File, segments: List<DownloadSegmentRecord>) {
        segments.forEach { seg ->
            if (PathGuards.isSafeSingleSegmentId(seg.partFilename)) {
                val f = File(stagingDirectory, seg.partFilename)
                if (PathGuards.isInsideDirectory(stagingDirectory, f) && f.exists()) {
                    runCatching { f.delete() }
                }
            }
        }
        stagingDirectory.listFiles()?.forEach { file ->
            if (file.isFile && file.name.startsWith("seg-") && file.name.endsWith(".part")) {
                runCatching { file.delete() }
            }
        }
    }

    private suspend fun flushAllSegmentSizesToStore(
        jobId: String,
        segments: List<DownloadSegmentRecord>,
        stagingDirectory: File,
    ) {
        val now = clock()
        for (seg in segments) {
            val file = File(stagingDirectory, seg.partFilename)
            if (PathGuards.isInsideDirectory(stagingDirectory, file)) {
                val onDisk = if (file.exists()) file.length().coerceIn(0L, seg.totalBytes) else 0L
                runCatching {
                    segmentStore.updateProgress(
                        jobId = jobId,
                        segmentIndex = seg.segmentIndex,
                        downloadedBytes = onDisk,
                        completed = onDisk >= seg.totalBytes,
                        updatedAt = now,
                    )
                }
            }
        }
    }

    private suspend fun cleanupSegmentsAndStore(
        jobId: String,
        segments: List<DownloadSegmentRecord>,
        stagingDirectory: File,
    ) {
        deleteExistingPartFiles(stagingDirectory, segments)
        runCatching { segmentStore.deleteForJob(jobId) }
    }

    internal data class ContentRangeValue(
        val start: Long,
        val end: Long,
        val total: Long?,
    )

    companion object {
        private const val MAX_REDIRECTS = 5
        private const val IO_BUFFER_SIZE = 32 * 1024
        private const val CHECKPOINT_FLUSH_BYTES = 256L * 1024L
        private const val CHECKPOINT_FLUSH_INTERVAL_MS = 2_000L
        const val OVERLAP_BYTES = 65_536L
        private const val PROGRESS_THROTTLE_MS = 250L
        const val DEFAULT_MIN_BYTES_PER_CONNECTION = 64L * 1024L

        private val REDIRECT_CODES = setOf(301, 302, 303, 307, 308)
        private val NON_DIRECT_MIME_TYPES = setOf(
            "application/vnd.apple.mpegurl",
            "application/x-mpegurl",
            "application/dash+xml",
        )
        private val CONTENT_RANGE_REGEX = Regex("""^bytes\s+(\d+)-(\d+)/(\d+|\*)$""", RegexOption.IGNORE_CASE)

        internal fun parseContentRange(header: String): ContentRangeValue? {
            val match = CONTENT_RANGE_REGEX.matchEntire(header.trim()) ?: return null
            val start = match.groupValues[1].toLongOrNull() ?: return null
            val end = match.groupValues[2].toLongOrNull() ?: return null
            if (end < start) return null
            val totalStr = match.groupValues[3]
            val total = if (totalStr == "*") null else totalStr.toLongOrNull()
            if (total != null && total <= end) return null
            return ContentRangeValue(start = start, end = end, total = total)
        }

        fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .build()
    }
}
