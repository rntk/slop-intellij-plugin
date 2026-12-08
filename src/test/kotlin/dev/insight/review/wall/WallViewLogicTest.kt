package dev.insight.review.wall

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.awt.Dimension
import java.awt.Point

class WallViewLogicTest {
    @Test fun `unviewed switch text follows the filter`() {
        assertEquals("Only unviewed" to "Show only unviewed files on the wall", wallUnviewedLink(false))
        assertEquals("Show viewed" to "Show viewed files on the wall again", wallUnviewedLink(true))
    }

    @Test fun `mark all switch undoes the marks when everything is viewed`() {
        assertEquals("Mark all viewed", wallMarkAllViewedLink(false).first)
        assertEquals("Mark all unviewed", wallMarkAllViewedLink(true).first)
        assertTrue(wallMarkAllViewedLink(true).second.endsWith("as unviewed"))
        assertTrue(wallMarkAllViewedLink(false).second.endsWith("as viewed"))
    }

    @Test fun `all viewed needs paths and every one viewed`() {
        assertFalse(wallAllViewed(emptyList()) { true })
        assertTrue(wallAllViewed(listOf("a", "b")) { true })
        assertFalse(wallAllViewed(listOf("a", "b")) { it == "a" })
    }

    @Test fun `scroll clamps into the scrollable range`() {
        assertEquals(Point(0, 0), wallClampScroll(-5, -5, 1000, 800, 400, 300))
        assertEquals(Point(600, 500), wallClampScroll(900, 900, 1000, 800, 400, 300))
        assertEquals(Point(10, 20), wallClampScroll(10, 20, 1000, 800, 400, 300))
        assertEquals(Point(0, 0), wallClampScroll(50, 50, 100, 100, 400, 300))
    }

    @Test fun `compact size prefers available room and the wider width`() {
        assertNull(wallCompactViewportSize(null, null))
        assertEquals(Dimension(500, 200), wallCompactViewportSize(Dimension(300, 200), Dimension(500, 400)))
        assertEquals(Dimension(500, 400), wallCompactViewportSize(null, Dimension(500, 400)))
        assertEquals(Dimension(300, 200), wallCompactViewportSize(Dimension(300, 200), null))
        assertNull(wallCompactViewportSize(null, Dimension(500, 0)))
    }
}
