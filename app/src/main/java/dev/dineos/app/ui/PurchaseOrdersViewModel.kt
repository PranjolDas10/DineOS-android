package dev.dineos.app.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.dineos.api.model.OrderLineOut
import dev.dineos.api.model.SupplierOrderOut
import dev.dineos.app.data.AccountRepository
import dev.dineos.app.data.MoreRepository
import dev.dineos.app.data.SignOutGate
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import java.math.BigDecimal
import java.math.RoundingMode
import java.text.DecimalFormat
import java.text.DecimalFormatSymbols
import java.time.Clock
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.UUID
import javax.inject.Inject

// Nothing here is saved: the message is the order. The owner checks the suggestion, changes
// what they know better, drops what they don't need, and sends it. Same rules as the dashboard.

/** One item as a supplier reads it. [count] is whole packs when [packQty] is known, else an
 * amount in the base unit; [cents] is the line's price, null when no price is known. */
data class OrderItem(val name: String, val baseUnit: String, val packQty: BigDecimal?, val count: BigDecimal, val cents: Long?)

private val Amount = DecimalFormat("#,##0.#", DecimalFormatSymbols(Locale.US)).apply { roundingMode = RoundingMode.HALF_UP }

/** 22680 g -> "22.7 kg", 1500 ml -> "1.5 L", 6 each -> "6 each" (the dashboard's wording). */
fun quantityText(q: BigDecimal, unit: String): String {
    val big = q.abs() >= BigDecimal(1000) && unit != "each"
    val shown = if (big) q.divide(BigDecimal(1000)) else q
    return "${amountText(shown)} ${if (big) (if (unit == "g") "kg" else "L") else unit}"
}

/** "3", "1,250", "0.5": at most one decimal, like the dashboard. */
fun amountText(n: BigDecimal): String = Amount.format(n)

private fun itemAmount(i: OrderItem) =
    if (i.packQty == null) quantityText(i.count, i.baseUnit) else "${amountText(i.count)} × ${quantityText(i.packQty, i.baseUnit)}"

/** The order as a plain-text message (WhatsApp, SMS, email). Items at zero are left out. The
 * total covers only items with a known price, and says so when others have none. */
fun orderText(restaurant: String, date: String, supplier: String?, items: List<OrderItem>): String {
    val kept = items.filter { it.count.signum() > 0 }
    val total = kept.sumOf { it.cents ?: 0L }
    val unpriced = kept.any { it.cents == null }
    return buildList {
        add("Hi${supplier?.let { " $it" }.orEmpty()}, here is our order for $restaurant ($date):")
        add("")
        kept.forEach { add("- ${it.name}: ${itemAmount(it)}") }
        add("")
        if (total > 0) {
            add("Estimated total: ${money(total)}${if (unpriced) " plus unpriced items" else ""}")
            add("")
        }
        add("Thank you!")
    }.joinToString("\n")
}

/** What the owner changed. A line absent from [counts] is as suggested. */
data class OrderEdits(val counts: Map<UUID, BigDecimal> = emptyMap(), val dropped: Set<UUID> = emptySet())

/** What the server suggests for a line: whole packs, or the exact shortfall. */
fun suggestedCount(line: OrderLineOut): BigDecimal = line.packs?.toBigDecimal() ?: line.orderQty.toBigDecimalOrNull() ?: BigDecimal.ZERO

/** One press of a stepper: a pack (or one each) at a time; loose grams and millilitres go by 100. */
fun stepFor(line: OrderLineOut): BigDecimal = if (line.packQty != null || line.baseUnit.value == "each") BigDecimal.ONE else BigDecimal(100)

data class SheetLine(val line: OrderLineOut, val item: OrderItem) {
    val id: UUID get() = line.ingredientId
}

data class Sheet(
    val order: SupplierOrderOut,
    val lines: List<SheetLine>,
    val totalCents: Long,
    val hasUnpriced: Boolean,
    val edited: Boolean,
    val text: String,
) {
    val key: String get() = order.supplierId?.toString() ?: "none"
    val empty: Boolean get() = lines.all { it.item.count.signum() == 0 }
}

/** A supplier's sheet with the owner's edits applied: dropped lines gone, counts clamped at
 * zero and rounded to whole packs where a pack size is known. */
fun sheet(order: SupplierOrderOut, edits: OrderEdits, restaurant: String, date: String): Sheet {
    val lines = order.lines.filter { it.ingredientId !in edits.dropped }.map { l ->
        val typed = (edits.counts[l.ingredientId] ?: suggestedCount(l)).max(BigDecimal.ZERO)
        val packQty = l.packQty?.toBigDecimalOrNull()
        val count = if (packQty == null) typed else typed.setScale(0, RoundingMode.HALF_UP)
        val cents = l.packPriceCents?.let { count.multiply(BigDecimal(it)).setScale(0, RoundingMode.HALF_UP).toLong() }
        SheetLine(l, OrderItem(l.name, l.baseUnit.value, packQty, count, cents))
    }
    val kept = lines.map { it.item }.filter { it.count.signum() > 0 }
    val edited = order.lines.any {
        it.ingredientId in edits.dropped || edits.counts[it.ingredientId]?.let { c -> c.compareTo(suggestedCount(it)) != 0 } == true
    }
    return Sheet(order, lines, kept.sumOf { it.cents ?: 0L }, kept.any { it.cents == null }, edited, orderText(restaurant, date, order.supplierName, lines.map { it.item }))
}

private val DateText = DateTimeFormatter.ofPattern("MMM d, yyyy", Locale.US)

@HiltViewModel
class PurchaseOrdersViewModel @Inject constructor(
    repository: MoreRepository,
    accounts: AccountRepository,
    private val clock: Clock,
    gate: SignOutGate,
) : ViewModel() {
    private val orders = Loader<List<SupplierOrderOut>>(viewModelScope) { repository.suggestedOrders() }
    private val edits = MutableStateFlow(OrderEdits())
    private val unhook = gate.beforeWipe { orders.stop() }

    /** The sheets, or how loading went. The date is today in the restaurant's zone. */
    val sheets: StateFlow<Load<List<Sheet>>> = combine(orders.state, edits, accounts.account) { state, e, account ->
        when (state) {
            Load.Loading -> Load.Loading
            Load.Failed -> Load.Failed
            is Load.Ready -> {
                val zone = account?.timezone?.let { runCatching { ZoneId.of(it) }.getOrNull() } ?: clock.zone
                val date = DateText.format(clock.instant().atZone(zone))
                Load.Ready(state.value.map { sheet(it, e, account?.restaurant ?: "our restaurant", date) })
            }
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), Load.Loading)

    override fun onCleared() = unhook()

    fun load() = orders.load()

    fun step(line: OrderLineOut, up: Boolean) = edits.update { e ->
        val now = e.counts[line.ingredientId] ?: suggestedCount(line)
        e.copy(counts = e.counts + (line.ingredientId to (if (up) now + stepFor(line) else now - stepFor(line)).max(BigDecimal.ZERO)))
    }

    fun drop(line: OrderLineOut) = edits.update { it.copy(dropped = it.dropped + line.ingredientId) }

    /** Back to what the server suggested, for this supplier only. */
    fun reset(order: SupplierOrderOut) {
        val ids = order.lines.map { it.ingredientId }.toSet()
        edits.update { OrderEdits(it.counts - ids, it.dropped - ids) }
    }
}
