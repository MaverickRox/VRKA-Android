package com.mvrk.vrka.storage

import android.app.Application
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.mvrk.vrka.DownloadJob
import com.mvrk.vrka.DownloadRequest
import com.mvrk.vrka.MediaMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class RoomMainThreadGuardTest {

    private lateinit var context: Application
    private lateinit var database: VrkaDatabase
    private lateinit var repository: RoomStorageRepository

    private fun deleteDb() {
        val base = context.getDatabasePath(VrkaDatabase.NAME)
        listOf("", "-wal", "-shm").forEach { File(base.absolutePath + it).delete() }
    }

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        deleteDb()
        database = Room.databaseBuilder(context, VrkaDatabase::class.java, VrkaDatabase.NAME)
            .setJournalMode(androidx.room.RoomDatabase.JournalMode.WRITE_AHEAD_LOGGING)
            .allowMainThreadQueries()
            .build()
        repository = RoomStorageRepository(database)
    }

    @After
    fun tearDown() {
        RoomBlockingIoGuard.enforceInTests = false
        runCatching { database.close() }
        deleteDb()
    }

    @Test
    fun blockingRoomPersistenceFailsFastOnMainThreadAndSucceedsOffMain() {
        val job = DownloadJob(
            id = UUID.randomUUID().toString(),
            request = DownloadRequest(url = "https://example.com/watch?v=1", mode = MediaMode.VIDEO),
        )
        RoomBlockingIoGuard.enforceInTests = true
        try {
            val saveErr = assertThrows(IllegalStateException::class.java) {
                repository.jobPersistence.save(listOf(job), setOf(job.id))
            }
            assertTrue(saveErr.message.orEmpty().contains("main thread", ignoreCase = true))

            val journalErr = assertThrows(IllegalStateException::class.java) {
                repository.publicationStore.allEntries()
            }
            assertTrue(journalErr.message.orEmpty().contains("main thread", ignoreCase = true))

            runBlocking {
                withContext(Dispatchers.IO) {
                    assertTrue(repository.jobPersistence.save(listOf(job), setOf(job.id)).success)
                    assertTrue(repository.publicationStore.allEntries().isEmpty())
                }
            }
        } finally {
            RoomBlockingIoGuard.enforceInTests = false
        }
    }

    @Test
    fun roomCleanupStoreUsesSuspendIoWithoutBlockingOrRunBlocking() = runBlocking {
        RoomBlockingIoGuard.enforceInTests = true
        try {
            val jobId = UUID.randomUUID().toString()
            repository.cleanupStore.markPending(jobId)
            val pending = repository.cleanupStore.pending()
            assertEquals(listOf(jobId), pending.map { it.jobId })
            repository.cleanupStore.clear(jobId)
            assertTrue(repository.cleanupStore.pending().isEmpty())
        } finally {
            RoomBlockingIoGuard.enforceInTests = false
        }
    }

    @Test
    fun roomCleanupStoreAndDownloadManagerContainNoRunBlocking() {
        fun locate(path: String): File {
            val direct = File(path)
            return if (direct.isFile) direct else File("app/$path")
        }
        val roomCleanupSource = locate("src/main/java/com/mvrk/vrka/storage/RoomCleanupStore.kt").readText()
        val downloadManagerSource = locate("src/main/java/com/mvrk/vrka/VrkaDownloadManager.kt").readText()

        assertFalse("RoomCleanupStore must not use runBlocking", roomCleanupSource.contains("runBlocking"))
        assertFalse("VrkaDownloadManager must not use runBlocking", downloadManagerSource.contains("runBlocking"))
    }

    @Test
    fun releaseBuildsWarnInsteadOfThrowingOnMainThreadWhileDebugBuildsThrow() {
        val originalIsDebug = RoomBlockingIoGuard.isDebugBuild
        val originalIsRobolectric = RoomBlockingIoGuard.isRobolectric
        val originalIsMainThread = RoomBlockingIoGuard.isMainThread
        try {
            RoomBlockingIoGuard.enforceInTests = false
            RoomBlockingIoGuard.isRobolectric = { false }
            RoomBlockingIoGuard.isMainThread = { true }

            RoomBlockingIoGuard.isDebugBuild = { false }
            // Release build logs warning and does NOT throw.
            RoomBlockingIoGuard.assertNotMainThread("release.test.op")

            RoomBlockingIoGuard.isDebugBuild = { true }
            val debugErr = assertThrows(IllegalStateException::class.java) {
                RoomBlockingIoGuard.assertNotMainThread("debug.test.op")
            }
            assertTrue(debugErr.message.orEmpty().contains("main thread", ignoreCase = true))
        } finally {
            RoomBlockingIoGuard.enforceInTests = false
            RoomBlockingIoGuard.isDebugBuild = originalIsDebug
            RoomBlockingIoGuard.isRobolectric = originalIsRobolectric
            RoomBlockingIoGuard.isMainThread = originalIsMainThread
        }
    }
}
