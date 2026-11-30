package dev.dineos.app.data

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Upsert
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import dev.dineos.api.OrdersApi
import dev.dineos.api.model.OrderDetail
import dev.dineos.api.model.OrderOut
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.SerializationException
import java.io.IOException
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneId
import java.util.UUID
import kotlin.math.min
import kotlin.random.Random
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

    /** One order from the live stream: inserted, or replaced when it changed. */
    @Upsert
    abstract suspend fun upsert(row: OrderRow)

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

/** Where the live feed stands, for the badge on the Orders screen. */
enum class LiveState {
    Connecting, // the first connection, not open yet
    Live, // open: new orders appear as they happen
    Reconnecting, // dropped: trying again, and pulling the day in the meantime
    Off, // the server refuses this stream (not a manager): pull-to-refresh only
}

/** How long to wait before connection attempt number [failures] + 1: 3 s (what the server's
 * `retry:` line asks for), doubling to a 30 s ceiling, plus up to a quarter more at random so
 * every phone doesn't come back in the same second after a server restart. */
fun reconnectDelayMillis(failures: Int, jitter: Double = Random.nextDouble()): Long {
    val base = min(3_000L shl min(failures, 4), 30_000L)
    return base + (base * 0.25 * jitter).toLong()
}

/** The order feed. The screen reads only the cache; [load] fills it from the server and [live]
 * keeps it current from the stream. The screen needs no change for either. */
@Singleton
class OrdersRepository @Inject constructor(private val api: OrdersApi, private val dao: OrderDao, private val stream: OrderStream) {
    fun day(day: LocalDate): Flow<List<OrderRow>> = dao.day(day.toString())

    // A pull and a streamed order write the same cache. Without this, a pull whose snapshot
    // predates an order could land after that order's upsert and wipe it, and the stream would
    // never send it again. Held across the whole pull (fetch and replace), an order that arrives
    // mid-pull waits and is applied on top of the snapshot.
    private val cacheLock = Mutex()

    /** Keeps [day]'s cache current while collected, and says where the connection stands.
     * Every (re)connection pulls the whole day first, because the server's catch-up after a gap
     * is best effort; then each streamed order is written into the cache as it arrives. When the
     * connection drops it reconnects with backoff, resuming from the last event seen, and pulls
     * the day again on every failed attempt so the feed still moves while the stream is down. A
     * 403 ends it with [LiveState.Off]. Cancel the collector to stop (the screen is no longer
     * visible); nothing runs in the background. */
    fun live(day: LocalDate, zone: ZoneId, delayFor: (Int) -> Long = ::reconnectDelayMillis): Flow<LiveState> = flow {
        var lastId: String? = null
        var failures = 0
        emit(LiveState.Connecting)
        while (true) {
            try {
                stream.connect(lastId).collect { event ->
                    when (event) {
                        StreamEvent.Open -> {
                            failures = 0
                            emit(LiveState.Live)
                            load(day, zone)
                        }
                        is StreamEvent.Order -> {
                            // The cache holds one day; an order from another day (after midnight,
                            // say) belongs to a day this screen isn't showing.
                            val row = event.order.toRow(day)
                            if (Instant.ofEpochMilli(row.placedAt).atZone(zone).toLocalDate() == day) cacheLock.withLock { dao.upsert(row) }
                            event.id?.let { lastId = it }
                        }
                    }
                }
            } catch (_: StreamRefused) {
                emit(LiveState.Off)
                return@flow
            } catch (_: IOException) {
                // fall through: same as a clean close
            }
            emit(LiveState.Reconnecting)
            load(day, zone)
            delay(delayFor(failures++))
        }
    }

    /** Replaces the cache with [day]'s orders, midnight to midnight in [zone]. False when the
     * server couldn't be reached or answered with an error; the cache then keeps what it had. */
    suspend fun load(day: LocalDate, zone: ZoneId): Boolean = cacheLock.withLock { pull(day, zone) }

    private suspend fun pull(day: LocalDate, zone: ZoneId): Boolean = try {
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
