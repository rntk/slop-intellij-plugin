package dev.insight.review.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AtomRowTransitionsTest {
    private val rows = AtomRowTransitions(holdMs = 700, collapseMs = 180, expandMs = 220)

    @Test
    fun `untracked rows are shown`() {
        assertEquals(1.0, rows.shown("a"), 0.0)
        assertEquals(1.0, rows.alpha("a"), 0.0)
        assertFalse(rows.active)
    }

    @Test
    fun `a marked row waits, then folds away`() {
        rows.hide("a", now = 0)
        assertTrue(rows.pending("a"))
        assertTrue(rows.step(500))
        assertEquals(1.0, rows.shown("a"), 0.0)
        assertFalse(rows.moving)

        rows.step(700)
        assertTrue(rows.moving)
        rows.step(790)
        val halfway = rows.shown("a")
        assertTrue("$halfway", halfway in 0.1..0.9)
        assertTrue(rows.alpha("a") < halfway)

        assertFalse(rows.step(880))
        assertTrue(rows.gone("a"))
        assertEquals(0.0, rows.shown("a"), 0.0)
        assertEquals(setOf("a"), rows.goneKeys)
    }

    @Test
    fun `every mark restarts the shared wait so ticking down a list moves nothing`() {
        rows.hide("a", now = 0)
        rows.step(600)
        rows.hide("b", now = 600)
        rows.step(1000)
        assertTrue(rows.pending("a"))
        assertTrue(rows.pending("b"))
        rows.step(1300)
        assertTrue(rows.moving("a"))
        assertTrue(rows.moving("b"))
    }

    @Test
    fun `taking a mark back while it waits keeps the row in place`() {
        rows.hide("a", now = 0)
        rows.show("a", now = 300)
        assertFalse(rows.active)
        rows.step(2000)
        assertEquals(1.0, rows.shown("a"), 0.0)
    }

    @Test
    fun `a filter folds rows at once and a gone row unfolds from nothing`() {
        rows.hide("a", now = 0, hold = false)
        rows.step(90)
        assertTrue(rows.shown("a") < 1.0)
        rows.step(180)
        assertTrue(rows.gone("a"))

        rows.startGone("b")
        rows.show("b", now = 1000)
        rows.step(1110)
        assertTrue(rows.shown("b") in 0.5..1.0)
        assertFalse(rows.step(1220))
        assertEquals(1.0, rows.shown("b"), 0.0)
        assertEquals(1.0, rows.alpha("b"), 0.0)
    }

    @Test
    fun `finish ends every wait and move`() {
        rows.hide("a", now = 0)
        rows.startGone("b")
        rows.show("b", now = 0)
        rows.finish()
        assertTrue(rows.gone("a"))
        assertEquals(1.0, rows.shown("b"), 0.0)
        assertFalse(rows.active)
    }

    @Test
    fun `easing starts and ends at rest`() {
        assertEquals(0.0, AtomRowTransitions.easeInOut(0.0), 1e-9)
        assertEquals(1.0, AtomRowTransitions.easeInOut(1.0), 1e-9)
        assertEquals(0.5, AtomRowTransitions.easeInOut(0.5), 1e-9)
        assertEquals(1.0, AtomRowTransitions.easeOut(1.0), 1e-9)
    }
}
