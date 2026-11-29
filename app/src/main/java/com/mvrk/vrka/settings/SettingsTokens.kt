package com.mvrk.vrka.settings

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mvrk.vrka.LocalVrkaFontFamily
import com.mvrk.vrka.VrkaMonoFamily
import com.mvrk.vrka.VrkaTokens

/**
 * Thin theme lookup layer for Settings, delegating all colors and typography strictly to
 * active [VrkaTheme], [LocalVrkaColors], and [LocalVrkaFontFamily] without hardcoded literals.
 */
internal object SettingsTokens {
    val ScreenBackground: Color
        @Composable
        @ReadOnlyComposable
        get() = MaterialTheme.colorScheme.background

    val GroupCardSurface: Color
        @Composable
        @ReadOnlyComposable
        get() = VrkaTokens.SurfaceCard

    val GroupCardCornerRadius = 18.dp
    val SearchPillHeight = 54.dp
    val SearchPillCornerRadius = 16.dp

    val ScreenHorizontalPadding = 20.dp
    val GroupGap = 16.dp
    val BottomContentPadding = 120.dp

    val RowMinHeight = 56.dp
    val RowStartPadding = 18.dp
    val RowEndPadding = 16.dp
    val RowVerticalPadding = 14.dp
    val IconSize = 24.dp
    val IconTextGap = 16.dp
    val ChevronSize = 20.dp
    val StatusDotSize = 8.dp
    val BackTouchTarget = 48.dp

    val DividerThickness = 1.dp
    val DividerInsetWithIcon = RowStartPadding + IconSize + IconTextGap
    val DividerInsetNoIcon = RowStartPadding
    val DividerEndInset = 18.dp

    val Purple: Color
        @Composable
        @ReadOnlyComposable
        get() = VrkaTokens.AccentLight

    val PurplePrimary: Color
        @Composable
        @ReadOnlyComposable
        get() = VrkaTokens.Accent

    val RowHighlightTint: Color
        @Composable
        @ReadOnlyComposable
        get() = VrkaTokens.Accent.copy(alpha = 0.16f)

    val Transparent: Color
        @Composable
        @ReadOnlyComposable
        get() = MaterialTheme.colorScheme.background.copy(alpha = 0f)

    val TitleColor: Color
        @Composable
        @ReadOnlyComposable
        get() = VrkaTokens.TextPrimary

    val SummaryColor: Color
        @Composable
        @ReadOnlyComposable
        get() = VrkaTokens.TextSecondary

    val ChevronColor: Color
        @Composable
        @ReadOnlyComposable
        get() = VrkaTokens.TextTertiary

    val DividerColor: Color
        @Composable
        @ReadOnlyComposable
        get() = VrkaTokens.BorderSubtle

    val SliderInactiveTrack: Color
        @Composable
        @ReadOnlyComposable
        get() = VrkaTokens.BorderSubtle

    val StatusOk: Color
        @Composable
        @ReadOnlyComposable
        get() = VrkaTokens.Success

    val StatusWarning: Color
        @Composable
        @ReadOnlyComposable
        get() = VrkaTokens.Warning

    val StatusError: Color
        @Composable
        @ReadOnlyComposable
        get() = VrkaTokens.Error

    val StatusIdle: Color
        @Composable
        @ReadOnlyComposable
        get() = VrkaTokens.TextTertiary

    val SansFamily: FontFamily
        @Composable
        @ReadOnlyComposable
        get() = LocalVrkaFontFamily.current

    val MonoFamily: FontFamily
        @Composable
        @ReadOnlyComposable
        get() = VrkaMonoFamily

    val HubTitleStyle: TextStyle
        @Composable
        @ReadOnlyComposable
        get() = MaterialTheme.typography.headlineSmall.copy(
            fontFamily = LocalVrkaFontFamily.current,
            fontWeight = FontWeight.Bold,
            color = TitleColor,
        )

    val SubPageTitleStyle: TextStyle
        @Composable
        @ReadOnlyComposable
        get() = MaterialTheme.typography.titleLarge.copy(
            fontFamily = LocalVrkaFontFamily.current,
            fontWeight = FontWeight.Bold,
            color = TitleColor,
        )

    val SectionLabelStyle: TextStyle
        @Composable
        @ReadOnlyComposable
        get() = MaterialTheme.typography.labelMedium.copy(
            fontFamily = LocalVrkaFontFamily.current,
            fontWeight = FontWeight.Medium,
            color = SummaryColor,
        )

    val RowTitleStyle: TextStyle
        @Composable
        @ReadOnlyComposable
        get() = MaterialTheme.typography.bodyLarge.copy(
            fontFamily = LocalVrkaFontFamily.current,
            fontWeight = FontWeight.Normal,
            fontSize = 16.sp,
            lineHeight = 22.sp,
            color = TitleColor,
        )

    val RowSummaryStyle: TextStyle
        @Composable
        @ReadOnlyComposable
        get() = MaterialTheme.typography.bodySmall.copy(
            fontFamily = LocalVrkaFontFamily.current,
            fontWeight = FontWeight.Normal,
            fontSize = 13.sp,
            lineHeight = 18.sp,
            color = SummaryColor,
        )

    val MonoValueStyle: TextStyle
        @Composable
        @ReadOnlyComposable
        get() = MaterialTheme.typography.bodySmall.copy(
            fontFamily = MonoFamily,
            fontWeight = FontWeight.Normal,
            fontSize = 13.sp,
            lineHeight = 18.sp,
            color = SummaryColor,
        )

    const val HIGHLIGHT_DURATION_MS = 1_500L
}
