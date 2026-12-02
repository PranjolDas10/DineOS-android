package dev.dineos.app.data

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Upsert
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.nullable
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import retrofit2.Response
import retrofit2.http.Body
import retrofit2.http.GET
import retrofit2.http.Header
import retrofit2.http.PATCH
import retrofit2.http.Path
import retrofit2.http.Query as Param
import java.io.IOException
import java.math.BigDecimal
import javax.inject.Inject
import javax.inject.Singleton

enum class FieldType { Text, OptionalText, Qty }

/** The records the phone edits, and the fields it edits on each. Every one is versioned on the
 * server (PATCH with If-Match, 412 when the version moved), which is what makes a merge
 * possible: the phone always knows which version its edit was made against. */
enum class RecordKind(val path: String, val fields: Map<String, FieldType>, val managersOnly: Boolean) {
    // Par and reorder point: the numbers the owner changes standing at the shelf. Only managers
    // edit them, so only managers' phones keep the snapshot.
    Ingredient("ingredients", mapOf("par_level" to FieldType.Qty, "reorder_point" to FieldType.Qty), managersOnly = true),
    // Staff read suppliers too (the Suppliers screen lists them), so every phone keeps the list.
    Supplier("suppliers", mapOf("name" to FieldType.Text, "phone" to FieldType.OptionalText, "contact_name" to FieldType.OptionalText, "email" to FieldType.OptionalText), managersOnly = false),
    ;

    /** One spelling per value, so equal values compare equal: decimals without trailing zeros,
     * blank optional text as null, text trimmed (the server trims too). */
    fun normalize(field: String, value: String?): String? {
        val v = value?.trim()
        return when (fields.getValue(field)) {
            FieldType.Text -> v
            FieldType.OptionalText -> v?.ifEmpty { null }
            FieldType.Qty -> v?.ifEmpty { null }?.let { BigDecimal(it).stripTrailingZeros().toPlainString() }
        }
    }

    /** The record as this phone keeps it, from the API's JSON for it. */
    fun row(json: JsonObject): RecordRow {
        fun text(key: String) = (json[key] as? JsonPrimitive)?.contentOrNull
        val values = fields.keys.associateWith { normalize(it, text(it)) }
        return RecordRow(name, text("id")!!, json.getValue("version").jsonPrimitive.int, text("name").orEmpty(), text("base_unit"), encodeFields(values))
    }

    fun body(changes: Fields) = JsonObject(changes.mapValues { (_, v) -> v?.let(::JsonPrimitive) ?: JsonNull })
}

/** The server's copy of an editable record, as last read: what an edit starts from. */
@Entity(tableName = "records", primaryKeys = ["kind", "id"])
data class RecordRow(
    val kind: String, // RecordKind.name
    val id: String,
    val version: Int,
    val label: String, // the name, for lists and the merge screen
    val unit: String?, // an ingredient's base unit (g, ml or each); null for a supplier
    val fields: String, // JSON Fields
)

/** An edit made on this phone and not yet on the server: one per record, holding the fields I
 * changed ([mine]) and the record as it was when I started ([base], at [baseVersion]). The
 * server takes it only at that version. When it refused because someone else saved first,
 * [theirs] (at [theirsVersion]) is the record it has now, and the edit waits for a person on the
 * merge screen. Ids are UUIDv7 like every op here. */
@Entity(tableName = "pending_edits", indices = [Index(value = ["kind", "recordId"], unique = true)])
data class PendingEdit(
    @PrimaryKey val id: String,
    val kind: String,
    val recordId: String,
    val label: String,
    val unit: String?,
    val baseVersion: Int,
    val base: String, // JSON Fields: every editable field
    val mine: String, // JSON Fields: only the changed ones
    val theirsVersion: Int? = null,
    val theirs: String? = null,
)

private val fieldsJson = Json
private val fieldsSerializer = MapSerializer(String.serializer(), String.serializer().nullable)

fun encodeFields(fields: Fields): String = fieldsJson.encodeToString(fieldsSerializer, fields)
fun decodeFields(json: String): Fields = fieldsJson.decodeFromString(fieldsSerializer, json)

val RecordRow.values get() = decodeFields(fields)
val PendingEdit.baseFields get() = decodeFields(base)
val PendingEdit.mineFields get() = decodeFields(mine)
val PendingEdit.theirsFields get() = theirs?.let(::decodeFields)
val PendingEdit.inConflict get() = theirs != null

/** The edit once [mine] is on the server at [row]'s version: the server now holds my change,
 * so it becomes the base, and whatever I typed since the send (still in [current]) stays queued
 * on top of it. Null when nothing is left to send. */
fun afterAccepted(current: PendingEdit, row: RecordRow): PendingEdit? {
    val server = row.values
    val left = current.mineFields.filter { (f, v) -> server[f] != v }
    return if (left.isEmpty()) null else current.copy(baseVersion = row.version, base = row.fields, mine = encodeFields(left), theirsVersion = null, theirs = null)
}

/** The edit once the server refused its version and sent [row], its record now: the three-way
 * merge decides. Only-mine fields are rebased onto theirs to resend; a field both changed parks
 * the edit as a conflict; nothing left to send means they already have it all. */
fun afterRefused(current: PendingEdit, row: RecordRow): PendingEdit? {
    val merge = merge3(current.baseFields, current.mineFields, row.values)
    return when {
        merge.conflicts.isNotEmpty() -> current.copy(theirsVersion = row.version, theirs = row.fields)
        merge.patch.isEmpty() -> null
        else -> current.copy(baseVersion = row.version, base = row.fields, mine = encodeFields(merge.patch), theirsVersion = null, theirs = null)
    }
}

@Dao
abstract class EditDao {
    @Query("SELECT * FROM pending_edits ORDER BY id")
    abstract fun edits(): Flow<List<PendingEdit>>

    @Query("SELECT * FROM pending_edits ORDER BY id")
    abstract suspend fun pendingEdits(): List<PendingEdit>

    @Query("SELECT * FROM pending_edits WHERE id = :id")
    abstract suspend fun edit(id: String): PendingEdit?

    @Query("SELECT * FROM pending_edits WHERE kind = :kind AND recordId = :recordId")
    abstract suspend fun editOf(kind: String, recordId: String): PendingEdit?

    @Query("SELECT * FROM records WHERE kind = :kind ORDER BY label COLLATE NOCASE")
    abstract fun records(kind: String): Flow<List<RecordRow>>

    @Query("SELECT * FROM records WHERE kind = :kind AND id = :id")
    abstract fun recordFlow(kind: String, id: String): Flow<RecordRow?>

    @Query("SELECT * FROM records WHERE kind = :kind AND id = :id")
    abstract suspend fun record(kind: String, id: String): RecordRow?

    @Upsert
    abstract suspend fun upsert(edit: PendingEdit)

    @Upsert
    abstract suspend fun upsert(row: RecordRow)

    @Upsert
    protected abstract suspend fun upsertRows(rows: List<RecordRow>)

    @Query("DELETE FROM pending_edits WHERE id = :id")
    abstract suspend fun delete(id: String)

    @Query("DELETE FROM records WHERE kind = :kind")
    protected abstract suspend fun clearRecords(kind: String)

    @Transaction
    open suspend fun replaceRecords(kind: String, rows: List<RecordRow>) {
        clearRecords(kind)
        upsertRows(rows)
    }

    /** The edit as [change] says from what is stored now, with the record, in one transaction: an
     * edit typed while a send was out is read here, after that send settled, so it's never lost. */
    @Transaction
    open suspend fun settle(id: String, row: RecordRow, change: (PendingEdit, RecordRow) -> PendingEdit?) {
        upsert(row)
        val current = edit(id) ?: return
        change(current, row)?.let { upsert(it) } ?: delete(id)
    }

    /** Folds [values] (a form's fields) into this record's queued edit, or starts one from the
     * stored record. A field set back to what the base had is no longer an edit, unless the edit
     * is out being sent ([sending]): the server may take the old value, so going back to the base
     * is then a change of its own, kept for the next send. */
    @Transaction
    open suspend fun applyEdit(kind: RecordKind, recordId: String, values: Fields, sending: Boolean, newId: () -> String): Boolean {
        val queued = editOf(kind.name, recordId)
        val row = record(kind.name, recordId)
        val base = queued?.baseFields ?: row?.values ?: return false
        val typed = values.mapValues { (f, v) -> kind.normalize(f, v) }
        val sent = if (sending) queued?.mineFields.orEmpty().keys else emptySet()
        val mine = (queued?.mineFields.orEmpty() + typed).filter { (f, v) -> v != base[f] || f in sent }
        when {
            mine.isNotEmpty() -> upsert(
                queued?.copy(mine = encodeFields(mine))
                    ?: PendingEdit(newId(), kind.name, recordId, row!!.label, row.unit, row.version, row.fields, encodeFields(mine)),
            )
            queued != null && !queued.inConflict -> delete(queued.id)
            // In conflict and typed back to the base: keep it, so the merge screen still asks.
            queued != null -> upsert(queued.copy(mine = encodeFields(mine)))
        }
        return true
    }

    /** Settles a parked conflict with [choices] (stored values, one per conflicting field): the
     * edit is rebased onto their version, or deleted when nothing is left to send. In one
     * transaction, so an edit typed while the merge screen was open is never written over. False
     * when the conflicts no longer match the choices. */
    @Transaction
    open suspend fun resolve(id: String, choices: Fields): Boolean {
        val edit = edit(id) ?: return false
        val theirs = edit.theirsFields ?: return false
        val merge = merge3(edit.baseFields, edit.mineFields, theirs)
        if (!merge.conflicts.all { it.field in choices }) return false
        val patch = merge.resolved(choices)
        if (patch.isEmpty()) delete(id) else upsert(edit.copy(baseVersion = edit.theirsVersion!!, base = encodeFields(theirs), mine = encodeFields(patch), theirsVersion = null, theirs = null))
        return true
    }
}

/** Version 6 adds editable record snapshots and the record-edit queue. By hand, like the
 * others, so unsent work survives the upgrade. */
val AddEdits = object : Migration(5, 6) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `records` (`kind` TEXT NOT NULL, `id` TEXT NOT NULL, `version` INTEGER NOT NULL, " +
                "`label` TEXT NOT NULL, `unit` TEXT, `fields` TEXT NOT NULL, PRIMARY KEY(`kind`, `id`))",
        )
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `pending_edits` (`id` TEXT NOT NULL, `kind` TEXT NOT NULL, `recordId` TEXT NOT NULL, " +
                "`label` TEXT NOT NULL, `unit` TEXT, `baseVersion` INTEGER NOT NULL, `base` TEXT NOT NULL, `mine` TEXT NOT NULL, " +
                "`theirsVersion` INTEGER, `theirs` TEXT, PRIMARY KEY(`id`))",
        )
        db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_pending_edits_kind_recordId` ON `pending_edits` (`kind`, `recordId`)")
    }
}

/** The versioned records by path, as JSON: one interface for every [RecordKind], since each
 * kind's fields are listed in the enum rather than in a generated model. */
interface RecordApi {
    @GET("v1/{path}")
    suspend fun list(@Path("path") path: String, @Param("cursor") cursor: String?, @Param("limit") limit: Int): Response<JsonObject>

    @GET("v1/{path}/{id}")
    suspend fun get(@Path("path") path: String, @Path("id") id: String): Response<JsonObject>

    @PATCH("v1/{path}/{id}")
    suspend fun patch(@Path("path") path: String, @Path("id") id: String, @Header("If-Match") ifMatch: String, @Body body: JsonObject): Response<JsonObject>
}

/** A supplier as the list shows it: [edited] while a change of mine hasn't reached the server. */
data class SupplierItem(val id: String, val name: String, val phone: String?, val edited: Boolean, val contactName: String? = null, val email: String? = null)

/** A record as an edit form shows it: the server's copy with my queued changes on top. */
data class EditableRecord(val kind: RecordKind, val id: String, val label: String, val unit: String?, val values: Fields, val pending: Boolean, val conflict: Boolean)

/** Record edits, offline-first like every other write: an edit lands in Room against the version
 * it was made on and queues; [sync] sends it with If-Match. A 412 means someone saved first: the
 * phone reads their record and merges three ways ([merge3]). Only a field we both changed, to
 * different values, stops the edit; it then waits in [conflicts] for the merge screen. Nothing
 * is ever sent over a version this phone hasn't seen. */
@Singleton
class EditRepository @Inject constructor(
    private val api: RecordApi,
    private val dao: EditDao,
    private val scheduler: SyncScheduler,
    private val refused: RefusedOps,
    private val accounts: AccountRepository,
    private val prefs: AppPrefs,
) {
    private val lock = Mutex()
    private val _offline = MutableStateFlow(false)

    // The record whose edit is out on the wire ("Kind/id"), so a save made meanwhile keeps a field
    // typed back to its old value (see EditDao.applyEdit).
    @Volatile private var sending: String? = null

    val edits: Flow<List<PendingEdit>> = dao.edits()
    val conflicts: Flow<List<PendingEdit>> = edits.map { all -> all.filter { it.inConflict } }
    val pendingCount: Flow<Int> = edits.map { it.size }

    /** True after a sync that couldn't reach the server, until one does. */
    val offline: StateFlow<Boolean> = _offline

    /** The suppliers this phone has, name and phone with this phone's unsent edits on top, so the
     * list reads with no signal and shows an edit the moment it is made. */
    val suppliers: Flow<List<SupplierItem>> = combine(dao.records(RecordKind.Supplier.name), edits) { rows, queued ->
        val mine = queued.filter { it.kind == RecordKind.Supplier.name }.associateBy { it.recordId }
        rows.map { row ->
            val edit = mine[row.id]
            val values = row.values + edit?.mineFields.orEmpty()
            SupplierItem(row.id, values["name"] ?: row.label, values["phone"], edit != null, values["contact_name"], values["email"])
        }.sortedBy { it.name.lowercase() }
    }

    /** Re-reads every supplier from the server into the phone. False when it can't be reached. */
    suspend fun refreshSuppliers(): Boolean = lock.withLock {
        try {
            pull(RecordKind.Supplier)
            true
        } catch (_: IOException) {
            false
        } catch (_: SerializationException) {
            false
        }
    }

    fun record(kind: RecordKind, id: String): Flow<EditableRecord?> =
        combine(dao.recordFlow(kind.name, id), edits.map { all -> all.firstOrNull { it.kind == kind.name && it.recordId == id } }) { row, edit ->
            val source = row ?: return@combine null
            EditableRecord(kind, id, source.label, source.unit, source.values + edit?.mineFields.orEmpty(), edit != null, edit?.inConflict == true)
        }

    /** Reads one record from the server into the store, for a form opened on a record the last
     * sync didn't bring (made on the dashboard a minute ago). False when it can't be reached. */
    suspend fun fetch(kind: RecordKind, id: String): Boolean = try {
        api.get(kind.path, id).body()?.let { dao.upsert(kind.row(it)) } != null
    } catch (_: IOException) {
        false
    } catch (_: SerializationException) {
        false
    }

    /** Queues [values], a form's fields (unchanged ones included; they drop out). False when the
     * phone has never read the record, so there is no version to make the edit against. */
    suspend fun edit(kind: RecordKind, id: String, values: Fields): Boolean {
        val stored = dao.applyEdit(kind, id, values, sending == "${kind.name}/$id") { uuid7().toString() }
        if (stored) scheduler.request(Queue.Edits, Queue.Stock)
        return stored
    }

    /** Settles a conflict: [choices] has a value for every conflicting field (mine, theirs or a
     * new one). The edit is rebased onto their version and sent. False when the edit changed
     * under the screen (a choice is missing); the screen then shows the new conflicts. */
    suspend fun resolve(editId: String, choices: Fields): Boolean {
        val kind = dao.edit(editId)?.let { RecordKind.valueOf(it.kind) } ?: return false
        val done = dao.resolve(editId, choices.mapValues { (f, v) -> kind.normalize(f, v) })
        if (done) scheduler.request(Queue.Edits, Queue.Stock)
        return done
    }

    /** Drops my edit: the server's record stands as it is. */
    suspend fun discard(editId: String) = dao.delete(editId)

    /** Sends every edit not waiting on a person, then re-reads the records. False when the
     * server couldn't be reached; the edits stay queued. A parked conflict is not a failure:
     * retrying can't settle it, only the merge screen can. */
    suspend fun sync(): Boolean = lock.withLock {
        try {
            var done = true
            for (edit in dao.pendingEdits().filterNot { it.inConflict }) done = push(edit) && done
            // Staff can't edit what only managers edit, so their phones don't download it. A role
            // not known yet (first run on a weak signal) pulls everything: staff may read these
            // lists anyway, and a manager must not be left with no snapshot to edit from.
            val manages = accounts.role()?.manages != false
            for (kind in RecordKind.entries) if (manages || !kind.managersOnly) pull(kind)
            _offline.value = false
            if (done) prefs.setLastSync(System.currentTimeMillis())
            done
        } catch (_: IOException) {
            _offline.value = true
            false
        } catch (_: SerializationException) {
            _offline.value = true
            false
        }
    }

    /** One edit to the server. A 412 rebases it and tries again, a few times: each round means
     * someone else saved in between, and the merge makes progress against their newer copy. */
    private suspend fun push(first: PendingEdit): Boolean {
        sending = "${first.kind}/${first.recordId}"
        try {
            return pushOne(first)
        } finally {
            sending = null
        }
    }

    private suspend fun pushOne(first: PendingEdit): Boolean {
        // Re-read after marking it as sending: a save in between is in this copy, not lost to it.
        var edit = dao.edit(first.id)?.takeUnless { it.inConflict } ?: return true
        repeat(3) {
            val kind = RecordKind.valueOf(edit.kind)
            val reply = api.patch(kind.path, edit.recordId, "\"${edit.baseVersion}\"", kind.body(edit.mineFields))
            when {
                reply.isSuccessful -> {
                    dao.settle(edit.id, kind.row(reply.body() ?: throw IOException("empty body")), ::afterAccepted)
                    return true
                }
                reply.code() == 412 -> {
                    val now = api.get(kind.path, edit.recordId)
                    if (now.code() in Refusals) return dropped(edit, now.code(), problemDetail(now.errorBody()?.string()))
                    val row = kind.row(now.body() ?: throw IOException("HTTP ${now.code()}"))
                    dao.settle(edit.id, row, ::afterRefused)
                    edit = dao.edit(edit.id)?.takeUnless { it.inConflict } ?: return true
                }
                reply.code() in Refusals -> return dropped(edit, reply.code(), problemDetail(reply.errorBody()?.string()))
                else -> throw IOException("HTTP ${reply.code()}")
            }
        }
        return false
    }

    /** The server will never take this edit: it leaves the queue, and stays in front of a person
     * as a refused op until they discard it. */
    private suspend fun dropped(edit: PendingEdit, code: Int, detail: String?): Boolean {
        refused.record(RefusedKind.Edit, listOf(Refusal(edit, code, detail)), { it.id }, { it.label })
        dao.delete(edit.id)
        return true
    }

    /** Every record of [kind], so a form opens offline. Staff may not read some: skipped. */
    private suspend fun pull(kind: RecordKind) {
        val rows = mutableListOf<RecordRow>()
        var cursor: String? = null
        repeat(50) {
            val reply = api.list(kind.path, cursor, 200)
            if (reply.code() == 403) return
            val page = reply.body() ?: throw IOException("HTTP ${reply.code()}")
            page.getValue("items").jsonArray.mapTo(rows) { kind.row(it.jsonObject) }
            cursor = (page["next_cursor"] as? JsonPrimitive)?.contentOrNull
            if (cursor == null) {
                dao.replaceRecords(kind.name, rows)
                return
            }
        }
    }
}
