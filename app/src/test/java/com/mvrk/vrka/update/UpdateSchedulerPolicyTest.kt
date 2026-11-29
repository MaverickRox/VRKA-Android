package com.mvrk.vrka.update

import android.content.Context
import androidx.work.NetworkType
import androidx.test.core.app.ApplicationProvider
import com.mvrk.vrka.SettingsRepository
import com.mvrk.vrka.UpdateCheckFrequency
import com.mvrk.vrka.UpdateCheckSchedulePolicy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class UpdateSchedulerPolicyTest {

    @Test
    fun automaticCheckRespectsEveryLaunchDailyWeeklyAndManualOnlyModes() {
        val now = 2_000_000_000_000L
        val oneHourMs = 3_600_000L
        val oneHourAgo = now - oneHourMs
        val twentyFiveHoursAgo = now - UpdateCheckSchedulePolicy.DAY_MILLIS - oneHourMs
        val eightDaysAgo = now - UpdateCheckSchedulePolicy.WEEK_MILLIS - UpdateCheckSchedulePolicy.DAY_MILLIS

        // EVERY_LAUNCH: runs once per launch even if last check was recent, then skips same launch unless manual
        assertTrue(UpdateCheckSchedulePolicy.shouldRunAutomaticCheck(UpdateCheckFrequency.EVERY_LAUNCH, oneHourAgo, now, checkedThisLaunch = false))
        assertFalse(UpdateCheckSchedulePolicy.shouldRunAutomaticCheck(UpdateCheckFrequency.EVERY_LAUNCH, oneHourAgo, now, checkedThisLaunch = true))
        assertFalse(AppUpdateManager.shouldSkipAutomaticCheck(isManual = false, lastCheckMillis = oneHourAgo, nowMillis = now, frequency = UpdateCheckFrequency.EVERY_LAUNCH, checkedThisLaunch = false))
        assertTrue(AppUpdateManager.shouldSkipAutomaticCheck(isManual = false, lastCheckMillis = oneHourAgo, nowMillis = now, frequency = UpdateCheckFrequency.EVERY_LAUNCH, checkedThisLaunch = true))

        // DAILY: skips <24h, runs >=24h
        assertFalse(UpdateCheckSchedulePolicy.shouldRunAutomaticCheck(UpdateCheckFrequency.DAILY, oneHourAgo, now, checkedThisLaunch = false))
        assertTrue(UpdateCheckSchedulePolicy.shouldRunAutomaticCheck(UpdateCheckFrequency.DAILY, twentyFiveHoursAgo, now, checkedThisLaunch = false))
        assertTrue(AppUpdateManager.shouldSkipAutomaticCheck(isManual = false, lastCheckMillis = oneHourAgo, nowMillis = now, frequency = UpdateCheckFrequency.DAILY))
        assertFalse(AppUpdateManager.shouldSkipAutomaticCheck(isManual = false, lastCheckMillis = twentyFiveHoursAgo, nowMillis = now, frequency = UpdateCheckFrequency.DAILY))

        // WEEKLY: skips <7d, runs >=7d
        assertFalse(UpdateCheckSchedulePolicy.shouldRunAutomaticCheck(UpdateCheckFrequency.WEEKLY, twentyFiveHoursAgo, now, checkedThisLaunch = false))
        assertTrue(UpdateCheckSchedulePolicy.shouldRunAutomaticCheck(UpdateCheckFrequency.WEEKLY, eightDaysAgo, now, checkedThisLaunch = false))
        assertTrue(AppUpdateManager.shouldSkipAutomaticCheck(isManual = false, lastCheckMillis = twentyFiveHoursAgo, nowMillis = now, frequency = UpdateCheckFrequency.WEEKLY))
        assertFalse(AppUpdateManager.shouldSkipAutomaticCheck(isManual = false, lastCheckMillis = eightDaysAgo, nowMillis = now, frequency = UpdateCheckFrequency.WEEKLY))

        // MANUAL_ONLY: always skips automatic check, never skips explicit manual check
        assertFalse(UpdateCheckSchedulePolicy.shouldRunAutomaticCheck(UpdateCheckFrequency.MANUAL_ONLY, 0L, now, checkedThisLaunch = false))
        assertTrue(AppUpdateManager.shouldSkipAutomaticCheck(isManual = false, lastCheckMillis = 0L, nowMillis = now, frequency = UpdateCheckFrequency.MANUAL_ONLY))
        assertFalse(AppUpdateManager.shouldSkipAutomaticCheck(isManual = true, lastCheckMillis = now, nowMillis = now, frequency = UpdateCheckFrequency.MANUAL_ONLY))
    }

    @Test
    fun laterSnoozeSuppressionRespectsWindowSignatureChangeAndFrequency() {
        val now = 2_000_000_000_000L
        val sigA = "yt-dlp:2026.02.14"
        val sigB = "yt-dlp:2026.02.20"

        // Same pending signature within 24h is snoozed under DAILY and WEEKLY
        assertFalse(UpdateCheckSchedulePolicy.shouldShowStartupDialog(UpdateCheckFrequency.DAILY, now - 3_600_000L, sigA, sigA, now))
        assertFalse(UpdateCheckSchedulePolicy.shouldShowStartupDialog(UpdateCheckFrequency.WEEKLY, now - 3_600_000L, sigA, sigA, now))

        // Newer pending release bypasses snooze immediately
        assertTrue(UpdateCheckSchedulePolicy.shouldShowStartupDialog(UpdateCheckFrequency.DAILY, now - 3_600_000L, sigA, sigB, now))

        // Once snooze window expires (>=24h), dialog returns
        assertTrue(UpdateCheckSchedulePolicy.shouldShowStartupDialog(UpdateCheckFrequency.DAILY, now - UpdateCheckSchedulePolicy.DAY_MILLIS - 1L, sigA, sigA, now))

        // EVERY_LAUNCH ignores 24h snooze on relaunch; MANUAL_ONLY always suppresses auto popup
        assertTrue(UpdateCheckSchedulePolicy.shouldShowStartupDialog(UpdateCheckFrequency.EVERY_LAUNCH, now - 1_000L, sigA, sigA, now))
        assertFalse(UpdateCheckSchedulePolicy.shouldShowStartupDialog(UpdateCheckFrequency.MANUAL_ONLY, 0L, "", sigA, now))
    }

    @Test
    fun wifiOnlyPreferenceSwitchesWorkRequestNetworkConstraintToUnmetered() {
        val release = AppReleaseInfo(
            tagName = "v5.2.0",
            version = SemanticVersion(5, 2, 0),
            name = "VRKA Android 5.2.0",
            body = "",
            publishedAt = "2026-10-05T00:00:00Z",
            apkDownloadUrl = "https://github.com/MaverickRox/VRKA-Android/releases/download/v5.2.0/VRKA-Android-v5.2.0.apk",
            apkFileName = "VRKA-Android-v5.2.0.apk",
            apkSizeBytes = 1024L,
            apkSha256 = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef",
        )

        val anyNetworkReq = AppUpdateDownloadPolicy.createWorkRequest(release, wifiOnly = false)
        val unmeteredReq = AppUpdateDownloadPolicy.createWorkRequest(release, wifiOnly = true)

        assertEquals(NetworkType.CONNECTED, readNetworkType(anyNetworkReq))
        assertEquals(NetworkType.UNMETERED, readNetworkType(unmeteredReq))
    }

    @Test
    fun repositoryPersistsUpdateCheckFrequencyAndWifiOnlyFlag() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val repo = SettingsRepository(context, scope)
            repo.setUpdateCheckFrequency(UpdateCheckFrequency.WEEKLY)
            repo.setUpdateWifiOnly(true)
            val saved = repo.awaitLatest()
            assertEquals(UpdateCheckFrequency.WEEKLY, saved.updateCheckFrequency)
            assertTrue(saved.updateWifiOnly)

            repo.setUpdateCheckFrequency(UpdateCheckFrequency.MANUAL_ONLY)
            repo.setUpdateWifiOnly(false)
            val updated = repo.awaitLatest()
            assertEquals(UpdateCheckFrequency.MANUAL_ONLY, updated.updateCheckFrequency)
            assertFalse(updated.updateWifiOnly)
        } finally {
            scope.cancel()
        }
    }

    private fun readNetworkType(request: androidx.work.OneTimeWorkRequest): NetworkType {
        val workSpec = fieldValue(request, "workSpec")!!
        val constraints = fieldValue(workSpec, "constraints")!!
        return constraints.javaClass.getMethod("getRequiredNetworkType").invoke(constraints) as NetworkType
    }

    private fun fieldValue(target: Any, name: String): Any? =
        generateSequence<Class<*>>(target.javaClass) { it.superclass }
            .mapNotNull { cls -> runCatching { cls.getDeclaredField(name) }.getOrNull() }
            .first()
            .apply { isAccessible = true }
            .get(target)
}
