package com.mvrk.vrka

import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

@Composable
internal fun SettingsDownloadLocationCard(
    settings: AppSettings,
    repository: SettingsRepository,
    scope: CoroutineScope,
    highlighted: Boolean,
) {
    val context = LocalContext.current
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

    HighlightableSettingCard(highlighted = highlighted) {
        VrkaSettingRow(
            title = stringResource(R.string.pref_destination_title),
            subtitle = OutputPublisher.formatDisplayPath(settings.outputTreeUri),
            isSubtitleMono = true,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                VrkaOutlinedButton(
                    text = stringResource(R.string.btn_change),
                    onClick = { folderPicker.launch(null) },
                    height = 34.dp,
                )
                if (settings.outputTreeUri.isNotBlank()) {
                    VrkaTextButton(
                        text = stringResource(R.string.btn_reset),
                        onClick = { scope.launch { repository.setOutputTree("") } },
                    )
                }
            }
        }
    }
}

@Composable
internal fun SettingsSaveLocationModeCard(
    settings: AppSettings,
    repository: SettingsRepository,
    scope: CoroutineScope,
    highlighted: Boolean,
) {
    HighlightableSettingCard(highlighted = highlighted) {
        Text(
            text = stringResource(R.string.pref_save_location_mode),
            style = MaterialTheme.typography.bodyMedium.copy(fontFamily = VrkaMonoFamily),
            fontWeight = FontWeight.SemiBold,
            color = VrkaTokens.TextPrimary,
            modifier = Modifier.padding(top = 4.dp, bottom = 10.dp),
        )
        val useSelectedLabel = stringResource(R.string.save_location_use_selected)
        val askEveryTimeLabel = stringResource(R.string.save_location_ask_every_time)
        VrkaSegmentedControl(
            items = SaveLocationMode.entries,
            selectedItem = settings.saveLocationMode,
            onItemSelected = { mode -> scope.launch { repository.setSaveLocationMode(mode) } },
            label = { mode ->
                when (mode) {
                    SaveLocationMode.REMEMBER_LOCATION -> useSelectedLabel
                    SaveLocationMode.ASK_EVERY_TIME -> askEveryTimeLabel
                }
            },
            isMonospace = true,
        )
        Text(
            text = if (settings.saveLocationMode == SaveLocationMode.REMEMBER_LOCATION) {
                stringResource(R.string.desc_location_selected)
            } else {
                stringResource(R.string.desc_location_prompt)
            },
            style = MaterialTheme.typography.bodySmall.copy(fontFamily = VrkaMonoFamily),
            color = VrkaTokens.TextTertiary,
            modifier = Modifier.padding(top = 8.dp, bottom = 4.dp),
        )
    }
}

@Composable
internal fun SettingsSizeConfirmationCard(
    settings: AppSettings,
    repository: SettingsRepository,
    scope: CoroutineScope,
    highlighted: Boolean,
) {
    HighlightableSettingCard(highlighted = highlighted) {
        VrkaSettingRow(
            title = stringResource(R.string.pref_size_confirmation),
            subtitle = if (settings.showDownloadSizeConfirmation) {
                stringResource(R.string.desc_size_confirmation_enabled)
            } else {
                stringResource(R.string.desc_size_confirmation_disabled)
            },
        ) {
            VrkaSwitch(
                checked = settings.showDownloadSizeConfirmation,
                onCheckedChange = { enabled ->
                    scope.launch { repository.setShowDownloadSizeConfirmation(enabled) }
                },
            )
        }
        Text(
            stringResource(R.string.desc_size_confirmation_helper),
            style = MaterialTheme.typography.bodySmall.copy(fontFamily = VrkaMonoFamily),
            color = VrkaTokens.TextTertiary,
            modifier = Modifier.padding(top = 4.dp, bottom = 4.dp),
        )
    }
}

@Composable
internal fun SettingsDefaultThumbnailCard(
    settings: AppSettings,
    repository: SettingsRepository,
    scope: CoroutineScope,
    highlighted: Boolean,
) {
    HighlightableSettingCard(highlighted = highlighted) {
        VrkaSettingRow(
            title = stringResource(R.string.pref_default_embed_thumbnail),
            subtitle = if (settings.defaultEmbedThumbnail) {
                stringResource(R.string.desc_default_embed_thumbnail_enabled)
            } else {
                stringResource(R.string.desc_default_embed_thumbnail_disabled)
            },
        ) {
            VrkaSwitch(
                checked = settings.defaultEmbedThumbnail,
                onCheckedChange = { enabled ->
                    scope.launch { repository.setDefaultEmbedThumbnail(enabled) }
                },
            )
        }
    }
}

@Composable
internal fun SettingsConcurrencyCard(
    settings: AppSettings,
    repository: SettingsRepository,
    scope: CoroutineScope,
    highlighted: Boolean,
) {
    var showConcurrentWarningDialog by remember { mutableStateOf(false) }

    HighlightableSettingCard(highlighted = highlighted) {
        VrkaSettingRow(
            title = stringResource(R.string.pref_concurrent_downloads),
            subtitle = if (settings.concurrentDownloadsEnabled) {
                stringResource(R.string.desc_concurrent_enabled, settings.maxConcurrentDownloads)
            } else {
                stringResource(R.string.desc_concurrent_disabled)
            },
        ) {
            VrkaSwitch(
                checked = settings.concurrentDownloadsEnabled,
                onCheckedChange = { enable ->
                    if (enable) {
                        showConcurrentWarningDialog = true
                    } else {
                        scope.launch { repository.setConcurrentDownloadsEnabled(false) }
                    }
                },
            )
        }

        if (settings.concurrentDownloadsEnabled) {
            Spacer(Modifier.height(8.dp))
            VrkaDivider()
            Spacer(Modifier.height(8.dp))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 4.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.label_max_simultaneous),
                        style = MaterialTheme.typography.bodyMedium.copy(fontFamily = VrkaMonoFamily),
                        fontWeight = FontWeight.SemiBold,
                        color = VrkaTokens.TextPrimary,
                    )
                    Text(
                        text = stringResource(R.string.label_parallel_workers),
                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = VrkaMonoFamily),
                        color = VrkaTokens.TextTertiary,
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(2, 3, 4).forEach { count ->
                        VrkaChip(
                            selected = settings.maxConcurrentDownloads == count,
                            onClick = {
                                scope.launch { repository.setMaxConcurrentDownloads(count) }
                            },
                            label = count.toString(),
                            isMonospace = true,
                        )
                    }
                }
            }
        }

        Text(
            text = stringResource(R.string.desc_concurrency_warning),
            style = MaterialTheme.typography.bodySmall.copy(fontFamily = VrkaMonoFamily),
            color = VrkaTokens.TextTertiary,
            modifier = Modifier.padding(top = 4.dp, bottom = 4.dp),
        )
    }

    if (showConcurrentWarningDialog) {
        AlertDialog(
            onDismissRequest = { showConcurrentWarningDialog = false },
            title = {
                Text(
                    text = stringResource(R.string.dialog_concurrency_title),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                )
            },
            text = {
                Text(
                    text = stringResource(R.string.dialog_concurrency_desc),
                    style = MaterialTheme.typography.bodyMedium,
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        showConcurrentWarningDialog = false
                        scope.launch { repository.setConcurrentDownloadsEnabled(true) }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = VrkaTokens.Accent),
                ) {
                    Text(stringResource(R.string.btn_enable))
                }
            },
            dismissButton = {
                TextButton(onClick = { showConcurrentWarningDialog = false }) {
                    Text(stringResource(R.string.fallback_cancel))
                }
            },
        )
    }
}

@Composable
internal fun SettingsMultiConnectionCard(
    settings: AppSettings,
    repository: SettingsRepository,
    scope: CoroutineScope,
    highlighted: Boolean,
) {
    HighlightableSettingCard(highlighted = highlighted) {
        VrkaSettingRow(
            title = stringResource(R.string.pref_multi_connection),
            subtitle = if (settings.multiConnectionEnabled) {
                stringResource(R.string.desc_multi_connection_enabled, settings.multiConnectionCount)
            } else {
                stringResource(R.string.desc_multi_connection_disabled)
            },
        ) {
            VrkaSwitch(
                checked = settings.multiConnectionEnabled,
                onCheckedChange = { enabled ->
                    scope.launch { repository.setMultiConnectionEnabled(enabled) }
                },
            )
        }

        if (settings.multiConnectionEnabled) {
            Spacer(Modifier.height(8.dp))
            VrkaDivider()
            Spacer(Modifier.height(8.dp))
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 4.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.label_multi_connection_count),
                            style = MaterialTheme.typography.bodyMedium.copy(fontFamily = VrkaMonoFamily),
                            fontWeight = FontWeight.SemiBold,
                            color = VrkaTokens.TextPrimary,
                        )
                        Text(
                            text = stringResource(
                                R.string.desc_multi_connection_count,
                                settings.multiConnectionCount,
                            ),
                            style = MaterialTheme.typography.bodySmall.copy(fontFamily = VrkaMonoFamily),
                            color = VrkaTokens.TextTertiary,
                        )
                    }
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        VrkaOutlinedButton(
                            text = "-",
                            enabled = settings.multiConnectionCount > SettingsRepository.MIN_MULTI_CONNECTION_COUNT,
                            onClick = {
                                scope.launch {
                                    repository.setMultiConnectionCount(settings.multiConnectionCount - 1)
                                }
                            },
                            height = 32.dp,
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                        )
                        Text(
                            text = settings.multiConnectionCount.toString(),
                            fontFamily = VrkaMonoFamily,
                            fontWeight = FontWeight.Bold,
                            color = VrkaTokens.TextPrimary,
                        )
                        VrkaOutlinedButton(
                            text = "+",
                            enabled = settings.multiConnectionCount < SettingsRepository.MAX_MULTI_CONNECTION_COUNT,
                            onClick = {
                                scope.launch {
                                    repository.setMultiConnectionCount(settings.multiConnectionCount + 1)
                                }
                            },
                            height = 32.dp,
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                        )
                    }
                }
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    listOf(2, 4, 8, 12, 16).forEach { count ->
                        VrkaChip(
                            selected = settings.multiConnectionCount == count,
                            onClick = {
                                scope.launch { repository.setMultiConnectionCount(count) }
                            },
                            label = count.toString(),
                            isMonospace = true,
                        )
                    }
                }
            }
        }

        Text(
            text = stringResource(R.string.desc_multi_connection_helper),
            style = MaterialTheme.typography.bodySmall.copy(fontFamily = VrkaMonoFamily),
            color = VrkaTokens.TextTertiary,
            modifier = Modifier.padding(top = 6.dp, bottom = 4.dp),
        )
    }
}
