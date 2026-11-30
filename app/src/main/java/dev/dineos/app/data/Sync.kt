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
import retrofit2.Response
import java.io.IOException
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

/** What a push settled: [accepted] are stored on the server, [dropped] were refused for good. */
class Pushed<T>(val accepted: List<T>, val dropped: List<T>) {
    val settled get() = accepted + dropped
}

/** Sends [ops] in batches of 500 (the API's limit). When a batch is refused with one of
 * [refusals] (a 422: one op in it can't be stored, say its ingredient was deleted), the batch is
 * sent one op at a time, so only the op the server refuses is dropped, not everything queued with
 * it. Any other failure throws [IOException] and nothing after it is sent: the ops stay queued. */
suspend fun <T> pushOps(ops: List<T>, refusals: Set<Int>, send: suspend (List<T>) -> Response<*>): Pushed<T> {
    val accepted = mutableListOf<T>()
    val dropped = mutableListOf<T>()
    for (batch in ops.chunked(500)) {
        val reply = send(batch)
        when {
            reply.isSuccessful -> accepted += batch
            reply.code() in refusals -> for (op in batch) {
                val one = send(listOf(op))
                when {
                    one.isSuccessful -> accepted += op
                    one.code() in refusals -> dropped += op
                    else -> throw IOException("HTTP ${one.code()}")
                }
            }
            else -> throw IOException("HTTP ${reply.code()}")
        }
    }
    return Pushed(accepted, dropped)
}

@HiltWorker
class SyncWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted params: WorkerParameters,
    private val checklist: ChecklistRepository,
    private val stock: StockRepository,
    private val edits: EditRepository,
    private val prefs: AppPrefs,
) : CoroutineWorker(context, params) {
    // All run every time: a stuck checklist must not hold back a count, or the other way round.
    // Edits go before the stock pull, so a new par level comes back with the levels.
    override suspend fun doWork(): Result {
        val checks = checklist.sync()
        val changed = edits.sync()
        val counts = stock.sync()
        if (!(checks && changed && counts)) return Result.retry()
        prefs.setLastSync(System.currentTimeMillis())
        return Result.success()
    }
}
