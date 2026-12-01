package dev.dineos.app

import app.cash.turbine.test
import dev.dineos.app.data.AccountRepository
import dev.dineos.app.data.EditDao
import dev.dineos.app.data.RefusedKind
import dev.dineos.app.data.RefusedOps
import dev.dineos.app.data.Role
import dev.dineos.app.data.EditRepository
import dev.dineos.app.data.EditableRecord
import dev.dineos.app.data.FieldConflict
import dev.dineos.app.data.Fields
import dev.dineos.app.data.PendingEdit
import dev.dineos.app.data.values
import dev.dineos.app.data.RecordApi
import dev.dineos.app.data.RecordKind
import dev.dineos.app.data.RecordRow
import dev.dineos.app.data.Session
import dev.dineos.app.data.SyncScheduler
import dev.dineos.app.data.Tokens
import dev.dineos.app.data.encodeFields
import dev.dineos.app.data.inConflict
import dev.dineos.app.data.mineFields
import dev.dineos.app.di.ApiJson
import dev.dineos.app.ui.Choice
import dev.dineos.app.ui.EditViewModel
import dev.dineos.app.ui.storedValue
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.Headers.Companion.headersOf
import okhttp3.MediaType.Companion.toMediaType
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import retrofit2.Retrofit
import retrofit2.converter.kotlinx.serialization.asConverterFactory

/** Room stand-in: the DAO's queries over two maps. Its @Transaction methods (applyEdit, settle)
 * are the real ones, so the tests run the code the phone runs. */
class FakeEditDao : EditDao() {
    val edits = MutableStateFlow<Map<String, PendingEdit>>(emptyMap())
    val records = MutableStateFlow<Map<Pair<String, String>, RecordRow>>(emptyMap())

    override fun edits(): Flow<List<PendingEdit>> = edits.map { it.values.sortedBy(PendingEdit::id) }
    override suspend fun pendingEdits() = edits.value.values.sortedBy(PendingEdit::id)
    override suspend fun edit(id: String) = edits.value[id]
    override suspend fun editOf(kind: String, recordId: String) = edits.value.values.firstOrNull { it.kind == kind && it.recordId == recordId }
    override fun records(kind: String): Flow<List<RecordRow>> = records.map { all -> all.values.filter { it.kind == kind }.sortedBy(RecordRow::label) }
    override fun recordFlow(kind: String, id: String): Flow<RecordRow?> = records.map { it[kind to id] }
    override suspend fun record(kind: String, id: String) = records.value[kind to id]
    override suspend fun upsert(edit: PendingEdit) = edits.update { it + (edit.id to edit) }
    override suspend fun upsert(row: RecordRow) = records.update { it + ((row.kind to row.id) to row) }
    override suspend fun upsertRows(rows: List<RecordRow>) = rows.forEach { upsert(it) }
    override suspend fun delete(id: String) = edits.update { it - id }
    override suspend fun clearRecords(kind: String) = records.update { all -> all.filterKeys { it.first != kind } }

    private fun <T> MutableStateFlow<T>.update(f: (T) -> T) { value = f(value) }
}

/** The backend's versioned-record rules, as a real HTTP server: PATCH applies only at the
 * version If-Match names (else 412), and bumps it; GET and the list read. */
class FakeBackend : Dispatcher() {
    data class Rec(val version: Int, val fields: Map<String, String?>)
    val records = mutableMapOf<String, Rec>() // by "path/id"
    val patches = mutableListOf<RecordedRequest>()

    fun json(path: String, id: String, rec: Rec) = JsonObject(
        mapOf("id" to JsonPrimitive(id), "version" to JsonPrimitive(rec.version), "base_unit" to JsonPrimitive("g")) +
            rec.fields.mapValues { (_, v) -> v?.let(::JsonPrimitive) ?: JsonNull } +
            (if (path == "ingredients") mapOf("name" to JsonPrimitive("Paneer")) else emptyMap()),
    )

    private fun ok(body: JsonObject) = MockResponse(200, headersOf("Content-Type", "application/json"), body.toString())

    override fun dispatch(request: RecordedRequest): MockResponse {
        val parts = request.url.encodedPath.trim('/').split('/') // v1, path, id?
        val path = parts[1]
        if (parts.size == 2) {
            val items = records.filterKeys { it.startsWith("$path/") }.map { (k, r) -> json(path, k.substringAfter('/'), r) }
            return ok(JsonObject(mapOf("items" to JsonArray(items), "next_cursor" to JsonNull)))
        }
        val key = "$path/${parts[2]}"
        val rec = records[key] ?: return MockResponse(404, headersOf(), "")
        return when (request.method) {
            "GET" -> ok(json(path, parts[2], rec))
            else -> {
                patches += request
                if (request.headers["If-Match"] != "\"${rec.version}\"") return MockResponse(412, headersOf(), "")
                val body = ApiJson.parseToJsonElement(request.body!!.utf8()).jsonObject
                val next = Rec(rec.version + 1, rec.fields + body.mapValues { (_, v) -> (v as? JsonPrimitive)?.takeUnless { it is JsonNull }?.content })
                records[key] = next
                ok(json(path, parts[2], next))
            }
        }
    }
}

class EditRepositoryTest {
    private val backend = FakeBackend()
    private val server = MockWebServer()
    private val dao = FakeEditDao()
    private val refusedDao = FakeRefusedDao()
    private val accounts = mockk<AccountRepository> { coEvery { role() } returns Role.Owner }
    private lateinit var repo: EditRepository
    private val kind = RecordKind.Ingredient
    private val key = "ingredients/i1"

    @Before
    fun start() {
        server.dispatcher = backend
        server.start()
        val api = Retrofit.Builder().baseUrl(server.url("/")).addConverterFactory(ApiJson.asConverterFactory("application/json".toMediaType())).build().create(RecordApi::class.java)
        repo = EditRepository(api, dao, mockk<SyncScheduler>(relaxed = true), RefusedOps(refusedDao), accounts, mockk(relaxed = true))
        backend.records[key] = FakeBackend.Rec(3, mapOf("par_level" to "5000.000", "reorder_point" to "1000.000"))
    }

    @After
    fun stop() = server.close()

    private fun server(): Map<String, String?> = backend.records.getValue(key).fields.mapValues { (f, v) -> kind.normalize(f, v) }

    /** The other device: saves straight to the server. */
    private fun theyChange(vararg changes: Pair<String, String?>) {
        val rec = backend.records.getValue(key)
        backend.records[key] = FakeBackend.Rec(rec.version + 1, rec.fields + changes)
    }

    @Test
    fun `an edit sends only what changed, at the version it was made on`() = runTest {
        assertTrue(repo.sync()) // pulls the record so a form can open offline
        assertTrue(repo.edit(kind, "i1", mapOf("par_level" to "6000", "reorder_point" to "1000")))
        assertEquals(mapOf("par_level" to "6000"), dao.pendingEdits().single().mineFields)

        assertTrue(repo.sync())
        val patch = backend.patches.single()
        assertEquals("\"3\"", patch.headers["If-Match"])
        assertEquals("""{"par_level":"6000"}""", patch.body!!.utf8())
        assertEquals("6000", server()["par_level"])
        assertTrue(dao.pendingEdits().isEmpty())
        assertEquals(4, dao.records.value.getValue(kind.name to "i1").version)
    }

    @Test
    fun `disjoint edits merge on their own after a 412`() = runTest {
        repo.sync()
        repo.edit(kind, "i1", mapOf("par_level" to "6000", "reorder_point" to "1000"))
        theyChange("reorder_point" to "2000")

        assertTrue(repo.sync())
        assertEquals(mapOf("par_level" to "6000", "reorder_point" to "2000"), server())
        assertEquals(2, backend.patches.size) // refused once (412), rebased, accepted
        assertTrue(dao.pendingEdits().isEmpty())
    }

    @Test
    fun `the same field changed on both sides parks the edit and overwrites nothing`() = runTest {
        repo.sync()
        repo.edit(kind, "i1", mapOf("par_level" to "6000", "reorder_point" to "1000"))
        theyChange("par_level" to "7000")

        assertTrue(repo.sync()) // a conflict is not a network failure
        assertEquals("7000", server()["par_level"])
        val parked = dao.pendingEdits().single()
        assertTrue(parked.inConflict)
        assertEquals(1, backend.patches.size)

        // A later sync leaves it alone: only a person can settle it.
        repo.sync()
        assertEquals(1, backend.patches.size)

        // Keep mine: sent against their version, and the server ends with my value.
        assertTrue(repo.resolve(parked.id, mapOf("par_level" to "6000")))
        assertTrue(repo.sync())
        assertEquals("\"4\"", backend.patches.last().headers["If-Match"])
        assertEquals("6000", server()["par_level"])
        assertTrue(dao.pendingEdits().isEmpty())
    }

    @Test
    fun `taking theirs for every conflict sends nothing`() = runTest {
        repo.sync()
        repo.edit(kind, "i1", mapOf("par_level" to "6000", "reorder_point" to "1000"))
        theyChange("par_level" to "7000")
        repo.sync()

        assertTrue(repo.resolve(dao.pendingEdits().single().id, mapOf("par_level" to "7000")))
        assertTrue(dao.pendingEdits().isEmpty())
        repo.sync()
        assertEquals(1, backend.patches.size)
        assertEquals("7000", server()["par_level"])
    }

    @Test
    fun `a resolve missing a choice changes nothing`() = runTest {
        repo.sync()
        repo.edit(kind, "i1", mapOf("par_level" to "6000", "reorder_point" to "1000"))
        theyChange("par_level" to "7000")
        repo.sync()
        assertFalse(repo.resolve(dao.pendingEdits().single().id, emptyMap()))
        assertTrue(dao.pendingEdits().single().inConflict)
    }

    @Test
    fun `editing again folds into the queued edit, and typing the base back undoes it`() = runTest {
        repo.sync()
        repo.edit(kind, "i1", mapOf("par_level" to "6000", "reorder_point" to "1000"))
        repo.edit(kind, "i1", mapOf("par_level" to "6000", "reorder_point" to "1500"))
        assertEquals(mapOf("par_level" to "6000", "reorder_point" to "1500"), dao.pendingEdits().single().mineFields)
        repo.edit(kind, "i1", mapOf("par_level" to "5000", "reorder_point" to "1000"))
        assertTrue(dao.pendingEdits().isEmpty())
    }

    @Test
    fun `typing back to the old value while the edit is being sent stays queued`() = runTest {
        repo.sync()
        repo.edit(kind, "i1", mapOf("par_level" to "6000", "reorder_point" to "1000"))
        // The send is out: going back to 5000 must not delete the edit, or the server keeps 6000.
        dao.applyEdit(kind, "i1", mapOf("par_level" to "5000", "reorder_point" to "1000"), sending = true) { "x" }
        assertEquals(mapOf("par_level" to "5000"), dao.pendingEdits().single().mineFields)
    }

    @Test
    fun `the form shows the server copy with my queued edit on top`() = runTest {
        repo.sync()
        repo.record(kind, "i1").test {
            assertEquals(EditableRecord(kind, "i1", "Paneer", "g", mapOf("par_level" to "5000", "reorder_point" to "1000"), pending = false, conflict = false), awaitItem())
            repo.edit(kind, "i1", mapOf("par_level" to "6000", "reorder_point" to "1000"))
            assertEquals("6000", awaitItem()!!.values["par_level"])
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `a record deleted on the server drops the edit`() = runTest {
        repo.sync()
        repo.edit(kind, "i1", mapOf("par_level" to "6000", "reorder_point" to "1000"))
        backend.records.remove(key)
        assertTrue(repo.sync())
        assertTrue(dao.pendingEdits().isEmpty())
        // Not forgotten: the owner sees that the change didn't land, and why.
        val kept = refusedDao.rows.single()
        assertEquals(RefusedKind.Edit.name, kept.kind)
        assertEquals(404, kept.code)
    }

    @Test
    fun `no server keeps the edit queued`() = runTest {
        repo.sync()
        repo.edit(kind, "i1", mapOf("par_level" to "6000", "reorder_point" to "1000"))
        server.close()
        assertFalse(repo.sync())
        assertTrue(repo.offline.value)
        assertEquals(1, dao.pendingEdits().size)
    }

    @Test
    fun `no copy of the record means no edit`() = runTest {
        assertFalse(repo.edit(kind, "i1", mapOf("par_level" to "6000", "reorder_point" to "1000")))
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class EditViewModelTest {
    private val conflicts = MutableStateFlow<List<PendingEdit>>(emptyList())
    private val all = MutableStateFlow<List<PendingEdit>>(emptyList())
    private val repo = mockk<EditRepository>(relaxed = true) {
        every { this@mockk.conflicts } returns this@EditViewModelTest.conflicts
        every { edits } returns all
    }
    private val tokens = MutableStateFlow<Tokens?>(Tokens("a", "r"))
    private val session = mockk<Session> { every { this@mockk.tokens } returns this@EditViewModelTest.tokens }

    private val base: Fields = mapOf("par_level" to "5000", "reorder_point" to "1000")
    private val parked = PendingEdit(
        "e1", RecordKind.Ingredient.name, "i1", "Paneer", "g", 3,
        encodeFields(base), encodeFields(mapOf("par_level" to "6000", "reorder_point" to "1500")),
        4, encodeFields(mapOf("par_level" to "7000", "reorder_point" to "1000")),
    )

    @Before fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @After fun tearDown() = Dispatchers.resetMain()

    @Test
    fun `the merge screen lists conflicts and what merged on its own`() = runTest {
        val vm = EditViewModel(repo, session)
        vm.conflicts.test {
            assertEquals(emptyList<Any>(), awaitItem())
            conflicts.value = listOf(parked)
            val ui = awaitItem().single()
            assertEquals(listOf(FieldConflict("par_level", "5000", "6000", "7000")), ui.conflicts)
            assertEquals(mapOf("reorder_point" to "1500"), ui.mineOnly)
            assertNull(ui.picked()) // nothing chosen for the owner
        }
    }

    @Test
    fun `save merged waits for every choice, then sends typed values in the base unit`() = runTest {
        conflicts.value = listOf(parked)
        val vm = EditViewModel(repo, session)
        coEvery { repo.resolve(any(), any()) } returns true

        vm.resolve("e1")
        coVerify(exactly = 0) { repo.resolve(any(), any()) }

        vm.choose("e1", "par_level", Choice.Typed("6.5")) // kg on screen
        vm.resolve("e1")
        coVerify { repo.resolve("e1", mapOf("par_level" to "6500")) }
    }

    @Test
    fun `keep mine and take theirs pick those values`() = runTest {
        conflicts.value = listOf(parked)
        val vm = EditViewModel(repo, session)
        vm.choose("e1", "par_level", Choice.Theirs)
        assertEquals(mapOf("par_level" to "7000"), vm.conflicts.value.single().picked())
        vm.choose("e1", "par_level", Choice.Mine)
        assertEquals(mapOf("par_level" to "6000"), vm.conflicts.value.single().picked())
    }

    @Test
    fun `choices are forgotten at sign-out`() = runTest {
        conflicts.value = listOf(parked)
        val vm = EditViewModel(repo, session)
        vm.choose("e1", "par_level", Choice.Mine)
        tokens.value = null
        assertNull(vm.conflicts.value.single().picked())
    }

    @Test
    fun `form values convert between the counting unit and the base unit`() {
        assertEquals("2500", storedValue(RecordKind.Ingredient, "par_level", "2.5", "g").getOrThrow())
        assertNull(storedValue(RecordKind.Ingredient, "par_level", "", "g").getOrThrow())
        assertTrue(storedValue(RecordKind.Ingredient, "par_level", "lots", "g").isFailure)
        assertTrue(storedValue(RecordKind.Supplier, "name", " ", null).isFailure)
        assertNull(storedValue(RecordKind.Supplier, "phone", "", null).getOrThrow())
        // Contact fields: optional, and an email must look like one (the API's own rule), so a bad
        // address is caught on the phone instead of coming back later as a refused edit.
        assertNull(storedValue(RecordKind.Supplier, "contact_name", " ", null).getOrThrow())
        assertNull(storedValue(RecordKind.Supplier, "email", "", null).getOrThrow())
        assertEquals("orders@fresh.example", storedValue(RecordKind.Supplier, "email", " orders@fresh.example ", null).getOrThrow())
        assertTrue(storedValue(RecordKind.Supplier, "email", "orders at fresh", null).isFailure)
    }

    @Test
    fun `a supplier record keeps its contact name and email, null when the server has none`() {
        val json = kotlinx.serialization.json.Json.parseToJsonElement("""{"id":"s1","version":3,"name":"Fresh Co","phone":null,"contact_name":"Dana","email":"orders@fresh.example"}""") as kotlinx.serialization.json.JsonObject
        val values = RecordKind.Supplier.row(json).values
        assertEquals("Dana", values["contact_name"])
        assertEquals("orders@fresh.example", values["email"])
        assertNull(values["phone"])
        // A record cached before this build has no such keys: they read as not set.
        val old = kotlinx.serialization.json.Json.parseToJsonElement("""{"id":"s1","version":3,"name":"Fresh Co"}""") as kotlinx.serialization.json.JsonObject
        assertNull(RecordKind.Supplier.row(old).values["email"])
    }

}
