package dev.dineos.app.data

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import dev.dineos.api.AuthApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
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

    /** False when the server couldn't be reached or answered with an error; the copy stays. */
    suspend fun refresh(): Boolean = try {
        val me = auth.me().body()
        if (me == null) {
            false
        } else {
            prefs.saveAccount(
                Account(
                    tenantId = me.tenantId.toString(),
                    restaurant = me.restaurant,
                    role = me.role.value,
                    timezone = me.timezone,
                    memberships = me.memberships.map { Restaurant(it.tenantId.toString(), it.restaurant, it.role.value) },
                ),
            )
            true
        }
    } catch (_: IOException) {
        false
    } catch (_: SerializationException) {
        false
    }
}
