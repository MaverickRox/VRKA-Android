package com.mvrk.vrka

import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.mvrk.vrka.runtime.YtDlpRuntimeManager
import com.mvrk.vrka.settings.SettingsCategoryId
import com.mvrk.vrka.settings.SettingsRegistry
import com.mvrk.vrka.settings.SettingsSearchResult
import com.mvrk.vrka.settings.SettingsTokens
import com.mvrk.vrka.settings.SettingsViewModel
import com.mvrk.vrka.storage.CleanupTaskSummary
import com.mvrk.vrka.update.AppUpdateCheckState
import com.mvrk.vrka.update.AppUpdateManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay

@Composable
internal fun SettingsScreen(
    settings: AppSettings,
    @Suppress("UNUSED_PARAMETER") runtime: RuntimeStatus,
    repository: SettingsRepository,
    @Suppress("UNUSED_PARAMETER") onUpdateRuntime: (UpdatePreference) -> Unit,
    runtimeManager: YtDlpRuntimeManager,
    diagnostics: List<DiagnosticEntry> = emptyList(),
    onClearDiagnostics: () -> Unit = {},
    deadLetterCleanupTasks: List<CleanupTaskSummary> = emptyList(),
    onRetryAllCleanup: suspend () -> Boolean = { true },
    onShowMessage: (String) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val settingsVm: SettingsViewModel = viewModel()
    val currentCategory by settingsVm.currentCategory.collectAsStateWithLifecycle()
    val searchQuery by settingsVm.searchQuery.collectAsStateWithLifecycle()
    val highlightedSettingId by settingsVm.highlightedSettingId.collectAsStateWithLifecycle()

    val updateManager = remember { ComponentUpdateManager.getInstance(context) }
    val componentMap by updateManager.components.collectAsStateWithLifecycle()
    val batchState by updateManager.batchState.collectAsStateWithLifecycle()
    val batchUpdateResult by updateManager.batchUpdateResult.collectAsStateWithLifecycle()
    val geckoManager = remember { GeckoRuntimeManager.getInstance(context) }
    val geckoReady by geckoManager.isReady.collectAsStateWithLifecycle()
    val uBlockActive by geckoManager.uBlockActive.collectAsStateWithLifecycle()
    val mediaDetectorActive by geckoManager.mediaDetectorActive.collectAsStateWithLifecycle()
    val uBlockInstalledVersion = componentMap[ComponentUpdateManager.ID_UBLOCK]?.installedVersion
    val mediaDetectorBundled = remember(geckoManager) { geckoManager.hasBundledMediaDetector() }
    val appUpdateManager = remember { AppUpdateManager.getInstance(context, repository) }
    val appUpdateState by appUpdateManager.checkState.collectAsStateWithLifecycle()
    val appDownloadState by appUpdateManager.downloadState.collectAsStateWithLifecycle()
    val componentLastAutoCheck by updateManager.lastAutoCheckTimestamp.collectAsStateWithLifecycle()
    var manualCheckRequested by remember { mutableStateOf(false) }

    LaunchedEffect(appUpdateState) {
        if (manualCheckRequested) {
            when (val s = appUpdateState) {
                is AppUpdateCheckState.UpToDate -> {
                    Toast.makeText(
                        context,
                        context.resources.getString(R.string.msg_latest_version, BuildConfig.VERSION_NAME),
                        Toast.LENGTH_SHORT,
                    ).show()
                    manualCheckRequested = false
                }
                is AppUpdateCheckState.Error -> {
                    Toast.makeText(context, s.message, Toast.LENGTH_LONG).show()
                    manualCheckRequested = false
                }
                is AppUpdateCheckState.UpdateAvailable -> {
                    manualCheckRequested = false
                }
                else -> Unit
            }
        }
    }

    BackHandler(enabled = currentCategory != null || searchQuery.isNotBlank()) {
        settingsVm.navigateBack()
    }

    val activeCategory = currentCategory
    Box(
        modifier = modifier
            .fillMaxSize()
            .background(SettingsTokens.ScreenBackground)
            .imePadding(),
    ) {
        if (activeCategory == null) {
            val (hubIndex, hubOffset) = remember { settingsVm.readHubScroll() }
            SettingsHubScreen(
                settings = settings,
                componentMap = componentMap,
                appUpdateState = appUpdateState,
                diagnosticsCount = diagnostics.size,
                deadLetterCount = deadLetterCleanupTasks.size,
                searchQuery = searchQuery,
                initialScrollIndex = hubIndex,
                initialScrollOffset = hubOffset,
                onSaveScroll = settingsVm::saveHubScroll,
                onSearchQueryChange = settingsVm::setSearchQuery,
                onClearSearch = settingsVm::clearSearch,
                onOpenCategory = settingsVm::openCategory,
                onSelectSearchResult = { result -> settingsVm.navigateToSetting(result.descriptor.id) },
            )
        } else {
            val (catIndex, catOffset) = remember(activeCategory) {
                settingsVm.readCategoryScroll(activeCategory)
            }
            SettingsCategorySubPage(
                category = activeCategory,
                highlightedSettingId = highlightedSettingId,
                onClearHighlight = settingsVm::clearHighlight,
                onNavigateUp = { settingsVm.navigateUp() },
                initialScrollIndex = catIndex,
                initialScrollOffset = catOffset,
                onSaveScroll = { idx, off -> settingsVm.saveCategoryScroll(activeCategory, idx, off) },
                settings = settings,
                repository = repository,
                scope = scope,
                updateManager = updateManager,
                componentMap = componentMap,
                batchState = batchState,
                batchUpdateResult = batchUpdateResult,
                runtimeManager = runtimeManager,
                geckoReady = geckoReady,
                uBlockActive = uBlockActive,
                uBlockInstalledVersion = uBlockInstalledVersion,
                mediaDetectorActive = mediaDetectorActive,
                mediaDetectorBundled = mediaDetectorBundled,
                diagnostics = diagnostics,
                onClearDiagnostics = onClearDiagnostics,
                deadLetterCleanupTasks = deadLetterCleanupTasks,
                onRetryAllCleanup = onRetryAllCleanup,
                appUpdateManager = appUpdateManager,
                appUpdateState = appUpdateState,
                appDownloadState = appDownloadState,
                componentLastAutoCheckTimestamp = componentLastAutoCheck,
                onOpenCategory = settingsVm::openCategory,
                onManualCheckRequested = { manualCheckRequested = true },
                onShowMessage = onShowMessage,
            )
        }
    }
}

@Composable
private fun SettingsHubScreen(
    settings: AppSettings,
    componentMap: Map<String, ComponentStatus>,
    appUpdateState: AppUpdateCheckState,
    diagnosticsCount: Int,
    deadLetterCount: Int,
    searchQuery: String,
    initialScrollIndex: Int,
    initialScrollOffset: Int,
    onSaveScroll: (Int, Int) -> Unit,
    onSearchQueryChange: (String) -> Unit,
    onClearSearch: () -> Unit,
    onOpenCategory: (SettingsCategoryId) -> Unit,
    onSelectSearchResult: (SettingsSearchResult) -> Unit,
) {
    val context = LocalContext.current
    val configuration = androidx.compose.ui.platform.LocalConfiguration.current
    val searchResults = remember(searchQuery, context, configuration) {
        SettingsRegistry.search(context, searchQuery)
    }
    val allCategories = remember { SettingsCategoryId.entries }
    val hubListState = remember {
        LazyListState(
            firstVisibleItemIndex = initialScrollIndex,
            firstVisibleItemScrollOffset = initialScrollOffset,
        )
    }
    LaunchedEffect(hubListState, searchQuery) {
        if (searchQuery.isBlank()) {
            snapshotFlow {
                hubListState.firstVisibleItemIndex to hubListState.firstVisibleItemScrollOffset
            }.collect { (idx, off) ->
                onSaveScroll(idx, off)
            }
        }
    }

    LazyColumn(
        state = hubListState,
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = SettingsTokens.ScreenHorizontalPadding),
        verticalArrangement = Arrangement.spacedBy(SettingsTokens.GroupGap),
        contentPadding = PaddingValues(top = 14.dp, bottom = SettingsTokens.BottomContentPadding),
    ) {
        item(key = "hub_header") {
            Text(
                text = stringResource(R.string.settings_title),
                style = SettingsTokens.HubTitleStyle,
                modifier = Modifier.fillMaxWidth(),
            )
        }
        item(key = "hub_search_pill") {
            SettingsSearchPill(
                query = searchQuery,
                onQueryChange = onSearchQueryChange,
                onClear = onClearSearch,
            )
        }

        if (searchQuery.isNotBlank()) {
            if (searchResults.isEmpty()) {
                item(key = "search_empty") {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 48.dp, horizontal = 16.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = stringResource(R.string.settings_search_empty, searchQuery.trim()),
                            style = SettingsTokens.RowSummaryStyle.copy(fontSize = 15.sp),
                            textAlign = TextAlign.Center,
                        )
                    }
                }
            } else {
                item(key = "search_results_group") {
                    SettingsGroupCard(hasLeadingIcon = true) {
                        searchResults.forEach { result ->
                            row {
                                SettingsSearchResultRow(
                                    result = result,
                                    onClick = { onSelectSearchResult(result) },
                                )
                            }
                        }
                    }
                }
            }
        } else {
            item(key = "hub_continuous_card") {
                SettingsGroupCard(hasLeadingIcon = true) {
                    allCategories.forEach { category ->
                        row {
                            val attention = hubRowAttention(
                                category = category,
                                settings = settings,
                                componentMap = componentMap,
                                appUpdateState = appUpdateState,
                                diagnosticsCount = diagnosticsCount,
                                deadLetterCount = deadLetterCount,
                            )
                            SettingsHubRow(
                                title = stringResource(category.titleRes),
                                iconRes = category.iconRes,
                                trailingText = attention.trailingText,
                                showAttentionDot = attention.showDot,
                                onClick = { onOpenCategory(category) },
                            )
                        }
                    }
                }
            }
        }

        item(key = "hub_nav_inset") {
            Spacer(Modifier.navigationBarsPadding())
        }
    }
}

@Composable
private fun SettingsSearchPill(
    query: String,
    onQueryChange: (String) -> Unit,
    onClear: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(SettingsTokens.SearchPillCornerRadius),
        color = SettingsTokens.GroupCardSurface,
        border = BorderStroke(1.dp, SettingsTokens.DividerColor),
        tonalElevation = 0.dp,
        shadowElevation = 0.dp,
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = SettingsTokens.SearchPillHeight),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = SettingsTokens.SearchPillHeight)
                .padding(horizontal = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                painter = painterResource(R.drawable.ic_search),
                contentDescription = stringResource(R.string.settings_search_hint),
                tint = SettingsTokens.Purple,
                modifier = Modifier.size(19.dp),
            )
            Spacer(Modifier.width(12.dp))
            Box(
                modifier = Modifier.weight(1f),
                contentAlignment = Alignment.CenterStart,
            ) {
                if (query.isEmpty()) {
                    Text(
                        text = stringResource(R.string.settings_search_hint),
                        style = SettingsTokens.RowTitleStyle.copy(
                            fontSize = 15.sp,
                            color = SettingsTokens.ChevronColor,
                        ),
                    )
                }
                BasicTextField(
                    value = query,
                    onValueChange = onQueryChange,
                    singleLine = true,
                    textStyle = SettingsTokens.RowTitleStyle.copy(fontSize = 15.sp),
                    cursorBrush = SolidColor(SettingsTokens.Purple),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            if (query.isNotEmpty()) {
                IconButton(
                    onClick = onClear,
                    modifier = Modifier.size(48.dp),
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_close),
                        contentDescription = stringResource(R.string.btn_clear),
                        tint = SettingsTokens.SummaryColor,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun SettingsSearchResultRow(
    result: SettingsSearchResult,
    onClick: () -> Unit,
) {
    SettingsHighlightableRowBox(onClick = onClick) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                painter = painterResource(result.descriptor.category.iconRes),
                contentDescription = null,
                tint = SettingsTokens.Purple,
                modifier = Modifier.size(SettingsTokens.IconSize),
            )
            Spacer(Modifier.width(SettingsTokens.IconTextGap))
            Column(
                modifier = Modifier
                    .weight(1f)
                    .padding(end = 8.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = result.title,
                    style = SettingsTokens.RowTitleStyle,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = result.breadcrumb,
                    style = SettingsTokens.RowSummaryStyle,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Icon(
                painter = painterResource(R.drawable.ic_chevron_right),
                contentDescription = null,
                tint = SettingsTokens.ChevronColor,
                modifier = Modifier.size(SettingsTokens.ChevronSize),
            )
        }
    }
}

private data class HubRowAttention(
    val showDot: Boolean = false,
    val trailingText: String? = null,
)

@Composable
private fun hubRowAttention(
    category: SettingsCategoryId,
    settings: AppSettings,
    componentMap: Map<String, ComponentStatus>,
    appUpdateState: AppUpdateCheckState,
    diagnosticsCount: Int,
    deadLetterCount: Int,
): HubRowAttention = when (category) {
    SettingsCategoryId.NOTIFICATIONS_LIVE_ALERTS -> {
        val context = LocalContext.current
        val lifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
        var resumeTick by androidx.compose.runtime.remember { mutableStateOf(0) }
        androidx.compose.runtime.DisposableEffect(lifecycleOwner) {
            val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
                if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
                    resumeTick++
                }
            }
            lifecycleOwner.lifecycle.addObserver(observer)
            onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
        }
        val readiness = remember(
            context,
            resumeTick,
            settings.notificationPermissionAsked,
            settings.downloadAlertStyle,
        ) {
            AndroidNotificationReadinessSource(context).evaluateReadiness(
                permissionAsked = settings.notificationPermissionAsked,
                preference = settings.downloadAlertStyle,
            )
        }
        val needsAttention = when (readiness.state) {
            AlertReadinessState.N0,
            AlertReadinessState.N1,
            AlertReadinessState.C1 -> true
            AlertReadinessState.L1 -> settings.downloadAlertStyle == DownloadAlertStyle.LIVE
            AlertReadinessState.OK -> false
        }
        if (needsAttention) {
            HubRowAttention(showDot = true, trailingText = stringResource(R.string.settings_status_off))
        } else {
            HubRowAttention()
        }
    }
    SettingsCategoryId.STORAGE_FILES -> if (deadLetterCount > 0) {
        HubRowAttention(showDot = true, trailingText = deadLetterCount.toString())
    } else {
        HubRowAttention()
    }
    SettingsCategoryId.COMPONENTS_UPDATES -> {
        val hasFailure = componentMap.values.any {
            it.updateState == ComponentUpdateState.UPDATE_FAILED ||
                it.checkState == ComponentCheckState.CHECK_FAILED
        }
        val hasUpdate = componentMap.values.any { it.checkState == ComponentCheckState.UPDATE_AVAILABLE }
        when {
            hasFailure -> HubRowAttention(showDot = true, trailingText = stringResource(R.string.comp_status_failed))
            hasUpdate -> HubRowAttention(showDot = true, trailingText = stringResource(R.string.runtime_badge_update).lowercase().replaceFirstChar { it.uppercaseChar() })
            else -> HubRowAttention()
        }
    }
    SettingsCategoryId.DIAGNOSTICS -> if (diagnosticsCount > 0) {
        HubRowAttention(trailingText = diagnosticsCount.toString())
    } else {
        HubRowAttention()
    }
    SettingsCategoryId.ABOUT -> if (appUpdateState is AppUpdateCheckState.UpdateAvailable) {
        HubRowAttention(showDot = true)
    } else {
        HubRowAttention()
    }
    else -> HubRowAttention()
}

private data class SubPageGroupSlot(
    val key: String,
    val settingIds: Set<String>,
    val content: @Composable () -> Unit,
)

@Composable
private fun SettingsCategorySubPage(
    category: SettingsCategoryId,
    highlightedSettingId: String?,
    onClearHighlight: () -> Unit,
    onNavigateUp: () -> Unit,
    initialScrollIndex: Int = 0,
    initialScrollOffset: Int = 0,
    onSaveScroll: (Int, Int) -> Unit = { _, _ -> },
    settings: AppSettings,
    repository: SettingsRepository,
    scope: CoroutineScope,
    updateManager: ComponentUpdateManager,
    componentMap: Map<String, ComponentStatus>,
    batchState: BatchOperationState,
    batchUpdateResult: ComponentBatchResult? = null,
    runtimeManager: YtDlpRuntimeManager,
    geckoReady: Boolean,
    uBlockActive: Boolean,
    uBlockInstalledVersion: String?,
    mediaDetectorActive: Boolean,
    mediaDetectorBundled: Boolean,
    diagnostics: List<DiagnosticEntry>,
    onClearDiagnostics: () -> Unit,
    deadLetterCleanupTasks: List<CleanupTaskSummary>,
    onRetryAllCleanup: suspend () -> Boolean,
    appUpdateManager: AppUpdateManager,
    appUpdateState: AppUpdateCheckState,
    appDownloadState: com.mvrk.vrka.update.AppUpdateDownloadState = com.mvrk.vrka.update.AppUpdateDownloadState.Idle,
    componentLastAutoCheckTimestamp: Long = 0L,
    onOpenCategory: (SettingsCategoryId) -> Unit = {},
    onManualCheckRequested: () -> Unit,
    onShowMessage: (String) -> Unit = {},
) {
    val slots: List<SubPageGroupSlot> = when (category) {
        SettingsCategoryId.APPEARANCE_LANGUAGE -> listOf(
            SubPageGroupSlot(
                key = "appearance_language_group",
                settingIds = setOf(
                    SettingsRegistry.ID_THEME_MODE,
                    SettingsRegistry.ID_AMOLED_BLACK,
                    SettingsRegistry.ID_FONT_PREFERENCE,
                    SettingsRegistry.ID_APP_LANGUAGE,
                ),
            ) {
                SettingsAppearanceSection(
                    settings = settings,
                    repository = repository,
                    scope = scope,
                    highlightedSettingId = highlightedSettingId,
                )
            },
        )
        SettingsCategoryId.NOTIFICATIONS_LIVE_ALERTS -> listOf(
            SubPageGroupSlot(
                key = "notifications_live_alerts_group",
                settingIds = setOf(
                    SettingsRegistry.ID_DOWNLOAD_ALERT_STYLE,
                    SettingsRegistry.ID_LIVE_ALERT_OS_SETTINGS,
                ),
            ) {
                SettingsLiveAlertsSection(
                    settings = settings,
                    repository = repository,
                    scope = scope,
                    highlightedSettingId = highlightedSettingId,
                    onShowMessage = onShowMessage,
                )
            },
        )
        SettingsCategoryId.DOWNLOADS -> listOf(
            SubPageGroupSlot(
                key = "downloads_defaults_group",
                settingIds = setOf(
                    SettingsRegistry.ID_SIZE_CONFIRMATION,
                    SettingsRegistry.ID_DEFAULT_EMBED_THUMBNAIL,
                    SettingsRegistry.ID_H264_COMPATIBILITY,
                ),
            ) {
                SettingsDownloadsSection(
                    settings = settings,
                    repository = repository,
                    scope = scope,
                    highlightedSettingId = highlightedSettingId,
                )
            },
        )
        SettingsCategoryId.NETWORK_SPEED -> listOf(
            SubPageGroupSlot(
                key = "network_concurrency_group",
                settingIds = setOf(
                    SettingsRegistry.ID_CONCURRENT_DOWNLOADS,
                    SettingsRegistry.ID_MAX_CONCURRENT_DOWNLOADS,
                ),
            ) {
                SettingsNetworkQueueGroup(
                    settings = settings,
                    repository = repository,
                    scope = scope,
                    highlightedSettingId = highlightedSettingId,
                )
            },
            SubPageGroupSlot(
                key = "network_multiconn_group",
                settingIds = setOf(
                    SettingsRegistry.ID_MULTI_CONNECTION_ENABLED,
                    SettingsRegistry.ID_MULTI_CONNECTION_COUNT,
                ),
            ) {
                SettingsMultiConnectionGroup(
                    settings = settings,
                    repository = repository,
                    scope = scope,
                    highlightedSettingId = highlightedSettingId,
                )
            },
        )
        SettingsCategoryId.STORAGE_FILES -> listOfNotNull(
            SubPageGroupSlot(
                key = "storage_location_group",
                settingIds = setOf(
                    SettingsRegistry.ID_DOWNLOAD_LOCATION,
                    SettingsRegistry.ID_SAVE_LOCATION_MODE,
                ),
            ) {
                SettingsSaveLocationGroup(
                    settings = settings,
                    repository = repository,
                    scope = scope,
                    highlightedSettingId = highlightedSettingId,
                )
            },
            if (deadLetterCleanupTasks.isNotEmpty()) {
                SubPageGroupSlot(
                    key = "storage_recovery_group",
                    settingIds = setOf(SettingsRegistry.ID_STORAGE_CLEANUP_RECOVERY),
                ) {
                    SettingsStorageRecoveryGroup(
                        deadLetterCleanupTasks = deadLetterCleanupTasks,
                        onRetryAllCleanup = onRetryAllCleanup,
                        highlighted = highlightedSettingId == SettingsRegistry.ID_STORAGE_CLEANUP_RECOVERY,
                    )
                }
            } else {
                null
            },
        )
        SettingsCategoryId.BROWSER_FALLBACK -> listOf(
            SubPageGroupSlot(
                key = "browser_fallback_group",
                settingIds = setOf(
                    SettingsRegistry.ID_BROWSER_ENGINE,
                    SettingsRegistry.ID_AD_BLOCKING,
                    SettingsRegistry.ID_MEDIA_DETECTION,
                    SettingsRegistry.ID_BROWSER_SESSION,
                ),
            ) {
                SettingsBrowserFallbackSection(
                    geckoReady = geckoReady,
                    uBlockActive = uBlockActive,
                    uBlockInstalledVersion = uBlockInstalledVersion,
                    uBlockComponent = componentMap[ComponentUpdateManager.ID_UBLOCK],
                    mediaDetectorActive = mediaDetectorActive,
                    mediaDetectorBundled = mediaDetectorBundled,
                    scope = scope,
                    highlightedSettingId = highlightedSettingId,
                )
            },
        )
        SettingsCategoryId.COMPONENTS_UPDATES -> listOf(
            SubPageGroupSlot(
                key = "components_updates_group",
                settingIds = setOf(
                    SettingsRegistry.ID_COMPONENTS_UPDATES,
                    SettingsRegistry.ID_YTDLP_CHANNEL,
                    SettingsRegistry.ID_AUTO_CHECK_LAUNCH,
                    SettingsRegistry.ID_UPDATE_WIFI_ONLY,
                ),
            ) {
                SettingsComponentsGroup(
                    settings = settings,
                    repository = repository,
                    updateManager = updateManager,
                    componentMap = componentMap,
                    batchState = batchState,
                    batchUpdateResult = batchUpdateResult,
                    scope = scope,
                    highlightedSettingId = highlightedSettingId,
                )
            },
        )
        SettingsCategoryId.ADVANCED -> listOf(
            SubPageGroupSlot(
                key = "advanced_commands_group",
                settingIds = setOf(
                    SettingsRegistry.ID_CUSTOM_COMMAND_MODE,
                    SettingsRegistry.ID_CUSTOM_COMMAND_TEMPLATES,
                ),
            ) {
                SettingsCustomCommandsGroup(
                    settings = settings,
                    repository = repository,
                    scope = scope,
                    highlightedSettingId = highlightedSettingId,
                )
            },
            SubPageGroupSlot(
                key = "advanced_runtime_group",
                settingIds = setOf(
                    SettingsRegistry.ID_RUNTIME_ACTIVE,
                    SettingsRegistry.ID_CUSTOM_RUNTIMES,
                ),
            ) {
                SettingsRuntimeSection(
                    settings = settings,
                    repository = repository,
                    runtimeManager = runtimeManager,
                    updateManager = updateManager,
                    componentMap = componentMap,
                    lastAutoCheckTimestamp = componentLastAutoCheckTimestamp,
                    scope = scope,
                    highlightedSettingId = highlightedSettingId,
                )
            },
        )
        SettingsCategoryId.DIAGNOSTICS -> listOf(
            SubPageGroupSlot(
                key = "diagnostics_group",
                settingIds = setOf(SettingsRegistry.ID_DIAGNOSTIC_LOGS),
            ) {
                SettingsDiagnosticsSection(
                    diagnostics = diagnostics,
                    onClearDiagnostics = onClearDiagnostics,
                    highlighted = highlightedSettingId == SettingsRegistry.ID_DIAGNOSTIC_LOGS,
                )
            },
        )
        SettingsCategoryId.ABOUT -> listOf(
            SubPageGroupSlot(
                key = "about_header",
                settingIds = emptySet(),
            ) {
                SettingsAboutHeader()
            },
            SubPageGroupSlot(
                key = "about_links_group",
                settingIds = setOf(SettingsRegistry.ID_ABOUT_VRKA),
            ) {
                SettingsAboutLinksGroup(
                    settings = settings,
                    repository = repository,
                    scope = scope,
                    componentMap = componentMap,
                    componentLastAutoCheckTimestamp = componentLastAutoCheckTimestamp,
                    runtimeManager = runtimeManager,
                    appUpdateManager = appUpdateManager,
                    appUpdateState = appUpdateState,
                    appDownloadState = appDownloadState,
                    componentUpdateManager = updateManager,
                    batchState = batchState,
                    onViewComponentUpdates = { onOpenCategory(SettingsCategoryId.COMPONENTS_UPDATES) },
                    onManualCheckRequested = onManualCheckRequested,
                    highlightedSettingId = highlightedSettingId,
                )
            },
        )
    }

    val listState = remember(category) {
        LazyListState(
            firstVisibleItemIndex = initialScrollIndex,
            firstVisibleItemScrollOffset = initialScrollOffset,
        )
    }
    LaunchedEffect(category, listState) {
        snapshotFlow {
            listState.firstVisibleItemIndex to listState.firstVisibleItemScrollOffset
        }.collect { (idx, off) ->
            onSaveScroll(idx, off)
        }
    }
    LaunchedEffect(category, highlightedSettingId) {
        val target = highlightedSettingId ?: return@LaunchedEffect
        val targetIndex = slots.indexOfFirst { target in it.settingIds }
        if (targetIndex >= 0) {
            listState.animateScrollToItem(targetIndex + 1)
            delay(SettingsTokens.HIGHLIGHT_DURATION_MS)
            onClearHighlight()
        }
    }

    LazyColumn(
        state = listState,
        verticalArrangement = Arrangement.spacedBy(SettingsTokens.GroupGap),
        contentPadding = PaddingValues(top = 6.dp, bottom = SettingsTokens.BottomContentPadding),
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = SettingsTokens.ScreenHorizontalPadding),
    ) {
        item(key = "subpage_header") {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 4.dp),
            ) {
                IconButton(
                    onClick = onNavigateUp,
                    modifier = Modifier.size(SettingsTokens.BackTouchTarget),
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_chevron_left),
                        contentDescription = stringResource(R.string.settings_back),
                        tint = SettingsTokens.Purple,
                        modifier = Modifier.size(SettingsTokens.IconSize),
                    )
                }
                Text(
                    text = stringResource(category.titleRes),
                    style = SettingsTokens.SubPageTitleStyle,
                    modifier = Modifier
                        .weight(1f)
                        .padding(start = 4.dp),
                )
            }
        }
        itemsIndexed(slots, key = { _, slot -> slot.key }) { index, slot ->
            Column(modifier = Modifier.fillMaxWidth()) {
                if (index > 0 && category != SettingsCategoryId.ABOUT) {
                    Spacer(Modifier.height(SettingsTokens.SectionGapBeforeLabel - SettingsTokens.GroupGap))
                }
                slot.content()
            }
        }
        item(key = "subpage_nav_inset") {
            Spacer(Modifier.navigationBarsPadding())
        }
    }
}
