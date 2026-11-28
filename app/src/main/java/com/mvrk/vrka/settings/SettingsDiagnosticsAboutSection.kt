package com.mvrk.vrka

import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mvrk.vrka.storage.CleanupTaskSummary
import com.mvrk.vrka.update.AppUpdateCheckState
import com.mvrk.vrka.update.AppUpdateManager

@Composable
internal fun SettingsDiagnosticsCard(
    diagnostics: List<DiagnosticEntry>,
    onClearDiagnostics: () -> Unit,
    deadLetterCleanupTasks: List<CleanupTaskSummary>,
    onRetryCleanupTask: (String) -> Unit,
    highlighted: Boolean,
) {
    val context = LocalContext.current
    @Suppress("DEPRECATION")
    val clipboardManager = androidx.compose.ui.platform.LocalClipboardManager.current
    var expandedDiagnosticId by remember { mutableStateOf<String?>(null) }
    var diagnosticExportEntry by remember { mutableStateOf<DiagnosticEntry?>(null) }
    var includeSourceUrl by remember { mutableStateOf(false) }

    HighlightableSettingCard(highlighted = highlighted) {
        if (deadLetterCleanupTasks.isNotEmpty()) {
            Text(
                text = "Storage cleanup requires manual retry",
                style = MaterialTheme.typography.bodyMedium.copy(fontFamily = VrkaMonoFamily),
                fontWeight = FontWeight.SemiBold,
                color = VrkaTokens.Warning,
            )
            deadLetterCleanupTasks.forEach { task ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 8.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "${task.resourceType} • job ${task.jobId ?: "unknown"}",
                            style = MaterialTheme.typography.bodySmall.copy(fontFamily = VrkaMonoFamily),
                            color = VrkaTokens.TextPrimary,
                        )
                        Text(
                            text = "Retries: ${task.retryCount} • ${task.lastErrorClass ?: task.stage}",
                            style = MaterialTheme.typography.labelSmall.copy(fontFamily = VrkaMonoFamily),
                            color = VrkaTokens.TextSecondary,
                        )
                        task.lastError?.takeIf { it.isNotBlank() }?.let { lastError ->
                            Text(
                                text = "Last error: ${DiagnosticStore.sanitizeText(lastError).take(240)}",
                                style = MaterialTheme.typography.labelSmall.copy(fontFamily = VrkaMonoFamily),
                                color = VrkaTokens.TextSecondary,
                            )
                        }
                    }
                    VrkaOutlinedButton(
                        text = stringResource(R.string.action_retry),
                        onClick = { onRetryCleanupTask(task.taskId) },
                        height = 30.dp,
                    )
                }
            }
            VrkaDivider()
        }
        if (diagnostics.isEmpty()) {
            Text(
                stringResource(R.string.diagnostics_empty),
                style = MaterialTheme.typography.bodySmall.copy(
                    fontFamily = VrkaMonoFamily,
                    lineHeight = 18.sp,
                ),
                color = VrkaTokens.TextSecondary,
                modifier = Modifier.padding(vertical = 8.dp),
            )
        } else {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 8.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    "${diagnostics.size} recorded ${if (diagnostics.size == 1) "failure" else "failures"}",
                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = VrkaMonoFamily),
                    color = VrkaTokens.TextSecondary,
                )
                VrkaOutlinedButton(
                    text = stringResource(R.string.btn_clear_all),
                    onClick = onClearDiagnostics,
                    height = 30.dp,
                )
            }

            diagnostics.forEachIndexed { index, entry ->
                if (index > 0) VrkaDivider()
                val isExpanded = expandedDiagnosticId == entry.id
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 10.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        val timeStr = java.text.SimpleDateFormat(
                            "yyyy-MM-dd HH:mm:ss",
                            java.util.Locale.US,
                        ).format(java.util.Date(entry.timestamp))
                        Text(
                            text = timeStr,
                            style = MaterialTheme.typography.labelSmall.copy(fontFamily = VrkaMonoFamily),
                            color = VrkaTokens.TextTertiary,
                        )
                        VrkaStatusBadge(entry.failureCategory, VrkaTokens.Error, isMonospace = true)
                    }

                    Spacer(modifier = Modifier.height(6.dp))

                    Text(
                        text = entry.title.ifBlank { entry.url },
                        style = MaterialTheme.typography.bodyMedium.copy(fontFamily = VrkaMonoFamily),
                        fontWeight = FontWeight.SemiBold,
                        color = VrkaTokens.TextPrimary,
                        maxLines = 2,
                    )

                    Spacer(modifier = Modifier.height(4.dp))

                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "Stage: ${entry.stage}",
                            style = MaterialTheme.typography.labelSmall.copy(fontFamily = VrkaMonoFamily),
                            color = VrkaTokens.AccentLight,
                        )
                        if (entry.quality.isNotBlank()) {
                            Text(
                                text = "• Quality: ${entry.quality}",
                                style = MaterialTheme.typography.labelSmall.copy(fontFamily = VrkaMonoFamily),
                                color = VrkaTokens.TextSecondary,
                            )
                        }
                    }

                    if (entry.summary.isNotBlank()) {
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = entry.summary,
                            style = MaterialTheme.typography.bodySmall.copy(fontFamily = VrkaMonoFamily),
                            color = VrkaTokens.Warning,
                        )
                    }

                    Spacer(modifier = Modifier.height(8.dp))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        VrkaOutlinedButton(
                            text = if (isExpanded) stringResource(R.string.btn_hide_details) else stringResource(R.string.btn_view_details),
                            onClick = {
                                expandedDiagnosticId = if (isExpanded) null else entry.id
                            },
                            height = 30.dp,
                        )

                        VrkaOutlinedButton(
                            text = stringResource(R.string.btn_copy_details),
                            onClick = {
                                includeSourceUrl = false
                                diagnosticExportEntry = entry
                            },
                            height = 30.dp,
                        )
                    }

                    if (isExpanded) {
                        Spacer(modifier = Modifier.height(8.dp))
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = Color(0xFF141218),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(modifier = Modifier.padding(10.dp)) {
                                Text(
                                    text = "URL: ${entry.url}",
                                    style = MaterialTheme.typography.bodySmall.copy(
                                        fontFamily = VrkaMonoFamily,
                                        fontSize = 11.sp,
                                    ),
                                    color = VrkaTokens.TextSecondary,
                                )
                                Spacer(modifier = Modifier.height(4.dp))
                                Text(
                                    text = "Method: ${entry.acquisitionMethod}",
                                    style = MaterialTheme.typography.bodySmall.copy(
                                        fontFamily = VrkaMonoFamily,
                                        fontSize = 11.sp,
                                    ),
                                    color = VrkaTokens.TextSecondary,
                                )
                                if (entry.detail.isNotBlank()) {
                                    Spacer(modifier = Modifier.height(6.dp))
                                    Text(
                                        text = stringResource(R.string.label_log_tail),
                                        style = MaterialTheme.typography.labelSmall.copy(fontFamily = VrkaMonoFamily),
                                        color = VrkaTokens.TextTertiary,
                                    )
                                    Spacer(modifier = Modifier.height(2.dp))
                                    Text(
                                        text = entry.detail,
                                        style = MaterialTheme.typography.bodySmall.copy(
                                            fontFamily = VrkaMonoFamily,
                                            fontSize = 11.sp,
                                            lineHeight = 15.sp,
                                        ),
                                        color = VrkaTokens.TextPrimary,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    diagnosticExportEntry?.let { entry ->
        AlertDialog(
            onDismissRequest = { diagnosticExportEntry = null },
            title = { Text(stringResource(R.string.diagnostics_export_title)) },
            text = {
                Column {
                    Text(
                        stringResource(R.string.diagnostics_export_warning),
                        style = MaterialTheme.typography.bodySmall,
                        color = VrkaTokens.TextSecondary,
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
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            stringResource(R.string.diagnostics_export_include_source),
                            style = MaterialTheme.typography.bodySmall,
                            color = VrkaTokens.TextPrimary,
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
                    Text(stringResource(R.string.btn_copy_details), color = VrkaTokens.Accent)
                }
            },
            dismissButton = {
                TextButton(onClick = { diagnosticExportEntry = null }) {
                    Text(stringResource(R.string.fallback_cancel), color = VrkaTokens.TextSecondary)
                }
            },
            containerColor = VrkaTokens.SurfaceElevated,
        )
    }
}

@Composable
internal fun SettingsAboutCard(
    appUpdateManager: AppUpdateManager,
    appUpdateState: AppUpdateCheckState,
    onManualCheckRequested: () -> Unit,
    highlightedAbout: Boolean,
    highlightedUpdates: Boolean,
) {
    val uriHandler = LocalUriHandler.current
    HighlightableSettingCard(highlighted = highlightedAbout || highlightedUpdates) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 12.dp, horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.Center,
            ) {
                Text(
                    text = "VRKA v${BuildConfig.VERSION_NAME.removeSuffix("-debug")}",
                    style = MaterialTheme.typography.titleLarge.copy(
                        fontFamily = VrkaMonoFamily,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = 1.sp,
                    ),
                    color = VrkaTokens.TextPrimary,
                    maxLines = 1,
                    softWrap = false,
                    autoSize = TextAutoSize.StepBased(
                        minFontSize = 12.sp,
                        maxFontSize = 22.sp,
                        stepSize = 0.5.sp,
                    ),
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = stringResource(R.string.about_author),
                    style = MaterialTheme.typography.bodyMedium.copy(
                        fontFamily = VrkaMonoFamily,
                    ),
                    color = VrkaTokens.TextSecondary,
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = stringResource(R.string.about_github),
                    style = MaterialTheme.typography.bodyMedium.copy(
                        fontFamily = VrkaMonoFamily,
                        fontWeight = FontWeight.SemiBold,
                        textDecoration = TextDecoration.Underline,
                    ),
                    color = VrkaTokens.Accent,
                    modifier = Modifier.clickable {
                        uriHandler.openUri("https://github.com/MaverickRox/VRKA-Android")
                    },
                )
            }

            Spacer(Modifier.width(12.dp))
            androidx.compose.foundation.Image(
                painter = painterResource(R.drawable.about_logo),
                contentDescription = stringResource(R.string.about_logo_desc),
                contentScale = ContentScale.Fit,
                modifier = Modifier.size(80.dp),
            )
        }

        Spacer(modifier = Modifier.height(8.dp))
        VrkaDivider()
        Spacer(modifier = Modifier.height(4.dp))

        VrkaSettingRow(
            title = stringResource(R.string.pref_app_updates),
            subtitle = when (appUpdateState) {
                is AppUpdateCheckState.Checking -> stringResource(R.string.desc_checking_updates)
                is AppUpdateCheckState.UpdateAvailable -> stringResource(R.string.desc_update_available, appUpdateState.release.version)
                is AppUpdateCheckState.UpToDate -> stringResource(R.string.desc_up_to_date)
                is AppUpdateCheckState.Error -> appUpdateState.message
                else -> stringResource(R.string.desc_check_releases)
            },
            isSubtitleMono = true,
        ) {
            VrkaOutlinedButton(
                text = if (appUpdateState is AppUpdateCheckState.Checking) stringResource(R.string.btn_checking) else stringResource(R.string.btn_check_for_updates),
                onClick = {
                    onManualCheckRequested()
                    appUpdateManager.checkForUpdate(isManual = true)
                },
                enabled = appUpdateState !is AppUpdateCheckState.Checking,
                height = 32.dp,
            )
        }
    }
}
