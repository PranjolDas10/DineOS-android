package dev.dineos.app.data

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import dev.dineos.api.OrdersApi
import dev.dineos.api.model.OrderDetail
import dev.dineos.api.model.OrderOut
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.SerializationException
import java.io.IOException
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneId
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/** One order in the feed. Only the last day loaded is kept on the phone, so the owner can still
 * read it with no signal; [day] says which day that is. Money in cents, like the API. */
@Entity(tableName = "orders")
data class OrderRow(
    @PrimaryKey val id: String,
    val day: String, // the restaurant's local day, "2026-11-29"
    val channel: String,
    val externalId: String,
    val status: String,
    val placedAt: Long, // epoch millis
    val subtotalCents: Int,
    val taxCents: Int,
    val tipCents: Int,
    val totalCents: Int,
) {
    val cancelled get() = status == "cancelled"
}

@Dao
abstract class OrderDao {
    @Query("SELECT * FROM orders WHERE day = :day ORDER BY placedAt DESC, id")
    abstract fun day(day: String): Flow<List<OrderRow>>

    @Insert
    protected abstract suspend fun insert(rows: List<OrderRow>)

    @Query("DELETE FROM orders")
    protected abstract suspend fun clear()

    /** One transaction: the feed never shows the old day half-replaced by the new one. */
    @Transaction
    open suspend fun replace(rows: List<OrderRow>) {
        clear()
        insert(rows)
    }
}

/** Version 2 adds the order cache. Written out by hand so an app update keeps unsent
 * check-offs: the alternative, a destructive migration, would drop them. */
val AddOrders = object : Migration(1, 2) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `orders` (`id` TEXT NOT NULL, `day` TEXT NOT NULL, `channel` TEXT NOT NULL, " +
                "`externalId` TEXT NOT NULL, `status` TEXT NOT NULL, `placedAt` INTEGER NOT NULL, `subtotalCents` INTEGER NOT NULL, " +
                "`taxCents` INTEGER NOT NULL, `tipCents` INTEGER NOT NULL, `totalCents` INTEGER NOT NULL, PRIMARY KEY(`id`))",
        )
    }
}

fun OrderOut.toRow(day: LocalDate) = OrderRow(
    id = id.toString(),
    day = day.toString(),
    channel = channel,
    externalId = externalId,
    status = status,
    placedAt = OffsetDateTime.parse(placedAt).toInstant().toEpochMilli(),
    subtotalCents = subtotalCents,
    taxCents = taxCents,
    tipCents = tipCents,
    totalCents = totalCents,
)

/** The order feed. The screen reads only the cache; [load] fills it from the server. A live
 * stream later writes into the same cache, and the screen needs no change for it. */
@Singleton
class OrdersRepository @Inject constructor(private val api: OrdersApi, private val dao: OrderDao) {
    fun day(day: LocalDate): Flow<List<OrderRow>> = dao.day(day.toString())

    /** Replaces the cache with [day]'s orders, midnight to midnight in [zone]. False when the
     * server couldn't be reached or answered with an error; the cache then keeps what it had. */
    suspend fun load(day: LocalDate, zone: ZoneId): Boolean = try {
        val start = day.atStartOfDay(zone).toInstant().toString()
        val end = day.plusDays(1).atStartOfDay(zone).toInstant().toString()
        val reply = api.listOrders(start, end)
        val list = reply.body() ?: throw IOException("HTTP ${reply.code()}")
        dao.replace(list.items.map { it.toRow(day) })
        true
    } catch (_: IOException) {
        false
    } catch (_: SerializationException) {
        false // a reply this build can't read (an older API): keep the cache, don't crash
    }

    /** One order with its lines, or null when it can't be fetched. Lines aren't cached: the
     * feed is what the owner checks with no signal, the lines are what they tap into after. */
    suspend fun detail(id: String): OrderDetail? = try {
        api.getOrder(UUID.fromString(id)).body()
    } catch (_: IOException) {
        null
    } catch (_: SerializationException) {
        null
    }
}
