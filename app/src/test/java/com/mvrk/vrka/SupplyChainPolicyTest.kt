package com.mvrk.vrka

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.security.MessageDigest

/**
 * Source-controlled supply-chain and release-documentation guards. These tests inspect the
 * repository that produces the build; they do not contact the network or access signing keys.
 */
class SupplyChainPolicyTest {

    private fun root(): File {
        var dir = File(requireNotNull(System.getProperty("user.dir"))).absoluteFile
        while (true) {
            if (File(dir, "settings.gradle.kts").isFile) return dir
            dir = dir.parentFile ?: error("Could not locate repository root")
        }
    }

    private fun text(path: String): String = File(root(), path).readText(Charsets.UTF_8)

    private fun sha256(file: File): String =
        MessageDigest.getInstance("SHA-256").digest(file.readBytes())
            .joinToString("") { "%02x".format(it) }

    @Test
    fun productionRepositoriesAreTrustedAndDoNotUseMavenLocal() {
        val settings = text("settings.gradle.kts")
        assertTrue(settings.contains("FAIL_ON_PROJECT_REPOS"))
        assertFalse("mavenLocal must not be in production dependency resolution", settings.contains("mavenLocal()"))
        assertTrue(settings.contains("maven.mozilla.org"))
        assertTrue(settings.contains("includeGroupByRegex"))
        assertTrue(settings.contains("google()"))
        assertTrue(settings.contains("mavenCentral()"))
        assertFalse(text("build.gradle.kts").contains("mavenLocal()"))
        assertFalse(text("app/build.gradle.kts").contains("mavenLocal()"))
    }

    @Test
    fun dependencyLocksAndVerificationMetadataArePresent() {
        assertTrue(text("build.gradle.kts").contains("dependencyLocking"))
        val lockfile = File(root(), "app/gradle.lockfile")
        assertTrue("Dependency lockfile must be committed", lockfile.isFile)
        val lockText = lockfile.readText(Charsets.UTF_8)
        assertTrue(lockText.contains("debugUnitTestRuntimeClasspath"))
        assertTrue(lockText.contains("releaseCompileClasspath"))
        assertTrue(lockText.lowercase().contains("androidtest"))

        val metadata = File(root(), "gradle/verification-metadata.xml")
        assertTrue("Dependency verification metadata must be committed", metadata.isFile)
        val metadataText = metadata.readText(Charsets.UTF_8)
        assertTrue(metadataText.contains("<verify-metadata>true</verify-metadata>"))
        assertTrue(metadataText.contains("<sha256 value="))
        assertFalse("Verification metadata must not bypass keys", metadataText.contains("<ignored-keys"))
        assertFalse("Verification metadata must not bypass via trusted-key wildcards", metadataText.contains("<trusted-key"))
        assertFalse("Verification metadata must not bypass artifacts broadly", metadataText.contains("<trusted-artifacts"))
        assertTrue(
            "DEPENDENCY_MANAGEMENT.md must document verification metadata signature posture",
            text("docs/DEPENDENCY_MANAGEMENT.md").contains("<verify-signatures>"),
        )
        assertFalse("Verification metadata must not reference mavenLocal", metadataText.lowercase().contains("mavenlocal"))
        assertFalse("Lockfile must not reference mavenLocal", lockText.lowercase().contains("mavenlocal"))

        val codeowners = File(root(), ".github/CODEOWNERS")
        assertTrue("Supply-chain files must be protected by CODEOWNERS", codeowners.isFile)
        val codeownersText = codeowners.readText(Charsets.UTF_8)
        assertTrue(codeownersText.contains("/gradle/verification-metadata.xml"))
        assertTrue(codeownersText.contains("/app/gradle.lockfile"))
        assertTrue(codeownersText.contains("/gradle/wrapper/"))
        assertTrue(codeownersText.contains("/.github/workflows/"))
    }

    @Test
    fun githubActionsArePinnedToImmutableCommits() {
        val workflowsDir = File(root(), ".github/workflows")
        val workflowFiles = workflowsDir.listFiles { file ->
            file.isFile && (file.name.endsWith(".yml") || file.name.endsWith(".yaml"))
        }?.toList().orEmpty()
        assertTrue("No workflow files found", workflowFiles.isNotEmpty())
        workflowFiles.forEach { wfFile ->
            val content = wfFile.readText(Charsets.UTF_8)
            val uses = Regex("""uses:\s*([^\s#]+)""").findAll(content).map { it.groupValues[1] }.toList()
            assertTrue("No actions found in ${wfFile.name}", uses.isNotEmpty())
            uses.forEach { action ->
                val ref = action.substringAfter('@', "")
                assertTrue(
                    "Action in ${wfFile.name} must be pinned to a 40-character commit: $action",
                    Regex("""^[0-9a-f]{40}$""").matches(ref),
                )
            }
        }
        val workflow = text(".github/workflows/ci.yml")
        assertTrue(workflow.contains("lintRelease"))
        assertTrue(workflow.contains("dependency-review"))
        assertTrue(workflow.contains("gradle/actions/wrapper-validation@"))
        assertTrue(workflow.contains("app/build/outputs/mapping/devRelease/mapping.txt"))
        assertTrue(workflow.contains("app/build/outputs/mapping/devRelease/mapping.sha256"))
        assertTrue(workflow.contains("<verify-metadata>true</verify-metadata>"))
        assertTrue(workflow.contains(".github/CODEOWNERS"))
        assertTrue(File(root(), "tools/generate_sbom.py").isFile)
        val wrapperProps = text("gradle/wrapper/gradle-wrapper.properties")
        assertTrue(
            "Gradle wrapper must pin distributionSha256Sum",
            Regex("""(?m)^distributionSha256Sum=[0-9a-f]{64}$""").containsMatchIn(wrapperProps),
        )
        val dependabot = File(root(), ".github/dependabot.yml")
        assertFalse(
            "Dependabot version-update configuration must be removed/disabled to preserve a single main development branch",
            dependabot.exists(),
        )
    }

    @Test
    fun currentReleaseDocumentationIsConsistent() {
        val readme = text("README.md")
        val security = text("SECURITY.md")
        val version = text("app/build.gradle.kts")

        assertTrue(version.contains("versionCode = 50300"))
        assertTrue(version.contains("versionName = \"5.3.0\""))
        assertTrue(readme.contains("releases/latest"))
        assertTrue(readme.contains("CHANGELOG.md"))
        assertTrue(readme.contains("docs/user-guide/GETTING_STARTED.md"))
        assertFalse(readme.contains("Download APK (v5.1.3)"))
        assertTrue(text("CHANGELOG.md").contains("## [5.3.0]"))
        assertTrue(security.contains("| 5.3.0 | :white_check_mark: |"))
        assertTrue(security.contains("| 5.2.0 | :white_check_mark: | Prior stable release |"))
        assertTrue(security.contains("| 5.1.5 | :white_check_mark: | Prior stable release |"))
        assertTrue(security.contains("| 5.1.4 | :white_check_mark: |"))
        assertFalse(security.contains("| 5.1.3 | :white_check_mark: | Current official stable release |"))
        assertTrue(text("docs/user-guide/GETTING_STARTED.md").contains("v5.0.2"))
        assertTrue(text("docs/user-guide/GETTING_STARTED.md").contains("v5.1.2"))
        assertTrue(text("docs/STORAGE_ARCHITECTURE.md").contains("shipped in the official v5.1.3 release"))
        assertFalse(text("docs/STORAGE_ARCHITECTURE.md").contains("Unreleased `main`"))
        assertTrue(text("docs/STORAGE_MIGRATION.md").contains("VRKA Android v5.1.3 ships the Room database"))
    }

    @Test
    fun provenanceDocumentRecordsSourceAndTagRelationship() {
        val provenance = text("docs/RELEASE_PROVENANCE.md")
        assertTrue(provenance.contains("90de6b8e69b2b801eed4c838fe510fe91a29a80e"))
        assertTrue(provenance.contains("daac0b5b7f14dc5ce6b2af0be8fcaf5119ebd2b8"))
        assertTrue(provenance.contains("7527e800e59bf6774b33011f3a23ca2049a41df1"))
        assertTrue(provenance.contains("c9f58d3a97d728315b51fc92f43b5f54b88ae4ad9c25b3b22ea0cd8338549ddf"))
        assertTrue(provenance.contains("does not exist"))
        assertTrue(provenance.contains("metadata-after-build"))
        assertTrue(provenance.contains("6717da543df98fca33cdce78f8bc098edf6cef60"))
        assertTrue(provenance.contains("5535291ff60c89852f1b2b960379a3b2637576e833ab3951759522110bba5d97"))
        assertTrue(provenance.contains("3b8cbf09cd3e836fe655714ebde7486d727f4988cb98734ce045a7d8ceb5d18e"))
        val verifierTests = text("app/src/test/java/com/mvrk/vrka/update/security/ReleaseManifestVerifierTest.kt")
        assertTrue(verifierTests.contains("testWrongKeySignatureRejected"))
        assertTrue(verifierTests.contains("publishedV514ManifestDetachedSignatureVerifiesWithPinnedPublicKey"))
        assertTrue(text("docs/KEY_MANAGEMENT.md").contains("No rotation is performed in this task"))
    }

    @Test
    fun nativeInventoryHashesMatchCheckedInAssetsAndVersions() {
        val inventory = JSONObject(text("docs/native-binaries.json"))
        val components = inventory.getJSONArray("components")
        val build = text("app/build.gradle.kts")
        val lockText = text("app/gradle.lockfile")
        val verificationMetadata = text("gradle/verification-metadata.xml")
        var checkedAssets = 0
        for (index in 0 until components.length()) {
            val component = components.getJSONObject(index)
            if (component.has("asset")) {
                val asset = File(root(), component.getString("asset"))
                assertTrue("Missing native inventory asset ${component.getString("asset")}", asset.isFile)
                assertEquals(component.getString("sha256"), sha256(asset))
                checkedAssets++
            }
            val assets = component.optJSONArray("assets")
            if (assets != null) {
                val hashes = component.getJSONObject("sha256")
                for (assetIndex in 0 until assets.length()) {
                    val path = assets.getString(assetIndex)
                    val name = File(path).name
                    assertEquals(name, hashes.getString(name), sha256(File(root(), path)))
                    checkedAssets++
                }
            }
            component.optString("maven").takeIf { it.isNotBlank() }?.let { maven ->
                val version = maven.substringAfterLast(':')
                assertTrue("Native dependency missing from gradle.lockfile: $maven", lockText.contains(maven))
                if (component.optString("dependencyScope", "direct") == "direct") {
                    assertTrue("Direct native dependency version not pinned in build: $maven", build.contains(version))
                }
                if (component.optString("kind") == "prebuilt Android AAR") {
                    val expectedHash = component.getString("sha256")
                    assertTrue("Prebuilt AAR SHA-256 missing in verification-metadata.xml: $maven", verificationMetadata.contains(expectedHash))
                }
            }
        }
        assertTrue("Native inventory must hash all bundled native/trust-anchor/browser assets", checkedAssets >= 7)
        val ffmpegComponent = (0 until components.length())
            .map { components.getJSONObject(it) }
            .firstOrNull { it.optString("maven").contains(":ffmpeg:") }
            ?: error("Missing FFmpeg component in docs/native-binaries.json")
        val expectedFfmpegVersion = ffmpegComponent.getString("ffmpegVersion")
        assertTrue(
            "app/build.gradle.kts must pin val ffmpegVersion = \"$expectedFfmpegVersion\"",
            build.contains("val ffmpegVersion = \"$expectedFfmpegVersion\""),
        )
        assertTrue(
            "app/build.gradle.kts must expose BuildConfig.FFMPEG_VERSION",
            build.contains("buildConfigField(\"String\", \"FFMPEG_VERSION\", \"\\\"\$ffmpegVersion\\\"\")"),
        )
        assertEquals(expectedFfmpegVersion, BuildConfig.FFMPEG_VERSION)
        val inventoryDocs = text("docs/NATIVE_BINARY_INVENTORY.md")
        assertTrue(inventoryDocs.contains("not built reproducibly"))
        assertTrue(inventoryDocs.contains("app/src/main/res/raw/ytdlp"))
    }

    @Test
    fun privacyAndDependencyDocumentationExistAndNoAnalyticsSdkIsDeclared() {
        assertTrue(File(root(), "docs/PRIVACY_NETWORK.md").isFile)
        assertTrue(File(root(), "docs/DEPENDENCY_MANAGEMENT.md").isFile)
        assertTrue(File(root(), "docs/KEY_MANAGEMENT.md").isFile)
        assertTrue(text("README.md").contains("docs/PRIVACY_NETWORK.md"))
        val build = text("app/build.gradle.kts").lowercase()
        listOf("firebase", "sentry", "amplitude", "segment", "datadog", "appsflyer", "adjust").forEach {
            assertFalse("Unexpected analytics/crash dependency: $it", build.contains(it))
        }
        val privacy = text("docs/PRIVACY_NETWORK.md")
        assertTrue(privacy.contains("api.github.com"))
        assertTrue(privacy.contains("analytics"))
        assertTrue(privacy.lowercase().contains("diagnostic export"))
        assertTrue(text("README.md").contains("no application analytics"))
        val strings = text("app/src/main/res/values/strings.xml")
        assertTrue(strings.contains("runtime_untrusted_warning"))
        assertTrue(strings.contains("does not sandbox"))
    }

    @Test
    fun releaseBuildConfigAndSigningIsolationAreMaintained() {
        val build = text("app/build.gradle.kts")
        assertTrue(build.contains("checkReleaseBuilds = true"))
        assertTrue(build.contains("abortOnError = true"))
        assertTrue(build.contains("isMinifyEnabled = true"))
        assertTrue(build.contains("isShrinkResources = true"))
        assertTrue(build.contains("val productionSigningRequested"))
        assertTrue(build.contains("val signingProperties = if (productionSigningRequested)"))
    }

    @Test
    fun architectureDocumentationMatchesRoomAuthority() {
        val architecture = text("CURRENT_PRODUCTION_ARCHITECTURE.md")
        assertTrue(architecture.contains("VrkaDatabase"))
        assertFalse(architecture.contains("JobStore (JSON Storage)"))
        assertFalse(architecture.contains("VRKA-Android-v5.1.0.manifest.json"))
    }

    @Test
    fun customCommandAndRuntimeHardeningInvariants() {
        val requestFactory = text("app/src/main/java/com/mvrk/vrka/DownloadRequestFactory.kt")
        assertTrue(requestFactory.contains("CustomCommandPolicy.filterCustomArguments"))
        assertTrue(requestFactory.contains("CustomCommandPolicy.validateTemplate"))
        assertTrue(requestFactory.contains("CustomCommandPolicy.validateAssembledCommand"))

        val commandPolicy = text("app/src/main/java/com/mvrk/vrka/CustomCommandTemplates.kt")
        assertTrue(commandPolicy.contains("containsUnsafeTemplateHeader"))

        val runtimeManager = text("app/src/main/java/com/mvrk/vrka/runtime/YtDlpRuntimeManager.kt")
        assertTrue(runtimeManager.contains("recordedRuntimeMatches(runtime, binary)"))
        assertTrue(runtimeManager.contains("CustomRuntimeSource.normalizeSha256(expectedSha256Input)"))
        assertTrue(runtimeManager.contains("!hash.equals(expectedSha256, ignoreCase = true)"))

        val engineBrowserSection = text("app/src/main/java/com/mvrk/vrka/settings/SettingsEngineBrowserSection.kt")
        assertTrue(engineBrowserSection.contains("SHA-256: \${confirmation.sha256}"))
        assertTrue(engineBrowserSection.contains("settings.customRuntimesEnabled"))
        assertTrue(engineBrowserSection.contains("runtime_owner_label"))
        assertFalse(AppSettings().customRuntimesEnabled)
    }

    @Test
    fun archivedReleaseManifestsAndSignaturesAreComplete() {
        val versions = listOf("5.1.0", "5.1.1", "5.1.2", "5.1.3", "5.1.4", "5.1.5", "5.2.0", "5.3.0")
        for (version in versions) {
            val manifest = File(root(), "release-manifests/VRKA-Android-v$version.manifest.json")
            val signature = File(root(), "release-manifests/VRKA-Android-v$version.manifest.json.asc")
            assertTrue("Missing archived manifest for v$version", manifest.exists() && manifest.length() > 0L)
            assertTrue("Missing archived signature for v$version", signature.exists() && signature.length() > 0L)
        }
    }

    @Test
    fun publicDocsAndTestsUseApprovedOrReservedExternalUrls() {
        val allowedHosts = setOf(
            "github.com",
            "raw.githubusercontent.com",
            "api.github.com",
            "objects.githubusercontent.com",
            "release-assets.githubusercontent.com",
            "addons.mozilla.org",
            "services.addons.mozilla.org",
            "product-details.mozilla.org",
            "maven.mozilla.org",
            "wiki.mozilla.org",
            "www.mozilla.org",
            "developer.mozilla.org",
            "orionstore.net",
            "fmhy.net",
            "www.opensourcealternatives.to",
            "cdn.jsdelivr.net",
            "img.shields.io",
            "vrka.org",
            "www.gnu.org",
            "www.apache.org",
            "spdx.org",
            "unlicense.org",
            "scripts.sil.org",
            "developer.android.com",
            "d.android.com",
            "cs.android.com",
            "schemas.android.com",
            "dl.google.com",
            "maven.google.com",
            "repo1.maven.org",
            "services.gradle.org",
            "docs.gradle.org",
            "ffmpeg.org",
            "square.github.io",
            "bouncycastle.org",
            "robolectric.org",
            "pub.dev",
            "easylist.to",
            "self-signed.badssl.com",
            "shaka-player-demo.appspot.com",
            "www.w3.org",
            "media.w3.org",
            "upload.wikimedia.org",
            "commons.wikimedia.org",
            "youtube.com",
            "www.youtube.com",
            "youtu.be",
            "m.youtube.com",
            "music.youtube.com",
            "instagram.com",
            "www.instagram.com",
            "tiktok.com",
            "www.tiktok.com",
            "twitter.com",
            "vimeo.com",
            "challenges.cloudflare.com",
            "archive.org",
            "storage.googleapis.com",
            "rr3---sn-q4flrnes.googlevideo.com",
            "localhost",
            "127.0.0.1",
            // Synthetic / negative-test hosts already used in security & validation unit tests
            "example.com",
            "example.org",
            "example.net",
            "example.invalid",
            "origin.com",
            "stream.site.com",
            "www.site.com",
            "cdn.site.com",
            "evil.org",
            "unapproved-mirror.com",
            "malicious-asset-host.com",
            "untrusted-domain.com",
            "evil-attacker.com",
            "github.com.evil.com",
            "gitlab.com",
            "license.com",
            "device-test.vrka",
        )
        val urlRegex = Regex("""https?://([A-Za-z0-9.-]+\.[A-Za-z]{2,})""")
        val ipv4Regex = Regex("""\b((?:25[0-5]|2[0-4]\d|1\d\d|[1-9]?\d)\.){3}(?:25[0-5]|2[0-4]\d|1\d\d|[1-9]?\d)\b""")
        val allowedIpv4Prefixes = listOf(
            "127.0.0.1",
            "0.0.0.0",
            "10.0.2.2",
            "192.0.2.",
            "198.51.100.",
            "203.0.113.",
            "1.2.3.4",
            "2.5.4.",
            "1.3.6.",
        )
        val filesToCheck = listOf(
            "README.md",
            "CHANGELOG.md",
            "RELEASE_NOTES.md",
            "RELEASE_EVIDENCE.md",
            "TEST_RESULTS.md",
            "DEVICE_VALIDATION.md",
        ).map { File(root(), it) } +
            File(root(), "docs").walkTopDown().filter { it.isFile && it.extension == "md" }.toList() +
            File(root(), "fastlane").walkTopDown().filter { it.isFile && it.extension == "txt" }.toList() +
            File(root(), "app/src/test").walkTopDown().filter { it.isFile && it.extension == "kt" }.toList() +
            File(root(), "app/src/androidTest").walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()

        val unexpected = mutableListOf<String>()
        val bareHostRegex = Regex("""(?<![A-Za-z0-9_.])[a-z0-9-]{3,}\.(cz|ws|top|boats|guru|xxx|sx|cc|ru|club|xyz|vip|fun)\b""")
        val kotlinTextSegmentRegex = Regex(""""[^"]*"|//.*""")
        for (file in filesToCheck) {
            if (!file.exists()) continue
            val rel = file.relativeTo(root()).path.replace('\\', '/')
            val isKotlin = file.extension == "kt"
            val lines = file.readLines(Charsets.UTF_8)
            lines.forEachIndexed { idx, line ->
                val lineNum = idx + 1
                for (match in urlRegex.findAll(line)) {
                    val host = match.groupValues[1].lowercase()
                    val isReserved = host.endsWith(".example.com") ||
                        host.endsWith(".example.org") ||
                        host.endsWith(".example.net") ||
                        host.endsWith(".example.test") ||
                        host.endsWith(".example") ||
                        host.endsWith(".test") ||
                        host.endsWith(".invalid") ||
                        host.endsWith(".local")
                    if (!isReserved && host !in allowedHosts) {
                        unexpected += "$rel:$lineNum [URL]"
                    }
                }
                for (match in ipv4Regex.findAll(line)) {
                    val ip = match.value
                    if (allowedIpv4Prefixes.none { ip == it || ip.startsWith(it) }) {
                        unexpected += "$rel:$lineNum [IPv4]"
                    }
                }
                val hostSearchTargets = if (isKotlin) {
                    kotlinTextSegmentRegex.findAll(line).map {
                        it.value.replace(Regex("""\$\{[^}]*\}"""), " ")
                    }.toList()
                } else {
                    listOf(line)
                }
                for (segment in hostSearchTargets) {
                    for (match in bareHostRegex.findAll(segment)) {
                        val host = match.value.lowercase()
                        if (host !in allowedHosts) {
                            unexpected += "$rel:$lineNum [HOST]"
                        }
                    }
                }
            }
        }
        assertTrue(
            "Unapproved external endpoints found in docs/tests: ${unexpected.joinToString("; ")}",
            unexpected.isEmpty(),
        )
    }

    @Test
    fun webp16KbRebuildAssetsAndRepackHooksArePresent() {
        val webpDir = File(root(), "app/third-party/libwebp-1.6.0-16kb/arm64-v8a")
        val libs = listOf("libsharpyuv.so", "libwebp.so", "libwebpdecoder.so", "libwebpdemux.so", "libwebpmux.so")
        libs.forEach { name ->
            val file = File(webpDir, name)
            assertTrue("Missing 16 KB WebP library: ${file.path}", file.isFile && file.length() > 0L)
        }
        val repackScript = text("tools/repack_ffmpeg_16kb.py")
        assertTrue(repackScript.contains("UPSTREAM_UNMODIFIED_ZIP_SIZE = 35624931"))
        assertTrue(File(root(), "tools/verify_16kb_alignment.py").isFile)
        assertTrue(File(root(), "tools/build_16kb_webp.py").isFile)

        val build = text("app/build.gradle.kts")
        assertTrue(build.contains("tools/repack_ffmpeg_16kb.py"))
        assertTrue(build.contains("third-party/libwebp-1.6.0-16kb/arm64-v8a"))
        assertTrue(build.contains("it.name.startsWith(\"merge\") && it.name.endsWith(\"NativeLibs\")"))
        assertTrue(text(".github/workflows/ci.yml").contains("tools/verify_16kb_alignment.py"))
    }
}
