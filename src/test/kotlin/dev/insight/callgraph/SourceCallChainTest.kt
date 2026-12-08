package dev.insight.callgraph

import dev.insight.graph.CallDirection
import dev.insight.graph.CallGraph
import dev.insight.graph.CallGraphEdge
import dev.insight.graph.CallGraphNode
import dev.insight.graph.RelationKind
import dev.insight.graph.SymbolKind
import dev.insight.graph.hierarchy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class SourceCallChainTest {
    private fun node(
        id: Int,
        kind: SymbolKind = SymbolKind.FUNCTION,
        path: String = "/p/a.kt",
    ) = CallGraphNode(id, "n$id", "", "", 0, true, kind, path)

    private fun graph(
        size: Int,
        vararg calls: Pair<Int, Int>,
        kinds: Map<Int, SymbolKind> = emptyMap(),
        contains: List<Pair<Int, Int>> = emptyList(),
    ) = CallGraph(
        List(size) { node(it, kinds[it] ?: SymbolKind.FUNCTION) },
        calls.mapTo(linkedSetOf()) { CallGraphEdge(it.first, it.second) } +
            contains.map { CallGraphEdge(it.first, it.second, RelationKind.CONTAINS) },
        false,
    )

    // 0 -> 1 -> 2 -> 3, 4 -> 1 (4 and 0 call 1), 5 -> 0
    private val chain = graph(6, 0 to 1, 1 to 2, 2 to 3, 4 to 1, 5 to 0)

    @Test fun `index lists direct callers and callees and ignores other relations`() {
        val index = CallIndex(graph(3, 0 to 1, contains = listOf(0 to 2)))
        assertEquals(listOf(1), index.callees(0))
        assertEquals(listOf(0), index.callers(1))
        assertTrue(index.callees(2).isEmpty())
        assertTrue(index.callers(0).isEmpty())
    }

    @Test fun `edgesAmong keeps only calls between the given nodes`() {
        val index = CallIndex(chain)
        assertEquals(setOf(CallGraphEdge(0, 1), CallGraphEdge(1, 2)), index.edgesAmong(listOf(0, 1, 2)))
        assertTrue(index.edgesAmong(emptyList()).isEmpty())
    }

    @Test fun `unknown source gives an empty chain`() {
        val result = chain.hierarchy().sourceCallChain(99)
        assertTrue(result.nodes.isEmpty() && result.depths.isEmpty() && result.edges.isEmpty())
    }

    @Test fun `chain lists callers first then the source then callees`() {
        val result = chain.hierarchy().sourceCallChain(1)
        assertEquals(listOf(0, 1, 2, 3, 4, 5), result.nodes.sorted())
        // Limit 3 callers: 0, 4 (direct) and 5 (via 0); callees 2, 3.
        assertEquals(0, result.depths[1])
        assertEquals(-1, result.depths[0])
        assertEquals(-1, result.depths[4])
        assertEquals(-2, result.depths[5])
        assertEquals(1, result.depths[2])
        assertEquals(2, result.depths[3])
        assertEquals(5, result.nodes.first())
        assertEquals(3, result.nodes.indexOf(1))
        assertEquals(3, result.nodes.last())
        assertEquals(1, result.nodes.filter { it == 1 }.size)
        assertEquals(
            setOf(CallGraphEdge(0, 1), CallGraphEdge(4, 1), CallGraphEdge(5, 0), CallGraphEdge(1, 2), CallGraphEdge(2, 3)),
            result.edges,
        )
    }

    @Test fun `limit caps callers and callees separately`() {
        val result = chain.hierarchy().sourceCallChain(1, limit = 1)
        assertEquals(setOf(1, 2) + result.nodes.filter { (result.depths[it] ?: 0) < 0 }, result.nodes.toSet())
        assertEquals(1, result.nodes.count { (result.depths[it] ?: 0) < 0 })
        assertEquals(1, result.nodes.count { (result.depths[it] ?: 0) > 0 })
    }

    @Test fun `direction leaves out one side`() {
        val callees = chain.hierarchy().sourceCallChain(1, direction = CallDirection.CALLEES)
        assertEquals(listOf(1, 2, 3), callees.nodes)
        val callers = chain.hierarchy().sourceCallChain(1, direction = CallDirection.CALLERS)
        assertTrue(callers.depths.values.all { it <= 0 })
        assertEquals(1, callers.nodes.last())
    }

    @Test fun `a function that is both caller and callee is placed with the callees`() {
        val cyclic = graph(3, 0 to 1, 1 to 2, 2 to 1)
        val result = cyclic.hierarchy().sourceCallChain(1)
        assertEquals(1, result.nodes.count { it == 2 })
        assertEquals(1, result.depths[2])
        assertEquals(-1, result.depths[0])
    }

    @Test fun `a container source seeds its calling descendants`() {
        val base =
            graph(
                4,
                2 to 3,
                kinds = mapOf(0 to SymbolKind.FILE, 1 to SymbolKind.CLASS),
                contains = listOf(0 to 1, 1 to 2),
            )
        // The callee lives in another file, so it is not a descendant of the source.
        val g = base.copy(nodes = base.nodes.map { if (it.id == 3) it.copy(filePath = "/p/other.kt") else it })
        val result = g.hierarchy().sourceCallChain(0)
        assertEquals(0, result.depths[2])
        assertEquals(1, result.depths[3])
        assertTrue(0 !in result.depths)
    }

    @Test fun `expand adds hidden neighbours beside the anchor`() {
        val index = CallIndex(chain)
        val start = chain.hierarchy().sourceCallChain(1, limit = 1, direction = CallDirection.CALLEES)
        assertEquals(listOf(1, 2), start.nodes)
        val grown = start.expand(index, 2, CallDirection.BOTH, limit = 5)
        assertEquals(listOf(1, 2, 3), grown.nodes)
        assertEquals(2, grown.depths[3])
        val callers = start.expand(index, 1, CallDirection.CALLERS, limit = 1)
        assertEquals(1, callers.nodes.size - start.nodes.size)
        assertEquals(1, callers.nodes.indexOf(1))
        assertEquals(-1, callers.depths[callers.nodes[0]])
        assertSame(start, start.expand(index, 42, CallDirection.BOTH))
        assertSame(start, start.expand(index, 2, CallDirection.CALLERS, limit = 0))
    }

    @Test fun `add places a function left of a callee it calls and right otherwise`() {
        val index = CallIndex(chain)
        val base = chain.hierarchy().sourceCallChain(1, limit = 1, direction = CallDirection.CALLEES)
        val withCaller = base.add(index, 0, 1)
        assertEquals(listOf(0, 1, 2), withCaller.nodes)
        assertEquals(-1, withCaller.depths[0])
        val withOther = base.add(index, 3, 1)
        assertEquals(listOf(1, 3, 2), withOther.nodes)
        assertSame(base, base.add(index, 1, 2))
        assertSame(base, base.add(index, 3, 42))
    }

    @Test fun `remove drops a function but never the last one`() {
        val index = CallIndex(chain)
        val full = chain.hierarchy().sourceCallChain(1, direction = CallDirection.CALLEES)
        val smaller = full.remove(index, 3)
        assertEquals(listOf(1, 2), smaller.nodes)
        assertEquals(setOf(CallGraphEdge(1, 2)), smaller.edges)
        assertSame(full, full.remove(index, 77))
        val single = SourceCallChain(listOf(1), mapOf(1 to 0), emptySet())
        assertSame(single, single.remove(index, 1))
    }

    @Test fun `hidden lists unseen neighbours without duplicates`() {
        val index = CallIndex(chain)
        val shown = SourceCallChain(listOf(1), mapOf(1 to 0), emptySet())
        assertEquals(listOf(0, 4), shown.hidden(index, 1, CallDirection.CALLERS))
        assertEquals(listOf(2), shown.hidden(index, 1, CallDirection.CALLEES))
        assertEquals(listOf(0, 4, 2), shown.hidden(index, 1, CallDirection.BOTH))
    }
}
