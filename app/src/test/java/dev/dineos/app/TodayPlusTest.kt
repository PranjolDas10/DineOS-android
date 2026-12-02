package dev.dineos.app

import app.cash.turbine.test
import dev.dineos.api.AuthApi
import dev.dineos.api.SchedulingApi
import dev.dineos.api.model.Me
import dev.dineos.api.model.PageStaffOut
import dev.dineos.api.model.ShiftList
import dev.dineos.api.model.ShiftOut
import dev.dineos.api.model.StaffOut
import dev.dineos.app.data.SignOutGate
import dev.dineos.app.data.PushRegistrar
import dev.dineos.app.data.AccountRepository
import dev.dineos.app.data.LocalData
import dev.dineos.app.data.Role
import dev.dineos.app.data.ChecklistRepository
import dev.dineos.app.data.ReceiptsRepository
import dev.dineos.app.data.ScheduleRepository
import dev.dineos.app.data.Session
import dev.dineos.app.data.ShiftDao
import dev.dineos.app.data.ShiftRow
import dev.dineos.app.data.StockItem
import dev.dineos.app.data.StockRepository
import dev.dineos.app.data.StockStatus
import dev.dineos.app.ui.TodayViewModel
import dev.dineos.app.ui.lowStock
import dev.dineos.app.ui.todaysShifts
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import kotlinx.coroutines.flow.flowOf
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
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
import java.io.File
import java.io.IOException
import java.math.BigDecimal
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID

private fun item(name: String, status: StockStatus, onHand: String? = "1000") =
    StockItem(name.lowercase(), name, "g", onHand?.let(::BigDecimal), BigDecimal(5000), BigDecimal(2000), status, null)

private const val NY = "America/New_York"
private fun millis(iso: String) = Instant.parse(iso).toEpochMilli()

class TodayPlusRulesTest {
    @Test
    fun `the card lists what to reorder, out before low, then by name`() {
        val items = listOf(
            item("Tomatoes", StockStatus.Low), item("Rice", StockStatus.Ok), item("Mango pulp", StockStatus.Out, "0"),
            item("Butter", StockStatus.Low), item("Salt", StockStatus.Untracked, null),
        )
        assertEquals(listOf("Mango pulp", "Butter", "Tomatoes"), lowStock(items).map { it.name })
        assertTrue(lowStock(listOf(item("Rice", StockStatus.Ok))).isEmpty())
    }

    @Test
    fun `shifts show in the restaurant zone, earliest first, and only for its today`() {
        val rows = listOf(
            ShiftRow("b", "Arjun", millis("2026-11-29T22:00:00Z"), millis("2026-11-30T04:00:00Z"), "Closer", "2026-11-29", NY, role = "Closer"),
            ShiftRow("a", "Priya", millis("2026-11-29T21:00:00Z"), millis("2026-11-30T04:00:00Z"), null, "2026-11-29", NY),
            ShiftRow("old", "Gone", millis("2026-11-28T21:00:00Z"), millis("2026-11-29T04:00:00Z"), null, "2026-11-28", NY),
        )
        // 18:00 on the 29th in New York (UTC-5): yesterday's cache is hidden, the rest is sorted.
        val shown = todaysShifts(rows, Instant.parse("2026-11-29T23:00:00Z"))
        assertEquals(listOf("Priya", "Arjun"), shown.map { it.name })
        assertEquals(16, shown.first().start.hour) // 21:00Z is 4 pm there, whatever the phone's zone
        assertEquals("Closer", shown.last().note)
        assertEquals("Closer", shown.last().role)
        assertNull(shown.first().role)
        // Seven hours later it is the 30th in New York, so the 29th's shifts are no longer today's.
        assertTrue(todaysShifts(rows, Instant.parse("2026-11-30T06:00:00Z")).isEmpty())
    }
}

class ScheduleRepositoryTest {
    private val api = mockk<SchedulingApi>()
    private val auth = mockk<AuthApi>()
    private val dao = mockk<ShiftDao>(relaxed = true)
    private val priya = UUID(1, 1)
    private val arjun = UUID(1, 2)

    private fun shift(id: Long, staff: UUID, start: String, end: String, note: String? = null, role: String? = null) =
        ShiftOut(id = UUID(9, id), staffId = staff, startsAt = start, endsAt = end, hourlyRateCents = 1500, note = note, role = role, version = 1)

    private fun staff(id: UUID, name: String, userId: UUID? = null) = StaffOut(id, name, 1500, true, userId, 1, "2026-01-01T00:00:00Z", "2026-01-01T00:00:00Z")

    private fun repository(zone: String = "UTC") = ScheduleRepository(api, AccountRepository(auth, mockk(relaxed = true) { every { account } returns flowOf(null) }), dao, Clock.fixed(Instant.parse("2026-11-29T12:00:00Z"), ZoneId.of(zone)))

    @Test
    fun `asks for the restaurant's day, not the phone's, and names every shift`() = runTest {
        coEvery { auth.me() } returns Response.success(Me(restaurant = "Spice Route Kitchen", timezone = NY, currency = "USD", today = "2026-11-29", email = null, userId = UUID.randomUUID(), tenantId = UUID.randomUUID(), role = Me.Role.owner, memberships = emptyList()))
        val start = slot<String>()
        val end = slot<String>()
        coEvery { api.listShifts(capture(start), capture(end)) } returns Response.success(
            ShiftList(listOf(shift(1, priya, "2026-11-29T21:00:00Z", "2026-11-30T04:00:00Z", "Front", "Line cook"), shift(2, arjun, "2026-11-29T22:00:00Z", "2026-11-30T04:00:00Z"))),
        )
        // Two pages of staff: the second one is fetched with the first's cursor.
        coEvery { api.listStaff(null, any()) } returns Response.success(PageStaffOut(listOf(staff(priya, "Priya")), arjun))
        coEvery { api.listStaff(arjun, any()) } returns Response.success(PageStaffOut(listOf(staff(arjun, "Arjun")), null))
        val saved = slot<List<ShiftRow>>()
        coEvery { dao.replace(capture(saved)) } returns Unit

        assertTrue(repository(zone = "Asia/Tokyo").load())

        // Midnight to midnight in New York (UTC-5 in November).
        assertEquals("2026-11-29T05:00:00Z", start.captured)
        assertEquals("2026-11-30T05:00:00Z", end.captured)
        assertEquals(listOf("Priya", "Arjun"), saved.captured.map { it.staffName })
        assertEquals(listOf(NY, NY), saved.captured.map { it.zone })
        assertEquals("Front", saved.captured.first().note)
        assertEquals("Line cook", saved.captured.first().role)
        assertNull(saved.captured.last().role)
        assertEquals("2026-11-29", saved.captured.first().day)
    }

    @Test
    fun `no staff call when nobody works today, and the phone zone stands in when me fails`() = runTest {
        coEvery { auth.me() } returns Response.error(500, "".toResponseBody())
        val start = slot<String>()
        coEvery { api.listShifts(capture(start), any()) } returns Response.success(ShiftList(emptyList()))

        assertTrue(repository(zone = "UTC").load())

        assertEquals("2026-11-29T00:00:00Z", start.captured)
        coVerify(exactly = 0) { api.listStaff(any(), any()) }
        coVerify { dao.replace(emptyList()) }
    }

    @Test
    fun `offline keeps the cache as it was`() = runTest {
        coEvery { auth.me() } throws IOException("no signal")
        coEvery { api.listShifts(any(), any()) } throws IOException("no signal")

        assertFalse(repository().load())

        coVerify(exactly = 0) { dao.replace(any()) }
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class TodayViewModelTest {
    private val checklist = mockk<ChecklistRepository>(relaxed = true)
    private val receipts = mockk<ReceiptsRepository>(relaxed = true)
    private val stock = mockk<StockRepository>(relaxed = true)
    private val schedule = mockk<ScheduleRepository>(relaxed = true)
    private val stockItems = MutableStateFlow<List<StockItem>>(emptyList())
    private val shifts = MutableStateFlow<List<ShiftRow>>(emptyList())

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        every { checklist.items } returns MutableStateFlow(emptyList())
        every { checklist.pendingCount } returns MutableStateFlow(0)
        every { checklist.offline } returns MutableStateFlow(false)
        every { receipts.pending } returns MutableStateFlow(emptyList())
        every { stock.pendingCount } returns MutableStateFlow(0)
        every { stock.items } returns stockItems
        every { schedule.shifts } returns shifts
    }

    @After
    fun tearDown() = Dispatchers.resetMain()

    private val accounts = mockk<AccountRepository>().also { coEvery { it.role() } returns Role.Owner }

    private fun vm() = TodayViewModel(checklist, mockk<AuthApi>(), mockk<Session>(relaxed = true), mockk<LocalData>(relaxed = true), accounts, receipts, stock, schedule, mockk<PushRegistrar>(relaxed = true), SignOutGate())

    @Test
    fun `the screen gets the low stock card and today's shifts from the caches`() = runTest {
        val now = System.currentTimeMillis()
        stockItems.value = listOf(item("Tomatoes", StockStatus.Low), item("Rice", StockStatus.Ok))
        // Today in UTC, with the shift spanning the present moment (unless run on a UTC midnight).
        shifts.value = listOf(ShiftRow("a", "Priya", now - 60_000, now + 3_600_000, null, LocalDate.now(ZoneId.of("UTC")).toString(), "UTC"))

        vm().ui.test {
            val ui = expectMostRecentItem()
            assertEquals(listOf("Tomatoes"), ui.lowStock.map { it.name })
            assertEquals(listOf("Priya"), ui.shifts.map { it.name })
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `an empty shift list means no shifts only after a fetch that worked`() = runTest {
        coEvery { schedule.load() } returns false
        val vm = vm()
        vm.ui.test {
            vm.refresh()
            assertFalse(expectMostRecentItem().shiftsKnown) // the fetch failed: stay quiet, say nothing
            coEvery { schedule.load() } returns true
            vm.refresh()
            assertTrue(expectMostRecentItem().shiftsKnown)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `refresh fetches the checklist, the stock and the shifts`() = runTest {
        vm().refresh()
        coVerify { checklist.sync() }
        coVerify { stock.sync() }
        coVerify { schedule.load() }
    }
}
