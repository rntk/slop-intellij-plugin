package dev.insight.callgraph

import dev.insight.graph.CallGraphEdge
import dev.insight.graph.CallGraphNode
import dev.insight.graph.Emphasis
import dev.insight.graph.FileGraphHighlight
import dev.insight.graph.GraphDecorations
import dev.insight.graph.NodeDecoration
import dev.insight.graph.SymbolKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.awt.Dimension
import java.awt.Point
import java.awt.Rectangle

class CallGraphCanvasLogicTest {
    private val none = FileGraphHighlight(emptySet(), emptySet())

    private fun emphasis(
        matches: Set<Int>? = null,
        selected: Int? = null,
        highlight: FileGraphHighlight = none,
        decorations: GraphDecorations = GraphDecorations.NONE,
    ) = CanvasEmphasis(matches, selected, highlight, decorations)

    @Test fun `nothing is muted without a highlight, spotlight or search`() {
        val e = emphasis()
        assertNull(e.focus(emptyList()))
        assertFalse(e.nodeMuted(1, null))
        assertFalse(e.edgeMuted(CallGraphEdge(1, 2), null))
    }

    @Test fun `search matches mute everything else but the selection`() {
        val e = emphasis(matches = setOf(1), selected = 5)
        assertFalse(e.nodeMuted(1, null))
        assertFalse(e.nodeMuted(5, null))
        assertTrue(e.nodeMuted(2, null))
        assertFalse(e.edgeMuted(CallGraphEdge(5, 2), null))
        assertFalse(e.edgeMuted(CallGraphEdge(2, 5), null))
        assertTrue(e.edgeMuted(CallGraphEdge(1, 2), null))
    }

    @Test fun `a file highlight keeps its nodes, neighbours and the selection with its neighbours`() {
        val edges = listOf(CallGraphEdge(5, 6), CallGraphEdge(7, 5), CallGraphEdge(8, 9), CallGraphEdge(1, 2))
        val e = emphasis(selected = 5, highlight = FileGraphHighlight(setOf(1), setOf(2)))
        val focus = e.focus(edges)!!
        assertEquals(setOf(1, 2, 5, 6, 7), focus)
        assertFalse(e.nodeMuted(6, focus))
        assertTrue(e.nodeMuted(9, focus))
        assertFalse(e.edgeMuted(CallGraphEdge(1, 2), focus))
        assertTrue(e.edgeMuted(CallGraphEdge(8, 9), focus))
        assertEquals(setOf(1, 2, 5), emphasis(selected = 5, highlight = FileGraphHighlight(setOf(1), setOf(2))).focus(null))
    }

    @Test fun `a spotlight mutes nodes outside it unless selected and orders edges`() {
        val spot = CallGraphEdge(1, 2)
        val e = emphasis(selected = 9, decorations = GraphDecorations(spotlight = setOf(1, 2), spotlightEdges = setOf(spot)))
        assertFalse(e.nodeMuted(1, null))
        assertFalse(e.nodeMuted(9, null))
        assertTrue(e.nodeMuted(3, null))
        assertTrue(e.isSpotlit(spot))
        assertFalse(e.isSpotlit(CallGraphEdge(2, 1)))
        assertEquals(2, e.edgeRank(spot, null))
        assertEquals(0, e.edgeRank(CallGraphEdge(3, 4), null))
        // A highlighted edge of the selection stays opaque next to a file highlight.
        val withFile =
            emphasis(
                selected = 3,
                highlight = FileGraphHighlight(setOf(3), emptySet()),
                decorations = GraphDecorations(spotlight = setOf(1)),
            )
        assertFalse(withFile.edgeMuted(CallGraphEdge(3, 4), setOf(3)))
        assertEquals(2, withFile.edgeRank(CallGraphEdge(3, 4), setOf(3)))
    }

    @Test fun `plain edges rank between muted and highlighted ones`() {
        val e = emphasis(highlight = FileGraphHighlight(setOf(1), emptySet()))
        assertEquals(2, e.edgeRank(CallGraphEdge(1, 2), setOf(1)))
        assertEquals(0, e.edgeRank(CallGraphEdge(3, 4), setOf(1)))
        assertEquals(1, emphasis().edgeRank(CallGraphEdge(3, 4), null))
    }

    @Test fun `faint nodes stay faint unless something makes them stand out`() {
        val faint = GraphDecorations(nodes = mapOf(1 to NodeDecoration(emphasis = Emphasis.FAINT), 2 to NodeDecoration()))
        assertTrue(emphasis(decorations = faint).isFaint(1))
        assertFalse(emphasis(decorations = faint).isFaint(2))
        assertFalse(emphasis(decorations = faint).isFaint(3))
        assertFalse(emphasis(selected = 1, decorations = faint).isFaint(1))
        assertFalse(emphasis(matches = setOf(1), decorations = faint).isFaint(1))
        assertFalse(emphasis(highlight = FileGraphHighlight(setOf(1), emptySet()), decorations = faint).isFaint(1))
        assertFalse(emphasis(highlight = FileGraphHighlight(emptySet(), setOf(1)), decorations = faint).isFaint(1))
        assertFalse(emphasis(decorations = faint.copy(spotlight = setOf(1))).isFaint(1))
    }

    @Test fun `edges to the right leave the right side and meet the left side`() {
        val from = Rectangle(0, 0, 100, 20)
        val to = Rectangle(300, 40, 100, 20)
        val curve = edgeCurve(from, to, 40.0)
        assertEquals(100.0, curve.x1, 0.0)
        assertEquals(10.0, curve.y1, 0.0)
        assertEquals(300.0, curve.x2, 0.0)
        assertEquals(50.0, curve.y2, 0.0)
        assertEquals(200.0, curve.ctrlX1, 0.0)
        assertEquals(200.0, curve.ctrlX2, 0.0)
    }

    @Test fun `short edges swing out by the bend`() {
        val curve = edgeCurve(Rectangle(0, 0, 100, 20), Rectangle(110, 0, 100, 20), 40.0)
        assertEquals(140.0, curve.ctrlX1, 0.0)
    }

    @Test fun `self edges and edges back to the left take other shapes`() {
        val box = Rectangle(10, 10, 100, 20)
        val self = edgeCurve(box, box, 40.0)
        assertEquals(box.maxX, self.x1, 0.0)
        assertEquals(box.maxX, self.x2, 0.0)
        assertEquals(box.centerY - 6, self.y1, 0.0)
        val back = edgeCurve(Rectangle(300, 0, 100, 20), Rectangle(0, 100, 100, 20), 40.0)
        assertEquals(350.0, back.x1, 0.0)
        assertEquals(20.0, back.y1, 0.0)
        assertEquals(50.0, back.x2, 0.0)
        assertEquals(120.0, back.y2, 0.0)
        val same = edgeCurve(Rectangle(0, 0, 100, 20), Rectangle(0, 100, 100, 20), 40.0)
        assertEquals(100.0, same.x1, 0.0)
        assertEquals(140.0, same.ctrlX1, 0.0)
    }

    @Test fun `zooming keeps the anchor stationary`() {
        // Anchor at content (200, 100), view at (100, 50): it sits 100 right and 50 below the view origin.
        assertEquals(Point(300, 150), zoomedViewPosition(Point(200, 100), Point(100, 50), 1.0, 2.0))
        assertEquals(Point(0, 0), zoomedViewPosition(Point(200, 100), Point(100, 50), 1.0, 0.5))
    }

    @Test fun `the view position stays within the content`() {
        val size = Dimension(1000, 500)
        val extent = Dimension(300, 200)
        assertEquals(Point(0, 0), clampedViewPosition(Point(-5, -5), size, extent))
        assertEquals(Point(700, 300), clampedViewPosition(Point(900, 400), size, extent))
        assertEquals(Point(0, 0), clampedViewPosition(Point(10, 10), Dimension(100, 100), extent))
    }

    @Test fun `sizes and boxes scale and truncate`() {
        assertEquals(Dimension(0, 0), scaledSize(null, 2.0))
        assertEquals(Dimension(150, 75), scaledSize(Dimension(100, 50), 1.5))
        assertEquals(Rectangle(15, 7, 30, 3), scaledBox(Rectangle(10, 5, 20, 2), 1.5))
    }

    @Test fun `tooltips escape text and drop empty lines`() {
        val node = CallGraphNode(0, "a<b>", "Svc", "", 0, false, SymbolKind.FUNCTION)
        assertEquals("<html><b>a&lt;b&gt;</b><br>Svc<br>function<br>Library code</html>", nodeTooltipHtml(node, null))
        val local = node.copy(name = "f", container = "", location = "F.kt:1", inProject = true)
        assertEquals("<html><b>f</b><br>F.kt:1<br>function<br>one &amp; two<br>three</html>", nodeTooltipHtml(local, "one & two\n \nthree"))
    }
}
