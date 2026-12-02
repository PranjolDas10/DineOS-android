package dev.dineos.app.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.dineos.api.model.CustomerDetail
import dev.dineos.api.model.CustomerOrder
import dev.dineos.api.model.CustomerOut
import dev.dineos.app.R
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

private val Day = DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM)
private val DayTime = DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.SHORT)

private fun day(iso: String?, format: DateTimeFormatter = Day): String =
    iso?.let { runCatching { format.format(OffsetDateTime.parse(it).atZoneSameInstant(ZoneId.systemDefault())) }.getOrNull() }.orEmpty()

/** A customer the channel gave no name for is still someone: the phone's last digits say who. */
@Composable
internal fun customerTitle(name: String?, last4: String?): String = name?.takeIf { it.isNotBlank() }
    ?: last4?.takeIf { it.isNotBlank() }?.let { stringResource(R.string.customer_phone_ending, it) }
    ?: stringResource(R.string.customer_unknown)

/** Known customers, most recent first, read-only: who they are, how often, how much. */
@Composable
fun CustomersScreen(vm: CustomersViewModel, onBack: () -> Unit, onOpen: (String) -> Unit) {
    val state by vm.list.state.collectAsStateWithLifecycle()
    LaunchedEffect(Unit) { vm.list.load() }
    SubScreen(stringResource(R.string.customers_title), onBack) { padding ->
        LazyColumn(Modifier.padding(padding).fillMaxSize(), contentPadding = PaddingValues(bottom = 24.dp)) {
            item { LoadBody(state, vm.list::load) { list: List<CustomerOut> -> if (list.isEmpty()) Empty(R.string.customers_empty_title, R.string.customers_empty_body) } }
            items((state as? Load.Ready)?.value.orEmpty(), key = { it.id.toString() }) { CustomerRow(it, onClick = { onOpen(it.id.toString()) }) }
        }
    }
}

@Composable
private fun CustomerRow(customer: CustomerOut, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 72.dp).clickable(role = Role.Button, onClick = onClick).padding(horizontal = 20.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(customerTitle(customer.name, customer.phoneLast4), style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(pluralStringResource(R.plurals.customer_orders, customer.orders, customer.orders), style = MaterialTheme.typography.bodyMedium)
            Text(stringResource(R.string.customer_last_order, day(customer.lastOrderAt)), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Text(money(customer.spendCents.toLong()), style = MaterialTheme.typography.titleMedium)
    }
    HorizontalDivider()
}

@Composable
fun CustomerScreen(vm: CustomersViewModel, id: String, onBack: () -> Unit) {
    val open by vm.open.collectAsStateWithLifecycle()
    LaunchedEffect(id) { vm.openCustomer(id) }
    val state = open?.takeIf { it.first == id }?.second ?: Load.Loading
    SubScreen(stringResource(R.string.customer_title), onBack) { padding ->
        LazyColumn(Modifier.padding(padding).fillMaxSize(), contentPadding = PaddingValues(bottom = 24.dp)) {
            when (state) {
                is Load.Ready -> customerBody(state.value)
                else -> item { LoadBody(state, { vm.openCustomer(id) }) { _: CustomerDetail -> } }
            }
        }
    }
}

@Composable
private fun Figure(label: Int, value: String, modifier: Modifier = Modifier) {
    Column(modifier) {
        Text(stringResource(label), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, style = MaterialTheme.typography.titleLarge)
    }
}

@Composable
private fun SectionTitle(text: String) {
    Text(text, style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(start = 20.dp, end = 20.dp, top = 24.dp, bottom = 4.dp).semantics { heading() })
}

@Composable
private fun Line(title: String, detail: String?, trailing: String) {
    Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(horizontal = 20.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (detail != null) Text(detail, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Text(trailing, style = MaterialTheme.typography.bodyLarge)
    }
    HorizontalDivider()
}

private fun LazyListScope.customerBody(customer: CustomerDetail) {
    item(key = "head") {
        Column(Modifier.fillMaxWidth().padding(20.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Text(customerTitle(customer.name, customer.phoneLast4), style = MaterialTheme.typography.headlineSmall, modifier = Modifier.semantics { heading() })
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                Figure(R.string.customer_orders_figure, customer.orders.toString(), Modifier.weight(1f))
                Figure(R.string.customer_spend, money(customer.spendCents.toLong()), Modifier.weight(1f))
                Figure(R.string.customer_avg_ticket, money(customer.avgTicketCents.toLong()), Modifier.weight(1f))
            }
            if (customer.firstOrderAt != null) {
                Text(stringResource(R.string.customer_since, day(customer.firstOrderAt)), color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
    if (customer.channels.isNotEmpty()) {
        item(key = "channels") { SectionTitle(stringResource(R.string.customer_channels)) }
        itemsIndexed(customer.channels, key = { i, it -> "c-$i-" + it.channel }) { _, it ->
            Line(channelName(it.channel), pluralStringResource(R.plurals.customer_orders, it.orders, it.orders), money(it.spendCents.toLong()))
        }
    }
    if (customer.topDishes.isNotEmpty()) {
        item(key = "dishes") { SectionTitle(stringResource(R.string.customer_dishes)) }
        itemsIndexed(customer.topDishes, key = { i, it -> "d-$i-" + it.name }) { _, it ->
            val qty = it.quantity.toBigDecimalOrNull()?.stripTrailingZeros()?.toPlainString() ?: it.quantity
            Line(it.name, stringResource(R.string.customer_dish_qty, qty), money(it.salesCents.toLong()))
        }
    }
    if (customer.recentOrders.isNotEmpty()) {
        item(key = "recent") { SectionTitle(stringResource(R.string.customer_recent)) }
        items(customer.recentOrders, key = { "o-" + it.id }) { OrderLine(it) }
    }
}

@Composable
private fun OrderLine(order: CustomerOrder) {
    // A cancelled order is in the list but not in the totals above: say so in words.
    val status = if (order.status == "cancelled") stringResource(R.string.customer_cancelled) else null
    Line(
        channelName(order.channel),
        listOfNotNull(day(order.placedAt, DayTime), status).joinToString(" · "),
        money(order.totalCents.toLong()),
    )
}
