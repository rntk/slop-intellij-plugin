package dev.insight.diff.walk.ui

import org.junit.Assert.assertEquals
import org.junit.Test
import java.awt.geom.Point2D

class WalkGeometryTest {
    private fun pt(
        x: Double,
        y: Double,
    ) = Point2D.Double(x, y)

    @Test
    fun `bezier starts and ends at its anchors and is symmetric in the middle`() {
        val p0 = pt(0.0, 0.0)
        val p3 = pt(10.0, 10.0)
        val start = walkBezier(p0, pt(0.0, 5.0), pt(10.0, 5.0), p3, 0.0)
        val end = walkBezier(p0, pt(0.0, 5.0), pt(10.0, 5.0), p3, 1.0)
        val mid = walkBezier(p0, pt(0.0, 5.0), pt(10.0, 5.0), p3, 0.5)
        assertEquals(0.0, start.x, 1e-9)
        assertEquals(10.0, end.y, 1e-9)
        assertEquals(5.0, mid.x, 1e-9)
        assertEquals(5.0, mid.y, 1e-9)
    }

    @Test
    fun `distance to a polyline uses the nearest segment`() {
        val line = listOf(pt(0.0, 0.0), pt(10.0, 0.0), pt(10.0, 10.0))
        assertEquals(3.0, walkDistanceToPolyline(line, pt(5.0, 3.0)), 1e-9)
        assertEquals(2.0, walkDistanceToPolyline(line, pt(12.0, 5.0)), 1e-9)
        assertEquals(Double.MAX_VALUE, walkDistanceToPolyline(listOf(pt(0.0, 0.0)), pt(1.0, 1.0)), 0.0)
        assertEquals(Double.MAX_VALUE, walkDistanceToPolyline(emptyList(), pt(1.0, 1.0)), 0.0)
    }

    private val width = { s: String -> s.length }

    @Test
    fun `text is cut with an ellipsis only when it does not fit`() {
        assertEquals("hello", walkFitEnd("hello", 5, width))
        assertEquals("hel…", walkFitEnd("hello world", 4, width))
        assertEquals("…", walkFitEnd("hello", 0, width))
        assertEquals("src/main", walkFitStart("src/main", 8, width))
        assertEquals("…main", walkFitStart("src/main", 5, width))
        assertEquals("…", walkFitStart("src/main", 0, width))
    }

    @Test
    fun `stepping wraps around the cards`() {
        assertEquals(0, walkNextCardIndex(-1, 4, forward = true))
        assertEquals(3, walkNextCardIndex(-1, 4, forward = false))
        assertEquals(1, walkNextCardIndex(0, 4, forward = true))
        assertEquals(0, walkNextCardIndex(3, 4, forward = true))
        assertEquals(3, walkNextCardIndex(0, 4, forward = false))
        assertEquals(1, walkNextCardIndex(2, 4, forward = false))
    }

    @Test
    fun `fit zoom is limited by the tighter axis, 100 percent and the bounds`() {
        assertEquals(0.5, walkFitZoom(1000.0, 200.0, 540, 400, 20, 0.15, 2.5), 1e-9)
        assertEquals(1.0, walkFitZoom(100.0, 100.0, 800, 600, 20, 0.15, 2.5), 1e-9)
        assertEquals(0.15, walkFitZoom(100000.0, 100.0, 800, 600, 20, 0.15, 2.5), 1e-9)
    }

    @Test
    fun `a page moves the visible extent less a step but at least a step`() {
        assertEquals(150.0, walkPageDistance(200, 1.0, 50.0), 1e-9)
        assertEquals(50.0, walkPageDistance(40, 1.0, 50.0), 1e-9)
        assertEquals(350.0, walkPageDistance(200, 0.5, 50.0), 1e-9)
    }
}
