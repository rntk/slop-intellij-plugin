package dev.insight.review.ui

import dev.insight.review.PreviewPlacement
import dev.insight.review.PreviewSide
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.awt.Rectangle

class TreeBoardPreviewPointerTest {
    private fun shape(
        side: PreviewSide,
        centerY: Double,
    ) = previewPointerShape(PreviewPlacement(100, 50, 200, 100, side), centerY, size = 7.0, inset = 4)

    @Test
    fun `the notch points out of the edge facing the tree`() {
        assertEquals(Rectangle(93, 93, 7, 14), shape(PreviewSide.RIGHT, 100.0)?.bounds)
        assertEquals(Rectangle(300, 93, 7, 14), shape(PreviewSide.LEFT, 100.0)?.bounds)
    }

    @Test
    fun `a row beyond the window has no notch`() {
        assertNull(shape(PreviewSide.RIGHT, 55.0))
        assertNull(shape(PreviewSide.RIGHT, 145.0))
    }
}
