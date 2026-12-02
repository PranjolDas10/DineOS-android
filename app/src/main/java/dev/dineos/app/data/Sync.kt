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
import androidx.work.workDataOf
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
    /** Hands [queues] to WorkManager, which runs them when there is a network, retries with
     * backoff, and survives the app being closed or the phone restarting. A write names the
     * queues it touched, so a shelf count sends and re-reads the stock and nothing else; no
     * names means all of them. */
    fun request(vararg queues: Queue) {
        // One chain per queue: a run that keeps failing (a 5xx on a count) holds back its own
        // chain only, never a tick or an edit queued behind it on another.
        for (queue in queues.ifEmpty { Queue.entries.toTypedArray() }) {
            val request = OneTimeWorkRequestBuilder<SyncWorker>()
                .setInputData(workDataOf(QUEUES to arrayOf(queue.name)))
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 10, TimeUnit.SECONDS)
                .build()
            // Append, not KEEP: a sync reads its queue once when it starts, so an op made while one
            // is running would never be sent if KEEP dropped the new request. A burst of taps chains
            // a few runs instead, which costs nothing: every push is idempotent and holds a lock, so
            // the extra runs find empty queues and just re-pull.
            work.enqueueUniqueWork("sync-${queue.name}", ExistingWorkPolicy.APPEND_OR_REPLACE, request)
        }
    }
}

/** What [SyncWorker] can drain. Each is one repository's push-then-pull. */
enum class Queue { Checklist, Edits, Stock }

private const val QUEUES = "queues"

/** The statuses that mean the server will never take this op, whatever the phone does: 403 (the
 * role no longer allows it), 404 (what it touches is gone), 409 and 422 (it can't be stored).
 * Anything else, a 5xx or a timeout, is trouble to retry, not a verdict. */
val Refusals = setOf(403, 404, 409, 422)

/** An op the server refused for good, with the status and the reason it gave, when it gave one. */
class Refusal<T>(val op: T, val code: Int, val detail: String?)

/** What a push settled: [accepted] are stored on the server, [refused] were turned down for good. */
class Pushed<T>(val accepted: List<T>, val refused: List<Refusal<T>>) {
    val settled get() = accepted + refused.map { it.op }
}

private fun Response<*>.refusal() = problemDetail(errorBody()?.string())

/** Sends [ops] in batches of 500 (the API's limit). When a batch is refused with one of
 * [refusals] (a 422: one op in it can't be stored, say its ingredient was deleted), the batch is
 * sent one op at a time, so only the op the server refuses is set aside, not everything queued
 * with it. Any other failure throws [IOException] and nothing after it is sent: the ops stay
 * queued. A refused op is returned with its reason, for the caller to keep in front of a person. */
suspend fun <T> pushOps(ops: List<T>, refusals: Set<Int>, send: suspend (List<T>) -> Response<*>): Pushed<T> {
    val accepted = mutableListOf<T>()
    val refused = mutableListOf<Refusal<T>>()
    for (batch in ops.chunked(500)) {
        val reply = send(batch)
        when {
            reply.isSuccessful -> accepted += batch
            reply.code() in refusals -> for (op in batch) {
                val one = send(listOf(op))
                when {
                    one.isSuccessful -> accepted += op
                    one.code() in refusals -> refused += Refusal(op, one.code(), one.refusal())
                    else -> throw IOException("HTTP ${one.code()}")
                }
            }
            else -> throw IOException("HTTP ${reply.code()}")
        }
    }
    return Pushed(accepted, refused)
}

@HiltWorker
class SyncWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted params: WorkerParameters,
    private val checklist: ChecklistRepository,
    private val stock: StockRepository,
    private val edits: EditRepository,
) : CoroutineWorker(context, params) {
    // All run every time: a stuck checklist must not hold back a count, or the other way round.
    // Edits go before the stock pull, so a new par level comes back with the levels.
    override suspend fun doWork(): Result {
        // Only what the write touched. A request saved before this named its queues has none: all.
        val wanted = inputData.getStringArray(QUEUES)?.mapNotNull { runCatching { Queue.valueOf(it) }.getOrNull() }?.toSet()?.takeIf { it.isNotEmpty() } ?: Queue.entries.toSet()
        val checks = Queue.Checklist !in wanted || checklist.sync()
        val changed = Queue.Edits !in wanted || edits.sync()
        val counts = Queue.Stock !in wanted || stock.sync()
        return if (checks && changed && counts) Result.success() else Result.retry()
    }
}
