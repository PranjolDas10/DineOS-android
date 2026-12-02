package dev.dineos.app.ui

import dev.dineos.app.data.RecordKind
import androidx.compose.runtime.CompositionLocalProvider
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.NavigationRailItemDefaults
import androidx.compose.material3.VerticalDivider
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
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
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
import dev.dineos.app.data.manages
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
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
@Serializable data object PriceAlertsRoute
@Serializable data object ScheduleRoute
@Serializable data object RecipesRoute
@Serializable data class DishRoute(val id: String)
@Serializable data object PurchaseOrdersRoute
@Serializable data object SuppliersRoute
@Serializable data object CustomersRoute
@Serializable data class CustomerRoute(val id: String)
@Serializable data object WasteLogRoute
@Serializable data object SyncRoute
@Serializable data object SettingsRoute
@Serializable data object ConflictsRoute
// kind is a RecordKind name: routes carry plain strings.
@Serializable data class EditRecordRoute(val kind: String, val id: String)

/** The screens only owners and managers are offered. */
private val ManagerRoutes = listOf(
    OrdersRoute::class, ReceiptsRoute::class, ReviewRoute::class, ScheduleRoute::class,
    RecipesRoute::class, DishRoute::class, PriceAlertsRoute::class, CustomersRoute::class, CustomerRoute::class, EditRecordRoute::class, PurchaseOrdersRoute::class,
)

/** The five bottom-bar destinations, in the order the owner's thumb meets them. */
private enum class Tab(val kind: TabKind, val route: Any, @param:StringRes val label: Int, @param:DrawableRes val icon: Int) {
    Today(TabKind.Today, TodayGraph, R.string.tab_today, R.drawable.lucide_list_checks),
    Scan(TabKind.Scan, ScanGraph, R.string.tab_scan, R.drawable.lucide_scan_line),
    Count(TabKind.Count, CountGraph, R.string.tab_count, R.drawable.lucide_package),
    Orders(TabKind.Orders, OrdersRoute, R.string.tab_orders, R.drawable.lucide_receipt_text),
    More(TabKind.More, MoreGraph, R.string.tab_more, R.drawable.lucide_menu),
}

/** A tab's icon; More carries the unread-alerts count as a badge (a number, so not color alone). */
@Composable
private fun TabIcon(tab: Tab, unread: Int) {
    val icon = @Composable { Icon(painterResource(tab.icon), contentDescription = null) }
    if (tab == Tab.More && unread > 0) {
        val description = pluralStringResource(R.plurals.alerts_unread, unread, unread)
        BadgedBox(
            badge = { Badge { Text(if (unread > 99) "99+" else unread.toString()) } },
            modifier = Modifier.semantics { contentDescription = description },
        ) { icon() }
    } else {
        icon()
    }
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
    more: MoreViewModel,
    reference: ReferenceViewModel,
    customers: CustomersViewModel,
    edits: EditViewModel,
    // Where a tapped notification asked to go; [onTargetHandled] clears it once we have.
    pushTarget: PushTarget? = null,
    onTargetHandled: () -> Unit = {},
) {
    val nav = rememberNavController()
    val moreUi by more.ui.collectAsStateWithLifecycle()
    val role = moreUi.role
    // Staff have no Orders tab: the server refuses them, so the bar doesn't offer it.
    val visible = tabsFor(role)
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
        if (pushTarget == null) return@LaunchedEffect
        // A cold start from a tap has no role yet (it is read from the saved account a moment
        // after the first frame); an owner must not land on the staff version of the target.
        val known = withTimeoutOrNull(3_000) { more.ui.first { it.account != null } }
        when (pushTarget.landing) {
            Landing.Today -> openTab(Tab.Today)
            Landing.LowStock -> { count.filter(StockFilter.Reorder); openTab(Tab.Count) }
            Landing.Alerts -> { openTab(Tab.More); nav.navigate(AlertsRoute) { launchSingleTop = true } }
            // Staff don't get price alerts, so the same tap opens the general list for them.
            Landing.PriceAlerts -> { openTab(Tab.More); nav.navigate(if (known?.role.manages) PriceAlertsRoute else AlertsRoute) { launchSingleTop = true } }
        }
        onTargetHandled()
    }

    // A role demoted to staff while one of these is open: the server now refuses it, so leave.
    // Only once the account is known; unknown counts as staff, and an owner must not be bounced.
    LaunchedEffect(moreUi.account, entry) {
        val here = entry?.destination ?: return@LaunchedEffect
        if (moreUi.account == null || role.manages || ManagerRoutes.none { here.hasRoute(it) }) return@LaunchedEffect
        nav.navigate(TodayGraph) {
            popUpTo(nav.graph.findStartDestination().id)
            launchSingleTop = true
        }
    }

    // The More tab's badge: unread alerts, one number from the server, asked again whenever the
    // app comes back or the screen changes (a push can land while it is open).
    val unread by alerts.unread.collectAsStateWithLifecycle()
    LifecycleResumeEffect(Unit) { alerts.refreshUnread(); onPauseOrDispose {} }
    LaunchedEffect(entry?.destination?.route) { alerts.refreshUnread() }

    val conflicts by edits.conflicts.collectAsStateWithLifecycle()
    val openConflicts = { nav.navigate(ConflictsRoute) { launchSingleTop = true } }
    // A refused op is read and discarded on the Sync status screen, under More.
    val openRefused = { openTab(Tab.More); nav.navigate(SyncRoute) { launchSingleTop = true }; Unit }
    // Edits are for managers: the server refuses staff, so the forms aren't offered.
    val editRecord = { kind: RecordKind -> { id: String -> nav.navigate(EditRecordRoute(kind.name, id)) } }

    CompositionLocalProvider(LocalConflicts provides Conflicts(conflicts.size, openConflicts), LocalRefused provides Refused(moreUi.refused.size, openRefused)) {
    // A phone on its side, a foldable or a tablet gets a navigation rail down the start edge: a
    // bottom bar there spends a fifth of a short screen on five words (Material: bar on compact
    // width, rail from medium width, 600dp).
    BoxWithConstraints {
    val rail = maxWidth >= 600.dp
    val tabs = Tab.entries.filter { it.kind in visible }
    val isSelected = { tab: Tab -> entry?.destination?.hierarchy?.any { it.hasRoute(tab.route::class) } == true }
    Scaffold(
        bottomBar = {
            if (!rail) Column {
                // The bar is told apart from the page by an edge, like every panel in the app.
                HorizontalDivider()
                NavigationBar(containerColor = MaterialTheme.colorScheme.surface, tonalElevation = 0.dp) {
                    for (tab in tabs) {
                        NavigationBarItem(
                            selected = isSelected(tab),
                            onClick = { openTab(tab) },
                            icon = { TabIcon(tab, unread) },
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
      Row(Modifier.padding(padding).consumeWindowInsets(padding)) {
        if (rail) {
            // The rail takes the start-edge insets (a landscape camera cutout, a side nav bar), so
            // the screens beside it must not pad for them again.
            val railInsets = WindowInsets.safeDrawing.only(WindowInsetsSides.Vertical + WindowInsetsSides.Start)
            NavigationRail(containerColor = MaterialTheme.colorScheme.surface, windowInsets = railInsets) {
                // Centered in the height, where a thumb resting on the side of the phone reaches.
                Spacer(Modifier.weight(1f))
                for (tab in tabs) {
                    NavigationRailItem(
                        selected = isSelected(tab),
                        onClick = { openTab(tab) },
                        icon = { TabIcon(tab, unread) },
                        label = { Text(stringResource(tab.label), maxLines = 1, fontSize = labelSize) },
                        modifier = Modifier.heightIn(min = 56.dp),
                        colors = NavigationRailItemDefaults.colors(
                            selectedIconColor = MaterialTheme.colorScheme.onSurface,
                            selectedTextColor = MaterialTheme.colorScheme.onSurface,
                            unselectedIconColor = MaterialTheme.colorScheme.onSurfaceVariant,
                            unselectedTextColor = MaterialTheme.colorScheme.onSurfaceVariant,
                            indicatorColor = MaterialTheme.colorScheme.outlineVariant,
                        ),
                    )
                }
                Spacer(Modifier.weight(1f))
            }
            VerticalDivider()
        }
        NavHost(
            nav,
            startDestination = TodayGraph,
            modifier = Modifier.weight(1f).then(
                if (rail) Modifier.consumeWindowInsets(WindowInsets.safeDrawing.only(WindowInsetsSides.Start)) else Modifier,
            ),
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
                        // The suggested orders, for those who place them.
                        onReorder = if (role.manages) ({ openTab(Tab.More); nav.navigate(PurchaseOrdersRoute) { launchSingleTop = true } }) else null,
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
                composable<CountRoute> { CountScreen(count, onWastePhoto = { nav.navigate(WastePhotoRoute) }, onEditLimits = if (role.manages) editRecord(RecordKind.Ingredient) else null) }
                composable<WastePhotoRoute> { entry ->
                    CaptureScreen(R.string.capture_waste_title, onPhoto = { count.wastePhoto(it); if (entry.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) nav.popBackStack() }, onBack = { nav.popBackStack() })
                }
            }
            composable<OrdersRoute> { OrdersScreen(orders) }
            navigation<MoreGraph>(startDestination = MoreRoute) {
                composable<MoreRoute> {
                    MoreScreen(more, unread) { entry ->
                        nav.navigate(
                            when (entry) {
                                MoreEntry.Schedule -> ScheduleRoute
                                MoreEntry.Recipes -> RecipesRoute
                                MoreEntry.PurchaseOrders -> PurchaseOrdersRoute
                                MoreEntry.Suppliers -> SuppliersRoute
                                MoreEntry.Customers -> CustomersRoute
                                MoreEntry.Waste -> WasteLogRoute
                                MoreEntry.PriceAlerts -> PriceAlertsRoute
                                MoreEntry.Alerts -> AlertsRoute
                                MoreEntry.Sync -> SyncRoute
                                MoreEntry.Settings -> SettingsRoute
                            },
                        )
                    }
                }
                composable<AlertsRoute> { AlertsScreen(alerts, onBack = { nav.popBackStack() }) }
                composable<PriceAlertsRoute> { AlertsScreen(alerts, onBack = { nav.popBackStack() }, onlyKind = "price_change") }
                composable<ScheduleRoute> { ScheduleScreen(reference, onBack = { nav.popBackStack() }) }
                composable<RecipesRoute> { RecipesScreen(reference, onBack = { nav.popBackStack() }, onOpen = { nav.navigate(DishRoute(it)) }) }
                composable<DishRoute> { entry -> DishScreen(reference, entry.toRoute<DishRoute>().id, onBack = { nav.popBackStack() }) }
                composable<PurchaseOrdersRoute> { PurchaseOrdersScreen(onBack = { nav.popBackStack() }) }
                composable<SuppliersRoute> { SuppliersScreen(edits, onBack = { nav.popBackStack() }, onEdit = if (role.manages) editRecord(RecordKind.Supplier) else null) }
                composable<CustomersRoute> { CustomersScreen(customers, onBack = { nav.popBackStack() }, onOpen = { nav.navigate(CustomerRoute(it)) }) }
                composable<CustomerRoute> { entry -> CustomerScreen(customers, entry.toRoute<CustomerRoute>().id, onBack = { nav.popBackStack() }) }
                composable<WasteLogRoute> { WasteScreen(reference, onBack = { nav.popBackStack() }) }
                composable<SyncRoute> { SyncScreen(more, onBack = { nav.popBackStack() }) }
                composable<SettingsRoute> { SettingsScreen(more, onBack = { nav.popBackStack() }, onSignOut = today::signOut) }
            }
            composable<ConflictsRoute> { ConflictsScreen(edits, onBack = { nav.popBackStack() }) }
            composable<EditRecordRoute> { entry ->
                val route = entry.toRoute<EditRecordRoute>()
                EditRecordScreen(edits, RecordKind.valueOf(route.kind), route.id, onBack = { nav.popBackStack() }, onResolve = { nav.popBackStack(); openConflicts() })
            }
        }
      }
    }
    }
    }
}
