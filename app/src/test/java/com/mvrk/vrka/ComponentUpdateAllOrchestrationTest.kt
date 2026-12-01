package com.mvrk.vrka

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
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
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ComponentUpdateAllOrchestrationTest {

    private lateinit var context: Context

    @Before
    fun setup() {
        context = ApplicationProvider.getApplicationContext()
    }

    private fun awaitCondition(timeoutMs: Long = 5_000L, predicate: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (predicate()) return true
            Thread.sleep(15)
        }
        return predicate()
    }

    private fun ytdlp(
        installed: String = "2026.10.01",
        latest: String? = "2026.11.23",
        checkState: ComponentCheckState = ComponentCheckState.UPDATE_AVAILABLE,
        updateState: ComponentUpdateState = ComponentUpdateState.UPDATE_IDLE,
        isChannelSwitch: Boolean = false,
    ) = ComponentStatus(
        id = ComponentUpdateManager.ID_YTDLP,
        name = "yt-dlp",
        installedVersion = installed,
        latestVersion = latest,
        checkState = checkState,
        updateState = updateState,
        isChannelSwitch = isChannelSwitch,
    )

    private fun ublock(
        installed: String = "1.73.0",
        latest: String? = SecureComponentUpdater.BUNDLED_UBLOCK_VERSION,
        checkState: ComponentCheckState = ComponentCheckState.UPDATE_AVAILABLE,
        updateState: ComponentUpdateState = ComponentUpdateState.UPDATE_IDLE,
        sha: String? = SecureComponentUpdater.approvedExtensionSha256(
            ComponentUpdateManager.ID_UBLOCK,
            SecureComponentUpdater.BUNDLED_UBLOCK_VERSION,
        ),
        url: String? = "https://addons.mozilla.org/firefox/downloads/file/1234/ublock.xpi",
    ) = ComponentStatus(
        id = ComponentUpdateManager.ID_UBLOCK,
        name = "uBlock Origin",
        installedVersion = installed,
        latestVersion = latest,
        checkState = checkState,
        updateState = updateState,
        downloadUrl = url,
        expectedSha256 = sha,
    )

    @Test
    fun noCheckPerformedDisablesUpdateAllWithExplanationAndRunsNothing() {
        val calls = AtomicInteger(0)
        val manager = ComponentUpdateManager.createForTesting(context) { _, _, _, _, _, _, _ ->
            calls.incrementAndGet()
            ComponentUpdateStepResult.Succeeded("2026.11.23")
        }
        manager.seedComponentsForTest(
            mapOf(
                ComponentUpdateManager.ID_YTDLP to ytdlp(latest = null, checkState = ComponentCheckState.CHECK_IDLE),
                ComponentUpdateManager.ID_UBLOCK to ublock(latest = null, checkState = ComponentCheckState.CHECK_IDLE),
            ),
        )

        val uiState = resolveUpdateAllUiState(manager.components.value, manager.batchState.value, manager.batchUpdateResult.value)
        assertFalse(uiState.enabled)
        assertEquals(UpdateAllUiAvailability.NEED_CHECK_FIRST, uiState.availability)
        val statusText = resolveComponentsFooterStatus(context, uiState, manager.components.value)
        assertEquals(context.getString(R.string.update_all_need_check), statusText.text)

        manager.applyAllUpdates()
        assertEquals(0, calls.get())
        assertEquals(BatchOperationState.IDLE, manager.batchState.value)
    }

    @Test
    fun checkedUpToDateDisablesUpdateAllWithExplanationAndNeverReinstalls() {
        val calls = AtomicInteger(0)
        val manager = ComponentUpdateManager.createForTesting(context) { _, _, _, _, _, _, _ ->
            calls.incrementAndGet()
            ComponentUpdateStepResult.Succeeded("2026.10.01")
        }
        manager.seedComponentsForTest(
            mapOf(
                ComponentUpdateManager.ID_YTDLP to ytdlp(installed = "2026.10.01", latest = "2026.10.01", checkState = ComponentCheckState.UP_TO_DATE),
                ComponentUpdateManager.ID_UBLOCK to ublock(installed = SecureComponentUpdater.BUNDLED_UBLOCK_VERSION, latest = SecureComponentUpdater.BUNDLED_UBLOCK_VERSION, checkState = ComponentCheckState.UP_TO_DATE),
            ),
        )

        val uiState = resolveUpdateAllUiState(manager.components.value, manager.batchState.value, manager.batchUpdateResult.value)
        assertFalse(uiState.enabled)
        assertEquals(UpdateAllUiAvailability.ALL_UP_TO_DATE, uiState.availability)
        val statusText = resolveComponentsFooterStatus(context, uiState, manager.components.value)
        assertEquals(context.getString(R.string.update_all_up_to_date), statusText.text)

        manager.applyAllUpdates()
        assertEquals(0, calls.get())
    }

    @Test
    fun oneEligibleUpdateRunsOnlyThatComponent() {
        val executedIds = CopyOnWriteArrayList<String>()
        val manager = ComponentUpdateManager.createForTesting(context) { id, targetVer, _, _, _, _, _ ->
            executedIds.add(id)
            ComponentUpdateStepResult.Succeeded(targetVer)
        }
        manager.seedComponentsForTest(
            mapOf(
                ComponentUpdateManager.ID_YTDLP to ytdlp(installed = "2026.10.01", latest = "2026.11.23", checkState = ComponentCheckState.UPDATE_AVAILABLE),
                ComponentUpdateManager.ID_UBLOCK to ublock(installed = SecureComponentUpdater.BUNDLED_UBLOCK_VERSION, latest = SecureComponentUpdater.BUNDLED_UBLOCK_VERSION, checkState = ComponentCheckState.UP_TO_DATE),
            ),
        )

        val initialUi = resolveUpdateAllUiState(manager.components.value, manager.batchState.value)
        assertTrue(initialUi.enabled)
        assertEquals(listOf(ComponentUpdateManager.ID_YTDLP), initialUi.eligibleIds)

        manager.applyAllUpdates(channel = UpdatePreference.NIGHTLY, wifiOnly = true)
        assertTrue(awaitCondition { manager.batchState.value == BatchOperationState.COMPLETED })

        assertEquals(listOf(ComponentUpdateManager.ID_YTDLP), executedIds.toList())
        assertEquals(ComponentCheckState.UP_TO_DATE, manager.components.value[ComponentUpdateManager.ID_YTDLP]?.checkState)
        assertEquals("2026.11.23", manager.components.value[ComponentUpdateManager.ID_YTDLP]?.installedVersion)
        assertNotNull(manager.batchUpdateResult.value)
        assertEquals(listOf(ComponentUpdateManager.ID_YTDLP), manager.batchUpdateResult.value?.updatedIds)
        assertTrue(manager.batchUpdateResult.value?.failedIds.isNullOrEmpty())
    }

    @Test
    fun bothEligibleRunStrictlySequentiallyPassingChannelAndVerificationMetadata() {
        val events = CopyOnWriteArrayList<String>()
        val activeConcurrency = AtomicInteger(0)
        val maxConcurrency = AtomicInteger(0)
        val recordedChannels = CopyOnWriteArrayList<UpdatePreference>()
        val recordedShas = CopyOnWriteArrayList<String?>()

        val manager = ComponentUpdateManager.createForTesting(context) { id, targetVer, _, channel, downloadUrl, sha, _ ->
            val current = activeConcurrency.incrementAndGet()
            maxConcurrency.updateAndGet { prev -> maxOf(prev, current) }
            events.add("start:$id")
            recordedChannels.add(channel)
            recordedShas.add(sha)
            delay(25)
            events.add("end:$id")
            activeConcurrency.decrementAndGet()
            if (id == ComponentUpdateManager.ID_UBLOCK) {
                assertFalse(downloadUrl.isNullOrBlank())
                assertFalse(sha.isNullOrBlank())
            }
            ComponentUpdateStepResult.Succeeded(targetVer)
        }

        val expectedUblockSha = SecureComponentUpdater.approvedExtensionSha256(
            ComponentUpdateManager.ID_UBLOCK,
            SecureComponentUpdater.BUNDLED_UBLOCK_VERSION,
        )!!
        manager.seedComponentsForTest(
            mapOf(
                ComponentUpdateManager.ID_YTDLP to ytdlp(installed = "2026.10.01", latest = "2026.11.23", checkState = ComponentCheckState.UPDATE_AVAILABLE),
                ComponentUpdateManager.ID_UBLOCK to ublock(installed = "1.73.0", latest = SecureComponentUpdater.BUNDLED_UBLOCK_VERSION, checkState = ComponentCheckState.UPDATE_AVAILABLE, sha = expectedUblockSha),
            ),
        )

        manager.applyAllUpdates(channel = UpdatePreference.NIGHTLY, wifiOnly = true)
        assertTrue(awaitCondition { manager.batchState.value == BatchOperationState.COMPLETED })

        assertEquals(1, maxConcurrency.get())
        assertEquals(listOf("start:ytdlp", "end:ytdlp", "start:ublock", "end:ublock"), events.toList())
        assertEquals(listOf(UpdatePreference.NIGHTLY, UpdatePreference.NIGHTLY), recordedChannels.toList())
        assertEquals(listOf(null, expectedUblockSha), recordedShas.toList())

        val doneUi = resolveUpdateAllUiState(manager.components.value, manager.batchState.value, manager.batchUpdateResult.value)
        assertFalse(doneUi.enabled)
        assertEquals(UpdateAllUiAvailability.ALL_UP_TO_DATE, doneUi.availability)
        val doneFooter = resolveComponentsFooterStatus(context, doneUi, manager.components.value)
        assertEquals(ComponentsFooterTone.OK, doneFooter.tone)
        assertTrue(doneFooter.text.contains("yt-dlp") && doneFooter.text.contains("uBlock Origin"))
    }

    @Test
    fun partialFailureReportsBothComponentsHonestlyAndRetrySkipsUpdatedComponent() {
        val executedIds = CopyOnWriteArrayList<String>()
        var failUblock = true
        val manager = ComponentUpdateManager.createForTesting(context) { id, targetVer, _, _, _, _, _ ->
            executedIds.add(id)
            if (id == ComponentUpdateManager.ID_UBLOCK && failUblock) {
                ComponentUpdateStepResult.Failed("Checksum mismatch")
            } else {
                ComponentUpdateStepResult.Succeeded(targetVer)
            }
        }
        manager.seedComponentsForTest(
            mapOf(
                ComponentUpdateManager.ID_YTDLP to ytdlp(installed = "2026.10.01", latest = "2026.11.23", checkState = ComponentCheckState.UPDATE_AVAILABLE),
                ComponentUpdateManager.ID_UBLOCK to ublock(installed = "1.73.0", latest = SecureComponentUpdater.BUNDLED_UBLOCK_VERSION, checkState = ComponentCheckState.UPDATE_AVAILABLE),
            ),
        )

        manager.applyAllUpdates()
        assertTrue(awaitCondition { manager.batchState.value == BatchOperationState.FAILED })

        val batch = manager.batchUpdateResult.value!!
        assertTrue(batch.isPartialFailure)
        assertEquals(listOf(ComponentUpdateManager.ID_YTDLP), batch.updatedIds)
        assertEquals(listOf(ComponentUpdateManager.ID_UBLOCK), batch.failedIds)
        assertEquals(ComponentUpdateState.UPDATE_SUCCESS, manager.components.value[ComponentUpdateManager.ID_YTDLP]?.updateState)
        assertEquals(ComponentCheckState.UP_TO_DATE, manager.components.value[ComponentUpdateManager.ID_YTDLP]?.checkState)
        assertEquals(ComponentUpdateState.UPDATE_FAILED, manager.components.value[ComponentUpdateManager.ID_UBLOCK]?.updateState)
        assertEquals(ComponentCheckState.UPDATE_AVAILABLE, manager.components.value[ComponentUpdateManager.ID_UBLOCK]?.checkState)

        val partialUi = resolveUpdateAllUiState(manager.components.value, manager.batchState.value, batch)
        assertTrue("Remaining failed update keeps Update All enabled for retry", partialUi.enabled)
        assertEquals(listOf(ComponentUpdateManager.ID_UBLOCK), partialUi.eligibleIds)
        val footer = resolveComponentsFooterStatus(context, partialUi, manager.components.value)
        assertEquals(ComponentsFooterTone.WARNING, footer.tone)
        assertTrue(footer.text.contains("yt-dlp") && footer.text.contains("uBlock Origin"))

        // Second Update All retries ONLY uBlock and never reinstalls already-updated yt-dlp
        failUblock = false
        executedIds.clear()
        manager.applyAllUpdates()
        assertTrue(awaitCondition { manager.batchState.value == BatchOperationState.COMPLETED })
        assertEquals(listOf(ComponentUpdateManager.ID_UBLOCK), executedIds.toList())
    }

    @Test
    fun rapidRepeatedTapsAndConcurrentCheckDoNotDuplicateWork() {
        val gate = CompletableDeferred<Unit>()
        val started = AtomicInteger(0)
        val manager = ComponentUpdateManager.createForTesting(context) { id, targetVer, _, _, _, _, _ ->
            started.incrementAndGet()
            gate.await()
            ComponentUpdateStepResult.Succeeded(targetVer)
        }
        manager.seedComponentsForTest(
            mapOf(
                ComponentUpdateManager.ID_YTDLP to ytdlp(installed = "2026.10.01", latest = "2026.11.23", checkState = ComponentCheckState.UPDATE_AVAILABLE),
                ComponentUpdateManager.ID_UBLOCK to ublock(installed = SecureComponentUpdater.BUNDLED_UBLOCK_VERSION, latest = SecureComponentUpdater.BUNDLED_UBLOCK_VERSION, checkState = ComponentCheckState.UP_TO_DATE),
            ),
        )

        repeat(5) { manager.applyAllUpdates() }
        // Concurrent check and single apply during active batch must be ignored cleanly.
        manager.checkAllUpdates()
        manager.checkUpdate(ComponentUpdateManager.ID_YTDLP)
        manager.applyUpdate(ComponentUpdateManager.ID_YTDLP)

        assertTrue(awaitCondition { started.get() == 1 })
        Thread.sleep(60)
        assertEquals(1, started.get())
        assertEquals(BatchOperationState.UPDATING, manager.batchState.value)

        // State remains accurate while UI reads it across "navigation away and back"
        val midFlightUi = resolveUpdateAllUiState(manager.components.value, manager.batchState.value, manager.batchUpdateResult.value)
        assertEquals(UpdateAllUiAvailability.UPDATING, midFlightUi.availability)
        assertFalse(midFlightUi.enabled)

        gate.complete(Unit)
        assertTrue(awaitCondition { manager.batchState.value == BatchOperationState.COMPLETED })
        assertEquals(1, started.get())
        assertNull(manager.batchUpdateResult.value?.failures?.get(ComponentUpdateManager.ID_YTDLP))
    }

    @Test
    fun geckoViewAndFfmpegAreNeverTreatedAsUpdatable() {
        assertFalse(ComponentUpdateManager.UPDATABLE_COMPONENT_IDS.contains("geckoview"))
        assertFalse(ComponentUpdateManager.UPDATABLE_COMPONENT_IDS.contains("ffmpeg"))
        val fakeGecko = ComponentStatus(
            id = "geckoview",
            name = "GeckoView",
            installedVersion = "161.0.20261118180411",
            latestVersion = "162.0.0",
            checkState = ComponentCheckState.UPDATE_AVAILABLE,
        )
        val fakeFfmpeg = ComponentStatus(
            id = "ffmpeg",
            name = "FFmpeg",
            installedVersion = "7.1.1",
            latestVersion = "7.2.0",
            checkState = ComponentCheckState.UPDATE_AVAILABLE,
        )
        assertFalse(isComponentEligibleForBatchUpdate(fakeGecko))
        assertFalse(isComponentEligibleForBatchUpdate(fakeFfmpeg))
    }

    @Test
    fun footerButtonsStackCleanlyWhenCombinedWidthExceedsAvailableSpace() {
        assertFalse(shouldStackComponentFooterActions(120, 90, 36, 10, 292))
        assertTrue(shouldStackComponentFooterActions(120, 90, 36, 10, 291))
    }
}
