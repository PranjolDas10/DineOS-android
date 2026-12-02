package dev.dineos.app.ui

import android.app.Application
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import dev.dineos.app.data.ItemRow
import dev.dineos.app.data.StockItem
import dev.dineos.app.data.StockStatus
import dev.dineos.app.ui.theme.DineTheme
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import java.math.BigDecimal
import java.time.Instant
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The owner's main flows, as the screen shows them: a ViewModel stand-in feeds the state, and
 * the test taps what a thumb would tap. The plain Application keeps Hilt, WorkManager and push
 * out of a test about pixels. Native graphics, so text is measured with real font metrics (the
 * sync chip's fallback depends on whether its words fit). */
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(RobolectricTestRunner::class)
// SDK 34: the newest Robolectric image that runs on CI's JDK 17 (35 and up need JDK 21).
@Config(application = Application::class, sdk = [34])
class ScreensUiTest {
    @get:Rule val rule = createComposeRule()

    private val row = ItemRow("run-1", "item-1", "Closing checklist", "2026-11-30T23:00:00Z", 0, "Fryer off, oil filtered", checked = false)
    private val run = RunUi("run-1", "Closing checklist", Instant.parse("2026-11-30T23:00:00Z"), overdue = false, items = listOf(row))

    private fun today(ui: TodayUi): TodayViewModel = mockk(relaxed = true) {
        every { this@mockk.ui } returns MutableStateFlow(ui)
        every { photoDropped } returns emptyFlow()
    }

    @Test fun `tapping the circle checks a line off and offers undo`() {
        val vm = today(TodayUi(runs = listOf(run), refreshing = false))
        rule.setContent { DineTheme { TodayScreen(vm, onProve = {}, onLowStock = {}) } }

        rule.onNodeWithText("0 / 1").assertIsDisplayed()
        rule.onNodeWithContentDescription("Fryer off, oil filtered").performClick()

        verify { vm.toggle(row) }
        rule.onNodeWithText("Ticked Fryer off, oil filtered").assertIsDisplayed()
        rule.onNodeWithText("Undo").performClick()
        verify { vm.setChecked(row, false) }
    }

    @Test fun `a thumb landing on the words does not record anything`() {
        val vm = today(TodayUi(runs = listOf(run), refreshing = false))
        rule.setContent { DineTheme { TodayScreen(vm, onProve = {}, onLowStock = {}) } }

        rule.onNodeWithText("Fryer off, oil filtered").performClick()

        verify(exactly = 0) { vm.toggle(any()) }
    }

    private fun receipt(status: String, n: Long) = dev.dineos.api.model.ReceiptOut(
        id = java.util.UUID(n, n), status = status, supplierName = null, receiptDate = null, totalCents = null, model = null,
        promptVersion = null, inputTokens = null, outputTokens = null, failureReason = null, version = 1,
        createdAt = "2026-12-01T10:00:00Z", updatedAt = "2026-12-01T10:00:00Z",
    )

    @Test fun `a receipt stuck reading and one that failed each offer a way out`() {
        val stuck = receipt("uploaded", 1)
        val failed = receipt("failed", 2)
        val vm = mockk<ReceiptsViewModel>(relaxed = true) {
            every { ui } returns MutableStateFlow(ReceiptsUi(receipts = listOf(stuck, failed), refreshing = false, stuck = setOf(stuck.id.toString())))
        }
        rule.setContent { DineTheme { ReceiptsScreen(vm, onBack = {}, onOpen = {}) } }

        rule.onNodeWithText("Taking longer than usual", substring = true).assertIsDisplayed()
        rule.onNodeWithText("Check again").performClick()
        verify { vm.refresh() }
        rule.onNodeWithText("Try again").performClick()
        verify { vm.retry(failed) }
    }

    @Test fun `the camera button on a line asks for photo proof of that line`() {
        var proved: ItemRow? = null
        rule.setContent { DineTheme { TodayScreen(today(TodayUi(runs = listOf(run), refreshing = false)), onProve = { proved = it }, onLowStock = {}) } }

        rule.onNodeWithContentDescription("Add photo proof for Fryer off, oil filtered").performClick()

        assert(proved == row)
    }

    @Test fun `no run yet today is an empty state that says when it appears, not an error`() {
        rule.setContent { DineTheme { TodayScreen(today(TodayUi(refreshing = false, shiftsKnown = true, mineOnly = true)), onProve = {}, onLowStock = {}) } }

        rule.onNodeWithText("No checklist today").assertIsDisplayed()
        rule.onNodeWithText("It appears at the start of the day", substring = true).assertIsDisplayed()
        rule.onNodeWithText("My shifts today").assertIsDisplayed()
        rule.onNodeWithText("You're not scheduled today.").assertIsDisplayed()
    }

    @Test fun `first load shows the list's shape, not a blank page or a spinner`() {
        rule.setContent { DineTheme { TodayScreen(today(TodayUi(refreshing = true)), onProve = {}, onLowStock = {}) } }

        rule.onNodeWithContentDescription("Loading…").assertIsDisplayed()
    }

    @Test fun `tapping a stock line opens its count`() {
        val item = StockItem("ing-1", "Butter", "g", BigDecimal("1470"), BigDecimal("4000"), BigDecimal("1500"), StockStatus.Low, change = null)
        val vm: CountViewModel = mockk(relaxed = true) {
            every { ui } returns MutableStateFlow(CountUi(items = listOf(item), refreshing = false))
            every { photoDropped } returns emptyFlow()
        }
        rule.setContent { DineTheme { CountScreen(vm, onWastePhoto = {}) } }

        // Status is an icon and a word, never color alone.
        rule.onNodeWithText("Low").assertIsDisplayed()
        rule.onNodeWithText("Butter").performClick()

        verify { vm.openCount("ing-1") }
    }

    @Test fun `a shelf that matches is counted in one tap, with no sheet`() {
        val item = StockItem("ing-1", "Butter", "g", BigDecimal("3500"), BigDecimal("4000"), BigDecimal("1500"), StockStatus.Ok, change = null)
        val vm: CountViewModel = mockk(relaxed = true) {
            every { ui } returns MutableStateFlow(CountUi(items = listOf(item), refreshing = false))
            every { photoDropped } returns emptyFlow()
        }
        rule.setContent { DineTheme { CountScreen(vm, onWastePhoto = {}) } }

        rule.onNodeWithContentDescription("Matches expected: Butter").performClick()

        verify { vm.confirmExpected("ing-1") }
        verify(exactly = 0) { vm.openCount(any()) }
    }

    @Test fun `negative stock says it needs a count, with no number and no matches button`() {
        val item = StockItem("ing-2", "Mango pulp", "g", BigDecimal("-22600"), null, null, StockStatus.Out, change = null)
        val vm: CountViewModel = mockk(relaxed = true) {
            every { ui } returns MutableStateFlow(CountUi(items = listOf(item), refreshing = false))
            every { photoDropped } returns emptyFlow()
        }
        rule.setContent { DineTheme { CountScreen(vm, onWastePhoto = {}) } }

        // The badge and the detail line both say it (and the filter chip too), instead of a number.
        assert(rule.onAllNodesWithText("Needs a count", useUnmergedTree = true).fetchSemanticsNodes().size >= 2)
        rule.onNodeWithContentDescription("Matches expected: Mango pulp").assertDoesNotExist()
        rule.onNodeWithText("Out").assertDoesNotExist()
    }

    @Test fun `the sync chip is silent when everything is sent`() {
        rule.setContent { DineTheme { SyncChip(SyncState.Synced) } }

        rule.onNodeWithText("Synced").assertDoesNotExist()
    }

    @Test fun `at a large font the sync chip keeps the count instead of ellipsizing it`() {
        rule.setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(density.density, fontScale = 2f)) {
                DineTheme { Box(Modifier.width(300.dp)) { SyncChip(SyncState.Offline(12)) } }
            }
        }

        rule.onNodeWithText("Offline · 12").assertIsDisplayed()
    }

    @Test fun `with room the sync chip says the whole state`() {
        rule.setContent { DineTheme { Box(Modifier.width(400.dp)) { SyncChip(SyncState.Offline(12)) } } }

        rule.onNodeWithText("Offline · 12 pending").assertIsDisplayed()
    }
}
