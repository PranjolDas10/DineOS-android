package dev.dineos.app.data

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import dev.dineos.api.SchedulingApi
import dev.dineos.api.model.StaffOut
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.SerializationException
import java.io.IOException
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneId
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/** One shift on the day last loaded, with the person's name already attached: the phone only
 * ever shows "who, when", so the staff list isn't cached on its own. [day] and [zone] are the
 * restaurant's, so a shift reads the same wherever the phone is. */
@Entity(tableName = "shifts")
data class ShiftRow(
    @PrimaryKey val id: String,
    val staffName: String,
    val startsAt: Long, // epoch millis
    val endsAt: Long,
    val note: String?,
    val day: String, // the restaurant's local day, "2026-11-29"
    val zone: String, // IANA id
    val role: String? = null, // "Line cook": on the shift, not the person
)

@Dao
abstract class ShiftDao {
    @Query("SELECT * FROM shifts ORDER BY startsAt, staffName COLLATE NOCASE")
    abstract fun shifts(): Flow<List<ShiftRow>>

    @Insert
    protected abstract suspend fun insert(rows: List<ShiftRow>)

    @Query("DELETE FROM shifts")
    protected abstract suspend fun clear()

    /** One transaction: the screen never sees the old day half-replaced by the new one. */
    @Transaction
    open suspend fun replace(rows: List<ShiftRow>) {
        clear()
        insert(rows)
    }
}

/** Version 5 adds the shifts cache. By hand, like the others, so unsent work survives. */
val AddShifts = object : Migration(4, 5) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `shifts` (`id` TEXT NOT NULL, `staffName` TEXT NOT NULL, `startsAt` INTEGER NOT NULL, " +
                "`endsAt` INTEGER NOT NULL, `note` TEXT, `day` TEXT NOT NULL, `zone` TEXT NOT NULL, PRIMARY KEY(`id`))",
        )
    }
}

/** One shift of a browsed week. An empty [name] is a person no longer on the staff list. [mine] is
 * a shift of the staff member linked to the person signed in (staff.user_id). */
data class WeekShift(val id: String, val name: String, val start: Instant, val end: Instant, val note: String?, val role: String? = null, val mine: Boolean = false)

/** Today's shifts, read-only on the phone (the week is built on the dashboard). The screen reads
 * the cache; [load] fills it. */
@Singleton
class ScheduleRepository @Inject constructor(
    private val api: SchedulingApi,
    private val accounts: AccountRepository,
    private val dao: ShiftDao,
    private val clock: Clock,
) {
    val shifts: Flow<List<ShiftRow>> = dao.shifts()

    /** Replaces the cache with the restaurant's shifts for its local today. False when the server
     * couldn't be reached or answered with an error; the cache then keeps what it had. With
     * [mineOnly] (staff: the schedule is managers' only) it asks for just this person's shifts,
     * which carry no name. */
    suspend fun load(mineOnly: Boolean = false): Boolean = try {
        // The restaurant's own zone and date, so "today" is right for a phone in another zone. An
        // older server without /auth/me, or a failed call, falls back to the phone's.
        val me = accounts.me()
        val zone = me?.let { runCatching { ZoneId.of(it.timezone) }.getOrNull() } ?: clock.zone
        val day = me?.let { runCatching { LocalDate.parse(it.today) }.getOrNull() } ?: LocalDate.now(clock.withZone(zone))
        val start = day.atStartOfDay(zone).toInstant().toString()
        val end = day.plusDays(1).atStartOfDay(zone).toInstant().toString()
        fun row(id: UUID, name: String, startsAt: String, endsAt: String, note: String?, role: String?) = ShiftRow(
            id = id.toString(),
            staffName = name,
            startsAt = OffsetDateTime.parse(startsAt).toInstant().toEpochMilli(),
            endsAt = OffsetDateTime.parse(endsAt).toInstant().toEpochMilli(),
            note = note?.takeIf(String::isNotBlank),
            day = day.toString(),
            zone = zone.id,
            role = role?.takeIf(String::isNotBlank),
        )
        val rows = if (mineOnly) {
            val reply = api.myShifts(start, end)
            (reply.body() ?: throw IOException("HTTP ${reply.code()}")).items.map { row(it.id, "", it.startsAt, it.endsAt, it.note, it.role) }
        } else {
            val reply = api.listShifts(start, end)
            val list = reply.body() ?: throw IOException("HTTP ${reply.code()}")
            val names = if (list.items.isEmpty()) emptyMap() else staffNames()
            list.items.map { row(it.id, names[it.staffId] ?: "", it.startsAt, it.endsAt, it.note, it.role) }
        }
        dao.replace(rows)
        true
    } catch (_: IOException) {
        false
    } catch (_: SerializationException) {
        false // a reply this build can't read (an older API): keep the cache, don't crash
    }

    /** The restaurant's week starting [monday] in [zone], read live (not cached: the week is
     * browsed, and the dashboard is where it is built). Null when it couldn't be fetched. */
    suspend fun week(monday: LocalDate, zone: ZoneId): List<WeekShift>? = try {
        val reply = api.listShifts(monday.atStartOfDay(zone).toInstant().toString(), monday.plusDays(7).atStartOfDay(zone).toInstant().toString())
        val list = reply.body() ?: throw IOException("HTTP ${reply.code()}")
        val staff = if (list.items.isEmpty()) emptyList() else staffList()
        val names = staff.associate { it.id to it.name }
        // The staff rows linked to me: more than one is possible (a person on two crews), so a set.
        val me = accounts.me()?.userId
        val mine = if (me == null) emptySet() else staff.filter { it.userId == me }.mapTo(HashSet()) { it.id }
        list.items.map {
            WeekShift(
                it.id.toString(),
                names[it.staffId] ?: "",
                OffsetDateTime.parse(it.startsAt).toInstant(),
                OffsetDateTime.parse(it.endsAt).toInstant(),
                it.note?.takeIf(String::isNotBlank),
                it.role?.takeIf(String::isNotBlank),
                mine = it.staffId in mine,
            )
        }.sortedWith(compareBy({ it.start }, { it.name.lowercase() }))
    } catch (_: IOException) {
        null
    } catch (_: SerializationException) {
        null
    }

    /** Every staff member's name by id: shifts carry only the id. */
    private suspend fun staffNames(): Map<UUID, String> = staffList().associate { it.id to it.name }

    private suspend fun staffList(): List<StaffOut> {
        val staff = mutableListOf<StaffOut>()
        var cursor: UUID? = null
        do {
            val reply = api.listStaff(cursor)
            val page = reply.body() ?: throw IOException("HTTP ${reply.code()}")
            staff += page.items
            cursor = page.nextCursor
        } while (cursor != null)
        return staff
    }
}
