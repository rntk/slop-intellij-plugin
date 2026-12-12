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

    @Test fun `sectionStretch grows a short card over one section and leaves tall ones`() {
        val extra = sectionStretch(listOf(40, 200), 10, listOf(CardNeed(0..0, 100), CardNeed(1..1, 100)))
        assertEquals(listOf(60, 0), extra)
    }

    @Test fun `sectionStretch shares a shortfall evenly and exactly across the sections of a card`() {
        val extra = sectionStretch(listOf(10, 10, 10), 5, listOf(CardNeed(0..2, 100)))
        assertEquals(100, 30 + 10 + extra.sum())
        assertEquals(extra.max() - extra.min() <= 1, true)
    }

    @Test fun `sectionStretch counts the growth of inner cards towards outer ones`() {
        val extra = sectionStretch(listOf(10, 10), 0, listOf(CardNeed(0..1, 100), CardNeed(0..0, 80)))
        assertEquals(listOf(75, 5), extra)
    }

    @Test fun `sectionStretch ignores cards past the built sections`() {
        assertEquals(listOf(0), sectionStretch(listOf(10), 0, listOf(CardNeed(3..4, 100))))
    }

    @Test fun `spanStretch accounts for variable gaps and trailing distance`() {
        val extra =
            spanStretch(
                heights = listOf(10, 10, 10),
                gaps = listOf(5, 20),
                needs =
                    listOf(
                        CardNeed(0..1, 55),
                        CardNeed(0..2, 100),
                        CardNeed(2..2, 30, trailing = 12),
                    ),
            )
        // First card (0..1) needs 55, natural 25 -> missing 30 -> +15 each -> 25, 25.
        // Third card (2..2) needs 30 with trailing 12, natural 10 -> missing 8 -> +8 -> 18.
        // Outer card (0..2) now spans (25+25+18) + (5+20) = 93 -> missing 7 -> +2, +2, +3.
        assertEquals(listOf(17, 17, 11), extra)
    }
}
