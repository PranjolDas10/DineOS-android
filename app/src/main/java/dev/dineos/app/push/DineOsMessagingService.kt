package dev.dineos.app.push

import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import dagger.hilt.android.AndroidEntryPoint
import dev.dineos.app.data.PushRegistrar
import dev.dineos.app.data.Session
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import javax.inject.Inject

@AndroidEntryPoint
class DineOsMessagingService : FirebaseMessagingService() {
    @Inject lateinit var registrar: PushRegistrar
    @Inject lateinit var session: Session

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** FCM rotates the token now and then. Not signed in: nothing to tell the server, and the next
     * sign-in registers whatever the token is by then. */
    override fun onNewToken(token: String) {
        scope.launch {
            session.ensureLoaded()
            if (session.tokens.value != null) registrar.register(token)
        }
    }

    /** Only reached with the app in the foreground (in the background the system draws the
     * notification itself, and a tap carries the same data to MainActivity). */
    override fun onMessageReceived(message: RemoteMessage) {
        val data = message.data
        val n = message.notification ?: return
        Notifications.show(this, data["kind"], n.title.orEmpty(), n.body.orEmpty(), data["target"], data["alert_id"])
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }
}
