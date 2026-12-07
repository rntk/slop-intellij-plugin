package dev.insight.enrichment

import dev.insight.decisions.DecisionRequest
import dev.insight.graph.CallGraph
import dev.insight.graph.CallGraphEdge
import dev.insight.graph.CallGraphNode
import dev.insight.graph.RelationKind
import dev.insight.graph.SymbolKind
import dev.insight.testing.runBlockingWithTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.http.HttpTimeoutException
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger

class EnrichmentPipelineTest {
    private fun node(
        id: Int,
        kind: SymbolKind = SymbolKind.FUNCTION,
    ) = CallGraphNode(id, "f$id", "Foo", "src/Foo.kt", 0, true, kind, filePath = "src/Foo.kt")

    private fun facts(
        id: Int,
        kind: SymbolKind = SymbolKind.FUNCTION,
        code: String = "fun f$id() {}",
    ) = EnricherFakes.facts(id, "f$id", code = code).copy(kind = kind)

    private val none = EnrichmentOptions(labels = false, taxonomy = false, nodes = false, edges = false, flows = false, summaries = false)

    private fun input(
        edges: Set<CallGraphEdge>,
        kinds: List<SymbolKind> = List(3) { SymbolKind.FUNCTION },
    ) = EnrichmentInput(
        "demo",
        CallGraph(kinds.mapIndexed { i, k -> node(i, k) }, edges, false),
        kinds.indices.associateWith { facts(it, kinds[it]) },
    )

    private fun pipeline(
        options: EnrichmentOptions,
        evaluate: suspend (DecisionRequest) -> dev.insight.decisions.DecisionResponse = { EnricherFakes.answer(it) },
        pause: suspend (Long) -> Unit = {},
    ) = EnrichmentPipeline(evaluate, null, InMemoryEnrichmentCache(), options, pause)

    @Test fun `with every phase disabled only free rules and structure run`() =
        runBlockingWithTimeout {
            val requests = AtomicInteger()
            val enrichment =
                pipeline(none, { EnricherFakes.answer(it).also { requests.incrementAndGet() } })
                    .run(input(setOf(CallGraphEdge(0, 1), CallGraphEdge(1, 2))))
            assertEquals(0, requests.get())
            assertTrue(enrichment.nodes.isEmpty())
            assertTrue(enrichment.edges.isEmpty())
            assertTrue(enrichment.flows.isEmpty())
            assertTrue(enrichment.domains.isEmpty())
            assertTrue(enrichment.groupLabels.isEmpty())
            assertTrue(enrichment.summaries.isEmpty())
            assertEquals(setOf(0, 1, 2), enrichment.metrics.keys)
            assertEquals(setOf(0, 1, 2), enrichment.visibility.keys)
            assertEquals(0, enrichment.stats.nodeRequests)
            assertEquals(0, enrichment.stats.llmRequests)
            assertEquals(0, enrichment.stats.failures)
        }

    @Test fun `heuristic tags are kept only for symbols that have some`() =
        runBlockingWithTimeout {
            val base = input(emptySet(), listOf(SymbolKind.FUNCTION, SymbolKind.FUNCTION))
            val tagged = base.facts.getValue(1).copy(annotations = listOf("Test"))
            val enrichment = pipeline(none).run(base.copy(facts = base.facts + (1 to tagged)))
            assertEquals(setOf(1), enrichment.heuristics.keys)
            assertTrue("test" in enrichment.heuristics.getValue(1).tags)
        }

    @Test fun `nodes and edges are judged and counted, with edge keys lifted off locals`() =
        runBlockingWithTimeout {
            // Node 1 is a local variable inside function 0; its call to 2 is attributed to 0.
            val kinds = listOf(SymbolKind.FUNCTION, SymbolKind.VARIABLE, SymbolKind.FUNCTION)
            val source =
                EnrichmentInput(
                    "demo",
                    CallGraph(
                        kinds.mapIndexed { i, k -> node(i, k) },
                        setOf(CallGraphEdge(0, 1, RelationKind.CONTAINS), CallGraphEdge(1, 2)),
                        false,
                    ),
                    mapOf(0 to facts(0), 2 to facts(2)),
                )
            val progress = Collections.synchronizedList(mutableListOf<String>())
            val enrichment =
                pipeline(none.copy(nodes = true, edges = true)).run(source) { phase, _, _ -> if (phase !in progress) progress += phase }
            assertEquals(setOf(0, 2), enrichment.nodes.keys)
            assertEquals(setOf(CallGraphEdge(0, 2)), enrichment.edges.keys)
            assertEquals(2, enrichment.stats.nodeRequests)
            assertEquals(1, enrichment.stats.edgeRequests)
            assertEquals(300, enrichment.stats.inputTokens)
            assertEquals(0, enrichment.stats.failures)
            assertEquals(2, progress.size)
        }

    @Test fun `timed out decisions are retried with doubling pauses then succeed`() =
        runBlockingWithTimeout {
            val calls = AtomicInteger()
            val pauses = Collections.synchronizedList(mutableListOf<Long>())
            val enrichment =
                pipeline(
                    none.copy(nodes = true, timeoutRetries = 2, decisionConcurrency = 1),
                    { if (calls.incrementAndGet() <= 2) throw HttpTimeoutException("slow") else EnricherFakes.answer(it) },
                    { pauses += it },
                ).run(input(emptySet(), listOf(SymbolKind.FUNCTION)))
            assertEquals(3, calls.get())
            assertEquals(listOf(2_000L, 4_000L), pauses.toList())
            assertEquals(setOf(0), enrichment.nodes.keys)
            assertEquals(0, enrichment.stats.failures)
        }

    @Test fun `a request that keeps timing out is counted as a failure`() =
        runBlockingWithTimeout {
            val calls = AtomicInteger()
            val enrichment =
                pipeline(none.copy(nodes = true, timeoutRetries = 1, decisionConcurrency = 1), {
                    calls.incrementAndGet()
                    throw HttpTimeoutException("slow")
                }).run(input(emptySet(), listOf(SymbolKind.FUNCTION)))
            assertEquals(2, calls.get())
            assertTrue(enrichment.nodes.isEmpty())
            assertEquals(1, enrichment.stats.failures)
        }

    @Test fun `flows phase runs without a model`() =
        runBlockingWithTimeout {
            val enrichment = pipeline(none.copy(nodes = true, edges = true, flows = true)).run(input(setOf(CallGraphEdge(0, 1))))
            assertEquals(0, enrichment.stats.failures)
            assertEquals(0, enrichment.stats.llmRequests)
        }

    @Test fun `judged edges keep classified in-project calls ordered by caller visibility and capped`() {
        val kinds = listOf(SymbolKind.FUNCTION, SymbolKind.PROPERTY, SymbolKind.CLASS, SymbolKind.VARIABLE, SymbolKind.FUNCTION)
        val edges =
            linkedSetOf(
                CallGraphEdge(0, 4),
                CallGraphEdge(1, 4),
                CallGraphEdge(4, 2),
                CallGraphEdge(4, 4), // recursion
                CallGraphEdge(0, 3), // callee is a variable
                CallGraphEdge(3, 4), // caller is a variable
                CallGraphEdge(0, 2, RelationKind.REFERENCE),
                CallGraphEdge(2, 4), // caller is a class
            )
        val source = input(edges, kinds)
        val visibility = mapOf(0 to 0.2, 1 to 0.9, 4 to 0.5)
        assertEquals(
            listOf(CallGraphEdge(1, 4), CallGraphEdge(4, 2), CallGraphEdge(0, 4)),
            judgedEdges(source, visibility, 10),
        )
        assertEquals(listOf(CallGraphEdge(1, 4)), judgedEdges(source, visibility, 1))
        assertTrue(judgedEdges(source, visibility, 0).isEmpty())
        // Callers without visibility sort last; ties break by caller then callee.
        assertEquals(listOf(CallGraphEdge(0, 4), CallGraphEdge(1, 4)), judgedEdges(source, emptyMap(), 2))
    }

    @Test fun `stats add up the phases that ran and treat skipped phases as zero`() {
        assertEquals(EnrichmentStats(durationMillis = 7), enrichmentStats(null, null, null, emptyList(), null, null, 7))
        val stats =
            enrichmentStats(
                NodeEnrichmentResult(emptyMap(), 3, 1, 1, 100),
                EdgeEnrichmentResult(emptyMap(), 4, 2, 2, 50),
                GroupLabelResult(emptyMap(), 5, 4),
                listOf(Domain("d", "D", "desc")),
                FlowResult(emptyList(), 6, 8),
                SummaryResult(emptyMap(), 7, 16, 32, 0),
                9,
            )
        assertEquals(EnrichmentStats(3, 4, 5 + 1 + 6 + 7, 1 + 2 + 16, 1 + 2 + 4 + 8 + 32, 150, 9), stats)
    }
}
