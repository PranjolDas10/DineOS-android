package dev.dineos.app

import app.cash.turbine.test
import dev.dineos.api.InventoryApi
import dev.dineos.api.model.BaseUnit
import dev.dineos.api.model.StockLevelOut
import dev.dineos.api.model.UploadUrlOut
import dev.dineos.app.data.SignOutGate
import dev.dineos.app.data.CountsBody
import dev.dineos.app.data.PendingCount
import dev.dineos.app.data.PendingWaste
import dev.dineos.app.data.Session
import dev.dineos.app.data.EditDao
import dev.dineos.app.data.RefusedOps
import dev.dineos.app.data.StockDao
import dev.dineos.app.data.StockItem
import dev.dineos.app.data.groupByArea
import dev.dineos.app.data.StockRepository
import dev.dineos.app.data.StockRow
import dev.dineos.app.data.StockStatus
import dev.dineos.app.data.StockWriteApi
import dev.dineos.app.data.TokenVault
import dev.dineos.app.data.Tokens
import dev.dineos.app.data.WastesBody
import dev.dineos.app.data.withPending
import dev.dineos.app.ui.CountSheet
import dev.dineos.app.ui.CountUnit
import dev.dineos.app.ui.CountViewModel
import dev.dineos.app.ui.StockFilter
import dev.dineos.app.ui.SyncState
import dev.dineos.app.ui.WasteDraft
import dev.dineos.app.ui.keeps
import dev.dineos.app.ui.lowStock
import dev.dineos.app.ui.parseAmount
import dev.dineos.app.ui.shown
import dev.dineos.app.ui.step
import dev.dineos.app.ui.withPhotoOrWithout
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import retrofit2.Response
import java.io.IOException
import java.math.BigDecimal
import java.util.UUID

private fun stockRow(name: String, onHand: String?, reorder: String? = "1000", status: String = "ok", unit: String = "g") =
    StockRow(name, name, unit, onHand, "5000", reorder, status, null)

private fun count(id: String, ingredient: String, qty: String) = PendingCount(id, ingredient, qty, "2026-11-29T22:00:00Z")

private fun waste(id: String, ingredient: String, qty: String, photo: Boolean = false, key: String? = null) =
    PendingWaste(id, ingredient, qty, "spoiled", null, "2026-11-29T22:00:00Z", photo, key)

/** An edit queue with nothing in it, for the Count screen's tests. */
internal fun noEdits() = mockk<dev.dineos.app.data.EditRepository>(relaxed = true) { every { pendingCount } returns flowOf(0) }

class StockRulesTest {
    @Test
    fun `unsent ops apply in the order they were made, and the status follows`() {
        val rows = listOf(stockRow("paneer", "1500"), stockRow("rice", "8000"), stockRow("ghee", null, status = "untracked"))
        val items = withPending(
            rows,
            counts = listOf(count("02", "paneer", "3000")),
            waste = listOf(
                waste("03", "paneer", "2500"), // after the count: taken from it
                waste("01", "paneer", "100"), // before the count: the count overrides it
                waste("04", "ghee", "200"), // never counted: from zero, as on the server
            ),
        ).associateBy { it.ingredientId }

        assertEquals(BigDecimal("500"), items.getValue("paneer").onHand)
        assertEquals(StockStatus.Low, items.getValue("paneer").status)
        assertEquals(BigDecimal("-1000"), items.getValue("paneer").change)
        // No unsent ops: the server's word, unchanged, and no delta pill.
        assertEquals(StockStatus.Ok, items.getValue("rice").status)
        assertNull(items.getValue("rice").change)
        assertEquals(StockStatus.Out, items.getValue("ghee").status)
    }

    @Test
    fun `counts are entered in kilos and litres and stored in grams and millilitres`() {
        assertEquals(CountUnit.Kg, CountUnit.of("g"))
        assertEquals(BigDecimal("3500"), CountUnit.Kg.toBase(BigDecimal("3.5")).setScale(0))
        assertEquals("3.5 kg", shown(BigDecimal("3500.000"), "g"))
        assertEquals("0.25 L", shown(BigDecimal("250"), "ml"))
        assertEquals("12 each", shown(BigDecimal("12"), "each"))
    }

    @Test
    fun `steppers move by the unit's step and never go below zero`() {
        assertEquals("4", step("3.5", CountUnit.Kg, up = true))
        assertEquals("0", step("0.2", CountUnit.Kg, up = false))
        assertEquals("1", step("", CountUnit.Each, up = true))
        // From 10 up a sack is counted in whole kilos, not halves; below 10 and for each, no change.
        assertEquals("13", step("12", CountUnit.Kg, up = true))
        assertEquals("9", step("10", CountUnit.Kg, up = false))
        assertEquals("9.5", step("9", CountUnit.Kg, up = true))
        assertEquals("21", step("20", CountUnit.Each, up = true))
        assertEquals("10", step("9.5", CountUnit.Kg, up = true)) // still under 10: half steps
        assertEquals(BigDecimal("2.5"), parseAmount(" 2,5 "))
        assertNull(parseAmount("-1"))
        assertNull(parseAmount("abc"))
    }

    @Test
    fun `waste is ready only with what the API requires`() {
        val draft = WasteDraft(ingredientId = "paneer", quantity = "0.5", reason = "spoiled")
        assertTrue(draft.ready)
        assertFalse(draft.copy(quantity = "0").ready)
        assertFalse(draft.copy(reason = null).ready)
        assertFalse(draft.copy(reason = "other").ready) // "other" needs a note
        assertTrue(draft.copy(reason = "other", note = "Mice").ready)
    }

    @Test
    fun `filters pick the rows to reorder and the ones never counted`() {
        fun item(s: StockStatus) = StockItem("x", "x", "g", null, null, null, s, null)
        assertEquals(listOf(true, true, false, false), listOf(StockStatus.Low, StockStatus.Out, StockStatus.Ok, StockStatus.Untracked).map { StockFilter.Reorder.keeps(item(it)) })
        assertTrue(StockFilter.Uncounted.keeps(item(StockStatus.Untracked)))
    }

    @Test
    fun `a negative estimate asks for a count and keeps its place on the reorder list`() {
        fun item(onHand: String?, s: StockStatus) = StockItem("x", "x", "g", onHand?.let(::BigDecimal), null, null, s, null)
        val negative = item("-22600", StockStatus.Out)
        assertTrue(negative.needsCount)
        assertFalse(item("0", StockStatus.Out).needsCount) // really none left: reorder, not a count
        assertFalse(item(null, StockStatus.Untracked).needsCount)
        // Still on the reorder list (it probably is out) and also asking for a count.
        assertTrue(StockFilter.Reorder.keeps(negative))
        assertTrue(StockFilter.Uncounted.keeps(negative))
        assertEquals(listOf(negative), lowStock(listOf(negative)))
    }
}

/** The stock queues against a fake database and a real HTTP server standing in for storage. */
class StockSyncTest {
    @get:Rule val folder = TemporaryFolder()
    private val storage = MockWebServer()
    private val api = mockk<InventoryApi>()
    private val write = mockk<StockWriteApi>()
    private val dao = FakeStockDao()
    private val refusedDao = FakeRefusedDao()
    private val paneer = UUID(1, 1)

    @Before
    fun start() {
        storage.start()
        coEvery { api.listStock() } returns Response.success(listOf(StockLevelOut(paneer, "Paneer", BaseUnit.g, StockLevelOut.StorageArea.walk_in, "3000", "5000", "1000", StockLevelOut.Status.ok, null)))
    }

    @After
    fun stop() = storage.close()

    private fun repository() = StockRepository(api, write, dao, mockk<EditDao> { every { edits() } returns flowOf(emptyList()) }, mockk(relaxed = true), RefusedOps(refusedDao), OkHttpClient(), folder.root, mockk(relaxed = true))

    private fun ok() = Response.success(Unit)
    private fun error(code: Int) = Response.error<Unit>(code, "".toResponseBody())

    @Test
    fun `counts go up with the phone's ids and exact decimals, and clear with the pull that includes them`() = runTest {
        dao.counts.value = listOf(count("c1", paneer.toString(), "3000.5"))
        val sent = slot<CountsBody>()
        coEvery { write.counts(capture(sent)) } returns ok()

        assertTrue(repository().sync())

        assertEquals(listOf("c1" to "3000.5"), sent.captured.counts.map { it.id to it.countedQty })
        assertTrue(dao.counts.value.isEmpty())
        // The pull keeps the shelf, so Count can group offline.
        assertEquals("walk_in", dao.stock.value.single().storageArea)
        assertEquals(listOf("3000"), dao.stock.value.map { it.onHand })
    }

    @Test
    fun `offline keeps every op queued and says so`() = runTest {
        dao.counts.value = listOf(count("c1", paneer.toString(), "3000"))
        coEvery { write.counts(any()) } throws IOException("no route")
        val repo = repository()

        assertFalse(repo.sync())

        assertTrue(repo.offline.value)
        assertEquals(1, dao.counts.value.size)
    }

    @Test
    fun `a count sent but not yet pulled is sent again, which the server ignores`() = runTest {
        dao.counts.value = listOf(count("c1", paneer.toString(), "3000"))
        coEvery { write.counts(any()) } returns ok()
        coEvery { api.listStock() } throws IOException("dropped")

        assertFalse(repository().sync())
        assertEquals(1, dao.counts.value.size) // still queued: the pull never landed
    }

    @Test
    fun `one op the server refuses is dropped alone, not with the batch`() = runTest {
        dao.counts.value = listOf(count("c1", paneer.toString(), "1"), count("c2", "deleted", "2"), count("c3", paneer.toString(), "3"))
        coEvery { write.counts(match { it.counts.size == 3 }) } returns error(422)
        coEvery { write.counts(match { it.counts.singleOrNull()?.id == "c2" }) } returns error(422)
        coEvery { write.counts(match { it.counts.singleOrNull()?.id == "c1" }) } returns ok()
        coEvery { write.counts(match { it.counts.singleOrNull()?.id == "c3" }) } returns error(503)

        assertFalse(repository().sync())
        // c3 hit a server error, which a retry can fix: the run stops and nothing is settled yet.
        assertEquals(3, dao.counts.value.size)

        coEvery { write.counts(match { it.counts.singleOrNull()?.id == "c3" }) } returns ok()
        assertTrue(repository().sync())
        assertTrue(dao.counts.value.isEmpty())
    }

    @Test
    fun `a waste photo goes to storage first, and the entry carries its key`() = runTest {
        folder.newFile("w1.jpg").writeBytes(byteArrayOf(1, 2, 3))
        dao.waste.value = listOf(waste("w1", paneer.toString(), "250", photo = true))
        coEvery { api.wasteUploadUrl(any()) } returns Response.success(UploadUrlOut("t/waste/w1.jpg", storage.url("/up").toString(), 600))
        storage.enqueue(MockResponse(code = 200))
        val sent = slot<WastesBody>()
        coEvery { write.waste(capture(sent)) } returns ok()

        assertTrue(repository().sync())

        assertEquals("PUT", storage.takeRequest().method)
        assertEquals("t/waste/w1.jpg", sent.captured.entries.single().photoKey)
        assertTrue(dao.waste.value.isEmpty())
        assertFalse(folder.root.resolve("w1.jpg").exists())
    }

    @Test
    fun `a photo storage refuses holds back only its own entry`() = runTest {
        folder.newFile("w1.jpg").writeBytes(byteArrayOf(1))
        dao.waste.value = listOf(waste("w1", paneer.toString(), "250", photo = true), waste("w2", paneer.toString(), "100"))
        coEvery { api.wasteUploadUrl(any()) } returns Response.success(UploadUrlOut("k", storage.url("/up").toString(), 600))
        storage.enqueue(MockResponse(code = 500))
        val sent = slot<WastesBody>()
        coEvery { write.waste(capture(sent)) } returns ok()

        assertFalse(repository().sync())

        assertEquals(listOf("w2"), sent.captured.entries.map { it.id })
        assertEquals(listOf("w1"), dao.waste.value.map { it.id })
        assertTrue(folder.root.resolve("w1.jpg").exists())
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class CountViewModelTest {
    private val repository = mockk<StockRepository>(relaxed = true)
    private val session = Session(object : TokenVault {
        override suspend fun read(): Tokens? = null
        override suspend fun write(tokens: Tokens?) = Unit
    })
    private val items = MutableStateFlow(listOf(StockItem("paneer", "Paneer", "g", BigDecimal("1500"), BigDecimal("5000"), BigDecimal("1000"), StockStatus.Ok, null)))

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        every { repository.items } returns items
        every { repository.pendingCount } returns MutableStateFlow(2)
        every { repository.offline } returns MutableStateFlow(true)
    }

    @After
    fun tearDown() = Dispatchers.resetMain()

    @Test
    fun `a count typed in kilos is queued in grams and the sheet closes at once`() = runTest {
        val vm = CountViewModel(repository, noEdits(), session, SignOutGate())
        vm.ui.test {
            skipItems(1)
            vm.openCount("paneer")
            assertEquals(CountSheet.Count("paneer"), awaitItem().sheet)
            vm.saveCount("paneer", "2.5")
            assertNull(awaitItem().sheet)
            cancelAndIgnoreRemainingEvents()
        }
        coVerify { repository.count("paneer", match { it.compareTo(BigDecimal(2500)) == 0 }) }
    }

    @Test
    fun `matches-expected records the expected amount exactly, in grams, and leaves a negative one alone`() = runTest {
        items.value = listOf(
            StockItem("paneer", "Paneer", "g", BigDecimal("1234.6"), null, null, StockStatus.Ok, null),
            StockItem("mango", "Mango pulp", "g", BigDecimal("-22600"), null, null, StockStatus.Out, null),
        )
        val vm = CountViewModel(repository, noEdits(), session, SignOutGate())
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.ui.collect { } }

        vm.confirmExpected("paneer")
        vm.confirmExpected("mango")

        // 1234.6 g is "1.235 kg" on screen; the count must be the real 1234.6, not the rounded one.
        coVerify(exactly = 1) { repository.count("paneer", match { it.compareTo(BigDecimal("1234.6")) == 0 }) }
        coVerify(exactly = 0) { repository.count("mango", any()) }
    }

    @Test
    fun `an entry saved without its photo says so`() = runTest {
        coEvery { repository.logWaste(any(), any(), any(), any(), match { it != null }) } throws IOException("disk full")
        val vm = CountViewModel(repository, noEdits(), session, SignOutGate())
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.ui.collect { } } // the screen watching: the items only flow then
        val photo = java.io.File.createTempFile("waste", ".jpg")
        vm.photoDropped.test {
            vm.openWaste("paneer")
            vm.editWaste { it.copy(quantity = "0.5", reason = "spoiled", photo = photo) }
            vm.saveWaste()
            awaitItem()
            cancelAndIgnoreRemainingEvents()
        }
        coVerify { repository.logWaste("paneer", any(), "spoiled", null, null) } // the entry went without it
        assertFalse(photo.exists())
    }

    @Test
    fun `a waste entry half typed is gone when the next person signs in`() = runTest {
        val vm = CountViewModel(repository, noEdits(), session, SignOutGate())
        session.set(Tokens("a", "r"))
        vm.ui.test {
            skipItems(1)
            vm.filter(StockFilter.Reorder)
            vm.openWaste("paneer")
            vm.editWaste { it.copy(quantity = "0.5", reason = "spoiled", note = "n") }
            assertTrue(expectMostRecentItem().sheet is CountSheet.Waste)
            session.set(null) // sign-out
            val after = expectMostRecentItem()
            assertNull(after.sheet)
            assertEquals(StockFilter.All, after.filter)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `the chip says offline with what is waiting`() = runTest {
        val vm = CountViewModel(repository, noEdits(), session, SignOutGate())
        assertEquals(SyncState.Offline(2), vm.ui.first { !it.items.isEmpty() }.sync)
    }

    @Test
    fun `waste that isn't ready is never queued`() = runTest {
        val vm = CountViewModel(repository, noEdits(), session, SignOutGate())
        vm.ui.test {
            skipItems(1)
            vm.openWaste("paneer")
            vm.editWaste { it.copy(quantity = "0.5", reason = "other") } // "other" without a note
            vm.saveWaste()
            assertTrue(expectMostRecentItem().sheet is CountSheet.Waste)
            vm.editWaste { it.copy(note = "Fridge failed") }
            vm.saveWaste()
            assertNull(expectMostRecentItem().sheet)
            cancelAndIgnoreRemainingEvents()
        }
        coVerify(exactly = 1) { repository.logWaste("paneer", match { it.compareTo(BigDecimal(500)) == 0 }, "other", "Fridge failed", null) }
    }
}

class PhotoFallbackTest {
    @Test
    fun `an entry whose photo can't be kept is saved without it`() = runTest {
        val tries = mutableListOf<java.io.File?>()
        val dropped = withPhotoOrWithout(java.io.File("x.jpg")) { p ->
            tries += p
            if (p != null) throw IOException("not an image")
        }
        assertEquals(listOf(java.io.File("x.jpg"), null), tries)
        assertTrue(dropped) // so the screen can say the photo is missing
    }

    @Test
    fun `a photo that was kept, or never taken, reports nothing dropped`() = runTest {
        assertFalse(withPhotoOrWithout(java.io.File("x.jpg")) { })
        assertFalse(withPhotoOrWithout(null) { })
    }
}

class FakeStockDao : StockDao() {
    val stock = MutableStateFlow<List<StockRow>>(emptyList())
    val counts = MutableStateFlow<List<PendingCount>>(emptyList())
    val waste = MutableStateFlow<List<PendingWaste>>(emptyList())
    override fun stock(): Flow<List<StockRow>> = stock
    override suspend fun nameOf(id: String) = stock.value.firstOrNull { it.ingredientId == id }?.name
    override fun counts(): Flow<List<PendingCount>> = counts
    override fun waste(): Flow<List<PendingWaste>> = waste
    override suspend fun pendingCounts() = counts.value.sortedBy { it.id }
    override suspend fun pendingWaste() = waste.value.sortedBy { it.id }
    override suspend fun insert(op: PendingCount) { counts.value += op }
    override suspend fun insert(op: PendingWaste) { waste.value += op }
    override suspend fun wasteStored(id: String, key: String?) { waste.value = waste.value.map { if (it.id == id) it.copy(objectKey = key) else it } }
    override suspend fun deleteCounts(ids: List<String>) { counts.value = counts.value.filterNot { it.id in ids } }
    override suspend fun deleteWaste(ids: List<String>) { waste.value = waste.value.filterNot { it.id in ids } }
    override suspend fun clearStock() { stock.value = emptyList() }
    override suspend fun insert(rows: List<StockRow>) { stock.value += rows }
}

class StorageAreaTest {
    private fun item(name: String, area: String) = StockItem(name, name, "g", null, null, null, StockStatus.Ok, null, area)

    @Test
    fun `shelves come in walk-through order, items by name, and an unknown shelf comes last`() {
        val grouped = groupByArea(listOf(item("Salt", "dry"), item("Peas", "freezer"), item("Milk", "walk_in"), item("Gin", "bar"), item("Foil", "other"), item("Ale", "bar"), item("Ghee", "pantry_2")))
        assertEquals(listOf("walk_in", "freezer", "dry", "bar", "other", "pantry_2"), grouped.map { it.first })
        assertEquals(listOf("Ale", "Gin"), grouped.first { it.first == "bar" }.second.map { it.name })
    }

    @Test
    fun `the filter keeps working inside the groups, and an empty shelf shows no header`() {
        val items = listOf(item("Milk", "walk_in"), item("Salt", "dry").copy(status = StockStatus.Low))
        val reorder = groupByArea(items.filter(StockFilter.Reorder::keeps))
        assertEquals(listOf("dry"), reorder.map { it.first })
    }

    @Test
    fun `the area survives the pending ops, and ops for an ingredient the list no longer has are ignored`() {
        val row = stockRow("Milk", "1000").copy(storageArea = "walk_in")
        val gone = count("02", "archived-ingredient", "500") // archived on the server: not in GET /v1/stock any more
        val shown = withPending(listOf(row), listOf(count("01", "Milk", "2000"), gone), emptyList())
        assertEquals(listOf("walk_in"), shown.map { it.storageArea })
        assertEquals(BigDecimal("2000"), shown.single().onHand)
    }
}
