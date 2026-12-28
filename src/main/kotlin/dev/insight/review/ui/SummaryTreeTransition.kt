package dev.insight.review.ui

import java.awt.Dimension
import java.awt.Point
import java.awt.Rectangle

/** A branch from a part to one of its children, drawn between their currently shown positions. */
internal data class SummaryTreeEdge(
    val parent: String,
    val child: String,
    val alpha: Double = 1.0,
)

/** The branches of a layout at rest. */
internal fun SummaryTreeLayout.edges(): List<SummaryTreeEdge> = branches.map { SummaryTreeEdge(it.first, it.second) }

/** A part that is leaving: it glides toward the part that absorbs it while fading out. */
internal data class LeavingSummaryPart(
    val key: String,
    val from: Point,
    val to: Point,
)

/** What the reader sees when a transition starts, mid-transition of an earlier one included. */
internal class SummaryTreeView(
    val shown: Map<String, Rectangle>,
    val view: Rectangle,
    val extent: Dimension,
)

/** How the tree gets from what is shown to the layout [next]; the panel applies it frame by frame. */
internal class SummaryTreeTransition(
    private val next: SummaryTreeLayout,
    /** Where each part of [next] starts. */
    val from: Map<String, Point>,
    val leaving: List<LeavingSummaryPart>,
    val appearing: Set<String>,
    private val branches: List<SummaryTreeEdge>,
    private val extent: Pair<Dimension, Dimension>,
    /** The part the viewport follows, unless it scrolls along [reveal]. */
    private val anchor: String?,
    private val anchorOffset: Point,
    private val reveal: Pair<Point, Point>?,
) {
    /** The branches at [t]; the ones that are not in both layouts fade in or out. */
    fun edgesAt(t: Double): List<SummaryTreeEdge> =
        branches.map { edge ->
            if (edge.alpha == 1.0) edge else SummaryTreeEdge(edge.parent, edge.child, if (edge.child in next.targets) t else 1 - t)
        }

    fun extentAt(t: Double): Dimension = SummaryTreeMotion.lerp(extent.first, extent.second, t)

    /** The viewport position at [t], when the parts are at [shown]; null leaves the viewport alone. */
    fun viewAt(
        t: Double,
        shown: Map<String, Rectangle>,
        port: Dimension,
    ): Point? =
        reveal?.let { SummaryTreeMotion.lerp(it.first, it.second, t) }
            ?: anchor?.let { key ->
                shown[key]?.let { SummaryTreeMotion.followAnchor(it.location, anchorOffset, extentAt(t), port) }
            }
}

/**
 * Plans the transition from [before] to [next], whose canvas takes [extent]; null when nothing would move. [removable] are the
 * shown parts that can still be drawn while they leave. [reveal] is the scroll from and to, by default the viewport follows a part.
 */
internal fun summaryTreeTransition(
    before: SummaryTreeView,
    removable: Set<String>,
    previous: SummaryTreeLayout,
    next: SummaryTreeLayout,
    extent: Dimension,
    reveal: Pair<Point, Point>?,
): SummaryTreeTransition? {
    val targets = next.targets
    val stays = targets.keys.filter { it in before.shown }.toSet()
    val leaving = before.shown.keys.filter { it !in targets && it in removable }
    val appearing = targets.keys - stays
    if (appearing.isEmpty() &&
        leaving.isEmpty() &&
        stays.all { before.shown[it]!!.location == targets[it]!!.location } &&
        before.extent == extent &&
        (reveal == null || reveal.first == reveal.second)
    ) {
        return null
    }
    val anchor = if (reveal == null) SummaryTreeMotion.pickAnchor(before.shown, stays, before.view) else null
    val offset = anchor?.let { Point(before.shown[it]!!.x - before.view.x, before.shown[it]!!.y - before.view.y) } ?: Point()
    val from =
        targets.mapValues { (key, rect) ->
            before.shown[key]?.location ?: SummaryTreeMotion.origin(key, rect.location, next.parents, before.shown)
        }
    val gone =
        leaving.map { key ->
            val here = before.shown[key]!!.location
            LeavingSummaryPart(key, here, SummaryTreeMotion.destination(key, here, previous.parents, targets))
        }
    val staying = previous.branches.toSet()
    val fading = previous.branches.filter { it.second !in targets }.map { SummaryTreeEdge(it.first, it.second, 0.0) }
    val branches = next.branches.map { SummaryTreeEdge(it.first, it.second, if (it in staying) 1.0 else 0.0) } + fading
    return SummaryTreeTransition(next, from, gone, appearing, branches, before.extent to Dimension(extent), anchor, offset, reveal)
}
