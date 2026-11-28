package com.mvrk.vrka

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import androidx.annotation.DrawableRes
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
internal fun SettingsHeading(text: String) {
    Text(
        text = text.uppercase(),
        style = MaterialTheme.typography.labelSmall.copy(
            fontFamily = VrkaMonoFamily,
            letterSpacing = 1.2.sp,
        ),
        fontWeight = FontWeight.Bold,
        color = VrkaTokens.TextTertiary,
        modifier = Modifier.padding(top = 22.dp, bottom = 8.dp, start = 4.dp),
    )
}

@Composable
internal fun HighlightableSettingCard(
    highlighted: Boolean,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    val borderColor by animateColorAsState(
        targetValue = if (highlighted) VrkaTokens.Accent else VrkaTokens.BorderSubtle,
        animationSpec = tween(durationMillis = 320),
        label = "setting highlight border",
    )
    val containerColor by animateColorAsState(
        targetValue = if (highlighted) VrkaTokens.AccentContainer.copy(alpha = 0.28f) else VrkaTokens.SurfaceCard,
        animationSpec = tween(durationMillis = 320),
        label = "setting highlight fill",
    )
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = containerColor,
        border = BorderStroke(if (highlighted) 1.5.dp else 1.dp, borderColor),
        modifier = modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 10.dp),
        ) {
            content()
        }
    }
}

@Composable
internal fun SettingsCategoryCard(
    title: String,
    subtitle: String,
    @DrawableRes iconRes: Int,
    badgeText: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = VrkaTokens.SurfaceCard,
        border = BorderStroke(1.dp, VrkaTokens.BorderSubtle),
        modifier = modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = VrkaTokens.AccentContainer,
                border = BorderStroke(1.dp, VrkaTokens.BorderActive),
                modifier = Modifier.size(38.dp),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        painter = painterResource(iconRes),
                        contentDescription = null,
                        tint = VrkaTokens.AccentLight,
                        modifier = Modifier.size(19.dp),
                    )
                }
            }
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = VrkaTokens.TextPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = VrkaTokens.TextSecondary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            VrkaStatusBadge(badgeText, VrkaTokens.TextSecondary, isMonospace = true)
            Icon(
                painter = painterResource(R.drawable.ic_chevron_right),
                contentDescription = null,
                tint = VrkaTokens.TextTertiary,
                modifier = Modifier.size(18.dp),
            )
        }
    }
}

@Composable
internal fun BrowserStatusBadge(state: BrowserSubsystemState) {
    val label = when (state) {
        BrowserSubsystemState.BUNDLED -> stringResource(R.string.status_bundled)
        BrowserSubsystemState.ACTIVE -> stringResource(R.string.status_active)
        BrowserSubsystemState.INSTALLED_IDLE -> stringResource(R.string.status_installed_idle)
        BrowserSubsystemState.READY -> stringResource(R.string.comp_status_ready)
        BrowserSubsystemState.IDLE -> stringResource(R.string.status_idle)
        BrowserSubsystemState.UNAVAILABLE -> stringResource(R.string.status_not_started)
    }
    val color = when (state) {
        BrowserSubsystemState.ACTIVE -> VrkaTokens.Success
        BrowserSubsystemState.BUNDLED,
        BrowserSubsystemState.READY -> VrkaTokens.AccentLight
        BrowserSubsystemState.INSTALLED_IDLE,
        BrowserSubsystemState.IDLE -> VrkaTokens.TextTertiary
        BrowserSubsystemState.UNAVAILABLE -> VrkaTokens.Error
    }
    VrkaStatusBadge(label, color, isMonospace = true)
}

/**
 * Width at which the component card stops placing the status badge and action button beside
 * the version text. A 360 dp phone leaves 288 dp of card content; German labels such as
 * "Update verfügbar" plus "Jetzt aktualisieren" do not fit in that space, so below this
 * threshold the actions move under the text instead of being clipped.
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
    onCheck: () -> Unit,
    onUpdate: () -> Unit,
) {
    val context = LocalContext.current
    val componentStatus = ComponentStatusPresentation.from(context, comp)
    val statusColor = when (componentStatus.tone) {
        ComponentStatusTone.SUCCESS -> VrkaTokens.Success
        ComponentStatusTone.WARNING -> VrkaTokens.Warning
        ComponentStatusTone.ERROR -> VrkaTokens.Error
        ComponentStatusTone.ACCENT -> VrkaTokens.AccentLight
        ComponentStatusTone.NEUTRAL -> VrkaTokens.TextTertiary
    }
    val displayInstalledText = when {
        comp.installedVersion.isBlank() && comp.isResolvingInstalledVersion -> stringResource(R.string.status_resolving)
        comp.installedVersion.isBlank() || comp.installedVersion.equals("Unknown", ignoreCase = true) ->
            stringResource(R.string.status_unavailable)
        else -> stringResource(R.string.status_installed, ComponentStatusPresentation.versionLabel(comp.installedVersion))
    }
    val action = componentCardAction(comp)

    val actionButton: @Composable () -> Unit = {
        when (action) {
            ComponentCardAction.RETRY -> VrkaOutlinedButton(
                text = stringResource(R.string.action_retry),
                onClick = {
                    if (comp.updateState == ComponentUpdateState.UPDATE_FAILED) onUpdate() else onCheck()
                },
                height = 32.dp,
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
            )
            ComponentCardAction.UPDATE -> VrkaOutlinedButton(
                text = stringResource(R.string.btn_update_now),
                onClick = onUpdate,
                height = 32.dp,
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
            )
            ComponentCardAction.NONE -> Unit
        }
    }
    val badge: @Composable () -> Unit = {
        VrkaStatusBadge(componentStatus.label, statusColor, isMonospace = true)
    }
    val details: @Composable () -> Unit = {
        Column(modifier = Modifier.fillMaxWidth()) {
            Text(
                text = comp.name,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.SemiBold,
                color = VrkaTokens.TextPrimary,
            )
            Text(
                text = displayInstalledText,
                style = MaterialTheme.typography.bodySmall.copy(fontFamily = VrkaMonoFamily),
                color = VrkaTokens.TextSecondary,
                modifier = Modifier.padding(top = 2.dp),
            )
            componentStatus.secondaryText?.let { resultText ->
                Text(
                    text = resultText,
                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = VrkaMonoFamily),
                    color = if (comp.error != null) VrkaTokens.Error else VrkaTokens.TextSecondary,
                    modifier = Modifier.padding(top = 2.dp),
                )
            }
        }
    }

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 12.dp),
    ) {
        if (componentHeaderStacks(maxWidth)) {
            Column(modifier = Modifier.fillMaxWidth()) {
                Box(modifier = Modifier.fillMaxWidth()) { details() }
                Spacer(Modifier.height(8.dp))
                badge()
                if (action != ComponentCardAction.NONE) {
                    Spacer(Modifier.height(8.dp))
                    actionButton()
                }
            }
        } else {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.Top,
            ) {
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .padding(end = 12.dp),
                ) {
                    details()
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.padding(top = 2.dp),
                ) {
                    badge()
                    actionButton()
                }
            }
        }
    }
}

internal tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}
