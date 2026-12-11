package dev.insight.callgraph

import org.junit.Assert.assertEquals
import org.junit.Test

/** Line changes from the IDE's line comparison, as computed by [DiffService.lineChanges]. */
class DiffHunksTest {
    private val before = (1..20).joinToString("\n", postfix = "\n") { "line $it" }

    @Test
    fun `test modified line maps to its line change`() {
        val after = before.replace("line 8\n", "line 8 changed\n")
        val changes = DiffService.lineChanges(before, after)
        assertEquals(listOf(LineChange(7, 8, 7, 8)), changes)
    }

    @Test
    fun `test insertion and deletion`() {
        val after = before.replace("line 3\n", "line 3\nnew a\nnew b\n").replace("line 15\nline 16\n", "")
        val changes = DiffService.lineChanges(before, after)
        assertEquals(
            listOf(
                LineChange(3, 3, 3, 5),
                LineChange(14, 16, 16, 16),
            ),
            changes,
        )
    }

    @Test
    fun `test identical texts have no changes`() {
        assertEquals(emptyList<LineChange>(), DiffService.lineChanges(before, before))
    }
}
