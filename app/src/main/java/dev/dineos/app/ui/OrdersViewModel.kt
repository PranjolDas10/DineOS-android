package dev.dineos.app.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.dineos.api.model.OrderItemOut
import dev.dineos.app.data.AccountRepository
import dev.dineos.app.data.LiveState
import dev.dineos.app.data.OrderRow
import dev.dineos.app.data.OrdersRepository
import dev.dineos.app.data.SignOutGate
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.time.Clock
import java.time.Duration
import java.time.LocalDate
import java.time.ZoneId
import javax.inject.Inject

/** The chips always offered, in this order, so the row doesn't reshuffle from day to day. A
 * channel outside this list that shows up in the day's orders gets a chip after them. */
val ChannelChips = listOf("ubereats", "doordash", "pickup", "dine_in")

data class OrdersUi(
    val day: LocalDate,
    val today: LocalDate,
    val channel: String? = null, // null: all channels
    val channels: List<String> = ChannelChips,
    val orders: List<OrderRow> = emptyList(), // the chosen channel's, cancelled ones included
    val count: Int = 0, // orders that count: the chosen channel's, minus the cancelled
    val totalCents: Long = 0,
    val cancelled: Int = 0,
    val refreshing: Boolean = true,
    // Nothing to show yet and the first answer is on its way: the totals are blank, not zero.
    val loading: Boolean = false,
    val offline: Boolean = false,
    val live: LiveState? = null, // null: not streaming (another day, or the screen is out of sight)
    val zone: ZoneId = ZoneId.systemDefault(), // the restaurant's: order times are read in it
) {
    val isToday get() = day == today
}

/** The feed as the screen shows it. A cancelled order stays in the list, marked, but earned
 * nothing, so it is left out of the count and the total (the web Orders page does the same). */
fun ordersUi(rows: List<OrderRow>, day: LocalDate, today: LocalDate, channel: String?, refreshing: Boolean, offline: Boolean, live: LiveState? = null, zone: ZoneId = ZoneId.systemDefault()): OrdersUi {
    val shown = if (channel == null) rows else rows.filter { it.channel == channel }
    val kept = shown.filterNot { it.cancelled }
    return OrdersUi(
        day = day,
        today = today,
        channel = channel,
        channels = ChannelChips + rows.map { it.channel }.distinct().filterNot { it in ChannelChips }.sorted(),
        orders = shown,
        count = kept.size,
        totalCents = kept.sumOf { it.totalCents.toLong() },
        cancelled = shown.size - kept.size,
        refreshing = refreshing,
        loading = rows.isEmpty() && refreshing,
        offline = offline,
        live = live,
        zone = zone,
    )
}

/** The order open in the detail sheet. [items] is null while loading, and stays null with
 * [failed] when the lines couldn't be fetched (the order itself still shows, from the cache). */
data class OpenOrder(val order: OrderRow, val items: List<OrderItemOut>? = null, val failed: Boolean = false)

private const val ZONE_WAIT_MILLIS = 300L

@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class OrdersViewModel @Inject constructor(
    private val repository: OrdersRepository,
    accounts: AccountRepository,
    private val clock: Clock,
    gate: SignOutGate,
) : ViewModel() {
    // "Today" and a day's midnight to midnight are the restaurant's (from /auth/me), wherever the
    // phone is; the phone's own zone until the account is known.
    private var zone: ZoneId = clock.zone
    private fun today() = LocalDate.now(clock.withZone(zone))

    private val day = MutableStateFlow(today())
    private val channel = MutableStateFlow<String?>(null)
    private val refreshing = MutableStateFlow(true)
    private val offline = MutableStateFlow(false)
    private val live = MutableStateFlow<LiveState?>(null)
    private val _open = MutableStateFlow<OpenOrder?>(null)

    val open: StateFlow<OpenOrder?> = _open

    // The rows travel with the day they were read for, so a day change never pairs the new
    // day's header with the old day's rows for a frame.
    private val rows = day.flatMapLatest { d -> repository.day(d).map { d to it } }

    val ui: StateFlow<OrdersUi> =
        combine(rows, channel, refreshing, offline, live) { (d, list), c, busy, off, liveState ->
            ordersUi(list, d, today(), c, busy, off, liveState, zone)
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), OrdersUi(day.value, day.value, loading = true))

    private var loading: Job? = null
    private var streaming: Job? = null
    private var streamingDay: LocalDate? = null
    private var streamingZone: ZoneId? = null
    private var visible = false
    private var refused = false // the server said 403: this person's role has no live feed
    private var lastToday = today()

    // The restaurant's zone arrives with the account. The first load waits briefly for it, so a
    // screen that opens on a phone in another zone asks the server once, for the right day,
    // instead of once for the phone's day and again when the zone is known.
    private val zoneKnown = CompletableDeferred<Unit>()

    // Sign-out waits for both: a load or an arriving order would refill the cache it just wiped.
    private val unhook = gate.beforeWipe { loading?.cancelAndJoin(); streaming?.cancelAndJoin() }

    override fun onCleared() = unhook()

    init {
        viewModelScope.launch {
            // Not on null: a wipe empties the account, and a reload then would refill the cache.
            accounts.account.filterNotNull().map { a -> runCatching { ZoneId.of(a.timezone) }.getOrNull() ?: clock.zone }.distinctUntilChanged().collect { z ->
                zoneKnown.complete(Unit)
                if (z == zone) return@collect
                val following = day.value == lastToday
                zone = z
                lastToday = today()
                if (following) day.value = lastToday
                // A running stream is on the old zone, so syncStream restarts it, and its pull
                // (which cancels this refresh) is the load.
                refresh()
                syncStream()
            }
        }
    }

    /** Sign-out or a restaurant switch: the open order and the channel belong to the old restaurant. */
    fun reset() {
        loading?.cancel()
        streaming?.cancel()
        streaming = null
        live.value = null
        refused = false // another restaurant may give this person another role
        _open.value = null
        channel.value = null
        day.value = today()
        lastToday = day.value
        syncStream() // still on show: follow the new restaurant
    }

    /** A newer load cancels the one in flight: tapping back three days must not let a slow
     * reply for an earlier day land last and replace the cache (and the offline flag). */
    fun refresh() {
        loading?.cancel()
        loading = viewModelScope.launch {
            refreshing.value = true
            withTimeoutOrNull(ZONE_WAIT_MILLIS) { zoneKnown.await() }
            val d = day.value
            val loaded = repository.load(d, zone)
            ensureActive() // a load cancelled after it failed must not report its failure
            offline.value = !loaded
            refreshing.value = false
        }
    }

    /** Any day up to today; the future has no orders. */
    fun selectDay(d: LocalDate) {
        val today = today()
        day.value = if (d.isAfter(today)) today else d
        syncStream()
        if (streaming == null) refresh() // today's stream pulls the day itself, see [resume]
    }

    /** The screen is on show: keep today's orders live. Called from the screen's lifecycle, so
     * the connection is open only while someone can see it. */
    fun resume() {
        visible = true
        rollOverIfNeeded()
        syncStream()
        // Today's stream pulls the whole day each time it opens, after it is subscribed, so that
        // pull is the load: asking as well would fetch the day twice. Another day, or a role with
        // no stream, has nothing else to do it.
        if (streaming == null) refresh()
    }

    /** The screen left the foreground (another tab, or the app went to the background). */
    fun pause() {
        visible = false
        syncStream()
    }

    /** A phone left on this screen past midnight still says "Today" over yesterday's orders:
     * if the day shown was today when last looked at, follow the calendar. */
    private fun rollOverIfNeeded() {
        val today = today()
        if (today == lastToday) return
        val following = day.value == lastToday
        lastToday = today
        if (following) {
            day.value = today
            refresh()
        }
    }

    /** Streams while the screen is visible and showing today; otherwise there is nothing to
     * follow. Does nothing when that stream is already running (selecting today again must not
     * drop the connection and its resume point), and never retries a 403. */
    private fun syncStream() {
        val d = day.value
        val wanted = visible && !refused && d == today()
        if (wanted && streaming?.isActive == true && streamingDay == d && streamingZone == zone) return
        streaming?.cancel()
        streaming = null
        streamingDay = null
        live.value = null
        if (!wanted) return
        streamingDay = d
        streamingZone = zone
        // The stream's first pull is this day's load: until it lands the screen is loading.
        loading?.cancel()
        refreshing.value = true
        streaming = viewModelScope.launch {
            // The restaurant's zone first, so the stream's own pull asks for the right day.
            withTimeoutOrNull(ZONE_WAIT_MILLIS) { zoneKnown.await() }
            // Past midnight the stream's day is yesterday: move on to the new one.
            launch {
                delay(Duration.between(clock.instant(), d.plusDays(1).atStartOfDay(zone).toInstant()).toMillis())
                rollOverIfNeeded()
                refresh()
                syncStream()
            }
            repository.live(d, zone, onPull = { ok ->
                offline.value = !ok
                refreshing.value = false
            }).collect {
                live.value = it
                if (it == LiveState.Off) {
                    refused = true
                    refresh() // no stream for this role: the pull is the only way
                }
            }
        }
    }

    fun selectChannel(c: String?) {
        channel.value = c
    }

    /** The lines kept from an earlier look show at once, then the server's replace them. Only
     * the open order is updated: a slow reply must not land in another. */
    fun openOrder(row: OrderRow) {
        _open.value = OpenOrder(row)
        viewModelScope.launch {
            repository.cachedLines(row.id)?.let { kept -> _open.update { if (it?.order?.id == row.id) it.copy(items = kept) else it } }
            val fresh = repository.detail(row.id)?.items
            _open.update { if (it?.order?.id == row.id) it.copy(items = fresh ?: it.items, failed = fresh == null && it.items == null) else it }
        }
    }

    fun closeOrder() {
        _open.value = null
    }
}
