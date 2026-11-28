package com.mvrk.vrka.worker

import android.content.Context
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.mvrk.vrka.ComponentUpdateManager
import com.mvrk.vrka.DiagnosticEntry
import com.mvrk.vrka.DiagnosticStore
import com.mvrk.vrka.SecureComponentUpdater
import com.mvrk.vrka.UpdatePreference
import com.mvrk.vrka.VrkaApplication
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.withContext
import org.mozilla.geckoview.WebExtension

internal object ComponentFailureFormatter {
    private const val MAX_LEN = 220

    fun format(error: Throwable?): String {
        if (error == null) return "Unexpected component error"
        val primary = when (error) {
            is WebExtension.InstallException -> formatInstallException(error)
            else -> {
                val msg = error.message?.trim().orEmpty()
                val cls = error::class.java.simpleName.ifBlank { "Exception" }
                if (msg.isNotBlank() && !msg.equals("Update failed", ignoreCase = true)) {
                    "$cls: $msg"
                } else {
                    val causeMsg = error.cause?.message?.trim()?.takeIf { it.isNotBlank() }
                    if (causeMsg != null) "$cls ($causeMsg)" else "$cls (no detail)"
                }
            }
        }
        return DiagnosticStore.sanitizeText(primary).trim().take(MAX_LEN).ifBlank { "Unexpected component error" }
    }

    fun formatStatusMessage(rawError: String?): String {
        val clean = DiagnosticStore.sanitizeText(rawError.orEmpty()).trim()
        if (clean.isBlank() || clean.equals("Update failed", ignoreCase = true)) {
            return "Update failed (no error detail reported)"
        }
        if (clean.startsWith("Update failed:", ignoreCase = true)) {
            return clean
        }
        return "Update failed: $clean"
    }

    private fun formatInstallException(ex: WebExtension.InstallException): String {
        val codeLabel = when (ex.code) {
            WebExtension.InstallException.ErrorCodes.ERROR_NETWORK_FAILURE -> "ERROR_NETWORK_FAILURE"
            WebExtension.InstallException.ErrorCodes.ERROR_INCORRECT_HASH -> "ERROR_INCORRECT_HASH"
            WebExtension.InstallException.ErrorCodes.ERROR_CORRUPT_FILE -> "ERROR_CORRUPT_FILE"
            WebExtension.InstallException.ErrorCodes.ERROR_FILE_ACCESS -> "ERROR_FILE_ACCESS"
            WebExtension.InstallException.ErrorCodes.ERROR_SIGNEDSTATE_REQUIRED -> "ERROR_SIGNEDSTATE_REQUIRED"
            WebExtension.InstallException.ErrorCodes.ERROR_UNEXPECTED_ADDON_TYPE -> "ERROR_UNEXPECTED_ADDON_TYPE"
            WebExtension.InstallException.ErrorCodes.ERROR_UNEXPECTED_ADDON_VERSION -> "ERROR_UNEXPECTED_ADDON_VERSION"
            WebExtension.InstallException.ErrorCodes.ERROR_INCORRECT_ID -> "ERROR_INCORRECT_ID"
            WebExtension.InstallException.ErrorCodes.ERROR_INVALID_DOMAIN -> "ERROR_INVALID_DOMAIN"
            WebExtension.InstallException.ErrorCodes.ERROR_BLOCKLISTED -> "ERROR_BLOCKLISTED"
            WebExtension.InstallException.ErrorCodes.ERROR_INCOMPATIBLE -> "ERROR_INCOMPATIBLE"
            WebExtension.InstallException.ErrorCodes.ERROR_UNSUPPORTED_ADDON_TYPE -> "ERROR_UNSUPPORTED_ADDON_TYPE"
            WebExtension.InstallException.ErrorCodes.ERROR_ADMIN_INSTALL_ONLY -> "ERROR_ADMIN_INSTALL_ONLY"
            WebExtension.InstallException.ErrorCodes.ERROR_SOFT_BLOCKED -> "ERROR_SOFT_BLOCKED"
            WebExtension.InstallException.ErrorCodes.ERROR_USER_CANCELED -> "GeckoView rejected extension install/permissions (ERROR_USER_CANCELED)"
            WebExtension.InstallException.ErrorCodes.ERROR_POSTPONED -> "ERROR_POSTPONED"
            else -> "InstallException(code=${ex.code})"
        }
        val extra = ex.message?.trim()?.takeIf { it.isNotBlank() }
        return if (extra != null) "$codeLabel: $extra" else codeLabel
    }
}

class ComponentUpdateWorker(
    appContext: Context,
    workerParams: WorkerParameters,
) : CoroutineWorker(appContext, workerParams) {

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val componentId = inputData.getString(KEY_COMPONENT_ID)
            ?: return@withContext Result.failure(workDataOf(KEY_ERROR to "Missing component ID"))
        if (componentId !in setOf(ComponentUpdateManager.ID_YTDLP, ComponentUpdateManager.ID_UBLOCK)) {
            return@withContext Result.failure(workDataOf(KEY_ERROR to "Unsupported component ID"))
        }
        val targetVersion = inputData.getString(KEY_TARGET_VERSION)
            ?: return@withContext Result.failure(workDataOf(KEY_ERROR to "Missing target version"))
        val channelStr = inputData.getString(KEY_CHANNEL) ?: UpdatePreference.STABLE.name
        val channel = runCatching { UpdatePreference.valueOf(channelStr) }.getOrDefault(UpdatePreference.STABLE)
        val downloadUrl = inputData.getString(KEY_DOWNLOAD_URL)
        val expectedSha256 = inputData.getString(KEY_EXPECTED_SHA256)
        val installedVersion = inputData.getString(KEY_INSTALLED_VERSION) ?: "0.0.0"

        val prefs = applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit()
            .putString("$componentId.state", STATE_DOWNLOADING)
            .putString("$componentId.targetVersion", targetVersion)
            .remove("$componentId.error")
            .apply()

        val updater = SecureComponentUpdater(applicationContext)

        try {
            Log.i(TAG, "Starting persistent update for $componentId to v$targetVersion...")
            setProgress(workDataOf(KEY_PROGRESS_STATE to STATE_DOWNLOADING))

            val verifiedVersion: String = if (componentId == ComponentUpdateManager.ID_YTDLP) {
                setProgress(workDataOf(KEY_PROGRESS_STATE to STATE_VERIFYING))
                val res = updater.updateYtDlp(channel, targetVersion)
                res.getOrThrow()
            } else {
                if (downloadUrl.isNullOrBlank()) {
                    throw IllegalArgumentException("Missing download URL for extension update: $componentId")
                }
                setProgress(workDataOf(KEY_PROGRESS_STATE to STATE_VERIFYING))
                val res = updater.updateExtension(
                    componentId = componentId,
                    candidateVersion = targetVersion,
                    installedVersion = installedVersion,
                    downloadUrl = downloadUrl,
                    expectedSha256 = expectedSha256,
                )
                res.getOrThrow()
            }

            Log.i(TAG, "Component $componentId successfully updated to v$verifiedVersion")
            prefs.edit()
                .putString("$componentId.state", STATE_COMPLETED)
                .putString("$componentId.installedVersion", verifiedVersion)
                .remove("$componentId.error")
                .apply()

            Result.success(
                workDataOf(
                    KEY_COMPONENT_ID to componentId,
                    KEY_INSTALLED_VERSION to verifiedVersion,
                )
            )
        } catch (e: Exception) {
            val formattedReason = ComponentFailureFormatter.format(e)
            Log.e(TAG, "ComponentUpdateWorker failed for $componentId: $formattedReason", e)
            prefs.edit()
                .putString("$componentId.state", STATE_FAILED)
                .putString("$componentId.error", formattedReason)
                .apply()

            recordFailureDiagnostic(
                componentId = componentId,
                targetVersion = targetVersion,
                reason = formattedReason,
                error = e,
            )

            Result.failure(
                workDataOf(
                    KEY_COMPONENT_ID to componentId,
                    KEY_ERROR to formattedReason,
                )
            )
        }
    }

    private suspend fun recordFailureDiagnostic(
        componentId: String,
        targetVersion: String,
        reason: String,
        error: Exception,
    ) {
        runCatching {
            val sharedStore = (applicationContext as? VrkaApplication)?.let { app ->
                runCatching { app.diagnosticStore }.getOrNull()
            }
            val store = sharedStore ?: DiagnosticStore(
                applicationContext,
                CoroutineScope(SupervisorJob() + Dispatchers.IO),
            )
            store.record(
                DiagnosticEntry(
                    jobId = "component-$componentId",
                    title = "Component update: $componentId v$targetVersion",
                    stage = "Component update",
                    failureCategory = "COMPONENT_UPDATE",
                    summary = reason,
                    detail = buildString {
                        appendLine("Component: $componentId")
                        appendLine("Target version: $targetVersion")
                        appendLine("Exception: ${error::class.java.name}")
                        error.message?.takeIf { it.isNotBlank() }?.let { appendLine("Message: $it") }
                        error.cause?.let { cause ->
                            appendLine("Cause: ${cause::class.java.simpleName}: ${cause.message ?: "(none)"}")
                        }
                    },
                    url = "",
                    quality = "",
                    acquisitionMethod = "Component updater",
                ),
            )
        }
    }

    companion object {
        private const val TAG = "VRKA-ComponentWorker"
        const val PREFS_NAME = "vrka_component_update_prefs"

        fun getWorkName(componentId: String): String = "VRKA_COMPONENT_UPDATE_$componentId"

        const val KEY_COMPONENT_ID = "component_id"
        const val KEY_TARGET_VERSION = "target_version"
        const val KEY_INSTALLED_VERSION = "installed_version"
        const val KEY_CHANNEL = "channel"
        const val KEY_DOWNLOAD_URL = "download_url"
        const val KEY_EXPECTED_SHA256 = "expected_sha256"
        const val KEY_PROGRESS_STATE = "progress_state"
        const val KEY_ERROR = "error"

        const val STATE_IDLE = "IDLE"
        const val STATE_DOWNLOADING = "DOWNLOADING"
        const val STATE_VERIFYING = "VERIFYING"
        const val STATE_INSTALLING = "INSTALLING"
        const val STATE_COMPLETED = "COMPLETED"
        const val STATE_FAILED = "FAILED"
    }
}
