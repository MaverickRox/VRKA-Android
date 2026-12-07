/**
 * Automatic browser fallback orchestrator.
 *
 * Runs the bounded observation loop, performs deterministic candidate ranking,
 * and produces a [HandoffBundle] for the downloader to resume the same logical task.
 */
package com.mvrk.vrka.engine

import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.mvrk.vrka.ChallengeSignal
import com.mvrk.vrka.HeaderValidation
import com.mvrk.vrka.GeckoRuntimeManager
import com.mvrk.vrka.NetworkTargetPolicy
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import org.mozilla.geckoview.GeckoResult
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.GeckoSessionSettings
import org.mozilla.geckoview.WebExtension
import org.mozilla.geckoview.WebRequestError
import java.io.File
import java.net.InetAddress
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Configuration for the fallback observation loop.
 */
data class FallbackConfig(
    /** Maximum total seconds to wait for user interaction and media discovery (120s design maximum). */
    val interactionWaitSeconds: Double = 120.0,
    /** Maximum total seconds to wait for candidate stabilization. */
    val stabilizationWaitSeconds: Double = 12.0,
    /** Maximum number of candidate handoff attempts before failing. */
    val maxHandoffAttempts: Int = 3,
    /** Interval between observation polls (ms). */
    val pollIntervalMs: Long = 1000L,
    /** Seconds to delay after uBlock installation before navigating (superseded by deterministic ensureExtensionsReady gate). */
    val contentBlockingWarmupSeconds: Double = 0.0,
    /** Reserved exclusively for JVM mock-server unit tests using loopback 127.0.0.1. */
    val allowLoopbackForTest: Boolean = false,
)

/** Result of the fallback engine execution. */
sealed class FallbackResult {
    data class Success(
        val bundle: HandoffBundle,
        val candidates: List<HandoffBundle> = listOf(bundle),
    ) : FallbackResult()
    data class Failed(val reason: String) : FallbackResult()
    data object Cancelled : FallbackResult()
}

data class CandidateDestinationPrompt(
    val origin: String,
    val host: String,
    val isPrivateOrLocal: Boolean,
    val hasCredentials: Boolean,
)

data class CandidateConfirmationDecision(
    val allowCandidate: Boolean,
    val allowPrivateHostOnce: Boolean = false,
    val allowCredentialsCrossOrigin: Boolean = false,
)

/**
 * Per-task browser fallback orchestrator.
 *
 * Manages the full GeckoView lifecycle for one download task:
 * 1. Lazy GeckoView initialization
 * 2. uBlock warmup gate
 * 3. Page navigation
 * 4. Network/media observation via media-detector WebExtension
 * 5. Candidate collection into CandidateStore
 * 6. Bounded stabilization loop with widget-cluster avoidance
 * 7. Deterministic ranking via EngineCandidateRanker
 * 8. HandoffBundle construction & validation probe
 * 9. Cleanup
 */
class FallbackEngine(
    private val context: Context,
    val taskId: String,
    val targetUrl: String,
    private val config: FallbackConfig = FallbackConfig(),
    initialApprovedPrivateHosts: Set<String> = emptySet(),
    private val dnsResolver: (String) -> List<InetAddress> = { InetAddress.getAllByName(it).toList() },
    private val candidateConfirmationHandler: (suspend (CandidateDestinationPrompt) -> CandidateConfirmationDecision)? = null,
    private val onPrivateHostApproved: ((String) -> Unit)? = null,
) {
    private val store = CandidateStore()
    private val ranker = EngineCandidateRanker()
    private val stateMachine = EngineStateMachine(taskId, state = EngineDownloadState.DIRECT_FAILED_ELIGIBLE_FOR_FALLBACK)
    private val cancelled = AtomicBoolean(false)
    private val sessionRegistered = AtomicBoolean(false)
    private val overlayAttached = AtomicBoolean(false)
    private val approvedPrivateHosts = initialApprovedPrivateHosts.toMutableSet()

    private val _engineState = MutableStateFlow(EngineDownloadState.DIRECT_FAILED_ELIGIBLE_FOR_FALLBACK)
    val engineState: StateFlow<EngineDownloadState> = _engineState.asStateFlow()

    private val _candidateCount = MutableStateFlow(0)
    val candidateCount: StateFlow<Int> = _candidateCount.asStateFlow()

    private val _activeSession = MutableStateFlow<GeckoSession?>(null)
    val activeSession: StateFlow<GeckoSession?> = _activeSession.asStateFlow()

    private val _verificationChallenge = MutableStateFlow<ChallengeSignal?>(null)
    val verificationChallenge: StateFlow<ChallengeSignal?> = _verificationChallenge.asStateFlow()

    private val _pendingCandidateConfirmation = MutableStateFlow<CandidateDestinationPrompt?>(null)
    val pendingCandidateConfirmation: StateFlow<CandidateDestinationPrompt?> = _pendingCandidateConfirmation.asStateFlow()

    @Volatile
    private var pendingConfirmationDeferred: CompletableDeferred<CandidateConfirmationDecision>? = null

    internal fun setOverlayAttached(attached: Boolean) {
        overlayAttached.set(attached)
    }

    fun respondToCandidateConfirmation(
        allowCandidate: Boolean,
        allowCredentialsCrossOrigin: Boolean = false,
    ) {
        val prompt = _pendingCandidateConfirmation.value
        _pendingCandidateConfirmation.value = null
        val decision = CandidateConfirmationDecision(
            allowCandidate = allowCandidate,
            allowPrivateHostOnce = allowCandidate && prompt?.isPrivateOrLocal == true,
            allowCredentialsCrossOrigin = allowCandidate && allowCredentialsCrossOrigin,
        )
        pendingConfirmationDeferred?.complete(decision)
        pendingConfirmationDeferred = null
    }

    internal sealed interface ObservationTickOutcome {
        data object ContinueWaiting : ObservationTickOutcome
        data object ProceedToStabilize : ObservationTickOutcome
        data class TimedOut(val result: FallbackResult.Failed) : ObservationTickOutcome
    }

    internal fun prepareWaitingObservationForTest() {
        _verificationChallenge.value = null
        if (_engineState.value == EngineDownloadState.DIRECT_FAILED_ELIGIBLE_FOR_FALLBACK) {
            transition(EngineDownloadState.BROWSER_STARTING)
        }
        if (_engineState.value == EngineDownloadState.BROWSER_STARTING) {
            transition(EngineDownloadState.BROWSER_WAITING_FOR_MEDIA)
        }
    }

    /**
     * Evaluates one polling tick of challenge signals and discovered candidates.
     * Prioritizes user-driven verification prompts while no playable non-widget
     * media has arrived, and returns to candidate stabilization as soon as real
     * media streams are observed.
     */
    internal fun evaluateObservationTick(
        challenge: ChallengeSignal?,
        candidates: List<MediaCandidate> = store.values(),
        onlyWidgetShaped: Boolean = candidates.isNotEmpty() && store.storeOnlyWidgetShaped(),
        elapsedSeconds: Double = 0.0,
        maxWaitSeconds: Double = config.interactionWaitSeconds,
    ): ObservationTickOutcome {
        val hasPlayableMedia = candidates.isNotEmpty() && !onlyWidgetShaped
        if (hasPlayableMedia) {
            if (_verificationChallenge.value != null) {
                _verificationChallenge.value = null
            }
            transition(EngineDownloadState.BROWSER_STABILIZING_CANDIDATES)
            return ObservationTickOutcome.ProceedToStabilize
        }

        if (challenge != null || _verificationChallenge.value != null) {
            if (challenge != null) {
                _verificationChallenge.value = challenge
            }
            transition(EngineDownloadState.BROWSER_INTERACTION_REQUIRED)
            if (elapsedSeconds > maxWaitSeconds) {
                transition(EngineDownloadState.FAILED)
                return ObservationTickOutcome.TimedOut(
                    FallbackResult.Failed(
                        "Site verification was not completed in the browser window within ${maxWaitSeconds.toInt()}s"
                    )
                )
            }
            return ObservationTickOutcome.ContinueWaiting
        }

        if (onlyWidgetShaped) {
            if (elapsedSeconds > maxWaitSeconds) {
                transition(EngineDownloadState.FAILED)
                return ObservationTickOutcome.TimedOut(
                    FallbackResult.Failed(
                        "The requested media did not appear: only sidebar/live-widget streams were observed. Select the server and press Play in the browser window, then try again."
                    )
                )
            }
            transition(EngineDownloadState.BROWSER_WAITING_FOR_MEDIA)
            return ObservationTickOutcome.ContinueWaiting
        }

        if (elapsedSeconds > maxWaitSeconds) {
            transition(EngineDownloadState.FAILED)
            return ObservationTickOutcome.TimedOut(
                FallbackResult.Failed(
                    "No playable media was observed in the fallback browser within ${maxWaitSeconds.toInt()}s"
                )
            )
        }
        return ObservationTickOutcome.ContinueWaiting
    }

    private val ingestedBridgeCandidateIds = HashSet<String>()
    private var session: GeckoSession? = null
    @Volatile
    private var activePageTitle: String = ""
    @Volatile
    private var lastNavigationUrl: String = ""

    /** Cancel the fallback operation. Thread-safe. */
    fun cancel() {
        cancelled.set(true)
        cleanup()
    }

    /**
     * Execute the browser fallback pipeline.
     *
     * Must be called from a coroutine on Dispatchers.IO or equivalent.
     * Returns a [FallbackResult] representing success, failure, or cancellation.
     */
    suspend fun execute(): FallbackResult {
        try {
            val result = doExecute()
            if (result !is FallbackResult.Success) {
                cleanup()
            }
            return result
        } catch (t: Throwable) {
            cleanup()
            throw t
        }
    }

    private suspend fun doExecute(): FallbackResult {
        checkCancelled()

        // Phase 1: Initialize GeckoView and verify extensions via deterministic readiness gate
        transition(EngineDownloadState.BROWSER_STARTING)
        val runtimeManager = GeckoRuntimeManager.getInstance(context)

        // Semantic readiness gate: Fallback must NOT navigate to the target URL until the
        // required uBlock and Media Detector initialization has completed and permissions
        // in private browsing are active.
        val extensionsReady = runtimeManager.ensureExtensionsReady(timeoutMs = 15000L)
        if (!extensionsReady || !runtimeManager.uBlockActive.value) {
            transition(EngineDownloadState.FAILED)
            return FallbackResult.Failed(
                "Content blocking (uBlock Origin) failed to initialize within deadline. Fallback aborted to prevent exposure to advertisements."
            )
        }
        checkCancelled()

        // Phase 2: Create task-scoped session and navigate
        val geckoSession = withContext(Dispatchers.Main) {
            val newSession = GeckoSession(
                GeckoSessionSettings.Builder()
                    .usePrivateMode(true)  // Task-scoped isolation
                    .useTrackingProtection(true)
                    .build()
            )
            setupObservation(newSession, runtimeManager)
            newSession.open(runtimeManager.runtime)
            session = newSession
            _activeSession.value = newSession
            runtimeManager.browserSessionOpened(taskId)
            sessionRegistered.set(true)
            newSession
        }
        checkCancelled()

        transition(EngineDownloadState.BROWSER_WAITING_FOR_MEDIA)
        _verificationChallenge.value = null
        runtimeManager.mediaBridge.clearChallengeSignal()

        // Navigate to target URL
        withContext(Dispatchers.Main) {
            geckoSession.loadUri(targetUrl)
        }

        // Phase 3: Bounded observation loop
        val observationStart = System.nanoTime() / 1_000_000_000.0
        val maxWaitSeconds = config.interactionWaitSeconds
        var firstCandidateSeen: Double? = null

        while (!cancelled.get()) {
            delay(config.pollIntervalMs)
            checkCancelled()

            // Collect incoming media events from WebExtension bridge → CandidateStore
            collectFromBridge(runtimeManager)

            val now = System.nanoTime() / 1_000_000_000.0
            val elapsed2 = now - observationStart
            val candidates = store.values()
            _candidateCount.value = candidates.size
            val onlyWidgetShaped = candidates.isNotEmpty() && store.storeOnlyWidgetShaped()
            val challenge = runtimeManager.mediaBridge.challengeSignal.value

            when (
                val tick = evaluateObservationTick(
                    challenge = challenge,
                    candidates = candidates,
                    onlyWidgetShaped = onlyWidgetShaped,
                    elapsedSeconds = elapsed2,
                    maxWaitSeconds = maxWaitSeconds,
                )
            ) {
                ObservationTickOutcome.ContinueWaiting -> continue
                is ObservationTickOutcome.TimedOut -> return tick.result
                ObservationTickOutcome.ProceedToStabilize -> {
                    runtimeManager.mediaBridge.clearChallengeSignal()
                }
            }

            if (firstCandidateSeen == null) {
                firstCandidateSeen = now
            }

            // Candidates exist — rank and stabilize
            val decision = ranker.decide(candidates, now)

            val stabilizationElapsed = now - firstCandidateSeen

            if (decision.selectedCandidateId != null) {
                // Clear winner — proceed to handoff
                return attemptHandoff(decision.selectedCandidateId, now)
            }

            if (decision.waitSeconds > 0 && stabilizationElapsed < config.stabilizationWaitSeconds && elapsed2 < maxWaitSeconds) {
                // Still stabilizing within bounded stabilization window
                continue
            }

            // Stabilization window finished — take the best available candidate with viable score
            val viableCandidates = decision.ranked.filter { it.score >= 20.0 }
            if (viableCandidates.isNotEmpty() && stabilizationElapsed >= config.stabilizationWaitSeconds) {
                val bestId = viableCandidates[0].candidateId
                return attemptHandoff(bestId, now)
            }

            if (elapsed2 > maxWaitSeconds) {
                transition(EngineDownloadState.FAILED)
                return FallbackResult.Failed(
                    "Candidate stabilization timed out after ${maxWaitSeconds.toInt()}s"
                )
            }
        }

        return FallbackResult.Cancelled
    }

    /**
     * Attempt handoff for ranked candidates with validation probe.
     *
     * Implements the multi-candidate retry loop (up to maxHandoffAttempts).
     * Each candidate is probed with yt-dlp --simulate before committing.
     * Failed/expired candidates fall through to the next ranked candidate.
     */
    private suspend fun attemptHandoff(
        initialCandidateId: String,
        now: Double,
    ): FallbackResult {
        checkCancelled()

        // Build deduplicated non-rejected candidate order while preferring newest signed URLs
        val candidateOrder = buildDeduplicatedCandidateOrder(
            initialCandidateId = initialCandidateId,
            candidates = store.values(),
            now = now,
        )

        val candidateBundles = LinkedHashMap<String, HandoffBundle>()
        for (candidateId in candidateOrder) {
            val candidate = store.get(candidateId) ?: continue
            if (candidate.lifecycle == CandidateLifecycle.REJECTED) continue
            candidateBundles[candidateId] = buildHandoffBundle(candidate)
        }

        val maxProbes = candidateOrder.size.coerceAtMost(config.maxHandoffAttempts)
        val egressRejectedIds = HashSet<String>()
        val policyApprovedBundles = LinkedHashMap<String, HandoffBundle>()

        for (attempt in 0 until maxProbes) {
            val candidateId = candidateOrder[attempt]
            checkCancelled()

            val rawBundle = candidateBundles[candidateId] ?: continue
            val policyOutcome = enforceCandidateEgressAndCredentials(rawBundle)
            if (policyOutcome == null) {
                egressRejectedIds += candidateId
                store.markHandoff(candidateId, success = false)
                continue
            }
            val bundle = policyOutcome
            policyApprovedBundles[candidateId] = bundle
            store.select(candidateId)

            transition(EngineDownloadState.HANDOFF_PREPARING)
            transition(EngineDownloadState.HANDOFF_VALIDATING)

            // Probe candidate with yt-dlp --simulate (getInfo)
            val probeOk = validateCandidateProbe(bundle)
            if (probeOk) {
                store.markHandoff(candidateId, success = true)
                transition(EngineDownloadState.DOWNLOADER_RESUMED)
                val remainingApproved = candidateOrder.filterNot { it in egressRejectedIds }.mapNotNull {
                    policyApprovedBundles[it] ?: candidateBundles[it]
                }
                val ordered = buildFailoverList(primary = bundle, allBundles = remainingApproved)
                return FallbackResult.Success(bundle = ordered.first(), candidates = ordered)
            }

            // Probe failed — keep candidate available for downloader failover if other candidates also fail probe
            store.markHandoff(candidateId, success = false)
            Log.w(TAG, "[AUDIT] Validation Result: PROBE FAILED for candidate $candidateId (attempt ${attempt + 1})")

            if (attempt + 1 < maxProbes) {
                transition(EngineDownloadState.FALLBACK_RECOVERING)
            }
        }

        // Only consider candidates that PASSED network egress policy for downloader failover.
        val eligibleBundles = candidateOrder
            .filterNot { it in egressRejectedIds }
            .mapNotNull { candidateId ->
                policyApprovedBundles[candidateId] ?: candidateBundles[candidateId]?.let { b ->
                    runBlocking { enforceCandidateEgressAndCredentials(b) }
                }
            }
        if (eligibleBundles.isNotEmpty()) {
            val primary = eligibleBundles.first()
            Log.w(TAG, "All candidate probes failed; proceeding with ${eligibleBundles.size} policy-approved candidate(s), top=${primary.candidateId}")
            store.select(primary.candidateId)
            transition(EngineDownloadState.DOWNLOADER_RESUMED)
            val ordered = buildFailoverList(primary = primary, allBundles = eligibleBundles)
            return FallbackResult.Success(bundle = ordered.first(), candidates = ordered)
        }

        transition(EngineDownloadState.FAILED)
        return FallbackResult.Failed(
            if (egressRejectedIds.isNotEmpty()) {
                "Blocked browser-discovered destination by network egress policy."
            } else {
                "All ${minOf(candidateOrder.size, config.maxHandoffAttempts)} candidate handoff attempts failed validation"
            }
        )
    }

    internal suspend fun enforceCandidateEgressAndCredentials(bundle: HandoffBundle): HandoffBundle? {
        val host = safeHost(bundle.mediaUrl).lowercase()
        val hasSensitiveCreds = bundle.headers.keys.any { HeaderValidation.isSensitiveHeader(it) } ||
            bundle.cookies.isNotEmpty()
        val resolvedOk = runCatching {
            NetworkTargetPolicy.validateAndResolve(
                rawUrl = bundle.mediaUrl,
                resolver = dnsResolver,
                allowLoopback = config.allowLoopbackForTest,
                allowedPrivateHosts = approvedPrivateHosts,
            )
            true
        }.getOrElse { false }

        if (!resolvedOk) {
            if (!NetworkTargetPolicy.isPrivateOrLanOverrideEligible(bundle.mediaUrl, dnsResolver)) {
                return null
            }
            val prompt = CandidateDestinationPrompt(
                origin = HeaderValidation.originOf(bundle.mediaUrl) ?: host,
                host = host,
                isPrivateOrLocal = true,
                hasCredentials = hasSensitiveCreds,
            )
            val decision = promptCandidateConfirmation(prompt)
            if (decision == null || !decision.allowCandidate || !decision.allowPrivateHostOnce) {
                return null
            }
            approvedPrivateHosts += host
            onPrivateHostApproved?.invoke(host)
        }

        val pageOrigin = HeaderValidation.originOf(targetUrl)
        val candidateOrigin = HeaderValidation.originOf(bundle.mediaUrl)
        val isCrossOrigin = pageOrigin != null && candidateOrigin != null &&
            !pageOrigin.equals(candidateOrigin, ignoreCase = true)

        if (!isCrossOrigin || !hasSensitiveCreds) {
            return bundle
        }

        val prompt = CandidateDestinationPrompt(
            origin = candidateOrigin,
            host = host,
            isPrivateOrLocal = false,
            hasCredentials = true,
        )
        val decision = promptCandidateConfirmation(prompt)
        return when {
            decision != null && !decision.allowCandidate -> null
            decision != null && decision.allowCredentialsCrossOrigin -> bundle
            else -> stripSensitiveCredentialsFromBundle(bundle)
        }
    }

    private suspend fun promptCandidateConfirmation(
        prompt: CandidateDestinationPrompt,
    ): CandidateConfirmationDecision? {
        candidateConfirmationHandler?.let { handler ->
            return handler.invoke(prompt)
        }
        if (!overlayAttached.get()) {
            return null
        }
        val deferred = CompletableDeferred<CandidateConfirmationDecision>()
        pendingConfirmationDeferred = deferred
        _pendingCandidateConfirmation.value = prompt
        return try {
            withTimeoutOrNull(45_000L) { deferred.await() }
        } finally {
            _pendingCandidateConfirmation.value = null
            pendingConfirmationDeferred = null
        }
    }

    private fun stripSensitiveCredentialsFromBundle(bundle: HandoffBundle): HandoffBundle {
        val cleanHeaders = bundle.headers.filterKeys { !HeaderValidation.isSensitiveHeader(it) }
        val cleanScoped = bundle.scopedTransferHeaders.filterKeys { !HeaderValidation.isSensitiveHeader(it) }
        return bundle.copy(
            cookies = emptyList(),
            headers = cleanHeaders,
            scopedTransferHeaders = cleanScoped,
        )
    }

    internal fun buildDeduplicatedCandidateOrder(
        initialCandidateId: String,
        candidates: List<MediaCandidate>,
        now: Double,
    ): List<String> {
        val ranked = ranker.decide(candidates, now).ranked
        val rawOrder = buildList {
            add(initialCandidateId)
            ranked.forEach { rc ->
                if (rc.candidateId != initialCandidateId) add(rc.candidateId)
            }
        }
        val byId = candidates.associateBy { it.candidateId }
        val seenUrls = LinkedHashSet<String>()
        val seenIdentities = LinkedHashMap<String, String>()
        val result = ArrayList<String>(rawOrder.size)
        for (id in rawOrder) {
            val c = byId[id] ?: continue
            if (c.lifecycle == CandidateLifecycle.REJECTED) continue
            if (!seenUrls.add(c.currentUrl)) continue
            val existingForIdentity = seenIdentities[c.canonicalIdentity]
            if (existingForIdentity != null) {
                val prev = byId[existingForIdentity]
                if (prev != null && c.lastSeen > prev.lastSeen) {
                    val idx = result.indexOf(existingForIdentity)
                    if (idx >= 0) result[idx] = id else result.add(id)
                    seenIdentities[c.canonicalIdentity] = id
                }
                continue
            }
            seenIdentities[c.canonicalIdentity] = id
            result.add(id)
        }
        return result.take(maxOf(config.maxHandoffAttempts, 3))
    }

    private fun buildFailoverList(
        primary: HandoffBundle,
        allBundles: Collection<HandoffBundle>,
    ): List<HandoffBundle> {
        val seen = LinkedHashSet<String>()
        val ordered = ArrayList<HandoffBundle>(config.maxHandoffAttempts.coerceAtLeast(1))
        if (seen.add(primary.mediaUrl)) ordered.add(primary)
        for (b in allBundles) {
            if (ordered.size >= maxOf(config.maxHandoffAttempts, 3)) break
            if (seen.add(b.mediaUrl)) ordered.add(b)
        }
        return ordered
    }

    /**
     * Validate a candidate via yt-dlp --simulate probe.
     *
     * Returns true if the candidate URL is reachable and extractable,
     * false if the probe fails (expired token, geo-block, DRM, etc.).
     */
    private fun validateCandidateProbe(bundle: HandoffBundle): Boolean {
        val cookieJarDir = File(context.noBackupFilesDir, "vrka-cookie-jars")
        val rawCookie = bundle.headers.entries
            .firstOrNull { it.key.equals("Cookie", ignoreCase = true) }
            ?.value
            ?.takeIf { !HeaderValidation.isPlaceholderOrBlankValue(it) }
        val scopedCookies = if (rawCookie != null) {
            com.mvrk.vrka.ScopedCookieJar.parseRawCookieHeader(bundle.mediaUrl, rawCookie)
        } else {
            emptyList()
        }
        return try {
            NetworkTargetPolicy.validateAndResolve(
                rawUrl = bundle.mediaUrl,
                resolver = dnsResolver,
                allowLoopback = config.allowLoopbackForTest,
                allowedPrivateHosts = approvedPrivateHosts,
            )
            com.mvrk.vrka.ScopedCookieJar.withScopedCookieJar(cookieJarDir, bundle.mediaUrl, scopedCookies) { jarFile ->
                com.mvrk.vrka.LoopbackEgressProxy(
                    resolver = dnsResolver,
                    allowLoopbackForTest = config.allowLoopbackForTest,
                    allowedPrivateHosts = approvedPrivateHosts,
                ).use { proxy ->
                    val request = com.yausername.youtubedl_android.YoutubeDLRequest(bundle.mediaUrl).apply {
                        addOption("--no-warnings")
                        addOption("--no-playlist")
                        addOption("--legacy-server-connect")
                        addOption("--extractor-args", "generic:impersonate")
                        val qjsPath = com.mvrk.vrka.DownloadRequestFactory.getQuickJsPath()
                        if (qjsPath != null) {
                            addOption("--js-runtimes", "quickjs:$qjsPath")
                        }
                        com.mvrk.vrka.DownloadRequestFactory.applyCacheDir(this)
                        addOption("--proxy", proxy.proxyUrl)
                        if (jarFile != null) {
                            addOption("--cookies", jarFile.absolutePath)
                        }
                        val ua = bundle.userAgent.ifBlank { com.mvrk.vrka.DownloadRequestFactory.DESKTOP_USER_AGENT }
                        addOption("--user-agent", ua)
                        if (bundle.referer.isNotBlank() &&
                            !(bundle.mediaUrl.startsWith("http://", ignoreCase = true) && bundle.referer.startsWith("https://", ignoreCase = true))
                        ) {
                            addOption("--referer", bundle.referer)
                        }
                        // Emit non-credential session headers only; never leak Cookie/Auth via global --add-header.
                        HeaderValidation.sanitizeHeaders(bundle.headers, allowedSessionOnly = true)
                            .entries
                            .filter {
                                !com.mvrk.vrka.HeaderValidation.isSensitiveHeader(it.key) &&
                                    !it.key.equals("User-Agent", true) &&
                                    !it.key.equals("Referer", true)
                            }
                            .take(12)
                            .forEach { (name, value) ->
                                addCommands(listOf("--add-header", "$name:$value"))
                            }
                    }
                    com.yausername.youtubedl_android.YoutubeDL.getInstance().getInfo(request)
                    true
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Candidate probe failed (${e.javaClass.simpleName})")
            false
        }
    }

    /**
     * Construct a HandoffBundle from a selected candidate.
     */
    private fun buildHandoffBundle(candidate: MediaCandidate): HandoffBundle {
        val candidateUa = candidate.requiredHeaders.entries
            .firstOrNull { it.key.equals("User-Agent", true) && !HeaderValidation.isPlaceholderOrBlankValue(it.value) }
            ?.value?.trim()
        val ua = candidateUa ?: com.mvrk.vrka.DownloadRequestFactory.DESKTOP_USER_AGENT
        val candidateReferer = candidate.requiredHeaders.entries
            .firstOrNull { it.key.equals("Referer", true) && !HeaderValidation.isPlaceholderOrBlankValue(it.value) }
            ?.value?.trim()
        val ref = candidateReferer ?: targetUrl
        val origin = candidate.requiredHeaders.entries
            .firstOrNull { it.key.equals("Origin", true) && !HeaderValidation.isPlaceholderOrBlankValue(it.value) }
            ?.value?.trim()
            .orEmpty()
        val computedWithheld = candidate.requiredHeaders.entries.count { (name, value) ->
            (!HeaderValidation.isAllowedSessionHeader(name) &&
                (HeaderValidation.isSensitiveHeader(name) || name.startsWith("x-", ignoreCase = true))) ||
                HeaderValidation.REDACTED_PLACEHOLDER.equals(value.trim(), ignoreCase = true)
        }
        val withheldHeaderCount = maxOf(candidate.withheldHeaderCount, computedWithheld)

        val scopedTransferHeaders = buildMap {
            val cleanObserved = HeaderValidation.sanitizeHeaders(
                headers = candidate.requiredHeaders,
                allowedSessionOnly = true,
                stripTransportControlledHeaders = true,
            )
            put("User-Agent", ua)
            if (ref.isNotBlank()) put("Referer", ref)
            if (origin.isNotBlank()) put("Origin", origin)
            putAll(cleanObserved)
        }

        val resolvedPageTitle = activePageTitle
            .ifBlank { candidate.pageTitle }
            .let {
                com.mvrk.vrka.GeckoMediaBridge.sanitizeTextField(
                    it,
                    com.mvrk.vrka.GeckoMediaBridge.MAX_TITLE_CHARS,
                )
            }

        return HandoffBundle(
            taskId = taskId,
            candidateId = candidate.candidateId,
            mediaUrl = candidate.currentUrl,
            mediaKind = candidate.kind,
            userAgent = ua,
            referer = ref,
            origin = origin,
            cookies = emptyList(), // Cookies are scoped per exact HTTPS origin via ScopedCookieJar (--cookies), never --add-header.
            headers = buildTransferHeaders(candidate, ua, ref, origin),
            expectedContentTypes = listOf(candidate.contentType),
            observedStatus = 0,
            observedContentType = candidate.responseContentType,
            expectedDurationSeconds = candidate.durationSeconds ?: 0.0,
            withheldHeaderCount = withheldHeaderCount,
            scopedTransferHeaders = scopedTransferHeaders,
            pageTitle = resolvedPageTitle,
        )
    }

    /**
     * Build the set of headers required for transfer.
     */
    private fun buildTransferHeaders(
        candidate: MediaCandidate,
        userAgent: String,
        referer: String,
        origin: String,
    ): Map<String, String> {
        return buildMap {
            if (!HeaderValidation.isPlaceholderOrBlankValue(userAgent)) put("User-Agent", userAgent.trim())
            if (!HeaderValidation.isPlaceholderOrBlankValue(referer)) put("Referer", referer.trim())
            if (!HeaderValidation.isPlaceholderOrBlankValue(origin)) put("Origin", origin.trim())

            // Preserve sanitized, allowed session headers without placeholders.
            putAll(
                HeaderValidation.sanitizeHeaders(
                    headers = candidate.requiredHeaders,
                    allowedSessionOnly = true,
                    stripTransportControlledHeaders = true,
                )
            )
        }
    }

    private fun extractOrigin(url: String): String {
        return try {
            val uri = java.net.URI(url)
            val port = if (uri.port > 0) ":${uri.port}" else ""
            "${uri.scheme}://${uri.host}$port"
        } catch (_: Exception) { "" }
    }

    /**
     * Set up media observation via the existing runtime-level media bridge.
     *
     * The media-detector WebExtension sends messages via sendNativeMessage("browser", ...),
     * which are received by GeckoRuntimeManager.mediaBridge (set as the runtime-level
     * MessageDelegate in initializeExtensions). We collect those candidates into our
     * CandidateStore by observing the mediaBridge's candidates flow.
     *
     * Additionally, set up navigation/progress delegates for popup blocking and
     * page load error handling.
     */
    private fun setupObservation(
        geckoSession: GeckoSession,
        runtimeManager: GeckoRuntimeManager,
    ) {
        // Clear the bridge for this new session
        runtimeManager.mediaBridge.clear()

        // Wire session-scoped message delegate for media-detector extension
        runtimeManager.mediaDetector?.let { detector ->
            geckoSession.webExtensionController.setMessageDelegate(detector, runtimeManager.mediaBridge, "browser")
        }

        geckoSession.contentDelegate = object : GeckoSession.ContentDelegate {
            override fun onTitleChange(session: GeckoSession, title: String?) {
                if (session === geckoSession) {
                    activePageTitle = com.mvrk.vrka.GeckoMediaBridge.sanitizeTextField(
                        title.orEmpty(),
                        com.mvrk.vrka.GeckoMediaBridge.MAX_TITLE_CHARS,
                    )
                }
            }
        }

        // Set up navigation/progress delegates for observation
        geckoSession.navigationDelegate = object : GeckoSession.NavigationDelegate {
            override fun onLocationChange(
                session: GeckoSession,
                url: String?,
                perms: MutableList<GeckoSession.PermissionDelegate.ContentPermission>,
                hasUserGesture: Boolean,
            ) {
                val nextUrl = url.orEmpty()
                if (nextUrl.isNotBlank() && nextUrl != lastNavigationUrl) {
                    lastNavigationUrl = nextUrl
                    activePageTitle = ""
                }
            }

            override fun onNewSession(
                session: GeckoSession,
                uri: String
            ): GeckoResult<GeckoSession>? {
                // Block popups (Desktop: NewWindowRequested.Handled = true — suppress popup without altering main session)
                Log.d(TAG, "Suppressed popup request for host=${safeHost(uri)}")
                return GeckoResult.fromValue(null)
            }

            override fun onLoadError(
                session: GeckoSession,
                uri: String?,
                error: WebRequestError
            ): GeckoResult<String>? {
                Log.w(TAG, "Fallback page load error: ${error.code}, host=${uri?.let { safeHost(it) }.orEmpty()}")
                return GeckoResult.fromValue(null)
            }
        }

        geckoSession.progressDelegate = object : GeckoSession.ProgressDelegate {
            override fun onPageStop(session: GeckoSession, success: Boolean) {
                if (!success) {
                    Log.w(TAG, "Fallback page load failed for task $taskId")
                }
            }
        }
    }

    /**
     * Collect candidates from the GeckoMediaBridge into the engine's CandidateStore.
     * Called periodically during the observation loop.
     */
    private fun collectFromBridge(runtimeManager: GeckoRuntimeManager) {
        val bridgeCandidates = runtimeManager.mediaBridge.candidates.value
        val now = System.nanoTime() / 1_000_000_000.0

        for (bridgeCandidate in bridgeCandidates) {
            if (!ingestedBridgeCandidateIds.add(bridgeCandidate.id)) {
                continue
            }
            val url = bridgeCandidate.url
            val mimeType = bridgeCandidate.mimeType
            val resolution = bridgeCandidate.resolution

            // Parse resolution into width/height if not directly provided
            val (parsedW, parsedH) = parseResolution(resolution)
            val width = bridgeCandidate.width ?: parsedW
            val height = bridgeCandidate.height ?: parsedH

            // Determine if this is a segment belonging to an active manifest
            val isSeg = isSegment(url, mimeType)
            val parentUrl = bridgeCandidate.pageUrl
            val segmentParent = if (isSeg && parentUrl.isNotBlank() && (parentUrl.contains(".m3u8") || parentUrl.contains(".mpd"))) {
                parentUrl
            } else {
                ""
            }

            val hintKind = when (bridgeCandidate.kind.uppercase()) {
                "HLS" -> CandidateKind.HLS
                "DASH" -> CandidateKind.DASH
                "VIDEO", "AUDIO" -> CandidateKind.DIRECT
                else -> null
            }

            val candidate = store.observe(
                url = url,
                contentType = mimeType,
                timestamp = now,
                segmentParentUrl = segmentParent,
                width = width,
                height = height,
                durationSeconds = bridgeCandidate.durationSeconds,
                playing = bridgeCandidate.playing,
                userStarted = bridgeCandidate.userStarted,
                primaryPlayer = bridgeCandidate.primaryPlayer,
                nuisanceScore = bridgeCandidate.nuisanceScore,
                requiredHeaders = bridgeCandidate.headers,
                withheldHeaderCount = bridgeCandidate.withheldHeaderCount,
                hintKind = hintKind,
                pageTitle = bridgeCandidate.title,
            )
            if (candidate != null) {
                candidate.requestCount = maxOf(candidate.requestCount, 2)
            }
        }
    }

    private fun parseResolution(resolution: String): Pair<Int?, Int?> {
        if (resolution.isBlank()) return null to null
        val match = Regex("(\\d+)x(\\d+)").find(resolution)
        return if (match != null) {
            match.groupValues[1].toIntOrNull() to match.groupValues[2].toIntOrNull()
        } else {
            val heightMatch = Regex("(\\d+)p").find(resolution)
            if (heightMatch != null) {
                val h = heightMatch.groupValues[1].toIntOrNull()
                if (h != null) ((h * 16 / 9)) to h else null to null
            } else null to null
        }
    }

    private fun safeHost(url: String): String =
        runCatching { java.net.URI(url).host }.getOrNull()?.take(253) ?: "unknown"

    private fun transition(target: EngineDownloadState) {
        try {
            stateMachine.transition(target)
            _engineState.value = target
        } catch (e: IllegalStateException) {
            Log.e(TAG, "Invalid state transition: ${e.message}")
        }
    }

    private fun checkCancelled() {
        if (cancelled.get()) throw CancellationException("Fallback cancelled for task $taskId")
    }

    fun dismiss() {
        cleanup()
    }

    fun cleanup() {
        try {
            if (sessionRegistered.compareAndSet(true, false)) {
                runCatching {
                    GeckoRuntimeManager.getInstance(context).browserSessionClosed(taskId)
                }
            }
            _activeSession.value = null
            _verificationChallenge.value = null
            val s = session
            session = null
            if (s != null) {
                if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
                    try { s.close() } catch (_: Exception) {}
                } else {
                    CoroutineScope(Dispatchers.Main).launch {
                        try { s.close() } catch (_: Exception) {}
                    }
                }
            }
            store.clear()
            ingestedBridgeCandidateIds.clear()
            try {
                GeckoRuntimeManager.getInstance(context).mediaBridge.clear()
            } catch (_: Exception) {}
        } catch (e: Exception) {
            Log.e(TAG, "Cleanup error for task $taskId: ${e.message}")
        }
    }

    companion object {
        private const val TAG = "VRKA-FallbackEngine"
    }
}
