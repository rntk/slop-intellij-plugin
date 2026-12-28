package dev.insight.diff.walk.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.awt.Rectangle
import java.awt.geom.Point2D

class WalkHitsTest {
    private val card = WalkHit.Card("a", Rectangle(0, 0, 100, 100))
    private val chip = WalkHit.Status("a", Rectangle(10, 10, 20, 10))
    private val arrow =
        WalkHit.Edge(
            WalkEdge("a", "b", null),
            listOf(Point2D.Double(50.0, 50.0), Point2D.Double(200.0, 50.0)),
            Rectangle(44, 44, 162, 12),
        )

    private fun hits(vararg painted: WalkHit) = WalkHits().apply { painted.forEach { this += it } }

    @Test
    fun theRegionPaintedLastWins() {
        assertEquals(chip, hits(card, chip).at(Point2D.Double(15.0, 15.0), 5.0))
        assertEquals(card, hits(chip, card).at(Point2D.Double(15.0, 15.0), 5.0))
    }

    @Test
    fun anArrowIsHitOnlyWhereNoOtherRegionIs() {
        val hits = hits(card, arrow)
        assertEquals(card, hits.at(Point2D.Double(60.0, 50.0), 5.0))
        assertEquals(arrow, hits.at(Point2D.Double(150.0, 54.0), 5.0))
        assertNull(hits.at(Point2D.Double(150.0, 56.0), 5.0))
    }

    @Test
    fun clearingForgetsEveryRegion() {
        val hits = hits(card)
        hits.clear()
        assertNull(hits.at(Point2D.Double(15.0, 15.0), 5.0))
    }
}
