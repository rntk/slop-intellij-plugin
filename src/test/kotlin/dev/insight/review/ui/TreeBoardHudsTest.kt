package dev.insight.review.ui

import org.junit.Assert.assertEquals
import org.junit.Test
import java.awt.Dimension
import java.awt.Rectangle

class TreeBoardHudsTest {
    private fun place(preview: Rectangle?) = zoomHudPlacement(400, 300, Dimension(100, 20), preview, margin = 10, gap = 8)

    @Test
    fun zoomHudSitsInTheBottomRightCorner() {
        assertEquals(ZoomHudPlacement(290, 270, onTop = false), place(null))
        assertEquals(ZoomHudPlacement(290, 270, onTop = false), place(Rectangle(200, 10, 190, 200)))
    }

    @Test
    fun zoomHudMovesLeftOfThePreviewThenAboveIt() {
        assertEquals(ZoomHudPlacement(92, 270, onTop = false), place(Rectangle(200, 10, 190, 280)))
        assertEquals(ZoomHudPlacement(290, 72, onTop = false), place(Rectangle(10, 100, 380, 190)))
    }

    @Test
    fun zoomHudCoversAPreviewThatFillsTheCanvas() {
        assertEquals(ZoomHudPlacement(290, 270, onTop = true), place(Rectangle(10, 10, 380, 280)))
    }
}
