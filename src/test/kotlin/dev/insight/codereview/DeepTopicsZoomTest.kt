package dev.insight.codereview

import org.junit.Assert.assertEquals
import org.junit.Test

class DeepTopicsZoomTest {
    @Test
    fun clampKeepsZoomWithinLimits() {
        assertEquals(DeepTopicsZoom.MIN, DeepTopicsZoom.clamp(0.0), 1e-9)
        assertEquals(DeepTopicsZoom.MAX, DeepTopicsZoom.clamp(100.0), 1e-9)
        assertEquals(1.5, DeepTopicsZoom.clamp(1.5), 1e-9)
    }
}
