package dev.dineos.app.ui

import androidx.annotation.StringRes
import androidx.compose.runtime.setValue
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.dineos.api.AuthApi
import dev.dineos.api.model.LoginIn
import dev.dineos.api.model.RefreshIn
import dev.dineos.api.model.ResetRequestIn
import dev.dineos.app.R
import dev.dineos.app.data.AccountRepository
import dev.dineos.app.data.LocalData
import dev.dineos.app.data.manages
import dev.dineos.app.data.ChecklistRepository
import dev.dineos.app.data.ItemRow
import dev.dineos.app.data.PushRegistrar
import dev.dineos.app.data.ResetApi
import dev.dineos.app.data.ReceiptsRepository
import dev.dineos.app.data.ScheduleRepository
import dev.dineos.app.data.Session
import dev.dineos.app.data.ShiftRow
import dev.dineos.app.data.SignOutGate
import dev.dineos.app.data.StockItem
import dev.dineos.app.data.StockRepository
import dev.dineos.app.data.StockStatus
import dev.dineos.app.data.Tokens
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.IOException
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime
import javax.inject.Inject

@HiltViewModel
class LoginViewModel @Inject constructor(private val auth: AuthApi, private val reset: ResetApi, private val session: Session) : ViewModel() {
    var email by mutableStateOf("")
    var password by mutableStateOf("")
    var busy by mutableStateOf(false)
        private set

    @get:StringRes
    var error by mutableStateOf<Int?>(null)
        private set

    /** The button and the keyboard's Done action share this, so Done on an empty form sends nothing. */
    val canSignIn get() = !busy && email.isNotBlank() && password.isNotEmpty()

    fun signIn() {
        if (!canSignIn) return
        busy = true
        error = null
        viewModelScope.launch {
            try {
                val reply = auth.login(LoginIn(email = email.trim(), password = password))
                val pair = reply.body()
                when {
                    // This ViewModel outlives the session: without the reset, the form after
                    // sign-out still holds the password, one tap from signing the owner back in.
                    pair != null -> {
                        password = ""
                        session.set(Tokens(pair.accessToken, pair.refreshToken))
                    }
                    reply.code() == 401 || reply.code() == 422 -> error = R.string.login_wrong
                    reply.code() == 429 -> error = R.string.login_slow_down
                    else -> error = R.string.login_failed
                }
            } catch (_: IOException) {
                error = R.string.login_offline
            }
            busy = false
        }
    }

    // ---- Forgot password ----
    // The server mails a reset link to the dashboard's page; the phone only asks. It answers 202
    // whether or not the address has an account, so "sent" never says which.

    var resetOpen by mutableStateOf(false)
        private set
    var resetEmail by mutableStateOf("")
    var resetBusy by mutableStateOf(false)
        private set

    /** What the last ask came to: the confirmation or why it failed. Null before the first ask. */
    @get:StringRes
    var resetNote by mutableStateOf<Int?>(null)
        private set
    var resetSent by mutableStateOf(false)
        private set

    fun openReset() {
        resetEmail = email.trim()
        resetNote = null
        resetSent = false
        resetOpen = true
    }

    fun closeReset() {
        resetOpen = false
    }

    val canRequestReset get() = !resetBusy && resetEmail.isNotBlank()

    fun requestReset() {
        if (!canRequestReset) return
        resetBusy = true
        resetNote = null
        viewModelScope.launch {
            try {
                val reply = reset.request(ResetRequestIn(email = resetEmail.trim()))
                when {
                    reply.isSuccessful -> { resetSent = true; resetNote = R.string.reset_sent }
                    reply.code() == 422 -> resetNote = R.string.reset_bad_email
                    reply.code() == 429 -> resetNote = R.string.login_slow_down
                    else -> resetNote = R.string.reset_failed
                }
            } catch (_: IOException) {
                resetNote = R.string.login_offline
            }
            resetBusy = false
        }
    }
}

/** One checklist run with its lines, as the screen shows it. */
data class RunUi(val id: String, val name: String, val dueAt: Instant, val overdue: Boolean, val items: List<ItemRow>) {
    val done get() = items.count { it.checked }
    val complete get() = done == items.size
}

/** What the sync chip says. Offline wins over pending: it explains why things are pending. */
sealed interface SyncState {
    data object Synced : SyncState
    data class Pending(val count: Int) : SyncState
    data class Offline(val count: Int) : SyncState
}

/** One shift as the screen shows it, in the restaurant's zone. An empty [name] is a shift whose
 * person is no longer on the staff list. */
data class ShiftUi(val id: String, val name: String, val start: ZonedDateTime, val end: ZonedDateTime, val note: String?, val role: String? = null)

data class TodayUi(
    val runs: List<RunUi> = emptyList(),
    val lowStock: List<StockItem> = emptyList(),
    val shifts: List<ShiftUi> = emptyList(),
    // True once a shift fetch has succeeded: only then is an empty list "no shifts today".
    val shiftsKnown: Boolean = false,
    // Staff see only their own shifts (the schedule is managers'), under a different title.
    val mineOnly: Boolean = false,
    val sync: SyncState = SyncState.Synced,
    val refreshing: Boolean = true,
)

/** What to reorder, worst first: out before low, then by name. Same rule as the Count tab's
 * "Low & out" filter, so the card and the list it opens always agree. */
fun lowStock(items: List<StockItem>): List<StockItem> =
    items.filter(StockFilter.Reorder::keeps).sortedWith(compareBy({ it.status != StockStatus.Out }, { it.name.lowercase() }))

/** The cached shifts that fall on the restaurant's today at [now]. A cache left over from
 * yesterday (offline since) shows nothing rather than the wrong day. */
fun todaysShifts(rows: List<ShiftRow>, now: Instant): List<ShiftUi> =
    rows.mapNotNull { row ->
        val zone = runCatching { ZoneId.of(row.zone) }.getOrNull() ?: return@mapNotNull null
        if (row.day != now.atZone(zone).toLocalDate().toString()) return@mapNotNull null
        ShiftUi(row.id, row.staffName, Instant.ofEpochMilli(row.startsAt).atZone(zone), Instant.ofEpochMilli(row.endsAt).atZone(zone), row.note, row.role)
    }.sortedWith(compareBy({ it.start.toInstant() }, { it.name.lowercase() }))

/** Rows arrive sorted by due time, run, position; consecutive rows of one run form the run.
 * [now] decides which runs are overdue, so the screen never reads the clock itself. */
fun groupRuns(rows: List<ItemRow>, now: Instant): List<RunUi> =
    rows.groupBy { it.runId }.map { (id, items) ->
        val dueAt = Instant.parse(items.first().dueAt)
        RunUi(id, items.first().runName, dueAt, now.isAfter(dueAt), items)
    }

fun syncState(pending: Int, offline: Boolean): SyncState = when {
    offline -> SyncState.Offline(pending)
    pending > 0 -> SyncState.Pending(pending)
    else -> SyncState.Synced
}

@HiltViewModel
class TodayViewModel @Inject constructor(
    private val repository: ChecklistRepository,
    private val auth: AuthApi,
    private val session: Session,
    private val local: LocalData,
    private val accounts: AccountRepository,
    private val receipts: ReceiptsRepository,
    private val stock: StockRepository,
    private val schedule: ScheduleRepository,
    private val push: PushRegistrar,
    private val gate: SignOutGate,
) : ViewModel() {
    private val refreshing = MutableStateFlow(true)
    // null until a shift fetch has worked; then whether it was the staff's own shifts only.
    private val shiftsLoaded = MutableStateFlow<Boolean?>(null)
    private var refreshJob: Job? = null
    private val dropped = Channel<Unit>(Channel.BUFFERED)

    /** One event each time a check-off was saved without the photo that came with it. */
    val photoDropped: Flow<Unit> = dropped.receiveAsFlow()

    /** A tick a minute while the screen is watching, so a run crosses its due time on its own
     * instead of on the next refresh. Nothing on this screen is finer-grained than a minute. */
    private val minute: Flow<Instant> = flow {
        while (true) {
            emit(Instant.now())
            delay(60_000)
        }
    }

    // Every queue counts as unsent work: invoice photos, counts and waste too. The sync chip and
    // the sign-out warning cover them all, so signing out can't silently drop any of it.
    private val unsent = combine(repository.pendingCount, receipts.pending.map { it.size }, stock.pendingCount) { a, b, c -> a + b + c }

    private val checklist =
        combine(repository.items, unsent, repository.offline, refreshing, minute) { rows, pending, offline, busy, now ->
            TodayUi(groupRuns(rows, now), sync = syncState(pending, offline), refreshing = busy)
        }

    val ui: StateFlow<TodayUi> =
        combine(checklist, stock.items, schedule.shifts, minute, shiftsLoaded) { base, items, shifts, now, mine ->
            base.copy(lowStock = lowStock(items), shifts = todaysShifts(shifts, now), shiftsKnown = mine != null, mineOnly = mine == true)
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), TodayUi())

    /** The three things this screen reads, fetched side by side: a slow shift list must not hold
     * up the checklist, and a checklist sync that fails must not hide the stock card. */
    fun refresh() {
        refreshJob?.cancel()
        refreshJob = viewModelScope.launch {
            refreshing.value = true
            try {
                coroutineScope {
                    launch { repository.sync() }
                    launch { stock.sync() }
                    // Staff get 403 on the schedule: they ask for their own shifts instead. The role is
                    // fetched first when this is the first run; unknown still asks for nothing.
                    launch {
                        val role = accounts.role() ?: run { accounts.refresh(); accounts.role() }
                        if (role != null) {
                            val mine = !role.manages
                            if (schedule.load(mineOnly = mine)) shiftsLoaded.value = mine
                        }
                    }
                }
            } finally {
                refreshing.value = false
            }
        }
    }

    /** Never waits for the network: the tap lands in the local database and the UI follows. */
    fun toggle(row: ItemRow) = setChecked(row, !row.checked)

    fun setChecked(row: ItemRow, checked: Boolean) {
        viewModelScope.launch { repository.check(row, checked) }
    }

    /** Photo proof from the camera screen: checks the item off with the photo attached. */
    fun prove(runId: String, itemId: String, file: File) {
        val row = ui.value.runs.firstNotNullOfOrNull { run -> run.items.firstOrNull { it.runId == runId && it.itemId == itemId } }
        viewModelScope.launch {
            try {
                // No photo kept: the item is still checked off, as the owner meant.
                if (row != null && withPhotoOrWithout(file) { p -> if (p != null) repository.prove(row) { p.inputStream() } else repository.check(row, true) }) dropped.trySend(Unit)
            } finally {
                file.delete() // the repository kept its own copy, if it could
            }
        }
    }

    /** One last try to send everything unsent, then forget this phone's copy of the data. */
    fun signOut() {
        viewModelScope.launch {
            // A refresh still in flight would write this restaurant's shifts back after the wipe.
            refreshJob?.cancelAndJoin()
            // The other tabs' refreshes too: Count and Orders would refill the wiped cache.
            gate.stopRefreshes()
            repository.sync()
            stock.sync()
            receipts.upload()
            // While the access token still works: after session.set(null) the server can't tell
            // whose phone to forget, and this phone would keep getting the owner's alerts.
            withTimeoutOrNull(5_000) { push.unregister() }
            val refresh = session.tokens.value?.refresh
            // Every cached table, not only the checklist: the next person to sign in on this
            // phone must not see this restaurant's orders.
            local.wipe()
            session.set(null)
            // Best effort: revoking server-side needs a network; signing out here must not.
            if (refresh != null) runCatching { auth.logout(RefreshIn(refresh)) }
        }
    }
}
