package dev.insight.review.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class HeatmapScrollTest {
    @Test
    fun `percentile ignores a few outlier lines`() {
        val columns = IntArray(100) { 40 }.also { it[7] = 5000 }
        assertEquals(40, percentileColumns(columns, 0.95))
        assertEquals(5000, percentileColumns(columns, 1.0))
        assertEquals(0, percentileColumns(IntArray(0), 0.95))
    }

    @Test
    fun `thumb is proportional and moves with the scroll`() {
        assertEquals(0.0 to 100.0, scrollThumb(100.0, 400, 300, 0, 10.0))
        assertEquals(0.0 to 25.0, scrollThumb(100.0, 100, 400, 0, 10.0))
        assertEquals(75.0 to 25.0, scrollThumb(100.0, 100, 400, 300, 10.0))
        assertEquals(37.5 to 25.0, scrollThumb(100.0, 100, 400, 150, 10.0))
    }

    @Test
    fun `thumb keeps a minimum length`() {
        assertEquals(90.0 to 10.0, scrollThumb(100.0, 10, 10000, 9990, 10.0))
    }
}
