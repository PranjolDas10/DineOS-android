package dev.dineos.app.ui

import androidx.annotation.DrawableRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.Icons
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.launch
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.dineos.app.R
import dev.dineos.app.data.RefusedKind
import dev.dineos.app.data.RefusedOp
import dev.dineos.app.data.Account
import dev.dineos.app.data.Queues
import dev.dineos.app.data.ThemeMode
import dev.dineos.app.ui.theme.LocalTokens
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

@Composable
private fun lucide(@DrawableRes id: Int): ImageVector = ImageVector.vectorResource(id)

@Composable
internal fun roleName(role: dev.dineos.app.data.Role?): String = stringResource(
    when (role) {
        dev.dineos.app.data.Role.Owner -> R.string.more_role_owner
        dev.dineos.app.data.Role.Manager -> R.string.more_role_manager
        else -> R.string.more_role_staff
    },
)

/** The top bar every More sub-screen shares: a title and Back. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SubScreen(
    title: String,
    onBack: () -> Unit,
    snackbar: SnackbarHostState? = null,
    content: @Composable (PaddingValues) -> Unit,
) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(title, modifier = Modifier.semantics { heading() }) },
                navigationIcon = { IconButton(onClick = onBack) { Icon(painterResource(R.drawable.lucide_arrow_left), stringResource(R.string.back)) } },
            )
        },
        snackbarHost = { if (snackbar != null) SnackbarHost(snackbar) },
        content = content,
    )
}

/** The More tab: which restaurant this is (and a way to change it), then everything that isn't
 * one of the four daily tabs. Staff see a shorter list: the server refuses them the rest. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MoreScreen(vm: MoreViewModel, unread: Int, onOpen: (MoreEntry) -> Unit) {
    val ui by vm.ui.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    var switching by rememberSaveable { mutableStateOf(false) }
    // Opening More is a good moment to learn that the role or the restaurant list changed.
    LaunchedEffect(Unit) { vm.refreshAccount() }

    val offline = stringResource(R.string.switch_offline)
    val refused = stringResource(R.string.switch_refused)
    val unsent = ui.unsent?.let { pluralStringResource(R.plurals.switch_unsent, it, it) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(ui.note, ui.unsent) {
        val text = unsent ?: when (ui.note) {
            SwitchNote.Offline -> offline
            SwitchNote.Refused -> refused
            null -> return@LaunchedEffect
        }
        vm.noteShown()
        // Its own scope: noteShown() changes this effect's keys, which cancels the effect, and a
        // snackbar shown from inside it would vanish a frame after it appeared.
        scope.launch { snackbar.showSnackbar(text) }
    }

    Scaffold(
        topBar = { TopAppBar(title = { Text(stringResource(R.string.tab_more)) }) },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        Column(Modifier.padding(padding).fillMaxSize().verticalScroll(rememberScrollState())) {
            RestaurantHeader(ui.account, busy = ui.switching, onClick = { switching = true })
            for ((section, entries) in moreEntries(ui.role).groupBy { it.section }) {
                Text(
                    stringResource(sectionTitle(section)),
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(start = 20.dp, end = 20.dp, top = 20.dp, bottom = 4.dp).semantics { heading() },
                )
                for (entry in entries) {
                    val (icon, title) = entryLook(entry)
                    MoreRow(icon, stringResource(title), onClick = { onOpen(entry) }) {
                        if (entry == MoreEntry.Alerts && unread > 0) {
                            Text(pluralStringResource(R.plurals.alerts_unread, unread, unread), style = MaterialTheme.typography.labelLarge)
                        }
                        if (entry == MoreEntry.Sync) {
                            val (syncIcon, text, color) = syncStatus(ui.sync)
                            Status(syncIcon, text, color, maxLines = 1)
                        }
                    }
                }
            }
        }
    }

    val account = ui.account
    if (switching && account != null) {
        RestaurantSheet(account, onPick = { switching = false; vm.switchTo(it) }, onDismiss = { switching = false })
    }
}

private fun sectionTitle(section: MoreSection) = when (section) {
    MoreSection.People -> R.string.more_section_people
    MoreSection.Kitchen -> R.string.more_section_kitchen
    MoreSection.App -> R.string.more_section_app
}

private fun entryLook(entry: MoreEntry): Pair<Int, Int> = when (entry) {
    MoreEntry.Schedule -> R.drawable.lucide_calendar_days to R.string.more_schedule
    MoreEntry.Customers -> R.drawable.lucide_users to R.string.more_customers
    MoreEntry.Recipes -> R.drawable.lucide_book_open to R.string.more_recipes
    MoreEntry.PurchaseOrders -> R.drawable.lucide_shopping_cart to R.string.more_purchase_orders
    MoreEntry.Suppliers -> R.drawable.lucide_truck to R.string.more_suppliers
    MoreEntry.Waste -> R.drawable.lucide_trash to R.string.more_waste
    MoreEntry.PriceAlerts -> R.drawable.lucide_trending_up to R.string.more_price_alerts
    MoreEntry.Alerts -> R.drawable.lucide_bell to R.string.more_alerts
    MoreEntry.Sync -> R.drawable.lucide_refresh_cw to R.string.more_sync
    MoreEntry.Settings -> R.drawable.lucide_sliders_horizontal to R.string.more_settings
}

@Composable
private fun MoreRow(@DrawableRes icon: Int, title: String, onClick: () -> Unit, detail: @Composable () -> Unit = {}) {
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 64.dp)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 20.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Icon(painterResource(icon), contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(title, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
        detail()
        Icon(painterResource(R.drawable.lucide_chevron_right), contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    HorizontalDivider()
}

/** Which restaurant and role this is. With more than one restaurant it is the switch button. */
@Composable
private fun RestaurantHeader(account: Account?, busy: Boolean, onClick: () -> Unit) {
    val several = (account?.memberships?.size ?: 0) > 1
    val label = stringResource(R.string.more_switch)
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 72.dp)
            .then(if (several && !busy) Modifier.clickable(role = Role.Button, onClickLabel = label, onClick = onClick) else Modifier)
            .padding(horizontal = 20.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Icon(painterResource(R.drawable.lucide_store), contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        Column(Modifier.weight(1f)) {
            Text(
                if (busy) stringResource(R.string.more_switching) else account?.restaurant ?: stringResource(R.string.more_account_unknown),
                style = MaterialTheme.typography.titleMedium,
                maxLines = 2,
            )
            if (account != null) Text(roleName(account.roleKind), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (busy) CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
        else if (several) Icon(painterResource(R.drawable.lucide_chevrons_up_down), contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    HorizontalDivider()
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun RestaurantSheet(account: Account, onPick: (String) -> Unit, onDismiss: () -> Unit) {
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Text(
            stringResource(R.string.more_switch),
            style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp).semantics { heading() },
        )
        Column(Modifier.verticalScroll(rememberScrollState()).padding(bottom = 24.dp)) {
            for (r in account.memberships) {
                val current = r.tenantId == account.tenantId
                Row(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(min = 64.dp)
                        .clickable(enabled = !current, role = Role.Button) { onPick(r.tenantId) }
                        .padding(horizontal = 20.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(r.name, style = MaterialTheme.typography.bodyLarge)
                        Text(roleName(dev.dineos.app.data.Role.parse(r.role)), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    // Words with the icon: the current one is also said, not only ticked.
                    if (current) Status(lucide(R.drawable.lucide_check), stringResource(R.string.more_switch_current), LocalTokens.current.ok, maxLines = 1)
                }
            }
        }
    }
}

// ---- Sync status ----

private val SyncWhen = DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.SHORT)

@Composable
fun SyncScreen(vm: MoreViewModel, onBack: () -> Unit) {
    val ui by vm.ui.collectAsStateWithLifecycle()
    SubScreen(stringResource(R.string.sync_title), onBack) { padding ->
        Column(Modifier.padding(padding).fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp), verticalArrangement = Arrangement.spacedBy(20.dp)) {
            val (icon, text, color) = syncStatus(ui.sync)
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Status(icon, text, color)
                Text(
                    stringResource(R.string.sync_last) + ": " + (ui.lastSync?.let { lastSyncText(it) } ?: stringResource(R.string.sync_never)),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Button(onClick = vm::syncNow, enabled = !ui.syncing, modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp)) {
                Text(stringResource(if (ui.syncing) R.string.sync_syncing else R.string.sync_now))
            }
            RefusedList(ui.refused, vm::discardRefused)
            QueueList(ui.queues)
        }
    }
}

/** What the server turned down for good, with its reason and a Discard each. The ops are already
 * out of the send queue: this is the owner's chance to see what didn't get through. */
@Composable
private fun RefusedList(refused: List<RefusedOp>, onDiscard: (String) -> Unit) {
    if (refused.isEmpty()) return
    val tokens = LocalTokens.current
    Column {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(bottom = 4.dp)) {
            Icon(lucide(R.drawable.lucide_ban), contentDescription = null, tint = tokens.warn, modifier = Modifier.size(20.dp))
            Text(stringResource(R.string.refused_title), style = MaterialTheme.typography.titleMedium, modifier = Modifier.semantics { heading() })
        }
        Text(stringResource(R.string.refused_intro), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(bottom = 8.dp))
        HorizontalDivider()
        for (op in refused) {
            val kind = stringResource(refusedKindLabel(op.kind))
            val title = if (op.subject.isBlank()) kind else "$kind · ${op.subject}"
            val reason = op.detail?.takeIf { it.isNotBlank() } ?: stringResource(refusedReason(op.code), op.code)
            val at = SyncWhen.format(Instant.ofEpochMilli(op.at).atZone(ZoneId.systemDefault()))
            Row(Modifier.fillMaxWidth().heightIn(min = 72.dp).padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(title, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Text(reason, style = MaterialTheme.typography.bodyMedium)
                    Text(stringResource(R.string.refused_at, at), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                val discard = stringResource(R.string.refused_discard_one, title)
                TextButton(onClick = { onDiscard(op.id) }, Modifier.heightIn(min = 56.dp).semantics { contentDescription = discard }) {
                    Text(stringResource(R.string.refused_discard))
                }
            }
            HorizontalDivider()
        }
    }
}

private fun refusedKindLabel(kind: String): Int = when (RefusedKind.entries.firstOrNull { it.name == kind }) {
    RefusedKind.Check -> R.string.refused_kind_check
    RefusedKind.CheckPhoto -> R.string.refused_kind_check_photo
    RefusedKind.Count -> R.string.refused_kind_count
    RefusedKind.Waste -> R.string.refused_kind_waste
    RefusedKind.Edit, null -> R.string.refused_kind_edit
}

/** The words for a status the server gave no sentence with; the others fall to the generic line. */
private fun refusedReason(code: Int): Int = when (code) {
    403 -> R.string.refused_403
    404 -> R.string.refused_404
    409 -> R.string.refused_409
    422 -> R.string.refused_422
    else -> R.string.refused_other
}

@Composable
private fun lastSyncText(at: Instant): String = SyncWhen.format(at.atZone(ZoneId.systemDefault()))

@Composable
private fun QueueList(q: Queues) {
    val rows = listOf(
        R.string.sync_queue_checks to q.checks,
        R.string.sync_queue_check_photos to q.checkPhotos,
        R.string.sync_queue_counts to q.counts,
        R.string.sync_queue_waste to q.waste,
        R.string.sync_queue_invoices to q.invoicePhotos,
        R.string.sync_queue_edits to q.edits,
    ).filter { it.second > 0 }
    if (rows.isEmpty()) {
        Text(stringResource(R.string.sync_nothing_waiting), color = MaterialTheme.colorScheme.onSurfaceVariant)
        return
    }
    Column {
        Text(stringResource(R.string.sync_queues), style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(bottom = 8.dp).semantics { heading() })
        HorizontalDivider()
        for ((label, count) in rows) {
            Row(Modifier.fillMaxWidth().heightIn(min = 56.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(label), style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
                Text("$count", style = MaterialTheme.typography.titleMedium)
            }
            HorizontalDivider()
        }
    }
}

// ---- Settings ----

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(vm: MoreViewModel, onBack: () -> Unit, onSignOut: () -> Unit) {
    val ui by vm.ui.collectAsStateWithLifecycle()
    // Saved: a rotation must not silently close the dialog asking about unsent work.
    var confirm by rememberSaveable { mutableStateOf(false) }
    SubScreen(stringResource(R.string.settings_title), onBack) { padding ->
        Column(Modifier.padding(padding).fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp), verticalArrangement = Arrangement.spacedBy(24.dp)) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.settings_theme), style = MaterialTheme.typography.titleMedium, modifier = Modifier.semantics { heading() })
                val modes = ThemeMode.entries
                SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                    modes.forEachIndexed { i, mode ->
                        SegmentedButton(
                            selected = ui.theme == mode,
                            onClick = { vm.setTheme(mode) },
                            shape = SegmentedButtonDefaults.itemShape(i, modes.size),
                            modifier = Modifier.heightIn(min = 56.dp),
                        ) {
                            Text(
                                stringResource(
                                    when (mode) {
                                        ThemeMode.System -> R.string.theme_system
                                        ThemeMode.Light -> R.string.theme_light
                                        ThemeMode.Dark -> R.string.theme_dark
                                    },
                                ),
                            )
                        }
                    }
                }
            }
            if (ui.role == dev.dineos.app.data.Role.Owner) RestaurantSection()
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.settings_account), style = MaterialTheme.typography.titleMedium, modifier = Modifier.semantics { heading() })
                ui.account?.let {
                    Text(it.restaurant, style = MaterialTheme.typography.bodyLarge)
                    Text(roleName(it.roleKind), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                OutlinedButton(
                    // Unsent work dies with the local data: ask before losing it.
                    onClick = { if (ui.queues.total == 0) onSignOut() else confirm = true },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
                ) { Text(stringResource(R.string.menu_sign_out)) }
            }
        }
    }
    if (confirm) {
        AlertDialog(
            onDismissRequest = { confirm = false },
            title = { Text(stringResource(R.string.sign_out_unsent_title)) },
            text = { Text(stringResource(R.string.sign_out_unsent_body)) },
            confirmButton = { TextButton(onClick = { confirm = false; onSignOut() }) { Text(stringResource(R.string.menu_sign_out)) } },
            dismissButton = { TextButton(onClick = { confirm = false }) { Text(stringResource(R.string.stay_signed_in)) } },
        )
    }
}

/** The restaurant's name, time zone and currency, for its owner (the server refuses anyone else). */
@Composable
private fun RestaurantSection(vm: RestaurantSettingsViewModel = hiltViewModel()) {
    LaunchedEffect(Unit) { vm.load() }
    val problem = vm.problem
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(stringResource(R.string.settings_restaurant), style = MaterialTheme.typography.titleMedium, modifier = Modifier.semantics { heading() })
        when (vm.loaded) {
            Load.Loading -> Text(stringResource(R.string.loading), color = MaterialTheme.colorScheme.onSurfaceVariant)
            Load.Failed -> {
                Status(lucide(R.drawable.lucide_cloud_off), stringResource(R.string.restaurant_load_failed), LocalTokens.current.warn)
                OutlinedButton(onClick = vm::load, Modifier.heightIn(min = 56.dp)) { Text(stringResource(R.string.retry)) }
            }
            is Load.Ready -> {
                OutlinedTextField(
                    value = vm.name,
                    onValueChange = { vm.name = it; vm.edited() },
                    label = { Text(stringResource(R.string.restaurant_name)) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Words, imeAction = ImeAction.Next),
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = vm.timezone,
                    onValueChange = { vm.timezone = it; vm.edited() },
                    label = { Text(stringResource(R.string.restaurant_timezone)) },
                    supportingText = { Text(stringResource(R.string.restaurant_timezone_hint)) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, imeAction = ImeAction.Next),
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = vm.currency,
                    onValueChange = { vm.currency = it.take(3).uppercase(); vm.edited() },
                    label = { Text(stringResource(R.string.restaurant_currency)) },
                    supportingText = { Text(stringResource(R.string.restaurant_currency_hint)) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Characters, autoCorrectEnabled = false, imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { vm.save() }),
                    modifier = Modifier.fillMaxWidth(),
                )
                // Said only once something is changed, so a form just opened doesn't open in red.
                if (vm.changed && problem != null) Status(Icons.Rounded.Warning, stringResource(problem), MaterialTheme.colorScheme.error)
                vm.note?.let { Status(Icons.Rounded.Warning, stringResource(it), MaterialTheme.colorScheme.error, Modifier.semantics { liveRegion = LiveRegionMode.Assertive }) }
                if (vm.saved) Status(Icons.Rounded.CheckCircle, stringResource(R.string.restaurant_saved), MaterialTheme.colorScheme.onSurface, Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                Button(onClick = vm::save, enabled = vm.canSave, shape = RoundedCornerShape(12.dp), modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp)) {
                    Text(stringResource(if (vm.busy) R.string.restaurant_saving else R.string.restaurant_save))
                }
            }
        }
    }
}

/** "Nov 23– 29" or "Nov 29 – Dec 5": the week's two ends, the month named once when shared. */
internal fun weekLabel(monday: LocalDate): String {
    val end = monday.plusDays(6)
    val month = DateTimeFormatter.ofPattern("MMM d", java.util.Locale.US)
    return if (monday.month == end.month) "${month.format(monday)} – ${end.dayOfMonth}" else "${month.format(monday)} – ${month.format(end)}"
}
