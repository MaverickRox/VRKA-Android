package com.mvrk.vrka

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.mvrk.vrka.update.AppUpdateManager
import com.mvrk.vrka.update.security.OpenPgpDetachedVerifier
import com.mvrk.vrka.update.security.OpenPgpVerificationException
import com.mvrk.vrka.update.security.ReleaseManifestVerifier
import com.mvrk.vrka.worker.AppUpdateDownloadWorker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.bouncycastle.bcpg.ArmoredOutputStream
import org.bouncycastle.bcpg.BCPGOutputStream
import org.bouncycastle.bcpg.HashAlgorithmTags
import org.bouncycastle.bcpg.sig.IssuerFingerprint
import org.bouncycastle.openpgp.PGPEncryptedData
import org.bouncycastle.openpgp.PGPKeyRingGenerator
import org.bouncycastle.openpgp.PGPPublicKey
import org.bouncycastle.openpgp.PGPSecretKey
import org.bouncycastle.openpgp.PGPSignature
import org.bouncycastle.openpgp.PGPSignatureGenerator
import org.bouncycastle.openpgp.PGPSignatureSubpacketGenerator
import org.bouncycastle.openpgp.operator.jcajce.JcaPGPContentSignerBuilder
import org.bouncycastle.openpgp.operator.jcajce.JcaPGPDigestCalculatorProviderBuilder
import org.bouncycastle.openpgp.operator.jcajce.JcaPGPKeyPair
import org.bouncycastle.openpgp.operator.jcajce.JcePBESecretKeyDecryptorBuilder
import org.bouncycastle.openpgp.operator.jcajce.JcePBESecretKeyEncryptorBuilder
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.KeyPairGenerator
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.Date

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class UpdaterAndVerifierHardeningTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var context: Application
    private lateinit var scope: CoroutineScope

    @Before
    fun setup() {
        OpenPgpDetachedVerifier.ensureBouncyCastleProvider()
        context = ApplicationProvider.getApplicationContext()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }

    @After
    fun teardown() {
        scope.cancel()
    }

    private fun generateKeyPair(
        createdAt: Date = Date(),
        expirationSeconds: Long = 0L,
    ): Pair<PGPPublicKey, PGPSecretKey> {
        val kpg = KeyPairGenerator.getInstance("RSA")
        kpg.initialize(2048)
        val kp = kpg.generateKeyPair()
        val digest = JcaPGPDigestCalculatorProviderBuilder().build().get(HashAlgorithmTags.SHA1)
        val gen = PGPKeyRingGenerator(
            PGPSignature.POSITIVE_CERTIFICATION,
            JcaPGPKeyPair(PGPPublicKey.RSA_GENERAL, kp, createdAt),
            "test@vrka.example.test",
            digest,
            if (expirationSeconds > 0L) PGPSignatureSubpacketGenerator().apply { setKeyExpirationTime(false, expirationSeconds) }.generate() else null,
            null,
            JcaPGPContentSignerBuilder(PGPPublicKey.RSA_GENERAL, HashAlgorithmTags.SHA256).setProvider("BC"),
            JcePBESecretKeyEncryptorBuilder(PGPEncryptedData.AES_256, digest).setProvider("BC").build("".toCharArray()),
        )
        val sec = gen.generateSecretKeyRing().secretKey
        return sec.publicKey to sec
    }

    private fun buildSignature(
        data: ByteArray,
        secKey: PGPSecretKey,
        hashAlgo: Int = HashAlgorithmTags.SHA256,
        sigType: Int = PGPSignature.BINARY_DOCUMENT,
        putIssuerInHashed: Boolean = true,
        putIssuerInUnhashedOnly: Boolean = false,
        creationTime: Date = Date(),
        sigExpirationSeconds: Long = 0L,
        appendTrailingPacket: Boolean = false,
        duplicateSignature: Boolean = false,
    ): ByteArray {
        val priv = secKey.extractPrivateKey(
            JcePBESecretKeyDecryptorBuilder().setProvider("BC").build("".toCharArray()),
        )
        val sigGen = PGPSignatureGenerator(
            JcaPGPContentSignerBuilder(secKey.publicKey.algorithm, hashAlgo).setProvider("BC"),
        )
        sigGen.init(sigType, priv)
        val hashed = PGPSignatureSubpacketGenerator().apply {
            setSignatureCreationTime(false, creationTime)
            if (putIssuerInHashed) setIssuerFingerprint(false, secKey.publicKey)
            if (sigExpirationSeconds > 0L) setSignatureExpirationTime(false, sigExpirationSeconds)
        }
        sigGen.setHashedSubpackets(hashed.generate())
        if (putIssuerInUnhashedOnly) {
            val unhashed = PGPSignatureSubpacketGenerator().apply {
                addCustomSubpacket(IssuerFingerprint(false, 4, secKey.publicKey.fingerprint))
            }
            sigGen.setUnhashedSubpackets(unhashed.generate())
        }
        sigGen.update(data)
        val sig1 = sigGen.generate()

        val out = ByteArrayOutputStream()
        ArmoredOutputStream(out).use { arm ->
            if (duplicateSignature) {
                sig1.encode(arm)
                sig1.encode(arm)
            } else {
                sig1.encode(arm)
                if (appendTrailingPacket) {
                    BCPGOutputStream(arm).use { bcpg ->
                        sig1.encode(bcpg)
                    }
                }
            }
        }
        return out.toByteArray()
    }

    @Test
    fun sec03_transportEnforcesContentLengthChunkedStreamAndPartialCleanup() {
        val dest = File(tempFolder.newFolder("dl"), "part.bin")
        val oversizedConn = object : HttpURLConnection(URL("https://github.com/yt-dlp/yt-dlp/releases/download/2025.02.19/yt-dlp")) {
            override fun connect() {}
            override fun disconnect() {}
            override fun usingProxy() = false
            override fun getResponseCode() = 200
            override fun getHeaderField(name: String): String? =
                if (name.equals("Content-Length", true)) (SecureComponentUpdater.MAX_MANIFEST_BYTES + 1).toString() else null
            override fun getInputStream(): InputStream = ByteArrayInputStream(ByteArray(32))
        }
        val transportDeclared = object : SecureComponentUpdater.DefaultHttpTransport() {
            override fun openConnection(url: URL) = oversizedConn
        }
        assertThrows(SecurityException::class.java) {
            transportDeclared.fetchBytesBounded(
                "https://github.com/yt-dlp/yt-dlp/releases/download/2025.02.19/SHA2-256SUMS",
                SecureComponentUpdater.MAX_MANIFEST_BYTES,
            )
        }

        // Chunked/unknown Content-Length stream exceeding budget aborts & deletes partial file
        val oversizedBody = ByteArray(1024) { 'X'.code.toByte() }
        val chunkedTransport = object : SecureComponentUpdater.DefaultHttpTransport() {
            override fun openConnection(url: URL) = object : HttpURLConnection(url) {
                override fun connect() {}
                override fun disconnect() {}
                override fun usingProxy() = false
                override fun getResponseCode() = 200
                override fun getHeaderField(name: String): String? = null
                override fun getInputStream(): InputStream = ByteArrayInputStream(oversizedBody)
            }
        }
        assertThrows(SecurityException::class.java) {
            chunkedTransport.downloadToFileBounded(
                "https://github.com/yt-dlp/yt-dlp/releases/download/2025.02.19/yt-dlp",
                dest,
                maxBytes = 256L,
            )
        }
        assertFalse("Partial oversized download must be deleted", dest.exists())
        assertTrue(SecureComponentUpdater.MAX_YTDLP_BINARY_BYTES >= 32L * 1024L * 1024L)
        assertTrue(SecureComponentUpdater.MAX_XPI_BYTES >= 16L * 1024L * 1024L)
        assertTrue(SecureComponentUpdater.MAX_MANIFEST_BYTES >= 1024L * 1024L)
        assertTrue(SecureComponentUpdater.MAX_SIGNATURE_BYTES >= 64L * 1024L)
    }

    @Test
    fun sec04_updaterFailsClosedOnWrongOrInvalidPostUpdateVersionAndRollsBack() = runBlocking {
        val targetDir = tempFolder.newFolder("sec04-rollback")
        val existing = File(targetDir, "yt-dlp").apply { writeText("known-good-v1") }
        val binaryBytes = "mock-binary-v2".toByteArray()
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(binaryBytes)
            .joinToString("") { "%02x".format(it) }
        val manifestBytes = "$digest  yt-dlp\n".toByteArray()
        val (pub, sec) = generateKeyPair()
        val sigBytes = buildSignature(manifestBytes, sec)

        val transport = object : SecureComponentUpdater.HttpTransport {
            override fun fetchBytes(url: String, maxRedirects: Int) =
                if (url.endsWith(".sig")) sigBytes else manifestBytes
            override fun downloadToFile(url: String, destination: File, maxRedirects: Int): String {
                destination.writeBytes(binaryBytes)
                return digest
            }
        }

        // Wrong version returned by binary triggers fail-closed rollback
        val wrongVersionUpdater = SecureComponentUpdater(
            customTargetDir = targetDir,
            customKeySupplier = { pub },
            customValidator = { "2024.01.01" },
        )
        val res = wrongVersionUpdater.updateYtDlp(UpdatePreference.STABLE, "2025.02.19", transport)
        assertTrue(res.isFailure)
        assertEquals("known-good-v1", existing.readText())
        assertFalse(File(targetDir, "yt-dlp.backup.tmp").exists())
    }

    @Test
    fun sec07_openPgpVerifierRejectsWeakHashesUnhashedIssuerExpiredAndMultiSignatures() {
        val now = System.currentTimeMillis()
        val (pub, sec) = generateKeyPair(createdAt = Date(now - 60_000L))
        val payload = "signed-manifest-body".toByteArray()

        // Valid baseline passes
        assertTrue(
            OpenPgpDetachedVerifier.verify(
                dataBytes = payload,
                signatureBytes = buildSignature(payload, sec, creationTime = Date(now)),
                publicKey = pub,
                currentTimeMillis = now,
            ),
        )

        // Unhashed-only issuer fingerprint rejected
        assertThrows(OpenPgpVerificationException::class.java) {
            OpenPgpDetachedVerifier.verify(
                dataBytes = payload,
                signatureBytes = buildSignature(payload, sec, putIssuerInHashed = false, putIssuerInUnhashedOnly = true, creationTime = Date(now)),
                publicKey = pub,
                currentTimeMillis = now,
            )
        }

        // SHA-1 digest rejected
        assertThrows(OpenPgpVerificationException::class.java) {
            OpenPgpDetachedVerifier.verify(
                dataBytes = payload,
                signatureBytes = buildSignature(payload, sec, hashAlgo = HashAlgorithmTags.SHA1, creationTime = Date(now)),
                publicKey = pub,
                currentTimeMillis = now,
            )
        }

        // Wrong signature type rejected
        assertThrows(OpenPgpVerificationException::class.java) {
            OpenPgpDetachedVerifier.verify(
                dataBytes = payload,
                signatureBytes = buildSignature(payload, sec, sigType = PGPSignature.CANONICAL_TEXT_DOCUMENT, creationTime = Date(now)),
                publicKey = pub,
                currentTimeMillis = now,
            )
        }

        // Expired signature rejected
        assertThrows(OpenPgpVerificationException::class.java) {
            OpenPgpDetachedVerifier.verify(
                dataBytes = payload,
                signatureBytes = buildSignature(payload, sec, creationTime = Date(now - 120_000L), sigExpirationSeconds = 10L),
                publicKey = pub,
                currentTimeMillis = now,
            )
        }

        // Future signature creation time rejected
        assertThrows(OpenPgpVerificationException::class.java) {
            OpenPgpDetachedVerifier.verify(
                dataBytes = payload,
                signatureBytes = buildSignature(payload, sec, creationTime = Date(now + 48L * 3600L * 1000L)),
                publicKey = pub,
                currentTimeMillis = now,
            )
        }

        // Expired key rejected
        val (expiredPub, expiredSec) = generateKeyPair(createdAt = Date(now - 200_000L), expirationSeconds = 10L)
        assertThrows(OpenPgpVerificationException::class.java) {
            OpenPgpDetachedVerifier.verify(
                dataBytes = payload,
                signatureBytes = buildSignature(payload, expiredSec, creationTime = Date(now - 195_000L)),
                publicKey = expiredPub,
                currentTimeMillis = now,
            )
        }

        // Multiple signatures rejected
        assertThrows(OpenPgpVerificationException::class.java) {
            OpenPgpDetachedVerifier.verify(
                dataBytes = payload,
                signatureBytes = buildSignature(payload, sec, duplicateSignature = true, creationTime = Date(now)),
                publicKey = pub,
                currentTimeMillis = now,
            )
        }
    }

    @Test
    fun sec10_appUpdateFetchRejectsOlderVersionCodeManifestWhileAllowingCurrentVersion() = runBlocking {
        val (pub, sec) = generateKeyPair()
        val settingsRepo = SettingsRepository(context, scope)
        val pkgInfo = context.packageManager.getPackageInfo(context.packageName, 0).apply {
            versionName = "5.3.0"
            longVersionCode = 50300L
        }
        Shadows.shadowOf(context.packageManager).installPackage(pkgInfo)

        fun buildManifest(tag: String, ver: String, code: Long, rev: Long): Pair<ByteArray, ByteArray> {
            val now = Instant.now()
            val json = """
                {
                  "schema": "https://vrka.org/schema/release-manifest/v1.json",
                  "schema_version": 1,
                  "repository": {"owner": "MaverickRox", "name": "VRKA-Android"},
                  "release_tag": "$tag",
                  "application_id": "com.mvrk.vrka",
                  "version_name": "$ver",
                  "version_code": $code,
                  "source_commit": "60b473d5311605db642a81e322fe268bd5fb05ca",
                  "channel": "stable",
                  "metadata_revision": $rev,
                  "min_updater_version": "5.0.0",
                  "issued_at": "${now.minus(1, ChronoUnit.MINUTES)}",
                  "expires_at": "${now.plus(30, ChronoUnit.DAYS)}",
                  "apk": {
                    "filename": "VRKA-Android-$tag.apk",
                    "size_bytes": 123456,
                    "sha256": "${"a".repeat(64)}",
                    "certificate_sha256": "${ReleaseManifestVerifier.EXPECTED_CERT_SHA256}",
                    "min_sdk": 26,
                    "target_sdk": 36,
                    "supported_abis": ["arm64-v8a"]
                  }
                }
            """.trimIndent().toByteArray()
            return json to buildSignature(json, sec)
        }

        val (oldManifest, oldSig) = buildManifest("v5.2.0", "5.2.0", 50200L, 10L)
        val (currManifest, currSig) = buildManifest("v5.3.0", "5.3.0", 50300L, 11L)
        var tagToServe = "v5.2.0"

        val manager = AppUpdateManager(
            context = context,
            settingsRepository = settingsRepo,
            scope = scope,
            manifestVerifier = ReleaseManifestVerifier(customPublicKeySupplier = { pub }),
            remoteBytesFetcher = { url, _ ->
                when {
                    url == AppUpdateManager.DEFAULT_API_ENDPOINT -> """
                        {
                          "tag_name": "$tagToServe",
                          "name": "VRKA",
                          "draft": false,
                          "prerelease": false,
                          "body": "Notes",
                          "published_at": "${Instant.now()}",
                          "assets": [
                            {"name": "VRKA-Android-$tagToServe.apk", "browser_download_url": "https://github.com/MaverickRox/VRKA-Android/releases/download/$tagToServe/VRKA-Android-$tagToServe.apk", "size": 123456},
                            {"name": "VRKA-Android-$tagToServe.manifest.json", "browser_download_url": "https://github.com/MaverickRox/VRKA-Android/releases/download/$tagToServe/VRKA-Android-$tagToServe.manifest.json", "size": 1000},
                            {"name": "VRKA-Android-$tagToServe.manifest.json.asc", "browser_download_url": "https://github.com/MaverickRox/VRKA-Android/releases/download/$tagToServe/VRKA-Android-$tagToServe.manifest.json.asc", "size": 500}
                          ]
                        }
                    """.trimIndent().toByteArray()
                    url.contains("v5.2.0.manifest.json.asc") -> oldSig
                    url.contains("v5.2.0.manifest.json") -> oldManifest
                    url.contains("v5.3.0.manifest.json.asc") -> currSig
                    url.contains("v5.3.0.manifest.json") -> currManifest
                    else -> error("Unexpected url $url")
                }
            },
        )

        val err = runCatching { manager.fetchLatestRelease() }.exceptionOrNull()
        assertTrue("Older versionCode manifest must be rejected in normal fetch: $err", err is SecurityException)
        assertTrue(err!!.message.orEmpty().contains("downgrade rejected", ignoreCase = true))

        tagToServe = "v5.3.0"
        val currentRelease = manager.fetchLatestRelease()
        assertNotNull(currentRelease)
        assertEquals(50300L, currentRelease!!.manifest!!.versionCode)
    }

    @Test
    fun sec12_openPrivateFileExclusiveRejectsExistingFilesAndTraversal() {
        val root = tempFolder.newFolder("priv")
        val target = File(root, "secret.bin")
        PathGuards.openPrivateFileExclusive(root, target).use { it.write("hello".toByteArray()) }
        assertTrue(target.isFile)
        // Exclusive creation rejects overwriting an existing target in place
        val existsErr = runCatching { PathGuards.openPrivateFileExclusive(root, target).close() }.exceptionOrNull()
        assertNotNull(existsErr)
        // Escaping root fails cleanly
        val outside = File(tempFolder.root, "outside.bin")
        assertThrows(SecurityException::class.java) {
            PathGuards.openPrivateFileExclusive(root, outside).close()
        }
    }
}
