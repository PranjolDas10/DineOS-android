package dev.dineos.app

import dev.dineos.api.model.ReceiptOut
import dev.dineos.app.ui.ReadingTimeout
import dev.dineos.app.ui.ReceiptsUi
import dev.dineos.app.ui.isStuck
import dev.dineos.app.ui.pollDelayMillis
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.util.UUID

private val Sent = Instant.parse("2026-12-01T10:00:00Z")

private fun receipt(status: String, id: Long = 1) = ReceiptOut(
    id = UUID(id, id),
    status = status,
    supplierName = null,
    receiptDate = null,
    totalCents = null,
    model = null,
    promptVersion = null,
    inputTokens = null,
    outputTokens = null,
    failureReason = null,
    version = 1,
    createdAt = Sent.toString(),
    updatedAt = Sent.toString(),
)

class ReceiptsWatchTest {
    @Test
    fun `asking again eases off from two seconds and never goes past fifteen`() {
        val waits = (0..8).map { pollDelayMillis(it) }
        assertEquals(2_000L, waits.first())
        assertEquals(listOf(2_000L, 3_000L, 4_500L, 6_750L, 10_125L, 15_000L, 15_000L, 15_000L, 15_000L), waits)
    }

    @Test
    fun `a receipt still being read is stuck only after the timeout`() {
        val reading = receipt("uploaded")
        assertFalse(isStuck(reading, Sent.plus(ReadingTimeout)))
        assertTrue(isStuck(reading, Sent.plus(ReadingTimeout).plusSeconds(1)))
    }

    @Test
    fun `only a receipt being read can be stuck`() {
        val late = Sent.plusSeconds(3_600)
        assertFalse(isStuck(receipt("parsed"), late))
        assertFalse(isStuck(receipt("confirmed"), late))
        assertFalse(isStuck(receipt("failed"), late))
    }

    @Test
    fun `an unreadable timestamp is never stuck`() {
        assertFalse(isStuck(receipt("uploaded").copy(updatedAt = "yesterday"), Sent))
    }

    @Test
    fun `a retried receipt reads from the retry, not from when it was first scanned`() {
        val retried = receipt("uploaded").copy(createdAt = Sent.minusSeconds(3_600).toString(), updatedAt = Sent.toString())
        assertFalse(isStuck(retried, Sent.plusSeconds(10)))
    }

    @Test
    fun `reading counts photos on the phone and receipts in flight, not the stuck ones`() {
        val fresh = receipt("uploaded", 1)
        val old = receipt("uploaded", 2)
        val ui = ReceiptsUi(uploading = 1, receipts = listOf(fresh, old, receipt("parsed", 3)), stuck = setOf(old.id.toString()))
        assertEquals(2, ui.reading)
        assertEquals(1, ui.toReview)
    }
}
