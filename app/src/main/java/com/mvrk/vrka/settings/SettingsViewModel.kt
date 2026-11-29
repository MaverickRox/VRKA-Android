package com.mvrk.vrka.settings

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

internal class SettingsViewModel(
    private val savedStateHandle: SavedStateHandle,
) : ViewModel() {

    private val _currentCategory = MutableStateFlow(
        SettingsCategoryId.fromStorageKey(savedStateHandle[KEY_CATEGORY]),
    )
    val currentCategory: StateFlow<SettingsCategoryId?> = _currentCategory.asStateFlow()

    private val _searchQuery = MutableStateFlow(
        savedStateHandle.get<String>(KEY_QUERY).orEmpty(),
    )
    val searchQuery: StateFlow<String> = _searchQuery.asStateFlow()

    private val _highlightedSettingId = MutableStateFlow(
        savedStateHandle.get<String>(KEY_HIGHLIGHT_ID),
    )
    val highlightedSettingId: StateFlow<String?> = _highlightedSettingId.asStateFlow()

    fun readHubScroll(): Pair<Int, Int> =
        (savedStateHandle.get<Int>(KEY_HUB_SCROLL_INDEX) ?: 0) to
            (savedStateHandle.get<Int>(KEY_HUB_SCROLL_OFFSET) ?: 0)

    fun saveHubScroll(index: Int, offset: Int) {
        savedStateHandle[KEY_HUB_SCROLL_INDEX] = index.coerceAtLeast(0)
        savedStateHandle[KEY_HUB_SCROLL_OFFSET] = offset.coerceAtLeast(0)
    }

    fun readCategoryScroll(category: SettingsCategoryId): Pair<Int, Int> {
        val idxKey = "${KEY_CAT_SCROLL_INDEX_PREFIX}${category.storageKey}"
        val offKey = "${KEY_CAT_SCROLL_OFFSET_PREFIX}${category.storageKey}"
        return (savedStateHandle.get<Int>(idxKey) ?: 0) to
            (savedStateHandle.get<Int>(offKey) ?: 0)
    }

    fun saveCategoryScroll(category: SettingsCategoryId, index: Int, offset: Int) {
        savedStateHandle["${KEY_CAT_SCROLL_INDEX_PREFIX}${category.storageKey}"] = index.coerceAtLeast(0)
        savedStateHandle["${KEY_CAT_SCROLL_OFFSET_PREFIX}${category.storageKey}"] = offset.coerceAtLeast(0)
    }

    fun openCategory(category: SettingsCategoryId) {
        setCategory(category)
        setHighlight(null)
    }

    fun navigateToSetting(settingId: String) {
        val category = SettingsRegistry.categoryFor(settingId) ?: return
        setCategory(category)
        setHighlight(settingId)
    }

    fun setSearchQuery(query: String) {
        _searchQuery.value = query
        savedStateHandle[KEY_QUERY] = query
    }

    fun clearSearch() {
        setSearchQuery("")
    }

    fun clearHighlight() {
        setHighlight(null)
    }

    fun navigateUp(): Boolean {
        if (_currentCategory.value != null) {
            setCategory(null)
            setHighlight(null)
            return true
        }
        return false
    }

    /**
     * Handles back navigation: closes any open category sub-page first, then clears active search.
     * Returns true when a state transition occurred.
     */
    fun navigateBack(): Boolean {
        if (navigateUp()) return true
        if (_searchQuery.value.isNotBlank()) {
            clearSearch()
            return true
        }
        return false
    }

    private fun setCategory(category: SettingsCategoryId?) {
        _currentCategory.value = category
        savedStateHandle[KEY_CATEGORY] = category?.storageKey
    }

    private fun setHighlight(settingId: String?) {
        _highlightedSettingId.value = settingId
        savedStateHandle[KEY_HIGHLIGHT_ID] = settingId
    }

    companion object {
        internal const val KEY_CATEGORY = "settings_current_category"
        internal const val KEY_QUERY = "settings_search_query"
        internal const val KEY_HIGHLIGHT_ID = "settings_highlighted_setting_id"
        internal const val KEY_HUB_SCROLL_INDEX = "settings_hub_scroll_index"
        internal const val KEY_HUB_SCROLL_OFFSET = "settings_hub_scroll_offset"
        internal const val KEY_CAT_SCROLL_INDEX_PREFIX = "settings_cat_scroll_index_"
        internal const val KEY_CAT_SCROLL_OFFSET_PREFIX = "settings_cat_scroll_offset_"
    }
}
