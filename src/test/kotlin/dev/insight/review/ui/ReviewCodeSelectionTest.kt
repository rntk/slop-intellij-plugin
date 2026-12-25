package dev.insight.review.ui

import dev.insight.review.ReviewCodeLocation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ReviewCodeSelectionTest {
    // "ab\ncd\nef": lines start at 0, 3 and 6.
    private fun lines(
        start: Int,
        end: Int,
    ) = ReviewCodeNavigation.selectedDocumentLines(start, end, { it / 3 }, { it * 3 })

    @Test fun `a selection covers the lines it touches`() {
        assertEquals(0..1, lines(1, 4))
        assertEquals(1..2, lines(4, 8))
    }

    @Test fun `a selection ending at the start of a line leaves that line out`() {
        assertEquals(0..0, lines(0, 3))
        assertEquals(0..1, lines(1, 6))
    }

    @Test fun `an empty selection at the start of a line stays on it`() {
        assertEquals(1..1, lines(3, 3))
    }

    private fun location(
        path: String,
        line: Int,
    ) = ReviewCodeLocation(path, "", line, 0)

    @Test fun `document lines map to the source lines they show`() {
        val result = ReviewCodeNavigation.sourceLines(1..3) { line, _ -> location("a.kt", line + 10) }

        assertEquals(11..13, result)
    }

    @Test fun `lines without source or spanning two files have no source range`() {
        assertNull(ReviewCodeNavigation.sourceLines(1..3) { line, _ -> location("a.kt", line).takeIf { line == 1 } })
        assertNull(ReviewCodeNavigation.sourceLines(1..3) { line, _ -> location("a.kt", line).takeIf { line == 3 } })
        assertNull(ReviewCodeNavigation.sourceLines(1..3) { line, _ -> location(if (line == 1) "a.kt" else "b.kt", line) })
    }
}
