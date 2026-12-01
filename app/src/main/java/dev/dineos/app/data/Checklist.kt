package dev.dineos.app.data

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.RoomDatabase
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow
import java.security.SecureRandom
import java.util.UUID

/** One line of a checklist run, as shown on screen. The run's own fields are repeated on each
 * row: a restaurant has one or two runs a day, so a second table would only add a join. */
@Entity(tableName = "checklist_items", primaryKeys = ["runId", "itemId"])
data class ItemRow(
    val runId: String,
    val itemId: String,
    val runName: String,
    val dueAt: String, // ISO-8601 UTC, as the API sends it
    val position: Int,
    val label: String,
    val checked: Boolean,
    // A photo proves the latest check: the server's, or one taken here and not yet sent.
    @ColumnInfo(defaultValue = "0") val photo: Boolean = false,
    // Who ticked it and when (device time), from the server; null while unchecked or unknown.
    val checkedBy: String? = null,
    val checkedAt: String? = null,
)

/** A check or uncheck made on this phone that the server hasn't confirmed yet. `id` is a
 * UUIDv7 made here: the server ignores an id it has already stored, so sending the same op
 * twice (a timeout, a retried job) changes nothing. */
@Entity(tableName = "pending_checks")
data class PendingCheck(
    @PrimaryKey val id: String,
    val runId: String,
    val itemId: String,
    val checked: Boolean,
    val checkedAt: String, // when it happened on the phone, not when it synced
)

/** Photo proof taken on this phone for check [checkId] (a [PendingCheck] id). The photo is
 * `<checkId>.jpg` in the app's photo folder. It is sent after its check: the server answers 404
 * for a photo whose check it hasn't stored yet. */
@Entity(tableName = "pending_check_photos")
data class PendingPhoto(
    @PrimaryKey val checkId: String,
    val runId: String,
    val itemId: String,
    // Set once the photo is in storage: a retry then only repeats the attach, not the upload.
    val objectKey: String? = null,
)

/** The server's list with this phone's unsent ops applied on top, oldest first, so a tap made
 * offline doesn't flicker back when a refresh lands before the op has synced. Ops for items
 * the server no longer lists are ignored. */
fun merge(server: List<ItemRow>, pending: List<PendingCheck>, photos: List<PendingPhoto> = emptyList()): List<ItemRow> {
    val latest = pending.sortedBy { it.id }.associateBy { it.runId to it.itemId }
    val photoIds = photos.mapTo(HashSet()) { it.checkId }
    val proved = photos.mapTo(HashSet()) { it.runId to it.itemId }
    return server.map { row ->
        val key = row.runId to row.itemId
        when (val op = latest[key]) {
            // Nothing unsent for the item: the server's word, plus a photo whose check has
            // synced but which hasn't been attached yet.
            null -> row.copy(photo = row.photo || key in proved)
            // The server will show a photo only for the latest check, so the latest op decides.
            // My unsent tick has no name yet, only the time it happened.
            else -> row.copy(checked = op.checked, photo = op.checked && op.id in photoIds, checkedBy = null, checkedAt = if (op.checked) op.checkedAt else null)
        }
    }
}

@Dao
abstract class ChecklistDao {
    @Query("SELECT * FROM checklist_items ORDER BY dueAt, runId, position")
    abstract fun items(): Flow<List<ItemRow>>

    /** "Closing · Fryer off": what a check-off was about, for the list of refused ops. */
    @Query("SELECT runName || ' · ' || label FROM checklist_items WHERE runId = :runId AND itemId = :itemId")
    abstract suspend fun itemName(runId: String, itemId: String): String?

    @Query("SELECT COUNT(*) FROM pending_checks")
    abstract fun pendingCount(): Flow<Int>

    @Query("SELECT * FROM pending_checks ORDER BY id")
    abstract suspend fun pending(): List<PendingCheck>

    @Query("DELETE FROM pending_checks WHERE id IN (:ids)")
    abstract suspend fun delete(ids: List<String>)

    @Query("SELECT COUNT(*) FROM pending_check_photos")
    abstract fun photoCount(): Flow<Int>

    @Query("SELECT * FROM pending_check_photos ORDER BY checkId")
    abstract suspend fun photos(): List<PendingPhoto>

    @Query("UPDATE pending_check_photos SET objectKey = :key WHERE checkId = :checkId")
    abstract suspend fun photoStored(checkId: String, key: String?)

    @Query("DELETE FROM pending_check_photos WHERE checkId IN (:checkIds)")
    abstract suspend fun deletePhotos(checkIds: List<String>)

    @Query("UPDATE checklist_items SET checked = 1, photo = 1 WHERE runId = :runId AND itemId = :itemId")
    protected abstract suspend fun setProved(runId: String, itemId: String)

    @Insert
    protected abstract suspend fun insert(photo: PendingPhoto)

    @Query("UPDATE checklist_items SET checked = :checked, photo = 0 WHERE runId = :runId AND itemId = :itemId")
    protected abstract suspend fun setChecked(runId: String, itemId: String, checked: Boolean)

    @Insert
    protected abstract suspend fun insert(op: PendingCheck)

    @Insert
    protected abstract suspend fun insert(rows: List<ItemRow>)

    @Query("DELETE FROM checklist_items")
    protected abstract suspend fun clearItems()

    /** The tap: the visible state and the op to send change together or not at all. */
    @Transaction
    open suspend fun check(op: PendingCheck) {
        setChecked(op.runId, op.itemId, op.checked)
        insert(op)
    }

    /** Photo proof is a fresh check event carrying the photo: it is then the item's latest
     * check, which is the one the server shows the photo for. Check, photo and screen together. */
    @Transaction
    open suspend fun prove(op: PendingCheck, photo: PendingPhoto) {
        setProved(op.runId, op.itemId)
        insert(op)
        insert(photo)
    }

    /** Swap in what the server says, keeping unsent taps on top. One transaction, so the
     * screen never observes the half-way state (or a tap made mid-refresh being lost). */
    @Transaction
    open suspend fun replace(server: List<ItemRow>) {
        clearItems()
        insert(merge(server, pending(), photos()))
    }
}

@Database(
    entities = [
        ItemRow::class, PendingCheck::class, OrderRow::class, PendingUpload::class,
        PendingPhoto::class, StockRow::class, PendingCount::class, PendingWaste::class, ShiftRow::class,
        RecordRow::class, PendingEdit::class, RefusedOp::class, OrderItemRow::class,
    ],
    version = 9,
    exportSchema = false,
)
abstract class AppDatabase : RoomDatabase() {
    abstract fun checklist(): ChecklistDao
    abstract fun orders(): OrderDao
    abstract fun uploads(): UploadDao
    abstract fun stock(): StockDao
    abstract fun shifts(): ShiftDao
    abstract fun edits(): EditDao
    abstract fun refused(): RefusedDao
}

private val random = SecureRandom()

/** A UUIDv7: 48 bits of millisecond time, then random bits. Ids made later sort later, which is
 * how [merge] and the server order ops, and offline phones can make them without asking. */
fun uuid7(nowMillis: Long = System.currentTimeMillis()): UUID {
    val high = (nowMillis shl 16) or 0x7000L or (random.nextLong() and 0x0FFFL)
    val low = (random.nextLong() and 0x3FFFFFFFFFFFFFFFL) or Long.MIN_VALUE // variant bits "10"
    return UUID(high, low)
}
