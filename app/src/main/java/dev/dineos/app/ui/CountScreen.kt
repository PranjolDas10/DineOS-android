package dev.dineos.app.ui

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuAnchorType
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import dev.dineos.app.R
import dev.dineos.app.data.StockItem
import dev.dineos.app.data.groupByArea
import dev.dineos.app.data.StockStatus
import dev.dineos.app.ui.theme.LocalTokens
import kotlinx.coroutines.launch
import java.io.File
import java.math.BigDecimal

/** Owner in the walk-in, wet hands, one thumb: every row is a 72dp target that opens a count
 * with big steppers, a count is saved on the phone the moment it's made, and the chip says
 * whether the server has it yet. Waste, the other thing done here, is the one FAB. */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun CountScreen(vm: CountViewModel, onWastePhoto: () -> Unit, onEditLimits: ((String) -> Unit)? = null) {
    val ui by vm.ui.collectAsStateWithLifecycle()
    // Refresh whenever the screen appears, not once per ViewModel.
    LaunchedEffect(Unit) { vm.refresh() }
    val snackbar = remember { SnackbarHostState() }
    PhotoDroppedNote(vm.photoDropped, snackbar)
    val haptics = rememberHaptics()
    val scope = rememberCoroutineScope()
    val matched = stringResource(R.string.count_matched)
    // One tap for a shelf that is as expected: the same count the sheet would save.
    val onMatches = { item: StockItem ->
        item.onHand?.let { have ->
            vm.saveCount(item.ingredientId, plain(CountUnit.of(item.baseUnit).fromBase(have)))
            haptics.confirm()
            scope.launch { snackbar.currentSnackbarData?.dismiss(); snackbar.showSnackbar(matched.format(item.name)) }
        }
        Unit
    }

    Scaffold(
        topBar = { TopAppBar(title = { Text(stringResource(R.string.tab_count_title)) }, actions = { SyncChip(ui.sync) }) },
        snackbarHost = { SnackbarHost(snackbar) },
        floatingActionButton = {
            // Icon only on a short screen (landscape), where the label would cover a row's status.
            val roomy = with(LocalDensity.current) { LocalWindowInfo.current.containerSize.height.toDp() } >= 480.dp
            val label = stringResource(R.string.count_log_waste_photo)
            ExtendedFloatingActionButton(
                onClick = { vm.openWaste() },
                expanded = roomy,
                icon = { Icon(painterResource(R.drawable.lucide_camera), contentDescription = if (roomy) null else label) },
                text = { Text(label) },
            )
        },
    ) { padding ->
        PullToRefreshBox(isRefreshing = ui.refreshing, onRefresh = vm::refresh, modifier = Modifier.padding(padding).fillMaxSize()) {
            // Bottom padding clears the FAB, so the last row can be scrolled out from under it.
            LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 96.dp)) {
                item(key = "filters") { Filters(ui, vm::filter) }
                val empty = when {
                    ui.refreshing && ui.items.isEmpty() -> null
                    ui.items.isEmpty() && ui.sync is SyncState.Offline -> R.string.count_empty_offline
                    ui.items.isEmpty() -> R.string.count_empty_body
                    ui.shown.isEmpty() -> R.string.count_filter_empty
                    else -> null
                }
                if (empty != null) {
                    item(key = "empty") {
                        Column(Modifier.fillMaxWidth().padding(24.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            if (ui.items.isEmpty()) Text(stringResource(R.string.count_empty_title), style = MaterialTheme.typography.titleMedium)
                            Text(stringResource(empty), color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
                // One sticky header per shelf, so a long list still says where you are standing.
                groupByArea(ui.shown).forEach { (area, rows) ->
                    stickyHeader(key = "area-$area") { AreaHeader(area, rows.size) }
                    items(rows, key = { it.ingredientId }) { item -> StockLine(item, onOpen = { vm.openCount(item.ingredientId) }, onMatches = { onMatches(item) }) }
                }
            }
        }
    }

    when (val sheet = ui.sheet) {
        is CountSheet.Count -> ui.item(sheet.ingredientId)?.let { item ->
            CountEditor(
                item,
                onSave = { vm.saveCount(item.ingredientId, it) },
                onWaste = { vm.openWaste(item.ingredientId) },
                onDismiss = vm::close,
                onEditLimits = onEditLimits?.let { edit -> { vm.close(); edit(item.ingredientId) } },
            )
        }
        is CountSheet.Waste -> WasteEditor(sheet.draft, ui.items, onChange = vm::editWaste, onPhoto = onWastePhoto, onSave = vm::saveWaste, onDismiss = vm::close)
        null -> Unit
    }
}

@Composable
private fun Filters(ui: CountUi, onSelect: (StockFilter) -> Unit) {
    val colors = FilterChipDefaults.filterChipColors(
        selectedContainerColor = MaterialTheme.colorScheme.primary,
        selectedLabelColor = MaterialTheme.colorScheme.onPrimary,
    )
    val labels = mapOf(
        StockFilter.All to R.string.count_filter_all,
        StockFilter.Reorder to R.string.count_filter_reorder,
        StockFilter.Uncounted to R.string.count_filter_uncounted,
    )
    LazyRow(
        contentPadding = PaddingValues(horizontal = 20.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier.padding(bottom = 8.dp),
    ) {
        items(StockFilter.entries) { f ->
            val n = ui.items.count(f::keeps)
            FilterChip(
                ui.filter == f,
                onClick = { onSelect(f) },
                label = { Text("${stringResource(labels.getValue(f))} · $n", maxLines = 1) },
                colors = colors,
                modifier = Modifier.heightIn(min = 48.dp),
            )
        }
    }
}

@StringRes
private fun areaLabel(area: String): Int? = when (area) {
    "walk_in" -> R.string.area_walk_in
    "freezer" -> R.string.area_freezer
    "dry" -> R.string.area_dry
    "bar" -> R.string.area_bar
    "other" -> R.string.area_other
    else -> null
}

/** Opaque, so rows scrolling under it don't show through. */
@Composable
private fun AreaHeader(area: String, count: Int) {
    val name = areaLabel(area)?.let { stringResource(it) } ?: area.replace('_', ' ').replaceFirstChar(Char::uppercase)
    Row(
        Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceVariant).padding(horizontal = 20.dp, vertical = 8.dp).semantics { heading() },
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(name, style = MaterialTheme.typography.titleSmall)
        Text("$count", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** Icon, words and color for a level; never color alone. */
@Composable
private fun StockBadge(status: StockStatus, needsCount: Boolean = false) {
    val tokens = LocalTokens.current
    val (icon, text, color) = if (needsCount) Triple(R.drawable.lucide_circle_dashed, R.string.count_needs_count, tokens.fgMuted) else when (status) {
        StockStatus.Ok -> Triple(R.drawable.lucide_circle_check, R.string.stock_ok, tokens.ok)
        StockStatus.Low -> Triple(R.drawable.lucide_triangle_alert, R.string.stock_low, tokens.warn)
        StockStatus.Out -> Triple(R.drawable.lucide_ban, R.string.stock_out, tokens.danger)
        StockStatus.Untracked -> Triple(R.drawable.lucide_circle_dashed, R.string.stock_untracked, tokens.fgMuted)
    }
    Status(painterIcon(icon), stringResource(text), color, maxLines = 1)
}

@Composable
private fun painterIcon(@DrawableRes id: Int) = ImageVector.vectorResource(id)

/** "+1.5 kg": what this phone's unsent count or waste moved the level by. */
@Composable
private fun DeltaPill(change: BigDecimal, baseUnit: String) {
    val sign = if (change.signum() > 0) "+" else if (change.signum() < 0) "−" else ""
    Text(
        sign + shown(change.abs(), baseUnit),
        style = MaterialTheme.typography.labelLarge,
        maxLines = 1,
        modifier = Modifier.clip(CircleShape).background(LocalTokens.current.surfaceSunken).padding(horizontal = 10.dp, vertical = 2.dp),
    )
}

@Composable
private fun StockLine(item: StockItem, onOpen: () -> Unit, onMatches: () -> Unit) {
    val detail = listOfNotNull(
        if (item.needsCount) stringResource(R.string.count_needs_count)
        else item.onHand?.let { stringResource(R.string.count_on_hand, shown(it, item.baseUnit)) } ?: stringResource(R.string.stock_untracked),
        item.parLevel?.let { stringResource(R.string.count_par, shown(it, item.baseUnit)) },
    ).joinToString(" · ")
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 72.dp)
            .clickable(role = Role.Button, onClickLabel = stringResource(R.string.count_open), onClick = onOpen)
            .padding(horizontal = 20.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(item.name, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(detail, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(4.dp)) {
            StockBadge(item.status, item.needsCount)
            item.change?.takeIf { it.signum() != 0 }?.let { DeltaPill(it, item.baseUnit) }
        }
        // A shelf that is as the app expects is counted in one tap, no sheet.
        if (item.onHand != null && !item.needsCount) {
            IconButton(onClick = onMatches, modifier = Modifier.size(48.dp)) {
                Icon(painterIcon(R.drawable.lucide_check), stringResource(R.string.count_matches_item, item.name), tint = LocalTokens.current.fgMuted)
            }
        }
    }
    HorizontalDivider()
}

/** Big minus, the amount, big plus: 64dp each, so a wet thumb can't miss. The field takes the
 * number keypad for a count that's far from the last one. */
@Composable
internal fun QuantityStepper(text: String, onText: (String) -> Unit, unit: CountUnit, @StringRes label: Int, enabled: Boolean = true, onDone: () -> Unit = {}) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        FilledTonalIconButton(onClick = { onText(step(text, unit, up = false)) }, enabled = enabled, modifier = Modifier.size(64.dp)) {
            Icon(painterResource(R.drawable.lucide_minus), stringResource(R.string.count_less))
        }
        OutlinedTextField(
            text,
            onText,
            label = { Text(stringResource(label)) },
            suffix = { Text(unit.label) },
            singleLine = true,
            enabled = enabled,
            textStyle = MaterialTheme.typography.headlineSmall.copy(textAlign = TextAlign.End),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal, imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { onDone() }),
            modifier = Modifier.weight(1f),
        )
        FilledTonalIconButton(onClick = { onText(step(text, unit, up = true)) }, enabled = enabled, modifier = Modifier.size(64.dp)) {
            Icon(painterResource(R.drawable.lucide_plus), stringResource(R.string.count_more))
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun EditorSheet(onDismiss: () -> Unit, content: @Composable () -> Unit) {
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true), containerColor = MaterialTheme.colorScheme.surface) {
        Column(
            Modifier.verticalScroll(rememberScrollState()).imePadding().padding(start = 20.dp, end = 20.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) { content() }
    }
}

@Composable
private fun CountEditor(item: StockItem, onSave: (String) -> Unit, onWaste: () -> Unit, onDismiss: () -> Unit, onEditLimits: (() -> Unit)?) {
    val unit = CountUnit.of(item.baseUnit)
    val expected = item.onHand?.let { unit.fromBase(it) }
    // Starts at what's expected, so a shelf that matches is one tap, and a near miss two or three.
    // A negative estimate is not offered as the answer: the field starts empty for a real count.
    var text by rememberSaveable(item.ingredientId) { mutableStateOf(expected?.takeIf { it.signum() >= 0 }?.let(::plain).orEmpty()) }
    val counted = parseAmount(text)
    val save = { if (counted != null) onSave(text) }
    EditorSheet(onDismiss) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(item.name, style = MaterialTheme.typography.titleLarge, modifier = Modifier.semantics { heading() })
            Text(
                listOfNotNull(
                    if (item.needsCount) stringResource(R.string.count_expected_estimate, shown(item.onHand!!, item.baseUnit))
                    else item.onHand?.let { stringResource(R.string.count_expected, shown(it, item.baseUnit)) } ?: stringResource(R.string.count_expected_none),
                    item.parLevel?.let { stringResource(R.string.count_par, shown(it, item.baseUnit)) },
                ).joinToString(" · "),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        QuantityStepper(text, { text = it }, unit, R.string.count_amount, onDone = save)
        DeltaPreview(counted, expected, unit)
        Button(onClick = save, enabled = counted != null, shape = RoundedCornerShape(12.dp), modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp)) {
            Text(stringResource(R.string.count_save))
        }
        OutlinedButton(onClick = onWaste, shape = RoundedCornerShape(12.dp), modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp)) {
            Icon(painterResource(R.drawable.lucide_trash), contentDescription = null, modifier = Modifier.padding(end = 8.dp))
            Text(stringResource(R.string.count_log_waste))
        }
        if (onEditLimits != null) {
            OutlinedButton(onClick = onEditLimits, shape = RoundedCornerShape(12.dp), modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp)) {
                Icon(painterResource(R.drawable.lucide_sliders_horizontal), contentDescription = null, modifier = Modifier.padding(end = 8.dp))
                Text(stringResource(R.string.edit_limits))
            }
        }
    }
}

/** What saving would change, before it's saved: the count against what the server expects. */
@Composable
private fun DeltaPreview(counted: BigDecimal?, expected: BigDecimal?, unit: CountUnit) {
    if (counted == null) return
    val tokens = LocalTokens.current
    val fg = MaterialTheme.colorScheme.onSurface
    val (icon, text, color: Color) = when {
        expected == null -> Triple(R.drawable.lucide_circle_dashed, stringResource(R.string.count_delta_first), tokens.fgMuted)
        counted > expected -> Triple(R.drawable.lucide_plus, stringResource(R.string.count_delta_more, "${plain(counted - expected)} ${unit.label}"), fg)
        counted < expected -> Triple(R.drawable.lucide_minus, stringResource(R.string.count_delta_less, "${plain(expected - counted)} ${unit.label}"), tokens.warn)
        else -> Triple(R.drawable.lucide_circle_check, stringResource(R.string.count_delta_same), tokens.ok)
    }
    Status(painterIcon(icon), text, color)
}

private val Reasons = listOf(
    "spoiled" to R.string.waste_reason_spoiled,
    "dropped" to R.string.waste_reason_dropped,
    "overcooked" to R.string.waste_reason_overcooked,
    "expired" to R.string.waste_reason_expired,
    "other" to R.string.waste_reason_other,
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun WasteEditor(
    draft: WasteDraft,
    items: List<StockItem>,
    onChange: ((WasteDraft) -> WasteDraft) -> Unit,
    onPhoto: () -> Unit,
    onSave: () -> Unit,
    onDismiss: () -> Unit,
) {
    val chosen = items.firstOrNull { it.ingredientId == draft.ingredientId }
    val unit = chosen?.let { CountUnit.of(it.baseUnit) } ?: CountUnit.Each
    EditorSheet(onDismiss) {
        Text(stringResource(R.string.waste_title), style = MaterialTheme.typography.titleLarge, modifier = Modifier.semantics { heading() })
        StockPicker(chosen, items) { id -> onChange { it.copy(ingredientId = id) } }
        QuantityStepper(draft.quantity, { q -> onChange { it.copy(quantity = q) } }, unit, R.string.waste_quantity, enabled = chosen != null)
        Text(stringResource(R.string.waste_reason), style = MaterialTheme.typography.titleSmall)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            for ((reason, label) in Reasons) {
                FilterChip(
                    draft.reason == reason,
                    onClick = { onChange { it.copy(reason = reason) } },
                    label = { Text(stringResource(label)) },
                    colors = FilterChipDefaults.filterChipColors(
                        selectedContainerColor = MaterialTheme.colorScheme.primary,
                        selectedLabelColor = MaterialTheme.colorScheme.onPrimary,
                    ),
                    modifier = Modifier.heightIn(min = 48.dp),
                )
            }
        }
        val needsNote = draft.reason == "other" && draft.note.isBlank()
        OutlinedTextField(
            draft.note,
            { n -> onChange { it.copy(note = n.take(500)) } },
            label = { Text(stringResource(R.string.waste_note)) },
            supportingText = if (needsNote) ({ Text(stringResource(R.string.waste_note_needed)) }) else null,
            isError = needsNote,
            modifier = Modifier.fillMaxWidth(),
        )
        PhotoField(draft.photo, onTake = onPhoto, onRemove = { onChange { d -> d.photo?.delete(); d.copy(photo = null) } })
        Button(onClick = onSave, enabled = draft.ready, shape = RoundedCornerShape(12.dp), modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp)) {
            Text(stringResource(R.string.waste_save))
        }
    }
}

@Composable
private fun PhotoField(photo: File?, onTake: () -> Unit, onRemove: () -> Unit) {
    if (photo == null) {
        OutlinedButton(onClick = onTake, shape = RoundedCornerShape(12.dp), modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp)) {
            Icon(painterResource(R.drawable.lucide_camera), contentDescription = null, modifier = Modifier.padding(end = 8.dp))
            Text(stringResource(R.string.waste_photo_add))
        }
        return
    }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        AsyncImage(
            photo,
            contentDescription = stringResource(R.string.waste_photo),
            contentScale = ContentScale.Crop,
            modifier = Modifier.size(88.dp).clip(RoundedCornerShape(12.dp)).background(LocalTokens.current.surfaceSunken),
        )
        Column {
            TextButton(onClick = onTake, modifier = Modifier.heightIn(min = 48.dp)) { Text(stringResource(R.string.waste_photo_retake)) }
            TextButton(onClick = onRemove, modifier = Modifier.heightIn(min = 48.dp)) { Text(stringResource(R.string.waste_photo_remove)) }
        }
    }
}

/** Type to narrow the list: a kitchen stocks a hundred-odd ingredients. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun StockPicker(chosen: StockItem?, items: List<StockItem>, onChoose: (String) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    var query by remember(chosen?.ingredientId) { mutableStateOf(chosen?.name.orEmpty()) }
    val shown = if (query == chosen?.name) items else items.filter { it.name.contains(query.trim(), ignoreCase = true) }
    ExposedDropdownMenuBox(expanded, onExpandedChange = { expanded = it }) {
        OutlinedTextField(
            query,
            { query = it; expanded = true },
            label = { Text(stringResource(R.string.waste_what)) },
            placeholder = { Text(stringResource(R.string.waste_choose)) },
            singleLine = true,
            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded) },
            modifier = Modifier.fillMaxWidth().menuAnchor(ExposedDropdownMenuAnchorType.PrimaryEditable),
        )
        ExposedDropdownMenu(expanded, onDismissRequest = { expanded = false }) {
            for (i in shown) {
                DropdownMenuItem(
                    text = { Text(i.name) },
                    onClick = { expanded = false; onChoose(i.ingredientId) },
                    modifier = Modifier.heightIn(min = 48.dp),
                )
            }
        }
    }
}

/** A full-screen camera for one photo (waste, photo proof), sharing Scan's viewfinder and
 * shutter. The photo goes to [onPhoto] as a cache file; Back leaves without one. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CaptureScreen(@StringRes title: Int, onPhoto: (File) -> Unit, onBack: () -> Unit) {
    val camera = rememberCamera()
    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val failed = stringResource(R.string.scan_capture_failed)
    val take = { camera.take(onSaved = onPhoto, onError = { scope.launch { snackbar.showSnackbar(failed) } }) }
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(title)) },
                navigationIcon = { IconButton(onClick = onBack) { Icon(painterResource(R.drawable.lucide_arrow_left), stringResource(R.string.back)) } },
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        BoxWithConstraints(Modifier.padding(padding).fillMaxSize()) {
            if (maxWidth > maxHeight) {
                Row(Modifier.fillMaxSize().padding(16.dp), horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.CenterVertically) {
                    CameraFinder(camera, Modifier.weight(1f).fillMaxSize(), invoices = false)
                    Shutter(camera, onClick = take, invoices = false)
                }
            } else {
                Column(Modifier.fillMaxSize().padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    CameraFinder(camera, Modifier.weight(1f).fillMaxWidth(), invoices = false)
                    Text(stringResource(R.string.capture_hint), color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Row(Modifier.padding(bottom = 16.dp)) { Shutter(camera, onClick = take, invoices = false) }
                }
            }
        }
    }
}
