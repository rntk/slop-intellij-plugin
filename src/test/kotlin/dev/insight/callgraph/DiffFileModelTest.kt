package dev.insight.callgraph

import org.junit.Assert.assertEquals
import org.junit.Test

class DiffFileModelTest {
    // Document "ab\ncd\nef" (length 8): lines start at 0, 3, 6.
    private val lineOf = { offset: Int -> offset / 3 }

    @Test fun `a range maps to the lines of its first and last character`() {
        assertEquals(1..2, lineRangeOf(1, 5, 8, lineOf))
        assertEquals(2..2, lineRangeOf(3, 6, 8, lineOf))
    }

    @Test fun `offsets are clamped to the document`() {
        assertEquals(1..3, lineRangeOf(-4, 100, 8, lineOf))
        assertEquals(3..3, lineRangeOf(7, 5, 8, lineOf))
    }

    @Test fun `an empty document is line one`() {
        assertEquals(1..1, lineRangeOf(0, 10, 0, lineOf))
    }
}
