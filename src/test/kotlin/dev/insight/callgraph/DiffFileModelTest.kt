package dev.insight.callgraph

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DiffFileModelTest {
    @Test fun `an unreadable modified file is listed without lines`() {
        val diff = unreadableFileDiff("/p/a.bin", null)
        assertEquals(FileDiff.Status.MODIFIED, diff.status)
        assertNull(diff.oldPath)
        assertEquals(0, diff.added + diff.removed)
        assertEquals(emptyList<IntRange>(), diff.hunks)
    }

    @Test fun `an unreadable file with an old path is a rename`() {
        val diff = unreadableFileDiff("/p/b.bin", "/p/a.bin")
        assertEquals(FileDiff.Status.RENAMED, diff.status)
        assertEquals("/p/a.bin", diff.oldPath)
    }

    @Test fun `an unreadable new file is added`() {
        val diff = unreadableFileDiff("/p/b.bin", "/ignored", added = true)
        assertEquals(FileDiff.Status.ADDED, diff.status)
        assertNull(diff.oldPath)
    }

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
