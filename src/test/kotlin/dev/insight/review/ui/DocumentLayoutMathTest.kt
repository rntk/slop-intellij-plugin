package dev.insight.review.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class DocumentLayoutMathTest {
    private val charWidth: (String) -> Int = { it.length }

    @Test fun `wrapWords packs words up to the width`() {
        assertEquals(listOf("aa bb", "cc dd"), wrapWords("aa bb cc dd", 5, charWidth))
        assertEquals(listOf("aa bb cc dd"), wrapWords("aa bb cc dd", 50, charWidth))
    }

    @Test fun `wrapWords keeps an overlong word on its own line and collapses spaces`() {
        assertEquals(listOf("a", "longerword", "b"), wrapWords("a   longerword b", 4, charWidth))
    }

    @Test fun `wrapWords of blank text is a single empty line`() {
        assertEquals(listOf(""), wrapWords("", 10, charWidth))
        assertEquals(listOf(""), wrapWords("   ", 10, charWidth))
    }

    @Test fun `sticky note stays at the top while files continue then leaves with them`() {
        assertEquals(100.0, stickyNoteY(100.0, 400.0, 50), 0.0)
        assertEquals(0.0, stickyNoteY(-100.0, 400.0, 50), 0.0)
        assertEquals(-20.0, stickyNoteY(-100.0, 30.0, 50), 0.0)
    }

    @Test fun `pluralCount handles singular plural and custom plural`() {
        assertEquals("1 file", pluralCount(1, "file"))
        assertEquals("0 files", pluralCount(0, "file"))
        assertEquals("3 blocks", pluralCount(3, "block"))
        assertEquals("2 entries", pluralCount(2, "entry", "entries"))
    }
}
