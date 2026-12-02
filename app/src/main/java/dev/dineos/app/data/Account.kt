package dev.dineos.app.data

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import dev.dineos.api.AuthApi
import dev.dineos.api.RestaurantApi
import dev.dineos.api.model.Me
import dev.dineos.api.model.ResetRequestIn
import dev.dineos.api.model.RestaurantOut
import dev.dineos.api.model.RestaurantPatch
import retrofit2.http.Body
import retrofit2.http.POST
import retrofit2.Response
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.SerializationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

/** What this person may do in this restaurant. The server enforces it (staff get 403 on orders,
 * the schedule, costs and receipt review); the app reads it only to not offer what would fail. */
enum class Role(val wire: String) {
    Owner("owner"), Manager("manager"), Staff("staff");

    companion object {
        fun parse(wire: String?): Role? = entries.firstOrNull { it.wire == wire }
    }
}

/** Owners and managers see the money and the schedule. Unknown (not loaded yet, never signed in
 * on this phone) counts as staff: showing too little for a moment beats offering calls that 403. */
val Role?.manages: Boolean get() = this == Role.Owner || this == Role.Manager

@Serializable
data class Restaurant(val tenantId: String, val name: String, val role: String)

/** Who is signed in and where, from GET /v1/auth/me. Cached so the role is known offline. */
@Serializable
data class Account(
    val tenantId: String,
    val restaurant: String,
    val role: String,
    val timezone: String,
    val memberships: List<Restaurant> = emptyList(),
) {
    val roleKind: Role? get() = Role.parse(role)
}

enum class ThemeMode(val wire: String) {
    System("system"), Light("light"), Dark("dark");

    companion object {
        fun parse(wire: String?): ThemeMode = entries.firstOrNull { it.wire == wire } ?: System
    }
}

private val THEME = stringPreferencesKey("theme")
private val ACCOUNT = stringPreferencesKey("account")
private val LAST_SYNC = longPreferencesKey("last_sync")
private val Store = Json { ignoreUnknownKeys = true }

/** Small settings and caches in one DataStore file. The theme belongs to the phone and survives
 * sign-out; the account and the last-sync time belong to a restaurant and go with [forgetTenant]. */
@Singleton
class AppPrefs @Inject constructor(private val store: DataStore<Preferences>) {
    val theme: Flow<ThemeMode> = store.data.map { ThemeMode.parse(it[THEME]) }

    suspend fun setTheme(mode: ThemeMode) {
        store.edit { it[THEME] = mode.wire }
    }

    val account: Flow<Account?> = store.data.map { prefs ->
        prefs[ACCOUNT]?.let { runCatching { Store.decodeFromString(Account.serializer(), it) }.getOrNull() }
    }

    suspend fun saveAccount(account: Account) {
        store.edit { it[ACCOUNT] = Store.encodeToString(Account.serializer(), account) }
    }

    val lastSync: Flow<Long?> = store.data.map { it[LAST_SYNC] }

    suspend fun setLastSync(epochMillis: Long) {
        store.edit { it[LAST_SYNC] = epochMillis }
    }

    suspend fun forgetTenant() {
        store.edit { it.remove(ACCOUNT); it.remove(LAST_SYNC) }
    }
}

/** The signed-in account: fetched from the server, read from the phone's copy. */
@Singleton
class AccountRepository @Inject constructor(private val auth: AuthApi, private val prefs: AppPrefs) {
    val account: Flow<Account?> = prefs.account

    suspend fun role(): Role? = prefs.account.first()?.roleKind

    private class Fetched(val at: Long, val me: Me)

    private var fetched: Fetched? = null

    // Monotonic: a wall clock set back must not keep a reply fresh forever.
    private fun now() = System.nanoTime() / 1_000_000

    /** Forget the last reply. A switch calls this so the account it fetches next is never the old one. */
    suspend fun invalidate() = flight.withLock { fetched = null }
    private val flight = Mutex()

    /** /auth/me, answered from the last reply when that is [maxAgeMillis] old or less. The app
     * asks for it at start, on opening More and before every day's shifts; one reply serves them
     * all. A caller that comes while another is on the wire waits and gets that reply, not a
     * second request. The reply only counts while it is for the restaurant this phone has saved:
     * a switch or a sign-out wipes the saved account, so nothing from before it is ever served.
     * Null when the server couldn't be reached or answered with an error. */
    suspend fun me(maxAgeMillis: Long = MeFreshMillis): Me? = flight.withLock {
        val saved = prefs.account.first()?.tenantId
        fetched?.takeIf { now() - it.at < maxAgeMillis && it.me.tenantId.toString() == saved }?.let { return@withLock it.me }
        val me = try {
            auth.me().body()
        } catch (_: IOException) {
            null
        } catch (_: SerializationException) {
            null
        }
        fetched = me?.let { Fetched(now(), it) }
        me
    }

    /** False when the server couldn't be reached or answered with an error; the copy stays. A
     * reply from the last few seconds is reused: a start-up asks from two places at once. */
    suspend fun refresh(): Boolean {
        val me = me(RefreshFreshMillis) ?: return false
        prefs.saveAccount(
            Account(
                tenantId = me.tenantId.toString(),
                restaurant = me.restaurant,
                role = me.role.value,
                timezone = me.timezone,
                memberships = me.memberships.map { Restaurant(it.tenantId.toString(), it.restaurant, it.role.value) },
            ),
        )
        return true
    }

    private companion object {
        /** For the shifts' day and zone: wrong only for this long after the restaurant's midnight. */
        const val MeFreshMillis = 30_000L
        const val RefreshFreshMillis = 5_000L
    }
}

/** The request-a-reset call, by hand: the server answers 202 with no body, which the generated
 * `Response<Any>` can't read. Unit tells Retrofit not to try. */
interface ResetApi {
    @POST("v1/auth/password-reset")
    suspend fun request(@Body body: ResetRequestIn): Response<Unit>
}

sealed interface RestaurantSaved {
    data class Done(val restaurant: RestaurantOut) : RestaurantSaved
    /** Someone saved first (the version moved): the form should reload. */
    data object Changed : RestaurantSaved
    data object Offline : RestaurantSaved
    /** The API's own words (problem+json `detail`), when it sent any. */
    data class Rejected(val detail: String?) : RestaurantSaved
}

/** The restaurant's name, time zone and currency. Live, not queued: only an owner changes them,
 * rarely, and a time zone moves every business day, so it is worth seeing the server take it. */
@Singleton
class RestaurantRepository @Inject constructor(private val api: RestaurantApi, private val accounts: AccountRepository) {
    /** Null when the server couldn't be reached or answered with an error. */
    suspend fun load(): RestaurantOut? = try {
        api.getRestaurant().body()
    } catch (_: IOException) {
        null
    } catch (_: SerializationException) {
        null
    }

    /** Sends only what differs from [current] (the copy the form was filled from), against its
     * version (If-Match), so a save can't overwrite a change made on the dashboard meanwhile. */
    suspend fun save(current: RestaurantOut, name: String, timezone: String, currency: String): RestaurantSaved = try {
        val patch = RestaurantPatch(
            name = name.trim().takeIf { it != current.name },
            timezone = timezone.trim().takeIf { it != current.timezone },
            currency = currency.trim().uppercase().takeIf { it != current.currency },
        )
        val reply = api.updateRestaurant(patch, "\"${current.version}\"")
        val saved = reply.body()
        when {
            saved != null -> {
                // The app's own copy (the name in More, the zone for "today") follows at once.
                accounts.invalidate()
                accounts.refresh()
                RestaurantSaved.Done(saved)
            }
            reply.code() == 412 -> RestaurantSaved.Changed
            else -> RestaurantSaved.Rejected(problemDetail(reply.errorBody()?.string()))
        }
    } catch (_: IOException) {
        RestaurantSaved.Offline
    } catch (_: SerializationException) {
        RestaurantSaved.Rejected(null)
    }
}
