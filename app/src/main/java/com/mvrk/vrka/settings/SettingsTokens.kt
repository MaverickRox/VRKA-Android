package com.mvrk.vrka.settings

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mvrk.vrka.AmoledVrkaColors
import com.mvrk.vrka.SpaceMono
import com.mvrk.vrka.VrkaError
import com.mvrk.vrka.VrkaPurple
import com.mvrk.vrka.VrkaPurpleLight
import com.mvrk.vrka.VrkaSuccess
import com.mvrk.vrka.VrkaWarning

/**
 * Single visual token source for the Settings hub and all sub-pages (Spec D1).
 */
internal object SettingsTokens {
    val ScreenBackground: Color = AmoledVrkaColors.background // Pure AMOLED black (#000000)
    val GroupCardSurface: Color = Color(0xFF1A1A1C)
    val GroupCardCornerRadius = 28.dp
    val SearchPillHeight = 52.dp
    val SearchPillCornerRadius = 26.dp

    val ScreenHorizontalPadding = 16.dp
    val GroupGap = 16.dp
    val BottomContentPadding = 112.dp

    val RowMinHeight = 64.dp
    val RowStartPadding = 20.dp
    val RowEndPadding = 16.dp
    val RowVerticalPadding = 12.dp
    val IconSize = 24.dp
    val IconTextGap = 16.dp
    val ChevronSize = 20.dp
    val StatusDotSize = 8.dp
    val BackTouchTarget = 48.dp

    val DividerThickness = 1.dp
    val DividerInsetWithIcon = RowStartPadding + IconSize + IconTextGap // 60.dp
    val DividerInsetNoIcon = RowStartPadding // 20.dp
    val DividerEndInset = 20.dp

    // VRKA purple accents & states
    val Purple: Color = VrkaPurpleLight
    val PurplePrimary: Color = VrkaPurple
    val RowHighlightTint: Color = VrkaPurple.copy(alpha = 0.22f)

    // Text & hairline alphas
    val TitleColor: Color = Color.White.copy(alpha = 0.92f)
    val SummaryColor: Color = Color.White.copy(alpha = 0.60f)
    val ChevronColor: Color = Color.White.copy(alpha = 0.50f)
    val DividerColor: Color = Color.White.copy(alpha = 0.08f)
    val SliderInactiveTrack: Color = Color.White.copy(alpha = 0.16f)

    // Status dot tones
    val StatusOk: Color = VrkaSuccess
    val StatusWarning: Color = VrkaWarning
    val StatusError: Color = VrkaError
    val StatusIdle: Color = Color.White.copy(alpha = 0.35f)

    val SansFamily: FontFamily = FontFamily.SansSerif
    val MonoFamily: FontFamily = SpaceMono

    val HubTitleStyle = TextStyle(
        fontFamily = SansFamily,
        fontWeight = FontWeight.SemiBold,
        fontSize = 28.sp,
        lineHeight = 34.sp,
        color = TitleColor,
    )

    val SubPageTitleStyle = TextStyle(
        fontFamily = SansFamily,
        fontWeight = FontWeight.SemiBold,
        fontSize = 22.sp,
        lineHeight = 28.sp,
        color = TitleColor,
    )

    val SectionLabelStyle = TextStyle(
        fontFamily = SansFamily,
        fontWeight = FontWeight.Normal,
        fontSize = 13.sp,
        lineHeight = 18.sp,
        color = SummaryColor,
    )

    val RowTitleStyle = TextStyle(
        fontFamily = SansFamily,
        fontWeight = FontWeight.Normal,
        fontSize = 17.sp,
        lineHeight = 22.sp,
        color = TitleColor,
    )

    val RowSummaryStyle = TextStyle(
        fontFamily = SansFamily,
        fontWeight = FontWeight.Normal,
        fontSize = 13.sp,
        lineHeight = 18.sp,
        color = SummaryColor,
    )

    val MonoValueStyle = TextStyle(
        fontFamily = MonoFamily,
        fontWeight = FontWeight.Normal,
        fontSize = 13.sp,
        lineHeight = 18.sp,
        color = SummaryColor,
    )

    const val HIGHLIGHT_DURATION_MS = 1_500L
}
