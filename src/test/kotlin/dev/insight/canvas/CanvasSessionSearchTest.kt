package dev.insight.canvas

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CanvasSessionSearchTest {
    private val entries =
        listOf(
            CanvasSessionEntry("recent", "src/CanvasSessionPanel.kt", "First exploration", 30, 2),
            CanvasSessionEntry("other", "src/CanvasSessionPanel.kt/Other.kt", "CanvasSessionPanel.kt", 20, 1),
            CanvasSessionEntry("older", "test/CanvasSessionPanelTest.kt", "Older exploration", 10, 4),
            CanvasSessionEntry("windows", "src\\Main.kt", "Main", 5, 0),
        )

    @Test fun `empty search lists every session in its original order`() {
        assertEquals(entries, filterCanvasSessions(entries, "  "))
    }

    @Test fun `fuzzy search accepts camel humps partial names and mixed case`() {
        val expected = listOf(entries[0], entries[2])
        assertEquals(expected, filterCanvasSessions(entries, "CSP"))
        assertEquals(expected, filterCanvasSessions(entries, " sessionpan "))
        assertEquals(expected, filterCanvasSessions(entries, "CANVASSESSIONPANEL"))
        assertTrue(filterCanvasSessions(entries, "unrelated").isEmpty())
    }

    @Test fun `only root filenames match never directory names or session titles`() {
        assertEquals(listOf(entries[0], entries[2]), filterCanvasSessions(entries, "CanvasSessionPanel"))
        assertTrue(filterCanvasSessions(entries, "exploration").isEmpty())
        assertTrue(filterCanvasSessions(entries, "src").isEmpty())
        assertEquals(listOf(entries[3]), filterCanvasSessions(entries, "main"))
    }

    @Test fun `separate sessions for the same filename are retained`() {
        val sameFile = entries[0].copy(id = "another", updated = 1)
        assertEquals(listOf(entries[0], sameFile), filterCanvasSessions(listOf(entries[0], sameFile), "CSP"))
    }

    @Test fun `selection keeps the previous session when listed, else takes the first or none`() {
        assertEquals(2, selectionIndexAfterFilter(listOf("a", "b", "c"), "c"))
        assertEquals(0, selectionIndexAfterFilter(listOf("a", "b"), "gone"))
        assertEquals(0, selectionIndexAfterFilter(listOf("a", "b"), null))
        assertEquals(-1, selectionIndexAfterFilter(emptyList(), "a"))
    }
}

class CanvasCardSearchTest {
    private val selection =
        CanvasCard("sel", CANVAS_ROOT, CardKind.SELECTION, CardAnchor(0, 1, 0), null, "src/Main.kt", 3, "\n  val answer = 42\n}")
    private val symbol =
        CanvasCard(
            "load",
            CANVAS_ROOT,
            CardKind.SYMBOL,
            CardAnchor(0, 1, 0),
            SymbolRef("src/CanvasSessionController.kt", "loadRoot", "FUNCTION", "CanvasSessionController"),
            "src/CanvasSessionController.kt",
            0,
            "fun loadRoot() {}",
            summary = "Loads the root file.",
        )

    @Test fun `a card is searched by name, then container and file name, then summary, text and path`() {
        val candidate = canvasCardCandidate(symbol)
        assertEquals("load", candidate.key)
        assertEquals("loadRoot", candidate.name)
        assertEquals(listOf("CanvasSessionController", "CanvasSessionController.kt"), candidate.context)
        for (part in listOf("Loads the root file.", "fun loadRoot() {}", "src/CanvasSessionController.kt")) {
            assertTrue(part, candidate.text.contains(part))
        }
    }

    @Test fun `a selection is named by its first non-blank line`() {
        assertEquals("val answer = 42", canvasCardName(selection))
        assertEquals("loadRoot", canvasCardName(symbol))
    }
}
