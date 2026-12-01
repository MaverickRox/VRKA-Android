package com.mvrk.vrka.storage

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.mvrk.vrka.ActiveFallbackState
import com.mvrk.vrka.AppSettings
import com.mvrk.vrka.ChallengeSignal
import com.mvrk.vrka.DiagnosticStore
import com.mvrk.vrka.DownloadExecutionException
import com.mvrk.vrka.DownloadJob
import com.mvrk.vrka.DownloadRequest
import com.mvrk.vrka.EnqueueResult
import com.mvrk.vrka.FallbackOverlayPromptMode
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
import com.mvrk.vrka.engine.EngineDownloadState
import com.mvrk.vrka.engine.FailureCategory
import com.mvrk.vrka.engine.FallbackEngine
import com.mvrk.vrka.engine.FallbackResult
import com.mvrk.vrka.engine.MediaCandidate
import com.mvrk.vrka.engine.classifyDownloadError
import com.mvrk.vrka.friendlyFailureDetail
import com.mvrk.vrka.friendlyFailureTitle
import com.mvrk.vrka.resolveFallbackOverlayPromptMode
import com.mvrk.vrka.resolveFallbackOverlayStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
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
import java.security.SecureRandom
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class BrowserVerificationStateTest {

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
    private lateinit var settings: SettingsRepository
    private lateinit var scope: CoroutineScope
    private lateinit var stagingRoot: File
    private lateinit var publisher: OutputPublisher
    private lateinit var diagStore: DiagnosticStore
    private lateinit var credStore: ResumeCredentialStore

    @Before
    fun setup() {
        context = ApplicationProvider.getApplicationContext()
        testDir = File(context.cacheDir, "bf-verify-${System.nanoTime()}").apply { mkdirs() }
        database = Room.inMemoryDatabaseBuilder(context, VrkaDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        repository = RoomStorageRepository(database)
        ops = PublicationJournalRecoveryTest.TestPublicationStorageOps(testDir)
        settings = SettingsRepository(
            context,
            MutableStateFlow(AppSettings(saveLocationMode = SaveLocationMode.REMEMBER_LOCATION)),
        )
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
            Thread.sleep(20)
        }
        return predicate()
    }

    @Test
    fun challengeSignalMovesEngineToInteractionRequiredAndRecoversOnPlayableMedia() {
        val engine = FallbackEngine(context, "task-challenge", "https://page.example.com/watch")
        engine.prepareWaitingObservationForTest()
        assertEquals(EngineDownloadState.BROWSER_WAITING_FOR_MEDIA, engine.engineState.value)

        val signal = ChallengeSignal(
            url = "https://page.example.com/cdn-cgi/challenge",
            tabId = 1,
            statusCode = 403,
            reason = "cf_mitigated_challenge",
        )
        val firstTick = engine.evaluateObservationTick(
            challenge = signal,
            candidates = emptyList(),
            onlyWidgetShaped = false,
            elapsedSeconds = 2.0,
            maxWaitSeconds = 120.0,
        )
        assertEquals(FallbackEngine.ObservationTickOutcome.ContinueWaiting, firstTick)
        assertEquals(EngineDownloadState.BROWSER_INTERACTION_REQUIRED, engine.engineState.value)
        assertEquals(signal, engine.verificationChallenge.value)

        // Even if a sidebar widget candidate is present alongside the challenge, remain in interaction-required state.
        val widgetCandidate = MediaCandidate(
            candidateId = "mc_widget",
            canonicalIdentity = "widget.example.com/cam",
            currentUrl = "https://widget.example.com/12345.mp4",
            kind = CandidateKind.DIRECT,
        )
        val widgetTick = engine.evaluateObservationTick(
            challenge = signal,
            candidates = listOf(widgetCandidate),
            onlyWidgetShaped = true,
            elapsedSeconds = 5.0,
            maxWaitSeconds = 120.0,
        )
        assertEquals(FallbackEngine.ObservationTickOutcome.ContinueWaiting, widgetTick)
        assertEquals(EngineDownloadState.BROWSER_INTERACTION_REQUIRED, engine.engineState.value)
        assertNotNull(engine.verificationChallenge.value)

        // User completes verification and actual video stream arrives.
        val playableCandidate = MediaCandidate(
            candidateId = "mc_real",
            canonicalIdentity = "cdn.example.com/video",
            currentUrl = "https://cdn.example.com/master.m3u8",
            kind = CandidateKind.HLS,
            userStarted = true,
            primaryPlayer = true,
        )
        val recoveryTick = engine.evaluateObservationTick(
            challenge = signal,
            candidates = listOf(playableCandidate),
            onlyWidgetShaped = false,
            elapsedSeconds = 8.0,
            maxWaitSeconds = 120.0,
        )
        assertEquals(FallbackEngine.ObservationTickOutcome.ProceedToStabilize, recoveryTick)
        assertEquals(EngineDownloadState.BROWSER_STABILIZING_CANDIDATES, engine.engineState.value)
        assertNull(engine.verificationChallenge.value)
    }

    @Test
    fun verificationTimeoutReturnsVerificationIncompleteInsteadOfNoPlayableMedia() {
        val engine = FallbackEngine(context, "task-timeout", "https://page.example.com/watch")
        engine.prepareWaitingObservationForTest()
        val signal = ChallengeSignal(url = "https://page.example.com/turnstile", statusCode = 403, reason = "cf_mitigated")

        engine.evaluateObservationTick(challenge = signal, candidates = emptyList(), elapsedSeconds = 5.0, maxWaitSeconds = 120.0)
        val timeoutTick = engine.evaluateObservationTick(
            challenge = null, // Challenge stays remembered on engine until real media arrives
            candidates = emptyList(),
            elapsedSeconds = 121.0,
            maxWaitSeconds = 120.0,
        )
        assertTrue(timeoutTick is FallbackEngine.ObservationTickOutcome.TimedOut)
        val reason = (timeoutTick as FallbackEngine.ObservationTickOutcome.TimedOut).result.reason
        assertTrue(reason.contains("verification was not completed", ignoreCase = true))
        assertFalse(reason.contains("no playable media", ignoreCase = true))
        assertEquals(EngineDownloadState.FAILED, engine.engineState.value)
    }

    @Test
    fun overlayStatusPrioritizesVerificationPromptOverCountsAndRestoresNormalPrompts() {
        val verifyPrompt = context.getString(R.string.fallback_verification_required_prompt)
        val playPrompt = context.getString(R.string.fallback_press_play_prompt)
        val capturePrompt = context.getString(R.string.fallback_capturing_streams, 2)

        assertEquals(
            FallbackOverlayPromptMode.VERIFICATION_REQUIRED,
            resolveFallbackOverlayPromptMode(
                engineState = EngineDownloadState.BROWSER_INTERACTION_REQUIRED,
                candidateCount = 1, // Even with a sidebar widget counted, verification prompt must show
                hasVerificationChallenge = true,
            ),
        )
        assertEquals(
            verifyPrompt,
            resolveFallbackOverlayStatus(
                context = context,
                engineState = EngineDownloadState.BROWSER_INTERACTION_REQUIRED,
                candidateCount = 1,
                hasVerificationChallenge = true,
            ),
        )
        assertEquals(
            capturePrompt,
            resolveFallbackOverlayStatus(
                context = context,
                engineState = EngineDownloadState.BROWSER_STABILIZING_CANDIDATES,
                candidateCount = 2,
                hasVerificationChallenge = false,
            ),
        )
        assertEquals(
            playPrompt,
            resolveFallbackOverlayStatus(
                context = context,
                engineState = EngineDownloadState.BROWSER_WAITING_FOR_MEDIA,
                candidateCount = 0,
                hasVerificationChallenge = false,
            ),
        )
    }

    @Test
    fun silentDiscoveryEscalatesImmediatelyWhenVerificationInteractionIsRequired() {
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
        )
        val jobId = UUID.randomUUID().toString()
        val engine = FallbackEngine(context, jobId, "https://page.example.com/watch")
        engine.prepareWaitingObservationForTest()
        val job = DownloadJob(
            id = jobId,
            request = DownloadRequest(url = "https://page.example.com/watch", mode = MediaMode.VIDEO),
            state = JobState.BROWSER_FALLBACK,
        )
        manager.setActiveFallbackForTest(ActiveFallbackState(jobId, job, engine, isVisible = false))
        val observerJob = manager.observeVerificationEscalation(jobId, engine)

        try {
            assertFalse(manager.activeFallback.value!!.isVisible)
            engine.evaluateObservationTick(
                challenge = ChallengeSignal(url = "https://page.example.com/challenge", statusCode = 403),
                candidates = emptyList(),
                elapsedSeconds = 1.0,
                maxWaitSeconds = 120.0,
            )
            assertTrue(
                "Silent Tier-2 fallback overlay must escalate to visible on BROWSER_INTERACTION_REQUIRED",
                awaitCondition { manager.activeFallback.value?.isVisible == true },
            )
        } finally {
            observerJob.cancel()
            manager.setActiveFallbackForTest(null)
        }
    }

    @Test
    fun verificationIncompleteFailureReportsSiteVerificationInsteadOfNoMediaInQueueAndDiagnostics() {
        val verificationFailureReason = "Site verification was not completed in the browser window within 120s"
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
            customDownloadExecutor = { _, _ ->
                throw DownloadExecutionException(
                    message = "HTTP Error 403: Forbidden",
                    exitCode = 1,
                    outputTail = listOf("ERROR: Unable to download webpage: HTTP Error 403: Forbidden"),
                    transferStarted = false,
                )
            },
            customFallbackExecutor = {
                FallbackResult.Failed(verificationFailureReason)
            },
            streamValidationOverride = { _, _ -> },
            customDiagnosticStore = diagStore,
            customResumeCredentialStore = credStore,
        )

        val res = manager.enqueue(
            DownloadRequest(url = "https://page.example.com/watch", mode = MediaMode.VIDEO),
            estimate = com.mvrk.vrka.SizeEstimate.unavailable("preflight skipped"),
        )
        val jobId = (res as EnqueueResult.Accepted).jobId
        assertTrue(awaitCondition { manager.jobs.value.first { it.id == jobId }.state == JobState.FAILED })

        val failedJob = manager.jobs.value.first { it.id == jobId }
        assertEquals("Site verification required", failedJob.detail)
        assertEquals("Site verification required", friendlyFailureTitle(context, failedJob))
        assertEquals(context.getString(R.string.failure_verification_detail), friendlyFailureDetail(context, failedJob))
        assertFalse(failedJob.detail.contains("could not find", ignoreCase = true))
        assertFalse(friendlyFailureTitle(context, failedJob).contains("downloadable format", ignoreCase = true))

        assertEquals(FailureCategory.CLOUDFLARE, classifyDownloadError(verificationFailureReason))
        assertEquals(
            "Site verification required",
            ResumeFailureFormatter.formatSummary(verificationFailureReason, isResumeContext = false),
        )

        assertTrue(awaitCondition { diagStore.entries.value.any { it.jobId == jobId } })
        val diagEntry = diagStore.entries.value.first { it.jobId == jobId }
        assertEquals(FailureCategory.CLOUDFLARE.name, diagEntry.failureCategory)
        assertEquals("Site verification required", diagEntry.summary)
        assertEquals(DiagnosticStore.BROWSER_FALLBACK_METHOD, diagEntry.acquisitionMethod)
    }
}
