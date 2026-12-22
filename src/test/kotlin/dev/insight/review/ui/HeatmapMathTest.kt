package dev.insight.review.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class HeatmapMathTest {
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

    @Test fun `percent rounds to whole numbers`() {
        assertEquals("50%", heatPercent(0.5))
        assertEquals("13%", heatPercent(0.126))
        assertEquals("100%", heatPercent(1.0))
    }

    @Test fun `file facts without scores only count blocks`() {
        assertEquals("1 block", heatFileFacts(1, emptyList(), 0.5))
        assertEquals("4 blocks", heatFileFacts(4, emptyList(), 0.5))
    }

    @Test fun `file facts report best hits and unscored blocks`() {
        assertEquals("3 blocks · best 90% · 2 ≥ 50%", heatFileFacts(3, listOf(0.9, 0.5, 0.1), 0.5))
        assertEquals("3 blocks · best 80% · 1 ≥ 50% · 2 not scored", heatFileFacts(3, listOf(0.8), 0.5))
    }

    @Test fun `block description prefers score then failure then not scored`() {
        assertEquals("foo · lines 3-9 · 70%", heatBlockDescription("foo", 3..9, 0.7, "ignored"))
        assertEquals("foo · lines 3-9 · failed: boom", heatBlockDescription("foo", 3..9, null, "boom"))
        assertEquals("foo · lines 3-9 · not scored", heatBlockDescription("foo", 3..9, null, null))
    }

    @Test fun `block pick label names the kind and the lines`() {
        assertEquals("Function render · lines 10-30", heatBlockPickLabel("render", "function", 10..30))
        assertEquals("top-level code · lines 1-4", heatBlockPickLabel("top-level code", null, 1..4))
    }

    @Test fun `label stride thins the ruler as space shrinks`() {
        assertEquals(1, heatLabelStride(5, 400.0, 30))
        assertEquals(2, heatLabelStride(5, 100.0, 30))
        assertEquals(4, heatLabelStride(5, 40.0, 30))
        assertNull(heatLabelStride(5, 20.0, 30))
    }

    @Test fun `bar label sits inside wide bars and after short ones`() {
        assertEquals(14.0 to true, heatBarLabelX(10.0, 200.0, 100.0, 20, 4))
        assertEquals(34.0 to false, heatBarLabelX(10.0, 200.0, 30.0, 20, 4))
        assertNull(heatBarLabelX(10.0, 30.0, 20.0, 20, 4))
    }
}
