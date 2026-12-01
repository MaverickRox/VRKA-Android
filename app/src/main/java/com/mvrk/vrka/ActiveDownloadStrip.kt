package com.mvrk.vrka

import android.os.SystemClock
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

internal const val ACTIVE_DOWNLOAD_STRIP_DURATION_MS = 5_000L

internal fun selectStripActiveJobs(jobs: List<DownloadJob>): List<DownloadJob> =
    jobs.filter { !it.state.isTerminal && it.state != JobState.PAUSED }

internal data class SavedTransientStripSnapshot(
    val visible: Boolean,
    val revealEpoch: Long,
    val deadlineElapsedMs: Long,
    val dismissedOrTimedOutEpoch: Long,
    val lastDestinationName: String?,
    val trackedActiveIds: List<String>,
    val initialized: Boolean,
)

/**
 * Lifecycle-safe visibility controller for the transient active-download banner.
 *
 * Shows for [durationMs] (5,000 ms) only when leaving Queue with active downloads or when a
 * new active download starts/resumes while already off Queue. Progress, speed, byte ticks, and
 * switching between two non-Queue tabs never restart or extend the timer.
 */
internal class TransientDownloadStripController(
    private val durationMs: Long = ACTIVE_DOWNLOAD_STRIP_DURATION_MS,
    private val clock: () -> Long = { SystemClock.elapsedRealtime() },
    initialState: SavedTransientStripSnapshot? = null,
) {
    var visible by mutableStateOf(initialState?.visible ?: false)
        private set

    var revealEpoch by mutableLongStateOf(initialState?.revealEpoch ?: 0L)
        private set

    private var deadlineElapsedMs: Long = initialState?.deadlineElapsedMs ?: 0L
    private var dismissedOrTimedOutEpoch: Long = initialState?.dismissedOrTimedOutEpoch ?: -1L
    private var lastDestination: VrkaDestination? = initialState?.lastDestinationName?.let { name ->
        runCatching { VrkaDestination.valueOf(name) }.getOrNull()
    }
    private var trackedActiveIds: Set<String> = initialState?.trackedActiveIds?.toSet() ?: emptySet()
    private var initialized: Boolean = initialState?.initialized ?: false

    fun onSnapshot(
        destination: VrkaDestination,
        jobs: List<DownloadJob>,
    ) {
        val activeJobs = selectStripActiveJobs(jobs)
        val currentIds = activeJobs.mapTo(LinkedHashSet()) { it.id }

        if (activeJobs.isEmpty()) {
            visible = false
            deadlineElapsedMs = 0L
            lastDestination = destination
            trackedActiveIds = emptySet()
            initialized = true
            return
        }

        if (destination == VrkaDestination.QUEUE) {
            visible = false
            deadlineElapsedMs = 0L
            lastDestination = VrkaDestination.QUEUE
            trackedActiveIds = currentIds
            initialized = true
            return
        }

        val leftQueue = initialized && lastDestination == VrkaDestination.QUEUE
        val hasNewOrResumedJob = currentIds.any { it !in trackedActiveIds }
        if (leftQueue || hasNewOrResumedJob) {
            revealEpoch += 1L
            visible = true
            deadlineElapsedMs = clock() + durationMs
        }

        lastDestination = destination
        trackedActiveIds = currentIds
        initialized = true
    }

    fun onUserDismiss() {
        visible = false
        deadlineElapsedMs = 0L
        dismissedOrTimedOutEpoch = revealEpoch
    }

    fun onTimeoutElapsed(capturedEpoch: Long) {
        if (capturedEpoch == revealEpoch) {
            visible = false
            deadlineElapsedMs = 0L
            dismissedOrTimedOutEpoch = capturedEpoch
        }
    }

    fun remainingTimeoutMs(capturedEpoch: Long): Long {
        if (!visible || capturedEpoch != revealEpoch || dismissedOrTimedOutEpoch == capturedEpoch) {
            return 0L
        }
        return (deadlineElapsedMs - clock()).coerceIn(0L, durationMs)
    }

    fun snapshot(): SavedTransientStripSnapshot = SavedTransientStripSnapshot(
        visible = visible,
        revealEpoch = revealEpoch,
        deadlineElapsedMs = deadlineElapsedMs,
        dismissedOrTimedOutEpoch = dismissedOrTimedOutEpoch,
        lastDestinationName = lastDestination?.name,
        trackedActiveIds = trackedActiveIds.toList(),
        initialized = initialized,
    )
}

internal val TransientDownloadStripSaver: Saver<TransientDownloadStripController, Any> = listSaver(
    save = { controller ->
        val snap = controller.snapshot()
        listOf(
            snap.visible,
            snap.revealEpoch,
            snap.deadlineElapsedMs,
            snap.dismissedOrTimedOutEpoch,
            snap.lastDestinationName,
            ArrayList(snap.trackedActiveIds),
            snap.initialized,
        )
    },
    restore = { list ->
        @Suppress("UNCHECKED_CAST")
        TransientDownloadStripController(
            initialState = SavedTransientStripSnapshot(
                visible = list[0] as Boolean,
                revealEpoch = (list[1] as Number).toLong(),
                deadlineElapsedMs = (list[2] as Number).toLong(),
                dismissedOrTimedOutEpoch = (list[3] as Number).toLong(),
                lastDestinationName = list[4] as String?,
                trackedActiveIds = list[5] as List<String>,
                initialized = list[6] as Boolean,
            ),
        )
    },
)

@Composable
internal fun ActiveDownloadStrip(
    job: DownloadJob,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    activeJobs: List<DownloadJob> = listOf(job),
    onDismiss: (() -> Unit)? = null,
) {
    val colors = LocalVrkaColors.current
    val stripGlassTint = VrkaTokens.SurfaceFloatingNav
    val stripBorder = VrkaTokens.BorderActive.copy(alpha = 0.5f)
    val stripContext = LocalContext.current

    val effectiveJobs = activeJobs.ifEmpty { listOf(job) }
    val activeCount = effectiveJobs.size
    val isAggregated = activeCount > 1
    val aggregatedPercent = if (isAggregated) DownloadNotifications.queueAggregatePercent(effectiveJobs) else null
    val headlineText = if (isAggregated) {
        stringResource(R.string.notification_queue_title, activeCount)
    } else {
        job.title.ifBlank { stringResource(R.string.active_download_title) }
    }
    val statusText = jobStatusLabel(stripContext, job)
    val openQueueActionDesc = stringResource(R.string.btn_open_queue)

    Box(
        modifier = modifier
            .fillMaxWidth()
            .shadow(if (colors.isLight) 8.dp else 12.dp, RoundedCornerShape(20.dp))
            .vrkaGlass(
                shape = RoundedCornerShape(20.dp),
                blurRadius = 16.dp,
                tintColor = stripGlassTint,
                highlightAlpha = if (colors.isLight) 0.40f else 0.28f,
                borderColor = stripBorder,
            )
            .semantics {
                stateDescription = "$headlineText · $statusText"
                contentDescription = "$headlineText, $statusText. $openQueueActionDesc"
            }
            .clip(RoundedCornerShape(20.dp))
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onClick,
            ),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Surface(
                    shape = CircleShape,
                    color = VrkaTokens.AccentContainer,
                    border = BorderStroke(1.dp, VrkaTokens.BorderActive),
                    modifier = Modifier.size(34.dp),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            painter = painterResource(R.drawable.ic_download),
                            contentDescription = null,
                            tint = VrkaTokens.AccentLight,
                            modifier = Modifier.size(17.dp),
                        )
                    }
                }

                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = headlineText,
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.Bold,
                        color = VrkaTokens.TextPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    val isIndeterminateSingle =
                        !isAggregated && job.state == JobState.POSTPROCESSING && !isDeterminatePostProcessing(job)
                    val isIndeterminate = if (isAggregated) aggregatedPercent == null else isIndeterminateSingle
                    val percentValue = if (isAggregated) aggregatedPercent else job.progress.toInt()
                    Row(
                        modifier = Modifier.padding(top = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = statusText,
                            style = MaterialTheme.typography.labelSmall,
                            color = VrkaTokens.AccentLight,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        if (!isIndeterminate && percentValue != null) {
                            Text(
                                text = "•",
                                style = MaterialTheme.typography.labelSmall,
                                color = VrkaTokens.TextTertiary,
                            )
                            Text(
                                text = if (!isAggregated && job.speed.isNotBlank()) {
                                    "$percentValue%  (${job.speed})"
                                } else {
                                    "$percentValue%"
                                },
                                fontFamily = VrkaMonoFamily,
                                fontSize = 11.sp,
                                color = VrkaTokens.TextSecondary,
                                maxLines = 1,
                                // The bar's range semantics already announce progress. Keep
                                // speed available without repeating the percentage.
                                modifier = Modifier.clearAndSetSemantics {
                                    if (!isAggregated && job.speed.isNotBlank()) contentDescription = job.speed
                                },
                            )
                        }
                    }
                    if (!isAggregated) {
                        (savingProgressBytesLabel(stripContext, job)
                            ?: downloadSizeLabel(stripContext, job))?.let { size ->
                            Text(
                                text = size,
                                fontFamily = VrkaMonoFamily,
                                fontSize = 10.sp,
                                color = VrkaTokens.TextTertiary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.padding(top = 1.dp),
                            )
                        }
                    }
                }

                if (onDismiss != null) {
                    Box(
                        modifier = Modifier
                            .defaultMinSize(minWidth = 36.dp, minHeight = 36.dp)
                            .clip(CircleShape)
                            .vrkaClickable(
                                shape = CircleShape,
                                onClick = onDismiss,
                            ),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_close),
                            contentDescription = stringResource(R.string.cd_dismiss_download_strip),
                            tint = VrkaTokens.TextSecondary,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                }
            }

            if (isAggregated || job.state == JobState.DOWNLOADING || job.state == JobState.POSTPROCESSING) {
                val isIndeterminate = if (isAggregated) {
                    aggregatedPercent == null
                } else {
                    job.state == JobState.POSTPROCESSING && !isDeterminatePostProcessing(job)
                }
                val barFraction = when {
                    isIndeterminate -> 0f
                    isAggregated -> (aggregatedPercent ?: 0) / 100f
                    else -> job.progress / 100f
                }
                VrkaGlowProgressBar(
                    progress = barFraction,
                    contentDescription = stringResource(R.string.progress_accessibility_label),
                    trackHeight = 3.dp,
                    indeterminate = isIndeterminate,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 8.dp),
                )
            }
        }
    }
}
