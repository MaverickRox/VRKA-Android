package com.mvrk.vrka.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.res.stringResource
import com.mvrk.vrka.ComponentStatus
import com.mvrk.vrka.ComponentUpdateState
import com.mvrk.vrka.LocalVrkaFontFamily
import com.mvrk.vrka.R
import com.mvrk.vrka.worker.ComponentFailureFormatter
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.mvrk.vrka.LocalVrkaColors
import com.mvrk.vrka.SpaceMono
import com.mvrk.vrka.StandardDarkVrkaColors
import com.mvrk.vrka.VrkaMonoFamily
import com.mvrk.vrka.VrkaTokens
import com.mvrk.vrka.update.AppReleaseInfo
import com.mvrk.vrka.update.AppUpdateDownloadState
import java.util.Locale

@Composable
fun AppUpdateDialog(
    release: AppReleaseInfo,
    downloadState: AppUpdateDownloadState,
    onDownloadClick: () -> Unit,
    onDismissClick: () -> Unit,
    onInstallClick: () -> Unit = onDownloadClick,
) {
    Dialog(
        onDismissRequest = {
            if (downloadState !is AppUpdateDownloadState.Downloading) {
                onDismissClick()
            }
        },
        properties = DialogProperties(
            dismissOnBackPress = downloadState !is AppUpdateDownloadState.Downloading,
            dismissOnClickOutside = downloadState !is AppUpdateDownloadState.Downloading,
            usePlatformDefaultWidth = false,
        ),
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth(0.92f)
                .padding(vertical = 24.dp),
            shape = RoundedCornerShape(22.dp),
            color = VrkaTokens.SurfaceCard,
            contentColor = VrkaTokens.TextPrimary,
            border = BorderStroke(1.dp, VrkaTokens.BorderSubtle),
            tonalElevation = 6.dp,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(20.dp),
            ) {
                // Header
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.update_dialog_title),
                            style = MaterialTheme.typography.titleLarge.copy(
                                fontFamily = VrkaMonoFamily,
                                fontWeight = FontWeight.Bold,
                                letterSpacing = 0.5.sp,
                            ),
                            color = VrkaTokens.TextPrimary,
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = stringResource(R.string.update_dialog_version_available, release.version),
                            style = MaterialTheme.typography.bodySmall.copy(
                                fontFamily = VrkaMonoFamily,
                            ),
                            color = VrkaTokens.TextSecondary,
                        )
                    }

                    // Version Tag Badge
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = VrkaTokens.AccentContainer,
                        border = BorderStroke(1.dp, VrkaTokens.Accent.copy(alpha = 0.4f)),
                    ) {
                        Text(
                            text = "v${release.version}",
                            style = MaterialTheme.typography.labelSmall.copy(
                                fontFamily = VrkaMonoFamily,
                                fontWeight = FontWeight.Bold,
                            ),
                            color = VrkaTokens.Accent,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                        )
                    }
                }

                if (release.apkSizeBytes > 0 || release.publishedAt.isNotBlank()) {
                    Spacer(modifier = Modifier.height(8.dp))
                    val locale = com.mvrk.vrka.LocaleHelper.activeLocale(androidx.compose.ui.platform.LocalContext.current)
                    val metaParts = buildList {
                        if (release.apkSizeBytes > 0) add(formatFileSize(release.apkSizeBytes, locale))
                        if (release.publishedAt.isNotBlank()) add(formatPublishedDate(release.publishedAt))
                    }
                    Text(
                        text = metaParts.joinToString(" • "),
                        style = MaterialTheme.typography.labelSmall.copy(
                            fontFamily = VrkaMonoFamily,
                            fontSize = 11.sp,
                        ),
                        color = VrkaTokens.TextTertiary,
                    )
                }

                Spacer(modifier = Modifier.height(14.dp))

                // Changelog scrollable container
                Text(
                    text = stringResource(R.string.update_dialog_release_notes),
                    style = MaterialTheme.typography.labelSmall.copy(
                        fontFamily = VrkaMonoFamily,
                        fontWeight = FontWeight.SemiBold,
                    ),
                    color = VrkaTokens.TextSecondary,
                    modifier = Modifier.padding(bottom = 6.dp),
                )

                val vrkaColors = LocalVrkaColors.current
                val vrkaMono = VrkaMonoFamily
                val scrollState = rememberScrollState()
                val markdownCodeBg = VrkaTokens.SurfaceElevated
                val markdownLinkColor = if (vrkaColors.isLight) VrkaTokens.Accent else VrkaTokens.AccentLight
                val parsedNotes = remember(release.body, markdownCodeBg, markdownLinkColor, vrkaMono) {
                    parseMarkdownToAnnotatedString(
                        markdown = release.body,
                        codeBackground = markdownCodeBg,
                        linkColor = markdownLinkColor,
                        monoFontFamily = vrkaMono,
                    )
                }

                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 100.dp, max = 240.dp),
                    shape = RoundedCornerShape(12.dp),
                    color = VrkaTokens.SurfaceInset,
                    border = BorderStroke(1.dp, VrkaTokens.BorderSubtle),
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .verticalScroll(scrollState)
                            .padding(14.dp),
                    ) {
                        if (parsedNotes.isBlank()) {
                            Text(
                                text = stringResource(R.string.update_dialog_no_notes),
                                style = MaterialTheme.typography.bodySmall.copy(
                                    fontFamily = VrkaMonoFamily,
                                    fontStyle = FontStyle.Italic,
                                ),
                                color = VrkaTokens.TextTertiary,
                            )
                        } else {
                            Text(
                                text = parsedNotes,
                                style = MaterialTheme.typography.bodySmall.copy(
                                    fontFamily = VrkaMonoFamily,
                                    lineHeight = 19.sp,
                                ),
                                color = VrkaTokens.TextPrimary,
                            )
                        }
                    }
                }

                // Download Progress / Status
                when (downloadState) {
                    is AppUpdateDownloadState.Downloading -> {
                        Spacer(modifier = Modifier.height(16.dp))
                        Column(modifier = Modifier.fillMaxWidth()) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Text(
                                    text = stringResource(R.string.update_dialog_downloading),
                                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = VrkaMonoFamily),
                                    color = VrkaTokens.TextSecondary,
                                )
                                Text(
                                    text = "${(downloadState.progress * 100).toInt()}%",
                                    style = MaterialTheme.typography.bodySmall.copy(
                                        fontFamily = VrkaMonoFamily,
                                        fontWeight = FontWeight.Bold,
                                    ),
                                    color = VrkaTokens.Accent,
                                )
                            }
                            Spacer(modifier = Modifier.height(6.dp))
                            LinearProgressIndicator(
                                progress = { downloadState.progress },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(6.dp),
                                color = VrkaTokens.Accent,
                                trackColor = VrkaTokens.SurfaceInset,
                                strokeCap = StrokeCap.Round,
                            )
                            if (downloadState.totalBytes > 0) {
                                Spacer(modifier = Modifier.height(4.dp))
                                val locale = com.mvrk.vrka.LocaleHelper.activeLocale(androidx.compose.ui.platform.LocalContext.current)
                                Text(
                                    text = "${formatFileSize(downloadState.downloadedBytes, locale)} / ${formatFileSize(downloadState.totalBytes, locale)}",
                                    style = MaterialTheme.typography.labelSmall.copy(
                                        fontFamily = VrkaMonoFamily,
                                        fontSize = 11.sp,
                                    ),
                                    color = VrkaTokens.TextTertiary,
                                    modifier = Modifier.align(Alignment.End),
                                )
                            }
                        }
                    }
                    is AppUpdateDownloadState.Installing -> {
                        Spacer(modifier = Modifier.height(16.dp))
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(16.dp),
                                strokeWidth = 2.dp,
                                color = VrkaTokens.Accent,
                            )
                            Text(
                                text = stringResource(R.string.update_dialog_preparing_installer),
                                style = MaterialTheme.typography.bodySmall.copy(fontFamily = VrkaMonoFamily),
                                color = VrkaTokens.TextSecondary,
                            )
                        }
                    }
                    is AppUpdateDownloadState.Error -> {
                        Spacer(modifier = Modifier.height(12.dp))
                        Text(
                            text = downloadState.message,
                            style = MaterialTheme.typography.bodySmall.copy(fontFamily = VrkaMonoFamily),
                            color = VrkaTokens.Error,
                        )
                    }
                    else -> Unit
                }

                Spacer(modifier = Modifier.height(20.dp))

                // Action buttons
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (downloadState !is AppUpdateDownloadState.Downloading) {
                        TextButton(
                            onClick = onDismissClick,
                            shape = RoundedCornerShape(10.dp),
                        ) {
                            Text(
                                text = stringResource(R.string.btn_later),
                                style = MaterialTheme.typography.bodyMedium.copy(
                                    fontFamily = VrkaMonoFamily,
                                    fontWeight = FontWeight.SemiBold,
                                ),
                                color = VrkaTokens.TextSecondary,
                            )
                        }
                        Spacer(modifier = Modifier.width(8.dp))
                    }

                    val onSuccessColor = if (vrkaColors.isLight) {
                        MaterialTheme.colorScheme.onPrimary
                    } else {
                        MaterialTheme.colorScheme.background
                    }
                    when (downloadState) {
                        is AppUpdateDownloadState.Downloading -> {
                            Button(
                                onClick = {},
                                enabled = false,
                                shape = RoundedCornerShape(10.dp),
                                colors = ButtonDefaults.buttonColors(
                                    disabledContainerColor = VrkaTokens.Accent.copy(alpha = 0.4f),
                                    disabledContentColor = MaterialTheme.colorScheme.onPrimary.copy(alpha = 0.7f),
                                ),
                            ) {
                                Text(
                                    text = stringResource(R.string.btn_downloading),
                                    style = MaterialTheme.typography.bodyMedium.copy(
                                        fontFamily = VrkaMonoFamily,
                                        fontWeight = FontWeight.Bold,
                                    ),
                                )
                            }
                        }
                        is AppUpdateDownloadState.ReadyToInstall -> {
                            Button(
                                onClick = onInstallClick,
                                shape = RoundedCornerShape(10.dp),
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = VrkaTokens.Success,
                                    contentColor = onSuccessColor,
                                ),
                            ) {
                                Text(
                                    text = stringResource(R.string.btn_install),
                                    style = MaterialTheme.typography.bodyMedium.copy(
                                        fontFamily = VrkaMonoFamily,
                                        fontWeight = FontWeight.Bold,
                                    ),
                                )
                            }
                        }
                        is AppUpdateDownloadState.Error -> {
                            Button(
                                onClick = onDownloadClick,
                                shape = RoundedCornerShape(10.dp),
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = VrkaTokens.Accent,
                                    contentColor = MaterialTheme.colorScheme.onPrimary,
                                ),
                            ) {
                                Text(
                                    text = stringResource(R.string.action_retry),
                                    style = MaterialTheme.typography.bodyMedium.copy(
                                        fontFamily = VrkaMonoFamily,
                                        fontWeight = FontWeight.Bold,
                                    ),
                                )
                            }
                        }
                        else -> {
                            Button(
                                onClick = onDownloadClick,
                                shape = RoundedCornerShape(10.dp),
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = VrkaTokens.Accent,
                                    contentColor = MaterialTheme.colorScheme.onPrimary,
                                ),
                            ) {
                                Text(
                                    text = stringResource(R.string.btn_download_update),
                                    style = MaterialTheme.typography.bodyMedium.copy(
                                        fontFamily = VrkaMonoFamily,
                                        fontWeight = FontWeight.Bold,
                                    ),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * Lightweight, safe Markdown-to-AnnotatedString parser.
 * Supports headings (#, ##, ###), bullet lists (*, -), bold text (**bold**),
 * inline code (`code`), URLs, and line breaks without heavy external dependencies.
 */
fun parseMarkdownToAnnotatedString(
    markdown: String,
    codeBackground: Color = StandardDarkVrkaColors.surfaceElevated,
    linkColor: Color = StandardDarkVrkaColors.accentLight,
    monoFontFamily: FontFamily = SpaceMono,
): AnnotatedString {
    if (markdown.isBlank()) return AnnotatedString("")

    return buildAnnotatedString {
        val lines = markdown.lines()
        var isFirstLine = true

        for (line in lines) {
            val trimmed = line.trim()

            if (!isFirstLine) {
                append("\n")
            }
            isFirstLine = false

            when {
                trimmed.startsWith("### ") -> {
                    val content = trimmed.removePrefix("### ").trim()
                    pushStyle(SpanStyle(fontWeight = FontWeight.Bold, fontSize = 14.sp))
                    appendInlineFormattedText(content, codeBackground, linkColor, monoFontFamily)
                    pop()
                }
                trimmed.startsWith("## ") -> {
                    val content = trimmed.removePrefix("## ").trim()
                    pushStyle(SpanStyle(fontWeight = FontWeight.Bold, fontSize = 15.sp))
                    appendInlineFormattedText(content, codeBackground, linkColor, monoFontFamily)
                    pop()
                }
                trimmed.startsWith("# ") -> {
                    val content = trimmed.removePrefix("# ").trim()
                    pushStyle(SpanStyle(fontWeight = FontWeight.Bold, fontSize = 16.sp))
                    appendInlineFormattedText(content, codeBackground, linkColor, monoFontFamily)
                    pop()
                }
                trimmed.startsWith("- ") || trimmed.startsWith("* ") -> {
                    val bulletText = trimmed.substring(2).trim()
                    append("• ")
                    appendInlineFormattedText(bulletText, codeBackground, linkColor, monoFontFamily)
                }
                trimmed.startsWith("> ") -> {
                    val quoteText = trimmed.removePrefix("> ").trim()
                    pushStyle(SpanStyle(fontStyle = FontStyle.Italic))
                    append("│ ")
                    appendInlineFormattedText(quoteText, codeBackground, linkColor, monoFontFamily)
                    pop()
                }
                else -> {
                    appendInlineFormattedText(trimmed, codeBackground, linkColor, monoFontFamily)
                }
            }
        }
    }
}

private fun AnnotatedString.Builder.appendInlineFormattedText(
    text: String,
    codeBackground: Color,
    linkColor: Color,
    monoFontFamily: FontFamily,
) {
    var cursor = 0
    val length = text.length

    while (cursor < length) {
        // Check for bold: **text**
        if (cursor + 1 < length && text[cursor] == '*' && text[cursor + 1] == '*') {
            val end = text.indexOf("**", cursor + 2)
            if (end != -1) {
                val boldContent = text.substring(cursor + 2, end)
                pushStyle(SpanStyle(fontWeight = FontWeight.Bold))
                append(boldContent)
                pop()
                cursor = end + 2
                continue
            }
        }

        // Check for inline code: `code`
        if (text[cursor] == '`') {
            val end = text.indexOf('`', cursor + 1)
            if (end != -1) {
                val codeContent = text.substring(cursor + 1, end)
                pushStyle(
                    SpanStyle(
                        fontFamily = monoFontFamily,
                        background = codeBackground,
                    ),
                )
                append(" $codeContent ")
                pop()
                cursor = end + 1
                continue
            }
        }

        // Check for markdown link: [text](url)
        if (text[cursor] == '[') {
            val closingBracket = text.indexOf(']', cursor + 1)
            if (closingBracket != -1 && closingBracket + 1 < length && text[closingBracket + 1] == '(') {
                val closingParen = text.indexOf(')', closingBracket + 2)
                if (closingParen != -1) {
                    val linkText = text.substring(cursor + 1, closingBracket)
                    pushStyle(
                        SpanStyle(
                            color = linkColor,
                            textDecoration = TextDecoration.Underline,
                        ),
                    )
                    append(linkText)
                    pop()
                    cursor = closingParen + 1
                    continue
                }
            }
        }

        // Default: append single character
        append(text[cursor])
        cursor++
    }
}

private fun formatFileSize(bytes: Long, locale: Locale = Locale.US): String {
    if (bytes <= 0) return ""
    val kb = bytes / 1024.0
    val mb = kb / 1024.0
    val gb = mb / 1024.0
    return when {
        gb >= 1.0 -> String.format(locale, "%.1f GB", gb)
        mb >= 1.0 -> String.format(locale, "%.1f MB", mb)
        else -> String.format(locale, "%.0f KB", kb)
    }
}

private fun formatPublishedDate(dateStr: String): String {
    return if (dateStr.length >= 10) dateStr.substring(0, 10) else dateStr
}

@Composable
fun ComponentStartupUpdateDialog(
    dialogData: com.mvrk.vrka.StartupUpdateDialogData,
    componentStatuses: Map<String, ComponentStatus> = emptyMap(),
    onUpdateNow: () -> Unit,
    onRetryComponent: (String) -> Unit = {},
    onDismiss: () -> Unit,
) {
    val activeStatuses = dialogData.updates.mapNotNull { componentStatuses[it.id] }
    val anyUpdating = activeStatuses.any { it.isUpdating }
    val bodyFont = LocalVrkaFontFamily.current

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            dismissOnBackPress = true,
            dismissOnClickOutside = !anyUpdating,
            usePlatformDefaultWidth = false,
        ),
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth(0.92f)
                .heightIn(max = 640.dp)
                .padding(vertical = 20.dp),
            shape = RoundedCornerShape(22.dp),
            color = VrkaTokens.SurfaceCard,
            contentColor = VrkaTokens.TextPrimary,
            border = BorderStroke(1.dp, VrkaTokens.BorderSubtle),
            tonalElevation = 6.dp,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(20.dp),
            ) {
                Text(
                    text = stringResource(R.string.component_dialog_title),
                    style = MaterialTheme.typography.titleLarge.copy(
                        fontFamily = bodyFont,
                        fontWeight = FontWeight.Bold,
                    ),
                    color = VrkaTokens.TextPrimary,
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = stringResource(R.string.component_dialog_subtitle),
                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = bodyFont),
                    color = VrkaTokens.TextSecondary,
                )

                Spacer(modifier = Modifier.height(16.dp))

                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f, fill = false)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    dialogData.updates.forEach { item ->
                        val live = componentStatuses[item.id]
                        val currentClean = com.mvrk.vrka.ComponentUpdateManager
                            .cleanVersionString(live?.installedVersion?.takeIf { it.isNotBlank() && !it.equals("Unknown", true) } ?: item.currentVersion)
                        val targetClean = com.mvrk.vrka.ComponentUpdateManager
                            .cleanVersionString(item.targetVersion)

                        Surface(
                            shape = RoundedCornerShape(16.dp),
                            color = VrkaTokens.SurfaceElevated,
                            border = BorderStroke(1.dp, VrkaTokens.BorderSubtle),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(14.dp),
                                verticalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        text = item.name,
                                        style = MaterialTheme.typography.titleSmall.copy(
                                            fontFamily = bodyFont,
                                            fontWeight = FontWeight.SemiBold,
                                        ),
                                        color = VrkaTokens.TextPrimary,
                                        modifier = Modifier.weight(1f),
                                    )
                                    if (live?.updateState == ComponentUpdateState.UPDATE_SUCCESS) {
                                        Text(
                                            text = stringResource(R.string.comp_status_updated),
                                            style = MaterialTheme.typography.labelSmall.copy(
                                                fontFamily = bodyFont,
                                                fontWeight = FontWeight.SemiBold,
                                            ),
                                            color = VrkaTokens.Success,
                                        )
                                    }
                                }

                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(IntrinsicSize.Min),
                                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                                ) {
                                    val currentDisplay = com.mvrk.vrka.ComponentStatusPresentation
                                        .versionLabel(currentClean, item.id)
                                    val targetDisplay = com.mvrk.vrka.ComponentStatusPresentation
                                        .versionLabel(targetClean, item.id)
                                    VersionComparisonBlock(
                                        label = stringResource(R.string.component_installed_label),
                                        version = currentDisplay,
                                        containerColor = VrkaTokens.SurfaceCard,
                                        borderColor = VrkaTokens.BorderSubtle,
                                        labelColor = VrkaTokens.TextSecondary,
                                        valueColor = VrkaTokens.TextPrimary,
                                        modifier = Modifier
                                            .weight(1f)
                                            .fillMaxHeight(),
                                    )
                                    VersionComparisonBlock(
                                        label = stringResource(R.string.component_new_label),
                                        version = targetDisplay,
                                        containerColor = VrkaTokens.AccentContainer,
                                        borderColor = VrkaTokens.Accent.copy(alpha = 0.45f),
                                        labelColor = VrkaTokens.AccentLight,
                                        valueColor = VrkaTokens.AccentLight,
                                        modifier = Modifier
                                            .weight(1f)
                                            .fillMaxHeight(),
                                    )
                                }

                                if (live?.isUpdating == true) {
                                    LinearProgressIndicator(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .height(4.dp),
                                        color = VrkaTokens.Accent,
                                        trackColor = VrkaTokens.SurfaceInset,
                                        strokeCap = StrokeCap.Round,
                                    )
                                    if (live.message.isNotBlank()) {
                                        Text(
                                            text = live.message,
                                            style = MaterialTheme.typography.bodySmall.copy(fontFamily = bodyFont),
                                            color = VrkaTokens.TextSecondary,
                                        )
                                    }
                                } else if (live?.updateState == ComponentUpdateState.UPDATE_FAILED && !live.error.isNullOrBlank()) {
                                    Text(
                                        text = ComponentFailureFormatter.formatStatusMessage(live.error),
                                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = bodyFont),
                                        color = VrkaTokens.Error,
                                    )
                                    TextButton(
                                        onClick = { onRetryComponent(item.id) },
                                        contentPadding = PaddingValues(horizontal = 4.dp, vertical = 2.dp),
                                    ) {
                                        Text(
                                            text = stringResource(R.string.action_retry),
                                            style = MaterialTheme.typography.labelMedium.copy(
                                                fontFamily = bodyFont,
                                                fontWeight = FontWeight.SemiBold,
                                            ),
                                            color = VrkaTokens.AccentLight,
                                        )
                                    }
                                }
                            }
                        }
                    }

                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = VrkaTokens.SurfaceInset,
                        border = BorderStroke(1.dp, VrkaTokens.BorderSubtle),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = stringResource(R.string.component_verification_notice),
                            style = MaterialTheme.typography.bodySmall.copy(fontFamily = bodyFont),
                            color = VrkaTokens.TextSecondary,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                        )
                    }
                }

                Spacer(modifier = Modifier.height(18.dp))

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(IntrinsicSize.Min),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    OutlinedButton(
                        onClick = onDismiss,
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight()
                            .heightIn(min = 48.dp),
                        shape = RoundedCornerShape(12.dp),
                        border = BorderStroke(1.dp, VrkaTokens.BorderSubtle),
                        colors = ButtonDefaults.outlinedButtonColors(
                            contentColor = VrkaTokens.TextSecondary,
                        ),
                    ) {
                        Text(
                            text = stringResource(R.string.btn_later),
                            style = MaterialTheme.typography.labelLarge.copy(
                                fontFamily = bodyFont,
                                fontWeight = FontWeight.SemiBold,
                            ),
                            textAlign = TextAlign.Center,
                        )
                    }

                    Button(
                        onClick = onUpdateNow,
                        enabled = !anyUpdating,
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight()
                            .heightIn(min = 48.dp),
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = VrkaTokens.Accent,
                            contentColor = VrkaTokens.TextPrimary,
                        ),
                    ) {
                        Text(
                            text = if (anyUpdating) {
                                stringResource(R.string.btn_updating_components)
                            } else {
                                stringResource(R.string.btn_update_now)
                            },
                            style = MaterialTheme.typography.labelLarge.copy(
                                fontFamily = bodyFont,
                                fontWeight = FontWeight.Bold,
                            ),
                            textAlign = TextAlign.Center,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun VersionComparisonBlock(
    label: String,
    version: String,
    containerColor: Color,
    borderColor: Color,
    labelColor: Color,
    valueColor: Color,
    modifier: Modifier = Modifier,
) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = containerColor,
        border = BorderStroke(1.dp, borderColor),
        modifier = modifier,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall.copy(
                    fontFamily = LocalVrkaFontFamily.current,
                ),
                color = labelColor,
            )
            Text(
                text = version,
                style = MaterialTheme.typography.bodyMedium.copy(
                    fontFamily = VrkaMonoFamily,
                    fontWeight = FontWeight.SemiBold,
                ),
                color = valueColor,
            )
        }
    }
}
