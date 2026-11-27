package com.mvrk.vrka

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import kotlinx.coroutines.flow.MutableStateFlow

internal object MainActivityIntentPolicy {
    data class IntentDecision(
        val restoreReadyUpdate: Boolean,
        val openQueue: Boolean,
        val fallbackJobId: String?,
    )

    fun evaluate(
        intent: Intent?,
        hasAnyJobs: Boolean,
        hasRestorableUpdate: Boolean,
        canShowFallback: (String) -> Boolean,
    ): IntentDecision {
        if (intent == null) {
            return IntentDecision(restoreReadyUpdate = false, openQueue = false, fallbackJobId = null)
        }
        val rawFallbackJobId = intent.getStringExtra(MainActivity.EXTRA_FALLBACK_JOB_ID)
        val validFallbackJobId = rawFallbackJobId?.takeIf {
            PathGuards.isUuid(it) && canShowFallback(it)
        }
        val requestedUpdate = intent.action == MainActivity.ACTION_OPEN_APP_UPDATE ||
            intent.getBooleanExtra(MainActivity.EXTRA_OPEN_APP_UPDATE, false)
        val restoreReadyUpdate = requestedUpdate && hasRestorableUpdate
        val openQueue = (intent.getBooleanExtra(MainActivity.EXTRA_OPEN_QUEUE, false) && hasAnyJobs) ||
            validFallbackJobId != null

        intent.removeExtra(MainActivity.EXTRA_OPEN_APP_UPDATE)
        intent.removeExtra(MainActivity.EXTRA_OPEN_QUEUE)
        intent.removeExtra(MainActivity.EXTRA_FALLBACK_JOB_ID)
        if (intent.action == MainActivity.ACTION_OPEN_APP_UPDATE) {
            intent.action = null
        }

        return IntentDecision(
            restoreReadyUpdate = restoreReadyUpdate,
            openQueue = openQueue,
            fallbackJobId = validFallbackJobId,
        )
    }
}

class MainActivity : ComponentActivity() {
    private val openQueueRequests = MutableStateFlow(0L)

    override fun attachBaseContext(newBase: android.content.Context) {
        super.attachBaseContext(LocaleHelper.applyLocale(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        handleIntent(intent)
        enableEdgeToEdge()
        setContent {
            VrkaRoot(
                manager = vrkaApplication.downloads,
                openQueueRequests = openQueueRequests,
            )
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(intent: Intent?) {
        val downloads = vrkaApplication.downloads
        val decision = MainActivityIntentPolicy.evaluate(
            intent = intent,
            hasAnyJobs = downloads.jobs.value.isNotEmpty(),
            hasRestorableUpdate = downloads.appUpdateManager.hasRestorableUpdate(),
            canShowFallback = downloads::openFallbackViewIfActive,
        )
        if (decision.restoreReadyUpdate) {
            downloads.appUpdateManager.restoreReadyUpdateFlow()
        }
        if (decision.fallbackJobId != null) {
            downloads.showFallbackView(decision.fallbackJobId)
        }
        if (decision.openQueue) {
            openQueueRequests.value = System.currentTimeMillis()
        }
    }

    companion object {
        const val EXTRA_OPEN_QUEUE = "com.mvrk.vrka.OPEN_QUEUE"
        const val EXTRA_FALLBACK_JOB_ID = "com.mvrk.vrka.FALLBACK_JOB_ID"
        const val ACTION_OPEN_APP_UPDATE = "com.mvrk.vrka.action.OPEN_APP_UPDATE"
        const val EXTRA_OPEN_APP_UPDATE = "com.mvrk.vrka.OPEN_APP_UPDATE"
    }
}

object UrlExtractor {
    fun extractUrl(text: String?): String? = ShareLinkValidator.extract(text)
}
