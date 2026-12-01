package com.mvrk.vrka

import android.Manifest
import android.app.Activity
import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.ComponentName
import android.content.IntentFilter
import android.content.pm.ActivityInfo
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
class AlertReadinessTest {

    private class FakeReadinessSource(
        override val sdkInt: Int,
        private val notificationsEnabled: Boolean,
        private val canShowRationale: Boolean,
        private val promotedAllowed: Boolean,
        private val blockedChannel: String? = null,
    ) : NotificationReadinessSource {
        override fun areNotificationsEnabled(): Boolean = notificationsEnabled
        override fun canShowRequestPermissionRationale(): Boolean = canShowRationale
        override fun canPostPromotedNotifications(): Boolean = promotedAllowed
        override fun blockedChannelId(preference: DownloadAlertStyle): String? = blockedChannel
    }

    private data class TableCase(
        val label: String,
        val sdk: Int,
        val notificationsEnabled: Boolean,
        val permissionAsked: Boolean,
        val canShowRationale: Boolean,
        val promotedAllowed: Boolean,
        val channelBlocked: Boolean,
        val expectedState: AlertReadinessState,
        val expectedAction: AlertReadinessAction,
    )

    @Test
    fun `resolveAlertReadiness table covers all blocker states across sdk 33, 35, and 36`() {
        val cases = listOf(
            // N0: notifications off, never asked (SDK 33, 35, 36)
            TableCase("sdk33 N0 never asked", 33, false, false, false, false, false, AlertReadinessState.N0, AlertReadinessAction.REQUEST_PERMISSION),
            TableCase("sdk35 N0 never asked", 35, false, false, false, false, false, AlertReadinessState.N0, AlertReadinessAction.REQUEST_PERMISSION),
            TableCase("sdk36 N0 never asked", 36, false, false, false, false, false, AlertReadinessState.N0, AlertReadinessAction.REQUEST_PERMISSION),
            // N0: asked once, Android still allows rationale retry
            TableCase("sdk36 N0 asked rationale true", 36, false, true, true, false, false, AlertReadinessState.N0, AlertReadinessAction.REQUEST_PERMISSION),
            // N1: notifications off, asked before, rationale false -> open Settings
            TableCase("sdk33 N1 permanent deny", 33, false, true, false, false, false, AlertReadinessState.N1, AlertReadinessAction.OPEN_APP_NOTIFICATION_SETTINGS),
            TableCase("sdk35 N1 permanent deny", 35, false, true, false, false, false, AlertReadinessState.N1, AlertReadinessAction.OPEN_APP_NOTIFICATION_SETTINGS),
            TableCase("sdk36 N1 permanent deny", 36, false, true, false, false, false, AlertReadinessState.N1, AlertReadinessAction.OPEN_APP_NOTIFICATION_SETTINGS),
            // N1: below SDK 33 (no runtime permission dialog exists)
            TableCase("sdk32 N1 off", 32, false, false, false, false, false, AlertReadinessState.N1, AlertReadinessAction.OPEN_APP_NOTIFICATION_SETTINGS),
            // L1: SDK 36 only when notifications on but promotion blocked
            TableCase("sdk36 L1 promoted blocked", 36, true, true, false, false, false, AlertReadinessState.L1, AlertReadinessAction.OPEN_LIVE_ALERT_SETTINGS),
            // SDK 33/35 ignore promotedAllowed=false and return OK if channels are enabled
            TableCase("sdk33 OK classic ready", 33, true, true, false, false, false, AlertReadinessState.OK, AlertReadinessAction.NONE),
            TableCase("sdk35 OK classic ready", 35, true, true, false, false, false, AlertReadinessState.OK, AlertReadinessAction.NONE),
            // C1: channel blocked while notifications and promotion allowed
            TableCase("sdk33 C1 channel blocked", 33, true, true, false, false, true, AlertReadinessState.C1, AlertReadinessAction.OPEN_CHANNEL_SETTINGS),
            TableCase("sdk35 C1 channel blocked", 35, true, true, false, false, true, AlertReadinessState.C1, AlertReadinessAction.OPEN_CHANNEL_SETTINGS),
            TableCase("sdk36 C1 channel blocked", 36, true, true, false, true, true, AlertReadinessState.C1, AlertReadinessAction.OPEN_CHANNEL_SETTINGS),
            // OK: SDK 36 all enabled
            TableCase("sdk36 OK live ready", 36, true, true, false, true, false, AlertReadinessState.OK, AlertReadinessAction.NONE),
        )

        for (case in cases) {
            val direct = resolveAlertReadiness(
                sdk = case.sdk,
                notificationsEnabled = case.notificationsEnabled,
                permissionAsked = case.permissionAsked,
                canShowRationale = case.canShowRationale,
                promotedAllowed = case.promotedAllowed,
                channelBlocked = case.channelBlocked,
            )
            assertEquals("${case.label} state", case.expectedState, direct.state)
            assertEquals("${case.label} action", case.expectedAction, direct.action)

            val fakeSource = FakeReadinessSource(
                sdkInt = case.sdk,
                notificationsEnabled = case.notificationsEnabled,
                canShowRationale = case.canShowRationale,
                promotedAllowed = case.promotedAllowed,
                blockedChannel = if (case.channelBlocked) DownloadNotifications.CHANNEL_ID else null,
            )
            assertEquals("${case.label} source", direct, fakeSource.evaluateReadiness(case.permissionAsked))
        }
    }

    @Test
    fun `on sdk 36 live alert card stays enabled across every state and keeps LIVE stored while effective is CLASSIC`() {
        val blockedStates = listOf(
            AlertReadiness(AlertReadinessState.N0, AlertReadinessAction.REQUEST_PERMISSION),
            AlertReadiness(AlertReadinessState.N1, AlertReadinessAction.OPEN_APP_NOTIFICATION_SETTINGS),
            AlertReadiness(AlertReadinessState.L1, AlertReadinessAction.OPEN_LIVE_ALERT_SETTINGS),
            AlertReadiness(AlertReadinessState.C1, AlertReadinessAction.OPEN_CHANNEL_SETTINGS),
        )
        for (readiness in blockedStates) {
            val ui = resolveLiveAlertSelectionUiState(
                sdk = 36,
                storedStyle = DownloadAlertStyle.LIVE,
                readiness = readiness,
            )
            assertTrue("Live card must be enabled in ${readiness.state}", ui.liveCardEnabled)
            assertTrue("Live preference remains selected in ${readiness.state}", ui.liveSelected)
            assertFalse(ui.classicSelected)
            assertEquals("Effective style falls back to Classic", DownloadAlertStyle.CLASSIC, ui.effectiveStyle)
            assertTrue("Status card stays visible in ${readiness.state}", ui.showStatusCard)
            assertTrue("Fallback note shown when LIVE cannot display", ui.showUsingClassicNote)
        }

        val okUi = resolveLiveAlertSelectionUiState(
            sdk = 36,
            storedStyle = DownloadAlertStyle.LIVE,
            readiness = AlertReadiness(AlertReadinessState.OK, AlertReadinessAction.NONE),
        )
        assertTrue(okUi.liveCardEnabled)
        assertTrue(okUi.liveSelected)
        assertEquals(DownloadAlertStyle.LIVE, okUi.effectiveStyle)
        assertTrue(okUi.showStatusCard)
        assertFalse(okUi.showUsingClassicNote)

        // Classic selected on SDK 36 while notifications blocked still shows Status Card without fallback note
        val classicWithBlocked = resolveLiveAlertSelectionUiState(
            sdk = 36,
            storedStyle = DownloadAlertStyle.CLASSIC,
            readiness = AlertReadiness(AlertReadinessState.N0, AlertReadinessAction.REQUEST_PERMISSION),
        )
        assertTrue(classicWithBlocked.liveCardEnabled)
        assertFalse(classicWithBlocked.liveSelected)
        assertTrue(classicWithBlocked.classicSelected)
        assertEquals(DownloadAlertStyle.CLASSIC, classicWithBlocked.effectiveStyle)
        assertTrue(classicWithBlocked.showStatusCard)
        assertFalse(classicWithBlocked.showUsingClassicNote)

        // Below SDK 36: Live card disabled, Classic forced, Status Card only shown when blocked
        for (sdk in listOf(33, 35)) {
            val blockedBelow = resolveLiveAlertSelectionUiState(
                sdk = sdk,
                storedStyle = DownloadAlertStyle.LIVE,
                readiness = AlertReadiness(AlertReadinessState.N0, AlertReadinessAction.REQUEST_PERMISSION),
            )
            assertFalse(blockedBelow.liveCardEnabled)
            assertFalse(blockedBelow.liveSelected)
            assertTrue(blockedBelow.classicSelected)
            assertTrue(blockedBelow.showStatusCard)

            val okBelow = resolveLiveAlertSelectionUiState(
                sdk = sdk,
                storedStyle = DownloadAlertStyle.CLASSIC,
                readiness = AlertReadiness(AlertReadinessState.OK, AlertReadinessAction.NONE),
            )
            assertFalse(okBelow.liveCardEnabled)
            assertFalse(okBelow.showStatusCard)
        }
    }

    @Test
    @Config(sdk = [36])
    fun `fresh install defaults on sdk 36 choose LIVE preference, permissionAsked=false, and resolve N0`() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val repo = SettingsRepository(app, scope)
        try {
            val defaults = AppSettings()
            assertEquals(DownloadAlertStyle.LIVE, defaults.downloadAlertStyle)
            assertFalse(defaults.notificationPermissionAsked)

            Shadows.shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
            val activity = Robolectric.buildActivity(Activity::class.java).get()
            val readiness = AndroidNotificationReadinessSource(activity, sdkInt = 36)
                .evaluateReadiness(permissionAsked = defaults.notificationPermissionAsked)
            assertEquals(AlertReadinessState.N0, readiness.state)
            assertEquals(AlertReadinessAction.REQUEST_PERMISSION, readiness.action)
        } finally {
            scope.coroutineContext[Job]?.cancelAndJoin()
        }
    }

    @Test
    @Config(sdk = [36])
    fun `first-run permission prompt policy asks automatically at most once per install`() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val repo = SettingsRepository(app, scope)
        try {
            assertFalse(repo.awaitLatest().notificationPermissionAsked)
            assertTrue(
                NotificationPermissionPolicy.shouldAskAutomaticallyOnDownload(
                    sdkInt = 36,
                    notificationsGranted = false,
                    permissionAsked = repo.awaitLatest().notificationPermissionAsked,
                ),
            )
            assertFalse(
                NotificationPermissionPolicy.shouldAskAutomaticallyOnDownload(
                    sdkInt = 36,
                    notificationsGranted = true,
                    permissionAsked = false,
                ),
            )
            assertFalse(
                NotificationPermissionPolicy.shouldAskAutomaticallyOnDownload(
                    sdkInt = 32,
                    notificationsGranted = false,
                    permissionAsked = false,
                ),
            )

            repo.setNotificationPermissionAsked(true)
            delay(100)
            assertTrue(repo.awaitLatest().notificationPermissionAsked)
            assertFalse(
                "Never ask automatically a second time once asked",
                NotificationPermissionPolicy.shouldAskAutomaticallyOnDownload(
                    sdkInt = 36,
                    notificationsGranted = false,
                    permissionAsked = repo.awaitLatest().notificationPermissionAsked,
                ),
            )
        } finally {
            scope.coroutineContext[Job]?.cancelAndJoin()
        }
    }

    @Test
    @Config(sdk = [36])
    fun `promotion settings intent falls back through app notifications to app details and channel intent carries channel id`() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val shadowPm = Shadows.shadowOf(app.packageManager)

        val promoComponent = ComponentName("com.android.settings", "PromoSettingsActivity")
        val notifComponent = ComponentName("com.android.settings", "AppNotifSettingsActivity")
        val detailsComponent = ComponentName("com.android.settings", "AppDetailsActivity")

        fun registerActivity(component: ComponentName, action: String, scheme: String? = null) {
            val info = ActivityInfo().apply {
                packageName = component.packageName
                name = component.className
                exported = true
            }
            shadowPm.addOrUpdateActivity(info)
            val filter = IntentFilter(action).apply {
                addCategory("android.intent.category.DEFAULT")
                if (scheme != null) addDataScheme(scheme)
            }
            @Suppress("DEPRECATION")
            shadowPm.addIntentFilterForActivity(component, filter)
        }

        // Only app details exists -> 3-tier fallback lands on ACTION_APPLICATION_DETAILS_SETTINGS
        registerActivity(detailsComponent, Settings.ACTION_APPLICATION_DETAILS_SETTINGS, scheme = "package")
        assertEquals(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            DownloadNotifications.openPromotionSettingsIntent(app).action,
        )

        // App notifications exists -> lands on ACTION_APP_NOTIFICATION_SETTINGS
        registerActivity(notifComponent, Settings.ACTION_APP_NOTIFICATION_SETTINGS)
        assertEquals(
            Settings.ACTION_APP_NOTIFICATION_SETTINGS,
            DownloadNotifications.openPromotionSettingsIntent(app).action,
        )

        // Promotion settings exists on SDK 36 -> prefers ACTION_APP_NOTIFICATION_PROMOTION_SETTINGS
        registerActivity(promoComponent, Settings.ACTION_APP_NOTIFICATION_PROMOTION_SETTINGS)
        assertEquals(
            Settings.ACTION_APP_NOTIFICATION_PROMOTION_SETTINGS,
            DownloadNotifications.openPromotionSettingsIntent(app).action,
        )

        val channelIntent = DownloadNotifications.openChannelSettingsIntent(app, DownloadNotifications.LIVE_ALERT_CHANNEL_ID)
        assertEquals(Settings.ACTION_APP_NOTIFICATION_SETTINGS, channelIntent.action)
        val channelComponent = ComponentName("com.android.settings", "ChannelSettingsActivity")
        registerActivity(channelComponent, Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
        val resolvedChannelIntent = DownloadNotifications.openChannelSettingsIntent(app, DownloadNotifications.LIVE_ALERT_CHANNEL_ID)
        assertEquals(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS, resolvedChannelIntent.action)
        assertEquals(
            DownloadNotifications.LIVE_ALERT_CHANNEL_ID,
            resolvedChannelIntent.getStringExtra(Settings.EXTRA_CHANNEL_ID),
        )
    }

    @Test
    @Config(sdk = [36])
    fun `blocked channel is detected safely and download notifications plan works without notification permission`() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val shadowApp = Shadows.shadowOf(app)
        val nm = app.getSystemService(NotificationManager::class.java)
        val shadowNm = Shadows.shadowOf(nm)

        shadowApp.grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        shadowNm.setNotificationsEnabled(true)
        DownloadNotifications.ensureChannel(app)
        nm.createNotificationChannel(
            NotificationChannel(
                DownloadNotifications.LIVE_ALERT_CHANNEL_ID,
                "Live alerts",
                NotificationManager.IMPORTANCE_NONE,
            ),
        )

        val source = AndroidNotificationReadinessSource(app, sdkInt = 36)
        assertEquals(DownloadNotifications.LIVE_ALERT_CHANNEL_ID, source.blockedChannelId(DownloadAlertStyle.LIVE))

        // Notifications denied -> planNotifications still produces a valid foreground Notification for FGS/UIDT
        shadowApp.denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        shadowNm.setNotificationsEnabled(false)
        val job = DownloadJob(
            id = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaa9",
            request = DownloadRequest(url = "https://example.com/v"),
            state = JobState.DOWNLOADING,
            progress = 50f,
            title = "Sample video",
        )
        val plan = DownloadNotifications.planNotifications(
            context = app,
            jobs = listOf(job),
            style = DownloadAlertStyle.LIVE,
            sdkInt = 36,
            systemAllowsPromotion = false,
        )
        assertEquals(DownloadNotifications.CHANNEL_ID, plan.foregroundNotification.channelId)
    }
}
