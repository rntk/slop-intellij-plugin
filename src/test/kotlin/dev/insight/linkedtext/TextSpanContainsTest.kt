package dev.insight.linkedtext

import org.junit.Assert.assertEquals
import org.junit.Test
import java.awt.Point
import java.awt.geom.Rectangle2D

class TextSpanContainsTest {
    /** A glyph's caret bounds: 10 high, at column [x] of the line whose top is [y]. */
    private fun at(
        x: Int,
        y: Int,
    ) = Rectangle2D.Double(x.toDouble(), y.toDouble(), 1.0, 10.0)

    private fun hits(
        start: Rectangle2D,
        end: Rectangle2D,
        vararg points: Point,
    ) = points.map { textSpanContains(start, end, it) }

    @Test fun `text on one line is hit only between its ends`() {
        assertEquals(
            listOf(true, true, false, false, false),
            hits(at(20, 0), at(60, 0), Point(20, 0), Point(60, 10), Point(19, 5), Point(61, 5), Point(40, 11)),
        )
    }

    @Test fun `wrapped text runs from its start to the line's edge and from the left edge to its end`() {
        val start = at(50, 0)
        val end = at(30, 20)

        assertEquals(listOf(true, false), hits(start, end, Point(90, 5), Point(40, 5)))
        assertEquals(listOf(true, true), hits(start, end, Point(2, 15), Point(95, 15)))
        assertEquals(listOf(true, false), hits(start, end, Point(10, 25), Point(31, 25)))
        assertEquals(listOf(false), hits(start, end, Point(10, 31)))
    }
}
