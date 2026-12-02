package dev.dineos.app.ui

import androidx.annotation.StringRes
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.dineos.api.model.DishCost
import dev.dineos.api.model.MenuItemOut
import dev.dineos.api.model.RestaurantOut
import dev.dineos.api.model.WasteOut
import dev.dineos.app.R
import dev.dineos.app.data.Account
import dev.dineos.app.data.AccountRepository
import dev.dineos.app.data.AppPrefs
import dev.dineos.app.data.MoreRepository
import dev.dineos.app.data.Queues
import dev.dineos.app.data.RefusedOp
import dev.dineos.app.data.RestaurantRepository
import dev.dineos.app.data.RestaurantSaved
import dev.dineos.app.data.RestaurantSwitcher
import dev.dineos.app.data.Role
import dev.dineos.app.data.ScheduleRepository
import dev.dineos.app.data.SignOutGate
import dev.dineos.app.data.SwitchResult
import dev.dineos.app.data.SyncMonitor
import dev.dineos.app.data.ThemeMode
import dev.dineos.app.data.WeekShift
import dev.dineos.app.data.manages
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.time.Clock
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.TemporalAdjusters
import javax.inject.Inject

// ---- What each More entry is, and who gets it ----

/** The rows of the More screen. A table, so who sees what is one place and a test reads it. */
enum class MoreEntry(val managersOnly: Boolean, val section: MoreSection) {
    Schedule(true, MoreSection.People), Customers(true, MoreSection.People),
    Recipes(true, MoreSection.Kitchen), PurchaseOrders(true, MoreSection.Kitchen), Suppliers(false, MoreSection.Kitchen), Waste(false, MoreSection.Kitchen), PriceAlerts(true, MoreSection.Kitchen),
    Alerts(false, MoreSection.App), Sync(false, MoreSection.App), Settings(false, MoreSection.App),
}

/** The headings the More list is split under, in the order they show. */
enum class MoreSection { People, Kitchen, App }

fun moreEntries(role: Role?): List<MoreEntry> = MoreEntry.entries.filter { !it.managersOnly || role.manages }

/** The bottom-bar tabs a role gets: staff have no Orders (the server refuses them). */
enum class TabKind(val managersOnly: Boolean) {
    Today(false), Scan(false), Count(false), Orders(true), More(false),
}

fun tabsFor(role: Role?): List<TabKind> = TabKind.entries.filter { !it.managersOnly || role.manages }

// ---- A screen's one fetch ----

sealed interface Load<out T> {
    data object Loading : Load<Nothing>
    data object Failed : Load<Nothing>
    data class Ready<T>(val value: T) : Load<T>
}

/** One fetch with a state the screen can draw. A reload keeps showing what it had: the list
 * stays on screen while it refreshes, and a failed reload doesn't blank it. */
class Loader<T : Any>(private val scope: CoroutineScope, private val fetch: suspend () -> T?) {
    private val _state = MutableStateFlow<Load<T>>(Load.Loading)
    val state: StateFlow<Load<T>> = _state
    private var job: Job? = null

    fun load() {
        job?.cancel()
        job = scope.launch {
            val value = fetch()
            _state.update { old -> if (value != null) Load.Ready(value) else if (old is Load.Ready) old else Load.Failed }
        }
    }

    suspend fun stop() = job?.cancelAndJoin()

    fun reset() {
        job?.cancel()
        _state.value = Load.Loading
    }
}

// ---- Schedule week ----

/** The Monday on or before [day]. */
fun mondayOf(day: LocalDate): LocalDate = day.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))

/** One day of the week and the shifts that start on it, in the restaurant's zone. */
data class DayShifts(val day: LocalDate, val shifts: List<WeekShift>)

/** Seven days from [monday], each with the shifts that start on it (a shift past midnight stays
 * on the day it began, as on the dashboard grid). Days with no shifts are kept: "nobody on
 * Tuesday" is information. */
fun weekDays(monday: LocalDate, shifts: List<WeekShift>, zone: ZoneId): List<DayShifts> {
    val byDay = shifts.groupBy { it.start.atZone(zone).toLocalDate() }
    return (0L..6L).map { monday.plusDays(it).let { d -> DayShifts(d, byDay[d].orEmpty()) } }
}

data class WeekUi(val monday: LocalDate, val zone: ZoneId, val today: LocalDate, val shifts: Load<List<WeekShift>> = Load.Loading, val onlyMine: Boolean = false)

@HiltViewModel
class ReferenceViewModel @Inject constructor(
    private val repository: MoreRepository,
    private val schedule: ScheduleRepository,
    private val accounts: AccountRepository,
    private val clock: Clock,
    gate: SignOutGate,
) : ViewModel() {
    val menu = Loader<List<MenuItemOut>>(viewModelScope) { repository.menuItems() }
    val waste = Loader<List<WasteOut>>(viewModelScope) { repository.waste() }

    private val _dish = MutableStateFlow<Pair<String, Load<DishCost>>?>(null)
    val dish: StateFlow<Pair<String, Load<DishCost>>?> = _dish
    private var dishJob: Job? = null

    private val monday = MutableStateFlow<LocalDate?>(null)
    private val week = MutableStateFlow<Load<List<WeekShift>>>(Load.Loading)
    private val onlyMine = MutableStateFlow(false)
    private var weekJob: Job? = null
    private var zone: ZoneId = clock.zone

    private val unhook = gate.beforeWipe {
        menu.stop(); waste.stop(); dishJob?.cancelAndJoin(); weekJob?.cancelAndJoin()
    }

    override fun onCleared() = unhook()

    fun openDish(id: String) {
        if (_dish.value?.first == id && _dish.value?.second is Load.Ready) return
        _dish.value = id to Load.Loading
        dishJob?.cancel()
        dishJob = viewModelScope.launch {
            val cost = repository.dishCost(id)
            _dish.update { if (it?.first == id) id to (cost?.let { c -> Load.Ready(c) } ?: Load.Failed) else it }
        }
    }

    fun closeDish() {
        dishJob?.cancel()
        _dish.value = null
    }

    val weekUi: StateFlow<WeekUi?> = combine(monday, week, onlyMine) { m, w, mine ->
        m?.let { WeekUi(it, zone, LocalDate.now(clock.withZone(zone)), w, mine) }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    /** Opens the schedule on this week, in the restaurant's zone (the phone's if it isn't known). */
    fun openSchedule() {
        viewModelScope.launch {
            val id = accounts.account.first()?.timezone
            zone = id?.let { runCatching { ZoneId.of(it) }.getOrNull() } ?: clock.zone
            if (monday.value == null) monday.value = mondayOf(LocalDate.now(clock.withZone(zone)))
            loadWeek()
        }
    }

    fun setOnlyMine(on: Boolean) {
        onlyMine.value = on
    }

    fun shiftWeek(weeks: Long) {
        monday.update { it?.plusWeeks(weeks) }
        loadWeek()
    }

    fun loadWeek() {
        val m = monday.value ?: return
        weekJob?.cancel()
        // Another week: show the loading state, not the previous week under the new heading.
        week.value = Load.Loading
        weekJob = viewModelScope.launch {
            week.value = schedule.week(m, zone)?.let { Load.Ready(it) } ?: Load.Failed
        }
    }

    /** A restaurant switch or sign-out: nothing of the old restaurant stays in memory. */
    fun reset() {
        menu.reset(); waste.reset()
        dishJob?.cancel(); _dish.value = null
        weekJob?.cancel(); monday.value = null; week.value = Load.Loading; onlyMine.value = false
    }
}

// ---- More: account, switcher, sync status, settings ----

enum class SwitchNote { Offline, Refused }

data class MoreUi(
    val account: Account? = null,
    val queues: Queues = Queues(),
    val refused: List<RefusedOp> = emptyList(),
    val offline: Boolean = false,
    val lastSync: Instant? = null,
    val theme: ThemeMode = ThemeMode.System,
    val syncing: Boolean = false,
    val switching: Boolean = false,
    // A switch the phone refused to do: the count of unsent changes when that was why.
    val unsent: Int? = null,
    val note: SwitchNote? = null,
) {
    val role get() = account?.roleKind
    val sync get() = syncState(queues.total, offline)
}

@HiltViewModel
class MoreViewModel @Inject constructor(
    private val accounts: AccountRepository,
    private val prefs: AppPrefs,
    private val monitor: SyncMonitor,
    private val switcher: RestaurantSwitcher,
) : ViewModel() {
    private data class Local(val syncing: Boolean = false, val switching: Boolean = false, val unsent: Int? = null, val note: SwitchNote? = null)

    private val local = MutableStateFlow(Local())

    private val base = combine(accounts.account, monitor.queues, monitor.offline, monitor.lastSync, prefs.theme) { account, q, off, last, theme ->
        MoreUi(account = account, queues = q, offline = off, lastSync = last, theme = theme)
    }.combine(monitor.refused) { ui, refused -> ui.copy(refused = refused) }

    // Eagerly: the shell reads the role to decide its tabs from the first frame.
    val ui: StateFlow<MoreUi> = combine(base, local) { b, l ->
        b.copy(syncing = l.syncing, switching = l.switching, unsent = l.unsent, note = l.note)
    }.stateIn(viewModelScope, SharingStarted.Eagerly, MoreUi())

    fun refreshAccount() {
        viewModelScope.launch { accounts.refresh() }
    }

    /** With no account (a fetch failed on a weak signal) the role is unknown and the UI shows the
     * staff version; keeps asking until it is known. Cancelled by its caller once it is. */
    suspend fun fetchAccountUntilKnown() {
        while (!accounts.refresh()) delay(10_000)
    }

    fun setTheme(mode: ThemeMode) {
        viewModelScope.launch { prefs.setTheme(mode) }
    }

    fun syncNow() {
        if (local.value.syncing) return
        local.update { it.copy(syncing = true) }
        viewModelScope.launch {
            try {
                monitor.syncNow()
            } finally {
                local.update { it.copy(syncing = false) }
            }
        }
    }

    fun switchTo(tenantId: String) {
        if (local.value.switching) return
        local.value = Local(switching = true)
        viewModelScope.launch {
            local.value = when (val result = switcher.switchTo(tenantId)) {
                SwitchResult.Done, SwitchResult.SignedOut -> Local() // signed out: the sign-in screen says it
                is SwitchResult.Unsent -> Local(unsent = result.count)
                SwitchResult.Offline -> Local(note = SwitchNote.Offline)
                SwitchResult.Refused -> Local(note = SwitchNote.Refused)
            }
        }
    }

    /** The person has read why the server refused it: forget it. */
    fun discardRefused(id: String) {
        viewModelScope.launch { monitor.discardRefused(id) }
    }

    fun noteShown() {
        local.update { it.copy(unsent = null, note = null) }
    }
}

// ---- Settings: the restaurant's name, time zone and currency ----

/** What is wrong with the form, if anything, before it is sent. The server checks the same
 * things; this only saves a round trip and says it in the form's words. */
@StringRes
fun restaurantProblem(name: String, timezone: String, currency: String): Int? = when {
    name.isBlank() || name.trim().length > 100 -> R.string.restaurant_bad_name
    runCatching { ZoneId.of(timezone.trim()) }.isFailure || !timezone.trim().contains('/') && timezone.trim() != "UTC" -> R.string.restaurant_bad_timezone
    !Regex("[A-Za-z]{3}").matches(currency.trim()) -> R.string.restaurant_bad_currency
    else -> null
}

@HiltViewModel
class RestaurantSettingsViewModel @Inject constructor(private val repository: RestaurantRepository) : ViewModel() {
    var loaded by mutableStateOf<Load<RestaurantOut>>(Load.Loading)
        private set
    var name by mutableStateOf("")
    var timezone by mutableStateOf("")
    var currency by mutableStateOf("")
    var busy by mutableStateOf(false)
        private set

    /** What the last save came to, a words-for-it resource, or null. */
    @get:StringRes
    var note by mutableStateOf<Int?>(null)
        private set
    var saved by mutableStateOf(false)
        private set

    val problem get() = restaurantProblem(name, timezone, currency)
    private val server get() = (loaded as? Load.Ready)?.value

    /** Nothing to save until a field differs from what the server has. */
    val changed get() = server?.let { name.trim() != it.name || timezone.trim() != it.timezone || currency.trim().uppercase() != it.currency } == true
    val canSave get() = !busy && changed && problem == null

    fun load() {
        loaded = Load.Loading
        viewModelScope.launch {
            val restaurant = repository.load()
            loaded = restaurant?.let { Load.Ready(it) } ?: Load.Failed
            restaurant?.let(::fill)
        }
    }

    private fun fill(r: RestaurantOut) {
        name = r.name
        timezone = r.timezone
        currency = r.currency
    }

    fun edited() {
        saved = false
        note = null
    }

    fun save() {
        val current = server ?: return
        if (!canSave) return
        busy = true
        note = null
        saved = false
        viewModelScope.launch {
            when (val result = repository.save(current, name, timezone, currency)) {
                is RestaurantSaved.Done -> { loaded = Load.Ready(result.restaurant); fill(result.restaurant); saved = true }
                RestaurantSaved.Changed -> { note = R.string.restaurant_changed; load() }
                RestaurantSaved.Offline -> note = R.string.restaurant_offline
                is RestaurantSaved.Rejected -> note = R.string.restaurant_rejected
            }
            busy = false
        }
    }
}
