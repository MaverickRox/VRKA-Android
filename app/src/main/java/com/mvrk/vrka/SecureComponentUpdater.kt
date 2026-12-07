package com.mvrk.vrka

import android.content.Context
import android.util.Log
import com.yausername.youtubedl_android.YoutubeDL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.bouncycastle.jce.provider.BouncyCastleProvider
import org.bouncycastle.openpgp.PGPCompressedData
import org.bouncycastle.openpgp.PGPObjectFactory
import org.bouncycastle.openpgp.PGPPublicKey
import org.bouncycastle.openpgp.PGPPublicKeyRingCollection
import org.bouncycastle.openpgp.PGPSignature
import org.bouncycastle.openpgp.PGPSignatureList
import org.bouncycastle.openpgp.PGPUtil
import org.bouncycastle.openpgp.operator.jcajce.JcaKeyFingerprintCalculator
import org.bouncycastle.openpgp.operator.jcajce.JcaPGPContentVerifierBuilderProvider
import org.bouncycastle.util.encoders.Hex
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.security.Provider
import java.security.Security

/**
 * Cryptographically authenticated updater for native components (yt-dlp).
 *
 * Verification Chain:
 * 1. HTTPS-only communication with strict redirect validation (only to approved release asset hosts).
 * 2. Exact release asset validation (SHA2-256SUMS, SHA2-256SUMS.sig, yt-dlp).
 * 3. OpenPGP detached signature verification of SHA2-256SUMS against pinned yt-dlp release key.
 * 4. SHA-256 checksum validation of downloaded binary against the authenticated manifest.
 * 5. Transactional staging, active component backup, and atomic replacement.
 * 6. Post-update execution validation with automatic rollback on failure.
 */
class SecureComponentUpdater(
    private val context: Context? = null,
    private val customTargetDir: File? = null,
    private val customKeySupplier: (() -> PGPPublicKey)? = null,
    private val customValidator: (() -> String?)? = null,
    private val onCommitSuccess: ((cleanTag: String, postVersion: String) -> Unit)? = null,
    private val fileOperations: FileOperations = DefaultFileOperations(),
    private val approvedExtensionVersions: Map<String, Map<String, String>> = DEFAULT_APPROVED_EXTENSION_VERSIONS,
    private val trustedExtensionCaSpkiSha256: Set<String> = TRUSTED_EXTENSION_CA_SPKI_SHA256,
    private val clock: () -> Long = { System.currentTimeMillis() },
) {

    init {
        ensureBouncyCastleProvider()
    }

    /**
     * Filesystem operations abstraction to enable comprehensive testing of filesystem edge cases,
     * atomicity fallbacks, and transactional rollback behaviors.
     */
    interface FileOperations {
        fun moveAtomic(source: File, target: File)
        fun moveReplace(source: File, target: File)
        fun copy(source: File, target: File)
        fun sync(file: File)
        fun delete(file: File): Boolean
        fun exists(file: File): Boolean = file.exists()
        fun length(file: File): Long = file.length()
    }

    open class DefaultFileOperations : FileOperations {
        override fun moveAtomic(source: File, target: File) {
            Files.move(source.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        }

        override fun moveReplace(source: File, target: File) {
            Files.move(source.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }

        override fun copy(source: File, target: File) {
            Files.copy(source.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }

        override fun sync(file: File) {
            runCatching {
                if (file.exists()) {
                    FileOutputStream(file, true).use { fos ->
                        fos.fd.sync()
                    }
                }
            }
        }

        override fun delete(file: File): Boolean {
            return file.delete()
        }

        override fun exists(file: File): Boolean = file.exists()
        override fun length(file: File): Long = file.length()
    }

    /**
     * Interface for pluggable HTTP transport to enable deterministic unit/mock testing.
     */
    interface HttpTransport {
        fun fetchBytes(url: String, maxRedirects: Int = MAX_REDIRECTS): ByteArray
        fun downloadToFile(url: String, destination: File, maxRedirects: Int = MAX_REDIRECTS): String

        fun fetchBytesBounded(
            url: String,
            maxBytes: Long,
            maxRedirects: Int = MAX_REDIRECTS,
        ): ByteArray {
            val bytes = fetchBytes(url, maxRedirects)
            if (bytes.size.toLong() > maxBytes) {
                throw SecurityException("Response payload (${bytes.size} bytes) exceeded maximum limit of $maxBytes bytes")
            }
            return bytes
        }

        fun downloadToFileBounded(
            url: String,
            destination: File,
            maxBytes: Long,
            maxRedirects: Int = MAX_REDIRECTS,
        ): String {
            val hash = try {
                downloadToFile(url, destination, maxRedirects)
            } catch (t: Throwable) {
                runCatching { destination.delete() }
                throw t
            }
            if (destination.exists() && destination.length() > maxBytes) {
                runCatching { destination.delete() }
                throw SecurityException("Downloaded file (${destination.length()} bytes) exceeded maximum limit of $maxBytes bytes")
            }
            return hash
        }
    }

    /**
     * Default Android HttpURLConnection transport with strict redirect policy and streaming byte caps (`SEC-03`).
     */
    open class DefaultHttpTransport : HttpTransport {

        open fun openConnection(url: URL): HttpURLConnection {
            return url.openConnection() as HttpURLConnection
        }

        override fun fetchBytes(url: String, maxRedirects: Int): ByteArray =
            fetchBytesBounded(url, MAX_MANIFEST_BYTES, maxRedirects)

        override fun downloadToFile(url: String, destination: File, maxRedirects: Int): String =
            downloadToFileBounded(url, destination, MAX_YTDLP_BINARY_BYTES, maxRedirects)

        override fun fetchBytesBounded(url: String, maxBytes: Long, maxRedirects: Int): ByteArray {
            val conn = openConnectedUrlWithRedirects(url, maxRedirects)
            try {
                val declaredLength = parseDeclaredContentLength(conn)
                if (declaredLength > maxBytes) {
                    throw SecurityException(
                        "Declared Content-Length ($declaredLength bytes) exceeds maximum limit of $maxBytes bytes",
                    )
                }
                return conn.inputStream.use { input ->
                    val buffer = ByteArrayOutputStream()
                    val data = ByteArray(8192)
                    var totalRead = 0L
                    while (true) {
                        val nRead = input.read(data, 0, data.size)
                        if (nRead == -1) break
                        if (totalRead + nRead > maxBytes) {
                            throw SecurityException("Streaming response exceeded maximum limit of $maxBytes bytes")
                        }
                        buffer.write(data, 0, nRead)
                        totalRead += nRead
                    }
                    buffer.toByteArray()
                }
            } finally {
                runCatching { conn.disconnect() }
            }
        }

        override fun downloadToFileBounded(
            url: String,
            destination: File,
            maxBytes: Long,
            maxRedirects: Int,
        ): String {
            val digest = MessageDigest.getInstance("SHA-256")
            val conn = openConnectedUrlWithRedirects(url, maxRedirects)
            try {
                val declaredLength = parseDeclaredContentLength(conn)
                if (declaredLength > maxBytes) {
                    throw SecurityException(
                        "Declared Content-Length ($declaredLength bytes) exceeds maximum limit of $maxBytes bytes",
                    )
                }
                val parentRoot = destination.parentFile
                    ?: throw IOException("Destination file has no parent directory: ${destination.path}")
                runCatching { if (destination.exists()) destination.delete() }
                var completed = false
                try {
                    conn.inputStream.use { input ->
                        PathGuards.openPrivateFileExclusive(parentRoot, destination).use { output ->
                            val data = ByteArray(8192)
                            var totalRead = 0L
                            while (true) {
                                val nRead = input.read(data, 0, data.size)
                                if (nRead == -1) break
                                if (totalRead + nRead > maxBytes) {
                                    throw SecurityException("Downloaded stream exceeded maximum limit of $maxBytes bytes")
                                }
                                digest.update(data, 0, nRead)
                                output.write(data, 0, nRead)
                                totalRead += nRead
                            }
                            output.flush()
                        }
                    }
                    completed = true
                } finally {
                    if (!completed) {
                        runCatching { destination.delete() }
                    }
                }
                return Hex.toHexString(digest.digest()).lowercase()
            } finally {
                runCatching { conn.disconnect() }
            }
        }

        private fun parseDeclaredContentLength(conn: HttpURLConnection): Long {
            val headerVal = runCatching { conn.getHeaderField("Content-Length")?.trim()?.toLongOrNull() }.getOrNull()
            if (headerVal != null && headerVal >= 0L) return headerVal
            return conn.contentLengthLong
        }

        internal fun openConnectionWithRedirects(initialUrl: String, maxRedirects: Int): InputStream {
            val conn = openConnectedUrlWithRedirects(initialUrl, maxRedirects)
            return conn.inputStream
        }

        internal fun openConnectedUrlWithRedirects(initialUrl: String, maxRedirects: Int): HttpURLConnection {
            var currentUrl = initialUrl
            var redirectsRemaining = maxRedirects

            while (redirectsRemaining >= 0) {
                val parsedUrl = URL(currentUrl)
                if (parsedUrl.protocol != "https") {
                    throw SecurityException("Insecure HTTP protocol rejected: $currentUrl")
                }

                val host = parsedUrl.host.lowercase()
                if (host !in ALLOWED_DOWNLOAD_HOSTS) {
                    throw SecurityException("Host '$host' is not in allowed download hosts: $currentUrl")
                }

                val conn = openConnection(parsedUrl)
                conn.instanceFollowRedirects = false
                conn.connectTimeout = CONNECT_TIMEOUT_MS
                conn.readTimeout = READ_TIMEOUT_MS
                conn.setRequestProperty("User-Agent", "VRKA-Android-SecureUpdater")

                val status = conn.responseCode
                if (status in 300..399) {
                    val location = conn.getHeaderField("Location")
                        ?: run {
                            conn.disconnect()
                            throw IOException("HTTP redirect without Location header")
                        }
                    conn.disconnect()

                    val nextUrl = if (location.startsWith("http://") || location.startsWith("https://")) {
                        location
                    } else {
                        URL(parsedUrl, location).toString()
                    }

                    val nextParsed = URL(nextUrl)
                    if (nextParsed.protocol != "https") {
                        throw SecurityException("Redirect downgraded to insecure HTTP: $nextUrl")
                    }

                    val nextHost = nextParsed.host.lowercase()
                    if (nextHost !in ALLOWED_REDIRECT_HOSTS) {
                        throw SecurityException("Redirect destination host '$nextHost' is not approved: $nextUrl")
                    }

                    currentUrl = nextUrl
                    redirectsRemaining--
                } else if (status in 200..299) {
                    return conn
                } else {
                    conn.disconnect()
                    throw IOException("HTTP error $status from $currentUrl")
                }
            }
            throw IOException("Exceeded maximum redirect depth ($maxRedirects)")
        }
    }

    /**
     * Queries the latest release tag for the given channel over HTTPS.
     */
    suspend fun fetchLatestReleaseTag(
        channel: UpdatePreference,
        transport: HttpTransport = DefaultHttpTransport(),
    ): String = withContext(Dispatchers.IO) {
        val repo = when (channel) {
            UpdatePreference.NIGHTLY -> REPO_NIGHTLY
            UpdatePreference.STABLE -> REPO_STABLE
        }
        val apiUrl = "https://api.github.com/repos/$repo/releases/latest"
        val jsonBytes = transport.fetchBytesBounded(apiUrl, MAX_MANIFEST_BYTES)
        val jsonStr = jsonBytes.toString(Charsets.UTF_8)
        val tag = Regex(""""tag_name"\s*:\s*"v?([^"]+)"""").find(jsonStr)?.groupValues?.get(1)?.trim()
            ?: runCatching {
                org.json.JSONObject(jsonStr).optString("tag_name").removePrefix("v").trim()
            }.getOrDefault("")
        if (tag.isBlank()) throw IOException("Empty tag_name returned from $apiUrl")
        tag
    }

    /**
     * Executes the secure yt-dlp update pipeline.
     */
    suspend fun updateYtDlp(
        channel: UpdatePreference,
        releaseTag: String,
        transport: HttpTransport = DefaultHttpTransport(),
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val repo = when (channel) {
                UpdatePreference.NIGHTLY -> REPO_NIGHTLY
                UpdatePreference.STABLE -> REPO_STABLE
            }

            val cleanTag = releaseTag.removePrefix("v").trim()
            if (!VALID_TAG_REGEX.matches(cleanTag)) {
                throw IllegalArgumentException("Invalid release tag format: $releaseTag")
            }

            val baseUrl = "https://github.com/$repo/releases/download/$cleanTag"
            val manifestUrl = "$baseUrl/$ASSET_MANIFEST"
            val signatureUrl = "$baseUrl/$ASSET_SIGNATURE"
            val binaryUrl = "$baseUrl/$ASSET_BINARY"

            logI(TAG, "Fetching and verifying manifest for $repo@$cleanTag...")
            val manifestBytes = transport.fetchBytesBounded(manifestUrl, MAX_MANIFEST_BYTES)
            val signatureBytes = transport.fetchBytesBounded(signatureUrl, MAX_SIGNATURE_BYTES)

            // Step 1: OpenPGP detached signature verification
            val trustedKey = loadPinnedPublicKey()
            val sigValid = verifyManifestSignature(manifestBytes, signatureBytes, trustedKey, clock())
            if (!sigValid) {
                throw SecurityException("OpenPGP signature verification failed for $ASSET_MANIFEST")
            }
            logI(TAG, "OpenPGP signature successfully verified against pinned primary key ($PINNED_PRIMARY_KEY_FINGERPRINT)")

            // Step 2: Extract expected SHA-256 for yt-dlp from authenticated manifest
            val manifestText = manifestBytes.toString(Charsets.UTF_8)
            val expectedHash = extractExpectedSha256(manifestText, ASSET_BINARY)
            logI(TAG, "Expected SHA-256 for $ASSET_BINARY: $expectedHash")

            // Step 3: Download binary to temporary staging file
            val ytDir = customTargetDir ?: run {
                val appContext = context ?: throw IllegalStateException("Context required when customTargetDir is null")
                PathGuards.requireInside(appContext.noBackupFilesDir, getYoutubeDLDir(appContext), createDirectory = true)
            }
            if (customTargetDir != null && !ytDir.exists()) ytDir.mkdirs()

            val downloadTmp = PathGuards.requireInside(ytDir, File(ytDir, "$ASSET_BINARY.download.tmp"))
            val stagedTmp = PathGuards.requireInside(ytDir, File(ytDir, "$ASSET_BINARY.staged.tmp"))
            val backupTmp = PathGuards.requireInside(ytDir, File(ytDir, "$ASSET_BINARY.backup.tmp"))
            val targetFile = PathGuards.requireInside(ytDir, File(ytDir, ASSET_BINARY))

            if (fileOperations.exists(downloadTmp)) fileOperations.delete(downloadTmp)
            if (fileOperations.exists(stagedTmp)) fileOperations.delete(stagedTmp)
            if (fileOperations.exists(backupTmp)) fileOperations.delete(backupTmp)

            try {
                logI(TAG, "Downloading $ASSET_BINARY...")
                val actualHash = transport.downloadToFileBounded(binaryUrl, downloadTmp, MAX_YTDLP_BINARY_BYTES)
                if (!actualHash.equals(expectedHash, ignoreCase = true)) {
                    fileOperations.delete(downloadTmp)
                    throw SecurityException("SHA-256 mismatch for $ASSET_BINARY: expected $expectedHash, got $actualHash")
                }
                logI(TAG, "SHA-256 checksum verified successfully")

                // Step 4: Transactional staging and replacement with backup
                fileOperations.sync(downloadTmp)
                try {
                    fileOperations.moveAtomic(downloadTmp, stagedTmp)
                } catch (_: AtomicMoveNotSupportedException) {
                    fileOperations.moveReplace(downloadTmp, stagedTmp)
                } catch (_: Exception) {
                    fileOperations.moveReplace(downloadTmp, stagedTmp)
                }
                fileOperations.sync(stagedTmp)

                val hasActive = fileOperations.exists(targetFile) && fileOperations.length(targetFile) > 0
                if (hasActive) {
                    // Backup active binary before replacing
                    fileOperations.copy(targetFile, backupTmp)
                    fileOperations.sync(backupTmp)
                }

                // Replace active binary: attempt atomic rename first, fall back to safe replace with fsync
                try {
                    fileOperations.moveAtomic(stagedTmp, targetFile)
                } catch (_: AtomicMoveNotSupportedException) {
                    logI(TAG, "ATOMIC_MOVE not supported on filesystem; falling back to moveReplace")
                    fileOperations.moveReplace(stagedTmp, targetFile)
                } catch (e: Exception) {
                    logI(TAG, "Atomic move failed (${e.message}); falling back to moveReplace")
                    fileOperations.moveReplace(stagedTmp, targetFile)
                }
                fileOperations.sync(targetFile)
                runCatching { targetFile.setExecutable(true, false) }

                // Step 5: Post-update execution verification (fail-closed per SEC-04: never substitute cleanTag!)
                logI(TAG, "Executing post-update verification...")
                val rawExecutedVersion = if (customValidator != null) {
                    customValidator.invoke()
                } else {
                    runCatching {
                        val req = com.yausername.youtubedl_android.YoutubeDLRequest(emptyList())
                        req.addOption("--version")
                        val resp = YoutubeDL.getInstance().execute(req)
                        if (resp.exitCode != 0) null else parseExecutedVersionOutput(resp.out)
                    }.getOrNull()
                }
                val postVersion = rawExecutedVersion
                    ?.trim()
                    ?.takeIf { VALID_TAG_REGEX.matches(it) && it == cleanTag }

                if (postVersion.isNullOrBlank()) {
                    logE(TAG, "Post-update verification failed or version mismatch (got '$rawExecutedVersion', expected '$cleanTag'); rolling back...")
                    if (fileOperations.exists(backupTmp)) {
                        fileOperations.moveReplace(backupTmp, targetFile)
                        fileOperations.sync(targetFile)
                        fileOperations.delete(backupTmp)
                    } else {
                        fileOperations.delete(targetFile)
                    }
                    throw IllegalStateException("Installed binary failed post-update execution check; rolled back to previous component")
                }

                // Step 6: Success commit
                if (fileOperations.exists(backupTmp)) fileOperations.delete(backupTmp)
                if (onCommitSuccess != null) {
                    onCommitSuccess.invoke(cleanTag, postVersion)
                } else if (context != null) {
                    context.getSharedPreferences("youtubedl-android", Context.MODE_PRIVATE)
                        .edit()
                        .putString("dlpVersion", cleanTag)
                        .putString("dlpVersionName", postVersion)
                        .apply()
                }
                logI(TAG, "yt-dlp successfully updated and verified: v$postVersion")
                postVersion
            } catch (e: Exception) {
                // Ensure temporary files are cleaned up and rollback executed on failure
                fileOperations.delete(downloadTmp)
                fileOperations.delete(stagedTmp)
                if (fileOperations.exists(backupTmp)) {
                    runCatching {
                        fileOperations.moveReplace(backupTmp, targetFile)
                        fileOperations.sync(targetFile)
                        fileOperations.delete(backupTmp)
                    }
                }
                throw e
            }
        }
    }

    data class XpiValidationResult(
        val id: String,
        val version: String,
        val minGeckoVersion: String?,
        val maxGeckoVersion: String?,
        val hasSignatures: Boolean,
    )

    /**
     * Inspects and cryptographically verifies an intact XPI archive in-place without directory extraction.
     * Verifies PKCS#7 / CMS signature over META-INF/mozilla.sf, pinned AMO CA SPKI trust anchor,
     * leaf signing certificate constraints and subject CN, META-INF/manifest.mf digest and per-entry
     * SHA-256 digests, extension ID allowlist, expected version, and GeckoView compatibility.
     */
    fun validateXpiArchive(
        xpiFile: File,
        expectedId: String,
        expectedVersion: String,
    ): XpiValidationResult {
        if (!fileOperations.exists(xpiFile) || fileOperations.length(xpiFile) == 0L) {
            throw java.io.FileNotFoundException("XPI file is missing or empty: ${xpiFile.path}")
        }
        return try {
            XpiSignatureVerifier.verifyXpi(
                xpiFile = xpiFile,
                expectedId = expectedId,
                expectedVersion = expectedVersion,
                installedGeckoVersion = getInstalledGeckoViewVersion(),
                trustedCaSpkiSha256 = trustedExtensionCaSpkiSha256,
                clock = clock,
            )
        } catch (e: SecurityException) {
            logE(TAG, "Extension signature validation failed for ${xpiFile.name}: ${e.message}")
            throw e
        }
    }

    /**
     * Executes a verified and transactional uBlock Origin extension update.
     *
     * Verification chain:
     * 1. Downgrade prevention: candidateVersion must be strictly newer than installedVersion.
     * 2. Asset allowlist: enforces exact filename pattern; rejects Chromium ZIPs, CRX, MV3.
     * 3. HTTPS-only transport with strict redirect validation (only approved hosts).
     * 4. SHA-256 checksum verification against expected hash (if supplied).
     * 5. In-place archive validation without extracting: reads manifest.json, enforces exact ID,
     *    checks dynamic GeckoView compatibility, confirms required Mozilla signature metadata.
     * 6. Transactional staging: downloads to .download.tmp, backs up active XPI to .backup.tmp,
     *    and atomically moves verified XPI into active storage.
     * 7. Runtime installation and verification via GeckoView WebExtension controller with automatic
     *    rollback on failure.
     */
    suspend fun updateExtension(
        componentId: String,
        candidateVersion: String,
        installedVersion: String,
        downloadUrl: String,
        expectedSha256: String? = null,
        transport: HttpTransport = DefaultHttpTransport(),
        customExtensionValidator: ((File) -> String?)? = null,
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            // Step 1: Downgrade prevention
            if (!ComponentUpdateManager.isNewerVersion(candidateVersion, installedVersion)) {
                throw IllegalArgumentException(
                    "Downgrade rejected for $componentId: candidate v$candidateVersion is not newer than installed v$installedVersion"
                )
            }

            // Step 2: Asset validation
            val assetName = downloadUrl.substringAfterLast("/")
            if (isRejectedAsset(assetName)) {
                throw SecurityException("Incompatible asset rejected for $componentId: $assetName")
            }
            if (!validateAssetFileName(componentId, assetName)) {
                throw SecurityException("Asset filename '$assetName' does not match allowlist for $componentId")
            }

            // Step 3: Require valid candidate version, monotonic floor, and verified SHA-256 checksum before download
            val cleanCandidate = ComponentUpdateManager.cleanVersionString(candidateVersion)
            if (cleanCandidate.isBlank()) {
                throw IllegalArgumentException("Empty candidate version for $componentId")
            }

            // Monotonic floor: candidate version must be >= BUNDLED_UBLOCK_VERSION ("1.74.0")
            if (componentId == ComponentUpdateManager.ID_UBLOCK) {
                if (ComponentUpdateManager.isNewerVersion(BUNDLED_UBLOCK_VERSION, cleanCandidate)) {
                    throw SecurityException(
                        "Candidate version v$cleanCandidate is below bundled floor v$BUNDLED_UBLOCK_VERSION for $componentId"
                    )
                }
            }

            if (expectedSha256.isNullOrBlank()) {
                logW(TAG, "SHA-256 comparison not performed for $componentId v$cleanCandidate: missing expected checksum")
                throw SecurityException(
                    "SHA-256 comparison not performed for $componentId v$cleanCandidate: missing expected checksum"
                )
            }
            val normalizedExpectedSha = expectedSha256.trim().removePrefix("sha256:").lowercase()
            if (!Regex("""^[0-9a-f]{64}$""").matches(normalizedExpectedSha)) {
                throw SecurityException("Invalid expected SHA-256 format for $componentId v$cleanCandidate: $expectedSha256")
            }

            // If pinned in approvedExtensionVersions, enforce strict match against pin
            val approvedSha256 = approvedExtensionVersions[componentId]?.get(cleanCandidate)
            if (approvedSha256 != null && !normalizedExpectedSha.equals(approvedSha256, ignoreCase = true)) {
                logE(TAG, "Supplied SHA-256 does not match approved checksum for $componentId v$cleanCandidate")
                throw SecurityException(
                    "Extension version is not approved for $componentId v$cleanCandidate: checksum mismatch against pinned manifest"
                )
            }

            val expectedId = when (componentId) {
                ComponentUpdateManager.ID_UBLOCK -> UBLOCK_EXTENSION_ID
                else -> throw IllegalArgumentException("Unknown extension component: $componentId")
            }

            val xpiDir = customTargetDir ?: run {
                val appContext = context ?: throw IllegalStateException("Context required when customTargetDir is null")
                PathGuards.requireInside(appContext.filesDir, File(appContext.filesDir, "extensions/xpis"), createDirectory = true)
            }
            if (customTargetDir != null && !xpiDir.exists()) xpiDir.mkdirs()

            val targetXpi = PathGuards.requireInside(xpiDir, File(xpiDir, "$componentId.xpi"))
            val downloadTmp = PathGuards.requireInside(xpiDir, File(xpiDir, "$componentId.download.tmp"))
            val backupTmp = PathGuards.requireInside(xpiDir, File(xpiDir, "$componentId.backup.tmp"))

            if (fileOperations.exists(downloadTmp)) fileOperations.delete(downloadTmp)
            if (fileOperations.exists(backupTmp)) fileOperations.delete(backupTmp)

            var replacedActiveXpi = false
            try {
                logI(TAG, "Downloading extension update for $componentId v$cleanCandidate from $downloadUrl...")
                val actualHash = transport.downloadToFileBounded(downloadUrl, downloadTmp, MAX_XPI_BYTES)

                val targetSha = approvedSha256 ?: normalizedExpectedSha
                if (!actualHash.equals(targetSha, ignoreCase = true)) {
                    fileOperations.delete(downloadTmp)
                    logE(TAG, "SHA-256 mismatch for $componentId: expected $targetSha, got $actualHash")
                    throw SecurityException("SHA-256 mismatch for $componentId: expected $targetSha, got $actualHash")
                }
                logI(TAG, "SHA-256 successfully verified for $componentId: $actualHash")

                // Step 3: Validate intact XPI archive cryptographically without extraction
                validateXpiArchive(downloadTmp, expectedId, cleanCandidate)

                // Step 4: Backup existing active version if present
                if (fileOperations.exists(targetXpi) && fileOperations.length(targetXpi) > 0L) {
                    fileOperations.copy(targetXpi, backupTmp)
                    fileOperations.sync(backupTmp)
                }

                // Step 5: Replace active XPI atomically
                fileOperations.sync(downloadTmp)
                try {
                    fileOperations.moveAtomic(downloadTmp, targetXpi)
                } catch (_: Exception) {
                    fileOperations.moveReplace(downloadTmp, targetXpi)
                }
                fileOperations.sync(targetXpi)
                replacedActiveXpi = true

                // Step 6: Post-update validation and GeckoView runtime installation read-back
                val postVersion = if (customExtensionValidator != null) {
                    customExtensionValidator.invoke(targetXpi)
                } else {
                    val ctx = context ?: throw IllegalStateException("Context required when customExtensionValidator is null")
                    val geckoManager = GeckoRuntimeManager.getInstance(ctx)
                    val ext = geckoManager.installAndVerifyExtension(targetXpi, expectedId, candidateVersion)
                    ext.metaData.version.trim()
                }

                if (postVersion.isNullOrBlank()) {
                    logE(TAG, "Post-update validation failed for $componentId; rolling back to previous component...")
                    throw IllegalStateException("Installed extension failed validation; rolled back to previous component")
                }

                // Success commit: remove backup
                if (fileOperations.exists(backupTmp)) fileOperations.delete(backupTmp)
                logI(TAG, "$componentId successfully updated and verified: v$postVersion")
                postVersion
            } catch (e: Exception) {
                fileOperations.delete(downloadTmp)
                if (replacedActiveXpi) {
                    rollbackActiveExtension(targetXpi, backupTmp, expectedId)
                } else {
                    if (fileOperations.exists(backupTmp)) fileOperations.delete(backupTmp)
                }
                throw e
            }
        }
    }

    private suspend fun rollbackActiveExtension(targetXpi: File, backupTmp: File, expectedId: String) {
        if (fileOperations.exists(backupTmp)) {
            runCatching {
                fileOperations.moveReplace(backupTmp, targetXpi)
                fileOperations.sync(targetXpi)
                fileOperations.delete(backupTmp)
            }
        } else {
            fileOperations.delete(targetXpi)
        }
        val ctx = context
        if (ctx != null) {
            runCatching {
                val geckoManager = GeckoRuntimeManager.getInstance(ctx)
                geckoManager.rollbackExtension(targetXpi.takeIf { fileOperations.exists(it) }, expectedId)
            }
        }
    }

    fun getInstalledGeckoViewVersion(): String = Companion.getInstalledGeckoViewVersion()

    /**
     * Loads the pinned public key and asserts that its derived fingerprint matches the trust anchor.
     */
    fun loadPinnedPublicKey(): PGPPublicKey {
        if (customKeySupplier != null) {
            return customKeySupplier.invoke()
        }
        val input = context?.resources?.openRawResource(R.raw.ytdlp_pubkey)
            ?: throw IllegalStateException("Context resources required when customKeySupplier is null")
        return loadAndVerifyPublicKey(input)
    }

    companion object {
        const val PINNED_PRIMARY_KEY_ID = 0x57CF65933B5A7581L
        const val PINNED_PRIMARY_KEY_FINGERPRINT = "AC0CBBE6848D6A873464AF4E57CF65933B5A7581"

        const val UBLOCK_EXTENSION_ID = "uBlock0@raymondhill.net"
        const val BUNDLED_UBLOCK_VERSION = "1.74.0"
        const val BUNDLED_UBLOCK_SHA256 = "175756d74468c9ba45863f7fc333d3be670f82d5b066314e915814dd547d1652"
        const val AMO_SIGNING_CA1_CERT_SHA256 = "16761bc97f84d14efb888f36fc923a971865ae001c9288fc4fa47212955bf4a2"
        const val AMO_SIGNING_CA1_SPKI_SHA256 = "3d1feedd4396c58f0a063bb6900877dd5a68835fb8fa291bd8accb52a4f80d04"
        const val AMO_SIGNING_CA2_SPKI_SHA256 = "2b2586df6de3d0382ceb8fbe7d5bbca23f069e29547d2f3426e7cfda7cf8b9b4"

        val APPROVED_UBLOCK_VERSIONS: Map<String, String> = mapOf(
            BUNDLED_UBLOCK_VERSION to BUNDLED_UBLOCK_SHA256,
        )

        val DEFAULT_APPROVED_EXTENSION_VERSIONS: Map<String, Map<String, String>> = mapOf(
            ComponentUpdateManager.ID_UBLOCK to APPROVED_UBLOCK_VERSIONS,
        )

        val TRUSTED_EXTENSION_CA_SPKI_SHA256: Set<String> = setOf(
            AMO_SIGNING_CA1_SPKI_SHA256,
            AMO_SIGNING_CA2_SPKI_SHA256,
        )

        fun approvedExtensionSha256(componentId: String, version: String): String? {
            val clean = ComponentUpdateManager.cleanVersionString(version)
            return DEFAULT_APPROVED_EXTENSION_VERSIONS[componentId]?.get(clean)
        }

        fun getInstalledGeckoViewVersion(): String {
            return runCatching {
                BuildConfig.GECKOVIEW_VERSION
            }.getOrNull()?.trim()?.ifBlank { null }
                ?: runCatching {
                    org.mozilla.geckoview.BuildConfig.MOZILLA_VERSION
                }.getOrNull()?.trim()?.ifBlank { null }
                ?: "161.0"
        }

        val UBLOCK_ASSET_REGEX = Regex("""^(uBlock0|ublock_origin)[._-].*\.xpi$""", RegexOption.IGNORE_CASE)

        fun validateAssetFileName(componentId: String, assetName: String): Boolean {
            return when (componentId) {
                ComponentUpdateManager.ID_UBLOCK -> UBLOCK_ASSET_REGEX.matches(assetName)
                else -> false
            }
        }

        fun isRejectedAsset(assetName: String): Boolean {
            val lower = assetName.lowercase()
            return lower.endsWith(".crx") ||
                lower.contains("chromium") ||
                lower.contains("chrome") ||
                lower.contains("mv3") ||
                lower.contains("no-blocklist") ||
                lower.endsWith(".tar.gz") ||
                lower.endsWith(".zip")
        }

        const val REPO_STABLE = "yt-dlp/yt-dlp"
        const val REPO_NIGHTLY = "yt-dlp/yt-dlp-nightly-builds"

        const val ASSET_MANIFEST = "SHA2-256SUMS"
        const val ASSET_SIGNATURE = "SHA2-256SUMS.sig"
        const val ASSET_BINARY = "yt-dlp"

        val ALLOWED_DOWNLOAD_HOSTS = setOf(
            "api.github.com",
            "github.com",
            "objects.githubusercontent.com",
            "release-assets.githubusercontent.com",
            "addons.mozilla.org",
            "addons.cdn.mozilla.net",
        )

        val ALLOWED_REDIRECT_HOSTS = setOf(
            "objects.githubusercontent.com",
            "release-assets.githubusercontent.com",
            "addons.mozilla.org",
            "addons.cdn.mozilla.net",
        )

        val VALID_TAG_REGEX = Regex("""^[0-9]{4}\.[0-9]{2}\.[0-9]{2}(\.[0-9]+)?$""")

        const val MAX_SIGNATURE_BYTES = 64L * 1024L
        const val MAX_MANIFEST_BYTES = 1024L * 1024L
        const val MAX_YTDLP_BINARY_BYTES = 64L * 1024L * 1024L
        const val MAX_XPI_BYTES = 32L * 1024L * 1024L

        private const val CONNECT_TIMEOUT_MS = 10_000
        private const val READ_TIMEOUT_MS = 20_000
        private const val MAX_REDIRECTS = 5
        private const val TAG = "VRKA-SecureUpdater"

        internal fun parseExecutedVersionOutput(stdout: String?): String? {
            val firstLine = stdout
                ?.lineSequence()
                ?.map { it.trim() }
                ?.firstOrNull { it.isNotEmpty() }
                ?: return null
            return firstLine.removePrefix("yt-dlp ").trim().takeIf { VALID_TAG_REGEX.matches(it) }
        }

        private fun logI(tag: String, msg: String) {
            runCatching { Log.i(tag, msg) }
        }

        private fun logW(tag: String, msg: String) {
            runCatching { Log.w(tag, msg) }
        }

        private fun logE(tag: String, msg: String, tr: Throwable? = null) {
            runCatching {
                if (tr != null) Log.e(tag, msg, tr) else Log.e(tag, msg)
            }
        }

        private val bundledBouncyCastleProvider: Provider by lazy {
            BouncyCastleProvider()
        }

        fun ensureBouncyCastleProvider(): Provider {
            val existing = Security.getProvider(BouncyCastleProvider.PROVIDER_NAME)
            if (existing == null) {
                Security.addProvider(bundledBouncyCastleProvider)
            }
            return bundledBouncyCastleProvider
        }

        fun getYoutubeDLDir(context: Context): File {
            val noBackup = context.noBackupFilesDir
            val ytDir = File(noBackup, "youtubedl-android")
            return File(ytDir, "yt-dlp")
        }

        /**
         * Parses and validates a PGP public key ring from input, asserting that the primary key
         * matches the expected key ID and independently derived primary key fingerprint.
         */
        fun loadAndVerifyPublicKey(input: InputStream): PGPPublicKey {
            val provider = ensureBouncyCastleProvider()
            val collection = PGPPublicKeyRingCollection(
                PGPUtil.getDecoderStream(input),
                JcaKeyFingerprintCalculator().setProvider(provider),
            )

            for (ring in collection) {
                for (key in ring) {
                    if (key.keyID == PINNED_PRIMARY_KEY_ID) {
                        val derivedFp = Hex.toHexString(key.fingerprint).uppercase()
                        if (derivedFp != PINNED_PRIMARY_KEY_FINGERPRINT) {
                            throw SecurityException(
                                "Derived key fingerprint $derivedFp does not match pinned trust anchor $PINNED_PRIMARY_KEY_FINGERPRINT"
                            )
                        }
                        return key
                    }
                }
            }
            throw SecurityException("Primary key 0x${java.lang.Long.toHexString(PINNED_PRIMARY_KEY_ID)} not found in provided keyring")
        }

        /**
         * Verifies a detached OpenPGP signature over data using standard Bouncy Castle APIs.
         */
        fun verifyManifestSignature(
            dataBytes: ByteArray,
            signatureBytes: ByteArray,
            publicKey: PGPPublicKey,
            currentTimeMillis: Long = System.currentTimeMillis(),
        ): Boolean = com.mvrk.vrka.update.security.OpenPgpDetachedVerifier.verify(
            dataBytes = dataBytes,
            signatureBytes = signatureBytes,
            publicKey = publicKey,
            currentTimeMillis = currentTimeMillis,
            throwOnVerificationMismatch = false,
        )

        /**
         * Extracts the SHA-256 hash for [targetAsset] from a standard GNU coreutils checksum manifest.
         */
        fun extractExpectedSha256(manifestText: String, targetAsset: String): String {
            val lines = manifestText.split("\n", "\r\n")
            for (rawLine in lines) {
                val line = rawLine.trim()
                if (line.isBlank() || line.startsWith("#")) continue
                val parts = line.split(Regex("""\s+"""), limit = 2)
                if (parts.size == 2) {
                    val hash = parts[0].trim()
                    val filename = parts[1].removePrefix("*").trim()
                    if (filename.equals(targetAsset, ignoreCase = true) || filename.endsWith("/$targetAsset")) {
                        if (hash.length == 64 && hash.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) {
                            return hash.lowercase()
                        }
                    }
                }
            }
            throw SecurityException("Asset '$targetAsset' not found with valid SHA-256 in authenticated manifest")
        }
    }
}
