package dev.insight.chat

import dev.insight.agent.TraceLineRange
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FileTraceLineRangeTest {
    private val first = TraceLineRange(1..3, partial = false)
    private val second = TraceLineRange(8..8, partial = true)

    @Test fun `stacked ranges are chosen by the height clicked`() {
        val ranges = listOf(first, second)

        assertEquals(first, lineRangeAt(ranges, 0, 40))
        assertEquals(first, lineRangeAt(ranges, 19, 40))
        assertEquals(second, lineRangeAt(ranges, 20, 40))
        assertEquals(second, lineRangeAt(ranges, 45, 40))
        assertEquals(first, lineRangeAt(ranges, -5, 40))
    }

    @Test fun `an empty or collapsed cell has no range`() {
        assertNull(lineRangeAt(emptyList(), 0, 40))
        assertNull(lineRangeAt(listOf(first), 0, 0))
    }
}
