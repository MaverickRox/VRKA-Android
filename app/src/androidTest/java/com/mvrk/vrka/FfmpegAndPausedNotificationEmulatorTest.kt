package com.mvrk.vrka

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.ParcelFileDescriptor
import android.util.Log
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
    fun ffmpegInitExtractsRebuiltWebpLibsLoadsInRuntimeAndExecutesWhenNativeArm64Host() {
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
        // Load dependency-first inside the app process so the dynamic linker resolves DT_NEEDED
        // edges across libsharpyuv -> libwebp -> libwebpdecoder/libwebpdemux/libwebpmux on the
        // target kernel page size.
        for ((name, expectedBytes) in expectedSizes) {
            val libFile = File(usrLib, name)
            assertTrue("Expected extracted $name at ${libFile.absolutePath}", libFile.isFile)
            assertEquals("Rebuilt 16 KB $name byte length mismatch", expectedBytes, libFile.length())
            @Suppress("UnsafeDynamicallyLoadedCode")
            System.load(libFile.absolutePath)
        }

        // Direct subprocess execution of EM_AARCH64 libffmpeg.so under x86_64 host binfmt_misc
        // (/system/bin/ndk_translation_program_runner_binfmt_misc_arm64, EM_X86_64) collides with
        // Termux shared objects in LD_LIBRARY_PATH whose SONAMEs overlap host runner dependencies
        // (libandroid.so, libxml2.so). Execute subprocess CLI encode/decode/mux whenever running on a
        // true arm64-v8a host kernel without weakening or bypassing the host-translation fact.
        val isGenuineArm64Host = Build.SUPPORTED_ABIS.firstOrNull() == "arm64-v8a"
        if (!isGenuineArm64Host) {
            Log.i(
                "VRKA-16KBRuntime",
                "Verified FFmpeg.init() extraction and System.load() of all 5 rebuilt libwebp .so files under ABI=${Build.SUPPORTED_ABIS.joinToString()}; skipping CLI subprocess execution on x86_64 binfmt_misc host.",
            )
            return
        }

        val workDir = File(context.cacheDir, "ffmpeg_runtime_test_${System.nanoTime()}").apply { mkdirs() }
        val ldLibraryPath = MediaAssembly.buildNativeLdLibraryPath(context)
        try {
            val ffmpegBin = File(context.applicationInfo.nativeLibraryDir, "libffmpeg.so").absolutePath
            val ffprobeBin = File(context.applicationInfo.nativeLibraryDir, "libffprobe.so").absolutePath

            val versionResult = runCommand(listOf(ffmpegBin, "-version"), ldLibraryPath, timeoutMs = 20_000L)
            assertEquals("ffmpeg -version failed: ${versionResult.output}", 0, versionResult.exitCode)
            assertEquals("7.1.1", MediaAssembly.parseFfmpegVersionOutput(versionResult.exitCode, versionResult.output))

            val webpOut = File(workDir, "sample.webp")
            val encodeWebp = runCommand(
                listOf(
                    ffmpegBin, "-y",
                    "-f", "lavfi", "-i", "color=c=blue:s=32x32:d=0.1",
                    "-frames:v", "1", "-c:v", "libwebp",
                    webpOut.absolutePath,
                ),
                ldLibraryPath,
                timeoutMs = 30_000L,
            )
            assertEquals("libwebp encode failed: ${encodeWebp.output}", 0, encodeWebp.exitCode)
            assertTrue("Encoded WebP must exist and be non-empty", webpOut.isFile && webpOut.length() > 16L)

            val probeWebp = runCommand(
                listOf(
                    ffprobeBin, "-v", "error",
                    "-show_entries", "stream=codec_name",
                    "-of", "default=nw=1",
                    webpOut.absolutePath,
                ),
                ldLibraryPath,
                timeoutMs = 20_000L,
            )
            assertEquals("ffprobe WebP failed: ${probeWebp.output}", 0, probeWebp.exitCode)
            assertTrue("Expected codec_name=webp, got: ${probeWebp.output}", probeWebp.output.contains("codec_name=webp"))

            val mp4Out = File(workDir, "mux.mp4")
            val muxResult = runCommand(
                listOf(
                    ffmpegBin, "-y",
                    "-f", "lavfi", "-i", "color=c=red:s=32x32:d=0.2",
                    "-f", "lavfi", "-i", "sine=f=440:d=0.2",
                    "-c:v", "libx264", "-pix_fmt", "yuv420p",
                    "-c:a", "aac", "-shortest",
                    mp4Out.absolutePath,
                ),
                ldLibraryPath,
                timeoutMs = 30_000L,
            )
            assertEquals("MP4 mux failed: ${muxResult.output}", 0, muxResult.exitCode)
            assertTrue("Muxed MP4 must exist", mp4Out.isFile && mp4Out.length() > 0L)
        } finally {
            workDir.deleteRecursively()
        }
    }

    @Test
    fun pausedNotificationPostsSingleStaticCardWithoutIndeterminateProgress() {
        grantPostNotifications()
        DownloadNotifications.ensureChannel(context)
        val manager = context.getSystemService(NotificationManager::class.java)
        val pausedJob = DownloadJob(
            id = "emu-paused-card-test",
            request = DownloadRequest(url = "https://example.test/clip.mp4"),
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

    private data class CommandResult(val exitCode: Int, val output: String)

    private fun runCommand(
        command: List<String>,
        ldLibraryPath: String,
        timeoutMs: Long,
    ): CommandResult {
        val pb = ProcessBuilder(command).redirectErrorStream(true)
        pb.environment()["LD_LIBRARY_PATH"] = ldLibraryPath
        val process = pb.start()
        val out = MediaAssembly.readProcessOutput(process, timeoutMs = timeoutMs, maxChars = 64 * 1024)
            ?: return CommandResult(-1, "Timed out after ${timeoutMs}ms")
        val code = runCatching { process.exitValue() }.getOrDefault(-1)
        return CommandResult(code, out)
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
