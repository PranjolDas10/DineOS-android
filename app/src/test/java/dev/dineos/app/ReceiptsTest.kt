package dev.dineos.app

import app.cash.turbine.test
import dev.dineos.api.InventoryApi
import dev.dineos.api.ReceiptsApi
import dev.dineos.api.model.BaseUnit
import dev.dineos.api.model.IngredientOut
import dev.dineos.api.model.ReceiptCreate
import dev.dineos.api.model.ReceiptDetail
import dev.dineos.api.model.ReceiptLineOut
import dev.dineos.api.model.ReceiptOut
import dev.dineos.api.model.UploadUrlOut
import dev.dineos.app.data.ConfirmBody
import dev.dineos.app.data.ConfirmResult
import dev.dineos.app.data.PendingUpload
import dev.dineos.app.data.ReceiptsRepository
import dev.dineos.app.data.UploadDao
import dev.dineos.app.data.problemDetail
import dev.dineos.app.ui.Decision
import dev.dineos.app.ui.ReviewScreen
import dev.dineos.app.ui.ReviewState
import dev.dineos.app.ui.ReviewViewModel
import dev.dineos.app.ui.SaveProblem
import dev.dineos.app.ui.parseCents
import dev.dineos.app.ui.suggestIngredient
import dev.dineos.app.ui.toBase
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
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
import java.math.BigDecimal
import java.util.UUID

private fun ingredient(name: String, unit: BaseUnit) =
    IngredientOut(id = UUID.nameUUIDFromBytes(name.toByteArray()), name = name, baseUnit = unit, defaultSupplierId = null, parLevel = null, reorderPoint = null, storageArea = IngredientOut.StorageArea.other, archivedAt = null, version = 1, createdAt = "", updatedAt = "")

private fun line(n: Int, description: String, qty: String, unit: String, cents: Int, confidence: String) = ReceiptLineOut(
    id = UUID(0, n.toLong()),
    position = n,
    description = description,
    quantity = qty,
    unit = unit,
    unitPriceCents = null,
    lineTotalCents = cents,
    confidence = confidence,
    ingredientId = null,
    needsReview = BigDecimal(confidence) < BigDecimal("0.80"),
)

private val Onion = ingredient("Onion", BaseUnit.g)
private val RedOnion = ingredient("Red onion", BaseUnit.g)
private val Cream = ingredient("Cream", BaseUnit.ml)
private val Ingredients = listOf(Onion, RedOnion, Cream)

private val Lines = listOf(
    line(1, "Red onion 10 lb", "10", "lb", 1250, "0.97"), // clean
    line(2, "Heavy cream 36%", "2", "case", 4000, "0.95"), // sure, but a case can't be converted
    line(3, "Cilantro", "3", "bunch", 300, "0.61"), // unsure
    line(4, "Onion", "5", "kg", 800, "0.72"), // unsure, though it matches
)

private fun receipt(version: Int = 3) = ReceiptDetail(
    id = UUID(1, 1),
    status = "parsed",
    supplierName = "Restaurant Depot",
    receiptDate = "2026-11-28",
    totalCents = 6350,
    model = null,
    promptVersion = null,
    inputTokens = null,
    outputTokens = null,
    failureReason = null,
    version = version,
    createdAt = "2026-11-28T15:00:00Z",
    updatedAt = "2026-11-28T15:00:00Z",
    photoUrl = "http://localhost:8333/x.jpg",
    lines = Lines,
)

class ReviewRulesTest {
    @Test
    fun `receipt units convert exactly to the ingredient's base unit`() {
        assertEquals(BigDecimal("4535.9"), toBase("10", "lb", "g"))
        assertEquals(BigDecimal("5000"), toBase("5", " KG ", "g").let { it!!.setScale(0) })
        assertNull(toBase("2", "case", "ml")) // only the owner knows what a case holds
        assertNull(toBase("1", "kg", "ml")) // mass is not volume
        assertNull(toBase("0", "kg", "g"))
    }

    @Test
    fun `the longest ingredient name found in the line wins`() {
        assertEquals(RedOnion, suggestIngredient("RED ONION, 10 lb", Ingredients))
        assertEquals(Onion, suggestIngredient("Onion yellow", Ingredients))
        assertNull(suggestIngredient("Onions", Ingredients)) // whole words only
    }

    @Test
    fun `money parses to whole cents or not at all`() {
        assertEquals(6150, parseCents("61.50"))
        assertEquals(123450, parseCents("$1,234.5"))
        assertNull(parseCents("1.234"))
        assertNull(parseCents("-3"))
        assertNull(parseCents("abc"))
    }

    @Test
    fun `unsure or unknown lines come first, least sure first, and accept-all takes only the rest`() {
        val state = ReviewState(receipt(), Ingredients)
        assertEquals(listOf(3, 4, 2), state.check.map { it.position })
        assertEquals(listOf(1), state.fine.map { it.position })

        val accepted = state.acceptAll()
        assertEquals(setOf(Lines[0].id.toString()), accepted.decisions.keys)
        assertEquals("4535.9", accepted.decisions.values.single().baseQty)
        assertEquals(3, accepted.undecided)
        assertEquals(1, accepted.prices)
    }

    @Test
    fun `the confirm body carries every decision, exact decimals included`() {
        var state = ReviewState(receipt(), Ingredients).acceptAll()
        for (l in Lines.drop(1)) state = state.copy(decisions = state.decisions + (l.id.toString() to Decision(null, l.description, l.quantity, l.unit, l.lineTotalCents, null)))
        val body = state.copy(total = "63.50").body()
        assertEquals(6350, body.totalCents)
        assertEquals(Lines.map { it.id.toString() }, body.lines.map { it.lineId })
        assertEquals("10", body.lines[0].quantity)
        assertEquals(RedOnion.id.toString(), body.lines[0].ingredientId)
        assertEquals(6350, state.linesSum)
    }

    @Test
    fun `a problem body's detail is read when it is words`() {
        assertEquals("Only a parsed receipt can be confirmed.", problemDetail("""{"title":"Conflict","detail":"Only a parsed receipt can be confirmed."}"""))
        assertNull(problemDetail("""{"detail":[{"loc":["body"]}]}"""))
        assertNull(problemDetail("not json"))
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class ReviewViewModelTest {
    private val repository = mockk<ReceiptsRepository>()

    @Before
    fun main() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        coEvery { repository.ingredients() } returns Ingredients
        coEvery { repository.detail(any()) } returns receipt()
    }

    @After
    fun reset() = Dispatchers.resetMain()

    private fun decideAll(vm: ReviewViewModel) {
        vm.acceptAll()
        for (l in Lines.drop(1)) vm.decide(l.id.toString(), Decision(null, l.description, l.quantity, l.unit, l.lineTotalCents, null))
    }

    @Test
    fun `saving sends the reviewed version as If-Match and reports the prices written`() = runTest {
        val version = slot<Int>()
        coEvery { repository.confirm(any(), capture(version), any()) } returns ConfirmResult.Saved
        val vm = ReviewViewModel(repository)
        vm.screen.test {
            assertEquals(ReviewScreen.Loading, awaitItem())
            vm.open(receipt().id.toString())
            assertTrue(awaitItem() is ReviewScreen.Ready)
            decideAll(vm)
            vm.save()
            assertEquals(ReviewScreen.Saved(prices = 1), expectMostRecentItem())
        }
        assertEquals(3, version.captured)
    }

    @Test
    fun `nothing is sent until every line is decided`() = runTest {
        val vm = ReviewViewModel(repository)
        vm.open(receipt().id.toString())
        vm.acceptAll()
        vm.save()
        coVerify(exactly = 0) { repository.confirm(any(), any(), any()) }
    }

    @Test
    fun `offline keeps every choice so the owner can save again`() = runTest {
        coEvery { repository.confirm(any(), any(), any()) } returns ConfirmResult.Offline
        val vm = ReviewViewModel(repository)
        vm.open(receipt().id.toString())
        decideAll(vm)
        vm.save()
        val now = vm.screen.value as ReviewScreen.Ready
        assertEquals(SaveProblem.Offline, now.problem)
        assertEquals(4, now.state.decisions.size)
        assertFalse(now.saving)
    }

    @Test
    fun `a receipt changed elsewhere is reloaded at its new version and the owner is told`() = runTest {
        coEvery { repository.confirm(any(), 3, any()) } returns ConfirmResult.Changed
        val vm = ReviewViewModel(repository)
        vm.open(receipt().id.toString())
        decideAll(vm)
        coEvery { repository.detail(any()) } returns receipt(version = 4)
        vm.save()
        val now = vm.screen.value as ReviewScreen.Ready
        assertEquals(SaveProblem.Changed, now.problem)
        assertEquals(4, now.state.receipt.version)
        assertTrue(now.state.decisions.isEmpty())
    }

    @Test
    fun `a total that isn't money stops the save before it leaves the phone`() = runTest {
        val vm = ReviewViewModel(repository)
        vm.open(receipt().id.toString())
        decideAll(vm)
        vm.setTotal("63,50.1.")
        vm.save()
        assertEquals(SaveProblem.BadTotal, (vm.screen.value as ReviewScreen.Ready).problem)
        coVerify(exactly = 0) { repository.confirm(any(), any(), any<ConfirmBody>()) }
    }
}

/** The upload queue against a real HTTP server standing in for storage. */
class UploadQueueTest {
    @get:Rule val folder = TemporaryFolder()
    private val storage = MockWebServer()
    private val api = mockk<ReceiptsApi>()
    private val dao = FakeUploadDao()

    @Before
    fun start() = storage.start()

    @After
    fun stop() = storage.close()

    private fun repository() =
        ReceiptsRepository(api, mockk<InventoryApi>(), mockk(), dao, mockk(relaxed = true), OkHttpClient(), folder.root)

    private fun queue(id: String, objectKey: String? = null) {
        folder.newFile("$id.jpg").writeBytes(byteArrayOf(1, 2, 3))
        dao.rows.value = dao.rows.value + PendingUpload(id, objectKey)
    }

    private fun created() = Response.success(201, mockk<ReceiptOut>())

    @Test
    fun `a photo goes to storage, then becomes a receipt with the id made on the phone`() = runTest {
        val id = UUID(7, 1).toString()
        queue(id)
        coEvery { api.receiptUploadUrl(any()) } returns Response.success(UploadUrlOut("t/receipts/a.jpg", storage.url("/uploads/a").toString(), 600))
        storage.enqueue(MockResponse(code = 200))
        val create = slot<ReceiptCreate>()
        coEvery { api.createReceipt(capture(create)) } returns created()

        assertTrue(repository().upload())

        val put = storage.takeRequest()
        assertEquals("PUT", put.method)
        assertEquals("image/jpeg", put.headers["Content-Type"])
        assertNull(put.headers["Authorization"]) // the presigned URL is the credential
        assertEquals(ReceiptCreate(objectKey = "t/receipts/a.jpg", id = UUID.fromString(id)), create.captured)
        assertTrue(dao.rows.value.isEmpty())
        assertFalse(folder.root.resolve("$id.jpg").exists())
    }

    @Test
    fun `when only the create failed, the retry doesn't upload the photo again`() = runTest {
        val id = UUID(7, 2).toString()
        queue(id)
        coEvery { api.receiptUploadUrl(any()) } returns Response.success(UploadUrlOut("t/receipts/b.jpg", storage.url("/uploads/b").toString(), 600))
        storage.enqueue(MockResponse(code = 200))
        coEvery { api.createReceipt(any()) } returns Response.error(503, "".toResponseBody())

        assertFalse(repository().upload())
        assertEquals(listOf(PendingUpload(id, "t/receipts/b.jpg")), dao.rows.value)
        assertTrue(folder.root.resolve("$id.jpg").exists())

        coEvery { api.createReceipt(any()) } returns created()
        assertTrue(repository().upload())
        coVerify(exactly = 1) { api.receiptUploadUrl(any()) }
        assertEquals(1, storage.requestCount)
        assertTrue(dao.rows.value.isEmpty())
    }

    @Test
    fun `a key the server rejects is forgotten, so the next try uploads the photo afresh`() = runTest {
        val id = UUID(7, 5).toString()
        queue(id, objectKey = "stale/receipts/x.jpg")
        coEvery { api.createReceipt(any()) } returns Response.error(422, "".toResponseBody())

        assertFalse(repository().upload())
        assertEquals(listOf(PendingUpload(id, null)), dao.rows.value)
        assertTrue(folder.root.resolve("$id.jpg").exists())
    }

    @Test
    fun `a photo storage refuses stays queued, and the next one still goes`() = runTest {
        val stuck = UUID(7, 3).toString()
        val next = UUID(7, 4).toString()
        queue(stuck)
        queue(next)
        coEvery { api.receiptUploadUrl(any()) } returns Response.success(UploadUrlOut("t/receipts/c.jpg", storage.url("/uploads/c").toString(), 600))
        storage.enqueue(MockResponse(code = 403))
        storage.enqueue(MockResponse(code = 200))
        coEvery { api.createReceipt(any()) } returns created()

        assertFalse(repository().upload())
        assertEquals(listOf(PendingUpload(stuck)), dao.rows.value)
    }

    @Test
    fun `orphans from before this process go, queued and just-saved photos stay`() = runTest {
        val kept = UUID(7, 6).toString()
        queue(kept)
        val orphan = folder.newFile("${UUID(7, 7)}.jpg")
        val half = folder.newFile("${UUID(7, 8)}.jpg.part")
        val started = System.currentTimeMillis()
        listOf(folder.root.resolve("$kept.jpg"), orphan, half).forEach { it.setLastModified(started - 60_000) }
        val saving = folder.newFile("${UUID(7, 9)}.jpg").apply { setLastModified(started + 1_000) }

        repository().dropOrphans(started)

        assertTrue(folder.root.resolve("$kept.jpg").exists())
        assertFalse(orphan.exists())
        assertFalse(half.exists())
        assertTrue(saving.exists())
    }
}

private class FakeUploadDao : UploadDao {
    val rows = MutableStateFlow<List<PendingUpload>>(emptyList())
    override fun all(): Flow<List<PendingUpload>> = rows
    override suspend fun list() = rows.value.sortedBy { it.id }
    override suspend fun insert(upload: PendingUpload) {
        rows.value = rows.value + upload
    }
    override suspend fun stored(id: String, key: String?) {
        rows.value = rows.value.map { if (it.id == id) it.copy(objectKey = key) else it }
    }
    override suspend fun delete(id: String) {
        rows.value = rows.value.filterNot { it.id == id }
    }
}
