package dev.dineos.app.data

import android.content.Context
import com.google.firebase.FirebaseApp
import com.google.firebase.messaging.FirebaseMessaging
import dev.dineos.api.DevicesApi
import dev.dineos.api.model.DeviceIn
import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume

/** Where a tapped notification opens. The keys are the backend's `data.target` values, so a new
 * target is a new case here and nowhere else. */
enum class PushTarget(val key: String, val landing: Landing) {
    Today("today", Landing.Today),
    Count("count", Landing.LowStock),
    // The backend names price alerts and the generic list apart; both open the alerts list until
    // a dedicated Price alerts screen exists.
    PriceAlerts("price_alerts", Landing.Alerts),
    Alerts("alerts", Landing.Alerts);

    companion object {
        /** null for anything this version doesn't know: the app just opens, rather than guessing. */
        fun parse(key: String?): PushTarget? = entries.firstOrNull { it.key == key }
    }
}

/** The screens a notification can land on. */
enum class Landing { Today, LowStock, Alerts }

/** This phone's FCM token. An interface because Firebase needs Play services and a project
 * config, neither of which exist in a JVM test or in a build without google-services.json. */
interface PushTokens {
    /** null when push is off on this build, or the token can't be had right now. */
    suspend fun current(): String?
}

@Singleton
class FirebasePushTokens @Inject constructor(@dagger.hilt.android.qualifiers.ApplicationContext private val context: Context) : PushTokens {
    override suspend fun current(): String? {
        // Without google-services.json Firebase never initializes, and asking it for anything
        // throws. This check is what lets the app run with push off.
        if (FirebaseApp.getApps(context).isEmpty()) return null
        return suspendCancellableCoroutine { cont ->
            // .result throws on a failed task, so it is only read after isSuccessful.
            FirebaseMessaging.getInstance().token.addOnCompleteListener { cont.resume(if (it.isSuccessful) it.result else null) }
        }
    }
}

/** Tells the server which phone to notify. Every call is safe to repeat: the server upserts by
 * token on register and treats an unknown token as already gone on unregister. */
@Singleton
class PushRegistrar @Inject constructor(private val devices: DevicesApi, private val tokens: PushTokens) {
    /** Sign-in, app start and a rotated token all call this. [token] is given when FCM just handed
     * it over. Returns whether the server has it; a miss is retried on the next app start. */
    suspend fun register(token: String? = null): Boolean {
        val t = token ?: tokens.current() ?: return false
        return try {
            devices.registerDevice(DeviceIn(token = t)).isSuccessful
        } catch (_: IOException) {
            false
        }
    }

    /** Must run while the access token is still valid: the server deletes by the signed-in
     * restaurant, and after sign-out there is no one to ask as. Best effort: sign-out can't wait
     * on a network, and a dead token is dropped by the server on its first failed send. */
    suspend fun unregister(): Boolean {
        val t = tokens.current() ?: return false
        return try {
            devices.unregisterDevice(t).isSuccessful
        } catch (_: IOException) {
            false
        }
    }
}
