package dev.insight.graph

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GraphHierarchyTest {
    private fun node(
        id: Int,
        name: String,
        kind: SymbolKind,
        path: String?,
        inProject: Boolean = true,
    ) = CallGraphNode(id, name, "", "", 0, inProject, kind = kind, filePath = path)

    private val a = "/p/src/main/kotlin/dev/app/A.kt"
    private val b = "/p/src/main/kotlin/dev/util/B.kt"
    private val lib = "/sdk/Lib.kt"

    // 0 A.kt { 1 class Service { 2 run } , 3 helper (no containment edge) }, 4 B.kt { 5 format }, 6 library file
    private val graph =
        CallGraph(
            listOf(
                node(0, "A.kt", SymbolKind.FILE, a),
                node(1, "Service", SymbolKind.CLASS, a),
                node(2, "run", SymbolKind.FUNCTION, a),
                node(3, "helper", SymbolKind.FUNCTION, a),
                node(4, "B.kt", SymbolKind.FILE, b),
                node(5, "formatText", SymbolKind.FUNCTION, b),
                node(6, "Lib.kt", SymbolKind.FILE, lib, inProject = false),
            ),
            linkedSetOf(
                CallGraphEdge(0, 1, RelationKind.CONTAINS),
                CallGraphEdge(1, 2, RelationKind.CONTAINS),
                CallGraphEdge(4, 5, RelationKind.CONTAINS),
                CallGraphEdge(2, 5, RelationKind.REFERENCE),
                CallGraphEdge(3, 5, RelationKind.CALL),
                CallGraphEdge(2, 3, RelationKind.CALL),
                CallGraphEdge(5, 6, RelationKind.IMPORT),
            ),
            truncated = false,
            projectGraph = true,
        )
    private val tree = graph.hierarchy()

    private fun id(name: String) = tree.nodes.indexOfFirst { it.name == name }

    private fun names(ids: Collection<Int>) = ids.map { tree.nodes[it].name }

    private fun DetailGraph.names() = graph.nodes.map { it.name }

    private fun DetailGraph.links() = graph.edges.map { Triple(graph.nodes[it.caller].name, graph.nodes[it.callee].name, it.kind) }.toSet()

    @Test fun `directories below the shared one are built and library files stay roots`() {
        assertEquals(listOf("app/", "util/", "Lib.kt"), names(tree.roots))
        assertEquals("1 file", tree.nodes[id("app/")].location)
        assertEquals(listOf("A.kt"), names(tree.children[id("app/")]))
        assertEquals(listOf("Service", "helper"), names(tree.children[id("A.kt")]))
        assertEquals(listOf("run"), names(tree.children[id("Service")]))
    }

    @Test fun `chains of directories without files are merged`() {
        val graph =
            CallGraph(
                listOf(
                    node(0, "C.kt", SymbolKind.FILE, "/r/main/kotlin/dev/C.kt"),
                    node(1, "E.kt", SymbolKind.FILE, "/r/E.kt"),
                ),
                emptySet(),
                false,
            )
        val merged = graph.hierarchy()
        assertEquals(listOf("main/kotlin/dev/", "E.kt"), merged.roots.map { merged.nodes[it].name })
        assertEquals("main/kotlin/dev", merged.nodes[merged.roots.first()].container)
    }

    @Test fun `groups, ancestors and keys`() {
        assertTrue(tree.isGroup(id("Service")))
        assertEquals(false, tree.isGroup(id("run")))
        assertEquals(false, tree.isGroup(999))
        assertEquals(setOf("app/", "A.kt", "Service"), names(tree.groupsWithin(id("app/"))).toSet())
        assertEquals(setOf("app/", "A.kt", "Service"), names(tree.ancestors(id("run"))).toSet())
        assertEquals(setOf("app/"), names(tree.ancestors(a)).toSet())
        assertTrue(tree.ancestors("/nowhere.kt").isEmpty())
        assertTrue(tree.ancestors(null as String?).isEmpty())
        assertEquals("FUNCTION|$a||run", tree.key(id("run")))
        assertEquals(setOf(id("run"), id("Service")), tree.ids(listOf(tree.key(id("run")), tree.key(id("Service")), "gone")))
    }

    @Test fun `detail levels choose what is expanded`() {
        assertEquals("Files", GraphDetail.FILE.toString())
        assertEquals(setOf("app/", "util/"), names(tree.expansion(GraphDetail.FILE)).toSet())
        assertEquals(setOf("app/", "util/", "A.kt", "Service", "B.kt"), names(tree.expansion(GraphDetail.SYMBOL)).toSet())
        assertEquals(tree.expansion(GraphDetail.SYMBOL), tree.expansion(GraphDetail.OVERVIEW, budget = 100))
    }

    @Test fun `overview skips groups that would exceed the budget`() {
        // Three roots fill the budget, so nothing can be expanded.
        assertTrue(tree.expansion(GraphDetail.OVERVIEW, budget = 3).isEmpty())
        assertEquals(setOf("app/"), names(tree.expansion(GraphDetail.OVERVIEW, budget = 4)).toSet())
        assertEquals(setOf("app/", "util/", "B.kt"), names(tree.expansion(GraphDetail.OVERVIEW, budget = 6)).toSet())
    }

    @Test fun `search prefers names matching from their start`() {
        assertEquals(listOf("formatText"), names(tree.search("fT")))
        assertEquals(listOf("run"), names(tree.search("  run ")))
        assertTrue(tree.search("   ").isEmpty())
        assertEquals(
            listOf("Text", "formatText"),
            fuzzyNameSearch("Text", listOf(0, 1)) {
                listOf("formatText", "Text")[it]
            }.map { listOf("formatText", "Text")[it] },
        )
    }

    @Test fun `a collapsed view folds members into roots and merges relationships`() {
        val view = tree.view(emptySet())
        assertEquals(listOf("app/", "util/", "Lib.kt"), view.names())
        assertEquals(listOf(4, 2, 0), view.graph.nodes.map { it.hidden })
        // The call wins over the reference between the same pair.
        assertEquals(
            setOf(Triple("app/", "util/", RelationKind.CALL), Triple("util/", "Lib.kt", RelationKind.IMPORT)),
            view.links(),
        )
        assertEquals(2, view.weights.getValue(view.graph.edges.first { it.kind == RelationKind.CALL }))
        assertEquals(listOf(0, 1, 2), view.graph.nodes.map { it.level })
        assertEquals(0, view.shownId(id("run")))
        assertNull(view.shownId(999))
    }

    @Test fun `expanded groups link to their members`() {
        val view = tree.view(setOf(id("app/"), id("A.kt")))
        assertEquals(listOf("app/", "A.kt", "Service", "helper", "util/", "Lib.kt"), view.names())
        assertTrue(view.graph.nodes[0].expanded)
        assertEquals(1, view.graph.nodes[2].hidden)
        assertTrue(Triple("A.kt", "Service", RelationKind.CONTAINS) in view.links())
        assertTrue(Triple("Service", "helper", RelationKind.CALL) in view.links())
    }

    @Test fun `excluded nodes take their descendants and emptied files and directories with them`() {
        val view = tree.view(tree.expansion(GraphDetail.SYMBOL), excluded = setOf(id("formatText")))
        assertEquals(listOf("app/", "A.kt", "Service", "run", "helper", "Lib.kt"), view.names())
        assertNull(view.shownId(id("util/")))
        assertEquals(tree.view(emptySet()).names(), tree.view(emptySet(), excluded = setOf(999)).names())
        val partial = tree.view(emptySet(), excluded = setOf(id("Service")))
        assertEquals(2, partial.graph.nodes[0].hidden)
    }

    @Test fun `a filtered view shows just the chosen nodes with what folds into them`() {
        val view = tree.view(emptySet(), only = setOf(id("A.kt"), id("run"), id("formatText")))
        assertEquals(listOf("A.kt", "run", "formatText"), view.names())
        assertEquals(listOf(2, 0, 0), view.graph.nodes.map { it.hidden })
        assertEquals(
            setOf(
                Triple("A.kt", "run", RelationKind.CONTAINS),
                Triple("run", "formatText", RelationKind.REFERENCE),
                Triple("A.kt", "formatText", RelationKind.CALL),
                Triple("run", "A.kt", RelationKind.CALL),
            ),
            view.links(),
        )
    }

    @Test fun `highlighting a file marks the shown groups containing it`() {
        val view = tree.view(emptySet())
        val highlight = view.highlightFile(b)
        assertEquals(setOf(1), highlight.owned)
        assertEquals(setOf(0, 2), highlight.related)
    }

    @Test fun `dependency levels ignore cycles and self edges`() {
        val levels = dependencyLevels(3, listOf(CallGraphEdge(0, 1), CallGraphEdge(1, 2), CallGraphEdge(2, 0), CallGraphEdge(1, 1)))
        assertEquals(listOf(0, 1, 2), levels.sorted())
    }
}
