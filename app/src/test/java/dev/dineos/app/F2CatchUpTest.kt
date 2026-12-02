package dev.dineos.app

import app.cash.turbine.test
import dev.dineos.api.AlertsApi
import dev.dineos.api.AuthApi
import dev.dineos.api.ReceiptsApi
import dev.dineos.api.SchedulingApi
import dev.dineos.api.model.MyShiftList
import dev.dineos.api.model.MyShiftOut
import dev.dineos.api.model.ReceiptOut
import dev.dineos.api.model.UnreadCount
import dev.dineos.app.data.AccountRepository
import dev.dineos.app.data.ChecklistRepository
import dev.dineos.app.data.LocalData
import dev.dineos.app.data.PushRegistrar
import dev.dineos.app.data.ReceiptsRepository
import dev.dineos.app.data.Role
import dev.dineos.app.data.ScheduleRepository
import dev.dineos.app.data.Session
import dev.dineos.app.data.ShiftDao
import dev.dineos.app.data.ShiftRow
import dev.dineos.app.data.SignOutGate
import dev.dineos.app.data.StockRepository
import dev.dineos.app.data.Tokens
import dev.dineos.app.ui.AlertsViewModel
import dev.dineos.app.ui.ReceiptsViewModel
import dev.dineos.app.ui.TodayViewModel
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import okhttp3.OkHttpClient
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import retrofit2.Response
import java.io.File
import java.io.IOException
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.util.UUID

private fun failedReceipt() = ReceiptOut(
    id = UUID(5, 5), status = "failed", supplierName = null, receiptDate = null, totalCents = null, model = null,
    promptVersion = null, inputTokens = null, outputTokens = null, failureReason = "Couldn't reach the receipt reader.", version = 3,
    createdAt = "2026-12-01T10:00:00Z", updatedAt = "2026-12-01T10:05:00Z",
)

@OptIn(ExperimentalCoroutinesApi::class)
class RetryReceiptTest {
    @Before fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @After fun tearDown() = Dispatchers.resetMain()

    private val repo = mockk<ReceiptsRepository>(relaxed = true)
    private val accounts = mockk<AccountRepository>(relaxed = true).also {
        coEvery { it.role() } returns Role.Owner
        every { it.account } returns flowOf(null)
    }

    @Test
    fun `a failed receipt is not asked about again, until it is retried`() = runTest {
        val failed = failedReceipt()
        coEvery { repo.queued() } returns 0
        every { repo.pending } returns flowOf(emptyList())
        every { repo.lastFailure } returns MutableStateFlow(null)
        coEvery { repo.retry(any()) } returns true
        coEvery { repo.recent() } returnsMany listOf(listOf(failed), listOf(failed.copy(status = "uploaded", failureReason = null)))
        val vm = ReceiptsViewModel(repo, accounts)

        val watching = launch { vm.watch() }
        runCurrent()
        advanceTimeBy(25_000) // nothing is being read: only the slow idle check, due at 30 s
        coVerify(exactly = 1) { repo.recent() }

        vm.retry(failed)
        runCurrent()

        // The retry reloads once, and wakes the watcher, which asks again at once instead of in 30 s.
        coVerify { repo.retry(failed.id.toString()) }
        coVerify(exactly = 3) { repo.recent() }
        vm.ui.test {
            assertEquals("uploaded", expectMostRecentItem().receipts!!.single().status)
            cancelAndIgnoreRemainingEvents()
        }
        watching.cancel()
    }

    @Test
    fun `a retry the server did not take puts the failed row back instead of leaving it reading`() = runTest {
        val failed = failedReceipt()
        every { repo.pending } returns flowOf(emptyList())
        every { repo.lastFailure } returns MutableStateFlow(null)
        coEvery { repo.retry(any()) } returns false
        coEvery { repo.recent() } returnsMany listOf(listOf(failed), null) // then offline: no reload either
        val vm = ReceiptsViewModel(repo, accounts)
        vm.ui.test {
            vm.load()
            vm.retry(failed)
            assertEquals("failed", expectMostRecentItem().receipts!!.single().status)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `only a failed receipt can be retried`() = runTest {
        ReceiptsViewModel(repo, accounts).retry(failedReceipt().copy(status = "parsed"))
        coVerify(exactly = 0) { repo.retry(any()) }
    }
}

class ReceiptsRepositoryRetryTest {
    private val api = mockk<ReceiptsApi>()
    private fun repository() = ReceiptsRepository(api, mockk(), mockk(), mockk(relaxed = true), mockk(relaxed = true), OkHttpClient(), File("."))

    @Test
    fun `retry is true when the server took it, false for a 409 or no signal`() = runTest {
        val id = UUID(5, 5)
        coEvery { api.retryReceipt(id) } returns Response.success(failedReceipt().copy(status = "uploaded"))
        assertTrue(repository().retry(id.toString()))
        coEvery { api.retryReceipt(id) } returns Response.error(409, "{}".toResponseBody())
        assertFalse(repository().retry(id.toString()))
        coEvery { api.retryReceipt(id) } throws IOException("no signal")
        assertFalse(repository().retry(id.toString()))
    }
}

class StaffShiftsTest {
    private val api = mockk<SchedulingApi>()
    private val auth = mockk<AuthApi>()
    private val dao = mockk<ShiftDao>(relaxed = true)
    private val schedule = ScheduleRepository(
        api,
        AccountRepository(auth, mockk(relaxed = true) { every { account } returns flowOf(null) }),
        dao,
        Clock.fixed(Instant.parse("2026-11-29T12:00:00Z"), ZoneId.of("UTC")),
    )

    @Test
    fun `staff ask for their own shifts - no schedule, no staff list, and the rows carry no name`() = runTest {
        coEvery { auth.me() } returns Response.error(500, "".toResponseBody())
        val start = slot<String>()
        coEvery { api.myShifts(capture(start), any()) } returns Response.success(
            MyShiftList(listOf(MyShiftOut(UUID(9, 1), UUID(1, 1), "2026-11-29T16:00:00Z", "2026-11-30T00:00:00Z", "Opening", "Line cook"))),
        )
        val saved = slot<List<ShiftRow>>()
        coEvery { dao.replace(capture(saved)) } returns Unit

        assertTrue(schedule.load(mineOnly = true))

        assertEquals("2026-11-29T00:00:00Z", start.captured)
        assertEquals(listOf("" to "Line cook"), saved.captured.map { it.staffName to it.role })
        assertEquals("Opening", saved.captured.single().note)
        coVerify(exactly = 0) { api.listShifts(any(), any()) }
        coVerify(exactly = 0) { api.listStaff(any(), any()) }
    }

    @Test
    fun `a refused call keeps the cache`() = runTest {
        coEvery { auth.me() } returns Response.error(500, "".toResponseBody())
        coEvery { api.myShifts(any(), any()) } returns Response.error(403, "".toResponseBody())
        assertFalse(schedule.load(mineOnly = true))
        coVerify(exactly = 0) { dao.replace(any()) }
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class TodayRoleShiftsTest {
    private val checklist = mockk<ChecklistRepository>(relaxed = true)
    private val schedule = mockk<ScheduleRepository>(relaxed = true)
    private val accounts = mockk<AccountRepository>()

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        every { checklist.items } returns MutableStateFlow(emptyList())
        every { checklist.pendingCount } returns MutableStateFlow(0)
        every { checklist.offline } returns MutableStateFlow(false)
        every { schedule.shifts } returns MutableStateFlow(emptyList())
    }

    @After fun tearDown() = Dispatchers.resetMain()

    private fun vm(role: Role?): TodayViewModel {
        coEvery { accounts.role() } returns role
        coEvery { accounts.refresh() } returns false
        return TodayViewModel(
            checklist, mockk<AuthApi>(), mockk<Session>(relaxed = true), mockk<LocalData>(relaxed = true), accounts,
            mockk(relaxed = true) { every { pending } returns flowOf(emptyList()) },
            mockk<StockRepository>(relaxed = true) { every { pendingCount } returns MutableStateFlow(0); every { items } returns MutableStateFlow(emptyList()) },
            schedule, mockk<PushRegistrar>(relaxed = true), SignOutGate(),
        )
    }

    @Test
    fun `staff load their own shifts and the card says so`() = runTest {
        coEvery { schedule.load(mineOnly = true) } returns true
        val vm = vm(Role.Staff)
        vm.ui.test {
            vm.refresh()
            val ui = expectMostRecentItem()
            assertTrue(ui.mineOnly)
            assertTrue(ui.shiftsKnown)
            cancelAndIgnoreRemainingEvents()
        }
        coVerify(exactly = 0) { schedule.load(mineOnly = false) }
    }

    @Test
    fun `managers keep the whole schedule`() = runTest {
        coEvery { schedule.load(mineOnly = false) } returns true
        val vm = vm(Role.Manager)
        vm.ui.test {
            vm.refresh()
            val ui = expectMostRecentItem()
            assertFalse(ui.mineOnly)
            assertTrue(ui.shiftsKnown)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `a role that can't be learned asks for no shifts at all`() = runTest {
        vm(null).refresh()
        coVerify(exactly = 0) { schedule.load(any()) }
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class AlertsBadgeTest {
    @Before fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @After fun tearDown() = Dispatchers.resetMain()

    private val api = mockk<AlertsApi>()
    private val session = mockk<Session> { every { tokens } returns MutableStateFlow(Tokens("a", "r")) }

    @Test
    fun `the badge comes from the count call, never the list, and a failed ask keeps the last number`() = runTest {
        coEvery { api.unreadCount() } returns Response.success(UnreadCount(3))
        val vm = AlertsViewModel(api, session, SignOutGate())

        vm.refreshUnread()
        assertEquals(3, vm.unread.value)

        coEvery { api.unreadCount() } throws IOException("no signal")
        vm.refreshUnread()
        assertEquals(3, vm.unread.value)

        coEvery { api.unreadCount() } returns Response.error(503, "".toResponseBody())
        vm.refreshUnread()
        assertEquals(3, vm.unread.value)
        coVerify(exactly = 0) { api.listAlerts(any(), any()) }
    }

    @Test
    fun `the badge is cleared with a restaurant switch`() = runTest {
        coEvery { api.unreadCount() } returns Response.success(UnreadCount(2))
        val vm = AlertsViewModel(api, session, SignOutGate())
        vm.refreshUnread()
        vm.reset()
        assertEquals(0, vm.unread.value)
    }
}
