package dev.dineos.app.data

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import dev.dineos.api.InventoryApi
import dev.dineos.api.model.StockLevelOut
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import okhttp3.OkHttpClient
import retrofit2.Response
import retrofit2.http.Body
import retrofit2.http.POST
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.math.BigDecimal
import java.time.Instant
import javax.inject.Inject
import javax.inject.Named
import javax.inject.Singleton

/** One ingredient's level as the server last said it. Decimals stay strings, as the API sends
 * them, so nothing is rounded on the way through the database. */
@Entity(tableName = "stock")
data class StockRow(
    @PrimaryKey val ingredientId: String,
    val name: String,
    val baseUnit: String, // g, ml or each
    val onHand: String?, // null: never counted or moved
    val parLevel: String?,
    val reorderPoint: String?,
    val status: String,
    val countedAt: String?,
    @ColumnInfo(defaultValue = "'other'") val storageArea: String = "other", // walk_in, freezer, dry, bar, other
)

/** A shelf count made on this phone and not yet confirmed. A count is "there are N", not "N
 * more": the server turns it into a correction against what it had at [countedAt], so a count
 * sent late still lands at the right moment. [id] is a UUIDv7 made here; the server ignores an
 * id it already has, so a resend changes nothing. */
@Entity(tableName = "pending_counts")
data class PendingCount(
    @PrimaryKey val id: String,
    val ingredientId: String,
    val countedQty: String, // base unit
    val countedAt: String,
)

/** Food thrown away, logged on this phone. With [photo], the picture is `<id>.jpg` in the
 * photo folder; it goes to storage first, because the API takes the photo's key with the entry. */
@Entity(tableName = "pending_waste")
data class PendingWaste(
    @PrimaryKey val id: String,
    val ingredientId: String,
    val quantity: String, // base unit
    val reason: String,
    val note: String?,
    val occurredAt: String,
    val photo: Boolean,
    // Set once the photo is in storage: a retry then only repeats the create, not the upload.
    val objectKey: String? = null,
)

enum class StockStatus { Ok, Low, Out, Untracked }

/** The server's rule (inventory.service.stock_status), so a count shows its effect offline. */
fun stockStatus(onHand: BigDecimal?, reorderPoint: BigDecimal?): StockStatus = when {
    onHand == null -> StockStatus.Untracked
    onHand.signum() <= 0 -> StockStatus.Out
    reorderPoint != null && onHand < reorderPoint -> StockStatus.Low
    else -> StockStatus.Ok
}

/** A row as the Count screen shows it: the server's level with this phone's unsent ops on top.
 * [change] is what those ops moved it by (null when there are none), for the delta pill. */
data class StockItem(
    val ingredientId: String,
    val name: String,
    val baseUnit: String,
    val onHand: BigDecimal?,
    val parLevel: BigDecimal?,
    val reorderPoint: BigDecimal?,
    val status: StockStatus,
    val change: BigDecimal?,
    val storageArea: String = "other",
) {
    /** Sales have used more than was ever received, so the number is an estimate nobody trusts:
     * the shelf needs a count, and the screen says so instead of showing "-22.6 kg". */
    val needsCount get() = onHand != null && onHand.signum() < 0
}

/** Applies unsent counts and waste in the order they were made (UUIDv7 ids sort by time): a
 * count sets the level, waste takes from it. A level never counted starts from zero, as on the
 * server, where on hand is the latest count plus every movement after it. */
fun withPending(rows: List<StockRow>, counts: List<PendingCount>, waste: List<PendingWaste>): List<StockItem> {
    val ops = (counts.map { Triple(it.id, it.ingredientId, { _: BigDecimal? -> BigDecimal(it.countedQty) }) } +
        waste.map { Triple(it.id, it.ingredientId, { have: BigDecimal? -> (have ?: BigDecimal.ZERO) - BigDecimal(it.quantity) }) })
        .sortedBy { it.first }
        .groupBy({ it.second }, { it.third })
    return rows.map { row ->
        val server = row.onHand?.let(::BigDecimal)
        val reorder = row.reorderPoint?.let(::BigDecimal)
        val mine = ops[row.ingredientId]
        val onHand = mine?.fold(server) { have, op -> op(have) } ?: server
        StockItem(
            ingredientId = row.ingredientId,
            name = row.name,
            baseUnit = row.baseUnit,
            onHand = onHand,
            parLevel = row.parLevel?.let(::BigDecimal),
            reorderPoint = reorder,
            status = if (mine == null) StockStatus.valueOf(row.status.replaceFirstChar(Char::uppercase)) else stockStatus(onHand, reorder),
            change = if (mine == null) null else (onHand ?: BigDecimal.ZERO) - (server ?: BigDecimal.ZERO),
            storageArea = row.storageArea,
        )
    }
}

/** The shelves, in the order a walk through the kitchen visits them. An area the server adds later
 * sorts after these, by name, so it still shows up. */
val StorageAreas = listOf("walk_in", "freezer", "dry", "bar", "other")

/** Items grouped by storage area, areas in [StorageAreas] order, items by name inside each. */
fun groupByArea(items: List<StockItem>): List<Pair<String, List<StockItem>>> =
    items.groupBy { it.storageArea }.toList()
        .sortedWith(compareBy({ StorageAreas.indexOf(it.first).let { i -> if (i < 0) StorageAreas.size else i } }, { it.first }))
        .map { (area, list) -> area to list.sortedBy { it.name.lowercase() } }

/** Par and reorder point as this phone's queued edits set them, so the list, the filter and the
 * Today card show an edit before it syncs. Status follows the new reorder point. */
fun withEdits(items: List<StockItem>, edits: List<PendingEdit>): List<StockItem> {
    val mine = edits.filter { it.kind == RecordKind.Ingredient.name }.associate { it.recordId to it.mineFields }
    if (mine.isEmpty()) return items
    return items.map { item ->
        val m = mine[item.ingredientId] ?: return@map item
        val par = if ("par_level" in m) m["par_level"]?.let(::BigDecimal) else item.parLevel
        val reorder = if ("reorder_point" in m) m["reorder_point"]?.let(::BigDecimal) else item.reorderPoint
        item.copy(parLevel = par, reorderPoint = reorder, status = stockStatus(item.onHand, reorder))
    }
}

fun StockLevelOut.toRow() = StockRow(ingredientId.toString(), name, baseUnit.value, onHand, parLevel, reorderPoint, status.value, countedAt, storageArea.value)

@Dao
abstract class StockDao {
    @Query("SELECT * FROM stock ORDER BY name COLLATE NOCASE")
    abstract fun stock(): Flow<List<StockRow>>

    /** An ingredient's name, for the list of refused ops. */
    @Query("SELECT name FROM stock WHERE ingredientId = :id")
    abstract suspend fun nameOf(id: String): String?

    @Query("SELECT * FROM pending_counts ORDER BY id")
    abstract fun counts(): Flow<List<PendingCount>>

    @Query("SELECT * FROM pending_waste ORDER BY id")
    abstract fun waste(): Flow<List<PendingWaste>>

    @Query("SELECT * FROM pending_counts ORDER BY id")
    abstract suspend fun pendingCounts(): List<PendingCount>

    @Query("SELECT * FROM pending_waste ORDER BY id")
    abstract suspend fun pendingWaste(): List<PendingWaste>

    @Insert
    abstract suspend fun insert(op: PendingCount)

    @Insert
    abstract suspend fun insert(op: PendingWaste)

    @Query("UPDATE pending_waste SET objectKey = :key WHERE id = :id")
    abstract suspend fun wasteStored(id: String, key: String?)

    @Query("DELETE FROM pending_counts WHERE id IN (:ids)")
    abstract suspend fun deleteCounts(ids: List<String>)

    @Query("DELETE FROM pending_waste WHERE id IN (:ids)")
    abstract suspend fun deleteWaste(ids: List<String>)

    @Query("DELETE FROM stock")
    protected abstract suspend fun clearStock()

    @Insert
    protected abstract suspend fun insert(rows: List<StockRow>)

    /** The server's levels in, and the ops they already include out, in one transaction: the
     * screen never sees a sent count vanish before the level that contains it arrives. */
    @Transaction
    open suspend fun settle(rows: List<StockRow>, counts: List<String>, waste: List<String>) {
        deleteCounts(counts)
        deleteWaste(waste)
        clearStock()
        insert(rows)
    }
}

/** Version 9 adds the storage area to the stock cache, so Count groups by shelf offline. The old
 * rows say "other" until the next sync (which replaces them) fills the real area. */
val AddStorageArea = object : Migration(8, 9) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE `stock` ADD COLUMN `storageArea` TEXT NOT NULL DEFAULT 'other'")
        db.execSQL("ALTER TABLE `shifts` ADD COLUMN `role` TEXT")
        db.execSQL("ALTER TABLE `checklist_items` ADD COLUMN `checkedBy` TEXT")
        db.execSQL("ALTER TABLE `checklist_items` ADD COLUMN `checkedAt` TEXT")
    }
}

/** Version 4 adds the stock cache, the count and waste queues, check photos and the photo flag
 * on checklist lines. By hand, like the others, so unsent work survives the upgrade. */
val AddStock = object : Migration(3, 4) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `stock` (`ingredientId` TEXT NOT NULL, `name` TEXT NOT NULL, `baseUnit` TEXT NOT NULL, " +
                "`onHand` TEXT, `parLevel` TEXT, `reorderPoint` TEXT, `status` TEXT NOT NULL, `countedAt` TEXT, PRIMARY KEY(`ingredientId`))",
        )
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `pending_counts` (`id` TEXT NOT NULL, `ingredientId` TEXT NOT NULL, `countedQty` TEXT NOT NULL, " +
                "`countedAt` TEXT NOT NULL, PRIMARY KEY(`id`))",
        )
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `pending_waste` (`id` TEXT NOT NULL, `ingredientId` TEXT NOT NULL, `quantity` TEXT NOT NULL, " +
                "`reason` TEXT NOT NULL, `note` TEXT, `occurredAt` TEXT NOT NULL, `photo` INTEGER NOT NULL, `objectKey` TEXT, PRIMARY KEY(`id`))",
        )
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `pending_check_photos` (`checkId` TEXT NOT NULL, `runId` TEXT NOT NULL, `itemId` TEXT NOT NULL, " +
                "`objectKey` TEXT, PRIMARY KEY(`checkId`))",
        )
        db.execSQL("ALTER TABLE `checklist_items` ADD COLUMN `photo` INTEGER NOT NULL DEFAULT 0")
    }
}

// The write bodies by hand, like ConfirmBody: the generated models type "number or string"
// quantities as empty classes. Decimals travel as strings, which the API parses exactly.
@Serializable
data class CountBody(
    val id: String,
    @SerialName("ingredient_id") val ingredientId: String,
    @SerialName("counted_qty") val countedQty: String,
    @SerialName("counted_at") val countedAt: String,
)

@Serializable
data class CountsBody(val counts: List<CountBody>)

@Serializable
data class WasteBody(
    val id: String,
    @SerialName("ingredient_id") val ingredientId: String,
    val quantity: String,
    val reason: String,
    val note: String?,
    @SerialName("photo_key") val photoKey: String?,
    @SerialName("occurred_at") val occurredAt: String,
)

@Serializable
data class WastesBody(val entries: List<WasteBody>)

interface StockWriteApi {
    @POST("v1/stock/counts")
    suspend fun counts(@Body body: CountsBody): Response<Unit>

    @POST("v1/waste")
    suspend fun waste(@Body body: WastesBody): Response<Unit>
}

/** Stock on hand, offline-first like the checklist: the screen reads Room only; a count or a
 * waste entry lands there and queues; [sync] sends the queues and pulls the levels. */
@Singleton
class StockRepository @Inject constructor(
    private val api: InventoryApi,
    private val write: StockWriteApi,
    private val dao: StockDao,
    edits: EditDao,
    private val scheduler: SyncScheduler,
    private val refused: RefusedOps,
    private val http: OkHttpClient, // no auth: the presigned URL is the credential
    @param:Named("photos") private val photos: File,
    private val prefs: AppPrefs,
) {
    private val lock = Mutex()
    private val _offline = MutableStateFlow(false)

    val items: Flow<List<StockItem>> = combine(dao.stock(), dao.counts(), dao.waste(), edits.edits()) { rows, counts, waste, queued ->
        withEdits(withPending(rows, counts, waste), queued)
    }
    val pendingCounts: Flow<Int> = dao.counts().map { it.size }
    val pendingWaste: Flow<Int> = dao.waste().map { it.size }
    val pendingCount: Flow<Int> = combine(pendingCounts, pendingWaste, Int::plus)

    /** True after a sync that couldn't reach the server, until one does. */
    val offline: StateFlow<Boolean> = _offline

    /** [qty] in the ingredient's base unit. */
    suspend fun count(ingredientId: String, qty: BigDecimal) {
        dao.insert(PendingCount(uuid7().toString(), ingredientId, qty.toPlainString(), Instant.now().toString()))
        scheduler.request(Queue.Stock)
    }

    /** [quantity] in the base unit; [photo] opens the picture to keep, if one was taken. */
    suspend fun logWaste(ingredientId: String, quantity: BigDecimal, reason: String, note: String?, photo: (() -> InputStream)?) {
        val id = uuid7().toString()
        if (photo != null) savePhoto(photo, photoFile(id))
        dao.insert(PendingWaste(id, ingredientId, quantity.toPlainString(), reason, note, Instant.now().toString(), photo != null))
        scheduler.request(Queue.Stock)
    }

    private fun photoFile(id: String) = File(photos, "$id.jpg")

    /** Push, then pull. False when the server couldn't be reached or a photo must wait; the
     * ops stay queued. Sent ops are cleared only with the pull that includes them, so a reply
     * lost halfway means a resend, which the server ignores. */
    suspend fun sync(): Boolean = lock.withLock {
        try {
            val counts = dao.pendingCounts()
            val sentCounts = pushOps(counts, Refusals) { batch -> write.counts(CountsBody(batch.map { CountBody(it.id, it.ingredientId, it.countedQty, it.countedAt) })) }
            // 422 and the rest of [Refusals]: the entry can't be stored (its ingredient was deleted);
            // no retry can fix that. It is kept, with the reason, in [refused].
            // Out of the queue at once, not with the pull below: if that fails, the op would stay
            // queued, count as unsent, and come back as a second row after a Discard.
            refused.record(RefusedKind.Count, sentCounts.refused, { it.id }, { dao.nameOf(it.ingredientId).orEmpty() })
            dao.deleteCounts(sentCounts.refused.map { it.op.id })
            var waiting = false
            val ready = dao.pendingWaste().mapNotNull { w ->
                try {
                    withPhotoKey(w)
                } catch (_: IOException) {
                    waiting = true // storage refused this photo; the entry waits, the rest go
                    null
                }
            }
            val sentWaste = pushOps(ready, Refusals) { batch ->
                write.waste(WastesBody(batch.map { WasteBody(it.id, it.ingredientId, it.quantity, it.reason, it.note, it.objectKey, it.occurredAt) }))
            }
            refused.record(RefusedKind.Waste, sentWaste.refused, { it.id }, { dao.nameOf(it.ingredientId).orEmpty() })
            dao.deleteWaste(sentWaste.refused.map { it.op.id })
            sentWaste.refused.forEach { photoFile(it.op.id).delete() }
            val reply = api.listStock()
            val levels = reply.body() ?: throw IOException("HTTP ${reply.code()}")
            dao.settle(levels.map { it.toRow() }, sentCounts.settled.map { it.id }, sentWaste.settled.map { it.id })
            sentWaste.settled.forEach { photoFile(it.id).delete() }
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

    /** The entry with its photo in storage, uploading it first if it isn't yet. */
    private suspend fun withPhotoKey(w: PendingWaste): PendingWaste {
        if (!w.photo || w.objectKey != null) return w
        val file = photoFile(w.id)
        if (!file.exists()) return w // app storage cleared: send the entry without its photo
        val key = uploadPhoto(http, file) { api.wasteUploadUrl(JpegUpload) }
        dao.wasteStored(w.id, key)
        return w.copy(objectKey = key)
    }
}
