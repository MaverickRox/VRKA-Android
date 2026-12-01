package com.mvrk.vrka.storage

import com.mvrk.vrka.DownloadJob
import com.mvrk.vrka.JobStoreLoadResult
import com.mvrk.vrka.JobStoreSaveResult
import com.mvrk.vrka.PendingStagingCleanup
import com.mvrk.vrka.PublicationEntry
import com.mvrk.vrka.PublicationJournalLoadResult
import com.mvrk.vrka.PublicationPhase

internal interface JobPersistence {
    val lastLoadResult: JobStoreLoadResult?

    fun load(recoverActive: Boolean): List<DownloadJob>

    fun cachedJobs(): List<DownloadJob>? = null

    fun save(jobs: List<DownloadJob>, pinnedJobIds: Set<String> = emptySet()): JobStoreSaveResult

    fun deleteJobs(jobIds: Collection<String>): Boolean

    fun clearTerminal(): Boolean

    fun clearAll(): Boolean
}

internal interface PublicationStore {
    val lastLoadResult: PublicationJournalLoadResult?

    fun recordIntent(entry: PublicationEntry)

    fun recordBatchIntents(batch: List<PublicationEntry>)

    fun updateProviderCreated(transactionId: String, providerUri: String)

    /** Replaces a provider URI without regressing phases that already recorded copied data. */
    fun updateProviderUri(transactionId: String, providerUri: String) = Unit

    fun updateDataCopied(transactionId: String, copiedBytes: Long)

    fun updateValidated(transactionId: String)

    /** Records provider readback evidence; no-op for the legacy JSON journal. */
    fun updateVerification(transactionId: String, verificationLevel: String, observedSha256: String?) = Unit

    /** Adopts a provider-deduplicated display name (e.g. "Title (1).mp4") without altering transaction ownership. */
    fun updateIntendedFilename(transactionId: String, intendedFilename: String) = Unit

    fun updateFinalized(transactionId: String, newUri: String? = null)

    /**
     * Atomically records copy completion and verification metadata in one store update.
     * Defaults to sequential calls for non-transactional test/legacy stores.
     */
    fun completeCopyAndVerification(
        transactionId: String,
        copiedBytes: Long,
        verificationLevel: String,
        observedSha256: String?,
    ) {
        updateDataCopied(transactionId, copiedBytes)
        updateVerification(transactionId, verificationLevel, observedSha256)
        updateValidated(transactionId)
    }

    /**
     * Atomically records the finalized provider display name and completion phase in one store
     * update. Defaults to sequential calls for non-transactional test/legacy stores.
     */
    fun completeFinalization(
        transactionId: String,
        intendedFilename: String?,
        newUri: String? = null,
    ) {
        if (!intendedFilename.isNullOrBlank()) {
            updateIntendedFilename(transactionId, intendedFilename)
        }
        updateFinalized(transactionId, newUri)
    }

    fun updateRecorded(transactionId: String)

    fun markInterrupted(transactionId: String)

    fun markFailed(transactionId: String, error: String)

    fun markCleanupPending(transactionId: String, error: String? = null)

    fun updateDeleted(transactionId: String)

    fun markReconciled(transactionIds: Collection<String>)

    fun clearJob(jobId: String)

    fun clearAll()

    fun entriesForJob(jobId: String): List<PublicationEntry>

    fun unreconciledEntries(): List<PublicationEntry>

    fun allEntries(): List<PublicationEntry>

    fun loadWithStatus(): PublicationJournalLoadResult

    /** Optional state-machine hook; legacy JSON journals do not persist these transitional phases. */
    fun updatePhase(transactionId: String, phase: PublicationPhase) = Unit
}

internal data class CleanupTaskSummary(
    val taskId: String,
    val jobId: String?,
    val attemptId: String?,
    val transactionId: String?,
    val resourceType: String,
    val resourceIdentity: String,
    val stage: String,
    val retryCount: Int,
    val nextRetryAt: Long,
    val lastErrorClass: String?,
    val lastError: String?,
    val deadLetter: Boolean,
)

internal interface CleanupStore {
    suspend fun pending(): List<PendingStagingCleanup>

    suspend fun markPending(jobId: String)

    suspend fun clear(jobId: String)

    suspend fun deadLetters(): List<CleanupTaskSummary> = emptyList()

    suspend fun resetDeadLetter(taskId: String): Boolean = false

    suspend fun isProviderCleanupDeadLetter(transactionId: String): Boolean = false

    suspend fun pendingHistoryDeletions(): List<CleanupTaskSummary> = emptyList()

    suspend fun markHistoryDeletionPending(
        jobId: String,
        uriText: String,
        error: String,
        recordFailure: Boolean = true,
    ) {}

    suspend fun clearHistoryDeletion(jobId: String, uriText: String) {}

    suspend fun clearHistoryDeletionsForJob(jobId: String) {}
}

internal data class DownloadSegmentRecord(
    val jobId: String,
    val segmentIndex: Int,
    val url: String,
    val startByte: Long,
    val endByte: Long,
    val downloadedBytes: Long = 0L,
    val totalBytes: Long,
    val etag: String? = null,
    val lastModified: String? = null,
    val partFilename: String,
    val completed: Boolean = false,
    val updatedAt: Long = System.currentTimeMillis(),
)

internal interface DownloadSegmentStore {
    suspend fun forJob(jobId: String): List<DownloadSegmentRecord>

    suspend fun replaceForJob(jobId: String, segments: List<DownloadSegmentRecord>)

    suspend fun updateProgress(
        jobId: String,
        segmentIndex: Int,
        downloadedBytes: Long,
        completed: Boolean,
        updatedAt: Long = System.currentTimeMillis(),
    )

    suspend fun deleteForJob(jobId: String)
}
