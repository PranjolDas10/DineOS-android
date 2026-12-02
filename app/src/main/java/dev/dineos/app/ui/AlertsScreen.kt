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
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.dineos.api.AlertsApi
import dev.dineos.api.model.AlertOut
import dev.dineos.app.R
import dev.dineos.app.data.Session
import dev.dineos.app.data.SignOutGate
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.IOException
import kotlinx.serialization.SerializationException
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import javax.inject.Inject

data class AlertsUi(
    val alerts: List<AlertOut>? = null, // null until the first load lands
    val refreshing: Boolean = false,
    val failed: Boolean = false,
)

/** The alerts list a notification opens. Not cached on the phone: it is the destination of a tap,
 * read live, and the alerts also sit in the web dashboard's inbox. */
@HiltViewModel
class AlertsViewModel @Inject constructor(private val api: AlertsApi, session: Session, gate: SignOutGate) : ViewModel() {
    private val _ui = MutableStateFlow(AlertsUi())
    val ui: StateFlow<AlertsUi> = _ui
    private var loading: Job? = null
    private var counting: Job? = null

    private val _unread = MutableStateFlow(0)

    /** The badge: how many alerts are unread, from a one-number call, not the list. */
    val unread: StateFlow<Int> = _unread

    // Sign-out waits for a load in flight, then forgets the list (this ViewModel outlives it).
    private val unhook = gate.beforeWipe { loading?.cancelAndJoin(); counting?.cancelAndJoin() }

    init {
        viewModelScope.launch { session.tokens.collect { if (it == null) reset() } }
    }

    override fun onCleared() = unhook()

    /** A restaurant switch: the list belongs to the old restaurant. */
    fun reset() {
        loading?.cancel()
        counting?.cancel()
        _ui.value = AlertsUi()
        _unread.value = 0
    }

    /** Asks the server for the badge number. A failed ask keeps the last one. */
    fun refreshUnread() {
        counting?.cancel() // an older answer must not land after a newer one, or after a reset
        counting = viewModelScope.launch {
            val n = try { api.unreadCount().body()?.unread } catch (_: IOException) { null } catch (_: SerializationException) { null }
            if (n != null) _unread.value = n
        }
    }

    fun refresh() {
        loading?.cancel()
        loading = viewModelScope.launch {
            _ui.update { it.copy(refreshing = true) }
            val list = try {
                api.listAlerts().body()?.items
            } catch (_: IOException) {
                null
            }
            _ui.update { if (list != null) AlertsUi(list) else it.copy(refreshing = false, failed = true) }
            // The list is one page: the count comes from the server, not from counting it.
            if (list != null) refreshUnread()
        }
    }

    /** Opening an unread alert marks it read, on screen at once and on the server after. */
    fun open(alert: AlertOut) {
        if (alert.readAt != null) return
        val now = OffsetDateTime.now().toString()
        _ui.update { ui -> ui.copy(alerts = ui.alerts?.map { if (it.id == alert.id) it.copy(readAt = now) else it }) }
        counting?.cancel() // a count asked before this tap would put the old number back
        _unread.update { maxOf(0, it - 1) }
        viewModelScope.launch { try { api.markRead(alert.id) } catch (_: IOException) { /* read again next time */ } }
    }
}

private val When = DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.SHORT)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AlertsScreen(vm: AlertsViewModel, onBack: () -> Unit, onlyKind: String? = null) {
    val ui by vm.ui.collectAsStateWithLifecycle()
    LaunchedEffect(Unit) { vm.refresh() }
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(if (onlyKind == null) R.string.alerts_title else R.string.price_alerts_title)) },
                navigationIcon = { IconButton(onClick = onBack) { Icon(painterResource(R.drawable.lucide_arrow_left), stringResource(R.string.back)) } },
            )
        },
    ) { padding ->
        PullToRefreshBox(isRefreshing = ui.refreshing, onRefresh = vm::refresh, modifier = Modifier.padding(padding).fillMaxSize()) {
            LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 24.dp)) {
                // The same list under a narrower title: Price alerts is Alerts of one kind.
                val list = ui.alerts?.let { all -> onlyKind?.let { k -> all.filter { it.kind == k } } ?: all }
                when {
                    ui.failed && list == null -> item { Note(R.string.alerts_failed) }
                    list != null && list.isEmpty() -> item {
                        Column(Modifier.fillMaxWidth().padding(24.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(stringResource(if (onlyKind == null) R.string.alerts_empty_title else R.string.price_alerts_empty_title), style = MaterialTheme.typography.titleMedium, modifier = Modifier.semantics { heading() })
                            Text(stringResource(if (onlyKind == null) R.string.alerts_empty_body else R.string.price_alerts_empty_body), color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
                items(list.orEmpty(), key = { it.id.toString() }) { alert -> AlertRow(alert, onOpen = { vm.open(alert) }) }
            }
        }
    }
}

@Composable
private fun Note(text: Int) = Text(stringResource(text), color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(20.dp))

@Composable
private fun AlertRow(alert: AlertOut, onOpen: () -> Unit) {
    val unread = alert.readAt == null
    val at = runCatching { When.format(OffsetDateTime.parse(alert.createdAt).atZoneSameInstant(ZoneId.systemDefault())) }.getOrDefault("")
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 72.dp)
            .then(if (unread) Modifier.clickable(role = Role.Button, onClick = onOpen) else Modifier)
            .padding(horizontal = 20.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Icon(painterResource(R.drawable.lucide_bell), contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(alert.title, style = if (unread) MaterialTheme.typography.titleMedium else MaterialTheme.typography.bodyLarge)
            Text(alert.body, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(at, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        // Words, not just weight: unread is also said in text.
        if (unread) Text(stringResource(R.string.alerts_new), style = MaterialTheme.typography.labelLarge)
    }
    HorizontalDivider()
}
