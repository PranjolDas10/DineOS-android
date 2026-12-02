package dev.dineos.app

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import android.graphics.Color
import androidx.activity.SystemBarStyle
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import dagger.hilt.android.AndroidEntryPoint
import dev.dineos.app.data.PushTarget
import dev.dineos.app.data.ThemeMode
import dev.dineos.app.ui.MoreViewModel
import dev.dineos.app.ui.ReferenceViewModel
import dev.dineos.app.data.Session
import dev.dineos.app.push.Notifications
import dev.dineos.app.ui.AlertsViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import dev.dineos.app.ui.LoginScreen
import dev.dineos.app.ui.LoginViewModel
import dev.dineos.app.ui.OrdersViewModel
import dev.dineos.app.ui.ReceiptsViewModel
import dev.dineos.app.ui.ReviewViewModel
import dev.dineos.app.ui.AppShell
import dev.dineos.app.ui.EditViewModel
import dev.dineos.app.ui.CountViewModel
import dev.dineos.app.ui.CustomersViewModel
import dev.dineos.app.ui.TodayViewModel
import dev.dineos.app.ui.theme.DineTheme
import kotlinx.coroutines.launch
import javax.inject.Inject

@AndroidEntryPoint
class MainActivity : ComponentActivity() {
    @Inject lateinit var session: Session
    private val login: LoginViewModel by viewModels()
    private val today: TodayViewModel by viewModels()
    private val count: CountViewModel by viewModels()
    private val orders: OrdersViewModel by viewModels()
    private val receipts: ReceiptsViewModel by viewModels()
    private val review: ReviewViewModel by viewModels()
    private val alerts: AlertsViewModel by viewModels()
    private val more: MoreViewModel by viewModels()
    private val reference: ReferenceViewModel by viewModels()
    private val customers: CustomersViewModel by viewModels()
    private val edits: EditViewModel by viewModels()

    // Where a tapped notification asked to go; cleared once the shell has gone there.
    private val pushTarget = MutableStateFlow<PushTarget?>(null)

    /** The app was already open (singleTop) when a notification was tapped. */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        PushTarget.parse(intent.getStringExtra(Notifications.EXTRA_TARGET))?.let { pushTarget.value = it }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Only on a fresh start: a rotation re-delivers the same intent and must not navigate again.
        if (savedInstanceState == null) pushTarget.value = PushTarget.parse(intent?.getStringExtra(Notifications.EXTRA_TARGET))
        lifecycleScope.launch { session.ensureLoaded() }
        setContent {
            val moreUi by more.ui.collectAsStateWithLifecycle()
            val dark = when (moreUi.theme) {
                ThemeMode.System -> isSystemInDarkTheme()
                ThemeMode.Light -> false
                ThemeMode.Dark -> true
            }
            // System bar icons follow the app's theme, which the Settings switch can set apart
            // from the phone's: light icons on a light bar would vanish.
            DisposableEffect(dark) {
                enableEdgeToEdge(
                    statusBarStyle = SystemBarStyle.auto(Color.TRANSPARENT, Color.TRANSPARENT) { dark },
                    navigationBarStyle = SystemBarStyle.auto(Color.TRANSPARENT, Color.TRANSPARENT) { dark },
                )
                onDispose { }
            }
            DineTheme(moreUi.theme) {
                val loaded by session.loaded.collectAsStateWithLifecycle()
                val tokens by session.tokens.collectAsStateWithLifecycle()
                // Signed in or not is one fact, not a place to navigate to, so sign-in sits outside
                // the tabs' navigation: signing out can't leave a tab on the back stack. Nothing is
                // drawn until the saved session has been read, so a signed-in owner never sees the
                // sign-in form flash.
                when {
                    !loaded -> Unit
                    tokens == null -> {
                        // Receipts are held in memory, not the database sign-out wipes.
                        LaunchedEffect(Unit) {
                            receipts.clear()
                            review.close()
                            reference.reset()
                            customers.reset()
                            orders.reset()
                            pushTarget.value = null // a tap while signed out must not steer the next person
                        }
                        LoginScreen(login)
                    }
                    else -> {
                        val target by pushTarget.collectAsStateWithLifecycle()
                        // A switch to another restaurant keeps the session, so the sign-out reset
                        // above doesn't run: whatever the screens hold in memory is dropped here.
                        // No account yet (or wiped by a switch): ask until the server answers.
                        LaunchedEffect(moreUi.account == null) { if (moreUi.account == null) more.fetchAccountUntilKnown() }
                        // Back in the foreground: re-read the role, so a demotion made on the
                        // dashboard meanwhile closes a manager screen that is still open.
                        LifecycleStartEffect(Unit) {
                            more.refreshAccount()
                            onStopOrDispose { }
                        }
                        var tenant by remember { mutableStateOf<String?>(null) }
                        LaunchedEffect(moreUi.account?.tenantId) {
                            // The wipe empties the cached account before the new one arrives, so a
                            // switch is seen even if the account fetch right after it fails.
                            val now = moreUi.account?.tenantId
                            if (tenant != null && tenant != now) {
                                receipts.clear(); review.close(); alerts.reset(); count.reset(); reference.reset(); customers.reset(); orders.reset()
                            }
                            tenant = now
                        }
                        AppShell(today, count, orders, receipts, review, alerts, more, reference, customers, edits, target, onTargetHandled = { pushTarget.value = null })
                    }
                }
            }
        }
    }
}
