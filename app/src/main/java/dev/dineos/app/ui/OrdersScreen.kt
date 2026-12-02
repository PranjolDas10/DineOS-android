package dev.dineos.app.ui

import androidx.compose.foundation.background
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SelectableDates
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.dineos.app.R
import dev.dineos.app.data.LiveState
import dev.dineos.app.data.OrderRow
import dev.dineos.app.ui.theme.LocalTokens
import java.math.BigDecimal
import java.text.NumberFormat
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale

private val Time = DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT)
private val ThisYear = DateTimeFormatter.ofPattern("EEE, MMM d", Locale.US)
private val OtherYear = DateTimeFormatter.ofPattern("EEE, MMM d, yyyy", Locale.US)
private val Dollars = NumberFormat.getCurrencyInstance(Locale.US)

/** Cents to "$1,234.50". Integer cents all the way here: no float ever touches money. */
fun money(cents: Long): String = Dollars.format(BigDecimal.valueOf(cents, 2))

private fun placedAt(row: OrderRow, zone: ZoneId) = Time.format(Instant.ofEpochMilli(row.placedAt).atZone(zone))

@Composable
internal fun channelName(channel: String): String = when (channel) {
    "ubereats" -> stringResource(R.string.channel_ubereats)
    "doordash" -> stringResource(R.string.channel_doordash)
    "pickup" -> stringResource(R.string.channel_pickup)
    "dine_in" -> stringResource(R.string.channel_dine_in)
    "takeout" -> stringResource(R.string.channel_takeout)
    // A channel the app doesn't know yet still reads as words: "grub_hub" -> "Grub hub".
    else -> channel.replace('_', ' ').replaceFirstChar { it.uppercase() }
}

@Composable
private fun dayName(day: LocalDate, today: LocalDate): String = when (day) {
    today -> stringResource(R.string.orders_today)
    today.minusDays(1) -> stringResource(R.string.orders_yesterday)
    else -> (if (day.year == today.year) ThisYear else OtherYear).format(day)
}

@Composable
private fun lucide(id: Int) = ImageVector.vectorResource(id)

/** Owner on the floor: how is today going, per channel, and what was in that order? The feed
 * is read from the phone's cache, so it still shows with no signal. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun OrdersScreen(vm: OrdersViewModel) {
    val ui by vm.ui.collectAsStateWithLifecycle()
    val open by vm.open.collectAsStateWithLifecycle()
    var picking by rememberSaveable { mutableStateOf(false) }
    // The connection lives exactly as long as the screen is on show: another tab or the home
    // button closes it, coming back opens it (and pulls what was missed).
    LifecycleStartEffect(Unit) {
        vm.resume()
        onStopOrDispose { vm.pause() }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.tab_orders)) },
                actions = {
                    IconButton(onClick = { vm.selectDay(ui.day.minusDays(1)) }) {
                        Icon(painterResource(R.drawable.lucide_chevron_left), stringResource(R.string.orders_previous_day))
                    }
                    IconButton(onClick = { vm.selectDay(ui.day.plusDays(1)) }, enabled = !ui.isToday) {
                        Icon(painterResource(R.drawable.lucide_chevron_right), stringResource(R.string.orders_next_day))
                    }
                },
            )
        },
    ) { padding ->
        PullToRefreshBox(isRefreshing = ui.refreshing, onRefresh = vm::refresh, modifier = Modifier.padding(padding).fillMaxSize()) {
            LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 24.dp)) {
                item(key = "day") { DayHeader(ui, onPick = { picking = true }) }
                item(key = "chips") { Chips(ui, vm::selectChannel) }
                item(key = "line") { HorizontalDivider() }
                if (ui.loading) item(key = "skeleton") { SkeletonRows(5) }
                if (ui.orders.isEmpty() && !ui.refreshing) {
                    item(key = "empty") {
                        Text(
                            stringResource(if (ui.offline) R.string.orders_none_offline else R.string.orders_none),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(20.dp),
                        )
                    }
                }
                items(ui.orders, key = { it.id }) { row -> OrderLine(row, ui.zone, onOpen = { vm.openOrder(row) }) }
            }
        }
    }

    if (picking) DayPicker(ui, onPick = { picking = false; vm.selectDay(it) }, onDismiss = { picking = false })
    open?.let { OrderSheet(it, ui.zone, onDismiss = vm::closeOrder) }
}

/** "Today", then "186 orders" and the day's money: the line the owner opens the tab for. */
@Composable
private fun DayHeader(ui: OrdersUi, onPick: () -> Unit) {
    val tokens = LocalTokens.current
    Column(Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, top = 4.dp, bottom = 12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(
                Modifier
                    .heightIn(min = 48.dp)
                    .clip(CircleShape)
                    .clickable(role = Role.Button, onClickLabel = stringResource(R.string.orders_pick_day), onClick = onPick),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(dayName(ui.day, ui.today), style = MaterialTheme.typography.titleLarge, modifier = Modifier.semantics { heading() })
                Icon(painterResource(R.drawable.lucide_calendar_days), contentDescription = null, tint = tokens.fgMuted, modifier = Modifier.size(20.dp))
            }
            Spacer(Modifier.weight(1f))
            ui.live?.let { LiveBadge(it) }
        }
        if (ui.loading) {
            // A zero that isn't one is worse than a blank: bars where the count and the money will be.
            val loading = stringResource(R.string.loading)
            val bar = MaterialTheme.colorScheme.surfaceVariant
            Row(
                Modifier.fillMaxWidth().heightIn(min = 32.dp).clearAndSetSemantics { contentDescription = loading },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(Modifier.weight(1f).wrapContentWidth(Alignment.Start)) { Box(Modifier.width(96.dp).height(14.dp).clip(RoundedCornerShape(4.dp)).background(bar)) }
                Box(Modifier.width(88.dp).height(20.dp).clip(RoundedCornerShape(4.dp)).background(bar))
            }
        } else {
        Row(verticalAlignment = Alignment.Bottom) {
                Text(
                    pluralStringResource(R.plurals.orders_count, ui.count, ui.count),
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
                Text(money(ui.totalCents), style = MaterialTheme.typography.headlineSmall)
            }
        }
        if (ui.cancelled > 0) {
            Text(
                pluralStringResource(R.plurals.orders_cancelled_note, ui.cancelled, ui.cancelled),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (ui.offline) Status(lucide(R.drawable.lucide_cloud_off), stringResource(R.string.orders_offline), tokens.warn)
    }
}

/** Whether new orders arrive by themselves: an icon and a word, never a color alone. Polite, so
 * a screen reader says "Reconnecting" once without cutting off what it is reading. */
@Composable
private fun LiveBadge(state: LiveState) {
    val tokens = LocalTokens.current
    val (icon, text, color) = when (state) {
        LiveState.Live -> Triple(R.drawable.lucide_radio, R.string.orders_live, tokens.fgMuted)
        LiveState.Connecting -> Triple(R.drawable.lucide_loader_circle, R.string.orders_connecting, tokens.fgMuted)
        LiveState.Reconnecting -> Triple(R.drawable.lucide_refresh_cw, R.string.orders_reconnecting, tokens.warn)
        LiveState.Off -> return
    }
    Status(lucide(icon), stringResource(text), color, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, maxLines = 1)
}

@Composable
private fun Chips(ui: OrdersUi, onSelect: (String?) -> Unit) {
    val colors = FilterChipDefaults.filterChipColors(
        selectedContainerColor = MaterialTheme.colorScheme.primary,
        selectedLabelColor = MaterialTheme.colorScheme.onPrimary,
    )
    LazyRow(
        contentPadding = PaddingValues(horizontal = 20.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier.padding(bottom = 8.dp),
    ) {
        item { FilterChip(ui.channel == null, onClick = { onSelect(null) }, label = { Text(stringResource(R.string.channel_all)) }, colors = colors) }
        items(ui.channels) { c ->
            FilterChip(ui.channel == c, onClick = { onSelect(c) }, label = { Text(channelName(c)) }, colors = colors)
        }
    }
}

/** The whole row opens the order: 64dp tall, edge to edge, for a thumb. */
@Composable
private fun OrderLine(row: OrderRow, zone: ZoneId, onOpen: () -> Unit) {
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 64.dp)
            .clickable(role = Role.Button, onClickLabel = stringResource(R.string.orders_open), onClick = onOpen)
            .padding(horizontal = 20.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(channelName(row.channel), style = MaterialTheme.typography.titleMedium)
                if (row.cancelled) CancelledBadge()
            }
            Text(
                stringResource(R.string.orders_line_meta, placedAt(row, zone), row.externalId),
                style = MaterialTheme.typography.bodyMedium,
                color = muted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Amount(row.totalCents.toLong(), row.cancelled, MaterialTheme.typography.titleMedium)
    }
    HorizontalDivider()
}

/** Struck through and muted when cancelled: the amount is still readable, but plainly not money. */
@Composable
private fun Amount(cents: Long, cancelled: Boolean, style: TextStyle) {
    Text(
        money(cents),
        style = style,
        color = if (cancelled) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
        textDecoration = if (cancelled) TextDecoration.LineThrough else null,
    )
}

@Composable
private fun CancelledBadge() {
    Status(
        lucide(R.drawable.lucide_ban),
        stringResource(R.string.orders_cancelled),
        MaterialTheme.colorScheme.onSurfaceVariant,
        Modifier.clip(CircleShape).background(LocalTokens.current.surfaceSunken).padding(horizontal = 8.dp, vertical = 2.dp),
        maxLines = 1,
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DayPicker(ui: OrdersUi, onPick: (LocalDate) -> Unit, onDismiss: () -> Unit) {
    // The picker speaks UTC midnights; a LocalDate maps to one exactly, whatever the zone.
    val utc = { d: LocalDate -> d.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli() }
    val last = utc(ui.today)
    val state = rememberDatePickerState(
        initialSelectedDateMillis = utc(ui.day),
        yearRange = (ui.today.year - 2)..ui.today.year,
        selectableDates = object : SelectableDates {
            override fun isSelectableDate(utcTimeMillis: Long) = utcTimeMillis <= last
        },
    )
    DatePickerDialog(
        onDismissRequest = onDismiss,
        confirmButton = {
            TextButton(onClick = {
                state.selectedDateMillis?.let { onPick(Instant.ofEpochMilli(it).atZone(ZoneOffset.UTC).toLocalDate()) } ?: onDismiss()
            }) { Text(stringResource(R.string.orders_pick_confirm)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
    ) { DatePicker(state) }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun OrderSheet(open: OpenOrder, zone: ZoneId, onDismiss: () -> Unit) {
    val order = open.order
    val tokens = LocalTokens.current
    ModalBottomSheet(onDismissRequest = onDismiss, containerColor = MaterialTheme.colorScheme.surface) {
        // Scrolls: a long order at a large font is taller than the sheet.
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(start = 20.dp, end = 20.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(channelName(order.channel), style = MaterialTheme.typography.titleLarge, modifier = Modifier.semantics { heading() })
                Text(stringResource(R.string.orders_line_meta, placedAt(order, zone), order.externalId), color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (order.cancelled) Status(lucide(R.drawable.lucide_ban), stringResource(R.string.orders_cancelled_detail), MaterialTheme.colorScheme.onSurfaceVariant)
            HorizontalDivider()
            when {
                open.failed -> Status(lucide(R.drawable.lucide_cloud_off), stringResource(R.string.orders_items_failed), tokens.warn)
                open.items == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
                else -> for (item in open.items) {
                    Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                        val qty = BigDecimal(item.quantity).stripTrailingZeros().toPlainString()
                        Text(stringResource(R.string.orders_item, qty, item.name), modifier = Modifier.weight(1f))
                        Text(money(item.lineTotalCents.toLong()))
                    }
                }
            }
            HorizontalDivider()
            SumLine(R.string.orders_subtotal, order.subtotalCents)
            SumLine(R.string.orders_tax, order.taxCents)
            SumLine(R.string.orders_tip, order.tipCents)
            Row {
                Text(stringResource(R.string.orders_total), style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                Amount(order.totalCents.toLong(), order.cancelled, MaterialTheme.typography.titleMedium)
            }
        }
    }
}

@Composable
private fun SumLine(label: Int, cents: Int) {
    Row {
        Text(stringResource(label), color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f))
        Text(money(cents.toLong()), color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
