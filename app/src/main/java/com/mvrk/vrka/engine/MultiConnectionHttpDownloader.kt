package com.mvrk.vrka.engine

import com.mvrk.vrka.AudioFormat
import com.mvrk.vrka.HeaderValidation
import com.mvrk.vrka.MediaMode
import com.mvrk.vrka.NetworkTargetPolicy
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
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.net.URI
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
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
    client: OkHttpClient = defaultClient(),
    private val clock: () -> Long = System::currentTimeMillis,
    private val minBytesPerConnection: Long = DEFAULT_MIN_BYTES_PER_CONNECTION,
    private val sleeper: suspend (Long) -> Unit = { ms -> kotlinx.coroutines.delay(ms) },
    private val allowSequentialFallbackOnNoRange: Boolean = false,
    private val allowLoopbackForTest: Boolean = false,
    private val allowedPrivateHosts: Set<String> = emptySet(),
    private val dnsResolver: (String) -> List<InetAddress> = { InetAddress.getAllByName(it).toList() },
) {
    private val client: OkHttpClient = client.newBuilder()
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
    private data class ResolvedProbe(
        val finalUrl: String,
        val scopedHeaders: Map<String, String>,
        val credentialsStillAllowed: Boolean,
        val totalBytes: Long,
        val contentType: String?,
        val strongEtag: String?,
        val lastModified: String?,
        val initialResponse: Response? = null,
        val initialEndByte: Long = -1L,
    )

    private class UnusableRangeFallbackException(val reason: String) : IOException(reason)

    private class ValidatorChangedRestartException(val reason: String) : IOException(reason)

    private class HttpLinkExpiredException(val statusCode: Int, val reason: String) : IOException(reason)

    private class TransientRetryExhaustedException(val reason: String, cause: Throwable? = null) : IOException(reason, cause)

    internal class AdaptiveConcurrencyController(
        initialCap: Int,
        private val clock: () -> Long,
        private val sleeper: suspend (Long) -> Unit,
    ) {
        private val cap = AtomicInteger(initialCap.coerceAtLeast(1))
        private val inFlight = AtomicInteger(0)
        private val cooldownUntilMs = AtomicLong(0L)
        private val rateLimitHits = AtomicInteger(0)

        fun currentCap(): Int = cap.get()

        fun stepDownOnRateLimit(cooldownMs: Long): Int {
            rateLimitHits.incrementAndGet()
            while (true) {
                val cur = cap.get()
                val next = if (cur <= 2) 1 else (cur / 2).coerceAtLeast(1)
                if (cap.compareAndSet(cur, next)) {
                    val targetUntil = clock() + cooldownMs.coerceAtLeast(0L)
                    cooldownUntilMs.accumulateAndGet(targetUntil, ::maxOf)
                    return next
                }
            }
        }

        fun stepDownOnTransientError(): Int {
            while (true) {
                val cur = cap.get()
                val next = (cur - 1).coerceAtLeast(1)
                if (cap.compareAndSet(cur, next)) {
                    return next
                }
            }
        }

        fun forceSingleConnection(): Int {
            cap.set(1)
            return 1
        }

        suspend fun awaitCooldown(handle: MultiConnectionCancellationHandle) {
            if (handle.isStopped) return
            val target = cooldownUntilMs.get()
            val remaining = target - clock()
            if (remaining > 0L) {
                sleeper(remaining.coerceAtMost(MAX_RETRY_AFTER_MS))
                cooldownUntilMs.compareAndSet(target, 0L)
            }
        }

        suspend fun acquire(handle: MultiConnectionCancellationHandle): Boolean {
            while (!handle.isStopped) {
                awaitCooldown(handle)
                if (handle.isStopped) return false
                val curInFlight = inFlight.get()
                val curCap = cap.get()
                if (curInFlight < curCap && inFlight.compareAndSet(curInFlight, curInFlight + 1)) {
                    return true
                }
                sleeper(CONCURRENCY_POLL_MS)
            }
            return false
        }

        fun release() {
            inFlight.updateAndGet { (it - 1).coerceAtLeast(0) }
        }
    }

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
    ): MultiConnectionResult = downloadInternal(
        jobId = jobId,
        sourceUrl = sourceUrl,
        pageUrl = pageUrl,
        baseHeaders = baseHeaders,
        stagingDirectory = stagingDirectory,
        mode = mode,
        audioFormat = audioFormat,
        connectionCount = connectionCount,
        handle = handle,
        onProgress = onProgress,
        allowCheckpointRestart = true,
    )

    private suspend fun downloadInternal(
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
        allowCheckpointRestart: Boolean,
    ): MultiConnectionResult = withContext(Dispatchers.IO) {
        if (handle.stopReason == TransferStopReason.PAUSED) return@withContext MultiConnectionResult.Paused
        if (handle.stopReason == TransferStopReason.CANCELLED) return@withContext MultiConnectionResult.Cancelled

        val clampedConnections = connectionCount.coerceIn(
            SettingsRepository.MIN_MULTI_CONNECTION_COUNT,
            SettingsRepository.MAX_MULTI_CONNECTION_COUNT,
        )
        val controller = AdaptiveConcurrencyController(
            initialCap = clampedConnections,
            clock = clock,
            sleeper = sleeper,
        )

        val requestContext = RequestContext(
            targetUrl = sourceUrl,
            pageUrl = pageUrl,
            baseHeaders = HeaderValidation.sanitizeHeaders(baseHeaders),
        )
        val initialHeaders = requestContext.resolveHeaders(sourceUrl, allowRange = true)

        val existingSegments = runCatching { segmentStore.forJob(jobId) }.getOrDefault(emptyList())
        val validResumeSegments = if (existingSegments.isNotEmpty()) {
            val sorted = existingSegments.sortedBy { it.segmentIndex }
            val expectedTotal = sorted.sumOf { it.totalBytes }
            val structurallyOk = isStructurallyValidCheckpoint(sorted, expectedTotal, stagingDirectory)
            val first = sorted.first()
            val hasStableValidator =
                (!first.etag.isNullOrBlank() && !first.etag.startsWith("W/", ignoreCase = true)) ||
                    !first.lastModified.isNullOrBlank()
            val safeToResume = hasStableValidator || sorted.size == 1
            val anyBytesOnDisk = structurallyOk && safeToResume && sorted.any { seg ->
                val f = File(stagingDirectory, seg.partFilename)
                f.exists() && f.length() > 0L
            }
            if (anyBytesOnDisk) sorted else emptyList()
        } else {
            emptyList()
        }

        val initialOutcome = if (validResumeSegments.isNotEmpty()) {
            val firstSeg = validResumeSegments.first()
            val expectedTotal = validResumeSegments.sumOf { it.totalBytes }
            val storedStrongEtag = firstSeg.etag?.takeIf { !it.startsWith("W/", ignoreCase = true) }
            val storedLastMod = firstSeg.lastModified?.takeIf { it.isNotBlank() }
            val revalidated = if (storedStrongEtag != null || storedLastMod != null) {
                revalidateResumeCheckpoint(
                    url = sourceUrl,
                    initialHeaders = initialHeaders,
                    expectedTotalBytes = expectedTotal,
                    expectedStrongEtag = storedStrongEtag,
                    expectedLastModified = storedLastMod,
                    controller = controller,
                    handle = handle,
                )
            } else {
                ResumeValidation.Valid(
                    finalUrl = sourceUrl,
                    scopedHeaders = initialHeaders,
                    credentialsStillAllowed = true,
                )
            }
            when (revalidated) {
                is ResumeValidation.Valid -> ProbeOutcome.Ready(
                    ResolvedProbe(
                        finalUrl = revalidated.finalUrl,
                        scopedHeaders = revalidated.scopedHeaders,
                        credentialsStillAllowed = revalidated.credentialsStillAllowed,
                        totalBytes = expectedTotal,
                        contentType = null,
                        strongEtag = storedStrongEtag,
                        lastModified = storedLastMod,
                    ),
                )
                is ResumeValidation.LinkExpired -> ProbeOutcome.LinkExpired(revalidated.statusCode, revalidated.reason)
                is ResumeValidation.Failed -> ProbeOutcome.Failed(403, revalidated.reason, revalidated.error)
                ResumeValidation.Paused -> ProbeOutcome.Paused
                ResumeValidation.Cancelled -> ProbeOutcome.Cancelled
                ResumeValidation.Invalidated -> {
                    deleteExistingPartFiles(stagingDirectory, validResumeSegments)
                    runCatching { segmentStore.deleteForJob(jobId) }
                    negotiateGetFirst(
                        url = sourceUrl,
                        initialHeaders = initialHeaders,
                        requestedConnections = clampedConnections,
                        controller = controller,
                        handle = handle,
                    )
                }
            }
        } else {
            deleteExistingPartFiles(stagingDirectory, existingSegments)
            runCatching { segmentStore.deleteForJob(jobId) }
            negotiateGetFirst(
                url = sourceUrl,
                initialHeaders = initialHeaders,
                requestedConnections = clampedConnections,
                controller = controller,
                handle = handle,
            )
        }

        val probe: ResolvedProbe = when (initialOutcome) {
            is ProbeOutcome.Ready -> initialOutcome.probe
            is ProbeOutcome.SequentialStream -> {
                return@withContext streamSequential200Response(
                    url = initialOutcome.finalUrl,
                    response = initialOutcome.response,
                    contentType = initialOutcome.contentType,
                    totalBytesHint = initialOutcome.totalBytesHint,
                    stagingDirectory = stagingDirectory,
                    mode = mode,
                    audioFormat = audioFormat,
                    handle = handle,
                    onProgress = onProgress,
                )
            }
            is ProbeOutcome.Fallback -> {
                deleteExistingPartFiles(stagingDirectory, existingSegments)
                runCatching { segmentStore.deleteForJob(jobId) }
                return@withContext MultiConnectionResult.FallbackToYtDlp(initialOutcome.reason)
            }
            is ProbeOutcome.LinkExpired -> {
                return@withContext MultiConnectionResult.LinkExpired(initialOutcome.statusCode, initialOutcome.reason)
            }
            is ProbeOutcome.Failed -> {
                deleteExistingPartFiles(stagingDirectory, existingSegments)
                runCatching { segmentStore.deleteForJob(jobId) }
                return@withContext MultiConnectionResult.Failed(
                    error = initialOutcome.error ?: HttpLinkExpiredException(initialOutcome.statusCode, initialOutcome.reason),
                    detail = initialOutcome.reason,
                )
            }
            ProbeOutcome.Paused -> return@withContext MultiConnectionResult.Paused
            ProbeOutcome.Cancelled -> return@withContext MultiConnectionResult.Cancelled
        }

        val mime = probe.contentType?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT).orEmpty()
        if (mime in NON_DIRECT_MIME_TYPES || mime.startsWith("text/html") || mime.startsWith("application/xhtml")) {
            runCatching { probe.initialResponse?.close() }
            cleanupSegmentsAndStore(jobId, validResumeSegments, stagingDirectory)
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

        val effectiveResumeSegments = if (initialOutcome.probe.initialResponse != null) emptyList() else validResumeSegments
        val plan = buildOrResumePlan(
            jobId = jobId,
            probe = probe,
            stagingDirectory = stagingDirectory,
            existingSegments = effectiveResumeSegments,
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
                            val seededResp = if (initialSegment.segmentIndex == 0 && !resumedFromCheckpoint) {
                                probe.initialResponse
                            } else {
                                null
                            }
                            val seededEnd = if (seededResp != null) probe.initialEndByte else -1L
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
                                controller = controller,
                                onProgressTick = { emitProgress(force = false) },
                                allowOverlapRestart = true,
                                seededResponse = seededResp,
                                seededEndByte = seededEnd,
                            )
                        }
                    }
                }.awaitAll()
            }
        } catch (t: Throwable) {
            runCatching { probe.initialResponse?.close() }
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
            if (t is ValidatorChangedRestartException) {
                cleanupSegmentsAndStore(jobId, segments, stagingDirectory)
                if (allowCheckpointRestart) {
                    return@withContext downloadInternal(
                        jobId = jobId,
                        sourceUrl = sourceUrl,
                        pageUrl = pageUrl,
                        baseHeaders = baseHeaders,
                        stagingDirectory = stagingDirectory,
                        mode = mode,
                        audioFormat = audioFormat,
                        connectionCount = connectionCount,
                        handle = handle,
                        onProgress = onProgress,
                        allowCheckpointRestart = false,
                    )
                }
                return@withContext MultiConnectionResult.FallbackToYtDlp(t.reason)
            }
            if (t is HttpLinkExpiredException) {
                if (resumedFromCheckpoint) {
                    flushAllSegmentSizesToStore(jobId, segments, stagingDirectory)
                    return@withContext MultiConnectionResult.LinkExpired(t.statusCode, t.reason)
                }
                cleanupSegmentsAndStore(jobId, segments, stagingDirectory)
                return@withContext MultiConnectionResult.Failed(t, t.reason)
            }
            if (t is TransientRetryExhaustedException &&
                allowCheckpointRestart &&
                segments.size > 1 &&
                (!validator.isNullOrBlank()) &&
                anyByteWritten.get()
            ) {
                // Preserve validated partial/completed segments and step down to single-connection sequential range mode
                flushAllSegmentSizesToStore(jobId, segments, stagingDirectory)
                controller.forceSingleConnection()
                return@withContext downloadInternal(
                    jobId = jobId,
                    sourceUrl = sourceUrl,
                    pageUrl = pageUrl,
                    baseHeaders = baseHeaders,
                    stagingDirectory = stagingDirectory,
                    mode = mode,
                    audioFormat = audioFormat,
                    connectionCount = 1,
                    handle = handle,
                    onProgress = onProgress,
                    allowCheckpointRestart = false,
                )
            }
            if (t is UnusableRangeFallbackException || (!anyByteWritten.get() && t !is CancellationException)) {
                cleanupSegmentsAndStore(jobId, segments, stagingDirectory)
                val reason = (t as? UnusableRangeFallbackException)?.reason ?: (t.message ?: t::class.java.simpleName)
                if (allowSequentialFallbackOnNoRange &&
                    (t is UnusableRangeFallbackException || t is TransientRetryExhaustedException)
                ) {
                    return@withContext downloadSequentialStandalone(
                        url = probe.finalUrl,
                        headers = probe.scopedHeaders,
                        stagingDirectory = stagingDirectory,
                        mode = mode,
                        audioFormat = audioFormat,
                        controller = controller,
                        handle = handle,
                        onProgress = onProgress,
                    )
                }
                return@withContext MultiConnectionResult.FallbackToYtDlp(reason)
            }
            if (t is CancellationException) throw t
            cleanupSegmentsAndStore(jobId, segments, stagingDirectory)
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
        controller: AdaptiveConcurrencyController,
        onProgressTick: () -> Unit,
        allowOverlapRestart: Boolean = true,
        seededResponse: Response? = null,
        seededEndByte: Long = -1L,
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
            runCatching { seededResponse?.close() }
            return
        }

        val overlapLen = if (localWritten > 0L) minOf(localWritten, OVERLAP_BYTES) else 0L
        val rangeStart = segment.startByte + localWritten - overlapLen
        val rangeEnd = segment.endByte

        var heldPermit = false
        val response = if (seededResponse != null && localWritten == 0L && seededEndByte >= segment.startByte) {
            seededResponse
        } else {
            runCatching { seededResponse?.close() }
            val extra = linkedMapOf(
                "Range" to "bytes=$rangeStart-$rangeEnd",
                "Accept-Encoding" to "identity",
            )
            if (!validator.isNullOrBlank()) {
                extra["If-Range"] = validator
            }
            if (!controller.acquire(handle)) return
            heldPermit = true
            try {
                executeHopWithRetry(
                    url = probe.finalUrl,
                    headers = probe.scopedHeaders,
                    extraHeaders = extra,
                    controller = controller,
                    handle = handle,
                )?.response ?: return
            } catch (t: Throwable) {
                controller.release()
                heldPermit = false
                throw t
            }
        }

        var shouldRestartWithoutOverlap = false
        var needsContinuationTail = false
        try {
            response.use { resp ->
                val code = resp.code
                if (code == 401 || code == 403 || code == 404 || code == 410) {
                    throw HttpLinkExpiredException(code, "Range request rejected with HTTP $code")
                }
                if (code == 429 || code == 500 || code == 502 || code == 503 || code == 504) {
                    throw TransientRetryExhaustedException("Range request exhausted retries (HTTP $code)")
                }
                if (code == 200) {
                    if (!validator.isNullOrBlank() && localWritten > 0L) {
                        throw ValidatorChangedRestartException("Server returned HTTP 200 instead of 206 (If-Range mismatch)")
                    }
                    throw UnusableRangeFallbackException("Server returned HTTP 200 instead of 206 (range unsupported)")
                }
                if (code == 412) {
                    throw ValidatorChangedRestartException("Range precondition failed (HTTP 412)")
                }
                if (code == 416) {
                    throw UnusableRangeFallbackException("Range not satisfiable (HTTP 416)")
                }
                if (code != 206) {
                    throw UnusableRangeFallbackException("Unexpected HTTP $code for range $rangeStart-$rangeEnd")
                }

                val respContentType = resp.header("Content-Type")?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT).orEmpty()
                if (respContentType.startsWith("text/html") || respContentType.startsWith("application/xhtml")) {
                    throw UnusableRangeFallbackException("Server returned HTML payload during transfer ($respContentType)")
                }

                // Detect remote resource change mid-transfer or on resume before mutating partial files
                val respStrongEtag = resp.header("ETag")?.trim()?.takeIf { it.isNotBlank() && !it.startsWith("W/", ignoreCase = true) }
                val respLastMod = resp.header("Last-Modified")?.trim()?.takeIf { it.isNotBlank() }
                if (probe.strongEtag != null && respStrongEtag != null && respStrongEtag != probe.strongEtag) {
                    throw ValidatorChangedRestartException("Remote ETag changed during transfer")
                }
                if (probe.strongEtag == null && probe.lastModified != null && respLastMod != null && respLastMod != probe.lastModified) {
                    throw ValidatorChangedRestartException("Remote Last-Modified changed during transfer")
                }

                val contentRange = resp.header("Content-Range").orEmpty()
                val parsedRange = parseContentRange(contentRange)
                val expectedWindowEnd = if (seededResponse != null && resp === seededResponse) seededEndByte else rangeEnd
                if (parsedRange == null ||
                    parsedRange.start != rangeStart ||
                    parsedRange.end < rangeStart ||
                    parsedRange.end > expectedWindowEnd ||
                    (parsedRange.total != null && parsedRange.total != probe.totalBytes)
                ) {
                    if (parsedRange?.total != null && parsedRange.total != probe.totalBytes && localWritten > 0L) {
                        throw ValidatorChangedRestartException("Remote total size changed from ${probe.totalBytes} to ${parsedRange.total}")
                    }
                    throw UnusableRangeFallbackException("Invalid Content-Range '$contentRange' for requested $rangeStart-$rangeEnd/${probe.totalBytes}")
                }

                val declaredLength = resp.header("Content-Length")?.trim()?.toLongOrNull()
                val expectedSliceLength = parsedRange.end - parsedRange.start + 1L
                if (declaredLength != null && declaredLength != expectedSliceLength) {
                    throw UnusableRangeFallbackException("Mismatched Content-Length $declaredLength for Content-Range $contentRange")
                }
                if (parsedRange.end < rangeEnd && !(seededResponse != null && resp === seededResponse)) {
                    needsContinuationTail = true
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

                val targetBytesAfterWindow = (parsedRange.end - segment.startByte + 1L).coerceAtMost(segment.totalBytes)
                val buffer = ByteArray(IO_BUFFER_SIZE)
                var bytesSinceFlush = 0L
                var lastFlushAtMs = clock()

                // Truncate any stale trailing bytes beyond localWritten before appending.
                FileOutputStream(partFile, localWritten > 0L).use { fos ->
                    if (localWritten > 0L && partFile.length() != localWritten) {
                        fos.channel.truncate(localWritten)
                    }
                    while (!handle.isStopped && localWritten < targetBytesAfterWindow) {
                        val remaining = (targetBytesAfterWindow - localWritten).toInt().coerceAtMost(buffer.size)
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

                if (!handle.isStopped && localWritten < targetBytesAfterWindow) {
                    throw IOException("Segment ${segment.segmentIndex} ended prematurely at $localWritten/$targetBytesAfterWindow bytes")
                }
                if (localWritten < segment.totalBytes && seededResponse != null && resp === seededResponse) {
                    needsContinuationTail = true
                }
            }
        } finally {
            if (heldPermit) {
                controller.release()
            }
        }
        if ((shouldRestartWithoutOverlap || needsContinuationTail) && !handle.isStopped) {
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
                controller = controller,
                onProgressTick = onProgressTick,
                allowOverlapRestart = if (shouldRestartWithoutOverlap) false else allowOverlapRestart,
                seededResponse = null,
                seededEndByte = -1L,
            )
        }
    }

    private sealed class ProbeOutcome {
        data class Ready(val probe: ResolvedProbe) : ProbeOutcome()
        data class SequentialStream(
            val finalUrl: String,
            val response: Response,
            val contentType: String?,
            val totalBytesHint: Long?,
        ) : ProbeOutcome()
        data class Fallback(val reason: String) : ProbeOutcome()
        data class LinkExpired(val statusCode: Int, val reason: String) : ProbeOutcome()
        data class Failed(val statusCode: Int, val reason: String, val error: Throwable? = null) : ProbeOutcome()
        data object Paused : ProbeOutcome()
        data object Cancelled : ProbeOutcome()
    }

    private sealed class ResumeValidation {
        data class Valid(
            val finalUrl: String,
            val scopedHeaders: Map<String, String>,
            val credentialsStillAllowed: Boolean,
        ) : ResumeValidation()
        data object Invalidated : ResumeValidation()
        data class LinkExpired(val statusCode: Int, val reason: String) : ResumeValidation()
        data class Failed(val reason: String, val error: Throwable? = null) : ResumeValidation()
        data object Paused : ResumeValidation()
        data object Cancelled : ResumeValidation()
    }

    private suspend fun revalidateResumeCheckpoint(
        url: String,
        initialHeaders: Map<String, String>,
        expectedTotalBytes: Long,
        expectedStrongEtag: String?,
        expectedLastModified: String?,
        controller: AdaptiveConcurrencyController,
        handle: MultiConnectionCancellationHandle,
    ): ResumeValidation {
        val validator = expectedStrongEtag ?: expectedLastModified ?: return ResumeValidation.Invalidated
        val extra = linkedMapOf(
            "Range" to "bytes=0-0",
            "If-Range" to validator,
            "Accept-Encoding" to "identity",
        )
        val hopResult = runCatching {
            executeHopWithRetry(
                url = url,
                headers = initialHeaders,
                extraHeaders = extra,
                controller = controller,
                handle = handle,
            )
        }
        if (handle.stopReason == TransferStopReason.PAUSED) return ResumeValidation.Paused
        if (handle.stopReason == TransferStopReason.CANCELLED) return ResumeValidation.Cancelled

        val hop = hopResult.getOrElse { err ->
            if (err is SecurityException) {
                return ResumeValidation.Failed(err.message ?: "Blocked by network egress policy", err)
            }
            return ResumeValidation.Valid(
                finalUrl = url,
                scopedHeaders = initialHeaders,
                credentialsStillAllowed = true,
            )
        } ?: return ResumeValidation.Cancelled

        hop.response.use { resp ->
            val code = resp.code
            if (code in setOf(401, 403, 404, 410)) {
                return ResumeValidation.LinkExpired(code, "Resume validation returned HTTP $code")
            }
            if (code != 206) {
                return ResumeValidation.Invalidated
            }
            val parsed = parseContentRange(resp.header("Content-Range").orEmpty())
                ?: return ResumeValidation.Invalidated
            if (parsed.start != 0L || (parsed.total != null && parsed.total != expectedTotalBytes)) {
                return ResumeValidation.Invalidated
            }
            val respStrongEtag = resp.header("ETag")?.trim()?.takeIf { it.isNotBlank() && !it.startsWith("W/", ignoreCase = true) }
            val respLastMod = resp.header("Last-Modified")?.trim()?.takeIf { it.isNotBlank() }
            if (expectedStrongEtag != null && respStrongEtag != null && respStrongEtag != expectedStrongEtag) {
                return ResumeValidation.Invalidated
            }
            if (expectedStrongEtag == null && expectedLastModified != null && respLastMod != null && respLastMod != expectedLastModified) {
                return ResumeValidation.Invalidated
            }
            return ResumeValidation.Valid(
                finalUrl = hop.finalUrl,
                scopedHeaders = hop.scopedHeaders,
                credentialsStillAllowed = hop.credentialsStillAllowed,
            )
        }
    }

    private suspend fun negotiateGetFirst(
        url: String,
        initialHeaders: Map<String, String>,
        requestedConnections: Int,
        controller: AdaptiveConcurrencyController,
        handle: MultiConnectionCancellationHandle,
    ): ProbeOutcome {
        val windowSize = if (requestedConnections <= 1) {
            INITIAL_SINGLE_CONN_WINDOW_BYTES
        } else {
            minBytesPerConnection.coerceIn(MIN_NEGOTIATION_WINDOW_BYTES, MAX_NEGOTIATION_WINDOW_BYTES)
        }
        val hopResult = runCatching {
            executeHopWithRetry(
                url = url,
                headers = initialHeaders,
                extraHeaders = mapOf(
                    "Range" to "bytes=0-${windowSize - 1L}",
                    "Accept-Encoding" to "identity",
                ),
                controller = controller,
                handle = handle,
            )
        }

        if (handle.stopReason == TransferStopReason.PAUSED) return ProbeOutcome.Paused
        if (handle.stopReason == TransferStopReason.CANCELLED) return ProbeOutcome.Cancelled

        val hop = hopResult.getOrElse { err ->
            if (err is SecurityException) {
                return ProbeOutcome.Failed(403, err.message ?: "Blocked by network egress policy", err)
            }
            return ProbeOutcome.Fallback("Endpoint probe failed before first byte: ${err.message ?: err::class.java.simpleName}")
        } ?: return ProbeOutcome.Cancelled

        val resp = hop.response
        val code = resp.code
        val contentType = resp.header("Content-Type")
        val mime = contentType?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT).orEmpty()
        if (mime in NON_DIRECT_MIME_TYPES || mime.startsWith("text/html") || mime.startsWith("application/xhtml")) {
            resp.close()
            return ProbeOutcome.Fallback("Non-direct Content-Type: $contentType")
        }

        when (code) {
            206 -> {
                val contentRange = resp.header("Content-Range").orEmpty()
                val parsed = parseContentRange(contentRange)
                val declaredLen = resp.header("Content-Length")?.trim()?.toLongOrNull()
                if (parsed == null ||
                    parsed.start != 0L ||
                    parsed.total == null ||
                    parsed.total <= 0L ||
                    (declaredLen != null && declaredLen != (parsed.end - parsed.start + 1L))
                ) {
                    resp.close()
                    return ProbeOutcome.Fallback("Server 206 response lacked valid Content-Range or length metadata")
                }
                val acceptRangesNone = resp.header("Accept-Ranges")
                    ?.lowercase(Locale.ROOT)
                    ?.contains("none") == true
                if (acceptRangesNone) {
                    val isWholeBody = parsed.start == 0L && (parsed.end + 1L) == parsed.total
                    if (isWholeBody) {
                        return ProbeOutcome.SequentialStream(
                            finalUrl = hop.finalUrl,
                            response = resp,
                            contentType = contentType,
                            totalBytesHint = parsed.total,
                        )
                    }
                    resp.close()
                    return ProbeOutcome.Fallback("Server explicitly disabled byte ranges (Accept-Ranges: none)")
                }
                val rawEtag = resp.header("ETag")?.trim()
                val lastModified = resp.header("Last-Modified")?.trim()
                val strongEtag = rawEtag?.takeIf { it.isNotBlank() && !it.startsWith("W/", ignoreCase = true) }
                return ProbeOutcome.Ready(
                    ResolvedProbe(
                        finalUrl = hop.finalUrl,
                        scopedHeaders = hop.scopedHeaders,
                        credentialsStillAllowed = hop.credentialsStillAllowed,
                        totalBytes = parsed.total,
                        contentType = contentType,
                        strongEtag = strongEtag,
                        lastModified = lastModified?.takeIf { it.isNotBlank() },
                        initialResponse = resp,
                        initialEndByte = parsed.end.coerceAtMost(parsed.total - 1L),
                    ),
                )
            }
            200 -> {
                if (allowSequentialFallbackOnNoRange) {
                    val contentLength = resp.header("Content-Length")?.trim()?.toLongOrNull()?.takeIf { it > 0L }
                    return ProbeOutcome.SequentialStream(
                        finalUrl = hop.finalUrl,
                        response = resp,
                        contentType = contentType,
                        totalBytesHint = contentLength,
                    )
                }
                resp.close()
                return ProbeOutcome.Fallback("Server returned HTTP 200 to Range request (no byte-range support)")
            }
            401, 403, 404, 410 -> {
                resp.close()
                return ProbeOutcome.Failed(code, "Endpoint probe returned HTTP $code")
            }
            else -> {
                resp.close()
                return ProbeOutcome.Fallback("Endpoint probe returned HTTP $code")
            }
        }
    }

    private suspend fun downloadSequentialStandalone(
        url: String,
        headers: Map<String, String>,
        stagingDirectory: File,
        mode: MediaMode,
        audioFormat: AudioFormat,
        controller: AdaptiveConcurrencyController,
        handle: MultiConnectionCancellationHandle,
        onProgress: (MultiConnectionProgress) -> Unit,
    ): MultiConnectionResult {
        val hop = runCatching {
            executeHopWithRetry(
                url = url,
                headers = headers,
                extraHeaders = mapOf("Accept-Encoding" to "identity"),
                controller = controller,
                handle = handle,
            )
        }.getOrElse { err ->
            return MultiConnectionResult.FallbackToYtDlp("Sequential retry failed: ${err.message}")
        } ?: return MultiConnectionResult.Cancelled

        val resp = hop.response
        if (resp.code in setOf(401, 403, 404, 410)) {
            val code = resp.code
            resp.close()
            return MultiConnectionResult.Failed(HttpLinkExpiredException(code, "Sequential request returned HTTP $code"), "HTTP $code")
        }
        if (!resp.isSuccessful) {
            val code = resp.code
            resp.close()
            return MultiConnectionResult.FallbackToYtDlp("Sequential request returned HTTP $code")
        }
        val contentType = resp.header("Content-Type")
        val contentLength = resp.header("Content-Length")?.trim()?.toLongOrNull()?.takeIf { it > 0L }
        return streamSequential200Response(
            url = hop.finalUrl,
            response = resp,
            contentType = contentType,
            totalBytesHint = contentLength,
            stagingDirectory = stagingDirectory,
            mode = mode,
            audioFormat = audioFormat,
            handle = handle,
            onProgress = onProgress,
        )
    }

    private fun streamSequential200Response(
        url: String,
        response: Response,
        contentType: String?,
        totalBytesHint: Long?,
        stagingDirectory: File,
        mode: MediaMode,
        audioFormat: AudioFormat,
        handle: MultiConnectionCancellationHandle,
        onProgress: (MultiConnectionProgress) -> Unit,
    ): MultiConnectionResult {
        val ext = DirectHttpLinkClassifier.inferOutputExtension(
            url = url,
            contentType = contentType,
            mode = mode,
            audioFormat = audioFormat,
        )
        val outputFile = PathGuards.requireInside(stagingDirectory, File(stagingDirectory, "media.$ext"))
        val tempFile = PathGuards.requireInside(stagingDirectory, File(stagingDirectory, "${outputFile.name}.seqpart"))
        if (tempFile.exists()) tempFile.delete()
        var written = 0L
        val startedAtMs = clock()
        var lastEmitAtMs = 0L

        return response.use { resp ->
            try {
                val stream = resp.body.byteStream()
                val buffer = ByteArray(IO_BUFFER_SIZE)
                FileOutputStream(tempFile).use { fos ->
                    while (!handle.isStopped) {
                        val maxToRead = if (totalBytesHint != null) {
                            (totalBytesHint - written + 1L).coerceAtMost(buffer.size.toLong()).toInt().coerceAtLeast(1)
                        } else {
                            buffer.size
                        }
                        val read = stream.read(buffer, 0, maxToRead)
                        if (read <= 0) break
                        if (totalBytesHint != null && written + read > totalBytesHint) {
                            written += read
                            break
                        }
                        fos.write(buffer, 0, read)
                        written += read
                        val now = clock()
                        if (now - lastEmitAtMs >= PROGRESS_THROTTLE_MS) {
                            lastEmitAtMs = now
                            val elapsed = (now - startedAtMs).coerceAtLeast(1L)
                            val speed = (written * 1000L) / elapsed
                            onProgress(MultiConnectionProgress(written, totalBytesHint ?: written, speed, null))
                        }
                    }
                    fos.fd.sync()
                }
                when (handle.stopReason) {
                    TransferStopReason.PAUSED -> {
                        runCatching { tempFile.delete() }
                        return@use MultiConnectionResult.Paused
                    }
                    TransferStopReason.CANCELLED -> {
                        runCatching { tempFile.delete() }
                        return@use MultiConnectionResult.Cancelled
                    }
                    TransferStopReason.NONE -> Unit
                }
                if (totalBytesHint != null && written != totalBytesHint) {
                    runCatching { tempFile.delete() }
                    return@use MultiConnectionResult.FallbackToYtDlp("Sequential body length mismatch at $written/$totalBytesHint bytes")
                }
                Files.move(tempFile.toPath(), outputFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
                onProgress(MultiConnectionProgress(written, written, 0L, 0L))
                MultiConnectionResult.Completed(
                    outputFile = outputFile,
                    totalBytes = written,
                    finalUrl = url,
                    connectionsUsed = 1,
                    resumedFromCheckpoint = false,
                    overlapVerified = false,
                    overlapMismatchRestarted = false,
                )
            } catch (t: Throwable) {
                runCatching { tempFile.delete() }
                if (t is CancellationException) throw t
                MultiConnectionResult.FallbackToYtDlp(t.message ?: "Sequential stream failed")
            }
        }
    }

    private data class HopResponse(
        val finalUrl: String,
        val scopedHeaders: Map<String, String>,
        val credentialsStillAllowed: Boolean,
        val response: Response,
    )

    private suspend fun executeHopWithRetry(
        url: String,
        headers: Map<String, String>,
        extraHeaders: Map<String, String>,
        controller: AdaptiveConcurrencyController,
        handle: MultiConnectionCancellationHandle,
    ): HopResponse? {
        for (attempt in 0..MAX_TRANSIENT_RETRIES) {
            if (handle.isStopped) return null
            controller.awaitCooldown(handle)
            if (handle.isStopped) return null
            val result = runCatching {
                executeHeadOrRangeHop(
                    url = url,
                    headers = headers,
                    method = "GET",
                    extraHeaders = extraHeaders,
                    handle = handle,
                )
            }
            if (handle.isStopped) return null

            val err = result.exceptionOrNull()
            if (err != null) {
                if (err is SecurityException || attempt >= MAX_TRANSIENT_RETRIES ||
                    (err !is SocketTimeoutException && err !is IOException)
                ) {
                    throw err
                }
                controller.stepDownOnTransientError()
                sleeper(TRANSIENT_RETRY_BASE_MS shl attempt)
                continue
            }

            val hop = result.getOrNull() ?: return null
            val code = hop.response.code
            if (code == 429 || code == 500 || code == 502 || code == 503 || code == 504) {
                val retryAfter = hop.response.header("Retry-After")
                val delayMs = if (code == 429 || retryAfter != null) {
                    parseRetryAfterMs(retryAfter, clock())
                } else {
                    TRANSIENT_RETRY_BASE_MS shl attempt
                }
                if (code == 429 || code == 503) {
                    controller.stepDownOnRateLimit(delayMs)
                }
                if (attempt < MAX_TRANSIENT_RETRIES) {
                    hop.response.close()
                    sleeper(delayMs)
                    continue
                }
            }
            return hop
        }
        return null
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

    private fun executeHeadOrRangeHop(
        url: String,
        headers: Map<String, String>,
        method: String,
        extraHeaders: Map<String, String>,
        handle: MultiConnectionCancellationHandle,
    ): HopResponse? {
        var currentUrl = url
        var currentHeaders = HeaderValidation.stripCredentialsForCleartext(headers, url)
        var credentialsAllowed = true

        for (hop in 0..MAX_REDIRECTS) {
            if (handle.isStopped) return null
            NetworkTargetPolicy.validateAndResolve(
                rawUrl = currentUrl,
                resolver = dnsResolver,
                allowLoopback = allowLoopbackForTest,
                allowedPrivateHosts = allowedPrivateHosts,
            )
            val requestBuilder = Request.Builder().url(currentUrl)
            HeaderValidation.stripCredentialsForCleartext(currentHeaders, currentUrl).forEach { (name, value) ->
                requestBuilder.header(name, value)
            }
            HeaderValidation.stripCredentialsForCleartext(
                extraHeaders,
                currentUrl,
                stripTransportControlledHeaders = false,
            ).forEach { (name, value) ->
                requestBuilder.header(name, value)
            }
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
                    ?: throw SecurityException("Rejected invalid or non-HTTP redirect")
                NetworkTargetPolicy.validateAndResolve(
                    rawUrl = nextUrl,
                    resolver = dnsResolver,
                    allowLoopback = allowLoopbackForTest,
                    allowedPrivateHosts = allowedPrivateHosts,
                )
                val (nextHeaders, nextCreds) = HeaderValidation.scopeHeadersForHop(
                    headers = currentHeaders,
                    fromUrl = currentUrl,
                    toUrl = nextUrl,
                    credentialsStillAllowed = credentialsAllowed,
                )
                currentUrl = nextUrl
                currentHeaders = HeaderValidation.stripCredentialsForCleartext(nextHeaders, nextUrl)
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
        val valid = existingSegments.isNotEmpty() && isStructurallyValidCheckpoint(existingSegments, probe.totalBytes, stagingDirectory)
        if (valid) {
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
        val fresh = ArrayList<DownloadSegmentRecord>(n)
        if (probe.initialEndByte >= 0L && probe.initialEndByte < probe.totalBytes - 1L && n >= 2) {
            // Segment 0 owns the exact byte slice already streamed by the GET-first handshake.
            val seg0End = probe.initialEndByte
            val seg0Len = seg0End + 1L
            val part0 = "seg-0.part"
            PathGuards.requireInside(stagingDirectory, File(stagingDirectory, part0))
            fresh += DownloadSegmentRecord(
                jobId = jobId,
                segmentIndex = 0,
                url = probe.finalUrl,
                startByte = 0L,
                endByte = seg0End,
                downloadedBytes = 0L,
                totalBytes = seg0Len,
                etag = probe.strongEtag,
                lastModified = probe.lastModified,
                partFilename = part0,
                completed = false,
                updatedAt = now,
            )
            var cursor = seg0End + 1L
            val tailBytes = probe.totalBytes - cursor
            val tailCount = (n - 1).coerceAtLeast(1).coerceAtMost(tailBytes.toInt().coerceAtLeast(1))
            val baseSize = tailBytes / tailCount
            val remainder = tailBytes % tailCount
            for (tailIdx in 0 until tailCount) {
                val length = baseSize + if (tailIdx < remainder) 1L else 0L
                if (length <= 0L) continue
                val start = cursor
                val end = cursor + length - 1L
                cursor = end + 1L
                val segIndex = tailIdx + 1
                val partFilename = "seg-$segIndex.part"
                PathGuards.requireInside(stagingDirectory, File(stagingDirectory, partFilename))
                fresh += DownloadSegmentRecord(
                    jobId = jobId,
                    segmentIndex = segIndex,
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
        } else {
            val baseSize = probe.totalBytes / n
            val remainder = probe.totalBytes % n
            var cursor = 0L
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
        }
        runCatching { segmentStore.replaceForJob(jobId, fresh) }
        return SegmentPlan(segments = fresh, resumed = false)
    }

    private fun isStructurallyValidCheckpoint(
        segments: List<DownloadSegmentRecord>,
        expectedTotalBytes: Long,
        stagingDirectory: File,
    ): Boolean {
        if (expectedTotalBytes <= 0L) return false
        val sorted = segments.sortedBy { it.segmentIndex }
        if (sorted.sumOf { it.totalBytes } != expectedTotalBytes) return false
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
        return expectedStart == expectedTotalBytes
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
        private const val MAX_TRANSIENT_RETRIES = 2
        private const val IO_BUFFER_SIZE = 32 * 1024
        private const val CHECKPOINT_FLUSH_BYTES = 256L * 1024L
        private const val CHECKPOINT_FLUSH_INTERVAL_MS = 2_000L
        private const val MIN_NEGOTIATION_WINDOW_BYTES = 512L
        private const val MAX_NEGOTIATION_WINDOW_BYTES = 4096L
        private const val INITIAL_SINGLE_CONN_WINDOW_BYTES = 99_999_999L
        private const val MIN_RETRY_DELAY_MS = 100L
        private const val DEFAULT_RATE_LIMIT_DELAY_MS = 500L
        private const val MAX_RETRY_AFTER_MS = 10_000L
        private const val TRANSIENT_RETRY_BASE_MS = 250L
        const val OVERLAP_BYTES = 65_536L
        private const val PROGRESS_THROTTLE_MS = 250L
        private const val CONCURRENCY_POLL_MS = 25L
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

        fun defaultClient(
            allowLoopbackForTest: Boolean = false,
            allowedPrivateHosts: Set<String> = emptySet(),
            dnsResolver: (String) -> List<InetAddress> = { InetAddress.getAllByName(it).toList() },
        ): OkHttpClient = OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .dns(
                NetworkTargetPolicy.PinningDns(
                    resolver = dnsResolver,
                    allowLoopback = allowLoopbackForTest,
                    allowedPrivateHosts = allowedPrivateHosts,
                )
            )
            .build()
    }
}
