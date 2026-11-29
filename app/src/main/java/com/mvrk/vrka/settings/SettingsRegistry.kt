package com.mvrk.vrka.settings

import android.content.Context
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import com.mvrk.vrka.R
import java.util.Locale

internal enum class SettingsCategoryId(
    val storageKey: String,
    val hubGroup: Int,
    @param:StringRes val titleRes: Int,
    @param:StringRes val descriptionRes: Int,
    @param:DrawableRes val iconRes: Int,
) {
    // Group 0
    APPEARANCE_LANGUAGE(
        storageKey = "appearance_language",
        hubGroup = 0,
        titleRes = R.string.settings_cat_appearance_language,
        descriptionRes = R.string.settings_cat_appearance_desc,
        iconRes = R.drawable.ic_palette,
    ),
    NOTIFICATIONS_LIVE_ALERTS(
        storageKey = "notifications_live_alerts",
        hubGroup = 0,
        titleRes = R.string.settings_cat_notifications_live,
        descriptionRes = R.string.settings_cat_live_alerts_desc,
        iconRes = R.drawable.ic_bell,
    ),

    // Group 1
    DOWNLOADS(
        storageKey = "downloads",
        hubGroup = 1,
        titleRes = R.string.settings_cat_downloads_section,
        descriptionRes = R.string.settings_cat_downloads_desc,
        iconRes = R.drawable.ic_download,
    ),
    NETWORK_SPEED(
        storageKey = "network_speed",
        hubGroup = 1,
        titleRes = R.string.settings_cat_network_speed,
        descriptionRes = R.string.settings_cat_network_speed_desc,
        iconRes = R.drawable.ic_speedometer,
    ),
    STORAGE_FILES(
        storageKey = "storage_files",
        hubGroup = 1,
        titleRes = R.string.settings_cat_storage_files,
        descriptionRes = R.string.settings_cat_storage_files_desc,
        iconRes = R.drawable.ic_folder,
    ),

    // Group 2
    BROWSER_FALLBACK(
        storageKey = "browser_fallback",
        hubGroup = 2,
        titleRes = R.string.settings_cat_browser_fallback,
        descriptionRes = R.string.settings_cat_browser_fallback_desc,
        iconRes = R.drawable.ic_globe,
    ),
    COMPONENTS_UPDATES(
        storageKey = "components_updates",
        hubGroup = 2,
        titleRes = R.string.settings_cat_components_updates,
        descriptionRes = R.string.settings_cat_components_updates_desc,
        iconRes = R.drawable.ic_puzzle,
    ),
    ADVANCED(
        storageKey = "advanced",
        hubGroup = 2,
        titleRes = R.string.settings_cat_advanced,
        descriptionRes = R.string.settings_cat_advanced_desc,
        iconRes = R.drawable.ic_terminal,
    ),

    // Group 3
    DIAGNOSTICS(
        storageKey = "diagnostics",
        hubGroup = 3,
        titleRes = R.string.settings_cat_diagnostics,
        descriptionRes = R.string.settings_cat_diagnostics_desc,
        iconRes = R.drawable.ic_bug,
    ),
    ABOUT(
        storageKey = "about",
        hubGroup = 3,
        titleRes = R.string.settings_cat_about,
        descriptionRes = R.string.settings_cat_about_desc,
        iconRes = R.drawable.ic_info,
    ),
    ;

    companion object {
        fun fromStorageKey(key: String?): SettingsCategoryId? =
            entries.firstOrNull { it.storageKey == key }

        fun hubGroups(): List<List<SettingsCategoryId>> = listOf(entries.toList())
    }
}

internal data class SettingDescriptor(
    val id: String,
    val category: SettingsCategoryId,
    @param:StringRes val titleRes: Int,
    @param:StringRes val summaryRes: Int,
    val keywords: List<String> = emptyList(),
)

internal data class SettingsSearchResult(
    val descriptor: SettingDescriptor,
    val title: String,
    val summary: String,
    val categoryTitle: String,
    val breadcrumb: String,
)

internal object SettingsRegistry {
    const val ID_THEME_MODE = "theme_mode"
    const val ID_AMOLED_BLACK = "amoled_black"
    const val ID_FONT_PREFERENCE = "font_preference"
    const val ID_APP_LANGUAGE = "app_language"

    const val ID_ANDROID16_LIVE_ALERTS = "android16_live_alerts"
    const val ID_NOTIFICATION_PANEL_STYLE = "notification_panel_style"
    const val ID_LIVE_ALERT_OS_SETTINGS = "live_alert_os_settings"

    const val ID_SIZE_CONFIRMATION = "size_confirmation"
    const val ID_DEFAULT_EMBED_THUMBNAIL = "default_embed_thumbnail"
    const val ID_H264_COMPATIBILITY = "h264_compatibility"

    const val ID_CONCURRENT_DOWNLOADS = "concurrent_downloads"
    const val ID_MAX_CONCURRENT_DOWNLOADS = "max_concurrent_downloads"
    const val ID_MULTI_CONNECTION_ENABLED = "multi_connection_enabled"
    const val ID_MULTI_CONNECTION_COUNT = "multi_connection_count"

    const val ID_DOWNLOAD_LOCATION = "download_location"
    const val ID_SAVE_LOCATION_MODE = "save_location_mode"
    const val ID_STORAGE_CLEANUP_RECOVERY = "storage_cleanup_recovery"

    const val ID_BROWSER_ENGINE = "browser_engine"
    const val ID_AD_BLOCKING = "ad_blocking"
    const val ID_MEDIA_DETECTION = "media_detection"
    const val ID_BROWSER_SESSION = "browser_session"

    const val ID_COMPONENTS_UPDATES = "components_updates"
    const val ID_YTDLP_CHANNEL = "ytdlp_channel"
    const val ID_AUTO_CHECK_LAUNCH = "auto_check_launch"
    const val ID_UPDATE_WIFI_ONLY = "update_wifi_only"

    const val ID_CUSTOM_COMMAND_MODE = "custom_command_mode"
    const val ID_CUSTOM_COMMAND_TEMPLATES = "custom_command_templates"
    const val ID_RUNTIME_ACTIVE = "runtime_active"
    const val ID_CUSTOM_RUNTIMES = "custom_runtimes"

    const val ID_DIAGNOSTIC_LOGS = "diagnostic_logs"
    const val ID_ABOUT_VRKA = "about_vrka"
    const val ID_APP_UPDATES = "app_updates"

    val ALL_SETTINGS: List<SettingDescriptor> = listOf(
        // Appearance and language (4)
        SettingDescriptor(
            id = ID_THEME_MODE,
            category = SettingsCategoryId.APPEARANCE_LANGUAGE,
            titleRes = R.string.pref_theme_mode,
            summaryRes = R.string.summary_theme_mode,
            keywords = listOf("dark", "light", "system", "night", "theme"),
        ),
        SettingDescriptor(
            id = ID_AMOLED_BLACK,
            category = SettingsCategoryId.APPEARANCE_LANGUAGE,
            titleRes = R.string.pref_amoled,
            summaryRes = R.string.desc_amoled,
            keywords = listOf("oled", "pure black", "dark", "contrast", "amoled"),
        ),
        SettingDescriptor(
            id = ID_FONT_PREFERENCE,
            category = SettingsCategoryId.APPEARANCE_LANGUAGE,
            titleRes = R.string.pref_font,
            summaryRes = R.string.summary_font_preference,
            keywords = listOf("typeface", "monospace", "sans", "serif", "font", "typography"),
        ),
        SettingDescriptor(
            id = ID_APP_LANGUAGE,
            category = SettingsCategoryId.APPEARANCE_LANGUAGE,
            titleRes = R.string.pref_app_language,
            summaryRes = R.string.pref_app_language_desc,
            keywords = listOf("locale", "language", "translation", "arabic", "chinese", "german", "spanish", "french", "hindi"),
        ),

        // Notifications and Live alerts (3)
        SettingDescriptor(
            id = ID_ANDROID16_LIVE_ALERTS,
            category = SettingsCategoryId.NOTIFICATIONS_LIVE_ALERTS,
            titleRes = R.string.pref_live_alerts,
            summaryRes = R.string.desc_live_alerts_helper,
            keywords = listOf("android 16", "pill", "status bar", "lock screen", "live alert"),
        ),
        SettingDescriptor(
            id = ID_NOTIFICATION_PANEL_STYLE,
            category = SettingsCategoryId.NOTIFICATIONS_LIVE_ALERTS,
            titleRes = R.string.pref_notification_panel_style,
            summaryRes = R.string.desc_notification_panel_style,
            keywords = listOf("classic", "live card", "notification", "panel", "shade", "style"),
        ),
        SettingDescriptor(
            id = ID_LIVE_ALERT_OS_SETTINGS,
            category = SettingsCategoryId.NOTIFICATIONS_LIVE_ALERTS,
            titleRes = R.string.btn_live_alert_os_settings,
            summaryRes = R.string.summary_live_alert_os_settings,
            keywords = listOf("permission", "notification", "system settings", "live alerts"),
        ),

        // Downloads (3)
        SettingDescriptor(
            id = ID_SIZE_CONFIRMATION,
            category = SettingsCategoryId.DOWNLOADS,
            titleRes = R.string.pref_size_confirmation,
            summaryRes = R.string.desc_size_confirmation_enabled,
            keywords = listOf("size", "estimate", "preflight", "megabytes", "confirm"),
        ),
        SettingDescriptor(
            id = ID_DEFAULT_EMBED_THUMBNAIL,
            category = SettingsCategoryId.DOWNLOADS,
            titleRes = R.string.pref_default_embed_thumbnail,
            summaryRes = R.string.desc_default_embed_thumbnail_enabled,
            keywords = listOf("cover art", "thumbnail", "artwork", "jpg", "album", "poster"),
        ),
        SettingDescriptor(
            id = ID_H264_COMPATIBILITY,
            category = SettingsCategoryId.DOWNLOADS,
            titleRes = R.string.pref_h264_title,
            summaryRes = R.string.desc_h264_enabled,
            keywords = listOf("h264", "codec", "avc", "mp4", "transcode", "convert", "ffmpeg"),
        ),

        // Network and speed (4)
        SettingDescriptor(
            id = ID_CONCURRENT_DOWNLOADS,
            category = SettingsCategoryId.NETWORK_SPEED,
            titleRes = R.string.pref_concurrent_downloads,
            summaryRes = R.string.desc_concurrency_warning,
            keywords = listOf("parallel", "simultaneous", "queue", "workers", "concurrent"),
        ),
        SettingDescriptor(
            id = ID_MAX_CONCURRENT_DOWNLOADS,
            category = SettingsCategoryId.NETWORK_SPEED,
            titleRes = R.string.label_max_simultaneous,
            summaryRes = R.string.desc_concurrency_warning,
            keywords = listOf("slider", "limit", "threads", "workers", "concurrency", "max"),
        ),
        SettingDescriptor(
            id = ID_MULTI_CONNECTION_ENABLED,
            category = SettingsCategoryId.NETWORK_SPEED,
            titleRes = R.string.pref_multi_connection,
            summaryRes = R.string.desc_multi_connection_helper,
            keywords = listOf("multi-connection", "byte-range", "range", "segment", "speed", "accelerate"),
        ),
        SettingDescriptor(
            id = ID_MULTI_CONNECTION_COUNT,
            category = SettingsCategoryId.NETWORK_SPEED,
            titleRes = R.string.label_multi_connection_count,
            summaryRes = R.string.desc_multi_connection_helper,
            keywords = listOf("connections", "streams", "chunks", "sockets", "range", "8", "16", "slider"),
        ),

        // Storage and files (3)
        SettingDescriptor(
            id = ID_DOWNLOAD_LOCATION,
            category = SettingsCategoryId.STORAGE_FILES,
            titleRes = R.string.pref_destination_title,
            summaryRes = R.string.desc_location_selected,
            keywords = listOf("folder", "directory", "path", "saf", "storage", "destination", "downloads"),
        ),
        SettingDescriptor(
            id = ID_SAVE_LOCATION_MODE,
            category = SettingsCategoryId.STORAGE_FILES,
            titleRes = R.string.pref_save_location_mode,
            summaryRes = R.string.summary_save_location_mode,
            keywords = listOf("ask every time", "use selected", "prompt", "folder", "default"),
        ),
        SettingDescriptor(
            id = ID_STORAGE_CLEANUP_RECOVERY,
            category = SettingsCategoryId.STORAGE_FILES,
            titleRes = R.string.pref_storage_cleanup_recovery,
            summaryRes = R.string.summary_storage_cleanup_recovery,
            keywords = listOf("dead letter", "cleanup", "retry", "temp", "orphan", "storage", "recovery"),
        ),

        // Browser fallback (4)
        SettingDescriptor(
            id = ID_BROWSER_ENGINE,
            category = SettingsCategoryId.BROWSER_FALLBACK,
            titleRes = R.string.pref_browser_engine,
            summaryRes = R.string.summary_browser_engine,
            keywords = listOf("geckoview", "mozilla", "fallback", "browser", "engine"),
        ),
        SettingDescriptor(
            id = ID_AD_BLOCKING,
            category = SettingsCategoryId.BROWSER_FALLBACK,
            titleRes = R.string.pref_ad_blocking,
            summaryRes = R.string.desc_ad_blocking,
            keywords = listOf("ublock", "ublock origin", "adblock", "tracker", "privacy", "filter"),
        ),
        SettingDescriptor(
            id = ID_MEDIA_DETECTION,
            category = SettingsCategoryId.BROWSER_FALLBACK,
            titleRes = R.string.pref_media_detection,
            summaryRes = R.string.desc_media_detection,
            keywords = listOf("webextension", "hls", "dash", "m3u8", "sniff", "media"),
        ),
        SettingDescriptor(
            id = ID_BROWSER_SESSION,
            category = SettingsCategoryId.BROWSER_FALLBACK,
            titleRes = R.string.pref_browser_session,
            summaryRes = R.string.summary_browser_session,
            keywords = listOf("cookies", "cache", "storage", "private", "clear", "reset", "session"),
        ),

        // Components and updates (4)
        SettingDescriptor(
            id = ID_COMPONENTS_UPDATES,
            category = SettingsCategoryId.COMPONENTS_UPDATES,
            titleRes = R.string.settings_heading_components,
            summaryRes = R.string.summary_components_updates,
            keywords = listOf("yt-dlp", "ffmpeg", "deno", "python", "ublock", "extension", "components", "update", "retry"),
        ),
        SettingDescriptor(
            id = ID_YTDLP_CHANNEL,
            category = SettingsCategoryId.COMPONENTS_UPDATES,
            titleRes = R.string.pref_ytdlp_channel,
            summaryRes = R.string.summary_ytdlp_channel,
            keywords = listOf("stable", "nightly", "channel", "release", "yt-dlp"),
        ),
        SettingDescriptor(
            id = ID_AUTO_CHECK_LAUNCH,
            category = SettingsCategoryId.COMPONENTS_UPDATES,
            titleRes = R.string.pref_check_updates_frequency,
            summaryRes = R.string.desc_check_updates_frequency,
            keywords = listOf("startup", "launch", "daily", "weekly", "manual", "automatic", "components", "update"),
        ),
        SettingDescriptor(
            id = ID_UPDATE_WIFI_ONLY,
            category = SettingsCategoryId.COMPONENTS_UPDATES,
            titleRes = R.string.pref_update_wifi_only,
            summaryRes = R.string.desc_update_wifi_only,
            keywords = listOf("wifi", "wi-fi", "unmetered", "network", "updates"),
        ),

        // Advanced (4)
        SettingDescriptor(
            id = ID_CUSTOM_COMMAND_MODE,
            category = SettingsCategoryId.ADVANCED,
            titleRes = R.string.pref_custom_commands,
            summaryRes = R.string.desc_custom_commands_helper,
            keywords = listOf("arguments", "flags", "cli", "yt-dlp", "advanced", "custom"),
        ),
        SettingDescriptor(
            id = ID_CUSTOM_COMMAND_TEMPLATES,
            category = SettingsCategoryId.ADVANCED,
            titleRes = R.string.pref_manage_templates,
            summaryRes = R.string.summary_manage_templates,
            keywords = listOf("templates", "presets", "args", "yt-dlp", "edit", "add"),
        ),
        SettingDescriptor(
            id = ID_RUNTIME_ACTIVE,
            category = SettingsCategoryId.ADVANCED,
            titleRes = R.string.runtime_active_title,
            summaryRes = R.string.summary_runtime_active,
            keywords = listOf("stock", "version", "fork", "yt-dlp", "binary", "zipapp"),
        ),
        SettingDescriptor(
            id = ID_CUSTOM_RUNTIMES,
            category = SettingsCategoryId.ADVANCED,
            titleRes = R.string.pref_developer_custom_runtimes,
            summaryRes = R.string.desc_developer_custom_runtimes,
            keywords = listOf("github", "sha-256", "sha256", "custom", "build", "yt-dlp", "verified"),
        ),

        // Diagnostics (1)
        SettingDescriptor(
            id = ID_DIAGNOSTIC_LOGS,
            category = SettingsCategoryId.DIAGNOSTICS,
            titleRes = R.string.settings_heading_diagnostics,
            summaryRes = R.string.summary_diagnostic_logs,
            keywords = listOf("failure", "error", "logs", "export", "copy", "clear", "diagnostics", "bug"),
        ),

        // About (2)
        SettingDescriptor(
            id = ID_ABOUT_VRKA,
            category = SettingsCategoryId.ABOUT,
            titleRes = R.string.pref_about_vrka,
            summaryRes = R.string.summary_about_vrka,
            keywords = listOf("version", "5.2.0", "github", "license", "gpl", "mvrk", "about"),
        ),
        SettingDescriptor(
            id = ID_APP_UPDATES,
            category = SettingsCategoryId.ABOUT,
            titleRes = R.string.pref_app_updates,
            summaryRes = R.string.desc_auto_app_updates,
            keywords = listOf("release", "apk", "update", "auto check", "github"),
        ),
    )

    private val byId: Map<String, SettingDescriptor> = ALL_SETTINGS.associateBy { it.id }

    fun descriptorsForCategory(category: SettingsCategoryId): List<SettingDescriptor> =
        ALL_SETTINGS.filter { it.category == category }

    fun countForCategory(category: SettingsCategoryId): Int =
        ALL_SETTINGS.count { it.category == category }

    fun findDescriptor(settingId: String): SettingDescriptor? = byId[settingId]

    fun categoryFor(settingId: String): SettingsCategoryId? = byId[settingId]?.category

    fun search(context: Context, query: String): List<SettingsSearchResult> {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return emptyList()
        val tokens = trimmed.lowercase(Locale.ROOT)
            .split(Regex("\\s+"))
            .filter { it.isNotEmpty() }
        if (tokens.isEmpty()) return emptyList()

        return ALL_SETTINGS.mapIndexedNotNull { index, descriptor ->
            val title = context.getString(descriptor.titleRes)
            val summary = context.getString(descriptor.summaryRes)
            val categoryTitle = context.getString(descriptor.category.titleRes)
            val titleLower = title.lowercase(Locale.ROOT)
            val summaryLower = summary.lowercase(Locale.ROOT)
            val categoryLower = categoryTitle.lowercase(Locale.ROOT)
            val keywordsLower = descriptor.keywords.joinToString(" ").lowercase(Locale.ROOT)
            val combined = "$titleLower $summaryLower $categoryLower $keywordsLower"

            if (!tokens.all { token -> combined.contains(token) }) {
                return@mapIndexedNotNull null
            }

            var score = 0
            val fullQueryLower = trimmed.lowercase(Locale.ROOT)
            if (titleLower == fullQueryLower) score += 100
            if (titleLower.startsWith(fullQueryLower)) score += 60
            for (token in tokens) {
                if (titleLower.contains(token)) score += 20
                if (summaryLower.contains(token)) score += 8
                if (keywordsLower.contains(token)) score += 6
                if (categoryLower.contains(token)) score += 4
            }

            Triple(
                score,
                index,
                SettingsSearchResult(
                    descriptor = descriptor,
                    title = title,
                    summary = summary,
                    categoryTitle = categoryTitle,
                    breadcrumb = "$categoryTitle › $title",
                ),
            )
        }.sortedWith(
            compareByDescending<Triple<Int, Int, SettingsSearchResult>> { it.first }
                .thenBy { it.second },
        ).map { it.third }
    }
}
