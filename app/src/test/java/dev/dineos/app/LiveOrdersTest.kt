package dev.dineos.app

import app.cash.turbine.test
import dev.dineos.api.OrdersApi
import dev.dineos.api.model.OrderList
import dev.dineos.api.model.OrderOut
import dev.dineos.app.data.LiveState
import dev.dineos.app.data.Account
import dev.dineos.app.data.AccountRepository
import dev.dineos.app.data.OrderDao
import dev.dineos.app.data.OrderRow
import dev.dineos.app.data.OrderStream
import dev.dineos.app.data.OrdersRepository
import dev.dineos.app.data.SignOutGate
import dev.dineos.app.data.SseOrderStream
import dev.dineos.app.data.StreamEvent
import dev.dineos.app.data.StreamRefused
import dev.dineos.app.data.reconnectDelayMillis
import dev.dineos.app.ui.OrdersViewModel
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.coVerifyOrder
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.Headers.Companion.headersOf
import okhttp3.OkHttpClient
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

private fun order(id: UUID = UUID.randomUUID(), placedAt: String = "2026-11-29T18:30:00Z", status: String = "completed", cents: Int = 3850) = OrderOut(
    id = id, source = "uber_eats", externalId = "4821", channel = "ubereats", status = status,
    placedAt = placedAt, subtotalCents = cents, taxCents = 0, tipCents = 0, totalCents = cents,
)

private fun OrderOut.json() =
    """{"result":"new","event_id":"x","order":{"id":"$id","source":"$source","external_id":"$externalId","channel":"$channel","status":"$status","placed_at":"$placedAt","subtotal_cents":$subtotalCents,"tax_cents":$taxCents,"tip_cents":$tipCents,"total_cents":$totalCents}}"""

class ReconnectDelayTest {
    @Test
    fun `waits what the server asks, doubles, and stops at thirty seconds`() {
        assertEquals(listOf(3_000L, 6_000L, 12_000L, 24_000L, 30_000L, 30_000L), (0..5).map { reconnectDelayMillis(it, jitter = 0.0) })
    }

    @Test
    fun `adds up to a quarter at random so phones don't return together`() {
        assertEquals(3_750L, reconnectDelayMillis(0, jitter = 1.0))
        assertEquals(37_500L, reconnectDelayMillis(9, jitter = 1.0))
    }
}

/** A stream that plays one script per connection, then stays open and silent. */
private class ScriptedStream(private vararg val connections: suspend FlowCollector<StreamEvent>.() -> Unit) : OrderStream {
    val lastIds = mutableListOf<String?>()

    override fun connect(lastEventId: String?): Flow<StreamEvent> {
        val n = lastIds.size
        lastIds += lastEventId
        return flow {
            if (n < connections.size) connections[n](this) else awaitCancellation()
        }
    }
}

class LiveFeedTest {
    private val api = mockk<OrdersApi>()
    private val dao = mockk<OrderDao>(relaxed = true)

    private fun fresh(vararg ops: suspend FlowCollector<StreamEvent>.() -> Unit): Pair<OrdersRepository, ScriptedStream> {
        val stream = ScriptedStream(*ops)
        coEvery { api.listOrders(any(), any()) } returns Response.success(OrderList(emptyList()))
        return OrdersRepository(api, dao, stream) to stream
    }

    private fun row(o: OrderOut) = OrderRow(o.id.toString(), "2026-11-29", o.channel, o.externalId, o.status, Instant.parse(o.placedAt).toEpochMilli(), o.subtotalCents, o.taxCents, o.tipCents, o.totalCents)

    @Test
    fun `an open connection pulls the day, then each streamed order lands in the cache`() = runTest {
        val a = order()
        val b = order(a.id, status = "cancelled") // the same order, changed
        val (repo, _) = fresh({
            emit(StreamEvent.Open)
            emit(StreamEvent.Order("e1", a))
            emit(StreamEvent.Order("e2", b))
        })

        repo.live(Today, Toronto).test {
            assertEquals(LiveState.Connecting, awaitItem())
            assertEquals(LiveState.Live, awaitItem())
            coVerifyOrder {
                api.listOrders("2026-11-29T05:00:00Z", "2026-11-30T05:00:00Z") // the pull on open
                dao.upsert(row(a))
                dao.upsert(row(b))
            }
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `an order from another day isn't written into today's cache`() = runTest {
        val late = order(placedAt = "2026-11-30T06:00:00Z") // 01:00 on the 30th in Toronto
        val (repo, _) = fresh({
            emit(StreamEvent.Open)
            emit(StreamEvent.Order("e1", late))
        })

        repo.live(Today, Toronto).test {
            awaitItem(); awaitItem()
            cancelAndIgnoreRemainingEvents()
        }
        coVerify(exactly = 0) { dao.upsert(any()) }
    }

    @Test
    fun `a drop reconnects after the backoff from the last event seen, and pulls meanwhile`() = runTest {
        val (repo, stream) = fresh(
            {
                emit(StreamEvent.Open)
                emit(StreamEvent.Order("e1", order()))
                emit(StreamEvent.Order(null, order())) // no id: keeps the last one
                throw IOException("connection reset")
            },
            { emit(StreamEvent.Open) },
        )
        val delays = mutableListOf<Int>()

        repo.live(Today, Toronto, delayFor = { delays += it; 3_000L }).test {
            assertEquals(LiveState.Connecting, awaitItem())
            assertEquals(LiveState.Live, awaitItem())
            assertEquals(LiveState.Reconnecting, awaitItem())
            // Once for the open, once for the failed attempt, then the second connection opens.
            assertEquals(LiveState.Live, awaitItem())
            cancelAndIgnoreRemainingEvents()
        }
        assertEquals(listOf(null, "e1"), stream.lastIds)
        assertEquals(0, delays.first())
        // The pull on each open, and one for the failed attempt between them.
        coVerify(atLeast = 3) { api.listOrders(any(), any()) }
    }

    @Test
    fun `a clean close from the server, at the end of the token, reconnects too`() = runTest {
        val (repo, stream) = fresh({ emit(StreamEvent.Open) }, { emit(StreamEvent.Open) })

        repo.live(Today, Toronto, delayFor = { 1_000L }).test {
            assertEquals(LiveState.Connecting, awaitItem())
            assertEquals(LiveState.Live, awaitItem())
            assertEquals(LiveState.Reconnecting, awaitItem())
            assertEquals(LiveState.Live, awaitItem())
            cancelAndIgnoreRemainingEvents()
        }
        assertTrue(stream.lastIds.size >= 2)
    }

    @Test
    fun `failed attempts back off further each time and a good connection starts over`() = runTest {
        val (repo, _) = fresh(
            { throw IOException("down") },
            { throw IOException("still down") },
            { emit(StreamEvent.Open); throw IOException("dropped") },
            { throw IOException("down again") },
        )
        val failures = mutableListOf<Int>()

        repo.live(Today, Toronto, delayFor = { failures += it; 1L }).test {
            // Connecting, Reconnecting x2, Live, Reconnecting, Reconnecting: then it waits on the fifth connect.
            val states = (1..6).map { awaitItem() }
            assertEquals(
                listOf(LiveState.Connecting, LiveState.Reconnecting, LiveState.Reconnecting, LiveState.Live, LiveState.Reconnecting, LiveState.Reconnecting),
                states,
            )
            cancelAndIgnoreRemainingEvents()
        }
        assertEquals(listOf(0, 1, 0, 1), failures.take(4))
    }

    @Test
    fun `an order that arrives during a pull is applied after the pull, not wiped by it`() = runTest {
        val a = order()
        val (repo, _) = fresh({
            emit(StreamEvent.Order("e1", a))
            awaitCancellation()
        })
        val release = CompletableDeferred<Unit>()
        coEvery { api.listOrders(any(), any()) } coAnswers {
            release.await() // a snapshot taken before the order existed
            Response.success(OrderList(emptyList()))
        }

        val pull = launch { repo.load(Today, Toronto) }
        runCurrent()
        val live = launch { repo.live(Today, Toronto).collect { } }
        runCurrent()
        coVerify(exactly = 0) { dao.upsert(any()) } // waiting for the pull to finish

        release.complete(Unit)
        runCurrent()
        pull.join()
        coVerifyOrder {
            dao.replace(emptyList())
            dao.upsert(row(a))
        }
        live.cancel()
    }

    @Test
    fun `a refused stream ends the feed instead of retrying`() = runTest {
        val (repo, stream) = fresh({ throw StreamRefused(403) })

        assertEquals(listOf(LiveState.Connecting, LiveState.Off), repo.live(Today, Toronto).toList())
        assertEquals(1, stream.lastIds.size)
        coVerify(exactly = 0) { api.listOrders(any(), any()) }
    }
}

class SseOrderStreamTest {
    private val server = MockWebServer()

    @Before
    fun start() = server.start()

    @After
    fun stop() = server.close()

    private fun stream() = SseOrderStream(OkHttpClient(), server.url("/"))

    private fun sse(body: String) = MockResponse(200, headersOf("Content-Type", "text/event-stream"), body)

    @Test
    fun `reads orders, skips heartbeats and unknown events, and ends when the server closes`() = runTest {
        val a = order()
        val b = order(status = "cancelled")
        server.enqueue(
            sse(
                "retry: 3000\n\n" +
                    ": heartbeat\n\n" +
                    "id: e1\nevent: order\ndata: ${a.json()}\n\n" +
                    "event: something_new\ndata: {}\n\n" +
                    "id: e2\nevent: order\ndata: not json\n\n" +
                    "id: e3\nevent: order\ndata: ${b.json()}\n\n",
            ),
        )

        val events = stream().connect("e0").toList()

        assertEquals(listOf(StreamEvent.Open, StreamEvent.Order("e1", a), StreamEvent.Order("e3", b)), events)
        val request = server.takeRequest()
        assertEquals("/v1/orders/stream", request.url.encodedPath)
        assertEquals("text/event-stream", request.headers["Accept"])
        assertEquals("e0", request.headers["Last-Event-ID"])
    }

    @Test
    fun `a first connection sends no Last-Event-ID`() = runTest {
        server.enqueue(sse(""))
        stream().connect(null).toList()
        assertNull(server.takeRequest().headers["Last-Event-ID"])
    }

    @Test
    fun `403 and 404 are refusals, other errors are plain failures to retry`() = runTest {
        server.enqueue(MockResponse(403, headersOf(), ""))
        server.enqueue(MockResponse(404, headersOf(), ""))
        server.enqueue(MockResponse(503, headersOf(), ""))

        for (code in listOf(403, 404)) {
            val failure = runCatching { stream().connect(null).toList() }.exceptionOrNull()
            assertEquals(code, (failure as StreamRefused).code)
        }
        val failure = runCatching { stream().connect(null).toList() }.exceptionOrNull()
        assertTrue(failure is IOException && failure !is StreamRefused)
    }
}

/** A clock the test can move. */
private class Ticking(var now: Instant) : Clock() {
    override fun instant(): Instant = now
    override fun getZone(): ZoneId = Toronto
    override fun withZone(zone: ZoneId): Clock = this
}

@OptIn(ExperimentalCoroutinesApi::class)
class LiveOrdersViewModelTest {
    private val repository = mockk<OrdersRepository>()
    private val account = MutableStateFlow<Account?>(Account("t", "Spice Route Kitchen", "owner", "America/Toronto"))
    private val accounts = mockk<AccountRepository>().also { every { it.account } returns account }
    private val clock = Ticking(Instant.parse("2026-11-29T18:00:00Z"))
    private val connected = mutableListOf<LocalDate>()
    private val state = MutableStateFlow(LiveState.Live)
    private var open = false

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        every { repository.day(any()) } returns flowOf(emptyList())
        coEvery { repository.load(any(), any()) } returns true
        every { repository.live(any(), any(), any(), any()) } answers {
            connected += firstArg<LocalDate>()
            flow {
                open = true
                try {
                    state.collect { emit(it) }
                } finally {
                    open = false
                }
            }
        }
    }

    @After
    fun tearDown() = Dispatchers.resetMain()

    @Test
    fun `streams only while the screen is on show, and says where the connection stands`() = runTest {
        val vm = OrdersViewModel(repository, accounts, clock, SignOutGate())
        vm.ui.test {
            assertNull(awaitItem().live) // nothing is open before the screen shows
            vm.resume()
            assertEquals(LiveState.Live, expectMostRecentItem().live)
            assertTrue(open)

            state.value = LiveState.Reconnecting
            assertEquals(LiveState.Reconnecting, expectMostRecentItem().live)

            vm.pause() // another tab, or the app went to the background
            assertNull(expectMostRecentItem().live)
            assertTrue(!open)
            cancelAndIgnoreRemainingEvents()
        }
        assertEquals(listOf(Today), connected)
    }

    @Test
    fun `arriving on today loads through the stream's own pull, so the day is asked for once`() = runTest {
        every { repository.live(any(), any(), any(), any()) } answers {
            val onPull = arg<(Boolean) -> Unit>(3)
            flow {
                emit(LiveState.Live)
                onPull(true) // what the repository does after every connection opens
                awaitCancellation()
            }
        }
        val vm = OrdersViewModel(repository, accounts, clock, SignOutGate())
        vm.ui.test {
            awaitItem()
            vm.resume()
            assertFalse(expectMostRecentItem().refreshing) // loaded, by the stream
            cancelAndIgnoreRemainingEvents()
        }
        coVerify(exactly = 0) { repository.load(any(), any()) }
    }

    @Test
    fun `a zone that arrives after the stream opened restarts it, so reconnect pulls ask for the right day`() = runTest {
        account.value = null
        val zones = mutableListOf<ZoneId>()
        every { repository.live(any(), any(), any(), any()) } answers {
            zones += secondArg<ZoneId>()
            flow { emit(LiveState.Live); awaitCancellation() }
        }
        val vm = OrdersViewModel(repository, accounts, clock, SignOutGate())
        vm.resume()
        advanceTimeBy(1_000) // past the wait for the account
        account.value = Account("t", "Spice Route Kitchen", "owner", "Pacific/Auckland")
        assertEquals(listOf(ZoneId.of("America/Toronto"), ZoneId.of("Pacific/Auckland")), zones)
    }

    @Test
    fun `an earlier day has no live feed, and today's comes back with it`() = runTest {
        val vm = OrdersViewModel(repository, accounts, clock, SignOutGate())
        vm.ui.test {
            awaitItem()
            vm.resume()
            vm.selectDay(Today.minusDays(1))
            assertNull(expectMostRecentItem().live)
            assertTrue(!open)

            vm.selectDay(Today)
            assertEquals(LiveState.Live, expectMostRecentItem().live)
            assertTrue(open)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `selecting today again keeps the connection instead of reopening it`() = runTest {
        val vm = OrdersViewModel(repository, accounts, clock, SignOutGate())
        vm.resume()
        vm.selectDay(Today)
        vm.resume()
        assertEquals(listOf(Today), connected)
        vm.pause()
    }

    @Test
    fun `a refused stream is not asked for again until the restaurant changes`() = runTest {
        val vm = OrdersViewModel(repository, accounts, clock, SignOutGate())
        vm.resume()
        state.value = LiveState.Off
        vm.pause()
        vm.resume()
        assertEquals(1, connected.size) // no second request that would only 403 again

        vm.reset()
        assertEquals(2, connected.size) // a switch may bring a role that has the feed
        vm.pause()
    }

    @Test
    fun `a switch restarts the feed for the new restaurant while the screen is on show`() = runTest {
        val vm = OrdersViewModel(repository, accounts, clock, SignOutGate())
        vm.resume()
        vm.reset()
        assertEquals(listOf(Today, Today), connected)
        assertTrue(open)
        vm.pause()
    }

    @Test
    fun `a screen left past midnight comes back on the new day, live`() = runTest {
        val vm = OrdersViewModel(repository, accounts, clock, SignOutGate())
        vm.resume()
        vm.pause()
        clock.now = Instant.parse("2026-11-30T18:00:00Z")

        vm.ui.test {
            vm.resume()
            assertEquals(Today.plusDays(1), expectMostRecentItem().day)
            cancelAndIgnoreRemainingEvents()
        }
        assertEquals(listOf(Today, Today.plusDays(1)), connected)
        coVerify { repository.load(Today.plusDays(1), Toronto) }
        vm.pause()
    }

    @Test
    fun `sign-out waits for the stream to stop`() = runTest {
        val gate = SignOutGate()
        val vm = OrdersViewModel(repository, accounts, clock, gate)
        vm.resume()
        assertTrue(open)

        gate.stopRefreshes()

        assertTrue(!open)
        vm.pause()
    }
}
