package dev.insight.canvas

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CanvasViewMathTest {
    @Test fun `zoom is clamped and labelled in percent`() {
        assertEquals(CANVAS_MIN_ZOOM, clampCanvasZoom(0.0), 0.0)
        assertEquals(CANVAS_MAX_ZOOM, clampCanvasZoom(10.0), 0.0)
        assertEquals(1.0, clampCanvasZoom(1.0), 0.0)
        assertEquals("100%", canvasZoomLabel(1.0))
        assertEquals("5%", canvasZoomLabel(CANVAS_MIN_ZOOM))
        assertEquals("125%", canvasZoomLabel(1.25))
    }

    @Test fun `wheel zoom grows when rotating away and shrinks toward the user`() {
        assertEquals(1.15, wheelZoomTarget(1.0, -1.0), 1e-9)
        assertEquals(1 / 1.15, wheelZoomTarget(1.0, 1.0), 1e-9)
        assertEquals(1.0, wheelZoomTarget(1.0, 0.0), 0.0)
        assertEquals(CANVAS_MAX_ZOOM, wheelZoomTarget(2.9, -5.0), 0.0)
        assertEquals(CANVAS_MIN_ZOOM, wheelZoomTarget(0.06, 5.0), 0.0)
    }

    @Test fun `zoom steps snap to one hundred percent when crossing it`() {
        assertEquals(1.0, zoomStepTarget(0.9, 1.2), 0.0)
        assertEquals(1.0, zoomStepTarget(1.1, 1 / 1.2), 0.0)
        assertEquals(1.2, zoomStepTarget(1.0, 1.2), 1e-9)
        assertEquals(0.5, zoomStepTarget(0.25, 2.0), 1e-9)
        assertEquals(CANVAS_MAX_ZOOM, zoomStepTarget(2.9, 1.2), 0.0)
    }

    @Test fun `wheel pushes past the edge only when moving outward`() {
        // A 100x100 view at (0, 0) of 300x300 content.
        assertTrue(wheelPushesPastEdge(false, -1.0, 0, 0, 100, 100, 300, 300))
        assertFalse(wheelPushesPastEdge(false, 1.0, 0, 0, 100, 100, 300, 300))
        assertTrue(wheelPushesPastEdge(false, 1.0, 0, 200, 100, 100, 300, 300))
        assertTrue(wheelPushesPastEdge(true, 1.0, 200, 0, 100, 100, 300, 300))
        assertFalse(wheelPushesPastEdge(true, 1.0, 50, 0, 100, 100, 300, 300))
        assertTrue(wheelPushesPastEdge(true, -1.0, 0, 50, 100, 100, 300, 300))
        assertFalse(wheelPushesPastEdge(true, 0.0, 0, 0, 100, 100, 300, 300))
    }

    @Test fun `edge delta scales with the scroll amount and is at least one unit`() {
        assertEquals(72, wheelEdgeDelta(1.0, 3, 24))
        assertEquals(24, wheelEdgeDelta(1.0, 0, 24))
        assertEquals(-12, wheelEdgeDelta(-0.5, 1, 24))
    }

    @Test fun `growth covers the missing part plus margin or extent`() {
        assertEquals(0L, canvasGrowth(0, 800, 512))
        assertEquals(0L, canvasGrowth(10, 800, 512))
        assertEquals(10L + 800, canvasGrowth(-10, 800, 512))
        assertEquals(10L + 512, canvasGrowth(-10, 100, 512))
        assertEquals((Int.MAX_VALUE / 4).toLong(), canvasGrowth(-Long.MAX_VALUE / 2, 100, 512))
    }

    @Test fun `scroll offsets stay within what an Int view can show`() {
        assertEquals(0L, clampCanvasScroll(-5, 100))
        assertEquals(50L, clampCanvasScroll(50, 100))
        assertEquals((Int.MAX_VALUE - 100).toLong(), clampCanvasScroll(Long.MAX_VALUE, 100))
    }

    @Test fun `trail shares the row with the controls when there is room`() {
        assertEquals(CanvasTrailLayout(true, 300), canvasTrailLayout(1000, 200, 300, 6, 220))
        assertEquals(CanvasTrailLayout(true, 782), canvasTrailLayout(1000, 200, 900, 6, 220))
    }

    @Test fun `trail drops below the controls when narrow`() {
        assertEquals(CanvasTrailLayout(false, 288), canvasTrailLayout(300, 200, 900, 6, 220))
        assertEquals(CanvasTrailLayout(false, 0), canvasTrailLayout(10, 200, 900, 6, 220))
    }

    @Test fun `following a card zooms in to readable but never out`() {
        assertEquals(1.0, canvasCardFocusZoom(0.2), 0.0)
        assertEquals(1.0, canvasCardFocusZoom(1.0), 0.0)
        assertEquals(1.7, canvasCardFocusZoom(1.7), 0.0)
        assertEquals(CANVAS_MAX_ZOOM, canvasCardFocusZoom(9.0), 0.0)
    }

    @Test fun `canvasWheelDelta handles zero, whole and small fractional turns`() {
        assertEquals(0, canvasWheelDelta(0.0, 20))
        assertEquals(60, canvasWheelDelta(1.0, 20))
        assertEquals(-60, canvasWheelDelta(-1.0, 20))
        assertEquals(1, canvasWheelDelta(0.005, 20))
        assertEquals(-1, canvasWheelDelta(-0.005, 20))
    }

    @Test
    fun `scrolling keys step past the canvas edges while Home and End stop at them`() {
        assertEquals(40L, canvasScrollTarget(at = 40, delta = 0, max = 100, edge = true))
        assertEquals(100L, canvasScrollTarget(at = 40, delta = 7, max = 100, edge = true))
        assertEquals(0L, canvasScrollTarget(at = 40, delta = -7, max = 100, edge = true))
        assertEquals(-32L, canvasScrollTarget(at = 40, delta = -72, max = 100, edge = false))
        assertEquals(Int.MAX_VALUE + 40L, canvasScrollTarget(at = 40, delta = Int.MAX_VALUE, max = 100, edge = false))
    }

    @Test
    fun `the view moves as little as it can to show a target`() {
        assertEquals(100, canvasNearestScroll(start = 120, length = 50, viewStart = 100, viewLength = 200))
        assertEquals("Before the view", 40, canvasNearestScroll(start = 40, length = 50, viewStart = 100, viewLength = 200))
        assertEquals("Past its end", 170, canvasNearestScroll(start = 320, length = 50, viewStart = 100, viewLength = 200))
    }
}
