package com.mvrk.vrka

import android.content.Context
import android.content.res.Configuration
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.util.Locale
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Narrow-screen regression for Components status and action rows. German labels are the
 * longest shipped strings; at 288 dp of card content ("Update verfügbar: v2026.09.01" /
 * "yt-dlp aktualisieren") the update action sits on its own row below the version line so
 * neither status nor action clips.
 */
@RunWith(AndroidJUnit4::class)
class ComponentCardNarrowScreenTest {
    @get:Rule
    val composeRule = createComposeRule()

    private fun germanContext(): Context {
        val base = InstrumentationRegistry.getInstrumentation().targetContext
        val config = Configuration(base.resources.configuration).apply {
            setLocale(Locale.GERMANY)
        }
        return base.createConfigurationContext(config)
    }

    private fun component(
        checkState: ComponentCheckState = ComponentCheckState.UPDATE_AVAILABLE,
    ) = ComponentStatus(
        id = ComponentUpdateManager.ID_YTDLP,
        name = "yt-dlp",
        installedVersion = "2026.08.19",
        latestVersion = "2026.09.01",
        checkState = checkState,
    )

    private fun show(availableWidthDp: Int, comp: ComponentStatus = component()) {
        val context = germanContext()
        composeRule.setContent {
            CompositionLocalProvider(
                LocalContext provides context,
                LocalResources provides context.resources,
            ) {
                VrkaTheme {
                    Box(modifier = Modifier.width(availableWidthDp.dp)) {
                        SettingsGroupCard {
                            row {
                                ComponentStatusRow(comp = comp)
                            }
                            if (componentCardAction(comp) == ComponentCardAction.UPDATE) {
                                row {
                                    SettingsActionRow(
                                        title = stringResource(R.string.settings_action_update_component, comp.name),
                                        trailingText = comp.latestVersion,
                                        onClick = {},
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    @Test
    fun germanUpdateActionWrapsBelowTheVersionTextOnANarrowCard() {
        show(availableWidthDp = 288)

        composeRule.onNodeWithText("v2026.08.19").assertIsDisplayed()
        // The available version appears in the secondary text and in the status/trailing labels.
        composeRule.onAllNodesWithText("v2026.09.01", substring = true).assertCountEquals(2)
        composeRule.onAllNodesWithText("v2026.09.01", substring = true).onFirst().assertIsDisplayed()
        composeRule.onNodeWithText("yt-dlp aktualisieren").assertIsDisplayed()

        val installed = composeRule.onNodeWithText("v2026.08.19")
            .getUnclippedBoundsInRoot()
        val action = composeRule.onNodeWithText("yt-dlp aktualisieren")
            .getUnclippedBoundsInRoot()

        assertTrue(
            "The action must render below the version text instead of being squeezed beside it " +
                "(installed bottom ${installed.bottom}, action top ${action.top})",
            action.top >= installed.bottom,
        )
        assertTrue(
            "The action must stay inside the 288 dp card (right ${action.right})",
            action.right <= 288.dp,
        )
    }
}
