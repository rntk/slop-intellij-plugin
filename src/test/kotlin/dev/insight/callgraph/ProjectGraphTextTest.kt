package dev.insight.callgraph

import dev.insight.enrichment.ChoiceValue
import dev.insight.enrichment.Domain
import dev.insight.enrichment.EdgeFilter
import dev.insight.enrichment.Enrichment
import dev.insight.enrichment.EnrichmentStats
import dev.insight.enrichment.Flow
import dev.insight.enrichment.GroupLabel
import dev.insight.enrichment.NodeAnnotation
import dev.insight.enrichment.ScoreValue
import dev.insight.enrichment.SectionBy
import dev.insight.enrichment.SymbolFacts
import dev.insight.graph.CallGraph
import dev.insight.graph.CallGraphEdge
import dev.insight.graph.CallGraphNode
import dev.insight.graph.DetailGraph
import dev.insight.graph.RelationKind
import dev.insight.graph.SymbolKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ProjectGraphTextTest {
    private fun node(
        id: Int,
        name: String,
        kind: SymbolKind = SymbolKind.FUNCTION,
        hidden: Int = 0,
    ) = CallGraphNode(id, name, "", "", 0, true, kind, hidden = hidden)

    private fun graph(
        nodes: List<CallGraphNode>,
        vararg edges: CallGraphEdge,
    ) = CallGraph(nodes, edges.toSet(), false)

    private fun diff(
        files: Int = 1,
        changed: Set<Int> = emptySet(),
        neighborhood: Set<Int> = emptySet(),
        base: String = "HEAD",
        graph: CallGraph? = null,
    ) = DiffResult(
        base,
        List(files) { FileDiff("f$it.kt", null, FileDiff.Status.MODIFIED, 3, 1, emptyList()) },
        changed,
        neighborhood,
        graph,
    )

    private fun enrichment(
        nodes: Map<Int, NodeAnnotation> = emptyMap(),
        flows: List<Flow> = emptyList(),
        labels: Map<String, GroupLabel> = emptyMap(),
        domains: List<Domain> = emptyList(),
        stats: EnrichmentStats = EnrichmentStats(),
    ) = Enrichment(nodes, emptyMap(), emptyMap(), emptyMap(), domains, flows, labels, emptyMap(), stats)

    private fun flow(
        id: String,
        vararg nodes: Int,
    ) = Flow(id, "name-$id", null, nodes.firstOrNull() ?: 0, nodes.toList(), emptySet())

    private fun facts(
        kind: SymbolKind,
        path: String?,
    ) = SymbolFacts(0, "k", kind, "n", "", path, null, "", "", contentHash = "h")

    @Test
    fun `changes transition clears when off`() {
        assertEquals(ChangesTransition.CLEAR, changesTransition(ChangesMode.OFF, diffMatchesGraph = true))
        assertEquals(ChangesTransition.CLEAR, changesTransition(ChangesMode.OFF, diffMatchesGraph = false))
    }

    @Test
    fun `changes transition reuses a diff of the shown graph and otherwise compares again`() {
        assertEquals(ChangesTransition.RERENDER, changesTransition(ChangesMode.HIGHLIGHT, diffMatchesGraph = true))
        assertEquals(ChangesTransition.RERENDER, changesTransition(ChangesMode.CHANGED_ONLY, diffMatchesGraph = true))
        assertEquals(ChangesTransition.REFRESH, changesTransition(ChangesMode.HIGHLIGHT, diffMatchesGraph = false))
        assertEquals(ChangesTransition.REFRESH, changesTransition(null, diffMatchesGraph = false))
    }

    @Test
    fun `changes hint names the mode unless off`() {
        assertEquals("", changesHint(null))
        assertEquals("", changesHint(ChangesMode.OFF))
        assertEquals("Highlight", changesHint(ChangesMode.HIGHLIGHT))
        assertEquals("Changed only", changesHint(ChangesMode.CHANGED_ONLY))
    }

    @Test
    fun `mode labels are shown by toString`() {
        assertEquals("Highlight", SearchMode.HIGHLIGHT.toString())
        assertEquals("Filter", SearchMode.FILTER.toString())
        assertEquals("Off", ChangesMode.OFF.toString())
    }

    @Test
    fun `active diff needs changes on and a diff of the shown graph`() {
        val shown = graph(listOf(node(0, "a")))
        val matching = diff(graph = shown)
        assertSame(matching, activeDiff(matching, ChangesMode.HIGHLIGHT, shown))
        assertSame(matching, activeDiff(matching, null, shown))
        assertNull(activeDiff(matching, ChangesMode.OFF, shown))
        assertNull(activeDiff(null, ChangesMode.HIGHLIGHT, shown))
        assertNull(activeDiff(diff(graph = null), ChangesMode.HIGHLIGHT, null))
        assertNull(activeDiff(matching, ChangesMode.HIGHLIGHT, graph(listOf(node(0, "a")).plus(node(1, "b")))))
        assertNull(activeDiff(matching, ChangesMode.HIGHLIGHT, null))
    }

    @Test
    fun `changed only needs changed symbols`() {
        assertTrue(isChangedOnly(ChangesMode.CHANGED_ONLY, diff(changed = setOf(1))))
        assertFalse(isChangedOnly(ChangesMode.CHANGED_ONLY, diff(changed = emptySet())))
        assertFalse(isChangedOnly(ChangesMode.CHANGED_ONLY, null))
        assertFalse(isChangedOnly(ChangesMode.HIGHLIGHT, diff(changed = setOf(1))))
        assertFalse(isChangedOnly(null, diff(changed = setOf(1))))
    }

    @Test
    fun `node filters intersect when both apply`() {
        assertEquals(setOf(2), combineNodeFilters(setOf(1, 2), setOf(2, 3)))
        assertEquals(emptySet<Int>(), combineNodeFilters(setOf(1), setOf(2)))
        assertEquals(setOf(1, 2), combineNodeFilters(setOf(1, 2), null))
        assertEquals(setOf(3), combineNodeFilters(null, setOf(3)))
        assertNull(combineNodeFilters(null, null))
    }

    @Test
    fun `changes status covers no files, no changed symbols and changed symbols`() {
        assertEquals("No changes vs main", changesStatusText(diff(files = 0, base = "main")))
        assertEquals(
            "2 file(s) vs HEAD: +6 −2 · no changed symbols, showing the full graph",
            changesStatusText(diff(files = 2)),
        )
        assertEquals(
            "1 file(s) vs v1: +3 −1 · 2 changed symbol(s), 5 with callers and callees",
            changesStatusText(diff(base = "v1", changed = setOf(1, 2), neighborhood = setOf(1, 2, 3, 4, 5))),
        )
    }

    @Test
    fun `changes failure uses the message or the exception class`() {
        assertEquals("Changes unavailable: boom", changesFailureText(IllegalStateException("boom")))
        assertEquals("Changes unavailable: IllegalStateException", changesFailureText(IllegalStateException()))
    }

    @Test
    fun `filter summary lists nothing for the defaults`() {
        val summary = filterSummary(false, false, EdgeFilter.ALL, null)
        assertTrue(summary.isEmpty)
        assertEquals("", summary.hint)
        assertEquals("", summary.text)
    }

    @Test
    fun `filter summary lists every active filter in order`() {
        val summary = filterSummary(true, true, EdgeFilter.ERROR_PATHS, "Checkout")
        assertEquals(listOf("tests hidden", "utilities hidden", "Error paths only", "Flow: Checkout"), summary.active)
        assertEquals("tests hidden · utilities hidden · Error paths only · Flow: Checkout", summary.hint)
        assertEquals("Active filters: ${summary.hint}", summary.text)
        assertFalse(summary.isEmpty)
    }

    @Test
    fun `filter summary lists a single filter`() {
        assertEquals(listOf("tests hidden"), filterSummary(true, false, EdgeFilter.ALL, null).active)
        assertEquals(listOf("utilities hidden"), filterSummary(false, true, EdgeFilter.ALL, null).active)
        assertEquals(listOf("Main path only"), filterSummary(false, false, EdgeFilter.MAIN_PATH, null).active)
        assertEquals(listOf("Flow: F"), filterSummary(false, false, EdgeFilter.ALL, "F").active)
    }

    @Test
    fun `filter summary keeps an empty entry for a missing edge filter`() {
        assertEquals(listOf(""), filterSummary(false, false, null, null).active)
    }

    @Test
    fun `flow choice index skips the none entry`() {
        val flows = listOf(flow("a"), flow("b"), flow("c"))
        assertEquals(0, flowChoiceIndex(flows, null))
        assertEquals(0, flowChoiceIndex(flows, "gone"))
        assertEquals(0, flowChoiceIndex(emptyList(), "a"))
        assertEquals(1, flowChoiceIndex(flows, "a"))
        assertEquals(3, flowChoiceIndex(flows, "c"))
    }

    @Test
    fun `section choice label asks for enrichment only for enriched entries`() {
        assertEquals("Domain (needs Enrich)", sectionChoiceLabel(SectionBy.DOMAIN, 2, enriched = false))
        assertNull(sectionChoiceLabel(SectionBy.DOMAIN, 2, enriched = true))
        assertNull(sectionChoiceLabel(SectionBy.FILE, 0, enriched = false))
        assertNull(sectionChoiceLabel(SectionBy.DOMAIN, -1, enriched = false))
        assertNull(sectionChoiceLabel("Domain", 2, enriched = false))
        assertNull(sectionChoiceLabel(null, 2, enriched = false))
    }

    @Test
    fun `selection index prefers the selection over the fallback`() {
        val items = listOf(5, 7, 9)
        assertEquals(1, selectionIndex(items, 7, 9))
        assertEquals(2, selectionIndex(items, 4, 9))
        assertEquals(2, selectionIndex(items, null, 9))
        assertEquals(-1, selectionIndex(items, 4, 3))
        assertEquals(-1, selectionIndex(items, null, null))
        assertEquals(0, selectionIndex(items, 5))
        assertEquals(-1, selectionIndex(items, 6))
        assertEquals(-1, selectionIndex(emptyList(), 6, 7))
    }

    @Test
    fun `step index enters at the ends when nothing is selected`() {
        assertEquals(0, stepIndex(4, -1, 1, wrap = false))
        assertEquals(3, stepIndex(4, -1, -1, wrap = false))
        assertEquals(0, stepIndex(4, -1, 1, wrap = true))
        assertEquals(3, stepIndex(4, -1, -1, wrap = true))
    }

    @Test
    fun `step index stops at the ends without wrapping`() {
        assertEquals(2, stepIndex(4, 1, 1, wrap = false))
        assertEquals(0, stepIndex(4, 1, -1, wrap = false))
        assertEquals(3, stepIndex(4, 3, 1, wrap = false))
        assertEquals(0, stepIndex(4, 0, -1, wrap = false))
        assertEquals(0, stepIndex(1, 0, 1, wrap = false))
    }

    @Test
    fun `step index wraps around when asked`() {
        assertEquals(0, stepIndex(4, 3, 1, wrap = true))
        assertEquals(3, stepIndex(4, 0, -1, wrap = true))
        assertEquals(2, stepIndex(4, 1, 1, wrap = true))
        assertEquals(0, stepIndex(1, 0, 1, wrap = true))
    }

    @Test
    fun `shown exactly rejects nodes folded into a group`() {
        val base = graph(listOf(node(0, "dir"), node(1, "a"), node(2, "b")))
        val shown = graph(listOf(node(0, "dir", hidden = 2), node(1, "a")))
        // Source 0 and 1 are shown as themselves; source 2 is folded into the group shown as 0; source 3 is hidden.
        val view = DetailGraph(shown, listOf(0, 1), intArrayOf(0, 1, 0, -1), base, emptyMap())
        assertEquals(0, view.shownExactly(0))
        assertEquals(1, view.shownExactly(1))
        assertNull(view.shownExactly(2))
        assertNull(view.shownExactly(3))
        assertNull(view.shownExactly(9))
    }

    @Test
    fun `match count text covers every state`() {
        assertEquals("", matchCountText(active = false, matches = 3, index = 1))
        assertEquals("No matches", matchCountText(active = true, matches = 0, index = -1))
        assertEquals("2 of 5", matchCountText(active = true, matches = 5, index = 1))
        assertEquals("1 of 1", matchCountText(active = true, matches = 1, index = 0))
        assertEquals("1 match", matchCountText(active = true, matches = 1, index = -1))
        assertEquals("4 matches", matchCountText(active = true, matches = 4, index = -1))
    }

    @Test
    fun `search hint marks filtering`() {
        assertEquals("filtering · 2 matches", searchHint(true, "2 matches"))
        assertEquals("2 matches", searchHint(false, "2 matches"))
        assertEquals("filtering · ", searchHint(true, ""))
        assertEquals("", searchHint(false, ""))
    }

    @Test
    fun `graph status counts symbols apart from files`() {
        val base = graph(listOf(node(0, "F", SymbolKind.FILE), node(1, "a"), node(2, "b"), node(3, "G", SymbolKind.FILE)))
        val shown = graph(listOf(node(0, "F", SymbolKind.FILE), node(1, "a")), CallGraphEdge(0, 1, RelationKind.CONTAINS))
        assertEquals("2 nodes shown · 1 relationships · 2 symbols in 2 files", graphStatusText(shown, base))
    }

    @Test
    fun `enriched status reports counts and statistics`() {
        val stats = EnrichmentStats(cacheHits = 4, failures = 1, durationMillis = 12_345)
        val text =
            enrichedStatusText(
                enrichment(
                    nodes = mapOf(0 to NodeAnnotation(), 1 to NodeAnnotation()),
                    flows = listOf(flow("a", 0)),
                    domains = listOf(Domain("d", "D", ""), Domain("e", "E", "")),
                    stats = stats,
                ),
            )
        assertEquals("Enriched 2 symbols, 0 calls, 1 flows, 2 areas in 12s (4 cached, 1 failed)", text)
    }

    @Test
    fun `selection shows the hint without a graph or node`() {
        val g = graph(listOf(node(0, "a")))
        assertEquals(PROJECT_GRAPH_HINT, selectionText(null, 0, false) { null })
        assertEquals(PROJECT_GRAPH_HINT, selectionText(g, null, false) { null })
        assertEquals(PROJECT_GRAPH_HINT, selectionText(g, 5, false) { null })
        assertEquals(PROJECT_GRAPH_HINT, selectionText(g, -1, false) { null })
    }

    @Test
    fun `selection describes relationships without containment`() {
        val g =
            graph(
                listOf(node(0, "caller"), node(1, "target"), node(2, "x"), node(3, "y")),
                CallGraphEdge(0, 1, RelationKind.CALL),
                CallGraphEdge(2, 1, RelationKind.REFERENCE),
                CallGraphEdge(1, 2, RelationKind.CALL),
                CallGraphEdge(1, 3, RelationKind.CALL),
                CallGraphEdge(1, 0, RelationKind.IMPORT),
                CallGraphEdge(3, 1, RelationKind.CONTAINS),
                CallGraphEdge(1, 3, RelationKind.CONTAINS),
            )
        assertEquals(
            "function target · 2 incoming · 2 call, 1 import",
            selectionText(g, 1, onlyView = false) { null },
        )
    }

    @Test
    fun `selection mentions folded members and what Enter does`() {
        val g = graph(listOf(node(0, "pkg", SymbolKind.DIRECTORY, hidden = 3)))
        assertEquals("directory pkg · 0 incoming ·  · 3 inside, Enter to expand", selectionText(g, 0, onlyView = false) { null })
        assertEquals(
            "directory pkg · 0 incoming ·  · 3 inside, Enter to show in full graph",
            selectionText(g, 0, onlyView = true) { null },
        )
    }

    @Test
    fun `selection appends the judgments of the node`() {
        val g = graph(listOf(node(0, "a"), node(1, "b")), CallGraphEdge(0, 1))
        assertEquals("function b · 1 incoming ·  · Service", selectionText(g, 1, false) { if (it == 1) "Service" else null })
        assertEquals("function a · 0 incoming · 1 call", selectionText(g, 0, false) { if (it == 1) "Service" else null })
    }

    @Test
    fun `annotation summary labels files and directories`() {
        val e = enrichment(labels = mapOf("a/B.kt" to GroupLabel("a/B.kt", "Billing", null)))
        assertEquals("Billing", annotationSummary(e, facts(SymbolKind.FILE, "a/B.kt"), 0))
        assertNull(annotationSummary(e, facts(SymbolKind.FILE, "other.kt"), 0))
        assertNull(annotationSummary(e, facts(SymbolKind.FILE, null), 0))
    }

    @Test
    fun `annotation summary needs a judgment for other symbols`() {
        assertNull(annotationSummary(enrichment(), null, 0))
        assertNull(annotationSummary(enrichment(), facts(SymbolKind.FUNCTION, "a.kt"), 0))
    }

    @Test
    fun `annotation summary joins every judgment in order`() {
        val annotation =
            NodeAnnotation(
                concerns = mapOf("io" to 0.6, "ui" to 0.4, "db" to 0.9),
                phase = ChoiceValue("run", emptyMap(), 1.0),
                layer = ChoiceValue("service", emptyMap(), 1.0),
                importance = ScoreValue(3.46, 5, 1.0),
                domain = ChoiceValue("billing", emptyMap(), 1.0),
            )
        val e = enrichment(nodes = mapOf(7 to annotation), flows = listOf(flow("a", 7, 8), flow("b", 8), flow("c", 7)))
        assertEquals(
            "service · run · billing · db/io · importance ${"%.1f".format(3.46)} · in 2 flow(s)",
            annotationSummary(e, facts(SymbolKind.FUNCTION, "a.kt"), 7),
        )
    }

    @Test
    fun `annotation summary omits missing parts`() {
        val domainless = NodeAnnotation(domain = ChoiceValue(Domain.NONE, emptyMap(), 1.0), concerns = mapOf("ui" to 0.4))
        assertEquals("", annotationSummary(enrichment(nodes = mapOf(0 to domainless)), null, 0))
        val layered = NodeAnnotation(layer = ChoiceValue("ui", emptyMap(), 1.0))
        assertEquals("ui", annotationSummary(enrichment(nodes = mapOf(0 to layered)), null, 0))
    }

    @Test
    fun `activate opens symbols and toggles or reveals groups`() {
        val unexpectedLookup = { error("Checked expansion outside an in-place toggle") }
        assertEquals(ActivateAction.OPEN_SOURCE, activateAction(isGroup = false, onlyView = false, unexpectedLookup))
        assertEquals(ActivateAction.OPEN_SOURCE, activateAction(isGroup = false, onlyView = true, unexpectedLookup))
        assertEquals(ActivateAction.SHOW_IN_GRAPH, activateAction(isGroup = true, onlyView = true, unexpectedLookup))
        assertEquals(ActivateAction.COLLAPSE, activateAction(isGroup = true, onlyView = false) { true })
        assertEquals(ActivateAction.EXPAND, activateAction(isGroup = true, onlyView = false) { false })
    }

    private fun menu(
        hasPointer: Boolean = true,
        isGroup: Boolean = false,
        isExpanded: Boolean = false,
        onlyView: Boolean = false,
        parent: Int = -1,
    ) = menuEntries(4, hasPointer, isGroup, isExpanded, onlyView, parent) { "parent-$it" }

    @Test
    fun `menu of a leaf offers side by side and context`() {
        assertEquals(
            listOf(MenuEntry(MenuAction.SIDE_BY_SIDE, "Side by side", 4), MenuEntry(MenuAction.CONTEXT, "Context…", 4)),
            menu(),
        )
    }

    @Test
    fun `menu omits context without a pointer`() {
        assertEquals(listOf(MenuAction.SIDE_BY_SIDE), menu(hasPointer = false).map { it.action })
    }

    @Test
    fun `menu of a collapsed group offers expand`() {
        assertEquals(
            listOf(MenuAction.SIDE_BY_SIDE, MenuAction.CONTEXT, MenuAction.EXPAND, MenuAction.EXPAND_ALL),
            menu(isGroup = true).map { it.action },
        )
    }

    @Test
    fun `menu of an expanded group offers collapse`() {
        val entries = menu(isGroup = true, isExpanded = true)
        assertEquals(listOf("Side by side", "Context…", "Collapse", "Expand all inside"), entries.map { it.text })
        assertTrue(entries.all { it.target == 4 })
    }

    @Test
    fun `menu of a subset view shows the full graph instead of expanding`() {
        assertEquals(
            listOf(MenuAction.SIDE_BY_SIDE, MenuAction.CONTEXT, MenuAction.SHOW_IN_GRAPH),
            menu(isGroup = true, isExpanded = true, onlyView = true, parent = 2).map { it.action },
        )
        assertEquals(
            listOf(MenuAction.SIDE_BY_SIDE, MenuAction.CONTEXT, MenuAction.SHOW_IN_GRAPH),
            menu(isGroup = false, onlyView = true).map { it.action },
        )
    }

    @Test
    fun `menu offers collapsing into the parent`() {
        val into = menu(parent = 2).last()
        assertEquals(MenuEntry(MenuAction.COLLAPSE_INTO, "Collapse into parent-2", 2), into)
        assertEquals(MenuAction.COLLAPSE_INTO, menu(isGroup = true, isExpanded = true, parent = 0).last().action)
    }
}
