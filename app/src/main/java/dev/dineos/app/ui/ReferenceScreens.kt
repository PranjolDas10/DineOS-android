package dev.dineos.app.ui

import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.Icons
import dev.dineos.app.data.Fields
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import androidx.annotation.DrawableRes
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.Spacer
import androidx.compose.ui.graphics.Color
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import dev.dineos.api.model.DishCost
import dev.dineos.api.model.MenuItemOut
import dev.dineos.app.data.SupplierItem
import dev.dineos.api.model.WasteOut
import dev.dineos.app.R
import dev.dineos.app.data.WeekShift
import dev.dineos.app.ui.theme.LocalTokens
import dev.dineos.app.ui.theme.Tokens
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale

private val Time = DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT)
private val DayTitle = DateTimeFormatter.ofPattern("EEE, MMM d", Locale.US)
private val WasteWhen = DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.SHORT)

/** The three states every read-only screen has, so none of them shows a blank page. */
@Composable
internal fun <T : Any> LoadBody(state: Load<T>, onRetry: () -> Unit, content: @Composable (T) -> Unit) {
    when (state) {
        Load.Loading -> SkeletonRows()
        Load.Failed -> Column(Modifier.fillMaxWidth().padding(24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(stringResource(R.string.load_failed), color = MaterialTheme.colorScheme.onSurfaceVariant)
            OutlinedButton(onClick = onRetry, modifier = Modifier.heightIn(min = 56.dp)) { Text(stringResource(R.string.retry)) }
        }
        is Load.Ready -> content(state.value)
    }
}

@Composable
internal fun Empty(title: Int, body: Int? = null) {
    Column(Modifier.fillMaxWidth().padding(24.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(stringResource(title), style = MaterialTheme.typography.titleMedium, modifier = Modifier.semantics { heading() })
        if (body != null) Text(stringResource(body), color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

// ---- Schedule ----

/** The week, read-only, in the restaurant's zone: a day per heading, a line per shift. It is
 * built on the dashboard; the phone only answers "when am I on, who else is". */
@Composable
fun ScheduleScreen(vm: ReferenceViewModel, onBack: () -> Unit) {
    val ui by vm.weekUi.collectAsStateWithLifecycle()
    LaunchedEffect(Unit) { vm.openSchedule() }
    SubScreen(stringResource(R.string.schedule_title), onBack) { padding ->
        val week = ui
        if (week == null) {
            LoadBody(Load.Loading, vm::loadWeek) { _: Unit -> }
            return@SubScreen
        }
        LazyColumn(Modifier.padding(padding).fillMaxSize(), contentPadding = PaddingValues(bottom = 24.dp)) {
            item(key = "nav") {
                Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = { vm.shiftWeek(-1) }, Modifier.size(56.dp)) {
                        Icon(painterResource(R.drawable.lucide_chevron_left), stringResource(R.string.schedule_prev))
                    }
                    Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(weekLabel(week.monday), style = MaterialTheme.typography.titleMedium)
                        Text(
                            stringResource(R.string.schedule_zone, week.zone.id.substringAfterLast('/').replace('_', ' ')),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    IconButton(onClick = { vm.shiftWeek(1) }, Modifier.size(56.dp)) {
                        Icon(painterResource(R.drawable.lucide_chevron_right), stringResource(R.string.schedule_next))
                    }
                }
                HorizontalDivider()
            }
            val ready = (week.shifts as? Load.Ready)?.value
            // Offered when this week has a shift of mine, or the filter is already on (so it can be turned off).
            if (week.onlyMine || ready?.any { it.mine } == true) item(key = "mine") {
                FilterChip(
                    selected = week.onlyMine,
                    onClick = { vm.setOnlyMine(!week.onlyMine) },
                    label = { Text(stringResource(R.string.schedule_only_mine)) },
                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp).heightIn(min = 48.dp),
                )
            }
            when (val shifts = week.shifts) {
                is Load.Ready -> for (d in weekDays(week.monday, if (week.onlyMine) shifts.value.filter { it.mine } else shifts.value, week.zone)) {
                    item(key = "day-${d.day}") { DayHeader(d.day, d.day == week.today) }
                    if (d.shifts.isEmpty()) item(key = "none-${d.day}") {
                        Text(stringResource(R.string.schedule_none), color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp))
                    }
                    items(d.shifts, key = { it.id }) { ShiftRow(it, week.zone) }
                }
                else -> item(key = "state") { LoadBody(shifts, vm::loadWeek) { _: List<WeekShift> -> } }
            }
        }
    }
}

@Composable
private fun DayHeader(day: LocalDate, today: Boolean) {
    Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, top = 20.dp, bottom = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(DayTitle.format(day), style = MaterialTheme.typography.titleMedium, modifier = Modifier.semantics { heading() })
        // Neutral ink on the sunken fill: emerald is kept for money kept, and today is not money.
        if (today) Text(
            stringResource(R.string.schedule_today),
            style = MaterialTheme.typography.labelLarge,
            modifier = Modifier.clip(CircleShape).background(MaterialTheme.colorScheme.surfaceVariant).padding(horizontal = 10.dp, vertical = 2.dp),
        )
    }
}

@Composable
private fun ShiftRow(shift: WeekShift, zone: ZoneId) {
    Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(horizontal = 20.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        Column(Modifier.weight(1f)) {
            Text(
                shift.name.ifEmpty { stringResource(R.string.shift_unknown) } + if (shift.mine) " · " + stringResource(R.string.shift_you) else "",
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = if (shift.mine) FontWeight.SemiBold else null,
            )
            shift.role?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            shift.note?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        }
        Text(
            stringResource(R.string.shift_range, Time.format(shift.start.atZone(zone)), Time.format(shift.end.atZone(zone))),
            style = MaterialTheme.typography.bodyMedium,
        )
    }
}

// ---- Recipes & costs ----

@Composable
fun RecipesScreen(vm: ReferenceViewModel, onBack: () -> Unit, onOpen: (String) -> Unit) {
    val state by vm.menu.state.collectAsStateWithLifecycle()
    LaunchedEffect(Unit) { vm.menu.load() }
    SubScreen(stringResource(R.string.recipes_title), onBack) { padding ->
        LazyColumn(Modifier.padding(padding).fillMaxSize(), contentPadding = PaddingValues(bottom = 24.dp)) {
            item { LoadBody(state, vm.menu::load) { list: List<MenuItemOut> -> if (list.isEmpty()) Empty(R.string.recipes_empty) } }
            val list = (state as? Load.Ready)?.value.orEmpty().sortedBy { it.name.lowercase() }
            items(list, key = { it.id.toString() }) { item ->
                Row(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(min = 64.dp)
                        .clickable(role = Role.Button) { onOpen(item.id.toString()) }
                        .padding(horizontal = 20.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(item.name, style = MaterialTheme.typography.bodyLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        item.category?.takeIf { it.isNotBlank() }?.let {
                            Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                    Text(money(item.priceCents.toLong()), style = MaterialTheme.typography.titleMedium)
                    Icon(painterResource(R.drawable.lucide_chevron_right), contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                HorizontalDivider()
            }
        }
    }
}

/** A share like "23.4" as "23.4%"; null when the server has none. */
internal fun pct(raw: String?): String? = raw?.toBigDecimalOrNull()?.setScale(1, RoundingMode.HALF_UP)?.toPlainString()?.plus("%")

/** The bar's length: a share clamped to 0..1. */
internal fun fraction(raw: String?): Float = ((raw?.toBigDecimalOrNull() ?: BigDecimal.ZERO).toFloat() / 100f).coerceIn(0f, 1f)

@Composable
fun DishScreen(vm: ReferenceViewModel, id: String, onBack: () -> Unit) {
    val open by vm.dish.collectAsStateWithLifecycle()
    LaunchedEffect(id) { vm.openDish(id) }
    // Only this dish's state: a stale one for another dish must not flash on screen.
    val state = open?.takeIf { it.first == id }?.second ?: Load.Loading
    SubScreen(stringResource(R.string.recipes_title), onBack) { padding ->
        LazyColumn(Modifier.padding(padding).fillMaxSize(), contentPadding = PaddingValues(bottom = 24.dp)) {
            when (state) {
                is Load.Ready -> dishBody(state.value)
                else -> item { LoadBody(state, { vm.openDish(id) }) { _: DishCost -> } }
            }
        }
    }
}

/** Emerald only for money kept: a margin above zero. Zero keeps nothing, so it stays neutral ink. */
internal fun marginColor(marginCents: Int?, ink: Color, tokens: Tokens): Color = when {
    marginCents == null || marginCents == 0 -> ink
    marginCents < 0 -> tokens.danger
    else -> tokens.gain
}

private fun androidx.compose.foundation.lazy.LazyListScope.dishBody(dish: DishCost) {
    item(key = "head") {
        Column(Modifier.fillMaxWidth().padding(20.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Text(dish.name, style = MaterialTheme.typography.headlineSmall, modifier = Modifier.semantics { heading() })
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                Figure(R.string.dish_price, money(dish.priceCents.toLong()), Modifier.weight(1f))
                Figure(R.string.dish_cost, dish.costCents?.let { money(it.toLong()) } ?: "—", Modifier.weight(1f))
                // The one figure on the screen that is money kept, so the one in emerald; a plate
                // sold at a loss says so in red. Price and cost stay neutral ink.
                val tokens = LocalTokens.current
                val margin = dish.marginCents
                Figure(
                    R.string.dish_margin,
                    margin?.let { money(it.toLong()) } ?: "—",
                    Modifier.weight(1f),
                    color = marginColor(margin, MaterialTheme.colorScheme.onSurface, tokens),
                )
            }
            // Red alone is not enough (WCAG 1.4.1): a loss also says so in words.
            if ((dish.marginCents ?: 0) < 0) {
                Status(ImageVector.vectorResource(R.drawable.lucide_triangle_alert), stringResource(R.string.dish_loss), LocalTokens.current.danger)
            }
            pct(dish.foodCostPct)?.let { Text(stringResource(R.string.dish_food_cost) + ": " + it, style = MaterialTheme.typography.bodyLarge) }
            if (dish.recipeName == null) Text(stringResource(R.string.dish_no_recipe), color = MaterialTheme.colorScheme.onSurfaceVariant)
            else if (dish.costCents == null) {
                val tokens = LocalTokens.current
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Status(ImageVector.vectorResource(R.drawable.lucide_triangle_alert), stringResource(R.string.dish_no_cost), tokens.warn)
                    Text(stringResource(R.string.dish_no_cost_body), color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        HorizontalDivider()
    }
    if (dish.ingredients.isNotEmpty()) {
        item(key = "split-title") {
            Text(stringResource(R.string.dish_ingredients), style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(start = 20.dp, end = 20.dp, top = 20.dp, bottom = 4.dp).semantics { heading() })
        }
        // Biggest share first: the ingredient to look at is the one at the top.
        items(dish.ingredients.sortedByDescending { it.costCents ?: -1 }, key = { "${it.ingredientId}-${it.via}" }) { ing ->
            val share = pct(ing.sharePct)
            Column(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 10.dp)
                    // One sentence for TalkBack, since the bar itself says nothing.
                    .semantics(mergeDescendants = true) {},
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Column(Modifier.weight(1f)) {
                        Text(ing.name, style = MaterialTheme.typography.bodyLarge)
                        ing.via?.let { Text(stringResource(R.string.dish_via, it), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                    }
                    Column(horizontalAlignment = Alignment.End) {
                        Text(ing.costCents?.let { money(it.toLong()) } ?: stringResource(R.string.dish_no_price), style = MaterialTheme.typography.titleMedium)
                        if (share != null) Text(stringResource(R.string.dish_share, share), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                ShareBar(fraction(ing.sharePct))
            }
            HorizontalDivider()
        }
    }
}

@Composable
private fun Figure(label: Int, value: String, modifier: Modifier = Modifier, color: Color = MaterialTheme.colorScheme.onSurface) {
    Column(modifier) {
        Text(stringResource(label), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, style = MaterialTheme.typography.titleLarge, color = color)
    }
}

/** A share of the plate's cost: neutral ink on a sunken track. Emerald is kept for money kept. */
@Composable
private fun ShareBar(fraction: Float) {
    Box(Modifier.fillMaxWidth().height(6.dp).clip(CircleShape).background(MaterialTheme.colorScheme.surfaceVariant)) {
        if (fraction > 0f) Box(Modifier.fillMaxWidth(fraction).fillMaxHeight().clip(CircleShape).background(MaterialTheme.colorScheme.primary))
    }
}

// ---- Suppliers ----

@Composable
fun SuppliersScreen(vm: EditViewModel, onBack: () -> Unit, onEdit: ((String) -> Unit)?) {
    // Room's copy, so the list opens with no signal and an offline edit shows at once, marked
    // until the server has it; the refresh on opening only brings it up to date.
    val suppliers by vm.suppliers.collectAsStateWithLifecycle()
    val offline by vm.suppliersOffline.collectAsStateWithLifecycle()
    LaunchedEffect(Unit) { vm.refreshSuppliers() }
    val list = suppliers.orEmpty()
    SubScreen(stringResource(R.string.suppliers_title), onBack) { padding ->
        LazyColumn(Modifier.padding(padding).fillMaxSize(), contentPadding = PaddingValues(bottom = 24.dp)) {
            if (offline == true) {
                item { Status(ImageVector.vectorResource(R.drawable.lucide_cloud_off), stringResource(if (list.isEmpty()) R.string.suppliers_offline_empty else R.string.suppliers_offline), LocalTokens.current.warn, Modifier.padding(20.dp)) }
            } else if (offline == false && list.isEmpty()) {
                item { Empty(R.string.suppliers_empty) }
            }
            items(list, key = { it.id }) { SupplierRow(it, onEdit?.let { edit -> { edit(it.id) } }) }
        }
    }
}

@Composable
private fun SupplierRow(supplier: SupplierItem, onEdit: (() -> Unit)?) {
    val context = LocalContext.current
    val phone = supplier.phone?.takeIf { it.isNotBlank() }
    val email = supplier.email?.takeIf { it.isNotBlank() }
    val edited = supplier.edited
    Row(Modifier.fillMaxWidth().heightIn(min = 72.dp).padding(start = 20.dp, end = 8.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Column(Modifier.weight(1f)) {
            Text(supplier.name, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
            supplier.contactName?.takeIf { it.isNotBlank() }?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
            Text(phone ?: stringResource(R.string.suppliers_no_phone), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (email != null) {
                // A 48dp-tall target: the address is the link, and it opens the mail app addressed.
                val send = stringResource(R.string.suppliers_email, supplier.name)
                Text(
                    email,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.primary,
                    textDecoration = TextDecoration.Underline,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.heightIn(min = 48.dp).wrapContentHeight(Alignment.CenterVertically).clickable(onClickLabel = send) {
                        try { context.startActivity(Intent(Intent.ACTION_SENDTO, Uri.fromParts("mailto", email, null))) } catch (_: ActivityNotFoundException) { }
                    },
                )
            }
            if (edited) Status(Icons.Rounded.Refresh, stringResource(R.string.edit_pending), LocalTokens.current.fgMuted)
        }
        if (onEdit != null) {
            val label = stringResource(R.string.edit_supplier, supplier.name)
            IconButton(onClick = onEdit, Modifier.size(56.dp).semantics { contentDescription = label }) { Icon(painterResource(R.drawable.lucide_pencil), contentDescription = null) }
        }
        // No number: keep the call button's slot, so every row's pencil sits in one column.
        if (phone == null && onEdit != null) Spacer(Modifier.size(56.dp))
        if (phone != null) {
            val call = stringResource(R.string.suppliers_call, supplier.name)
            IconButton(
                // The dialer opens with the number filled in; the owner presses the green button.
                onClick = { try { context.startActivity(Intent(Intent.ACTION_DIAL, Uri.parse("tel:" + phone.filter { it.isDigit() || it == '+' }))) } catch (_: ActivityNotFoundException) { } },
                Modifier.size(56.dp).semantics { contentDescription = call },
            ) { Icon(painterResource(R.drawable.lucide_phone), contentDescription = null) }
        }
    }
    HorizontalDivider()
}

// ---- Waste log ----

@Composable
fun WasteScreen(vm: ReferenceViewModel, onBack: () -> Unit) {
    val state by vm.waste.state.collectAsStateWithLifecycle()
    LaunchedEffect(Unit) { vm.waste.load() }
    SubScreen(stringResource(R.string.waste_log_title), onBack) { padding ->
        LazyColumn(Modifier.padding(padding).fillMaxSize(), contentPadding = PaddingValues(bottom = 24.dp)) {
            item { LoadBody(state, vm.waste::load) { list: List<WasteOut> -> if (list.isEmpty()) Empty(R.string.waste_empty_title, R.string.waste_empty_body) } }
            items((state as? Load.Ready)?.value.orEmpty(), key = { it.id.toString() }) { WasteRow(it) }
        }
    }
}

@Composable
private fun wasteReason(reason: WasteOut.Reason): String = stringResource(
    when (reason) {
        WasteOut.Reason.spoiled -> R.string.waste_reason_spoiled
        WasteOut.Reason.dropped -> R.string.waste_reason_dropped
        WasteOut.Reason.overcooked -> R.string.waste_reason_overcooked
        WasteOut.Reason.expired -> R.string.waste_reason_expired
        WasteOut.Reason.other -> R.string.waste_reason_other
    },
)

@Composable
private fun WasteRow(waste: WasteOut) {
    val quantity = shown(waste.quantity.toBigDecimalOrNull() ?: BigDecimal.ZERO, waste.baseUnit.value)
    val at = runCatching { WasteWhen.format(OffsetDateTime.parse(waste.occurredAt).atZoneSameInstant(ZoneId.systemDefault())) }.getOrDefault("")
    val photoLabel = stringResource(R.string.waste_photo)
    val unknown = stringResource(R.string.waste_cost_unknown)
    Row(Modifier.fillMaxWidth().heightIn(min = 72.dp).padding(horizontal = 20.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        if (waste.photoUrl != null) {
            AsyncImage(
                waste.photoUrl,
                contentDescription = photoLabel,
                contentScale = ContentScale.Crop,
                modifier = Modifier.size(56.dp).clip(RoundedCornerShape(8.dp)).background(MaterialTheme.colorScheme.surfaceVariant),
            )
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(waste.ingredientName, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text("$quantity · ${wasteReason(waste.reason)}", style = MaterialTheme.typography.bodyMedium)
            waste.note?.takeIf { it.isNotBlank() }?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis) }
            Text(at, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Text(
            waste.costCents?.let { money(it.toLong()) } ?: "—",
            style = MaterialTheme.typography.titleMedium,
            // "—" alone says nothing to TalkBack.
            modifier = if (waste.costCents == null) Modifier.semantics { contentDescription = "" } else Modifier,
        )
    }
    HorizontalDivider()
}
