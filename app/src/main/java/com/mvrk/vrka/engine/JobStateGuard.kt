/**
 * Terminal-state guards shared by the download manager.
 * Pure domain logic with no Android framework dependency.
 */
package com.mvrk.vrka.engine

import com.mvrk.vrka.JobState

/**
 * Guard against late callbacks mutating jobs that already reached a terminal state.
 */
object JobStateGuard {
    /**
     * A requested state transition is applied only when valid for the current job state.
     * Terminal states only accept an idempotent repeat; PAUSED may only remain PAUSED or transition
     * to QUEUED (explicit resume) or CANCELLED, preventing late async RUNNING/progress updates from
     * un-pausing or overwriting a paused job.
     */
    fun allowsStateChange(current: JobState, requested: JobState?): Boolean {
        if (current.isTerminal) return requested != null && requested == current
        if (current == JobState.PAUSED) {
            return requested == JobState.PAUSED ||
                requested == JobState.QUEUED ||
                requested == JobState.CANCELLED
        }
        return true
    }

    /**
     * Non-state updates (progress, title, speed) are only meaningful while a job is actively running or queued.
     */
    fun allowsMetadataUpdate(current: JobState): Boolean = !current.isTerminal && current != JobState.PAUSED
}
