package dev.dineos.app.data

import dev.dineos.api.AuthApi
import dev.dineos.api.model.SwitchIn
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

sealed interface SwitchResult {
    data object Done : SwitchResult
    /** [count] unsent changes that only this phone holds; nothing was changed. */
    data class Unsent(val count: Int) : SwitchResult
    data object Offline : SwitchResult
    data object Refused : SwitchResult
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
        val current = session.tokens.value ?: return SwitchResult.Refused
        // A refresh still in flight would refill the caches about to be wiped.
        gate.stopRefreshes()
        monitor.syncNow()
        val unsent = monitor.queues.first().total
        if (unsent > 0) return SwitchResult.Unsent(unsent)

        // While the old access token still works: the server forgets the device by restaurant.
        withTimeoutOrNull(5_000) { push.unregister() }
        val pair = try {
            auth.switch(SwitchIn(refreshToken = current.refresh, tenantId = UUID.fromString(tenantId))).body()
        } catch (_: IOException) {
            push.register() // nothing changed: keep alerts coming from the restaurant we're still in
            return SwitchResult.Offline
        }
        if (pair == null) {
            push.register()
            return SwitchResult.Refused
        }
        // The old refresh token is spent from here on, so the new pair is saved right after the wipe.
        local.wipe()
        if (!session.replace(current.refresh, Tokens(pair.accessToken, pair.refreshToken))) return SwitchResult.Refused
        accounts.refresh()
        push.register()
        return SwitchResult.Done
    }
}
