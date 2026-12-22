package dev.insight.canvas

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CanvasChainContextTest {
    private val rootCard = canvasRootCard("src/Main.kt")
    private val run =
        CanvasCard(
            "a",
            CANVAS_ROOT,
            CardKind.SYMBOL,
            CardAnchor(10, 13, 4),
            SymbolRef("src/App.kt", "run", "FUNCTION", "App"),
            "src/App.kt",
            9,
            "fun run() {\n    store.save()\n}",
            summary = "Runs the app.",
        )
    private val selection = CanvasCard("b", "a", CardKind.SELECTION, CardAnchor(16, 28, 10), null, "src/App.kt", 10, "    store.save()")
    private val save =
        CanvasCard(
            "c",
            "b",
            CardKind.SYMBOL,
            CardAnchor(10, 14, 10),
            SymbolRef("src/Store.kt", "save", "FUNCTION", "Store"),
            "src/Store.kt",
            2,
            "fun save() {}",
        )
    private val unrelated =
        CanvasCard(
            "d",
            CANVAS_ROOT,
            CardKind.SYMBOL,
            CardAnchor(0, 4, 0),
            SymbolRef("src/Main.kt", "main", "FUNCTION"),
            "src/Main.kt",
            0,
            "fun main() {}",
        )
    private val root = CanvasSource("fun main() {}\n\n\n\n    app.run()", emptyList(), 0, "src/Main.kt", null)

    @Test
    fun `the chain names each card, where it was opened, its summary and numbered source, and leaves other chains out`() {
        val session = CanvasSession("s", "src/Main.kt", "Main", 0, 0, listOf(rootCard, run, selection, save, unrelated))
        assertEquals(
            """
            Root file: src/Main.kt (card "root"; its source is not repeated here)
            Chain from the root file down to the current card; each card was opened from the source of the one above it.

            Step 1 [card a]: function run in App at src/App.kt:10-12
            Opened from: the root file, line 5: `app.run()`
            Summary (model-written): Runs the app.
            Source (lines 10-12):
            10: fun run() {
            11:     store.save()
            12: }

            Current card [card b]: selection at src/App.kt:11
            Opened from: card a, line 11: `store.save()`
            Selected text (lines 11-11):
            11:     store.save()

            Cards opened from the current card: save [card c] from line 11

            1 other card is open on other chains of the canvas and left out here; canvas_overview lists them.
            """.trimIndent(),
            canvasChainContext(session, "b", root),
        )
        assertFalse(canvasChainContext(session, "b", root).contains("fun main"))
    }

    @Test
    fun `the root file's chat gets the file's numbered source and the cards opened from it`() {
        val session = CanvasSession("s", "src/Main.kt", "Main", 0, 0, listOf(rootCard, run, selection, unrelated))
        val context = canvasChainContext(session, CANVAS_ROOT, root)
        assertTrue(context, context.contains("File source (lines 1-5):\n1: fun main() {}\n"))
        assertTrue(context, context.contains("\n5:     app.run()\n"))
        assertTrue(context, context.contains("Cards opened from the root file: run [card a] from line 5; main [card d] from line 1"))
        assertTrue(context, context.contains("1 other card is open further down the canvas"))
        assertTrue(canvasChainContext(session, CANVAS_ROOT).contains("[File source: not shown yet; use read_file path src/Main.kt]"))
        val long = CanvasSource((1..500).joinToString("\n") { "line $it" }, emptyList(), 0, "src/Main.kt", null)
        assertTrue(
            canvasRootContext("src/Main.kt", long, CanvasContextBudget(current = 300))
                .contains("[truncated; use read_file path src/Main.kt from line"),
        )
    }

    @Test
    fun `the current card gets the larger budget and cut text says where to read on`() {
        val long = (1..200).joinToString("\n") { "line $it of the body" }
        val ancestor = run.copy(text = long)
        val current = selection.copy(text = long)
        val text =
            canvasChainContext(
                "src/Main.kt",
                listOf(ancestor, current),
                CanvasContextBudget(current = 1_000, ancestor = 200, total = 1_150),
            )
        val (first, second) = text.split("Current card")
        assertTrue(first, first.contains("[truncated; use read_file path src/App.kt from line"))
        assertTrue(second.contains("[truncated; use read_file path src/App.kt from line"))
        assertTrue(second.length > first.length)
        assertTrue(second.contains("11: line 1 of the body"))

        val starved =
            canvasChainContext(
                "src/Main.kt",
                listOf(ancestor, current),
                CanvasContextBudget(current = 1_000, ancestor = 200, total = 1_000),
            )
        assertTrue(starved, starved.contains("[Source omitted; use read_file path src/App.kt from line 10]"))
        assertTrue(
            canvasChainContext("src/Main.kt", listOf(selection.copy(textTruncated = true)))
                .contains("[truncated; use read_file path src/App.kt from line 12]"),
        )
    }

    @Test
    fun `welcome and placeholder name the card`() {
        fun assertNames(
            text: String,
            name: String,
        ) = assertTrue("'$name' in: $text", text.contains(name))
        assertNames(canvasWelcome(run), "run")
        assertNames(canvasWelcome(run), "src/App.kt:10-12")
        assertNames(canvasWelcome(selection), "src/App.kt:11")
        assertNames(canvasRootWelcome("src/Main.kt"), "src/Main.kt")
        assertNames(canvasAskPlaceholder(run), "run")
        assertNames(canvasAskPlaceholder(selection), "selection")
        assertNames(canvasRootAskPlaceholder("src/Main.kt"), "Main.kt")
    }
}
