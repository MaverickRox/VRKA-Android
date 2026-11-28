package com.mvrk.vrka

import android.content.Context
import android.util.Log
import com.mvrk.vrka.worker.ComponentFailureFormatter
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.ZipFile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.mozilla.geckoview.AllowOrDeny
import org.mozilla.geckoview.ContentBlocking
import org.mozilla.geckoview.GeckoResult
import org.mozilla.geckoview.GeckoRuntime
import org.mozilla.geckoview.GeckoRuntimeSettings
import org.mozilla.geckoview.StorageController
import org.mozilla.geckoview.WebExtension
import org.mozilla.geckoview.WebExtensionController
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

class GeckoRuntimeManager private constructor(private val context: Context) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    val mediaBridge = GeckoMediaBridge()

    private val _isReady = MutableStateFlow(false)
    val isReady: StateFlow<Boolean> = _isReady.asStateFlow()

    private val _uBlockActive = MutableStateFlow(false)
    val uBlockActive: StateFlow<Boolean> = _uBlockActive.asStateFlow()

    private val _mediaDetectorActive = MutableStateFlow(false)
    val mediaDetectorActive: StateFlow<Boolean> = _mediaDetectorActive.asStateFlow()

    data class UblockStartupCheckResult(
        val healthy: Boolean,
        val version: String?,
        val privateBrowsingReady: Boolean,
        val detail: String,
    )

    private val _startupSelfCheck = MutableStateFlow<UblockStartupCheckResult?>(null)
    val startupSelfCheck: StateFlow<UblockStartupCheckResult?> = _startupSelfCheck.asStateFlow()

    /**
     * Task-scoped browser sessions currently open. Keyed by fallback task id so a stale
     * cleanup can never mark a newer session inactive.
     */
    private val openBrowserSessions = MutableStateFlow<Set<String>>(emptySet())
    val browserSessionActive: StateFlow<Boolean> = openBrowserSessions
        .map { it.isNotEmpty() }
        .stateIn(scope, SharingStarted.Eagerly, false)

    fun browserSessionOpened(taskId: String) {
        openBrowserSessions.update { it + taskId }
    }

    fun browserSessionClosed(taskId: String) {
        openBrowserSessions.update { it - taskId }
    }

    /**
     * True when the bundled media-detector extension is available for lazy registration.
     * Reads the APK assets only; it must never instantiate the GeckoView runtime.
     */
    fun hasBundledMediaDetector(): Boolean = runCatching {
        context.assets.list(MEDIA_DETECTOR_ASSET_DIR)?.isNotEmpty() == true
    }.getOrDefault(false)

    @Volatile
    var mediaDetector: WebExtension? = null
        private set

    private val initMutex = Mutex()

    val runtime: GeckoRuntime by lazy {
        val settings = GeckoRuntimeSettings.Builder()
            .javaScriptEnabled(true)
            .aboutConfigEnabled(GeckoPrivacyDefaults.ABOUT_CONFIG)
            .globalPrivacyControlEnabled(GeckoPrivacyDefaults.GLOBAL_PRIVACY_CONTROL)
            .remoteDebuggingEnabled(GeckoPrivacyDefaults.REMOTE_DEBUGGING)
            .debugLogging(GeckoPrivacyDefaults.DEBUG_LOGGING)
            .consoleOutput(GeckoPrivacyDefaults.CONSOLE_OUTPUT)
            .loginAutofillEnabled(GeckoPrivacyDefaults.LOGIN_AUTOFILL)
            .translationsOfferPopup(GeckoPrivacyDefaults.TRANSLATION_POPUP)
            .webManifest(GeckoPrivacyDefaults.WEB_MANIFEST)
            .crashPullNeverShowAgain(true)
            .experimentDelegate(NoExperimentsDelegate)
            .contentBlocking(
                ContentBlocking.Settings.Builder()
                    .antiTracking(GeckoPrivacyDefaults.ANTI_TRACKING)
                    .safeBrowsing(GeckoPrivacyDefaults.SAFE_BROWSING)
                    .cookieBehavior(GeckoPrivacyDefaults.COOKIE_BEHAVIOR)
                    .cookieBehaviorPrivateMode(GeckoPrivacyDefaults.COOKIE_BEHAVIOR)
                    .enhancedTrackingProtectionLevel(GeckoPrivacyDefaults.ETP_LEVEL)
                    .strictSocialTrackingProtection(GeckoPrivacyDefaults.STRICT_SOCIAL_TRACKING)
                    .cookiePurging(GeckoPrivacyDefaults.COOKIE_PURGING)
                    .bounceTrackingProtectionMode(GeckoPrivacyDefaults.BOUNCE_TRACKING_MODE)
                    .queryParameterStrippingEnabled(GeckoPrivacyDefaults.QUERY_PARAMETER_STRIPPING)
                    .queryParameterStrippingPrivateBrowsingEnabled(
                        GeckoPrivacyDefaults.QUERY_PARAMETER_STRIPPING,
                    )
                    .emailTrackerBlockingPrivateMode(
                        GeckoPrivacyDefaults.EMAIL_TRACKER_BLOCKING_PRIVATE_MODE,
                    )
                    .build()
            )
            .build()

        val instance = GeckoRuntime.create(context.applicationContext, settings)
        // GeckoView only collects usage telemetry after the embedder opts in. Keep the
        // preference explicitly false so an engine-side default can never turn it on.
        instance.notifyTelemetryPrefChanged(GeckoPrivacyDefaults.TELEMETRY)
        setupPromptDelegate(instance)
        _isReady.value = true
        instance
    }

    private object NoExperimentsDelegate : org.mozilla.geckoview.ExperimentDelegate {
        override fun onGetExperimentFeature(feature: String): GeckoResult<org.json.JSONObject> =
            GeckoResult.fromException(
                org.mozilla.geckoview.ExperimentDelegate.ExperimentException(
                    org.mozilla.geckoview.ExperimentDelegate.ExperimentException.ERROR_FEATURE_NOT_FOUND,
                ),
            )

        override fun onRecordExposureEvent(feature: String): GeckoResult<Void> =
            GeckoResult.fromValue(null)

        override fun onRecordExperimentExposureEvent(slug: String, feature: String): GeckoResult<Void> =
            GeckoResult.fromValue(null)

        override fun onRecordMalformedConfigurationEvent(slug: String, feature: String): GeckoResult<Void> =
            GeckoResult.fromValue(null)
    }

    private fun setupPromptDelegate(runtimeInstance: GeckoRuntime) {
        runtimeInstance.webExtensionController.promptDelegate = createPromptDelegate()
    }

    private fun createPromptDelegate(): WebExtensionController.PromptDelegate =
        object : WebExtensionController.PromptDelegate {
            override fun onInstallPromptRequest(
                extension: WebExtension,
                permissions: Array<String>,
                origins: Array<String>,
                dataCollectionPermissions: Array<String>,
            ): GeckoResult<WebExtension.PermissionPromptResponse>? {
                val evaluation = ExtensionPermissionPolicy.evaluateInstallPromptDetailed(
                    extensionId = extension.id,
                    permissions = permissions,
                    origins = origins,
                    dataCollectionPermissions = dataCollectionPermissions,
                )
                val decision = evaluation.response
                Log.i(
                    TAG,
                    "onInstallPromptRequest ext=${extension.id} granted=${decision.isPermissionsGranted} " +
                        "private=${decision.isPrivateModeGranted} reason=${evaluation.reason}",
                )
                return GeckoResult.fromValue(decision)
            }

            override fun onUpdatePrompt(
                extension: WebExtension,
                permissions: Array<String>,
                origins: Array<String>,
                dataCollectionPermissions: Array<String>,
            ): GeckoResult<AllowOrDeny>? {
                val evaluation = ExtensionPermissionPolicy.evaluateUpdatePromptDetailed(
                    extensionId = extension.id,
                    permissions = permissions,
                    origins = origins,
                    dataCollectionPermissions = dataCollectionPermissions,
                )
                Log.i(
                    TAG,
                    "onUpdatePrompt ext=${extension.id} decision=${evaluation.allowOrDeny} reason=${evaluation.reason}",
                )
                return GeckoResult.fromValue(evaluation.allowOrDeny)
            }

            override fun onOptionalPrompt(
                extension: WebExtension,
                permissions: Array<String>,
                origins: Array<String>,
                dataCollectionPermissions: Array<String>,
            ): GeckoResult<AllowOrDeny>? {
                val decision = ExtensionPermissionPolicy.evaluateOptionalPrompt(
                    extensionId = extension.id,
                    permissions = permissions,
                    origins = origins,
                    dataCollectionPermissions = dataCollectionPermissions,
                )
                Log.i(TAG, "onOptionalPrompt ext=${extension.id} decision=$decision (optional prompts denied)")
                return GeckoResult.fromValue(decision)
            }
        }

    /**
     * Verifies bundled uBlock Origin XPI signature, manifest permissions, and private-browsing
     * policy readiness on startup without prematurely instantiating [GeckoRuntime].
     */
    suspend fun performUblockStartupSelfCheck(
        diagnosticStore: DiagnosticStore? = null,
    ): UblockStartupCheckResult = withContext(Dispatchers.IO) {
        val result = runCatching {
            ExtensionPermissionPolicy.registerBundledManifests(context)
            seedUblockIfMissing()
            val xpiDir = PathGuards.requireInside(
                context.filesDir,
                File(context.filesDir, "extensions/xpis"),
                createDirectory = true,
            )
            val ublockXpi = PathGuards.requireInside(xpiDir, File(xpiDir, "ublock.xpi"))
            if (!ublockXpi.exists() || ublockXpi.length() <= 0L) {
                throw IllegalStateException("uBlock XPI missing after seeding bundled asset")
            }
            val verified = verifyApprovedUblockXpi(ublockXpi)
            val manifest = ExtensionPermissionPolicy.readManifestFromXpi(ublockXpi)
            ExtensionPermissionPolicy.registerVerifiedManifestJson(UBLOCK_ID, manifest)
            val readiness = ExtensionPermissionPolicy.evaluateManifestReadiness(UBLOCK_ID, manifest)
            if (!readiness.healthy) {
                throw SecurityException(readiness.reason)
            }
            UblockStartupCheckResult(
                healthy = true,
                version = verified.version,
                privateBrowsingReady = true,
                detail = "uBlock Origin v${verified.version} manifest and private-session policy ready (${readiness.reason})",
            )
        }.getOrElse { error ->
            val reason = ComponentFailureFormatter.format(error)
            Log.e(TAG, "uBlock startup self-check FAILED: $reason", error)
            if (diagnosticStore != null) {
                runCatching {
                    diagnosticStore.record(
                        DiagnosticEntry(
                            jobId = "component-selfcheck-$UBLOCK_ID",
                            title = "uBlock Origin readiness check",
                            stage = "Extension startup self-check",
                            failureCategory = "COMPONENT_READINESS",
                            summary = reason,
                            detail = "${error::class.java.simpleName}: ${error.message ?: reason}",
                            url = "",
                            quality = "",
                            acquisitionMethod = "GeckoView WebExtension",
                        )
                    )
                }
            }
            UblockStartupCheckResult(
                healthy = false,
                version = null,
                privateBrowsingReady = false,
                detail = reason,
            )
        }
        _startupSelfCheck.value = result
        if (result.healthy) {
            Log.i(TAG, "uBlock startup self-check PASS: ${result.detail}")
        }
        result
    }

    /**
     * Deterministic readiness gate for fallback extensions (uBlock Origin & Media Detector).
     * Ensures extensions are installed, granted required permissions, and explicitly allowed
     * in private browsing before navigation occurs.
     */
    suspend fun ensureExtensionsReady(timeoutMs: Long = 15000L): Boolean {
        if (_uBlockActive.value && _mediaDetectorActive.value) {
            return true
        }
        return initMutex.withLock {
            if (_uBlockActive.value && _mediaDetectorActive.value) {
                return@withLock true
            }
            withContext(Dispatchers.IO) {
                ExtensionPermissionPolicy.registerBundledManifests(context)
            }
            withContext(Dispatchers.Main) {
                runCatching {
                    withTimeout(timeoutMs) {
                        val controller = runtime.webExtensionController
                        ensurePromptDelegate(controller)
                        removeRetiredExtension(controller)
                        val ublockXpi = withContext(Dispatchers.IO) {
                            seedUblockIfMissing()
                            val xpiDir = PathGuards.requireInside(
                                context.filesDir,
                                File(context.filesDir, "extensions/xpis"),
                                createDirectory = true,
                            )
                            PathGuards.requireInside(xpiDir, File(xpiDir, "ublock.xpi")).also { file ->
                                if (file.exists() && file.length() > 0L) {
                                    verifyApprovedUblockXpi(file)
                                }
                            }
                        }

                        // 1. Install & Register Media Detector WebExtension (internal bridge)
                        if (!_mediaDetectorActive.value) {
                            Log.i(TAG, "Installing Media Detector extension...")
                            val detector = runCatching {
                                controller.ensureBuiltIn(
                                    "resource://android/assets/extensions/media-detector/",
                                    MEDIA_DETECTOR_ID
                                ).awaitResult()
                            }.getOrNull() ?: throw IllegalStateException("Media Detector returned null")
                            val metaCheck = ExtensionPermissionPolicy.verifyInstalledMetaDataDetailed(detector.id, detector.metaData)
                            if (!metaCheck.allowed) {
                                throw SecurityException("Media Detector rejected: ${metaCheck.reason}")
                            }

                            val effectiveDetector = ensureAllowedInPrivateBrowsing(controller, detector, MEDIA_DETECTOR_ID)
                            detector.setMessageDelegate(mediaBridge, "browser")
                            effectiveDetector.setMessageDelegate(mediaBridge, "browser")
                            mediaDetector = effectiveDetector
                            Log.i(
                                TAG,
                                "Media Detector active and allowedInPrivateBrowsing=${effectiveDetector.metaData.allowedInPrivateBrowsing}: ${effectiveDetector.id}",
                            )
                            _mediaDetectorActive.value = true
                        }

                        // 2. Install & Register uBlock Origin WebExtension from intact XPI
                        if (!_uBlockActive.value) {
                            if (!ublockXpi.exists() || ublockXpi.length() == 0L) {
                                throw java.io.FileNotFoundException("uBlock XPI missing before Browser Fallback readiness")
                            }
                            Log.i(TAG, "Installing uBlock Origin extension from intact XPI...")
                            ensurePromptDelegate(controller)
                            ExtensionPermissionPolicy.clearApprovedGrantsForVerifiedInstall(UBLOCK_ID)
                            val ublock = installExtensionInternal(controller, "file://${ublockXpi.absolutePath}", UBLOCK_ID)
                                ?: throw IllegalStateException("uBlock Origin returned null")
                            val metaCheck = ExtensionPermissionPolicy.verifyInstalledMetaDataDetailed(ublock.id, ublock.metaData)
                            if (!metaCheck.allowed) {
                                throw SecurityException("uBlock Origin rejected: ${metaCheck.reason}")
                            }

                            val privateUblock = ensureAllowedInPrivateBrowsing(controller, ublock, UBLOCK_ID)
                            Log.i(
                                TAG,
                                "uBlock Origin active v${privateUblock.metaData.version} allowedInPrivateBrowsing=${privateUblock.metaData.allowedInPrivateBrowsing}",
                            )
                            _uBlockActive.value = true
                        }

                        true
                    }
                }.getOrElse { error ->
                    val detail = ComponentFailureFormatter.format(error)
                    Log.e(TAG, "Failed to ensure extensions ready within ${timeoutMs}ms: $detail", error)
                    false
                }
            }
        }
    }

    private suspend fun removeRetiredExtension(controller: WebExtensionController) {
        val installed = controller.list().awaitResult()
            ?.firstOrNull { it.id == RETIRED_WEB_EXTENSION_ID }
        if (installed != null) {
            val removed = runCatching {
                controller.uninstall(installed).awaitResult()
                controller.list().awaitResult()?.none { it.id == RETIRED_WEB_EXTENSION_ID } == true
            }.onFailure { error ->
                Log.w(TAG, "Could not uninstall a retired browser extension: ${error.message}")
            }.getOrDefault(false)
            if (removed) {
                Log.i(TAG, "Removed a retired browser extension")
            } else {
                Log.w(TAG, "A retired browser extension remains in the GeckoView profile")
            }
        }

        val retiredXpi = java.io.File(context.filesDir, "extensions/xpis/puemos.xpi")
        if (retiredXpi.exists() && !retiredXpi.delete()) {
            Log.w(TAG, "Could not remove a retired browser extension asset")
        }
    }

    private fun ensurePromptDelegate(controller: WebExtensionController) {
        if (controller.promptDelegate == null) {
            controller.promptDelegate = createPromptDelegate()
        }
    }

    private suspend fun installExtensionInternal(controller: WebExtensionController, uri: String, id: String): WebExtension? {
        return if (uri.startsWith("resource://")) {
            controller.ensureBuiltIn(uri, id).awaitResult()
        } else {
            val list = controller.list().awaitResult() ?: emptyList()
            val existing = list.firstOrNull { it.id == id }
            if (existing != null) {
                runCatching { controller.uninstall(existing).awaitResult() }
            }
            controller.install(uri, WebExtensionController.INSTALLATION_METHOD_FROM_FILE).awaitResult()
        }
    }

    private suspend fun ensureAllowedInPrivateBrowsing(
        controller: WebExtensionController,
        extension: WebExtension,
        expectedId: String,
    ): WebExtension {
        var current = controller.setAllowedInPrivateBrowsing(extension, true).awaitResult() ?: extension
        val refreshedList = controller.list().awaitResult() ?: emptyList()
        current = refreshedList.firstOrNull { it.id == expectedId } ?: current
        if (!current.metaData.allowedInPrivateBrowsing) {
            current = controller.setAllowedInPrivateBrowsing(current, true).awaitResult() ?: current
            val secondReadback = controller.list().awaitResult() ?: emptyList()
            current = secondReadback.firstOrNull { it.id == expectedId } ?: current
        }
        if (!current.metaData.allowedInPrivateBrowsing) {
            throw SecurityException("Extension $expectedId is not allowed in private browsing after verification")
        }
        return current
    }

    /**
     * Installs or updates a WebExtension from an intact verified XPI file and asserts that GeckoView
     * registers it as active with matching ID, version, metadata policy, and private browsing access.
     */
    suspend fun installAndVerifyExtension(
        xpiFile: java.io.File,
        expectedId: String,
        expectedVersion: String,
    ): WebExtension = withContext(Dispatchers.IO) {
        if (!xpiFile.exists() || xpiFile.length() == 0L) {
            throw java.io.FileNotFoundException("XPI file does not exist or is empty: ${xpiFile.absolutePath}")
        }
        ExtensionPermissionPolicy.registerBundledManifests(context)
        verifyExtensionXpi(xpiFile, expectedId, expectedVersion)
        withContext(Dispatchers.Main) {
            val controller = runtime.webExtensionController
            ensurePromptDelegate(controller)
            ExtensionPermissionPolicy.clearApprovedGrantsForVerifiedInstall(expectedId)
            val fileUri = "file://${xpiFile.absolutePath}"
            Log.i(TAG, "Installing WebExtension $expectedId from $fileUri...")

            val extension = installExtensionInternal(controller, fileUri, expectedId)
                ?: throw IllegalStateException("GeckoView WebExtensionController returned null for $expectedId")

            val confirmedExt = ensureAllowedInPrivateBrowsing(controller, extension, expectedId)
            val metaCheck = ExtensionPermissionPolicy.verifyInstalledMetaDataDetailed(confirmedExt.id, confirmedExt.metaData)
            if (!metaCheck.allowed) {
                throw SecurityException("Installed extension metadata rejected for $expectedId: ${metaCheck.reason}")
            }

            val actualId = confirmedExt.id
            val actualVersion = confirmedExt.metaData.version.trim()
            val isEnabled = confirmedExt.metaData.enabled

            if (actualId != expectedId) {
                throw SecurityException("Runtime verification failed: expected extension ID '$expectedId', got '$actualId'")
            }
            if (actualVersion.isNotBlank() && ComponentUpdateManager.cleanVersionString(actualVersion) != ComponentUpdateManager.cleanVersionString(expectedVersion)) {
                throw IllegalStateException("Runtime verification failed: expected version '$expectedVersion', got '$actualVersion'")
            }
            if (!isEnabled) {
                throw IllegalStateException("Runtime verification failed: extension $expectedId is not enabled in GeckoView")
            }

            if (expectedId == UBLOCK_ID) {
                _uBlockActive.value = true
            }
            Log.i(
                TAG,
                "WebExtension verified active in GeckoView: $actualId v$actualVersion allowedInPrivateBrowsing=${confirmedExt.metaData.allowedInPrivateBrowsing}",
            )
            confirmedExt
        }
    }

    /**
     * Restores previous known-good extension state in GeckoView if an update or verification fails.
     */
    suspend fun rollbackExtension(previousXpi: java.io.File?, extensionId: String) = withContext(Dispatchers.IO) {
        runCatching {
            ExtensionPermissionPolicy.registerBundledManifests(context)
            val verifiedRestoreXpi = if (
                previousXpi != null &&
                previousXpi.exists() &&
                previousXpi.length() > 0L &&
                runCatching { verifyExtensionXpi(previousXpi, extensionId, "") }.isSuccess
            ) {
                previousXpi
            } else {
                val assetName = "ublock.xpi"
                val xpiDir = PathGuards.requireInside(
                    context.filesDir,
                    java.io.File(context.filesDir, "extensions/xpis"),
                    createDirectory = true,
                )
                val targetXpi = PathGuards.requireInside(xpiDir, java.io.File(xpiDir, assetName))
                if (targetXpi.exists()) targetXpi.delete()
                seedBundledExtensionIfMissing(assetName)
                targetXpi.takeIf { it.exists() && it.length() > 0L }?.also {
                    verifyExtensionXpi(it, extensionId, "")
                }
            }

            if (verifiedRestoreXpi != null) {
                withContext(Dispatchers.Main) {
                    val controller = runtime.webExtensionController
                    ensurePromptDelegate(controller)
                    ExtensionPermissionPolicy.clearApprovedGrantsForVerifiedInstall(extensionId)
                    val restored = installExtensionInternal(controller, "file://${verifiedRestoreXpi.absolutePath}", extensionId)
                    if (restored != null) {
                        val confirmed = ensureAllowedInPrivateBrowsing(controller, restored, extensionId)
                        if (extensionId == UBLOCK_ID) {
                            _uBlockActive.value = confirmed.metaData.enabled && confirmed.metaData.allowedInPrivateBrowsing
                        }
                    }
                }
            }
            Log.i(TAG, "Rollback completed for extension: $extensionId")
        }.onFailure { error ->
            Log.e(TAG, "Rollback encountered error for $extensionId: ${ComponentFailureFormatter.format(error)}", error)
        }
    }

    fun seedBundledExtensionsIfMissing() {
        seedBundledExtensionIfMissing("ublock.xpi")
    }

    private fun seedUblockIfMissing() {
        seedBundledExtensionIfMissing("ublock.xpi")
    }

    private fun verifyApprovedUblockXpi(xpiFile: java.io.File): SecureComponentUpdater.XpiValidationResult {
        return verifyExtensionXpi(xpiFile, UBLOCK_ID, "")
    }

    private fun verifyExtensionXpi(
        xpiFile: java.io.File,
        expectedId: String,
        expectedVersion: String,
    ): SecureComponentUpdater.XpiValidationResult {
        val result = XpiSignatureVerifier.verifyXpi(
            xpiFile = xpiFile,
            expectedId = expectedId,
            expectedVersion = expectedVersion,
            installedGeckoVersion = SecureComponentUpdater.getInstalledGeckoViewVersion(),
            trustedCaSpkiSha256 = SecureComponentUpdater.TRUSTED_EXTENSION_CA_SPKI_SHA256,
        )
        if (expectedId == UBLOCK_ID) {
            val cleanVer = ComponentUpdateManager.cleanVersionString(result.version)
            if (ComponentUpdateManager.isNewerVersion(SecureComponentUpdater.BUNDLED_UBLOCK_VERSION, cleanVer)) {
                throw SecurityException(
                    "Extension version v$cleanVer is below bundled floor v${SecureComponentUpdater.BUNDLED_UBLOCK_VERSION} for $expectedId"
                )
            }
            if (cleanVer == SecureComponentUpdater.BUNDLED_UBLOCK_VERSION) {
                val actualSha = XpiSignatureVerifier.sha256Hex(xpiFile)
                if (!actualSha.equals(SecureComponentUpdater.BUNDLED_UBLOCK_SHA256, ignoreCase = true)) {
                    throw SecurityException(
                        "SHA-256 mismatch for bundled ublock v$cleanVer: expected ${SecureComponentUpdater.BUNDLED_UBLOCK_SHA256}, got $actualSha"
                    )
                }
            }
            val manifest = ExtensionPermissionPolicy.readManifestFromXpi(xpiFile)
            ExtensionPermissionPolicy.registerVerifiedManifestJson(expectedId, manifest)
        }
        return result
    }

    private fun seedBundledExtensionIfMissing(assetName: String) {
        val xpiDir = PathGuards.requireInside(
            context.filesDir,
            java.io.File(context.filesDir, "extensions/xpis"),
            createDirectory = true,
        )
        val targetXpi = PathGuards.requireInside(xpiDir, java.io.File(xpiDir, assetName))
        if (targetXpi.exists() && targetXpi.length() > 0L) {
            val valid = runCatching {
                verifyApprovedUblockXpi(targetXpi)
                true
            }.onFailure { err ->
                Log.w(TAG, "Extension signature validation failed for active $assetName (${err.message}); deleting and re-seeding bundled XPI")
            }.getOrDefault(false)
            if (valid) return
            targetXpi.delete()
        }

        val tmpXpi = java.io.File(xpiDir, "$assetName.seed.tmp")
        runCatching {
            if (tmpXpi.exists()) tmpXpi.delete()
            context.assets.open("extensions/$assetName").use { input ->
                tmpXpi.outputStream().use { output -> input.copyTo(output) }
            }
            verifyApprovedUblockXpi(tmpXpi)
            if (targetXpi.exists()) targetXpi.delete()
            if (!tmpXpi.renameTo(targetXpi)) {
                tmpXpi.copyTo(targetXpi, overwrite = true)
                tmpXpi.delete()
            }
            Log.i(TAG, "Seeded and cryptographically verified bundled $assetName (${targetXpi.length()} bytes)")
        }.onFailure { err ->
            if (tmpXpi.exists()) tmpXpi.delete()
            Log.e(TAG, "Failed to verify/seed bundled $assetName: ${err.message}", err)
        }
    }

    suspend fun getInstalledExtensionVersion(id: String): String? = withContext(Dispatchers.Main) {
        runCatching {
            ensureExtensionsReady()
            if (!_isReady.value) return@runCatching null
            val controller = runtime.webExtensionController
            val list = controller.list().awaitResult() ?: emptyList()
            val ext = list.firstOrNull { it.id == id }
            ext?.metaData?.version?.trim()?.ifBlank { null }
        }.getOrNull()
    }

    /**
     * Clears all browser session data (cookies, storage, auth sessions, site data, caches)
     * from GeckoView runtime storage and clears in-memory media bridge candidates.
     * Guaranteed NOT to modify download history, queue state, settings, or diagnostic logs.
     */
    suspend fun clearBrowserSession(): Boolean = withContext(Dispatchers.Main) {
        runCatching {
            val flags = StorageController.ClearFlags.COOKIES or
                StorageController.ClearFlags.DOM_STORAGES or
                StorageController.ClearFlags.AUTH_SESSIONS or
                StorageController.ClearFlags.SITE_DATA or
                StorageController.ClearFlags.ALL_CACHES
            runtime.storageController.clearData(flags).awaitResult()
            mediaBridge.clear()
            Log.i(TAG, "Browser session cleared successfully")
            true
        }.getOrElse { error ->
            Log.e(TAG, "Failed to clear browser session: ${error.message}", error)
            false
        }
    }

    companion object {
        private const val TAG = "VRKA-GeckoRuntime"
        const val UBLOCK_ID = "uBlock0@raymondhill.net"
        const val MEDIA_DETECTOR_ID = "media-detector@vrka.mvrk.com"
        private const val RETIRED_WEB_EXTENSION_ID = "{e3ec0551-9bfa-4233-b9dd-6b36f6a80962}"
        private const val MEDIA_DETECTOR_ASSET_DIR = "extensions/media-detector"

        @Volatile
        private var INSTANCE: GeckoRuntimeManager? = null

        fun getInstance(context: Context): GeckoRuntimeManager {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: GeckoRuntimeManager(context.applicationContext).also { INSTANCE = it }
            }
        }
    }
}

/**
 * Explicit per-extension permission, origin, private-browsing, and update-expansion policy for
 * GeckoView WebExtensions. Both allowlisted extensions operate exclusively inside Browser
 * Fallback's `usePrivateMode(true)` sessions and only `"none"` (zero telemetry) data-collection
 * declarations are permitted.
 */
internal object ExtensionPermissionPolicy {
    private data class ExtensionSpec(
        val allowedPermissions: Set<String>,
        val allowedOrigins: Set<String>,
        val allowPrivateBrowsing: Boolean,
    )

    private data class ApprovedSnapshot(
        val permissions: Set<String>,
        val origins: Set<String>,
    )

    internal data class InstallEvaluation(
        val response: WebExtension.PermissionPromptResponse,
        val reason: String,
    )

    internal data class UpdateEvaluation(
        val allowOrDeny: AllowOrDeny,
        val reason: String,
    )

    internal data class MetaDataEvaluation(
        val allowed: Boolean,
        val reason: String,
    )

    internal data class ReadinessEvaluation(
        val healthy: Boolean,
        val reason: String,
    )

    private val UBLOCK_SAFE_CAPABILITY_BOUND = setOf(
        "activeTab",
        "alarms",
        "contextMenus",
        "declarativeNetRequest",
        "declarativeNetRequestFeedback",
        "dns",
        "menus",
        "privacy",
        "publicSuffix",
        "scripting",
        "storage",
        "tabs",
        "unlimitedStorage",
        "webNavigation",
        "webRequest",
        "webRequestBlocking",
        "<all_urls>",
        "*://*/*",
        "http://*/*",
        "https://*/*",
        "ws://*/*",
        "wss://*/*",
        "file://*/*",
    )

    private val MEDIA_DETECTOR_SAFE_CAPABILITY_BOUND = setOf(
        "webRequest",
        "tabs",
        "nativeMessaging",
        "geckoViewAddons",
        "<all_urls>",
    )

    private val BASELINE_ORIGINS = setOf(
        "<all_urls>",
        "*://*/*",
        "http://*/*",
        "https://*/*",
        "ws://*/*",
        "wss://*/*",
        "file://*/*",
    )

    private val baselineAllowlist: Map<String, ExtensionSpec> = mapOf(
        GeckoRuntimeManager.UBLOCK_ID to ExtensionSpec(
            allowedPermissions = setOf(
                "alarms",
                "dns",
                "menus",
                "privacy",
                "storage",
                "tabs",
                "unlimitedStorage",
                "webNavigation",
                "webRequest",
                "webRequestBlocking",
                "<all_urls>",
            ),
            allowedOrigins = BASELINE_ORIGINS,
            allowPrivateBrowsing = true,
        ),
        GeckoRuntimeManager.MEDIA_DETECTOR_ID to ExtensionSpec(
            allowedPermissions = MEDIA_DETECTOR_SAFE_CAPABILITY_BOUND,
            allowedOrigins = setOf("<all_urls>", "http://*/*", "https://*/*"),
            allowPrivateBrowsing = true,
        ),
    )

    private val dynamicAllowlist = ConcurrentHashMap<String, ExtensionSpec>()
    private val approvedGrants = ConcurrentHashMap<String, ApprovedSnapshot>()
    @Volatile
    private var bundledManifestsLoaded = false

    internal fun resetForTesting() {
        approvedGrants.clear()
        dynamicAllowlist.clear()
        bundledManifestsLoaded = false
    }

    internal fun clearApprovedGrantsForVerifiedInstall(extensionId: String) {
        approvedGrants.remove(extensionId)
    }

    internal fun registerBundledManifests(context: Context) {
        if (bundledManifestsLoaded) return
        runCatching {
            context.assets.open("extensions/media-detector/manifest.json").use { input ->
                val json = JSONObject(input.bufferedReader(Charsets.UTF_8).readText())
                registerVerifiedManifestJson(GeckoRuntimeManager.MEDIA_DETECTOR_ID, json)
            }
        }
        runCatching {
            val temp = File.createTempFile("vrka-bundled-ublock-", ".xpi", context.cacheDir)
            try {
                context.assets.open("extensions/ublock.xpi").use { input ->
                    temp.outputStream().use { output -> input.copyTo(output) }
                }
                val json = readManifestFromXpi(temp)
                registerVerifiedManifestJson(GeckoRuntimeManager.UBLOCK_ID, json)
            } finally {
                temp.delete()
            }
        }
        bundledManifestsLoaded = true
    }

    internal fun readManifestFromXpi(xpiFile: File): JSONObject =
        ZipFile(xpiFile).use { zip ->
            val entry = zip.getEntry("manifest.json")
                ?: throw SecurityException("Extension archive missing manifest.json")
            val text = zip.getInputStream(entry).bufferedReader(Charsets.UTF_8).readText()
            JSONObject(text)
        }

    internal fun registerVerifiedManifestJson(extensionId: String, manifest: JSONObject) {
        val base = baselineAllowlist[extensionId]
            ?: throw SecurityException("Cannot register manifest for unknown extension: $extensionId")
        val bound = capabilityBoundFor(extensionId)

        val declaredPerms = LinkedHashSet<String>()
        val declaredOrigins = LinkedHashSet<String>()
        manifest.optJSONArray("permissions")?.collectStringItems { item ->
            if (looksLikeHostPattern(item)) declaredOrigins += item else declaredPerms += item
        }
        manifest.optJSONArray("host_permissions")?.collectStringItems { declaredOrigins += it }
        manifest.optJSONArray("content_scripts")?.let { scripts ->
            for (i in 0 until scripts.length()) {
                scripts.optJSONObject(i)?.optJSONArray("matches")?.collectStringItems { declaredOrigins += it }
            }
        }

        val dataCollection = extractDataCollectionRequired(manifest)
        if (!isZeroDataCollection(dataCollection)) {
            throw SecurityException(
                "Manifest for $extensionId declares disallowed data collection permissions: ${dataCollection.joinToString()}"
            )
        }

        val unsafePerms = declaredPerms.filter { it !in bound }
        if (unsafePerms.isNotEmpty()) {
            throw SecurityException(
                "Manifest for $extensionId declares unapproved capabilities: ${unsafePerms.joinToString()}"
            )
        }
        val unsafeOrigins = declaredOrigins.filterNot { isSafeOriginPattern(it) }
        if (unsafeOrigins.isNotEmpty()) {
            throw SecurityException(
                "Manifest for $extensionId declares disallowed origins: ${unsafeOrigins.joinToString()}"
            )
        }

        val existing = dynamicAllowlist[extensionId] ?: base
        dynamicAllowlist[extensionId] = existing.copy(
            allowedPermissions = existing.allowedPermissions + declaredPerms,
            allowedOrigins = existing.allowedOrigins + declaredOrigins,
        )
    }

    internal fun evaluateManifestReadiness(extensionId: String, manifest: JSONObject): ReadinessEvaluation {
        val perms = mutableListOf<String>()
        val origins = mutableListOf<String>()
        manifest.optJSONArray("permissions")?.collectStringItems { item ->
            if (looksLikeHostPattern(item)) origins += item else perms += item
        }
        manifest.optJSONArray("host_permissions")?.collectStringItems { origins += it }
        manifest.optJSONArray("content_scripts")?.let { scripts ->
            for (i in 0 until scripts.length()) {
                scripts.optJSONObject(i)?.optJSONArray("matches")?.collectStringItems { origins += it }
            }
        }
        val dataCollection = extractDataCollectionRequired(manifest)
        val spec = currentSpec(extensionId)
            ?: return ReadinessEvaluation(false, "Unknown extension $extensionId")
        val rejection = rejectionReason(
            spec = spec,
            permissions = perms.toTypedArray(),
            origins = origins.toTypedArray(),
            dataCollectionPermissions = dataCollection,
        )
        return if (rejection == null && spec.allowPrivateBrowsing) {
            ReadinessEvaluation(true, "all ${perms.size} permissions and ${origins.size} origins within policy")
        } else {
            ReadinessEvaluation(false, rejection ?: "private browsing disabled")
        }
    }

    fun evaluateInstallPrompt(
        extensionId: String,
        permissions: Array<out String>,
        origins: Array<out String>,
        dataCollectionPermissions: Array<out String>,
    ): WebExtension.PermissionPromptResponse =
        evaluateInstallPromptDetailed(extensionId, permissions, origins, dataCollectionPermissions).response

    internal fun evaluateInstallPromptDetailed(
        extensionId: String,
        permissions: Array<out String>,
        origins: Array<out String>,
        dataCollectionPermissions: Array<out String>,
    ): InstallEvaluation {
        val spec = currentSpec(extensionId)
        if (spec == null) {
            approvedGrants.remove(extensionId)
            return InstallEvaluation(
                WebExtension.PermissionPromptResponse(false, false, false),
                "unknown extension '$extensionId'",
            )
        }
        val rejection = rejectionReason(spec, permissions, origins, dataCollectionPermissions)
        if (rejection != null) {
            approvedGrants.remove(extensionId)
            return InstallEvaluation(
                WebExtension.PermissionPromptResponse(false, false, false),
                rejection,
            )
        }
        approvedGrants[extensionId] = ApprovedSnapshot(
            permissions = permissions.toSet(),
            origins = origins.toSet(),
        )
        return InstallEvaluation(
            response = WebExtension.PermissionPromptResponse(
                /* isPermissionsGranted = */ true,
                /* isPrivateModeGranted = */ spec.allowPrivateBrowsing,
                /* isTechnicalAndInteractionDataGranted = */ false,
            ),
            reason = "allowlisted",
        )
    }

    fun evaluateUpdatePrompt(
        extensionId: String,
        permissions: Array<out String>,
        origins: Array<out String>,
        dataCollectionPermissions: Array<out String>,
    ): AllowOrDeny =
        evaluateUpdatePromptDetailed(extensionId, permissions, origins, dataCollectionPermissions).allowOrDeny

    internal fun evaluateUpdatePromptDetailed(
        extensionId: String,
        permissions: Array<out String>,
        origins: Array<out String>,
        dataCollectionPermissions: Array<out String>,
    ): UpdateEvaluation {
        val spec = currentSpec(extensionId)
            ?: return UpdateEvaluation(AllowOrDeny.DENY, "unknown extension '$extensionId'")
        val rejection = rejectionReason(spec, permissions, origins, dataCollectionPermissions)
        if (rejection != null) {
            approvedGrants.remove(extensionId)
            return UpdateEvaluation(AllowOrDeny.DENY, rejection)
        }
        val previous = approvedGrants[extensionId]
        if (previous != null) {
            val expandedPermissions = permissions.filter { it !in previous.permissions }
            val expandedOrigins = origins.filter { it !in previous.origins }
            if (expandedPermissions.isNotEmpty() || expandedOrigins.isNotEmpty()) {
                // Force explicit re-approval if an update widens permissions beyond what was granted.
                approvedGrants.remove(extensionId)
                return UpdateEvaluation(
                    AllowOrDeny.DENY,
                    "permission expansion denied (permissions=$expandedPermissions origins=$expandedOrigins)",
                )
            }
        }
        return UpdateEvaluation(AllowOrDeny.ALLOW, "allowlisted update")
    }

    fun evaluateOptionalPrompt(
        @Suppress("UNUSED_PARAMETER") extensionId: String,
        @Suppress("UNUSED_PARAMETER") permissions: Array<out String>,
        @Suppress("UNUSED_PARAMETER") origins: Array<out String>,
        @Suppress("UNUSED_PARAMETER") dataCollectionPermissions: Array<out String>,
    ): AllowOrDeny = AllowOrDeny.DENY

    fun verifyInstalledMetaData(extensionId: String, metaData: WebExtension.MetaData?): Boolean =
        verifyInstalledMetaDataDetailed(extensionId, metaData).allowed

    internal fun verifyInstalledMetaDataDetailed(
        extensionId: String,
        metaData: WebExtension.MetaData?,
    ): MetaDataEvaluation {
        val spec = currentSpec(extensionId)
            ?: return MetaDataEvaluation(false, "unknown extension '$extensionId'")
        if (metaData == null) return MetaDataEvaluation(true, "no metadata returned")
        val requiredPermissions = metaData.requiredPermissions.orEmpty()
        val requiredOrigins = metaData.requiredOrigins.orEmpty()
        val requiredDataCollection = metaData.requiredDataCollectionPermissions.orEmpty()
        val rejection = rejectionReason(spec, requiredPermissions, requiredOrigins, requiredDataCollection)
        if (rejection != null) {
            return MetaDataEvaluation(false, rejection)
        }
        approvedGrants.putIfAbsent(
            extensionId,
            ApprovedSnapshot(
                permissions = requiredPermissions.toSet(),
                origins = requiredOrigins.toSet(),
            ),
        )
        return MetaDataEvaluation(true, "allowlisted")
    }

    internal fun isZeroDataCollection(dataCollectionPermissions: Array<out String>): Boolean =
        dataCollectionPermissions.all { it.equals("none", ignoreCase = true) }

    private fun currentSpec(extensionId: String): ExtensionSpec? =
        dynamicAllowlist[extensionId] ?: baselineAllowlist[extensionId]

    private fun capabilityBoundFor(extensionId: String): Set<String> = when (extensionId) {
        GeckoRuntimeManager.UBLOCK_ID -> UBLOCK_SAFE_CAPABILITY_BOUND
        GeckoRuntimeManager.MEDIA_DETECTOR_ID -> MEDIA_DETECTOR_SAFE_CAPABILITY_BOUND
        else -> emptySet()
    }

    private fun rejectionReason(
        spec: ExtensionSpec,
        permissions: Array<out String>,
        origins: Array<out String>,
        dataCollectionPermissions: Array<out String>,
    ): String? {
        if (!isZeroDataCollection(dataCollectionPermissions)) {
            val bad = dataCollectionPermissions.filterNot { it.equals("none", ignoreCase = true) }
            return "disallowed data collection permissions=$bad"
        }
        val badPermissions = permissions.filter { it !in spec.allowedPermissions }
        if (badPermissions.isNotEmpty()) {
            return "unapproved permissions=$badPermissions"
        }
        val allUrlsApproved = "<all_urls>" in spec.allowedOrigins || "*://*/*" in spec.allowedOrigins
        val badOrigins = origins.filterNot { origin ->
            origin in spec.allowedOrigins || (allUrlsApproved && isSafeOriginPattern(origin))
        }
        if (badOrigins.isNotEmpty()) {
            return "unapproved origins=$badOrigins"
        }
        return null
    }

    private fun looksLikeHostPattern(item: String): Boolean =
        item == "<all_urls>" || "://" in item

    private fun isSafeOriginPattern(origin: String): Boolean {
        val trimmed = origin.trim()
        if (trimmed in BASELINE_ORIGINS) return true
        return trimmed.startsWith("https://") ||
            trimmed.startsWith("http://") ||
            trimmed.startsWith("*://")
    }

    private fun extractDataCollectionRequired(manifest: JSONObject): Array<String> {
        val gecko = manifest.optJSONObject("browser_specific_settings")?.optJSONObject("gecko")
            ?: manifest.optJSONObject("applications")?.optJSONObject("gecko")
        val dataCollection = gecko?.optJSONObject("data_collection_permissions") ?: return emptyArray()
        val required = dataCollection.optJSONArray("required") ?: return emptyArray()
        val list = ArrayList<String>(required.length())
        required.collectStringItems { list += it }
        return list.toTypedArray()
    }

    private inline fun JSONArray.collectStringItems(action: (String) -> Unit) {
        for (i in 0 until length()) {
            val item = optString(i).trim()
            if (item.isNotBlank()) action(item)
        }
    }
}

internal suspend fun <T> GeckoResult<T>.awaitResult(): T? =
    kotlinx.coroutines.suspendCancellableCoroutine { continuation ->
        accept(
            { value ->
                if (continuation.isActive) {
                    continuation.resume(value)
                }
            },
            { error ->
                if (continuation.isActive) {
                    continuation.resumeWithException(
                        error ?: RuntimeException("GeckoResult completed exceptionally with null error")
                    )
                }
            }
        )
    }
