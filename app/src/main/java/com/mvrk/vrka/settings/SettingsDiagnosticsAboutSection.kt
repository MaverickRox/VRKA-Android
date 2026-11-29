package com.mvrk.vrka

import android.widget.Toast
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mvrk.vrka.BuildConfig
import com.mvrk.vrka.ComponentStatus
import com.mvrk.vrka.ComponentUpdateManager
import com.mvrk.vrka.R
import com.mvrk.vrka.ResumeEvent
import com.mvrk.vrka.ResumeReasonCode
import com.mvrk.vrka.SettingsRepository
import com.mvrk.vrka.AppSettings
import com.mvrk.vrka.VrkaTokens
import com.mvrk.vrka.engine.UnifiedProgressSnapshot
import com.mvrk.vrka.engine.MediaAssembly
import com.mvrk.vrka.runtime.YtDlpRuntimeManager
import com.mvrk.vrka.settings.SettingsRegistry
import com.mvrk.vrka.settings.SettingsTokens
import com.mvrk.vrka.update.AppUpdateCheckState
import com.mvrk.vrka.update.AppUpdateManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
internal fun SettingsDiagnosticsSection(
    diagnostics: List<DiagnosticEntry>,
    resumeEvents: List<ResumeEvent> = emptyList(),
    onClearDiagnostics: () -> Unit,
    highlighted: Boolean,
) {
    val context = LocalContext.current
    @Suppress("DEPRECATION")
    val clipboardManager = androidx.compose.ui.platform.LocalClipboardManager.current
    var expandedDiagnosticId by remember { mutableStateOf<String?>(null) }
    var showResumeTimings by remember { mutableStateOf(false) }
    var diagnosticExportEntry by remember { mutableStateOf<DiagnosticEntry?>(null) }
    var includeSourceUrl by remember { mutableStateOf(false) }

    SettingsSectionLabel(stringResource(R.string.settings_label_failure_logs))

    SettingsGroupCard {
        if (diagnostics.isEmpty()) {
            row {
                SettingsInfoRow(
                    title = stringResource(R.string.settings_status_no_failures),
                    summary = stringResource(R.string.diagnostics_empty),
                    statusDotColor = SettingsTokens.StatusOk,
                    highlighted = highlighted,
                )
            }
        } else {
            diagnostics.forEach { entry ->
                row {
                    val isExpanded = expandedDiagnosticId == entry.id
                    val timeStr = remember(entry.timestamp) {
                        SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date(entry.timestamp))
                    }
                    SettingsHighlightableRowBox(
                        highlighted = highlighted,
                        onClick = {
                            expandedDiagnosticId = if (isExpanded) null else entry.id
                        },
                    ) {
                        Column(modifier = Modifier.fillMaxWidth()) {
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
                                        text = entry.title.ifBlank { entry.url },
                                        style = SettingsTokens.RowTitleStyle,
                                    )
                                    Text(
                                        text = buildString {
                                            append(timeStr)
                                            append(" \u00B7 ")
                                            append(entry.failureCategory)
                                            append(" \u00B7 ")
                                            append(entry.stage)
                                        },
                                        style = SettingsTokens.RowSummaryStyle,
                                    )
                                }
                                Box(
                                    modifier = Modifier
                                        .size(SettingsTokens.StatusDotSize)
                                        .clip(CircleShape)
                                        .background(SettingsTokens.StatusError),
                                )
                            }

                            if (isExpanded) {
                                Spacer(Modifier.height(10.dp))
                                Surface(
                                    shape = RoundedCornerShape(14.dp),
                                    color = SettingsTokens.ScreenBackground,
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Column(
                                        modifier = Modifier.padding(12.dp),
                                        verticalArrangement = Arrangement.spacedBy(4.dp),
                                    ) {
                                        if (entry.summary.isNotBlank()) {
                                            Text(
                                                text = entry.summary,
                                                style = SettingsTokens.RowSummaryStyle.copy(color = SettingsTokens.StatusWarning),
                                            )
                                        }
                                        Text(
                                            text = "URL: ${entry.url}",
                                            style = SettingsTokens.MonoValueStyle.copy(fontSize = 11.sp),
                                        )
                                        Text(
                                            text = "Method: ${entry.acquisitionMethod}",
                                            style = SettingsTokens.MonoValueStyle.copy(fontSize = 11.sp),
                                        )
                                        if (entry.detail.isNotBlank()) {
                                            Text(
                                                text = entry.detail,
                                                style = SettingsTokens.MonoValueStyle.copy(
                                                    fontSize = 11.sp,
                                                    lineHeight = 15.sp,
                                                    color = SettingsTokens.TitleColor,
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
            row {
                val targetEntry = diagnostics.firstOrNull { it.id == expandedDiagnosticId } ?: diagnostics.first()
                SettingsActionRow(
                    title = stringResource(R.string.btn_copy_details),
                    trailingText = if (expandedDiagnosticId != null) null else stringResource(R.string.diagnostics_latest),
                    onClick = {
                        includeSourceUrl = false
                        diagnosticExportEntry = targetEntry
                    },
                )
            }
            row {
                SettingsActionRow(
                    title = stringResource(R.string.btn_clear_all),
                    trailingText = diagnostics.size.toString(),
                    destructive = true,
                    onClick = onClearDiagnostics,
                )
            }
        }
    }

    diagnosticExportEntry?.let { entry ->
        AlertDialog(
            onDismissRequest = { diagnosticExportEntry = null },
            shape = RoundedCornerShape(SettingsTokens.GroupCardCornerRadius),
            containerColor = SettingsTokens.GroupCardSurface,
            title = {
                Text(
                    text = stringResource(R.string.diagnostics_export_title),
                    style = SettingsTokens.SubPageTitleStyle.copy(fontSize = 19.sp),
                )
            },
            text = {
                Column {
                    Text(
                        text = stringResource(R.string.diagnostics_export_warning),
                        style = SettingsTokens.RowSummaryStyle,
                    )
                    Spacer(Modifier.height(10.dp))
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { includeSourceUrl = !includeSourceUrl }
                            .padding(vertical = 4.dp),
                    ) {
                        Checkbox(
                            checked = includeSourceUrl,
                            onCheckedChange = { includeSourceUrl = it },
                            colors = CheckboxDefaults.colors(checkedColor = SettingsTokens.Purple),
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = stringResource(R.string.diagnostics_export_include_source),
                            style = SettingsTokens.RowSummaryStyle.copy(color = SettingsTokens.TitleColor),
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        @Suppress("DEPRECATION")
                        clipboardManager.setText(
                            androidx.compose.ui.text.AnnotatedString(
                                entry.toFormattedString(includeSourceUrl = includeSourceUrl),
                            ),
                        )
                        Toast.makeText(
                            context,
                            context.resources.getString(R.string.msg_details_copied),
                            Toast.LENGTH_SHORT,
                        ).show()
                        diagnosticExportEntry = null
                    },
                ) {
                    Text(
                        text = stringResource(R.string.btn_copy_details),
                        style = SettingsTokens.RowTitleStyle.copy(
                            fontSize = 15.sp,
                            color = SettingsTokens.Purple,
                        ),
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { diagnosticExportEntry = null }) {
                    Text(
                        text = stringResource(R.string.fallback_cancel),
                        style = SettingsTokens.RowSummaryStyle,
                    )
                }
            },
        )
    }

    Spacer(Modifier.height(SettingsTokens.GroupGap))
    SettingsSectionLabel(stringResource(R.string.settings_label_resume_timings))
    SettingsGroupCard {
        row {
            SettingsActionRow(
                title = stringResource(R.string.settings_label_resume_timings),
                summary = if (resumeEvents.isEmpty()) {
                    stringResource(R.string.diagnostics_resume_empty)
                } else {
                    "${resumeEvents.size} / 20"
                },
                trailingText = stringResource(if (showResumeTimings) R.string.about_hide else R.string.about_show),
                onClick = { showResumeTimings = !showResumeTimings },
            )
        }
        if (showResumeTimings && resumeEvents.isNotEmpty()) {
            resumeEvents.take(20).forEach { event ->
                row {
                    val timeStr = remember(event.timestamp) {
                        SimpleDateFormat("MM-dd HH:mm", Locale.US).format(Date(event.timestamp))
                    }
                    val matchedReason = remember(event.reasonCode) {
                        ResumeReasonCode.entries.firstOrNull { it.code == event.reasonCode }
                    }
                    val reasonLabel = matchedReason?.let { stringResource(it.labelResId) } ?: event.reasonCode
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(
                                start = SettingsTokens.RowStartPadding,
                                end = SettingsTokens.RowEndPadding,
                                top = 10.dp,
                                bottom = 10.dp,
                            ),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Text(
                            text = "$reasonLabel · ${event.resumeMs} ms",
                            style = SettingsTokens.RowTitleStyle.copy(fontSize = 14.sp),
                        )
                        val bytesLabel = if (event.preservedBytes > 0L) {
                            UnifiedProgressSnapshot.formatBytes(event.preservedBytes)
                        } else {
                            "0 B"
                        }
                        Text(
                            text = "$timeStr · ${event.backend} · $bytesLabel",
                            style = SettingsTokens.MonoValueStyle,
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SettingsAboutHeader() {
    val cleanVersion = BuildConfig.VERSION_NAME.removeSuffix("-debug")
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 20.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Image(
            painter = painterResource(R.drawable.about_logo),
            contentDescription = stringResource(R.string.about_logo_desc),
            contentScale = ContentScale.Fit,
            modifier = Modifier.size(96.dp),
        )
        Spacer(Modifier.height(14.dp))
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
            verticalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterVertically),
            itemVerticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = stringResource(R.string.app_name),
                style = SettingsTokens.HubTitleStyle.copy(fontSize = 24.sp),
            )
            Surface(
                shape = RoundedCornerShape(10.dp),
                color = VrkaTokens.AccentContainer,
                border = BorderStroke(1.dp, SettingsTokens.Purple.copy(alpha = 0.35f)),
            ) {
                Text(
                    text = "v$cleanVersion",
                    style = SettingsTokens.MonoValueStyle.copy(
                        color = SettingsTokens.Purple,
                        fontWeight = FontWeight.SemiBold,
                    ),
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                )
            }
        }
        Spacer(Modifier.height(6.dp))
        Text(
            text = stringResource(R.string.about_author),
            style = SettingsTokens.RowSummaryStyle.copy(fontSize = 14.sp),
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(2.dp))
        Text(
            text = stringResource(R.string.about_license_summary),
            style = SettingsTokens.RowSummaryStyle,
            textAlign = TextAlign.Center,
        )
    }
}

@Composable
internal fun SettingsAboutLinksGroup(
    settings: AppSettings,
    repository: SettingsRepository,
    scope: CoroutineScope,
    componentMap: Map<String, ComponentStatus>,
    runtimeManager: YtDlpRuntimeManager,
    appUpdateManager: AppUpdateManager,
    appUpdateState: AppUpdateCheckState,
    onManualCheckRequested: () -> Unit,
    highlightedSettingId: String?,
) {
    val uriHandler = LocalUriHandler.current
    val context = LocalContext.current
    val cleanVersion = BuildConfig.VERSION_NAME.removeSuffix("-debug")
    var componentVersionsExpanded by remember { mutableStateOf(false) }
    var showFrequencyDialog by remember { mutableStateOf(false) }

    val updateSummary = when (appUpdateState) {
        is AppUpdateCheckState.Checking -> stringResource(R.string.desc_checking_updates)
        is AppUpdateCheckState.UpdateAvailable -> stringResource(R.string.desc_update_available, appUpdateState.release.version)
        is AppUpdateCheckState.UpToDate -> stringResource(R.string.desc_up_to_date)
        is AppUpdateCheckState.Error -> appUpdateState.message
        else -> stringResource(R.string.desc_check_releases)
    }

    val ytdlpVer = componentMap[ComponentUpdateManager.ID_YTDLP]?.installedVersion
        ?.takeIf { it.isNotBlank() && !it.equals("Unknown", ignoreCase = true) }
        ?.let(ComponentUpdateManager::cleanVersionString)
        ?: runtimeManager.stockVersion().ifBlank { stringResource(R.string.status_unavailable) }
    val ublockVer = componentMap[ComponentUpdateManager.ID_UBLOCK]?.installedVersion
        ?.takeIf { it.isNotBlank() && !it.equals("Unknown", ignoreCase = true) }
        ?: SecureComponentUpdaterVersionFallback()
    val bundledFallback = stringResource(R.string.status_bundled)
    var ffmpegVer by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(componentVersionsExpanded) {
        if (componentVersionsExpanded && ffmpegVer == null) {
            ffmpegVer = withContext(Dispatchers.IO) {
                MediaAssembly.ffmpegVersion(context)
            } ?: bundledFallback
        }
    }
    val geckoVer = remember { BuildConfig.GECKOVIEW_VERSION }

    SettingsGroupCard {
        row {
            SettingsInfoRow(
                title = stringResource(R.string.about_row_version),
                value = "v$cleanVersion (${BuildConfig.VERSION_CODE})",
                isValueMono = true,
                highlighted = highlightedSettingId == SettingsRegistry.ID_ABOUT_VRKA,
            )
        }
        row {
            SettingsHighlightableRowBox(
                onClick = { componentVersionsExpanded = !componentVersionsExpanded },
            ) {
                Column(modifier = Modifier.fillMaxWidth()) {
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
                                text = stringResource(R.string.about_row_components),
                                style = SettingsTokens.RowTitleStyle,
                            )
                            Text(
                                text = stringResource(R.string.about_row_components_summary),
                                style = SettingsTokens.RowSummaryStyle,
                            )
                        }
                        Text(
                            text = if (componentVersionsExpanded) {
                                stringResource(R.string.about_hide)
                            } else {
                                stringResource(R.string.about_show)
                            },
                            style = SettingsTokens.RowSummaryStyle.copy(color = SettingsTokens.Purple),
                        )
                    }
                    AnimatedVisibility(visible = componentVersionsExpanded) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 12.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            HorizontalDivider(
                                thickness = SettingsTokens.DividerThickness,
                                color = SettingsTokens.DividerColor,
                            )
                            AboutComponentVersionLine("yt-dlp", ytdlpVer)
                            AboutComponentVersionLine("FFmpeg", ffmpegVer ?: bundledFallback)
                            AboutComponentVersionLine("GeckoView", geckoVer)
                            AboutComponentVersionLine("uBlock Origin", ublockVer)
                        }
                    }
                }
            }
        }
        row {
            SettingsActionRow(
                title = if (appUpdateState is AppUpdateCheckState.Checking) {
                    stringResource(R.string.btn_checking)
                } else {
                    stringResource(R.string.btn_check_for_updates)
                },
                summary = updateSummary,
                trailingText = "v$cleanVersion",
                enabled = appUpdateState !is AppUpdateCheckState.Checking,
                highlighted = highlightedSettingId == SettingsRegistry.ID_APP_UPDATES,
                onClick = {
                    onManualCheckRequested()
                    appUpdateManager.checkForUpdate(isManual = true)
                },
            )
        }
        row {
            SettingsChoiceRow(
                title = stringResource(R.string.pref_check_updates_frequency),
                currentValue = updateCheckFrequencyLabel(settings.updateCheckFrequency),
                summary = stringResource(R.string.desc_check_updates_frequency),
                onClick = { showFrequencyDialog = true },
            )
        }
        row {
            SettingsInfoRow(
                title = stringResource(R.string.about_row_source_code),
                value = "MaverickRox/VRKA-Android",
                summary = stringResource(R.string.about_github),
                showChevron = true,
                onClick = { uriHandler.openUri("https://github.com/MaverickRox/VRKA-Android") },
            )
        }
        row {
            SettingsInfoRow(
                title = stringResource(R.string.about_row_license),
                value = "GPL-3.0",
                summary = stringResource(R.string.about_license_summary),
                onClick = { uriHandler.openUri("https://github.com/MaverickRox/VRKA-Android/blob/main/LICENSE") },
            )
        }
    }

    if (showFrequencyDialog) {
        SettingsUpdateFrequencyDialog(
            selected = settings.updateCheckFrequency,
            onSelect = { freq -> scope.launch { repository.setUpdateCheckFrequency(freq) } },
            onDismiss = { showFrequencyDialog = false },
        )
    }
}

@Composable
private fun AboutComponentVersionLine(name: String, version: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = name,
            style = SettingsTokens.RowSummaryStyle.copy(color = SettingsTokens.TitleColor),
            modifier = Modifier
                .weight(1f)
                .padding(end = 12.dp),
        )
        Text(
            text = version,
            style = SettingsTokens.MonoValueStyle,
        )
    }
}

private fun SecureComponentUpdaterVersionFallback(): String =
    com.mvrk.vrka.SecureComponentUpdater.BUNDLED_UBLOCK_VERSION
