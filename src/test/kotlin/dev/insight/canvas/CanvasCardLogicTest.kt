package dev.insight.canvas

import dev.insight.graph.RelationKind
import org.junit.Assert.assertEquals
import org.junit.Test

class CanvasCardLogicTest {
    private fun usage(
        owner: String,
        path: String,
        kind: RelationKind = RelationKind.CALL,
    ) = CanvasUsage(owner.length, owner, owner, "/p/$path", path, 0, 1, kind)

    @Test fun `usages action key follows the loaded and visible state`() {
        assertEquals("canvas.card.usages.hide", usagesActionKey(loaded = true, listVisible = true))
        assertEquals("canvas.card.usages.show", usagesActionKey(loaded = true, listVisible = false))
        assertEquals("canvas.card.usages.retry", usagesActionKey(loaded = false, listVisible = true))
        assertEquals("canvas.card.usages.find", usagesActionKey(loaded = false, listVisible = false))
    }

    @Test fun `failure text falls back to the exception name`() {
        assertEquals("Unable to find usages: boom", usagesFailureText(IllegalStateException("boom")))
        assertEquals("Unable to find usages: IllegalStateException", usagesFailureText(IllegalStateException()))
    }

    @Test fun `headline and truncation notice describe the search`() {
        val none = CanvasUsageSearch(1, "f", emptyList(), false)
        assertEquals("No project usages found.", usagesHeadline(none))
        val one = CanvasUsageSearch(1, "f", listOf(usage("a", "A.kt")), false)
        assertEquals("Used by 1 site in 1 file", usagesHeadline(one))
        val found = CanvasUsageSearch(1, "f", listOf(usage("a", "A.kt"), usage("b", "B.kt")), true)
        assertEquals("Used by 2+ sites in 2 files", usagesHeadline(found))
        assertEquals("More usages exist; showing 2 sites.", usagesTruncatedText(found))
    }

    @Test fun `file detail appends the directory only when there is one`() {
        val nested = CanvasUsageFile("/p/src/A.kt", "src/A.kt", listOf(usage("run", "src/A.kt")))
        assertEquals("1 call in run · src", usageFileDetail(nested))
        val top = CanvasUsageFile("/p/A.kt", "A.kt", listOf(usage("run", "A.kt", RelationKind.REFERENCE)))
        assertEquals("1 use in run", usageFileDetail(top))
    }

    @Test fun `open all is offered only for more than one file`() {
        val a = CanvasUsageFile("/p/A.kt", "A.kt", listOf(usage("run", "A.kt")))
        val b = CanvasUsageFile("/p/B.kt", "B.kt", listOf(usage("run", "B.kt")))
        assertEquals(null, usagesOpenAllText(listOf(a)))
        assertEquals("Open all 2 files", usagesOpenAllText(listOf(a, b)))
    }

    @Test fun `hibernated anchor is spread evenly over the body`() {
        val text = "a\nb\nc\nd"
        assertEquals(100 + 12, hibernatedAnchorY(text, 10, 10, 100, 100))
        assertEquals(100 + 62, hibernatedAnchorY(text, 10, 12, 100, 100))
        assertEquals(100 + 87, hibernatedAnchorY(text, 10, 99, 100, 100))
        assertEquals(100 + 12, hibernatedAnchorY(text, 10, 0, 100, 100))
        assertEquals(50, hibernatedAnchorY("", 0, 5, 0, 100))
    }
}
