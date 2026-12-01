package com.mvrk.vrka

import android.app.Application
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import com.mvrk.vrka.ui.parseMarkdownToAnnotatedString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class UiThemeAndPolishAuditTest {

    private fun resolveSourceRoot(): File {
        val candidates = listOf(
            File("src/main"),
            File("app/src/main"),
        )
        return candidates.first { it.isDirectory }
    }

    private fun contrastRatio(foreground: Color, background: Color): Float {
        val l1 = foreground.luminance()
        val l2 = background.luminance()
        val lighter = maxOf(l1, l2)
        val darker = minOf(l1, l2)
        return (lighter + 0.05f) / (darker + 0.05f)
    }

    @Test
    fun lightDarkAndAmoledPalettesMeetWcagContrastForTextAndButtons() {
        val palettes = listOf(
            "light" to LightVrkaColors,
            "dark" to StandardDarkVrkaColors,
            "amoled" to AmoledVrkaColors,
        )
        for ((name, colors) in palettes) {
            assertTrue(
                "$name primary text vs background must be >= 7.0",
                contrastRatio(colors.textPrimary, colors.background) >= 7.0f,
            )
            assertTrue(
                "$name primary text vs card must be >= 7.0",
                contrastRatio(colors.textPrimary, colors.surfaceCard) >= 7.0f,
            )
            assertTrue(
                "$name secondary text vs card must be >= 4.5",
                contrastRatio(colors.textSecondary, colors.surfaceCard) >= 4.5f,
            )
            assertTrue(
                "$name white label on accent button must be >= 4.5",
                contrastRatio(Color.White, colors.accent) >= 4.5f,
            )
        }
    }

    @Test
    fun appUpdateMarkdownUsesProvidedThemeCodeBackgroundAndLinkColor() {
        val notes = parseMarkdownToAnnotatedString(
            markdown = "**Release** includes `devRelease` and [changelog](https://example.com)",
            codeBackground = LightVrkaColors.surfaceElevated,
            linkColor = LightVrkaColors.accent,
        )
        assertTrue(notes.text.contains("Release"))
        assertTrue(notes.text.contains("devRelease"))
        assertTrue(notes.text.contains("changelog"))
        val spanColors = notes.spanStyles.map { it.item.background } + notes.spanStyles.map { it.item.color }
        assertTrue(spanColors.contains(LightVrkaColors.surfaceElevated))
        assertTrue(spanColors.contains(LightVrkaColors.accent))
    }

    @Test
    fun mainUiComposablesAvoidHardcodedColorWhiteMonospaceAndUiLiterals() {
        val mainRoot = resolveSourceRoot()
        val appUpdateDialog = File(mainRoot, "java/com/mvrk/vrka/ui/AppUpdateDialog.kt")
        val activeStrip = File(mainRoot, "java/com/mvrk/vrka/ActiveDownloadStrip.kt")
        val homeScreen = File(mainRoot, "java/com/mvrk/vrka/HomeScreen.kt")
        val shareSheet = File(mainRoot, "java/com/mvrk/vrka/ShareConfigSheet.kt")
        val vrkaRoot = File(mainRoot, "java/com/mvrk/vrka/VrkaRoot.kt")

        val updateLines = appUpdateDialog.readLines()
        val updateColorViolations = updateLines.mapIndexedNotNull { i, line ->
            if (Regex("""\bColor\.(White|Black)\b|\bFontFamily\.Monospace\b|Color\(0x(22FFFFFF|FF64B5F6)\)""").containsMatchIn(line)) {
                "AppUpdateDialog.kt:${i + 1}: ${line.trim()}"
            } else {
                null
            }
        }
        assertTrue("AppUpdateDialog must use theme tokens:\n${updateColorViolations.joinToString("\n")}", updateColorViolations.isEmpty())

        val stripText = activeStrip.readText()
        assertFalse("ActiveDownloadStrip must not hardcode Color(0x...) glass literals", Regex("""Color\(0x[0-9A-Fa-f]+\)""").containsMatchIn(stripText))
        assertFalse("ActiveDownloadStrip must not compare background == Color.Black", stripText.contains("Color.Black"))

        val homeText = homeScreen.readText()
        assertFalse("HomeScreen must not hardcode Color.White", homeText.contains("Color.White"))
        assertFalse("HomeScreen must use stringResource for playlist prompt", homeText.contains("\"Playlist Detected\""))
        assertFalse("HomeScreen must use stringResource for loading playlist", homeText.contains("\"Loading playlist items...\""))
        assertTrue("HomeScreen must apply imePadding()", homeText.contains(".imePadding()"))

        val shareText = shareSheet.readText()
        assertFalse("ShareConfigSheet must not hardcode Color.White", Regex("""Color\.White""").containsMatchIn(shareText))
        assertTrue("ShareConfigSheet must apply imePadding()", shareText.contains(".imePadding()"))

        val rootText = vrkaRoot.readText()
        assertFalse("VrkaRoot must not contain hardcoded snackbar strings", Regex("""showSnackbar\s*\(\s*"""").containsMatchIn(rootText))
        assertFalse("VrkaRoot must localize fallback stream prompt", rootText.contains("\"Capturing media"))
        assertFalse("VrkaRoot must localize fallback play prompt", rootText.contains("\"Select server / Press Play"))
    }

    @Test
    fun directionalNavigationVectorsSupportRtlAutoMirrored() {
        val drawableDir = File(resolveSourceRoot(), "res/drawable")
        val expectedMirrored = listOf("ic_arrow_back.xml", "ic_chevron_left.xml", "ic_chevron_right.xml")
        for (name in expectedMirrored) {
            val file = File(drawableDir, name)
            assertTrue("Missing directional drawable $name", file.isFile)
            val content = file.readText()
            assertTrue("$name must set android:autoMirrored=\"true\"", content.contains("android:autoMirrored=\"true\""))
        }
    }

    @Test
    fun phaseEPolishInvariantsArePreserved() {
        val mainRoot = resolveSourceRoot()
        val aboutText = File(mainRoot, "java/com/mvrk/vrka/settings/SettingsDiagnosticsAboutSection.kt").readText()
        val liveAlertsText = File(mainRoot, "java/com/mvrk/vrka/settings/SettingsLiveAlertsSection.kt").readText()
        val engineBrowserText = File(mainRoot, "java/com/mvrk/vrka/settings/SettingsEngineBrowserSection.kt").readText()
        val settingsScreenText = File(mainRoot, "java/com/mvrk/vrka/SettingsScreen.kt").readText().replace("\r\n", "\n")
        val vrkaRootText = File(mainRoot, "java/com/mvrk/vrka/VrkaRoot.kt").readText()

        assertTrue(
            "SettingsDiagnosticsAboutSection must use onPrimary for PurplePrimary filled buttons",
            aboutText.contains("contentColor = MaterialTheme.colorScheme.onPrimary"),
        )
        assertTrue(
            "SettingsLiveAlertsSection must use onPrimary for PurplePrimary filled buttons",
            liveAlertsText.contains("contentColor = MaterialTheme.colorScheme.onPrimary"),
        )
        assertTrue(
            "SettingsEngineBrowserSection must use onPrimary for Update All button",
            engineBrowserText.contains("contentColor = MaterialTheme.colorScheme.onPrimary"),
        )
        assertFalse(
            "PurplePrimary button labels must not revert to SettingsTokens.TitleColor",
            Regex("""PurplePrimary[\s\S]{0,420}SettingsTokens\.TitleColor""").containsMatchIn(aboutText) ||
                Regex("""PurplePrimary[\s\S]{0,420}SettingsTokens\.TitleColor""").containsMatchIn(liveAlertsText),
        )
        assertTrue(
            "SettingsAboutHeader must wrap with FlowRow for large fontScale",
            aboutText.contains("FlowRow("),
        )
        assertTrue(
            "SettingsSearchResultRow must allow up to 2 lines",
            settingsScreenText.contains("text = result.title,\n                    style = SettingsTokens.RowTitleStyle,\n                    maxLines = 2,"),
        )
        assertTrue(
            "VrkaRoot SnackbarHost must apply navigationBarsPadding()",
            Regex("""SnackbarHost\([\s\S]{0,240}\.navigationBarsPadding\(\)""").containsMatchIn(vrkaRootText),
        )
    }
}
