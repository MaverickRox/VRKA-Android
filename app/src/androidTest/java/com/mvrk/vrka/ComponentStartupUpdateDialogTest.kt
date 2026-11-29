package com.mvrk.vrka

import android.content.Context
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.mvrk.vrka.ui.ComponentStartupUpdateDialog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ComponentStartupUpdateDialogTest {

    @get:Rule
    val composeRule = createComposeRule()

    private fun targetContext(): Context = InstrumentationRegistry.getInstrumentation().targetContext

    private fun sampleItems(count: Int): List<ComponentUpdateItem> = listOf(
        ComponentUpdateItem(
            id = ComponentUpdateManager.ID_YTDLP,
            name = "yt-dlp",
            currentVersion = "2026.01.01",
            targetVersion = "2026.02.14",
        ),
        ComponentUpdateItem(
            id = ComponentUpdateManager.ID_UBLOCK,
            name = "uBlock Origin",
            currentVersion = "1.61.0",
            targetVersion = "1.62.2",
        ),
        ComponentUpdateItem(
            id = "ffmpeg",
            name = "FFmpeg",
            currentVersion = "7.1.0",
            targetVersion = "7.1.1",
        ),
    ).take(count)

    @Test
    fun oneTwoAndThreeComponentUpdatesAtLargeFontScaleKeepAlignedBlocksAndClickableButtons() {
        val context = targetContext()
        val laterText = context.getString(R.string.btn_later)
        val updateNowText = context.getString(R.string.btn_update_now)
        val installedLabel = context.getString(R.string.component_installed_label)
        val newLabel = context.getString(R.string.component_new_label)

        var itemCount by mutableIntStateOf(1)
        var updated = 0
        var dismissed = 0

        composeRule.setContent {
            val baseDensity = LocalDensity.current
            val items = sampleItems(itemCount)
            CompositionLocalProvider(
                LocalContext provides context,
                LocalResources provides context.resources,
                LocalDensity provides Density(density = baseDensity.density, fontScale = 1.3f),
            ) {
                VrkaTheme {
                    ComponentStartupUpdateDialog(
                        dialogData = StartupUpdateDialogData(items),
                        componentStatuses = items.associate { item ->
                            item.id to ComponentStatus(
                                id = item.id,
                                name = item.name,
                                installedVersion = item.currentVersion,
                                latestVersion = item.targetVersion,
                                checkState = ComponentCheckState.UPDATE_AVAILABLE,
                            )
                        },
                        onUpdateNow = { updated++ },
                        onRetryComponent = {},
                        onDismiss = { dismissed++ },
                    )
                }
            }
        }

        for (count in listOf(1, 2, 3)) {
            itemCount = count
            composeRule.waitForIdle()
            val items = sampleItems(count)

            composeRule.onAllNodesWithText(installedLabel).assertCountEquals(count)
            composeRule.onAllNodesWithText(newLabel).assertCountEquals(count)
            items.forEach { item ->
                composeRule.onAllNodesWithText(item.name).onFirst().assertIsDisplayed()
            }

            val laterNode = composeRule.onNodeWithText(laterText)
            val updateNowNode = composeRule.onNodeWithText(updateNowText)
            laterNode.assertIsDisplayed().assertHasClickAction()
            updateNowNode.assertIsDisplayed().assertHasClickAction()

            val laterBounds = laterNode.getUnclippedBoundsInRoot()
            val updateBounds = updateNowNode.getUnclippedBoundsInRoot()
            assertTrue(
                "Action buttons must stay side-by-side without horizontal overlap",
                laterBounds.right <= updateBounds.left + Dp(1f),
            )

            updateNowNode.performClick()
            laterNode.performClick()
            assertEquals("count=$count update callback", count, updated)
            assertEquals("count=$count dismiss callback", count, dismissed)
        }
    }

    @Test
    fun failedComponentUpdateSurfacesErrorMessageAndRetryAction() {
        val context = targetContext()
        val retryText = context.getString(R.string.action_retry)
        val item = sampleItems(1).first()
        var retriedId: String? = null

        composeRule.setContent {
            CompositionLocalProvider(
                LocalContext provides context,
                LocalResources provides context.resources,
            ) {
                VrkaTheme {
                    ComponentStartupUpdateDialog(
                        dialogData = StartupUpdateDialogData(listOf(item)),
                        componentStatuses = mapOf(
                            item.id to ComponentStatus(
                                id = item.id,
                                name = item.name,
                                installedVersion = item.currentVersion,
                                latestVersion = item.targetVersion,
                                updateState = ComponentUpdateState.UPDATE_FAILED,
                                error = "Signature check failed",
                            ),
                        ),
                        onUpdateNow = {},
                        onRetryComponent = { retriedId = it },
                        onDismiss = {},
                    )
                }
            }
        }

        composeRule.onNodeWithText("Signature check failed").assertIsDisplayed()
        composeRule.onNodeWithText(retryText).assertIsDisplayed().assertHasClickAction().performClick()
        assertEquals(item.id, retriedId)
    }
}
