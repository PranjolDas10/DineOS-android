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
import dev.dineos.api.model.OrderItemOut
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

/** One line of a cached order, kept once the order has been opened, so it opens again with no
 * signal. Lives as long as its order is in the cache. */
@Entity(tableName = "order_items", primaryKeys = ["orderId", "position"])
data class OrderItemRow(
    val orderId: String,
    val position: Int,
    val name: String,
    val menuItemId: String?,
    val quantity: String,
    val unitPriceCents: Int,
    val lineTotalCents: Int,
) {
    fun toOut() = OrderItemOut(name, menuItemId?.let(UUID::fromString), quantity, unitPriceCents, lineTotalCents)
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

    @Query("DELETE FROM order_items WHERE orderId NOT IN (SELECT id FROM orders)")
    protected abstract suspend fun pruneItems()

    /** One transaction: the feed never shows the old day half-replaced by the new one. */
    @Transaction
    open suspend fun replace(rows: List<OrderRow>) {
        clear()
        insert(rows)
        pruneItems()
    }

    @Query("SELECT * FROM order_items WHERE orderId = :orderId ORDER BY position")
    abstract suspend fun items(orderId: String): List<OrderItemRow>

    @Query("SELECT EXISTS(SELECT 1 FROM orders WHERE id = :orderId)")
    protected abstract suspend fun cached(orderId: String): Boolean

    @Query("DELETE FROM order_items WHERE orderId = :orderId")
    protected abstract suspend fun deleteItems(orderId: String)

    @Insert
    protected abstract suspend fun insertItems(rows: List<OrderItemRow>)

    /** Only for an order still in the cache: a reply that lands after the day moved on, or
     * after sign-out wiped everything, has nothing to belong to. */
    @Transaction
    open suspend fun saveItems(orderId: String, rows: List<OrderItemRow>) {
        if (!cached(orderId)) return
        deleteItems(orderId)
        insertItems(rows)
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

/** Version 8 caches the lines of orders that were opened. */
val AddOrderItems = object : Migration(7, 8) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `order_items` (`orderId` TEXT NOT NULL, `position` INTEGER NOT NULL, `name` TEXT NOT NULL, " +
                "`menuItemId` TEXT, `quantity` TEXT NOT NULL, `unitPriceCents` INTEGER NOT NULL, `lineTotalCents` INTEGER NOT NULL, " +
                "PRIMARY KEY(`orderId`, `position`))",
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
     * visible); nothing runs in the background. [onPull] hears how each of those pulls went, so a
     * screen that leaves the first load to the stream still knows when it has one. */
    fun live(day: LocalDate, zone: ZoneId, delayFor: (Int) -> Long = ::reconnectDelayMillis, onPull: (Boolean) -> Unit = {}): Flow<LiveState> = flow {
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
                            onPull(load(day, zone))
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
            onPull(load(day, zone))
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

    /** One order with its lines, or null when it can't be fetched. The lines are kept, so the
     * order opens with no signal next time. */
    suspend fun detail(id: String): OrderDetail? = try {
        api.getOrder(UUID.fromString(id)).body()?.also { order ->
            dao.saveItems(id, order.items.mapIndexed { i, it -> OrderItemRow(id, i, it.name, it.menuItemId?.toString(), it.quantity, it.unitPriceCents, it.lineTotalCents) })
        }
    } catch (_: IOException) {
        null
    } catch (_: SerializationException) {
        null
    }

    /** The lines kept from the last time this order was opened; null when it never was. */
    suspend fun cachedLines(id: String): List<OrderItemOut>? = dao.items(id).takeIf { it.isNotEmpty() }?.map { it.toOut() }
}
