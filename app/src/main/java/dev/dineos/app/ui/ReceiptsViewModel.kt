package dev.dineos.app.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.dineos.api.model.IngredientOut
import dev.dineos.api.model.ReceiptDetail
import dev.dineos.api.model.ReceiptLineOut
import dev.dineos.api.model.ReceiptOut
import dev.dineos.app.data.ConfirmBody
import dev.dineos.app.data.ConfirmLineBody
import dev.dineos.app.data.ConfirmResult
import dev.dineos.app.data.AccountRepository
import dev.dineos.app.data.ReceiptsRepository
import dev.dineos.app.data.UploadFailure
import dev.dineos.app.data.manages
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.InputStream
import java.math.BigDecimal
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime
import java.math.RoundingMode
import javax.inject.Inject

// ---- Review rules, shared with the web review (web/src/lib/units.ts) ----

// Receipt units -> an ingredient's base unit (g, ml or each), with exact factors.
private val Factors: Map<String, Pair<String, BigDecimal>> = mapOf(
    "g" to ("g" to BigDecimal.ONE),
    "kg" to ("g" to BigDecimal(1000)),
    "lb" to ("g" to BigDecimal("453.59237")),
    "lbs" to ("g" to BigDecimal("453.59237")),
    "oz" to ("g" to BigDecimal("28.349523125")),
    "ml" to ("ml" to BigDecimal.ONE),
    "l" to ("ml" to BigDecimal(1000)),
    "qt" to ("ml" to BigDecimal("946.352946")),
    "gal" to ("ml" to BigDecimal("3785.411784")),
    "fl oz" to ("ml" to BigDecimal("29.5735295625")),
    "each" to ("each" to BigDecimal.ONE),
    "ea" to ("each" to BigDecimal.ONE),
    "pc" to ("each" to BigDecimal.ONE),
    "pcs" to ("each" to BigDecimal.ONE),
)

/** The amount in the base unit, to 0.1, or null when the receipt's unit can't be converted on
 * its own (a "case" holds whatever the supplier packs, so only the owner knows). */
fun toBase(quantity: String, unit: String, baseUnit: String): BigDecimal? {
    val (base, factor) = Factors[unit.trim().lowercase()] ?: return null
    val qty = quantity.trim().toBigDecimalOrNull() ?: return null
    if (base != baseUnit || qty.signum() <= 0) return null
    return (qty * factor).setScale(1, RoundingMode.HALF_UP).stripTrailingZeros()
}

private fun words(s: String) = " " + s.lowercase().replace(Regex("[^a-z0-9]+"), " ").trim() + " "

/** The ingredient whose whole name appears in the line ("Heavy cream 36%" -> Cream), the
 * longest such name winning ("Red onion" over "Onion").
 * shortcut: name match only; learn supplier item -> ingredient from confirmed receipts later. */
fun suggestIngredient(description: String, ingredients: List<IngredientOut>): IngredientOut? {
    val text = words(description)
    return ingredients.filter { text.contains(words(it.name)) }.maxByOrNull { it.name.length }
}

/** "61.50", "$1,234.5" -> cents; null for anything that isn't an amount of whole cents. */
fun parseCents(text: String): Int? {
    val amount = text.trim().removePrefix("$").replace(",", "").toBigDecimalOrNull() ?: return null
    if (amount.signum() < 0 || amount.stripTrailingZeros().scale() > 2) return null
    return runCatching { amount.movePointRight(2).intValueExact() }.getOrNull()
}

/** What the owner decided a line is. [baseQty] (in the ingredient's base unit) is set exactly
 * when [ingredientId] is, which is the API's rule. */
data class Decision(
    val ingredientId: String?,
    val description: String,
    val quantity: String,
    val unit: String,
    val lineTotalCents: Int,
    val baseQty: String?,
)

/** The model's reading of a line, when it's complete enough to accept with one tap. */
fun autoDecision(line: ReceiptLineOut, ingredients: List<IngredientOut>): Decision? {
    val match = suggestIngredient(line.description, ingredients) ?: return null
    val base = toBase(line.quantity, line.unit, match.baseUnit.value) ?: return null
    return Decision(match.id.toString(), line.description, line.quantity, line.unit, line.lineTotalCents, base.toPlainString())
}

/** One receipt under review. Lines split in two: the ones to look at (the model was unsure,
 * or couldn't tell what the line is), least sure first, and the ones that read cleanly, which
 * one tap accepts. Nothing is saved until every line is decided, as the API requires. */
data class ReviewState(
    val receipt: ReceiptDetail,
    val ingredients: List<IngredientOut>,
    val decisions: Map<String, Decision> = emptyMap(),
    val supplier: String = receipt.supplierName.orEmpty(),
    val date: String = receipt.receiptDate.orEmpty(),
    val total: String = receipt.totalCents?.let { BigDecimal.valueOf(it.toLong(), 2).toPlainString() }.orEmpty(),
) {
    val editable get() = receipt.status == "parsed"
    val autos: Map<String, Decision?> = receipt.lines.associate { it.id.toString() to autoDecision(it, ingredients) }
    val check: List<ReceiptLineOut> = receipt.lines
        .filter { it.needsReview || autos[it.id.toString()] == null }
        .sortedBy { it.confidence.toBigDecimalOrNull() ?: BigDecimal.ZERO }
    val fine: List<ReceiptLineOut> = receipt.lines.filterNot { it in check }
    val acceptable get() = fine.filter { it.id.toString() !in decisions }
    val undecided get() = receipt.lines.count { it.id.toString() !in decisions }
    val prices get() = decisions.values.count { it.ingredientId != null }
    val linesSum get() = receipt.lines.sumOf { decisions[it.id.toString()]?.lineTotalCents ?: it.lineTotalCents }
    val totalCents get() = parseCents(total)

    fun ingredient(id: String?) = id?.let { i -> ingredients.firstOrNull { it.id.toString() == i } }

    fun acceptAll() = copy(decisions = decisions + acceptable.associate { it.id.toString() to autos.getValue(it.id.toString())!! })

    fun body() = ConfirmBody(
        supplierName = supplier.trim().ifEmpty { null },
        receiptDate = date.ifEmpty { null },
        totalCents = totalCents,
        lines = receipt.lines.map { line ->
            val d = decisions.getValue(line.id.toString())
            ConfirmLineBody(line.id.toString(), d.ingredientId, d.description, d.quantity, d.unit, d.lineTotalCents, d.baseQty)
        },
    )
}

/** Why a save didn't go through; the screen words each one. */
enum class SaveProblem { BadTotal, Offline, Changed, Rejected }

sealed interface ReviewScreen {
    data object Loading : ReviewScreen
    /** The receipt couldn't be fetched: no signal, or it's gone. */
    data object Unavailable : ReviewScreen
    data class Ready(val state: ReviewState, val saving: Boolean = false, val problem: SaveProblem? = null, val detail: String? = null) : ReviewScreen
    data class Saved(val prices: Int) : ReviewScreen
}

@HiltViewModel
class ReviewViewModel @Inject constructor(private val repository: ReceiptsRepository) : ViewModel() {
    private val _screen = MutableStateFlow<ReviewScreen>(ReviewScreen.Loading)
    val screen: StateFlow<ReviewScreen> = _screen
    private var id: String? = null

    /** Opens a receipt. Opening the one already open keeps the decisions made so far (a
     * rotation, or coming back from the photo). */
    fun open(receiptId: String) {
        // Only a review in progress is kept; a saved or failed one is fetched again, so a
        // receipt confirmed a moment ago opens read-only instead of on "Saved".
        if (receiptId == id && _screen.value is ReviewScreen.Ready) return
        id = receiptId
        _screen.value = ReviewScreen.Loading
        viewModelScope.launch { _screen.value = fetch(receiptId) }
    }

    private suspend fun fetch(receiptId: String): ReviewScreen = coroutineScope {
        val ingredients = async { repository.ingredients() }
        val receipt = repository.detail(receiptId)
        val list = ingredients.await()
        if (receipt == null || list == null || receiptId != id) ReviewScreen.Unavailable else ReviewScreen.Ready(ReviewState(receipt, list))
    }

    fun retry() = id?.let { id = null; open(it) }

    /** Sign-out: the next person must not see this receipt. */
    fun close() {
        id = null
        _screen.value = ReviewScreen.Loading
    }

    private fun edit(change: (ReviewState) -> ReviewState) = _screen.update {
        if (it is ReviewScreen.Ready && !it.saving) it.copy(state = change(it.state), problem = null) else it
    }

    fun decide(lineId: String, decision: Decision) = edit { it.copy(decisions = it.decisions + (lineId to decision)) }
    fun acceptAll() = edit { it.acceptAll() }
    fun setSupplier(v: String) = edit { it.copy(supplier = v) }
    fun setDate(v: String) = edit { it.copy(date = v) }
    fun setTotal(v: String) = edit { it.copy(total = v) }

    fun save() {
        val ready = _screen.value as? ReviewScreen.Ready ?: return
        val state = ready.state
        if (ready.saving || state.undecided > 0) return
        if (state.total.isNotBlank() && state.totalCents == null) {
            _screen.value = ready.copy(problem = SaveProblem.BadTotal)
            return
        }
        _screen.value = ready.copy(saving = true, problem = null)
        viewModelScope.launch {
            _screen.value = when (val result = repository.confirm(state.receipt.id.toString(), state.receipt.version, state.body())) {
                ConfirmResult.Saved -> ReviewScreen.Saved(state.prices)
                ConfirmResult.Offline -> ready.copy(problem = SaveProblem.Offline)
                is ConfirmResult.Rejected -> ready.copy(problem = SaveProblem.Rejected, detail = result.detail)
                // Someone saved it elsewhere (the dashboard): show the latest, say why.
                ConfirmResult.Changed -> when (val fresh = fetch(state.receipt.id.toString())) {
                    is ReviewScreen.Ready -> fresh.copy(problem = SaveProblem.Changed)
                    else -> ready.copy(problem = SaveProblem.Changed)
                }
            }
        }
    }
}

// ---- Scan tab and the receipts list ----

data class ReceiptsUi(
    val uploading: Int = 0, // photos on this phone not yet registered as receipts
    // Staff send photos but don't review them: no list, no review screen (the server refuses both).
    val canReview: Boolean = true,
    val receipts: List<ReceiptOut>? = null, // null until the first load
    val offline: Boolean = false,
    val refreshing: Boolean = true,
    /** Receipts still "uploaded" long after they were sent: the server isn't getting to them. */
    val stuck: Set<String> = emptySet(),
    /** Why the last send of the phone's photos failed, while they are still queued. */
    val failure: UploadFailure? = null,
) {
    val toReview get() = receipts.orEmpty().count { it.status == "parsed" }
    /** On the phone or being read, and not yet given up on. */
    val reading get() = uploading + receipts.orEmpty().count { it.status == "uploaded" && it.id.toString() !in stuck }
    /** Something is still in flight: worth asking the server again soon. */
    val busy get() = uploading > 0 || receipts.orEmpty().any { it.status == "uploaded" }
}

/** How long a receipt may read before the list stops saying "Reading…" and offers a way out. A
 * parse takes seconds; a minute and a half without one means the server is stuck or down. */
val ReadingTimeout: Duration = Duration.ofSeconds(90)

// Since updatedAt, not createdAt: a retried receipt starts reading again from the retry.
fun isStuck(receipt: ReceiptOut, now: Instant, timeout: Duration = ReadingTimeout): Boolean =
    receipt.status == "uploaded" && runCatching { Duration.between(OffsetDateTime.parse(receipt.updatedAt).toInstant(), now) > timeout }.getOrDefault(false)

/** Seconds to wait before asking again while something is being read: quick at first, since a
 * parse usually lands within seconds, then easing off (2, 3, 4.5, 6.8 ... capped at 15). Past
 * the timeout, [WatchIdleSeconds] takes over. [step] is how many asks in a row found it busy. */
fun pollDelayMillis(step: Int): Long = minOf(15_000.0, 2_000.0 * Math.pow(1.5, step.toDouble())).toLong()

const val WatchIdleMillis = 30_000L

enum class ScanNote { Queued, Unreadable, Sent }

@HiltViewModel
class ReceiptsViewModel @Inject constructor(private val repository: ReceiptsRepository, private val accounts: AccountRepository) : ViewModel() {
    /** The time, replaceable in tests. */
    internal var now: () -> Instant = Instant::now

    private val receipts = MutableStateFlow<List<ReceiptOut>?>(null)
    private val offline = MutableStateFlow(false)
    private val refreshing = MutableStateFlow(true)
    private val _note = MutableStateFlow<ScanNote?>(null)
    // Wakes [watch] out of its idle wait, so a retried receipt is followed at once, not in 30 s.
    private val wake = Channel<Unit>(Channel.CONFLATED)

    /** A one-off message for the snackbar; the screen clears it once shown. */
    val note: StateFlow<ScanNote?> = _note

    val ui: StateFlow<ReceiptsUi> =
        combine(repository.pending, receipts, offline, refreshing, accounts.account) { pending, list, off, busy, account ->
            ReceiptsUi(pending.size, account?.roleKind.manages, list, off, busy, list.orEmpty().filter { isStuck(it, now()) }.mapTo(HashSet()) { it.id.toString() })
        }
            .combine(repository.lastFailure) { ui, failure -> ui.copy(failure = failure.takeIf { ui.uploading > 0 }) }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), ReceiptsUi())

    suspend fun load() {
        // Staff have no receipts list to load: the server answers 403, which would read as offline.
        if (!accounts.role().manages) {
            refreshing.value = false
            return
        }
        refreshing.value = true
        val list = repository.recent()
        if (list != null) receipts.value = list
        offline.value = list == null
        refreshing.value = false
    }

    fun refresh() {
        viewModelScope.launch { load() }
    }

    /** Runs while a screen that shows receipts is on screen: every few seconds while a photo is
     * uploading or being read, so "Reading…" turns into "Ready to review" without a pull,
     * and slowly otherwise. Also nudges the upload queue, in case WorkManager is backing off. */
    suspend fun watch() {
        var queued = repository.queued()
        var step = 0 // asks in a row that found something still being read: the backoff
        while (true) {
            load()
            val uploading = repository.queued()
            if (uploading > 0) repository.requestUpload()
            // Staff see no "Ready to review" later, so the end of the upload is the last they hear.
            if (queued > 0 && uploading == 0 && !accounts.role().manages) _note.value = ScanNote.Sent
            queued = uploading
            val reading = uploading > 0 || receipts.value.orEmpty().any { it.status == "uploaded" && !isStuck(it, now()) }
            step = if (reading) step + 1 else 0
            // Past the timeout nothing is expected soon: ask rarely, and let the owner ask.
            if (withTimeoutOrNull(if (reading) pollDelayMillis(step - 1) else WatchIdleMillis) { wake.receive() } != null) step = 0
        }
    }

    /** Parses a failed receipt again. The row reads "Reading..." at once; if the server doesn't
     * take it (no signal, or a 409 because someone got there first) the row goes back, and the
     * reload shows what is true. */
    fun retry(receipt: ReceiptOut) {
        if (receipt.status != "failed") return
        receipts.update { list -> list?.map { if (it.id == receipt.id) it.copy(status = "uploaded", failureReason = null, updatedAt = now().toString()) else it } }
        viewModelScope.launch {
            val taken = repository.retry(receipt.id.toString())
            if (!taken) receipts.update { list -> list?.map { if (it.id == receipt.id) receipt else it } }
            load()
            if (taken) wake.trySend(Unit)
        }
    }

    /** Queues a photo. Never waits for the network: it's saved on the phone first. [then]
     * runs once the source has been copied, to delete a camera temp file. */
    fun add(open: () -> InputStream, then: () -> Unit = {}) {
        viewModelScope.launch {
            _note.value = try {
                repository.add(open)
                ScanNote.Queued
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                ScanNote.Unreadable // an unreadable file, a revoked picker URI, a corrupt image
            } catch (_: OutOfMemoryError) {
                ScanNote.Unreadable // a photo too large to decode, even reduced
            } finally {
                then()
            }
        }
    }

    /** Sign-out: forget the list, so the next person never sees this restaurant's receipts. */
    fun clear() {
        receipts.value = null
        _note.value = null
    }

    fun noteShown() {
        _note.value = null
    }
}
