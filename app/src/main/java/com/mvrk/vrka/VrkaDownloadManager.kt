package com.mvrk.vrka

import android.content.ContentValues
import android.content.Context
import android.media.MediaMetadataRetriever
import android.content.Intent
import android.net.Uri
import android.provider.MediaStore
import android.os.Build
import android.os.SystemClock
import android.util.Log
import com.mvrk.vrka.engine.*
import com.mvrk.vrka.ContentVerification
import com.mvrk.vrka.PublicationEntry
import com.mvrk.vrka.PublicationPhase
import com.mvrk.vrka.PublicationProviderType
import com.mvrk.vrka.UriLookupResult
import com.mvrk.vrka.ProviderObjectStatus
import com.mvrk.vrka.storage.CleanupStore
import com.mvrk.vrka.storage.CleanupTaskSummary
import com.mvrk.vrka.storage.DownloadSegmentStore
import com.mvrk.vrka.storage.InMemoryDownloadSegmentStore
import com.mvrk.vrka.storage.JobJsonCodec
import com.mvrk.vrka.storage.JobPersistence
import com.mvrk.vrka.storage.RoomStorageRepository
import com.mvrk.vrka.storage.StorageReadiness
import com.mvrk.vrka.storage.StorageRuntime
import com.mvrk.vrka.storage.StorageStatus
import androidx.paging.Pager
import androidx.paging.PagingConfig
import androidx.paging.PagingSource
import com.mvrk.vrka.update.AppUpdateManager
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

data class HistoryDeletionResult(
    val deletedRecordsCount: Int,
    val deletedFilesCount: Int,
    val failedFilesCount: Int = 0,
)

sealed interface EnqueueResult {
    data class Accepted(val jobId: String) : EnqueueResult
    data class Rejected(val reason: String, val message: String) : EnqueueResult
}

sealed interface BatchEnqueueResult {
    data class Accepted(val jobIds: List<String>, val playlistGroupId: String) : BatchEnqueueResult
    data class Rejected(val reason: String, val message: String) : BatchEnqueueResult
}

data class ActiveFallbackState(
    val jobId: String,
    val job: DownloadJob,
    val engine: FallbackEngine,
    val isVisible: Boolean = true,
)

class DownloadExecutionException(
    message: String,
    val exitCode: Int,
    val outputTail: List<String>,
    val transferStarted: Boolean,
) : RuntimeException(message)

class VrkaDownloadManager internal constructor(
    private val context: Context,
    val settingsRepository: SettingsRepository,
    private val scope: CoroutineScope,
    customStore: JobPersistence? = null,
    customPublisher: OutputPublisher? = null,
    customRepository: RoomStorageRepository? = null,
    private val storageRuntime: StorageRuntime? = null,
    customStagingRoot: File? = null,
    customStagingCleanupStore: CleanupStore? = null,
    private val stagingDelete: (File) -> Boolean = { it.deleteRecursively() },
    autoRecoverOnInit: Boolean = true,
    private val runtimeInitOverride: (() -> Unit)? = null,
    private val customDownloadExecutor: (suspend (DownloadJob, File) -> List<File>?)? = null,
    private val streamValidationOverride: ((DownloadJob, List<File>) -> Unit)? = null,
    customDiagnosticStore: DiagnosticStore? = null,
    private val customMultiConnectionDownloader: MultiConnectionHttpDownloader? = null,
    private val allowMultiConnectionWithCustomExecutorForTesting: Boolean = false,
    private val customResumeCredentialStore: ResumeCredentialStore? = null,
    private val customHlsResumableDownloader: HlsDashResumableDownloader? = null,
    private val transferJobWasScheduledOverrideForTesting: Boolean = false,
    private val customFallbackExecutor: (suspend (DownloadJob) -> FallbackResult)? = null,
) {
    constructor(
        context: Context,
        settingsRepository: SettingsRepository,
        scope: CoroutineScope,
    ) : this(context, settingsRepository, scope, null, null)

    private val pendingQueue = ConcurrentLinkedQueue<String>()
    private val pendingIds = ConcurrentHashMap.newKeySet<String>()
    private val activeRunningJobs = ConcurrentHashMap<String, Job>()
    private val schedulerTrigger = Channel<Unit>(Channel.CONFLATED)
    private val schedulerMutex = Mutex()
    // GeckoRuntimeManager owns one runtime-wide media bridge. Keep fallback discovery
    // sessions serial so two concurrent fallback jobs cannot clear or consume each
    // other's candidate stream.
    private val browserFallbackMutex = Mutex()
    private val persistRequests = Channel<Unit>(Channel.CONFLATED)
    private val cancelled = ConcurrentHashMap.newKeySet<String>()
    private val pausedIds = ConcurrentHashMap.newKeySet<String>()
    private val activeFallbackEngines = ConcurrentHashMap<String, FallbackEngine>()
    private val activeEngineTokens = ConcurrentHashMap<String, EngineCancellationToken>()
    private val activeMultiConnectionHandles = ConcurrentHashMap<String, MultiConnectionCancellationHandle>()
    private val activeTransferEpochs = ConcurrentHashMap<String, Long>()
    private val transferEpochGenerator = AtomicLong(0L)
    private val activeMediaProcesses = ConcurrentHashMap<String, Process>()
    private val initialized = AtomicBoolean(false)
    internal var allowLoopbackNetworkForTest: Boolean = false
    private val approvedPrivateHosts = ConcurrentHashMap.newKeySet<String>()
    private val repository = customRepository
    private val segmentStore: DownloadSegmentStore = customRepository?.segmentStore ?: InMemoryDownloadSegmentStore()
    private val multiConnectionDownloader: MultiConnectionHttpDownloader by lazy {
        customMultiConnectionDownloader ?: MultiConnectionHttpDownloader(segmentStore)
    }
    private val hlsResumableDownloader: HlsDashResumableDownloader by lazy {
        customHlsResumableDownloader ?: HlsDashResumableDownloader(context = context)
    }
    private val resumeCredentialStore: ResumeCredentialStore by lazy {
        customResumeCredentialStore ?: ResumeCredentialStore(context)
    }
    private val resumeTransitioningIds = ConcurrentHashMap.newKeySet<String>()
    private val store = customStore ?: repository?.jobPersistence ?: JobStore(context)
    /** Set when a user-initiated transfer job is pending or has already started this process. */
    private val transferJobWasScheduled =
        transferJobWasScheduledOverrideForTesting ||
            DownloadTransferRuntime.wasTransferJobInvoked ||
            DownloadTransferScheduler.isScheduled(context)
    internal val publisher = customPublisher ?: OutputPublisher(
        context = context,
        settingsRepository = settingsRepository,
        journal = checkNotNull(repository) {
            "RoomStorageRepository is required for durable publication"
        }.publicationStore,
    )
    private val stagingRoot: File by lazy { customStagingRoot ?: File(context.getExternalFilesDir(null), "staging") }
    private val stagingCleanupStore: CleanupStore = customStagingCleanupStore
        ?: repository?.cleanupStore
        ?: StagingCleanupStore(File(context.filesDir, "staging_cleanup.json"))
    internal val storageStatus: StateFlow<StorageStatus> = storageRuntime?.status
        ?: MutableStateFlow(StorageStatus(StorageReadiness.READY)).asStateFlow()

    private val _deadLetterCleanupTasks = MutableStateFlow<List<CleanupTaskSummary>>(emptyList())
    internal val deadLetterCleanupTasks: StateFlow<List<CleanupTaskSummary>> = _deadLetterCleanupTasks.asStateFlow()

    internal suspend fun refreshDeadLetterCleanupTasks() {
        val tasks = runCatching { stagingCleanupStore.deadLetters() }.getOrDefault(emptyList())
        _deadLetterCleanupTasks.value = tasks
        tasks.forEach { task ->
            reportStoreIssue(
                stage = "Storage cleanup ${task.taskId}",
                summary = "Storage cleanup requires manual retry",
                detail = "A ${task.resourceType.lowercase()} cleanup for job ${task.jobId ?: "unknown"} reached the retry limit after ${task.retryCount} attempts. Open Diagnostics to retry it.",
            )
        }
    }

    internal suspend fun awaitStorageReady(): StorageStatus =
        storageRuntime?.awaitReady() ?: StorageStatus(StorageReadiness.READY)

    internal fun historyPager(): Pager<Int, DownloadJob>? {
        val repo = repository ?: return null
        return Pager(
            config = PagingConfig(pageSize = 30, prefetchDistance = 10, enablePlaceholders = false),
            pagingSourceFactory = { repo.historyPagingSource() },
        )
    }

    internal suspend fun allTerminalJobIds(): List<String> =
        repository?.terminalJobIds() ?: _jobs.value.filter { it.state.isTerminal }.map { it.id }

    internal suspend fun terminalJobCount(): Int =
        repository?.terminalCount() ?: _jobs.value.count { it.state.isTerminal }

    private suspend fun refreshCacheFromRepository() {
        val repo = repository ?: return
        repo.loadCache()
        mergePersistedIntoLive(repo.cachedJobs(), snapshotIds = null)
    }

    /**
     * Merges durable Room snapshots into `_jobs` without discarding newer in-flight state
     * (e.g., concurrent download progress ticks, queued retries, or newly enqueued jobs).
     */
    private fun mergePersistedIntoLive(
        persisted: List<DownloadJob>,
        snapshotIds: Set<String>?,
        forceDropIds: Set<String> = emptySet(),
    ) {
        synchronized(_jobs) {
            val liveById = _jobs.value.associateBy { it.id }
            val persistedById = persisted.associateBy { it.id }
            val merged = LinkedHashMap<String, DownloadJob>()

            for (persistedJob in persisted) {
                if (persistedJob.id in forceDropIds) continue
                val liveJob = liveById[persistedJob.id]
                val chosen = if (liveJob == null) {
                    persistedJob
                } else {
                    pickFresherJob(liveJob = liveJob, persistedJob = persistedJob)
                }
                merged[chosen.id] = chosen
            }

            for (liveJob in _jobs.value) {
                if (liveJob.id in forceDropIds || liveJob.id in merged) continue
                // Retain unpersisted active/new jobs; allow eviction only for terminal jobs
                // that were part of the saved snapshot and intentionally pruned by retention.
                val evictedFromSnapshot = snapshotIds != null &&
                    liveJob.id in snapshotIds &&
                    liveJob.state.isTerminal
                if (!evictedFromSnapshot) {
                    merged[liveJob.id] = liveJob
                }
            }

            _jobs.value = merged.values.sortedByDescending(DownloadJob::createdAt)
        }
    }

    private fun mergeSinglePersistedJobIntoLive(
        jobId: String,
        persisted: List<DownloadJob>,
    ) {
        val persistedJob = persisted.firstOrNull { it.id == jobId }
        synchronized(_jobs) {
            val currentList = _jobs.value
            val liveJob = currentList.firstOrNull { it.id == jobId }
            val updatedList = when {
                persistedJob == null && liveJob == null -> return
                persistedJob == null -> currentList.filterNot { it.id == jobId }
                liveJob == null -> (currentList + persistedJob).sortedByDescending(DownloadJob::createdAt)
                else -> {
                    val chosen = pickFresherJob(liveJob = liveJob, persistedJob = persistedJob)
                    currentList.map { if (it.id == jobId) chosen else it }
                }
            }
            _jobs.value = updatedList
        }
    }

    private fun pickFresherJob(liveJob: DownloadJob, persistedJob: DownloadJob): DownloadJob {
        val winner = when {
            persistedJob.recoveryRequired && !liveJob.recoveryRequired -> persistedJob
            persistedJob.attempt > liveJob.attempt -> persistedJob
            liveJob.attempt > persistedJob.attempt -> liveJob
            persistedJob.state == JobState.DONE && liveJob.state != JobState.DONE -> persistedJob
            liveJob.state.isTerminal && !persistedJob.state.isTerminal -> liveJob
            !liveJob.state.isTerminal && persistedJob.state.isTerminal -> persistedJob
            liveJob.stateGeneration > persistedJob.stateGeneration -> liveJob
            liveJob.updatedAt > persistedJob.updatedAt -> liveJob
            !liveJob.state.isTerminal && !persistedJob.state.isTerminal &&
                liveJob.updatedAt == persistedJob.updatedAt &&
                (liveJob.state == JobState.PAUSED && persistedJob.state != JobState.PAUSED ||
                    liveJob.progress > persistedJob.progress ||
                    (persistedJob.state == JobState.QUEUED && liveJob.state != JobState.QUEUED)) -> liveJob
            else -> persistedJob
        }
        val mergedGen = maxOf(winner.stateGeneration, liveJob.stateGeneration)
        // Durable Room snapshots omit resolvedMediaUrl/resolvedHeaders by security design; preserve
        // live in-memory ephemeral credentials across persistence reloads for the same non-terminal attempt.
        if (winner === persistedJob &&
            !winner.state.isTerminal &&
            winner.attempt == liveJob.attempt &&
            winner.request.resolvedMediaUrl == null &&
            liveJob.request.resolvedMediaUrl != null
        ) {
            return winner.copy(
                request = winner.request.copy(
                    resolvedMediaUrl = liveJob.request.resolvedMediaUrl,
                    resolvedHeaders = winner.request.resolvedHeaders.ifEmpty { liveJob.request.resolvedHeaders },
                    resolvedHeadersOrigin = winner.request.resolvedHeadersOrigin.ifBlank { liveJob.request.resolvedHeadersOrigin },
                    fromBrowserFallback = winner.request.fromBrowserFallback || liveJob.request.fromBrowserFallback,
                    browserTabTitle = winner.request.browserTabTitle.ifBlank { liveJob.request.browserTabTitle },
                    explicitFilename = winner.request.explicitFilename.ifBlank { liveJob.request.explicitFilename },
                ),
                stateGeneration = mergedGen,
            )
        }
        return if (winner.stateGeneration != mergedGen) winner.copy(stateGeneration = mergedGen) else winner
    }
    /** Serializes snapshot selection, retention, write, and durable verification. */
    private val persistenceLock = Any()
    private val speedPattern = Regex("""\bat\s+([^\s]+/s)""", RegexOption.IGNORE_CASE)

    private val _jobs = MutableStateFlow<List<DownloadJob>>(
        if (repository != null) {
            repository.cachedJobs().sortedByDescending(DownloadJob::createdAt)
        } else {
            runCatching {
                store.load(recoverActive = transferJobWasScheduled)
                    .sortedByDescending(DownloadJob::createdAt)
            }.getOrDefault(emptyList())
        }
    )
    val jobs: StateFlow<List<DownloadJob>> = _jobs.asStateFlow()

    private val _activeFallback = MutableStateFlow<ActiveFallbackState?>(null)
    val activeFallback: StateFlow<ActiveFallbackState?> = _activeFallback.asStateFlow()

    private val _runtime = MutableStateFlow(RuntimeStatus())
    val runtime: StateFlow<RuntimeStatus> = _runtime.asStateFlow()

    val diagnosticStore = customDiagnosticStore ?: DiagnosticStore(context, scope)
    val diagnostics: StateFlow<List<DiagnosticEntry>> = diagnosticStore.entries

    val appUpdateManager = AppUpdateManager.getInstance(context, settingsRepository)
    val componentUpdateManager = ComponentUpdateManager.getInstance(context)
    val subtitleManager = com.mvrk.vrka.subtitle.VrkaSubtitleManager(context)
    val ytDlpRuntimeManager = com.mvrk.vrka.runtime.YtDlpRuntimeManager(context, scope)
    private val sizeEstimator = SizeEstimator(
        runtimeLabel = {
            val name = ytDlpRuntimeManager.activeDescription()
            val version = normalizedVersion(ytDlpRuntimeManager.activeVersion())
            if (version.isBlank()) name else "$name • yt-dlp $version"
        },
        cookieJarDirectoryProvider = {
            PathGuards.requireInside(
                context.noBackupFilesDir,
                File(context.noBackupFilesDir, "vrka-cookie-jars"),
                createDirectory = true,
            )
        },
        allowLoopbackForTestProvider = { allowLoopbackNetworkForTest },
    )
    private val metadataRepository = MetadataRepository(
        probe = { request -> sizeEstimator.probe(request) },
        ensureReady = { ensureInitialized() },
        onFailure = { request, preflight ->
            val isExpectedPlaylistEstimate = preflight.estimate.detail.startsWith("playlist") &&
                !preflight.timedOut &&
                (preflight.exitCode == null || preflight.exitCode == 0)
            if (!isExpectedPlaylistEstimate && preflight.estimate.detail != "custom-command") {
                val runtimeVersion = normalizedVersion(ytDlpRuntimeManager.activeVersion())
                if (rememberEstimateDiagnostic(MetadataEstimateCache.keyFor(request, runtimeVersion))) {
                    recordSizeDiagnostic(request, preflight)
                }
            }
        },
    )
    private val recordedEstimateDiagnostics = ConcurrentHashMap.newKeySet<String>()
    private val reportedStoreIssues = ConcurrentHashMap.newKeySet<String>()

    fun clearDiagnostics() {
        scope.launch(Dispatchers.IO) {
            diagnosticStore.clear()
        }
    }

    fun dismissFallbackView() {
        _activeFallback.value = _activeFallback.value?.copy(isVisible = false)
    }

    internal fun openFallbackViewIfActive(jobId: String): Boolean {
        if (!PathGuards.isUuid(jobId)) return false
        val current = _activeFallback.value ?: return false
        if (current.jobId != jobId) return false
        val job = _jobs.value.firstOrNull { it.id == jobId }
        if (job == null || job.state != JobState.BROWSER_FALLBACK) return false
        _activeFallback.value = current.copy(isVisible = true)
        return true
    }

    fun showFallbackView(jobId: String) {
        openFallbackViewIfActive(jobId)
    }

    init {
        ytDlpRuntimeManager.setBusyPredicate {
            _jobs.value.any { it.state.isForegroundWork }
        }
        // The component card resolves the installed version metadata-first and only then
        // asks the active runtime, so a first install reports the shipped version instead
        // of "Unavailable". The probe is bounded by YtDlpRuntimeManager.
        componentUpdateManager.runtimeVersionProvider = {
            ytDlpRuntimeManager.activeVersion().takeIf { it.isNotBlank() }
        }
        componentUpdateManager.boundedVersionProbe = {
            ytDlpRuntimeManager.probeVersion(ytDlpRuntimeManager.activeBinary())
        }
        ytDlpRuntimeManager.onActiveRuntimeChanged = {
            refreshRuntimeStatus()
            metadataRepository.clear()
        }
        scope.launch(Dispatchers.IO) {
            if (storageRuntime != null) {
                val status = storageRuntime.awaitReady()
                if (status.readiness == StorageReadiness.READY) {
                    repository?.loadCache()
                    synchronized(_jobs) {
                        _jobs.value = repository?.cachedJobs()
                            ?.sortedByDescending(DownloadJob::createdAt)
                            .orEmpty()
                    }
                    if (autoRecoverOnInit) {
                        reconcilePublicationJournalOnStartup()
                        refreshDeadLetterCleanupTasks()
                        resumeInterruptedWorkIfNeeded()
                        runCatching { DownloadNotifications.reconcileIdlePausedNotifications(context, _jobs.value) }
                        reportStoreLoadStatus(store.lastLoadResult)
                    }
                } else {
                    reportStoreIssue(
                        stage = "Storage initialization",
                        summary = "Storage is unavailable",
                        detail = status.message.ifBlank { status.readiness.name },
                    )
                }
            } else if (autoRecoverOnInit) {
                repository?.loadCache()
                val initial = runCatching {
                    repository?.cachedJobs()
                        ?.sortedByDescending(DownloadJob::createdAt)
                        ?: store.load(recoverActive = transferJobWasScheduled)
                            .sortedByDescending(DownloadJob::createdAt)
                }.getOrDefault(emptyList())
                synchronized(_jobs) {
                    val existingIds = _jobs.value.map { it.id }.toSet()
                    val missing = initial.filterNot { it.id in existingIds }
                    if (missing.isNotEmpty()) {
                        _jobs.value = (_jobs.value + missing).sortedByDescending(DownloadJob::createdAt)
                    }
                }
                reconcilePublicationJournalOnStartup()
                refreshDeadLetterCleanupTasks()
                // Runs after persisted state is merged so the plan sees every record.
                resumeInterruptedWorkIfNeeded()
                runCatching { DownloadNotifications.reconcileIdlePausedNotifications(context, _jobs.value) }
                reportStoreLoadStatus(store.lastLoadResult)
            }
            for (ignored in persistRequests) {
                persistJobsNow()
            }
        }
        scope.launch(Dispatchers.IO) {
            for (ignored in schedulerTrigger) {
                pumpQueue()
            }
        }
        scope.launch(Dispatchers.IO) {
            settingsRepository.settings
                .map { it.concurrentDownloadsEnabled to it.maxConcurrentDownloads }
                .distinctUntilChanged()
                .collect {
                    triggerScheduler()
                }
        }
        scope.launch(Dispatchers.IO) {
            _jobs.map { jobs -> jobs.any { it.state.isForegroundWork } }
                .distinctUntilChanged()
                .collect { active ->
                    if (active) {
                        DownloadTransferScheduler.schedule(context)
                    } else {
                        DownloadTransferScheduler.cancel(context)
                    }
                }
        }
    }

    /**
     * Called once per process. Persisted in-flight jobs are revived only when a transfer job
     * is pending, which means Android (or the user returning to the app) expects the work to
     * continue. Publishing-phase jobs fail closed because their outputs may already exist.
     */
    /**
     * Reconciles in-flight publication transactions after a process restart or crash.
     * Enforces strict durability invariants:
     * 1. Inspect journal load status: abort if CORRUPT or READ_FAILED.
     * 2. Discover provider objects created before URI persistence using deterministic pendingFilename.
     * 3. Validate entire batch completeness; never mark an incomplete playlist DONE.
     * 4. Complete files are verified and advanced to FINALIZED.
     * 5. Incomplete files are safely removed from provider.
     * 6. In-memory job state is updated (DONE for full batches, FAILED for incomplete).
     * 7. Terminal JobStore state is persisted and checked.
     * 8. ONLY if persistence succeeds are journal entries marked RECONCILED and staging cleaned up.
     * 9. Safe fallback for legacy in-flight jobs without journal records.
     */
    internal suspend fun reconcilePublicationJournalOnStartup(): Unit = withContext(Dispatchers.IO) {
        val repo = repository ?: run {
            reportStoreIssue(
                stage = "Publication journal recovery",
                summary = "Room storage is required for publication recovery",
                detail = "Publication evidence was retained because this runtime cannot validate ownership and commit completion atomically.",
            )
            return@withContext
        }
        val loadResult = runCatching { publisher.activeJournal.loadWithStatus() }.getOrElse { error ->
            PublicationJournalLoadResult(
                emptyList(),
                PublicationJournalLoadState.READ_FAILED,
                detail = error.message.orEmpty(),
            )
        }
        when (loadResult.state) {
            PublicationJournalLoadState.READ_FAILED,
            PublicationJournalLoadState.UNSUPPORTED_SCHEMA -> {
                reportStoreIssue(
                    stage = "Publication journal recovery",
                    summary = "Publication journal cannot be interpreted safely",
                    detail = loadResult.detail,
                )
                return@withContext
            }
            PublicationJournalLoadState.CORRUPT -> {
                if (!loadResult.isolated || loadResult.entries.isEmpty()) {
                    reportStoreIssue(
                        stage = "Publication journal recovery",
                        summary = "Publication journal is corrupted and cannot be isolated",
                        detail = loadResult.detail,
                    )
                    return@withContext
                }
                reportStoreIssue(
                    stage = "Publication journal recovery",
                    summary = "Publication journal quarantined invalid records",
                    detail = loadResult.detail,
                )
            }
            PublicationJournalLoadState.MISSING,
            PublicationJournalLoadState.EMPTY -> {
                handleLegacyInFlightJobs()
                retryPendingStagingCleanup()
                retryPendingHistoryFileDeletions()
                return@withContext
            }
            PublicationJournalLoadState.OK -> Unit
        }

        val unreconciled = loadResult.entries.filter { it.status != PublicationTransactionStatus.RECONCILED }
        if (unreconciled.isEmpty()) {
            handleLegacyInFlightJobs()
            retryPendingStagingCleanup()
            retryPendingHistoryFileDeletions()
            return@withContext
        }

        val byJob = unreconciled.groupBy { it.jobId }
        val jobsToUpdate = mutableMapOf<String, DownloadJob>()
        val plans = mutableMapOf<String, JobRecoveryPlan>()

        for ((jobId, entries) in byJob) {
            val existingJob = _jobs.value.firstOrNull { it.id == jobId }
            val plan = planJobRecovery(jobId, existingJob, entries)
            if (plan.updatedJob != null) jobsToUpdate[jobId] = plan.updatedJob
            plans[jobId] = plan
        }

        // Recovery may only complete a job through the same atomic terminal transaction
        // used by the normal publisher. The selected batch and exact output set are
        // re-verified inside Room before DONE, reconciliation, or cleanup is written.
        var committedAny = false
        for ((jobId, plan) in plans.toList()) {
            val updated = plan.updatedJob ?: continue
            val previous = _jobs.value.firstOrNull { it.id == jobId }
            if (updated.state == JobState.FAILED && previous?.state == JobState.DONE) {
                val committed = repo.commitRecoveredPublicationFailure(
                    jobId = jobId,
                    attemptNumber = plan.attemptNumber,
                    batchId = plan.batchId,
                    missingProviderOutputIds = plan.missingProviderOutputIds,
                    reconciledTransactionIds = plan.reconciledTransactions,
                    failedJob = updated,
                )
                jobsToUpdate.remove(jobId)
                if (committed) {
                    committedAny = true
                } else {
                    plans[jobId] = plan.copy(
                        updatedJob = null,
                        reconciledTransactions = emptySet(),
                        unresolvedTransactions = plan.unresolvedTransactions + byJob[jobId].orEmpty()
                            .map { it.transactionId },
                    )
                    reportStoreIssue(
                        stage = "Publication recovery",
                        summary = "Atomic missing-output update was rejected",
                        detail = "The stored completion for job $jobId was preserved because its output ownership could not be verified.",
                    )
                }
                continue
            }
            if (updated.state != JobState.DONE) continue
            val batchId = plan.batchId
            if (batchId.isBlank()) {
                jobsToUpdate.remove(jobId)
                plans[jobId] = plan.copy(updatedJob = null, reconciledTransactions = emptySet())
                reportStoreIssue(
                    stage = "Publication recovery",
                    summary = "Recovered publication has no authoritative batch identity",
                    detail = "Job $jobId was not marked DONE because its selected transaction set is not one verifiable batch.",
                )
                continue
            }
            val committed = repo.commitTerminalPublishedJob(
                jobId = jobId,
                attemptNumber = plan.attemptNumber,
                batchId = batchId,
                outputUris = updated.outputUris,
                detail = updated.detail,
                downloadedBytes = updated.downloadedBytes,
                reportedTotalBytes = updated.reportedTotalBytes,
                reportedTotalIsExact = updated.reportedTotalIsExact,
                actualFinalFileBytes = updated.actualFinalFileBytes,
                subtitleStatus = updated.subtitleStatus,
            )
            if (committed) {
                committedAny = true
                jobsToUpdate.remove(jobId)
            } else {
                jobsToUpdate.remove(jobId)
                plans[jobId] = plan.copy(updatedJob = null, reconciledTransactions = emptySet())
                reportStoreIssue(
                    stage = "Publication recovery",
                    summary = "Atomic recovery commit was rejected",
                    detail = "Job $jobId retained its previous state because the selected batch/output evidence did not satisfy the terminal transaction.",
                )
            }
        }
        if (committedAny) {
            repo.loadCache()
            synchronized(_jobs) {
                _jobs.value = repo.cachedJobs().sortedByDescending(DownloadJob::createdAt)
            }
        }

        if (jobsToUpdate.isNotEmpty()) {
            mutate(persist = false) { currentList ->
                val updatedMap = jobsToUpdate
                val existingIds = currentList.map { it.id }.toSet()
                val updatedList = currentList.map { job -> updatedMap[job.id] ?: job }
                val missingJobs = updatedMap.values.filterNot { it.id in existingIds }
                (updatedList + missingJobs).sortedByDescending(DownloadJob::createdAt)
            }
        }

        // Every unresolved job is pinned so retention cannot evict a job
        // whose journal transaction still requires reconciliation.
        val persistSuccess = jobsToUpdate.isEmpty() || persistJobsNow(byJob.keys)
        if (!persistSuccess) {
            reportStoreIssue(
                stage = "Publication journal reconciliation",
                summary = "Failed to persist reconciled jobs; retaining journal and staging",
                detail = "Storage save or durable verification failed during startup reconciliation",
            )
            handleLegacyInFlightJobs()
            return@withContext
        }

        for ((jobId, plan) in plans) {
            var reconciliationSucceeded = true
            if (plan.reconciledTransactions.isNotEmpty()) {
                reconciliationSucceeded = runCatching {
                    publisher.activeJournal.markReconciled(plan.reconciledTransactions)
                    true
                }.getOrDefault(false)
                if (!reconciliationSucceeded) {
                    reportStoreIssue(
                        stage = "Publication journal reconciliation",
                        summary = "Could not retire reconciled publication transactions",
                        detail = "Journal write failed for job $jobId; staging retained for a later retry.",
                    )
                }
            }
            if (reconciliationSucceeded) {
                cleanupStagingWhenSafe(jobId)
            }
        }

        handleLegacyInFlightJobs()
        retryPendingStagingCleanup()
        retryPendingHistoryFileDeletions()
    }

    private data class JobRecoveryPlan(
        val updatedJob: DownloadJob?,
        val reconciledTransactions: Set<String>,
        val unresolvedTransactions: Set<String>,
        val batchId: String = "",
        val attemptNumber: Int = 1,
        val missingProviderOutputIds: Set<String> = emptySet(),
    )

    /**
     * Recovery selects one complete, explicitly identified attempt and batch. It does not
     * infer ownership by choosing the newest transaction for each output index.
     */
    private suspend fun planJobRecovery(
        jobId: String,
        existingJob: DownloadJob?,
        entries: List<PublicationEntry>,
    ): JobRecoveryPlan {
        if (existingJob?.recoveryRequired == true) {
            return JobRecoveryPlan(
                updatedJob = null,
                reconciledTransactions = emptySet(),
                unresolvedTransactions = entries.mapTo(LinkedHashSet()) { it.transactionId },
            )
        }
        if (entries.any { it.recoveryRequired }) {
            val base = existingJob ?: DownloadJob(
                id = jobId,
                request = DownloadRequest(url = "", mode = MediaMode.VIDEO, quality = VideoQuality.P1080),
                title = entries.firstOrNull()?.intendedFilename ?: "Recovered Media",
                publishStarted = true,
                createdAt = entries.minOfOrNull { it.createdAt } ?: System.currentTimeMillis(),
            )
            val flagged = base.copy(
                state = if (base.state == JobState.DONE) JobState.DONE else JobState.FAILED,
                error = entries.firstNotNullOfOrNull { it.errorMessage?.takeIf(String::isNotBlank) }
                    ?: base.error.ifBlank { INTERRUPTED_DOWNLOAD_ERROR },
                detail = "Storage recovery required",
                recoveryRequired = true,
                publishStarted = true,
                speed = "",
                etaSeconds = null,
                updatedAt = System.currentTimeMillis(),
            )
            return JobRecoveryPlan(
                updatedJob = flagged,
                reconciledTransactions = emptySet(),
                unresolvedTransactions = entries.mapTo(LinkedHashSet()) { it.transactionId },
            )
        }
        val jobAttemptNumber = existingJob?.attempt
        val jobAttemptId = existingJob?.let { JobJsonCodec.attemptIdFor(it.id, it.attempt) }
        val eligible = entries.filter { entry ->
            !entry.legacyAmbiguous &&
                entry.batchId.isNotBlank() &&
                entry.attemptId.isNotBlank() &&
                (jobAttemptNumber == null || entry.attemptNumber == jobAttemptNumber) &&
                (jobAttemptId == null || entry.attemptId == jobAttemptId)
        }
        val groups = eligible.groupBy { it.batchId }
        val selected: List<PublicationEntry>? = if (existingJob != null &&
            existingJob.state == JobState.DONE
        ) {
            // A durable DONE row names the exact output URIs. Only the single batch whose
            // complete URI set equals that row may be treated as the current publication.
            val doneUris = existingJob.outputUris.toSet()
            groups.values.filter { group ->
                group.size == doneUris.size &&
                    group.mapNotNull { it.providerUri }.toSet() == doneUris
            }.singleOrNull()
        } else {
            // A retry must own one batch. Multiple batches for the current attempt are
            // ambiguous and must not be collapsed into a synthetic complete publication.
            groups.values.singleOrNull()
        }
        val currentCandidate = selected?.sortedBy { it.outputIndex }.orEmpty()
        val structureValid = currentCandidate.isNotEmpty() &&
            currentCandidate.all {
                it.jobId == jobId &&
                    !it.legacyAmbiguous &&
                    it.batchId == currentCandidate.first().batchId &&
                    it.attemptId == currentCandidate.first().attemptId &&
                    it.attemptNumber == currentCandidate.first().attemptNumber &&
                    it.totalOutputs == currentCandidate.first().totalOutputs &&
                    it.providerType == currentCandidate.first().providerType &&
                    it.destinationIdentity == currentCandidate.first().destinationIdentity
            } &&
            currentCandidate.size == currentCandidate.first().totalOutputs &&
            currentCandidate.map { it.outputIndex }.sorted() ==
            (0 until currentCandidate.first().totalOutputs).toList() &&
            currentCandidate.map { it.outputIndex }.toSet().size == currentCandidate.size &&
            currentCandidate.all { it.outputIndex in 0 until it.totalOutputs }
        val current: List<PublicationEntry>
        val historical: List<PublicationEntry>
        if (structureValid) {
            current = currentCandidate
            val currentIds = current.mapTo(HashSet()) { it.transactionId }
            historical = entries.filter { it.transactionId !in currentIds }
        } else {
            current = emptyList()
            historical = entries
        }

        val reconciled = mutableSetOf<String>()
        val unresolved = mutableSetOf<String>()
        val completed = linkedMapOf<String, PublicationEntry>()
        var missingCurrentOutput = false
        val missingProviderOutputIds = mutableSetOf<String>()
        var jobRequiresRecovery = false

        // A previous attempt, a different batch, or an ambiguous legacy row is preserved
        // exactly as evidence. Recovery never adopts, finalizes, reconciles, or deletes it.
        historical.mapTo(unresolved) { it.transactionId }

        for (original in current) {
            var entry = original
            if (entry.status == PublicationTransactionStatus.CLEANUP_PENDING &&
                stagingCleanupStore.isProviderCleanupDeadLetter(entry.transactionId)
            ) {
                // Dead-letter work is retried only through the explicit Diagnostics action.
                unresolved += entry.transactionId
                continue
            }
            if (entry.providerUri == null) {
                when (val lookup = lookupPendingObject(entry)) {
                    is UriLookupResult.Found -> {
                        val adopted = adoptDiscoveredEntry(entry, lookup.uri.toString())
                        if (adopted == null) {
                            unresolved += entry.transactionId
                            continue
                        }
                        entry = adopted
                    }
                    UriLookupResult.DefinitelyAbsent -> {
                        when {
                            entry.publicationPhase == PublicationPhase.FINALIZED -> {
                                missingCurrentOutput = true
                                missingProviderOutputIds += entry.transactionId
                                reconciled += entry.transactionId
                            }
                            entry.providerType == PublicationProviderType.SAF &&
                                entry.publicationPhase == PublicationPhase.COPIED
                            -> {
                                jobRequiresRecovery = true
                                unresolved += entry.transactionId
                            }
                            else -> {
                                runCatching { publisher.activeJournal.markInterrupted(entry.transactionId) }
                                reconciled += entry.transactionId
                            }
                        }
                        continue
                    }
                    is UriLookupResult.Unknown -> {
                        if (entry.providerType == PublicationProviderType.SAF &&
                            entry.publicationPhase == PublicationPhase.COPIED
                        ) {
                            jobRequiresRecovery = true
                        }
                        unresolved += entry.transactionId
                        continue
                    }
                }
            }

            var inspection = publisher.inspectOutput(entry)
            if (entry.providerType == PublicationProviderType.SAF &&
                (inspection.status == ProviderObjectStatus.ABSENT ||
                    inspection.status == ProviderObjectStatus.UNKNOWN)
            ) {
                when (val rediscovered = recoverStaleSafUri(entry)) {
                    is RecoveredSafUri.Adopted -> {
                        entry = rediscovered.entry
                        inspection = publisher.inspectOutput(entry)
                    }
                    RecoveredSafUri.RequiresRecovery -> {
                        jobRequiresRecovery = true
                        unresolved += entry.transactionId
                        continue
                    }
                    RecoveredSafUri.Unknown,
                    RecoveredSafUri.Unresolved,
                    -> {
                        if (entry.publicationPhase == PublicationPhase.COPIED) {
                            jobRequiresRecovery = true
                        }
                        unresolved += entry.transactionId
                        continue
                    }
                    RecoveredSafUri.NotApplicable -> Unit
                }
            }
            when (inspection.status) {
                ProviderObjectStatus.VERIFIED -> {
                        val providerUri = entry.providerUri
                        val tree = runCatching { Uri.parse(entry.destinationIdentity) }.getOrNull()
                        val unique = entry.providerType != PublicationProviderType.SAF ||
                            (tree != null &&
                                publisher.safFinalIdentityIsUnique(entry, Uri.parse(providerUri!!)))
                        val content = if (providerUri == null) ContentVerification.UNKNOWN else {
                            publisher.verifyProviderContent(entry, Uri.parse(providerUri))
                        }
                        when {
                            !unique -> {
                                jobRequiresRecovery = true
                                unresolved += entry.transactionId
                            }
                            content == ContentVerification.UNKNOWN -> {
                                unresolved += entry.transactionId
                            }
                            content == ContentVerification.MISMATCH -> {
                                unresolved += entry.transactionId
                                missingCurrentOutput = true
                            }
                            else -> {
                                val finalized = if (entry.publicationPhase == PublicationPhase.FINALIZED) {
                                    entry
                                } else {
                                    persistFinalizedEntry(entry, entry.providerUri!!)
                                }
                                if (finalized == null) {
                                    unresolved += entry.transactionId
                                } else {
                                    completed[entry.transactionId] = finalized
                                    reconciled += entry.transactionId
                                }
                            }
                        }
                    }
                    ProviderObjectStatus.PENDING -> {
                        val providerSize = runCatching {
                            publisher.getFileSize(entry.providerUri!!)
                        }.getOrDefault(-1L)
                        val copyComplete = if (providerSize >= 0L) {
                            providerSize == entry.expectedSizeBytes
                        } else {
                            entry.copiedBytes == entry.expectedSizeBytes
                        }
                        if (copyComplete) {
                            val content = publisher.verifyProviderContent(entry, Uri.parse(entry.providerUri!!))
                            if (content == ContentVerification.UNKNOWN) {
                                unresolved += entry.transactionId
                                continue
                            }
                            if (content == ContentVerification.MISMATCH) {
                                unresolved += entry.transactionId
                                missingCurrentOutput = true
                                continue
                            }
                            val finalization = publisher.finalizeEntry(entry)
                            when (finalization.inspection.status) {
                                ProviderObjectStatus.VERIFIED -> {
                                    val finalized = persistFinalizedEntry(entry, finalization.uri.toString())
                                    if (finalized == null) {
                                        unresolved += entry.transactionId
                                    } else {
                                        completed[entry.transactionId] = finalized
                                        reconciled += entry.transactionId
                                    }
                                }
                                ProviderObjectStatus.ABSENT -> {
                                    missingCurrentOutput = true
                                    missingProviderOutputIds += entry.transactionId
                                    reconciled += entry.transactionId
                                }
                                ProviderObjectStatus.PENDING,
                                ProviderObjectStatus.MISMATCH,
                                ProviderObjectStatus.UNKNOWN,
                                -> {
                                    // A fully copied object is never destroyed because a
                                    // transient finalization attempt failed; it stays
                                    // recoverable for the next startup.
                                    unresolved += entry.transactionId
                                }
                            }
                        } else if (providerSize < 0L) {
                            // The provider cannot report its size, so a lagging journal
                            // cannot prove that the copy is incomplete. Preserve it.
                            unresolved += entry.transactionId
                        } else if (cleanupIncompleteEntry(entry)) {
                            reconciled += entry.transactionId
                        } else {
                            unresolved += entry.transactionId
                        }
                    }
                    ProviderObjectStatus.ABSENT -> {
                        if (entry.publicationPhase == PublicationPhase.FINALIZED) {
                            missingCurrentOutput = true
                            missingProviderOutputIds += entry.transactionId
                        } else {
                            runCatching { publisher.activeJournal.markInterrupted(entry.transactionId) }
                        }
                        reconciled += entry.transactionId
                    }
                    ProviderObjectStatus.MISMATCH,
                    ProviderObjectStatus.UNKNOWN,
                    -> unresolved += entry.transactionId
                }
        }

        val totalOutputs = current.firstOrNull()?.totalOutputs ?: 1
        val allCurrentComplete = completed.size == current.size &&
            current.size == totalOutputs &&
            current.map { it.outputIndex }.toSet() == (0 until totalOutputs).toSet() &&
            !missingCurrentOutput
        val completedEntries = current.mapNotNull { completed[it.transactionId] }

        if (existingJob != null && existingJob.state == JobState.DONE) {
            if (current.isEmpty()) {
                return JobRecoveryPlan(null, reconciled, unresolved)
            }
            val allMatchedVerified = completed.size == current.size && !missingCurrentOutput
            if (allMatchedVerified && unresolved.isEmpty()) {
                return JobRecoveryPlan(null, reconciled, unresolved)
            }
            if (missingCurrentOutput || (!allMatchedVerified && unresolved.isEmpty())) {
                val demoted = existingJob.copy(
                    state = JobState.FAILED,
                    error = INTERRUPTED_DOWNLOAD_ERROR,
                    detail = "Published output verification failed",
                    outputUris = completedEntries.map { it.providerUri!! },
                    updatedAt = System.currentTimeMillis(),
                )
                return JobRecoveryPlan(
                    updatedJob = demoted,
                    reconciledTransactions = reconciled,
                    unresolvedTransactions = unresolved,
                    batchId = current.firstOrNull()?.batchId.orEmpty(),
                    attemptNumber = current.firstOrNull()?.attemptNumber ?: existingJob.attempt,
                    missingProviderOutputIds = missingProviderOutputIds,
                )
            }
            return JobRecoveryPlan(null, reconciled, unresolved)
        }

        val base = existingJob ?: DownloadJob(
            id = jobId,
            request = DownloadRequest(url = "", mode = MediaMode.VIDEO, quality = VideoQuality.P1080),
            title = current.firstOrNull()?.intendedFilename ?: "Recovered Media",
            publishStarted = true,
            createdAt = entries.minOfOrNull { it.createdAt } ?: System.currentTimeMillis(),
        )
        val totalBytes = completedEntries.sumOf { it.copiedBytes }
        val uris = completedEntries.map { it.providerUri!! }
        val retainedUris = uris.ifEmpty { existingJob?.outputUris.orEmpty() }
        val updated = if (allCurrentComplete) {
            val isOpus = base.request.mode == MediaMode.AUDIO && base.request.audioFormat == AudioFormat.OPUS
            val detail = if (isOpus) {
                "Saved (native Opus stream copy)"
            } else if (uris.size == 1) {
                "Saved to Downloads/VRKA"
            } else {
                "Saved ${uris.size} files"
            }
            base.copy(
                state = JobState.DONE,
                progress = 100f,
                detail = detail,
                downloadedBytes = totalBytes,
                reportedTotalBytes = totalBytes,
                reportedTotalIsExact = true,
                actualFinalFileBytes = totalBytes,
                outputUris = uris,
                error = "",
                speed = "",
                etaSeconds = null,
                publishStarted = true,
                updatedAt = System.currentTimeMillis(),
            )
        } else {
            val detail = when {
                jobRequiresRecovery -> "Interrupted during SAF publication (recovery required)"
                unresolved.isNotEmpty() -> "Interrupted during publication (recovery pending)"
                uris.isNotEmpty() -> "Interrupted during publication (${uris.size} of $totalOutputs files published)"
                else -> "Interrupted during publication"
            }
            base.copy(
                state = JobState.FAILED,
                error = INTERRUPTED_DOWNLOAD_ERROR,
                detail = detail,
                outputUris = retainedUris,
                downloadedBytes = totalBytes,
                reportedTotalBytes = totalBytes,
                actualFinalFileBytes = totalBytes,
                speed = "",
                etaSeconds = null,
                publishStarted = true,
                recoveryRequired = jobRequiresRecovery || (existingJob?.recoveryRequired == true),
                updatedAt = System.currentTimeMillis(),
            )
        }
        return JobRecoveryPlan(
            updatedJob = updated,
            reconciledTransactions = reconciled,
            unresolvedTransactions = unresolved,
            batchId = current.firstOrNull()?.batchId.orEmpty(),
            attemptNumber = current.firstOrNull()?.attemptNumber ?: existingJob?.attempt ?: 1,
        )
    }

    private sealed interface RecoveredSafUri {
        data class Adopted(val entry: PublicationEntry) : RecoveredSafUri
        data object NotApplicable : RecoveredSafUri
        data object Unknown : RecoveredSafUri
        data object Unresolved : RecoveredSafUri
        data object RequiresRecovery : RecoveredSafUri
    }

    /**
     * `renameDocument()` may return a replacement URI and invalidate the old one. When the
     * journaled URI no longer resolves, rediscover exactly one document carrying this
     * transaction's `[vrka-<10hex>]` marker, verify its content against staging, and continue.
     * Un-tagged filenames, zero matches, multiple candidates, or mismatches fail safely into
     * `recoveryRequired = true` without deleting or adopting user files.
     */
    private fun recoverStaleSafUri(entry: PublicationEntry): RecoveredSafUri {
        if (entry.providerType != PublicationProviderType.SAF) return RecoveredSafUri.NotApplicable
        if (!publisher.hasTransactionTag(entry.intendedFilename, entry.transactionId)) {
            return RecoveredSafUri.RequiresRecovery
        }
        val tree = runCatching { Uri.parse(entry.destinationIdentity) }.getOrNull()
            ?: return RecoveredSafUri.RequiresRecovery
        return when (val found = publisher.findSafUriByName(tree, entry.intendedFilename)) {
            is UriLookupResult.Found -> {
                when (publisher.verifyProviderContent(entry, found.uri)) {
                    ContentVerification.HASH_VERIFIED,
                    ContentVerification.SIZE_VERIFIED,
                    -> {
                        val adopted = adoptDiscoveredEntry(entry, found.uri.toString())
                        if (adopted == null) RecoveredSafUri.Unresolved else RecoveredSafUri.Adopted(adopted)
                    }
                    ContentVerification.MISMATCH -> RecoveredSafUri.RequiresRecovery
                    ContentVerification.UNKNOWN -> RecoveredSafUri.Unknown
                }
            }
            UriLookupResult.DefinitelyAbsent -> {
                if (entry.publicationPhase == PublicationPhase.COPIED) {
                    when (val pending = publisher.findPendingSafUri(tree, entry.pendingFilename)) {
                        is UriLookupResult.Found -> {
                            when (publisher.verifyProviderContent(entry, pending.uri)) {
                                ContentVerification.HASH_VERIFIED,
                                ContentVerification.SIZE_VERIFIED,
                                -> {
                                    val adopted = adoptDiscoveredEntry(entry, pending.uri.toString())
                                    if (adopted == null) RecoveredSafUri.Unresolved else RecoveredSafUri.Adopted(adopted)
                                }
                                ContentVerification.MISMATCH -> RecoveredSafUri.RequiresRecovery
                                ContentVerification.UNKNOWN -> RecoveredSafUri.Unknown
                            }
                        }
                        is UriLookupResult.Unknown -> RecoveredSafUri.Unknown
                        UriLookupResult.DefinitelyAbsent -> RecoveredSafUri.RequiresRecovery
                    }
                } else {
                    RecoveredSafUri.NotApplicable
                }
            }
            is UriLookupResult.Unknown -> RecoveredSafUri.Unknown
        }
    }

    private fun lookupPendingObject(entry: PublicationEntry): UriLookupResult =
        when (entry.providerType) {
            PublicationProviderType.MEDIA_STORE -> {
                val byIntended = publisher.findPendingMediaStoreUri(entry.intendedFilename)
                if (byIntended is UriLookupResult.Found) byIntended
                else publisher.findPendingMediaStoreUri(entry.pendingFilename)
            }
            PublicationProviderType.SAF -> {
                val tree = runCatching { Uri.parse(entry.destinationIdentity) }.getOrNull()
                    ?: return UriLookupResult.Unknown("Invalid SAF destination identity")
                when (val pending = publisher.findPendingSafUri(tree, entry.pendingFilename)) {
                    is UriLookupResult.Found -> pending
                    is UriLookupResult.Unknown -> pending
                    UriLookupResult.DefinitelyAbsent -> {
                        if (publisher.hasTransactionTag(entry.intendedFilename, entry.transactionId)) {
                            publisher.findSafUriByName(tree, entry.intendedFilename)
                        } else {
                            UriLookupResult.DefinitelyAbsent
                        }
                    }
                }
            }
        }

    private fun adoptDiscoveredEntry(entry: PublicationEntry, providerUri: String): PublicationEntry? =
        runCatching {
            publisher.activeJournal.updateProviderUri(entry.transactionId, providerUri)
            entry.copy(
                providerUri = providerUri,
                publicationPhase = if (entry.publicationPhase == PublicationPhase.INTENT) {
                    PublicationPhase.CREATED
                } else {
                    entry.publicationPhase
                },
            )
        }.getOrNull()

    private fun persistFinalizedEntry(entry: PublicationEntry, providerUri: String): PublicationEntry? =
        runCatching {
            publisher.activeJournal.updateFinalized(entry.transactionId, providerUri)
            entry.copy(
                providerUri = providerUri,
                publicationPhase = PublicationPhase.FINALIZED,
                status = PublicationTransactionStatus.COMPLETED,
            )
        }.getOrNull()

    private fun cleanupIncompleteEntry(entry: PublicationEntry): Boolean =
        when (publisher.cleanupPendingObject(entry)) {
            CleanupOutcome.DELETED,
            CleanupOutcome.ALREADY_ABSENT,
            -> runCatching {
                publisher.activeJournal.updateDeleted(entry.transactionId)
                true
            }.getOrDefault(false)
            CleanupOutcome.RETRY_REQUIRED -> {
                runCatching {
                    publisher.activeJournal.markCleanupPending(
                        entry.transactionId,
                        "Provider cleanup could not be completed safely; retrying on a later startup",
                    )
                }
                reportStoreIssue(
                    stage = "Publication cleanup",
                    summary = "Publication cleanup requires a later retry",
                    detail = "Transaction ${entry.transactionId} (${entry.providerUri ?: "no provider object"}) was not deleted because ownership or provider availability could not be verified.",
                )
                false
            }
        }

    private suspend fun journalAllowsStagingCleanup(jobId: String): Boolean = withContext(Dispatchers.IO) {
        runCatching {
            val load = publisher.activeJournal.loadWithStatus()
            if (load.state != PublicationJournalLoadState.OK &&
                load.state != PublicationJournalLoadState.MISSING &&
                load.state != PublicationJournalLoadState.EMPTY
            ) {
                // A journal that cannot be interpreted must not authorize deleting recovery data.
                return@withContext false
            }
            load.entries.filter { it.jobId == jobId }.all {
                it.status == PublicationTransactionStatus.RECONCILED
            }
        }.getOrDefault(false)
    }

    /**
     * Deletes staging only when no unresolved transaction still requires its job's data.
     * Otherwise the cleanup is durably queued for a later startup.
     */
    private suspend fun cleanupStagingWhenSafe(jobId: String, reason: String = "safe_cleanup") {
        if (isPaused(jobId)) return
        if (!PathGuards.isSafeSingleSegmentId(jobId)) return
        val child = File(stagingRoot, jobId)
        if (!PathGuards.isInsideDirectory(stagingRoot, child)) return
        if (!child.exists()) {
            runCatching { stagingCleanupStore.clear(jobId) }
            return
        }
        if (!stagingRoot.exists()) {
            runCatching { stagingCleanupStore.markPending(jobId) }
            return
        }
        if (journalAllowsStagingCleanup(jobId)) {
            cleanupStaging(jobId, reason)
        } else {
            runCatching { stagingCleanupStore.markPending(jobId) }
        }
    }

    private suspend fun handleLegacyInFlightJobs() = withContext(Dispatchers.IO) {
        var changed = false
        mutate(persist = false) { currentList ->
            currentList.map { job ->
                if (job.publishStarted &&
                    job.state != JobState.DONE &&
                    job.state != JobState.PAUSED &&
                    job.outputUris.isEmpty()
                ) {
                    val hasJournal = runCatching {
                        publisher.activeJournal.entriesForJob(job.id).isNotEmpty()
                    }.getOrDefault(false)
                    if (!hasJournal) {
                        changed = true
                        job.copy(
                            state = JobState.FAILED,
                            error = INTERRUPTED_DOWNLOAD_ERROR,
                            detail = "Interrupted (legacy transfer without publication journal)",
                            speed = "",
                            etaSeconds = null,
                            updatedAt = System.currentTimeMillis(),
                        )
                    } else {
                        job
                    }
                } else {
                    job
                }
            }
        }
        if (changed) {
            persistJobsNow()
        }
    }

    private fun resumeInterruptedWorkIfNeeded() {
        runCatching { resumeCredentialStore.pruneExpired() }
        if (!DownloadRecovery.shouldRecoverPersistedActiveWork(
                Build.VERSION.SDK_INT,
                transferJobWasScheduled,
            )
        ) {
            return
        }
        val plan = DownloadRecovery.plan(_jobs.value)
        if (plan.isEmpty) return
        val resumeIds = plan.resumeIds.toSet()
        val interruptedIds = plan.interruptedIds.toSet()
        mutate(persist = true) { jobs ->
            jobs.map { job ->
                when (job.id) {
                    in resumeIds -> {
                        val creds = runCatching { resumeCredentialStore.load(job.id) }.getOrNull()
                        val restoredRequest = if (creds != null && job.request.resolvedMediaUrl == null && !creds.isExpired()) {
                            val restoredHeaders = HeaderValidation.sanitizeHeaders(
                                creds.headers.ifEmpty { creds.scopedTransferHeaders },
                                allowedSessionOnly = true,
                                stripTransportControlledHeaders = true,
                            )
                            job.request.copy(
                                resolvedMediaUrl = creds.mediaUrl,
                                resolvedHeaders = restoredHeaders,
                                resolvedHeadersOrigin = HeaderValidation.originOf(creds.mediaUrl).orEmpty(),
                                fromBrowserFallback = job.request.fromBrowserFallback || creds.fromBrowserFallback,
                                browserTabTitle = job.request.browserTabTitle.ifBlank { creds.pageTitle },
                            )
                        } else if (creds != null && creds.fromBrowserFallback && !job.request.fromBrowserFallback) {
                            job.request.copy(fromBrowserFallback = true)
                        } else {
                            job.request
                        }
                        job.copy(
                            request = restoredRequest,
                            state = JobState.QUEUED,
                            detail = "Resuming…",
                            speed = "",
                            etaSeconds = null,
                            error = "",
                            updatedAt = System.currentTimeMillis(),
                        )
                    }
                    in interruptedIds -> job.copy(
                        state = JobState.FAILED,
                        detail = "Interrupted",
                        error = INTERRUPTED_DOWNLOAD_ERROR,
                        speed = "",
                        etaSeconds = null,
                        updatedAt = System.currentTimeMillis(),
                    )
                    else -> job
                }
            }
        }
        plan.resumeIds.forEach(::admitToQueue)
    }

    private fun triggerScheduler() {
        schedulerTrigger.trySend(Unit)
    }

    private fun admitToQueue(jobId: String) {
        if (pendingIds.add(jobId)) {
            pendingQueue.add(jobId)
            triggerScheduler()
        }
    }

    private suspend fun pumpQueue() {
        schedulerMutex.withLock {
            val settings = settingsRepository.settings.value
            val maxConcurrent = if (settings.concurrentDownloadsEnabled) {
                settings.maxConcurrentDownloads.coerceIn(2, 4)
            } else {
                1
            }
            val deferred = mutableListOf<String>()
            while (activeRunningJobs.size < maxConcurrent) {
                val nextJobId = pendingQueue.poll() ?: break
                pendingIds.remove(nextJobId)
                if (isCancelled(nextJobId) || isPaused(nextJobId)) continue
                val job = current(nextJobId)
                if (job == null || job.state.isTerminal || job.state == JobState.PAUSED) continue
                if (activeRunningJobs.containsKey(nextJobId)) {
                    deferred += nextJobId
                    continue
                }

                val transferEpoch = transferEpochGenerator.incrementAndGet()
                activeTransferEpochs[nextJobId] = transferEpoch
                val runningJob = scope.launch(
                    context = Dispatchers.IO + CoroutineExceptionHandler { _, t ->
                        Log.e("VRKA", "Unhandled exception in background download job $nextJobId: ${safeError(t)}")
                    },
                    start = CoroutineStart.LAZY,
                ) {
                    try {
                        process(nextJobId, transferEpoch)
                    } catch (t: Throwable) {
                        if (t is CancellationException) throw t
                        Log.e("VRKA", "Job $nextJobId failed: ${safeError(t)}")
                    } finally {
                        activeTransferEpochs.remove(nextJobId, transferEpoch)
                        val self = coroutineContext[Job]
                        if (self != null) {
                            activeRunningJobs.remove(nextJobId, self)
                        } else {
                            activeRunningJobs.remove(nextJobId)
                        }
                        triggerScheduler()
                    }
                }
                activeRunningJobs[nextJobId] = runningJob
                runningJob.start()
            }
            deferred.forEach { deferredId ->
                if (pendingIds.add(deferredId)) {
                    pendingQueue.add(deferredId)
                }
            }
        }
    }

    fun enqueue(request: DownloadRequest, estimate: SizeEstimate? = null): EnqueueResult {
        if (!isHttpUrl(request.url)) {
            return EnqueueResult.Rejected("invalid_url", "Enter a valid http or https URL.")
        }
        if (repository != null && storageStatus.value.readiness != StorageReadiness.READY) {
            return EnqueueResult.Rejected(
                "storage_not_ready",
                "Storage is still initializing. Try again in a moment.",
            )
        }
        val settings = settingsRepository.settings.value
        val selectedTemplate = if (settings.customCommandMode) {
            val candidate = settings.customCommandTemplates.firstOrNull { it.id == settings.selectedCustomCommandTemplateId }
                ?: return EnqueueResult.Rejected(
                    "template_missing",
                    "Select a valid yt-dlp command template in Settings.",
                )
            candidate.validationError()?.let { reason ->
                return EnqueueResult.Rejected(
                    "template_invalid",
                    "Selected yt-dlp template needs review in Settings: $reason",
                )
            }
            candidate
        } else null
        val activeJobs = _jobs.value.count { !it.state.isTerminal }
        if (activeJobs >= MAX_ADMITTED_JOBS) {
            return EnqueueResult.Rejected(
                "queue_capacity",
                "The queue is full (${MAX_ADMITTED_JOBS} active or queued jobs). Finish or remove a job first.",
            )
        }
        if (runCatching { context.filesDir.usableSpace }.getOrDefault(Long.MAX_VALUE) < MIN_FREE_BYTES) {
            return EnqueueResult.Rejected(
                "storage_full",
                "There is not enough free storage to safely add another download.",
            )
        }
        val queuedRequest = request.copy(
            h264CompatibilityMode = settings.h264CompatibilityMode,
            commandTemplateId = selectedTemplate?.id,
            commandTemplateName = selectedTemplate?.name.orEmpty(),
            commandTemplateArguments = selectedTemplate?.arguments.orEmpty(),
        )
        val id = UUID.randomUUID().toString()
        val job = DownloadJob(
            id = id,
            request = queuedRequest,
            // Only a preflight result is an estimate; a transfer total is never stored here.
            estimatedTotalBytes = estimate?.bytes?.takeIf { it > 0L },
            estimatedSizeAccuracy = estimate?.kind ?: SizeEstimateKind.UNAVAILABLE,
        )
        mutate(persist = false) { listOf(job) + it }
        if (!persistJobsNow(setOf(job.id))) {
            mutate(persist = false) { jobs -> jobs.filterNot { it.id == id } }
            return EnqueueResult.Rejected(
                "storage_write_failed",
                "The download could not be durably saved. No job was added.",
            )
        }
        admitToQueue(id)
        return EnqueueResult.Accepted(id)
    }

    fun enqueueBatch(
        items: List<Pair<DownloadRequest, SizeEstimate?>>,
        playlistGroupId: String = UUID.randomUUID().toString(),
    ): BatchEnqueueResult {
        if (items.isEmpty()) {
            return BatchEnqueueResult.Rejected("empty_batch", "No items to enqueue.")
        }
        if (repository != null && storageStatus.value.readiness != StorageReadiness.READY) {
            return BatchEnqueueResult.Rejected(
                "storage_not_ready",
                "Storage is still initializing. Try again in a moment.",
            )
        }
        val settings = settingsRepository.settings.value
        val selectedTemplate = if (settings.customCommandMode) {
            val candidate = settings.customCommandTemplates.firstOrNull { it.id == settings.selectedCustomCommandTemplateId }
                ?: return BatchEnqueueResult.Rejected(
                    "template_missing",
                    "Select a valid yt-dlp command template in Settings.",
                )
            candidate.validationError()?.let { reason ->
                return BatchEnqueueResult.Rejected(
                    "template_invalid",
                    "Selected yt-dlp template needs review in Settings: $reason",
                )
            }
            candidate
        } else null

        val activeJobs = _jobs.value.count { !it.state.isTerminal }
        if (activeJobs + items.size > MAX_ADMITTED_JOBS) {
            return BatchEnqueueResult.Rejected(
                "queue_capacity",
                "The queue capacity would be exceeded (${activeJobs + items.size} > ${MAX_ADMITTED_JOBS} active jobs). No items were added.",
            )
        }

        if (runCatching { context.filesDir.usableSpace }.getOrDefault(Long.MAX_VALUE) < MIN_FREE_BYTES) {
            return BatchEnqueueResult.Rejected(
                "storage_full",
                "There is not enough free storage to safely add another download.",
            )
        }

        val totalItems = items.size
        val newJobs = items.mapIndexed { idx, (req, est) ->
            val itemIndex = req.playlistItemIndex ?: (idx + 1)
            val itemCount = req.playlistItemCount ?: totalItems
            val queuedRequest = req.copy(
                h264CompatibilityMode = settings.h264CompatibilityMode,
                commandTemplateId = selectedTemplate?.id,
                commandTemplateName = selectedTemplate?.name.orEmpty(),
                commandTemplateArguments = selectedTemplate?.arguments.orEmpty(),
                playlistGroupId = playlistGroupId,
                playlistItemIndex = itemIndex,
                playlistItemCount = itemCount,
            )
            val id = UUID.randomUUID().toString()
            DownloadJob(
                id = id,
                request = queuedRequest,
                title = est?.title?.takeIf(String::isNotBlank) ?: "",
                playlistItemIndex = itemIndex,
                playlistItemCount = itemCount,
                playlistGroupId = playlistGroupId,
                estimatedTotalBytes = est?.bytes?.takeIf { it > 0L },
                estimatedSizeAccuracy = est?.kind ?: SizeEstimateKind.UNAVAILABLE,
            )
        }

        mutate(persist = false) { current -> newJobs + current }
        val newJobIds = newJobs.mapTo(HashSet()) { it.id }
        if (!persistJobsNow(newJobIds)) {
            mutate(persist = false) { jobs -> jobs.filterNot { it.id in newJobIds } }
            return BatchEnqueueResult.Rejected(
                "storage_write_failed",
                "The playlist jobs could not be durably saved. No jobs were added.",
            )
        }

        newJobs.forEach { job ->
            admitToQueue(job.id)
        }
        return BatchEnqueueResult.Accepted(newJobs.map { it.id }, playlistGroupId)
    }

    suspend fun retry(jobId: String): String? = withContext(Dispatchers.IO) {
        val previous = _jobs.value.firstOrNull { it.id == jobId } ?: return@withContext null
        if (!previous.state.isTerminal) return@withContext null
        if (previous.state == JobState.DONE) return@withContext null
        cancelled.remove(jobId)
        pausedIds.remove(jobId)
        activeTransferEpochs[jobId] = transferEpochGenerator.incrementAndGet()
        runCatching { DownloadNotifications.cancelPaused(context, jobId) }
        val directory = runCatching { stagingDirectory(jobId) }.getOrNull()
        val preservePartial = !previous.publishStarted &&
            !previous.recoveryRequired &&
            directory != null &&
            hasPartialTransferFiles(directory)
        val creds = if (preservePartial) runCatching { resumeCredentialStore.load(jobId) }.getOrNull() else null
        if (!preservePartial) {
            runCatching { segmentStore.deleteForJob(jobId) }
            runCatching { resumeCredentialStore.delete(jobId) }
            runCatching { cleanupStaging(jobId, reason = "retry_no_partial_bytes") }
        } else {
            val existingMediaUrl = previous.request.resolvedMediaUrl ?: creds?.mediaUrl
            if (existingMediaUrl != null && UrlExpirationPolicy.isExpiredOrNearExpiry(existingMediaUrl)) {
                directory?.let { YtDlpInfoJsonPolicy.deleteInfoJson(it) }
            }
        }
        activeFallbackEngines.remove(jobId)?.let { engine ->
            runCatching {
                engine.cancel()
                engine.cleanup()
            }
        }
        if (_activeFallback.value?.jobId == jobId) {
            _activeFallback.value = null
        }
        val request = if (preservePartial) {
            val activeUrl = previous.request.resolvedMediaUrl ?: creds?.mediaUrl
            val unexpiredUrl = activeUrl?.takeUnless { UrlExpirationPolicy.isExpiredOrNearExpiry(it) }
            val restoredHeaders = if (unexpiredUrl != null) {
                HeaderValidation.sanitizeHeaders(
                    previous.request.resolvedHeaders.ifEmpty {
                        creds?.headers.orEmpty().ifEmpty { creds?.scopedTransferHeaders.orEmpty() }
                    },
                    allowedSessionOnly = true,
                    stripTransportControlledHeaders = true,
                )
            } else {
                emptyMap()
            }
            previous.request.copy(
                resolvedMediaUrl = unexpiredUrl,
                resolvedHeaders = restoredHeaders,
                resolvedHeadersOrigin = if (unexpiredUrl != null) {
                    HeaderValidation.originOf(unexpiredUrl).orEmpty()
                } else {
                    ""
                },
                fromBrowserFallback = previous.request.fromBrowserFallback || (creds?.fromBrowserFallback == true),
                browserTabTitle = previous.request.browserTabTitle.ifBlank { creds?.pageTitle.orEmpty() },
            )
        } else {
            previous.request.copy(
                resolvedMediaUrl = null,
                resolvedHeaders = emptyMap(),
                resolvedHeadersOrigin = "",
                fromBrowserFallback = false,
            )
        }
        // The logical job identity is stable across retries: late callbacks from an
        // older generation are rejected by attempt-scoped updates.
        val replacement = previous.copy(
            request = request,
            state = JobState.QUEUED,
            detail = if (preservePartial) "Resuming…" else "Queued retry",
            progress = if (preservePartial) previous.progress else 0f,
            speed = "",
            etaSeconds = null,
            downloadedBytes = if (preservePartial) previous.downloadedBytes else null,
            reportedTotalBytes = if (preservePartial) previous.reportedTotalBytes else null,
            reportedTotalIsExact = if (preservePartial) previous.reportedTotalIsExact else false,
            activeStream = null,
            playlistItemIndex = if (preservePartial) previous.playlistItemIndex else null,
            playlistItemCount = if (preservePartial) previous.playlistItemCount else null,
            // Clear page preflight estimates unless partial transfer progress is being resumed.
            estimatedTotalBytes = if (preservePartial) previous.estimatedTotalBytes else null,
            estimatedSizeAccuracy = if (preservePartial) previous.estimatedSizeAccuracy else SizeEstimateKind.UNAVAILABLE,
            outputUris = emptyList(),
            error = "",
            attempt = previous.attempt + 1,
            publishStarted = false,
            recoveryRequired = false,
            updatedAt = System.currentTimeMillis(),
        )
        pendingQueue.remove(jobId)
        pendingIds.remove(jobId)
        activeRunningJobs.remove(jobId)?.cancel()
        replace(replacement, persist = false)
        if (!persistJobsNow(setOf(jobId))) {
            replace(previous, persist = false)
            reportStoreIssue(
                stage = "Retry persistence",
                summary = "Could not persist retried download state",
                detail = "Job $jobId was not queued because its incremented attempt could not be durably saved.",
            )
            return@withContext null
        }
        admitToQueue(jobId)
        jobId
    }

    fun pause(jobId: String) {
        val currentJob = current(jobId) ?: return
        if (currentJob.state.isTerminal ||
            currentJob.state == JobState.PAUSED ||
            currentJob.state == JobState.POSTPROCESSING ||
            currentJob.state == JobState.WAITING_FOR_USER ||
            currentJob.publishStarted
        ) {
            return
        }
        pausedIds += jobId
        activeTransferEpochs[jobId] = transferEpochGenerator.incrementAndGet()
        pendingQueue.remove(jobId)
        pendingIds.remove(jobId)
        var transitioned = false
        mutate(persist = true) { list ->
            list.map { live ->
                if (live.id != jobId ||
                    live.state.isTerminal ||
                    live.state == JobState.PAUSED ||
                    live.state == JobState.POSTPROCESSING ||
                    live.state == JobState.WAITING_FOR_USER ||
                    live.publishStarted
                ) {
                    live
                } else {
                    transitioned = true
                    live.copy(
                        state = JobState.PAUSED,
                        detail = "Paused",
                        speed = "",
                        etaSeconds = null,
                        error = "",
                        stateGeneration = live.stateGeneration + 1L,
                        updatedAt = System.currentTimeMillis(),
                    )
                }
            }
        }
        if (!transitioned) return
        activeRunningJobs.remove(jobId)?.cancel()
        activeMultiConnectionHandles.remove(jobId)?.pause()
        runCatching { activeFallbackEngines.remove(jobId)?.apply { cancel(); cleanup() } }
        runCatching { activeEngineTokens.remove(jobId)?.cancel() }
        if (_activeFallback.value?.jobId == jobId) {
            _activeFallback.value = null
        }
        runCatching { YoutubeDL.getInstance().destroyProcessById(jobId) }
        activeMediaProcesses.remove(jobId)?.let { process ->
            runCatching { process.destroy() }
            scope.launch(Dispatchers.IO) {
                if (runCatching { process.waitFor(750, java.util.concurrent.TimeUnit.MILLISECONDS) }.getOrDefault(false).not()) {
                    runCatching { process.destroyForcibly() }
                }
            }
        }
        runCatching { DownloadNotifications.reconcileIdlePausedNotifications(context, _jobs.value) }
        triggerScheduler()
    }

    fun resume(jobId: String) {
        if (!resumeTransitioningIds.add(jobId)) return
        try {
            val job = _jobs.value.firstOrNull { it.id == jobId } ?: return
            if (job.state != JobState.PAUSED) return
            if (activeRunningJobs.containsKey(jobId) || pendingIds.contains(jobId)) return
            pausedIds.remove(jobId)
            cancelled.remove(jobId)
            activeTransferEpochs[jobId] = transferEpochGenerator.incrementAndGet()
            runCatching { DownloadNotifications.cancelPaused(context, jobId) }
            var resumed = false
            mutate(persist = true) { list ->
                list.map { live ->
                    if (live.id != jobId || live.state != JobState.PAUSED) {
                        live
                    } else {
                        resumed = true
                        live.copy(
                            state = JobState.QUEUED,
                            detail = "Resuming…",
                            speed = "",
                            etaSeconds = null,
                            error = "",
                            stateGeneration = live.stateGeneration + 1L,
                            updatedAt = System.currentTimeMillis(),
                        )
                    }
                }
            }
            if (resumed) {
                admitToQueue(jobId)
            }
        } finally {
            resumeTransitioningIds.remove(jobId)
        }
    }

    fun pauseAll() {
        val targets = _jobs.value
            .filter {
                !it.state.isTerminal &&
                    it.state != JobState.PAUSED &&
                    it.state != JobState.POSTPROCESSING &&
                    it.state != JobState.WAITING_FOR_USER &&
                    !it.publishStarted
            }
            .map { it.id }
        targets.forEach(::pause)
    }

    fun resumeAll() {
        val targets = _jobs.value
            .filter { it.state == JobState.PAUSED }
            .sortedBy { it.createdAt }
            .map { it.id }
        targets.forEach(::resume)
    }

    fun cancel(jobId: String) {
        val job = _jobs.value.firstOrNull { it.id == jobId } ?: return
        if (job.state.isTerminal) return
        cancelled += jobId
        pausedIds.remove(jobId)
        activeTransferEpochs[jobId] = transferEpochGenerator.incrementAndGet()
        pendingQueue.remove(jobId)
        pendingIds.remove(jobId)
        activeRunningJobs.remove(jobId)?.cancel()
        activeMultiConnectionHandles.remove(jobId)?.cancel()
        runCatching { activeFallbackEngines.remove(jobId)?.apply { cancel(); cleanup() } }
        runCatching { activeEngineTokens.remove(jobId)?.cancel() }
        if (_activeFallback.value?.jobId == jobId) {
            _activeFallback.value = null
        }
        runCatching { YoutubeDL.getInstance().destroyProcessById(jobId) }
        activeMediaProcesses.remove(jobId)?.let { process ->
            runCatching { process.destroy() }
            scope.launch(Dispatchers.IO) {
                if (runCatching { process.waitFor(750, java.util.concurrent.TimeUnit.MILLISECONDS) }.getOrDefault(false).not()) {
                    runCatching { process.destroyForcibly() }
                }
            }
        }
        update(
            jobId,
            state = JobState.CANCELLED,
            detail = "Cancelled",
            error = "",
            persist = true,
        )
        runCatching { DownloadNotifications.cancelPaused(context, jobId) }
        scope.launch(Dispatchers.IO) {
            runCatching { segmentStore.deleteForJob(jobId) }
            runCatching { resumeCredentialStore.delete(jobId) }
            cleanupStagingWhenSafe(jobId)
        }
        triggerScheduler()
    }

    fun cancelPlaylistGroup(playlistGroupId: String) {
        if (playlistGroupId.isBlank()) return
        val groupJobIds = _jobs.value
            .filter { it.playlistGroupId == playlistGroupId && !it.state.isTerminal }
            .map { it.id }
        groupJobIds.forEach { cancel(it) }
    }

    fun setJobDestination(jobId: String, treeUri: String) {
        val job = current(jobId) ?: return
        if (job.state != JobState.WAITING_FOR_USER) return
        val trimmed = treeUri.trim()
        if (trimmed.isBlank() || !OutputPublisher.hasPersistedTreePermission(context, Uri.parse(trimmed))) {
            update(
                jobId,
                state = JobState.WAITING_FOR_USER,
                detail = "Download location unavailable; choose location",
                persist = true,
            )
            return
        }
        val updated = job.copy(
            request = job.request.copy(destinationTreeUri = trimmed),
            state = JobState.PREPARING,
            detail = "Folder selected; resuming",
            updatedAt = System.currentTimeMillis(),
        )
        replace(updated, persist = true)
        admitToQueue(jobId)
    }

    fun fileExists(uriText: String): Boolean = publisher.fileExists(uriText)

    fun deleteHistoryRecord(jobId: String) {
        scope.launch(Dispatchers.IO) {
            deleteHistoryRecordWithResult(jobId)
        }
    }

    suspend fun deleteHistoryRecordWithResult(jobId: String): HistoryDeletionResult =
        withContext(Dispatchers.IO) {
            val target = resolveTerminalJobs(listOf(jobId))
            if (target.isEmpty()) return@withContext HistoryDeletionResult(0, 0)
            deleteJobsInternal(target, deleteFiles = false)
        }

    suspend fun deleteJobWithFiles(jobId: String): HistoryDeletionResult =
        withContext(Dispatchers.IO) {
            val target = resolveTerminalJobs(listOf(jobId))
            if (target.isEmpty()) return@withContext HistoryDeletionResult(0, 0)
            deleteJobsInternal(target, deleteFiles = true)
        }

    fun deleteHistoryRecords(jobIds: Collection<String>) {
        val targetIds = jobIds.toSet()
        scope.launch(Dispatchers.IO) {
            deleteHistoryRecordsWithResult(targetIds)
        }
    }

    suspend fun deleteHistoryRecordsWithResult(jobIds: Collection<String>): HistoryDeletionResult =
        withContext(Dispatchers.IO) {
            val target = resolveTerminalJobs(jobIds)
            if (target.isEmpty()) return@withContext HistoryDeletionResult(0, 0)
            deleteJobsInternal(target, deleteFiles = false)
        }

    suspend fun deleteJobsWithFiles(jobIds: Collection<String>): HistoryDeletionResult =
        withContext(Dispatchers.IO) {
            val target = resolveTerminalJobs(jobIds)
            if (target.isEmpty()) return@withContext HistoryDeletionResult(0, 0)
            deleteJobsInternal(target, deleteFiles = true)
        }

    suspend fun clearAllHistory(deleteFiles: Boolean): HistoryDeletionResult =
        withContext(Dispatchers.IO) {
            val target = resolveAllTerminalJobs()
            if (target.isEmpty()) return@withContext HistoryDeletionResult(0, 0)
            deleteJobsInternal(target, deleteFiles = deleteFiles)
        }

    suspend fun deletePlaylistGroup(playlistGroupId: String, deleteFiles: Boolean): HistoryDeletionResult =
        withContext(Dispatchers.IO) {
            if (playlistGroupId.isBlank()) return@withContext HistoryDeletionResult(0, 0)
            val groupJobs = resolveAllTerminalJobs().filter { it.playlistGroupId == playlistGroupId }
            if (groupJobs.isEmpty()) return@withContext HistoryDeletionResult(0, 0)
            deleteJobsInternal(groupJobs, deleteFiles = deleteFiles)
        }

    fun deleteJob(jobId: String) {
        deleteHistoryRecord(jobId)
    }

    fun clearFinished() {
        scope.launch(Dispatchers.IO) {
            val target = resolveAllTerminalJobs()
            if (target.isNotEmpty()) {
                deleteJobsInternal(target, deleteFiles = false)
            }
        }
    }

    private fun resolveAllTerminalJobs(): List<DownloadJob> {
        val combined = LinkedHashMap<String, DownloadJob>()
        repository?.cachedJobs()?.forEach { combined[it.id] = it }
        synchronized(_jobs) {
            _jobs.value.forEach { combined[it.id] = it }
        }
        return combined.values.filter { it.state.isTerminal }
    }

    private fun resolveTerminalJobs(jobIds: Collection<String>): List<DownloadJob> {
        val wanted = jobIds.toSet()
        if (wanted.isEmpty()) return emptyList()
        return resolveAllTerminalJobs().filter { it.id in wanted }
    }

    private suspend fun deleteJobsInternal(
        targetJobs: List<DownloadJob>,
        deleteFiles: Boolean,
    ): HistoryDeletionResult {
        var deletedFiles = 0
        var failedFiles = 0
        val deletableJobIds = ArrayList<String>(targetJobs.size)

        for (job in targetJobs) {
            if (!job.state.isTerminal) continue
            var jobFailedFiles = 0
            if (deleteFiles) {
                // Persist write-ahead cleanup intent before any physical provider delete so a
                // process crash or kill mid-deletion recovers cleanly on restart.
                for (uriText in job.outputUris) {
                    runCatching {
                        stagingCleanupStore.markHistoryDeletionPending(
                            job.id,
                            uriText,
                            "",
                            recordFailure = false,
                        )
                    }
                }
                for (uriText in job.outputUris) {
                    when (publisher.deleteWithOutcome(uriText)) {
                        DeleteOutcome.DELETED -> {
                            deletedFiles++
                            runCatching { stagingCleanupStore.clearHistoryDeletion(job.id, uriText) }
                        }
                        DeleteOutcome.ALREADY_ABSENT -> {
                            runCatching { stagingCleanupStore.clearHistoryDeletion(job.id, uriText) }
                        }
                        DeleteOutcome.FAILED -> {
                            failedFiles++
                            jobFailedFiles++
                            runCatching {
                                stagingCleanupStore.markHistoryDeletionPending(
                                    job.id,
                                    uriText,
                                    "Provider refused or could not delete output file",
                                    recordFailure = true,
                                )
                            }
                        }
                    }
                }
            }
            if (jobFailedFiles == 0) {
                deletableJobIds += job.id
            } else {
                reportStoreIssue(
                    stage = "History file deletion",
                    summary = "Could not delete downloaded file; History record retained",
                    detail = "One or more files for ${job.title.ifBlank { job.id }} could not be deleted from storage. Both the History record and a retry cleanup task were retained.",
                )
            }
        }

        val actuallyDeletedIds: Set<String> = if (repository != null) {
            if (deletableJobIds.isEmpty()) {
                emptySet()
            } else {
                val deleted = withContext(Dispatchers.IO + NonCancellable) {
                    repository.deleteJobsReturningIds(deletableJobIds)
                }
                val blockedIds = deletableJobIds.toSet() - deleted
                if (blockedIds.isNotEmpty()) {
                    reportBlockedHistoryDeletion(if (blockedIds.size == 1) blockedIds.single() else null)
                }
                mergePersistedIntoLive(
                    persisted = repository.cachedJobs(),
                    snapshotIds = null,
                    forceDropIds = deleted,
                )
                deleted
            }
        } else {
            val deleteSet = deletableJobIds.toSet()
            if (deleteSet.isNotEmpty()) {
                mutate(persist = true) { list ->
                    list.filterNot { it.id in deleteSet && it.state.isTerminal }
                }
            }
            deleteSet
        }

        actuallyDeletedIds.forEach { deletedId ->
            diagnosticStore.clearUrlsForJob(deletedId)
            runCatching { stagingCleanupStore.clearHistoryDeletionsForJob(deletedId) }
        }

        return HistoryDeletionResult(
            deletedRecordsCount = actuallyDeletedIds.size,
            deletedFilesCount = deletedFiles,
            failedFilesCount = failedFiles,
        )
    }

    /**
     * Best-effort size of the browser candidate that is actually being transferred. It runs
     * beside the transfer and never blocks it; until it finishes (or if it fails) the card
     * shows no estimate rather than the page-level number that described a different stream.
     */
    private fun estimateFallbackCandidate(
        jobId: String,
        job: DownloadJob,
        mediaUrl: String,
    ) {
        scope.launch(Dispatchers.IO) {
            val estimate = runCatching { estimateSize(job.request) }.getOrNull() ?: return@launch
            if (!estimate.isAvailable) return@launch
            val live = current(jobId) ?: return@launch
            if (!FallbackEstimateIdentity.stillApplies(live, job.attempt, mediaUrl)) return@launch
            update(
                jobId,
                estimatedTotalBytes = estimate.bytes,
                estimatedSizeAccuracy = estimate.kind,
                expectedAttempt = job.attempt,
            )
        }
    }

    /**
     * Metadata-only preflight for the confirmation, share and format UIs. One yt-dlp process
     * per source and selection returns the complete document; every resolution chip is still
     * calculated locally from that document. Concurrent callers (the download screen and the
     * share card, for example) join the same in-flight extraction, and [forceRefresh] bypasses
     * both caches for the retry action.
     *
     * Nothing here runs until an extraction is actually required, so a warm cache hit never
     * pays the Python/FFmpeg initialisation cost.
     */
    suspend fun estimateSize(request: DownloadRequest, forceRefresh: Boolean = false): SizeEstimate {
        val runtimeVersion = normalizedVersion(ytDlpRuntimeManager.activeVersion())
        return metadataRepository.estimate(request, runtimeVersion, forceRefresh)
    }

    /**
     * The shared metadata view used by the download screen (resolution sizes and subtitle
     * languages). It goes through the same repository as [estimateSize], so it never starts a
     * second extraction for a source that was already fetched.
     */
    suspend fun metadata(request: DownloadRequest, forceRefresh: Boolean = false): MetadataSnapshot? {
        val runtimeVersion = normalizedVersion(ytDlpRuntimeManager.activeVersion())
        return metadataRepository.snapshot(request, runtimeVersion, forceRefresh)
    }

    suspend fun expandPlaylist(
        request: DownloadRequest,
        maxItems: Int = 25,
        forceRefresh: Boolean = false,
    ): List<PlaylistItem>? {
        val runtimeVersion = normalizedVersion(ytDlpRuntimeManager.activeVersion())
        return metadataRepository.expandPlaylist(request, runtimeVersion, maxItems, forceRefresh)
    }

    private fun rememberEstimateDiagnostic(key: String): Boolean {
        if (recordedEstimateDiagnostics.size >= MAX_ESTIMATE_DIAGNOSTICS) {
            recordedEstimateDiagnostics.clear()
        }
        return recordedEstimateDiagnostics.add(key)
    }

    private fun reportStoreLoadStatus(result: JobStoreLoadResult?) {
        if (result == null) return
        val needsAttention = result.state == JobStoreLoadState.MALFORMED ||
            result.state == JobStoreLoadState.READ_FAILED ||
            result.state == JobStoreLoadState.UNSUPPORTED_SCHEMA ||
            result.state == JobStoreLoadState.RECOVERED
        if (!needsAttention) return
        val summary = when (result.state) {
            JobStoreLoadState.RECOVERED ->
                "Queue/history recovered with ${result.skippedRecords} unreadable record(s)"
            JobStoreLoadState.MALFORMED -> "Queue/history file was malformed and could not be decoded"
            JobStoreLoadState.UNSUPPORTED_SCHEMA -> "Queue/history file uses an unsupported schema version"
            JobStoreLoadState.READ_FAILED -> "Queue/history file could not be read"
            JobStoreLoadState.MISSING, JobStoreLoadState.EMPTY, JobStoreLoadState.OK -> return
        }
        reportStoreIssue(
            stage = "Queue/history recovery",
            summary = summary,
            detail = buildString {
                if (result.detail.isNotBlank()) appendLine(result.detail)
                appendLine("state=${result.state.name} kept=${result.jobs.size} skipped=${result.skippedRecords}")
                result.recoveryCopy?.let { appendLine("recoveryCopy=${it.name}") }
                append("The original file was preserved; it is not overwritten during load.")
            },
        )
    }

    /**
     * Single authoritative persistence path. The snapshot is selected inside
     * [persistenceLock], after every earlier writer completed, so a stale snapshot can never
     * replace a newer terminal snapshot. The store re-reads the file it just replaced and
     * reports success only when the exact job states are durable.
     */
    private suspend fun markJobFailedDurably(
        jobId: String,
        detail: String,
        error: String,
    ) {
        withContext(Dispatchers.IO + NonCancellable) {
            synchronized(persistenceLock) {
                val pinned = setOf(jobId) + pinnedJobIdsFromJournal()
                val currentSnapshot = synchronized(_jobs) { _jobs.value }
                val currentJob = currentSnapshot.firstOrNull { it.id == jobId } ?: return@synchronized
                if (!JobStateGuard.allowsStateChange(currentJob.state, JobState.FAILED)) return@synchronized
                val failedJob = currentJob.copy(
                    state = JobState.FAILED,
                    detail = detail,
                    error = error,
                    speed = "",
                    etaSeconds = null,
                    updatedAt = System.currentTimeMillis(),
                )
                val failedSnapshot = currentSnapshot.map { if (it.id == jobId) failedJob else it }
                val result = store.save(failedSnapshot, pinned)
                if (!result.success) {
                    reportStoreIssue(
                        stage = "Queue/history persistence",
                        summary = "Could not save queue and history",
                        detail = result.error.ifBlank { "Unknown storage error" },
                    )
                }
                mutate(persist = false) { list ->
                    list.map { job ->
                        if (job.id == jobId &&
                            job.attempt == failedJob.attempt &&
                            JobStateGuard.allowsStateChange(job.state, JobState.FAILED)
                        ) {
                            failedJob
                        } else {
                            job
                        }
                    }
                }
                store.cachedJobs()?.let { persisted ->
                    mergePersistedIntoLive(persisted, snapshotIds = setOf(jobId))
                }
            }
        }
    }

    private fun persistJobsNow(extraPinnedJobIds: Set<String> = emptySet()): Boolean {
        var snapshotIds: Set<String> = emptySet()
        val result = synchronized(persistenceLock) {
            val pinned = extraPinnedJobIds + pinnedJobIdsFromJournal()
            val snapshot = synchronized(_jobs) { _jobs.value }
            snapshotIds = snapshot.mapTo(HashSet()) { it.id }
            store.save(snapshot, pinned)
        }
        if (!result.success) {
            reportStoreIssue(
                stage = "Queue/history persistence",
                summary = "Could not save queue and history",
                detail = result.error.ifBlank { "Unknown storage error" },
            )
        } else {
            store.cachedJobs()?.let { persisted ->
                mergePersistedIntoLive(persisted, snapshotIds = snapshotIds)
            }
        }
        return result.success
    }

    /**
     * Jobs referenced by unresolved publication transactions are never evicted by the
     * history cap. If the journal itself cannot be read, every job that entered publication
     * is pinned: the manager cannot prove which history records are still needed.
     */
    private fun pinnedJobIdsFromJournal(): Set<String> {
        val load = runCatching { publisher.activeJournal.loadWithStatus() }.getOrNull()
        if (load == null ||
            load.state == PublicationJournalLoadState.READ_FAILED ||
            load.state == PublicationJournalLoadState.UNSUPPORTED_SCHEMA ||
            load.state == PublicationJournalLoadState.CORRUPT
        ) {
            return _jobs.value.filter { it.publishStarted }.mapTo(HashSet()) { it.id }
        }
        return load.entries
            .filter { it.status != PublicationTransactionStatus.RECONCILED }
            .mapTo(HashSet()) { it.jobId }
    }

    private fun reportBlockedHistoryDeletion(jobId: String?) {
        reportStoreIssue(
            stage = "History deletion",
            summary = "History record retained for storage recovery",
            detail = if (jobId == null) {
                "At least one selected history record still owns an unresolved publication or provider cleanup obligation. Resolve the storage issue in Diagnostics before deleting it."
            } else {
                "Job $jobId still owns an unresolved publication or provider cleanup obligation. Resolve the storage issue in Diagnostics before deleting it."
            },
        )
    }

    private fun reportStoreIssue(stage: String, summary: String, detail: String) {
        if (!reportedStoreIssues.add("$stage|$summary")) return
        Log.w("VRKA", "$summary: ${detail.take(300)}")
        scope.launch(Dispatchers.IO) {
            diagnosticStore.record(
                DiagnosticEntry(
                    jobId = "storage-" + UUID.randomUUID(),
                    title = "Queue and history storage",
                    stage = stage,
                    failureCategory = "STORAGE",
                    summary = summary,
                    detail = detail,
                    url = "",
                    quality = "",
                    acquisitionMethod = "Local storage",
                ),
            )
        }
    }

    private suspend fun recordSizeDiagnostic(request: DownloadRequest, preflight: SizePreflight) {
        val estimate = preflight.estimate
        diagnosticStore.record(
            DiagnosticEntry(
                jobId = "preflight-" + UUID.randomUUID(),
                title = estimate.title.ifBlank { request.url },
                stage = "Size preflight",
                failureCategory = "SIZE_UNAVAILABLE",
                summary = buildString {
                    append("Size estimate unavailable: ")
                    append(estimate.detail.ifBlank { "unknown" })
                    if (preflight.timedOut) {
                        append(" (timed out after ").append(preflight.durationMs).append(" ms)")
                    }
                },
                detail = buildString {
                    appendLine("mode=${request.mode} quality=${request.quality.label} fps60=${request.prefer60Fps}")
                    appendLine("selector=${preflight.formatSelector}")
                    appendLine("runtime=${preflight.runtimeLabel}")
                    appendLine(
                        "startedAt=${preflight.startedAtEpochMs} finishedAt=${preflight.finishedAtEpochMs} " +
                            "durationMs=${preflight.durationMs} exit=${preflight.exitCode ?: "unknown"} " +
                            "timedOut=${preflight.timedOut} stdoutChars=${preflight.stdoutChars}",
                    )
                    if (preflight.command.isNotBlank()) {
                        appendLine("command: ${preflight.command}")
                    }
                    if (preflight.documentSummary.isNotBlank()) {
                        appendLine("response: ${preflight.documentSummary}")
                    }
                    if (estimate.diagnostic.isNotBlank()) appendLine(estimate.diagnostic)
                    if (preflight.stderrTail.isNotBlank()) {
                        appendLine("stderr:")
                        appendLine(preflight.stderrTail)
                    }
                },
                url = "",
                sourceUrl = "",
                candidateUrl = "",
                quality = request.quality.label,
                acquisitionMethod = "Native yt-dlp",
                runtime = preflight.runtimeLabel,
            ),
        )
    }

    fun updateRuntime(channel: UpdatePreference) {
        if (_runtime.value.busy) return
        scope.launch(Dispatchers.IO) {
            _runtime.value = _runtime.value.copy(busy = true, message = "Updating yt-dlp")
            runCatching {
                ensureInitialized()
                val updater = SecureComponentUpdater(context)
                val targetTag = updater.fetchLatestReleaseTag(channel)
                val postVersion = updater.updateYtDlp(channel, targetTag).getOrThrow()
                val version = normalizedVersion(postVersion)
                if (ytDlpRuntimeManager.isCustomActive()) {
                    _runtime.value = RuntimeStatus(
                        initialized = true,
                        version = normalizedVersion(ytDlpRuntimeManager.activeVersion()),
                        message = "Stock yt-dlp updated to " + version + "; active runtime unchanged (" +
                            ytDlpRuntimeManager.activeDescription() + ")",
                    )
                } else {
                    _runtime.value = RuntimeStatus(
                        initialized = true,
                        version = version,
                        message = "yt-dlp " + version + " ready",
                    )
                }
            }.onFailure { error ->
                Log.e("VRKA", "Runtime update failed", error)
                val bundled = normalizedVersion(ytDlpRuntimeManager.activeVersion())
                _runtime.value = RuntimeStatus(
                    initialized = initialized.get(),
                    version = bundled,
                    message = "Update failed; known-good runtime retained: " + safeError(error),
                )
            }
        }
    }

    fun openOutput(uriText: String) {
        val uri = Uri.parse(uriText)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            data = uri
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        runCatching { context.startActivity(intent) }
    }

    fun shareOutput(uriText: String) {
        val uri = Uri.parse(uriText)
        val intent = Intent.createChooser(
            Intent(Intent.ACTION_SEND).apply {
                type = context.contentResolver.getType(uri) ?: "*/*"
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            },
            "Share with",
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { context.startActivity(intent) }
    }

    private suspend fun process(jobId: String, transferEpoch: Long) {
        if (isStoppedOrStale(jobId, transferEpoch)) return
        val currentJobInitial = current(jobId) ?: return
        val saveMode = settingsRepository.settings.value.saveLocationMode
        val hasExplicitDest = currentJobInitial.request.destinationTreeUri != null

        if (saveMode == SaveLocationMode.ASK_EVERY_TIME && !hasExplicitDest) {
            update(
                jobId,
                state = JobState.WAITING_FOR_USER,
                detail = "Choose download location to start",
                persist = true,
            )
            return
        }

        val targetTreeUri = currentJobInitial.request.destinationTreeUri?.takeIf { it.isNotBlank() }
            ?: settingsRepository.settings.value.outputTreeUri.takeIf { it.isNotBlank() }
        if (OutputPublisher.requiresSafDestination() && targetTreeUri == null) {
            // API 26-28 cannot publish through MediaStore.Downloads and VRKA deliberately does
            // not request WRITE_EXTERNAL_STORAGE. Require the folder before any bytes move.
            update(
                jobId,
                state = JobState.WAITING_FOR_USER,
                detail = "Choose download location to start",
                persist = true,
            )
            return
        }
        if (!targetTreeUri.isNullOrBlank()) {
            val treeUri = Uri.parse(targetTreeUri)
            if (!OutputPublisher.hasPersistedTreePermission(context, treeUri)) {
                Log.w("VRKA", "Tree permission not granted or revoked for $targetTreeUri")
                update(
                    jobId,
                    state = JobState.WAITING_FOR_USER,
                    detail = "Download location unavailable; choose location",
                    persist = true,
                )
                return
            }
        }

        var currentStage = "Direct Extraction"
        var failurePhase = TransferFailurePhase.DIRECT_EXTRACTION
        val isResumingJob = currentJobInitial.detail.contains("resuming", ignoreCase = true) ||
            (currentJobInitial.downloadedBytes ?: 0L) > 0L ||
            currentJobInitial.progress > 0f
        update(
            jobId,
            state = JobState.PREPARING,
            detail = if (isResumingJob) "Resuming…" else "Starting runtime",
            persist = true,
        )
        startForegroundServiceSafely()
        try {
            ensureInitialized()
            var job = current(jobId) ?: return
            if (isStoppedOrStale(jobId, transferEpoch)) return

            val customCommandMode = !job.request.commandTemplateId.isNullOrBlank()
            var failure: Throwable? = null
            if (customCommandMode) {
                update(
                    jobId,
                    state = JobState.PREPARING,
                    detail = "Custom command: ${job.request.commandTemplateName.ifBlank { "yt-dlp" }}",
                    persist = true,
                )
                failure = runCatching { downloadOnce(job, transferEpoch) }.exceptionOrNull()
                if (isStoppedOrStale(jobId, transferEpoch)) return
                if (failure == null) return
                Log.e("VRKA", "Custom yt-dlp attempt failed; checking normal recovery paths: ${safeError(failure)}")
            } else {
                // The transfer prints the resolved title itself (`__VRKA_TITLE__`), so a
                // separate getInfo() probe only repeated metadata extraction and delayed the
                // real transfer. Jobs still receive their title as soon as extraction starts.
                job = restoreCredentialsIfPresent(current(jobId) ?: return)
                val initialResolvedUrl = job.request.resolvedMediaUrl
                if (initialResolvedUrl != null) {
                    val savedCreds = runCatching { resumeCredentialStore.load(jobId) }.getOrNull()
                    val scopedHeaders = savedCreds?.scopedTransferHeaders
                        ?.takeIf { it.isNotEmpty() }
                        ?: HeaderValidation.resolveEffectiveHeaders(job.request)
                    val preExpired = UrlExpirationPolicy.isExpiredOrNearExpiry(initialResolvedUrl) ||
                        savedCreds?.isExpired() == true

                    failurePhase = TransferFailurePhase.RESOLVED_CANDIDATE_TRANSFER
                    failure = if (preExpired) {
                        LinkExpiredException(410, "Resolved link expired before resume")
                    } else {
                        executeResolvedCandidateTransfer(
                            job = job,
                            targetUrl = initialResolvedUrl,
                            mediaKind = savedCreds?.mediaKind?.let { kindStr ->
                                CandidateKind.entries.firstOrNull { it.value == kindStr }
                            } ?: mediaKind(initialResolvedUrl),
                            scopedHeaders = scopedHeaders,
                            transferEpoch = transferEpoch,
                            currentStageSetter = { currentStage = it },
                        )
                    }

                    // Tier 2: Re-acquire expired Browser Fallback link ONCE keeping strict 15s uBlock gate and partial bytes.
                    val needsRefresh = failure != null &&
                        current(jobId)?.publishStarted != true &&
                        !isStoppedOrStale(jobId, transferEpoch) &&
                        (failure is LinkExpiredException ||
                            UrlExpirationPolicy.isHttpLinkExpiredError(failure.message.orEmpty()))
                    if (needsRefresh) {
                        currentStage = "Browser Fallback Refresh"
                        failure = performTier2BrowserReacquireAndTransfer(
                            jobId = jobId,
                            previousJob = job,
                            transferEpoch = transferEpoch,
                            phaseSetter = { failurePhase = it },
                            currentStageSetter = { currentStage = it },
                        )
                    }
                } else if (shouldUseMultiConnectionForUrl(job, job.request.url, isBrowserFallbackDirect = false)) {
                    currentStage = "Multi-connection HTTP Transfer"
                    failurePhase = TransferFailurePhase.DIRECT_MULTI_CONNECTION
                    failure = executeMultiConnectionWithYtdlpFallback(
                        job = job,
                        targetUrl = job.request.url,
                        pageUrl = null,
                        headers = HeaderValidation.resolveEffectiveHeaders(job.request),
                        transferEpoch = transferEpoch,
                        fallbackStageLabel = "Direct Extraction",
                        currentStageSetter = { currentStage = it },
                    )
                } else {
                    val stagingDir = stagingDirectory(jobId)
                    val infoJsonValidBefore = YtDlpInfoJsonPolicy.hasUsableInfoJson(job, stagingDir)
                    failure = runCatching {
                        downloadOnce(job, transferEpoch, allowInfoJsonLoad = infoJsonValidBefore)
                    }.exceptionOrNull()
                    if (!isStoppedOrStale(jobId, transferEpoch) &&
                        failure != null &&
                        (infoJsonValidBefore ||
                            (hasPartialTransferFiles(stagingDir) &&
                                UrlExpirationPolicy.isHttpLinkExpiredError(failure?.message.orEmpty())))
                    ) {
                        // E2(c): Refresh expired extractor link ONCE while keeping .part/.ytdl intact.
                        YtDlpInfoJsonPolicy.deleteInfoJson(stagingDir)
                        update(
                            jobId,
                            state = JobState.DOWNLOADING,
                            detail = "Refreshing link…",
                            error = "",
                            persist = true,
                            expectedAttempt = job.attempt,
                            expectedTransferEpoch = transferEpoch,
                        )
                        failure = runCatching {
                            downloadOnce(current(jobId) ?: job, transferEpoch, allowInfoJsonLoad = false)
                        }.exceptionOrNull()
                    }
                }
                if (isStoppedOrStale(jobId, transferEpoch)) {
                    return
                }
                if (failure != null) {
                    Log.e("VRKA", "Direct attempt failed: ${safeError(failure)}")
                }
            }

            job = current(jobId) ?: return

            // v5.0.2 contract: one automatic native attempt. The user explicitly rejected
            // automatic retries, so a failure is classified once and either enters browser
            // fallback immediately or is reported with the manual Retry action.
            val priorCategories = mutableListOf<FailureCategory>()
            if (failure != null) {
                val firstCategory = classifyDownloadError(cleanErrorOutput(failure.message.orEmpty()))
                if (firstCategory != FailureCategory.UNKNOWN) {
                    priorCategories.add(firstCategory)
                }
            }

            // Subtitle failure isolation: a subtitle-only failure must not discard an
            // otherwise valid media transfer. This is a deterministic media-preservation
            // path, not a transient retry, and it never repeats transferred media bytes
            // because the second pass runs without subtitles against the same staging files.
            if (
                failure != null &&
                !customCommandMode &&
                job.request.downloadSubtitles &&
                !isCancelled(jobId) &&
                isSubtitleFailure(
                    failure.message.orEmpty(),
                    (failure as? DownloadExecutionException)?.outputTail?.joinToString("\n").orEmpty()
                )
            ) {
                Log.w("VRKA", "Job $jobId failed due to subtitle issue; saving media without subtitles")
                cleanupStaging(job.id)
                update(
                    job.id,
                    state = JobState.PREPARING,
                    detail = "Saving media without subtitles",
                    persist = true,
                )
                val mediaOnlyJob = job.copy(request = job.request.copy(downloadSubtitles = false))
                failure = runCatching { downloadOnce(mediaOnlyJob, transferEpoch) }.exceptionOrNull()
                if (isStoppedOrStale(jobId, transferEpoch)) return
            }

            // Thumbnail failure isolation: containers like .webm/.avi or thumbnail HTTP errors must not
            // discard an otherwise valid video/audio transfer. Retry post-processing/save without
            // embedding cover art, never triggering Browser Fallback.
            if (
                failure != null &&
                !customCommandMode &&
                job.request.embedThumbnail &&
                !isStoppedOrStale(jobId, transferEpoch) &&
                com.mvrk.vrka.engine.isThumbnailFailure(
                    failure.message.orEmpty(),
                    (failure as? DownloadExecutionException)?.outputTail?.joinToString("\n").orEmpty(),
                )
            ) {
                Log.w("VRKA", "Job $jobId failed during thumbnail embedding; saving media without cover art")
                cleanupStaging(job.id)
                update(
                    job.id,
                    state = JobState.PREPARING,
                    detail = "Saving media without cover art",
                    persist = true,
                )
                val withoutThumbnailJob = job.copy(request = job.request.copy(embedThumbnail = false))
                failure = runCatching { downloadOnce(withoutThumbnailJob, transferEpoch) }.exceptionOrNull()
                if (isStoppedOrStale(jobId, transferEpoch)) return
            }

            // Failure classification and browser-fallback eligibility
            if (failure !is SecurityException &&
                DownloadRequestFactory.shouldAttemptBrowserFallback(
                    request = job.request,
                    hasFailure = failure != null,
                    cancelled = isStoppedOrStale(jobId, transferEpoch),
                )
            ) {
                val fallbackFailure = requireNotNull(failure) { "Browser fallback requested without a failed attempt." }
                val errorMessage = fallbackFailure.message.orEmpty()
                val latestExecFailure = fallbackFailure as? DownloadExecutionException
                val outputTailText = latestExecFailure?.outputTail?.joinToString("\n").orEmpty()
                val transferStarted = latestExecFailure?.transferStarted == true ||
                    job.progress > 0f ||
                    isTransferFailureAfterResolution(outputTailText, hasTransferStarted = false)

                val (category, isRecoverable) = classifyAndCheckRecoverable(
                    errorMessage = errorMessage,
                    targetUrl = job.request.url,
                    executionOutput = outputTailText,
                    hasResolvedMediaUrl = false,
                    hasTransferStarted = transferStarted,
                    priorCategories = priorCategories,
                )

                if (isRecoverable) {
                    // Automatic browser fallback
                    currentStage = "Browser Fallback Discovery"
                    failurePhase = TransferFailurePhase.BROWSER_DISCOVERY
                    update(
                        jobId,
                        state = JobState.BROWSER_FALLBACK,
                        detail = "Direct extraction failed ($category); starting browser fallback",
                        error = "",
                        resetEstimate = true,
                        persist = true,
                    )

                    val result = runFallbackDiscovery(
                        jobId = jobId,
                        job = job,
                        isVisible = true,
                        escalateAfterMs = null,
                    )
                    when (result) {
                        is FallbackResult.Success -> {
                            if (isStoppedOrStale(jobId, transferEpoch) || current(jobId)?.state?.isTerminal == true) {
                                return
                            }
                            failure = executeFallbackCandidatesWithFailover(
                                jobId = jobId,
                                baseJob = job,
                                result = result,
                                transferEpoch = transferEpoch,
                                isTier2Refresh = false,
                                phaseSetter = { failurePhase = it },
                                currentStageSetter = { currentStage = it },
                            )
                            if (isStoppedOrStale(jobId, transferEpoch)) {
                                return
                            }
                        }
                        is FallbackResult.Failed -> {
                            Log.e("VRKA", "Browser fallback failed: ${result.reason}")
                            failure = RuntimeException(result.reason.ifBlank { "Browser fallback could not find a media stream" })
                        }
                        is FallbackResult.Cancelled -> {
                            // Cancellation handled below
                            return
                        }
                    }
                } else {
                    // Terminal failure — NOT eligible for fallback
                }
            }

            if (failure != null) throw failure
        } catch (error: Throwable) {
            if (error is CancellationException) throw error
            if (isPaused(jobId) || isStaleEpoch(jobId, transferEpoch)) {
                return
            }
            Log.e("VRKA", "Download processing for $jobId failed: ${safeError(error)}")
            if (!isCancelled(jobId)) {
                val preCurrentJob = current(jobId)
                if (preCurrentJob?.publishStarted == true || preCurrentJob?.detail?.contains("Publishing", ignoreCase = true) == true) {
                    failurePhase = TransferFailurePhase.PUBLISHING
                }
                val failureMsg = safeError(error)
                val rawErrorEvidence = buildString {
                    append(error.message.orEmpty())
                    val tail = (error as? DownloadExecutionException)?.outputTail?.takeLast(10)?.joinToString("\n").orEmpty()
                    if (tail.isNotBlank()) {
                        append('\n')
                        append(tail)
                    }
                }
                val cleanedRawEvidence = cleanErrorOutput(rawErrorEvidence)
                val classifiedCategory = classifyDownloadError(cleanedRawEvidence)
                val verificationIncomplete = classifiedCategory == FailureCategory.CLOUDFLARE ||
                    failureMsg.contains("verification was not completed", ignoreCase = true) ||
                    cleanedRawEvidence.contains("verification was not completed", ignoreCase = true)
                val browserDiscoveryFailed = !verificationIncomplete && (
                    failurePhase == TransferFailurePhase.BROWSER_DISCOVERY ||
                        (failureMsg.contains("browser fallback could not find", ignoreCase = true) &&
                            failurePhase != TransferFailurePhase.RESOLVED_CANDIDATE_TRANSFER &&
                            failurePhase != TransferFailurePhase.DIRECT_MULTI_CONNECTION &&
                            failurePhase != TransferFailurePhase.PUBLISHING)
                    )
                val isActualResume = !browserDiscoveryFailed && !verificationIncomplete && (
                    isResumingJob ||
                        preCurrentJob?.detail?.contains("Refreshing", ignoreCase = true) == true ||
                        error is LinkExpiredException
                    )
                val category = when {
                    verificationIncomplete -> FailureCategory.CLOUDFLARE
                    browserDiscoveryFailed -> FailureCategory.BROWSER_RECOVERABLE
                    else -> classifiedCategory
                }
                val failureDetail = when {
                    verificationIncomplete -> "Site verification required"
                    browserDiscoveryFailed -> "Browser fallback could not find a media stream"
                    category == FailureCategory.CLOUDFLARE -> "Site verification required"
                    category == FailureCategory.HTTP && Regex("""\b429\b|rate[- ]?limit|too many requests""", RegexOption.IGNORE_CASE).containsMatchIn(rawErrorEvidence) ->
                        "Rate limited (HTTP 429)"
                    category == FailureCategory.HTTP && rawErrorEvidence.contains("browser credential/custom header", ignoreCase = true) ->
                        "Request rejected (HTTP 401/403)"
                    category == FailureCategory.HTTP && Regex("""\b403\b""").containsMatchIn(rawErrorEvidence) && !isActualResume ->
                        "Server rejected request (HTTP 403)"
                    error is LinkExpiredException || (isActualResume && UrlExpirationPolicy.isHttpLinkExpiredError(rawErrorEvidence)) ->
                        "Expired link"
                    else -> "Download failed"
                }
                markJobFailedDurably(
                    jobId = jobId,
                    detail = failureDetail,
                    error = failureMsg,
                )
                val currentJob = current(jobId)
                val stage = if (failurePhase == TransferFailurePhase.PUBLISHING ||
                    currentJob?.detail?.contains("Publishing", ignoreCase = true) == true
                ) {
                    "Publishing"
                } else {
                    currentStage
                }
                val tailOutput = (error as? DownloadExecutionException)?.outputTail?.takeLast(30)?.joinToString("\n")
                    ?: error.message.orEmpty().take(2000)
                val sourceUrl = currentJob?.request?.url.orEmpty()
                val recordedSummary = ResumeFailureFormatter.formatSummary(
                    rawMessage = cleanErrorOutput(rawErrorEvidence).ifBlank { failureMsg },
                    isResumeContext = isActualResume,
                )
                diagnosticStore.record(
                    DiagnosticEntry(
                        jobId = jobId,
                        title = currentJob?.title?.ifBlank { sourceUrl }.orEmpty(),
                        stage = stage,
                        failureCategory = category.name,
                        summary = recordedSummary,
                        detail = tailOutput,
                        url = sourceUrl,
                        sourceUrl = sourceUrl,
                        candidateUrl = currentJob?.request?.resolvedMediaUrl.orEmpty(),
                        jobAttempt = currentJob?.attempt ?: 0,
                        quality = currentJob?.request?.quality?.label.orEmpty(),
                        acquisitionMethod = if (failurePhase == TransferFailurePhase.BROWSER_DISCOVERY ||
                            browserDiscoveryFailed ||
                            currentJob?.request?.fromBrowserFallback == true ||
                            currentJob?.request?.resolvedMediaUrl != null
                        ) {
                            DiagnosticStore.BROWSER_FALLBACK_METHOD
                        } else {
                            "Native yt-dlp"
                        },
                        runtime = formatRuntimeLabel(currentJob),
                    )
                )
            }
            val currentDir = runCatching { stagingDirectory(jobId) }.getOrNull()
            val shouldPreservePartial = !isCancelled(jobId) &&
                error !is SecurityException &&
                current(jobId)?.publishStarted != true &&
                currentDir != null &&
                hasPartialTransferFiles(currentDir)
            if (!shouldPreservePartial) {
                cleanupStagingWhenSafe(jobId)
            }
        } finally {
            activeMultiConnectionHandles.remove(jobId)
            activeFallbackEngines.remove(jobId)?.cancel()
            activeEngineTokens.remove(jobId)?.cancel()
            stopForegroundServiceIfIdleSafely()
        }
    }

    private fun startForegroundServiceSafely() {
        runCatching { DownloadService.start(context) }
            .onFailure {
                Log.w(
                    "VRKA",
                    "Foreground service unavailable; transfer continues under the user-initiated job: ${safeError(it)}",
                )
            }
    }

    private fun stopForegroundServiceIfIdleSafely() {
        runCatching { DownloadService.stopIfIdle(context) }
    }

    private fun shouldUseMultiConnectionForUrl(
        job: DownloadJob,
        targetUrl: String,
        isBrowserFallbackDirect: Boolean,
    ): Boolean {
        if (job.request.fromBrowserFallback) return false
        if (customDownloadExecutor != null && !allowMultiConnectionWithCustomExecutorForTesting) return false
        val settings = settingsRepository.settings.value
        if (!settings.multiConnectionEnabled) return false
        if (!job.request.commandTemplateId.isNullOrBlank()) return false
        if (job.request.isPlaylist) return false
        if (job.request.trimStart.isNotBlank() || job.request.trimEnd.isNotBlank()) return false
        if (job.request.sponsorBlock) return false
        if (MediaAssembly.isHlsPlaylist(targetUrl) || MediaAssembly.isDashManifest(targetUrl)) return false
        val uriOk = CustomCommandPolicy.isHttpUrl(targetUrl)
        if (!uriOk) return false
        return if (isBrowserFallbackDirect) {
            val kind = mediaKind(targetUrl)
            (kind == CandidateKind.DIRECT || kind == CandidateKind.OTHER) &&
                (job.request.mode != MediaMode.AUDIO || DirectHttpLinkClassifier.isCompatibleDirectAudio(targetUrl, job.request.audioFormat))
        } else {
            !job.request.downloadSubtitles &&
                DirectHttpLinkClassifier.isDirectHttpFileCandidate(targetUrl, job.request.mode) &&
                (job.request.mode != MediaMode.AUDIO || DirectHttpLinkClassifier.isCompatibleDirectAudio(targetUrl, job.request.audioFormat))
        }
    }

    private suspend fun executeMultiConnectionWithYtdlpFallback(
        job: DownloadJob,
        targetUrl: String,
        pageUrl: String?,
        headers: Map<String, String>,
        transferEpoch: Long,
        fallbackStageLabel: String,
        currentStageSetter: (String) -> Unit,
    ): Throwable? {
        if (isStoppedOrStale(job.id, transferEpoch)) return null
        val directory = stagingDirectory(job.id)
        val settings = settingsRepository.settings.value
        val connections = settings.multiConnectionCount.coerceIn(
            SettingsRepository.MIN_MULTI_CONNECTION_COUNT,
            SettingsRepository.MAX_MULTI_CONNECTION_COUNT,
        )
        val handle = MultiConnectionCancellationHandle()
        activeMultiConnectionHandles[job.id] = handle
        if (isStoppedOrStale(job.id, transferEpoch)) {
            if (isPaused(job.id)) handle.pause() else handle.cancel()
            activeMultiConnectionHandles.remove(job.id, handle)
            return null
        }

        val isResumingTransfer = job.detail.contains("resuming", ignoreCase = true) ||
            (job.downloadedBytes ?: 0L) > 0L ||
            job.progress > 0f
        update(
            job.id,
            state = if (isResumingTransfer) JobState.DOWNLOADING else JobState.DOWNLOADING,
            detail = if (isResumingTransfer) "Resuming…" else "Downloading (${connections} connections)",
            error = "",
            runtimeName = "OkHttp",
            runtimeVersion = "$connections-conn",
            persist = true,
            expectedAttempt = job.attempt,
            expectedTransferEpoch = transferEpoch,
        )

        val result = try {
            multiConnectionDownloader.download(
                jobId = job.id,
                sourceUrl = targetUrl,
                pageUrl = pageUrl,
                baseHeaders = headers,
                stagingDirectory = directory,
                mode = job.request.mode,
                audioFormat = job.request.audioFormat,
                connectionCount = connections,
                handle = handle,
                onProgress = { snap ->
                    if (isStoppedOrStale(job.id, transferEpoch)) return@download
                    val pct = if (snap.totalBytes > 0L) {
                        ((snap.downloadedBytes * 100f) / snap.totalBytes.toFloat()).coerceIn(0f, 100f)
                    } else {
                        0f
                    }
                    val speedText = snap.speedBytesPerSec.takeIf { it > 0L }
                        ?.let { UnifiedProgressSnapshot.formatSpeed(it, LocaleHelper.activeLocale(context)) }
                        .orEmpty()
                    update(
                        job.id,
                        state = JobState.DOWNLOADING,
                        progress = pct,
                        downloadedBytes = snap.downloadedBytes,
                        reportedTotalBytes = snap.totalBytes,
                        reportedTotalIsExact = true,
                        activeStream = ActiveStream.MEDIA,
                        speed = speedText,
                        etaSeconds = snap.etaSeconds,
                        detail = if (isResumingTransfer && speedText.isBlank() && snap.etaSeconds == null) {
                            "Resuming…"
                        } else {
                            "Downloading ($connections connections)"
                        },
                        expectedAttempt = job.attempt,
                        expectedTransferEpoch = transferEpoch,
                    )
                },
            )
        } finally {
            activeMultiConnectionHandles.remove(job.id, handle)
        }

        if (isStoppedOrStale(job.id, transferEpoch)) return null

        return when (result) {
            is MultiConnectionResult.Completed -> {
                val outputs = listOf(result.outputFile)
                val customStreamValidation = streamValidationOverride
                val validationError = runCatching {
                    if (customStreamValidation != null) {
                        customStreamValidation.invoke(job, outputs)
                    } else if (job.request.mode == MediaMode.VIDEO) {
                        requireVideoStreams(job, outputs)
                    } else {
                        requireAudioStreams(job, outputs)
                    }
                }.exceptionOrNull()
                if (validationError != null) {
                    return validationError
                }
                runCatching {
                    val freshJob = current(job.id) ?: job
                    publishAndCommitOutputs(
                        job = freshJob,
                        outputs = outputs,
                        backend = "MULTI_CONN_HTTP",
                        totalTransferredBytes = result.totalBytes,
                    )
                }.exceptionOrNull()
            }
            is MultiConnectionResult.Paused -> null
            is MultiConnectionResult.Cancelled -> null
            is MultiConnectionResult.LinkExpired -> LinkExpiredException(result.statusCode, result.reason)
            is MultiConnectionResult.FallbackToYtDlp -> {
                currentStageSetter(fallbackStageLabel)
                if (isStoppedOrStale(job.id, transferEpoch)) return null
                runCatching {
                    val refreshed = current(job.id) ?: job
                    downloadOnce(refreshed, transferEpoch)
                }.exceptionOrNull()
            }
            is MultiConnectionResult.Failed -> result.error
        }
    }

    private suspend fun downloadOnce(
        job: DownloadJob,
        transferEpoch: Long? = null,
        allowInfoJsonLoad: Boolean = true,
        stagingDirectoryOverride: File? = null,
    ) {
        if (isStoppedOrStale(job.id, transferEpoch)) return
        val directory = stagingDirectoryOverride ?: stagingDirectory(job.id)
        val resumeExisting = job.detail.contains("resuming", ignoreCase = true) ||
            (job.downloadedBytes ?: 0L) > 0L ||
            job.progress > 0f
        val infoJsonFile = if (allowInfoJsonLoad && YtDlpInfoJsonPolicy.hasUsableInfoJson(job, directory)) {
            YtDlpInfoJsonPolicy.infoJsonFile(directory)
        } else {
            null
        }
        val writeInfoJson = infoJsonFile == null &&
            job.request.resolvedMediaUrl == null &&
            !job.request.isPlaylist &&
            job.request.commandTemplateId.isNullOrBlank()
        update(
            job.id,
            state = JobState.DOWNLOADING,
            detail = if (resumeExisting) "Resuming…" else "Downloading",
            error = "",
            // A runtime switch is refused while jobs are active, so this snapshot is the
            // runtime this job's process actually runs on for its whole lifetime.
            runtimeName = ytDlpRuntimeManager.activeDescription(),
            runtimeVersion = normalizedVersion(ytDlpRuntimeManager.activeVersion()),
            resetSize = !resumeExisting,
            persist = true,
            expectedAttempt = job.attempt,
            expectedTransferEpoch = transferEpoch,
        )
        var lastUiUpdate = 0L
        val outputLines = mutableListOf<String>()
        var transferStarted = false
        // Separate video/audio streams report their own totals; the merged job total is the sum.
        val sizeTracker = DownloadSizeTracker()
        val resolutionTracker = ActualResolutionTracker()
        var pendingStreamMetadata = java.util.ArrayDeque<StreamMetadata>()
        var activeStreamKind: ActiveStream? = null

        var overriddenOutputs: List<File>? = null
        val response = try {
            val customExecutor = customDownloadExecutor
            if (customExecutor != null) {
                overriddenOutputs = customExecutor.invoke(job, directory)
                null
            } else {
                val targetUrlForExecution = job.request.resolvedMediaUrl ?: job.request.url
                val allowedHostsSnapshot = approvedPrivateHosts.toSet()
                NetworkTargetPolicy.validateAndResolve(
                    rawUrl = targetUrlForExecution,
                    allowLoopback = allowLoopbackNetworkForTest,
                    allowedPrivateHosts = allowedHostsSnapshot,
                )
                val cookieJarRoot = PathGuards.requireInside(
                    context.noBackupFilesDir,
                    File(context.noBackupFilesDir, "vrka-cookie-jars"),
                    createDirectory = true,
                )
                val scopedCookies = HeaderValidation.resolveScopedCookies(job.request, targetUrlForExecution)
                val includeSubtitles = job.request.resolvedMediaUrl == null
                ScopedCookieJar.withScopedCookieJar(cookieJarRoot, targetUrlForExecution, scopedCookies) { jarFile ->
                    LoopbackEgressProxy(
                        allowLoopbackForTest = allowLoopbackNetworkForTest,
                        allowedPrivateHosts = allowedHostsSnapshot,
                    ).use { egressProxy ->
                        YoutubeDL.getInstance().execute(
                            DownloadRequestFactory.download(
                                job = job,
                                stagingDirectory = directory,
                                includeSubtitles = includeSubtitles,
                                useLoadInfoJsonFile = infoJsonFile,
                                writeInfoJson = writeInfoJson,
                                cookieJarFile = jarFile,
                                cookieJarRoot = cookieJarRoot,
                                egressProxyUrl = egressProxy.proxyUrl,
                            ),
                            job.id,
                        ) { progress, eta, line ->
                if (isStoppedOrStale(job.id, transferEpoch)) return@execute
                outputLines.add(line)
                if (outputLines.size > 200) {
                    outputLines.removeAt(0)
                }

                val isCommandLineEcho = line.startsWith("[debug]", ignoreCase = true) ||
                    line.contains("--print", ignoreCase = true) ||
                    line.contains("%(title)s", ignoreCase = true)

                if (!isCommandLineEcho && (TRANSFER_STARTED_MARKERS.any { line.contains(it, ignoreCase = true) } || progress > 0f)) {
                    transferStarted = true
                }

                if (!isCommandLineEcho) {
                    PlaylistProgressParser.parse(line)?.let { (index, total) ->
                        // A playlist item is a new transfer scope. The previous item's
                        // percentage and stage must not leak into this item.
                        sizeTracker.reset()
                        pendingStreamMetadata.clear()
                        activeStreamKind = null
                        update(
                            job.id,
                            detail = "Downloading",
                            progress = 0f,
                            resetSize = true,
                            resetTransferScope = true,
                            playlistItemIndex = index,
                            playlistItemCount = total,
                            expectedAttempt = job.attempt,
                            expectedTransferEpoch = transferEpoch,
                        )
                    }
                    StreamMarker.parse(line)?.let { metadata ->
                        pendingStreamMetadata.addLast(metadata)
                    }
                    if (line.contains("[download] Destination:", ignoreCase = true)) {
                        sizeTracker.beginStream()
                        val destination = line.substringAfter("Destination:", "").trim()
                        val kind = StreamClassification.classify(
                            pendingStreamMetadata.pollFirst(),
                            destination,
                        )
                        activeStreamKind = kind
                        update(
                            job.id,
                            activeStream = kind,
                            expectedAttempt = job.attempt,
                        )
                    }
                }

                if (!isCommandLineEcho && line.contains("__VRKA_TITLE__", ignoreCase = true)) {
                    val parsedTitle = line.substringAfter("__VRKA_TITLE__").substringAfter("__vrka_title__").trim()
                    val currentJob = current(job.id) ?: job
                    if (FallbackOutputNaming.shouldAcceptExtractorTitle(currentJob, parsedTitle)) {
                        update(job.id, title = parsedTitle, expectedAttempt = job.attempt, expectedTransferEpoch = transferEpoch)
                    }
                }

                if (!isCommandLineEcho && job.request.mode == MediaMode.VIDEO) {
                    ActualResolutionTracker.parseMarker(line)?.let { height ->
                        resolutionTracker.record(height)
                        resolutionTracker.summary(job.request.isPlaylist)?.let { summary ->
                            update(job.id, actualResolution = summary, expectedAttempt = job.attempt)
                        }
                    }
                }

                val now = System.currentTimeMillis()
                if (now - lastUiUpdate >= 250 || progress >= 100f) {
                    lastUiUpdate = now
                    val sizeUpdate = if (isCommandLineEcho) {
                        null
                    } else {
                        DownloadSizeParser.parseProgressLine(line)?.let(sizeTracker::update)
                    }
                    val parsedSpeed = normalizeDownloadSpeedText(
                        speedPattern.find(line)?.groupValues?.getOrNull(1).orEmpty(),
                    )
                    val parsedEta = eta.takeIf { it >= 0 }
                    val isPostProcessing = !isCommandLineEcho && (
                        line.contains("[Merger]", true) ||
                            line.contains("[Fixup", true) ||
                            line.contains("[ExtractAudio]", true) ||
                            line.contains("[Metadata]", true) ||
                            line.contains("[EmbedThumbnail]", true) ||
                            line.contains("[EmbedSubtitle]", true) ||
                            line.contains("[VideoConvertor]", true)
                        )
                    val detail = when {
                        isPostProcessing -> "Processing"
                        resumeExisting && !transferStarted && parsedSpeed.isBlank() && parsedEta == null -> "Resuming…"
                        else -> "Downloading"
                    }
                    if (isPostProcessing) {
                        activeStreamKind = null
                        pendingStreamMetadata.clear()
                    }
                    val effectiveProgress = when {
                        isPostProcessing -> 0f
                        resumeExisting &&
                            !transferStarted &&
                            progress <= 0f &&
                            job.progress > 0f -> job.progress
                        else -> progress.coerceIn(0f, 100f)
                    }
                    update(
                        job.id,
                        state = if (isPostProcessing) {
                            JobState.POSTPROCESSING
                        } else {
                            JobState.DOWNLOADING
                        },
                        progress = effectiveProgress,
                        downloadedBytes = if (isPostProcessing) null else sizeUpdate?.currentDownloadedBytes,
                        reportedTotalBytes = if (isPostProcessing) null else sizeUpdate?.currentTotalBytes,
                        reportedTotalIsExact = if (isPostProcessing) null else sizeUpdate?.currentIsExact,
                        activeStream = if (isPostProcessing) {
                            null
                        } else {
                            activeStreamKind ?: ActiveStream.MEDIA
                        },
                        resetSize = isPostProcessing,
                        resetTransferScope = isPostProcessing,
                        speed = if (isPostProcessing) "" else parsedSpeed,
                        etaSeconds = if (isPostProcessing) null else parsedEta,
                        detail = detail,
                        expectedAttempt = job.attempt,
                        expectedTransferEpoch = transferEpoch,
                    )
                }
            }
                    }
                }
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            if (isStoppedOrStale(job.id, transferEpoch)) return
            val tail = outputLines.takeLast(50)
            val combined = (tail + listOfNotNull(e.message)).joinToString("\n")
            if (TRANSFER_STARTED_MARKERS.any { combined.contains(it, ignoreCase = true) }) {
                transferStarted = true
            }
            throw DownloadExecutionException(
                message = e.message ?: "yt-dlp execution failed",
                exitCode = -1,
                outputTail = tail,
                transferStarted = transferStarted,
            )
        }

        if (isStoppedOrStale(job.id, transferEpoch)) return
        if (response != null && response.exitCode != 0) {
            val errText = response.err.ifBlank { "yt-dlp exited with code " + response.exitCode }
            val tail = (outputLines + response.out.lines()).filter { it.isNotBlank() }.takeLast(50)
            val combined = (tail + errText).joinToString("\n")
            if (TRANSFER_STARTED_MARKERS.any { combined.contains(it, ignoreCase = true) }) {
                transferStarted = true
            }
            throw DownloadExecutionException(
                message = errText,
                exitCode = response.exitCode,
                outputTail = tail,
                transferStarted = transferStarted,
            )
        }
        update(
            job.id,
            state = JobState.POSTPROCESSING,
            progress = 0f,
            speed = "",
            etaSeconds = null,
            detail = "Processing",
            resetSize = true,
            resetTransferScope = true,
            persist = false,
        )
        var outputs = resolveVerifiedStagingOutputs(
            stagingDirectory = directory,
            stdout = response?.out.orEmpty(),
            customCommandMode = job.request.commandTemplateId != null,
            overriddenOutputs = overriddenOutputs,
        )
        markPublishStarted(job.id)
        val probeCache = MediaProbeCache()

        if (job.request.mode == MediaMode.VIDEO && job.request.h264CompatibilityMode) {
            outputs = transcodeVideosToH264(job, outputs, directory, probeCache)
        }
        var jobSubStatus = com.mvrk.vrka.subtitle.SubtitleStatus.NONE
        var jobSubNote = ""

        if (job.request.downloadSubtitles && outputs.isNotEmpty()) {
            val primaryVideo = outputs.firstOrNull { it.extension in listOf("mp4", "mkv", "webm", "mov") }
            if (primaryVideo != null && job.request.mode == MediaMode.VIDEO && job.request.embedSubtitles &&
                verifySubtitlePresence(job.id, primaryVideo, probeCache)
            ) {
                jobSubStatus = com.mvrk.vrka.subtitle.SubtitleStatus.EMBEDDED_VERIFIED
                jobSubNote = "subtitles embedded"
            } else if (outputs.any { it.extension in listOf("srt", "vtt", "ass", "ssa") }) {
                jobSubStatus = com.mvrk.vrka.subtitle.SubtitleStatus.SAVED_SEPARATELY
                jobSubNote = "subtitles saved"
            } else {
                jobSubStatus = com.mvrk.vrka.subtitle.SubtitleStatus.UNAVAILABLE
                jobSubNote = "subtitles unavailable"
            }
        }

        update(
            job.id,
            state = JobState.POSTPROCESSING,
            detail = "Validating output",
            persist = false,
            expectedAttempt = job.attempt,
        )
        val customStreamValidation = streamValidationOverride
        if (customStreamValidation != null) {
            customStreamValidation.invoke(job, outputs)
        } else if (job.request.mode == MediaMode.VIDEO) {
            requireVideoStreams(job, outputs, resolutionTracker, probeCache)
        } else {
            requireAudioStreams(job, outputs, probeCache)
        }
        // Final on-disk size is the most accurate number for the queue; per-stream progress
        // totals only describe the last video/audio download.
        val finalBytes = DownloadAccounting.mediaOutputBytes(outputs)
        if (finalBytes != null) {
            // The transfer byte counters described the last stream; the post-processing
            // total describes every media output that will be published.
            update(
                job.id,
                reportedTotalBytes = finalBytes,
                reportedTotalIsExact = true,
                activeStream = null,
                resetTransferScope = true,
                expectedAttempt = job.attempt,
            )
        }
        val isOpus = job.request.mode == MediaMode.AUDIO && job.request.audioFormat == AudioFormat.OPUS
        val transcoded = isOpus && outputLines.any { it.contains("libopus", ignoreCase = true) || it.contains("Converting audio", ignoreCase = true) }
        publishAndCommitOutputs(
            job = job,
            outputs = outputs,
            backend = "YTDLP",
            jobSubStatus = jobSubStatus,
            jobSubNote = jobSubNote,
            isOpus = isOpus,
            transcoded = transcoded,
            totalTransferredBytes = finalBytes,
        )
    }

    private suspend fun downloadViaMediaEngine(
        job: DownloadJob,
        bundle: HandoffBundle,
        directory: File,
    ) {
        if (isCancelled(job.id)) return
        PathGuards.requireInside(stagingRoot, directory, createDirectory = true)

        val headers = buildMap {
            putAll(job.request.customHeaders)
            if (job.request.referer.isNotBlank()) put("Referer", job.request.referer)
            if (job.request.origin.isNotBlank()) put("Origin", job.request.origin)
            if (bundle.referer.isNotBlank()) put("Referer", bundle.referer)
            if (bundle.origin.isNotBlank()) put("Origin", bundle.origin)
            if (bundle.userAgent.isNotBlank()) put("User-Agent", bundle.userAgent)
            putAll(bundle.headers)
        }

        val mediaKind = when {
            bundle.mediaKind == CandidateKind.HLS || MediaAssembly.isHlsPlaylist(bundle.mediaUrl) -> EngineMediaKind.HLS
            bundle.mediaKind == CandidateKind.DASH || MediaAssembly.isDashManifest(bundle.mediaUrl) -> EngineMediaKind.DASH
            bundle.mediaKind == CandidateKind.DIRECT -> if (job.request.mode == MediaMode.AUDIO) EngineMediaKind.PROGRESSIVE_AUDIO else EngineMediaKind.PROGRESSIVE_VIDEO
            else -> EngineMediaKind.UNKNOWN
        }

        val ext = if (job.request.mode == MediaMode.AUDIO) job.request.audioFormat.codec else "mp4"
        val stagingFile = File(directory, "media.$ext")

        val handoffContext = MediaHandoffContext(
            url = bundle.mediaUrl,
            mediaKind = mediaKind,
            headers = headers,
            title = job.title.ifBlank { "media" },
            stagingOutputFile = stagingFile,
            durationSeconds = if (bundle.expectedDurationSeconds > 0.0) bundle.expectedDurationSeconds else null,
            expectedHeight = job.request.quality.height,
            originalPageUrl = job.request.url,
        )

        val router = MediaEngineRouter(context, GeckoRuntimeManager.getInstance(context).runtime)
        val token = SimpleEngineCancellationToken()
        activeEngineTokens[job.id] = token

        try {
            update(
                job.id,
                state = JobState.DOWNLOADING,
                detail = "Downloading media stream",
                error = "",
                resetSize = true,
                persist = true,
            )

            val result = router.executeDownload(
                handoffContext = handoffContext,
                onProgress = { progress ->
                    when (progress) {
                        is EngineDownloadProgress.Initializing -> {
                            update(job.id, detail = progress.message)
                        }
                        is EngineDownloadProgress.Downloading -> {
                            update(
                                job.id,
                                progress = progress.percentage,
                                speed = progress.speedBytesPerSec?.let { UnifiedProgressSnapshot.formatSpeed(it, LocaleHelper.activeLocale(context)) }.orEmpty(),
                                etaSeconds = progress.etaSeconds,
                                downloadedBytes = progress.bytesRead,
                                reportedTotalBytes = progress.totalBytes?.takeIf { it > 0L },
                                // Engines derive totals from Content-Length when available and
                                // from duration/bitrate otherwise; treat them as approximate.
                                reportedTotalIsExact = false,
                                detail = progress.detail.ifBlank { "Downloading stream" },
                            )
                        }
                        is EngineDownloadProgress.Finalizing -> {
                            update(job.id, progress = 100f, detail = progress.message)
                        }
                    }
                },
                cancellationToken = token,
            )

            if (isCancelled(job.id)) return

            when (result) {
                is EngineExecutionResult.Success -> {
                    val outputs = listOf(result.outputFile)
                    val probeCache = MediaProbeCache()
                    if (job.request.mode == MediaMode.VIDEO) {
                        requireVideoStreams(job, outputs, probeCache = probeCache)
                    } else {
                        requireAudioStreams(job, outputs, probeCache = probeCache)
                    }
                    publishAndCommitOutputs(
                        job = job,
                        outputs = outputs,
                        backend = "MEDIA_ENGINE",
                        totalTransferredBytes = result.totalBytes.takeIf { it > 0L },
                    )
                }
                is EngineExecutionResult.Failed -> {
                    throw result.error
                }
                is EngineExecutionResult.Cancelled -> {
                    throw CancellationException("Download cancelled")
                }
            }
        } finally {
            activeEngineTokens.remove(job.id)
        }
    }

    private suspend fun publishAndCommitOutputs(
        job: DownloadJob,
        outputs: List<File>,
        backend: String,
        jobSubStatus: com.mvrk.vrka.subtitle.SubtitleStatus = com.mvrk.vrka.subtitle.SubtitleStatus.NONE,
        jobSubNote: String = "",
        isOpus: Boolean = false,
        transcoded: Boolean = false,
        totalTransferredBytes: Long? = null,
    ) {
        if (isCancelled(job.id)) throw CancellationException("Download cancelled")
        val freshJob = current(job.id) ?: job
        // Subtitle isolation and ordering: primary media files first, sidecars (.srt, .vtt, .ass, .ssa) after
        val sortedOutputs = DownloadAccounting.sortOutputsPrimaryFirst(outputs)
        val totalPublishBytes = sortedOutputs.sumOf { it.length().coerceAtLeast(0L) }
        update(
            freshJob.id,
            state = JobState.POSTPROCESSING,
            progress = 0f,
            speed = "",
            etaSeconds = null,
            downloadedBytes = 0L,
            reportedTotalBytes = totalPublishBytes.takeIf { it > 0L },
            reportedTotalIsExact = totalPublishBytes > 0L,
            detail = "Saving to Downloads",
            persist = false,
            expectedAttempt = freshJob.attempt,
        )
        markPublishStarted(freshJob.id)
        logStageTrace(
            jobId = freshJob.id,
            attempt = freshJob.attempt,
            backend = backend,
            stage = "publication-started",
            stagingExists = outputs.all(File::exists),
            stagingBytes = outputs.sumOf { it.length() },
            phase = "STARTING",
        )

        val planned = sortedOutputs.mapIndexed { index, file ->
            val finalName = preferredOutputName(freshJob, file, index, sortedOutputs.size)
            logStageTrace(
                jobId = freshJob.id,
                attempt = freshJob.attempt,
                backend = backend,
                stage = "plan-output",
                stagingPath = file.absolutePath,
                stagingExists = file.exists(),
                stagingBytes = file.length(),
                providerDisplayName = finalName,
            )
            file to finalName
        }

        val published = mutableListOf<String>()
        val publishedTransactions = mutableListOf<String>()
        val publishedMedia = mutableListOf<PublishedOutput>()
        var publishedBatchId = ""
        val publishedOutputs = publisher.publishAll(
            files = planned,
            destinationTreeUri = freshJob.request.destinationTreeUri,
            jobId = freshJob.id,
            attemptNumber = freshJob.attempt,
            shouldContinue = { !isCancelled(freshJob.id) },
            onProgress = { copiedBytes, reportedTotal ->
                val effectiveTotal = reportedTotal.takeIf { it > 0L } ?: totalPublishBytes
                val pct = if (effectiveTotal > 0L) {
                    (copiedBytes.toDouble() * 100.0 / effectiveTotal.toDouble()).toFloat().coerceIn(0f, 100f)
                } else {
                    0f
                }
                update(
                    freshJob.id,
                    state = JobState.POSTPROCESSING,
                    progress = pct,
                    speed = "",
                    etaSeconds = null,
                    downloadedBytes = copiedBytes,
                    reportedTotalBytes = effectiveTotal.takeIf { it > 0L },
                    reportedTotalIsExact = effectiveTotal > 0L,
                    detail = "Saving to Downloads",
                    persist = false,
                    expectedAttempt = freshJob.attempt,
                )
            },
            onPublished = { index, total ->
                update(
                    freshJob.id,
                    detail = if (total == 1) {
                        "Saving to Downloads"
                    } else {
                        "Saving to Downloads (${index + 1}/$total)"
                    },
                    expectedAttempt = freshJob.attempt,
                )
            },
        )

        publishedOutputs.forEachIndexed { index, output ->
            published += output.uri.toString()
            publishedTransactions += output.transactionId
            if (publishedBatchId.isBlank()) publishedBatchId = output.batchId
            if (DownloadAccounting.isMediaExtension(output.extension)) {
                publishedMedia += output
            }
            logStageTrace(
                jobId = freshJob.id,
                attempt = freshJob.attempt,
                backend = backend,
                stage = "output-published",
                providerUri = output.uri.toString(),
                providerDisplayName = planned.getOrNull(index)?.second,
                providerBytes = output.bytes,
                phase = "PUBLISHED",
                txId = output.transactionId,
            )
        }

        val doneDetail = if (isOpus) {
            val base = if (transcoded) "Saved (transcoded to Opus)" else "Saved (native Opus stream copy)"
            if (jobSubNote.isNotBlank()) "$base • $jobSubNote" else base
        } else if (published.size == 1) {
            if (jobSubNote.isNotBlank()) "Saved to Downloads/VRKA ($jobSubNote)" else "Saved to Downloads/VRKA"
        } else {
            if (jobSubNote.isNotBlank()) "Saved ${published.size} files ($jobSubNote)" else "Saved ${published.size} files"
        }

        // The published media documents are authoritative for the finished size. Subtitle
        // sidecars are deliberately excluded so a playlist/video size never includes them.
        val finalBytes = totalTransferredBytes ?: DownloadAccounting.mediaOutputBytes(sortedOutputs)
        val publishedBytes = publishedMedia
            .map { it.bytes }
            .takeIf { it.isNotEmpty() && it.all { bytes -> bytes > 0L } }
            ?.sum()
            ?: finalBytes

        logStageTrace(
            jobId = freshJob.id,
            attempt = freshJob.attempt,
            backend = backend,
            stage = "publication-complete",
            providerBytes = publishedBytes,
            phase = "FINALIZED",
        )

        val committed = commitTerminalPublishedJob(
            jobId = freshJob.id,
            detail = doneDetail,
            downloadedBytes = finalBytes,
            reportedTotalBytes = finalBytes,
            reportedTotalIsExact = finalBytes != null,
            actualFinalFileBytes = publishedBytes,
            outputUris = published,
            transactionIds = publishedTransactions.toSet(),
            subtitleStatus = jobSubStatus,
            attemptNumber = freshJob.attempt,
            batchId = publishedBatchId,
        )
        if (!committed) {
            Log.w("VRKA", "Terminal persistence failed for ${freshJob.id}; journal and staging retained for recovery.")
            logStageTrace(
                jobId = freshJob.id,
                attempt = freshJob.attempt,
                backend = backend,
                stage = "commit-terminal-failed",
                phase = "RETAINED_RECOVERY",
            )
        } else {
            logStageTrace(
                jobId = freshJob.id,
                attempt = freshJob.attempt,
                backend = backend,
                stage = "commit-terminal-success",
                phase = "DONE",
            )
        }
    }

    private fun logStageTrace(
        jobId: String,
        attempt: Int,
        backend: String,
        stage: String,
        stagingPath: String? = null,
        stagingExists: Boolean? = null,
        stagingBytes: Long? = null,
        providerUri: String? = null,
        providerDisplayName: String? = null,
        providerBytes: Long? = null,
        phase: String? = null,
        txId: String? = null,
        deleteReason: String? = null,
    ) {
        Log.d(
            "VRKA_TRACE",
            "jobId=$jobId attempt=$attempt backend=$backend stage=$stage " +
                "stagingPath=$stagingPath stagingExists=$stagingExists stagingBytes=$stagingBytes " +
                "providerUri=$providerUri providerDisplayName=$providerDisplayName providerBytes=$providerBytes " +
                "phase=$phase txId=$txId deleteReason=$deleteReason",
        )
    }

    internal fun resolveVerifiedStagingOutputs(
        stagingDirectory: File,
        stdout: String,
        customCommandMode: Boolean,
        overriddenOutputs: List<File>? = null,
    ): List<File> {
        var outputs = when {
            overriddenOutputs != null -> {
                for (file in overriddenOutputs) {
                    if (!isInsideDirectory(stagingDirectory, file)) {
                        throw SecurityException("Output path escapes staging directory: ${file.name}")
                    }
                }
                overriddenOutputs.filter { it.isFile && isInsideDirectory(stagingDirectory, it) }
            }
            customCommandMode -> {
                stagingDirectory.walkTopDown()
                    .filter { it.isFile && it.extension.lowercase() in PUBLISHABLE_EXTENSIONS && isInsideDirectory(stagingDirectory, it) }
                    .sortedBy(File::lastModified)
                    .toList()
            }
            else -> {
                val reportedFiles = DownloadRequestFactory.outputPaths(stdout).map(::File)
                for (file in reportedFiles) {
                    if (!isInsideDirectory(stagingDirectory, file)) {
                        throw SecurityException("yt-dlp reported output path outside staging directory: ${file.name}")
                    }
                }
                reportedFiles.filter { it.isFile && isInsideDirectory(stagingDirectory, it) }
            }
        }
        if (outputs.isEmpty()) {
            outputs = stagingDirectory.walkTopDown()
                .filter {
                    it.isFile && !it.name.endsWith(".part") &&
                        it.extension.lowercase() in PUBLISHABLE_EXTENSIONS && isInsideDirectory(stagingDirectory, it)
                }
                .sortedBy(File::lastModified)
                .toList()
        }
        check(outputs.isNotEmpty()) { "yt-dlp completed but produced no output file." }
        return outputs
    }

    private fun isInsideDirectory(directory: File, file: File): Boolean =
        PathGuards.isInsideDirectory(directory, file)

    private suspend fun transcodeVideosToH264(
        job: DownloadJob,
        outputs: List<File>,
        directory: File,
        probeCache: MediaProbeCache? = null,
    ): List<File> {
        val videoFiles = outputs.filter { it.extension.lowercase() in setOf("mp4", "mkv", "webm", "mov", "m4v", "ts") }
        if (videoFiles.isEmpty()) return outputs
        val codecs = videoFiles.associateWith { input ->
            if (isCancelled(job.id)) throw CancellationException("H.264 conversion cancelled")
            try {
                MediaAssembly.videoCodecName(input, context, probeCache) { process -> activeMediaProcesses[job.id] = process }
            } finally {
                activeMediaProcesses.remove(job.id)
            }
        }
        val unsupportedCodec = codecs.values.any { codec -> codec == null }
        check(!unsupportedCodec) { "Could not verify the downloaded video codec; H.264 conversion was not started." }
        val needsEncoding = codecs.values.any { codec -> !MediaAssembly.isH264Codec(codec.orEmpty()) }
        if (!needsEncoding) return outputs

        val encoderAvailable = MediaAssembly.hasH264Encoder(context) { process ->
            activeMediaProcesses[job.id] = process
        }
        activeMediaProcesses.remove(job.id)
        if (isCancelled(job.id)) throw CancellationException("H.264 conversion cancelled")
        check(encoderAvailable) {
            "The installed FFmpeg build does not provide the libx264 encoder required for H.264 Compatibility Mode."
        }

        val replacements = mutableMapOf<File, File>()
        for ((index, input) in videoFiles.withIndex()) {
            if (isCancelled(job.id)) throw CancellationException("H.264 conversion cancelled")
            val codec = codecs[input].orEmpty()
            if (MediaAssembly.isH264Codec(codec)) continue

            update(
                job.id,
                state = JobState.POSTPROCESSING,
                detail = "Converting ${codec.uppercase()} video to H.264 (CPU, battery, and storage use)",
                progress = 0f,
                speed = "",
                etaSeconds = null,
                persist = true,
            )
            val output = File(directory, ".vrka_h264_${UUID.randomUUID()}.mkv")
            val command = MediaAssembly.buildH264CompatibilityCommand(context, input, output)
            val durationUs = MediaAssembly.durationMilliseconds(input, context, probeCache)?.times(1_000L)
            val completed = MediaAssembly.executeFfmpeg(
                command,
                context,
                onProcessStarted = { process -> activeMediaProcesses[job.id] = process },
                onOutputLine = { line ->
                    if (line.startsWith("out_time_ms=")) {
                        val outTimeUs = line.substringAfter('=').toLongOrNull()
                        if (outTimeUs != null && durationUs != null && durationUs > 0L) {
                            val progress = (outTimeUs.toDouble() * 100.0 / durationUs).toFloat().coerceIn(0f, 99f)
                            update(job.id, progress = progress, detail = "Converting to H.264 (${progress.toInt()}%)")
                        }
                    } else if (line == "progress=end") {
                        update(job.id, progress = 99f, detail = "Validating H.264 output")
                    }
                },
            )
            activeMediaProcesses.remove(job.id)
            if (isCancelled(job.id)) {
                output.delete()
                throw CancellationException("H.264 conversion cancelled")
            }
            check(completed && output.isFile && output.length() > 0L) { "FFmpeg could not convert the video to H.264." }
            check(MediaAssembly.isH264Codec(MediaAssembly.videoCodecName(output, context, probeCache).orEmpty())) {
                "FFmpeg output validation failed: the converted file is not H.264."
            }
            replacements[input] = output
        }
        return outputs.map { replacements[it] ?: it }
    }



    private fun requireAudioStreams(
        job: DownloadJob,
        outputs: List<File>,
        probeCache: MediaProbeCache? = null,
    ) {
        val expectedBitrate = if (job.request.audioFormat == AudioFormat.MP3) job.request.mp3Bitrate else null
        val audioFiles = outputs.filter { it.extension.lowercase() in AUDIO_EXTENSIONS }
        check(audioFiles.isNotEmpty()) { "Audio mode produced no audio file; refusing to publish custom-command output." }
        audioFiles.forEach { file ->
            try {
                AudioValidator.validateAudioOutput(file, job.request.audioFormat, expectedBitrate, context, probeCache) { process ->
                    activeMediaProcesses[job.id] = process
                }
            } finally {
                activeMediaProcesses.remove(job.id)
            }
        }
    }

    private fun verifySubtitlePresence(
        jobId: String,
        file: File,
        probeCache: MediaProbeCache? = null,
    ): Boolean = try {
        MediaAssembly.verifySubtitlePresence(file, context, probeCache) { process ->
            activeMediaProcesses[jobId] = process
        }
    } finally {
        activeMediaProcesses.remove(jobId)
    }

    private fun requireVideoStreams(
        job: DownloadJob,
        outputs: List<File>,
        resolutionTracker: ActualResolutionTracker = ActualResolutionTracker(),
        probeCache: MediaProbeCache? = null,
    ) {
        if (job.request.mode != MediaMode.VIDEO) return
        val videoFiles = outputs.filter { it.extension.lowercase() in VIDEO_EXTENSIONS }
        check(videoFiles.isNotEmpty()) { "Video mode produced no video file; refusing to publish custom-command output." }
        videoFiles.forEach { file ->
            val probed = try {
                probeCache?.probe(file, context) { process -> activeMediaProcesses[job.id] = process }
            } finally {
                activeMediaProcesses.remove(job.id)
            }
            val media = if (probed != null) {
                Triple(probed.hasRealVideoStream, probed.videoWidth, probed.videoHeight)
            } else {
                runCatching {
                    val retriever = MediaMetadataRetriever()
                    try {
                        retriever.setDataSource(file.absolutePath)
                        val width = retriever
                            .extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
                            ?.toIntOrNull()
                        val height = retriever
                            .extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
                            ?.toIntOrNull()
                        Triple(
                            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO) == "yes" ||
                                width?.let { it > 0 } == true,
                            width,
                            height,
                        )
                    } finally {
                        retriever.release()
                    }
                }.getOrDefault(Triple(false, null, null))
            }
            check(media.first) {
                "Video mode produced no video stream; refusing to publish an audio-only file."
            }
            if (media.third != null && media.third!! > 0) {
                resolutionTracker.record(media.third)
            }
            job.request.quality.height?.let { cap ->
                check(media.third == null || media.third!! <= cap) {
                    "Downloaded video exceeds the requested ${cap}p quality cap."
                }
            }
        }
        resolutionTracker.summary(job.request.isPlaylist)?.let { summary ->
            update(job.id, actualResolution = summary)
        }
    }

    private fun preferredOutputName(job: DownloadJob, file: File, index: Int, total: Int): String =
        FallbackOutputNaming.resolveOutputName(job = job, stagingFile = file, index = index, total = total)

    private fun ensureInitialized() {
        if (initialized.get()) return
        synchronized(initialized) {
            if (initialized.get()) return
            _runtime.value = RuntimeStatus(busy = true, message = "Preparing yt-dlp and FFmpeg")
            val customInit = runtimeInitOverride
            if (customInit != null) {
                customInit.invoke()
                initialized.set(true)
                refreshRuntimeStatus()
                return
            }
            InstalledComponentVersionReader.refreshBundledYtDlpIfNewer(context)
            YoutubeDL.getInstance().init(context)
            FFmpeg.getInstance().init(context)
            DownloadRequestFactory.initNativeLibraryDir(context.applicationInfo.nativeLibraryDir)
            DownloadRequestFactory.initCacheDir(
                CacheDirectoryPolicy.resolvePersistentYtDlpCacheDir(context).absolutePath,
            )
            MediaAssembly.fixUsrLibSymlinks(File(context.noBackupFilesDir, "youtubedl-android/packages/ffmpeg/usr/lib"))
            MediaAssembly.fixUsrLibSymlinks(File(context.noBackupFilesDir, "youtubedl-android/packages/python/usr/lib"))
            initialized.set(true)
            ytDlpRuntimeManager.applyActiveRuntime().onFailure { error ->
                Log.w("VRKA", "Could not activate selected yt-dlp runtime; using stock: ${safeError(error)}")
            }
            refreshRuntimeStatus()
        }
    }

    private fun refreshRuntimeStatus() {
        val version = normalizedVersion(ytDlpRuntimeManager.activeVersion())
        val custom = ytDlpRuntimeManager.isCustomActive()
        _runtime.value = RuntimeStatus(
            initialized = initialized.get(),
            version = version,
            message = when {
                version.isBlank() -> ytDlpRuntimeManager.activeDescription() + " ready"
                custom -> ytDlpRuntimeManager.activeDescription() + " • yt-dlp " + version
                else -> "yt-dlp " + version + " ready"
            },
        )
    }

    /**
     * Writes the publish marker synchronously before any output leaves staging. If the
     * process dies afterwards, restart recovery fails closed instead of publishing a copy.
     */
    private fun markPublishStarted(jobId: String) {
        mutate(persist = false) { jobs ->
            jobs.map { job ->
                if (job.id == jobId) job.copy(publishStarted = true) else job
            }
        }
        check(persistJobsNow(setOf(jobId))) {
            "Could not persist the publish marker; refusing to publish to prevent duplicate files."
        }
    }

    private fun stagingDirectory(jobId: String): File {
        val safeId = PathGuards.requireUuid(jobId, "jobId")
        return PathGuards.requireInside(stagingRoot, File(stagingRoot, safeId), createDirectory = true)
    }

    private suspend fun cleanupStaging(jobId: String, reason: String = "general_cleanup"): Boolean = withContext(Dispatchers.IO) {
        if (!PathGuards.isSafeSingleSegmentId(jobId)) return@withContext true
        val child = File(stagingRoot, jobId)
        if (!PathGuards.isInsideDirectory(stagingRoot, child)) return@withContext true
        if (child.canonicalFile.parentFile != stagingRoot.canonicalFile) return@withContext true
        val job = current(jobId)
        val backend = when {
            job?.request?.fromBrowserFallback == true -> "YTDLP_BROWSER_FALLBACK"
            job?.request?.resolvedMediaUrl != null -> "MEDIA_ENGINE"
            else -> "YTDLP"
        }
        val attempt = job?.attempt ?: 1
        val childExists = child.exists()
        val stagingSize = if (childExists) runCatching { child.walkTopDown().filter { it.isFile }.sumOf { it.length() } }.getOrDefault(0L) else 0L
        Log.i(
            "VRKA_TRACE",
            "CLEANUP_DELETE_CALLER jobId=$jobId attempt=$attempt backend=$backend " +
                "stage=cleanupStaging stagingPath=${child.absolutePath} stagingExists=$childExists " +
                "stagingBytes=$stagingSize deleteReason=$reason",
        )
        if (!child.exists()) {
            runCatching { stagingCleanupStore.clear(jobId) }
            return@withContext true
        }
        if (!stagingRoot.exists()) {
            runCatching { stagingCleanupStore.markPending(jobId) }
            return@withContext false
        }
        val deleted = runCatching { stagingDelete(child) }.getOrDefault(false)
        if (deleted && !child.exists()) {
            runCatching { stagingCleanupStore.clear(jobId) }
            return@withContext true
        }
        runCatching { stagingCleanupStore.markPending(jobId) }
        reportStoreIssue(
            stage = "Staging cleanup",
            summary = "Could not delete download staging data",
            detail = "Staging directory for job $jobId will be retried on the next startup.",
        )
        false
    }

    /**
     * Retries staging deletion only when no unresolved publication transaction still refers
     * to the job. Staging must never be removed while it can still serve recovery.
     */
    internal suspend fun retryPendingStagingCleanup() = withContext(Dispatchers.IO) {
        val pending = runCatching { stagingCleanupStore.pending() }.getOrDefault(emptyList())
        for (entry in pending) {
            if (isPaused(entry.jobId)) continue
            val job = _jobs.value.firstOrNull { it.id == entry.jobId }
            if (job != null && !job.state.isTerminal) continue
            if (journalAllowsStagingCleanup(entry.jobId)) {
                cleanupStaging(entry.jobId)
            }
        }
    }

    internal suspend fun retryPendingHistoryFileDeletions() = withContext(Dispatchers.IO) {
        val pending = runCatching { stagingCleanupStore.pendingHistoryDeletions() }.getOrDefault(emptyList())
        if (pending.isEmpty()) return@withContext
        val grouped = pending.groupBy { it.jobId.orEmpty() }
        for ((jobId, tasks) in grouped) {
            if (jobId.isBlank()) continue
            val inMemoryJob = resolveTerminalJobs(listOf(jobId)).firstOrNull()
            val persistedJob = inMemoryJob ?: runCatching {
                repository?.jobById(jobId)
            }.getOrNull()
            if (persistedJob == null) {
                if (repository != null &&
                    repository.cachedJobs().none { it.id == jobId } &&
                    _jobs.value.none { it.id == jobId }
                ) {
                    runCatching { stagingCleanupStore.clearHistoryDeletionsForJob(jobId) }
                }
                continue
            }
            if (!persistedJob.state.isTerminal) continue
            val result = deleteJobsInternal(listOf(persistedJob), deleteFiles = true)
            if (result.failedFilesCount > 0) {
                tasks.forEach { task ->
                    val uriText = task.resourceIdentity.substringAfter('|', "")
                    if (uriText.isNotBlank() && uriText !in persistedJob.outputUris) {
                        when (publisher.deleteWithOutcome(uriText)) {
                            DeleteOutcome.DELETED,
                            DeleteOutcome.ALREADY_ABSENT,
                            -> runCatching { stagingCleanupStore.clearHistoryDeletion(jobId, uriText) }
                            DeleteOutcome.FAILED -> runCatching {
                                stagingCleanupStore.markHistoryDeletionPending(jobId, uriText, "Pending history file deletion retry failed")
                            }
                        }
                    }
                }
            }
        }
    }

    /**
     * Explicit, ownership-scoped retry for one dead-letter cleanup task. Retry history is
     * preserved; only this task's dead-letter flag is reset before recovery runs again.
     */
    suspend fun retryDeadLetterCleanup(taskId: String): Boolean = withContext(Dispatchers.IO) {
        if (taskId.isBlank()) return@withContext false
        val reset = runCatching { stagingCleanupStore.resetDeadLetter(taskId) }.getOrDefault(false)
        if (!reset) return@withContext false
        reconcilePublicationJournalOnStartup()
        retryPendingStagingCleanup()
        refreshDeadLetterCleanupTasks()
        true
    }

    /**
     * Retries every pending or dead-letter cleanup task across staging and history deletions.
     */
    suspend fun retryAllPendingCleanup(): Boolean = withContext(Dispatchers.IO) {
        val currentDeadLetters = _deadLetterCleanupTasks.value
        for (task in currentDeadLetters) {
            runCatching { stagingCleanupStore.resetDeadLetter(task.taskId) }
        }
        reconcilePublicationJournalOnStartup()
        retryPendingStagingCleanup()
        retryPendingHistoryFileDeletions()
        refreshDeadLetterCleanupTasks()
        _deadLetterCleanupTasks.value.isEmpty()
    }

    /**
     * Executes the durable terminal completion protocol for published outputs. Room checks
     * the job, attempt, batch, ordered output set, and verification evidence in one transaction.
     * The same transaction marks those outputs reconciled and creates the staging cleanup task.
     * Only after the durable commit does this method post a notification and clean staging.
     *
     * Returns true only when the terminal state is durably present. A false result leaves the
     * journal, provider outputs, and staging intact for restart recovery.
     */
    internal suspend fun commitTerminalPublishedJob(
        jobId: String,
        detail: String,
        downloadedBytes: Long?,
        reportedTotalBytes: Long?,
        reportedTotalIsExact: Boolean,
        actualFinalFileBytes: Long?,
        outputUris: List<String>,
        transactionIds: Set<String> = emptySet(),
        subtitleStatus: com.mvrk.vrka.subtitle.SubtitleStatus? = null,
        attemptNumber: Int? = null,
        batchId: String = "",
    ): Boolean {
        val repo = repository ?: run {
            reportStoreIssue(
                stage = "Queue/history persistence",
                summary = "Room storage is required for terminal publication commit",
                detail = "Job $jobId was not marked DONE. Publication evidence and staging remain available for recovery.",
            )
            return false
        }
        val currentJob = current(jobId)
        if (currentJob == null) {
            Log.w("VRKA", "Job $jobId was not found for terminal commit.")
            return false
        }
        val attempt = attemptNumber ?: currentJob.attempt
        val cachedJob = repo.cachedJobs().firstOrNull { it.id == jobId }
        if (cachedJob == null || cachedJob.attempt != currentJob.attempt || !cachedJob.publishStarted) {
            persistJobsNow(setOf(jobId))
        }
        val committed = withContext(Dispatchers.IO + NonCancellable) {
            repo.commitTerminalPublishedJob(
                jobId = jobId,
                attemptNumber = attempt,
                batchId = batchId,
                outputUris = outputUris,
                detail = detail,
                downloadedBytes = downloadedBytes,
                reportedTotalBytes = reportedTotalBytes,
                reportedTotalIsExact = reportedTotalIsExact,
                actualFinalFileBytes = actualFinalFileBytes,
                subtitleStatus = subtitleStatus,
            )
        }
        if (!committed) {
            reportStoreIssue(
                stage = "Queue/history persistence",
                summary = "Atomic terminal publication commit failed",
                detail = "Job $jobId was not committed as DONE with its exact output set; journal and staging remain recoverable.",
            )
            repo.loadCache()
            mergeSinglePersistedJobIntoLive(jobId, repo.cachedJobs())
            return false
        }
        repo.loadCache()
        runCatching { diagnosticStore.clearUrlsForJob(jobId) }
        runCatching { resumeCredentialStore.delete(jobId) }
        cleanupStaging(jobId, reason = "terminal_commit_complete")
        mergeSinglePersistedJobIntoLive(jobId, repo.cachedJobs())
        runCatching { current(jobId)?.let { DownloadNotifications.notifyCompleted(context, it) } }
        return true
    }

    private fun current(jobId: String): DownloadJob? =
        _jobs.value.firstOrNull { it.id == jobId }

    private fun isCancelled(jobId: String): Boolean =
        jobId in cancelled || current(jobId)?.state == JobState.CANCELLED

    private fun isPaused(jobId: String): Boolean =
        jobId in pausedIds || current(jobId)?.state == JobState.PAUSED

    private fun isStaleEpoch(jobId: String, transferEpoch: Long?): Boolean =
        transferEpoch != null && activeTransferEpochs[jobId] != transferEpoch

    private fun isStoppedOrStale(jobId: String, transferEpoch: Long?): Boolean =
        isCancelled(jobId) || isPaused(jobId) || isStaleEpoch(jobId, transferEpoch)

    private fun replace(job: DownloadJob, persist: Boolean) {
        mutate(persist) { list -> list.map { if (it.id == job.id) job else it } }
    }

    private fun formatRuntimeLabel(job: DownloadJob?): String {
        if (job == null || job.runtimeName.isBlank()) return ""
        return if (job.runtimeVersion.isBlank()) {
            job.runtimeName
        } else {
            "${job.runtimeName} • yt-dlp ${job.runtimeVersion}"
        }
    }

    private fun update(
        jobId: String,
        state: JobState? = null,
        title: String? = null,
        detail: String? = null,
        progress: Float? = null,
        speed: String? = null,
        etaSeconds: Long? = null,
        downloadedBytes: Long? = null,
        reportedTotalBytes: Long? = null,
        reportedTotalIsExact: Boolean? = null,
        estimatedTotalBytes: Long? = null,
        estimatedSizeAccuracy: SizeEstimateKind? = null,
        activeStream: ActiveStream? = null,
        playlistItemIndex: Int? = null,
        playlistItemCount: Int? = null,
        resetTransferScope: Boolean = false,
        actualFinalFileBytes: Long? = null,
        resetSize: Boolean = false,
        resetEstimate: Boolean = false,
        outputUris: List<String>? = null,
        error: String? = null,
        actualResolution: String? = null,
        runtimeName: String? = null,
        runtimeVersion: String? = null,
        subtitleStatus: com.mvrk.vrka.subtitle.SubtitleStatus? = null,
        persist: Boolean = false,
        expectedAttempt: Int? = null,
        expectedTransferEpoch: Long? = null,
    ) {
        val terminalUpdate = state?.isTerminal == true
        // A terminal update is saved directly below for durability. Do not also enqueue
        // the conflated persist channel for it, which would serialize the same job list twice.
        mutate(persist && !terminalUpdate) { list ->
            list.map { job ->
                when {
                    job.id != jobId -> job
                    expectedAttempt != null && job.attempt != expectedAttempt -> job
                    expectedTransferEpoch != null && activeTransferEpochs[jobId] != expectedTransferEpoch -> job
                    !JobStateGuard.allowsStateChange(job.state, state) -> job
                    state == null && !JobStateGuard.allowsMetadataUpdate(job.state) -> job
                    else -> job.copy(
                        state = state ?: job.state,
                        stateGeneration = if (state != null && state != job.state) {
                            job.stateGeneration + 1L
                        } else {
                            job.stateGeneration
                        },
                        title = title ?: job.title,
                        detail = detail ?: job.detail,
                        progress = progress ?: job.progress,
                        speed = speed ?: job.speed,
                        etaSeconds = etaSeconds ?: job.etaSeconds,
                        downloadedBytes = if (resetSize) null else downloadedBytes ?: job.downloadedBytes,
                        reportedTotalBytes = if (resetSize) {
                            null
                        } else {
                            reportedTotalBytes ?: job.reportedTotalBytes
                        },
                        reportedTotalIsExact = if (resetSize) {
                            false
                        } else {
                            reportedTotalIsExact ?: job.reportedTotalIsExact
                        },
                        estimatedTotalBytes = if (resetEstimate) {
                            null
                        } else {
                            estimatedTotalBytes ?: job.estimatedTotalBytes
                        },
                        estimatedSizeAccuracy = if (resetEstimate) {
                            SizeEstimateKind.UNAVAILABLE
                        } else {
                            estimatedSizeAccuracy ?: job.estimatedSizeAccuracy
                        },
                        activeStream = when {
                            activeStream != null -> activeStream
                            resetTransferScope -> null
                            else -> job.activeStream
                        },
                        playlistItemIndex = when {
                            playlistItemIndex != null -> playlistItemIndex
                            resetTransferScope -> null
                            else -> job.playlistItemIndex
                        },
                        playlistItemCount = when {
                            playlistItemCount != null -> playlistItemCount
                            resetTransferScope -> null
                            else -> job.playlistItemCount
                        },
                        actualFinalFileBytes = if (resetSize) {
                            null
                        } else {
                            actualFinalFileBytes ?: job.actualFinalFileBytes
                        },
                        outputUris = outputUris ?: job.outputUris,
                        error = error ?: job.error,
                        actualResolution = actualResolution ?: job.actualResolution,
                        runtimeName = runtimeName ?: job.runtimeName,
                        runtimeVersion = runtimeVersion ?: job.runtimeVersion,
                        subtitleStatus = subtitleStatus ?: job.subtitleStatus,
                        updatedAt = System.currentTimeMillis(),
                    )
                }
            }
        }
        if (terminalUpdate) {
            scope.launch(Dispatchers.IO + NonCancellable) {
                persistJobsNow()
            }
        }
    }

    internal fun mutate(persist: Boolean, transform: (List<DownloadJob>) -> List<DownloadJob>) {
        synchronized(_jobs) {
            _jobs.value = transform(_jobs.value)
            if (persist) persistRequests.trySend(Unit)
        }
    }

    private fun normalizedVersion(value: String): String =
        value.removePrefix("yt-dlp ").trim()

    private fun safeError(error: Throwable): String {
        val raw = (error.message ?: error::class.java.simpleName)
        val cleaned = cleanErrorOutput(raw)
        val (_, guidance) = formatDownloadError(cleaned)
        val text = if (guidance.isNotBlank() && guidance != cleaned) {
            guidance
        } else {
            cleaned.ifBlank { raw }.lineSequence().toList().takeLast(2).joinToString(" ")
        }
        val redactedText = HeaderValidation.redactSensitiveHeaderInText(text)
        return redactedText
            .replace(Regex("""(?i)(cookie|authorization|proxy-authorization|token|signature|key|secret)=?[^\s&]*"""), "$1=[REDACTED]")
            .replace(Regex("""https?://[^\s]+"""), "[private URL]")
            .take(320)
            .ifBlank { "The operation failed." }
    }

    private class LinkExpiredException(val statusCode: Int, message: String) : IOException(message)

    private fun hasPartialTransferFiles(directory: File): Boolean {
        if (!directory.isDirectory) return false
        // The staging directory can disappear between the check above and the walk (another
        // owner cleans it up, or the process loses its temp dir), so a failed walk means "no
        // partial files" instead of crashing a retry.
        return runCatching {
            directory.walkTopDown().any { f ->
                f.isFile && f.length() > 0L && (
                    f.name.endsWith(".part") ||
                        f.name.endsWith(".ytdl") ||
                        f.name.endsWith(".ts") ||
                        f.name == "hls_checkpoint.json" ||
                        f.name == YtDlpInfoJsonPolicy.INFO_JSON_FILENAME
                    )
            }
        }.getOrDefault(false)
    }

    private fun saveBrowserFallbackCredentials(jobId: String, pageUrl: String, bundle: HandoffBundle) {
        runCatching {
            resumeCredentialStore.save(
                ResumeCredentialBundle(
                    jobId = jobId,
                    mediaUrl = bundle.mediaUrl,
                    pageUrl = pageUrl,
                    mediaKind = bundle.mediaKind.value,
                    headers = bundle.headers,
                    scopedTransferHeaders = bundle.scopedTransferHeaders,
                    expiryEpochSeconds = UrlExpirationPolicy.extractExpiryEpochSeconds(bundle.mediaUrl),
                    fromBrowserFallback = true,
                    pageTitle = bundle.pageTitle,
                )
            )
        }
    }

    private fun restoreCredentialsIfPresent(job: DownloadJob): DownloadJob {
        if (job.request.resolvedMediaUrl != null) return job
        val creds = runCatching { resumeCredentialStore.load(job.id) }.getOrNull() ?: return job
        val sanitizedHeaders = HeaderValidation.sanitizeHeaders(
            job.request.resolvedHeaders.ifEmpty { creds.headers.ifEmpty { creds.scopedTransferHeaders } },
            allowedSessionOnly = true,
            stripTransportControlledHeaders = true,
        )
        val updated = job.copy(
            request = job.request.copy(
                resolvedMediaUrl = creds.mediaUrl,
                resolvedHeaders = sanitizedHeaders,
                resolvedHeadersOrigin = HeaderValidation.originOf(creds.mediaUrl).orEmpty(),
                fromBrowserFallback = job.request.fromBrowserFallback || creds.fromBrowserFallback,
                browserTabTitle = job.request.browserTabTitle.ifBlank { creds.pageTitle },
            )
        )
        replace(updated, persist = false)
        return updated
    }

    private enum class TransferFailurePhase {
        DIRECT_EXTRACTION,
        BROWSER_DISCOVERY,
        RESOLVED_CANDIDATE_TRANSFER,
        DIRECT_MULTI_CONNECTION,
        PUBLISHING,
    }

    private suspend fun executeResolvedCandidateTransfer(
        job: DownloadJob,
        targetUrl: String,
        mediaKind: CandidateKind,
        scopedHeaders: Map<String, String>,
        transferEpoch: Long,
        currentStageSetter: (String) -> Unit,
        stagingDirectoryOverride: File? = null,
    ): Throwable? {
        // Restore yt-dlp as the default transfer engine for all Browser Fallback acquisitions
        // (DIRECT, HLS, DASH) regardless of multiConnectionEnabled. MultiConnectionHttpDownloader
        // remains dedicated to eligible direct non-extractor HTTP(S) URLs entered by the user.
        if (job.request.fromBrowserFallback) {
            currentStageSetter("Browser Fallback yt-dlp Transfer")
            val effectiveJob = if (job.request.resolvedMediaUrl == targetUrl &&
                job.request.resolvedHeadersOrigin.isNotBlank()
            ) {
                job
            } else {
                val safeHeaders = HeaderValidation.sanitizeHeaders(
                    job.request.resolvedHeaders.ifEmpty { scopedHeaders },
                    allowedSessionOnly = true,
                    stripTransportControlledHeaders = true,
                )
                job.copy(
                    request = DownloadRequestFactory.browserFallbackRequest(
                        request = job.request,
                        mediaUrl = targetUrl,
                        headers = safeHeaders,
                    ),
                )
            }
            return runCatching {
                downloadOnce(
                    effectiveJob,
                    transferEpoch,
                    stagingDirectoryOverride = stagingDirectoryOverride,
                )
            }.exceptionOrNull()
        }
        if (customDownloadExecutor == null &&
            (mediaKind == CandidateKind.HLS || MediaAssembly.isHlsPlaylist(targetUrl))
        ) {
            currentStageSetter("Browser Fallback HLS Resume")
            val hlsHandle = MultiConnectionCancellationHandle()
            activeMultiConnectionHandles[job.id] = hlsHandle
            val directory = stagingDirectory(job.id)
            val result = try {
                hlsResumableDownloader.downloadMediaPlaylist(
                    manifestUrl = targetUrl,
                    headers = scopedHeaders,
                    stagingDirectory = directory,
                    mode = job.request.mode,
                    audioFormat = job.request.audioFormat,
                    handle = hlsHandle,
                    onProgress = { p ->
                        if (isStoppedOrStale(job.id, transferEpoch)) return@downloadMediaPlaylist
                        val pct = if (p.totalSegments > 0) {
                            ((p.completedSegments * 100f) / p.totalSegments.toFloat()).coerceIn(0f, 100f)
                        } else {
                            0f
                        }
                        val speedText = p.speedBytesPerSec.takeIf { it > 0L }
                            ?.let { UnifiedProgressSnapshot.formatSpeed(it, LocaleHelper.activeLocale(context)) }
                            .orEmpty()
                        update(
                            job.id,
                            state = JobState.DOWNLOADING,
                            progress = pct,
                            downloadedBytes = p.downloadedBytes,
                            activeStream = ActiveStream.MEDIA,
                            speed = speedText,
                            etaSeconds = p.etaSeconds,
                            detail = if (speedText.isBlank()) "Resuming…" else "Downloading HLS (${p.completedSegments}/${p.totalSegments})",
                            expectedAttempt = job.attempt,
                            expectedTransferEpoch = transferEpoch,
                        )
                    },
                )
            } finally {
                activeMultiConnectionHandles.remove(job.id, hlsHandle)
            }
            return when (result) {
                is HlsResumeResult.Completed -> {
                    runCatching {
                        publishAndCommitOutputs(
                            job = current(job.id) ?: job,
                            outputs = listOf(result.outputFile),
                            backend = "HLS_RESUMABLE",
                            totalTransferredBytes = result.totalBytes,
                        )
                    }.exceptionOrNull()
                }
                is HlsResumeResult.Paused -> null
                is HlsResumeResult.Cancelled -> null
                is HlsResumeResult.LinkExpired -> LinkExpiredException(result.statusCode, result.reason)
                is HlsResumeResult.FallbackToYtDlp -> {
                    currentStageSetter("Browser Fallback yt-dlp Transfer")
                    runCatching { downloadOnce(current(job.id) ?: job, transferEpoch) }.exceptionOrNull()
                }
                is HlsResumeResult.Failed -> result.error
            }
        }

        if (mediaKind == CandidateKind.DIRECT &&
            shouldUseMultiConnectionForUrl(job, targetUrl, isBrowserFallbackDirect = true)
        ) {
            currentStageSetter("Browser Fallback Multi-connection Transfer")
            return executeMultiConnectionWithYtdlpFallback(
                job = job,
                targetUrl = targetUrl,
                pageUrl = job.request.url,
                headers = scopedHeaders,
                transferEpoch = transferEpoch,
                fallbackStageLabel = "Browser Fallback yt-dlp Transfer",
                currentStageSetter = currentStageSetter,
            )
        }
        currentStageSetter("Browser Fallback yt-dlp Transfer")
        return runCatching { downloadOnce(job, transferEpoch) }.exceptionOrNull()
    }

    internal fun setActiveFallbackForTest(state: ActiveFallbackState?) {
        _activeFallback.value = state
    }

    internal fun escalateFallbackOverlayToVisible(jobId: String) {
        val active = _activeFallback.value
        if (active != null && active.jobId == jobId && !active.isVisible) {
            _activeFallback.value = active.copy(isVisible = true)
        }
    }

    internal fun observeVerificationEscalation(jobId: String, engine: FallbackEngine): Job =
        scope.launch {
            launch {
                engine.engineState.collect { state ->
                    if (state == EngineDownloadState.BROWSER_INTERACTION_REQUIRED) {
                        escalateFallbackOverlayToVisible(jobId)
                    }
                }
            }
            launch {
                engine.verificationChallenge.collect { challenge ->
                    if (challenge != null) {
                        escalateFallbackOverlayToVisible(jobId)
                    }
                }
            }
        }

    private suspend fun runFallbackDiscovery(
        jobId: String,
        job: DownloadJob,
        isVisible: Boolean,
        escalateAfterMs: Long?,
    ): FallbackResult {
        customFallbackExecutor?.let { return it.invoke(job) }
        val engine = FallbackEngine(
            context = context,
            taskId = jobId,
            targetUrl = job.request.url,
            config = FallbackConfig(allowLoopbackForTest = allowLoopbackNetworkForTest),
            initialApprovedPrivateHosts = approvedPrivateHosts,
            onPrivateHostApproved = { host -> approvedPrivateHosts += host },
        )
        val escalateJob = escalateAfterMs?.let { delayMs ->
            scope.launch {
                kotlinx.coroutines.delay(delayMs)
                escalateFallbackOverlayToVisible(jobId)
            }
        }
        return try {
            browserFallbackMutex.withLock {
                activeFallbackEngines[jobId] = engine
                _activeFallback.value = ActiveFallbackState(jobId, job, engine, isVisible = isVisible)
                val verificationEscalateJob = if (!isVisible) {
                    observeVerificationEscalation(jobId, engine)
                } else {
                    null
                }
                try {
                    engine.execute()
                } finally {
                    verificationEscalateJob?.cancel()
                    engine.cleanup()
                    activeFallbackEngines.remove(jobId)
                    if (_activeFallback.value?.jobId == jobId) {
                        _activeFallback.value = null
                    }
                }
            }
        } finally {
            escalateJob?.cancel()
        }
    }

    private suspend fun executeFallbackCandidatesWithFailover(
        jobId: String,
        baseJob: DownloadJob,
        result: FallbackResult.Success,
        transferEpoch: Long,
        isTier2Refresh: Boolean,
        phaseSetter: (TransferFailurePhase) -> Unit,
        currentStageSetter: (String) -> Unit,
    ): Throwable? {
        val candidates = result.candidates.ifEmpty { listOf(result.bundle) }.take(MAX_CANDIDATE_FAILOVER_ATTEMPTS)
        val isolatedPerCandidate = candidates.size > 1
        val rootStaging = stagingDirectory(jobId)
        var lastFailure: Throwable? = null

        for ((candIdx, candidateBundle) in candidates.withIndex()) {
            if (isStoppedOrStale(jobId, transferEpoch)) return null
            if (current(jobId)?.publishStarted == true) {
                phaseSetter(TransferFailurePhase.PUBLISHING)
                return lastFailure
            }
            if (current(jobId)?.state?.isTerminal == true) return lastFailure

            val attemptDir = if (isolatedPerCandidate) {
                PathGuards.requireInside(rootStaging, File(rootStaging, "cand-$candIdx"), createDirectory = true).also { dir ->
                    dir.deleteRecursively()
                    dir.mkdirs()
                }
            } else {
                rootStaging
            }

            if (candIdx > 0) {
                runCatching { segmentStore.deleteForJob(jobId) }
            }

            saveBrowserFallbackCredentials(jobId, baseJob.request.url, candidateBundle)
            val candidateHeaders = buildMap {
                if (!HeaderValidation.isPlaceholderOrBlankValue(candidateBundle.referer)) put("Referer", candidateBundle.referer)
                if (!HeaderValidation.isPlaceholderOrBlankValue(candidateBundle.origin)) put("Origin", candidateBundle.origin)
                if (!HeaderValidation.isPlaceholderOrBlankValue(candidateBundle.userAgent)) put("User-Agent", candidateBundle.userAgent)
                putAll(candidateBundle.headers)
            }
            var candidateApplied = false
            mutate(persist = true) { list ->
                list.map { live ->
                    if (live.id != jobId ||
                        live.state.isTerminal ||
                        live.state == JobState.PAUSED ||
                        activeTransferEpochs[jobId] != transferEpoch
                    ) {
                        live
                    } else {
                        candidateApplied = true
                        val nextTabTitle = candidateBundle.pageTitle.ifBlank { live.request.browserTabTitle }
                        val shouldUseTabTitle = nextTabTitle.isNotBlank() &&
                            (live.title.isBlank() ||
                                live.title == "Browser verification" ||
                                FallbackOutputNaming.isGenericMediaName(live.title))
                        live.copy(
                            title = if (shouldUseTabTitle) nextTabTitle else live.title,
                            request = DownloadRequestFactory.browserFallbackRequest(
                                request = baseJob.request.copy(resolvedMediaUrl = null, resolvedHeaders = emptyMap(), resolvedHeadersOrigin = ""),
                                mediaUrl = candidateBundle.mediaUrl,
                                headers = candidateHeaders,
                                pageTitle = nextTabTitle,
                            ),
                            state = if (isTier2Refresh) JobState.DOWNLOADING else JobState.PREPARING,
                            detail = when {
                                candIdx > 0 -> "Trying backup stream (${candIdx + 1}/${candidates.size})"
                                isTier2Refresh -> "Resuming…"
                                else -> "${candidateBundle.mediaKind.value.uppercase()} candidate selected; downloading"
                            },
                            progress = if (candIdx > 0 && !isTier2Refresh) 0f else live.progress,
                            speed = "",
                            etaSeconds = null,
                            downloadedBytes = if (candIdx > 0 && !isTier2Refresh) null else live.downloadedBytes,
                            estimatedTotalBytes = if (isTier2Refresh) live.estimatedTotalBytes else null,
                            estimatedSizeAccuracy = if (isTier2Refresh) live.estimatedSizeAccuracy else SizeEstimateKind.UNAVAILABLE,
                            stateGeneration = live.stateGeneration + 1L,
                            updatedAt = System.currentTimeMillis(),
                        )
                    }
                }
            }
            if (!candidateApplied) return null
            val baseForCandidate = current(jobId) ?: return null
            if (!isTier2Refresh) {
                startForegroundServiceSafely()
                estimateFallbackCandidate(jobId, baseForCandidate, candidateBundle.mediaUrl)
            }

            phaseSetter(TransferFailurePhase.RESOLVED_CANDIDATE_TRANSFER)
            val liveJob = current(jobId) ?: baseForCandidate
            val scopedHeaders = HeaderValidation.sanitizeHeaders(
                candidateBundle.scopedTransferHeaders.ifEmpty { HeaderValidation.resolveEffectiveHeaders(liveJob.request) },
                allowedSessionOnly = true,
                stripTransportControlledHeaders = true,
            )
            var candFailure = executeResolvedCandidateTransfer(
                job = liveJob,
                targetUrl = candidateBundle.mediaUrl,
                mediaKind = candidateBundle.mediaKind,
                scopedHeaders = scopedHeaders,
                transferEpoch = transferEpoch,
                currentStageSetter = currentStageSetter,
                stagingDirectoryOverride = attemptDir,
            )
            if (isStoppedOrStale(jobId, transferEpoch)) return null
            if (candFailure == null) return null

            if (current(jobId)?.publishStarted == true) {
                phaseSetter(TransferFailurePhase.PUBLISHING)
                return candFailure
            }

            if (candBundleWithheld401or403(candFailure, candidateBundle)) {
                candFailure = RuntimeException(
                    "HTTP 401/403 rejection after browser fallback; VRKA withheld browser credential/custom header(s) because yt-dlp cannot safely scope them across redirects and media segments."
                )
            }
            Log.e("VRKA", "Candidate ${candIdx + 1}/${candidates.size} transfer failed: ${safeError(candFailure)}")
            lastFailure = candFailure

            if (isolatedPerCandidate) {
                runCatching { attemptDir.deleteRecursively() }
            }
        }
        return lastFailure
    }

    private fun candBundleWithheld401or403(failure: Throwable, bundle: HandoffBundle): Boolean {
        if (bundle.withheldHeaderCount <= 0) return false
        val evidence = buildString {
            append(failure.message.orEmpty())
            append('\n')
            append((failure as? DownloadExecutionException)?.outputTail?.joinToString("\n").orEmpty())
        }
        return Regex("\\b(401|403)\\b").containsMatchIn(evidence)
    }

    private suspend fun performTier2BrowserReacquireAndTransfer(
        jobId: String,
        previousJob: DownloadJob,
        transferEpoch: Long,
        phaseSetter: (TransferFailurePhase) -> Unit,
        currentStageSetter: (String) -> Unit,
    ): Throwable? {
        phaseSetter(TransferFailurePhase.BROWSER_DISCOVERY)
        update(
            jobId,
            state = JobState.BROWSER_FALLBACK,
            detail = "Refreshing link…",
            error = "",
            persist = true,
        )
        val result = runFallbackDiscovery(
            jobId = jobId,
            job = previousJob,
            isVisible = false,
            escalateAfterMs = 12_000L,
        )
        if (isStoppedOrStale(jobId, transferEpoch)) return null
        return when (result) {
            is FallbackResult.Success -> executeFallbackCandidatesWithFailover(
                jobId = jobId,
                baseJob = previousJob,
                result = result,
                transferEpoch = transferEpoch,
                isTier2Refresh = true,
                phaseSetter = phaseSetter,
                currentStageSetter = currentStageSetter,
            )
            is FallbackResult.Failed -> RuntimeException(result.reason.ifBlank { "Browser link refresh failed" })
            is FallbackResult.Cancelled -> null
        }
    }

    private fun isHttpUrl(value: String): Boolean = CustomCommandPolicy.isHttpUrl(value)

    companion object {
        private const val MAX_ESTIMATE_DIAGNOSTICS = 64
        private const val MAX_CANDIDATE_FAILOVER_ATTEMPTS = 3
        internal const val MAX_ADMITTED_JOBS = 1_000
        private const val MIN_FREE_BYTES = 64L * 1024L * 1024L
        private val VIDEO_EXTENSIONS = setOf("mp4", "mkv", "webm", "mov", "m4v", "ts")
        private val AUDIO_EXTENSIONS = setOf("mp3", "m4a", "mka", "aac", "opus", "flac", "wav", "ogg")
        private val PUBLISHABLE_EXTENSIONS = VIDEO_EXTENSIONS + AUDIO_EXTENSIONS + setOf("srt", "vtt", "ass", "ssa")

        fun create(context: Context): VrkaDownloadManager {
            val app = context.applicationContext as? VrkaApplication
                ?: error("VrkaApplication is required for Room-backed download storage")
            return app.downloads
        }
    }
}
