package dev.insight.review.wall

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.awt.Dimension
import java.awt.Point

class WallCardLayoutTest {
    private val room = Dimension(230, 0)
    private val layout = WallCardLayout()

    /** Packs a, b and c, each 100 wide, into two columns with a gap of 10. */
    private fun packThree(
        heights: List<Int> = listOf(50, 30, 40),
        keepColumns: Boolean = false,
    ) = layout.pack(listOf("a", "b", "c"), heights, 100, room, 10, keepColumns)

    @Test
    fun aPackRunsOncePerRoomUntilItIsInvalidated() {
        assertTrue(layout.beginPack(room))
        assertFalse(layout.beginPack(Dimension(room)))
        assertTrue(layout.beginPack(Dimension(500, 0)))
        layout.invalidate()
        assertTrue(layout.beginPack(Dimension(500, 0)))
    }

    @Test
    fun keptColumnsOnlyMakeWayForCardsAbove() {
        packThree()
        assertEquals(Point(10, 10), layout.position("a"))
        assertEquals(Point(120, 10), layout.position("b"))
        assertEquals(Point(120, 50), layout.position("c"))

        // b grows by 25; a fresh pack would now put c under a.
        packThree(listOf(50, 55, 40), keepColumns = true)
        assertEquals(Point(120, 75), layout.position("c"))
        assertEquals(Point(10, 10), layout.position("a"))
        packThree(listOf(50, 55, 40))
        assertEquals(Point(10, 70), layout.position("c"))
    }

    @Test
    fun aFoldingCardLeavesLessOfItsGapInTheStack() {
        layout.stack(listOf("a", "b", "c"), listOf(50, 20, 40), 300, 10) { if (it == "b") 0.5 else 1.0 }
        assertEquals(Point(10, 70), layout.position("b"))
        assertEquals(WallRect(10, 95, 300, 40), layout.rects["c"])
    }

    @Test
    fun draggingACardArrangesTheWall() {
        packThree()
        layout.move("a", Point(400, 5), Dimension(1, 1))
        assertTrue(layout.arranged && layout.keepsSlots)
        assertEquals("The measured size stays", WallRect(400, 5, 100, 50), layout.rects["a"])
        layout.move("new", Point(1, 2), Dimension(30, 40))
        assertEquals(WallRect(1, 2, 30, 40), layout.rects["new"])
    }

    @Test
    fun freezingCanBeUndone() {
        layout.hold(100)
        val undo = layout.freeze(120)
        assertTrue(layout.arranged)
        assertEquals(120, layout.cardWidth)
        undo()
        assertFalse(layout.arranged)
        assertEquals(100, layout.cardWidth)
        assertTrue(layout.keepsSlots)
    }

    @Test
    fun releasingAHoldForgetsHiddenCardsUnlessArranged() {
        packThree()
        layout.beginPack(room)
        layout.release { error("Nothing is held") }
        assertFalse(layout.beginPack(room))

        layout.hold(100)
        layout.release { setOf("a") }
        assertTrue("a" in layout)
        assertFalse("b" in layout)
        assertTrue("The rest is packed again", layout.beginPack(room))

        layout.hold(100)
        layout.move("b", Point(), Dimension(1, 1))
        layout.release { error("An arranged wall keeps every place") }
        assertNull(layout.cardWidth)
        assertTrue("b" in layout)
    }

    @Test
    fun aModeFindsItsPlacesAgain() {
        packThree()
        layout.freeze(100)
        val saved = layout.save()
        layout.restore(null)
        assertTrue(layout.isEmpty)
        assertFalse(layout.arranged)
        assertNull(layout.cardWidth)

        layout.restore(saved)
        assertTrue(layout.arranged)
        assertEquals(100, layout.cardWidth)
        assertEquals(Point(120, 50), layout.position("c"))
        assertEquals(WallRect(120, 50, 100, 40), layout.rects["c"])
    }
}
