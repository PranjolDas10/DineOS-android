package dev.dineos.app

import dev.dineos.api.DevicesApi
import dev.dineos.api.model.DeviceIn
import dev.dineos.app.data.AppDatabase
import dev.dineos.app.data.Landing
import dev.dineos.app.data.PushRegistrar
import dev.dineos.app.data.PushTarget
import dev.dineos.app.data.PushTokens
import dev.dineos.app.data.Session
import dev.dineos.app.data.SignOutGate
import dev.dineos.app.data.StockRepository
import dev.dineos.app.ui.CountViewModel
import dev.dineos.app.ui.TodayViewModel
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.coVerifyOrder
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import retrofit2.Response
import java.io.File
import java.io.IOException

class PushTargetTest {
    @Test
    fun `each backend target lands on its screen`() {
        assertEquals(Landing.Today, PushTarget.parse("today")?.landing)
        assertEquals(Landing.LowStock, PushTarget.parse("count")?.landing)
        // Price alerts has no screen of its own yet: it opens the alerts list, like the generic target.
        assertEquals(Landing.Alerts, PushTarget.parse("price_alerts")?.landing)
        assertEquals(Landing.Alerts, PushTarget.parse("alerts")?.landing)
    }

    @Test
    fun `an unknown or missing target opens the app and goes nowhere`() {
        assertNull(PushTarget.parse("billing"))
        assertNull(PushTarget.parse(""))
        assertNull(PushTarget.parse(null))
    }
}

class PushRegistrarTest {
    private val devices = mockk<DevicesApi>()
    private fun tokens(value: String?) = object : PushTokens { override suspend fun current() = value }

    @Test
    fun `register sends the token it is given, or the current one`() = runTest {
        coEvery { devices.registerDevice(any()) } returns Response.success(Unit)

        assertTrue(PushRegistrar(devices, tokens("current")).register("fresh"))
        coVerify { devices.registerDevice(DeviceIn(token = "fresh")) }
        assertTrue(PushRegistrar(devices, tokens("current")).register())
        coVerify { devices.registerDevice(DeviceIn(token = "current")) }
    }

    @Test
    fun `with push off nothing is sent either way`() = runTest {
        val registrar = PushRegistrar(devices, tokens(null))
        assertFalse(registrar.register())
        assertFalse(registrar.unregister())
        verify(exactly = 0) { devices wasNot io.mockk.Called }
    }

    @Test
    fun `unregister deletes this phone's token`() = runTest {
        coEvery { devices.unregisterDevice(any()) } returns Response.success(Unit)
        assertTrue(PushRegistrar(devices, tokens("abc:def")).unregister())
        coVerify { devices.unregisterDevice("abc:def") }
    }

    @Test
    fun `no network is a miss, not a crash`() = runTest {
        coEvery { devices.registerDevice(any()) } throws IOException()
        coEvery { devices.unregisterDevice(any()) } throws IOException()
        val registrar = PushRegistrar(devices, tokens("t"))
        assertFalse(registrar.register())
        assertFalse(registrar.unregister())
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class SignOutOrderTest {
    @Before fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @After fun tearDown() = Dispatchers.resetMain()

    @Test
    fun `sign-out stops refreshes, then forgets the device while the token is valid, then ends the session`() = runTest {
        val gate = mockk<SignOutGate>()
        val push = mockk<PushRegistrar>()
        val session = mockk<Session>(relaxed = true)
        val db = mockk<AppDatabase>(relaxed = true)
        coEvery { gate.stopRefreshes() } returns Unit
        coEvery { push.unregister() } returns true
        every { session.tokens } returns MutableStateFlow(null)
        val vm = TodayViewModel(
            mockk(relaxed = true), mockk(relaxed = true), session, db, mockk(relaxed = true),
            mockk(relaxed = true), mockk(relaxed = true), push, gate, File("photos"),
        )

        vm.signOut()
        // The wipe runs on Dispatchers.IO, so sign-out finishes a moment after the call returns.
        coVerify(timeout = 5_000) { session.set(null) }

        coVerifyOrder {
            gate.stopRefreshes()
            push.unregister()
            db.clearAllTables()
            session.set(null)
        }
    }

    @Test
    fun `a Count refresh in flight is cancelled and finished before sign-out wipes`() = runTest {
        val repository = mockk<StockRepository>(relaxed = true)
        every { repository.items } returns MutableStateFlow(emptyList())
        every { repository.pendingCount } returns MutableStateFlow(0)
        every { repository.offline } returns MutableStateFlow(false)
        var cancelled = false
        coEvery { repository.sync() } coAnswers {
            try { awaitCancellation() } finally { cancelled = true }
        }
        val session = mockk<Session>(relaxed = true)
        every { session.tokens } returns MutableStateFlow(null)
        val gate = SignOutGate()
        val vm = CountViewModel(repository, session, gate)

        vm.refresh()
        assertFalse(cancelled) // the sync is still waiting on the network
        gate.stopRefreshes()

        assertTrue(cancelled) // by the time sign-out may wipe, the refresh can no longer write
    }
}
