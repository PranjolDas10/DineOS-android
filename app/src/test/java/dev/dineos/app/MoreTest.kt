package dev.dineos.app

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import app.cash.turbine.test
import dev.dineos.api.AuthApi
import dev.dineos.api.model.RefreshIn
import dev.dineos.api.model.SwitchIn
import dev.dineos.api.model.TokenPair
import dev.dineos.app.data.Account
import dev.dineos.app.data.AccountRepository
import dev.dineos.app.data.AppPrefs
import dev.dineos.app.data.LocalData
import dev.dineos.app.data.PushRegistrar
import dev.dineos.app.data.Queues
import dev.dineos.app.data.Restaurant
import dev.dineos.app.data.RestaurantSwitcher
import dev.dineos.app.data.Role
import dev.dineos.app.data.Session
import dev.dineos.app.data.SignOutGate
import dev.dineos.app.data.SwitchResult
import dev.dineos.app.data.SyncMonitor
import dev.dineos.app.data.ThemeMode
import dev.dineos.app.data.TokenVault
import dev.dineos.app.data.Tokens
import dev.dineos.app.data.WeekShift
import dev.dineos.app.data.manages
import dev.dineos.app.ui.MoreEntry
import dev.dineos.app.ui.MoreSection
import dev.dineos.app.ui.TabKind
import dev.dineos.app.ui.fraction
import dev.dineos.app.ui.mondayOf
import dev.dineos.app.ui.moreEntries
import dev.dineos.app.ui.pct
import dev.dineos.app.ui.tabsFor
import dev.dineos.app.ui.weekDays
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.coVerifyOrder
import io.mockk.mockk
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import okhttp3.ResponseBody.Companion.toResponseBody
import retrofit2.Response
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID

class RoleGatingTest {
    @Test
    fun `owners and managers manage, staff and the unknown do not`() {
        assertTrue(Role.Owner.manages)
        assertTrue(Role.Manager.manages)
        assertFalse(Role.Staff.manages)
        // Not loaded yet: show too little rather than offer calls the server will refuse.
        assertFalse((null as Role?).manages)
    }

    @Test
    fun `an unknown role string parses to nothing`() {
        assertEquals(Role.Staff, Role.parse("staff"))
        assertNull(Role.parse("admin"))
        assertNull(Role.parse(null))
    }

    @Test
    fun `staff have no Orders tab, everyone else has all five`() {
        assertEquals(listOf(TabKind.Today, TabKind.Scan, TabKind.Count, TabKind.More), tabsFor(Role.Staff))
        assertEquals(TabKind.entries, tabsFor(Role.Owner))
        assertEquals(TabKind.entries, tabsFor(Role.Manager))
        assertFalse(TabKind.Orders in tabsFor(null))
    }

    @Test
    fun `staff lose schedule, costs and price alerts but keep suppliers, waste, alerts, sync and settings`() {
        val staff = moreEntries(Role.Staff)
        assertEquals(
            listOf(MoreEntry.Suppliers, MoreEntry.Waste, MoreEntry.Alerts, MoreEntry.Sync, MoreEntry.Settings),
            staff,
        )
        assertEquals(MoreEntry.entries, moreEntries(Role.Owner))
    }

    @Test
    fun `more is split under three headings, and staff do not see the customers`() {
        assertEquals(MoreSection.entries, moreEntries(Role.Owner).map { it.section }.distinct())
        assertTrue(MoreEntry.Customers in moreEntries(Role.Manager))
        assertFalse(MoreEntry.Customers in moreEntries(Role.Staff))
        // Staff still get the two sections that have something for them, and no empty heading.
        assertEquals(listOf(MoreSection.Kitchen, MoreSection.App), moreEntries(Role.Staff).map { it.section }.distinct())
    }
}

class ThemePrefsTest {
    // In memory: the real file store renames a temp file over its file, which Windows refuses
    // while a reader holds it open. What is tested is AppPrefs' keys and its forget rule.
    private class MemoryStore : DataStore<Preferences> {
        private val state = MutableStateFlow(emptyPreferences())
        override val data: Flow<Preferences> = state
        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences) = transform(state.value).also { state.value = it }
    }

    private fun prefs() = AppPrefs(MemoryStore())

    @Test
    fun `the theme defaults to the system's and is remembered`() = runTest {
        val prefs = prefs()
        assertEquals(ThemeMode.System, prefs.theme.first())
        prefs.setTheme(ThemeMode.Dark)
        assertEquals(ThemeMode.Dark, prefs.theme.first())
        prefs.theme.test {
            assertEquals(ThemeMode.Dark, awaitItem())
            prefs.setTheme(ThemeMode.Light)
            assertEquals(ThemeMode.Light, awaitItem())
        }
    }

    @Test
    fun `forgetting a restaurant keeps the theme but not the account or the last sync`() = runTest {
        val prefs = prefs()
        prefs.setTheme(ThemeMode.Dark)
        prefs.saveAccount(Account("t1", "Spice Route Kitchen", "owner", "America/Toronto", listOf(Restaurant("t1", "Spice Route Kitchen", "owner"))))
        prefs.setLastSync(123L)

        prefs.forgetTenant()

        assertEquals(ThemeMode.Dark, prefs.theme.first())
        assertNull(prefs.account.first())
        assertNull(prefs.lastSync.first())
    }

    @Test
    fun `an unreadable saved theme falls back to system`() {
        assertEquals(ThemeMode.System, ThemeMode.parse("sepia"))
        assertEquals(ThemeMode.Light, ThemeMode.parse("light"))
    }
}

private class SwitchVault(var saved: Tokens?) : TokenVault {
    override suspend fun read() = saved
    override suspend fun write(tokens: Tokens?) {
        saved = tokens
    }
}

class SwitcherTest {
    private val tenant = UUID.randomUUID()
    private val auth = mockk<AuthApi>()
    private val gate = mockk<SignOutGate>()
    private val push = mockk<PushRegistrar>()
    private val monitor = mockk<SyncMonitor>()
    private val local = mockk<LocalData>()
    private val accounts = mockk<AccountRepository>()
    private val vault = SwitchVault(Tokens("old-access", "old-refresh"))
    private val session = Session(vault)
    private val switcher = RestaurantSwitcher(auth, session, gate, push, monitor, local, accounts)

    private fun happyPath(unsent: Int = 0) {
        coEvery { gate.stopRefreshes() } returns Unit
        coEvery { monitor.syncNow() } returns (unsent == 0)
        every_queues(unsent)
        coEvery { push.unregister() } returns true
        coEvery { push.register(any()) } returns true
        coEvery { local.wipe() } returns Unit
        coEvery { accounts.refresh() } returns true
        coEvery { accounts.invalidate() } returns Unit
        coEvery { auth.switch(any()) } returns Response.success(TokenPair("new-access", "new-refresh", "bearer", 900))
    }

    private fun every_queues(unsent: Int) {
        io.mockk.every { monitor.queues } returns flowOf(Queues(counts = unsent))
    }

    @Test
    fun `drains, forgets the device, switches, wipes, saves the new session, then registers`() = runTest {
        session.ensureLoaded()
        happyPath()

        assertEquals(SwitchResult.Done, switcher.switchTo(tenant.toString()))

        coVerifyOrder {
            gate.stopRefreshes()
            monitor.syncNow()
            push.unregister()
            auth.switch(SwitchIn("old-refresh", tenant))
            local.wipe()
            accounts.invalidate()
            accounts.refresh()
            push.register(any())
        }
        assertEquals(Tokens("new-access", "new-refresh"), session.tokens.value)
        assertEquals(Tokens("new-access", "new-refresh"), vault.saved)
    }

    @Test
    fun `a refresh during the drain is not replayed, the switch sends the current token`() = runTest {
        session.ensureLoaded()
        happyPath()
        // A 401 in the drain made the refresher rotate the pair.
        coEvery { monitor.syncNow() } coAnswers { session.set(Tokens("rotated-access", "rotated-refresh")); true }

        assertEquals(SwitchResult.Done, switcher.switchTo(tenant.toString()))

        coVerify { auth.switch(SwitchIn("rotated-refresh", tenant)) }
        assertEquals(Tokens("new-access", "new-refresh"), session.tokens.value)
    }

    @Test
    fun `unsent work blocks the switch and touches nothing`() = runTest {
        session.ensureLoaded()
        happyPath(unsent = 3)

        assertEquals(SwitchResult.Unsent(3), switcher.switchTo(tenant.toString()))

        coVerify(exactly = 0) { auth.switch(any()) }
        coVerify(exactly = 0) { local.wipe() }
        coVerify(exactly = 0) { push.unregister() }
        assertEquals(Tokens("old-access", "old-refresh"), session.tokens.value)
    }

    @Test
    fun `no network keeps the old restaurant, its data and its alerts`() = runTest {
        session.ensureLoaded()
        happyPath()
        coEvery { auth.switch(any()) } throws ConnectException()

        assertEquals(SwitchResult.Offline, switcher.switchTo(tenant.toString()))

        coVerify(exactly = 0) { local.wipe() }
        coVerify(exactly = 0) { auth.refresh(any()) } // never sent: nothing to check
        // Unregistered before the call, so registered again: this phone still belongs there.
        coVerifyOrder {
            push.unregister()
            auth.switch(any())
            push.register(any())
        }
        assertEquals(Tokens("old-access", "old-refresh"), session.tokens.value)
    }

    @Test
    fun `a reply lost after the server spent the token signs out instead of claiming offline`() = runTest {
        session.ensureLoaded()
        happyPath()
        coEvery { auth.switch(any()) } throws SocketTimeoutException()
        coEvery { auth.refresh(any()) } returns Response.error(401, "".toResponseBody(null))

        assertEquals(SwitchResult.SignedOut, switcher.switchTo(tenant.toString()))

        coVerify { auth.refresh(RefreshIn("old-refresh")) }
        coVerify { local.wipe() }
        assertEquals(null, session.tokens.value)
    }

    @Test
    fun `a reply lost before the server acted keeps the session, rotated by the check`() = runTest {
        session.ensureLoaded()
        happyPath()
        coEvery { auth.switch(any()) } throws SocketTimeoutException()
        coEvery { auth.refresh(any()) } returns Response.success(TokenPair("probe-access", "probe-refresh", "bearer", 900))

        assertEquals(SwitchResult.Offline, switcher.switchTo(tenant.toString()))

        coVerify(exactly = 0) { local.wipe() }
        coVerify { push.register(any()) }
        assertEquals(Tokens("probe-access", "probe-refresh"), session.tokens.value)
    }

    @Test
    fun `a refused switch (not a member, session ended) keeps everything`() = runTest {
        session.ensureLoaded()
        happyPath()
        coEvery { auth.switch(any()) } returns Response.error(403, "".toResponseBody(null))

        assertEquals(SwitchResult.Refused, switcher.switchTo(tenant.toString()))

        coVerify(exactly = 0) { local.wipe() }
        coVerify { push.register(any()) }
        assertEquals(Tokens("old-access", "old-refresh"), session.tokens.value)
    }

    @Test
    fun `signed out, there is nothing to switch`() = runTest {
        vault.saved = null
        session.ensureLoaded()
        happyPath()
        assertEquals(SwitchResult.Refused, switcher.switchTo(tenant.toString()))
        coVerify(exactly = 0) { gate.stopRefreshes() }
    }
}

class WeekTest {
    private val zone = ZoneId.of("America/Toronto")

    private fun shift(id: String, startUtc: String, name: String = id) =
        WeekShift(id, name, Instant.parse(startUtc), Instant.parse(startUtc).plusSeconds(8 * 3600), null)

    @Test
    fun `the week starts on the Monday on or before the day`() {
        assertEquals(LocalDate.of(2026, 11, 23), mondayOf(LocalDate.of(2026, 11, 29))) // a Sunday
        assertEquals(LocalDate.of(2026, 11, 23), mondayOf(LocalDate.of(2026, 11, 23)))
        assertEquals(LocalDate.of(2026, 11, 23), mondayOf(LocalDate.of(2026, 11, 25)))
    }

    @Test
    fun `shifts land on the restaurant's day, not the UTC one, and empty days stay`() {
        val monday = LocalDate.of(2026, 11, 23)
        // 03:00Z on Tuesday is 22:00 on Monday in Toronto (UTC-5): Monday's shift.
        val late = shift("late", "2026-11-24T03:00:00Z")
        val tue = shift("tue", "2026-11-24T14:00:00Z")

        val days = weekDays(monday, listOf(late, tue), zone)

        assertEquals(7, days.size)
        assertEquals(listOf(late), days[0].shifts)
        assertEquals(listOf(tue), days[1].shifts)
        assertTrue(days.drop(2).all { it.shifts.isEmpty() })
        assertEquals(LocalDate.of(2026, 11, 29), days.last().day)
    }

    @Test
    fun `a dish's shares become a label and a clamped bar`() {
        assertEquals("23.4%", pct("23.40"))
        assertNull(pct(null))
        assertEquals(0.234f, fraction("23.4"), 0.0001f)
        assertEquals(1f, fraction("130"), 0f)
        assertEquals(0f, fraction(null), 0f)
        assertEquals(0f, fraction("-4"), 0f)
    }
}

class MeContractTest {
    @Test
    fun `the server's me reply decodes into an account`() {
        val json = """{"restaurant":"Spice Route Kitchen (demo)","timezone":"America/New_York","currency":"USD","today":"2026-11-29","email":"demo@dineos.dev","user_id":"01a22808-120e-7adc-95e9-47c89052d827","tenant_id":"01a22808-1193-785c-b545-de55a357aaba","role":"owner","memberships":[{"tenant_id":"01a22808-1193-785c-b545-de55a357aaba","restaurant":"Spice Route Kitchen (demo)","role":"owner"}]}"""
        val me = dev.dineos.app.di.ApiJson.decodeFromString(dev.dineos.api.model.Me.serializer(), json)
        assertEquals("owner", me.role.value)
        assertEquals(1, me.memberships.size)
    }
}
