package dev.insight.enrichment

import dev.insight.graph.CallGraph
import dev.insight.graph.CallGraphEdge
import dev.insight.graph.CallGraphNode
import dev.insight.graph.CallSite
import dev.insight.graph.FlowBoard
import dev.insight.graph.FlowStart
import dev.insight.graph.RelationKind
import dev.insight.graph.SymbolKind
import dev.insight.graph.buildFlowChart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class FlowChartLensTest {
    /** 0 handle → 1 load → 2 parse; 0 → 3 format; 0 → 4 report; 1 → 5 panel (local) → 6 render. */
    private val names = listOf("handle", "load", "parse", "format", "report", "panel", "render")
    private val graph =
        CallGraph(
            names.mapIndexed { id, name ->
                CallGraphNode(
                    id,
                    if (id == 5) name else "$name()",
                    "Service in demo.service",
                    "service.py:${id + 1}",
                    0,
                    true,
                    if (id == 5) SymbolKind.VARIABLE else SymbolKind.FUNCTION,
                    "/p/service.py",
                )
            },
            linkedSetOf(
                CallGraphEdge(0, 1),
                CallGraphEdge(1, 2),
                CallGraphEdge(0, 3),
                CallGraphEdge(0, 4),
                CallGraphEdge(5, 6),
                CallGraphEdge(1, 5, RelationKind.CONTAINS),
            ),
            false,
            projectGraph = true,
        )

    private fun facts(): Map<Int, SymbolFacts> =
        mapOf(
            0 to
                SymbolFacts(
                    0,
                    "k0",
                    SymbolKind.FUNCTION,
                    "handle",
                    "Service in demo.service",
                    "service.py",
                    "python",
                    "def handle(self)",
                    "",
                    doc = "Handles a request.\n\nLonger details.",
                    contentHash = "0",
                ),
        )

    private fun callees(
        lens: FlowChartLens,
        id: Int,
    ) = lens.calls[id]
        .orEmpty()
        .map { it.callee }
        .toSet()

    @Test fun `every in-project call is followed, including calls from locals`() {
        val lens = FlowChartLens(graph)
        assertEquals(setOf(1, 3, 4), callees(lens, 0))
        assertEquals(setOf(2, 6), callees(lens, 1))
        assertEquals(listOf(0), lens.callers[3])
        assertEquals(listOf(0), lens.callers[4])
        assertEquals(listOf(1), lens.callers[6])
        assertNull(lens.callers[0])
    }

    @Test fun `cards carry titles, locations and doc summaries from source facts`() {
        val lens = FlowChartLens(graph)
        val sourceFacts = facts()
        val chart =
            buildFlowChart(
                FlowBoard(listOf(FlowStart(0)), openCalls = setOf(0, 1)),
                lens.source(mapOf(0 to listOf(CallSite(1, 10))), sourceFacts),
            )
        val entry =
            chart.lanes
                .single()
                .root.card
        assertEquals("Service.handle", entry.title)
        assertEquals("service.py:1", entry.meta)
        assertEquals("Handles a request.", entry.description)
        assertFalse(entry.entryPoint)
        assertEquals(
            listOf(
                "Service.handle",
                "Service.load",
                "Service.parse",
                "Service.render",
                "Service.format",
                "Service.report",
            ),
            chart.steps.map {
                it.card.title
            },
        )
        assertEquals("service.py:2", lens.card(1).meta)
    }
}
