package com.mvrk.vrka

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.icu.text.DateFormat
import android.icu.text.DisplayContext
import android.icu.text.RelativeDateTimeFormatter
import android.icu.util.ULocale
import android.os.Build
import android.text.format.DateUtils
import java.util.Date
import androidx.annotation.DrawableRes
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mvrk.vrka.settings.SettingsTokens

internal class SettingsGroupScope {
    private val items = mutableListOf<@Composable () -> Unit>()

    fun row(content: @Composable () -> Unit) {
        items.add(content)
    }

    internal fun build(): List<@Composable () -> Unit> = items
}

/**
 * Rounded group container (#1A1A1C, 28dp radius, no border/shadow) that automatically places
 * inset hairline dividers between visible rows and omits any trailing divider.
 */
@Composable
internal fun SettingsGroupCard(
    modifier: Modifier = Modifier,
    hasLeadingIcon: Boolean = false,
    content: SettingsGroupScope.() -> Unit,
) {
    val scope = SettingsGroupScope().apply(content)
    val rows = scope.build()
    if (rows.isEmpty()) return

    val cardShape = RoundedCornerShape(SettingsTokens.GroupCardCornerRadius)
    Surface(
        shape = cardShape,
        color = SettingsTokens.GroupCardSurface,
        border = BorderStroke(1.dp, SettingsTokens.DividerColor),
        tonalElevation = 0.dp,
        shadowElevation = 0.dp,
        modifier = modifier
            .fillMaxWidth()
            .clip(cardShape),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(cardShape),
        ) {
            rows.forEachIndexed { index, rowContent ->
                if (index > 0) {
                    SettingsInsetDivider(hasLeadingIcon = hasLeadingIcon)
                }
                rowContent()
            }
        }
    }
}

@Composable
internal fun SettingsInsetDivider(hasLeadingIcon: Boolean = false) {
    HorizontalDivider(
        modifier = Modifier.padding(
            start = if (hasLeadingIcon) SettingsTokens.DividerInsetWithIcon else SettingsTokens.DividerInsetNoIcon,
            end = SettingsTokens.DividerEndInset,
        ),
        thickness = SettingsTokens.DividerThickness,
        color = SettingsTokens.DividerColor,
    )
}

@Composable
internal fun SettingsSectionLabel(
    text: String,
    modifier: Modifier = Modifier,
) {
    Text(
        text = text,
        style = SettingsTokens.SectionLabelStyle,
        modifier = modifier.padding(
            start = SettingsTokens.RowStartPadding,
            end = SettingsTokens.RowEndPadding,
            bottom = 8.dp,
        ),
    )
}

@Composable
internal fun SettingsHighlightableRowBox(
    highlighted: Boolean = false,
    onClick: (() -> Unit)? = null,
    enabled: Boolean = true,
    modifier: Modifier = Modifier,
    minHeight: Dp = SettingsTokens.RowMinHeight,
    shape: Shape = RectangleShape,
    content: @Composable () -> Unit,
) {
    val highlightBg by animateColorAsState(
        targetValue = if (highlighted) SettingsTokens.RowHighlightTint else SettingsTokens.Transparent,
        animationSpec = tween(durationMillis = 250),
        label = "setting_row_highlight",
    )
    val clickableModifier = if (onClick != null) {
        Modifier.vrkaClickable(shape = shape, enabled = enabled, onClick = onClick)
    } else {
        Modifier
    }
    Box(
        modifier = modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = minHeight)
            .background(highlightBg)
            .then(clickableModifier)
            .padding(
                start = SettingsTokens.RowStartPadding,
                end = SettingsTokens.RowEndPadding,
                top = SettingsTokens.RowVerticalPadding,
                bottom = SettingsTokens.RowVerticalPadding,
            ),
        contentAlignment = Alignment.CenterStart,
    ) {
        content()
    }
}

@Composable
internal fun SettingsHubRow(
    title: String,
    @DrawableRes iconRes: Int,
    onClick: () -> Unit,
    trailingText: String? = null,
    showAttentionDot: Boolean = false,
    highlighted: Boolean = false,
) {
    SettingsHighlightableRowBox(
        highlighted = highlighted,
        onClick = onClick,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(SettingsTokens.RowChildGap),
        ) {
            Icon(
                painter = painterResource(iconRes),
                contentDescription = null,
                tint = SettingsTokens.Purple,
                modifier = Modifier.size(SettingsTokens.IconSize),
            )
            Text(
                text = title,
                style = SettingsTokens.RowTitleStyle,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (showAttentionDot) {
                Box(
                    modifier = Modifier
                        .size(SettingsTokens.StatusDotSize)
                        .clip(CircleShape)
                        .background(SettingsTokens.Purple),
                )
            }
            if (!trailingText.isNullOrBlank()) {
                Text(
                    text = trailingText,
                    style = SettingsTokens.TrailingTextStyle,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.widthIn(max = SettingsTokens.MaxTrailingTextWidth),
                )
            }
            Icon(
                painter = painterResource(R.drawable.ic_chevron_right),
                contentDescription = null,
                tint = SettingsTokens.ChevronColor,
                modifier = Modifier.size(SettingsTokens.ChevronSize),
            )
        }
    }
}

@Composable
internal fun SettingsToggleRow(
    title: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    summary: String? = null,
    enabled: Boolean = true,
    highlighted: Boolean = false,
) {
    SettingsHighlightableRowBox(
        highlighted = highlighted,
        onClick = { onCheckedChange(!checked) },
        enabled = enabled,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(SettingsTokens.RowChildGap),
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = title,
                    style = SettingsTokens.RowTitleStyle,
                    color = if (enabled) SettingsTokens.TitleColor else SettingsTokens.SummaryColor,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                if (!summary.isNullOrBlank()) {
                    Text(
                        text = summary,
                        style = SettingsTokens.RowSummaryStyle,
                    )
                }
            }
            VrkaSwitch(
                checked = checked,
                enabled = enabled,
                onCheckedChange = onCheckedChange,
            )
        }
    }
}

/**
 * Single-choice row. Shows [currentValue] as a summary line inside the weighted text column
 * below [title] (above optional [summary]), leaving only the chevron in the trailing slot.
 */
@Composable
internal fun SettingsChoiceRow(
    title: String,
    currentValue: String,
    onClick: () -> Unit,
    summary: String? = null,
    isValueMono: Boolean = false,
    enabled: Boolean = true,
    highlighted: Boolean = false,
) {
    SettingsHighlightableRowBox(
        highlighted = highlighted,
        onClick = onClick,
        enabled = enabled,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(SettingsTokens.RowChildGap),
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = title,
                    style = SettingsTokens.RowTitleStyle,
                    color = if (enabled) SettingsTokens.TitleColor else SettingsTokens.SummaryColor,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                if (currentValue.isNotBlank()) {
                    Text(
                        text = currentValue,
                        style = if (isValueMono) SettingsTokens.MonoValueStyle else SettingsTokens.RowSummaryStyle.copy(
                            color = if (enabled) SettingsTokens.Purple else SettingsTokens.SummaryColor,
                        ),
                    )
                }
                if (!summary.isNullOrBlank()) {
                    Text(
                        text = summary,
                        style = SettingsTokens.RowSummaryStyle,
                    )
                }
            }
            Icon(
                painter = painterResource(R.drawable.ic_chevron_right),
                contentDescription = null,
                tint = SettingsTokens.ChevronColor,
                modifier = Modifier.size(SettingsTokens.ChevronSize),
            )
        }
    }
}

@Composable
internal fun SettingsSliderRow(
    title: String,
    valueLabel: String,
    value: Float,
    valueRange: ClosedFloatingPointRange<Float>,
    steps: Int,
    onValueChange: (Float) -> Unit,
    onValueChangeFinished: () -> Unit,
    summary: String? = null,
    enabled: Boolean = true,
    highlighted: Boolean = false,
) {
    SettingsHighlightableRowBox(
        highlighted = highlighted,
        enabled = enabled,
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = title,
                    style = SettingsTokens.RowTitleStyle,
                    color = if (enabled) SettingsTokens.TitleColor else SettingsTokens.SummaryColor,
                    modifier = Modifier
                        .weight(1f)
                        .padding(end = 12.dp),
                )
                Text(
                    text = valueLabel,
                    style = SettingsTokens.RowSummaryStyle.copy(
                        color = if (enabled) SettingsTokens.Purple else SettingsTokens.SummaryColor,
                        fontWeight = FontWeight.Medium,
                    ),
                )
            }
            if (!summary.isNullOrBlank()) {
                Spacer(Modifier.height(2.dp))
                Text(
                    text = summary,
                    style = SettingsTokens.RowSummaryStyle,
                )
            }
            Spacer(Modifier.height(6.dp))
            Slider(
                value = value,
                onValueChange = onValueChange,
                onValueChangeFinished = onValueChangeFinished,
                valueRange = valueRange,
                steps = steps,
                enabled = enabled,
                colors = SliderDefaults.colors(
                    thumbColor = SettingsTokens.Purple,
                    activeTrackColor = SettingsTokens.PurplePrimary,
                    inactiveTrackColor = SettingsTokens.SliderInactiveTrack,
                    activeTickColor = SettingsTokens.Transparent,
                    inactiveTickColor = SettingsTokens.Transparent,
                ),
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
internal fun SettingsActionRow(
    title: String,
    onClick: () -> Unit,
    summary: String? = null,
    trailingText: String? = null,
    destructive: Boolean = false,
    enabled: Boolean = true,
    highlighted: Boolean = false,
    @DrawableRes leadingIconRes: Int? = null,
    @DrawableRes trailingIconRes: Int? = null,
    showProgress: Boolean = false,
) {
    SettingsHighlightableRowBox(
        highlighted = highlighted,
        onClick = onClick,
        enabled = enabled,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(SettingsTokens.RowChildGap),
        ) {
            if (leadingIconRes != null) {
                Icon(
                    painter = painterResource(leadingIconRes),
                    contentDescription = null,
                    tint = if (enabled) SettingsTokens.Purple else SettingsTokens.SummaryColor,
                    modifier = Modifier.size(SettingsTokens.ChevronSize),
                )
            }
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = title,
                    style = SettingsTokens.RowTitleStyle.copy(
                        color = when {
                            !enabled -> SettingsTokens.SummaryColor
                            destructive -> SettingsTokens.StatusError
                            else -> SettingsTokens.Purple
                        },
                    ),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                if (!summary.isNullOrBlank()) {
                    Text(
                        text = summary,
                        style = SettingsTokens.RowSummaryStyle,
                    )
                }
            }
            when {
                showProgress -> CircularProgressIndicator(
                    modifier = Modifier.size(SettingsTokens.ChevronSize),
                    strokeWidth = 2.dp,
                    color = SettingsTokens.Purple,
                )
                trailingIconRes != null -> Icon(
                    painter = painterResource(trailingIconRes),
                    contentDescription = null,
                    tint = SettingsTokens.ChevronColor,
                    modifier = Modifier.size(SettingsTokens.ChevronSize),
                )
            }
            if (!trailingText.isNullOrBlank()) {
                Text(
                    text = trailingText,
                    style = SettingsTokens.TrailingTextStyle,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    textAlign = TextAlign.End,
                    modifier = Modifier.widthIn(max = SettingsTokens.MaxTrailingTextWidth),
                )
            }
        }
    }
}

internal fun shouldStackInfoRow(
    titleWidthPx: Int,
    valueWidthPx: Int,
    gapPx: Int,
    availableWidthPx: Int,
): Boolean = availableWidthPx > 0 && (titleWidthPx.toLong() + gapPx.toLong() + valueWidthPx.toLong() > availableWidthPx.toLong())

/**
 * Adaptive key-value info row: renders a compact two-column row when both label and value fit
 * cleanly on a single line, and switches to a deliberate full-width stacked layout whenever the
 * combined width would squeeze, clip, or mid-word-wrap either element (e.g., long component
 * versions with wide monospace typography or large font scales).
 */
@Composable
internal fun SettingsInfoRow(
    title: String,
    value: String? = null,
    isValueMono: Boolean = false,
    summary: String? = null,
    isSummaryMono: Boolean = false,
    showChevron: Boolean = false,
    highlighted: Boolean = false,
    onClick: (() -> Unit)? = null,
    valueColor: Color? = null,
    trailing: (@Composable () -> Unit)? = null,
    leading: (@Composable () -> Unit)? = null,
) {
    val isKeyValue = !value.isNullOrBlank()
    SettingsHighlightableRowBox(
        highlighted = highlighted,
        onClick = onClick,
        minHeight = if (isKeyValue) SettingsTokens.InfoRowMinHeight else SettingsTokens.RowMinHeight,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(SettingsTokens.RowChildGap),
        ) {
            leading?.invoke()
            if (isKeyValue) {
                val resolvedValue = value.orEmpty()
                val titleStyle = SettingsTokens.InfoLabelStyle
                val summaryStyle = if (isSummaryMono) SettingsTokens.MonoValueStyle else SettingsTokens.RowSummaryStyle
                val valueStyle = if (isValueMono) SettingsTokens.InfoValueMonoStyle else SettingsTokens.InfoValueStyle
                val resolvedValueColor = valueColor ?: SettingsTokens.TitleColor
                val textMeasurer = rememberTextMeasurer()
                val density = LocalDensity.current
                val gapPx = with(density) { SettingsTokens.RowChildGap.roundToPx() }

                BoxWithConstraints(modifier = Modifier.weight(1f)) {
                    val titleWidthPx = textMeasurer.measure(
                        text = title,
                        style = titleStyle,
                        softWrap = false,
                        maxLines = 1,
                    ).size.width
                    val summaryWidthPx = if (!summary.isNullOrBlank()) {
                        textMeasurer.measure(
                            text = summary,
                            style = summaryStyle,
                            softWrap = false,
                            maxLines = 1,
                        ).size.width
                    } else {
                        0
                    }
                    val valueWidthPx = textMeasurer.measure(
                        text = resolvedValue,
                        style = valueStyle,
                        softWrap = false,
                        maxLines = 1,
                    ).size.width
                    val stack = shouldStackInfoRow(
                        titleWidthPx = maxOf(titleWidthPx, summaryWidthPx),
                        valueWidthPx = valueWidthPx,
                        gapPx = gapPx,
                        availableWidthPx = constraints.maxWidth,
                    )

                    if (stack) {
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            Text(
                                text = title,
                                style = titleStyle,
                                maxLines = Int.MAX_VALUE,
                            )
                            if (!summary.isNullOrBlank()) {
                                Text(
                                    text = summary,
                                    style = summaryStyle,
                                )
                            }
                            Text(
                                text = resolvedValue,
                                style = valueStyle,
                                color = resolvedValueColor,
                                textAlign = TextAlign.Start,
                                maxLines = Int.MAX_VALUE,
                            )
                        }
                    } else {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Column(
                                modifier = Modifier
                                    .weight(1f)
                                    .padding(end = SettingsTokens.RowChildGap),
                                verticalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                Text(
                                    text = title,
                                    style = titleStyle,
                                    maxLines = 2,
                                )
                                if (!summary.isNullOrBlank()) {
                                    Text(
                                        text = summary,
                                        style = summaryStyle,
                                    )
                                }
                            }
                            Text(
                                text = resolvedValue,
                                style = valueStyle,
                                color = resolvedValueColor,
                                textAlign = TextAlign.End,
                                maxLines = 1,
                                softWrap = false,
                            )
                        }
                    }
                }
            } else {
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = title,
                        style = SettingsTokens.RowTitleStyle,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (!summary.isNullOrBlank()) {
                        Text(
                            text = summary,
                            style = if (isSummaryMono) SettingsTokens.MonoValueStyle else SettingsTokens.RowSummaryStyle,
                        )
                    }
                }
            }
            trailing?.invoke()
            if (showChevron) {
                Icon(
                    painter = painterResource(R.drawable.ic_chevron_right),
                    contentDescription = null,
                    tint = SettingsTokens.ChevronColor,
                    modifier = Modifier.size(SettingsTokens.ChevronSize),
                )
            }
        }
    }
}

internal data class SettingsRadioOption<T>(
    val value: T,
    val label: String,
    val isMono: Boolean = false,
    val description: String? = null,
)

/** Semantic tone of a [SettingsStatusChip]. */
internal enum class SettingsStatusChipKind {
    Ok,
    Warning,
    Error,
    Info,
    Neutral,
}

/**
 * Small rounded status pill (Round 3 Part A4): an 8dp dot plus a 12sp label on a tinted
 * background derived from the dot colour. Colours follow the active theme.
 */
@Composable
internal fun SettingsStatusChip(
    text: String,
    kind: SettingsStatusChipKind,
    modifier: Modifier = Modifier,
) {
    val dotColor = when (kind) {
        SettingsStatusChipKind.Ok -> SettingsTokens.StatusOk
        SettingsStatusChipKind.Warning -> SettingsTokens.StatusWarning
        SettingsStatusChipKind.Error -> SettingsTokens.StatusError
        SettingsStatusChipKind.Info -> SettingsTokens.Purple
        SettingsStatusChipKind.Neutral -> SettingsTokens.StatusIdle
    }
    Row(
        modifier = modifier
            .clip(CircleShape)
            .background(dotColor.copy(alpha = 0.12f))
            .padding(horizontal = 10.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Box(
            modifier = Modifier
                .size(SettingsTokens.StatusDotSize)
                .clip(CircleShape)
                .background(dotColor),
        )
        Text(
            text = text,
            style = SettingsTokens.TrailingTextStyle.copy(
                fontSize = 12.sp,
                color = SettingsTokens.TitleColor,
            ),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * Full-width selectable option card (Round 3 Part C1): title, description, radio at the end.
 * The selected card gets a 1.5dp purple border and an 8 percent purple wash; an unavailable card
 * is dimmed and not clickable. The whole card is the tap target.
 */
@Composable
internal fun SettingsSelectableOptionCard(
    title: String,
    description: String,
    selected: Boolean,
    onClick: () -> Unit,
    enabled: Boolean = true,
    unavailableNote: String? = null,
    modifier: Modifier = Modifier,
) {
    val cardShape = RoundedCornerShape(20.dp)
    Surface(
        shape = cardShape,
        color = if (selected) {
            SettingsTokens.PurplePrimary.copy(alpha = 0.08f)
        } else {
            SettingsTokens.GroupCardSurface
        },
        border = BorderStroke(
            width = if (selected) 1.5.dp else 1.dp,
            color = if (selected) SettingsTokens.Purple else SettingsTokens.DividerColor,
        ),
        tonalElevation = 0.dp,
        shadowElevation = 0.dp,
        modifier = modifier
            .fillMaxWidth()
            .alpha(if (enabled) 1f else 0.5f)
            .vrkaSelectable(
                shape = cardShape,
                selected = selected,
                enabled = enabled,
                role = Role.RadioButton,
                onClick = onClick,
            )
            .semantics {
                contentDescription = if (unavailableNote.isNullOrBlank()) {
                    "$title. $description"
                } else {
                    "$title. $description $unavailableNote"
                }
            },
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(SettingsTokens.RowChildGap),
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(text = title, style = SettingsTokens.RowTitleStyle, maxLines = 2)
                Text(text = description, style = SettingsTokens.RowSummaryStyle)
                if (!unavailableNote.isNullOrBlank()) {
                    Text(
                        text = unavailableNote,
                        style = SettingsTokens.RowSummaryStyle.copy(color = SettingsTokens.StatusWarning),
                    )
                }
            }
            RadioButton(
                selected = selected,
                onClick = null,
                enabled = enabled,
                colors = RadioButtonDefaults.colors(
                    selectedColor = SettingsTokens.Purple,
                    unselectedColor = SettingsTokens.ChevronColor,
                ),
            )
        }
    }
}

/**
 * Shared single-choice sheet (Round 3 Part A5). Every "pick one" row uses this: a Material 3
 * bottom sheet on the card surface, a drag handle, a 18sp title and option rows with a radio at
 * the end. Selecting an option applies it immediately and closes the sheet; there is no Cancel
 * button, because tapping outside or pressing back dismisses it.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun <T> SettingsChoiceSheet(
    title: String,
    options: List<SettingsRadioOption<T>>,
    selectedValue: T,
    onSelect: (T) -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = SettingsTokens.GroupCardSurface,
        contentColor = SettingsTokens.TitleColor,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
        contentWindowInsets = { WindowInsets(0, 0, 0, 0) },
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 24.dp)
                .padding(bottom = 24.dp),
        ) {
            Text(
                text = title,
                style = SettingsTokens.SubPageTitleStyle.copy(fontSize = 18.sp),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(8.dp))
            LazyColumn(modifier = Modifier.fillMaxWidth()) {
                itemsIndexed(options) { index, option ->
                    if (index > 0) {
                        HorizontalDivider(
                            thickness = SettingsTokens.DividerThickness,
                            color = SettingsTokens.DividerColor,
                        )
                    }
                    val selected = option.value == selectedValue
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .defaultMinSize(minHeight = SettingsTokens.RowMinHeight)
                            .vrkaSelectable(
                                shape = RoundedCornerShape(12.dp),
                                selected = selected,
                                onClick = {
                                    onSelect(option.value)
                                    onDismiss()
                                },
                                role = Role.RadioButton,
                            )
                            .padding(horizontal = 8.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(SettingsTokens.RowChildGap),
                    ) {
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            Text(
                                text = option.label,
                                style = if (option.isMono) {
                                    SettingsTokens.MonoValueStyle.copy(
                                        fontSize = 15.sp,
                                        color = if (selected) SettingsTokens.Purple else SettingsTokens.TitleColor,
                                    )
                                } else {
                                    SettingsTokens.RowTitleStyle.copy(
                                        fontSize = 16.sp,
                                        color = if (selected) SettingsTokens.Purple else SettingsTokens.TitleColor,
                                    )
                                },
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                            if (!option.description.isNullOrBlank()) {
                                Text(
                                    text = option.description,
                                    style = SettingsTokens.RowSummaryStyle,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                        Box(
                            modifier = Modifier.size(24.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            RadioButton(
                                selected = selected,
                                onClick = null,
                                colors = RadioButtonDefaults.colors(
                                    selectedColor = SettingsTokens.Purple,
                                    unselectedColor = SettingsTokens.ChevronColor,
                                ),
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * Width threshold retained for component layout responsiveness unit coverage.
 */
internal const val COMPONENT_HEADER_STACK_WIDTH_DP = 320

internal fun componentHeaderStacks(availableWidth: Dp): Boolean =
    availableWidth < COMPONENT_HEADER_STACK_WIDTH_DP.dp

internal enum class ComponentCardAction {
    NONE,
    RETRY,
    UPDATE,
}

internal fun componentCardAction(comp: ComponentStatus): ComponentCardAction = when {
    comp.updateState == ComponentUpdateState.UPDATE_FAILED ||
        comp.checkState == ComponentCheckState.CHECK_FAILED -> ComponentCardAction.RETRY
    comp.checkState == ComponentCheckState.UPDATE_AVAILABLE -> ComponentCardAction.UPDATE
    else -> ComponentCardAction.NONE
}

@Composable
internal fun ComponentStatusRow(
    comp: ComponentStatus,
    highlighted: Boolean = false,
) {
    val context = LocalContext.current
    val presentation = ComponentStatusPresentation.from(context, comp)
    val chipKind = when (presentation.tone) {
        ComponentStatusTone.SUCCESS -> SettingsStatusChipKind.Ok
        ComponentStatusTone.WARNING -> SettingsStatusChipKind.Warning
        ComponentStatusTone.ERROR -> SettingsStatusChipKind.Error
        ComponentStatusTone.ACCENT -> SettingsStatusChipKind.Info
        ComponentStatusTone.NEUTRAL -> SettingsStatusChipKind.Neutral
    }
    val versionLine = when {
        comp.installedVersion.isBlank() && comp.isResolvingInstalledVersion ->
            stringResource(R.string.status_resolving)
        comp.installedVersion.isBlank() || comp.installedVersion.equals("Unknown", ignoreCase = true) ->
            stringResource(R.string.status_unavailable)
        else -> ComponentStatusPresentation.versionLabel(comp.installedVersion, comp.id)
    }

    SettingsHighlightableRowBox(highlighted = highlighted) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(SettingsTokens.RowChildGap),
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = comp.name,
                    style = SettingsTokens.RowTitleStyle,
                )
                Text(
                    text = versionLine,
                    style = SettingsTokens.MonoValueStyle,
                )
                presentation.secondaryText?.let { detail ->
                    Text(
                        text = detail,
                        style = SettingsTokens.RowSummaryStyle.copy(
                            color = if (comp.error != null) SettingsTokens.StatusError else SettingsTokens.SummaryColor,
                        ),
                    )
                }
            }
            SettingsStatusChip(
                text = presentation.label,
                kind = chipKind,
            )
        }
    }
}

internal fun formatRelativeTime(
    rawContext: Context,
    timestampMs: Long,
    nowMs: Long = System.currentTimeMillis(),
): String {
    val context = LocaleHelper.localizedContext(rawContext)
    val safeTimestamp = timestampMs.coerceAtMost(nowMs)
    val diffMs = (nowMs - safeTimestamp).coerceAtLeast(0L)
    if (diffMs < DateUtils.MINUTE_IN_MILLIS) {
        return context.getString(R.string.time_just_now)
    }
    val locale = LocaleHelper.activeLocale(context)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
        val uLocale = ULocale.forLocale(locale)
        val formatter = RelativeDateTimeFormatter.getInstance(
            uLocale,
            null,
            RelativeDateTimeFormatter.Style.SHORT,
            DisplayContext.CAPITALIZATION_FOR_BEGINNING_OF_SENTENCE,
        )
        val minutes = diffMs / DateUtils.MINUTE_IN_MILLIS
        val hours = diffMs / DateUtils.HOUR_IN_MILLIS
        val days = diffMs / DateUtils.DAY_IN_MILLIS
        val formatted = when {
            minutes < 60L -> formatter.format(
                minutes.toDouble(),
                RelativeDateTimeFormatter.Direction.LAST,
                RelativeDateTimeFormatter.RelativeUnit.MINUTES,
            )
            hours < 24L -> formatter.format(
                hours.toDouble(),
                RelativeDateTimeFormatter.Direction.LAST,
                RelativeDateTimeFormatter.RelativeUnit.HOURS,
            )
            days < 7L -> formatter.format(
                days.toDouble(),
                RelativeDateTimeFormatter.Direction.LAST,
                RelativeDateTimeFormatter.RelativeUnit.DAYS,
            )
            else -> DateFormat.getDateInstance(DateFormat.MEDIUM, uLocale).format(Date(safeTimestamp))
        }
        if (!formatted.isNullOrBlank()) return formatted
    }
    return DateUtils.getRelativeTimeSpanString(
        safeTimestamp,
        nowMs,
        DateUtils.MINUTE_IN_MILLIS,
        DateUtils.FORMAT_ABBREV_RELATIVE,
    ).toString()
}

internal tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}
