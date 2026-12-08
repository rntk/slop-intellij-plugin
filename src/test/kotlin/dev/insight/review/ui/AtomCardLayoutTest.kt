package dev.insight.review.ui

import dev.insight.review.followingTop
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AtomCardLayoutTest {
    private fun span(
        columnLeft: Int = 400,
        columnWidth: Int = 600,
        wanted: Int = 600,
        chosen: Int? = null,
    ) = atomCardSpan(columnLeft, columnWidth, viewWidth = 2000, wanted = wanted, chosen = chosen, margin = 10, minWidth = 360)

    @Test
    fun `a card fills its column when its code fits`() {
        assertEquals(AtomCardSpan(400, 600), span(wanted = 300))
    }

    @Test
    fun `a wide card grows left into free space and keeps its right edge beside the document`() {
        assertEquals(AtomCardSpan(200, 800), span(wanted = 800))
        // It stops at the view's margin rather than covering the document.
        assertEquals(AtomCardSpan(10, 990), span(wanted = 1400))
    }

    @Test
    fun `without free space a card keeps its column rather than covering the document`() {
        assertEquals(AtomCardSpan(-100, 600), span(columnLeft = -100, wanted = 1400))
    }

    @Test
    fun `a dragged width is honored, reaching over the document when it must`() {
        assertEquals(AtomCardSpan(100, 900), span(chosen = 900, wanted = 300))
        val over = span(chosen = 1500)
        assertEquals(10, over.x)
        assertEquals(1500, over.width)
        assertEquals(360, span(chosen = 100).width)
        assertEquals(1980, span(chosen = 5000).width)
    }

    @Test
    fun `cards use the view's height but its margins`() {
        assertEquals(780, atomCardMaxHeight(800, 10, 120))
        assertEquals(120, atomCardMaxHeight(100, 10, 120))
    }

    @Test
    fun `a short card follows its sentence and a tall one opens near the top, still beside it`() {
        assertEquals(500, followingTop(viewHeight = 1000, anchorTop = 500, anchorBottom = 540, height = 200, margin = 10))
        val tall = followingTop(viewHeight = 1000, anchorTop = 500, anchorBottom = 540, height = 900, margin = 10)
        assertTrue("a tall card opens at $tall", tall <= 100)
        assertTrue(tall + 900 >= 540)
        assertEquals(10, followingTop(viewHeight = 1000, anchorTop = 500, anchorBottom = 540, height = 980, margin = 10))
    }
}
