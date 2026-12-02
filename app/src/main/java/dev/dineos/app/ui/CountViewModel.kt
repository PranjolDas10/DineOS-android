package dev.dineos.app.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.dineos.app.data.EditRepository
import dev.dineos.app.data.Session
import dev.dineos.app.data.SignOutGate
import dev.dineos.app.data.StockItem
import dev.dineos.app.data.StockRepository
import dev.dineos.app.data.StockStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File
import java.math.BigDecimal
import java.math.RoundingMode
import javax.inject.Inject

/** The unit the owner counts in. The API keeps grams and millilitres; a shelf is counted in
 * kilos and litres, so those are what the screen shows and the steppers move. */
enum class CountUnit(val label: String, private val perBase: BigDecimal, val step: BigDecimal) {
    Kg("kg", BigDecimal(1000), BigDecimal("0.5")),
    L("L", BigDecimal(1000), BigDecimal("0.5")),
    Each("each", BigDecimal.ONE, BigDecimal.ONE);

    /** Half a kilo is right for a tub of butter and hopeless for a 25 kg sack: from 10 up the
     * stepper moves by one. */
    fun stepAt(now: BigDecimal): BigDecimal = if (this != Each && now >= BigDecimal.TEN) BigDecimal.ONE else step

    fun fromBase(base: BigDecimal): BigDecimal = base.divide(perBase, 3, RoundingMode.HALF_UP)
    fun toBase(shown: BigDecimal): BigDecimal = shown.multiply(perBase).stripTrailingZeros()

    companion object {
        fun of(baseUnit: String) = when (baseUnit) {
            "g" -> Kg
            "ml" -> L
            else -> Each
        }
    }
}

/** "3.5", "12", "0.25": at most three decimals, no trailing zeros. */
fun plain(n: BigDecimal): String = n.setScale(3, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString().let { if (it == "-0") "0" else it }

/** "3.5 kg" from a base-unit amount. */
fun shown(base: BigDecimal, baseUnit: String): String = CountUnit.of(baseUnit).let { "${plain(it.fromBase(base))} ${it.label}" }

/** What the owner typed, read leniently (a comma for the decimal point, spaces), or null. */
fun parseAmount(text: String): BigDecimal? =
    text.trim().replace(',', '.').takeIf { it.isNotEmpty() }?.toBigDecimalOrNull()?.takeIf { it.signum() >= 0 }

/** A stepper press: one [CountUnit.step] up or down from what's typed, never below zero. */
fun step(text: String, unit: CountUnit, up: Boolean): String {
    val now = parseAmount(text) ?: BigDecimal.ZERO
    val by = unit.stepAt(now)
    return plain((if (up) now + by else now - by).max(BigDecimal.ZERO))
}

enum class StockFilter { All, Reorder, Uncounted }

fun StockFilter.keeps(item: StockItem) = when (this) {
    StockFilter.All -> true
    // A negative estimate stays here: it probably is out, and hiding it would drop it from every
    // reorder alert. It is also in "Needs a count", and its row says so.
    StockFilter.Reorder -> item.status == StockStatus.Low || item.status == StockStatus.Out
    StockFilter.Uncounted -> item.status == StockStatus.Untracked || item.needsCount
}

/** Waste being logged. Kept here, not in the sheet, so it survives the trip to the camera. */
data class WasteDraft(
    val ingredientId: String? = null,
    val quantity: String = "",
    val reason: String? = null, // spoiled, dropped, overcooked, expired, other
    val note: String = "",
    val photo: File? = null,
) {
    /** The API's rules, checked before the entry is queued: a bad entry found only at sync
     * time would be dropped with no one there to fix it. */
    val ready get() = ingredientId != null && (parseAmount(quantity)?.signum() ?: 0) > 0 && reason != null &&
        (reason != "other" || note.isNotBlank())
}

sealed interface CountSheet {
    data class Count(val ingredientId: String) : CountSheet
    data class Waste(val draft: WasteDraft) : CountSheet
}

data class CountUi(
    val items: List<StockItem> = emptyList(),
    val filter: StockFilter = StockFilter.All,
    val sync: SyncState = SyncState.Synced,
    val refreshing: Boolean = true,
    val sheet: CountSheet? = null,
) {
    val shown get() = items.filter(filter::keeps)
    fun item(id: String?) = items.firstOrNull { it.ingredientId == id }
}

@HiltViewModel
class CountViewModel @Inject constructor(
    private val repository: StockRepository,
    // Pulled with the levels: a par edit then opens offline, and a queued one goes first.
    private val edits: EditRepository,
    session: Session,
    gate: SignOutGate,
) : ViewModel() {
    private data class Local(val filter: StockFilter = StockFilter.All, val refreshing: Boolean = true, val sheet: CountSheet? = null)

    private val local = MutableStateFlow(Local())
    private val dropped = Channel<Unit>(Channel.BUFFERED)

    /** One event each time an entry was saved without the photo that came with it. */
    val photoDropped: Flow<Unit> = dropped.receiveAsFlow()

    val ui: StateFlow<CountUi> =
        combine(repository.items, combine(repository.pendingCount, edits.pendingCount, Int::plus), repository.offline, local) { items, pending, offline, l ->
            CountUi(items, l.filter, syncState(pending, offline), l.refreshing, l.sheet)
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), CountUi())

    init {
        // This ViewModel outlives the session: without the reset, a waste entry half typed by one
        // person is still on the sheet when the next person signs in on this phone.
        viewModelScope.launch { session.tokens.collect { if (it == null) reset() } }
    }

    /** Sign-out or a restaurant switch: nothing half-typed for the old one stays. */
    fun reset() {
        (local.value.sheet as? CountSheet.Waste)?.draft?.photo?.delete()
        local.value = Local()
    }

    private var refreshJob: Job? = null

    // Sign-out waits for this: a refresh still in flight would refill the cache it just wiped.
    private val unhook = gate.beforeWipe { refreshJob?.cancelAndJoin() }

    override fun onCleared() = unhook()

    fun refresh() {
        refreshJob = viewModelScope.launch {
            local.update { it.copy(refreshing = true) }
            try {
                edits.sync()
                repository.sync()
            } finally {
                local.update { it.copy(refreshing = false) }
            }
        }
    }

    fun filter(f: StockFilter) = local.update { it.copy(filter = f) }

    fun openCount(ingredientId: String) = setSheet(CountSheet.Count(ingredientId))

    fun openWaste(ingredientId: String? = null) = setSheet(CountSheet.Waste(WasteDraft(ingredientId)))

    fun editWaste(change: (WasteDraft) -> WasteDraft) = local.update { l ->
        if (l.sheet is CountSheet.Waste) l.copy(sheet = CountSheet.Waste(change(l.sheet.draft))) else l
    }

    /** A photo from the camera screen. The one it replaces was only in the cache: drop it. */
    fun wastePhoto(file: File) {
        if (local.value.sheet !is CountSheet.Waste) file.delete() // the sheet was closed meanwhile
        editWaste { draft ->
            draft.photo?.takeIf { it != file }?.delete()
            draft.copy(photo = file)
        }
    }

    fun close() {
        (local.value.sheet as? CountSheet.Waste)?.draft?.photo?.delete()
        setSheet(null)
    }

    /** [text] in the unit the screen shows. Queued at once; the sheet closes without waiting. */
    /** "It is as expected": records the expected amount itself, in base units, so nothing is
     * rounded through the display unit. Leaves an open sheet alone. */
    fun confirmExpected(ingredientId: String) {
        val have = ui.value.item(ingredientId)?.takeIf { !it.needsCount }?.onHand ?: return
        viewModelScope.launch { repository.count(ingredientId, have) }
    }

    fun saveCount(ingredientId: String, text: String) {
        val item = ui.value.item(ingredientId) ?: return
        val amount = parseAmount(text) ?: return
        setSheet(null)
        viewModelScope.launch { repository.count(ingredientId, CountUnit.of(item.baseUnit).toBase(amount)) }
    }

    fun saveWaste() {
        val draft = (local.value.sheet as? CountSheet.Waste)?.draft?.takeIf { it.ready } ?: return
        val item = ui.value.item(draft.ingredientId) ?: return
        setSheet(null)
        viewModelScope.launch {
            val photo = draft.photo
            val log: suspend (File?) -> Unit = { p ->
                repository.logWaste(
                    item.ingredientId,
                    CountUnit.of(item.baseUnit).toBase(parseAmount(draft.quantity)!!),
                    draft.reason!!,
                    draft.note.trim().ifEmpty { null },
                    p?.let { { it.inputStream() } },
                )
            }
            try {
                if (withPhotoOrWithout(photo, log)) dropped.trySend(Unit)
            } finally {
                photo?.delete() // the repository kept its own copy, if it could
            }
        }
    }

    private fun setSheet(sheet: CountSheet?) = local.update { it.copy(sheet = sheet) }
}

/** Runs [save] with the photo, and if the photo can't be kept (unreadable, disk full, too big
 * for memory) runs it again without: the entry the owner just made matters more than its photo.
 * Returns true when that happened, so the screen can say the photo is missing. */
suspend fun withPhotoOrWithout(photo: File?, save: suspend (File?) -> Unit): Boolean {
    if (photo == null) {
        save(null)
        return false
    }
    try {
        save(photo)
        return false
    } catch (e: Exception) {
        if (e is CancellationException) throw e
    } catch (_: OutOfMemoryError) {
    }
    save(null)
    return true
}
