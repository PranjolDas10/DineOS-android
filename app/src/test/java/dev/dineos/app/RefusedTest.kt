package dev.dineos.app

import dev.dineos.api.InventoryApi
import dev.dineos.api.model.BaseUnit
import dev.dineos.api.model.StockLevelOut
import dev.dineos.app.data.AccountRepository
import dev.dineos.app.data.EditRepository
import dev.dineos.app.data.PendingCount
import dev.dineos.app.data.PendingWaste
import dev.dineos.app.data.RecordApi
import dev.dineos.app.data.RecordKind
import dev.dineos.app.data.RefusedDao
import dev.dineos.app.data.RefusedKind
import dev.dineos.app.data.RefusedOp
import dev.dineos.app.data.RefusedOps
import dev.dineos.app.data.Refusals
import dev.dineos.app.data.Role
import dev.dineos.app.data.StockRepository
import dev.dineos.app.data.StockRow
import dev.dineos.app.data.StockWriteApi
import dev.dineos.app.data.SyncScheduler
import dev.dineos.app.data.pushOps
import dev.dineos.app.di.ApiJson
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import mockwebserver3.MockWebServer
import okhttp3.MediaType.Companion.toMediaType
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
import retrofit2.Retrofit
import retrofit2.converter.kotlinx.serialization.asConverterFactory
import java.io.IOException
import java.util.UUID
import java.util.concurrent.TimeUnit

/** Room stand-in for the refused-ops table. */
class FakeRefusedDao : RefusedDao() {
    private val all = MutableStateFlow<List<RefusedOp>>(emptyList())
    val rows get() = all.value

    override fun all(): Flow<List<RefusedOp>> = all
    override suspend fun insert(ops: List<RefusedOp>) {
        all.value = all.value.filterNot { o -> ops.any { it.id == o.id } } + ops
    }
    override suspend fun delete(id: String) {
        all.value = all.value.filterNot { it.id == id }
    }
}

class PushRefusalsTest {
    private fun problem(code: Int, body: String) = Response.error<Unit>(code, body.toResponseBody("application/problem+json".toMediaType()))

    @Test
    fun `a refused op comes back with the status and the sentence the server gave`() = runTest {
        val pushed = pushOps(listOf("a", "b"), Refusals) { batch ->
            when {
                batch.size == 2 -> problem(409, "{}")
                batch == listOf("a") -> Response.success(Unit)
                else -> problem(409, """{"detail":"That ingredient was merged into another."}""")
            }
        }

        assertEquals(listOf("a"), pushed.accepted)
        val refusal = pushed.refused.single()
        assertEquals(Triple("b", 409, "That ingredient was merged into another."), Triple(refusal.op, refusal.code, refusal.detail))
        assertEquals(listOf("a", "b"), pushed.settled)
    }

    @Test
    fun `a validation list instead of a sentence leaves the detail empty for the app's own words`() = runTest {
        val pushed = pushOps(listOf("a"), Refusals) { problem(422, """{"detail":[{"loc":["body"],"msg":"bad"}]}""") }
        assertNull(pushed.refused.single().detail)
    }

    @Test
    fun `trouble that a retry can fix is not a refusal`() = runTest {
        val failure = runCatching { pushOps(listOf("a"), Refusals) { problem(503, "") } }.exceptionOrNull()
        assertTrue(failure is IOException)
        assertFalse(503 in Refusals || 500 in Refusals || 401 in Refusals)
    }
}

class RefusedStockTest {
    @get:Rule val folder = TemporaryFolder()
    private val api = mockk<InventoryApi>()
    private val write = mockk<StockWriteApi>()
    private val dao = FakeStockDao()
    private val refusedDao = FakeRefusedDao()
    private val paneer = UUID(1, 1)

    @Before
    fun setUp() {
        dao.stock.value = listOf(StockRow(paneer.toString(), "Paneer", "g", "3000", "5000", "1000", "ok", null))
        coEvery { api.listStock() } returns Response.success(listOf(StockLevelOut(paneer, "Paneer", BaseUnit.g, StockLevelOut.StorageArea.walk_in, "3000", "5000", "1000", StockLevelOut.Status.ok, null)))
    }

    private fun repository() = StockRepository(
        api, write, dao, mockk { every { edits() } returns flowOf(emptyList()) },
        mockk<SyncScheduler>(relaxed = true), RefusedOps(refusedDao), OkHttpClient(), folder.root, mockk(relaxed = true),
    )

    @Test
    fun `a refused count leaves the queue but stays, named, with the status`() = runTest {
        dao.counts.value = listOf(PendingCount("c1", paneer.toString(), "1", "2026-11-30T10:00:00Z"))
        coEvery { write.counts(any()) } returns Response.error(422, "".toResponseBody())

        assertTrue(repository().sync())

        assertTrue(dao.counts.value.isEmpty())
        val kept = refusedDao.rows.single()
        assertEquals(listOf("c1", RefusedKind.Count.name, "Paneer", "422"), listOf(kept.id, kept.kind, kept.subject, kept.code.toString()))
        assertNull(kept.detail)
    }

    @Test
    fun `a refused count is out of the queue even when the pull after it fails, and a discard sticks`() = runTest {
        dao.counts.value = listOf(PendingCount("c1", paneer.toString(), "1", "2026-11-30T10:00:00Z"))
        coEvery { write.counts(any()) } returns Response.error(403, "".toResponseBody())
        coEvery { api.listStock() } throws IOException("dropped")
        val repo = repository()
        val ops = RefusedOps(refusedDao)

        assertFalse(repo.sync()) // the pull failed
        assertTrue(dao.counts.value.isEmpty()) // but the op is not waiting to be refused again
        assertEquals(1, refusedDao.rows.size)

        ops.discard("c1")
        assertFalse(repo.sync())
        assertTrue(refusedDao.rows.isEmpty()) // nothing to send, so nothing comes back
    }

    @Test
    fun `a refused waste entry is kept, named, and its photo is deleted`() = runTest {
        folder.newFile("w1.jpg").writeBytes(byteArrayOf(1))
        dao.waste.value = listOf(PendingWaste("w1", paneer.toString(), "250", "spoiled", null, "2026-11-30T10:00:00Z", photo = false))
        coEvery { write.waste(any()) } returns Response.error(422, "".toResponseBody())

        assertTrue(repository().sync())

        assertTrue(dao.waste.value.isEmpty())
        val kept = refusedDao.rows.single()
        assertEquals(listOf(RefusedKind.Waste.name, "Paneer"), listOf(kept.kind, kept.subject))
        assertFalse(folder.root.resolve("w1.jpg").exists())
    }
}

class StaffRecordsTest {
    private val backend = FakeBackend()
    private val server = MockWebServer()
    private val dao = FakeEditDao()
    private val refusedDao = FakeRefusedDao()
    private val role = MutableStateFlow<Role?>(Role.Staff)
    private lateinit var repo: EditRepository

    @Before
    fun start() {
        server.dispatcher = backend
        server.start()
        val api = Retrofit.Builder().baseUrl(server.url("/")).addConverterFactory(ApiJson.asConverterFactory("application/json".toMediaType())).build().create(RecordApi::class.java)
        val accounts = mockk<AccountRepository>()
        coEvery { accounts.role() } answers { role.value }
        repo = EditRepository(api, dao, mockk<SyncScheduler>(relaxed = true), RefusedOps(refusedDao), accounts, mockk(relaxed = true))
        backend.records["ingredients/i1"] = FakeBackend.Rec(3, mapOf("par_level" to "5000.000", "reorder_point" to "1000.000"))
        backend.records["suppliers/s1"] = FakeBackend.Rec(1, mapOf("name" to "Fresh Farms", "phone" to "555-0101"))
    }

    @After
    fun stop() = server.close()

    private fun paths() = generateSequence { server.takeRequest(0, TimeUnit.MILLISECONDS) }.map { it.url.encodedPath }.toList()

    @Test
    fun `staff download suppliers, which they read, and not ingredients, which only managers edit`() = runTest {
        assertTrue(repo.sync())

        assertEquals(listOf("/v1/suppliers"), paths())
        assertEquals(listOf("Fresh Farms"), repo.suppliers.first().map { it.name })
    }

    @Test
    fun `a manager's phone keeps both, and the suppliers list shows an unsent edit at once`() = runTest {
        role.value = Role.Manager
        assertTrue(repo.sync())
        assertEquals(setOf("/v1/ingredients", "/v1/suppliers"), paths().toSet())

        assertTrue(repo.edit(RecordKind.Supplier, "s1", mapOf("name" to "Fresh Farms Ltd", "phone" to "555-0101")))
        val shown = repo.suppliers.first().single()
        assertEquals(Triple("Fresh Farms Ltd", "555-0101", true), Triple(shown.name, shown.phone, shown.edited))
    }

    @Test
    fun `the supplier list is there offline, from the copy on the phone`() = runTest {
        repo.refreshSuppliers()
        server.close()

        assertFalse(repo.refreshSuppliers())
        assertEquals(listOf("Fresh Farms"), repo.suppliers.first().map { it.name })
    }

    @Test
    fun `a role not known yet pulls everything, so a manager on a weak signal still has a snapshot`() = runTest {
        role.value = null
        assertTrue(repo.sync())
        assertEquals(setOf("/v1/ingredients", "/v1/suppliers"), paths().toSet())
    }
}
