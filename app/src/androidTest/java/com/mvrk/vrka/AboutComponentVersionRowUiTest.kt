package com.mvrk.vrka

import android.content.Context
import android.content.res.Configuration
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.Locale

@RunWith(AndroidJUnit4::class)
class AboutComponentVersionRowUiTest {

    @get:Rule
    val composeRule = createComposeRule()

    private fun renderComponentVersionRows(
        widthDp: Int,
        fontScale: Float,
        layoutDirection: LayoutDirection = LayoutDirection.Ltr,
        themeMode: ThemeMode = ThemeMode.DARK,
        amoled: Boolean = true,
        geckoVersion: String = BuildConfig.GECKOVIEW_VERSION,
    ) {
        val base = InstrumentationRegistry.getInstrumentation().targetContext
        val config = Configuration(base.resources.configuration).apply {
            this.fontScale = fontScale
            if (layoutDirection == LayoutDirection.Rtl) {
                setLocale(Locale.forLanguageTag("ar"))
            }
        }
        val localizedContext: Context = base.createConfigurationContext(config)
        composeRule.setContent {
            val baseDensity = LocalDensity.current
            CompositionLocalProvider(
                LocalContext provides localizedContext,
                LocalResources provides localizedContext.resources,
                LocalDensity provides Density(baseDensity.density, fontScale = fontScale),
                LocalLayoutDirection provides layoutDirection,
            ) {
                VrkaTheme(themeMode = themeMode, amoled = amoled, fontPreference = FontPreference.VRKA_FONT) {
                    Box(modifier = Modifier.width(widthDp.dp)) {
                        SettingsGroupCard {
                            row { SettingsInfoRow(title = "yt-dlp", value = "2026.11.23", isValueMono = true) }
                            row { SettingsInfoRow(title = "uBlock Origin", value = "v1.74.0", isValueMono = true) }
                            row { SettingsInfoRow(title = "GeckoView", value = geckoVersion, isValueMono = true) }
                            row { SettingsInfoRow(title = "FFmpeg", value = "7.1.1", isValueMono = true) }
                        }
                    }
                }
            }
        }
    }

    private fun textLayoutFor(text: String): TextLayoutResult {
        val node = composeRule.onNodeWithText(text).fetchSemanticsNode()
        val action = node.config[SemanticsActions.GetTextLayoutResult]
        val results = mutableListOf<TextLayoutResult>()
        action.action?.invoke(results)
        return results.first()
    }

    @Test
    fun geckoViewStaysSingleIntactLineAndFullVersionDisplaysWithoutTruncationAcrossScales() {
        val geckoVersion = BuildConfig.GECKOVIEW_VERSION
        for (scale in listOf(1.0f, 1.15f, 1.3f)) {
            renderComponentVersionRows(widthDp = 320, fontScale = scale, geckoVersion = geckoVersion)

            composeRule.onNodeWithText("GeckoView").assertIsDisplayed()
            composeRule.onNodeWithText(geckoVersion).assertIsDisplayed()

            val geckoLabelLayout = textLayoutFor("GeckoView")
            assertEquals("GeckoView must never split across lines at scale=$scale", 1, geckoLabelLayout.lineCount)
            assertFalse("GeckoView must never overflow at scale=$scale", geckoLabelLayout.hasVisualOverflow)

            val geckoValLayout = textLayoutFor(geckoVersion)
            assertFalse("Full GeckoView version must never truncate/ellipsize at scale=$scale", geckoValLayout.hasVisualOverflow)

            val labelBounds = composeRule.onNodeWithText("GeckoView").getUnclippedBoundsInRoot()
            val valueBounds = composeRule.onNodeWithText(geckoVersion).getUnclippedBoundsInRoot()
            assertTrue(
                "GeckoView label and version must never overlap (label=$labelBounds value=$valueBounds)",
                valueBounds.top >= labelBounds.bottom || valueBounds.left >= labelBounds.right,
            )

            // Short versions remain compact two-column when width suffices
            val ffmpegLabelBounds = composeRule.onNodeWithText("FFmpeg").getUnclippedBoundsInRoot()
            val ffmpegValBounds = composeRule.onNodeWithText("7.1.1").getUnclippedBoundsInRoot()
            assertTrue(
                "FFmpeg + 7.1.1 should stay side-by-side in two-column row at width=320 scale=$scale",
                ffmpegValBounds.left >= ffmpegLabelBounds.right,
            )
        }
    }

    @Test
    fun rtlAndLightThemeRenderIntactStackedGeckoViewWithoutOverlap() {
        val geckoVersion = BuildConfig.GECKOVIEW_VERSION
        renderComponentVersionRows(
            widthDp = 288,
            fontScale = 1.3f,
            layoutDirection = LayoutDirection.Rtl,
            themeMode = ThemeMode.LIGHT,
            amoled = false,
            geckoVersion = geckoVersion,
        )

        composeRule.onNodeWithText("GeckoView").assertIsDisplayed()
        composeRule.onNodeWithText(geckoVersion).assertIsDisplayed()
        assertEquals(1, textLayoutFor("GeckoView").lineCount)
        assertFalse(textLayoutFor(geckoVersion).hasVisualOverflow)

        val labelBounds = composeRule.onNodeWithText("GeckoView").getUnclippedBoundsInRoot()
        val valueBounds = composeRule.onNodeWithText(geckoVersion).getUnclippedBoundsInRoot()
        assertTrue(valueBounds.top >= labelBounds.bottom)
        assertTrue(valueBounds.right <= 288.dp)
    }
}
