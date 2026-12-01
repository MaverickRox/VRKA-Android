package com.mvrk.vrka.storage

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.mvrk.vrka.AppSettings
import com.mvrk.vrka.DiagnosticStore
import com.mvrk.vrka.DownloadExecutionException
import com.mvrk.vrka.DownloadRequest
import com.mvrk.vrka.EnqueueResult
import com.mvrk.vrka.JobState
import com.mvrk.vrka.MediaMode
import com.mvrk.vrka.OutputPublisher
import com.mvrk.vrka.PublicationJournalRecoveryTest
import com.mvrk.vrka.R
import com.mvrk.vrka.ResumeCipherProvider
import com.mvrk.vrka.ResumeCredentialStore
import com.mvrk.vrka.ResumeFailureFormatter
import com.mvrk.vrka.SaveLocationMode
import com.mvrk.vrka.SettingsRepository
import com.mvrk.vrka.VrkaDownloadManager
import com.mvrk.vrka.engine.CandidateKind
import com.mvrk.vrka.engine.CandidateLifecycle
import com.mvrk.vrka.engine.FailureCategory
import com.mvrk.vrka.engine.FallbackEngine
import com.mvrk.vrka.engine.FallbackResult
import com.mvrk.vrka.engine.HandoffBundle
import com.mvrk.vrka.engine.MediaCandidate
import com.mvrk.vrka.friendlyFailureDetail
import com.mvrk.vrka.friendlyFailureTitle
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.security.SecureRandom
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class BrowserFallbackFailoverAndFailureTruthTest {

    private class TestCipherProvider : ResumeCipherProvider {
        private val key: SecretKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        private val rng = SecureRandom()
        override fun encrypt(plaintext: ByteArray): ByteArray {
            val iv = ByteArray(12).also { rng.nextBytes(it) }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv))
            val body = cipher.doFinal(plaintext)
            return ByteArray(1 + 12 + body.size).apply {
                this[0] = 1
                System.arraycopy(iv, 0, this, 1, 12)
                System.arraycopy(body, 0, this, 13, body.size)
            }
        }
        override fun decrypt(ciphertext: ByteArray): ByteArray {
            val iv = ciphertext.copyOfRange(1, 13)
            val body = ciphertext.copyOfRange(13, ciphertext.size)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
            return cipher.doFinal(body)
        }
    }

    private lateinit var context: Context
    private lateinit var testDir: File
    private lateinit var database: VrkaDatabase
    private lateinit var repository: RoomStorageRepository
    private lateinit var ops: PublicationJournalRecoveryTest.TestPublicationStorageOps
    private lateinit var settingsState: MutableStateFlow<AppSettings>
    private lateinit var settings: SettingsRepository
    private lateinit var scope: CoroutineScope
    private lateinit var stagingRoot: File
    private lateinit var publisher: OutputPublisher
    private lateinit var diagStore: DiagnosticStore
    private lateinit var credStore: ResumeCredentialStore

    @Before
    fun setup() {
        context = ApplicationProvider.getApplicationContext()
        testDir = File(context.cacheDir, "bf-failover-${System.nanoTime()}").apply { mkdirs() }
        database = Room.inMemoryDatabaseBuilder(context, VrkaDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        repository = RoomStorageRepository(database)
        ops = PublicationJournalRecoveryTest.TestPublicationStorageOps(testDir)
        settingsState = MutableStateFlow(
            AppSettings(
                saveLocationMode = SaveLocationMode.REMEMBER_LOCATION,
                multiConnectionEnabled = true,
                multiConnectionCount = 4,
            ),
        )
        settings = SettingsRepository(context, settingsState)
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        stagingRoot = File(testDir, "staging").apply { mkdirs() }
        publisher = OutputPublisher(context, settings, repository.publicationStore, ops)
        diagStore = DiagnosticStore(File(testDir, "diag"), scope)
        credStore = ResumeCredentialStore(File(testDir, "creds"), TestCipherProvider())
    }

    @After
    fun teardown() {
        scope.cancel()
        database.close()
        testDir.deleteRecursively()
    }

    private fun awaitCondition(timeoutMs: Long = 10_000L, predicate: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (predicate()) return true
            Thread.sleep(25)
        }
        return predicate()
    }

    @Test
    fun fallbackEngineDeduplicatesCandidatesAndPrefersNewestSignedUrlAndExcludesRejected() {
        val engine = FallbackEngine(context, "task-dedupe", "https://page.example.com/watch")
        val cOld = MediaCandidate(
            candidateId = "mc_old",
            canonicalIdentity = "cdn.example.com/v1",
            currentUrl = "https://cdn.example.com/v1.mp4?token=old",
            kind = CandidateKind.DIRECT,
            firstSeen = 10.0,
            lastSeen = 12.0,
            userStarted = true,
            primaryPlayer = true,
            rankScore = 80.0,
        )
        val cNew = cOld.copy(
            candidateId = "mc_new",
            currentUrl = "https://cdn.example.com/v1.mp4?token=new",
            lastSeen = 25.0,
        )
        val cBackup = MediaCandidate(
            candidateId = "mc_backup",
            canonicalIdentity = "cdn2.example.com/hls",
            currentUrl = "https://cdn2.example.com/master.m3u8",
            kind = CandidateKind.HLS,
            firstSeen = 11.0,
            lastSeen = 20.0,
            userStarted = true,
            rankScore = 70.0,
        )
        val cRejected = MediaCandidate(
            candidateId = "mc_rej",
            canonicalIdentity = "cdn3.example.com/bad",
            currentUrl = "https://cdn3.example.com/bad.mp4",
            kind = CandidateKind.DIRECT,
            lifecycle = CandidateLifecycle.REJECTED,
            rankScore = 95.0,
        )

        val order = engine.buildDeduplicatedCandidateOrder("mc_old", listOf(cOld, cNew, cBackup, cRejected), now = 30.0)
        assertFalse(order.contains("mc_rej"))
        assertFalse(order.contains("mc_old"))
        assertEquals(listOf("mc_new", "mc_backup"), order)
    }

    @Test
    fun failoverIsolatesCandidateStagingAndHeadersAndPreflightFailureIsNonfatal() {
        val executedUrls = CopyOnWriteArrayList<String>()
        val executedDirs = CopyOnWriteArrayList<File>()
        val executedCookies = CopyOnWriteArrayList<String>()

        val cand1 = HandoffBundle(
            taskId = "t1",
            candidateId = "c1",
            mediaUrl = "https://cdn1.example.com/stream.m3u8",
            mediaKind = CandidateKind.HLS,
            userAgent = "UA1",
            referer = "https://page.example.com/watch",
            headers = mapOf("Cookie" to "sid=cand1", "User-Agent" to "UA1", "Referer" to "https://page.example.com/watch"),
            scopedTransferHeaders = mapOf("Cookie" to "sid=cand1", "User-Agent" to "UA1", "Referer" to "https://page.example.com/watch"),
        )
        val cand2 = HandoffBundle(
            taskId = "t1",
            candidateId = "c2",
            mediaUrl = "https://cdn2.example.com/video.mp4",
            mediaKind = CandidateKind.DIRECT,
            userAgent = "UA2",
            referer = "https://page.example.com/watch",
            headers = mapOf("Cookie" to "sid=cand2", "User-Agent" to "UA2", "Referer" to "https://page.example.com/watch"),
            scopedTransferHeaders = mapOf("Cookie" to "sid=cand2", "User-Agent" to "UA2", "Referer" to "https://page.example.com/watch"),
        )

        val manager = VrkaDownloadManager(
            context = context,
            settingsRepository = settings,
            scope = scope,
            customStore = repository.jobPersistence,
            customPublisher = publisher,
            customRepository = repository,
            customStagingRoot = stagingRoot,
            autoRecoverOnInit = false,
            runtimeInitOverride = {},
            customDownloadExecutor = { job, dir ->
                val resolved = job.request.resolvedMediaUrl ?: job.request.url
                if (resolved == "https://page.example.com/watch") {
                    throw DownloadExecutionException(
                        message = "Unable to extract video",
                        exitCode = 1,
                        outputTail = listOf("WARNING: [generic] Falling back", "ERROR: Unable to extract video"),
                        transferStarted = false,
                    )
                }
                executedUrls.add(resolved)
                executedDirs.add(dir)
                executedCookies.add(job.request.resolvedHeaders["Cookie"].orEmpty())
                if (resolved == cand1.mediaUrl) {
                    File(dir, "media.mp4.part").writeBytes(ByteArray(256) { 1 })
                    throw DownloadExecutionException(
                        message = "Endpoint probe returned HTTP 403",
                        exitCode = 1,
                        outputTail = listOf("ERROR: Endpoint probe returned HTTP 403"),
                        transferStarted = false,
                    )
                }
                assertFalse("Candidate 1 partial files must not exist in Candidate 2 staging dir", File(dir, "media.mp4.part").exists())
                val out = File(dir, "media.mp4").apply { writeBytes(byteArrayOf(7, 8, 9, 10)) }
                listOf(out)
            },
            customFallbackExecutor = {
                FallbackResult.Success(bundle = cand1, candidates = listOf(cand1, cand2))
            },
            streamValidationOverride = { _, _ -> },
            customDiagnosticStore = diagStore,
            customResumeCredentialStore = credStore,
        )

        val res = manager.enqueue(
            DownloadRequest(url = "https://page.example.com/watch", mode = MediaMode.VIDEO),
            estimate = com.mvrk.vrka.SizeEstimate.unavailable("preflight timed out"),
        )
        val jobId = (res as EnqueueResult.Accepted).jobId
        assertTrue(awaitCondition { manager.jobs.value.first { it.id == jobId }.state == JobState.DONE })

        assertEquals(listOf(cand1.mediaUrl, cand2.mediaUrl), executedUrls.toList())
        assertEquals(listOf("sid=cand1", "sid=cand2"), executedCookies.toList())
        assertNotEquals(executedDirs[0].canonicalPath, executedDirs[1].canonicalPath)
        assertFalse("Failed candidate 1 staging directory must be wiped cleanly", executedDirs[0].exists())
    }

    @Test
    fun noCandidateFailoverAfterPublicationHasStarted() {
        val candidateExecutions = AtomicInteger(0)
        ops.failInsert = true

        val cand1 = HandoffBundle(
            taskId = "t2",
            candidateId = "c1",
            mediaUrl = "https://cdn1.example.com/ok.mp4",
            mediaKind = CandidateKind.DIRECT,
        )
        val cand2 = HandoffBundle(
            taskId = "t2",
            candidateId = "c2",
            mediaUrl = "https://cdn2.example.com/backup.mp4",
            mediaKind = CandidateKind.DIRECT,
        )

        val manager = VrkaDownloadManager(
            context = context,
            settingsRepository = settings,
            scope = scope,
            customStore = repository.jobPersistence,
            customPublisher = publisher,
            customRepository = repository,
            customStagingRoot = stagingRoot,
            autoRecoverOnInit = false,
            runtimeInitOverride = {},
            customDownloadExecutor = { job, dir ->
                val resolved = job.request.resolvedMediaUrl ?: job.request.url
                if (resolved == "https://page.example.com/pubfail") {
                    throw DownloadExecutionException("Unable to extract video", 1, listOf("ERROR: Unable to extract video"), false)
                }
                candidateExecutions.incrementAndGet()
                val out = File(dir, "media.mp4").apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }
                listOf(out)
            },
            customFallbackExecutor = {
                FallbackResult.Success(bundle = cand1, candidates = listOf(cand1, cand2))
            },
            streamValidationOverride = { _, _ -> },
            customDiagnosticStore = diagStore,
            customResumeCredentialStore = credStore,
        )

        val jobId = (manager.enqueue(DownloadRequest(url = "https://page.example.com/pubfail", mode = MediaMode.VIDEO)) as EnqueueResult.Accepted).jobId
        assertTrue(awaitCondition { manager.jobs.value.first { it.id == jobId }.state == JobState.FAILED })
        assertEquals("Candidate failover must never happen after publishStarted=true", 1, candidateExecutions.get())
        val failed = manager.jobs.value.first { it.id == jobId }
        assertTrue(failed.publishStarted)
    }

    @Test
    fun postDiscoveryHttp403AndCloudflareProduceTruthfulQueueAndDiagnosticsWithoutMisleadingNoMediaOrExpiredLabel() {
        val cand = HandoffBundle(
            taskId = "t3",
            candidateId = "c1",
            mediaUrl = "https://cdn.example.com/protected.mp4",
            mediaKind = CandidateKind.DIRECT,
        )

        val manager = VrkaDownloadManager(
            context = context,
            settingsRepository = settings,
            scope = scope,
            customStore = repository.jobPersistence,
            customPublisher = publisher,
            customRepository = repository,
            customStagingRoot = stagingRoot,
            autoRecoverOnInit = false,
            runtimeInitOverride = {},
            customDownloadExecutor = { job, _ ->
                val resolved = job.request.resolvedMediaUrl ?: job.request.url
                if (resolved == "https://page.example.com/403") {
                    throw DownloadExecutionException("Unable to extract video", 1, listOf("ERROR: Unable to extract video"), false)
                }
                throw DownloadExecutionException(
                    message = "Endpoint probe returned HTTP 403",
                    exitCode = 1,
                    outputTail = listOf("Endpoint probe returned HTTP 403"),
                    transferStarted = false,
                )
            },
            customFallbackExecutor = {
                FallbackResult.Success(bundle = cand, candidates = listOf(cand))
            },
            streamValidationOverride = { _, _ -> },
            customDiagnosticStore = diagStore,
            customResumeCredentialStore = credStore,
        )

        val jobId = (manager.enqueue(DownloadRequest(url = "https://page.example.com/403", mode = MediaMode.VIDEO)) as EnqueueResult.Accepted).jobId
        assertTrue(awaitCondition { manager.jobs.value.first { it.id == jobId }.state == JobState.FAILED })

        val failedJob = manager.jobs.value.first { it.id == jobId }
        assertFalse(failedJob.detail.contains("could not find a media stream", ignoreCase = true))
        assertFalse(failedJob.detail.contains("Expired link", ignoreCase = true))
        assertEquals(context.getString(R.string.failure_http_forbidden_title), friendlyFailureTitle(context, failedJob))
        assertEquals(context.getString(R.string.failure_http_forbidden_detail), friendlyFailureDetail(context, failedJob))

        assertTrue(awaitCondition { diagStore.entries.value.any { it.jobId == jobId } })
        val diagEntry = diagStore.entries.value.first { it.jobId == jobId }
        assertEquals(FailureCategory.HTTP.name, diagEntry.failureCategory)
        assertNotEquals("Expired link", diagEntry.summary)
        assertEquals(
            context.getString(R.string.diag_reason_http_forbidden),
            ResumeFailureFormatter.localizeSummary(context, diagEntry.summary),
        )

        // Second scenario: Cloudflare verification challenge after candidate acquisition
        val cfCand = cand.copy(mediaUrl = "https://cdn.example.com/cf.mp4")
        val cfManager = VrkaDownloadManager(
            context = context,
            settingsRepository = settings,
            scope = scope,
            customStore = repository.jobPersistence,
            customPublisher = publisher,
            customRepository = repository,
            customStagingRoot = stagingRoot,
            autoRecoverOnInit = false,
            runtimeInitOverride = {},
            customDownloadExecutor = { job, _ ->
                val resolved = job.request.resolvedMediaUrl ?: job.request.url
                if (resolved == "https://page.example.com/cf") {
                    throw DownloadExecutionException("Unable to extract video", 1, listOf("ERROR: Unable to extract video"), false)
                }
                throw DownloadExecutionException("Cloudflare cf-mitigated: challenge (HTTP 403)", 1, emptyList(), false)
            },
            customFallbackExecutor = { FallbackResult.Success(bundle = cfCand, candidates = listOf(cfCand)) },
            streamValidationOverride = { _, _ -> },
            customDiagnosticStore = diagStore,
            customResumeCredentialStore = credStore,
        )
        val cfJobId = (cfManager.enqueue(DownloadRequest(url = "https://page.example.com/cf", mode = MediaMode.VIDEO)) as EnqueueResult.Accepted).jobId
        assertTrue(awaitCondition { cfManager.jobs.value.first { it.id == cfJobId }.state == JobState.FAILED })
        val cfJob = cfManager.jobs.value.first { it.id == cfJobId }
        assertEquals(context.getString(R.string.failure_verification_title), friendlyFailureTitle(context, cfJob))
        assertTrue(awaitCondition { diagStore.entries.value.any { it.jobId == cfJobId } })
        assertEquals(FailureCategory.CLOUDFLARE.name, diagStore.entries.value.first { it.jobId == cfJobId }.failureCategory)
    }
}
