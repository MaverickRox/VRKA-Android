package com.mvrk.vrka

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.ParcelFileDescriptor
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.mvrk.vrka.engine.MediaAssembly
import com.yausername.ffmpeg.FFmpeg
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Emulator-backed runtime verification for:
 * 1) Extracted 16 KB-aligned libwebp + FFmpeg/FFprobe execution (`libffmpeg.zip.so`).
 * 2) Platform NotificationManager behavior for paused downloads on API 36.
 */
@RunWith(AndroidJUnit4::class)
class FfmpegAndPausedNotificationEmulatorTest {
    private val context: Context
        get() = ApplicationProvider.getApplicationContext()

    @Test
    fun ffmpegInitExtractsRebuiltWebpLibsAndLoadsInArm64Runtime() {
        FFmpeg.getInstance().init(context)

        val usrLib = File(context.noBackupFilesDir, "youtubedl-android/packages/ffmpeg/usr/lib")
        MediaAssembly.fixUsrLibSymlinks(usrLib)
        val expectedSizes = mapOf(
            "libsharpyuv.so" to 20_624L,
            "libwebp.so" to 453_456L,
            "libwebpdecoder.so" to 233_712L,
            "libwebpdemux.so" to 14_280L,
            "libwebpmux.so" to 40_408L,
        )
        // Load dependency-first inside the app's ARM64-translated zygote process so Android's dynamic
        // linker resolves DT_NEEDED edges (libsharpyuv -> libwebp -> libwebpdemux/libwebpmux).
        for ((name, expectedBytes) in expectedSizes) {
            val libFile = File(usrLib, name)
            assertTrue("Expected extracted $name at ${libFile.absolutePath}", libFile.isFile)
            assertEquals("Rebuilt 16 KB $name byte length mismatch", expectedBytes, libFile.length())
            @Suppress("UnsafeDynamicallyLoadedCode")
            System.load(libFile.absolutePath)
        }

        // Subprocess execution on x86_64 emulators hits host binfmt_misc loading ffmpeg's EM_AARCH64 libandroid.so;
        // verify native CLI execution whenever running on true arm64-v8a hardware/emulator.
        val isGenuineArm64Host = android.os.Build.SUPPORTED_ABIS.firstOrNull() == "arm64-v8a"
        if (isGenuineArm64Host) {
            assertEquals("7.1.1", MediaAssembly.probeFfmpegVersion(context))
            assertTrue("FFmpeg should report libx264", MediaAssembly.hasH264Encoder(context))

            val workDir = File(context.cacheDir, "ffmpeg_runtime_test_${System.nanoTime()}").apply { mkdirs() }
            try {
                val ffmpegBin = File(context.applicationInfo.nativeLibraryDir, "libffmpeg.so").absolutePath
                val ffprobeBin = File(context.applicationInfo.nativeLibraryDir, "libffprobe.so").absolutePath
                val webpOut = File(workDir, "sample.webp")
                assertTrue(
                    "FFmpeg libwebp encode should succeed using rebuilt 16 KB libwebp.so",
                    MediaAssembly.executeFfmpeg(
                        command = listOf(
                            ffmpegBin, "-y", "-f", "lavfi", "-i", "color=c=blue:s=32x32:d=0.1",
                            "-frames:v", "1", "-c:v", "libwebp", webpOut.absolutePath,
                        ),
                        context = context,
                    ),
                )
                val probeLines = mutableListOf<String>()
                assertTrue(
                    "ffprobe should decode WebP",
                    MediaAssembly.executeFfmpeg(
                        command = listOf(
                            ffprobeBin, "-v", "error", "-show_entries", "stream=codec_name",
                            "-of", "default=nw=1", webpOut.absolutePath,
                        ),
                        context = context,
                        onOutputLine = { probeLines += it },
                    ),
                )
                assertTrue(probeLines.any { it.trim() == "codec_name=webp" })
            } finally {
                workDir.deleteRecursively()
            }
        }
    }

    @Test
    fun pausedNotificationPostsSingleStaticCardWithoutIndeterminateProgress() {
        grantPostNotifications()
        DownloadNotifications.ensureChannel(context)
        val manager = context.getSystemService(NotificationManager::class.java)
        val pausedJob = DownloadJob(
            id = "emu-paused-card-test",
            request = DownloadRequest(url = "https://example.com/clip.mp4"),
            state = JobState.PAUSED,
            title = "Paused Test Clip",
            progress = 17f,
            downloadedBytes = 17_000_000L,
            reportedTotalBytes = 100_000_000L,
            reportedTotalIsExact = true,
            stateGeneration = 2L,
        )
        val expectedId = notificationIdFor(pausedJob.id)
        try {
            DownloadNotifications.reconcileIdlePausedNotifications(
                rawContext = context,
                jobs = listOf(pausedJob),
            )

            val active = awaitSingleActive(manager, expectedId)
            val notification = active[expectedId]
            assertNotNull(notification)
            assertFalse(
                "Duplicate paused notification ID must never be posted",
                manager.activeNotifications.any { it.id == DownloadNotifications.PAUSED_NOTIFICATION_ID },
            )
            assertFalse(
                "Legacy live alert ID must be cleared when paused offline",
                manager.activeNotifications.any { it.id == PENDING_NOTIFICATION_ID },
            )
            assertEquals(17, notification!!.extras.getInt(Notification.EXTRA_PROGRESS))
            assertEquals(100, notification.extras.getInt(Notification.EXTRA_PROGRESS_MAX))
            assertFalse(
                "Paused notification must not use indeterminate marquee progress",
                notification.extras.getBoolean(Notification.EXTRA_PROGRESS_INDETERMINATE),
            )
            assertTrue(
                "Paused notification should stay silent on refresh",
                notification.flags and Notification.FLAG_ONLY_ALERT_ONCE != 0,
            )
        } finally {
            manager.cancel(expectedId)
            manager.cancel(PENDING_NOTIFICATION_ID)
        }
    }

    private fun awaitSingleActive(
        manager: NotificationManager,
        expectedId: Int,
    ): Map<Int, Notification> {
        val deadline = System.currentTimeMillis() + 3_000L
        while (true) {
            val active = manager.activeNotifications.associate { it.id to it.notification }
            if (expectedId in active) return active
            if (System.currentTimeMillis() > deadline) {
                throw AssertionError("Notification $expectedId did not appear; got ${active.keys}")
            }
            Thread.sleep(25L)
        }
    }

    private fun grantPostNotifications() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        val permission = Manifest.permission.POST_NOTIFICATIONS
        if (context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED) return
        val descriptor = InstrumentationRegistry.getInstrumentation().uiAutomation
            .executeShellCommand("pm grant ${context.packageName} $permission")
        ParcelFileDescriptor.AutoCloseInputStream(descriptor).use { it.readBytes() }
    }
}
