package dev.insight.callgraph

import dev.insight.graph.CallGraph
import dev.insight.graph.CallGraphEdge
import dev.insight.graph.CallGraphNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.awt.Dimension

class CallGraphLayoutTest {
    private val metrics = LayoutMetrics(nodeWidth = 100, nodeHeight = 20, columnGap = 40, rowGap = 10, margin = 5)

    private fun node(
        id: Int,
        level: Int,
    ) = CallGraphNode(id, "n$id", "", "", level, true)

    private fun graph(
        nodes: List<CallGraphNode>,
        vararg edges: Pair<Int, Int>,
    ) = CallGraph(nodes, edges.mapTo(linkedSetOf()) { CallGraphEdge(it.first, it.second) }, false)

    @Test fun `an empty graph has an empty layout`() {
        val layout = layoutCallGraph(graph(emptyList()), metrics)
        assertTrue(layout.boxes.isEmpty())
        assertEquals(Dimension(0, 0), layout.size)
        assertNull(layout.sections)
    }

    @Test fun `a single root sits in the margin`() {
        val layout = layoutCallGraph(graph(listOf(node(0, 0))), metrics)
        assertEquals(java.awt.Rectangle(5, 5, 100, 20), layout.boxes.getValue(0))
        assertEquals(Dimension(110, 30), layout.size)
    }

    @Test fun `callers go left and callees right, shorter columns are centred`() {
        // Column heights: callers 1, root 1, callees 2.
        val layout = layoutCallGraph(graph(listOf(node(0, 0), node(1, -1), node(2, 1), node(3, 1)), 1 to 0, 0 to 2, 0 to 3), metrics)
        val caller = layout.boxes.getValue(1)
        val root = layout.boxes.getValue(0)
        assertEquals(5, caller.x)
        assertEquals(5 + 140, root.x)
        assertEquals(5 + 280, layout.boxes.getValue(2).x)
        // rowHeight = 30, tallest = 2: single-node columns are offset by half a row.
        assertEquals(5 + 15, root.y)
        assertEquals(5, layout.boxes.getValue(2).y)
        assertEquals(5 + 30, layout.boxes.getValue(3).y)
        assertEquals(Dimension(2 * 5 + 3 * 100 + 2 * 40, 2 * 5 + 2 * 30 - 10), layout.size)
    }

    @Test fun `a column is ordered by the rows of its neighbours nearer the root`() {
        // Root column holds 0 (row 0) and 1 (row 1); callee 2 is called by 1 only, callee 3 by 0 only.
        val layout =
            layoutCallGraph(
                graph(listOf(node(0, 0), node(1, 0), node(2, 1), node(3, 1)), 1 to 2, 0 to 3),
                metrics,
            )
        assertTrue(layout.boxes.getValue(3).y < layout.boxes.getValue(2).y)
    }

    @Test fun `a node without neighbours in range goes to the end of its column`() {
        val layout = layoutCallGraph(graph(listOf(node(0, 0), node(1, 1), node(2, 1)), 0 to 2), metrics)
        assertTrue(layout.boxes.getValue(2).y < layout.boxes.getValue(1).y)
    }
}
