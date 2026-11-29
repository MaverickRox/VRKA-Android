package com.mvrk.vrka

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class CustomCommandTemplatesTest {
    @Test
    fun h264CompatibilityModeIsOffByDefault() {
        assertFalse(AppSettings().h264CompatibilityMode)
    }

    @Test
    fun quotedArgumentParsingPreservesEachTokenWithoutShellExpansion() {
        val parsed = CustomCommandPolicy.parseArgumentLine(
            "--limit-rate \"2 MB/s\" --add-header 'X-Test: a b' --add-header \"X-Escaped: hello \\\"world\\\"\" --retries 3\\ 0",
        )
        assertEquals(
            listOf("--limit-rate", "2 MB/s", "--add-header", "X-Test: a b", "--add-header", "X-Escaped: hello \"world\"", "--retries", "3 0"),
            parsed,
        )
    }

    @Test
    fun unmatchedQuotesAndIncompleteEscapesAreRejected() {
        assertEquals(
            "Template contains an unmatched quote.",
            org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
                CustomCommandPolicy.parseArgumentLine("--limit-rate \"2M")
            }.message,
        )
        assertEquals(
            "Template ends with an incomplete escape.",
            org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
                CustomCommandPolicy.parseArgumentLine("--limit-rate 2M\\")
            }.message,
        )
    }

    @Test
    fun shellExecutionAndOutputPathOptionsAreBlocked() {
        assertNotNull(CustomCommandPolicy.validateTemplate("Unsafe", listOf("--exec", "echo pwned")))
        assertNotNull(CustomCommandPolicy.validateTemplate("Unsafe", listOf("--EXEC", "echo pwned")))
        assertNotNull(CustomCommandPolicy.validateTemplate("Unsafe", listOf("--exec=after_move:whoami")))
        assertNotNull(CustomCommandPolicy.validateTemplate("Unsafe", listOf("-o", "/sdcard/out.mp4")))
        assertNotNull(CustomCommandPolicy.validateTemplate("Unsafe", listOf("-P", "/sdcard")))
        assertNotNull(CustomCommandPolicy.validateTemplate("Unsafe", listOf("--external-downloader", "curl")))
        assertNotNull(CustomCommandPolicy.validateTemplate("Unsafe", listOf("--downloader", "curl")))
        assertNotNull(CustomCommandPolicy.validateTemplate("Unsafe", listOf("--Downloader=aria2c")))
        assertNotNull(CustomCommandPolicy.validateTemplate("Unsafe", listOf("--config", "/tmp/config")))
        assertNotNull(CustomCommandPolicy.validateTemplate("Unsafe", listOf("--Config-Locations", "/tmp/config")))
        assertNotNull(CustomCommandPolicy.validateTemplate("Unsafe", listOf("--proxy", "http://127.0.0.1:8080")))
        assertNotNull(CustomCommandPolicy.validateTemplate("Unsafe", listOf("--netrc")))
        assertNotNull(CustomCommandPolicy.validateTemplate("Unsafe", listOf("--no-check-certificates")))
        assertNotNull(CustomCommandPolicy.validateTemplate("Unsafe", listOf("--prefer-insecure")))
        assertNotNull(CustomCommandPolicy.validateTemplate("Unsafe", listOf("--add-header", "Authorization:Bearer secret")))
        assertNotNull(CustomCommandPolicy.validateTemplate("Unsafe", listOf("--add-headers", "Authorization:Bearer secret")))
        assertNotNull(CustomCommandPolicy.validateTemplate("Unsafe", listOf("--add-header", "X-Device-Token:secret")))
        assertNull(CustomCommandPolicy.validateTemplate("Safe", listOf("--limit-rate", "2M")))
        assertNotNull(CustomCommandPolicy.validateTemplate("Unsafe", listOf("--add-header", "Cookie:session=abc")))
        assertNotNull(CustomCommandPolicy.validateTemplate("Unsafe", listOf("--add-header=Cookie:session=abc")))
        assertNull(CustomCommandPolicy.validateTemplate("Safe", listOf("--add-header", "X-Requested-With:VRKA")))
        assertNull(CustomCommandPolicy.starterTemplate().validationError())
    }

    @Test
    fun optparsePrefixAbbreviationsAndUnlistedFlagsAreRejected() {
        val bypassAttempts = listOf(
            listOf("--no-check-c"),
            listOf("--prefer-i"),
            listOf("--pat=/somewhere"),
            listOf("--postprocessor=ffmpeg:-version"),
            listOf("--update"),
            listOf("--update-to=owner/repo@tag"),
            listOf("-a/path/to/file"),
            listOf("--plugin-dirs=/tmp/plug"),
            listOf("--plugin-d=/tmp/plug"),
            listOf("--write-t"),
            listOf("--write-s"),
            listOf("--no-u"),
            listOf("--outp=/tmp/out"),
            listOf("-P/tmp"),
            listOf("-fbest"),
            listOf("--Limit-Rate", "2M"),
            listOf("--no-playlist=true"),
            listOf("--concurrent-fragments", "999"),
            listOf("--audio-format", "exe"),
            listOf("--referer", "javascript:alert(1)"),
        )
        bypassAttempts.forEach { args ->
            assertNotNull("Expected rejection for $args", CustomCommandPolicy.validateTemplate("Bypass", args))
            assertTrue("Expected empty filter result for $args", CustomCommandPolicy.filterCustomArguments(args).isEmpty())
        }
    }

    @Test
    fun programmaticPrefixesOfDangerousOptionsAreAlwaysRejected() {
        val dangerousOptions = listOf(
            "--no-check-certificates",
            "--prefer-insecure",
            "--paths",
            "--output",
            "--postprocessor-args",
            "--exec",
            "--exec-before-download",
            "--external-downloader",
            "--downloader",
            "--config-locations",
            "--plugin-dirs",
            "--load-info-json",
            "--batch-file",
            "--cookies",
            "--cookies-from-browser",
            "--netrc",
            "--netrc-cmd",
            "--cache-dir",
            "--proxy",
            "--update",
            "--update-to",
            "--write-pages",
            "--enable-file-urls",
        )
        dangerousOptions.forEach { fullFlag ->
            for (len in 3..fullFlag.length) {
                val prefix = fullFlag.substring(0, len)
                assertNotNull(
                    "Prefix $prefix of $fullFlag must be rejected",
                    CustomCommandPolicy.validateTemplate("Prefix", listOf(prefix)),
                )
                assertTrue(
                    "Prefix $prefix of $fullFlag must be filtered",
                    CustomCommandPolicy.filterCustomArguments(listOf(prefix, "val")).isEmpty(),
                )
            }
        }
    }

    @Test
    fun templateCannotAppendAnotherPositionalUrl() {
        assertNotNull(CustomCommandPolicy.validateTemplate("Unsafe", listOf("--no-playlist", "https://other.example/video")))
        assertNotNull(CustomCommandPolicy.validateTemplate("Unsafe", listOf("--limit-rate")))
    }

    @Test
    fun externalUrlIsValidatedAsOneHttpArgumentEvenWhenItContainsOptionText() {
        val signedUrl = "https://cdn.example/video?next=--exec%20touch"
        assertTrue(CustomCommandPolicy.isHttpUrl(signedUrl))
        assertFalse(CustomCommandPolicy.isHttpUrl("https://cdn.example/video --exec whoami"))
        assertFalse(CustomCommandPolicy.isHttpUrl("file:///tmp/video"))
        assertFalse(CustomCommandPolicy.isHttpUrl("https://user:pass@cdn.example/video"))
    }

    @Test
    fun deletingSelectedTemplateSelectsRemainingTemplateAndLastDeleteRestoresStarter() {
        val first = YtDlpCommandTemplate(id = "first", name = "First", arguments = listOf("--no-playlist"))
        val second = YtDlpCommandTemplate(id = "second", name = "Second", arguments = listOf("--limit-rate", "2M"))

        val afterDelete = CustomCommandPolicy.deleteTemplate(
            templates = listOf(first, second),
            selectedTemplateId = "first",
            deleteTemplateId = "first",
        )
        assertEquals(listOf(second), afterDelete.templates)
        assertEquals("second", afterDelete.selectedTemplateId)

        val afterLastDelete = CustomCommandPolicy.deleteTemplate(
            templates = listOf(second),
            selectedTemplateId = "second",
            deleteTemplateId = "second",
        )
        assertEquals(listOf(CustomCommandPolicy.starterTemplate()), afterLastDelete.templates)
        assertEquals(CustomCommandPolicy.starterTemplate().id, afterLastDelete.selectedTemplateId)
    }

    @Test
    fun internalInfoJsonOptionsAllowedInsideStagingWhileUserTemplatesRemainBlocked() {
        val stagingDir = File.createTempFile("vrka_cmd_stage_", "").let { tmp ->
            tmp.delete()
            tmp.apply { mkdirs() }
        }
        try {
            val infoFile = File(stagingDir, "media.info.json")
            val userTemplateError = CustomCommandPolicy.validateTemplate(
                name = "Bad",
                arguments = listOf("--load-info-json", infoFile.absolutePath),
            )
            assertTrue("User templates must still reject --load-info-json", userTemplateError != null)

            val writeError = CustomCommandPolicy.validateTemplate(
                name = "BadWrite",
                arguments = listOf("--write-info-json"),
            )
            assertTrue("User templates must reject --write-info-json", writeError != null)

            val internalArgv = listOf(
                "--ignore-config",
                "--no-update",
                "--write-info-json",
                "--load-info-json",
                infoFile.absolutePath,
                "-o",
                File(stagingDir, "media.%(ext)s").absolutePath,
                "https://example.com/watch",
            )
            val assembledError = CustomCommandPolicy.validateAssembledCommand(
                argv = internalArgv,
                expectedUrls = listOf("https://example.com/watch"),
                expectedStagingDirectory = stagingDir,
            )
            assertEquals(null, assembledError)

            val escapedArgv = listOf(
                "--ignore-config",
                "--no-update",
                "--load-info-json",
                File(stagingDir.parentFile, "outside.info.json").absolutePath,
                "-o",
                File(stagingDir, "media.%(ext)s").absolutePath,
                "https://example.com/watch",
            )
            assertTrue(
                "Path outside staging for --load-info-json must be rejected",
                CustomCommandPolicy.validateAssembledCommand(
                    argv = escapedArgv,
                    expectedUrls = listOf("https://example.com/watch"),
                    expectedStagingDirectory = stagingDir,
                ) != null,
            )
        } finally {
            stagingDir.deleteRecursively()
        }
    }
}
