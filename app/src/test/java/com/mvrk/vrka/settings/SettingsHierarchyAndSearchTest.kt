package com.mvrk.vrka.settings

import android.content.Context
import android.content.res.Configuration
import androidx.lifecycle.SavedStateHandle
import androidx.test.core.app.ApplicationProvider
import com.mvrk.vrka.AppSettings
import com.mvrk.vrka.R
import com.mvrk.vrka.SettingsRepository
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class SettingsHierarchyAndSearchTest {

    private val context: Context
        get() = ApplicationProvider.getApplicationContext()

    private fun localizedContext(languageTag: String): Context {
        val locale = Locale.forLanguageTag(languageTag)
        val config = Configuration(context.resources.configuration).apply {
            setLocale(locale)
        }
        return context.createConfigurationContext(config)
    }

    @Test
    fun registryHasUniqueIdsNonEmptyCategoriesAndCompleteSettingsCoverage() {
        val all = SettingsRegistry.ALL_SETTINGS
        val ids = all.map { it.id }
        assertEquals("Every setting descriptor ID must be unique", ids.size, ids.distinct().size)
        assertTrue("Registry must expose substantial searchable settings", all.size >= 26)

        SettingsCategoryId.entries.forEach { category ->
            val items = SettingsRegistry.descriptorsForCategory(category)
            assertTrue("Category $category must not be empty", items.isNotEmpty())
            assertEquals(items.size, SettingsRegistry.countForCategory(category))
        }

        val hubGroups = SettingsCategoryId.hubGroups()
        assertEquals("Hub must contain 1 continuous card for all categories", 1, hubGroups.size)
        assertEquals("Hub must contain all 10 categories", 10, SettingsCategoryId.entries.size)
        assertEquals(SettingsCategoryId.entries, hubGroups[0])

        val appearanceIndex = SettingsCategoryId.entries.indexOf(SettingsCategoryId.APPEARANCE_LANGUAGE)
        val componentsIndex = SettingsCategoryId.entries.indexOf(SettingsCategoryId.COMPONENTS_UPDATES)
        assertTrue("APPEARANCE_LANGUAGE must precede COMPONENTS_UPDATES", appearanceIndex in 0..<componentsIndex)

        val expectedRequiredIds = setOf(
            SettingsRegistry.ID_DOWNLOAD_LOCATION,
            SettingsRegistry.ID_SAVE_LOCATION_MODE,
            SettingsRegistry.ID_SIZE_CONFIRMATION,
            SettingsRegistry.ID_DEFAULT_EMBED_THUMBNAIL,
            SettingsRegistry.ID_CONCURRENT_DOWNLOADS,
            SettingsRegistry.ID_MAX_CONCURRENT_DOWNLOADS,
            SettingsRegistry.ID_MULTI_CONNECTION_ENABLED,
            SettingsRegistry.ID_MULTI_CONNECTION_COUNT,
            SettingsRegistry.ID_ANDROID16_LIVE_ALERTS,
            SettingsRegistry.ID_NOTIFICATION_PANEL_STYLE,
            SettingsRegistry.ID_LIVE_ALERT_OS_SETTINGS,
            SettingsRegistry.ID_H264_COMPATIBILITY,
            SettingsRegistry.ID_CUSTOM_COMMAND_MODE,
            SettingsRegistry.ID_CUSTOM_COMMAND_TEMPLATES,
            SettingsRegistry.ID_THEME_MODE,
            SettingsRegistry.ID_AMOLED_BLACK,
            SettingsRegistry.ID_FONT_PREFERENCE,
            SettingsRegistry.ID_APP_LANGUAGE,
            SettingsRegistry.ID_COMPONENTS_UPDATES,
            SettingsRegistry.ID_YTDLP_CHANNEL,
            SettingsRegistry.ID_AUTO_CHECK_LAUNCH,
            SettingsRegistry.ID_UPDATE_WIFI_ONLY,
            SettingsRegistry.ID_RUNTIME_ACTIVE,
            SettingsRegistry.ID_CUSTOM_RUNTIMES,
            SettingsRegistry.ID_BROWSER_ENGINE,
            SettingsRegistry.ID_AD_BLOCKING,
            SettingsRegistry.ID_MEDIA_DETECTION,
            SettingsRegistry.ID_BROWSER_SESSION,
            SettingsRegistry.ID_STORAGE_CLEANUP_RECOVERY,
            SettingsRegistry.ID_DIAGNOSTIC_LOGS,
            SettingsRegistry.ID_ABOUT_VRKA,
            SettingsRegistry.ID_APP_UPDATES,
        )
        assertTrue(
            "All expected settings must be present in SettingsRegistry",
            ids.toSet().containsAll(expectedRequiredIds),
        )
    }

    @Test
    fun everySettingIsReachableBySearchingLocalizedTitleAndKeywords() {
        val enContext = localizedContext("en")
        SettingsRegistry.ALL_SETTINGS.forEach { descriptor ->
            val title = enContext.getString(descriptor.titleRes)
            val results = SettingsRegistry.search(enContext, title)
            val match = results.firstOrNull { it.descriptor.id == descriptor.id }
            assertNotNull("Searching for '$title' must find ${descriptor.id}", match)
            assertTrue(
                "Breadcrumb must include category and setting title",
                match!!.breadcrumb.contains("›") && match.breadcrumb.contains(title),
            )
            assertEquals(descriptor.category, SettingsRegistry.categoryFor(descriptor.id))
        }

        // Blank query returns empty results
        assertTrue(SettingsRegistry.search(enContext, "").isEmpty())
        assertTrue(SettingsRegistry.search(enContext, "   ").isEmpty())

        // Multi-token + keyword searches
        val multiConnHits = SettingsRegistry.search(enContext, "byte range")
        assertTrue(multiConnHits.any { it.descriptor.id == SettingsRegistry.ID_MULTI_CONNECTION_ENABLED })

        val thumbHits = SettingsRegistry.search(enContext, "cover art")
        assertTrue(thumbHits.any { it.descriptor.id == SettingsRegistry.ID_DEFAULT_EMBED_THUMBNAIL })

        val liveHits = SettingsRegistry.search(enContext, "android 16")
        assertTrue(liveHits.any { it.descriptor.id == SettingsRegistry.ID_ANDROID16_LIVE_ALERTS })

        // Localized German & Spanish search parity
        val deContext = localizedContext("de")
        val deLangHits = SettingsRegistry.search(deContext, "App-Sprache")
        assertTrue(deLangHits.any { it.descriptor.id == SettingsRegistry.ID_APP_LANGUAGE })
        assertTrue(deLangHits.first().categoryTitle.contains("Darstellung"))

        val esContext = localizedContext("es")
        val esDownloadHits = SettingsRegistry.search(esContext, "Descargas")
        assertTrue(esDownloadHits.any { it.descriptor.category == SettingsCategoryId.DOWNLOADS })
    }

    @Test
    fun viewModelPersistsRouteSearchAndHighlightAcrossSavedStateRecreation() {
        val savedState = SavedStateHandle()
        val vm = SettingsViewModel(savedState)

        assertNull(vm.currentCategory.value)
        assertEquals("", vm.searchQuery.value)
        assertNull(vm.highlightedSettingId.value)

        vm.setSearchQuery("multi")
        assertEquals("multi", vm.searchQuery.value)

        vm.navigateToSetting(SettingsRegistry.ID_MULTI_CONNECTION_COUNT)
        assertEquals(SettingsCategoryId.NETWORK_SPEED, vm.currentCategory.value)
        assertEquals(SettingsRegistry.ID_MULTI_CONNECTION_COUNT, vm.highlightedSettingId.value)

        // Simulate Activity recreation / process-death restoration via SavedStateHandle values
        val restoredBundleMap = mapOf<String, Any?>(
            SettingsViewModel.KEY_CATEGORY to savedState.get<String>(SettingsViewModel.KEY_CATEGORY),
            SettingsViewModel.KEY_QUERY to savedState.get<String>(SettingsViewModel.KEY_QUERY),
            SettingsViewModel.KEY_HIGHLIGHT_ID to savedState.get<String>(SettingsViewModel.KEY_HIGHLIGHT_ID),
        )
        val recreatedVm = SettingsViewModel(SavedStateHandle(restoredBundleMap))
        assertEquals(SettingsCategoryId.NETWORK_SPEED, recreatedVm.currentCategory.value)
        assertEquals("multi", recreatedVm.searchQuery.value)
        assertEquals(SettingsRegistry.ID_MULTI_CONNECTION_COUNT, recreatedVm.highlightedSettingId.value)

        recreatedVm.clearHighlight()
        assertNull(recreatedVm.highlightedSettingId.value)

        // Back first returns from sub-page to hub while preserving active query, second back clears query
        assertTrue(recreatedVm.navigateBack())
        assertNull(recreatedVm.currentCategory.value)
        assertEquals("multi", recreatedVm.searchQuery.value)

        assertTrue(recreatedVm.navigateBack())
        assertEquals("", recreatedVm.searchQuery.value)
        assertFalse(recreatedVm.navigateBack())

        recreatedVm.openCategory(SettingsCategoryId.NOTIFICATIONS_LIVE_ALERTS)
        assertEquals(SettingsCategoryId.NOTIFICATIONS_LIVE_ALERTS, recreatedVm.currentCategory.value)
        assertTrue(recreatedVm.navigateUp())
        assertNull(recreatedVm.currentCategory.value)
    }

    @Test
    fun savedStateHandlePreservesHubAndPerCategoryScrollPositionsAcrossRecreation() {
        val savedState = SavedStateHandle()
        val vm = SettingsViewModel(savedState)

        vm.saveHubScroll(index = 4, offset = 36)
        vm.saveCategoryScroll(SettingsCategoryId.COMPONENTS_UPDATES, index = 2, offset = 18)
        vm.saveCategoryScroll(SettingsCategoryId.APPEARANCE_LANGUAGE, index = 1, offset = 12)

        assertEquals(4 to 36, vm.readHubScroll())
        assertEquals(2 to 18, vm.readCategoryScroll(SettingsCategoryId.COMPONENTS_UPDATES))
        assertEquals(1 to 12, vm.readCategoryScroll(SettingsCategoryId.APPEARANCE_LANGUAGE))

        val recreated = SettingsViewModel(savedState)
        assertEquals(4 to 36, recreated.readHubScroll())
        assertEquals(2 to 18, recreated.readCategoryScroll(SettingsCategoryId.COMPONENTS_UPDATES))
        assertEquals(1 to 12, recreated.readCategoryScroll(SettingsCategoryId.APPEARANCE_LANGUAGE))
        assertEquals(0 to 0, recreated.readCategoryScroll(SettingsCategoryId.ABOUT))
    }

    @Test
    fun defaultEmbedThumbnailSettingDefaultsTrueAndPersists() = runBlocking {
        assertTrue(AppSettings().defaultEmbedThumbnail)
        val repoScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val repo = SettingsRepository(context, repoScope)
            repo.setDefaultEmbedThumbnail(false)
            assertFalse(withTimeout(5_000) { repo.settings.first { !it.defaultEmbedThumbnail } }.defaultEmbedThumbnail)
            repo.setDefaultEmbedThumbnail(true)
            assertTrue(withTimeout(5_000) { repo.settings.first { it.defaultEmbedThumbnail } }.defaultEmbedThumbnail)
        } finally {
            repoScope.cancel()
        }
    }

    @Test
    fun settingsCategoryIconsAndStringsResolveCleanlyAndDirectionalVectorsMirrorInRtl() {
        val enContext = localizedContext("en")
        SettingsCategoryId.entries.forEach { category ->
            assertTrue(enContext.getString(category.titleRes).isNotBlank())
            assertTrue(enContext.getString(category.descriptionRes).isNotBlank())
            assertNotNull(enContext.getDrawable(category.iconRes))
        }
        listOf("ic_chevron_right.xml", "ic_chevron_left.xml", "ic_arrow_back.xml").forEach { name ->
            val resDir = listOf(java.io.File("src/main/res/drawable"), java.io.File("app/src/main/res/drawable"))
                .first { it.isDirectory }
            val content = java.io.File(resDir, name).readText()
            assertTrue("$name must auto-mirror in RTL locales", content.contains("android:autoMirrored=\"true\""))
        }
        assertTrue(enContext.getString(R.string.settings_item_count, 8).contains("8"))
    }
}
