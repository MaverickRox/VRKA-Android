package com.mvrk.vrka

import android.app.Application
import android.content.Context
import android.net.Uri
import android.os.Build
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.mvrk.vrka.engine.MediaProbeCache
import com.mvrk.vrka.engine.MediaProbeParser
import com.mvrk.vrka.engine.ProbedMediaInfo
import com.mvrk.vrka.storage.RoomStorageRepository
import com.mvrk.vrka.storage.VrkaDatabase
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class FastPublishAndProbeTest {

    private lateinit var context: Context
    private lateinit var tempDir: File
    private lateinit var database: VrkaDatabase
    private lateinit var repository: RoomStorageRepository
    private lateinit var ops: PublicationJournalRecoveryTest.TestPublicationStorageOps
    private lateinit var publisher: OutputPublisher

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        val base = context.getDatabasePath(VrkaDatabase.NAME)
        listOf("", "-wal", "-shm").forEach { File(base.absolutePath + it).delete() }
        tempDir = File(context.cacheDir, "fast-pub-${System.nanoTime()}").apply { mkdirs() }
        database = Room.databaseBuilder(context, VrkaDatabase::class.java, VrkaDatabase.NAME)
            .allowMainThreadQueries()
            .build()
        repository = RoomStorageRepository(database)
        ops = PublicationJournalRecoveryTest.TestPublicationStorageOps(tempDir, sdkInt = 34)
        publisher = OutputPublisher(
            context = context,
            settingsRepository = SettingsRepository(context, MutableStateFlow(AppSettings())),
            journal = repository.publicationStore,
            ops = ops,
            sdkInt = 34,
        )
    }

    @After
    fun tearDown() {
        runCatching { database.close() }
        val base = context.getDatabasePath(VrkaDatabase.NAME)
        listOf("", "-wal", "-shm").forEach { File(base.absolutePath + it).delete() }
        tempDir.deleteRecursively()
    }

    private fun seedJob(id: String) = kotlinx.coroutines.runBlocking {
        val now = System.currentTimeMillis()
        val res = repository.saveJobs(
            jobs = listOf(
                DownloadJob(
                    id = id,
                    request = DownloadRequest(url = "https://example.com/video.mp4"),
                    title = "Sample Video",
                    state = JobState.POSTPROCESSING,
                    createdAt = now,
                    updatedAt = now,
                ),
            ),
            pinnedJobIds = emptySet(),
        )
        assertTrue(res.error, res.success)
    }

    private fun stagedRandomishFile(name: String, sizeBytes: Int): File =
        File(tempDir, name).apply {
            outputStream().use { out ->
                val chunk = ByteArray(64 * 1024) { idx -> ((idx * 31 + name.hashCode()) and 0xFF).toByte() }
                var remaining = sizeBytes
                while (remaining > 0) {
                    val len = minOf(chunk.size, remaining)
                    out.write(chunk, 0, len)
                    remaining -= len
                }
            }
        }

    @Test
    fun `pfd channel copy transfers large multi-chunk file cleanly and reports monotonic progress`() {
        seedJob("job-pfd-copy")
        ops.enableParcelFileDescriptor = true
        val fileSize = 14 * 1024 * 1024 // > 6 MiB chunk size (exercises multi-chunk FileChannel.transferTo)
        val source = stagedRandomishFile("multi_chunk.mp4", fileSize)
        val progressEvents = mutableListOf<Pair<Long, Long>>()

        val published = publisher.publishAll(
            files = listOf(source to "MultiChunk.mp4"),
            destinationTreeUri = null,
            jobId = "job-pfd-copy",
            attemptNumber = 1,
            onProgress = { copied, total -> progressEvents += copied to total },
        )

        assertEquals(1, published.size)
        assertTrue("Expected ParcelFileDescriptor transfer path to be used", ops.pfdOpenCalls >= 1)
        val destFile = ops.mediaItems.values.single().file
        assertEquals(fileSize.toLong(), destFile.length())
        assertTrue(progressEvents.isNotEmpty())
        assertEquals(0L to fileSize.toLong(), progressEvents.first())
        assertEquals(fileSize.toLong() to fileSize.toLong(), progressEvents.last())
        assertEquals(
            progressEvents.map { it.first },
            progressEvents.map { it.first }.sorted(),
        )
        assertEquals(
            SampledIntegrityVerifier.sampleFile(source),
            SampledIntegrityVerifier.sampleFile(destFile),
        )
    }

    @Test
    fun `sampled verification detects first middle or last region corruption and escalates to fail closed`() {
        // 26 MiB sparse-filled file exercises distinct first, middle, and last 8 MiB sample regions.
        val totalSize = 26 * 1024 * 1024L
        val source = File(tempDir, "sampled_src.mp4").apply {
            RandomAccessFile(this, "rw").use { raf ->
                raf.setLength(totalSize)
                raf.seek(100L)
                raf.write(byteArrayOf(1, 2, 3, 4))
                raf.seek(totalSize / 2L)
                raf.write(byteArrayOf(5, 6, 7, 8))
                raf.seek(totalSize - 100L)
                raf.write(byteArrayOf(9, 10, 11, 12))
            }
        }
        val midOffset = totalSize / 2L
        val corruptingOps = object : PublicationStorageOps by ops {
            override fun readByteSamples(uri: Uri, totalSize: Long, windowBytes: Int): List<RegionSample>? {
                // Simulate single-byte middle region corruption in provider output.
                val file = ops.mediaItems[uri.toString()]?.file ?: return null
                RandomAccessFile(file, "rw").use { raf ->
                    raf.seek(midOffset)
                    raf.write(99)
                }
                return ops.readByteSamples(uri, totalSize, windowBytes)
            }
        }
        val localPublisher = OutputPublisher(
            context = context,
            settingsRepository = SettingsRepository(context, MutableStateFlow(AppSettings())),
            journal = repository.publicationStore,
            ops = corruptingOps,
            sdkInt = 34,
        )
        seedJob("job-sample-corrupt")

        val failure = runCatching {
            localPublisher.publishAll(
                files = listOf(source to "CorruptSample.mp4"),
                destinationTreeUri = null,
                jobId = "job-sample-corrupt",
                attemptNumber = 1,
            )
        }.exceptionOrNull()

        assertNotNull("Middle-region corruption must be rejected", failure)
        assertTrue(failure is java.io.IOException)
        assertEquals(
            "Sample mismatch must escalate to full readBack confirmation before failing",
            1,
            ops.readBackCalls,
        )
        assertTrue("Unverified corrupted output must be deleted", ops.mediaItems.isEmpty())
    }

    @Test
    fun `pre-copy free space check rejects tight destination before creating provider item and preserves staging`() {
        seedJob("job-low-space")
        val fileSize = 1_000_000
        val source = stagedRandomishFile("large_video.mp4", fileSize)
        // Less than stagedSize * 1.05 (1,050,000 bytes)
        ops.simulatedAvailableSpaceBytes = 1_020_000L

        val failure = runCatching {
            publisher.publishAll(
                files = listOf(source to "TooLarge.mp4"),
                destinationTreeUri = null,
                jobId = "job-low-space",
                attemptNumber = 1,
            )
        }.exceptionOrNull()

        assertTrue(failure is InsufficientDestinationSpaceException)
        assertEquals("Must not insert MediaStore row when space is insufficient", 0, ops.insertCount)
        assertTrue("Staged file must remain preserved in app storage", source.isFile && source.length() == fileSize.toLong())

        val failedJob = DownloadJob(
            id = "job-low-space",
            request = DownloadRequest(url = "https://example.com/v"),
            state = JobState.FAILED,
            detail = "Saving to Downloads",
            error = failure!!.message.orEmpty(),
        )
        assertEquals(
            context.getString(R.string.failure_publishing_title),
            friendlyFailureTitle(context, failedJob),
        )
        assertEquals(
            failure.message,
            friendlyFailureDetail(context, failedJob),
        )
    }

    @Test
    fun `journal crash recovery after COPIED performs full provider verification without duplicate output`() {
        seedJob("job-copied-recovery")
        val stagedDir = File(context.noBackupFilesDir, "vrka_staging/job-copied-recovery").apply { mkdirs() }
        try {
            val source = stagedRandomishFile("staged_src.mp4", 4096)
            val copiedSource = File(stagedDir, "clip.mp4").apply { source.copyTo(this, overwrite = true) }
            val uri = ops.insertMediaStore(
                android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                android.content.ContentValues(),
                ".vrka_pending_recover.mp4",
                true,
            )!!
            copiedSource.copyTo(ops.mediaItems[uri.toString()]!!.file, overwrite = true)
            val entry = PublicationEntry(
                jobId = "job-copied-recovery",
                outputIndex = 0,
                totalOutputs = 1,
                attemptNumber = 1,
                batchId = "batch-1",
                transactionId = "tx-recover-1",
                publicationPhase = PublicationPhase.COPIED,
                providerType = PublicationProviderType.MEDIA_STORE,
                destinationIdentity = "media_store:downloads",
                intendedFilename = "Recovered.mp4",
                pendingFilename = ".vrka_pending_recover.mp4",
                stagingPath = copiedSource.absolutePath,
                expectedSizeBytes = copiedSource.length(),
                expectedSha256 = null, // Happy path skipped pre-hash; recovery must hash staging on demand
                copiedBytes = copiedSource.length(),
                providerUri = uri.toString(),
            )
            repository.publicationStore.recordBatchIntents(listOf(entry))

            val inspection = publisher.inspectOutput(entry)
            assertEquals(ProviderObjectStatus.PENDING, inspection.status)
            assertEquals(ContentVerification.HASH_VERIFIED, publisher.verifyProviderContent(entry, uri))
            assertEquals(1, ops.readBackCalls)
        } finally {
            stagedDir.deleteRecursively()
        }
    }

    @Test
    fun `MediaProbeCache executes single probe per file snapshot and invalidates on modification`() {
        val probeCalls = AtomicInteger(0)
        val cache = MediaProbeCache { file, _, _ ->
            probeCalls.incrementAndGet()
            ProbedMediaInfo(
                durationMs = 123_456L,
                hasRealVideoStream = true,
                videoCodec = "h264",
                videoHeight = 1080,
                hasAudioStream = true,
                audioCodec = "aac",
                hasSubtitleStream = true,
            )
        }
        val mediaFile = stagedRandomishFile("cached_video.mp4", 2048)

        val codec = com.mvrk.vrka.engine.MediaAssembly.videoCodecName(mediaFile, context, cache)
        val duration = com.mvrk.vrka.engine.MediaAssembly.durationMilliseconds(mediaFile, context, cache)
        val subs = com.mvrk.vrka.engine.MediaAssembly.verifySubtitlePresence(mediaFile, context, cache)
        val probedAgain = cache.probe(mediaFile, context)

        assertEquals("h264", codec)
        assertEquals(123_456L, duration)
        assertTrue(subs)
        assertEquals(1080, probedAgain?.videoHeight)
        assertEquals("All post-download probes on identical file snapshot must reuse 1 call", 1, probeCalls.get())

        // Changing file size must trigger a fresh probe
        mediaFile.appendBytes(byteArrayOf(1, 2, 3, 4))
        cache.probe(mediaFile, context)
        assertEquals(2, probeCalls.get())
    }

    @Test
    fun `MediaProbeParser parses streams and format cleanly from single ffprobe output`() {
        val raw = """
            [STREAM]
            codec_type=video
            codec_name=mjpeg
            DISPOSITION:attached_pic=1
            [/STREAM]
            [STREAM]
            codec_type=video
            codec_name=hevc
            width=1920
            height=1080
            DISPOSITION:attached_pic=0
            [/STREAM]
            [STREAM]
            codec_type=audio
            codec_name=mp3
            sample_rate=44100
            bit_rate=320000
            [/STREAM]
            [STREAM]
            codec_type=subtitle
            codec_name=mov_text
            [/STREAM]
            [FORMAT]
            format_name=mov,mp4,m4a,3gp,3g2,mj2
            duration=180.5
            bit_rate=4500000
            [/FORMAT]
        """.trimIndent()

        val parsed = MediaProbeParser.parseFfprobeOutput(raw)
        assertNotNull(parsed)
        assertTrue(parsed!!.hasCoverArt)
        assertTrue(parsed.hasRealVideoStream)
        assertEquals("hevc", parsed.videoCodec)
        assertEquals(1920, parsed.videoWidth)
        assertEquals(1080, parsed.videoHeight)
        assertTrue(parsed.hasAudioStream)
        assertEquals("mp3", parsed.audioCodec)
        assertEquals(44_100, parsed.audioSampleRate)
        assertEquals(320_000L, parsed.audioBitrateBps)
        assertTrue(parsed.hasSubtitleStream)
        assertEquals(180_500L, parsed.durationMs)
    }

    @Test
    @Config(sdk = [36])
    fun `processing is indeterminate without 100 percent and saving to downloads shows determinate percent and bytes`() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val baseJob = DownloadJob(
            id = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaa1",
            request = DownloadRequest(url = "https://example.com/big.mp4", mode = MediaMode.VIDEO),
            title = "Big Lecture",
            state = JobState.POSTPROCESSING,
            progress = 100f,
            detail = "Processing",
        )

        // While FFmpeg is merging/embedding, never display stale "100%" or determinate 100%
        assertFalse(isDeterminatePostProcessing(baseJob))
        assertNull(determinateProgressPercent(baseJob))
        assertEquals(app.getString(R.string.status_processing), jobStatusLabel(app, baseJob))
        assertEquals(app.getString(R.string.status_processing), DownloadNotifications.buildLiveContentText(app, baseJob))
        assertFalse(DownloadNotifications.buildLiveContentText(app, baseJob).contains("100%"))

        // While copying to Downloads, show determinate progress + byte counters
        val savingJob = baseJob.copy(
            detail = "Saving to Downloads",
            progress = 42f,
            downloadedBytes = 840L * 1024L * 1024L,
            reportedTotalBytes = 2000L * 1024L * 1024L,
            reportedTotalIsExact = true,
        )
        assertTrue(isDeterminatePostProcessing(savingJob))
        assertEquals(42, determinateProgressPercent(savingJob))
        assertEquals(app.getString(R.string.status_saving_to_downloads), jobStatusLabel(app, savingJob))
        assertEquals(app.getString(R.string.status_saving_to_downloads), DownloadNotifications.classicStatusWord(app, savingJob))

        val byteLabel = savingProgressBytesLabel(app, savingJob)
        assertNotNull(byteLabel)
        assertTrue(byteLabel!!.contains("/"))

        val liveText = DownloadNotifications.buildLiveContentText(app, savingJob)
        assertTrue(liveText.contains(app.getString(R.string.status_saving_to_downloads)))
        assertTrue(liveText.contains("42%"))
        assertTrue(liveText.contains(byteLabel))
        assertEquals("42%", DownloadNotifications.shortAlertText(app, savingJob))

        val classicSummary = DownloadNotifications.classicSummaryLine(app, savingJob)
        assertTrue(classicSummary.contains("42%"))
        assertTrue(classicSummary.contains(byteLabel))
        assertTrue(jobProgressSummary(app, savingJob).contains("42%"))
        assertTrue(jobProgressSummary(app, savingJob).contains(byteLabel))

        // Notification throttle must allow immediate update on Processing -> Saving transition
        val throttle = NotificationUpdateThrottle(minIntervalMs = 1_000L)
        assertTrue(throttle.shouldPost(listOf(baseJob), nowMs = 1_000L))
        assertTrue(throttle.shouldPost(listOf(savingJob), nowMs = 1_100L))
    }
}
