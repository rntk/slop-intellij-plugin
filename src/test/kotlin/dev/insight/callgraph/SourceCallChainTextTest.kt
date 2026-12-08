package dev.insight.callgraph

import dev.insight.graph.CallDirection
import dev.insight.graph.CallGraphEdge
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SourceCallChainTextTest {
    @Test fun `column roles follow the depth`() {
        assertEquals("caller depth 2", columnRole(-2))
        assertEquals("selected", columnRole(0))
        assertEquals("call depth 3", columnRole(3))
        assertEquals("4. run · selected", columnTitle(4, "run", 0))
    }

    @Test fun `summary counts callers, columns and calls`() {
        val chain = SourceCallChain(listOf(1, 2, 3), mapOf(1 to -1, 2 to 0, 3 to 1), setOf(CallGraphEdge(1, 2), CallGraphEdge(2, 3)))
        assertEquals("Root · 1 callers · 3 source columns · 2 calls", chainSummary("Root", chain))
    }

    @Test fun `show more says how many of the hidden ones appear`() {
        assertEquals("+ Show 2 more callers", showMoreLabel(2, "callers"))
        assertEquals("+ Show 3 of 7 more called functions", showMoreLabel(7, "called functions"))
        assertEquals("+ Show 1 of 5 more callers", showMoreLabel(5, "callers", limit = 1))
    }

    @Test fun `tab titles name the direction`() {
        assertEquals("f", chainTabTitle("f", CallDirection.BOTH))
        assertEquals("callers of f", chainTabTitle("f", CallDirection.CALLERS))
        assertEquals("calls from f", chainTabTitle("f", CallDirection.CALLEES))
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

    @Test fun `focus and explore buttons depend on the selection`() {
        assertFalse(canFocusOnNode(null, null))
        assertFalse(canFocusOnNode(0, true))
        assertFalse(canFocusOnNode(2, false))
        assertFalse(canFocusOnNode(2, null))
        assertTrue(canFocusOnNode(2, true))
        assertTrue(canExploreFlow(null, null))
        assertTrue(canExploreFlow(0, true))
        assertFalse(canExploreFlow(2, false))
        assertFalse(canExploreFlow(2, null))
    }
}
