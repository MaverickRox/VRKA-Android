package com.mvrk.vrka

import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.sp
import com.mvrk.vrka.settings.SettingsRegistry
import com.mvrk.vrka.settings.SettingsTokens
import com.mvrk.vrka.storage.CleanupTaskSummary
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

@Composable
internal fun SettingsDownloadsSection(
    settings: AppSettings,
    repository: SettingsRepository,
    scope: CoroutineScope,
    highlightedSettingId: String?,
) {
    SettingsSectionLabel(stringResource(R.string.settings_label_download_defaults))

    SettingsGroupCard {
        row {
            SettingsToggleRow(
                title = stringResource(R.string.pref_size_confirmation),
                summary = if (settings.showDownloadSizeConfirmation) {
                    stringResource(R.string.desc_size_confirmation_enabled)
                } else {
                    stringResource(R.string.desc_size_confirmation_disabled)
                },
                checked = settings.showDownloadSizeConfirmation,
                highlighted = highlightedSettingId == SettingsRegistry.ID_SIZE_CONFIRMATION,
                onCheckedChange = { enabled ->
                    scope.launch { repository.setShowDownloadSizeConfirmation(enabled) }
                },
            )
        }
        row {
            SettingsToggleRow(
                title = stringResource(R.string.pref_default_embed_thumbnail),
                summary = if (settings.defaultEmbedThumbnail) {
                    stringResource(R.string.desc_default_embed_thumbnail_enabled)
                } else {
                    stringResource(R.string.desc_default_embed_thumbnail_disabled)
                },
                checked = settings.defaultEmbedThumbnail,
                highlighted = highlightedSettingId == SettingsRegistry.ID_DEFAULT_EMBED_THUMBNAIL,
                onCheckedChange = { enabled ->
                    scope.launch { repository.setDefaultEmbedThumbnail(enabled) }
                },
            )
        }
        row {
            SettingsToggleRow(
                title = stringResource(R.string.pref_h264_title),
                summary = if (settings.h264CompatibilityMode) {
                    stringResource(R.string.desc_h264_enabled)
                } else {
                    stringResource(R.string.desc_h264_disabled)
                },
                checked = settings.h264CompatibilityMode,
                highlighted = highlightedSettingId == SettingsRegistry.ID_H264_COMPATIBILITY,
                onCheckedChange = { enabled ->
                    scope.launch { repository.setH264CompatibilityMode(enabled) }
                },
            )
        }
    }
}

@Composable
internal fun SettingsNetworkQueueGroup(
    settings: AppSettings,
    repository: SettingsRepository,
    scope: CoroutineScope,
    highlightedSettingId: String?,
) {
    var showConcurrentWarningDialog by remember { mutableStateOf(false) }
    var concurrentSliderValue by remember(settings.maxConcurrentDownloads) {
        mutableFloatStateOf(settings.maxConcurrentDownloads.coerceIn(2, 4).toFloat())
    }

    SettingsSectionLabel(stringResource(R.string.settings_label_queue_concurrency))

    SettingsGroupCard {
        row {
            SettingsToggleRow(
                title = stringResource(R.string.pref_concurrent_downloads),
                summary = if (settings.concurrentDownloadsEnabled) {
                    stringResource(R.string.desc_concurrent_enabled, settings.maxConcurrentDownloads)
                } else {
                    stringResource(R.string.desc_concurrent_disabled)
                },
                checked = settings.concurrentDownloadsEnabled,
                highlighted = highlightedSettingId == SettingsRegistry.ID_CONCURRENT_DOWNLOADS,
                onCheckedChange = { enable ->
                    if (enable) {
                        showConcurrentWarningDialog = true
                    } else {
                        scope.launch { repository.setConcurrentDownloadsEnabled(false) }
                    }
                },
            )
        }
        row {
            val rounded = concurrentSliderValue.roundToInt().coerceIn(2, 4)
            SettingsSliderRow(
                title = stringResource(R.string.label_max_simultaneous),
                valueLabel = rounded.toString(),
                summary = stringResource(R.string.label_parallel_workers),
                value = concurrentSliderValue,
                valueRange = 2f..4f,
                steps = 1,
                enabled = settings.concurrentDownloadsEnabled,
                highlighted = highlightedSettingId == SettingsRegistry.ID_MAX_CONCURRENT_DOWNLOADS,
                onValueChange = { concurrentSliderValue = it.roundToInt().coerceIn(2, 4).toFloat() },
                onValueChangeFinished = {
                    val target = concurrentSliderValue.roundToInt().coerceIn(2, 4)
                    if (target != settings.maxConcurrentDownloads) {
                        scope.launch { repository.setMaxConcurrentDownloads(target) }
                    }
                },
            )
        }
    }

    if (showConcurrentWarningDialog) {
        AlertDialog(
            onDismissRequest = { showConcurrentWarningDialog = false },
            shape = RoundedCornerShape(SettingsTokens.GroupCardCornerRadius),
            containerColor = SettingsTokens.GroupCardSurface,
            title = {
                Text(
                    text = stringResource(R.string.dialog_concurrency_title),
                    style = SettingsTokens.SubPageTitleStyle.copy(fontSize = 19.sp),
                )
            },
            text = {
                Text(
                    text = stringResource(R.string.dialog_concurrency_desc),
                    style = SettingsTokens.RowSummaryStyle.copy(fontSize = 14.sp),
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showConcurrentWarningDialog = false
                        scope.launch { repository.setConcurrentDownloadsEnabled(true) }
                    },
                ) {
                    Text(
                        text = stringResource(R.string.btn_enable),
                        style = SettingsTokens.RowTitleStyle.copy(
                            fontSize = 15.sp,
                            color = SettingsTokens.Purple,
                        ),
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { showConcurrentWarningDialog = false }) {
                    Text(
                        text = stringResource(R.string.fallback_cancel),
                        style = SettingsTokens.RowSummaryStyle,
                    )
                }
            },
        )
    }
}

@Composable
internal fun SettingsMultiConnectionGroup(
    settings: AppSettings,
    repository: SettingsRepository,
    scope: CoroutineScope,
    highlightedSettingId: String?,
) {
    val minConn = SettingsRepository.MIN_MULTI_CONNECTION_COUNT
    val maxConn = SettingsRepository.MAX_MULTI_CONNECTION_COUNT
    var connectionSliderValue by remember(settings.multiConnectionCount) {
        mutableFloatStateOf(settings.multiConnectionCount.coerceIn(minConn, maxConn).toFloat())
    }

    SettingsSectionLabel(stringResource(R.string.settings_label_multi_connection))

    SettingsGroupCard {
        row {
            SettingsToggleRow(
                title = stringResource(R.string.pref_multi_connection),
                summary = if (settings.multiConnectionEnabled) {
                    stringResource(R.string.desc_multi_connection_enabled, settings.multiConnectionCount)
                } else {
                    stringResource(R.string.desc_multi_connection_disabled)
                },
                checked = settings.multiConnectionEnabled,
                highlighted = highlightedSettingId == SettingsRegistry.ID_MULTI_CONNECTION_ENABLED,
                onCheckedChange = { enabled ->
                    scope.launch { repository.setMultiConnectionEnabled(enabled) }
                },
            )
        }
        row {
            val rounded = connectionSliderValue.roundToInt().coerceIn(minConn, maxConn)
            SettingsSliderRow(
                title = stringResource(R.string.label_multi_connection_count),
                valueLabel = rounded.toString(),
                summary = stringResource(R.string.desc_multi_connection_helper),
                value = connectionSliderValue,
                valueRange = minConn.toFloat()..maxConn.toFloat(),
                steps = (maxConn - minConn - 1).coerceAtLeast(0),
                enabled = settings.multiConnectionEnabled,
                highlighted = highlightedSettingId == SettingsRegistry.ID_MULTI_CONNECTION_COUNT,
                onValueChange = { connectionSliderValue = it.roundToInt().coerceIn(minConn, maxConn).toFloat() },
                onValueChangeFinished = {
                    val target = connectionSliderValue.roundToInt().coerceIn(minConn, maxConn)
                    if (target != settings.multiConnectionCount) {
                        scope.launch { repository.setMultiConnectionCount(target) }
                    }
                },
            )
        }
    }
}

@Composable
internal fun SettingsSaveLocationGroup(
    settings: AppSettings,
    repository: SettingsRepository,
    scope: CoroutineScope,
    highlightedSettingId: String?,
) {
    val context = LocalContext.current
    var showModeDialog by remember { mutableStateOf(false) }

    val folderPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree(),
    ) { uri ->
        if (uri != null) {
            runCatching {
                context.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or
                        Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
                )
            }
            scope.launch { repository.setOutputTree(uri.toString()) }
        }
    }

    val useSelectedLabel = stringResource(R.string.save_location_use_selected)
    val askEveryTimeLabel = stringResource(R.string.save_location_ask_every_time)
    val currentModeLabel = when (settings.saveLocationMode) {
        SaveLocationMode.REMEMBER_LOCATION -> useSelectedLabel
        SaveLocationMode.ASK_EVERY_TIME -> askEveryTimeLabel
    }

    SettingsSectionLabel(stringResource(R.string.settings_label_save_location))

    SettingsGroupCard {
        row {
            SettingsInfoRow(
                title = stringResource(R.string.pref_destination_title),
                summary = OutputPublisher.formatDisplayPath(settings.outputTreeUri),
                isSummaryMono = true,
                showChevron = true,
                highlighted = highlightedSettingId == SettingsRegistry.ID_DOWNLOAD_LOCATION,
                onClick = { folderPicker.launch(null) },
            )
        }
        if (settings.outputTreeUri.isNotBlank()) {
            row {
                SettingsActionRow(
                    title = stringResource(R.string.settings_action_reset_downloads),
                    onClick = { scope.launch { repository.setOutputTree("") } },
                )
            }
        }
        row {
            SettingsChoiceRow(
                title = stringResource(R.string.pref_save_location_mode),
                currentValue = currentModeLabel,
                summary = if (settings.saveLocationMode == SaveLocationMode.REMEMBER_LOCATION) {
                    stringResource(R.string.desc_location_selected)
                } else {
                    stringResource(R.string.desc_location_prompt)
                },
                highlighted = highlightedSettingId == SettingsRegistry.ID_SAVE_LOCATION_MODE,
                onClick = { showModeDialog = true },
            )
        }
    }

    if (showModeDialog) {
        SettingsChoiceSheet(
            title = stringResource(R.string.pref_save_location_mode),
            options = listOf(
                SettingsRadioOption(SaveLocationMode.REMEMBER_LOCATION, useSelectedLabel),
                SettingsRadioOption(SaveLocationMode.ASK_EVERY_TIME, askEveryTimeLabel),
            ),
            selectedValue = settings.saveLocationMode,
            onSelect = { mode -> scope.launch { repository.setSaveLocationMode(mode) } },
            onDismiss = { showModeDialog = false },
        )
    }
}

@Composable
internal fun SettingsStorageRecoveryGroup(
    deadLetterCleanupTasks: List<CleanupTaskSummary>,
    onRetryCleanupTask: (String) -> Unit,
    highlighted: Boolean,
) {
    SettingsSectionLabel(stringResource(R.string.settings_label_recovery))

    SettingsGroupCard {
        if (deadLetterCleanupTasks.isEmpty()) {
            row {
                SettingsInfoRow(
                    title = stringResource(R.string.pref_storage_cleanup_recovery),
                    summary = stringResource(R.string.settings_status_no_pending_cleanup),
                    trailing = {
                        SettingsStatusChip(
                            text = stringResource(R.string.comp_status_ready),
                            kind = SettingsStatusChipKind.Ok,
                        )
                    },
                    highlighted = highlighted,
                )
            }
        } else {
            row {
                SettingsInfoRow(
                    title = stringResource(R.string.pref_storage_cleanup_recovery),
                    summary = stringResource(
                        R.string.settings_status_cleanup_pending,
                        deadLetterCleanupTasks.size,
                    ),
                    trailing = {
                        SettingsStatusChip(
                            text = deadLetterCleanupTasks.size.toString(),
                            kind = SettingsStatusChipKind.Warning,
                        )
                    },
                    highlighted = highlighted,
                )
            }
            deadLetterCleanupTasks.forEach { task ->
                row {
                    val lastError = task.lastError?.takeIf { it.isNotBlank() }?.let {
                        DiagnosticStore.sanitizeText(it).take(160)
                    }
                    SettingsActionRow(
                        title = stringResource(R.string.action_retry),
                        summary = buildString {
                            append(task.resourceType)
                            append(" \u00B7 ")
                            append(task.lastErrorClass ?: task.stage)
                            if (lastError != null) {
                                append(" \u00B7 ")
                                append(lastError)
                            }
                        },
                        trailingText = task.jobId?.take(8),
                        highlighted = highlighted,
                        onClick = { onRetryCleanupTask(task.taskId) },
                    )
                }
            }
        }
    }
}
