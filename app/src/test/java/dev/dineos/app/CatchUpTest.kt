package dev.dineos.app

import dev.dineos.api.AuthApi
import dev.dineos.api.RestaurantApi
import dev.dineos.api.SchedulingApi
import dev.dineos.api.model.Me
import dev.dineos.api.model.PageStaffOut
import dev.dineos.api.model.ResetRequestIn
import dev.dineos.api.model.RestaurantOut
import dev.dineos.api.model.RestaurantPatch
import dev.dineos.api.model.ShiftList
import dev.dineos.api.model.ShiftOut
import dev.dineos.api.model.StaffOut
import dev.dineos.app.data.AccountRepository
import dev.dineos.app.data.AppPrefs
import dev.dineos.app.data.ResetApi
import dev.dineos.app.data.RestaurantRepository
import dev.dineos.app.data.RestaurantSaved
import dev.dineos.app.data.ScheduleRepository
import dev.dineos.app.data.Session
import dev.dineos.app.data.ShiftDao
import dev.dineos.app.data.UploadFailure
import dev.dineos.app.ui.LoginViewModel
import dev.dineos.app.ui.restaurantProblem
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import retrofit2.Response
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID

class UploadFailureTest {
    @Test
    fun `a storage refusal and an API refusal are told apart, with their status`() {
        assertEquals(UploadFailure(UploadFailure.Kind.Storage, 403), UploadFailure.of(IOException("storage HTTP 403")))
        assertEquals(UploadFailure(UploadFailure.Kind.Server, 500), UploadFailure.of(IOException("HTTP 500")))
    }

    @Test
    fun `network failures say what happened, not a stack trace`() {
        assertEquals(UploadFailure.Kind.Unreachable, UploadFailure.of(ConnectException("refused")).kind)
        assertEquals(UploadFailure.Kind.Unreachable, UploadFailure.of(UnknownHostException("x")).kind)
        assertEquals(UploadFailure.Kind.Timeout, UploadFailure.of(SocketTimeoutException("timeout")).kind)
        assertEquals(UploadFailure.Kind.Other, UploadFailure.of(IOException("boom")).kind)
    }
}

class RestaurantFormTest {
    @Test
    fun `the form catches what the server would refuse`() {
        assertNull(restaurantProblem("Spice Route Kitchen", "America/Toronto", "CAD"))
        assertNull(restaurantProblem("Spice Route Kitchen", "UTC", "cad"))
        assertEquals(R.string.restaurant_bad_name, restaurantProblem("  ", "America/Toronto", "CAD"))
        assertEquals(R.string.restaurant_bad_name, restaurantProblem("x".repeat(101), "America/Toronto", "CAD"))
        assertEquals(R.string.restaurant_bad_timezone, restaurantProblem("A", "Toronto", "CAD"))
        assertEquals(R.string.restaurant_bad_timezone, restaurantProblem("A", "Mars/Olympus", "CAD"))
        assertEquals(R.string.restaurant_bad_currency, restaurantProblem("A", "UTC", "CA"))
        assertEquals(R.string.restaurant_bad_currency, restaurantProblem("A", "UTC", "C4D"))
    }
}

class RestaurantRepositoryTest {
    private val api = mockk<RestaurantApi>()
    private val accounts = mockk<AccountRepository>(relaxed = true)
    private val repository = RestaurantRepository(api, accounts)
    private val current = RestaurantOut(name = "Spice Route Kitchen", timezone = "America/Toronto", currency = "CAD", version = 3)

    @Test
    fun `sends only what changed, against the version it was read at`() = runTest {
        val patch = slot<RestaurantPatch>()
        coEvery { api.updateRestaurant(capture(patch), "\"3\"") } returns Response.success(current.copy(name = "Spice Route Kitchen Downtown", version = 4))

        val result = repository.save(current, " Spice Route Kitchen Downtown ", "America/Toronto", "cad")

        assertEquals(RestaurantPatch(name = "Spice Route Kitchen Downtown", timezone = null, currency = null), patch.captured)
        assertEquals(4, (result as RestaurantSaved.Done).restaurant.version)
        coVerify { accounts.refresh() } // the name in More follows
    }

    @Test
    fun `a moved version is reported as changed, not as a failure`() = runTest {
        coEvery { api.updateRestaurant(any(), any()) } returns Response.error(412, "".toResponseBody())
        assertEquals(RestaurantSaved.Changed, repository.save(current, "New", "America/Toronto", "CAD"))
    }

    @Test
    fun `a refusal carries the server's words and a dropped connection changes nothing`() = runTest {
        coEvery { api.updateRestaurant(any(), any()) } returns Response.error(403, """{"detail":"Owners only."}""".toResponseBody())
        assertEquals(RestaurantSaved.Rejected("Owners only."), repository.save(current, "New", "America/Toronto", "CAD"))

        coEvery { api.updateRestaurant(any(), any()) } throws IOException("down")
        assertEquals(RestaurantSaved.Offline, repository.save(current, "New", "America/Toronto", "CAD"))
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class ForgotPasswordTest {
    private val reset = mockk<ResetApi>()
    private val vm = LoginViewModel(mockk<AuthApi>(), reset, mockk<Session>(relaxed = true))

    @Before
    fun main() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @After
    fun back() = Dispatchers.resetMain()

    @Test
    fun `opens with the email already typed and sends it trimmed`() = runTest {
        val sent = slot<ResetRequestIn>()
        coEvery { reset.request(capture(sent)) } returns Response.success(Unit)
        vm.email = " owner@example.com "

        vm.openReset()
        assertEquals("owner@example.com", vm.resetEmail)
        vm.requestReset()

        assertEquals("owner@example.com", sent.captured.email)
        assertTrue(vm.resetSent)
        assertEquals(R.string.reset_sent, vm.resetNote)
    }

    @Test
    fun `says why it failed and lets the person try again`() = runTest {
        vm.openReset()
        vm.resetEmail = "nobody"
        coEvery { reset.request(any()) } returns Response.error(422, "".toResponseBody())
        vm.requestReset()
        assertEquals(R.string.reset_bad_email, vm.resetNote)
        assertFalse(vm.resetSent)

        coEvery { reset.request(any()) } returns Response.error(429, "".toResponseBody())
        vm.requestReset()
        assertEquals(R.string.login_slow_down, vm.resetNote)

        coEvery { reset.request(any()) } throws IOException("offline")
        vm.requestReset()
        assertEquals(R.string.login_offline, vm.resetNote)
        assertTrue(vm.canRequestReset)
    }

    @Test
    fun `a blank address sends nothing`() = runTest {
        vm.openReset()
        assertFalse(vm.canRequestReset)
        vm.requestReset()
        coVerify(exactly = 0) { reset.request(any()) }
    }
}

class MyShiftsTest {
    private val api = mockk<SchedulingApi>()
    private val auth = mockk<AuthApi>()
    private val me = UUID(7, 7)
    private val priya = UUID(1, 1)
    private val arjun = UUID(1, 2)

    private fun shift(id: Long, staff: UUID) =
        ShiftOut(id = UUID(9, id), staffId = staff, startsAt = "2026-11-24T14:00:00Z", endsAt = "2026-11-24T22:00:00Z", hourlyRateCents = 1500, note = null, role = null, version = 1)

    private fun staff(id: UUID, name: String, userId: UUID?) = StaffOut(id, name, 1500, true, userId, 1, "2026-01-01T00:00:00Z", "2026-01-01T00:00:00Z")

    @Test
    fun `a shift is mine when its staff member is linked to the person signed in`() = runTest {
        val prefs = mockk<AppPrefs>(relaxed = true) { every { account } returns flowOf(null) }
        coEvery { auth.me() } returns Response.success(
            Me(restaurant = "R", timezone = "UTC", currency = "USD", today = "2026-11-24", email = null, userId = me, tenantId = UUID.randomUUID(), role = Me.Role.manager, memberships = emptyList()),
        )
        coEvery { api.listShifts(any(), any()) } returns Response.success(ShiftList(listOf(shift(1, priya), shift(2, arjun))))
        coEvery { api.listStaff(any(), any()) } returns Response.success(PageStaffOut(listOf(staff(priya, "Priya", me), staff(arjun, "Arjun", UUID(7, 8))), null))
        val schedule = ScheduleRepository(api, AccountRepository(auth, prefs), mockk<ShiftDao>(relaxed = true), Clock.fixed(Instant.parse("2026-11-24T12:00:00Z"), ZoneId.of("UTC")))

        val week = schedule.week(LocalDate.of(2026, 11, 23), ZoneId.of("UTC"))!!

        assertEquals(listOf("Arjun" to false, "Priya" to true), week.map { it.name to it.mine }) // same start: by name
    }
}
