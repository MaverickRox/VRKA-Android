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
    }
}
