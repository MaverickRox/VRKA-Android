package com.mvrk.vrka.update

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.mvrk.vrka.BuildConfig
import com.mvrk.vrka.SettingsRepository
import com.mvrk.vrka.update.security.ManifestValidationException
import com.mvrk.vrka.update.security.ReleaseManifestVerifier
import com.mvrk.vrka.update.security.TestPgpKeys
import com.mvrk.vrka.worker.AppUpdateDownloadWorker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.io.File
import java.time.Instant
import java.time.temporal.ChronoUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AppUpdateManagerSecurityTest {

    private lateinit var context: Application
    private lateinit var scope: CoroutineScope
    private lateinit var settingsRepository: SettingsRepository

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        context.getSharedPreferences(AppUpdateDownloadWorker.PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
        settingsRepository = SettingsRepository(context, scope)
    }

    @After
    fun tearDown() {
        scope.cancel()
        File(context.filesDir, "settings.json").delete()
    }

    @Test
    fun fetchLatestReleasePersistsVerifiedRevisionAtCheckTimeAndBlocksReplay() = runBlocking {
        val key = TestPgpKeys.generate()
        val verifier = TestPgpKeys.verifierFor(key)
        val releaseUrl = AppUpdateManager.DEFAULT_API_ENDPOINT
        val manifestRev5Url = "https://github.com/MaverickRox/VRKA-Android/releases/download/v5.9.0/VRKA-Android-v5.9.0.manifest.json"
        val sigRev5Url = "$manifestRev5Url.asc"
        val rev5Manifest = signedManifestJson(
            tag = "v5.9.0",
            versionName = "5.9.0",
            versionCode = 50900L,
            metadataRevision = 5L,
            minUpdaterVersion = "5.0.0",
        )
        val rev5Sig = TestPgpKeys.sign(rev5Manifest, key)
        val rev4Manifest = signedManifestJson(
            tag = "v5.8.0",
            versionName = "5.8.0",
            versionCode = 50800L,
            metadataRevision = 4L,
            minUpdaterVersion = "5.0.0",
        )
        val rev4Sig = TestPgpKeys.sign(rev4Manifest, key)
        val rev4Url = "https://github.com/MaverickRox/VRKA-Android/releases/download/v5.8.0/VRKA-Android-v5.8.0.manifest.json"

        var currentTag = "v5.9.0"
        val manager = AppUpdateManager(
            context = context,
            settingsRepository = settingsRepository,
            scope = scope,
            apiEndpoint = releaseUrl,
            manifestVerifier = verifier,
            remoteBytesFetcher = { url, _ ->
                when (url) {
                    releaseUrl -> releaseJson(currentTag).toByteArray(Charsets.UTF_8)
                    manifestRev5Url -> rev5Manifest
                    sigRev5Url -> rev5Sig
                    rev4Url -> rev4Manifest
                    "$rev4Url.asc" -> rev4Sig
                    else -> error("Unexpected URL: $url")
                }
            },
        )

        val release = manager.fetchLatestRelease()
        assertNotNull(release)
        assertEquals(5L, release!!.metadataRevision)

        val prefs = context.getSharedPreferences(AppUpdateDownloadWorker.PREFS_NAME, Context.MODE_PRIVATE)
        assertEquals(
            "Verified metadata_revision must be persisted immediately at check time",
            5L,
            prefs.getLong(AppUpdateDownloadWorker.KEY_METADATA_REVISION, 0L),
        )

        // Even without starting any download, replaying an older revision must now be rejected.
        currentTag = "v5.8.0"
        val err = runCatching { manager.fetchLatestRelease() }.exceptionOrNull()
        assertNotNull(err)
        assertTrue(err is SecurityException)
        assertTrue(err!!.message.orEmpty().contains("rollback", ignoreCase = true))
    }

    @Test
    fun fetchLatestReleaseRejectsManifestRequiringNewerUpdaterVersion() = runBlocking {
        val key = TestPgpKeys.generate()
        val verifier = TestPgpKeys.verifierFor(key)
        val releaseUrl = AppUpdateManager.DEFAULT_API_ENDPOINT
        val manifestUrl = "https://github.com/MaverickRox/VRKA-Android/releases/download/v9.0.0/VRKA-Android-v9.0.0.manifest.json"
        val manifestBytes = signedManifestJson(
            tag = "v9.0.0",
            versionName = "9.0.0",
            versionCode = 90000L,
            metadataRevision = 9L,
            minUpdaterVersion = "8.9.0",
        )
        val sigBytes = TestPgpKeys.sign(manifestBytes, key)

        // Ensure package info reflects current BuildConfig.VERSION_NAME
        val pkgInfo = context.packageManager.getPackageInfo(context.packageName, 0)
        pkgInfo.versionName = BuildConfig.VERSION_NAME
        Shadows.shadowOf(context.packageManager).installPackage(pkgInfo)

        val manager = AppUpdateManager(
            context = context,
            settingsRepository = settingsRepository,
            scope = scope,
            apiEndpoint = releaseUrl,
            manifestVerifier = verifier,
            remoteBytesFetcher = { url, _ ->
                when (url) {
                    releaseUrl -> releaseJson("v9.0.0").toByteArray(Charsets.UTF_8)
                    manifestUrl -> manifestBytes
                    "$manifestUrl.asc" -> sigBytes
                    else -> error("Unexpected URL: $url")
                }
            },
        )

        val err = runCatching { manager.fetchLatestRelease() }.exceptionOrNull()
        assertNotNull(err)
        assertTrue(err is SecurityException)
        assertTrue(
            "Expected ManifestValidationException in cause chain, got: $err",
            generateSequence(err) { it.cause }.any { it is ManifestValidationException },
        )
        assertTrue(err!!.message.orEmpty().contains("min_updater_version"))

        val prefs = context.getSharedPreferences(AppUpdateDownloadWorker.PREFS_NAME, Context.MODE_PRIVATE)
        assertEquals(0L, prefs.getLong(AppUpdateDownloadWorker.KEY_METADATA_REVISION, 0L))
    }

    @Test
    fun hasRestorableUpdateRequiresValidPendingOrReadyUpdate() {
        val manager = AppUpdateManager(context, settingsRepository, scope)
        assertFalse(manager.hasRestorableUpdate())

        val prefs = context.getSharedPreferences(AppUpdateDownloadWorker.PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit()
            .putString(AppUpdateDownloadWorker.KEY_STATE, AppUpdateDownloadWorker.STATE_READY_TO_INSTALL)
            .putString(AppUpdateDownloadWorker.KEY_VERSION, "9.9.9")
            .commit()
        assertTrue(manager.hasRestorableUpdate())

        prefs.edit()
            .putString(AppUpdateDownloadWorker.KEY_VERSION, "1.0.0")
            .commit()
        assertFalse(manager.hasRestorableUpdate())
    }

    private fun signedManifestJson(
        tag: String,
        versionName: String,
        versionCode: Long,
        metadataRevision: Long,
        minUpdaterVersion: String,
    ): ByteArray {
        val now = Instant.now()
        val issuedAt = now.minus(5, ChronoUnit.MINUTES).toString()
        val expiresAt = now.plus(30, ChronoUnit.DAYS).toString()
        return """
            {
              "schema": "https://vrka.org/schema/release-manifest/v1.json",
              "schema_version": 1,
              "metadata_revision": $metadataRevision,
              "channel": "stable",
              "repository": {
                "owner": "MaverickRox",
                "name": "VRKA-Android"
              },
              "release_tag": "$tag",
              "application_id": "com.mvrk.vrka",
              "version_name": "$versionName",
              "version_code": $versionCode,
              "source_commit": "0d721d0c6d3719a1c3f8a3e13bf986b2a37d2b45",
              "issued_at": "$issuedAt",
              "expires_at": "$expiresAt",
              "min_updater_version": "$minUpdaterVersion",
              "apk": {
                "filename": "VRKA-Android-$tag.apk",
                "size_bytes": 157192535,
                "sha256": "${"a".repeat(64)}",
                "certificate_sha256": "${ReleaseManifestVerifier.EXPECTED_CERT_SHA256}",
                "min_sdk": 26,
                "target_sdk": 36,
                "supported_abis": ["arm64-v8a"]
              }
            }
        """.trimIndent().toByteArray(Charsets.UTF_8)
    }

    private fun releaseJson(tag: String): String = """
        {
          "tag_name": "$tag",
          "name": "VRKA Android $tag",
          "draft": false,
          "prerelease": false,
          "published_at": "2026-10-05T00:00:00Z",
          "assets": [
            {
              "name": "VRKA-Android-$tag.apk",
              "size": 157192535,
              "digest": "sha256:${"a".repeat(64)}",
              "browser_download_url": "https://github.com/MaverickRox/VRKA-Android/releases/download/$tag/VRKA-Android-$tag.apk"
            },
            {
              "name": "VRKA-Android-$tag.manifest.json",
              "size": 750,
              "browser_download_url": "https://github.com/MaverickRox/VRKA-Android/releases/download/$tag/VRKA-Android-$tag.manifest.json"
            },
            {
              "name": "VRKA-Android-$tag.manifest.json.asc",
              "size": 833,
              "browser_download_url": "https://github.com/MaverickRox/VRKA-Android/releases/download/$tag/VRKA-Android-$tag.manifest.json.asc"
            }
          ]
        }
    """.trimIndent()
}
