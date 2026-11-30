package dev.dineos.app

import dev.dineos.app.data.FieldConflict
import dev.dineos.app.data.Fields
import dev.dineos.app.data.PendingEdit
import dev.dineos.app.data.RecordKind
import dev.dineos.app.data.RecordRow
import dev.dineos.app.data.afterAccepted
import dev.dineos.app.data.afterRefused
import dev.dineos.app.data.encodeFields
import dev.dineos.app.data.merge3
import dev.dineos.app.data.mineFields
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MergeTest {
    private val base = mapOf("par_level" to "5000", "reorder_point" to "1000")

    @Test
    fun `disjoint edits merge without asking`() {
        val merge = merge3(base, mine = mapOf("par_level" to "6000"), theirs = base + ("reorder_point" to "2000"))
        assertEquals(mapOf("par_level" to "6000"), merge.patch)
        assertEquals(emptyList<FieldConflict>(), merge.conflicts)
        assertEquals(setOf("reorder_point"), merge.theirsOnly)
    }

    @Test
    fun `the same edit on both sides is no conflict and nothing to send`() {
        val merge = merge3(base, mine = mapOf("par_level" to "6000"), theirs = base + ("par_level" to "6000"))
        assertEquals(emptyMap<String, String?>(), merge.patch)
        assertEquals(emptyList<FieldConflict>(), merge.conflicts)
    }

    @Test
    fun `both changed one field to different values is a conflict`() {
        val merge = merge3(base, mine = mapOf("par_level" to "6000"), theirs = base + ("par_level" to "7000"))
        assertEquals(listOf(FieldConflict("par_level", "5000", "6000", "7000")), merge.conflicts)
        assertEquals(emptyMap<String, String?>(), merge.patch)
    }

    @Test
    fun `clearing a field counts as a change`() {
        val merge = merge3(base, mine = mapOf("par_level" to null), theirs = base + ("par_level" to "7000"))
        assertEquals(listOf(FieldConflict("par_level", "5000", null, "7000")), merge.conflicts)
    }

    @Test
    fun `a change of mine equal to the base loses to theirs without asking`() {
        val merge = merge3(base, mine = mapOf("par_level" to "5000"), theirs = base + ("par_level" to "7000"))
        assertEquals(emptyList<FieldConflict>(), merge.conflicts)
        assertEquals(emptyMap<String, String?>(), merge.patch)
    }

    /** Every combination of base, mine and theirs over a small domain, for two fields at once:
     * the rules hold for all 4^6 cases, not only the ones written out above. */
    @Test
    fun `merge invariants hold for every combination`() {
        val values = listOf(null, "1", "2", "3")
        val fields = listOf("a", "b")
        for (b1 in values) for (b2 in values) for (m1 in values) for (m2 in values) for (t1 in values) for (t2 in values) {
            val b = mapOf("a" to b1, "b" to b2)
            val t = mapOf("a" to t1, "b" to t2)
            // Only changed fields are queued, as the form does.
            val m = mapOf("a" to m1, "b" to m2).filter { (f, v) -> v != b[f] }
            val merge = merge3(b, m, t)
            for (f in fields) {
                val mineChanged = f in m
                val theirsChanged = t[f] != b[f]
                val conflict = mineChanged && theirsChanged && m[f] != t[f]
                assertEquals("conflict on $f for b=$b m=$m t=$t", conflict, merge.conflicts.any { it.field == f })
                // Never overwrite their change: a field they changed is never in the patch.
                if (theirsChanged) assertTrue("patch overwrote $f", f !in merge.patch)
                if (!conflict) {
                    val result = if (f in merge.patch) merge.patch[f] else t[f]
                    val expected = if (mineChanged) m[f] else t[f]
                    assertEquals("result of $f for b=$b m=$m t=$t", expected, result)
                }
            }
        }
    }

    @Test
    fun `a resolved conflict sends mine or a typed value, and nothing for theirs`() {
        val merge = merge3(
            mapOf("name" to "Fresh Co", "phone" to "1"),
            mine = mapOf("name" to "Fresh Co.", "phone" to "2"),
            theirs = mapOf("name" to "FreshCo", "phone" to "3"),
        )
        assertEquals(mapOf("name" to "Fresh Co."), merge.resolved(mapOf("name" to "Fresh Co.", "phone" to "3")))
        assertEquals(mapOf("name" to "Fresh Company", "phone" to "2"), merge.resolved(mapOf("name" to "Fresh Company", "phone" to "2")))
    }

    @Test
    fun `choosing a cleared value sends the clear`() {
        val merge = merge3(mapOf("phone" to "1"), mine = mapOf("phone" to null), theirs = mapOf("phone" to "3"))
        assertEquals(mapOf("phone" to null), merge.resolved(mapOf("phone" to null)))
    }

    @Test(expected = IllegalArgumentException::class)
    fun `resolving needs a choice for every conflict`() {
        merge3(base, mapOf("par_level" to "6000"), base + ("par_level" to "7000")).resolved(emptyMap())
    }

    private fun edit(mine: Fields, base: Fields = this.base, version: Int = 3) =
        PendingEdit("e1", RecordKind.Ingredient.name, "i1", "Paneer", "g", version, encodeFields(base), encodeFields(mine))

    private fun row(fields: Fields, version: Int) = RecordRow(RecordKind.Ingredient.name, "i1", version, "Paneer", "g", encodeFields(fields))

    @Test
    fun `an accepted edit is done, unless the owner typed more while it was out`() {
        assertNull(afterAccepted(edit(mapOf("par_level" to "6000")), row(base + ("par_level" to "6000"), 4)))
        // Typed 8000 while 6000 was in flight: 8000 stays queued, now against version 4.
        val left = afterAccepted(edit(mapOf("par_level" to "8000")), row(base + ("par_level" to "6000"), 4))!!
        assertEquals(4, left.baseVersion)
        assertEquals(mapOf("par_level" to "8000"), left.mineFields)
    }

    @Test
    fun `a refused edit rebases onto theirs or parks as a conflict`() {
        val rebased = afterRefused(edit(mapOf("par_level" to "6000")), row(base + ("reorder_point" to "2000"), 4))!!
        assertEquals(4, rebased.baseVersion)
        assertEquals(mapOf("par_level" to "6000"), rebased.mineFields)
        assertNull(rebased.theirs)

        val parked = afterRefused(edit(mapOf("par_level" to "6000")), row(base + ("par_level" to "7000"), 4))!!
        assertEquals(3, parked.baseVersion) // still against what I read
        assertEquals(4, parked.theirsVersion)

        assertNull(afterRefused(edit(mapOf("par_level" to "6000")), row(base + ("par_level" to "6000"), 4)))
    }

    @Test
    fun `values are normalized so equal values compare equal`() {
        assertEquals("2000", RecordKind.Ingredient.normalize("par_level", "2000.000"))
        assertEquals("0", RecordKind.Ingredient.normalize("par_level", "0.000"))
        // The API sends some decimals in exponent form.
        assertEquals("20000", RecordKind.Ingredient.normalize("par_level", "2E+4"))
        assertNull(RecordKind.Ingredient.normalize("par_level", " "))
        assertNull(RecordKind.Supplier.normalize("phone", ""))
        assertEquals("Fresh Co", RecordKind.Supplier.normalize("name", " Fresh Co "))
    }
}
