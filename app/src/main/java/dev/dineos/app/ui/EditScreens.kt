package dev.dineos.app.ui

import androidx.annotation.StringRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.dineos.app.R
import dev.dineos.app.data.EditableRecord
import dev.dineos.app.data.FieldConflict
import dev.dineos.app.data.FieldType
import dev.dineos.app.data.RecordKind
import dev.dineos.app.ui.theme.LocalTokens

@StringRes
private fun fieldLabel(field: String): Int = when (field) {
    "par_level" -> R.string.field_par_level
    "reorder_point" -> R.string.field_reorder_point
    "name" -> R.string.field_name
    "contact_name" -> R.string.field_contact_name
    "email" -> R.string.field_email
    else -> R.string.field_phone
}

/** A stored value as words: "2 kg", "555 0101", or "Not set". */
@Composable
private fun spoken(kind: RecordKind, field: String, stored: String?, unit: String?): String = when {
    stored == null -> stringResource(R.string.value_not_set)
    kind.fields[field] == FieldType.Qty -> "${shownValue(kind, field, stored, unit)} ${CountUnit.of(unit.orEmpty()).label}"
    else -> stored
}

// ---- Edit form ----

/** Edits one record: an ingredient's par and reorder point (from Count) or a supplier's name and
 * phone (from More). Saving queues the edit on the phone and goes back at once: no spinner,
 * nothing waits on the network. A record already in conflict sends the owner to resolve it. */
@Composable
fun EditRecordScreen(vm: EditViewModel, kind: RecordKind, id: String, onBack: () -> Unit, onResolve: () -> Unit) {
    LaunchedEffect(kind, id) { vm.open(kind, id) }
    val record by remember(kind, id) { vm.record(kind, id) }.collectAsStateWithLifecycle(null)
    val reachable by vm.reachable.collectAsStateWithLifecycle()
    val title = stringResource(if (kind == RecordKind.Ingredient) R.string.edit_limits_title else R.string.edit_supplier_title)
    SubScreen(title, onBack) { padding ->
        Column(
            Modifier.padding(padding).fillMaxSize().verticalScroll(rememberScrollState()).imePadding().padding(horizontal = 20.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            val current = record
            when {
                current != null -> EditForm(current, onSave = { typed -> vm.save(kind, id, current.unit, typed); onBack() }, onResolve)
                !reachable -> {
                    Text(stringResource(R.string.edit_unavailable), color = MaterialTheme.colorScheme.onSurfaceVariant)
                    OutlinedButton(onClick = { vm.open(kind, id) }, shape = RoundedCornerShape(12.dp), modifier = Modifier.heightIn(min = 56.dp)) {
                        Text(stringResource(R.string.edit_retry))
                    }
                }
            }
        }
    }
}

@Composable
private fun EditForm(record: EditableRecord, onSave: (Map<String, String>) -> Unit, onResolve: () -> Unit) {
    val kind = record.kind
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(record.label, style = MaterialTheme.typography.titleLarge, modifier = Modifier.semantics { heading() })
        if (kind == RecordKind.Ingredient) Text(stringResource(R.string.edit_limits_hint, record.label), color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    if (record.conflict) {
        // The edit can still change, but it can't be sent until the conflict is settled.
        Status(painterIcon(R.drawable.lucide_git_merge), stringResource(R.string.edit_conflict_banner), LocalTokens.current.warn)
        Button(onClick = onResolve, shape = RoundedCornerShape(12.dp), modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp)) { Text(stringResource(R.string.conflicts_resolve)) }
        return
    }
    // Starts from the record with my queued changes on top, keyed by record so a second
    // record never shows the first one's typing.
    var typed by rememberSaveable(record.id) { mutableStateOf(kind.fields.keys.associateWith { shownValue(kind, it, record.values[it], record.unit) }) }
    val errors = typed.mapValues { (f, t) -> storedValue(kind, f, t, record.unit).isFailure }
    for (field in kind.fields.keys) {
        val text = typed.getValue(field)
        val set = { t: String -> typed = typed + (field to t) }
        when (kind.fields.getValue(field)) {
            FieldType.Qty -> Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                QuantityStepper(text, set, CountUnit.of(record.unit.orEmpty()), fieldLabel(field))
                if (errors.getValue(field)) Text(stringResource(R.string.edit_amount_invalid), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            }
            else -> OutlinedTextField(
                text,
                set,
                label = { Text(stringResource(fieldLabel(field))) },
                singleLine = true,
                isError = errors.getValue(field),
                supportingText = if (errors.getValue(field)) ({ Text(stringResource(if (field == "email") R.string.edit_email_invalid else R.string.edit_name_required)) }) else null,
                keyboardOptions = KeyboardOptions(keyboardType = when (field) { "phone" -> KeyboardType.Phone; "email" -> KeyboardType.Email; else -> KeyboardType.Text }),
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
    Text(stringResource(R.string.edit_queued_note), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
    Button(
        onClick = { onSave(typed) },
        enabled = errors.values.none { it },
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
    ) { Text(stringResource(R.string.edit_save)) }
}

// ---- Merge screen ----

/** Every record edit that met someone else's save, one block each. Per field both sides
 * changed: keep mine, take theirs, or type another value; nothing is picked for the owner, so
 * nothing is overwritten without a person deciding. What merged on its own is listed too. */
@Composable
fun ConflictsScreen(vm: EditViewModel, onBack: () -> Unit) {
    val conflicts by vm.conflicts.collectAsStateWithLifecycle()
    var discarding by remember { mutableStateOf<ConflictUi?>(null) }
    // The last conflict settled here: back to where the owner came from. Opened with none (a
    // stale tap), the screen says so instead.
    var had by remember { mutableStateOf(false) }
    LaunchedEffect(conflicts.isEmpty()) {
        if (conflicts.isNotEmpty()) had = true else if (had) onBack()
    }
    SubScreen(stringResource(R.string.conflicts_title), onBack) { padding ->
        LazyColumn(Modifier.padding(padding).fillMaxSize().imePadding(), contentPadding = PaddingValues(bottom = 24.dp)) {
            if (conflicts.isEmpty()) {
                item(key = "none") {
                    Column(Modifier.fillMaxWidth().padding(24.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(stringResource(R.string.conflicts_none_title), style = MaterialTheme.typography.titleMedium)
                        Text(stringResource(R.string.conflicts_none_body), color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            } else {
                item(key = "why") {
                    Text(stringResource(R.string.conflicts_why), color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = 20.dp, vertical = 12.dp))
                }
            }
            items(conflicts, key = { it.editId }) { ui ->
                ConflictBlock(ui, onChoose = { field, choice -> vm.choose(ui.editId, field, choice) }, onSave = { vm.resolve(ui.editId) }, onDiscard = { discarding = ui })
            }
        }
    }
    discarding?.let { ui ->
        AlertDialog(
            onDismissRequest = { discarding = null },
            title = { Text(stringResource(R.string.conflicts_discard_title)) },
            text = { Text(stringResource(R.string.conflicts_discard_body, ui.label)) },
            confirmButton = { TextButton(onClick = { vm.discard(ui.editId); discarding = null }) { Text(stringResource(R.string.conflicts_discard_confirm)) } },
            dismissButton = { TextButton(onClick = { discarding = null }) { Text(stringResource(R.string.cancel)) } },
        )
    }
}

@Composable
private fun ConflictBlock(ui: ConflictUi, onChoose: (String, Choice) -> Unit, onSave: () -> Unit, onDiscard: () -> Unit) {
    val tokens = LocalTokens.current
    Column(
        Modifier
            .padding(horizontal = 16.dp, vertical = 8.dp)
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(MaterialTheme.colorScheme.surface)
            .border(BorderStroke(1.dp, tokens.line), RoundedCornerShape(16.dp))
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text(ui.label, style = MaterialTheme.typography.titleLarge, modifier = Modifier.semantics { heading() })
        for (c in ui.conflicts) FieldChoice(ui, c, ui.choices[c.field], onChoose = { onChoose(c.field, it) })
        val merged = ui.mineOnly.map { (f, v) -> R.string.conflicts_sending to "${stringResource(fieldLabel(f))} ${spoken(ui.kind, f, v, ui.unit)}" } +
            ui.theirsOnly.map { (f, v) -> R.string.conflicts_kept to "${stringResource(fieldLabel(f))} ${spoken(ui.kind, f, v, ui.unit)}" }
        if (merged.isNotEmpty()) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                for ((res, what) in merged) Status(painterIcon(R.drawable.lucide_check), stringResource(res, what), tokens.fgMuted)
            }
        }
        val ready = ui.picked() != null
        Button(onClick = onSave, enabled = ready, shape = RoundedCornerShape(12.dp), modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp)) {
            Text(stringResource(R.string.conflicts_save))
        }
        if (!ready) Text(stringResource(R.string.conflicts_pick_all), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
        OutlinedButton(onClick = onDiscard, shape = RoundedCornerShape(12.dp), modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp)) {
            Text(stringResource(R.string.conflicts_discard))
        }
    }
}

/** One field both sides changed: three options as a radio group, 56dp rows. "Another value"
 * opens a field typed in the same unit as the form. */
@Composable
private fun FieldChoice(ui: ConflictUi, c: FieldConflict, choice: Choice?, onChoose: (Choice) -> Unit) {
    val kind = ui.kind
    Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(stringResource(fieldLabel(c.field)), style = MaterialTheme.typography.titleMedium)
        Text(stringResource(R.string.conflicts_was, spoken(kind, c.field, c.base, ui.unit)), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
        Option(stringResource(R.string.conflicts_mine), spoken(kind, c.field, c.mine, ui.unit), choice == Choice.Mine) { onChoose(Choice.Mine) }
        Option(stringResource(R.string.conflicts_theirs), spoken(kind, c.field, c.theirs, ui.unit), choice == Choice.Theirs) { onChoose(Choice.Theirs) }
        val typed = choice as? Choice.Typed
        Option(stringResource(R.string.conflicts_other), null, typed != null) { if (typed == null) onChoose(Choice.Typed(shownValue(kind, c.field, c.mine, ui.unit))) }
        if (typed != null) {
            val invalid = storedValue(kind, c.field, typed.text, ui.unit).isFailure
            if (kind.fields[c.field] == FieldType.Qty) {
                QuantityStepper(typed.text, { onChoose(Choice.Typed(it)) }, CountUnit.of(ui.unit.orEmpty()), fieldLabel(c.field))
                if (invalid) Text(stringResource(R.string.edit_amount_invalid), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            } else {
                OutlinedTextField(
                    typed.text,
                    { onChoose(Choice.Typed(it)) },
                    label = { Text(stringResource(fieldLabel(c.field))) },
                    singleLine = true,
                    isError = invalid,
                    supportingText = if (invalid) ({ Text(stringResource(if (c.field == "email") R.string.edit_email_invalid else R.string.edit_name_required)) }) else null,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}

@Composable
private fun Option(title: String, value: String?, selected: Boolean, onClick: () -> Unit) {
    val tokens = LocalTokens.current
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .clip(RoundedCornerShape(12.dp))
            .border(BorderStroke(if (selected) 2.dp else 1.dp, if (selected) MaterialTheme.colorScheme.primary else tokens.line), RoundedCornerShape(12.dp))
            .selectable(selected = selected, role = Role.RadioButton, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        RadioButton(selected = selected, onClick = null)
        Text(title, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
        if (value != null) Text(value, style = MaterialTheme.typography.titleMedium.copy(fontFeatureSettings = "tnum"))
    }
}

@Composable
private fun painterIcon(id: Int) = ImageVector.vectorResource(id)
