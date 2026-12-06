package dev.insight.review.wall

import dev.insight.review.wall.WallHeaderControl.Kind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.awt.Point
import java.awt.Rectangle

class WallHeaderLayoutTest {
    /** Every character is 10 wide in the title font and 5 wide in the switches' font. */
    private fun layout(
        controls: List<Pair<Kind, String>>,
        stats: String = "+1 -2",
        width: Float = 400f,
        top: Int = 0,
    ) = wallHeaderLayout(
        title = "src/A.kt",
        stats = stats,
        controls = controls,
        menu = "...",
        pad = 8f,
        width = width,
        top = top,
        height = 20,
        titleWidth = { it.length * 10f },
        controlWidth = { it.length * 5f },
        slack = 2,
        menuPadding = 4,
    )

    @Test
    fun placesTitleStatsAndSwitchesLeftToRightAndTheMenuAtTheRightEnd() {
        val header = layout(listOf(Kind.COMPACT to "Compact", Kind.SUMMARY to "Summary", Kind.VIEWED to "Viewed"))
        assertEquals(8f, header.folderX)
        assertEquals(48f, header.nameX)
        assertEquals(108f, header.statsX!!)
        // Stats end at 158, then two title spaces.
        assertEquals(Rectangle(176, 0, 39, 20), header.bounds(Kind.COMPACT))
        assertEquals(Rectangle(221, 0, 39, 20), header.bounds(Kind.SUMMARY))
        assertEquals(Rectangle(266, 0, 34, 20), header.bounds(Kind.VIEWED))
        assertEquals(Rectangle(369, 0, 23, 20), header.bounds(Kind.MENU))
        assertEquals(373f, header.control(Kind.MENU)!!.textX)
        assertEquals(369f, header.right)
    }

    @Test
    fun hitTestingFindsTheSwitchUnderThePointAtTheStickyTop() {
        val header = layout(listOf(Kind.SUMMARY to "Summary"), stats = "", top = 50)
        val summary = header.bounds(Kind.SUMMARY)!!
        assertEquals(50, summary.y)
        assertEquals(Kind.SUMMARY, header.controlAt(Point(summary.centerX.toInt(), summary.centerY.toInt()))?.kind)
        assertNull(header.controlAt(Point(summary.centerX.toInt(), 10)))
        assertNull(header.statsX)
    }

    @Test
    fun dropsTheMenuWhenTheSwitchesLeaveNoRoomForIt() {
        val header = layout(listOf(Kind.COMPACT to "Compact"), width = 200f)
        assertNull(header.bounds(Kind.MENU))
        assertEquals(192f, header.right)
    }
}
