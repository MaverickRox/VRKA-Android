package com.mvrk.vrka

import android.app.Application
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Delay
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.PriorityQueue
import kotlin.coroutines.CoroutineContext

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class TransientDownloadStripControllerTest {

    @OptIn(InternalCoroutinesApi::class, ExperimentalCoroutinesApi::class)
    private class VirtualClockDispatcher : CoroutineDispatcher(), Delay {
        var nowMs: Long = 1_000L
            private set

        private data class ScheduledTask(
            val triggerAtMs: Long,
            val seq: Long,
            val action: () -> Unit,
        ) : Comparable<ScheduledTask> {
            override fun compareTo(other: ScheduledTask): Int =
                compareValuesBy(this, other, ScheduledTask::triggerAtMs, ScheduledTask::seq)
        }

        private var seqCounter = 0L
        private val queue = PriorityQueue<ScheduledTask>()
        private val ready = ArrayDeque<Runnable>()

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            ready.addLast(block)
        }

        override fun scheduleResumeAfterDelay(timeMillis: Long, continuation: CancellableContinuation<Unit>) {
            val task = ScheduledTask(nowMs + timeMillis.coerceAtLeast(0L), ++seqCounter) {
                if (continuation.isActive) {
                    with(continuation) { resumeUndispatched(Unit) }
                }
            }
            queue.add(task)
            continuation.invokeOnCancellation { queue.remove(task) }
        }

        fun runCurrent() {
            while (true) {
                val block = ready.removeFirstOrNull() ?: break
                block.run()
            }
        }

        fun advanceBy(deltaMs: Long) {
            val target = nowMs + deltaMs
            runCurrent()
            while (true) {
                val next = queue.peek() ?: break
                if (next.triggerAtMs > target) break
                queue.poll()
                nowMs = next.triggerAtMs
                next.action()
                runCurrent()
            }
            nowMs = target
            runCurrent()
        }
    }

    private fun activeJob(
        id: String = "job-1",
        state: JobState = JobState.DOWNLOADING,
        progress: Float = 20f,
        speed: String = "1.2 MiB/s",
        title: String = "Example Clip",
        downloadedBytes: Long? = 1_024L,
        totalBytes: Long? = 10_240L,
    ) = DownloadJob(
        id = id,
        request = DownloadRequest(url = "https://example.com/$id", mode = MediaMode.VIDEO),
        title = title,
        state = state,
        progress = progress,
        speed = speed,
        downloadedBytes = downloadedBytes,
        reportedTotalBytes = totalBytes,
    )

    private fun launchTimerLoop(
        scope: CoroutineScope,
        controller: TransientDownloadStripController,
        destination: VrkaDestination,
        jobs: List<DownloadJob>,
    ): Job {
        controller.onSnapshot(destination, jobs)
        val epoch = controller.revealEpoch
        return scope.launch {
            if (!controller.visible || destination == VrkaDestination.QUEUE || selectStripActiveJobs(jobs).isEmpty()) {
                return@launch
            }
            val remaining = controller.remainingTimeoutMs(epoch)
            if (remaining <= 0L) {
                controller.onTimeoutElapsed(epoch)
            } else {
                delay(remaining)
                controller.onTimeoutElapsed(epoch)
            }
        }
    }

    @Test
    fun queueTabAlwaysHidesStripEvenWhenJobsAreActive() {
        val dispatcher = VirtualClockDispatcher()
        val controller = TransientDownloadStripController(clock = { dispatcher.nowMs })
        controller.onSnapshot(VrkaDestination.QUEUE, listOf(activeJob()))
        assertFalse(controller.visible)
    }

    @Test
    fun leavingQueueShowsStripForExactFiveSecondsAndProgressTicksDoNotExtendIt() {
        val dispatcher = VirtualClockDispatcher()
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        try {
            val controller = TransientDownloadStripController(clock = { dispatcher.nowMs })
            controller.onSnapshot(VrkaDestination.QUEUE, listOf(activeJob()))
            assertFalse(controller.visible)

            val jobsAtLeave = listOf(activeJob(progress = 5f, speed = "500 KiB/s"))
            val timerJob = launchTimerLoop(scope, controller, VrkaDestination.SETTINGS, jobsAtLeave)
            dispatcher.runCurrent()
            assertTrue("Leaving Queue with active job must reveal strip", controller.visible)
            val initialEpoch = controller.revealEpoch

            // Emit 49 progress/speed/byte ticks every 100 ms up to 4,900 ms
            for (tick in 1..49) {
                dispatcher.advanceBy(100L)
                val updated = activeJob(
                    progress = (tick * 2).coerceAtMost(99).toFloat(),
                    speed = "${tick}.0 MiB/s",
                    downloadedBytes = tick * 2_000L,
                )
                controller.onSnapshot(VrkaDestination.SETTINGS, listOf(updated))
                dispatcher.runCurrent()
                assertEquals("Progress updates must never change revealEpoch", initialEpoch, controller.revealEpoch)
                assertTrue("Strip must remain visible at ${tick * 100} ms", controller.visible)
            }

            // At 4,999 ms strip must still be visible; at 5,000 ms it hides automatically
            dispatcher.advanceBy(99L)
            assertTrue(controller.visible)
            dispatcher.advanceBy(1L)
            assertFalse("Strip must hide after 5,000 ms regardless of ongoing progress updates", controller.visible)
            assertTrue(timerJob.isCompleted)

            // Ongoing progress ticks after timeout must keep strip hidden
            controller.onSnapshot(VrkaDestination.SETTINGS, listOf(activeJob(progress = 99f, state = JobState.POSTPROCESSING)))
            assertFalse(controller.visible)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun switchingBetweenNonQueueTabsNeverRestartsOrExtendsTimer() {
        val dispatcher = VirtualClockDispatcher()
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        try {
            val controller = TransientDownloadStripController(clock = { dispatcher.nowMs })
            val jobs = listOf(activeJob())
            controller.onSnapshot(VrkaDestination.QUEUE, jobs)

            launchTimerLoop(scope, controller, VrkaDestination.SETTINGS, jobs)
            dispatcher.runCurrent()
            assertTrue(controller.visible)
            val epoch = controller.revealEpoch

            // After 2,500 ms switch Settings -> History -> Download -> Settings
            dispatcher.advanceBy(2_500L)
            controller.onSnapshot(VrkaDestination.HISTORY, jobs)
            controller.onSnapshot(VrkaDestination.DOWNLOAD, jobs)
            controller.onSnapshot(VrkaDestination.SETTINGS, jobs)
            assertEquals(epoch, controller.revealEpoch)
            assertTrue(controller.visible)

            // Hides at the original 5,000 ms mark (+2,500 ms remaining)
            dispatcher.advanceBy(2_499L)
            assertTrue(controller.visible)
            dispatcher.advanceBy(1L)
            assertFalse(controller.visible)

            // Switching between non-Queue tabs while hidden stays hidden
            controller.onSnapshot(VrkaDestination.HISTORY, jobs)
            assertFalse(controller.visible)
            controller.onSnapshot(VrkaDestination.SETTINGS, jobs)
            assertFalse(controller.visible)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun newJobStartAndResumeOnNonQueueTabTriggerFreshFiveSecondReveal() {
        val dispatcher = VirtualClockDispatcher()
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        try {
            val controller = TransientDownloadStripController(clock = { dispatcher.nowMs })
            val job1 = activeJob(id = "job-1")
            controller.onSnapshot(VrkaDestination.QUEUE, listOf(job1))

            // Timeout on Settings
            launchTimerLoop(scope, controller, VrkaDestination.SETTINGS, listOf(job1))
            dispatcher.advanceBy(5_000L)
            assertFalse(controller.visible)

            // A brand new job (job-2) starts while on Settings -> fresh 5s window
            val job2 = activeJob(id = "job-2", state = JobState.PREPARING)
            launchTimerLoop(scope, controller, VrkaDestination.SETTINGS, listOf(job1, job2))
            dispatcher.advanceBy(4_999L)
            assertTrue(controller.visible)
            dispatcher.advanceBy(1L)
            assertFalse(controller.visible)

            // A paused job (job-3) transitions PAUSED -> DOWNLOADING while on Settings -> fresh 5s window
            val pausedJob3 = activeJob(id = "job-3", state = JobState.PAUSED)
            controller.onSnapshot(VrkaDestination.SETTINGS, listOf(job1, job2, pausedJob3))
            assertFalse(controller.visible)

            val resumedJob3 = pausedJob3.copy(state = JobState.DOWNLOADING)
            launchTimerLoop(scope, controller, VrkaDestination.SETTINGS, listOf(job1, job2, resumedJob3))
            dispatcher.runCurrent()
            assertTrue(controller.visible)
            dispatcher.advanceBy(5_000L)
            assertFalse(controller.visible)

            // If one active job finishes after timeout while the others continue, strip stays hidden
            controller.onSnapshot(VrkaDestination.SETTINGS, listOf(job1.copy(state = JobState.DONE), job2, resumedJob3))
            assertFalse(controller.visible)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun enteringQueueOrCompletingAllJobsHidesStripImmediately() {
        val dispatcher = VirtualClockDispatcher()
        val controller = TransientDownloadStripController(clock = { dispatcher.nowMs })
        val jobs = listOf(activeJob())
        controller.onSnapshot(VrkaDestination.QUEUE, jobs)
        controller.onSnapshot(VrkaDestination.SETTINGS, jobs)
        assertTrue(controller.visible)

        // Entering Queue hides immediately
        controller.onSnapshot(VrkaDestination.QUEUE, jobs)
        assertFalse(controller.visible)

        // Deliberate new departure from Queue reveals again
        controller.onSnapshot(VrkaDestination.DOWNLOAD, jobs)
        assertTrue(controller.visible)

        // All jobs reaching terminal or paused hides immediately
        controller.onSnapshot(VrkaDestination.DOWNLOAD, listOf(activeJob(state = JobState.DONE)))
        assertFalse(controller.visible)
    }

    @Test
    fun dismissAndRotationSnapshotPreserveRemainingDeadlineAndNeverLeak() {
        val dispatcher = VirtualClockDispatcher()
        val controller = TransientDownloadStripController(clock = { dispatcher.nowMs })
        val jobs = listOf(activeJob())
        controller.onSnapshot(VrkaDestination.QUEUE, jobs)
        controller.onSnapshot(VrkaDestination.SETTINGS, jobs)
        assertTrue(controller.visible)

        // Rotate mid-window at t = 2,000 ms -> restored controller preserves remaining 3,000 ms
        dispatcher.advanceBy(2_000L)
        val midFlightSnapshot = controller.snapshot()
        val restored = TransientDownloadStripController(
            clock = { dispatcher.nowMs },
            initialState = midFlightSnapshot,
        )
        restored.onSnapshot(VrkaDestination.SETTINGS, jobs)
        assertTrue(restored.visible)
        assertEquals(3_000L, restored.remainingTimeoutMs(restored.revealEpoch))

        // Dismiss immediately hides without changing underlying jobs; rotation keeps dismissed
        restored.onUserDismiss()
        assertFalse(restored.visible)
        assertEquals(0L, restored.remainingTimeoutMs(restored.revealEpoch))

        val postDismissRestored = TransientDownloadStripController(
            clock = { dispatcher.nowMs },
            initialState = restored.snapshot(),
        )
        postDismissRestored.onSnapshot(VrkaDestination.SETTINGS, jobs)
        assertFalse(postDismissRestored.visible)
    }

    @Test
    fun multipleActiveJobsFilterPausedAndComputeSingleAggregatePercent() {
        val jobs = listOf(
            activeJob(id = "a", state = JobState.DOWNLOADING, downloadedBytes = 250L, totalBytes = 1_000L),
            activeJob(id = "b", state = JobState.DOWNLOADING, downloadedBytes = 750L, totalBytes = 1_000L),
            activeJob(id = "p", state = JobState.PAUSED, downloadedBytes = 0L, totalBytes = 1_000L),
            activeJob(id = "d", state = JobState.DONE, downloadedBytes = 1_000L, totalBytes = 1_000L),
        )
        val stripJobs = selectStripActiveJobs(jobs)
        assertEquals(listOf("a", "b"), stripJobs.map { it.id })
        assertEquals(50, DownloadNotifications.queueAggregatePercent(stripJobs))
    }
}
