package dev.dineos.app.ui

import androidx.annotation.DrawableRes
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuAnchorType
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import dev.dineos.api.model.IngredientOut
import dev.dineos.api.model.ReceiptLineOut
import dev.dineos.app.R
import dev.dineos.app.ui.theme.LocalTokens
import java.math.BigDecimal
import java.math.RoundingMode
import java.text.NumberFormat
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.Locale

private val Amount = NumberFormat.getNumberInstance(Locale.US).apply { maximumFractionDigits = 3 }

/** "22680" -> "22,680"; "1.500" -> "1.5". Quantities arrive as decimal strings and stay exact. */
private fun amount(text: String?): String = text?.toBigDecimalOrNull()?.let { Amount.format(it) } ?: text.orEmpty()

private fun percent(confidence: String) =
    ((confidence.toBigDecimalOrNull() ?: BigDecimal.ZERO) * BigDecimal(100)).setScale(0, RoundingMode.HALF_UP).toInt()

@Composable
private fun lucide(@DrawableRes id: Int) = ImageVector.vectorResource(id)

/** The signature screen: the photo above, lines below, least sure first. Owner on the floor
 * accepts the clean lines in one tap and spends their attention only where the model was unsure. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ReviewScreen(vm: ReviewViewModel, receiptId: String, onBack: () -> Unit, onScanNext: () -> Unit) {
    val screen by vm.screen.collectAsStateWithLifecycle()
    LaunchedEffect(receiptId) { vm.open(receiptId) }
    // A phone on its side is too short for a pinned save bar: it scrolls with the lines instead.
    val short = with(LocalDensity.current) { LocalWindowInfo.current.containerSize.height.toDp() } < 480.dp
    val photoSkeleton = if (short) 160.dp else 220.dp
    val saveBar = (screen as? ReviewScreen.Ready)?.takeIf { it.state.editable }?.let { ready -> @Composable { SaveBar(ready, vm::save) } }
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.review_title)) },
                navigationIcon = { IconButton(onClick = onBack) { Icon(painterResource(R.drawable.lucide_arrow_left), stringResource(R.string.back)) } },
            )
        },
        bottomBar = { if (!short) saveBar?.invoke() },
    ) { padding ->
        Box(Modifier.padding(padding).fillMaxSize()) {
            when (val s = screen) {
                // The review's own shape (photo, then lines) while it loads, so the photo and the
                // first line land where the eye already is.
                ReviewScreen.Loading -> Column(Modifier.fillMaxSize()) {
                    Box(Modifier.padding(16.dp).fillMaxWidth().height(photoSkeleton).clip(RoundedCornerShape(12.dp)).background(MaterialTheme.colorScheme.surfaceVariant))
                    SkeletonRows(4)
                }
                ReviewScreen.Unavailable -> Centered {
                    Status(lucide(R.drawable.lucide_cloud_off), stringResource(R.string.review_unavailable), LocalTokens.current.warn)
                    SecondaryButton(stringResource(R.string.review_retry), onClick = vm::retry)
                }
                is ReviewScreen.Saved -> Centered {
                    Icon(lucide(R.drawable.lucide_circle_check), contentDescription = null, tint = LocalTokens.current.ok, modifier = Modifier.size(40.dp))
                    Text(stringResource(R.string.review_saved_title), style = MaterialTheme.typography.titleLarge, modifier = Modifier.semantics { heading() })
                    Text(pluralStringResource(R.plurals.review_saved_body, s.prices, s.prices), textAlign = TextAlign.Center, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Button(onClick = onScanNext, modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp)) { Text(stringResource(R.string.review_scan_next)) }
                    SecondaryButton(stringResource(R.string.review_back_to_list), onClick = onBack, modifier = Modifier.fillMaxWidth())
                }
                is ReviewScreen.Ready -> ReviewBody(s.state, vm, footer = if (short) saveBar else null, photoHeight = if (short) 160.dp else 220.dp)
            }
        }
    }
}

@Composable
private fun Centered(content: @Composable () -> Unit) {
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
    ) { content() }
}

@Composable
private fun ReviewBody(state: ReviewState, vm: ReviewViewModel, footer: (@Composable () -> Unit)?, photoHeight: Dp) {
    // Saved across rotation: which line's editor is open, and whether the photo is.
    var editing by rememberSaveable { mutableStateOf<String?>(null) }
    var photo by rememberSaveable { mutableStateOf(false) }
    val row = @Composable { line: ReceiptLineOut -> LineRow(state, line, onOpen = if (state.editable) ({ editing = line.id.toString() }) else null) }

    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 24.dp)) {
        item(key = "photo") { Photo(state, photoHeight, onOpen = { photo = true }) }
        item(key = "header") { Header(state, vm) }
        if (state.check.isNotEmpty()) {
            item(key = "check-title") {
                SectionTitle(stringResource(R.string.review_check), pluralStringResource(R.plurals.review_check_count, state.check.size, state.check.size))
            }
            items(state.check, key = { it.id.toString() }) { row(it) }
        }
        if (state.fine.isNotEmpty()) {
            item(key = "fine-title") {
                SectionTitle(stringResource(R.string.review_fine), "${state.fine.size}") {
                    if (state.editable && state.acceptable.isNotEmpty()) {
                        OutlinedButton(onClick = vm::acceptAll, modifier = Modifier.heightIn(min = 48.dp)) {
                            Text(stringResource(R.string.review_accept_all, state.acceptable.size))
                        }
                    }
                }
            }
            items(state.fine, key = { it.id.toString() }) { row(it) }
        }
        if (footer != null) item(key = "save") { footer() }
    }

    editing?.let { id ->
        val line = state.receipt.lines.firstOrNull { it.id.toString() == id }
        if (line == null) editing = null
        else LineEditor(line, state.decisions[id] ?: state.autos[id], state.ingredients, onSave = { vm.decide(id, it); editing = null }, onDismiss = { editing = null })
    }
    if (photo) PhotoViewer(state.receipt.photoUrl, onDismiss = { photo = false })
}

@Composable
private fun Photo(state: ReviewState, height: Dp, onOpen: () -> Unit) {
    val label = stringResource(R.string.review_photo, state.receipt.supplierName ?: stringResource(R.string.receipt_unnamed))
    Box(
        Modifier
            .padding(start = 20.dp, end = 20.dp, top = 4.dp, bottom = 12.dp)
            .fillMaxWidth()
            .height(height)
            .clip(RoundedCornerShape(12.dp))
            .border(1.dp, LocalTokens.current.line, RoundedCornerShape(12.dp))
            .background(LocalTokens.current.surfaceSunken)
            .clickable(role = Role.Button, onClickLabel = stringResource(R.string.review_photo_open), onClick = onOpen),
    ) {
        AsyncImage(state.receipt.photoUrl, contentDescription = label, contentScale = ContentScale.Fit, alignment = Alignment.TopCenter, modifier = Modifier.fillMaxSize())
        Icon(
            lucide(R.drawable.lucide_zoom_in),
            contentDescription = null,
            modifier = Modifier.align(Alignment.BottomEnd).padding(8.dp).clip(RoundedCornerShape(8.dp)).background(MaterialTheme.colorScheme.surface).padding(6.dp),
        )
    }
}

/** Full screen, pinch to zoom: small print on a long receipt needs it. */
@Composable
private fun PhotoViewer(url: String, onDismiss: () -> Unit) {
    var scale by remember { mutableFloatStateOf(1f) }
    var offset by remember { mutableStateOf(Offset.Zero) }
    val zoom = rememberTransformableState { factor, pan, _ ->
        scale = (scale * factor).coerceIn(1f, 6f)
        offset = if (scale == 1f) Offset.Zero else offset + pan
    }
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Box(Modifier.fillMaxSize().background(Color.Black)) {
            AsyncImage(
                url,
                contentDescription = null,
                contentScale = ContentScale.Fit,
                modifier = Modifier
                    .fillMaxSize()
                    .transformable(zoom)
                    .graphicsLayer {
                        scaleX = scale
                        scaleY = scale
                        translationX = offset.x
                        translationY = offset.y
                    },
            )
            IconButton(onClick = onDismiss, modifier = Modifier.align(Alignment.TopStart).statusBarsPadding().padding(8.dp).background(Color.White, RoundedCornerShape(50))) {
                Icon(painterResource(R.drawable.lucide_arrow_left), stringResource(R.string.review_photo_close), tint = Color.Black)
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun Header(state: ReviewState, vm: ReviewViewModel) {
    val tokens = LocalTokens.current
    var picking by rememberSaveable { mutableStateOf(false) }
    Column(Modifier.padding(horizontal = 20.dp).padding(bottom = 8.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (!state.editable) Status(lucide(R.drawable.lucide_circle_check), stringResource(R.string.review_read_only), tokens.ok)
        OutlinedTextField(
            state.supplier,
            vm::setSupplier,
            label = { Text(stringResource(R.string.review_supplier)) },
            readOnly = !state.editable,
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            OutlinedTextField(
                state.date.ifEmpty { stringResource(R.string.review_date_none) },
                {},
                label = { Text(stringResource(R.string.review_date)) },
                readOnly = true,
                singleLine = true,
                trailingIcon = {
                    if (state.editable) IconButton(onClick = { picking = true }) { Icon(painterResource(R.drawable.lucide_calendar_days), stringResource(R.string.review_date)) }
                },
                modifier = Modifier.weight(1f),
            )
            OutlinedTextField(
                state.total,
                vm::setTotal,
                label = { Text(stringResource(R.string.review_total)) },
                readOnly = !state.editable,
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                modifier = Modifier.weight(1f),
            )
        }
        // The cheapest check there is: do the lines add up to what the receipt says?
        val sum = state.linesSum
        if (state.totalCents == sum) Status(lucide(R.drawable.lucide_circle_check), stringResource(R.string.review_sum_ok), tokens.ok)
        else Status(lucide(R.drawable.lucide_triangle_alert), stringResource(R.string.review_sum_off, money(sum.toLong())), tokens.warn)
    }
    if (picking) {
        val utc = { d: LocalDate -> d.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli() }
        val picker = rememberDatePickerState(initialSelectedDateMillis = runCatching { utc(LocalDate.parse(state.date)) }.getOrNull())
        DatePickerDialog(
            onDismissRequest = { picking = false },
            confirmButton = {
                TextButton(onClick = {
                    picker.selectedDateMillis?.let { vm.setDate(Instant.ofEpochMilli(it).atZone(ZoneOffset.UTC).toLocalDate().toString()) }
                    picking = false
                }) { Text(stringResource(R.string.orders_pick_confirm)) }
            },
            dismissButton = { TextButton(onClick = { picking = false }) { Text(stringResource(R.string.cancel)) } },
        ) { DatePicker(picker) }
    }
}

@Composable
private fun SectionTitle(title: String, count: String, action: @Composable () -> Unit = {}) {
    Row(
        Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, top = 20.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(Modifier.weight(1f).semantics(mergeDescendants = true) { heading() }, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Text(count, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        action()
    }
    HorizontalDivider()
}

/** One line. A low-confidence line not yet decided gets a warning border and tint, with
 * "Review" in words beside the icon; its confidence % is always shown. */
@Composable
private fun LineRow(state: ReviewState, line: ReceiptLineOut, onOpen: (() -> Unit)?) {
    val tokens = LocalTokens.current
    val id = line.id.toString()
    val decided = state.decisions[id]
    val auto = state.autos[id]
    // A saved receipt has nothing left to review: its lines show what they were saved as.
    val flagged = state.editable && line.needsReview && decided == null
    val pct = percent(line.confidence)
    val shape = RoundedCornerShape(12.dp)
    Column(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 4.dp)
            .clip(shape)
            .then(if (flagged) Modifier.background(tokens.warnBg).border(1.dp, tokens.warn, shape) else Modifier)
            .then(if (onOpen != null) Modifier.clickable(role = Role.Button, onClick = onOpen) else Modifier)
            .heightIn(min = 64.dp)
            .padding(horizontal = 8.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(decided?.description ?: line.description, style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
            Text(money((decided?.lineTotalCents ?: line.lineTotalCents).toLong()), style = MaterialTheme.typography.titleMedium)
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text("${amount(decided?.quantity ?: line.quantity)} ${decided?.unit ?: line.unit}", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                when {
                    !state.editable -> Status(
                        lucide(R.drawable.lucide_circle_check),
                        state.ingredient(line.ingredientId?.toString())?.name ?: stringResource(R.string.review_not_ingredient),
                        tokens.ok,
                    )
                    decided != null -> {
                        val ing = state.ingredient(decided.ingredientId)
                        Status(
                            lucide(R.drawable.lucide_circle_check),
                            if (ing == null) stringResource(R.string.review_not_ingredient) else stringResource(R.string.review_decided, ing.name, amount(decided.baseQty), ing.baseUnit.value),
                            tokens.ok,
                        )
                    }
                    flagged -> Status(lucide(R.drawable.lucide_triangle_alert), stringResource(R.string.review_flag), tokens.warn)
                    auto != null -> {
                        val ing = state.ingredient(auto.ingredientId)
                        Text(
                            stringResource(R.string.review_reads_as, ing?.name.orEmpty(), amount(auto.baseQty), ing?.baseUnit?.value.orEmpty()),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    else -> Status(lucide(R.drawable.lucide_circle_dashed), stringResource(R.string.review_what_is_it), tokens.fgMuted)
                }
            }
            val label = stringResource(R.string.review_confidence_label, pct)
            Text(
                stringResource(R.string.review_confidence, pct),
                style = MaterialTheme.typography.labelLarge,
                color = if (line.needsReview) tokens.warn else tokens.fgMuted,
                modifier = Modifier.semantics { this.contentDescription = label },
            )
        }
    }
}

@Composable
private fun SaveBar(ready: ReviewScreen.Ready, onSave: () -> Unit) {
    val state = ready.state
    val tokens = LocalTokens.current
    Surface(color = MaterialTheme.colorScheme.surface) {
        Column {
            HorizontalDivider()
            Column(Modifier.navigationBarsPadding().padding(horizontal = 20.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                ready.problem?.let { problem ->
                    val text = when (problem) {
                        SaveProblem.BadTotal -> stringResource(R.string.review_bad_total)
                        SaveProblem.Offline -> stringResource(R.string.review_offline)
                        SaveProblem.Changed -> stringResource(R.string.review_changed)
                        SaveProblem.Rejected -> ready.detail ?: stringResource(R.string.review_rejected)
                    }
                    Status(lucide(R.drawable.lucide_circle_alert), text, tokens.danger, Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                }
                val total = state.receipt.lines.size
                Text(
                    pluralStringResource(R.plurals.review_progress, total, total - state.undecided, total),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                )
                Button(onClick = onSave, enabled = state.undecided == 0 && !ready.saving, modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp)) {
                    Text(
                        when {
                            ready.saving -> stringResource(R.string.review_saving)
                            state.undecided > 0 -> pluralStringResource(R.plurals.review_decide_more, state.undecided, state.undecided)
                            else -> pluralStringResource(R.plurals.review_save, state.prices, state.prices)
                        },
                    )
                }
            }
        }
    }
}

private const val NOT_INGREDIENT = "none"

/** One line: fix what the model misread, then say what it is. A bottom sheet, so the receipt
 * stays in view above it and Back closes it. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun LineEditor(line: ReceiptLineOut, start: Decision?, ingredients: List<IngredientOut>, onSave: (Decision) -> Unit, onDismiss: () -> Unit) {
    var description by rememberSaveable { mutableStateOf(start?.description ?: line.description) }
    var quantity by rememberSaveable { mutableStateOf(start?.quantity ?: line.quantity) }
    var unit by rememberSaveable { mutableStateOf(start?.unit ?: line.unit) }
    var total by rememberSaveable { mutableStateOf(BigDecimal.valueOf((start?.lineTotalCents ?: line.lineTotalCents).toLong(), 2).toPlainString()) }
    var what by rememberSaveable { mutableStateOf(if (start == null) "" else start.ingredientId ?: NOT_INGREDIENT) }
    var baseQty by rememberSaveable { mutableStateOf(start?.baseQty.orEmpty()) }
    var error by rememberSaveable { mutableStateOf<String?>(null) }
    val ingredient = ingredients.firstOrNull { it.id.toString() == what }

    val needChoice = stringResource(R.string.line_need_choice)
    val needFields = stringResource(R.string.line_need_fields)
    val needBase = ingredient?.let { stringResource(R.string.line_need_base, it.baseUnit.value, it.name) }

    fun choose(id: String) {
        what = id
        val picked = ingredients.firstOrNull { it.id.toString() == id }
        baseQty = picked?.let { toBase(quantity, unit, it.baseUnit.value)?.toPlainString() }.orEmpty()
    }

    fun save() {
        val cents = parseCents(total)
        val qty = quantity.trim().toBigDecimalOrNull()
        val base = baseQty.trim().toBigDecimalOrNull()
        error = when {
            description.isBlank() || unit.isBlank() || qty == null || qty.signum() <= 0 || cents == null -> needFields
            what.isEmpty() -> needChoice
            ingredient != null && (base == null || base.signum() <= 0) -> needBase
            else -> null
        }
        if (error != null) return
        onSave(Decision(ingredient?.id?.toString(), description.trim(), qty!!.toPlainString(), unit.trim(), cents!!, if (ingredient != null) base!!.toPlainString() else null))
    }

    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true), containerColor = MaterialTheme.colorScheme.surface) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).imePadding().padding(start = 20.dp, end = 20.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.line_title), style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f).semantics { heading() })
                Text(stringResource(R.string.review_confidence_label, percent(line.confidence)), style = MaterialTheme.typography.bodyMedium, color = if (line.needsReview) LocalTokens.current.warn else MaterialTheme.colorScheme.onSurfaceVariant)
            }
            OutlinedTextField(description, { description = it }, label = { Text(stringResource(R.string.line_description)) }, modifier = Modifier.fillMaxWidth())
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(quantity, { quantity = it }, label = { Text(stringResource(R.string.line_quantity)) }, singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal), modifier = Modifier.weight(1f))
                OutlinedTextField(unit, { unit = it }, label = { Text(stringResource(R.string.line_unit)) }, singleLine = true, modifier = Modifier.weight(1f))
            }
            OutlinedTextField(total, { total = it }, label = { Text(stringResource(R.string.line_total)) }, singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal), modifier = Modifier.fillMaxWidth())
            IngredientPicker(what, ingredients, ::choose)
            if (ingredient != null) {
                OutlinedTextField(
                    baseQty,
                    { baseQty = it },
                    label = { Text(stringResource(R.string.line_base_qty, ingredient.name, ingredient.baseUnit.value)) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    supportingText = {
                        val base = baseQty.toBigDecimalOrNull()
                        val cents = parseCents(total)
                        Text(
                            if (base != null && base.signum() > 0 && cents != null) stringResource(R.string.line_base_help_rate, amount(baseQty), ingredient.baseUnit.value, money(cents.toLong()))
                            else stringResource(R.string.line_base_help_case, unit, ingredient.baseUnit.value),
                        )
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            error?.let { Status(lucide(R.drawable.lucide_circle_alert), it, LocalTokens.current.danger, Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
            Button(onClick = ::save, modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp)) { Text(stringResource(R.string.line_save)) }
        }
    }
}

/** Type to narrow the list: a restaurant has a hundred-odd ingredients. "Not an ingredient"
 * (napkins, cleaning supplies) is always first. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun IngredientPicker(what: String, ingredients: List<IngredientOut>, onChoose: (String) -> Unit) {
    val none = stringResource(R.string.review_not_ingredient)
    val chosenName = if (what == NOT_INGREDIENT) none else ingredients.firstOrNull { it.id.toString() == what }?.name.orEmpty()
    var expanded by remember { mutableStateOf(false) }
    var query by remember(what) { mutableStateOf(chosenName) }
    val shown = if (query == chosenName) ingredients else ingredients.filter { it.name.contains(query.trim(), ignoreCase = true) }
    ExposedDropdownMenuBox(expanded, onExpandedChange = { expanded = it }) {
        OutlinedTextField(
            query,
            { query = it; expanded = true },
            label = { Text(stringResource(R.string.line_what)) },
            placeholder = { Text(stringResource(R.string.line_choose)) },
            singleLine = true,
            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded) },
            modifier = Modifier.fillMaxWidth().menuAnchor(ExposedDropdownMenuAnchorType.PrimaryEditable),
        )
        ExposedDropdownMenu(expanded, onDismissRequest = { expanded = false }) {
            DropdownMenuItem(text = { Text(none) }, onClick = { expanded = false; onChoose(NOT_INGREDIENT) }, modifier = Modifier.heightIn(min = 48.dp))
            for (i in shown) {
                DropdownMenuItem(
                    text = { Text("${i.name} (${i.baseUnit.value})") },
                    onClick = { expanded = false; onChoose(i.id.toString()) },
                    modifier = Modifier.heightIn(min = 48.dp),
                )
            }
        }
    }
}
