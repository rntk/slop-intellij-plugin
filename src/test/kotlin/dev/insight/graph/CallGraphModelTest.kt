package dev.insight.graph

import dev.insight.testing.runBlockingWithTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class CallGraphModelTest {
    private fun node(
        id: Int,
        path: String?,
    ) = CallGraphNode(id, "n$id", "", "", 0, true, filePath = path)

    // Call tree: a -> b, a -> c, b -> d, d -> a (cycle).
    private val callees = mapOf("a" to listOf("b", "c"), "b" to listOf("d"), "d" to listOf("a"))
    private val callers = mapOf("b" to listOf("a"), "c" to listOf("a"), "d" to listOf("b"), "a" to listOf("d"))

    private suspend fun explore(
        direction: CallDirection,
        maxDepth: Int = 5,
        maxNodes: Int = 100,
        expandable: suspend (String) -> Boolean = { true },
    ) = exploreCalls("a", direction, maxDepth, maxNodes, { callers[it].orEmpty() }, { callees[it].orEmpty() }, expandable)

    @Test fun `direction labels are the display text`() {
        assertEquals("Callers", CallDirection.CALLERS.toString())
        assertEquals("Callers and callees", CallDirection.BOTH.label)
    }

    @Test fun `highlight marks owned nodes and their neighbours across the file boundary`() {
        val graph =
            CallGraph(
                listOf(node(0, "a.kt"), node(1, "a.kt"), node(2, "b.kt"), node(3, "c.kt"), node(4, null)),
                setOf(CallGraphEdge(0, 1), CallGraphEdge(0, 2), CallGraphEdge(3, 1), CallGraphEdge(3, 4)),
                false,
            )
        val highlight = graph.highlightFile("a.kt")
        assertEquals(setOf(0, 1), highlight.owned)
        assertEquals(setOf(2, 3), highlight.related)
    }

    @Test fun `highlight of a null or unknown path is empty`() {
        val graph = CallGraph(listOf(node(0, null), node(1, "a.kt")), setOf(CallGraphEdge(0, 1)), false)
        assertEquals(FileGraphHighlight(emptySet(), emptySet()), graph.highlightFile(null))
        assertEquals(FileGraphHighlight(emptySet(), emptySet()), graph.highlightFile("zzz"))
        assertEquals(graph.nodes.first(), graph.root)
    }

    @Test fun `callees direction follows calls with positive levels`() =
        runBlockingWithTimeout {
            val result = explore(CallDirection.CALLEES, maxDepth = 2)
            assertEquals(listOf("a", "b", "c", "d"), result.items)
            assertEquals(listOf(0, 1, 1, 2), result.levels)
            assertEquals(setOf(CallGraphEdge(0, 1), CallGraphEdge(0, 2), CallGraphEdge(1, 3)), result.edges)
            assertFalse(result.truncated)
        }

    @Test fun `callers direction follows callers with negative levels and orients edges toward the root`() =
        runBlockingWithTimeout {
            val result = explore(CallDirection.CALLERS, maxDepth = 2)
            assertEquals(listOf("a", "d", "b"), result.items)
            assertEquals(listOf(0, -1, -2), result.levels)
            assertEquals(setOf(CallGraphEdge(1, 0), CallGraphEdge(2, 1)), result.edges)
        }

    @Test fun `both directions share nodes and keep the level of the first side`() =
        runBlockingWithTimeout {
            val result = explore(CallDirection.BOTH, maxDepth = 3)
            assertEquals(listOf("a", "d", "b", "c"), result.items)
            assertEquals(listOf(0, -1, -2, 1), result.levels)
            assertTrue(CallGraphEdge(0, 3) in result.edges)
            assertTrue(CallGraphEdge(2, 1) in result.edges)
        }

    @Test fun `node limit truncates exploration`() =
        runBlockingWithTimeout {
            val result = explore(CallDirection.CALLEES, maxNodes = 2)
            assertEquals(listOf("a", "b"), result.items)
            assertTrue(result.truncated)
        }

    @Test fun `non expandable items are reached but not expanded`() =
        runBlockingWithTimeout {
            val result = explore(CallDirection.CALLEES, expandable = { it != "b" })
            assertEquals(listOf("a", "b", "c"), result.items)
        }

    @Test fun `limits must be positive`() {
        assertThrows(IllegalArgumentException::class.java) { runBlockingWithTimeout { explore(CallDirection.BOTH, maxDepth = 0) } }
        assertThrows(IllegalArgumentException::class.java) { runBlockingWithTimeout { explore(CallDirection.BOTH, maxNodes = 0) } }
    }
}
