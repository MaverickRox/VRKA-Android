package com.mvrk.vrka

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class BrowserSubsystemStatusTest {

    @Test
    fun freshInstallReportsBundledAndReadyNeverIdle() {
        assertEquals(BrowserSubsystemState.BUNDLED, BrowserSubsystemStatus.engine(runtimeStarted = false))
        assertEquals(
            BrowserSubsystemState.READY,
            BrowserSubsystemStatus.adBlocker(active = false, installedVersion = "1.60.0"),
        )
        assertEquals(
            BrowserSubsystemState.READY,
            BrowserSubsystemStatus.mediaDetection(active = false, bundled = true),
        )
    }

    @Test
    fun activeFallbackReportsActiveOnlyFromRuntimeSignals() {
        assertEquals(BrowserSubsystemState.ACTIVE, BrowserSubsystemStatus.engine(runtimeStarted = true))
        assertEquals(
            BrowserSubsystemState.ACTIVE,
            BrowserSubsystemStatus.adBlocker(active = true, installedVersion = "1.60.0"),
        )
        assertEquals(
            BrowserSubsystemState.ACTIVE,
            BrowserSubsystemStatus.mediaDetection(active = true, bundled = true),
        )
    }

    @Test
    fun artifactPresenceAloneIsNeverActive() {
        assertNotEquals(
            BrowserSubsystemState.ACTIVE,
            BrowserSubsystemStatus.adBlocker(active = false, installedVersion = "1.60.0"),
        )
        assertNotEquals(
            BrowserSubsystemState.ACTIVE,
            BrowserSubsystemStatus.mediaDetection(active = false, bundled = true),
        )
        assertNotEquals(BrowserSubsystemState.ACTIVE, BrowserSubsystemStatus.engine(runtimeStarted = false))
    }

    @Test
    fun adBlockerMapsComponentUpdateAndFailureStates() {
        val base = ComponentStatus(
            id = ComponentUpdateManager.ID_UBLOCK,
            name = "uBlock Origin",
            installedVersion = "1.60.0",
        )
        assertEquals(
            BrowserSubsystemState.UPDATING,
            BrowserSubsystemStatus.adBlocker(
                active = false,
                installedVersion = "1.60.0",
                componentStatus = base.copy(updateState = ComponentUpdateState.DOWNLOADING),
            ),
        )
        assertEquals(
            BrowserSubsystemState.UPDATE_AVAILABLE,
            BrowserSubsystemStatus.adBlocker(
                active = false,
                installedVersion = "1.60.0",
                componentStatus = base.copy(
                    latestVersion = "1.61.0",
                    checkState = ComponentCheckState.UPDATE_AVAILABLE,
                ),
            ),
        )
        assertEquals(
            BrowserSubsystemState.FAILED,
            BrowserSubsystemStatus.adBlocker(
                active = true,
                installedVersion = "1.60.0",
                componentStatus = base.copy(
                    updateState = ComponentUpdateState.UPDATE_FAILED,
                    error = "Checksum mismatch",
                ),
            ),
        )
    }

    @Test
    fun missingOrUnknownArtifactsAreFailedAndShortGeckoVersionStripsBuildDate() {
        assertEquals(
            BrowserSubsystemState.FAILED,
            BrowserSubsystemStatus.adBlocker(active = false, installedVersion = ""),
        )
        assertEquals(
            BrowserSubsystemState.FAILED,
            BrowserSubsystemStatus.adBlocker(active = false, installedVersion = "Unknown"),
        )
        assertEquals(
            BrowserSubsystemState.FAILED,
            BrowserSubsystemStatus.adBlocker(active = false, installedVersion = null),
        )
        assertEquals(
            BrowserSubsystemState.FAILED,
            BrowserSubsystemStatus.mediaDetection(active = false, bundled = false),
        )
        assertEquals("161.0", BrowserSubsystemStatus.shortGeckoVersion("161.0.20260401123456"))
        assertEquals("161.0", BrowserSubsystemStatus.shortGeckoVersion("161.0"))
    }
}
