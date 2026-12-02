package dev.dineos.app

import app.cash.turbine.test
import dev.dineos.api.OrdersApi
import dev.dineos.api.model.OrderDetail
import dev.dineos.api.model.OrderItemOut
import dev.dineos.api.model.OrderList
import dev.dineos.api.model.OrderOut
import dev.dineos.app.data.SignOutGate
import dev.dineos.app.data.Account
import dev.dineos.app.data.AccountRepository
import dev.dineos.app.data.OrderDao
import dev.dineos.app.data.OrderItemRow
import dev.dineos.app.data.OrderRow
import dev.dineos.app.data.OrdersRepository
import dev.dineos.app.ui.ChannelChips
import dev.dineos.app.ui.OpenOrder
import dev.dineos.app.ui.OrdersViewModel
import dev.dineos.app.ui.ordersUi
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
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
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID

private val Toronto = ZoneId.of("America/Toronto")
private val Today = LocalDate.of(2026, 11, 29)

private fun row(id: String, channel: String, cents: Int, status: String = "completed", day: LocalDate = Today) =
    OrderRow(id, day.toString(), channel, "x$id", status, 0, cents, 0, 0, cents)

class OrdersUiTest {
    private val rows = listOf(
        row("1", "ubereats", 3850),
        row("2", "doordash", 2210),
        row("3", "ubereats", 1990, status = "cancelled"),
        row("4", "grubhub", 1000),
    )

    @Test
    fun `cancelled orders are listed but left out of the count and the total`() {
        val ui = ordersUi(rows, Today, Today, null, refreshing = false, offline = false)
        assertEquals(4, ui.orders.size)
        assertEquals(3, ui.count)
        assertEquals(3850L + 2210 + 1000, ui.totalCents)
        assertEquals(1, ui.cancelled)
    }

    @Test
    fun `no rows and a load on its way is loading, not a day of zero orders`() {
        assertTrue(ordersUi(emptyList(), Today, Today, null, refreshing = true, offline = false).loading)
        // Answered, and empty: that really is zero.
        assertFalse(ordersUi(emptyList(), Today, Today, null, refreshing = false, offline = false).loading)
        // Kept rows show while the refresh runs.
        assertFalse(ordersUi(listOf(row("a", "ubereats", 1000)), Today, Today, null, refreshing = true, offline = false).loading)
    }

    @Test
    fun `a channel chip narrows the list and the total`() {
        val ui = ordersUi(rows, Today, Today, "ubereats", refreshing = false, offline = false)
        assertEquals(listOf("1", "3"), ui.orders.map { it.id })
        assertEquals(1, ui.count)
        assertEquals(3850L, ui.totalCents)
    }

    @Test
    fun `a channel the app doesn't know gets a chip after the fixed ones`() {
        val ui = ordersUi(rows, Today, Today, null, refreshing = false, offline = false)
        assertEquals(ChannelChips + "grubhub", ui.channels)
    }
}

class OrdersRepositoryTest {
    private val api = mockk<OrdersApi>()
    private val dao = mockk<OrderDao>(relaxed = true)
    private val repository = OrdersRepository(api, dao, mockk(relaxed = true))

    private fun out(id: UUID, placedAt: String) = OrderOut(
        id = id, source = "uber_eats", externalId = "4821", channel = "ubereats", status = "completed",
        placedAt = placedAt, subtotalCents = 3500, taxCents = 350, tipCents = 0, totalCents = 3850,
    )

    @Test
    fun `a day is asked for midnight to midnight in the restaurant's zone`() = runTest {
        val id = UUID.randomUUID()
        coEvery { api.listOrders(any(), any()) } returns Response.success(OrderList(listOf(out(id, "2026-11-29T23:30:00Z"))))

        assertTrue(repository.load(Today, Toronto))

        coVerify { api.listOrders("2026-11-29T05:00:00Z", "2026-11-30T05:00:00Z") }
        val saved = OrderRow(id.toString(), "2026-11-29", "ubereats", "4821", "completed", Instant.parse("2026-11-29T23:30:00Z").toEpochMilli(), 3500, 350, 0, 3850)
        coVerify { dao.replace(listOf(saved)) }
    }

    @Test
    fun `an opened order's lines are kept for next time`() = runTest {
        val id = UUID.randomUUID()
        val item = OrderItemOut(name = "Naan", menuItemId = null, quantity = "2.000", unitPriceCents = 300, lineTotalCents = 600)
        coEvery { api.getOrder(id) } returns Response.success(
            OrderDetail(id = id, source = "uber_eats", externalId = "4821", channel = "ubereats", status = "completed", placedAt = "2026-11-29T23:30:00Z", subtotalCents = 600, taxCents = 0, tipCents = 0, totalCents = 600, items = listOf(item)),
        )

        repository.detail(id.toString())

        coVerify { dao.saveItems(id.toString(), listOf(OrderItemRow(id.toString(), 0, "Naan", null, "2.000", 300, 600))) }
    }

    @Test
    fun `offline keeps the cached day`() = runTest {
        coEvery { api.listOrders(any(), any()) } throws IOException("no route")
        assertFalse(repository.load(Today, Toronto))
        coVerify(exactly = 0) { dao.replace(any()) }
    }

    @Test
    fun `a server error keeps the cached day too`() = runTest {
        coEvery { api.listOrders(any(), any()) } returns Response.error(500, "{}".toResponseBody())
        assertFalse(repository.load(Today, Toronto))
        coVerify(exactly = 0) { dao.replace(any()) }
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class OrdersViewModelTest {
    private val repository = mockk<OrdersRepository>()
    private val account = MutableStateFlow<Account?>(Account("t", "Spice Route Kitchen", "owner", Toronto.id))
    private val accounts = mockk<AccountRepository>().also { every { it.account } returns account }
    private val cache = MutableStateFlow<List<OrderRow>>(emptyList())
    private val clock = Clock.fixed(Instant.parse("2026-11-29T18:00:00Z"), Toronto)

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        // The fake cache holds one day, like the real one; asking for another day finds nothing.
        every { repository.day(any()) } answers { val d = firstArg<LocalDate>(); cache.map { rows -> rows.filter { it.day == d.toString() } } }
        coEvery { repository.load(any(), any()) } returns true
        coEvery { repository.cachedLines(any()) } returns null
    }

    @Test
    fun `today is the restaurant's, not the phone's`() = runTest {
        // 18:00 UTC is still the 29th on a Toronto phone, already the 30th in Auckland.
        val auckland = ZoneId.of("Pacific/Auckland")
        account.value = Account("t", "Spice Route Kitchen", "owner", auckland.id)
        val vm = OrdersViewModel(repository, accounts, clock, SignOutGate())
        vm.ui.test {
            assertEquals(Today.plusDays(1), expectMostRecentItem().day)
            vm.refresh()
            coVerify { repository.load(Today.plusDays(1), auckland) }
        }
    }

    @Test
    fun `opening the screen on a phone in another zone asks the server once, for the restaurant's day`() = runTest {
        val auckland = ZoneId.of("Pacific/Auckland")
        account.value = null // the account is still being read from disk
        val vm = OrdersViewModel(repository, accounts, clock, SignOutGate())
        vm.refresh() // what the screen does on arrival
        account.value = Account("t", "Spice Route Kitchen", "owner", auckland.id) // then the zone arrives and reloads
        coVerify(exactly = 1) { repository.load(any(), any()) }
        coVerify(exactly = 1) { repository.load(Today.plusDays(1), auckland) }
    }

    @Test
    fun `a wiped account (sign-out, switch) doesn't reload the day into the wiped cache`() = runTest {
        account.value = Account("t", "Spice Route Kitchen", "owner", "Pacific/Auckland")
        OrdersViewModel(repository, accounts, clock, SignOutGate())
        coVerify(exactly = 1) { repository.load(any(), any()) }
        account.value = null
        coVerify(exactly = 1) { repository.load(any(), any()) }
    }

    @Test
    fun `lines kept from an earlier look show when the server can't be reached`() = runTest {
        val items = listOf(OrderItemOut(name = "Dal makhani", menuItemId = null, quantity = "1.000", unitPriceCents = 1400, lineTotalCents = 1400))
        coEvery { repository.cachedLines("1") } returns items
        coEvery { repository.detail("1") } returns null
        val vm = OrdersViewModel(repository, accounts, clock, SignOutGate())
        val order = row("1", "ubereats", 1400)

        vm.openOrder(order)
        assertEquals(OpenOrder(order, items), vm.open.value)
    }

    @After
    fun tearDown() = Dispatchers.resetMain()

    @Test
    fun `the feed follows the cache, and a failed load says offline`() = runTest {
        coEvery { repository.load(Today, Toronto) } returns false
        val vm = OrdersViewModel(repository, accounts, clock, SignOutGate())
        vm.ui.filter { !it.refreshing }.test {
            vm.refresh()
            val offline = awaitItem()
            assertTrue(offline.offline)
            assertEquals(Today, offline.day)
            assertTrue(offline.isToday)

            cache.value = listOf(row("1", "ubereats", 3850), row("2", "pickup", 4175, status = "cancelled"))
            val shown = awaitItem()
            assertEquals(listOf("1", "2"), shown.orders.map { it.id })
            assertEquals(1, shown.count)
            assertEquals(3850L, shown.totalCents)
        }
    }

    @Test
    fun `moving to another day loads that day, and never past today`() = runTest {
        val vm = OrdersViewModel(repository, accounts, clock, SignOutGate())
        vm.ui.test {
            vm.selectDay(Today.minusDays(1))
            assertEquals(Today.minusDays(1), expectMostRecentItem().day)
            coVerify { repository.load(Today.minusDays(1), Toronto) }

            vm.selectDay(Today.plusDays(3))
            assertEquals(Today, expectMostRecentItem().day)
        }
    }

    @Test
    fun `a slow load for an earlier day is dropped when a newer one starts`() = runTest {
        val slow = CompletableDeferred<Boolean>()
        coEvery { repository.load(Today.minusDays(1), Toronto) } coAnswers { slow.await() }
        coEvery { repository.load(Today.minusDays(2), Toronto) } returns true
        val vm = OrdersViewModel(repository, accounts, clock, SignOutGate())
        vm.ui.test {
            vm.selectDay(Today.minusDays(1))
            vm.selectDay(Today.minusDays(2))
            slow.complete(false) // the cancelled load would have said offline
            val now = expectMostRecentItem()
            assertEquals(Today.minusDays(2), now.day)
            assertFalse(now.offline)
            assertFalse(now.refreshing)
        }
    }

    @Test
    fun `opening an order fetches its lines`() = runTest {
        val items = listOf(OrderItemOut(name = "Butter chicken", menuItemId = null, quantity = "2.000", unitPriceCents = 1550, lineTotalCents = 3100))
        val detail = mockk<OrderDetail> { every { this@mockk.items } returns items }
        val reply = CompletableDeferred<OrderDetail?>()
        coEvery { repository.detail("1") } coAnswers { reply.await() }
        val vm = OrdersViewModel(repository, accounts, clock, SignOutGate())
        val order = row("1", "ubereats", 3850)

        vm.open.test {
            assertNull(awaitItem())
            vm.openOrder(order)
            assertEquals(OpenOrder(order), awaitItem()) // the sheet opens at once, lines loading
            reply.complete(detail)
            assertEquals(OpenOrder(order, items), awaitItem())
            vm.closeOrder()
            assertNull(awaitItem())
        }
    }

    @Test
    fun `lines that can't be fetched say so, and a late reply doesn't land in another order`() = runTest {
        val slow = CompletableDeferred<OrderDetail?>()
        coEvery { repository.detail("1") } coAnswers { slow.await() }
        coEvery { repository.detail("2") } returns null
        val vm = OrdersViewModel(repository, accounts, clock, SignOutGate())
        val first = row("1", "ubereats", 3850)
        val second = row("2", "doordash", 2210)

        vm.openOrder(first)
        vm.openOrder(second)
        assertEquals(OpenOrder(second, failed = true), vm.open.value)
        slow.complete(mockk { every { items } returns emptyList() })
        assertEquals(OpenOrder(second, failed = true), vm.open.value)
    }
}
