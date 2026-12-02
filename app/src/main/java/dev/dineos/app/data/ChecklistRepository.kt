package dev.dineos.app.data

import dev.dineos.api.ChecklistsApi
import dev.dineos.api.model.CheckIn
import dev.dineos.api.model.ChecksIn
import dev.dineos.api.model.PhotoIn
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.SerializationException
import okhttp3.OkHttpClient
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.time.Instant
import java.util.UUID
import javax.inject.Inject
import javax.inject.Named
import javax.inject.Singleton

/** Today's checklists, offline-first: the screen only ever reads the local database. A tap
 * writes there and queues an op; [sync] sends the queue and pulls the server's list. */
@Singleton
class ChecklistRepository @Inject constructor(
    private val api: ChecklistsApi,
    private val dao: ChecklistDao,
    private val scheduler: SyncScheduler,
    private val refused: RefusedOps,
    private val http: OkHttpClient, // no auth: the presigned URL is the credential
    @param:Named("photos") private val photos: File,
    private val prefs: AppPrefs,
) {
    private val lock = Mutex()
    private val _offline = MutableStateFlow(false)

    val items: Flow<List<ItemRow>> = dao.items()

    /** Unsent check-offs plus unsent photos: both are work that only this phone holds. */
    val pendingChecks: Flow<Int> = dao.pendingCount()
    val pendingPhotos: Flow<Int> = dao.photoCount()
    val pendingCount: Flow<Int> = combine(pendingChecks, pendingPhotos, Int::plus)

    /** True after a sync that couldn't reach the server, until one does. */
    val offline: StateFlow<Boolean> = _offline

    suspend fun check(row: ItemRow, checked: Boolean) {
        dao.check(PendingCheck(uuid7().toString(), row.runId, row.itemId, checked, Instant.now().toString()))
        scheduler.request(Queue.Checklist)
    }

    /** Checks the item off with a photo as proof. The photo is kept on the phone until the
     * server has it, so proof taken in a basement with no signal still arrives. */
    suspend fun prove(row: ItemRow, open: () -> InputStream) {
        val id = uuid7().toString()
        savePhoto(open, photo(id))
        dao.prove(PendingCheck(id, row.runId, row.itemId, true, Instant.now().toString()), PendingPhoto(id, row.runId, row.itemId))
        scheduler.request(Queue.Checklist)
    }

    private fun photo(checkId: String) = File(photos, "$checkId.jpg")

    /** Push, then pull. False when the server couldn't be reached, or a photo has to wait for
     * a later run; nothing is lost, the ops stay queued. Safe to run twice or concurrently with
     * itself: the server ignores op ids it has seen, and the lock keeps two runs from
     * interleaving their writes. */
    suspend fun sync(): Boolean = lock.withLock {
        try {
            // Push first, so the list pulled afterwards already includes these ops.
            for ((runId, ops) in dao.pending().groupBy { it.runId }) {
                // 404, 422 and the rest of [Refusals]: the run or an item is gone on the server, or
                // it won't take the op. No retry can fix that, so those ops leave the queue instead
                // of blocking everything behind them, and so do their photos, which would otherwise
                // wait forever for a check that will never exist. A refused batch is resent op by
                // op: one bad op is set aside alone. They are kept, with the reason, in [refused].
                val pushed = pushOps(ops, Refusals) { batch ->
                    api.recordChecks(UUID.fromString(runId), ChecksIn(batch.map { CheckIn(id = UUID.fromString(it.id), itemId = UUID.fromString(it.itemId), checkedAt = it.checkedAt, checked = it.checked) }))
                }
                refused.record(RefusedKind.Check, pushed.refused, { it.id }, { dao.itemName(it.runId, it.itemId).orEmpty() })
                forgetPhotos(pushed.refused.map { it.op.id })
                dao.delete(pushed.settled.map { it.id })
            }
            // After the checks, because the server only takes a photo for a check it has.
            val waiting = sendPhotos()
            val reply = api.today()
            val today = reply.body() ?: throw IOException("HTTP ${reply.code()}")
            dao.replace(
                today.runs.flatMap { run ->
                    run.items.mapIndexedNotNull { position, item ->
                        item.id?.let { ItemRow(run.id.toString(), it.toString(), run.name, run.dueAt, position, item.label, item.checked, item.photoUrl != null, item.checkedBy?.takeIf { item.checked }, item.checkedAt?.takeIf { item.checked }) }
                    }
                },
            )
            _offline.value = false
            if (!waiting) prefs.setLastSync(System.currentTimeMillis())
            !waiting
        } catch (_: IOException) {
            _offline.value = true
            false
        } catch (_: SerializationException) {
            _offline.value = true
            false
        }
    }

    /** Uploads and attaches every queued photo. True if any has to wait for a later run. */
    private suspend fun sendPhotos(): Boolean {
        var waiting = false
        for (p in dao.photos()) {
            val file = photo(p.checkId)
            if (!file.exists()) { // app storage cleared: nothing left to send
                dao.deletePhotos(listOf(p.checkId))
                continue
            }
            val key = p.objectKey ?: uploadPhoto(http, file) { api.checklistUploadUrl(JpegUpload) }.also { dao.photoStored(p.checkId, it) }
            val reply = api.attachCheckPhoto(UUID.fromString(p.checkId), PhotoIn(key))
            when {
                reply.isSuccessful -> {
                    dao.deletePhotos(listOf(p.checkId))
                    file.delete()
                }
                // The check hasn't reached the server yet: try again on the next run.
                reply.code() == 404 -> waiting = true
                // The server won't take it (the item left the checklist): no retry can fix that,
                // so it is set aside like a check the server refuses.
                reply.code() in Refusals -> {
                    val refusal = Refusal(p, reply.code(), problemDetail(reply.errorBody()?.string()))
                    refused.record(RefusedKind.CheckPhoto, listOf(refusal), { it.checkId }, { dao.itemName(it.runId, it.itemId).orEmpty() })
                    forgetPhotos(listOf(p.checkId))
                }
                else -> throw IOException("HTTP ${reply.code()}")
            }
        }
        return waiting
    }

    private suspend fun forgetPhotos(checkIds: List<String>) {
        dao.deletePhotos(checkIds)
        checkIds.forEach { photo(it).delete() }
    }
}
