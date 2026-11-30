package com.mvrk.vrka

import android.app.NotificationManager
import android.content.Context
import android.view.View
import androidx.test.core.app.ApplicationProvider
import com.mvrk.vrka.engine.UnifiedProgressSnapshot
import com.mvrk.vrka.update.AppUpdateNotificationFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Locale

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LocaleSwitchingRegressionTest {

    @Test
    fun switchingArabicThenSystemDefaultDoesNotMutateJvmDefaultOrLeakArabic() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val originalDefault = Locale.getDefault()
        try {
            Locale.setDefault(Locale.US)
            LocaleHelper.setAppLanguage(base, "")

            // Switch to Arabic
            LocaleHelper.setAppLanguage(base, "ar")
            assertEquals("Locale.setDefault must stay untouched", Locale.US, Locale.getDefault())
            val arCtx = LocaleHelper.localizedContext(base)
            assertEquals(View.LAYOUT_DIRECTION_RTL, arCtx.resources.configuration.layoutDirection)
            assertEquals("الآن", formatRelativeTime(arCtx, 100_000L, 110_000L))
            val arChannel = arCtx.getSystemService(NotificationManager::class.java)
                ?.getNotificationChannel(DownloadNotifications.CHANNEL_ID)
            assertEquals(arCtx.getString(R.string.notification_channel_active_downloads), arChannel?.name?.toString())
            val arUpdateChannel = arCtx.getSystemService(NotificationManager::class.java)
                ?.getNotificationChannel(AppUpdateNotificationFactory.CHANNEL_ID)
            assertEquals(arCtx.getString(R.string.app_update_notification_channel), arUpdateChannel?.name?.toString())

            // Revert back to System default ("")
            LocaleHelper.setAppLanguage(base, "")
            assertEquals("Locale.setDefault must remain untouched", Locale.US, Locale.getDefault())
            val sysCtx = LocaleHelper.localizedContext(base)
            assertEquals(View.LAYOUT_DIRECTION_LTR, sysCtx.resources.configuration.layoutDirection)
            assertEquals("Just now", formatRelativeTime(sysCtx, 100_000L, 110_000L))
            val fiveMinSys = formatRelativeTime(sysCtx, 100_000L, 100_000L + 5 * 60_000L)
            assertFalse("Relative time must not stay in Arabic after reverting: $fiveMinSys", fiveMinSys.contains("د"))
            val sysChannel = sysCtx.getSystemService(NotificationManager::class.java)
                ?.getNotificationChannel(DownloadNotifications.CHANNEL_ID)
            assertEquals("Active downloads", sysChannel?.name?.toString())

            // Cycle back ar -> en explicitly
            LocaleHelper.setAppLanguage(base, "ar")
            val ar2Ctx = LocaleHelper.localizedContext(base)
            assertEquals("الآن", formatRelativeTime(ar2Ctx, 100_000L, 110_000L))

            LocaleHelper.setAppLanguage(base, "en")
            val enCtx = LocaleHelper.localizedContext(base)
            assertEquals("Just now", formatRelativeTime(enCtx, 100_000L, 110_000L))
            assertEquals("2.5 MB/s", UnifiedProgressSnapshot.formatSpeed(2_621_440L, LocaleHelper.activeLocale(enCtx)))
        } finally {
            LocaleHelper.setAppLanguage(base, "")
            Locale.setDefault(originalDefault)
        }
    }

    @Test
    fun persistedResumeSummaryAndComponentStatusFollowActiveLocale() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        try {
            LocaleHelper.setAppLanguage(base, "ar")
            val arCtx = LocaleHelper.localizedContext(base)
            val arSummary = ResumeFailureFormatter.localizeSummary(arCtx, "Expired link")
            assertNotEquals("Expired link", arSummary)

            val compStatus = ComponentStatus(
                id = ComponentUpdateManager.ID_YTDLP,
                name = "yt-dlp",
                installedVersion = "2026.11.23",
                latestVersion = "2026.11.23",
                checkState = ComponentCheckState.UP_TO_DATE,
                message = "Up to date (v2026.11.23)",
            )
            val arSecondary = ComponentStatusPresentation.from(arCtx, compStatus).secondaryText.orEmpty()
            assertFalse("Component secondary text must not retain English 'Up to date': $arSecondary", arSecondary.startsWith("Up to date"))

            LocaleHelper.setAppLanguage(base, "en")
            val enCtx = LocaleHelper.localizedContext(base)
            assertEquals("Expired link", ResumeFailureFormatter.localizeSummary(enCtx, "Expired link"))
            val enSecondary = ComponentStatusPresentation.from(enCtx, compStatus).secondaryText.orEmpty()
            assertTrue(enSecondary.startsWith("Up to date"))

            val job = DownloadJob(
                id = "job-1",
                request = DownloadRequest(url = "https://example.com/v"),
                state = JobState.DONE,
                actualFinalFileBytes = 5_242_880L,
            )
            val labelEn = downloadSizeLabel(enCtx, job)
            assertTrue(labelEn?.contains("5.0 MiB") == true)
        } finally {
            LocaleHelper.setAppLanguage(base, "")
        }
    }
}
