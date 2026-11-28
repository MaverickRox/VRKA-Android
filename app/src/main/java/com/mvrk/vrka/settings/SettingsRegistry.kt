package com.mvrk.vrka.settings

import android.content.Context
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import com.mvrk.vrka.R
import java.util.Locale

internal enum class SettingsCategoryId(
    val storageKey: String,
    @param:StringRes val titleRes: Int,
    @param:StringRes val descriptionRes: Int,
    @param:DrawableRes val iconRes: Int,
) {
    DOWNLOADS_STORAGE(
        storageKey = "downloads_storage",
        titleRes = R.string.settings_cat_downloads,
        descriptionRes = R.string.settings_cat_downloads_desc,
        iconRes = R.drawable.ic_download,
    ),
    LIVE_ALERTS(
        storageKey = "live_alerts",
        titleRes = R.string.settings_cat_live_alerts,
        descriptionRes = R.string.settings_cat_live_alerts_desc,
        iconRes = R.drawable.ic_notification,
    ),
    MEDIA_COMMANDS(
        storageKey = "media_commands",
        titleRes = R.string.settings_cat_media_commands,
        descriptionRes = R.string.settings_cat_media_commands_desc,
        iconRes = R.drawable.ic_queue,
    ),
    APPEARANCE(
        storageKey = "appearance",
        titleRes = R.string.settings_cat_appearance,
        descriptionRes = R.string.settings_cat_appearance_desc,
        iconRes = R.drawable.ic_sun,
    ),
    ENGINE_BROWSER(
        storageKey = "engine_browser",
        titleRes = R.string.settings_cat_engine_browser,
        descriptionRes = R.string.settings_cat_engine_browser_desc,
        iconRes = R.drawable.ic_settings,
    ),
    DIAGNOSTICS_ABOUT(
        storageKey = "diagnostics_about",
        titleRes = R.string.settings_cat_diagnostics_about,
        descriptionRes = R.string.settings_cat_diagnostics_about_desc,
        iconRes = R.drawable.ic_history,
    ),
    ;

    companion object {
        fun fromStorageKey(key: String?): SettingsCategoryId? =
            entries.firstOrNull { it.storageKey == key }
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
    const val ID_DOWNLOAD_LOCATION = "download_location"
    const val ID_SAVE_LOCATION_MODE = "save_location_mode"
    const val ID_SIZE_CONFIRMATION = "size_confirmation"
    const val ID_DEFAULT_EMBED_THUMBNAIL = "default_embed_thumbnail"
    const val ID_CONCURRENT_DOWNLOADS = "concurrent_downloads"
    const val ID_MAX_CONCURRENT_DOWNLOADS = "max_concurrent_downloads"
    const val ID_MULTI_CONNECTION_ENABLED = "multi_connection_enabled"
    const val ID_MULTI_CONNECTION_COUNT = "multi_connection_count"

    const val ID_ANDROID16_LIVE_ALERTS = "android16_live_alerts"
    const val ID_LIVE_ALERT_OS_SETTINGS = "live_alert_os_settings"

    const val ID_H264_COMPATIBILITY = "h264_compatibility"
    const val ID_CUSTOM_COMMAND_MODE = "custom_command_mode"
    const val ID_CUSTOM_COMMAND_TEMPLATES = "custom_command_templates"

    const val ID_THEME_MODE = "theme_mode"
    const val ID_AMOLED_BLACK = "amoled_black"
    const val ID_FONT_PREFERENCE = "font_preference"
    const val ID_APP_LANGUAGE = "app_language"

    const val ID_COMPONENTS_UPDATES = "components_updates"
    const val ID_YTDLP_CHANNEL = "ytdlp_channel"
    const val ID_AUTO_CHECK_LAUNCH = "auto_check_launch"
    const val ID_RUNTIME_ACTIVE = "runtime_active"
    const val ID_CUSTOM_RUNTIMES = "custom_runtimes"
    const val ID_BROWSER_ENGINE = "browser_engine"
    const val ID_AD_BLOCKING = "ad_blocking"
    const val ID_MEDIA_DETECTION = "media_detection"
    const val ID_BROWSER_SESSION = "browser_session"

    const val ID_STORAGE_CLEANUP_RECOVERY = "storage_cleanup_recovery"
    const val ID_DIAGNOSTIC_LOGS = "diagnostic_logs"
    const val ID_ABOUT_VRKA = "about_vrka"
    const val ID_APP_UPDATES = "app_updates"

    val ALL_SETTINGS: List<SettingDescriptor> = listOf(
        SettingDescriptor(
            id = ID_DOWNLOAD_LOCATION,
            category = SettingsCategoryId.DOWNLOADS_STORAGE,
            titleRes = R.string.pref_destination_title,
            summaryRes = R.string.desc_location_selected,
            keywords = listOf("folder", "directory", "path", "saf", "storage", "destination", "downloads"),
        ),
        SettingDescriptor(
            id = ID_SAVE_LOCATION_MODE,
            category = SettingsCategoryId.DOWNLOADS_STORAGE,
            titleRes = R.string.pref_save_location_mode,
            summaryRes = R.string.summary_save_location_mode,
            keywords = listOf("ask every time", "use selected", "prompt", "folder", "default"),
        ),
        SettingDescriptor(
            id = ID_SIZE_CONFIRMATION,
            category = SettingsCategoryId.DOWNLOADS_STORAGE,
            titleRes = R.string.pref_size_confirmation,
            summaryRes = R.string.desc_size_confirmation_enabled,
            keywords = listOf("size", "estimate", "preflight", "megabytes", "confirm"),
        ),
        SettingDescriptor(
            id = ID_DEFAULT_EMBED_THUMBNAIL,
            category = SettingsCategoryId.DOWNLOADS_STORAGE,
            titleRes = R.string.pref_default_embed_thumbnail,
            summaryRes = R.string.desc_default_embed_thumbnail_enabled,
            keywords = listOf("cover art", "thumbnail", "artwork", "jpg", "album", "poster"),
        ),
        SettingDescriptor(
            id = ID_CONCURRENT_DOWNLOADS,
            category = SettingsCategoryId.DOWNLOADS_STORAGE,
            titleRes = R.string.pref_concurrent_downloads,
            summaryRes = R.string.desc_concurrency_warning,
            keywords = listOf("parallel", "simultaneous", "queue", "workers", "concurrent"),
        ),
        SettingDescriptor(
            id = ID_MAX_CONCURRENT_DOWNLOADS,
            category = SettingsCategoryId.DOWNLOADS_STORAGE,
            titleRes = R.string.label_max_simultaneous,
            summaryRes = R.string.desc_concurrency_warning,
            keywords = listOf("slider", "limit", "threads", "workers", "concurrency", "max"),
        ),
        SettingDescriptor(
            id = ID_MULTI_CONNECTION_ENABLED,
            category = SettingsCategoryId.DOWNLOADS_STORAGE,
            titleRes = R.string.pref_multi_connection,
            summaryRes = R.string.desc_multi_connection_helper,
            keywords = listOf("multi-connection", "byte-range", "range", "segment", "speed", "accelerate"),
        ),
        SettingDescriptor(
            id = ID_MULTI_CONNECTION_COUNT,
            category = SettingsCategoryId.DOWNLOADS_STORAGE,
            titleRes = R.string.label_multi_connection_count,
            summaryRes = R.string.desc_multi_connection_helper,
            keywords = listOf("connections", "streams", "chunks", "sockets", "range", "8", "16"),
        ),
        SettingDescriptor(
            id = ID_ANDROID16_LIVE_ALERTS,
            category = SettingsCategoryId.LIVE_ALERTS,
            titleRes = R.string.pref_live_alerts,
            summaryRes = R.string.desc_live_alerts_helper,
            keywords = listOf("android 16", "baklava", "chip", "status bar", "promoted", "lock screen", "live update"),
        ),
        SettingDescriptor(
            id = ID_LIVE_ALERT_OS_SETTINGS,
            category = SettingsCategoryId.LIVE_ALERTS,
            titleRes = R.string.btn_live_alert_os_settings,
            summaryRes = R.string.summary_live_alert_os_settings,
            keywords = listOf("permission", "notification", "promotion", "system settings", "live update"),
        ),
        SettingDescriptor(
            id = ID_H264_COMPATIBILITY,
            category = SettingsCategoryId.MEDIA_COMMANDS,
            titleRes = R.string.pref_h264_title,
            summaryRes = R.string.desc_h264_enabled,
            keywords = listOf("h264", "codec", "avc", "mp4", "transcode", "convert", "ffmpeg"),
        ),
        SettingDescriptor(
            id = ID_CUSTOM_COMMAND_MODE,
            category = SettingsCategoryId.MEDIA_COMMANDS,
            titleRes = R.string.pref_custom_commands,
            summaryRes = R.string.desc_custom_commands_helper,
            keywords = listOf("arguments", "flags", "cli", "yt-dlp", "advanced", "custom"),
        ),
        SettingDescriptor(
            id = ID_CUSTOM_COMMAND_TEMPLATES,
            category = SettingsCategoryId.MEDIA_COMMANDS,
            titleRes = R.string.pref_manage_templates,
            summaryRes = R.string.summary_manage_templates,
            keywords = listOf("templates", "presets", "args", "yt-dlp", "edit", "add"),
        ),
        SettingDescriptor(
            id = ID_THEME_MODE,
            category = SettingsCategoryId.APPEARANCE,
            titleRes = R.string.pref_theme_mode,
            summaryRes = R.string.summary_theme_mode,
            keywords = listOf("dark", "light", "system", "night", "theme"),
        ),
        SettingDescriptor(
            id = ID_AMOLED_BLACK,
            category = SettingsCategoryId.APPEARANCE,
            titleRes = R.string.pref_amoled,
            summaryRes = R.string.desc_amoled,
            keywords = listOf("oled", "pure black", "dark", "contrast", "amoled"),
        ),
        SettingDescriptor(
            id = ID_FONT_PREFERENCE,
            category = SettingsCategoryId.APPEARANCE,
            titleRes = R.string.pref_font,
            summaryRes = R.string.summary_font_preference,
            keywords = listOf("typeface", "monospace", "sans", "serif", "font", "typography"),
        ),
        SettingDescriptor(
            id = ID_APP_LANGUAGE,
            category = SettingsCategoryId.APPEARANCE,
            titleRes = R.string.pref_app_language,
            summaryRes = R.string.pref_app_language_desc,
            keywords = listOf("locale", "language", "translation", "arabic", "chinese", "german", "spanish", "french", "hindi"),
        ),
        SettingDescriptor(
            id = ID_COMPONENTS_UPDATES,
            category = SettingsCategoryId.ENGINE_BROWSER,
            titleRes = R.string.settings_heading_components,
            summaryRes = R.string.summary_components_updates,
            keywords = listOf("yt-dlp", "ffmpeg", "deno", "python", "ublock", "extension", "components", "update"),
        ),
        SettingDescriptor(
            id = ID_YTDLP_CHANNEL,
            category = SettingsCategoryId.ENGINE_BROWSER,
            titleRes = R.string.pref_ytdlp_channel,
            summaryRes = R.string.summary_ytdlp_channel,
            keywords = listOf("stable", "nightly", "channel", "release", "yt-dlp"),
        ),
        SettingDescriptor(
            id = ID_AUTO_CHECK_LAUNCH,
            category = SettingsCategoryId.ENGINE_BROWSER,
            titleRes = R.string.pref_auto_check_launch,
            summaryRes = R.string.desc_auto_check_launch,
            keywords = listOf("startup", "launch", "automatic", "components", "update"),
        ),
        SettingDescriptor(
            id = ID_RUNTIME_ACTIVE,
            category = SettingsCategoryId.ENGINE_BROWSER,
            titleRes = R.string.runtime_active_title,
            summaryRes = R.string.summary_runtime_active,
            keywords = listOf("stock", "runtime", "fork", "yt-dlp", "binary", "zipapp"),
        ),
        SettingDescriptor(
            id = ID_CUSTOM_RUNTIMES,
            category = SettingsCategoryId.ENGINE_BROWSER,
            titleRes = R.string.pref_developer_custom_runtimes,
            summaryRes = R.string.desc_developer_custom_runtimes,
            keywords = listOf("github", "sha-256", "sha256", "fork", "developer", "untrusted", "runtime"),
        ),
        SettingDescriptor(
            id = ID_BROWSER_ENGINE,
            category = SettingsCategoryId.ENGINE_BROWSER,
            titleRes = R.string.pref_browser_engine,
            summaryRes = R.string.summary_browser_engine,
            keywords = listOf("geckoview", "mozilla", "fallback", "browser", "engine"),
        ),
        SettingDescriptor(
            id = ID_AD_BLOCKING,
            category = SettingsCategoryId.ENGINE_BROWSER,
            titleRes = R.string.pref_ad_blocking,
            summaryRes = R.string.desc_ad_blocking,
            keywords = listOf("ublock", "ublock origin", "adblock", "tracker", "privacy", "filter"),
        ),
        SettingDescriptor(
            id = ID_MEDIA_DETECTION,
            category = SettingsCategoryId.ENGINE_BROWSER,
            titleRes = R.string.pref_media_detection,
            summaryRes = R.string.desc_media_detection,
            keywords = listOf("webextension", "hls", "dash", "m3u8", "sniff", "media"),
        ),
        SettingDescriptor(
            id = ID_BROWSER_SESSION,
            category = SettingsCategoryId.ENGINE_BROWSER,
            titleRes = R.string.pref_browser_session,
            summaryRes = R.string.summary_browser_session,
            keywords = listOf("cookies", "cache", "storage", "private", "clear", "reset", "session"),
        ),
        SettingDescriptor(
            id = ID_STORAGE_CLEANUP_RECOVERY,
            category = SettingsCategoryId.DIAGNOSTICS_ABOUT,
            titleRes = R.string.pref_storage_cleanup_recovery,
            summaryRes = R.string.summary_storage_cleanup_recovery,
            keywords = listOf("dead letter", "cleanup", "retry", "temp", "orphan", "storage"),
        ),
        SettingDescriptor(
            id = ID_DIAGNOSTIC_LOGS,
            category = SettingsCategoryId.DIAGNOSTICS_ABOUT,
            titleRes = R.string.settings_heading_diagnostics,
            summaryRes = R.string.summary_diagnostic_logs,
            keywords = listOf("failure", "error", "logs", "export", "copy", "clear", "diagnostics"),
        ),
        SettingDescriptor(
            id = ID_ABOUT_VRKA,
            category = SettingsCategoryId.DIAGNOSTICS_ABOUT,
            titleRes = R.string.pref_about_vrka,
            summaryRes = R.string.summary_about_vrka,
            keywords = listOf("version", "5.2.0", "github", "license", "gpl", "mvrk", "about"),
        ),
        SettingDescriptor(
            id = ID_APP_UPDATES,
            category = SettingsCategoryId.DIAGNOSTICS_ABOUT,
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
