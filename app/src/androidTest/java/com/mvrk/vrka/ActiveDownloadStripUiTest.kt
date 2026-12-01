package com.mvrk.vrka

import android.content.Context
import android.content.res.Configuration
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.delay
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.Locale

@RunWith(AndroidJUnit4::class)
class ActiveDownloadStripUiTest {

    @get:Rule
    val composeRule = createComposeRule()

    private fun job(
        id: String = "job-1",
        title: String = "Test Video",
        state: JobState = JobState.DOWNLOADING,
        progress: Float = 25f,
    ) = DownloadJob(
        id = id,
        request = DownloadRequest(url = "https://example.com/$id", mode = MediaMode.VIDEO),
        title = title,
        state = state,
        progress = progress,
        speed = "1.5 MiB/s",
        downloadedBytes = (progress * 100).toLong(),
        reportedTotalBytes = 10_000L,
    )

    @Composable
    private fun StripHarness(
        destination: VrkaDestination,
        jobs: List<DownloadJob>,
        controller: TransientDownloadStripController,
        onOpenQueue: () -> Unit = {},
    ) {
        val active = remember(jobs) { selectStripActiveJobs(jobs) }
        val signature = remember(jobs) { jobs.map { it.id to it.state } }
        val primary = active.firstOrNull()
        LaunchedEffect(destination, signature) {
            controller.onSnapshot(destination, jobs)
        }
        val isQueue = destination == VrkaDestination.QUEUE
        val hasActive = active.isNotEmpty()
        val vis = controller.visible
        val epoch = controller.revealEpoch
        LaunchedEffect(vis, epoch, isQueue, hasActive) {
            if (!vis || isQueue || !hasActive) return@LaunchedEffect
            val rem = controller.remainingTimeoutMs(epoch)
            if (rem <= 0L) {
                controller.onTimeoutElapsed(epoch)
            } else {
                delay(rem)
                controller.onTimeoutElapsed(epoch)
            }
        }
        Column(modifier = Modifier.fillMaxWidth()) {
            AnimatedVisibility(
                visible = vis && primary != null && !isQueue,
                enter = fadeIn(tween(1)),
                exit = fadeOut(tween(1)),
            ) {
                if (primary != null) {
                    ActiveDownloadStrip(
                        job = primary,
                        activeJobs = active,
                        onClick = onOpenQueue,
                        onDismiss = { controller.onUserDismiss() },
                    )
                }
            }
        }
    }

    @Test
    fun composeStripTimesOutAtFiveSecondsDespiteContinuousProgressUpdatesAndSupportsTapDismiss() {
        composeRule.mainClock.autoAdvance = false
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val destState = mutableStateOf(VrkaDestination.QUEUE)
        val jobsState = mutableStateOf(listOf(job(progress = 10f)))
        var openedQueueCount = 0

        lateinit var controller: TransientDownloadStripController
        composeRule.setContent {
            controller = remember { TransientDownloadStripController(clock = { 10_000L + composeRule.mainClock.currentTime }) }
            VrkaTheme {
                StripHarness(
                    destination = destState.value,
                    jobs = jobsState.value,
                    controller = controller,
                    onOpenQueue = { openedQueueCount++ },
                )
            }
        }

        composeRule.mainClock.advanceTimeBy(100)
        composeRule.onAllNodesWithText("Test Video").assertCountEquals(0)

        // Move Queue -> Settings
        destState.value = VrkaDestination.SETTINGS
        composeRule.mainClock.advanceTimeBy(50)
        composeRule.onNodeWithText("Test Video").assertIsDisplayed()

        // Continuous progress updates over 4.7s must not extend visibility past 5s
        repeat(15) { step ->
            jobsState.value = listOf(job(progress = 15f + step * 5f))
            composeRule.mainClock.advanceTimeBy(300)
        }
        composeRule.onNodeWithText("Test Video").assertIsDisplayed()

        // Cross 5,000 ms boundary -> strip hides automatically
        composeRule.mainClock.advanceTimeBy(600)
        composeRule.onAllNodesWithText("Test Video").assertCountEquals(0)

        // Switching Settings -> Download does not re-show timed-out strip
        destState.value = VrkaDestination.DOWNLOAD
        composeRule.mainClock.advanceTimeBy(200)
        composeRule.onAllNodesWithText("Test Video").assertCountEquals(0)

        // New job started on Download re-shows strip cleanly
        jobsState.value = listOf(job(id = "job-1", title = "A"), job(id = "job-2", title = "B"))
        composeRule.mainClock.advanceTimeBy(100)
        val aggTitle = context.getString(R.string.notification_queue_title, 2)
        composeRule.onNodeWithText(aggTitle).assertIsDisplayed()
        composeRule.onNodeWithText(aggTitle).performClick()
        assertEquals(1, openedQueueCount)

        // Clicking dismiss hides strip without mutating jobsState
        composeRule.onNodeWithContentDescription(context.getString(R.string.cd_dismiss_download_strip)).performClick()
        composeRule.mainClock.advanceTimeBy(100)
        composeRule.onAllNodesWithText(aggTitle).assertCountEquals(0)
        assertTrue(jobsState.value.all { it.state == JobState.DOWNLOADING })
    }

    @Test
    fun lightThemeAndRtlAggregateStripRendersSingleCardAtLargeFontScale() {
        val base = InstrumentationRegistry.getInstrumentation().targetContext
        val config = Configuration(base.resources.configuration).apply {
            fontScale = 1.3f
            setLocale(Locale.forLanguageTag("ar"))
        }
        val localized: Context = base.createConfigurationContext(config)
        composeRule.setContent {
            val baseDensity = LocalDensity.current
            CompositionLocalProvider(
                LocalContext provides localized,
                LocalResources provides localized.resources,
                LocalDensity provides Density(baseDensity.density, fontScale = 1.3f),
                LocalLayoutDirection provides LayoutDirection.Rtl,
            ) {
                VrkaTheme(themeMode = ThemeMode.LIGHT, amoled = false, fontPreference = FontPreference.VRKA_FONT) {
                    val active = listOf(job(id = "1", progress = 40f), job(id = "2", progress = 60f))
                    ActiveDownloadStrip(
                        job = active.first(),
                        activeJobs = active,
                        onClick = {},
                        onDismiss = {},
                    )
                }
            }
        }
        composeRule.onNodeWithText(localized.getString(R.string.notification_queue_title, 2)).assertIsDisplayed()
        composeRule.onNodeWithContentDescription(localized.getString(R.string.cd_dismiss_download_strip)).assertIsDisplayed()
    }
}
