package dev.insight.review.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.awt.Point
import java.awt.Rectangle

class TreeBoardSummaryFloatTest {
    @Test
    fun `a placed card is capped to the view and kept inside its margin`() {
        assertEquals(
            Rectangle(290, 10, 100, 280),
            placedSummaryBounds(Point(900, -5), 100, 500, viewWidth = 400, viewHeight = 300, margin = 10, minHeight = 60),
        )
    }

    @Test
    fun `an anchored card ends at the right edge and follows its visible anchor`() {
        fun bounds(anchorTop: Double) =
            anchoredSummaryBounds(anchorTop to anchorTop + 20, right = 250.0, 100, 80, viewHeight = 300, margin = 10, minHeight = 60)

        assertEquals(Rectangle(150, 40, 100, 80), bounds(40.0))
        assertEquals(Rectangle(150, 210, 100, 80), bounds(280.0))
        assertNull(bounds(300.0))
    }
}
