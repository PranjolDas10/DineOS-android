package dev.dineos.app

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
import dev.dineos.app.data.Session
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

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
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
                        }
                        LoginScreen(login)
                    }
                    else -> AppShell(today, count, orders, receipts, review)
                }
            }
        }
    }
}
