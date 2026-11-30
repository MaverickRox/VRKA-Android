package com.mvrk.vrka

/**
 * Presentation states for the Settings Browser Components rows. "Active" is reported from a runtime
 * signal (GeckoView runtime created or extension registered). Artifact presence alone produces
 * Bundled or Ready, never "Idle" or "Installed · Idle".
 */
internal enum class BrowserSubsystemState {
    BUNDLED,
    ACTIVE,
    READY,
    UPDATING,
    UPDATE_AVAILABLE,
    FAILED,
}

internal object BrowserSubsystemStatus {
    fun shortGeckoVersion(fullVersion: String): String {
        val parts = fullVersion.trim().split('.')
        return if (parts.size >= 2) {
            "${parts[0]}.${parts[1]}"
        } else {
            fullVersion.trim()
        }
    }

    fun engine(runtimeStarted: Boolean): BrowserSubsystemState =
        if (runtimeStarted) BrowserSubsystemState.ACTIVE else BrowserSubsystemState.BUNDLED

    fun adBlocker(
        active: Boolean,
        installedVersion: String?,
        componentStatus: ComponentStatus? = null,
    ): BrowserSubsystemState = when {
        componentStatus?.updateState == ComponentUpdateState.UPDATE_FAILED ||
            componentStatus?.checkState == ComponentCheckState.CHECK_FAILED ->
            BrowserSubsystemState.FAILED
        componentStatus?.isUpdating == true || componentStatus?.isChecking == true ->
            BrowserSubsystemState.UPDATING
        componentStatus?.checkState == ComponentCheckState.UPDATE_AVAILABLE ->
            BrowserSubsystemState.UPDATE_AVAILABLE
        active -> BrowserSubsystemState.ACTIVE
        installedVersion.isNullOrBlank() || installedVersion.equals("Unknown", ignoreCase = true) ->
            BrowserSubsystemState.FAILED
        else -> BrowserSubsystemState.READY
    }

    fun mediaDetection(active: Boolean, bundled: Boolean): BrowserSubsystemState = when {
        active -> BrowserSubsystemState.ACTIVE
        bundled -> BrowserSubsystemState.READY
        else -> BrowserSubsystemState.FAILED
    }
}
