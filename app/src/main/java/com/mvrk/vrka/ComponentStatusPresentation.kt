package com.mvrk.vrka

import android.content.Context
import com.mvrk.vrka.worker.ComponentFailureFormatter

internal enum class ComponentStatusTone {
    SUCCESS,
    WARNING,
    ERROR,
    ACCENT,
    NEUTRAL,
}

internal data class ComponentStatusPresentation(
    val label: String,
    val tone: ComponentStatusTone,
    val installedText: String = "",
    val secondaryText: String? = null,
) {
    companion object {
        fun from(context: Context, status: ComponentStatus): ComponentStatusPresentation {
            val state = when {
                status.isUpdating -> ComponentStatusPresentation(
                    label = when (status.updateState) {
                        ComponentUpdateState.DOWNLOADING -> context.getString(R.string.status_downloading)
                        ComponentUpdateState.VERIFYING -> context.getString(R.string.comp_status_checking)
                        ComponentUpdateState.INSTALLING -> context.getString(R.string.btn_install)
                        else -> context.getString(R.string.btn_updating_components)
                    },
                    tone = ComponentStatusTone.WARNING,
                )
                status.isChecking -> ComponentStatusPresentation(context.getString(R.string.comp_status_checking), ComponentStatusTone.ACCENT)
                status.updateState == ComponentUpdateState.UPDATE_SUCCESS ->
                    ComponentStatusPresentation(context.getString(R.string.comp_status_updated), ComponentStatusTone.SUCCESS)
                status.updateState == ComponentUpdateState.UPDATE_FAILED ->
                    ComponentStatusPresentation(context.getString(R.string.comp_status_failed), ComponentStatusTone.ERROR)
                status.checkState == ComponentCheckState.UPDATE_AVAILABLE ->
                    ComponentStatusPresentation(
                        label = status.latestVersion?.let { versionLabel(it, status.id) } ?: context.getString(R.string.comp_status_update_available),
                        tone = ComponentStatusTone.ACCENT,
                    )
                status.checkState == ComponentCheckState.CHECK_FAILED ->
                    ComponentStatusPresentation(context.getString(R.string.comp_status_error), ComponentStatusTone.ERROR)
                status.checkState == ComponentCheckState.UP_TO_DATE ->
                    ComponentStatusPresentation(context.getString(R.string.comp_status_ready), ComponentStatusTone.SUCCESS)
                else -> ComponentStatusPresentation(context.getString(R.string.comp_status_not_checked), ComponentStatusTone.NEUTRAL)
            }
            return state.copy(
                installedText = context.getString(R.string.status_installed, versionLabel(status.installedVersion, status.id)),
                secondaryText = localizedSecondaryText(context, status),
            )
        }

        fun from(status: ComponentStatus): ComponentStatusPresentation {
            val state = when {
                status.isUpdating -> ComponentStatusPresentation(
                    label = when (status.updateState) {
                    ComponentUpdateState.DOWNLOADING -> "Downloading"
                    ComponentUpdateState.VERIFYING -> "Verifying"
                    ComponentUpdateState.INSTALLING -> "Installing"
                    else -> "Updating"
                    },
                    tone = ComponentStatusTone.WARNING,
                )
                status.isChecking -> ComponentStatusPresentation("Checking", ComponentStatusTone.ACCENT)
                status.updateState == ComponentUpdateState.UPDATE_SUCCESS ->
                    ComponentStatusPresentation("Updated", ComponentStatusTone.SUCCESS)
                status.updateState == ComponentUpdateState.UPDATE_FAILED ->
                    ComponentStatusPresentation("Failed", ComponentStatusTone.ERROR)
                status.checkState == ComponentCheckState.UPDATE_AVAILABLE ->
                    ComponentStatusPresentation(
                    label = status.latestVersion?.let { versionLabel(it, status.id) } ?: "Update available",
                    tone = ComponentStatusTone.ACCENT,
                    )
                status.checkState == ComponentCheckState.CHECK_FAILED ->
                    ComponentStatusPresentation("Error", ComponentStatusTone.ERROR)
                status.checkState == ComponentCheckState.UP_TO_DATE ->
                    ComponentStatusPresentation("Ready", ComponentStatusTone.SUCCESS)
                else -> ComponentStatusPresentation("Not checked", ComponentStatusTone.NEUTRAL)
            }
            return state.copy(
                installedText = "Installed: ${versionLabel(status.installedVersion, status.id)}",
                secondaryText = status.message.takeIf(String::isNotBlank) ?: defaultSecondaryText(status),
            )
        }

        private val CALENDAR_VERSION_REGEX = Regex("""^20\d{2}\.\d{2}\.\d{2}(?:\..+)?$""")
        private val STRICT_NUMERIC_VERSION_REGEX = Regex("""^\d+(?:\.\d+){1,3}$""")

        fun validateNumericVersion(rawVersion: String?): String? {
            val cleaned = rawVersion?.takeIf { it.isNotBlank() }
                ?.let(ComponentUpdateManager::cleanVersionString)
                ?.trim()
                ?: return null
            return cleaned.takeIf { STRICT_NUMERIC_VERSION_REGEX.matches(it) }
        }

        fun versionLabel(installedVersion: String, componentId: String? = null): String {
            val clean = ComponentUpdateManager.cleanVersionString(installedVersion)
            return when {
                clean.isBlank() || clean.equals("Unknown", ignoreCase = true) -> "Unknown"
                componentId == ComponentUpdateManager.ID_YTDLP || CALENDAR_VERSION_REGEX.matches(clean) -> clean
                clean.startsWith("v", ignoreCase = true) -> clean
                else -> "v$clean"
            }
        }

        private fun localizedSecondaryText(context: Context, status: ComponentStatus): String? {
            if (status.updateState == ComponentUpdateState.UPDATE_SUCCESS) {
                return context.getString(R.string.status_updated_successfully, versionLabel(status.installedVersion, status.id))
            }
            return when {
                status.checkState == ComponentCheckState.UP_TO_DATE ->
                    (status.latestVersion ?: status.installedVersion.takeIf { it.isNotBlank() && !it.equals("Unknown", ignoreCase = true) })
                        ?.let { context.getString(R.string.status_up_to_date, versionLabel(it, status.id)) }
                status.checkState == ComponentCheckState.UPDATE_AVAILABLE ->
                    status.latestVersion?.let { context.getString(R.string.status_update_available_version, versionLabel(it, status.id)) }
                status.updateState == ComponentUpdateState.UPDATE_FAILED ->
                    status.error?.let { ComponentFailureFormatter.formatStatusMessage(it) }
                status.checkState == ComponentCheckState.CHECK_FAILED ->
                    status.error?.let { context.getString(R.string.status_check_failed, it) }
                status.message.startsWith("Channel switch:", ignoreCase = true) ->
                    status.latestVersion?.let { context.getString(R.string.status_update_available_version, versionLabel(it, status.id)) }
                        ?: status.message
                else -> null
            }
        }

        private fun defaultSecondaryText(status: ComponentStatus): String? = when {
            status.checkState == ComponentCheckState.UP_TO_DATE ->
                status.latestVersion?.let { "Up to date (${versionLabel(it, status.id)})" }
            status.checkState == ComponentCheckState.UPDATE_AVAILABLE ->
                status.latestVersion?.let { "Update available: ${versionLabel(it, status.id)}" }
            status.updateState == ComponentUpdateState.UPDATE_SUCCESS ->
                "Updated successfully to ${versionLabel(status.installedVersion, status.id)}"
            status.updateState == ComponentUpdateState.UPDATE_FAILED ->
                status.error?.let { ComponentFailureFormatter.formatStatusMessage(it) }
            status.checkState == ComponentCheckState.CHECK_FAILED ->
                status.error?.let { "Check failed: $it" }
            else -> null
        }
    }
}
