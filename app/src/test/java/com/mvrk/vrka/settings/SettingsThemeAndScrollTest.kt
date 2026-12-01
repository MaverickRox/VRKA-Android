package com.mvrk.vrka.settings

import android.content.Context
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.mvrk.vrka.AmoledVrkaColors
import com.mvrk.vrka.AppSettings
import com.mvrk.vrka.FontPreference
import com.mvrk.vrka.LightVrkaColors
import com.mvrk.vrka.R
import com.mvrk.vrka.SpaceMono
import com.mvrk.vrka.StandardDarkVrkaColors
import com.mvrk.vrka.ThemeMode
import com.mvrk.vrka.resolveVrkaColors
import com.mvrk.vrka.resolveVrkaFontFamily
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SettingsThemeAndScrollTest {

    private fun resolveSourceRoot(): File {
        val candidates = listOf(
            File("src/main"),
            File("app/src/main"),
        )
        return candidates.first { it.isDirectory }
    }

    @Test
    fun settingsFilesContainZeroHardcodedColorsOrFontLiterals() {
        val mainRoot = resolveSourceRoot()
        val settingsDir = File(mainRoot, "java/com/mvrk/vrka/settings")
        val settingsScreen = File(mainRoot, "java/com/mvrk/vrka/SettingsScreen.kt")
        assertTrue(settingsDir.isDirectory)
        assertTrue(settingsScreen.isFile)

        val files = settingsDir.listFiles { file -> file.extension == "kt" }?.toList().orEmpty() + settingsScreen
        assertTrue("Expected at least 6 Settings Kotlin files", files.size >= 6)

        val forbiddenColorRegex = Regex("""\bColor\s*\(|\bColor\.(White|Black|Gray|DarkGray|LightGray|Red|Green|Blue|Transparent)\b""")
        val forbiddenFontRegex = Regex("""\bFontFamily\.(SansSerif|Serif|Monospace|Cursive|Default)\b|\bSpaceMono\b""")

        val violations = mutableListOf<String>()
        files.forEach { file ->
            file.readLines().forEachIndexed { idx, line ->
                if (forbiddenColorRegex.containsMatchIn(line) || forbiddenFontRegex.containsMatchIn(line)) {
                    violations += "${file.name}:${idx + 1}: ${line.trim()}"
                }
            }
        }
        assertTrue(
            "Settings UI files must not contain hardcoded Color or Font literals:\n${violations.joinToString("\n")}",
            violations.isEmpty(),
        )
    }

    @Test
    fun allLocalesAvoidDeveloperAndTechnicalJargonInSettingsStrings() {
        val resDir = File(resolveSourceRoot(), "res")
        val localeDirs = resDir.listFiles { f -> f.isDirectory && f.name.startsWith("values") }
            ?.filter { File(it, "strings.xml").isFile }
            .orEmpty()
        assertEquals(14, localeDirs.size)

        val forbiddenDeveloperMarkers = listOf(
            "Developer:",
            "المطور",
            "ডেভেলপার",
            "Entwickler",
            "Desarrollador",
            "Développeur",
            "ડેવલપર",
            "डेवलपर",
            "ಡೆವಲಪರ್",
            "Desenvolvedor",
            "டெவலப்பர்",
            "డెవలపర్",
            "开发者",
        )
        // Round 3 Part D rebuilt the About page: the version row, the licence row and the
        // duplicate update-frequency row are gone, so the required keys follow the new page.
        val newRequiredKeys = listOf(
            "pref_check_updates_frequency",
            "desc_check_updates_frequency",
            "update_freq_every_launch",
            "update_freq_daily",
            "update_freq_weekly",
            "update_freq_manual_only",
            "pref_update_wifi_only",
            "desc_update_wifi_only",
            "component_installed_label",
            "component_new_label",
            "component_verification_notice",
            "about_check_updates_title",
            "about_row_components",
            "about_components_summary",
            "about_show",
            "about_hide",
            "about_row_source_code",
            "about_source_code_summary",
            "about_report_issue_title",
            "about_report_issue_summary",
            "about_action_check_now",
            "about_auto_checks_summary",
            "about_status_app_update_available",
            "ytdlp_build_channel_row",
            "ytdlp_build_last_checked_row",
            "about_unknown",
        )

        localeDirs.forEach { dir ->
            val text = File(dir, "strings.xml").readText()
            forbiddenDeveloperMarkers.forEach { marker ->
                assertFalse(
                    "${dir.name}/strings.xml must not expose '$marker' in UI copy",
                    text.contains(marker, ignoreCase = true),
                )
            }
            assertFalse(
                "${dir.name}/strings.xml must not contain deleted about_footer_disclaimer",
                text.contains("about_footer_disclaimer"),
            )
            assertFalse(
                "${dir.name}/strings.xml must not contain removed about_release_notes_* keys",
                text.contains("about_release_notes_"),
            )
            newRequiredKeys.forEach { key ->
                assertTrue(
                    "${dir.name}/strings.xml missing key $key",
                    text.contains("name=\"$key\""),
                )
            }
        }

        val enText = File(resDir, "values/strings.xml").readText()
        assertFalse("English strings must not use 'progress chip'", enText.contains("progress chip", ignoreCase = true))
        assertFalse("English strings must not use 'status chip'", enText.contains("status chip", ignoreCase = true))
        assertFalse("English strings must not use 'promotion settings'", enText.contains("promotion settings", ignoreCase = true))
        assertFalse("English strings must not use 'staging path'", enText.contains("staging path", ignoreCase = true))
        assertFalse("English strings must not expose 'Installed · Idle'", enText.contains("Installed · Idle"))
        assertFalse("English strings must not expose 'Browser subsystems'", enText.contains("Browser subsystems"))
        assertFalse("English strings must not include disclaimer", enText.contains("right to save", ignoreCase = true))
    }

    @Test
    fun vrkaThemeMatrixResolvesSystemLightDarkAmoledAndFontsCorrectly() {
        val (sysDarkAmoled, _) = resolveVrkaColors(ThemeMode.SYSTEM, amoled = true, systemInDark = true)
        assertSame(AmoledVrkaColors, sysDarkAmoled)
        assertFalse(sysDarkAmoled.isLight)

        val (sysDarkStd, _) = resolveVrkaColors(ThemeMode.SYSTEM, amoled = false, systemInDark = true)
        assertSame(StandardDarkVrkaColors, sysDarkStd)
        assertFalse(sysDarkStd.isLight)

        val (sysLight, _) = resolveVrkaColors(ThemeMode.SYSTEM, amoled = true, systemInDark = false)
        assertSame(LightVrkaColors, sysLight)
        assertTrue(sysLight.isLight)

        val (explicitLight, _) = resolveVrkaColors(ThemeMode.LIGHT, amoled = true, systemInDark = true)
        assertSame(LightVrkaColors, explicitLight)

        val (explicitDarkAmoled, _) = resolveVrkaColors(ThemeMode.DARK, amoled = true, systemInDark = false)
        assertSame(AmoledVrkaColors, explicitDarkAmoled)

        val (explicitDarkStd, _) = resolveVrkaColors(ThemeMode.DARK, amoled = false, systemInDark = false)
        assertSame(StandardDarkVrkaColors, explicitDarkStd)

        assertNotEquals(AmoledVrkaColors.background, StandardDarkVrkaColors.background)
        assertNotEquals(StandardDarkVrkaColors.background, LightVrkaColors.background)

        assertEquals(SpaceMono, resolveVrkaFontFamily(FontPreference.VRKA_FONT))
        assertEquals(FontFamily.Default, resolveVrkaFontFamily(FontPreference.SYSTEM_FONT))
        assertNotEquals(
            resolveVrkaFontFamily(FontPreference.VRKA_FONT),
            resolveVrkaFontFamily(FontPreference.SYSTEM_FONT),
        )
    }

    @Test
    fun settingsTokensRegistryAndTitleCaseMatchRound2Specs() {
        assertEquals(18.dp, SettingsTokens.GroupCardCornerRadius)
        assertEquals(56.dp, SettingsTokens.RowMinHeight)
        // Round 3 Part A2 fixes the row rhythm at 16dp horizontal / 12dp vertical on a 4dp grid.
        assertEquals(12.dp, SettingsTokens.RowVerticalPadding)
        assertEquals(16.dp, SettingsTokens.RowStartPadding)
        assertEquals(16.dp, SettingsTokens.RowEndPadding)
        assertEquals(12.dp, SettingsTokens.RowChildGap)
        assertEquals(110.dp, SettingsTokens.MaxTrailingTextWidth)
        assertEquals(12, SettingsTokens.MAX_TRAILING_TEXT_CHARS)
        assertEquals(44.dp, SettingsTokens.InfoRowMinHeight)
        assertEquals(140.dp, SettingsTokens.InfoLabelMaxWidth)
        assertEquals(54.dp, SettingsTokens.SearchPillHeight)
        assertEquals(16.dp, SettingsTokens.SearchPillCornerRadius)
        assertEquals(120.dp, SettingsTokens.BottomContentPadding)

        assertEquals(1, SettingsCategoryId.hubGroups().size)
        assertEquals(10, SettingsCategoryId.hubGroups().first().size)
        assertEquals(ThemeMode.DARK, AppSettings().themeMode)

        val context = ApplicationProvider.getApplicationContext<Context>()
        val freqResults = SettingsRegistry.search(context, "check for updates")
        assertTrue(freqResults.any { it.descriptor.id == SettingsRegistry.ID_AUTO_CHECK_LAUNCH })

        val wifiResults = SettingsRegistry.search(context, "wifi")
        assertTrue(wifiResults.any { it.descriptor.id == SettingsRegistry.ID_UPDATE_WIFI_ONLY })

        SettingsCategoryId.entries.forEach { cat ->
            val title = context.getString(cat.titleRes)
            assertTrue("Category title '$title' must start uppercase", title.first().isUpperCase())
        }
        assertEquals("Components and Updates", context.getString(R.string.settings_cat_components_updates))
        // Round 5 F3 updated the Advanced toggle to concise wording.
        assertEquals("Custom yt-dlp Builds", context.getString(R.string.pref_developer_custom_runtimes))
        assertFalse("Summary must not expose 'WebExtension'", context.getString(R.string.summary_components_updates).contains("WebExtension"))
        assertFalse("Playlist error must not use 'please'", context.getString(R.string.playlist_load_failed).contains("please", ignoreCase = true))
        assertTrue(
            "Untrusted custom build warning must retain 'does not sandbox'",
            context.getString(R.string.runtime_untrusted_warning).contains("does not sandbox"),
        )
        listOf(
            R.string.settings_label_download_defaults,
            R.string.settings_label_queue_concurrency,
            R.string.settings_label_multi_connection,
            R.string.settings_label_save_location,
            R.string.settings_label_update_prefs,
            R.string.settings_label_ytdlp_runtime,
            R.string.settings_label_runtime_subsystems,
            R.string.settings_label_session,
            R.string.settings_label_custom_commands,
            R.string.settings_label_failure_logs,
        ).forEach { resId ->
            val label = context.getString(resId)
            val words = label.split(' ').filter { it.isNotEmpty() && !it.startsWith("yt-") && it != "and" }
            assertTrue(
                "Section label '$label' must use consistent Title Case",
                words.all { w -> w.first().isUpperCase() || w.contains('-') },
            )
        }
    }

    /**
     * Source-scan guard (Round 6 Task 2): in the settings package and shared UI components, every
     * `.clickable` / `.selectable` / `.toggleable` call must either use `vrkaClickable` /
     * `vrkaSelectable` / `vrkaToggleable`, live inside one of those helper definitions, or be
     * directly preceded by `.clip(` in the preceding few lines of its modifier chain.
     */
    @Test
    fun settingsAndSharedUiClipPressHighlightsBeforeClickOrSelect() {
        val mainRoot = listOf(File("src/main/java"), File("app/src/main/java"))
            .first { it.isDirectory }
        val files = buildList {
            File(mainRoot, "com/mvrk/vrka/settings")
                .listFiles { f -> f.extension == "kt" }
                ?.sortedBy { it.name }
                ?.let(::addAll)
            listOf(
                "com/mvrk/vrka/SettingsScreen.kt",
                "com/mvrk/vrka/VrkaDesignSystem.kt",
                "com/mvrk/vrka/VrkaSwitch.kt",
                "com/mvrk/vrka/ActiveDownloadStrip.kt",
                "com/mvrk/vrka/HomeScreen.kt",
                "com/mvrk/vrka/JobsScreen.kt",
            ).forEach { add(File(mainRoot, it)) }
        }

        val rawCallPattern = Regex("""\.(clickable|selectable|toggleable)\s*[({]""")
        val helperDefPattern = Regex("""fun\s+Modifier\.vrka(Clickable|Selectable|Toggleable)\b""")
        val violations = mutableListOf<String>()

        for (file in files) {
            assertTrue("Missing UI file ${file.path}", file.isFile)
            val lines = file.readLines()
            lines.forEachIndexed { idx, line ->
                if (!rawCallPattern.containsMatchIn(line)) return@forEachIndexed

                // Allow the helper definitions themselves (within 15 lines of `fun Modifier.vrka...`).
                val helperLookbackStart = (idx - 15).coerceAtLeast(0)
                val insideHelperDef = (helperLookbackStart..idx).any { j ->
                    helperDefPattern.containsMatchIn(lines[j])
                }
                if (insideHelperDef) return@forEachIndexed

                // Require `.clip(` on the same line or directly above in the modifier chain.
                val clipLookbackStart = (idx - 3).coerceAtLeast(0)
                val precededByClip = (clipLookbackStart..idx).any { j ->
                    val candidate = if (j == idx) {
                        line.substringBefore(".clickable").substringBefore(".selectable").substringBefore(".toggleable")
                    } else {
                        lines[j]
                    }
                    candidate.contains(".clip(")
                }
                if (!precededByClip) {
                    violations += "${file.name}:${idx + 1}: ${line.trim()}"
                }
            }
        }

        assertTrue(
            "Unclipped press highlight modifier(s) found; use vrkaClickable/vrkaSelectable/vrkaToggleable or .clip(shape) first:\n${violations.joinToString("\n")}",
            violations.isEmpty(),
        )
    }
}
