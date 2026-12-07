package dev.insight.codereview

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DeepTopicsZoomTest {
    @Test
    fun documentsOpenZoomedOutWithinLimits() {
        assertEquals(0.25, DeepTopicsZoom.INITIAL, 1e-9)
        assertEquals(0.1, DeepTopicsZoom.MIN, 1e-9)
        assertTrue(DeepTopicsZoom.INITIAL in DeepTopicsZoom.MIN..DeepTopicsZoom.MAX)
    }

    @Test
    fun focusZoomIsFixedWithinLimits() {
        assertEquals(1.0, DeepTopicsZoom.FOCUS, 1e-9)
        assertTrue(DeepTopicsZoom.FOCUS in DeepTopicsZoom.MIN..DeepTopicsZoom.MAX)
    }

    @Test
    fun clampKeepsZoomWithinLimits() {
        assertEquals(DeepTopicsZoom.MIN, DeepTopicsZoom.clamp(0.0), 1e-9)
        assertEquals(DeepTopicsZoom.MAX, DeepTopicsZoom.clamp(100.0), 1e-9)
        assertEquals(1.5, DeepTopicsZoom.clamp(1.5), 1e-9)
    }
}
