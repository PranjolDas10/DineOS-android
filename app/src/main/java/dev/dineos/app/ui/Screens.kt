package dev.dineos.app.ui

import androidx.compose.foundation.clickable
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.TextButton
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.activity.compose.ReportDrawnWhen
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import android.Manifest
import dev.dineos.app.push.Notifications
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.autofill.ContentType
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.vectorResource
import androidx.compose.material3.IconButton
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentType
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.foundation.layout.height
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.sp
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.dineos.app.R
import dev.dineos.app.data.ItemRow
import dev.dineos.app.ui.theme.LocalTokens
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

private val Clock = DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT)

@Composable
fun LoginScreen(vm: LoginViewModel) {
    // A Surface, not a background modifier: the Surface is what sets the content color, and
    // without one every unstyled Text here keeps Compose's default black, invisible in the dark
    // theme.
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        // Centered while the form fits, scrollable when it doesn't (keyboard up, large font,
        // landscape): the viewport height is the scrolling column's minimum height, so the
        // weighted spacers still have space to share. safeDrawing is the union of the system
        // bars, the display cutout and the keyboard, which is why imePadding adds nothing today;
        // it stays as the guarantee that the keyboard can never cover the fields.
        BoxWithConstraints(Modifier.windowInsetsPadding(WindowInsets.safeDrawing).imePadding()) {
            Column(
                Modifier
                    .verticalScroll(rememberScrollState())
                    .heightIn(min = maxHeight)
                    .padding(24.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Spacer(Modifier.weight(1f))
                Text(stringResource(R.string.app_name), style = MaterialTheme.typography.headlineMedium, modifier = Modifier.semantics { heading() })
                Text(stringResource(R.string.login_intro), color = MaterialTheme.colorScheme.onSurfaceVariant)
                OutlinedTextField(
                    value = vm.email,
                    onValueChange = { vm.email = it },
                    label = { Text(stringResource(R.string.login_email)) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email, imeAction = ImeAction.Next),
                    // Lets the password manager fill both fields.
                    modifier = Modifier.fillMaxWidth().semantics { contentType = ContentType.EmailAddress },
                )
                OutlinedTextField(
                    value = vm.password,
                    onValueChange = { vm.password = it },
                    label = { Text(stringResource(R.string.login_password)) },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { vm.signIn() }),
                    modifier = Modifier.fillMaxWidth().semantics { contentType = ContentType.Password },
                )
                vm.error?.let {
                    // Assertive: a failed sign-in interrupts whatever the screen reader was saying.
                    Status(
                        Icons.Rounded.Warning,
                        stringResource(it),
                        MaterialTheme.colorScheme.error,
                        Modifier.semantics { liveRegion = LiveRegionMode.Assertive },
                    )
                }
                Button(
                    onClick = vm::signIn,
                    enabled = vm.canSignIn,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
                ) {
                    Text(stringResource(if (vm.busy) R.string.login_busy else R.string.login_submit))
                }
                TextButton(onClick = vm::openReset, modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp)) {
                    Text(stringResource(R.string.reset_link))
                }
                Spacer(Modifier.weight(1f))
            }
        }
    }
    if (vm.resetOpen) ResetDialog(vm)
}

/** Asks for the reset link. The server mails it to the dashboard's reset page and answers the
 * same whether or not the address has an account, so the confirmation promises nothing more. */
@Composable
private fun ResetDialog(vm: LoginViewModel) {
    AlertDialog(
        onDismissRequest = vm::closeReset,
        title = { Text(stringResource(R.string.reset_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (!vm.resetSent) {
                    Text(stringResource(R.string.reset_body))
                    OutlinedTextField(
                        value = vm.resetEmail,
                        onValueChange = { vm.resetEmail = it },
                        label = { Text(stringResource(R.string.login_email)) },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email, imeAction = ImeAction.Send),
                        keyboardActions = KeyboardActions(onSend = { vm.requestReset() }),
                        modifier = Modifier.fillMaxWidth().semantics { contentType = ContentType.EmailAddress },
                    )
                }
                vm.resetNote?.let {
                    val ok = vm.resetSent
                    Status(
                        if (ok) Icons.Rounded.CheckCircle else Icons.Rounded.Warning,
                        stringResource(it),
                        if (ok) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.error,
                        Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    )
                }
            }
        },
        confirmButton = {
            if (vm.resetSent) TextButton(onClick = vm::closeReset) { Text(stringResource(R.string.reset_done)) }
            else TextButton(onClick = vm::requestReset, enabled = vm.canRequestReset, modifier = Modifier.heightIn(min = 56.dp)) {
                Text(stringResource(if (vm.resetBusy) R.string.reset_busy else R.string.reset_send))
            }
        },
        dismissButton = if (vm.resetSent) null else ({ TextButton(onClick = vm::closeReset, modifier = Modifier.heightIn(min = 56.dp)) { Text(stringResource(R.string.cancel)) } }),
    )
}



/** An icon with its words: a state is never told by color alone. The icon is sized in sp, so at
 * a large font it grows with its words instead of shrinking to a speck beside them. */
@Composable
internal fun Status(
    icon: ImageVector,
    text: String,
    color: Color,
    modifier: Modifier = Modifier,
    maxLines: Int = Int.MAX_VALUE,
    onTextLayout: (TextLayoutResult) -> Unit = {},
) {
    val iconSize = with(LocalDensity.current) { 18.sp.toDp() }
    Row(modifier, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Icon(icon, contentDescription = null, tint = color, modifier = Modifier.size(iconSize))
        Text(text, color = color, style = MaterialTheme.typography.labelLarge, maxLines = maxLines, overflow = TextOverflow.Ellipsis, onTextLayout = onTextLayout)
    }
}

/** What a list looks like before its rows arrive: grey bars where the name and the detail will
 * be, so the page keeps its shape and nothing jumps when the data lands. Static on purpose: a
 * shimmer is motion that says nothing the bars don't. TalkBack hears "Loading". */
@Composable
internal fun SkeletonRows(rows: Int = 4, modifier: Modifier = Modifier) {
    val loading = stringResource(R.string.loading)
    val bar = MaterialTheme.colorScheme.surfaceVariant
    Column(modifier.fillMaxWidth().clearAndSetSemantics { contentDescription = loading }) {
        repeat(rows) { i ->
            Row(
                Modifier.fillMaxWidth().heightIn(min = 72.dp).padding(horizontal = 20.dp, vertical = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                // Uneven widths, so it reads as text and not as a row of buttons.
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Box(Modifier.fillMaxWidth(if (i % 2 == 0) 0.55f else 0.4f).height(14.dp).clip(RoundedCornerShape(4.dp)).background(bar))
                    Box(Modifier.fillMaxWidth(if (i % 2 == 0) 0.75f else 0.6f).height(10.dp).clip(RoundedCornerShape(4.dp)).background(bar))
                }
                Box(Modifier.width(56.dp).height(14.dp).clip(RoundedCornerShape(4.dp)).background(bar))
            }
            HorizontalDivider()
        }
    }
}

/** Record edits waiting on a person (see the merge screen), and how to get there. App-wide, like
 * the theme: every sync chip says so first, wherever it sits, because nothing else can settle
 * them. Provided by the shell. */
class Conflicts(val count: Int, val open: () -> Unit)

val LocalConflicts = compositionLocalOf { Conflicts(0) {} }

/** Ops the server refused for good, and how to get to the list where they are read and
 * discarded (the Sync status screen). Like [Conflicts], it is said first by every chip: a retry
 * can't settle it, only a person can. */
class Refused(val count: Int, val open: () -> Unit)

val LocalRefused = compositionLocalOf { Refused(0) {} }

/** The icon, words and color for a sync state; the Today chip and the More screen's sync row
 * say the same thing. A conflict wins over everything: it's the one state a retry can't fix. */
@Composable
internal fun syncStatus(sync: SyncState): Triple<ImageVector, String, Color> {
    val tokens = LocalTokens.current
    val conflicts = LocalConflicts.current.count
    if (conflicts > 0) return Triple(ImageVector.vectorResource(R.drawable.lucide_git_merge), pluralStringResource(R.plurals.sync_conflicts, conflicts, conflicts), tokens.warn)
    val refused = LocalRefused.current.count
    if (refused > 0) return Triple(ImageVector.vectorResource(R.drawable.lucide_ban), pluralStringResource(R.plurals.sync_refused, refused, refused), tokens.warn)
    return when (sync) {
        SyncState.Synced -> Triple(Icons.Rounded.Check, stringResource(R.string.sync_synced), tokens.fgMuted)
        is SyncState.Pending -> Triple(Icons.Rounded.Refresh, pluralStringResource(R.plurals.sync_pending, sync.count, sync.count), tokens.fgMuted)
        is SyncState.Offline -> Triple(
            Icons.Rounded.Warning,
            if (sync.count == 0) stringResource(R.string.sync_offline) else pluralStringResource(R.plurals.sync_offline_pending, sync.count, sync.count),
            tokens.warn,
        )
    }
}

@Composable
internal fun SyncChip(sync: SyncState) {
    // All sent is the normal state, and a chip that says so on every screen is noise. The chip
    // appears when there is something to know: pending, offline, a conflict or a refusal. The
    // Sync screen under More still shows "Synced" and when.
    if (sync == SyncState.Synced && LocalConflicts.current.count == 0 && LocalRefused.current.count == 0) return
    val (icon, long, color) = syncStatus(sync)
    // The count is the point of the chip, so when the long form doesn't fit (a large font) the
    // chip says the short form rather than ellipsizing the number away. Measured, not guessed
    // from the font scale: "Offline" alone fits where "Offline · 12 pending" does not.
    val short = (sync as? SyncState.Offline)?.count?.takeIf { it > 0 && LocalConflicts.current.count == 0 && LocalRefused.current.count == 0 }
        ?.let { stringResource(R.string.sync_offline_pending_short, it) }
    var fits by remember(long) { mutableStateOf(true) }
    val text = if (fits || short == null) long else short
    val conflicts = LocalConflicts.current
    val refused = LocalRefused.current
    // Conflicts first, as in [syncStatus]: the chip is a button to whichever screen settles what it says.
    val action = when {
        conflicts.count > 0 -> conflicts.open
        refused.count > 0 -> refused.open
        else -> null
    }
    val label = stringResource(if (conflicts.count > 0) R.string.conflicts_resolve else R.string.refused_review)
    Status(
        icon,
        text,
        color,
        // Polite: the count changing is worth saying, but never over something else.
        // The cap keeps the longest state ("Offline, 12 unsent") from squeezing the title out of
        // the app bar at a large font scale.
        Modifier
            .semantics { liveRegion = LiveRegionMode.Polite }
            .padding(end = 12.dp)
            .widthIn(max = 240.dp)
            // A conflict or refused chip opens the screen that settles it; the others only report.
            .then(if (action != null) Modifier.minimumInteractiveComponentSize() else Modifier)
            .clip(CircleShape)
            .then(if (action != null) Modifier.clickable(onClickLabel = label, role = Role.Button, onClick = action) else Modifier)
            .background(if (action != null) LocalTokens.current.warnBg else MaterialTheme.colorScheme.surfaceVariant)
            .padding(horizontal = 12.dp, vertical = 6.dp),
        maxLines = 1,
        onTextLayout = { if (it.hasVisualOverflow && text == long) fits = false },
    )
}

/** Says so, once each time, when an entry was saved without the photo that came with it. */
@Composable
internal fun PhotoDroppedNote(events: Flow<Unit>, host: SnackbarHostState) {
    val text = stringResource(R.string.photo_dropped)
    LaunchedEffect(events) { events.collect { host.showSnackbar(text) } }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TodayScreen(vm: TodayViewModel, onProve: (ItemRow) -> Unit, onLowStock: () -> Unit, onReorder: (() -> Unit)? = null) {
    val ui by vm.ui.collectAsStateWithLifecycle()
    // Refresh whenever the screen appears (also after signing in again), not once per ViewModel.
    LaunchedEffect(Unit) { vm.refresh() }
    // Startup is over when the first useful thing is on screen: the list (from the phone's copy)
    // or, with nothing cached yet, the end of the first load. Tells the system and the startup
    // benchmark ("Fully drawn" in logcat), which is how this is measured.
    ReportDrawnWhen { ui.runs.isNotEmpty() || !ui.refreshing }
    val snackbar = remember { SnackbarHostState() }
    PhotoDroppedNote(vm.photoDropped, snackbar)
    val haptics = rememberHaptics()
    val scope = rememberCoroutineScope()
    val ticked = stringResource(R.string.tick_done)
    val undo = stringResource(R.string.undo)
    // A tick records a food-safety fact, so a slip must be one tap to take back: the snackbar
    // stays up for the full duration, replaced (not queued) by the next tick.
    val onToggle = { row: ItemRow ->
        vm.toggle(row)
        haptics.confirm()
        if (!row.checked) scope.launch {
            snackbar.currentSnackbarData?.dismiss()
            if (snackbar.showSnackbar(ticked.format(row.label), undo, duration = SnackbarDuration.Short) == SnackbarResult.ActionPerformed) {
                vm.setChecked(row, false)
                haptics.confirm()
            }
        }
        Unit
    }
    val context = LocalContext.current
    var askAlerts by remember { mutableStateOf(Notifications.shouldAsk(context)) }
    // Granted or refused, the question is answered: both close the prompt for good.
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { Notifications.markAsked(context); askAlerts = false }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.today_title)) },
                actions = { SyncChip(ui.sync) },
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        PullToRefreshBox(isRefreshing = ui.refreshing, onRefresh = vm::refresh, modifier = Modifier.padding(padding).fillMaxSize()) {
            LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 24.dp)) {
                // First, not after the checklist as on the website cover: a real closing list is nine
                // lines, which pushes anything below it off the first screen, and an alert nobody
                // sees isn't one. Shifts are reference, so they follow the checklist.
                lowStockCard(ui.lowStock, onLowStock, onReorder)
                notifyPrompt(
                    show = askAlerts && ui.runs.isNotEmpty(),
                    onYes = { permission.launch(Manifest.permission.POST_NOTIFICATIONS) },
                    onNo = { Notifications.markAsked(context); askAlerts = false },
                )
                // First load with nothing saved yet: the checklist's shape, not a blank page.
                if (ui.runs.isEmpty() && ui.refreshing) item(key = "skeleton") { SkeletonRows(5) }
                if (ui.runs.isEmpty() && !ui.refreshing) {
                    item {
                        Column(Modifier.fillMaxWidth().padding(24.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(stringResource(R.string.today_empty_title), style = MaterialTheme.typography.titleMedium)
                            Text(
                                stringResource(if (ui.sync is SyncState.Offline) R.string.today_empty_offline else R.string.today_empty_body),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
                for (run in ui.runs) {
                    item(key = run.id) { RunHeader(run) }
                    items(run.items, key = { "${it.runId} ${it.itemId}" }) { row -> ItemLine(row, onToggle = { onToggle(row) }, onProve = { onProve(row) }) }
                }
                shiftsSection(ui.shifts, loaded = !ui.refreshing && ui.shiftsKnown, mineOnly = ui.mineOnly)
            }
        }
    }
}

@Composable
private fun RunHeader(run: RunUi) {
    val tokens = LocalTokens.current
    val due = Clock.format(run.dueAt.atZone(ZoneId.systemDefault()))
    Column(Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, top = 20.dp, bottom = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(run.name, style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f).semantics { heading() })
            Text(stringResource(R.string.run_progress, run.done, run.items.size), style = MaterialTheme.typography.titleLarge)
        }
        LinearProgressIndicator(
            progress = { if (run.items.isEmpty()) 0f else run.done.toFloat() / run.items.size },
            color = if (run.complete) tokens.ok else MaterialTheme.colorScheme.primary,
            trackColor = MaterialTheme.colorScheme.surfaceVariant,
            drawStopIndicator = {},
            modifier = Modifier.fillMaxWidth(),
        )
        when {
            run.complete -> Status(Icons.Rounded.CheckCircle, stringResource(R.string.run_complete), tokens.ok)
            run.overdue -> Status(Icons.Rounded.Warning, stringResource(R.string.run_overdue, due), tokens.warn)
            else -> Text(stringResource(R.string.run_due, due), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.labelLarge)
        }
    }
    HorizontalDivider()
}

/** "Priya · 21:42" under a ticked item; just the time while my own tick hasn't synced (no name
 * yet), nothing for an item nobody has ticked. */
@Composable
private fun checkedLine(row: ItemRow): String? {
    if (!row.checked) return null
    val at = row.checkedAt?.let { runCatching { Clock.format(Instant.parse(it).atZone(ZoneId.systemDefault())) }.getOrNull() }
    val by = row.checkedBy?.takeIf { it.isNotBlank() }
    return when {
        by != null && at != null -> stringResource(R.string.checked_by_at, by, at)
        else -> by ?: at
    }
}

/** The circle is the target (wet hands, one thumb): a 56dp square at the start of a 64dp line, so
 * a thumb landing on the words does nothing. The 56dp camera button at the end takes photo
 * proof, which also checks the item off. */
@Composable
private fun ItemLine(row: ItemRow, onToggle: () -> Unit, onProve: () -> Unit) {
    val tokens = LocalTokens.current
    Row(Modifier.fillMaxWidth().heightIn(min = 64.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(
            Modifier
                .padding(start = 12.dp)
                .size(56.dp)
                .clip(CircleShape)
                .toggleable(value = row.checked, role = Role.Checkbox, onValueChange = { onToggle() })
                .semantics { contentDescription = row.label },
            contentAlignment = Alignment.Center,
        ) {
            Box(
                // The empty circle is outlined in the muted text color: a control's edge needs 3:1
                // against the page, which the hairline colors don't reach.
                Modifier.size(28.dp).clip(CircleShape).then(
                    if (row.checked) Modifier.background(tokens.ok) else Modifier.border(2.dp, tokens.fgMuted, CircleShape),
                ),
                contentAlignment = Alignment.Center,
            ) {
                if (row.checked) Icon(Icons.Rounded.Check, contentDescription = null, tint = MaterialTheme.colorScheme.surface, modifier = Modifier.size(18.dp))
            }
        }
        Row(Modifier.weight(1f).padding(start = 4.dp, top = 12.dp, bottom = 12.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(
                    row.label,
                    style = MaterialTheme.typography.bodyLarge,
                    color = if (row.checked) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
                    textDecoration = if (row.checked) TextDecoration.LineThrough else null,
                )
                checkedLine(row)?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            }
            if (row.photo) {
                Status(ImageVector.vectorResource(R.drawable.lucide_image), stringResource(R.string.check_photo), tokens.ok, Modifier.padding(start = 8.dp), maxLines = 1)
            }
        }
        IconButton(onClick = onProve, modifier = Modifier.padding(end = 8.dp).size(56.dp)) {
            Icon(ImageVector.vectorResource(R.drawable.lucide_camera), stringResource(R.string.check_add_photo, row.label), tint = tokens.fgMuted)
        }
    }
    HorizontalDivider()
}
