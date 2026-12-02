package dev.dineos.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.dineos.app.R
import dev.dineos.app.data.StockItem
import dev.dineos.app.data.StockStatus
import dev.dineos.app.ui.theme.LocalTokens
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

private val Time = DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT)

/** "Tomatoes low", "2 kg left · reorder": the worst item by name, then how much is left, or how
 * many more are behind it. One tap opens the Count list already filtered to what to reorder. */
internal fun LazyListScope.lowStockCard(items: List<StockItem>, onOpen: () -> Unit, onReorder: (() -> Unit)? = null) {
    if (items.isEmpty()) return
    item(key = "low-stock") { LowStockRow(items, onOpen, onReorder) }
}

@Composable
private fun LowStockRow(items: List<StockItem>, onOpen: () -> Unit, onReorder: (() -> Unit)?) {
    val tokens = LocalTokens.current
    val first = items.first()
    val out = first.status == StockStatus.Out
    val title = stringResource(if (out) R.string.today_out_one else R.string.today_low_one, first.name)
    val detail = when {
        items.size > 1 -> pluralStringResource(R.plurals.today_low_more, items.size - 1, items.size - 1)
        out || first.onHand == null -> stringResource(R.string.today_reorder)
        else -> stringResource(R.string.today_low_left, shown(first.onHand, first.baseUnit))
    }
    // Colour never carries it alone: the triangle and the words say it too.
    Row(
        Modifier
            .fillMaxWidth()
            .background(tokens.warnBg)
            .heightIn(min = 72.dp)
            .clickable(role = Role.Button, onClickLabel = stringResource(R.string.today_low_open), onClick = onOpen)
            .padding(horizontal = 20.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Icon(painterResource(R.drawable.lucide_triangle_alert), contentDescription = null, tint = tokens.warn)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
            Text(detail, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
        }
        // Owners and managers can act on it right here; staff just see it.
        if (onReorder != null) SecondaryButton(stringResource(R.string.today_reorder_action), onReorder) else Icon(painterResource(R.drawable.lucide_chevron_right), contentDescription = null, tint = tokens.fgMuted)
    }
    HorizontalDivider()
}

/** Asks to turn on alerts, in the app, before Android's own dialog: the system dialog appears
 * once the owner has said yes here, with the reason already on screen. Only offered when there is
 * a checklist to be alerted about. */
internal fun LazyListScope.notifyPrompt(show: Boolean, onYes: () -> Unit, onNo: () -> Unit) {
    if (!show) return
    item(key = "notify-prompt") {
        Column(
            Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                Icon(painterResource(R.drawable.lucide_bell), contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(stringResource(R.string.notify_prompt_title), style = MaterialTheme.typography.titleMedium)
                    Text(stringResource(R.string.notify_prompt_body), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.fillMaxWidth()) {
                SecondaryButton(stringResource(R.string.notify_prompt_no), onNo, Modifier.weight(1f))
                Button(onClick = onYes, modifier = Modifier.weight(1f).heightIn(min = 56.dp)) { Text(stringResource(R.string.notify_prompt_yes)) }
            }
        }
        HorizontalDivider()
    }
}

/** Who works today and when, in the restaurant's zone. When [loaded] is false (still fetching,
 * or offline with nothing saved) an empty list says nothing: silence isn't "no shifts". */
internal fun LazyListScope.shiftsSection(shifts: List<ShiftUi>, loaded: Boolean, mineOnly: Boolean = false) {
    if (shifts.isEmpty() && !loaded) return
    item(key = "shifts-title") {
        Text(
            stringResource(if (mineOnly) R.string.today_my_shifts_title else R.string.today_shifts_title),
            style = MaterialTheme.typography.titleLarge,
            modifier = Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, top = 20.dp, bottom = 12.dp).semantics { heading() },
        )
        HorizontalDivider()
    }
    if (shifts.isEmpty()) {
        item(key = "shifts-empty") {
            Text(
                stringResource(if (mineOnly) R.string.today_my_shifts_empty else R.string.today_shifts_empty),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 16.dp),
            )
        }
    }
    items(shifts, key = { "shift-${it.id}" }) { ShiftLine(it, mineOnly) }
}

@Composable
private fun ShiftLine(shift: ShiftUi, mineOnly: Boolean) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 64.dp).padding(horizontal = 20.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(shift.name.ifEmpty { stringResource(if (mineOnly) R.string.shift_you else R.string.shift_unknown) }, style = MaterialTheme.typography.bodyLarge)
            shift.role?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            shift.note?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        }
        Text(
            stringResource(R.string.shift_range, Time.format(shift.start), Time.format(shift.end)),
            style = MaterialTheme.typography.bodyLarge,
        )
    }
    HorizontalDivider()
}
