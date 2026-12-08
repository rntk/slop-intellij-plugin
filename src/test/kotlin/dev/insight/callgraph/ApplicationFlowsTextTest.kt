package dev.insight.callgraph

import dev.insight.enrichment.ApplicationFlow
import dev.insight.enrichment.ApplicationFlowResult
import dev.insight.enrichment.FlowGraph
import dev.insight.entrypoints.EntryPoint
import dev.insight.entrypoints.EntryPointKind
import dev.insight.graph.CallGraph
import dev.insight.graph.CallGraphEdge
import dev.insight.graph.CallGraphNode
import dev.insight.graph.RelationKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ApplicationFlowsTextTest {
    private fun entry(
        title: String = "Main",
        description: String = "",
    ) = EntryPoint("src/Main.kt", 3, "main", EntryPointKind.OTHER, title, description, 1.0)

    private fun flow(
        entry: EntryPoint = entry(),
        root: Int = 1,
        title: String = "Startup",
    ) = ApplicationFlow(title, "", entry, root, setOf(root), false, false)

    @Test fun `flow counts are pluralised`() {
        assertEquals("1 flow", flowCountLabel(1))
        assertEquals("0 flows", flowCountLabel(0))
        assertEquals("2 flows", flowCountLabel(2))
    }

    @Test fun `source texts name the manual entry or the discovered ones`() {
        assertEquals("Source: discovered entrypoints", sourceLabelText(null))
        assertEquals("Source: Main · src/Main.kt:3", sourceLabelText(entry()))
        assertEquals("", sourceHintText(null))
        assertEquals("Source: Main", sourceHintText(entry()))
    }

    @Test fun `entry choices show the flow count`() {
        assertEquals("All entrypoints (3 flows)", entryChoiceLabel(null, 3))
        assertEquals("Main (1 flow)", entryChoiceLabel(entry(), 1))
    }

    @Test fun `entry details append a non blank description`() {
        assertEquals("Other · src/Main.kt:3 · 2 flows", entryDetails(entry(), 2))
        assertTrue(entryDetails(entry(description = "  "), 1).endsWith("1 flow"))
        assertTrue(entryDetails(entry(description = "Runs it"), 1).endsWith("1 flow · Runs it"))
    }

    @Test fun `notes depend on whether a split exists`() {
        assertTrue(emptyFlowsNote(hasSplit = false).startsWith("Choose an entrypoint"))
        assertEquals("No flows were found for the current entrypoints.", emptyFlowsNote(hasSplit = true))
        assertEquals(
            "Not found in the graph, so not split: Main (src/Main.kt:3); B (src/Main.kt:3)",
            unmatchedNote(listOf(entry(), entry("B"))),
        )
    }

    @Test fun `unsplit status counts the selected entrypoints`() {
        assertTrue(unsplitStatus(0).startsWith("Choose an entrypoint"))
        assertEquals("2 entrypoints selected · click Split flows.", unsplitStatus(2))
    }

    @Test fun `split status lists problems and staleness`() {
        val a = entry("A")
        val b = entry("B")
        val clean = ApplicationFlowResult(listOf(flow(a), flow(a), flow(b)), emptyList(), 0)
        assertEquals("3 flows from 2 entrypoints", splitStatus(clean, codeChanged = false, entriesChanged = false))
        val messy = ApplicationFlowResult(listOf(flow(a)), listOf(b), 2)
        assertEquals(
            "1 flows from 1 entrypoints · 1 entrypoints not in the graph · 2 incomplete or unavailable model batches" +
                " · out of date: the code changed and the entrypoints changed; click Split flows to update",
            splitStatus(messy, codeChanged = true, entriesChanged = true),
        )
        assertTrue(
            splitStatus(
                clean,
                codeChanged = false,
                entriesChanged = true,
            ).endsWith("out of date: the entrypoints changed; click Split flows to update"),
        )
    }

    @Test fun `selection text counts calls and marks a separate entrypoint`() {
        val nodes =
            listOf(
                CallGraphNode(0, "a", "Svc", "", 0, true),
                CallGraphNode(1, "b", "", "Svc.kt:9", 0, true),
                CallGraphNode(2, "c", "", "", 0, true),
            )
        val edges = setOf(CallGraphEdge(0, 1), CallGraphEdge(1, 2), CallGraphEdge(2, 1, RelationKind.REFERENCE))
        val drawn = FlowGraph(CallGraph(nodes, edges, false), listOf(10, 11, 12))
        val flow = flow(root = 10)
        val other = flow(root = 11)
        assertEquals(
            "b · Svc.kt:9 · in Startup · 1 callers and 1 calls in this flow · separate entrypoint",
            flowSelectionText(drawn, 1, flow, listOf(flow, other)),
        )
        assertEquals("a · Svc · in Startup · 0 callers and 1 calls in this flow", flowSelectionText(drawn, 0, flow, listOf(flow, other)))
        assertEquals(
            "c ·  · in Startup · 1 callers and 0 calls in this flow",
            flowSelectionText(drawn, 2, flow, listOf(flow)),
        )
    }
}
