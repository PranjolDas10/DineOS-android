package dev.dineos.app

import dev.dineos.api.DevicesApi
import dev.dineos.api.model.DeviceIn
import dev.dineos.app.data.LocalData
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
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequest
import androidx.work.WorkManager
import okhttp3.ResponseBody.Companion.toResponseBody
import retrofit2.Response
import java.io.File
import java.io.IOException

class PushTargetTest {
    @Test
    fun `each backend target lands on its screen`() {
        assertEquals(Landing.Today, PushTarget.parse("today")?.landing)
        assertEquals(Landing.LowStock, PushTarget.parse("count")?.landing)
        assertEquals(Landing.PriceAlerts, PushTarget.parse("price_alerts")?.landing)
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
    private val work = mockk<WorkManager>(relaxed = true)
    private fun tokens(value: String?) = object : PushTokens { override suspend fun current() = value }

    @Test
    fun `register sends the token it is given, or the current one`() = runTest {
        coEvery { devices.registerDevice(any()) } returns Response.success(Unit)

        assertTrue(PushRegistrar(devices, tokens("current"), work).register("fresh"))
        coVerify { devices.registerDevice(DeviceIn(token = "fresh")) }
        assertTrue(PushRegistrar(devices, tokens("current"), work).register())
        coVerify { devices.registerDevice(DeviceIn(token = "current")) }
    }

    @Test
    fun `with push off nothing is sent either way`() = runTest {
        val registrar = PushRegistrar(devices, tokens(null), work)
        assertFalse(registrar.register())
        assertFalse(registrar.unregister())
        verify(exactly = 0) { devices wasNot io.mockk.Called }
    }

    @Test
    fun `unregister deletes this phone's token`() = runTest {
        coEvery { devices.unregisterDevice(any()) } returns Response.success(Unit)
        assertTrue(PushRegistrar(devices, tokens("abc:def"), work).unregister())
        coVerify { devices.unregisterDevice("abc:def") }
    }

    @Test
    fun `no network is a miss, not a crash`() = runTest {
        coEvery { devices.registerDevice(any()) } throws IOException()
        coEvery { devices.unregisterDevice(any()) } throws IOException()
        val registrar = PushRegistrar(devices, tokens("t"), work)
        assertFalse(registrar.register())
        assertFalse(registrar.unregister())
    }

    @Test
    fun `a miss a retry can fix is handed to WorkManager, a refusal is not`() = runTest {
        val registrar = PushRegistrar(devices, tokens("t"), work)
        coEvery { devices.registerDevice(any()) } throws IOException()
        assertFalse(registrar.register())
        verify(exactly = 1) { work.enqueueUniqueWork(any<String>(), ExistingWorkPolicy.KEEP, any<OneTimeWorkRequest>()) }

        coEvery { devices.registerDevice(any()) } returns Response.error(503, "".toResponseBody(null))
        assertNull(registrar.attempt())

        coEvery { devices.registerDevice(any()) } returns Response.error(401, "".toResponseBody(null))
        assertFalse(registrar.register())
        verify(exactly = 1) { work.enqueueUniqueWork(any<String>(), any(), any<OneTimeWorkRequest>()) }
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
        val local = mockk<LocalData>(relaxed = true)
        coEvery { gate.stopRefreshes() } returns Unit
        coEvery { push.unregister() } returns true
        every { session.tokens } returns MutableStateFlow(null)
        val vm = TodayViewModel(
            mockk(relaxed = true), mockk(relaxed = true), session, local, mockk(relaxed = true), mockk(relaxed = true),
            mockk(relaxed = true), mockk(relaxed = true), push, gate,
        )

        vm.signOut()
        // The wipe runs on Dispatchers.IO, so sign-out finishes a moment after the call returns.
        coVerify(timeout = 5_000) { session.set(null) }

        coVerifyOrder {
            gate.stopRefreshes()
            push.unregister()
            local.wipe()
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
        val vm = CountViewModel(repository, noEdits(), session, gate)

        vm.refresh()
        assertFalse(cancelled) // the sync is still waiting on the network
        gate.stopRefreshes()

        assertTrue(cancelled) // by the time sign-out may wipe, the refresh can no longer write
    }
}
