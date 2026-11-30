package dev.dineos.app.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.dineos.api.model.OrderItemOut
import dev.dineos.app.data.LiveState
import dev.dineos.app.data.OrderRow
import dev.dineos.app.data.OrdersRepository
import dev.dineos.app.data.SignOutGate
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.time.Clock
import java.time.Duration
import java.time.LocalDate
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
    val offline: Boolean = false,
    val live: LiveState? = null, // null: not streaming (another day, or the screen is out of sight)
) {
    val isToday get() = day == today
}

/** The feed as the screen shows it. A cancelled order stays in the list, marked, but earned
 * nothing, so it is left out of the count and the total (the web Orders page does the same). */
fun ordersUi(rows: List<OrderRow>, day: LocalDate, today: LocalDate, channel: String?, refreshing: Boolean, offline: Boolean, live: LiveState? = null): OrdersUi {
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
        offline = offline,
        live = live,
    )
}

/** The order open in the detail sheet. [items] is null while loading, and stays null with
 * [failed] when the lines couldn't be fetched (the order itself still shows, from the cache). */
data class OpenOrder(val order: OrderRow, val items: List<OrderItemOut>? = null, val failed: Boolean = false)

@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class OrdersViewModel @Inject constructor(private val repository: OrdersRepository, private val clock: Clock, gate: SignOutGate) : ViewModel() {
    private val day = MutableStateFlow(LocalDate.now(clock))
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
            ordersUi(list, d, LocalDate.now(clock), c, busy, off, liveState)
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), OrdersUi(day.value, day.value))

    private var loading: Job? = null
    private var streaming: Job? = null
    private var streamingDay: LocalDate? = null
    private var visible = false
    private var refused = false // the server said 403: this person's role has no live feed
    private var lastToday = LocalDate.now(clock)

    // Sign-out waits for both: a load or an arriving order would refill the cache it just wiped.
    private val unhook = gate.beforeWipe { loading?.cancelAndJoin(); streaming?.cancelAndJoin() }

    override fun onCleared() = unhook()

    /** Sign-out or a restaurant switch: the open order and the channel belong to the old restaurant. */
    fun reset() {
        loading?.cancel()
        streaming?.cancel()
        streaming = null
        live.value = null
        refused = false // another restaurant may give this person another role
        _open.value = null
        channel.value = null
        day.value = LocalDate.now(clock)
        lastToday = day.value
        syncStream() // still on show: follow the new restaurant
    }

    /** A newer load cancels the one in flight: tapping back three days must not let a slow
     * reply for an earlier day land last and replace the cache (and the offline flag). */
    fun refresh() {
        val d = day.value
        loading?.cancel()
        loading = viewModelScope.launch {
            refreshing.value = true
            val loaded = repository.load(d, clock.zone)
            ensureActive() // a load cancelled after it failed must not report its failure
            offline.value = !loaded
            refreshing.value = false
        }
    }

    /** Any day up to today; the future has no orders. */
    fun selectDay(d: LocalDate) {
        val today = LocalDate.now(clock)
        day.value = if (d.isAfter(today)) today else d
        refresh()
        syncStream()
    }

    /** The screen is on show: keep today's orders live. Called from the screen's lifecycle, so
     * the connection is open only while someone can see it. */
    fun resume() {
        visible = true
        rollOverIfNeeded()
        syncStream()
    }

    /** The screen left the foreground (another tab, or the app went to the background). */
    fun pause() {
        visible = false
        syncStream()
    }

    /** A phone left on this screen past midnight still says "Today" over yesterday's orders:
     * if the day shown was today when last looked at, follow the calendar. */
    private fun rollOverIfNeeded() {
        val today = LocalDate.now(clock)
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
        val wanted = visible && !refused && d == LocalDate.now(clock)
        if (wanted && streaming?.isActive == true && streamingDay == d) return
        streaming?.cancel()
        streaming = null
        streamingDay = null
        live.value = null
        if (!wanted) return
        streamingDay = d
        streaming = viewModelScope.launch {
            // Past midnight the stream's day is yesterday: move on to the new one.
            launch {
                delay(Duration.between(clock.instant(), d.plusDays(1).atStartOfDay(clock.zone).toInstant()).toMillis())
                rollOverIfNeeded()
                refresh()
                syncStream()
            }
            repository.live(d, clock.zone).collect {
                live.value = it
                if (it == LiveState.Off) refused = true
            }
        }
    }

    fun selectChannel(c: String?) {
        channel.value = c
    }

    fun openOrder(row: OrderRow) {
        _open.value = OpenOrder(row)
        viewModelScope.launch {
            val detail = repository.detail(row.id)
            // Only if this order is still the open one: a slow reply must not land in another.
            _open.update { if (it?.order?.id == row.id) it.copy(items = detail?.items, failed = detail == null) else it }
        }
    }

    fun closeOrder() {
        _open.value = null
    }
}
