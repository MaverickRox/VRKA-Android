package com.mvrk.vrka

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mozilla.geckoview.AllowOrDeny
import org.mozilla.geckoview.WebExtension
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ExtensionPermissionAndBridgeSecurityTest {

    @Before
    fun setUp() {
        ExtensionPermissionPolicy.resetForTesting()
    }

    @After
    fun tearDown() {
        ExtensionPermissionPolicy.resetForTesting()
    }

    @Test
    fun installPromptAllowsPinnedExtensionsOnlyAndAlwaysDeniesTelemetryData() {
        val detectorGrant = ExtensionPermissionPolicy.evaluateInstallPrompt(
            extensionId = GeckoRuntimeManager.MEDIA_DETECTOR_ID,
            permissions = arrayOf("webRequest", "tabs", "nativeMessaging", "geckoViewAddons"),
            origins = arrayOf("<all_urls>"),
            dataCollectionPermissions = emptyArray(),
        )
        assertEquals(true, detectorGrant.isPermissionsGranted)
        assertEquals(true, detectorGrant.isPrivateModeGranted)
        assertEquals(false, detectorGrant.isTechnicalAndInteractionDataGranted)

        val ublockGrant = ExtensionPermissionPolicy.evaluateInstallPrompt(
            extensionId = GeckoRuntimeManager.UBLOCK_ID,
            permissions = arrayOf("webRequest", "webRequestBlocking", "tabs", "storage"),
            origins = arrayOf("<all_urls>"),
            dataCollectionPermissions = emptyArray(),
        )
        assertEquals(true, ublockGrant.isPermissionsGranted)
        assertEquals(true, ublockGrant.isPrivateModeGranted)
        assertEquals(false, ublockGrant.isTechnicalAndInteractionDataGranted)

        // Media detector must NEVER receive webRequestBlocking.
        val detectorBlocking = ExtensionPermissionPolicy.evaluateInstallPrompt(
            extensionId = GeckoRuntimeManager.MEDIA_DETECTOR_ID,
            permissions = arrayOf("webRequest", "webRequestBlocking", "tabs", "nativeMessaging"),
            origins = arrayOf("<all_urls>"),
            dataCollectionPermissions = emptyArray(),
        )
        assertEquals(false, detectorBlocking.isPermissionsGranted)
        assertEquals(false, detectorBlocking.isPrivateModeGranted)
        assertEquals(false, detectorBlocking.isTechnicalAndInteractionDataGranted)

        // Unknown extension is completely denied including private browsing.
        val unknown = ExtensionPermissionPolicy.evaluateInstallPrompt(
            extensionId = "rogue@extension.invalid",
            permissions = arrayOf("webRequest", "tabs"),
            origins = arrayOf("<all_urls>"),
            dataCollectionPermissions = emptyArray(),
        )
        assertEquals(false, unknown.isPermissionsGranted)
        assertEquals(false, unknown.isPrivateModeGranted)
        assertEquals(false, unknown.isTechnicalAndInteractionDataGranted)

        // uBlock Origin v1.74.0+ declares data_collection_permissions.required = ["none"] in manifest.json.
        // "none" explicitly certifies zero telemetry and must be accepted alongside private browsing access.
        val ublockNoneCollection = ExtensionPermissionPolicy.evaluateInstallPrompt(
            extensionId = GeckoRuntimeManager.UBLOCK_ID,
            permissions = arrayOf(
                "alarms", "dns", "menus", "privacy", "storage", "tabs",
                "unlimitedStorage", "webNavigation", "webRequest", "webRequestBlocking",
            ),
            origins = arrayOf(
                "<all_urls>", "http://*/*", "https://*/*", "file://*/*",
                "https://easylist.to/*", "https://github.com/*",
            ),
            dataCollectionPermissions = arrayOf("none"),
        )
        assertEquals(true, ublockNoneCollection.isPermissionsGranted)
        assertEquals(true, ublockNoneCollection.isPrivateModeGranted)
        assertEquals(false, ublockNoneCollection.isTechnicalAndInteractionDataGranted)

        // Any extension requesting telemetry/data collection permissions is denied.
        val telemetry = ExtensionPermissionPolicy.evaluateInstallPrompt(
            extensionId = GeckoRuntimeManager.UBLOCK_ID,
            permissions = arrayOf("webRequest", "tabs"),
            origins = arrayOf("<all_urls>"),
            dataCollectionPermissions = arrayOf("technicalAndInteraction"),
        )
        assertEquals(false, telemetry.isPermissionsGranted)
        assertEquals(false, telemetry.isPrivateModeGranted)
        assertEquals(false, telemetry.isTechnicalAndInteractionDataGranted)

        // Mixing "none" with an actual collection category must also be rejected.
        val mixedTelemetry = ExtensionPermissionPolicy.evaluateInstallPrompt(
            extensionId = GeckoRuntimeManager.UBLOCK_ID,
            permissions = arrayOf("webRequest", "tabs"),
            origins = arrayOf("<all_urls>"),
            dataCollectionPermissions = arrayOf("none", "browsingActivity"),
        )
        assertEquals(false, mixedTelemetry.isPermissionsGranted)
        assertEquals(false, mixedTelemetry.isPrivateModeGranted)
        assertEquals(false, mixedTelemetry.isTechnicalAndInteractionDataGranted)

        // Unapproved privilege escalation (e.g. nativeMessaging / cookies on uBlock or chrome:// origins) is denied.
        val escalation = ExtensionPermissionPolicy.evaluateInstallPrompt(
            extensionId = GeckoRuntimeManager.UBLOCK_ID,
            permissions = arrayOf("webRequest", "nativeMessaging"),
            origins = arrayOf("<all_urls>"),
            dataCollectionPermissions = arrayOf("none"),
        )
        assertEquals(false, escalation.isPermissionsGranted)
        val chromeOriginEscalation = ExtensionPermissionPolicy.evaluateInstallPrompt(
            extensionId = GeckoRuntimeManager.UBLOCK_ID,
            permissions = arrayOf("webRequest"),
            origins = arrayOf("chrome://global/content/*"),
            dataCollectionPermissions = arrayOf("none"),
        )
        assertEquals(false, chromeOriginEscalation.isPermissionsGranted)
    }

    @Test
    fun bundledUblockStartupSelfCheckVerifiesManifestWithoutInitializingGeckoRuntime() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val runtimeManager = GeckoRuntimeManager.getInstance(app)
        val selfCheck = runtimeManager.performUblockStartupSelfCheck()

        assertTrue("Expected uBlock startup self-check to pass: ${selfCheck.detail}", selfCheck.healthy)
        assertTrue(selfCheck.privateBrowsingReady)
        assertNotNull(selfCheck.version)
        assertFalse(
            "Startup self-check must NOT force-create GeckoRuntime prematurely",
            runtimeManager.isReady.value,
        )

        // Bundled uBlock manifest permissions and origins must now also be authorized against install prompt.
        val manifest = JSONObject().apply {
            val bytes = app.assets.open("extensions/ublock.xpi").use { it.readBytes() }
            val temp = java.io.File.createTempFile("test-ubo-", ".xpi", app.cacheDir)
            try {
                temp.writeBytes(bytes)
                val parsed = ExtensionPermissionPolicy.readManifestFromXpi(temp)
                parsed.keys().forEach { k -> put(k, parsed.get(k)) }
            } finally {
                temp.delete()
            }
        }
        val readiness = ExtensionPermissionPolicy.evaluateManifestReadiness(GeckoRuntimeManager.UBLOCK_ID, manifest)
        assertTrue(readiness.reason, readiness.healthy)

        // Registered verified update manifest tolerates uBlock 1.77.4 capabilities (including publicSuffix).
        val updateManifest = JSONObject(manifest.toString()).apply {
            val perms = getJSONArray("permissions")
            perms.put("publicSuffix")
        }
        ExtensionPermissionPolicy.registerVerifiedManifestJson(GeckoRuntimeManager.UBLOCK_ID, updateManifest)
        val updatedGrant = ExtensionPermissionPolicy.evaluateInstallPrompt(
            extensionId = GeckoRuntimeManager.UBLOCK_ID,
            permissions = arrayOf(
                "alarms", "dns", "menus", "privacy", "publicSuffix", "storage", "tabs",
                "unlimitedStorage", "webNavigation", "webRequest", "webRequestBlocking",
            ),
            origins = arrayOf("<all_urls>", "http://*/*", "https://*/*", "file://*/*"),
            dataCollectionPermissions = arrayOf("none"),
        )
        assertEquals(true, updatedGrant.isPermissionsGranted)
        assertEquals(true, updatedGrant.isPrivateModeGranted)
        assertEquals(false, updatedGrant.isTechnicalAndInteractionDataGranted)
    }

    @Test
    fun updatePromptDeniesPermissionExpansionAndOptionalPromptsAreAlwaysDenied() {
        val initial = ExtensionPermissionPolicy.evaluateInstallPrompt(
            extensionId = GeckoRuntimeManager.MEDIA_DETECTOR_ID,
            permissions = arrayOf("webRequest", "tabs", "nativeMessaging"),
            origins = arrayOf("<all_urls>"),
            dataCollectionPermissions = emptyArray(),
        )
        assertEquals(true, initial.isPermissionsGranted)

        // Same or narrower set during update stays allowed.
        assertEquals(
            AllowOrDeny.ALLOW,
            ExtensionPermissionPolicy.evaluateUpdatePrompt(
                extensionId = GeckoRuntimeManager.MEDIA_DETECTOR_ID,
                permissions = arrayOf("webRequest", "tabs", "nativeMessaging"),
                origins = arrayOf("<all_urls>"),
                dataCollectionPermissions = emptyArray(),
            ),
        )

        // Adding a permission not previously granted (even within or outside allowlist) denies silent update.
        assertEquals(
            AllowOrDeny.DENY,
            ExtensionPermissionPolicy.evaluateUpdatePrompt(
                extensionId = GeckoRuntimeManager.MEDIA_DETECTOR_ID,
                permissions = arrayOf("webRequest", "tabs", "nativeMessaging", "geckoViewAddons"),
                origins = arrayOf("<all_urls>"),
                dataCollectionPermissions = emptyArray(),
            ),
        )

        // Optional permissions are always refused.
        assertEquals(
            AllowOrDeny.DENY,
            ExtensionPermissionPolicy.evaluateOptionalPrompt(
                extensionId = GeckoRuntimeManager.UBLOCK_ID,
                permissions = arrayOf("downloads"),
                origins = arrayOf("<all_urls>"),
                dataCollectionPermissions = emptyArray(),
            ),
        )
    }

    @Test
    fun mediaBridgeRejectsUntrustedExtensionIdContentScriptAndWrongNativeApp() {
        val bridge = GeckoMediaBridge()
        val payload = JSONObject().put(
            "type",
            "MEDIA_DETECTED",
        ).put(
            "candidate",
            JSONObject()
                .put("url", "https://cdn.example/video.mp4")
                .put("kind", "Video"),
        )

        val evilSender = fakeSender(
            extensionId = "evil@attacker.example",
            environmentType = WebExtension.MessageSender.ENV_TYPE_EXTENSION,
        )
        bridge.onMessage("browser", payload, evilSender)
        assertTrue(bridge.candidates.value.isEmpty())

        val contentScriptSender = fakeSender(
            extensionId = GeckoRuntimeManager.MEDIA_DETECTOR_ID,
            environmentType = WebExtension.MessageSender.ENV_TYPE_CONTENT_SCRIPT,
        )
        bridge.onMessage("browser", payload, contentScriptSender)
        assertTrue(bridge.candidates.value.isEmpty())

        val trustedSender = fakeSender(
            extensionId = GeckoRuntimeManager.MEDIA_DETECTOR_ID,
            environmentType = WebExtension.MessageSender.ENV_TYPE_EXTENSION,
        )
        bridge.onMessage("wrong-app", payload, trustedSender)
        assertTrue(bridge.candidates.value.isEmpty())

        assertTrue(bridge.isTrustedSender(trustedSender))
        assertFalse(bridge.isTrustedSender(evilSender))
        assertFalse(bridge.isTrustedSender(contentScriptSender))

        bridge.onMessage("browser", payload, trustedSender)
        assertEquals(1, bridge.candidates.value.size)
        assertEquals("https://cdn.example/video.mp4", bridge.candidates.value.single().url)
    }

    @Test
    fun mediaBridgeDropsRedactedAndNonAllowedHeadersAndValidatesChallengeSender() {
        val bridge = GeckoMediaBridge()
        val trustedSender = fakeSender(
            extensionId = GeckoRuntimeManager.MEDIA_DETECTOR_ID,
            environmentType = WebExtension.MessageSender.ENV_TYPE_EXTENSION,
        )
        val contentScriptSender = fakeSender(
            extensionId = GeckoRuntimeManager.MEDIA_DETECTOR_ID,
            environmentType = WebExtension.MessageSender.ENV_TYPE_CONTENT_SCRIPT,
        )

        val mediaPayload = JSONObject().put("type", "MEDIA_DETECTED").put(
            "candidate",
            JSONObject()
                .put("url", "https://cdn.example/video.mp4")
                .put("kind", "Video")
                .put(
                    "headers",
                    JSONObject()
                        .put("Authorization", "[REDACTED]")
                        .put("X-Auth-Token", "[REDACTED]")
                        .put("X-Custom-Secret", "raw-secret")
                        .put("Cookie", "sid=safe")
                        .put("User-Agent", "Mozilla/5.0"),
                ),
        )
        bridge.onMessage("browser", mediaPayload, trustedSender)
        val cand = bridge.candidates.value.single()
        assertFalse(cand.headers.values.any { it.contains("[REDACTED]") })
        assertFalse(cand.headers.containsKey("Authorization"))
        assertFalse(cand.headers.containsKey("X-Auth-Token"))
        assertFalse(cand.headers.containsKey("X-Custom-Secret"))
        assertEquals("sid=safe", cand.headers["Cookie"])
        assertEquals(3, cand.withheldHeaderCount)

        val challengePayload = JSONObject().put("type", "CHALLENGE_DETECTED").put(
            "challenge",
            JSONObject()
                .put("url", "https://challenges.cloudflare.com/cdn-cgi/challenge-platform/h/b")
                .put("tabId", 12)
                .put("statusCode", 403)
                .put("reason", "cf_mitigated"),
        )
        bridge.onMessage("browser", challengePayload, contentScriptSender)
        assertEquals(null, bridge.challengeSignal.value)

        bridge.onMessage("browser", challengePayload, trustedSender)
        val sig = bridge.challengeSignal.value
        assertTrue(sig != null)
        assertEquals(403, sig!!.statusCode)
        assertEquals("cf_mitigated", sig.reason)
    }

    private fun fakeSender(extensionId: String, environmentType: Int): WebExtension.MessageSender {
        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val theUnsafe = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
        val allocate = unsafeClass.getMethod("allocateInstance", Class::class.java)

        val ext = allocate.invoke(theUnsafe, WebExtension::class.java) as WebExtension
        WebExtension::class.java.getDeclaredField("id").apply { isAccessible = true }.set(ext, extensionId)

        val sender = allocate.invoke(theUnsafe, WebExtension.MessageSender::class.java) as WebExtension.MessageSender
        WebExtension.MessageSender::class.java.getDeclaredField("webExtension").apply { isAccessible = true }.set(sender, ext)
        WebExtension.MessageSender::class.java.getDeclaredField("environmentType").apply { isAccessible = true }.setInt(sender, environmentType)
        return sender
    }
}
