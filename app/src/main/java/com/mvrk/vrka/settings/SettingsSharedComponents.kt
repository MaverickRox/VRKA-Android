package com.mvrk.vrka

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import androidx.annotation.DrawableRes
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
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

    Surface(
        shape = RoundedCornerShape(SettingsTokens.GroupCardCornerRadius),
        color = SettingsTokens.GroupCardSurface,
        tonalElevation = 0.dp,
        shadowElevation = 0.dp,
        modifier = modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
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
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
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
    content: @Composable () -> Unit,
) {
    val highlightBg by animateColorAsState(
        targetValue = if (highlighted) SettingsTokens.RowHighlightTint else Color.Transparent,
        animationSpec = tween(durationMillis = 250),
        label = "setting_row_highlight",
    )
    val clickableModifier = if (onClick != null) {
        Modifier.clickable(enabled = enabled, onClick = onClick)
    } else {
        Modifier
    }
    Box(
        modifier = modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = SettingsTokens.RowMinHeight)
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
        ) {
            Icon(
                painter = painterResource(iconRes),
                contentDescription = null,
                tint = SettingsTokens.Purple,
                modifier = Modifier.size(SettingsTokens.IconSize),
            )
            Spacer(Modifier.width(SettingsTokens.IconTextGap))
            Text(
                text = title,
                style = SettingsTokens.RowTitleStyle,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (showAttentionDot) {
                Spacer(Modifier.width(8.dp))
                Box(
                    modifier = Modifier
                        .size(SettingsTokens.StatusDotSize)
                        .clip(CircleShape)
                        .background(SettingsTokens.Purple),
                )
            }
            if (!trailingText.isNullOrBlank()) {
                Spacer(Modifier.width(8.dp))
                Text(
                    text = trailingText,
                    style = SettingsTokens.RowSummaryStyle,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Spacer(Modifier.width(8.dp))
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
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = title,
                    style = SettingsTokens.RowTitleStyle,
                    color = if (enabled) SettingsTokens.TitleColor else SettingsTokens.SummaryColor,
                )
                if (!summary.isNullOrBlank()) {
                    Text(
                        text = summary,
                        style = SettingsTokens.RowSummaryStyle,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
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
        ) {
            Column(
                modifier = Modifier
                    .weight(1f)
                    .padding(end = 12.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = title,
                    style = SettingsTokens.RowTitleStyle,
                    color = if (enabled) SettingsTokens.TitleColor else SettingsTokens.SummaryColor,
                )
                if (!summary.isNullOrBlank()) {
                    Text(
                        text = summary,
                        style = SettingsTokens.RowSummaryStyle,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Text(
                text = currentValue,
                style = if (isValueMono) SettingsTokens.MonoValueStyle else SettingsTokens.RowSummaryStyle,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.widthIn(max = 140.dp),
            )
            Spacer(Modifier.width(6.dp))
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
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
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
                    activeTickColor = Color.Transparent,
                    inactiveTickColor = Color.Transparent,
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
) {
    SettingsHighlightableRowBox(
        highlighted = highlighted,
        onClick = onClick,
        enabled = enabled,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(
                modifier = Modifier
                    .weight(1f)
                    .padding(end = 12.dp),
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
                )
                if (!summary.isNullOrBlank()) {
                    Text(
                        text = summary,
                        style = SettingsTokens.RowSummaryStyle,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            if (!trailingText.isNullOrBlank()) {
                Text(
                    text = trailingText,
                    style = SettingsTokens.RowSummaryStyle,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
internal fun SettingsInfoRow(
    title: String,
    value: String? = null,
    isValueMono: Boolean = false,
    summary: String? = null,
    isSummaryMono: Boolean = false,
    statusDotColor: Color? = null,
    showChevron: Boolean = false,
    highlighted: Boolean = false,
    onClick: (() -> Unit)? = null,
) {
    SettingsHighlightableRowBox(
        highlighted = highlighted,
        onClick = onClick,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(
                modifier = Modifier
                    .weight(1f)
                    .padding(end = 12.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = title,
                    style = SettingsTokens.RowTitleStyle,
                )
                if (!summary.isNullOrBlank()) {
                    Text(
                        text = summary,
                        style = if (isSummaryMono) SettingsTokens.MonoValueStyle else SettingsTokens.RowSummaryStyle,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            if (!value.isNullOrBlank()) {
                Text(
                    text = value,
                    style = if (isValueMono) SettingsTokens.MonoValueStyle else SettingsTokens.RowSummaryStyle,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (statusDotColor != null) {
                Spacer(Modifier.width(10.dp))
                Box(
                    modifier = Modifier
                        .size(SettingsTokens.StatusDotSize)
                        .clip(CircleShape)
                        .background(statusDotColor),
                )
            }
            if (showChevron) {
                Spacer(Modifier.width(8.dp))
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
)

@Composable
internal fun <T> SettingsRadioDialog(
    title: String,
    options: List<SettingsRadioOption<T>>,
    selectedValue: T,
    onSelect: (T) -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(SettingsTokens.GroupCardCornerRadius),
        containerColor = SettingsTokens.GroupCardSurface,
        title = {
            Text(
                text = title,
                style = SettingsTokens.SubPageTitleStyle.copy(fontSize = 19.sp),
            )
        },
        text = {
            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 380.dp),
            ) {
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
                            .defaultMinSize(minHeight = 52.dp)
                            .selectable(
                                selected = selected,
                                onClick = {
                                    onSelect(option.value)
                                    onDismiss()
                                },
                                role = Role.RadioButton,
                            )
                            .padding(horizontal = 4.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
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
                            modifier = Modifier
                                .weight(1f)
                                .widthIn(min = 0.dp)
                                .padding(end = 12.dp),
                        )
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
        },
        confirmButton = {},
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(
                    text = stringResource(R.string.fallback_cancel),
                    style = SettingsTokens.RowSummaryStyle,
                )
            }
        },
    )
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
    val dotColor = when (presentation.tone) {
        ComponentStatusTone.SUCCESS -> SettingsTokens.StatusOk
        ComponentStatusTone.WARNING -> SettingsTokens.StatusWarning
        ComponentStatusTone.ERROR -> SettingsTokens.StatusError
        ComponentStatusTone.ACCENT -> SettingsTokens.Purple
        ComponentStatusTone.NEUTRAL -> SettingsTokens.StatusIdle
    }
    val versionLine = when {
        comp.installedVersion.isBlank() && comp.isResolvingInstalledVersion ->
            stringResource(R.string.status_resolving)
        comp.installedVersion.isBlank() || comp.installedVersion.equals("Unknown", ignoreCase = true) ->
            stringResource(R.string.status_unavailable)
        else -> ComponentStatusPresentation.versionLabel(comp.installedVersion)
    }

    SettingsHighlightableRowBox(highlighted = highlighted) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(
                modifier = Modifier
                    .weight(1f)
                    .padding(end = 12.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = comp.name,
                    style = SettingsTokens.RowTitleStyle,
                )
                Text(
                    text = versionLine,
                    style = SettingsTokens.MonoValueStyle,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                presentation.secondaryText?.let { detail ->
                    Text(
                        text = detail,
                        style = SettingsTokens.RowSummaryStyle.copy(
                            color = if (comp.error != null) SettingsTokens.StatusError else SettingsTokens.SummaryColor,
                        ),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Text(
                text = presentation.label,
                style = SettingsTokens.RowSummaryStyle,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.width(10.dp))
            Box(
                modifier = Modifier
                    .size(SettingsTokens.StatusDotSize)
                    .clip(CircleShape)
                    .background(dotColor),
            )
        }
    }
}

internal tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}
