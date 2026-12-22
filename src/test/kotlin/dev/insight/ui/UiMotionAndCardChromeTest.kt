package dev.insight.ui

import dev.insight.canvas.CanvasMotion
import dev.insight.canvas.CanvasPlacement
import dev.insight.review.ui.SummaryTreeMotion
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.awt.Color

class UiMotionAndCardChromeTest {
    @After
    fun resetReducedMotion() {
        UiMotion.reducedMotionOverride = null
    }

    @Test
    fun `lerpColor interpolates endpoints and clamps out of range progress`() {
        val from = Color(0, 0, 0, 0)
        val to = Color(100, 200, 50, 250)

        assertEquals(from, UiMotion.lerpColor(from, to, -0.5f))
        assertEquals(to, UiMotion.lerpColor(from, to, 1.5f))

        val mid = UiMotion.lerpColor(from, to, 0.5f)
        assertEquals(50, mid.red)
        assertEquals(100, mid.green)
        assertEquals(25, mid.blue)
        assertEquals(125, mid.alpha)
    }

    @Test
    fun `reduced motion snaps CanvasMotion and SummaryTreeMotion immediately`() {
        UiMotion.reducedMotionOverride = true

        val motion = CanvasMotion(durationNanos = 220_000_000L)
        val start = 1_000_000L
        motion.target("card", CanvasPlacement(100, 200), now = start, animate = true)

        assertEquals(CanvasPlacement(100, 200), motion.position("card", start))
        assertEquals(1f, motion.opacity("card", start), 0.0001f)
        assertFalse(motion.active(start))
        assertEquals(1.0, SummaryTreeMotion.ease(0.1), 0.0001)
    }

    @Test
    fun `emptyState sets accessible metadata`() {
        val empty = CardChrome.emptyState("Nothing here", "Select files to review.", "Pick files") {}
        assertEquals("Nothing here", empty.accessibleContext.accessibleName)
        assertTrue(empty.accessibleContext.accessibleDescription.contains("Select files"))
    }
}
