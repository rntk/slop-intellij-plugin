package dev.insight.canvas

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.awt.Rectangle

class CanvasBoardContextTest {
    private var next = 1

    private fun board(cards: Int): CanvasSessionModel {
        val model = CanvasSessionModel(CanvasSession.new("src/Main.kt", title = "Main", now = 0), clock = { 0 }, ids = { "c${next++}" })
        var parent = CANVAS_ROOT
        repeat(cards) { index ->
            val ref = SymbolRef("src/F$index.kt", "f$index", "FUNCTION", offset = index)
            val anchor = CardAnchor(index, index + 1, index)
            parent = model.open(parent, CardKind.SYMBOL, anchor, "src/F$index.kt", 9, "fun f$index() {}", ref).id
        }
        return model
    }

    @Test
    fun `lists cards with handles, places, parents, summaries and the focus`() {
        val model = board(2)
        model.setSummary("c2", "Writes   the\nrecord.")
        val text = canvasBoardContext(model.session, CanvasViewState("c2", setOf("c1", "gone")))
        assertEquals(
            """
            Board "Main": root file src/Main.kt, 3 cards.
            Focused card: c2 (f1).
            Cards (handle: what and where; parent and line it was opened from):
            - root: file Main.kt at src/Main.kt
            - c1: function f0 at src/F0.kt:10; from root line 1 (in view)
            - c2: function f1 at src/F1.kt:10; from c1 line 2 (focused)
              Summary: Writes the record.
            """.trimIndent(),
            text,
        )
        val unfocused = canvasBoardContext(model.session, CanvasViewState())
        assertTrue(unfocused, unfocused.contains("No card is focused; \"current\" means the root card."))
    }

    @Test
    fun `large boards keep the focused chain, cards in view and recent cards, and count the rest`() {
        val model = board(60)
        val text = canvasBoardContext(model.session, CanvasViewState("c10", setOf("c30")), maxChars = 1_200)
        assertTrue(text.length <= 1_200 + 100)
        for (kept in listOf("- root:", "- c1:", "- c9:", "- c10:", "- c11:", "- c30:", "- c60:")) assertTrue(kept, text.contains(kept))
        assertFalse(text.contains("- c40:"))
        val listed = Regex("(?m)^- ").findAll(text).count()
        assertTrue(text, text.endsWith("[${61 - listed} more cards are not listed; canvas_overview lists every card.]"))
        val order = Regex("(?m)^- (\\w+):").findAll(text).map { it.groupValues[1] }.toList()
        assertEquals("Listed in opening order", order.sortedBy { if (it == "root") 0 else it.drop(1).toInt() }, order)
    }

    @Test
    fun `cards in view are those whose bounds meet the viewport`() {
        val bounds =
            mapOf(
                "root" to Rectangle(0, 0, 100, 100),
                "c1" to Rectangle(150, 0, 100, 100),
                "c2" to Rectangle(400, 0, 100, 100),
                "empty" to Rectangle(160, 10, 0, 0),
            )
        assertEquals(setOf("root", "c1"), canvasVisibleCards(bounds, Rectangle(50, 50, 200, 200)))
        assertEquals(emptySet<String>(), canvasVisibleCards(bounds, Rectangle(0, 0, 0, 0)))
    }

    @Test
    fun `the focused card is the selected one, else the end of the trail past the root`() {
        val viewport = Rectangle(0, 0, 10, 10)
        assertEquals("c2", canvasViewState("c2", listOf("root", "c1"), emptyMap(), viewport).focusedCardId)
        assertEquals("c1", canvasViewState(null, listOf("root", "c1"), emptyMap(), viewport).focusedCardId)
        assertEquals(null, canvasViewState(null, listOf("root"), emptyMap(), viewport).focusedCardId)
    }
}
