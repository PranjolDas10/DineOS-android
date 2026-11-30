package dev.dineos.app.data

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import java.time.Instant
import javax.inject.Inject
import javax.inject.Singleton

/** What is still on this phone, per queue. [total] is what a sign-out or a restaurant switch
 * would lose if the server can't be reached. */
data class Queues(val checks: Int = 0, val checkPhotos: Int = 0, val counts: Int = 0, val waste: Int = 0, val invoicePhotos: Int = 0) {
    val total get() = checks + checkPhotos + counts + waste + invoicePhotos
}

/** One place that reads every offline queue and can drain them all, for the Sync status screen
 * and for the restaurant switcher. The queues themselves stay in their repositories. */
@Singleton
class SyncMonitor @Inject constructor(
    private val checklist: ChecklistRepository,
    private val stock: StockRepository,
    private val receipts: ReceiptsRepository,
    private val prefs: AppPrefs,
) {
    val queues: Flow<Queues> = combine(
        checklist.pendingChecks, checklist.pendingPhotos, stock.pendingCounts, stock.pendingWaste, receipts.pending.map { it.size },
    ) { a, b, c, d, e -> Queues(a, b, c, d, e) }

    val offline: Flow<Boolean> = combine(checklist.offline, stock.offline) { a, b -> a || b }

    val lastSync: Flow<Instant?> = prefs.lastSync.map { it?.let(Instant::ofEpochMilli) }

    /** Sends every queue and pulls fresh data. All three run even if one fails, so a stuck
     * checklist can't hold back a count. True when nothing is left waiting. */
    suspend fun syncNow(): Boolean {
        val checks = checklist.sync()
        val counts = stock.sync()
        val photos = receipts.upload()
        val ok = checks && counts && photos
        if (ok) prefs.setLastSync(System.currentTimeMillis())
        return ok
    }
}
