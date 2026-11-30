package com.mvrk.vrka.settings

import com.mvrk.vrka.AboutUpdateSeverity
import com.mvrk.vrka.BatchOperationState
import com.mvrk.vrka.ComponentCheckState
import com.mvrk.vrka.ComponentStatus
import com.mvrk.vrka.ComponentUpdateManager
import com.mvrk.vrka.ComponentUpdateState
import com.mvrk.vrka.resolveAboutUpdateStatus
import com.mvrk.vrka.update.AppReleaseInfo
import com.mvrk.vrka.update.AppUpdateCheckState
import com.mvrk.vrka.update.AppUpdateDownloadState
import com.mvrk.vrka.update.SemanticVersion
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import java.io.File

class AboutUpdateStatusTest {

    private fun release() = AppReleaseInfo(
        tagName = "v5.3.0",
        version = SemanticVersion(5, 3, 0),
        name = "VRKA Android 5.3.0",
        body = "",
        publishedAt = "",
        apkDownloadUrl = "https://example.com/vrka.apk",
        apkFileName = "VRKA-v5.3.0.apk",
        apkSizeBytes = 1024L,
    )

    private fun comp(
        id: String = ComponentUpdateManager.ID_YTDLP,
        checkState: ComponentCheckState = ComponentCheckState.UP_TO_DATE,
        updateState: ComponentUpdateState = ComponentUpdateState.UPDATE_IDLE,
        error: String? = null,
    ) = ComponentStatus(
        id = id,
        name = id,
        installedVersion = "1.0.0",
        latestVersion = "1.1.0",
        checkState = checkState,
        updateState = updateState,
        error = error,
    )

    @Test
    fun priorityRanksAppUpdateFirstAboveComponentUpdatesCheckingAndError() {
        val result = resolveAboutUpdateStatus(
            appUpdateState = AppUpdateCheckState.UpdateAvailable(release()),
            appDownloadState = AppUpdateDownloadState.ReadyToInstall(File("vrka.apk")),
            componentMap = mapOf(
                ComponentUpdateManager.ID_YTDLP to comp(checkState = ComponentCheckState.UPDATE_AVAILABLE),
                ComponentUpdateManager.ID_UBLOCK to comp(
                    id = ComponentUpdateManager.ID_UBLOCK,
                    checkState = ComponentCheckState.CHECK_FAILED,
                    error = "timeout",
                ),
            ),
            batchState = BatchOperationState.CHECKING,
        )
        assertEquals(AboutUpdateSeverity.APP_UPDATE_AVAILABLE, result.severity)
        assertNotNull(result.readyApkFile)
        assertNotNull(result.availableRelease)
    }

    @Test
    fun componentUpdatesRankSecondAboveCheckingAndError() {
        val result = resolveAboutUpdateStatus(
            appUpdateState = AppUpdateCheckState.Error("network"),
            componentMap = mapOf(
                ComponentUpdateManager.ID_YTDLP to comp(checkState = ComponentCheckState.UPDATE_AVAILABLE),
                ComponentUpdateManager.ID_UBLOCK to comp(
                    id = ComponentUpdateManager.ID_UBLOCK,
                    checkState = ComponentCheckState.UPDATE_AVAILABLE,
                ),
            ),
            batchState = BatchOperationState.CHECKING,
        )
        assertEquals(AboutUpdateSeverity.COMPONENT_UPDATES_AVAILABLE, result.severity)
        assertEquals(2, result.componentUpdatesCount)
    }

    @Test
    fun checkingRanksThirdAboveError() {
        val result = resolveAboutUpdateStatus(
            appUpdateState = AppUpdateCheckState.Error("offline"),
            componentMap = mapOf(
                ComponentUpdateManager.ID_YTDLP to comp(checkState = ComponentCheckState.CHECKING),
            ),
            batchState = BatchOperationState.CHECKING,
        )
        assertEquals(AboutUpdateSeverity.CHECKING, result.severity)
    }

    @Test
    fun errorRanksFourthAboveUpToDateAndPropagatesReason() {
        val result = resolveAboutUpdateStatus(
            appUpdateState = AppUpdateCheckState.UpToDate("5.2.0"),
            componentMap = mapOf(
                ComponentUpdateManager.ID_YTDLP to comp(
                    updateState = ComponentUpdateState.UPDATE_FAILED,
                    error = "SHA-256 verification failed",
                ),
            ),
        )
        assertEquals(AboutUpdateSeverity.ERROR, result.severity)
        assertEquals("SHA-256 verification failed", result.errorMessage)
    }

    @Test
    fun settledIdleOrUpToDateResolvesToUpToDate() {
        val result = resolveAboutUpdateStatus(
            appUpdateState = AppUpdateCheckState.Idle,
            componentMap = mapOf(
                ComponentUpdateManager.ID_YTDLP to comp(checkState = ComponentCheckState.CHECK_IDLE),
            ),
        )
        assertEquals(AboutUpdateSeverity.UP_TO_DATE, result.severity)
    }
}
