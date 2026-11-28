package com.mvrk.vrka

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.ForegroundUpdater
import androidx.work.ListenableWorker
import androidx.work.ProgressUpdater
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import androidx.work.impl.utils.taskexecutor.SerialExecutor
import androidx.work.impl.utils.taskexecutor.TaskExecutor
import androidx.work.workDataOf
import com.google.common.util.concurrent.ListenableFuture
import com.mvrk.vrka.worker.ComponentFailureFormatter
import com.mvrk.vrka.worker.ComponentUpdateWorker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mozilla.geckoview.WebExtension
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.UUID
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ComponentUpdateFailureVisibilityTest {

    @Test
    fun installExceptionAndBlankMessagesFormatWithoutGenericDuplication() {
        val ctor = WebExtension.InstallException::class.java
            .getDeclaredConstructor(Int::class.javaPrimitiveType)
            .apply { isAccessible = true }
        val userCanceled = ctor.newInstance(WebExtension.InstallException.ErrorCodes.ERROR_USER_CANCELED)
        val formattedInstallErr = ComponentFailureFormatter.format(userCanceled)
        assertTrue(formattedInstallErr.contains("ERROR_USER_CANCELED"))
        assertNotEquals("Update failed", formattedInstallErr)

        val hashMismatch = ctor.newInstance(WebExtension.InstallException.ErrorCodes.ERROR_INCORRECT_HASH)
        assertTrue(ComponentFailureFormatter.format(hashMismatch).contains("ERROR_INCORRECT_HASH"))

        val nullMsgException = IllegalStateException()
        val formattedNull = ComponentFailureFormatter.format(nullMsgException)
        assertTrue(formattedNull.contains("IllegalStateException"))

        assertFalse(ComponentFailureFormatter.formatStatusMessage("Update failed").contains("Update failed: Update failed"))
        assertEquals("Update failed: ERROR_INCORRECT_HASH", ComponentFailureFormatter.formatStatusMessage("ERROR_INCORRECT_HASH"))
        assertEquals("Update failed: already prefixed", ComponentFailureFormatter.formatStatusMessage("Update failed: already prefixed"))
    }

    @Test
    fun presentationShowsRealErrorWithoutDuplicatedGenericString() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val status = ComponentStatus(
            id = ComponentUpdateManager.ID_UBLOCK,
            name = "uBlock Origin",
            installedVersion = "1.74.0",
            lifecycleState = ComponentLifecycleState.FAILED,
            updateState = ComponentUpdateState.UPDATE_FAILED,
            error = "GeckoView rejected extension install/permissions (ERROR_USER_CANCELED)",
            message = "",
        )
        val presentation = ComponentStatusPresentation.from(context, status)
        assertEquals(ComponentStatusTone.ERROR, presentation.tone)
        val secondary = presentation.secondaryText.orEmpty()
        assertTrue("Expected real failure detail, got: $secondary", secondary.contains("ERROR_USER_CANCELED"))
        assertFalse(secondary.contains("Update failed: Update failed"))
    }

    @Test
    fun componentUpdateWorkerRecordsSanitizedFailureInOutputPrefsAndDiagnostics() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<VrkaApplication>()
        app.diagnosticStore.clear()
        val immediateExecutor = Executor { runnable -> runnable.run() }
        val serialExecutor = object : SerialExecutor {
            override fun execute(command: Runnable) = command.run()
            override fun hasPendingTasks(): Boolean = false
        }
        val taskExecutor = object : TaskExecutor {
            override fun getMainThreadExecutor(): Executor = immediateExecutor
            override fun getSerialTaskExecutor(): SerialExecutor = serialExecutor
            override fun getCoroutineScope(): CoroutineScope = CoroutineScope(Dispatchers.IO)
        }
        val params = WorkerParameters(
            UUID.randomUUID(),
            workDataOf(
                ComponentUpdateWorker.KEY_COMPONENT_ID to ComponentUpdateManager.ID_UBLOCK,
                ComponentUpdateWorker.KEY_TARGET_VERSION to "1.77.4",
                ComponentUpdateWorker.KEY_INSTALLED_VERSION to "1.74.0",
                ComponentUpdateWorker.KEY_DOWNLOAD_URL to "https://untrusted.example/ublock.xpi?token=secret",
                ComponentUpdateWorker.KEY_EXPECTED_SHA256 to "a".repeat(64),
            ),
            emptyList(),
            WorkerParameters.RuntimeExtras(),
            1,
            0,
            immediateExecutor,
            Dispatchers.IO,
            taskExecutor,
            object : WorkerFactory() {
                override fun createWorker(
                    appContext: Context,
                    workerClassName: String,
                    workerParameters: WorkerParameters,
                ): ListenableWorker? = null
            },
            ProgressUpdater { _, _, _ -> completedVoidFuture() },
            ForegroundUpdater { _, _, _ -> completedVoidFuture() },
        )

        val worker = ComponentUpdateWorker(app, params)
        val result = worker.doWork()
        assertTrue("Expected failure result, got $result", result is ListenableWorker.Result.Failure)

        val errorMsg = (result as ListenableWorker.Result.Failure).outputData
            .getString(ComponentUpdateWorker.KEY_ERROR)
            .orEmpty()
        assertTrue("Expected specific exception reason in KEY_ERROR, got: $errorMsg", errorMsg.isNotBlank())
        assertFalse(errorMsg.equals("Update failed", ignoreCase = true))
        assertFalse("Credentials/query values must be redacted: $errorMsg", errorMsg.contains("secret"))

        val prefs = app.getSharedPreferences(ComponentUpdateWorker.PREFS_NAME, Context.MODE_PRIVATE)
        assertEquals(ComponentUpdateWorker.STATE_FAILED, prefs.getString("ublock.state", null))
        assertEquals(errorMsg, prefs.getString("ublock.error", null))

        val diagnostics = app.diagnosticStore.entries.value
        val compEntry = diagnostics.firstOrNull { it.failureCategory == "COMPONENT_UPDATE" }
        assertTrue("Expected COMPONENT_UPDATE diagnostic entry, entries=$diagnostics", compEntry != null)
        assertFalse(compEntry!!.detail.contains("secret"))
    }

    private fun completedVoidFuture(): ListenableFuture<Void> = object : ListenableFuture<Void> {
        override fun addListener(listener: Runnable, executor: Executor) = executor.execute(listener)
        override fun cancel(mayInterruptIfRunning: Boolean): Boolean = false
        override fun isCancelled(): Boolean = false
        override fun isDone(): Boolean = true
        override fun get(): Void? = null
        override fun get(timeout: Long, unit: TimeUnit): Void? = null
    }
}
