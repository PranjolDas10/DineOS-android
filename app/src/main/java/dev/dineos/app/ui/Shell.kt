package dev.dineos.app.ui

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.setValue
import androidx.compose.runtime.getValue
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.Lifecycle
import androidx.navigation.NavDestination.Companion.hasRoute
import androidx.navigation.NavDestination.Companion.hierarchy
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.navigation
import androidx.navigation.compose.rememberNavController
import androidx.navigation.toRoute
import dev.dineos.app.R
import dev.dineos.app.data.Landing
import dev.dineos.app.data.PushTarget
import dev.dineos.app.ui.theme.settleIn
import dev.dineos.app.ui.theme.settleOut
import kotlinx.serialization.Serializable

// Type-safe routes: a destination is a type, so a typo is a compile error, and a later route
// with arguments (a receipt id) is a data class instead of a string template.
@Serializable data object TodayGraph
@Serializable data object TodayRoute
@Serializable data class ProofPhotoRoute(val runId: String, val itemId: String)
@Serializable data object ScanRoute
// The Scan tab is a small graph: the camera, the receipts list, one receipt's review. The bar
// keeps Scan selected on all three.
@Serializable data object ScanGraph
@Serializable data object ReceiptsRoute
@Serializable data class ReviewRoute(val id: String)
@Serializable data object CountGraph
@Serializable data object CountRoute
@Serializable data object WastePhotoRoute
@Serializable data object OrdersRoute
// More is a small graph like Scan: the list, and the alerts a notification opens.
@Serializable data object MoreGraph
@Serializable data object MoreRoute
@Serializable data object AlertsRoute

/** The five bottom-bar destinations, in the order the owner's thumb meets them. */
private enum class Tab(val route: Any, @param:StringRes val label: Int, @param:DrawableRes val icon: Int) {
    Today(TodayGraph, R.string.tab_today, R.drawable.lucide_list_checks),
    Scan(ScanGraph, R.string.tab_scan, R.drawable.lucide_scan_line),
    Count(CountGraph, R.string.tab_count, R.drawable.lucide_package),
    Orders(OrdersRoute, R.string.tab_orders, R.drawable.lucide_receipt_text),
    More(MoreGraph, R.string.tab_more, R.drawable.lucide_menu),
}

/** The signed-in app: a bottom bar over five tabs. Back from any tab returns to Today, and Back
 * on Today leaves the app, which the system previews with the predictive-back animation. */
@Composable
fun AppShell(
    today: TodayViewModel,
    count: CountViewModel,
    orders: OrdersViewModel,
    receipts: ReceiptsViewModel,
    review: ReviewViewModel,
    alerts: AlertsViewModel,
    // Where a tapped notification asked to go; [onTargetHandled] clears it once we have.
    pushTarget: PushTarget? = null,
    onTargetHandled: () -> Unit = {},
) {
    val nav = rememberNavController()
    val entry by nav.currentBackStackEntryAsState()
    val enter = settleIn()
    val exit = settleOut()
    // Every label shares one size, capped at 1.5x: at 2x "Orders" no longer fits its fifth of a
    // phone-width bar. The cap applies to these five words only; the screens above scale fully.
    val fontScale = LocalDensity.current.fontScale
    val labelSize = MaterialTheme.typography.labelMedium.fontSize * (minOf(fontScale, 1.5f) / fontScale)

    // The bar's own tap, also used by cards that jump to a tab.
    val openTab = { tab: Tab ->
        nav.navigate(tab.route) {
            // One copy of each tab, each keeping its scroll position, and
            // Back always goes through Today instead of replaying taps.
            popUpTo(nav.graph.findStartDestination().id) { saveState = true }
            launchSingleTop = true
            restoreState = true
        }
    }

    // A notification tap: the target's tab, or the alerts list over More. Runs after the NavHost
    // below is composed, so a cold start from a notification has a graph to navigate in.
    LaunchedEffect(pushTarget) {
        when (pushTarget?.landing) {
            null -> return@LaunchedEffect
            Landing.Today -> openTab(Tab.Today)
            Landing.LowStock -> { count.filter(StockFilter.Reorder); openTab(Tab.Count) }
            Landing.Alerts -> { openTab(Tab.More); nav.navigate(AlertsRoute) { launchSingleTop = true } }
        }
        onTargetHandled()
    }

    Scaffold(
        bottomBar = {
            Column {
                // The bar is told apart from the page by an edge, like every panel in the app.
                HorizontalDivider()
                NavigationBar(containerColor = MaterialTheme.colorScheme.surface, tonalElevation = 0.dp) {
                    for (tab in Tab.entries) {
                        val selected = entry?.destination?.hierarchy?.any { it.hasRoute(tab.route::class) } == true
                        NavigationBarItem(
                            selected = selected,
                            onClick = { openTab(tab) },
                            icon = { Icon(painterResource(tab.icon), contentDescription = null) },
                            label = { Text(stringResource(tab.label), maxLines = 1, fontSize = labelSize) },
                            colors = NavigationBarItemDefaults.colors(
                                selectedIconColor = MaterialTheme.colorScheme.onSurface,
                                selectedTextColor = MaterialTheme.colorScheme.onSurface,
                                unselectedIconColor = MaterialTheme.colorScheme.onSurfaceVariant,
                                unselectedTextColor = MaterialTheme.colorScheme.onSurfaceVariant,
                                indicatorColor = MaterialTheme.colorScheme.outlineVariant,
                            ),
                        )
                    }
                }
            }
        },
        // The tabs draw their own top app bars, which handle the status bar themselves.
        contentWindowInsets = WindowInsets(0),
    ) { padding ->
        NavHost(
            nav,
            startDestination = TodayGraph,
            modifier = Modifier.padding(padding).consumeWindowInsets(padding),
            enterTransition = { enter },
            exitTransition = { exit },
            popEnterTransition = { enter },
            popExitTransition = { exit },
        ) {
            // Today and Count each own a camera screen for one photo; nested so the bar keeps the
            // tab selected while it's open.
            navigation<TodayGraph>(startDestination = TodayRoute) {
                composable<TodayRoute> {
                    TodayScreen(
                        today,
                        onProve = { nav.navigate(ProofPhotoRoute(it.runId, it.itemId)) },
                        // The Count tab, already on "Low & out".
                        onLowStock = { count.filter(StockFilter.Reorder); openTab(Tab.Count) },
                    )
                }
                composable<ProofPhotoRoute> { entry ->
                    val route = entry.toRoute<ProofPhotoRoute>()
                    CaptureScreen(R.string.capture_proof_title, onPhoto = { today.prove(route.runId, route.itemId, it); if (entry.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) nav.popBackStack() }, onBack = { nav.popBackStack() })
                }
            }
            navigation<ScanGraph>(startDestination = ScanRoute) {
                composable<ScanRoute> { ScanScreen(receipts, onReceipts = { nav.navigate(ReceiptsRoute) }) }
                composable<ReceiptsRoute> { ReceiptsScreen(receipts, onBack = { nav.popBackStack() }, onOpen = { nav.navigate(ReviewRoute(it)) }) }
                composable<ReviewRoute> { entry ->
                    ReviewScreen(
                        review,
                        entry.toRoute<ReviewRoute>().id,
                        onBack = { nav.popBackStack() },
                        onScanNext = { nav.popBackStack(ScanRoute, inclusive = false) },
                    )
                }
            }
            navigation<CountGraph>(startDestination = CountRoute) {
                composable<CountRoute> { CountScreen(count, onWastePhoto = { nav.navigate(WastePhotoRoute) }) }
                composable<WastePhotoRoute> { entry ->
                    CaptureScreen(R.string.capture_waste_title, onPhoto = { count.wastePhoto(it); if (entry.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) nav.popBackStack() }, onBack = { nav.popBackStack() })
                }
            }
            composable<OrdersRoute> { OrdersScreen(orders) }
            navigation<MoreGraph>(startDestination = MoreRoute) {
                composable<MoreRoute> { MoreScreen(today, onAlerts = { nav.navigate(AlertsRoute) }) }
                composable<AlertsRoute> { AlertsScreen(alerts, onBack = { nav.popBackStack() }) }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TabScreen(@StringRes title: Int, content: @Composable () -> Unit) {
    Scaffold(topBar = { TopAppBar(title = { Text(stringResource(title)) }) }) { padding ->
        Box(Modifier.padding(padding).fillMaxSize().verticalScroll(rememberScrollState())) { content() }
    }
}

@Composable
private fun MoreScreen(vm: TodayViewModel, onAlerts: () -> Unit) {
    val ui by vm.ui.collectAsStateWithLifecycle()
    // Saved: a rotation must not silently close the dialog asking about unsent check-offs.
    var confirmSignOut by rememberSaveable { mutableStateOf(false) }
    val (syncIcon, syncText, syncColor) = syncStatus(ui.sync)

    TabScreen(R.string.tab_more) {
        Column {
            MoreRow(R.drawable.lucide_bell, stringResource(R.string.more_alerts), onClick = onAlerts)
            MoreRow(R.drawable.lucide_refresh_cw, stringResource(R.string.more_sync)) {
                Status(syncIcon, syncText, syncColor)
            }
            MoreRow(
                R.drawable.lucide_log_out,
                stringResource(R.string.menu_sign_out),
                // Unsent check-offs die with the local data: ask before losing them.
                onClick = { if (ui.sync == SyncState.Synced) vm.signOut() else confirmSignOut = true },
            )
        }
    }

    if (confirmSignOut) {
        AlertDialog(
            onDismissRequest = { confirmSignOut = false },
            title = { Text(stringResource(R.string.sign_out_unsent_title)) },
            text = { Text(stringResource(R.string.sign_out_unsent_body)) },
            confirmButton = {
                TextButton(onClick = { confirmSignOut = false; vm.signOut() }) { Text(stringResource(R.string.menu_sign_out)) }
            },
            dismissButton = { TextButton(onClick = { confirmSignOut = false }) { Text(stringResource(R.string.stay_signed_in)) } },
        )
    }
}

@Composable
private fun MoreRow(@DrawableRes icon: Int, title: String, onClick: (() -> Unit)? = null, detail: @Composable () -> Unit = {}) {
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 64.dp)
            .then(if (onClick != null) Modifier.clickable(role = Role.Button, onClick = onClick) else Modifier)
            .padding(PaddingValues(horizontal = 20.dp, vertical = 12.dp)),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Icon(painterResource(icon), contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(title, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
        detail()
    }
    HorizontalDivider()
}
