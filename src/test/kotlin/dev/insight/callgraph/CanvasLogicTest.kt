package dev.insight.callgraph

import dev.insight.enrichment.CanvasData
import dev.insight.enrichment.CanvasDocument
import dev.insight.enrichment.CanvasLine
import dev.insight.enrichment.CanvasRange
import dev.insight.enrichment.CanvasTopic
import dev.insight.graph.CallGraph
import dev.insight.graph.CallGraphEdge
import dev.insight.graph.CallGraphNode
import dev.insight.graph.RelationKind
import dev.insight.graph.SymbolKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CanvasLogicTest {
    private fun node(
        id: Int,
        name: String = "f$id",
        container: String = "C",
        path: String? = "/p/a.kt",
        kind: SymbolKind = SymbolKind.FUNCTION,
    ) = CallGraphNode(id, name, container, "", 0, true, kind, path)

    private fun graph(
        nodes: List<CallGraphNode>,
        vararg edges: CallGraphEdge,
    ) = CallGraph(nodes, edges.toSet(), false)

    private fun line(text: String) = CanvasLine(text, 0, "/p/a.kt", 1)

    private fun data(
        lines: Int,
        topics: List<CanvasTopic> = emptyList(),
        failures: Int = 0,
    ) = CanvasData(CanvasDocument(List(lines) { line("l$it") }), topics, failures)

    @Test fun `reachable functions follow calls breadth first and tolerate cycles`() {
        val g =
            graph(
                List(5) { node(it) },
                CallGraphEdge(0, 1),
                CallGraphEdge(0, 2),
                CallGraphEdge(1, 3),
                CallGraphEdge(3, 0),
                CallGraphEdge(4, 0),
                CallGraphEdge(2, 4, RelationKind.REFERENCE),
            )
        assertEquals(listOf(0, 1, 2, 3), reachableThroughCalls(g, 0))
        assertEquals(listOf(4, 0, 1, 2, 3), reachableThroughCalls(g, 4))
        assertEquals(listOf(2), reachableThroughCalls(g, 2))
    }

    @Test fun `cancellation is checked while walking`() {
        val g = graph(List(2) { node(it) }, CallGraphEdge(0, 1))
        var checks = 0
        reachableThroughCalls(g, 0) { checks++ }
        assertEquals(2, checks)
    }

    @Test fun `a root is found again by file, name, container and kind`() {
        val rebuilt =
            graph(
                listOf(
                    node(7, "go"),
                    node(8, "go", container = "D"),
                    node(9, "go", kind = SymbolKind.CLASS),
                    node(10, "go", path = "/p/b.kt"),
                ),
            )
        assertEquals(7, matchingNodeId(rebuilt, node(1, "go")))
        assertNull(matchingNodeId(rebuilt, node(1, "other")))
        assertNull(matchingNodeId(graph(emptyList()), node(1)))
    }

    @Test fun `summary reports topics, lines and failures`() {
        val topics = listOf(CanvasTopic("A", listOf(CanvasRange(0, 1))))
        assertEquals("No function source is available in this scope.", canvasSummary(data(0)))
        assertEquals("1 topics · 3 source lines", canvasSummary(data(3, topics)))
        assertEquals(
            "1 topics · 3 source lines · 2 model requests failed; source remains available. Generate again to retry.",
            canvasSummary(data(3, topics, failures = 2)),
        )
    }

    @Test fun `selected topic lines follow its ranges and skip missing lines`() {
        val topics =
            listOf(CanvasTopic("A", listOf(CanvasRange(2, 3), CanvasRange(0, 0), CanvasRange(5, 6))), CanvasTopic("B", emptyList()))
        val d = data(4, topics)
        assertEquals(listOf("l2", "l3", "l0"), selectedTopicLines(d, 0).map { it.text })
        assertTrue(selectedTopicLines(d, 1).isEmpty())
        assertTrue(selectedTopicLines(d, 9).isEmpty())
        assertTrue(selectedTopicLines(null, 0).isEmpty())
    }

    @Test fun `levels are capped by depth and default to one`() {
        assertEquals(1, shownLevels(emptyList(), 3))
        assertEquals(2, shownLevels(listOf("A", "A>B"), 3))
        assertEquals(3, shownLevels(listOf("A>B>C>D"), 3))
    }

    @Test fun `topics are grouped by path prefix up to the shown levels`() {
        val groups = topicGroups(listOf("A>B", "A>C", "D", "A"), 2)
        assertEquals(listOf("A", "A>B", "A>C", "D"), groups.keys.toList())
        assertEquals(listOf(0, 1, 3), groups.getValue("A"))
        assertEquals(listOf(2), groups.getValue("D"))
        assertEquals(listOf("A", "D"), topicGroups(listOf("A>B", "D"), 1).keys.toList())
    }

    @Test fun `overlapping and touching spans merge and keep the first topic`() {
        val merged = mergeSpans(listOf(TopicSpan(50, 60, 2), TopicSpan(0, 10, 0), TopicSpan(10, 30, 1), TopicSpan(20, 25, 3)))
        assertEquals(listOf(TopicSpan(0, 30, 0), TopicSpan(50, 60, 2)), merged)
        assertTrue(mergeSpans(emptyList()).isEmpty())
    }

    @Test fun `text wraps at the width and keeps paragraphs`() {
        val measure = { s: String -> s.length }
        assertEquals(listOf("aaa bbb", "cc"), wrapText("aaa bbb cc", 7, measure))
        assertEquals(listOf("one", "two"), wrapText("one\ntwo", 20, measure))
        assertEquals(listOf("averyverylongword"), wrapText("averyverylongword", 5, measure))
        assertEquals(listOf(""), wrapText("", 5, measure))
    }
}
