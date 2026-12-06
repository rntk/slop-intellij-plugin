package dev.insight.enrichment

import dev.insight.entrypoints.EntryPoint
import dev.insight.entrypoints.EntryPointKind
import dev.insight.graph.CallGraph
import dev.insight.graph.CallGraphEdge
import dev.insight.graph.CallGraphNode
import dev.insight.graph.SymbolKind
import dev.insight.llm.Completion
import dev.insight.testing.runBlockingWithTimeout
import org.junit.Assert.assertEquals
import org.junit.Test

class ApplicationFlowSplitterTest {
    @Test fun `malformed batches keep valid groups, cover omitted branches and retry on the next split`() =
        runBlockingWithTimeout {
            val nodes =
                listOf("start", "read", "write").mapIndexed { id, name ->
                    CallGraphNode(id, "$name()", "Example", "Main.kt:${id + 1}", 0, true, SymbolKind.FUNCTION, "/project/Main.kt")
                }
            val graph = CallGraph(nodes, setOf(CallGraphEdge(0, 1), CallGraphEdge(0, 2)), false)
            val entries = listOf(EntryPoint("Main.kt", 1, "start", EntryPointKind.APPLICATION, "Start", "", 1.0))
            var calls = 0
            val splitter =
                ApplicationFlowSplitter({
                    Completion(
                        if (++calls == 1) {
                            """{"flows":[{"title":"Read input","branches":[1]},{"title":"Bad group","branches":["2"]}]}"""
                        } else {
                            """{"flows":[{"title":"Copy input","description":"Reads and writes.","branches":[1,2]}]}"""
                        },
                    )
                }, InMemoryEnrichmentCache())

            val first = splitter.split(graph, entries, "/project")
            assertEquals(1, first.failures)
            assertEquals(listOf(true, false), first.flows.map { it.inferred })
            assertEquals(graph.edges, first.flows.flatMap { it.edges }.toSet())

            val second = splitter.split(graph, entries, "/project")
            assertEquals(0, second.failures)
            assertEquals("Copy input", second.flows.single().title)
            assertEquals(second, splitter.split(graph, entries, "/project"))
            assertEquals(2, calls)
        }
}
