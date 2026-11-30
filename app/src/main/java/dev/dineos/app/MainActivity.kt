package dev.dineos.app

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import dagger.hilt.android.AndroidEntryPoint
import dev.dineos.app.data.PushTarget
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
import dev.dineos.app.ui.CountViewModel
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

    // Where a tapped notification asked to go; cleared once the shell has gone there.
    private val pushTarget = MutableStateFlow<PushTarget?>(null)

    /** The app was already open (singleTop) when a notification was tapped. */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        PushTarget.parse(intent.getStringExtra(Notifications.EXTRA_TARGET))?.let { pushTarget.value = it }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        // Only on a fresh start: a rotation re-delivers the same intent and must not navigate again.
        if (savedInstanceState == null) pushTarget.value = PushTarget.parse(intent?.getStringExtra(Notifications.EXTRA_TARGET))
        lifecycleScope.launch { session.ensureLoaded() }
        setContent {
            DineTheme {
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
                            pushTarget.value = null // a tap while signed out must not steer the next person
                        }
                        LoginScreen(login)
                    }
                    else -> {
                        val target by pushTarget.collectAsStateWithLifecycle()
                        AppShell(today, count, orders, receipts, review, alerts, target, onTargetHandled = { pushTarget.value = null })
                    }
                }
            }
        }
    }
}
