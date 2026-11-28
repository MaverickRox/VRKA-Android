package com.mvrk.vrka

import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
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
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.mvrk.vrka.runtime.CustomRuntime
import com.mvrk.vrka.runtime.CustomRuntimeSource
import com.mvrk.vrka.runtime.YtDlpRuntimeManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

private sealed interface RuntimeConfirmation {
    data class Activate(val id: String, val repo: String, val owner: String, val label: String, val sha256: String) : RuntimeConfirmation
    data class Install(val repo: String, val owner: String, val expectedSha256: String) : RuntimeConfirmation
    data class Update(val id: String, val repo: String, val owner: String, val expectedSha256: String) : RuntimeConfirmation
}

@Composable
internal fun SettingsComponentsCard(
    settings: AppSettings,
    repository: SettingsRepository,
    updateManager: ComponentUpdateManager,
    componentMap: Map<String, ComponentStatus>,
    batchState: BatchOperationState,
    scope: CoroutineScope,
    highlightedComponents: Boolean,
    highlightedChannel: Boolean,
) {
    HighlightableSettingCard(highlighted = highlightedComponents || highlightedChannel) {
        componentMap.values.forEachIndexed { index, comp ->
            if (index > 0) VrkaDivider()
            ComponentStatusRow(
                comp = comp,
                onCheck = { updateManager.checkUpdate(comp.id, settings.updatePreference) },
                onUpdate = { updateManager.applyUpdate(comp.id, settings.updatePreference) },
            )
        }

        VrkaDivider()

        val isBusy = batchState.isInProgress ||
            componentMap.values.any { it.isChecking || it.isUpdating }

        val checkButtonText = when {
            batchState == BatchOperationState.UPDATING || componentMap.values.any { it.isUpdating } -> stringResource(R.string.btn_updating_components)
            batchState == BatchOperationState.CHECKING || componentMap.values.any { it.isChecking } -> stringResource(R.string.btn_checking_updates)
            else -> stringResource(R.string.btn_check_all_updates)
        }

        VrkaOutlinedButton(
            text = checkButtonText,
            onClick = { updateManager.checkAllUpdates(settings.updatePreference) },
            enabled = !isBusy,
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 10.dp),
            height = 40.dp,
        )

        Spacer(Modifier.height(12.dp))
        VrkaDivider()

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 12.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                "yt-dlp",
                style = MaterialTheme.typography.bodyMedium.copy(fontFamily = VrkaMonoFamily),
                fontWeight = FontWeight.SemiBold,
                color = VrkaTokens.TextPrimary,
            )
            val channelStableLabel = stringResource(R.string.channel_stable)
            val channelNightlyLabel = stringResource(R.string.channel_nightly)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                UpdatePreference.entries.forEach { item ->
                    VrkaChip(
                        selected = settings.updatePreference == item,
                        onClick = {
                            scope.launch {
                                repository.setUpdatePreference(item)
                                updateManager.onChannelChanged(item)
                            }
                        },
                        label = when (item) {
                            UpdatePreference.STABLE -> channelStableLabel
                            UpdatePreference.NIGHTLY -> channelNightlyLabel
                        },
                        isMonospace = true,
                    )
                }
            }
        }
    }
}

@Composable
internal fun SettingsRuntimeCard(
    settings: AppSettings,
    repository: SettingsRepository,
    runtimeManager: YtDlpRuntimeManager,
    scope: CoroutineScope,
    highlightedRuntime: Boolean,
    highlightedCustomRuntimes: Boolean,
) {
    val context = LocalContext.current
    val runtimeState by runtimeManager.state.collectAsStateWithLifecycle()
    var showAddRuntimeDialog by remember { mutableStateOf(false) }
    var updatingRuntime by remember { mutableStateOf<CustomRuntime?>(null) }
    var runtimeRepoInput by remember { mutableStateOf("") }
    var runtimeExpectedSha256Input by remember { mutableStateOf("") }
    var runtimeDialogError by remember { mutableStateOf("") }
    var pendingRuntimeConfirmation by remember { mutableStateOf<RuntimeConfirmation?>(null) }

    HighlightableSettingCard(highlighted = highlightedRuntime || highlightedCustomRuntimes) {
        VrkaSettingRow(
            title = stringResource(R.string.runtime_active_title),
            subtitle = runtimeState.message.ifBlank {
                if (runtimeManager.isCustomActive()) {
                    runtimeManager.activeDescription()
                } else {
                    stringResource(R.string.runtime_stock_desc)
                }
            },
        ) {
            VrkaStatusBadge(
                if (runtimeManager.isCustomActive()) {
                    stringResource(R.string.runtime_badge_custom)
                } else {
                    stringResource(R.string.runtime_badge_stock)
                },
                if (runtimeManager.isCustomActive()) VrkaTokens.AccentLight else VrkaTokens.Success,
                isMonospace = true,
            )
        }

        VrkaDivider()

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 12.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(
                modifier = Modifier
                    .weight(1f)
                    .padding(end = 12.dp),
            ) {
                Text(
                    text = stringResource(R.string.runtime_stock_name),
                    style = MaterialTheme.typography.bodyMedium.copy(fontFamily = VrkaMonoFamily),
                    fontWeight = FontWeight.SemiBold,
                    color = VrkaTokens.TextPrimary,
                )
                Text(
                    text = stringResource(
                        R.string.runtime_stock_version,
                        runtimeManager.stockVersion().ifBlank { stringResource(R.string.status_unavailable) },
                    ),
                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = VrkaMonoFamily),
                    color = VrkaTokens.TextSecondary,
                    modifier = Modifier.padding(top = 2.dp),
                )
            }
            if (runtimeManager.isCustomActive()) {
                VrkaOutlinedButton(
                    text = stringResource(R.string.runtime_use_stock),
                    onClick = {
                        scope.launch {
                            runtimeManager.activateStock()
                                .onFailure { Toast.makeText(context, it.message, Toast.LENGTH_LONG).show() }
                        }
                    },
                    enabled = !runtimeState.working,
                    height = 32.dp,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                )
            } else {
                VrkaStatusBadge(
                    stringResource(R.string.status_active),
                    VrkaTokens.Success,
                    isMonospace = true,
                )
            }
        }

        VrkaDivider()

        VrkaSettingRow(
            title = stringResource(R.string.pref_developer_custom_runtimes),
            subtitle = stringResource(R.string.desc_developer_custom_runtimes),
        ) {
            VrkaSwitch(
                checked = settings.customRuntimesEnabled,
                onCheckedChange = { enabled ->
                    scope.launch {
                        repository.setCustomRuntimesEnabled(enabled)
                        if (!enabled && runtimeManager.isCustomActive()) {
                            runtimeManager.activateStock()
                        }
                    }
                },
            )
        }

        if (settings.customRuntimesEnabled) {
            runtimeState.snapshot.runtimes.forEach { runtime ->
                VrkaDivider()
                val isActive = runtimeManager.isCustomActive() &&
                    runtimeState.snapshot.activeId == runtime.id
                val updateTag = runtimeState.updateTags[runtime.id]
                val owner = CustomRuntimeSource.ownerOf(runtime.repo) ?: runtime.repo
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 12.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .padding(end = 12.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.runtime_owner_label, owner),
                            style = MaterialTheme.typography.labelMedium.copy(fontFamily = VrkaMonoFamily),
                            fontWeight = FontWeight.Bold,
                            color = VrkaTokens.AccentLight,
                        )
                        Text(
                            text = runtime.repo,
                            style = MaterialTheme.typography.bodyMedium.copy(fontFamily = VrkaMonoFamily),
                            fontWeight = FontWeight.SemiBold,
                            color = VrkaTokens.TextPrimary,
                        )
                        Text(
                            text = stringResource(R.string.runtime_version, runtime.version.ifBlank { runtime.tag }),
                            style = MaterialTheme.typography.bodySmall.copy(fontFamily = VrkaMonoFamily),
                            color = VrkaTokens.TextSecondary,
                            modifier = Modifier.padding(top = 2.dp),
                        )
                        Text(
                            text = "SHA-256: ${runtime.sha256}",
                            style = MaterialTheme.typography.labelSmall.copy(fontFamily = VrkaMonoFamily),
                            color = VrkaTokens.TextTertiary,
                            modifier = Modifier.padding(top = 2.dp),
                        )
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            modifier = Modifier.padding(top = 6.dp),
                        ) {
                            if (runtime.verifiedAt > 0L) {
                                VrkaStatusBadge(
                                    stringResource(R.string.runtime_badge_verified),
                                    VrkaTokens.Success,
                                    isMonospace = true,
                                )
                            }
                            if (isActive) {
                                VrkaStatusBadge(
                                    stringResource(R.string.status_active),
                                    VrkaTokens.AccentLight,
                                    isMonospace = true,
                                )
                            }
                            if (updateTag != null) {
                                VrkaStatusBadge(
                                    stringResource(R.string.runtime_badge_update),
                                    VrkaTokens.Warning,
                                    isMonospace = true,
                                )
                            }
                        }
                    }
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (!isActive) {
                            VrkaOutlinedButton(
                                text = stringResource(R.string.runtime_use),
                                onClick = {
                                    pendingRuntimeConfirmation = RuntimeConfirmation.Activate(
                                        id = runtime.id,
                                        repo = runtime.repo,
                                        owner = owner,
                                        label = "${runtime.repo} ${runtime.tag}",
                                        sha256 = runtime.sha256,
                                    )
                                },
                                enabled = !runtimeState.working,
                                height = 32.dp,
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                            )
                        }
                        VrkaOutlinedButton(
                            text = stringResource(R.string.runtime_update),
                            onClick = {
                                updatingRuntime = runtime
                                runtimeExpectedSha256Input = ""
                                runtimeDialogError = ""
                            },
                            enabled = !runtimeState.working,
                            height = 32.dp,
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                        )
                        VrkaOutlinedButton(
                            text = stringResource(R.string.runtime_remove),
                            onClick = {
                                scope.launch {
                                    runtimeManager.remove(runtime.id)
                                        .onFailure { Toast.makeText(context, it.message, Toast.LENGTH_LONG).show() }
                                }
                            },
                            enabled = !runtimeState.working && !isActive,
                            height = 32.dp,
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                        )
                    }
                }
            }

            VrkaDivider()

            VrkaOutlinedButton(
                text = stringResource(R.string.runtime_add),
                onClick = {
                    runtimeRepoInput = ""
                    runtimeExpectedSha256Input = ""
                    runtimeDialogError = ""
                    showAddRuntimeDialog = true
                },
                enabled = !runtimeState.working,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 10.dp),
                height = 40.dp,
            )

            if (runtimeState.working) {
                Text(
                    text = runtimeState.message.ifBlank { stringResource(R.string.runtime_busy) },
                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = VrkaMonoFamily),
                    color = VrkaTokens.AccentLight,
                    modifier = Modifier.padding(top = 8.dp),
                )
            }

            Text(
                text = stringResource(R.string.runtime_custom_warning),
                style = MaterialTheme.typography.bodySmall,
                color = VrkaTokens.TextTertiary,
                modifier = Modifier.padding(top = 10.dp),
            )
        }
    }

    if (showAddRuntimeDialog) {
        val repoRequiredMessage = stringResource(R.string.runtime_repo_required)
        val shaRequiredMessage = stringResource(R.string.runtime_sha256_required)
        val parsedOwner = CustomRuntimeSource.ownerOf(runtimeRepoInput)
        AlertDialog(
            onDismissRequest = { if (!runtimeState.working) showAddRuntimeDialog = false },
            title = {
                Text(
                    stringResource(R.string.runtime_add_title),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = VrkaTokens.TextPrimary,
                )
            },
            text = {
                Column {
                    Text(
                        stringResource(R.string.runtime_add_desc),
                        style = MaterialTheme.typography.bodySmall,
                        color = VrkaTokens.TextSecondary,
                    )
                    Spacer(Modifier.height(12.dp))
                    OutlinedTextField(
                        value = runtimeRepoInput,
                        onValueChange = {
                            runtimeRepoInput = it
                            runtimeDialogError = ""
                        },
                        singleLine = true,
                        enabled = !runtimeState.working,
                        label = { Text(stringResource(R.string.runtime_repo_hint)) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (parsedOwner != null) {
                        Text(
                            text = stringResource(R.string.runtime_owner_label, parsedOwner),
                            style = MaterialTheme.typography.bodySmall.copy(fontFamily = VrkaMonoFamily),
                            fontWeight = FontWeight.SemiBold,
                            color = VrkaTokens.AccentLight,
                            modifier = Modifier.padding(top = 6.dp),
                        )
                    }
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = runtimeExpectedSha256Input,
                        onValueChange = {
                            runtimeExpectedSha256Input = it
                            runtimeDialogError = ""
                        },
                        singleLine = true,
                        enabled = !runtimeState.working,
                        label = { Text(stringResource(R.string.runtime_expected_sha256_hint)) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (runtimeDialogError.isNotBlank()) {
                        Text(
                            text = runtimeDialogError,
                            style = MaterialTheme.typography.bodySmall,
                            color = VrkaTokens.Error,
                            modifier = Modifier.padding(top = 8.dp),
                        )
                    }
                    if (runtimeState.working) {
                        Text(
                            text = runtimeState.message.ifBlank { stringResource(R.string.runtime_busy) },
                            style = MaterialTheme.typography.bodySmall.copy(fontFamily = VrkaMonoFamily),
                            color = VrkaTokens.AccentLight,
                            modifier = Modifier.padding(top = 8.dp),
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val normalizedRepo = CustomRuntimeSource.normalizeRepo(runtimeRepoInput)
                        if (normalizedRepo == null) {
                            runtimeDialogError = repoRequiredMessage
                            return@TextButton
                        }
                        val normalizedSha = CustomRuntimeSource.normalizeSha256(runtimeExpectedSha256Input)
                        if (normalizedSha == null) {
                            runtimeDialogError = shaRequiredMessage
                            return@TextButton
                        }
                        val owner = CustomRuntimeSource.ownerOf(normalizedRepo) ?: normalizedRepo
                        showAddRuntimeDialog = false
                        pendingRuntimeConfirmation = RuntimeConfirmation.Install(
                            repo = normalizedRepo,
                            owner = owner,
                            expectedSha256 = normalizedSha,
                        )
                    },
                    enabled = !runtimeState.working,
                ) {
                    Text(stringResource(R.string.runtime_install), color = VrkaTokens.Accent)
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { showAddRuntimeDialog = false },
                    enabled = !runtimeState.working,
                ) {
                    Text(stringResource(R.string.fallback_cancel), color = VrkaTokens.TextSecondary)
                }
            },
            containerColor = VrkaTokens.SurfaceCard,
        )
    }

    updatingRuntime?.let { runtimeTarget ->
        val shaRequiredMessage = stringResource(R.string.runtime_sha256_required)
        val owner = CustomRuntimeSource.ownerOf(runtimeTarget.repo) ?: runtimeTarget.repo
        AlertDialog(
            onDismissRequest = { if (!runtimeState.working) updatingRuntime = null },
            title = {
                Text(
                    stringResource(R.string.runtime_update_title),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = VrkaTokens.TextPrimary,
                )
            },
            text = {
                Column {
                    Text(
                        text = stringResource(R.string.runtime_owner_label, owner),
                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = VrkaMonoFamily),
                        fontWeight = FontWeight.Bold,
                        color = VrkaTokens.AccentLight,
                    )
                    Text(
                        text = runtimeTarget.repo,
                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = VrkaMonoFamily),
                        color = VrkaTokens.TextSecondary,
                        modifier = Modifier.padding(top = 2.dp),
                    )
                    Spacer(Modifier.height(10.dp))
                    OutlinedTextField(
                        value = runtimeExpectedSha256Input,
                        onValueChange = {
                            runtimeExpectedSha256Input = it
                            runtimeDialogError = ""
                        },
                        singleLine = true,
                        enabled = !runtimeState.working,
                        label = { Text(stringResource(R.string.runtime_expected_sha256_hint)) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (runtimeDialogError.isNotBlank()) {
                        Text(
                            text = runtimeDialogError,
                            style = MaterialTheme.typography.bodySmall,
                            color = VrkaTokens.Error,
                            modifier = Modifier.padding(top = 8.dp),
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val normalizedSha = CustomRuntimeSource.normalizeSha256(runtimeExpectedSha256Input)
                        if (normalizedSha == null) {
                            runtimeDialogError = shaRequiredMessage
                            return@TextButton
                        }
                        updatingRuntime = null
                        pendingRuntimeConfirmation = RuntimeConfirmation.Update(
                            id = runtimeTarget.id,
                            repo = runtimeTarget.repo,
                            owner = owner,
                            expectedSha256 = normalizedSha,
                        )
                    },
                    enabled = !runtimeState.working,
                ) {
                    Text(stringResource(R.string.runtime_update), color = VrkaTokens.Accent)
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { updatingRuntime = null },
                    enabled = !runtimeState.working,
                ) {
                    Text(stringResource(R.string.fallback_cancel), color = VrkaTokens.TextSecondary)
                }
            },
            containerColor = VrkaTokens.SurfaceCard,
        )
    }

    pendingRuntimeConfirmation?.let { confirmation ->
        AlertDialog(
            onDismissRequest = { if (!runtimeState.working) pendingRuntimeConfirmation = null },
            title = {
                Text(
                    "Untrusted custom runtime",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = VrkaTokens.TextPrimary,
                )
            },
            text = {
                Column {
                    Text(
                        stringResource(R.string.runtime_untrusted_warning),
                        style = MaterialTheme.typography.bodySmall,
                        color = VrkaTokens.TextSecondary,
                    )
                    Spacer(Modifier.height(8.dp))
                    val confirmationOwner = when (confirmation) {
                        is RuntimeConfirmation.Activate -> confirmation.owner
                        is RuntimeConfirmation.Install -> confirmation.owner
                        is RuntimeConfirmation.Update -> confirmation.owner
                    }
                    Text(
                        text = stringResource(R.string.runtime_owner_label, confirmationOwner),
                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = VrkaMonoFamily),
                        fontWeight = FontWeight.Bold,
                        color = VrkaTokens.Warning,
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = when (confirmation) {
                            is RuntimeConfirmation.Activate -> "${confirmation.label}\nSHA-256: ${confirmation.sha256}"
                            is RuntimeConfirmation.Install -> "${confirmation.repo}\nSHA-256: ${confirmation.expectedSha256}"
                            is RuntimeConfirmation.Update -> "${confirmation.repo}\nSHA-256: ${confirmation.expectedSha256}"
                        },
                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = VrkaMonoFamily),
                        color = VrkaTokens.Warning,
                    )
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val action = confirmation
                        pendingRuntimeConfirmation = null
                        scope.launch {
                            val result = when (action) {
                                is RuntimeConfirmation.Activate -> runtimeManager.activateCustom(action.id)
                                    .map { "Custom runtime activated." }
                                is RuntimeConfirmation.Install -> runtimeManager.install(action.repo, action.expectedSha256)
                                is RuntimeConfirmation.Update -> runtimeManager.update(action.id, action.expectedSha256)
                            }
                            result.onSuccess { message ->
                                if (action is RuntimeConfirmation.Install) {
                                    runtimeRepoInput = ""
                                    runtimeExpectedSha256Input = ""
                                } else if (action is RuntimeConfirmation.Update) {
                                    runtimeExpectedSha256Input = ""
                                }
                                Toast.makeText(context, message, Toast.LENGTH_LONG).show()
                            }.onFailure { error ->
                                val message = error.message ?: installFailedMessageFallback(context)
                                if (action is RuntimeConfirmation.Install) {
                                    runtimeDialogError = message
                                    showAddRuntimeDialog = true
                                } else {
                                    Toast.makeText(context, message, Toast.LENGTH_LONG).show()
                                }
                            }
                        }
                    },
                    enabled = !runtimeState.working,
                ) {
                    Text("Continue", color = VrkaTokens.Warning)
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { pendingRuntimeConfirmation = null },
                    enabled = !runtimeState.working,
                ) {
                    Text(stringResource(R.string.fallback_cancel), color = VrkaTokens.TextSecondary)
                }
            },
            containerColor = VrkaTokens.SurfaceCard,
        )
    }
}

@Composable
internal fun SettingsBrowserCard(
    geckoReady: Boolean,
    uBlockActive: Boolean,
    uBlockInstalledVersion: String?,
    mediaDetectorActive: Boolean,
    mediaDetectorBundled: Boolean,
    browserSessionActive: Boolean,
    scope: CoroutineScope,
    highlighted: Boolean,
) {
    val context = LocalContext.current
    var showClearDialog by remember { mutableStateOf(false) }
    var isClearingSession by remember { mutableStateOf(false) }
    var clearSessionMessage by remember { mutableStateOf<String?>(null) }

    HighlightableSettingCard(highlighted = highlighted) {
        VrkaSettingRow(
            title = stringResource(R.string.pref_browser_engine),
            subtitle = "GeckoView ${BuildConfig.GECKOVIEW_VERSION} • arm64-v8a",
        ) {
            BrowserStatusBadge(BrowserSubsystemStatus.engine(geckoReady))
        }

        VrkaDivider()

        VrkaSettingRow(
            title = stringResource(R.string.pref_ad_blocking),
            subtitle = stringResource(R.string.desc_ad_blocking),
        ) {
            BrowserStatusBadge(
                BrowserSubsystemStatus.adBlocker(uBlockActive, uBlockInstalledVersion),
            )
        }

        VrkaDivider()

        VrkaSettingRow(
            title = stringResource(R.string.pref_media_detection),
            subtitle = stringResource(R.string.desc_media_detection),
        ) {
            BrowserStatusBadge(
                BrowserSubsystemStatus.mediaDetection(mediaDetectorActive, mediaDetectorBundled),
            )
        }

        VrkaDivider()

        VrkaSettingRow(
            title = stringResource(R.string.pref_browser_session),
            subtitle = clearSessionMessage ?: stringResource(R.string.desc_browser_session_default),
        ) {
            Column(
                horizontalAlignment = Alignment.End,
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                BrowserStatusBadge(BrowserSubsystemStatus.session(browserSessionActive))
                VrkaOutlinedButton(
                    text = if (isClearingSession) stringResource(R.string.btn_clearing) else stringResource(R.string.btn_clear_session),
                    onClick = { showClearDialog = true },
                    enabled = !isClearingSession,
                    height = 32.dp,
                )
            }
        }
    }

    if (showClearDialog) {
        AlertDialog(
            onDismissRequest = { showClearDialog = false },
            title = {
                Text(
                    stringResource(R.string.dialog_clear_browser_title),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = VrkaTokens.TextPrimary,
                )
            },
            text = {
                Text(
                    stringResource(R.string.dialog_clear_browser_desc),
                    style = MaterialTheme.typography.bodyMedium,
                    color = VrkaTokens.TextSecondary,
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showClearDialog = false
                        isClearingSession = true
                        scope.launch {
                            val success = GeckoRuntimeManager.getInstance(context).clearBrowserSession()
                            isClearingSession = false
                            clearSessionMessage = if (success) {
                                context.resources.getString(R.string.msg_session_cleared)
                            } else {
                                context.resources.getString(R.string.msg_session_clear_failed)
                            }
                        }
                    },
                ) {
                    Text(stringResource(R.string.btn_clear), color = VrkaTokens.Accent)
                }
            },
            dismissButton = {
                TextButton(onClick = { showClearDialog = false }) {
                    Text(stringResource(R.string.fallback_cancel), color = VrkaTokens.TextSecondary)
                }
            },
            containerColor = VrkaTokens.SurfaceCard,
        )
    }
}

private fun installFailedMessageFallback(context: Context): String =
    context.getString(R.string.runtime_install_failed)
