package dev.dineos.app

import app.cash.turbine.test
import dev.dineos.api.model.BaseUnit
import dev.dineos.api.model.OrderLineOut
import dev.dineos.api.model.SupplierOrderOut
import dev.dineos.app.data.Account
import dev.dineos.app.data.AccountRepository
import dev.dineos.app.data.MoreRepository
import dev.dineos.app.data.SignOutGate
import dev.dineos.app.ui.Load
import dev.dineos.app.ui.OrderEdits
import dev.dineos.app.ui.OrderItem
import dev.dineos.app.ui.PurchaseOrdersViewModel
import dev.dineos.app.ui.Sheet
import dev.dineos.app.ui.orderText
import dev.dineos.app.ui.quantityText
import dev.dineos.app.ui.sheet
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.math.BigDecimal
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

private val Butter = UUID.randomUUID()
private val Rice = UUID.randomUUID()
private val Mango = UUID.randomUUID()

/** 3 packs of 5 kg butter at $12.50 a pack, loose 750 g of rice (no price), and a supplier-less mango. */
private fun line(id: UUID, name: String, unit: BaseUnit, packQty: String?, packs: Int?, orderQty: String, price: Int?) = OrderLineOut(
    ingredientId = id, name = name, baseUnit = unit, status = OrderLineOut.Status.low,
    onHand = "1000", parLevel = "16000", needed = "15000", packQty = packQty, packPriceCents = price, packs = packs,
    orderQty = orderQty, costCents = if (price != null && packs != null) price * packs else null,
)

private val order = SupplierOrderOut(
    supplierId = UUID.randomUUID(), supplierName = "Fresh Foods", phone = "555-0100",
    lines = listOf(
        line(Butter, "Butter", BaseUnit.g, "5000", 3, "15000", 1250),
        line(Rice, "Rice", BaseUnit.g, null, null, "750", null),
    ),
    costCents = 3750,
)

class PurchaseOrderTextTest {
    private fun text(edits: OrderEdits = OrderEdits()) = sheet(order, edits, "Spice Route Kitchen", "Nov 30, 2026")

    @Test
    fun `the message lists lines, the estimated total and says when items have no price`() {
        assertEquals(
            """
            Hi Fresh Foods, here is our order for Spice Route Kitchen (Nov 30, 2026):

            - Butter: 3 × 5 kg
            - Rice: 750 g

            Estimated total: ${'$'}37.50 plus unpriced items

            Thank you!
            """.trimIndent(),
            text().text,
        )
    }

    @Test
    fun `quantities read like the dashboard`() {
        assertEquals("22.7 kg", quantityText(BigDecimal(22680), "g"))
        assertEquals("1.5 L", quantityText(BigDecimal(1500), "ml"))
        assertEquals("6 each", quantityText(BigDecimal(6), "each"))
        assertEquals("999 g", quantityText(BigDecimal(999), "g"))
    }

    @Test
    fun `a supplier-less greeting and no total when nothing is priced`() {
        val text = orderText("R", "d", null, listOf(OrderItem("Salt", "g", null, BigDecimal(500), null)))
        assertTrue(text.startsWith("Hi, here is our order for R (d):"))
        assertFalse(text.contains("Estimated total"))
    }

    @Test
    fun `edited counts change the total, and zero or dropped lines leave the message`() {
        val edited = text(OrderEdits(counts = mapOf(Butter to BigDecimal(2)), dropped = setOf(Rice)))
        assertEquals(2500L, edited.totalCents)
        assertTrue(edited.edited)
        assertFalse(edited.text.contains("Rice"))
        assertTrue(edited.text.contains("- Butter: 2 × 5 kg"))
        assertFalse(edited.text.contains("plus unpriced"))

        val zero = text(OrderEdits(counts = mapOf(Butter to BigDecimal.ZERO), dropped = setOf(Rice)))
        assertTrue(zero.empty)
        assertFalse(zero.text.contains("- "))
    }

    @Test
    fun `whole packs round, negatives clamp to zero, an untouched sheet is not edited`() {
        assertEquals(BigDecimal(3), text(OrderEdits(counts = mapOf(Butter to BigDecimal("2.5")))).lines[0].item.count)
        assertEquals(BigDecimal.ZERO, text(OrderEdits(counts = mapOf(Butter to BigDecimal(-4)))).lines[0].item.count)
        // A loose line keeps its fraction.
        assertEquals(BigDecimal("2.5"), text(OrderEdits(counts = mapOf(Rice to BigDecimal("2.5")))).lines[1].item.count)
        assertFalse(text().edited)
        // Typing the suggestion back is not an edit.
        assertFalse(text(OrderEdits(counts = mapOf(Butter to BigDecimal(3)))).edited)
    }
}

class PurchaseOrdersViewModelTest {
    @Before fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @After fun tearDown() = Dispatchers.resetMain()

    private fun vm(orders: List<SupplierOrderOut>? = listOf(order)): PurchaseOrdersViewModel {
        val repository = mockk<MoreRepository>()
        coEvery { repository.suggestedOrders() } returns orders
        val accounts = mockk<AccountRepository>()
        every { accounts.account } returns flowOf(Account("t", "Spice Route Kitchen", "owner", "America/Chicago"))
        // 2026-11-30 02:00 UTC is still Nov 29 in Chicago: the date is the restaurant's.
        val clock = Clock.fixed(Instant.parse("2026-11-30T02:00:00Z"), ZoneOffset.UTC)
        return PurchaseOrdersViewModel(repository, accounts, clock, SignOutGate())
    }

    private fun Load<List<Sheet>>.first() = (this as Load.Ready).value.first()

    @Test
    fun `loads, then steps, drops and resets one supplier`() = runTest {
        val vm = vm()
        vm.sheets.test {
            assertEquals(Load.Loading, awaitItem())
            vm.load()
            val suggested = awaitItem().first()
            assertTrue(suggested.text.contains("(Nov 29, 2026)"))
            assertEquals(3750L, suggested.totalCents)

            vm.step(order.lines[0], up = true)
            assertEquals(5000L, awaitItem().first().totalCents)
            vm.step(order.lines[0], up = false)
            vm.step(order.lines[0], up = false)
            expectMostRecentItem().first().let { assertEquals(2500L, it.totalCents) }

            vm.drop(order.lines[1])
            val dropped = expectMostRecentItem().first()
            assertEquals(1, dropped.lines.size)
            assertTrue(dropped.edited)

            vm.reset(order)
            val reset = expectMostRecentItem().first()
            assertEquals(2, reset.lines.size)
            assertEquals(3750L, reset.totalCents)
            assertFalse(reset.edited)
        }
    }

    @Test
    fun `a failed load says so and a retry recovers`() = runTest {
        val repository = mockk<MoreRepository>()
        coEvery { repository.suggestedOrders() } returnsMany listOf(null, listOf(order))
        val accounts = mockk<AccountRepository>()
        every { accounts.account } returns flowOf(null)
        val vm = PurchaseOrdersViewModel(repository, accounts, Clock.systemUTC(), SignOutGate())
        vm.sheets.test {
            assertEquals(Load.Loading, awaitItem())
            vm.load()
            assertEquals(Load.Failed, awaitItem())
            vm.load()
            assertTrue(awaitItem() is Load.Ready)
        }
    }

    @Test
    fun `steppers never go below zero`() = runTest {
        val vm = vm()
        vm.sheets.test {
            awaitItem()
            vm.load()
            awaitItem()
            repeat(5) { vm.step(order.lines[0], up = false) }
            assertEquals(0L, expectMostRecentItem().first().totalCents)
            vm.step(order.lines[0], up = true)
            assertEquals(1250L, expectMostRecentItem().first().totalCents)
        }
    }
}
