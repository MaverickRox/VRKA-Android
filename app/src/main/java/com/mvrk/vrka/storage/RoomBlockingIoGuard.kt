package com.mvrk.vrka.storage

import android.os.Build
import android.os.Looper

/**
 * Prevents synchronous `runBlocking` Room persistence wrappers from running on the Android
 * main/UI thread in production builds, while allowing hermetic Robolectric tests unless
 * explicitly enabled to exercise the fail-fast check.
 */
internal object RoomBlockingIoGuard {
    @Volatile
    internal var enforceInTests: Boolean = false

    internal var isRobolectric: () -> Boolean = {
        Build.FINGERPRINT.equals("robolectric", ignoreCase = true)
    }

    internal var isMainThread: () -> Boolean = {
        runCatching { Looper.getMainLooper()?.thread === Thread.currentThread() }.getOrDefault(false)
    }

    fun assertNotMainThread(operation: String) {
        if (!enforceInTests && isRobolectric()) return
        check(!isMainThread()) {
            "Blocking Room operation '$operation' must not execute on the Android main thread"
        }
    }
}
