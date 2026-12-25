package dev.insight.canvas

import dev.insight.linkedtext.CARD_LINK_PREFIX
import dev.insight.linkedtext.LinkedTextNavigator
import dev.insight.links.SymbolCandidate
import dev.insight.links.SymbolMention
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CanvasCardLinksTest {
    private val hex = "4f3a9c0b1d2e7a68"

    private fun board(): CanvasSession {
        val ids = ArrayDeque(listOf("c1", hex))
        val model =
            CanvasSessionModel(CanvasSession.new("src/Main.kt", title = "Main", now = 0), clock = { 0 }, ids = { ids.removeFirst() })
        var parent = CANVAS_ROOT
        repeat(2) { index ->
            val ref = SymbolRef("src/F$index.kt", "f$index", "FUNCTION", offset = index)
            parent =
                model.open(parent, CardKind.SYMBOL, CardAnchor(index, index + 1, index), "src/F$index.kt", 9, "fun f$index() {}", ref).id
        }
        return model.session
    }

    private fun link(
        id: String,
        label: String = "card $id",
    ) = "[$label](${CARD_LINK_PREFIX}$id)"

    @Test
    fun `card id forms become links showing the words as written`() {
        val session = board()
        assertEquals("See ${link("c1")}.", canvasLinkCardMentions("See card c1.", session))
        assertEquals("See ${link("c1")}.", canvasLinkCardMentions("See [card c1].", session))
        assertEquals("See ${link("c1", "card #c1")}.", canvasLinkCardMentions("See card #c1.", session))
        assertEquals("See ${link("c1")}.", canvasLinkCardMentions("See card `c1`.", session))
        assertEquals("${link("c1", "Card c1")} first", canvasLinkCardMentions("Card c1 first", session))
        assertEquals("Back to ${link(CANVAS_ROOT)}.", canvasLinkCardMentions("Back to card root.", session))
        assertEquals("${link("c1")}, then ${link(hex)}", canvasLinkCardMentions("card c1, then card $hex", session))
    }

    @Test
    fun `a bare card id links, in code too, but other hexadecimal text does not`() {
        val session = board()
        assertEquals("It is in ${link(hex, hex)} now", canvasLinkCardMentions("It is in $hex now", session))
        assertEquals("It is ${link(hex, hex)}.", canvasLinkCardMentions("It is `$hex`.", session))
        assertEquals("hash 0123456789abcdef", canvasLinkCardMentions("hash 0123456789abcdef", session))
        assertEquals("x${hex}0 and ${hex}f", canvasLinkCardMentions("x${hex}0 and ${hex}f", session))
        assertEquals("c1 and root stay plain", canvasLinkCardMentions("c1 and root stay plain", session))
    }

    @Test
    fun `unknown ids, ordinary words, code and existing links stay as written`() {
        val session = board()
        for (text in listOf(
            "card chat and card is and card c9 and card",
            "A `card c1` in code",
            "```\ncard c1\n```",
            "[card c1](https://example.com)",
            "[the card c1](src/Main.kt)",
            "[card c9]",
        )) {
            assertEquals(text, canvasLinkCardMentions(text, session))
        }
        assertEquals("text without mentions", canvasLinkCardMentions("text without mentions", session))
    }

    @Test
    fun `mentions around skipped spans still link`() {
        val session = board()
        assertEquals(
            "`x` ${link("c1")} and [a](b) ${link(hex)}",
            canvasLinkCardMentions("`x` card c1 and [a](b) [card $hex]", session),
        )
    }

    @Test
    fun `the link target names the card`() {
        assertEquals("c1", canvasCardLinkId("${CARD_LINK_PREFIX}c1"))
        assertNull(canvasCardLinkId(CARD_LINK_PREFIX))
        assertNull(canvasCardLinkId("https://example.com"))
    }

    @Test
    fun `the navigator takes card links only`() {
        val session = board()
        val opened = mutableListOf<String>()
        val navigator =
            CanvasCardLinkNavigator(
                object : LinkedTextNavigator {
                    override fun openFile(
                        path: String,
                        absolutePath: String?,
                        lines: IntRange?,
                        column: Int?,
                    ) = Unit

                    override fun openDeclaration(
                        declaration: SymbolCandidate,
                        mention: SymbolMention,
                    ) = Unit
                },
                { session },
                opened::add,
            )
        assertTrue(navigator.openUrl("${CARD_LINK_PREFIX}c1"))
        assertFalse(navigator.openUrl("https://example.com"))
        assertEquals(listOf("c1"), opened)
    }
}
