package com.mvrk.vrka

import android.widget.Toast
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mvrk.vrka.AppSettings
import com.mvrk.vrka.BatchOperationState
import com.mvrk.vrka.BuildConfig
import com.mvrk.vrka.ComponentCheckState
import com.mvrk.vrka.ComponentStatus
import com.mvrk.vrka.ComponentUpdateManager
import com.mvrk.vrka.ComponentUpdateState
import com.mvrk.vrka.R
import com.mvrk.vrka.SettingsRepository
import com.mvrk.vrka.VrkaTokens
import com.mvrk.vrka.engine.MediaAssembly
import com.mvrk.vrka.runtime.YtDlpRuntimeManager
import com.mvrk.vrka.settings.SettingsRegistry
import com.mvrk.vrka.settings.SettingsTokens
import com.mvrk.vrka.update.AppReleaseInfo
import com.mvrk.vrka.update.AppUpdateCheckState
import com.mvrk.vrka.update.AppUpdateDownloadState
import com.mvrk.vrka.update.AppUpdateManager
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun SettingsDiagnosticsSection(
    diagnostics: List<DiagnosticEntry>,
    onClearDiagnostics: () -> Unit,
    highlighted: Boolean,
) {
    val context = LocalContext.current
    @Suppress("DEPRECATION")
    val clipboardManager = androidx.compose.ui.platform.LocalClipboardManager.current
    var expandedDiagnosticId by remember { mutableStateOf<String?>(null) }
    var diagnosticExportEntry by remember { mutableStateOf<DiagnosticEntry?>(null) }
    var includeSourceUrl by remember { mutableStateOf(false) }

    SettingsSectionLabel(stringResource(R.string.settings_label_failure_logs))

    SettingsGroupCard {
        if (diagnostics.isEmpty()) {
            row {
                SettingsHighlightableRowBox(highlighted = highlighted) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_check_circle),
                            contentDescription = null,
                            tint = SettingsTokens.StatusOk,
                            modifier = Modifier.size(24.dp),
                        )
                        Spacer(Modifier.width(12.dp))
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            Text(
                                text = stringResource(R.string.settings_status_no_failures),
                                style = SettingsTokens.RowTitleStyle,
                            )
                            Text(
                                text = stringResource(R.string.diagnostics_empty),
                                style = SettingsTokens.RowSummaryStyle,
                            )
                        }
                    }
                }
            }
        } else {
            diagnostics.forEach { entry ->
                row {
                    val isExpanded = expandedDiagnosticId == entry.id
                    val entryContext = androidx.compose.ui.platform.LocalContext.current
                    val activeLocaleTag = com.mvrk.vrka.LocaleHelper.activeLocale(entryContext).toLanguageTag()
                    val relativeTime = remember(entry.timestamp, activeLocaleTag) {
                        formatRelativeTime(entryContext, entry.timestamp)
                    }
                    val localizedSummary = remember(entry.summary, activeLocaleTag) {
                        com.mvrk.vrka.ResumeFailureFormatter.localizeSummary(entryContext, entry.summary)
                    }
                    val reasonSummary = localizedSummary.ifBlank { entry.failureCategory }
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
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        text = reasonSummary,
                                        style = SettingsTokens.RowSummaryStyle,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        text = relativeTime,
                                        style = SettingsTokens.MonoValueStyle,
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
                                Spacer(Modifier.height(12.dp))
                                Surface(
                                    shape = RoundedCornerShape(14.dp),
                                    color = SettingsTokens.ScreenBackground,
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Column(
                                        modifier = Modifier.padding(12.dp),
                                        verticalArrangement = Arrangement.spacedBy(4.dp),
                                    ) {
                                        if (localizedSummary.isNotBlank()) {
                                            Text(
                                                text = localizedSummary,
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
                    Spacer(Modifier.height(12.dp))
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .fillMaxWidth()
                            .vrkaClickable(shape = RoundedCornerShape(8.dp)) {
                                includeSourceUrl = !includeSourceUrl
                            }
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
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SettingsAboutHeader() {
    val cleanVersion = BuildConfig.VERSION_NAME.removeSuffix("-debug")
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 24.dp, bottom = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Image(
            painter = painterResource(R.drawable.about_logo),
            contentDescription = stringResource(R.string.about_logo_desc),
            contentScale = ContentScale.Fit,
            modifier = Modifier.size(96.dp),
        )
        Spacer(Modifier.height(16.dp))
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
        ) {
            Text(
                text = stringResource(R.string.app_name),
                style = SettingsTokens.HubTitleStyle.copy(fontSize = 24.sp),
            )
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = SettingsTokens.Purple.copy(alpha = 0.12f),
            ) {
                Text(
                    text = "v$cleanVersion",
                    style = SettingsTokens.MonoValueStyle.copy(
                        fontSize = 13.sp,
                        color = SettingsTokens.Purple,
                        fontWeight = FontWeight.SemiBold,
                    ),
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                )
            }
        }
        Spacer(Modifier.height(4.dp))
        Text(
            text = stringResource(R.string.about_author),
            style = SettingsTokens.RowSummaryStyle,
            textAlign = TextAlign.Center,
        )
    }
}

internal enum class AboutUpdateSeverity {
    APP_UPDATE_AVAILABLE,
    COMPONENT_UPDATES_AVAILABLE,
    CHECKING,
    ERROR,
    UP_TO_DATE,
}

internal data class AboutUpdateResolution(
    val severity: AboutUpdateSeverity,
    val componentUpdatesCount: Int = 0,
    val errorMessage: String? = null,
    val availableRelease: AppReleaseInfo? = null,
    val readyApkFile: File? = null,
)

internal fun resolveAboutUpdateStatus(
    appUpdateState: AppUpdateCheckState,
    appDownloadState: AppUpdateDownloadState = AppUpdateDownloadState.Idle,
    componentMap: Map<String, ComponentStatus>,
    batchState: BatchOperationState = BatchOperationState.IDLE,
): AboutUpdateResolution {
    val readyFile = (appDownloadState as? AppUpdateDownloadState.ReadyToInstall)?.file
    val appRelease = (appUpdateState as? AppUpdateCheckState.UpdateAvailable)?.release
    if (readyFile != null || appRelease != null) {
        return AboutUpdateResolution(
            severity = AboutUpdateSeverity.APP_UPDATE_AVAILABLE,
            availableRelease = appRelease,
            readyApkFile = readyFile,
        )
    }

    val componentUpdatesCount = componentMap.values.count {
        it.checkState == ComponentCheckState.UPDATE_AVAILABLE
    }
    if (componentUpdatesCount > 0) {
        return AboutUpdateResolution(
            severity = AboutUpdateSeverity.COMPONENT_UPDATES_AVAILABLE,
            componentUpdatesCount = componentUpdatesCount,
        )
    }

    val isChecking = appUpdateState is AppUpdateCheckState.Checking ||
        appDownloadState is AppUpdateDownloadState.Downloading ||
        batchState.isInProgress ||
        componentMap.values.any { it.isChecking || it.isUpdating }
    if (isChecking) {
        return AboutUpdateResolution(severity = AboutUpdateSeverity.CHECKING)
    }

    val errorMsg = (appUpdateState as? AppUpdateCheckState.Error)?.message
        ?: (appDownloadState as? AppUpdateDownloadState.Error)?.message
        ?: componentMap.values.firstOrNull {
            it.checkState == ComponentCheckState.CHECK_FAILED ||
                it.updateState == ComponentUpdateState.UPDATE_FAILED
        }?.let { comp -> comp.error?.takeIf { it.isNotBlank() } ?: comp.message.takeIf { it.isNotBlank() } }
    if (!errorMsg.isNullOrBlank()) {
        return AboutUpdateResolution(
            severity = AboutUpdateSeverity.ERROR,
            errorMessage = errorMsg,
        )
    }

    return AboutUpdateResolution(severity = AboutUpdateSeverity.UP_TO_DATE)
}

@Composable
internal fun SettingsAboutLinksGroup(
    settings: AppSettings,
    repository: SettingsRepository,
    scope: CoroutineScope,
    componentMap: Map<String, ComponentStatus>,
    componentLastAutoCheckTimestamp: Long = 0L,
    runtimeManager: YtDlpRuntimeManager,
    appUpdateManager: AppUpdateManager,
    appUpdateState: AppUpdateCheckState,
    appDownloadState: AppUpdateDownloadState = AppUpdateDownloadState.Idle,
    componentUpdateManager: ComponentUpdateManager? = null,
    batchState: BatchOperationState = BatchOperationState.IDLE,
    onViewComponentUpdates: () -> Unit = {},
    onManualCheckRequested: () -> Unit,
    highlightedSettingId: String?,
) {
    val uriHandler = LocalUriHandler.current
    val context = LocalContext.current
    var componentVersionsExpanded by remember { mutableStateOf(false) }
    var showFrequencyDialog by remember { mutableStateOf(false) }
    val cleanVersion = remember { BuildConfig.VERSION_NAME.removeSuffix("-debug") }
    val unknownText = stringResource(R.string.about_unknown)

    val ytdlpVer = componentMap[ComponentUpdateManager.ID_YTDLP]?.installedVersion
        ?.takeIf { it.isNotBlank() && !it.equals("Unknown", ignoreCase = true) }
        ?.let(ComponentUpdateManager::cleanVersionString)
        ?: runtimeManager.stockVersion().ifBlank { unknownText }
    val ublockVer = componentMap[ComponentUpdateManager.ID_UBLOCK]?.installedVersion
        ?.takeIf { it.isNotBlank() && !it.equals("Unknown", ignoreCase = true) }
        ?.let { ComponentStatusPresentation.versionLabel(it, ComponentUpdateManager.ID_UBLOCK) }
        ?: ComponentStatusPresentation.versionLabel(SecureComponentUpdaterVersionFallback(), ComponentUpdateManager.ID_UBLOCK)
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
    val resolvedStatus = resolveAboutUpdateStatus(
        appUpdateState = appUpdateState,
        appDownloadState = appDownloadState,
        componentMap = componentMap,
        batchState = batchState,
    )
    val lastCheckedTs = maxOf(
        settings.lastAppUpdateCheckTimestamp,
        componentLastAutoCheckTimestamp,
        componentMap.values.maxOfOrNull { it.lastChecked } ?: 0L,
    )
    val lastCheckedRel = if (lastCheckedTs > 0L) {
        val activeLocaleTag = com.mvrk.vrka.LocaleHelper.activeLocale(context).toLanguageTag()
        val rel = remember(lastCheckedTs, activeLocaleTag) { formatRelativeTime(context, lastCheckedTs) }
        stringResource(R.string.about_last_checked_line, rel)
    } else {
        null
    }
    val versionLine = if (lastCheckedRel != null) {
        "${stringResource(R.string.about_version_only, cleanVersion)}\n$lastCheckedRel"
    } else {
        stringResource(R.string.about_version_only, cleanVersion)
    }
    val statusHeadline = when (resolvedStatus.severity) {
        AboutUpdateSeverity.APP_UPDATE_AVAILABLE -> stringResource(R.string.about_status_app_update_available)
        AboutUpdateSeverity.COMPONENT_UPDATES_AVAILABLE -> if (resolvedStatus.componentUpdatesCount == 1) {
            stringResource(R.string.about_status_component_update_single)
        } else {
            stringResource(R.string.about_status_component_updates_plural, resolvedStatus.componentUpdatesCount)
        }
        AboutUpdateSeverity.CHECKING -> stringResource(R.string.btn_checking_updates)
        AboutUpdateSeverity.ERROR -> stringResource(R.string.about_status_update_failed)
        AboutUpdateSeverity.UP_TO_DATE -> stringResource(R.string.ytdlp_status_up_to_date)
    }
    val statusSubtitle = when (resolvedStatus.severity) {
        AboutUpdateSeverity.ERROR -> resolvedStatus.errorMessage ?: versionLine
        else -> versionLine
    }
    val runUnifiedCheck: () -> Unit = {
        onManualCheckRequested()
        appUpdateManager.checkForUpdate(isManual = true)
        componentUpdateManager?.checkAllUpdates(settings.updatePreference)
        Unit
    }
    val frequencyLabel = updateCheckFrequencyLabel(settings.updateCheckFrequency)

    Column(modifier = Modifier.fillMaxWidth()) {
        SettingsGroupCard {
            row {
                SettingsHighlightableRowBox(highlighted = highlightedSettingId == SettingsRegistry.ID_ABOUT_VRKA) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(SettingsTokens.RowChildGap),
                    ) {
                        val iconModifier = Modifier
                            .align(Alignment.Top)
                            .padding(top = 2.dp)
                            .size(SettingsTokens.IconSize)
                        when (resolvedStatus.severity) {
                            AboutUpdateSeverity.UP_TO_DATE -> Icon(
                                painter = painterResource(R.drawable.ic_check_circle),
                                contentDescription = null,
                                tint = SettingsTokens.StatusOk,
                                modifier = iconModifier,
                            )
                            AboutUpdateSeverity.APP_UPDATE_AVAILABLE,
                            AboutUpdateSeverity.COMPONENT_UPDATES_AVAILABLE -> Icon(
                                painter = painterResource(R.drawable.ic_update_arrow),
                                contentDescription = null,
                                tint = SettingsTokens.StatusWarning,
                                modifier = iconModifier,
                            )
                            AboutUpdateSeverity.CHECKING -> Icon(
                                painter = painterResource(R.drawable.ic_update_arrow),
                                contentDescription = null,
                                tint = SettingsTokens.Purple,
                                modifier = iconModifier,
                            )
                            AboutUpdateSeverity.ERROR -> Icon(
                                painter = painterResource(R.drawable.ic_error_outline),
                                contentDescription = null,
                                tint = SettingsTokens.StatusError,
                                modifier = iconModifier,
                            )
                        }
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            Text(
                                text = statusHeadline,
                                style = SettingsTokens.RowTitleStyle,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = statusSubtitle,
                                style = if (resolvedStatus.severity == AboutUpdateSeverity.ERROR) {
                                    SettingsTokens.RowSummaryStyle.copy(color = SettingsTokens.StatusError)
                                } else {
                                    SettingsTokens.RowSummaryStyle
                                },
                                maxLines = 3,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        when (resolvedStatus.severity) {
                            AboutUpdateSeverity.APP_UPDATE_AVAILABLE -> Button(
                                onClick = {
                                    val apkFile = resolvedStatus.readyApkFile
                                    val release = resolvedStatus.availableRelease
                                    when {
                                        apkFile != null -> appUpdateManager.installApk(apkFile)
                                        release != null -> appUpdateManager.downloadAndInstall(
                                            release = release,
                                            wifiOnly = settings.updateWifiOnly,
                                        )
                                        else -> runUnifiedCheck()
                                    }
                                },
                                shape = CircleShape,
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = SettingsTokens.PurplePrimary,
                                    contentColor = SettingsTokens.TitleColor,
                                ),
                                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                                modifier = Modifier.defaultMinSize(minHeight = 36.dp).widthIn(max = 140.dp),
                            ) {
                                Text(
                                    text = stringResource(R.string.about_action_update),
                                    style = SettingsTokens.RowTitleStyle.copy(
                                        fontSize = 14.sp,
                                        color = SettingsTokens.TitleColor,
                                    ),
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                    textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                                )
                            }
                            AboutUpdateSeverity.COMPONENT_UPDATES_AVAILABLE -> OutlinedButton(
                                onClick = onViewComponentUpdates,
                                shape = CircleShape,
                                border = BorderStroke(1.dp, SettingsTokens.Purple),
                                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                                modifier = Modifier.defaultMinSize(minHeight = 36.dp).widthIn(max = 140.dp),
                            ) {
                                Text(
                                    text = stringResource(R.string.about_action_view),
                                    style = SettingsTokens.RowTitleStyle.copy(
                                        fontSize = 14.sp,
                                        color = SettingsTokens.Purple,
                                    ),
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                    textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                                )
                            }
                            AboutUpdateSeverity.CHECKING -> Box(
                                modifier = Modifier.defaultMinSize(minWidth = 36.dp, minHeight = 36.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(20.dp),
                                    strokeWidth = 2.dp,
                                    color = SettingsTokens.Purple,
                                )
                            }
                            AboutUpdateSeverity.ERROR,
                            AboutUpdateSeverity.UP_TO_DATE -> OutlinedButton(
                                onClick = runUnifiedCheck,
                                shape = CircleShape,
                                border = BorderStroke(1.dp, SettingsTokens.Purple),
                                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                                modifier = Modifier.defaultMinSize(minHeight = 36.dp).widthIn(max = 140.dp),
                            ) {
                                Text(
                                    text = stringResource(R.string.about_action_check_now),
                                    style = SettingsTokens.RowTitleStyle.copy(
                                        fontSize = 14.sp,
                                        color = SettingsTokens.Purple,
                                    ),
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                    textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                                )
                            }
                        }
                    }
                }
            }
            row {
                SettingsChoiceRow(
                    title = stringResource(R.string.pref_check_updates_frequency),
                    currentValue = frequencyLabel,
                    summary = stringResource(R.string.about_auto_checks_summary),
                    onClick = { showFrequencyDialog = true },
                )
            }
            row {
                val chevronRotation by animateFloatAsState(
                    targetValue = if (componentVersionsExpanded) 90f else 0f,
                    label = "about_component_chevron",
                )
                SettingsInfoRow(
                    title = stringResource(R.string.about_row_components),
                    summary = stringResource(R.string.about_components_summary),
                    highlighted = highlightedSettingId == SettingsRegistry.ID_ABOUT_VRKA,
                    onClick = { componentVersionsExpanded = !componentVersionsExpanded },
                    trailing = {
                        Icon(
                            painter = painterResource(R.drawable.ic_chevron_right),
                            contentDescription = null,
                            tint = SettingsTokens.ChevronColor,
                            modifier = Modifier
                                .size(SettingsTokens.ChevronSize)
                                .rotate(chevronRotation),
                        )
                    },
                )
            }
            if (componentVersionsExpanded) {
                row {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = SettingsTokens.RowStartPadding),
                    ) {
                        SettingsInfoRow(title = "yt-dlp", value = ytdlpVer, isValueMono = true)
                        SettingsInfoRow(title = "uBlock Origin", value = ublockVer, isValueMono = true)
                        SettingsInfoRow(title = "GeckoView", value = geckoVer, isValueMono = true)
                        SettingsInfoRow(
                            title = "FFmpeg",
                            value = ffmpegVer ?: bundledFallback,
                            isValueMono = true,
                        )
                    }
                }
            }
            row {
                SettingsInfoRow(
                    title = stringResource(R.string.about_row_source_code),
                    summary = stringResource(R.string.about_source_code_summary),
                    onClick = { uriHandler.openUri("https://github.com/MaverickRox/VRKA-Android") },
                    trailing = {
                        Icon(
                            painter = painterResource(R.drawable.ic_external_link),
                            contentDescription = null,
                            tint = SettingsTokens.ChevronColor,
                            modifier = Modifier.size(SettingsTokens.ChevronSize),
                        )
                    },
                )
            }
            row {
                SettingsInfoRow(
                    title = stringResource(R.string.about_release_notes_title),
                    summary = stringResource(R.string.about_release_notes_summary),
                    onClick = { uriHandler.openUri("https://github.com/MaverickRox/VRKA-Android/releases") },
                    trailing = {
                        Icon(
                            painter = painterResource(R.drawable.ic_external_link),
                            contentDescription = null,
                            tint = SettingsTokens.ChevronColor,
                            modifier = Modifier.size(SettingsTokens.ChevronSize),
                        )
                    },
                )
            }
            row {
                SettingsInfoRow(
                    title = stringResource(R.string.about_report_issue_title),
                    summary = stringResource(R.string.about_report_issue_summary),
                    onClick = { uriHandler.openUri("https://github.com/MaverickRox/VRKA-Android/issues") },
                    trailing = {
                        Icon(
                            painter = painterResource(R.drawable.ic_external_link),
                            contentDescription = null,
                            tint = SettingsTokens.ChevronColor,
                            modifier = Modifier.size(SettingsTokens.ChevronSize),
                        )
                    },
                )
            }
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

private fun SecureComponentUpdaterVersionFallback(): String =
    com.mvrk.vrka.SecureComponentUpdater.BUNDLED_UBLOCK_VERSION
