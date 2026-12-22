package dev.insight.callgraph

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SourceCallChainTextTest {
    @Test fun `show more says how many of the hidden ones appear`() {
        assertEquals("+ Show 2 more callers", showMoreLabel(2, "callers"))
        assertEquals("+ Show 3 of 7 more called functions", showMoreLabel(7, "called functions"))
        assertEquals("+ Show 1 of 5 more callers", showMoreLabel(5, "callers", limit = 1))
    }

    @Test fun `column selection moves within bounds`() {
        assertEquals(2, movedColumn(1, 1, 5))
        assertEquals(0, movedColumn(0, -1, 5))
        assertEquals(4, movedColumn(4, 3, 5))
        assertEquals(-1, movedColumn(-1, 1, 0))
    }

    @Test fun `columns near the viewport keep their editors`() {
        // 100 wide columns, viewport 300..500: columns 1 through 6 qualify.
        val near = (0..9).filter { columnNearViewport(it, 100, 300, 500) }
        assertEquals((1..6).toList(), near)
        assertFalse(columnNearViewport(0, 100, 300, 500))
    }

    @Test fun `tooltip lists names escaped and truncated`() {
        assertEquals("<html>a&lt;b<br>c</html>", hiddenNodesTooltip(listOf("a<b", "c")))
        val long = hiddenNodesTooltip(List(5) { "n$it" }, limit = 2)
        assertEquals("<html>n0<br>n1<br>…</html>", long)
        assertEquals("<html></html>", hiddenNodesTooltip(emptyList()))
    }

    @Test fun `call graph summary flags truncation`() {
        assertEquals("3 functions · 2 calls", callGraphSummary(3, 2, false))
        assertEquals("3 functions · 2 calls · incomplete", callGraphSummary(3, 2, true))
    }

    @Test fun `focus button depends on the selection`() {
        assertFalse(canFocusOnNode(null, null))
        assertFalse(canFocusOnNode(0, true))
        assertFalse(canFocusOnNode(2, false))
        assertFalse(canFocusOnNode(2, null))
        assertTrue(canFocusOnNode(2, true))
    }
}
