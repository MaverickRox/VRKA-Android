package com.mvrk.vrka

import android.app.Application
import android.content.Context
import com.mvrk.vrka.storage.StorageRuntime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class VrkaApplication : Application() {
    private lateinit var applicationScope: CoroutineScope
    internal lateinit var storageRuntime: StorageRuntime
        private set
    internal lateinit var diagnosticStore: DiagnosticStore
        private set

    override fun onCreate() {
        super.onCreate()
        applicationScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        diagnosticStore = DiagnosticStore(this, applicationScope)
        storageRuntime = StorageRuntime(this, applicationScope).also { it.start() }
        applicationScope.launch {
            runCatching { DownloadNotifications.ensureChannel(LocaleHelper.localizedContext(this@VrkaApplication)) }
        }
    }

    val downloads: VrkaDownloadManager by lazy {
        VrkaDownloadManager(
            context = this,
            settingsRepository = SettingsRepository(this, applicationScope),
            scope = applicationScope,
            customRepository = storageRuntime.repository,
            storageRuntime = storageRuntime,
            customDiagnosticStore = diagnosticStore,
        )
    }
}

val Context.vrkaApplication: VrkaApplication
    get() = applicationContext as VrkaApplication
