package com.mvrk.vrka

import android.content.Context
import android.os.Build
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.mvrk.vrka.engine.FailureCategory
import com.mvrk.vrka.engine.isFailureBrowserRecoverable
import com.mvrk.vrka.engine.isThumbnailFailure
import com.mvrk.vrka.storage.RoomStorageRepository
import com.mvrk.vrka.storage.VrkaDatabase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.UPSIDE_DOWN_CAKE])
class AudioValidatorTest {

    @Test
    fun `ffprobe report treats attached_pic image streams as cover art and not video`() {
        // Real ffprobe output structure from MP3 with ID3v2 MJPEG cover art
        val mp3WithCoverReport = """
            [STREAM]
            codec_name=mp3
            codec_type=audio
            sample_rate=44100
            bit_rate=320000
            bits_per_raw_sample=N/A
            DISPOSITION:attached_pic=0
            [/STREAM]
            [STREAM]
            codec_name=mjpeg
            codec_type=video
            bit_rate=N/A
            bits_per_raw_sample=8
            DISPOSITION:attached_pic=1
            [/STREAM]
            [FORMAT]
            format_name=mp3
            duration=123.450000
            bit_rate=325000
            [/FORMAT]
        """.trimIndent()

        val parsed = AudioValidator.parseFfprobeReport(mp3WithCoverReport)
        assertTrue(parsed.hasAudio)
        assertEquals("mp3", parsed.codecName)
        assertEquals(123_450L, parsed.durationMs)
        assertTrue(parsed.hasCoverArt)
        assertFalse("Cover art stream must never count as a video stream", parsed.hasRealVideoStream)
    }

    @Test
    fun `ffprobe report flags real non-cover video streams inside audio containers`() {
        val fakeAudioWithH264 = """
            [STREAM]
            codec_name=aac
            codec_type=audio
            sample_rate=48000
            DISPOSITION:attached_pic=0
            [/STREAM]
            [STREAM]
            codec_name=h264
            codec_type=video
            DISPOSITION:attached_pic=0
            [/STREAM]
            [FORMAT]
            format_name=mov,mp4,m4a,3gp,3g2,mj2
            duration=10.000000
            [/FORMAT]
        """.trimIndent()

        val parsed = AudioValidator.parseFfprobeReport(fakeAudioWithH264)
        assertTrue(parsed.hasAudio)
        assertFalse(parsed.hasCoverArt)
        assertTrue("Non-attached_pic H.264 stream must be flagged as a real video stream", parsed.hasRealVideoStream)
    }

    @Test
    fun `isCoverArtStream detects attached_pic disposition or image codecs`() {
        assertTrue(AudioValidator.isCoverArtStream("mjpeg", 1))
        assertTrue(AudioValidator.isCoverArtStream("png", 0))
        assertTrue(AudioValidator.isCoverArtStream("webp", 0))
        assertFalse(AudioValidator.isCoverArtStream("h264", 0))
        assertFalse(AudioValidator.isCoverArtStream("vp9", 0))
        assertFalse(AudioValidator.isCoverArtStream("av1", 0))
    }

    @Test
    fun `thumbnail embedding errors are isolated and never trigger browser fallback`() = runBlocking {
        val err = "ERROR: Postprocessing: Supported filetypes for thumbnail embedding are: mp3, mkv/mka, ogg/opus/flac, m4a/mp4/m4v/mov"
        assertTrue(isThumbnailFailure(err))
        assertFalse(
            isFailureBrowserRecoverable(
                category = FailureCategory.UNKNOWN,
                errorMessage = err,
                targetUrl = "https://example.com/clip",
                executionOutput = err,
            ),
        )

        val context: Context = ApplicationProvider.getApplicationContext()
        val testDir = File(context.cacheDir, "thumb-iso-${System.nanoTime()}").apply { mkdirs() }
        val ops = PublicationJournalRecoveryTest.TestPublicationStorageOps(testDir)
        val stagingRoot = File(testDir, "files/staging").apply { mkdirs() }
        val dbName = "thumb-iso-${System.nanoTime()}.db"
        val db = Room.databaseBuilder(context, VrkaDatabase::class.java, dbName)
            .addMigrations(VrkaDatabase.MIGRATION_1_2, VrkaDatabase.MIGRATION_2_3)
            .allowMainThreadQueries()
            .build()
        val repo = RoomStorageRepository(db)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val settingsState = MutableStateFlow(
            AppSettings(
                saveLocationMode = SaveLocationMode.REMEMBER_LOCATION,
                multiConnectionEnabled = false,
            ),
        )
        val settings = SettingsRepository(context, settingsState)
        val publisher = OutputPublisher(context, settings, repo.publicationStore, ops)
        val attempts = AtomicInteger(0)
        val observedThumbFlag = mutableListOf<Boolean>()

        try {
            val manager = VrkaDownloadManager(
                context = context,
                settingsRepository = settings,
                scope = scope,
                customStore = repo.jobPersistence,
                customPublisher = publisher,
                customRepository = repo,
                customStagingRoot = stagingRoot,
                autoRecoverOnInit = false,
                runtimeInitOverride = {},
                customDownloadExecutor = { job, dir ->
                    attempts.incrementAndGet()
                    observedThumbFlag += job.request.embedThumbnail
                    if (job.request.embedThumbnail) {
                        throw IllegalStateException("EmbedThumbnailPPError: Supported filetypes for thumbnail embedding are: mp3, mkv/mka, ogg/opus/flac, m4a/mp4/m4v/mov")
                    }
                    val out = File(dir, "media.webm").apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }
                    listOf(out)
                },
                streamValidationOverride = { _, _ -> },
            )

            val res = manager.enqueue(
                DownloadRequest(
                    url = "https://example.com/webm-clip",
                    mode = MediaMode.VIDEO,
                    quality = VideoQuality.P1080,
                    embedThumbnail = true,
                ),
            ) as EnqueueResult.Accepted

            val deadline = System.currentTimeMillis() + 5_000L
            while (System.currentTimeMillis() < deadline) {
                val job = manager.jobs.value.firstOrNull { it.id == res.jobId }
                if (job?.state == JobState.DONE || job?.state == JobState.FAILED) break
                delay(25)
            }
            val finalJob = manager.jobs.value.first { it.id == res.jobId }
            assertEquals(JobState.DONE, finalJob.state)
            assertEquals(listOf(true, false), observedThumbFlag)
            assertEquals(2, attempts.get())
        } finally {
            scope.coroutineContext[Job]?.cancelAndJoin()
            db.close()
            val base = context.getDatabasePath(dbName)
            listOf("", "-wal", "-shm").forEach { File(base.absolutePath + it).delete() }
            testDir.deleteRecursively()
        }
    }
}
