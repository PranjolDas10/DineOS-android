package dev.dineos.app.ui

import android.content.ActivityNotFoundException
import android.content.Intent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.dineos.app.R
import dev.dineos.app.ui.theme.LocalTokens

/** More > Purchase orders: one sheet per supplier with what to order to get back to par.
 * Change an amount, drop a line, then share the message the way that supplier takes orders. */
@Composable
fun PurchaseOrdersScreen(onBack: () -> Unit, vm: PurchaseOrdersViewModel = hiltViewModel()) {
    val state by vm.sheets.collectAsStateWithLifecycle()
    LaunchedEffect(Unit) { vm.load() }
    SubScreen(stringResource(R.string.more_purchase_orders), onBack) { padding ->
        LazyColumn(Modifier.padding(padding).fillMaxSize(), contentPadding = PaddingValues(bottom = 24.dp)) {
            item(key = "state") {
                LoadBody(state, vm::load) { sheets: List<Sheet> -> if (sheets.isEmpty()) Empty(R.string.po_empty_title, R.string.po_empty_body) }
            }
            for (sheet in (state as? Load.Ready)?.value.orEmpty()) {
                item(key = "head-${sheet.key}") { SheetHeader(sheet) }
                items(sheet.lines, key = { "${sheet.key}-${it.id}" }) { LineRow(it, vm) }
                item(key = "foot-${sheet.key}") { SheetFooter(sheet, onReset = { vm.reset(sheet.order) }) }
            }
        }
    }
}

@Composable
private fun SheetHeader(sheet: Sheet) {
    val tokens = LocalTokens.current
    Row(
        Modifier.fillMaxWidth().background(tokens.surfaceSunken).padding(horizontal = 20.dp, vertical = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                sheet.order.supplierName ?: stringResource(R.string.po_no_supplier),
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.semantics { heading() },
            )
            Text(
                when {
                    sheet.order.supplierId == null -> stringResource(R.string.po_no_supplier_hint)
                    else -> sheet.order.phone ?: stringResource(R.string.po_no_phone)
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Column(horizontalAlignment = Alignment.End) {
            Text(money(sheet.totalCents), style = MaterialTheme.typography.titleLarge)
            Text(
                stringResource(if (sheet.hasUnpriced) R.string.po_total_unpriced else R.string.po_total_priced),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.End,
                modifier = Modifier.widthIn(max = 140.dp),
            )
        }
    }
    HorizontalDivider()
}

@Composable
private fun LineRow(row: SheetLine, vm: PurchaseOrdersViewModel) {
    val line = row.line
    val unit = line.baseUnit.value
    val on = quantityText(line.onHand.toBigDecimalOrNull() ?: java.math.BigDecimal.ZERO, unit)
    val par = quantityText(line.parLevel.toBigDecimalOrNull() ?: java.math.BigDecimal.ZERO, unit)
    val packQty = row.item.packQty
    val count = row.item.count
    Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(line.name, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(
                    stringResource(R.string.po_on_hand, on, par),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            IconButton(onClick = { vm.drop(line) }, Modifier.size(56.dp)) {
                Icon(painterResource(R.drawable.lucide_x), stringResource(R.string.po_drop, line.name))
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            IconButton(onClick = { vm.step(line, up = false) }, Modifier.size(56.dp), enabled = count.signum() > 0) {
                Icon(painterResource(R.drawable.lucide_minus), stringResource(R.string.po_less, line.name))
            }
            Text(
                amountText(count),
                style = MaterialTheme.typography.titleLarge,
                textAlign = TextAlign.Center,
                modifier = Modifier.widthIn(min = 56.dp),
            )
            IconButton(onClick = { vm.step(line, up = true) }, Modifier.size(56.dp)) {
                Icon(painterResource(R.drawable.lucide_plus), stringResource(R.string.po_more, line.name))
            }
            Text(
                if (packQty == null) unit else stringResource(R.string.po_pack_total, quantityText(packQty, unit), quantityText(count * packQty, unit)),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f).padding(start = 8.dp),
            )
            row.item.cents?.let { Text(money(it), style = MaterialTheme.typography.bodyLarge) }
        }
    }
    HorizontalDivider()
}

@Composable
private fun SheetFooter(sheet: Sheet, onReset: () -> Unit) {
    val context = LocalContext.current
    val title = stringResource(R.string.po_share_title, sheet.order.supplierName ?: stringResource(R.string.po_no_supplier))
    Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (sheet.empty) Text(stringResource(R.string.po_nothing), color = MaterialTheme.colorScheme.onSurfaceVariant)
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.fillMaxWidth()) {
            Button(
                enabled = !sheet.empty,
                onClick = {
                    val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_SUBJECT, title).putExtra(Intent.EXTRA_TEXT, sheet.text)
                    try {
                        context.startActivity(Intent.createChooser(send, title))
                    } catch (_: ActivityNotFoundException) {
                        // No app takes text: nothing to do (an emulator without any).
                    }
                },
                modifier = Modifier.weight(1f).heightIn(min = 56.dp),
            ) {
                Icon(painterResource(R.drawable.lucide_share_2), contentDescription = null, Modifier.size(18.dp))
                Text(stringResource(R.string.po_share), Modifier.padding(start = 8.dp))
            }
            if (sheet.edited) {
                SecondaryButton(stringResource(R.string.po_reset), onReset, Modifier.weight(1f))
            }
        }
    }
    HorizontalDivider()
}
