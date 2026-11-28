package com.mvrk.vrka.storage

import androidx.room.withTransaction
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap

internal class RoomDownloadSegmentStore(
    private val database: VrkaDatabase,
    private val clock: () -> Long = System::currentTimeMillis,
) : DownloadSegmentStore {
    override suspend fun forJob(jobId: String): List<DownloadSegmentRecord> = withContext(Dispatchers.IO) {
        database.downloadSegmentDao().forJob(jobId).map { entity ->
            DownloadSegmentRecord(
                jobId = entity.jobId,
                segmentIndex = entity.segmentIndex,
                url = entity.url,
                startByte = entity.startByte,
                endByte = entity.endByte,
                downloadedBytes = entity.downloadedBytes,
                totalBytes = entity.totalBytes,
                etag = entity.etag,
                lastModified = entity.lastModified,
                partFilename = entity.partFilename,
                completed = entity.completed,
                updatedAt = entity.updatedAt,
            )
        }
    }

    override suspend fun replaceForJob(jobId: String, segments: List<DownloadSegmentRecord>) {
        withContext(Dispatchers.IO) {
            database.withTransaction {
                database.downloadSegmentDao().deleteForJob(jobId)
                if (segments.isNotEmpty()) {
                    val now = clock()
                    database.downloadSegmentDao().insertAll(
                        segments.map { seg ->
                            DownloadSegmentEntity(
                                jobId = jobId,
                                segmentIndex = seg.segmentIndex,
                                url = seg.url,
                                startByte = seg.startByte,
                                endByte = seg.endByte,
                                downloadedBytes = seg.downloadedBytes,
                                totalBytes = seg.totalBytes,
                                etag = seg.etag,
                                lastModified = seg.lastModified,
                                partFilename = seg.partFilename,
                                completed = seg.completed,
                                updatedAt = seg.updatedAt.takeIf { it > 0L } ?: now,
                            )
                        },
                    )
                }
            }
        }
    }

    override suspend fun updateProgress(
        jobId: String,
        segmentIndex: Int,
        downloadedBytes: Long,
        completed: Boolean,
        updatedAt: Long,
    ) {
        withContext(Dispatchers.IO) {
            database.downloadSegmentDao().updateProgress(
                jobId = jobId,
                segmentIndex = segmentIndex,
                downloadedBytes = downloadedBytes,
                completed = completed,
                updatedAt = updatedAt,
            )
        }
    }

    override suspend fun deleteForJob(jobId: String) {
        withContext(Dispatchers.IO) {
            database.downloadSegmentDao().deleteForJob(jobId)
        }
    }
}

internal class InMemoryDownloadSegmentStore : DownloadSegmentStore {
    private val byJob = ConcurrentHashMap<String, List<DownloadSegmentRecord>>()

    override suspend fun forJob(jobId: String): List<DownloadSegmentRecord> =
        byJob[jobId].orEmpty().sortedBy { it.segmentIndex }

    override suspend fun replaceForJob(jobId: String, segments: List<DownloadSegmentRecord>) {
        byJob[jobId] = segments.sortedBy { it.segmentIndex }
    }

    override suspend fun updateProgress(
        jobId: String,
        segmentIndex: Int,
        downloadedBytes: Long,
        completed: Boolean,
        updatedAt: Long,
    ) {
        byJob.computeIfPresent(jobId) { _, existing ->
            existing.map { seg ->
                if (seg.segmentIndex == segmentIndex) {
                    seg.copy(
                        downloadedBytes = downloadedBytes,
                        completed = completed,
                        updatedAt = updatedAt,
                    )
                } else {
                    seg
                }
            }
        }
    }

    override suspend fun deleteForJob(jobId: String) {
        byJob.remove(jobId)
    }
}
