package com.mvrk.vrka

import android.os.Build
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.mvrk.vrka.runtime.YtDlpRuntimeManager
import com.mvrk.vrka.settings.SettingsCategoryId
import com.mvrk.vrka.settings.SettingsRegistry
import com.mvrk.vrka.settings.SettingsSearchResult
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
    onRetryCleanupTask: (String) -> Unit = {},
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
    val geckoManager = remember { GeckoRuntimeManager.getInstance(context) }
    val geckoReady by geckoManager.isReady.collectAsStateWithLifecycle()
    val uBlockActive by geckoManager.uBlockActive.collectAsStateWithLifecycle()
    val mediaDetectorActive by geckoManager.mediaDetectorActive.collectAsStateWithLifecycle()
    val browserSessionActive by geckoManager.browserSessionActive.collectAsStateWithLifecycle()
    val uBlockInstalledVersion = componentMap[ComponentUpdateManager.ID_UBLOCK]?.installedVersion
    val mediaDetectorBundled = remember(geckoManager) { geckoManager.hasBundledMediaDetector() }
    val appUpdateManager = remember { AppUpdateManager.getInstance(context, repository) }
    val appUpdateState by appUpdateManager.checkState.collectAsStateWithLifecycle()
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
    if (activeCategory == null) {
        SettingsHubContent(
            settings = settings,
            uBlockActive = uBlockActive,
            diagnosticsCount = diagnostics.size,
            searchQuery = searchQuery,
            onSearchQueryChange = settingsVm::setSearchQuery,
            onClearSearch = settingsVm::clearSearch,
            onOpenCategory = settingsVm::openCategory,
            onSelectSearchResult = { result -> settingsVm.navigateToSetting(result.descriptor.id) },
            modifier = modifier,
        )
    } else {
        SettingsCategorySubPage(
            category = activeCategory,
            highlightedSettingId = highlightedSettingId,
            onClearHighlight = settingsVm::clearHighlight,
            onNavigateUp = { settingsVm.navigateUp() },
            settings = settings,
            repository = repository,
            scope = scope,
            updateManager = updateManager,
            componentMap = componentMap,
            batchState = batchState,
            runtimeManager = runtimeManager,
            geckoReady = geckoReady,
            uBlockActive = uBlockActive,
            uBlockInstalledVersion = uBlockInstalledVersion,
            mediaDetectorActive = mediaDetectorActive,
            mediaDetectorBundled = mediaDetectorBundled,
            browserSessionActive = browserSessionActive,
            diagnostics = diagnostics,
            onClearDiagnostics = onClearDiagnostics,
            deadLetterCleanupTasks = deadLetterCleanupTasks,
            onRetryCleanupTask = onRetryCleanupTask,
            appUpdateManager = appUpdateManager,
            appUpdateState = appUpdateState,
            onManualCheckRequested = { manualCheckRequested = true },
            modifier = modifier,
        )
    }
}

@Composable
private fun SettingsHubContent(
    settings: AppSettings,
    uBlockActive: Boolean,
    diagnosticsCount: Int,
    searchQuery: String,
    onSearchQueryChange: (String) -> Unit,
    onClearSearch: () -> Unit,
    onOpenCategory: (SettingsCategoryId) -> Unit,
    onSelectSearchResult: (SettingsSearchResult) -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val searchResults = remember(searchQuery, context) {
        SettingsRegistry.search(context, searchQuery)
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = 20.dp, vertical = 16.dp),
    ) {
        Text(
            text = stringResource(R.string.settings_title),
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.Bold,
            color = VrkaTokens.TextPrimary,
        )

        Spacer(Modifier.height(14.dp))

        OutlinedTextField(
            value = searchQuery,
            onValueChange = onSearchQueryChange,
            singleLine = true,
            placeholder = {
                Text(
                    text = stringResource(R.string.settings_search_hint),
                    style = MaterialTheme.typography.bodyMedium,
                    color = VrkaTokens.TextTertiary,
                )
            },
            leadingIcon = {
                Icon(
                    painter = painterResource(R.drawable.ic_search),
                    contentDescription = stringResource(R.string.settings_search_hint),
                    tint = VrkaTokens.TextSecondary,
                    modifier = Modifier.size(20.dp),
                )
            },
            trailingIcon = {
                if (searchQuery.isNotEmpty()) {
                    IconButton(onClick = onClearSearch) {
                        Icon(
                            painter = painterResource(R.drawable.ic_close),
                            contentDescription = stringResource(R.string.btn_clear),
                            tint = VrkaTokens.TextSecondary,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
            },
            shape = RoundedCornerShape(14.dp),
            colors = OutlinedTextFieldDefaults.colors(
                focusedContainerColor = VrkaTokens.SurfaceCard,
                unfocusedContainerColor = VrkaTokens.SurfaceCard,
                focusedBorderColor = VrkaTokens.Accent,
                unfocusedBorderColor = VrkaTokens.BorderSubtle,
                focusedTextColor = VrkaTokens.TextPrimary,
                unfocusedTextColor = VrkaTokens.TextPrimary,
            ),
            modifier = Modifier.fillMaxWidth(),
        )

        Spacer(Modifier.height(14.dp))

        if (searchQuery.isNotBlank()) {
            if (searchResults.isEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 32.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = stringResource(R.string.settings_search_empty, searchQuery.trim()),
                        style = MaterialTheme.typography.bodyMedium,
                        color = VrkaTokens.TextSecondary,
                    )
                }
            } else {
                LazyColumn(
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.fillMaxSize(),
                ) {
                    items(searchResults, key = { it.descriptor.id }) { result ->
                        SettingsSearchResultCard(
                            result = result,
                            onClick = { onSelectSearchResult(result) },
                        )
                    }
                    item(key = "search_bottom_spacer") {
                        Spacer(Modifier.navigationBarsPadding().height(110.dp))
                    }
                }
            }
        } else {
            LazyColumn(
                verticalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier.fillMaxSize(),
            ) {
                items(SettingsCategoryId.entries, key = { it.storageKey }) { category ->
                    val itemCount = SettingsRegistry.countForCategory(category)
                    SettingsCategoryCard(
                        title = stringResource(category.titleRes),
                        subtitle = categoryLiveSubtitle(
                            category = category,
                            settings = settings,
                            uBlockActive = uBlockActive,
                            diagnosticsCount = diagnosticsCount,
                        ),
                        iconRes = category.iconRes,
                        badgeText = stringResource(R.string.settings_item_count, itemCount),
                        onClick = { onOpenCategory(category) },
                    )
                }
                item(key = "hub_bottom_spacer") {
                    Spacer(Modifier.navigationBarsPadding().height(110.dp))
                }
            }
        }
    }
}

@Composable
private fun SettingsSearchResultCard(
    result: SettingsSearchResult,
    onClick: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = VrkaTokens.SurfaceCard,
        border = BorderStroke(1.dp, VrkaTokens.BorderSubtle),
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                Text(
                    text = result.breadcrumb,
                    style = MaterialTheme.typography.labelSmall.copy(fontFamily = VrkaMonoFamily),
                    color = VrkaTokens.AccentLight,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = result.title,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = VrkaTokens.TextPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = result.summary,
                    style = MaterialTheme.typography.bodySmall,
                    color = VrkaTokens.TextSecondary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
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
private fun categoryLiveSubtitle(
    category: SettingsCategoryId,
    settings: AppSettings,
    uBlockActive: Boolean,
    diagnosticsCount: Int,
): String = when (category) {
    SettingsCategoryId.DOWNLOADS_STORAGE -> {
        val locationMode = if (settings.saveLocationMode == SaveLocationMode.ASK_EVERY_TIME) {
            stringResource(R.string.save_location_ask_every_time)
        } else {
            stringResource(R.string.save_location_use_selected)
        }
        val multiPart = if (settings.multiConnectionEnabled) {
            stringResource(R.string.desc_multi_connection_count, settings.multiConnectionCount)
        } else {
            stringResource(R.string.settings_cat_downloads_desc)
        }
        "$locationMode • $multiPart"
    }
    SettingsCategoryId.LIVE_ALERTS -> when {
        Build.VERSION.SDK_INT < Build.VERSION_CODES.BAKLAVA ->
            stringResource(R.string.desc_live_alerts_unavailable)
        settings.android16LiveAlertsEnabled ->
            stringResource(R.string.desc_live_alerts_enabled_granted)
        else ->
            stringResource(R.string.desc_live_alerts_disabled)
    }
    SettingsCategoryId.MEDIA_COMMANDS -> stringResource(category.descriptionRes)
    SettingsCategoryId.APPEARANCE -> {
        val context = LocalContext.current
        val themeLabel = when (settings.themeMode) {
            ThemeMode.LIGHT -> stringResource(R.string.theme_light)
            ThemeMode.DARK -> stringResource(R.string.theme_dark)
        }
        val fontLabel = when (settings.fontPreference) {
            FontPreference.VRKA_FONT -> stringResource(R.string.font_vrka)
            FontPreference.SYSTEM_FONT -> stringResource(R.string.font_system)
        }
        val activeLang = remember(context) { LocaleHelper.getActiveLanguage(context) }
        val langLabel = if (activeLang.code.isEmpty()) {
            stringResource(R.string.pref_system_default)
        } else {
            activeLang.nativeName
        }
        "$themeLabel • $fontLabel • $langLabel"
    }
    SettingsCategoryId.ENGINE_BROWSER -> {
        val channelLabel = when (settings.updatePreference) {
            UpdatePreference.STABLE -> stringResource(R.string.channel_stable)
            UpdatePreference.NIGHTLY -> stringResource(R.string.channel_nightly)
        }
        val blockerStatus = if (uBlockActive) {
            stringResource(R.string.status_active)
        } else {
            stringResource(R.string.status_idle)
        }
        "$channelLabel • uBlock Origin: $blockerStatus"
    }
    SettingsCategoryId.DIAGNOSTICS_ABOUT -> {
        val diagSummary = when (diagnosticsCount) {
            0 -> stringResource(R.string.settings_cat_diagnostics_about_desc)
            1 -> stringResource(R.string.diagnostics_failure_single)
            else -> stringResource(R.string.diagnostics_failure_plural, diagnosticsCount)
        }
        "VRKA v${BuildConfig.VERSION_NAME} • $diagSummary"
    }
}

private data class CategorySectionSlot(
    val key: String,
    val settingIds: Set<String> = emptySet(),
    val content: @Composable () -> Unit,
)

@Composable
private fun SettingsCategorySubPage(
    category: SettingsCategoryId,
    highlightedSettingId: String?,
    onClearHighlight: () -> Unit,
    onNavigateUp: () -> Unit,
    settings: AppSettings,
    repository: SettingsRepository,
    scope: CoroutineScope,
    updateManager: ComponentUpdateManager,
    componentMap: Map<String, ComponentStatus>,
    batchState: BatchOperationState,
    runtimeManager: YtDlpRuntimeManager,
    geckoReady: Boolean,
    uBlockActive: Boolean,
    uBlockInstalledVersion: String?,
    mediaDetectorActive: Boolean,
    mediaDetectorBundled: Boolean,
    browserSessionActive: Boolean,
    diagnostics: List<DiagnosticEntry>,
    onClearDiagnostics: () -> Unit,
    deadLetterCleanupTasks: List<CleanupTaskSummary>,
    onRetryCleanupTask: (String) -> Unit,
    appUpdateManager: AppUpdateManager,
    appUpdateState: AppUpdateCheckState,
    onManualCheckRequested: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val slots = when (category) {
        SettingsCategoryId.DOWNLOADS_STORAGE -> listOf(
            CategorySectionSlot("heading_loc") {
                SettingsHeading(stringResource(R.string.settings_heading_download_location))
            },
            CategorySectionSlot("card_loc", setOf(SettingsRegistry.ID_DOWNLOAD_LOCATION)) {
                SettingsDownloadLocationCard(
                    settings = settings,
                    repository = repository,
                    scope = scope,
                    highlighted = highlightedSettingId == SettingsRegistry.ID_DOWNLOAD_LOCATION,
                )
            },
            CategorySectionSlot("card_save_mode", setOf(SettingsRegistry.ID_SAVE_LOCATION_MODE)) {
                SettingsSaveLocationModeCard(
                    settings = settings,
                    repository = repository,
                    scope = scope,
                    highlighted = highlightedSettingId == SettingsRegistry.ID_SAVE_LOCATION_MODE,
                )
            },
            CategorySectionSlot("heading_behavior") {
                SettingsHeading(stringResource(R.string.settings_heading_download_behavior))
            },
            CategorySectionSlot("card_size_conf", setOf(SettingsRegistry.ID_SIZE_CONFIRMATION)) {
                SettingsSizeConfirmationCard(
                    settings = settings,
                    repository = repository,
                    scope = scope,
                    highlighted = highlightedSettingId == SettingsRegistry.ID_SIZE_CONFIRMATION,
                )
            },
            CategorySectionSlot("card_thumb", setOf(SettingsRegistry.ID_DEFAULT_EMBED_THUMBNAIL)) {
                SettingsDefaultThumbnailCard(
                    settings = settings,
                    repository = repository,
                    scope = scope,
                    highlighted = highlightedSettingId == SettingsRegistry.ID_DEFAULT_EMBED_THUMBNAIL,
                )
            },
            CategorySectionSlot("heading_conc") {
                SettingsHeading(stringResource(R.string.settings_heading_concurrency))
            },
            CategorySectionSlot(
                "card_conc",
                setOf(SettingsRegistry.ID_CONCURRENT_DOWNLOADS, SettingsRegistry.ID_MAX_CONCURRENT_DOWNLOADS),
            ) {
                SettingsConcurrencyCard(
                    settings = settings,
                    repository = repository,
                    scope = scope,
                    highlighted = highlightedSettingId == SettingsRegistry.ID_CONCURRENT_DOWNLOADS ||
                        highlightedSettingId == SettingsRegistry.ID_MAX_CONCURRENT_DOWNLOADS,
                )
            },
            CategorySectionSlot(
                "card_multiconn",
                setOf(SettingsRegistry.ID_MULTI_CONNECTION_ENABLED, SettingsRegistry.ID_MULTI_CONNECTION_COUNT),
            ) {
                SettingsMultiConnectionCard(
                    settings = settings,
                    repository = repository,
                    scope = scope,
                    highlighted = highlightedSettingId == SettingsRegistry.ID_MULTI_CONNECTION_ENABLED ||
                        highlightedSettingId == SettingsRegistry.ID_MULTI_CONNECTION_COUNT,
                )
            },
        )
        SettingsCategoryId.LIVE_ALERTS -> listOf(
            CategorySectionSlot("heading_live") {
                SettingsHeading(stringResource(R.string.settings_heading_live_alerts))
            },
            CategorySectionSlot(
                "card_live",
                setOf(SettingsRegistry.ID_ANDROID16_LIVE_ALERTS, SettingsRegistry.ID_LIVE_ALERT_OS_SETTINGS),
            ) {
                SettingsLiveAlertsCard(
                    settings = settings,
                    repository = repository,
                    scope = scope,
                    highlighted = highlightedSettingId == SettingsRegistry.ID_ANDROID16_LIVE_ALERTS ||
                        highlightedSettingId == SettingsRegistry.ID_LIVE_ALERT_OS_SETTINGS,
                )
            },
        )
        SettingsCategoryId.MEDIA_COMMANDS -> listOf(
            CategorySectionSlot("heading_compat") {
                SettingsHeading(stringResource(R.string.settings_heading_compatibility))
            },
            CategorySectionSlot("card_h264", setOf(SettingsRegistry.ID_H264_COMPATIBILITY)) {
                SettingsH264Card(
                    settings = settings,
                    repository = repository,
                    scope = scope,
                    highlighted = highlightedSettingId == SettingsRegistry.ID_H264_COMPATIBILITY,
                )
            },
            CategorySectionSlot(
                "card_custom_cmds",
                setOf(SettingsRegistry.ID_CUSTOM_COMMAND_MODE, SettingsRegistry.ID_CUSTOM_COMMAND_TEMPLATES),
            ) {
                SettingsCustomCommandsCard(
                    settings = settings,
                    repository = repository,
                    scope = scope,
                    highlighted = highlightedSettingId == SettingsRegistry.ID_CUSTOM_COMMAND_MODE ||
                        highlightedSettingId == SettingsRegistry.ID_CUSTOM_COMMAND_TEMPLATES,
                )
            },
        )
        SettingsCategoryId.APPEARANCE -> listOf(
            CategorySectionSlot("heading_appearance") {
                SettingsHeading(stringResource(R.string.settings_heading_appearance))
            },
            CategorySectionSlot("card_theme", setOf(SettingsRegistry.ID_THEME_MODE)) {
                SettingsThemeModeCard(
                    settings = settings,
                    repository = repository,
                    scope = scope,
                    highlighted = highlightedSettingId == SettingsRegistry.ID_THEME_MODE,
                )
            },
            CategorySectionSlot("card_amoled", setOf(SettingsRegistry.ID_AMOLED_BLACK)) {
                SettingsAmoledCard(
                    settings = settings,
                    repository = repository,
                    scope = scope,
                    highlighted = highlightedSettingId == SettingsRegistry.ID_AMOLED_BLACK,
                )
            },
            CategorySectionSlot(
                "card_font_lang",
                setOf(SettingsRegistry.ID_FONT_PREFERENCE, SettingsRegistry.ID_APP_LANGUAGE),
            ) {
                SettingsFontAndLanguageCards(
                    settings = settings,
                    repository = repository,
                    scope = scope,
                    highlightFont = highlightedSettingId == SettingsRegistry.ID_FONT_PREFERENCE,
                    highlightLanguage = highlightedSettingId == SettingsRegistry.ID_APP_LANGUAGE,
                )
            },
        )
        SettingsCategoryId.ENGINE_BROWSER -> listOf(
            CategorySectionSlot("heading_components") {
                SettingsHeading(stringResource(R.string.settings_heading_components))
            },
            CategorySectionSlot(
                "card_components",
                setOf(
                    SettingsRegistry.ID_COMPONENTS_UPDATES,
                    SettingsRegistry.ID_YTDLP_CHANNEL,
                    SettingsRegistry.ID_AUTO_CHECK_LAUNCH,
                ),
            ) {
                SettingsComponentsCard(
                    settings = settings,
                    repository = repository,
                    updateManager = updateManager,
                    componentMap = componentMap,
                    batchState = batchState,
                    scope = scope,
                    highlightedComponents = highlightedSettingId == SettingsRegistry.ID_COMPONENTS_UPDATES ||
                        highlightedSettingId == SettingsRegistry.ID_AUTO_CHECK_LAUNCH,
                    highlightedChannel = highlightedSettingId == SettingsRegistry.ID_YTDLP_CHANNEL,
                )
            },
            CategorySectionSlot("heading_runtime") {
                SettingsHeading(stringResource(R.string.settings_heading_runtime))
            },
            CategorySectionSlot(
                "card_runtime",
                setOf(SettingsRegistry.ID_RUNTIME_ACTIVE, SettingsRegistry.ID_CUSTOM_RUNTIMES),
            ) {
                SettingsRuntimeCard(
                    settings = settings,
                    repository = repository,
                    runtimeManager = runtimeManager,
                    scope = scope,
                    highlightedRuntime = highlightedSettingId == SettingsRegistry.ID_RUNTIME_ACTIVE,
                    highlightedCustomRuntimes = highlightedSettingId == SettingsRegistry.ID_CUSTOM_RUNTIMES,
                )
            },
            CategorySectionSlot("heading_browser") {
                SettingsHeading(stringResource(R.string.settings_heading_browser))
            },
            CategorySectionSlot(
                "card_browser",
                setOf(
                    SettingsRegistry.ID_BROWSER_ENGINE,
                    SettingsRegistry.ID_AD_BLOCKING,
                    SettingsRegistry.ID_MEDIA_DETECTION,
                    SettingsRegistry.ID_BROWSER_SESSION,
                ),
            ) {
                SettingsBrowserCard(
                    geckoReady = geckoReady,
                    uBlockActive = uBlockActive,
                    uBlockInstalledVersion = uBlockInstalledVersion,
                    mediaDetectorActive = mediaDetectorActive,
                    mediaDetectorBundled = mediaDetectorBundled,
                    browserSessionActive = browserSessionActive,
                    scope = scope,
                    highlighted = highlightedSettingId == SettingsRegistry.ID_BROWSER_ENGINE ||
                        highlightedSettingId == SettingsRegistry.ID_AD_BLOCKING ||
                        highlightedSettingId == SettingsRegistry.ID_MEDIA_DETECTION ||
                        highlightedSettingId == SettingsRegistry.ID_BROWSER_SESSION,
                )
            },
        )
        SettingsCategoryId.DIAGNOSTICS_ABOUT -> listOf(
            CategorySectionSlot("heading_diag") {
                SettingsHeading(stringResource(R.string.settings_heading_diagnostics))
            },
            CategorySectionSlot(
                "card_diag",
                setOf(SettingsRegistry.ID_STORAGE_CLEANUP_RECOVERY, SettingsRegistry.ID_DIAGNOSTIC_LOGS),
            ) {
                SettingsDiagnosticsCard(
                    diagnostics = diagnostics,
                    onClearDiagnostics = onClearDiagnostics,
                    deadLetterCleanupTasks = deadLetterCleanupTasks,
                    onRetryCleanupTask = onRetryCleanupTask,
                    highlighted = highlightedSettingId == SettingsRegistry.ID_STORAGE_CLEANUP_RECOVERY ||
                        highlightedSettingId == SettingsRegistry.ID_DIAGNOSTIC_LOGS,
                )
            },
            CategorySectionSlot("heading_about") {
                SettingsHeading(stringResource(R.string.settings_heading_about))
            },
            CategorySectionSlot(
                "card_about",
                setOf(SettingsRegistry.ID_ABOUT_VRKA, SettingsRegistry.ID_APP_UPDATES),
            ) {
                SettingsAboutCard(
                    appUpdateManager = appUpdateManager,
                    appUpdateState = appUpdateState,
                    onManualCheckRequested = onManualCheckRequested,
                    highlightedAbout = highlightedSettingId == SettingsRegistry.ID_ABOUT_VRKA,
                    highlightedUpdates = highlightedSettingId == SettingsRegistry.ID_APP_UPDATES,
                )
            },
        )
    }

    val listState = rememberLazyListState()
    LaunchedEffect(category, highlightedSettingId) {
        val target = highlightedSettingId ?: return@LaunchedEffect
        val targetIndex = slots.indexOfFirst { target in it.settingIds }
        if (targetIndex >= 0) {
            listState.animateScrollToItem(targetIndex)
            delay(1800L)
            onClearHighlight()
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = 20.dp, vertical = 12.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            IconButton(onClick = onNavigateUp) {
                Icon(
                    painter = painterResource(R.drawable.ic_arrow_back),
                    contentDescription = stringResource(R.string.settings_back),
                    tint = VrkaTokens.TextPrimary,
                )
            }
            Text(
                text = stringResource(category.titleRes),
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
                color = VrkaTokens.TextPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
        }

        LazyColumn(
            state = listState,
            verticalArrangement = Arrangement.spacedBy(10.dp),
            modifier = Modifier.fillMaxSize(),
        ) {
            items(slots, key = { it.key }) { slot ->
                slot.content()
            }
            item(key = "subpage_bottom_spacer") {
                Spacer(Modifier.navigationBarsPadding().height(110.dp))
            }
        }
    }
}
