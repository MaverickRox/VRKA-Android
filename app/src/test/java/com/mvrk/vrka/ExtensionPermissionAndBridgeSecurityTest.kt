package com.mvrk.vrka

import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
