package com.mvrk.vrka.settings

import android.app.Application
import android.content.Context
import android.util.TypedValue
import androidx.test.core.app.ApplicationProvider
import com.mvrk.vrka.BuildConfig
import com.mvrk.vrka.ComponentStatusPresentation
import com.mvrk.vrka.R
import com.mvrk.vrka.shouldStackInfoRow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import kotlin.math.ceil

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AboutComponentVersionRowTest {

    private fun measureSpaceMonoPx(context: Context, text: String, sp: Float, fontScale: Float): Int {
        // SpaceMono has wide ~0.65em monospace glyph advance plus Material body tracking;
        // Robolectric's ShadowPaint stubs measureText to string.length, so convert exact em-width to px.
        val emWidthDp = text.length * sp * fontScale * 0.65f
        return ceil(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, emWidthDp, context.resources.displayMetrics).toDouble()).toInt()
    }

    private fun dpToPx(context: Context, dp: Float): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, dp, context.resources.displayMetrics).toInt()

    @Test
    fun shouldStackInfoRowTransitionsExactlyWhenCombinedWidthExceedsAvailable() {
        assertFalse(shouldStackInfoRow(titleWidthPx = 100, valueWidthPx = 120, gapPx = 24, availableWidthPx = 244))
        assertTrue(shouldStackInfoRow(titleWidthPx = 100, valueWidthPx = 120, gapPx = 24, availableWidthPx = 243))
        assertFalse(shouldStackInfoRow(titleWidthPx = 100, valueWidthPx = 120, gapPx = 24, availableWidthPx = 0))
    }

    @Test
    fun geckoViewStacksCleanlyWhileShortVersionsStayTwoColumnAcrossFontScales() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val geckoVersion = ComponentStatusPresentation.validateNumericVersion(BuildConfig.GECKOVIEW_VERSION)!!
        assertEquals(BuildConfig.GECKOVIEW_VERSION.substringBefore('-'), geckoVersion)
        assertTrue("Expected full numeric GeckoView build string", geckoVersion.length >= 16)

        val gapPx = dpToPx(context, 12f)
        // Normal phone content width inside Settings card (~360dp - 40dp screen padding - 32dp row padding = 288dp)
        // Narrow phone content width inside Settings card (~320dp - 40dp - 32dp = 248dp)
        val stackScenarios = listOf(
            248f to 1.0f,
            248f to 1.15f,
            248f to 1.3f,
            288f to 1.15f,
            288f to 1.3f,
        )

        for ((widthDp, scale) in stackScenarios) {
            val availablePx = dpToPx(context, widthDp)
            val geckoLabelPx = measureSpaceMonoPx(context, "GeckoView", 13f, scale)
            val geckoValPx = measureSpaceMonoPx(context, geckoVersion, 14f, scale)
            // Combined width exceeds available -> MUST choose stacked layout instead of splitting GeckoView mid-word
            assertTrue(
                "GeckoView ($geckoLabelPx) + $geckoVersion ($geckoValPx) at width=$widthDp scale=$scale must stack inside $availablePx",
                shouldStackInfoRow(geckoLabelPx, geckoValPx, gapPx, availablePx),
            )
            // In stacked layout, full intact label and full value must each fit cleanly on phone width
            assertTrue(
                "Full GeckoView label ($geckoLabelPx px) must fit without mid-word split in $availablePx px at scale=$scale",
                geckoLabelPx <= availablePx,
            )

            val ffmpegLabelPx = measureSpaceMonoPx(context, "FFmpeg", 13f, scale)
            val ffmpegValPx = measureSpaceMonoPx(context, "7.1.1", 14f, scale)
            assertFalse(
                "FFmpeg + 7.1.1 must remain compact two-column at width=$widthDp scale=$scale",
                shouldStackInfoRow(ffmpegLabelPx, ffmpegValPx, gapPx, availablePx),
            )
        }

        // Wide tablet width (~520dp content width) keeps even GeckoView + build version in one compact row
        val tabletPx = dpToPx(context, 520f)
        assertFalse(
            shouldStackInfoRow(
                measureSpaceMonoPx(context, "GeckoView", 13f, 1.0f),
                measureSpaceMonoPx(context, geckoVersion, 14f, 1.0f),
                gapPx,
                tabletPx,
            ),
        )
    }

    @Test
    fun aboutSectionPlacesEachComponentVersionDirectlyAsUniformCardRow() {
        val mainRoot = listOf(File("src/main"), File("app/src/main")).first { it.isDirectory }
        val aboutFile = File(mainRoot, "java/com/mvrk/vrka/settings/SettingsDiagnosticsAboutSection.kt").readText()
        assertTrue(aboutFile.contains("SettingsInfoRow(title = \"yt-dlp\", value = ytdlpVer, isValueMono = true)"))
        assertTrue(aboutFile.contains("SettingsInfoRow(title = \"uBlock Origin\", value = ublockVer, isValueMono = true)"))
        assertTrue(aboutFile.contains("SettingsInfoRow(title = \"GeckoView\", value = geckoVer, isValueMono = true)"))
        assertTrue(aboutFile.contains("SettingsInfoRow(title = \"FFmpeg\", value = ffmpegVer, isValueMono = true)"))
        assertFalse(
            "Component Versions rows must not double horizontal padding inside SettingsGroupCard",
            aboutFile.contains("padding(horizontal = SettingsTokens.RowStartPadding),\n                    ) {\n                        SettingsInfoRow(title = \"yt-dlp\""),
        )
    }
}
