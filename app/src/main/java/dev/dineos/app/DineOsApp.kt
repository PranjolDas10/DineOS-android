package dev.dineos.app

import android.app.Application
import androidx.hilt.work.HiltWorkerFactory
import androidx.work.Configuration
import dagger.Lazy
import dagger.hilt.android.HiltAndroidApp
import dev.dineos.app.data.AccountRepository
import dev.dineos.app.data.PushRegistrar
import dev.dineos.app.data.ReceiptsRepository
import dev.dineos.app.data.Session
import dev.dineos.app.push.Notifications
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltAndroidApp
class DineOsApp : Application(), Configuration.Provider {
    @Inject lateinit var workerFactory: HiltWorkerFactory
    @Inject lateinit var session: Session
    // Lazy: both need WorkManager, whose configuration reads workerFactory, which may not be
    // injected yet while these fields are.
    @Inject lateinit var push: Lazy<PushRegistrar>
    @Inject lateinit var accounts: AccountRepository
    @Inject lateinit var receipts: Lazy<ReceiptsRepository>

    // WorkManager builds workers by reflection unless told otherwise; this factory lets
    // SyncWorker have its repository injected.
    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder().setWorkerFactory(workerFactory).build()

    override fun onCreate() {
        super.onCreate()
        Notifications.createChannels(this)
        // Camera captures belong to the screen that took them; none outlives its process.
        val started = System.currentTimeMillis()
        CoroutineScope(Dispatchers.IO).launch {
            receipts.get().dropOrphans(started)
            cacheDir.listFiles { f -> f.name.startsWith("capture-") && f.lastModified() < started }?.forEach { it.delete() }
        }
        // Register this phone for push each time the process starts signed in, and each time
        // someone signs in (the flow changes from signed out to signed in). Once per process,
        // not per activity, so a rotation doesn't repeat it. A rotated FCM token is handled by
        // the messaging service.
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            session.ensureLoaded()
            session.tokens.map { it != null }.distinctUntilChanged().filter { it }.collect {
                // Who this is and what they may do (the role gates the tabs) comes with the session.
                accounts.refresh()
                push.get().register()
            }
        }
    }
}
