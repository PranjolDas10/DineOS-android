package dev.dineos.app

import dev.dineos.api.ChecklistsApi
import dev.dineos.api.model.PhotoIn
import dev.dineos.api.model.RunOut
import dev.dineos.api.model.Today
import dev.dineos.api.model.UploadUrlOut
import dev.dineos.app.data.AppPrefs
import dev.dineos.app.data.ChecklistDao
import dev.dineos.app.data.ChecklistRepository
import dev.dineos.app.data.ItemRow
import dev.dineos.app.data.PendingCheck
import dev.dineos.app.data.PendingPhoto
import dev.dineos.app.data.RefusedKind
import dev.dineos.app.data.RefusedOps
import dev.dineos.app.data.merge
import dev.dineos.app.data.uuid7
import dev.dineos.app.ui.SyncState
import dev.dineos.app.ui.groupRuns
import dev.dineos.app.ui.syncState
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.test.runTest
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
import java.time.Instant
import java.util.UUID

class ChecklistTest {
    private fun row(item: String, checked: Boolean, run: String = "run") =
        ItemRow(run, item, "Closing", "2026-11-15T04:00:00Z", 0, item, checked)

    private fun op(id: String, item: String, checked: Boolean, run: String = "run") =
        PendingCheck(id, run, item, checked, "2026-11-15T03:00:00Z")

    @Test
    fun `unsent taps stay on top of what the server says`() {
        val server = listOf(row("fryer", false), row("floors", true), row("till", false))
        val pending = listOf(
            op("02", "fryer", false), // checked, then unchecked: the later op wins...
            op("01", "fryer", true), // ...whatever order they are listed in
            op("03", "floors", false),
            op("04", "gone", true), // an item the server no longer lists
            op("05", "till", true, run = "other"), // same item id on another run
        )
        assertEquals(listOf(row("fryer", false), row("floors", false), row("till", false)), merge(server, pending))
        assertEquals(server, merge(server, emptyList()))
    }

    @Test
    fun `ids made later sort later`() {
        val ids = (0L until 50L).map { uuid7(nowMillis = 1_700_000_000_000 + it) }
        assertEquals(ids.map { it.toString() }, ids.map { it.toString() }.sorted())
        assertTrue(ids.all { it.version() == 7 && it.variant() == 2 })
        assertEquals(50, ids.toSet().size)
    }

    @Test
    fun `rows group into runs and count what is done`() {
        val rows = listOf(row("a", true), row("b", false), row("c", true, run = "late"))
        val runs = groupRuns(rows, now = Instant.parse("2026-11-15T03:00:00Z"))
        assertEquals(listOf("run" to 1, "late" to 1), runs.map { it.id to it.done })
        assertEquals(listOf(false, true), runs.map { it.complete })
        // Every row here is due at 04:00Z: overdue is read from the clock the caller passes in.
        assertEquals(listOf(false, false), runs.map { it.overdue })
        assertEquals(listOf(true, true), groupRuns(rows, now = Instant.parse("2026-11-15T04:00:01Z")).map { it.overdue })
    }

    @Test
    fun `the chip explains pending work by being offline`() {
        assertEquals(SyncState.Synced, syncState(pending = 0, offline = false))
        assertEquals(SyncState.Pending(2), syncState(pending = 2, offline = false))
        assertEquals(SyncState.Offline(2), syncState(pending = 2, offline = true))
    }
}

class CheckPhotoMergeTest {
    private fun row(checked: Boolean, photo: Boolean = false) = ItemRow("run", "fryer", "Closing", "2026-11-15T04:00:00Z", 0, "Fryer", checked, photo)
    private fun op(id: String, checked: Boolean) = PendingCheck(id, "run", "fryer", checked, "2026-11-15T03:00:00Z")
    private val photo = PendingPhoto("02", "run", "fryer")

    @Test
    fun `a photo shows only while its check is the item's latest`() {
        // Proof taken here: its check and its photo both unsent.
        assertTrue(merge(listOf(row(false)), listOf(op("02", true)), listOf(photo)).single().photo)
        // Unchecked afterwards: the server will show no photo, so neither does the phone.
        assertEquals(row(false), merge(listOf(row(false)), listOf(op("02", true), op("03", false)), listOf(photo)).single())
        // The check has synced, the photo hasn't yet.
        assertTrue(merge(listOf(row(true)), emptyList(), listOf(photo)).single().photo)
        // A plain re-check is a new check event without a photo.
        assertFalse(merge(listOf(row(true, photo = true)), listOf(op("04", true)), emptyList()).single().photo)
    }
}

/** The photo queue behind the checks, against a real HTTP server standing in for storage. */
class CheckPhotoSyncTest {
    @get:Rule val folder = TemporaryFolder()
    private val storage = MockWebServer()
    private val api = mockk<ChecklistsApi>()
    private val dao = mockk<ChecklistDao>(relaxed = true)
    private val refusedDao = FakeRefusedDao()
    private val check = op(UUID(7, 1).toString())

    private fun op(id: String) = PendingCheck(id, UUID(1, 1).toString(), UUID(2, 2).toString(), true, "2026-11-15T03:00:00Z")

    @Before
    fun start() {
        storage.start()
        folder.newFile("${check.id}.jpg").writeBytes(byteArrayOf(1, 2, 3))
        coEvery { dao.photos() } returns listOf(PendingPhoto(check.id, check.runId, check.itemId))
        coEvery { api.checklistUploadUrl(any()) } returns Response.success(UploadUrlOut("t/checklists/p.jpg", storage.url("/up").toString(), 600))
        coEvery { api.today() } returns Response.success(Today(date = "2026-11-15", runs = emptyList()))
        storage.enqueue(MockResponse(code = 200))
    }

    @After
    fun stop() = storage.close()

    private fun repository() = ChecklistRepository(api, dao, mockk(relaxed = true), RefusedOps(refusedDao), OkHttpClient(), folder.root, mockk(relaxed = true))

    @Test
    fun `a photo the server refuses is kept as refused, named by its checklist line, and its file goes`() = runTest {
        coEvery { dao.itemName(check.runId, check.itemId) } returns "Closing · Fryer off"
        coEvery { api.attachCheckPhoto(any(), any()) } returns Response.error(422, "".toResponseBody())

        assertTrue(repository().sync())

        val kept = refusedDao.rows.single()
        assertEquals(listOf(check.id, RefusedKind.CheckPhoto.name, "Closing · Fryer off", "422"), listOf(kept.id, kept.kind, kept.subject, kept.code.toString()))
        assertFalse(folder.root.resolve("${check.id}.jpg").exists())
    }

    @Test
    fun `a photo whose check the server doesn't have yet waits for the next run`() = runTest {
        coEvery { api.attachCheckPhoto(any(), any()) } returns Response.error(404, "".toResponseBody())
        val repo = repository()

        assertFalse(repo.sync())

        assertFalse(repo.offline.value) // the server answered; this is waiting, not offline
        coVerify { dao.photoStored(check.id, "t/checklists/p.jpg") } // kept, so a retry skips the upload
        coVerify(exactly = 0) { dao.deletePhotos(any()) }
        assertTrue(folder.root.resolve("${check.id}.jpg").exists())
    }

    @Test
    fun `an attached photo leaves the phone`() = runTest {
        val sent = slot<PhotoIn>()
        coEvery { api.attachCheckPhoto(UUID.fromString(check.id), capture(sent)) } returns Response.success(mockk<RunOut>())

        assertTrue(repository().sync())

        assertEquals("t/checklists/p.jpg", sent.captured.objectKey)
        coVerify { dao.deletePhotos(listOf(check.id)) }
        assertFalse(folder.root.resolve("${check.id}.jpg").exists())
    }

    @Test
    fun `a check the server refuses takes its photo with it`() = runTest {
        coEvery { dao.pending() } returns listOf(check)
        coEvery { api.recordChecks(any(), any()) } returns Response.error(404, "".toResponseBody())
        coEvery { dao.photos() } returns emptyList()

        assertTrue(repository().sync())

        coVerify { dao.deletePhotos(listOf(check.id)) }
        assertFalse(folder.root.resolve("${check.id}.jpg").exists())
    }
}

/** A run's queued checks when the server refuses the batch. */
class CheckBatchTest {
    private val refusedDao = FakeRefusedDao()
    @get:Rule val folder = TemporaryFolder()
    private val api = mockk<ChecklistsApi>()
    private val dao = mockk<ChecklistDao>(relaxed = true)
    private val run = UUID(1, 1).toString()
    private fun op(n: Long) = PendingCheck(UUID(7, n).toString(), run, UUID(2, n).toString(), true, "2026-11-15T03:00:00Z")
    private val ops = listOf(op(1), op(2), op(3))

    @Before
    fun setUp() {
        coEvery { dao.pending() } returns ops
        coEvery { dao.photos() } returns emptyList()
        coEvery { api.today() } returns Response.success(Today(date = "2026-11-15", runs = emptyList()))
    }

    @Test
    fun `one check the server refuses is dropped alone, with its photo`() = runTest {
        coEvery { api.recordChecks(any(), any()) } answers {
            val sent = secondArg<dev.dineos.api.model.ChecksIn>().checks
            // The batch is refused because of the second check; sent alone, the others go through.
            if (sent.any { it.id.toString() == ops[1].id }) Response.error(422, "".toResponseBody()) else Response.success(mockk<RunOut>())
        }
        folder.newFile("${ops[1].id}.jpg")
        folder.newFile("${ops[0].id}.jpg")

        val prefs = mockk<AppPrefs>(relaxed = true)
        assertTrue(ChecklistRepository(api, dao, mockk(relaxed = true), RefusedOps(refusedDao), OkHttpClient(), folder.root, prefs).sync())
        coVerify { prefs.setLastSync(any()) } // a refusal settles the queue: the sync succeeded

        // The batch, then each op once.
        coVerify(exactly = 4) { api.recordChecks(any(), any()) }
        coVerify { dao.deletePhotos(listOf(ops[1].id)) } // only the refused op's photo is forgotten
        coVerify { dao.delete(match { it.toSet() == ops.map { o -> o.id }.toSet() }) }
        assertFalse(folder.root.resolve("${ops[1].id}.jpg").exists())
        assertTrue(folder.root.resolve("${ops[0].id}.jpg").exists())
        // The refused op is not forgotten: it waits, with its reason, for a person to discard it.
        val kept = refusedDao.rows.single()
        assertEquals(ops[1].id to RefusedKind.Check.name, kept.id to kept.kind)
        assertEquals(422, kept.code)
    }

    @Test
    fun `a failure that isn't a refusal keeps every check queued`() = runTest {
        coEvery { api.recordChecks(any(), any()) } returns Response.error(500, "".toResponseBody())

        val prefs = mockk<AppPrefs>(relaxed = true)
        val repo = ChecklistRepository(api, dao, mockk(relaxed = true), RefusedOps(refusedDao), OkHttpClient(), folder.root, prefs)

        assertFalse(repo.sync())
        assertTrue(repo.offline.value)
        coVerify(exactly = 0) { dao.delete(any()) }
        coVerify(exactly = 0) { prefs.setLastSync(any()) }
    }
}

class CheckedByMergeTest {
    private val server = ItemRow("run", "fryer", "Closing", "2026-11-15T04:00:00Z", 0, "Fryer", true, false, "Priya", "2026-11-15T02:42:00Z")

    @Test
    fun `the server's name and time stand while nothing is unsent`() {
        assertEquals(server, merge(listOf(server), emptyList()).single())
    }

    @Test
    fun `my own unsent tick has a time but no name, and an unsent untick has neither`() {
        val unchecked = server.copy(checked = false, checkedBy = null, checkedAt = null)
        val mine = merge(listOf(unchecked), listOf(PendingCheck("01", "run", "fryer", true, "2026-11-15T03:00:00Z"))).single()
        assertNull(mine.checkedBy)
        assertEquals("2026-11-15T03:00:00Z", mine.checkedAt)
        val undone = merge(listOf(server), listOf(PendingCheck("01", "run", "fryer", false, "2026-11-15T03:00:00Z"))).single()
        assertNull(undone.checkedBy)
        assertNull(undone.checkedAt)
    }
}
