package com.mvrk.vrka

import androidx.compose.ui.res.stringResource
import java.util.UUID

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.DrawableRes
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.graphicsLayer
import com.mvrk.vrka.ui.backdrop.backdrops.layerBackdrop
import com.mvrk.vrka.ui.backdrop.backdrops.rememberLayerBackdrop
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.paging.compose.collectAsLazyPagingItems
import com.mvrk.vrka.engine.EngineDownloadState
import com.mvrk.vrka.ui.AppUpdateDialog
import com.mvrk.vrka.update.AppUpdateCheckState
import com.mvrk.vrka.update.AppReleaseInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun VrkaRoot(
    manager: VrkaDownloadManager,
    openQueueRequests: StateFlow<Long>,
) {
    val context = LocalContext.current
    val resources = androidx.compose.ui.platform.LocalResources.current
    val storagePreparingMsg = stringResource(R.string.storage_preparing)
    val storageUnavailableMsg = stringResource(R.string.storage_unavailable)
    val storageRecoveryPartialMsg = stringResource(R.string.storage_recovery_partial)
    val playlistLoadFailedMsg = stringResource(R.string.playlist_load_failed)
    val historyRecordRetainedMsg = stringResource(R.string.history_record_retained_recovery)
    val historyDeleteFileRetainedMsg = stringResource(R.string.history_delete_file_retained_recovery)
    val historySomeRecordsRetainedMsg = stringResource(R.string.history_some_records_retained_recovery)
    val historySomeFilesRetainedMsg = stringResource(R.string.history_some_files_retained_recovery)
    val historyRecordsPendingMsg = stringResource(R.string.history_records_pending_recovery)
    val cleanupRetryFailedMsg = stringResource(R.string.cleanup_retry_failed)
    val jobs by manager.jobs.collectAsStateWithLifecycle()
    val storageStatus by manager.storageStatus.collectAsStateWithLifecycle()
    val historyPager = remember(manager) { manager.historyPager() }
    val historyFlow = remember(historyPager) { historyPager?.flow }
    val pagedHistory = if (historyFlow != null) historyFlow.collectAsLazyPagingItems() else null
    val historyCount = remember(jobs) { jobs.count { it.state.isTerminal } }
    var historyTotal by remember { mutableStateOf(historyCount) }
    LaunchedEffect(pagedHistory?.itemCount, jobs) {
        historyTotal = if (pagedHistory != null) manager.terminalJobCount() else historyCount
    }
    val openQueueToken by openQueueRequests.collectAsStateWithLifecycle()
    val settings by manager.settingsRepository.settings.collectAsStateWithLifecycle()
    val runtime by manager.runtime.collectAsStateWithLifecycle()
    val diagnostics by manager.diagnostics.collectAsStateWithLifecycle()
    val deadLetterCleanupTasks by manager.deadLetterCleanupTasks.collectAsStateWithLifecycle()
    val appUpdateCheckState by manager.appUpdateManager.checkState.collectAsStateWithLifecycle()
    val appUpdateDownloadState by manager.appUpdateManager.downloadState.collectAsStateWithLifecycle()
    val componentStatuses by manager.componentUpdateManager.components.collectAsStateWithLifecycle()
    val startupUpdateDialogData by manager.componentUpdateManager.startupUpdateDialogData.collectAsStateWithLifecycle()
    val destinations = remember { VrkaDestination.entries }
    val pagerState = rememberPagerState(
        initialPage = 0,
        pageCount = { destinations.size },
    )
    val destination = destinations[pagerState.currentPage]
    var pendingDownload by remember { mutableStateOf<PendingDownload?>(null) }
    var pendingAppUpdate by remember { mutableStateOf<AppReleaseInfo?>(null) }
    val snackbar = remember { SnackbarHostState() }
    LaunchedEffect(storageStatus) {
        when (storageStatus.readiness.name) {
            "INITIALIZING", "MIGRATING" -> snackbar.showSnackbar(storagePreparingMsg)
            "MIGRATION_FAILED", "STORAGE_FAILED" -> snackbar.showSnackbar(
                storageStatus.message.ifBlank { storageUnavailableMsg },
            )
            else -> {
                if (storageStatus.partialReadiness) {
                    snackbar.showSnackbar(
                        storageStatus.message.ifBlank { storageRecoveryPartialMsg },
                    )
                }
            }
        }
    }
    val scope = rememberCoroutineScope()

    LaunchedEffect(Unit) {
        val loaded = manager.settingsRepository.awaitLatest()
        manager.appUpdateManager.checkForUpdate(
            isManual = false,
            frequencyOverride = loaded.updateCheckFrequency,
        )
        manager.componentUpdateManager.performStartupCheckIfNeeded(
            channel = loaded.updatePreference,
            frequency = loaded.updateCheckFrequency,
        )
    }

    suspend fun executeEnqueue(request: DownloadRequest, estimate: SizeEstimate?) {
        val isPurePlaylist = PlaylistRouting.isPurePlaylistUrl(request.url)
        val targetReq = when {
            isPurePlaylist -> request.copy(isPlaylist = true)
            !request.isPlaylist && PlaylistRouting.isVideoWithPlaylistContext(request.url) ->
                request.copy(url = PlaylistRouting.stripPlaylistContext(request.url))
            else -> request
        }
        if (targetReq.isPlaylist) {
            val items = manager.expandPlaylist(targetReq)
            if (!items.isNullOrEmpty()) {
                val playlistGroupId = UUID.randomUUID().toString()
                val batchItems = items.map { item ->
                    targetReq.copy(
                        url = item.url,
                        isPlaylist = false,
                        playlistItemIndex = item.playlistItemIndex,
                        playlistItemCount = item.playlistItemCount,
                        playlistItemId = item.playlistItemId,
                        playlistGroupId = playlistGroupId,
                        playlistTitle = item.playlistTitle,
                    ) to item.estimate
                }
                when (val result = withContext(Dispatchers.IO) { manager.enqueueBatch(batchItems, playlistGroupId) }) {
                    is BatchEnqueueResult.Rejected -> snackbar.showSnackbar(result.message)
                    is BatchEnqueueResult.Accepted -> {}
                }
                return
            } else {
                snackbar.showSnackbar(playlistLoadFailedMsg)
                return
            }
        }
        val result = withContext(Dispatchers.IO) { manager.enqueue(targetReq, estimate) }
        if (result is EnqueueResult.Rejected) {
            snackbar.showSnackbar(result.message)
        }
    }

    val notificationsOffMsg = stringResource(R.string.snackbar_notifications_off)
    val turnOnLabel = stringResource(R.string.btn_turn_on)
    val readinessSource = remember(context) { AndroidNotificationReadinessSource(context) }
    var permissionRequestedThisSession by remember { mutableStateOf(false) }

    val notificationPermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        permissionRequestedThisSession = true
        scope.launch {
            manager.settingsRepository.setNotificationPermissionAsked(true)
        }
        pendingDownload?.let {
            scope.launch { executeEnqueue(it.request, it.estimate) }
        }
        pendingDownload = null
        pendingAppUpdate?.let(manager.appUpdateManager::downloadAndInstall)
        pendingAppUpdate = null
        if (!granted) {
            scope.launch {
                val action = snackbar.showSnackbar(
                    message = notificationsOffMsg,
                    actionLabel = turnOnLabel,
                    duration = androidx.compose.material3.SnackbarDuration.Long,
                )
                if (action == androidx.compose.material3.SnackbarResult.ActionPerformed) {
                    val latest = readinessSource.evaluateReadiness(
                        permissionAsked = true,
                        preference = settings.downloadAlertStyle,
                    )
                    if (latest.action == AlertReadinessAction.OPEN_LIVE_ALERT_SETTINGS ||
                        latest.action == AlertReadinessAction.OPEN_CHANNEL_SETTINGS
                    ) {
                        DownloadNotifications.openSettingsForReadiness(
                            context = context,
                            readiness = latest,
                            preference = settings.downloadAlertStyle,
                            source = readinessSource,
                        )
                    } else {
                        DownloadNotifications.openSettingsSafely(
                            context,
                            DownloadNotifications.openAppNotificationSettingsIntent(context),
                        )
                    }
                }
            }
        }
    }

    fun shouldAskNotificationsOnStart(): Boolean {
        val granted = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS,
            ) == PackageManager.PERMISSION_GRANTED
        return NotificationPermissionPolicy.shouldAskAutomaticallyOnDownload(
            sdkInt = Build.VERSION.SDK_INT,
            notificationsGranted = granted,
            permissionAsked = settings.notificationPermissionAsked || permissionRequestedThisSession,
        )
    }

    fun enqueue(request: DownloadRequest, estimate: SizeEstimate?) {
        if (shouldAskNotificationsOnStart()) {
            permissionRequestedThisSession = true
            scope.launch {
                manager.settingsRepository.setNotificationPermissionAsked(true)
            }
            pendingDownload = PendingDownload(request, estimate)
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            scope.launch {
                executeEnqueue(request, estimate)
            }
        }
        scope.launch {
            pagerState.animateScrollToPage(destinations.indexOf(VrkaDestination.QUEUE))
        }
    }

    val enqueueFailedMessage = stringResource(R.string.snackbar_enqueue_failed)

    fun downloadAppUpdate(release: AppReleaseInfo) {
        if (shouldAskNotificationsOnStart()) {
            permissionRequestedThisSession = true
            scope.launch {
                manager.settingsRepository.setNotificationPermissionAsked(true)
            }
            pendingAppUpdate = release
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            manager.appUpdateManager.downloadAndInstall(release)
        }
    }

    val stripActiveJobs = remember(jobs) { selectStripActiveJobs(jobs) }
    val stripJobSignature = remember(jobs) { jobs.map { it.id to it.state } }
    val primaryActiveJob = stripActiveJobs.firstOrNull()
    val stripController = rememberSaveable(saver = TransientDownloadStripSaver) {
        TransientDownloadStripController()
    }
    LaunchedEffect(destination, stripJobSignature) {
        stripController.onSnapshot(destination, jobs)
    }
    val isQueueTab = destination == VrkaDestination.QUEUE
    val hasActiveStripJobs = stripActiveJobs.isNotEmpty()
    val stripVisible = stripController.visible
    val stripRevealEpoch = stripController.revealEpoch
    LaunchedEffect(stripVisible, stripRevealEpoch, isQueueTab, hasActiveStripJobs) {
        if (!stripVisible || isQueueTab || !hasActiveStripJobs) return@LaunchedEffect
        val remainingMs = stripController.remainingTimeoutMs(stripRevealEpoch)
        if (remainingMs <= 0L) {
            stripController.onTimeoutElapsed(stripRevealEpoch)
            return@LaunchedEffect
        }
        kotlinx.coroutines.delay(remainingMs)
        stripController.onTimeoutElapsed(stripRevealEpoch)
    }

    androidx.compose.runtime.SideEffect {
        android.util.Log.d("VrkaNavPerf", "VrkaRoot destination committed: ${destination.name}")
    }

    VrkaTheme(
        themeMode = settings.themeMode,
        amoled = settings.amoled,
        fontPreference = settings.fontPreference,
    ) {
        val backgroundColor = MaterialTheme.colorScheme.background
        val screenBackdrop = rememberLayerBackdrop(
            onDraw = remember(backgroundColor) {
                {
                    drawRect(backgroundColor)
                    drawContent()
                }
            },
        )
        LaunchedEffect(destination) {
            screenBackdrop.forceInvalidate()
        }
        CompositionLocalProvider(LocalAppBackdrop provides screenBackdrop) {
            Surface(
                modifier = Modifier.fillMaxSize(),
                color = MaterialTheme.colorScheme.background,
                contentColor = MaterialTheme.colorScheme.onBackground,
            ) {
                Box(
                    modifier = Modifier.fillMaxSize(),
                ) {
                    // Memoized job lists: Prevents allocating new ArrayLists on destination changes
                    val activeJobs = remember(jobs) { jobs.filterNot { it.state.isTerminal } }
                    val historyJobs = remember(jobs) { jobs.filter { it.state.isTerminal } }

                    val handleEnqueue = remember(scope, snackbar, enqueueFailedMessage) {
                        { request: DownloadRequest, estimate: SizeEstimate? ->
                            runCatching { enqueue(request, estimate) }.onFailure { error ->
                                pendingDownload = null
                                val message = error.message ?: enqueueFailedMessage
                                scope.launch { snackbar.showSnackbar(message) }
                            }
                            Unit
                        }
                    }

                    val scrollBackdropConnection = remember(screenBackdrop) {
                        object : androidx.compose.ui.input.nestedscroll.NestedScrollConnection {
                            override fun onPreScroll(
                                available: androidx.compose.ui.geometry.Offset,
                                source: androidx.compose.ui.input.nestedscroll.NestedScrollSource,
                            ): androidx.compose.ui.geometry.Offset {
                                screenBackdrop.invalidate()
                                return androidx.compose.ui.geometry.Offset.Zero
                            }

                            override fun onPostScroll(
                                consumed: androidx.compose.ui.geometry.Offset,
                                available: androidx.compose.ui.geometry.Offset,
                                source: androidx.compose.ui.input.nestedscroll.NestedScrollSource,
                            ): androidx.compose.ui.geometry.Offset {
                                screenBackdrop.invalidate()
                                return androidx.compose.ui.geometry.Offset.Zero
                            }

                            override suspend fun onPreFling(
                                available: androidx.compose.ui.unit.Velocity,
                            ): androidx.compose.ui.unit.Velocity {
                                screenBackdrop.forceInvalidate()
                                return androidx.compose.ui.unit.Velocity.Zero
                            }

                            override suspend fun onPostFling(
                                consumed: androidx.compose.ui.unit.Velocity,
                                available: androidx.compose.ui.unit.Velocity,
                            ): androidx.compose.ui.unit.Velocity {
                                screenBackdrop.forceInvalidate()
                                return androidx.compose.ui.unit.Velocity.Zero
                            }
                        }
                    }

                    // Responsive swipeable pager: synchronized with bottom nav and indicator puck
                    HorizontalPager(
                        state = pagerState,
                        modifier = Modifier
                            .fillMaxSize()
                            .nestedScroll(scrollBackdropConnection)
                            .layerBackdrop(screenBackdrop),
                        beyondViewportPageCount = 1,
                    ) { page ->
                        when (destinations[page]) {
                            VrkaDestination.DOWNLOAD -> {
                                HomeScreen(
                                    settings = settings,
                                    repository = manager.settingsRepository,
                                    runtime = runtime,
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .statusBarsPadding(),
                                    onEnqueue = handleEnqueue,
                                    onEstimateSize = { request, force -> manager.estimateSize(request, force) },
                                    onLoadMetadata = { request -> manager.metadata(request) },
                                    onUpdateDownloadLocation = { uri, mode, configured ->
                                        scope.launch {
                                            manager.settingsRepository.setDownloadLocation(uri, mode, configured)
                                        }
                                    },
                                )
                            }
                            VrkaDestination.QUEUE -> {
                                JobsScreen(
                                    jobs = activeJobs,
                                    emptyMessage = stringResource(R.string.queue_empty_message),
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .statusBarsPadding(),
                                    onCancel = manager::cancel,
                                    onPause = manager::pause,
                                    onResume = manager::resume,
                                    onPauseAll = manager::pauseAll,
                                    onResumeAll = manager::resumeAll,
                                    onRetry = { id -> scope.launch { manager.retry(id) } },
                                    onOpen = manager::openOutput,
                                    onShare = manager::shareOutput,
                                    onDelete = manager::deleteJob,
                                    onShowFallback = manager::showFallbackView,
                                    onSetDestination = manager::setJobDestination,
                                )
                            }
                            VrkaDestination.HISTORY -> {
                                JobsScreen(
                                    jobs = if (pagedHistory == null) historyJobs else emptyList(),
                                    emptyMessage = stringResource(R.string.history_empty_message),
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .statusBarsPadding(),
                                    pagedJobs = pagedHistory,
                                    totalJobCount = historyTotal,
                                    onLoadAllIds = { manager.allTerminalJobIds() },
                                    onCancel = manager::cancel,
                                    onRetry = { id -> scope.launch { manager.retry(id) } },
                                    onOpen = manager::openOutput,
                                    onShare = manager::shareOutput,
                                    onDelete = manager::deleteJob,
                                    onDeleteRecord = { id ->
                                        scope.launch {
                                            val result = manager.deleteHistoryRecordWithResult(id)
                                            if (result.deletedRecordsCount == 0) {
                                                snackbar.showSnackbar(historyRecordRetainedMsg)
                                            }
                                        }
                                    },
                                    onDeleteWithFile = { id ->
                                        scope.launch {
                                            val result = manager.deleteJobWithFiles(id)
                                            if (result.failedFilesCount > 0 || result.deletedRecordsCount == 0) {
                                                snackbar.showSnackbar(historyDeleteFileRetainedMsg)
                                            }
                                        }
                                    },
                                    onDeleteRecords = { ids ->
                                        scope.launch {
                                            val result = manager.deleteHistoryRecordsWithResult(ids)
                                            if (result.deletedRecordsCount < ids.size) {
                                                snackbar.showSnackbar(historySomeRecordsRetainedMsg)
                                            }
                                        }
                                    },
                                    onDeleteJobsWithFiles = { ids ->
                                        scope.launch {
                                            val result = manager.deleteJobsWithFiles(ids)
                                            if (result.failedFilesCount > 0 || result.deletedRecordsCount < ids.size) {
                                                snackbar.showSnackbar(historySomeFilesRetainedMsg)
                                            }
                                        }
                                    },
                                    onClearAll = { deleteFiles ->
                                        scope.launch {
                                            val result = manager.clearAllHistory(deleteFiles)
                                            if (result.failedFilesCount > 0) {
                                                snackbar.showSnackbar(
                                                    resources.getString(
                                                        R.string.history_clear_partial_recovery,
                                                        result.deletedRecordsCount,
                                                        result.failedFilesCount,
                                                    ),
                                                )
                                            } else if (result.deletedRecordsCount == 0 && historyTotal > 0) {
                                                snackbar.showSnackbar(historyRecordsPendingMsg)
                                            }
                                        }
                                    },
                                    onClear = manager::clearFinished,
                                )
                            }
                            VrkaDestination.SETTINGS -> {
                                SettingsScreen(
                                    settings = settings,
                                    runtime = runtime,
                                    repository = manager.settingsRepository,
                                    onUpdateRuntime = manager::updateRuntime,
                                    runtimeManager = manager.ytDlpRuntimeManager,
                                    diagnostics = diagnostics,
                                    onClearDiagnostics = manager::clearDiagnostics,
                                    deadLetterCleanupTasks = deadLetterCleanupTasks,
                                    onRetryAllCleanup = {
                                        val ok = manager.retryAllPendingCleanup()
                                        if (!ok) {
                                            snackbar.showSnackbar(cleanupRetryFailedMsg)
                                        }
                                        ok
                                    },
                                    onShowMessage = { message ->
                                        scope.launch { snackbar.showSnackbar(message) }
                                    },
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .statusBarsPadding(),
                                )
                            }
                        }
                    }

                SnackbarHost(
                    hostState = snackbar,
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .navigationBarsPadding()
                        .padding(bottom = 96.dp),
                )

                Column(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .navigationBarsPadding()
                        .padding(bottom = 12.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    AnimatedVisibility(
                        visible = stripVisible && primaryActiveJob != null && !isQueueTab,
                        enter = slideInVertically(
                            initialOffsetY = { it },
                            animationSpec = tween(220, easing = FastOutSlowInEasing),
                        ) + fadeIn(animationSpec = tween(180)),
                        exit = slideOutVertically(
                            targetOffsetY = { it },
                            animationSpec = tween(180, easing = FastOutSlowInEasing),
                        ) + fadeOut(animationSpec = tween(140)),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 24.dp, vertical = 6.dp),
                    ) {
                        if (primaryActiveJob != null) {
                            ActiveDownloadStrip(
                                job = primaryActiveJob,
                                activeJobs = stripActiveJobs,
                                onClick = {
                                    scope.launch {
                                        pagerState.animateScrollToPage(destinations.indexOf(VrkaDestination.QUEUE))
                                    }
                                },
                                onDismiss = { stripController.onUserDismiss() },
                            )
                        }
                    }

                    VrkaFloatingNavBar(
                        selectedDestination = destination,
                        pagerState = pagerState,
                        onDestinationSelected = { dest ->
                            scope.launch {
                                pagerState.animateScrollToPage(destinations.indexOf(dest))
                            }
                        },
                    )
                }

                val activeFallback by manager.activeFallback.collectAsStateWithLifecycle()
                if (activeFallback != null && activeFallback!!.isVisible) {
                    FallbackInteractionOverlay(
                        fallbackState = activeFallback!!,
                        onDismiss = manager::dismissFallbackView,
                        onCancel = { manager.cancel(activeFallback!!.jobId) },
                    )
                }

                if (appUpdateCheckState is AppUpdateCheckState.UpdateAvailable) {
                    val release = (appUpdateCheckState as AppUpdateCheckState.UpdateAvailable).release
                    AppUpdateDialog(
                        release = release,
                        downloadState = appUpdateDownloadState,
                        onDownloadClick = { downloadAppUpdate(release) },
                        onDismissClick = manager.appUpdateManager::dismissUpdate,
                        onInstallClick = {
                            if (appUpdateDownloadState is com.mvrk.vrka.update.AppUpdateDownloadState.ReadyToInstall) {
                                manager.appUpdateManager.installApk((appUpdateDownloadState as com.mvrk.vrka.update.AppUpdateDownloadState.ReadyToInstall).file)
                            } else {
                                downloadAppUpdate(release)
                            }
                        },
                    )
                }

                startupUpdateDialogData?.let { dialogData ->
                    com.mvrk.vrka.ui.ComponentStartupUpdateDialog(
                        dialogData = dialogData,
                        componentStatuses = componentStatuses,
                        onUpdateNow = {
                            manager.componentUpdateManager.applyAllUpdates(
                                channel = settings.updatePreference,
                                wifiOnly = settings.updateWifiOnly,
                            )
                        },
                        onRetryComponent = { id ->
                            manager.componentUpdateManager.applyUpdate(
                                id = id,
                                channel = settings.updatePreference,
                                wifiOnly = settings.updateWifiOnly,
                            )
                        },
                        onDismiss = {
                            manager.componentUpdateManager.dismissStartupDialog(snooze = true)
                        },
                    )
                }

            }
        }
    }
    }

    LaunchedEffect(openQueueToken) {
        if (openQueueToken > 0L) {
            pagerState.animateScrollToPage(destinations.indexOf(VrkaDestination.QUEUE))
        }
    }
}

internal enum class FallbackOverlayPromptMode {
    VERIFICATION_REQUIRED,
    CAPTURING_MEDIA,
    PRESS_PLAY,
}

internal fun resolveFallbackOverlayPromptMode(
    engineState: EngineDownloadState,
    candidateCount: Int,
    hasVerificationChallenge: Boolean,
): FallbackOverlayPromptMode = when {
    engineState == EngineDownloadState.BROWSER_INTERACTION_REQUIRED || hasVerificationChallenge ->
        FallbackOverlayPromptMode.VERIFICATION_REQUIRED
    candidateCount > 0 -> FallbackOverlayPromptMode.CAPTURING_MEDIA
    else -> FallbackOverlayPromptMode.PRESS_PLAY
}

internal fun resolveFallbackOverlayStatus(
    context: Context,
    engineState: EngineDownloadState,
    candidateCount: Int,
    hasVerificationChallenge: Boolean,
): String = when (resolveFallbackOverlayPromptMode(engineState, candidateCount, hasVerificationChallenge)) {
    FallbackOverlayPromptMode.VERIFICATION_REQUIRED ->
        context.getString(R.string.fallback_verification_required_prompt)
    FallbackOverlayPromptMode.CAPTURING_MEDIA ->
        context.getString(R.string.fallback_capturing_streams, candidateCount)
    FallbackOverlayPromptMode.PRESS_PLAY ->
        context.getString(R.string.fallback_press_play_prompt)
}

@Composable
private fun FallbackInteractionOverlay(
    fallbackState: ActiveFallbackState,
    onDismiss: () -> Unit,
    onCancel: () -> Unit,
) {
    val session by fallbackState.engine.activeSession.collectAsStateWithLifecycle()
    val candidateCount by fallbackState.engine.candidateCount.collectAsStateWithLifecycle()
    val engineState by fallbackState.engine.engineState.collectAsStateWithLifecycle()
    val verificationChallenge by fallbackState.engine.verificationChallenge.collectAsStateWithLifecycle()
    val candidatePrompt by fallbackState.engine.pendingCandidateConfirmation.collectAsStateWithLifecycle()

    androidx.compose.runtime.DisposableEffect(fallbackState.engine) {
        fallbackState.engine.setOverlayAttached(true)
        onDispose { fallbackState.engine.setOverlayAttached(false) }
    }

    Surface(
        modifier = Modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.background,
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            Surface(
                color = MaterialTheme.colorScheme.surface,
                tonalElevation = 4.dp,
                modifier = Modifier
                    .fillMaxWidth()
                    .statusBarsPadding()
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Row(
                            modifier = Modifier.weight(1f, fill = false),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Surface(
                                shape = androidx.compose.foundation.shape.RoundedCornerShape(6.dp),
                                color = VrkaWarning.copy(alpha = 0.2f),
                            ) {
                                Text(
                                    stringResource(R.string.fallback_badge),
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = androidx.compose.ui.text.font.FontWeight.Bold,
                                    color = VrkaWarning,
                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 3.dp),
                                )
                            }
                            Text(
                                text = fallbackState.job.title.ifBlank {
                                    runCatching { Uri.parse(fallbackState.engine.targetUrl).host }.getOrNull().orEmpty()
                                },
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = androidx.compose.ui.text.font.FontWeight.Bold,
                                maxLines = 1,
                                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                            )
                        }

                        Spacer(Modifier.width(8.dp))

                        Row(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            OutlinedButton(
                                onClick = onDismiss,
                                contentPadding = androidx.compose.foundation.layout.PaddingValues(
                                    horizontal = 12.dp,
                                    vertical = 4.dp,
                                ),
                                shape = androidx.compose.foundation.shape.RoundedCornerShape(10.dp),
                                modifier = Modifier.heightIn(min = 40.dp),
                            ) {
                                Text(stringResource(R.string.fallback_minimize), style = MaterialTheme.typography.labelMedium)
                            }
                            Button(
                                onClick = onCancel,
                                colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                                contentPadding = androidx.compose.foundation.layout.PaddingValues(
                                    horizontal = 12.dp,
                                    vertical = 4.dp,
                                ),
                                shape = androidx.compose.foundation.shape.RoundedCornerShape(10.dp),
                                modifier = Modifier.heightIn(min = 40.dp),
                            ) {
                                Text(stringResource(R.string.fallback_cancel), style = MaterialTheme.typography.labelMedium)
                            }
                        }
                    }

                    val statusMessage = when (
                        resolveFallbackOverlayPromptMode(
                            engineState = engineState,
                            candidateCount = candidateCount,
                            hasVerificationChallenge = verificationChallenge != null,
                        )
                    ) {
                        FallbackOverlayPromptMode.VERIFICATION_REQUIRED ->
                            stringResource(R.string.fallback_verification_required_prompt)
                        FallbackOverlayPromptMode.CAPTURING_MEDIA ->
                            stringResource(R.string.fallback_capturing_streams, candidateCount)
                        FallbackOverlayPromptMode.PRESS_PLAY ->
                            stringResource(R.string.fallback_press_play_prompt)
                    }
                    Text(
                        text = statusMessage,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = androidx.compose.ui.text.style.TextOverflow.Clip,
                    )
                    candidatePrompt?.let { prompt ->
                        Surface(
                            color = MaterialTheme.colorScheme.errorContainer,
                            shape = androidx.compose.foundation.shape.RoundedCornerShape(10.dp),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(
                                modifier = Modifier.padding(10.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Text(
                                    text = if (prompt.isPrivateOrLocal) {
                                        stringResource(R.string.fallback_private_host_prompt, prompt.host)
                                    } else {
                                        stringResource(R.string.fallback_cross_origin_cred_prompt, prompt.origin)
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onErrorContainer,
                                )
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    OutlinedButton(
                                        onClick = {
                                            fallbackState.engine.respondToCandidateConfirmation(
                                                allowCandidate = !prompt.isPrivateOrLocal,
                                                allowCredentialsCrossOrigin = false,
                                            )
                                        },
                                    ) {
                                        Text(stringResource(R.string.fallback_block_destination))
                                    }
                                    Button(
                                        onClick = {
                                            fallbackState.engine.respondToCandidateConfirmation(
                                                allowCandidate = true,
                                                allowCredentialsCrossOrigin = prompt.hasCredentials && !prompt.isPrivateOrLocal,
                                            )
                                        },
                                    ) {
                                        Text(stringResource(R.string.fallback_allow_once))
                                    }
                                }
                            }
                        }
                    }
                }
            }

            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
            ) {
                if (session != null) {
                    androidx.compose.ui.viewinterop.AndroidView(
                        factory = { ctx ->
                            org.mozilla.geckoview.GeckoView(ctx).apply {
                                setSession(session!!)
                            }
                        },
                        update = { view ->
                            val s = session
                            if (s != null) {
                                view.setSession(s)
                            }
                        },
                        modifier = Modifier.fillMaxSize()
                    )
                } else {
                    Box(
                        modifier = Modifier.fillMaxSize(),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            stringResource(R.string.fallback_initializing),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }
    }
}

