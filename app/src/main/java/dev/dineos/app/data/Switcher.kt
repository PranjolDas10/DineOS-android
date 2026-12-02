package dev.dineos.app.data

import dev.dineos.api.AuthApi
import dev.dineos.api.model.RefreshIn
import dev.dineos.api.model.SwitchIn
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.net.ConnectException
import java.net.UnknownHostException
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

sealed interface SwitchResult {
    data object Done : SwitchResult
    /** [count] unsent changes that only this phone holds; nothing was changed. */
    data class Unsent(val count: Int) : SwitchResult
    data object Offline : SwitchResult
    data object Refused : SwitchResult
    /** The switch went through but its reply was lost: the phone was signed out. */
    data object SignedOut : SwitchResult
}

/** Moves the signed-in person to another of their restaurants.
 *
 * Unsent work (counts, waste, check-offs, photos) is ids and quantities of the old restaurant: sent
 * under the new one it would 404 and be dropped. So the switch first tries to send it, and if
 * anything is still left (no signal) it refuses and says how much, rather than delete the owner's
 * work. Blocking costs the owner one retry with signal; draining silently could lose a count.
 *
 * Order matters: everything that can fail without side effects comes first (drain, the server
 * call), the wipe comes only once the server has accepted, and the push device is unregistered
 * from the old restaurant before and registered with the new one after. */
@Singleton
class RestaurantSwitcher @Inject constructor(
    private val auth: AuthApi,
    private val session: Session,
    private val gate: SignOutGate,
    private val push: PushRegistrar,
    private val monitor: SyncMonitor,
    private val local: LocalData,
    private val accounts: AccountRepository,
) {
    suspend fun switchTo(tenantId: String): SwitchResult {
        if (session.tokens.value == null) return SwitchResult.Refused
        // A refresh still in flight would refill the caches about to be wiped.
        gate.stopRefreshes()
        monitor.syncNow()
        val unsent = monitor.queues.first().total
        if (unsent > 0) return SwitchResult.Unsent(unsent)

        // While the old access token still works: the server forgets the device by restaurant.
        withTimeoutOrNull(5_000) { push.unregister() }
        // Read now, not at the top: the drain and the unregister above are API calls, and a 401 in
        // one of them rotates the refresh token. Sending the old one would replay a spent token,
        // which the server treats as theft and answers by ending the whole session.
        val current = session.tokens.value ?: return SwitchResult.Refused
        val pair = try {
            auth.switch(SwitchIn(refreshToken = current.refresh, tenantId = UUID.fromString(tenantId))).body()
        } catch (e: IOException) {
            if (e !is ConnectException && e !is UnknownHostException && !stillMine(current)) {
                // The switch reached the server and spent the token, but its reply (the new pair)
                // was lost. This sign-in is over: end it here rather than on some later 401.
                withContext(NonCancellable) {
                    runCatching { local.wipe() }
                    session.replace(current.refresh, null)
                }
                return SwitchResult.SignedOut
            }
            push.register() // nothing changed: keep alerts coming from the restaurant we're still in
            return SwitchResult.Offline
        } catch (_: SerializationException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
        if (pair == null) {
            push.register()
            return SwitchResult.Refused
        }
        // The old refresh token is spent from here on. Leaving now (the screen closing, a failed
        // wipe) would strand the phone on a dead token, so the rest cannot be cancelled and a wipe
        // that throws must not stop the new pair from being saved.
        return withContext(NonCancellable) {
            runCatching { local.wipe() }
            if (!session.replace(current.refresh, Tokens(pair.accessToken, pair.refreshToken))) return@withContext SwitchResult.Refused
            // /me gives the role the whole UI is gated on; a weak signal gets a second try.
            accounts.invalidate()
            if (!accounts.refresh()) accounts.refresh()
            push.register()
            SwitchResult.Done
        }
    }

    /** After a switch whose reply never came: false only when the server says [current]'s refresh
     * token is spent (a 401), which means the switch went through. A refresh that works means it
     * didn't, and rotates the pair as any refresh would. No answer at all: assume it didn't, and
     * the next 401 settles it. */
    private suspend fun stillMine(current: Tokens): Boolean = withContext(NonCancellable) {
        // Not cancellable: a refresh the server ran must have its new pair saved.
        val reply = try {
            auth.refresh(RefreshIn(current.refresh))
        } catch (_: IOException) {
            return@withContext true
        } catch (_: SerializationException) {
            return@withContext true
        }
        reply.body()?.let { session.replace(current.refresh, Tokens(it.accessToken, it.refreshToken)) }
        reply.code() != 401
    }
}
