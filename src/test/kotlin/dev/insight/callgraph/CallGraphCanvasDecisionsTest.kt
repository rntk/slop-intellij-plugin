package dev.insight.callgraph

import dev.insight.graph.CallGraph
import dev.insight.graph.CallGraphEdge
import dev.insight.graph.CallGraphNode
import dev.insight.graph.EdgeStyle
import dev.insight.graph.RelationKind
import dev.insight.graph.SymbolKind
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.awt.Rectangle

class CallGraphCanvasDecisionsTest {
    private fun node(
        id: Int,
        kind: SymbolKind = SymbolKind.FUNCTION,
    ) = CallGraphNode(id, "n$id", "", "", 0, true, kind = kind)

    private val graph = CallGraph(listOf(node(0), node(1)), setOf(CallGraphEdge(0, 1)), false)

    @Test fun `the description names the graph and the selection`() {
        assertEquals("No call graph shown", canvasDescription(null, 1))
        assertEquals("2 nodes and 1 calls around n0", canvasDescription(graph, null))
        assertEquals("2 nodes and 1 calls around n0; selected n1", canvasDescription(graph, 1))
        assertEquals("0 nodes and 0 calls", canvasDescription(CallGraph(emptyList(), emptySet(), false), null))
    }

    @Test fun `stepping goes column by column and wraps`() {
        val boxes = mapOf(7 to Rectangle(100, 0, 1, 1), 8 to Rectangle(0, 50, 1, 1), 9 to Rectangle(0, 0, 1, 1))
        assertEquals(9, steppedNode(boxes, null, true))
        assertEquals(7, steppedNode(boxes, null, false))
        assertEquals(8, steppedNode(boxes, 9, true))
        assertEquals(9, steppedNode(boxes, 7, true))
        assertEquals(7, steppedNode(boxes, 9, false))
        assertNull(steppedNode(emptyMap(), 1, true))
    }

    @Test fun `revealing a file prefers its file node over other owned nodes`() {
        val graph = CallGraph(listOf(node(0), node(1, SymbolKind.FILE)), emptySet(), false)
        assertEquals(1, fileRevealTarget(graph, setOf(0, 1), setOf(0, 1)))
        assertEquals(0, fileRevealTarget(graph, setOf(0, 1), setOf(0)))
        assertNull(fileRevealTarget(graph, setOf(1), emptySet()))
        assertNull(fileRevealTarget(null, emptySet(), setOf(0)))
    }

    @Test fun `edges widen with merged relationships, main paths and emphasis`() {
        assertEquals(1, edgeWidthUnits(1, null, false))
        assertEquals(2, edgeWidthUnits(1, null, true))
        assertEquals(2, edgeWidthUnits(2, null, false))
        assertEquals(4, edgeWidthUnits(1000, null, false))
        assertEquals(2, edgeWidthUnits(1, EdgeStyle.MAIN, false))
    }

    @Test fun `failure paths, imports and references are dashed`() {
        assertArrayEquals(floatArrayOf(6f, 4f), edgeDash(EdgeStyle.ERROR, RelationKind.IMPORT), 0f)
        assertArrayEquals(floatArrayOf(8f, 4f), edgeDash(null, RelationKind.IMPORT), 0f)
        assertArrayEquals(floatArrayOf(2f, 4f), edgeDash(EdgeStyle.MAIN, RelationKind.REFERENCE), 0f)
        assertNull(edgeDash(null, RelationKind.CALL))
    }

    @Test fun `long text is cut to the width with an ellipsis`() {
        assertEquals("abc", elide("abc", 3, String::length))
        assertEquals("ab…", elide("abcdef", 3, String::length))
        assertEquals("…", elide("abcdef", 0, String::length))
    }
}
