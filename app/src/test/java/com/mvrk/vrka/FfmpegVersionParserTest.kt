package com.mvrk.vrka

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.mvrk.vrka.engine.MediaAssembly
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class FfmpegVersionParserTest {

    @Test
    fun `parser rejects Android linker error messages such as CANNOT LINK EXECUTABLE`() {
        val linkerError = """CANNOT LINK EXECUTABLE "/data/app/.../libffmpeg.so": library "libavcodec.so" not found"""
        assertNull(MediaAssembly.parseFfmpegVersionOutput(exitCode = 1, output = linkerError))
        assertNull(MediaAssembly.parseFfmpegVersionOutput(exitCode = 0, output = linkerError))
        assertNull(MediaAssembly.parseFfmpegVersionOutput(exitCode = 1, output = "ffmpeg version 7.1.1 Copyright"))
    }

    @Test
    fun `parser accepts standard and n-prefixed FFmpeg versions`() {
        assertEquals(
            "7.1.1",
            MediaAssembly.parseFfmpegVersionOutput(
                exitCode = 0,
                output = "ffmpeg version 7.1.1 Copyright (c) 2000-2024 the FFmpeg developers\nbuilt with Android NDK",
            ),
        )
        assertEquals(
            "7.1.1",
            MediaAssembly.parseFfmpegVersionOutput(
                exitCode = 0,
                output = "ffmpeg version n7.1.1-14-gabcdef12 Copyright (c) 2000-2024 the FFmpeg developers",
            ),
        )
        assertEquals(
            "7.1",
            MediaAssembly.parseFfmpegVersionOutput(
                exitCode = 0,
                output = "ffmpeg version 7.1 Copyright",
            ),
        )
    }

    @Test
    fun `empty output or unavailable probe falls back cleanly to BuildConfig constant`() {
        assertNull(MediaAssembly.parseFfmpegVersionOutput(exitCode = 0, output = ""))
        assertNull(MediaAssembly.parseFfmpegVersionOutput(exitCode = 0, output = "   \n "))

        val app = ApplicationProvider.getApplicationContext<Application>()
        assertEquals(BuildConfig.FFMPEG_VERSION, MediaAssembly.ffmpegVersion(app))
        assertEquals("7.1.1", BuildConfig.FFMPEG_VERSION)
    }

    @Test
    fun `component version validator rejects raw error text across component rows`() {
        assertNull(ComponentStatusPresentation.validateNumericVersion("CANNOT LINK EXECUTABLE"))
        assertNull(ComponentStatusPresentation.validateNumericVersion("Error: failed"))
        assertNull(ComponentStatusPresentation.validateNumericVersion("Unknown"))
        assertNull(ComponentStatusPresentation.validateNumericVersion(""))
        assertEquals("2026.11.23", ComponentStatusPresentation.validateNumericVersion("yt-dlp 2026.11.23"))
        assertEquals("1.74.0", ComponentStatusPresentation.validateNumericVersion("v1.74.0"))
        assertEquals("161.0.20261118180411", ComponentStatusPresentation.validateNumericVersion("161.0.20261118180411"))
        assertEquals("7.1.1", ComponentStatusPresentation.validateNumericVersion("7.1.1"))
    }
}
