package dev.insight.canvas

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CanvasSourceChainTest {
    private val entry =
        CanvasCard(
            "entry",
            CANVAS_ROOT,
            CardKind.SYMBOL,
            CardAnchor(10, 15, 4),
            SymbolRef("App.kt", "run", "FUNCTION", line = 9),
            "App.kt",
            9,
            "fun run() {\n    save()\n}",
        )
    private val selection =
        CanvasCard(
            "selection",
            entry.id,
            CardKind.SELECTION,
            CardAnchor(12, 18, 10),
            null,
            "App.kt",
            10,
            "    save()",
        )
    private val save =
        CanvasCard(
            "save",
            selection.id,
            CardKind.SYMBOL,
            CardAnchor(4, 8, 10),
            SymbolRef("Store.kt", "save", "FUNCTION", line = 20),
            "Store.kt",
            20,
            "fun save() {\n    persist()\n}",
        )
    private val unrelated = entry.copy(id = "other", filePath = "Other.kt")
    private val session = CanvasSession.new("Main.kt").let { it.copy(cards = it.cards + listOf(entry, selection, save, unrelated)) }

    @Test fun `only the selected chain opens root first at each outgoing anchor and the leaf source range`() {
        val chain = canvasSourceChain(session, save.id)
        assertEquals(listOf("Main.kt", "App.kt", "App.kt", "Store.kt"), chain.map { it.path })
        assertEquals(listOf("Main.kt", "run", "Selection", "save"), chain.map { it.title })
        assertEquals(listOf(4, 10, 10, 20), chain.map { it.line })
        assertEquals(listOf(4, 10, 10, 22), chain.map { it.endLine })
        assertEquals(listOf(4, 9), canvasSourceChain(session, entry.id).map { it.line })
        assertTrue(canvasSourceChain(session, "missing").isEmpty())
    }

    @Test fun `expanded ancestors still point to child anchors and an expanded leaf keeps its symbol position`() {
        val model = CanvasSessionModel(session)
        model.expandToFile(entry.id, (0..30).joinToString("\n") { "line $it" }, 100)
        assertEquals(listOf(4, 10, 10, 20), canvasSourceChain(model.session, save.id).map { it.line })
        val expanded = canvasSourceChain(model.session, entry.id).last()
        assertEquals(9, expanded.line)
        assertEquals(9, expanded.endLine)
    }

    @Test fun `recursive visits and unavailable external leaves keep their place in the chain`() {
        val recursive = entry.copy(id = "recursive", parentId = save.id, anchor = CardAnchor(1, 4, 21))
        val external = save.copy(id = "external", parentId = recursive.id, filePath = "", text = "", firstLine = 0)
        val extended = session.copy(cards = session.cards + recursive + external)
        assertEquals(
            listOf("Main.kt", "App.kt", "App.kt", "Store.kt", "App.kt", ""),
            canvasSourceChain(extended, external.id).map { it.path },
        )
    }

    @Test fun `generated summaries belong to each visit even when cards show the same file`() {
        val summarized =
            session.copy(
                cards =
                    listOf(
                        session.root.copy(summary = "Starts the app."),
                        entry.copy(summary = "Runs the flow."),
                        selection,
                        save.copy(summary = "Saves the result."),
                        unrelated.copy(summary = "A different branch."),
                    ),
            )
        assertEquals(
            listOf("Starts the app.", "Runs the flow.", null, "Saves the result."),
            canvasSourceChain(summarized, save.id).map { it.summary },
        )
    }

    @Test fun `walk review uses only distinct source files from the selected branch`() {
        val directory = CanvasSession.new("src", directory = true)
        val attachment = save.copy(id = "attachment", parentId = save.id, kind = CardKind.ATTACHMENT, filePath = "Notes.md")
        val external = save.copy(id = "external", parentId = attachment.id, filePath = "")
        val walk = directory.copy(cards = directory.cards + listOf(entry, selection, unrelated, save, attachment, external))

        assertEquals(listOf("Main.kt", "App.kt", "Store.kt"), canvasWalkPaths(session, save.id))
        assertEquals(listOf("App.kt", "Store.kt"), canvasWalkPaths(walk, external.id))
        assertTrue(canvasWalkPaths(walk, CANVAS_ROOT).isEmpty())
        assertTrue(canvasWalkPaths(walk, "missing").isEmpty())

        assertEquals(listOf("Main.kt", "App.kt", "Store.kt", "Other.kt"), canvasGraphPaths(session))
        assertEquals(listOf("App.kt", "Other.kt", "Store.kt"), canvasGraphPaths(walk))
    }

    @Test fun `canvas session scopes expose walk and whole graph without single-file duplicates`() {
        val singleRoot = CanvasSession.new("Main.kt")
        assertEquals(emptyList<Any>(), canvasSessionScopes(singleRoot, CANVAS_ROOT, existingFilePath = "Main.kt"))
        assertEquals(1, canvasSessionScopes(singleRoot, CANVAS_ROOT, existingFilePath = null).size)

        val scopes = canvasSessionScopes(session, save.id, existingFilePath = "Store.kt")
        assertEquals(2, scopes.size)
        assertEquals(listOf("Main.kt", "App.kt", "Store.kt"), scopes[0].files)
        assertEquals(listOf("Main.kt", "App.kt", "Store.kt", "Other.kt"), scopes[1].files)

        // When the walk already covers every file in the graph, the graph scope is omitted.
        val linear = CanvasSession.new("Main.kt").let { it.copy(cards = it.cards + listOf(entry, selection, save)) }
        val linearScopes = canvasSessionScopes(linear, save.id, existingFilePath = "Store.kt")
        assertEquals(1, linearScopes.size)
        assertEquals(listOf("Main.kt", "App.kt", "Store.kt"), linearScopes.single().files)

        // A directory root omits its empty walk and still exposes the session graph.
        val directory = CanvasSession.new("src", directory = true)
        val dirSession = directory.copy(cards = directory.cards + listOf(entry, unrelated))
        val dirScopes = canvasSessionScopes(dirSession, CANVAS_ROOT)
        assertEquals(1, dirScopes.size)
        assertEquals(listOf("App.kt", "Other.kt"), dirScopes.single().files)
    }
}
