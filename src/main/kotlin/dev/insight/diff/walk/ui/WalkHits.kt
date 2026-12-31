package dev.insight.diff.walk.ui

import dev.insight.linkedtext.ReportLink
import dev.insight.review.WallLine
import java.awt.Rectangle
import java.awt.geom.Point2D
import kotlin.math.roundToInt

/** A painted region the pointer can act on, in canvas pixels. */
internal sealed interface WalkHit {
    val rect: Rectangle

    data class Card(
        val card: String,
        override val rect: Rectangle,
    ) : WalkHit

    data class Chip(
        val card: String,
        val group: WalkGroupKey,
        override val rect: Rectangle,
    ) : WalkHit

    data class More(
        val card: String,
        val group: WalkGroupKey,
        override val rect: Rectangle,
    ) : WalkHit

    data class OpenAll(
        val card: String,
        override val rect: Rectangle,
    ) : WalkHit

    data class StepMore(
        val step: String,
        override val rect: Rectangle,
    ) : WalkHit

    data class NoteLink(
        val step: String,
        val link: ReportLink,
        override val rect: Rectangle,
    ) : WalkHit

    /** Leads from a card back to a step showing it. */
    data class Step(
        val card: String,
        val step: String,
        override val rect: Rectangle,
    ) : WalkHit

    data class Status(
        val card: String,
        override val rect: Rectangle,
    ) : WalkHit

    /** Opens or folds the chat about a hunk card. */
    data class Chat(
        val card: String,
        override val rect: Rectangle,
    ) : WalkHit

    /** Toggles the file summary above a hunk card's diff. */
    data class Summary(
        val card: String,
        override val rect: Rectangle,
    ) : WalkHit

    /** Marks a hunk card's change, or every change of a note card's step, as viewed or not. */
    data class Viewed(
        val card: String,
        override val rect: Rectangle,
    ) : WalkHit

    /** Shows a hunk card whole, or capped again. */
    data class Expand(
        val card: String,
        override val rect: Rectangle,
    ) : WalkHit

    data class SummaryLink(
        val path: String,
        val link: ReportLink,
        override val rect: Rectangle,
    ) : WalkHit

    data class Row(
        val card: String,
        val line: WallLine,
        override val rect: Rectangle,
    ) : WalkHit

    data class Edge(
        val edge: WalkEdge,
        val points: List<Point2D.Double>,
        override val rect: Rectangle,
    ) : WalkHit
}

/** The regions of one paint, in the order they were painted: the later one lies on top and wins. */
internal class WalkHits {
    private val hits = mutableListOf<WalkHit>()

    operator fun plusAssign(hit: WalkHit) {
        hits.add(hit)
    }

    fun clear() = hits.clear()

    /** The topmost region at canvas point [p]; an arrow only where nothing else is, within [tolerance] of its line. */
    fun at(
        p: Point2D.Double,
        tolerance: Double,
    ): WalkHit? {
        val px = p.x.roundToInt()
        val py = p.y.roundToInt()
        hits.asReversed().firstOrNull { it !is WalkHit.Edge && it.rect.contains(px, py) }?.let { return it }
        return hits.asReversed().filterIsInstance<WalkHit.Edge>().firstOrNull { hit ->
            Rectangle(hit.rect).apply { grow(tolerance.toInt() + 1, tolerance.toInt() + 1) }.contains(px, py) &&
                walkDistanceToPolyline(hit.points, p) <= tolerance
        }
    }
}
