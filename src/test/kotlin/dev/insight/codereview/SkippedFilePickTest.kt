package dev.insight.codereview

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SkippedFilePickTest {
    private val skipped =
        listOf(
            SkippedFile("big.txt", SkipReason.TOO_LARGE),
            SkippedFile("logo.png", SkipReason.BINARY),
            SkippedFile("app.min.js", SkipReason.MINIFIED),
        )
    private val rows = skippedListing(skipped, 5, 3)

    @Test
    fun `a text file row maps to its skipped file`() {
        assertEquals(skipped[0], skippedFileAtRow(skipped, rows, 0))
        assertEquals(skipped[2], skippedFileAtRow(skipped, rows, 2))
    }

    @Test
    fun `binary files the more row and rows outside the list have no context`() {
        assertNull(skippedFileAtRow(skipped, rows, 1))
        assertNull(skippedFileAtRow(skipped, rows, 3))
        assertNull(skippedFileAtRow(skipped, rows, -1))
        assertNull(skippedFileAtRow(skipped, rows, 9))
    }
}
