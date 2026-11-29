package dev.dineos.app.ui

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavDestination.Companion.hasRoute
import androidx.navigation.NavDestination.Companion.hierarchy
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import dev.dineos.app.R
import dev.dineos.app.ui.theme.LocalTokens
import dev.dineos.app.ui.theme.settleIn
import dev.dineos.app.ui.theme.settleOut
import kotlinx.serialization.Serializable

// Type-safe routes: a destination is a type, so a typo is a compile error, and a later route
// with arguments (a receipt id) is a data class instead of a string template.
@Serializable data object TodayRoute
@Serializable data object ScanRoute
@Serializable data object CountRoute
@Serializable data object OrdersRoute
@Serializable data object MoreRoute

/** The five bottom-bar destinations, in the order the owner's thumb meets them. */
private enum class Tab(val route: Any, @param:StringRes val label: Int, @param:DrawableRes val icon: Int) {
    Today(TodayRoute, R.string.tab_today, R.drawable.lucide_list_checks),
    Scan(ScanRoute, R.string.tab_scan, R.drawable.lucide_scan_line),
    Count(CountRoute, R.string.tab_count, R.drawable.lucide_package),
    Orders(OrdersRoute, R.string.tab_orders, R.drawable.lucide_receipt_text),
    More(MoreRoute, R.string.tab_more, R.drawable.lucide_menu),
}

/** The signed-in app: a bottom bar over five tabs. Back from any tab returns to Today, and Back
 * on Today leaves the app, which the system previews with the predictive-back animation. */
@Composable
fun AppShell(today: TodayViewModel) {
    val nav = rememberNavController()
    val entry by nav.currentBackStackEntryAsState()
    val enter = settleIn()
    val exit = settleOut()
    // Every label shares one size, capped at 1.5x: at 2x "Orders" no longer fits its fifth of a
    // phone-width bar. The cap applies to these five words only; the screens above scale fully.
    val fontScale = LocalDensity.current.fontScale
    val labelSize = MaterialTheme.typography.labelMedium.fontSize * (minOf(fontScale, 1.5f) / fontScale)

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
                            onClick = {
                                nav.navigate(tab.route) {
                                    // One copy of each tab, each keeping its scroll position, and
                                    // Back always goes through Today instead of replaying taps.
                                    popUpTo(nav.graph.findStartDestination().id) { saveState = true }
                                    launchSingleTop = true
                                    restoreState = true
                                }
                            },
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
            startDestination = TodayRoute,
            modifier = Modifier.padding(padding).consumeWindowInsets(padding),
            enterTransition = { enter },
            exitTransition = { exit },
            popEnterTransition = { enter },
            popExitTransition = { exit },
        ) {
            composable<TodayRoute> { TodayScreen(today) }
            composable<ScanRoute> { ScanScreen() }
            composable<CountRoute> {
                TabScreen(R.string.tab_count_title) {
                    EmptyState(R.drawable.lucide_package, R.string.count_empty_title, R.string.count_empty_body)
                }
            }
            composable<OrdersRoute> {
                TabScreen(R.string.tab_orders) {
                    EmptyState(R.drawable.lucide_receipt_text, R.string.orders_empty_title, R.string.orders_empty_body)
                }
            }
            composable<MoreRoute> { MoreScreen(today) }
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

/** A feature that isn't on the phone yet says so, and says where to do it today. */
@Composable
private fun EmptyState(@DrawableRes icon: Int, @StringRes title: Int, @StringRes body: Int) {
    Column(
        Modifier.fillMaxWidth().padding(horizontal = 32.dp, vertical = 48.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(painterResource(icon), contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(32.dp))
        Text(stringResource(title), style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center, modifier = Modifier.semantics { heading() })
        Text(stringResource(body), color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center, modifier = Modifier.widthIn(max = 360.dp))
    }
}

/** The Scan tab is the camera, so scanning an invoice is one tap from anywhere. CameraX capture
 * replaces the placeholder viewfinder in the next slice. */
@Composable
private fun ScanScreen() {
    val tokens = LocalTokens.current
    TabScreen(R.string.scan_title) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Box(
                Modifier
                    .fillMaxWidth()
                    .aspectRatio(3f / 4f)
                    .border(2.dp, tokens.lineStrong, RoundedCornerShape(16.dp)),
                contentAlignment = Alignment.Center,
            ) {
                EmptyState(R.drawable.lucide_camera, R.string.scan_empty_title, R.string.scan_empty_body)
            }
        }
    }
}

@Composable
private fun MoreScreen(vm: TodayViewModel) {
    val ui by vm.ui.collectAsStateWithLifecycle()
    // Saved: a rotation must not silently close the dialog asking about unsent check-offs.
    var confirmSignOut by rememberSaveable { mutableStateOf(false) }
    val (syncIcon, syncText, syncColor) = syncStatus(ui.sync)

    TabScreen(R.string.tab_more) {
        Column {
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
