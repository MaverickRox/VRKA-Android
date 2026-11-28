package com.mvrk.vrka.storage

import android.os.Build
import android.os.Looper
import android.util.Log
import com.mvrk.vrka.BuildConfig

/**
 * Prevents synchronous `runBlocking` Room persistence wrappers from running on the Android
 * main/UI thread in debug/enforced test builds while logging a non-fatal warning in
 * production/release builds so user sessions never crash from strict-mode main-thread checks.
 */
internal object RoomBlockingIoGuard {
    private const val TAG = "VRKA-RoomGuard"

    @Volatile
    internal var enforceInTests: Boolean = false

    internal var isDebugBuild: () -> Boolean = {
        BuildConfig.DEBUG
    }

    internal var isRobolectric: () -> Boolean = {
        Build.FINGERPRINT.equals("robolectric", ignoreCase = true)
    }

    internal var isMainThread: () -> Boolean = {
        runCatching { Looper.getMainLooper()?.thread === Thread.currentThread() }.getOrDefault(false)
    }

    fun assertNotMainThread(operation: String) {
        if (!isMainThread()) return
        val robolectric = isRobolectric()
        if (robolectric && !enforceInTests) return
        val message = "Blocking Room operation '$operation' must not execute on the Android main thread"
        if (enforceInTests || (!robolectric && isDebugBuild())) {
            throw IllegalStateException(message)
        }
        runCatching { Log.w(TAG, message) }
    }
}
