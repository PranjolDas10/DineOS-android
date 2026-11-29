package dev.dineos.app.data

import android.content.Context
import androidx.hilt.work.HiltWorker
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

/** The phone's one op queue runner. Every offline write (a check-off, a shelf count, a waste
 * entry, a photo) lands in its own Room table with a UUIDv7 id made here, then asks for this.
 * One worker drains all of them, so there is one retry policy and one place to read it. */
@Singleton
class SyncScheduler @Inject constructor(private val work: WorkManager) {
    /** Hands the queues to WorkManager, which runs them when there is a network, retries with
     * backoff, and survives the app being closed or the phone restarting. */
    fun request() {
        val request = OneTimeWorkRequestBuilder<SyncWorker>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 10, TimeUnit.SECONDS)
            .build()
        // Append, not KEEP: a sync reads its queue once when it starts, so an op made while one
        // is running would never be sent if KEEP dropped the new request. A burst of taps chains
        // a few runs instead, which costs nothing: every push is idempotent and holds a lock, so
        // the extra runs find empty queues and just re-pull.
        work.enqueueUniqueWork("sync", ExistingWorkPolicy.APPEND_OR_REPLACE, request)
    }
}

@HiltWorker
class SyncWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted params: WorkerParameters,
    private val checklist: ChecklistRepository,
    private val stock: StockRepository,
) : CoroutineWorker(context, params) {
    // Both run every time: a stuck checklist must not hold back a count, or the other way round.
    override suspend fun doWork(): Result {
        val checks = checklist.sync()
        val counts = stock.sync()
        return if (checks && counts) Result.success() else Result.retry()
    }
}
