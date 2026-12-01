package dev.dineos.app.data

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import java.time.Instant
import javax.inject.Inject
import javax.inject.Singleton

/** What is still on this phone, per queue. [total] is what a sign-out or a restaurant switch
 * would lose if the server can't be reached. */
data class Queues(val checks: Int = 0, val checkPhotos: Int = 0, val counts: Int = 0, val waste: Int = 0, val invoicePhotos: Int = 0, val edits: Int = 0) {
    val total get() = checks + checkPhotos + counts + waste + invoicePhotos + edits
}

/** One place that reads every offline queue and can drain them all, for the Sync status screen
 * and for the restaurant switcher. The queues themselves stay in their repositories. */
@Singleton
class SyncMonitor @Inject constructor(
    private val checklist: ChecklistRepository,
    private val stock: StockRepository,
    private val receipts: ReceiptsRepository,
    private val edits: EditRepository,
    private val refusedOps: RefusedOps,
    private val prefs: AppPrefs,
) {
    val queues: Flow<Queues> = combine(
        combine(checklist.pendingChecks, checklist.pendingPhotos, stock.pendingCounts, stock.pendingWaste, receipts.pending.map { it.size }) { a, b, c, d, e -> Queues(a, b, c, d, e) },
        edits.pendingCount,
    ) { q, e -> q.copy(edits = e) }

    /** Ops the server turned down for good, newest first: not waiting to be sent, waiting for a
     * person to read the reason and discard them. */
    val refused: Flow<List<RefusedOp>> = refusedOps.all

    suspend fun discardRefused(id: String) = refusedOps.discard(id)

    val offline: Flow<Boolean> = combine(checklist.offline, stock.offline, edits.offline) { a, b, c -> a || b || c }

    val lastSync: Flow<Instant?> = prefs.lastSync.map { it?.let(Instant::ofEpochMilli) }

    /** Sends every queue and pulls fresh data. All three run even if one fails, so a stuck
     * checklist can't hold back a count. True when nothing is left waiting. Each queue records
     * the last sync itself, so a pull-to-refresh anywhere counts too. */
    suspend fun syncNow(): Boolean {
        val checks = checklist.sync()
        val changed = edits.sync()
        val counts = stock.sync()
        val photos = receipts.upload()
        return checks && changed && counts && photos
    }
}
