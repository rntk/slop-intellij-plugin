package dev.insight.review.ui

import dev.insight.review.TreeBoardNode
import dev.insight.review.TreeRailPlacement
import java.awt.Point

/** What a point on the Tree canvas is over. */
internal sealed interface TreeBoardTarget {
    /** A Topic or Group card; placeholders are never a target. */
    data class RailCard(
        val placement: TreeRailPlacement,
    ) : TreeBoardTarget

    data class SummaryLink(
        val hit: SummaryLinkHit,
    ) : TreeBoardTarget

    /** Anywhere on the row of [node], its buttons included. */
    sealed interface OnRow : TreeBoardTarget {
        val node: TreeBoardNode
    }

    data class RowAction(
        override val node: TreeBoardNode,
        val action: TreeRowAction,
    ) : OnRow

    data class FoldToggle(
        override val node: TreeBoardNode,
    ) : OnRow

    data class Row(
        override val node: TreeBoardNode,
    ) : OnRow

    data class Connection(
        val route: ConnectionRoute,
    ) : TreeBoardTarget

    data object Empty : TreeBoardTarget
}

/**
 * Resolves a canvas point to the one thing it is over: a rail card, else a summary link, else a row (its button, else
 * its fold toggle, else the row itself), else a connection.
 */
internal class TreeBoardHitTest(
    private val state: TreeBoardState,
    private val rail: TreeBoardRail?,
    private val geometry: TreeBoardGeometry,
    private val summaries: TreeBoardSummaries,
    private val connections: TreeBoardConnections,
) {
    fun targetAt(point: Point): TreeBoardTarget {
        val card = rail?.takeIf { state.isRailVisible }?.hitTest(point)?.takeUnless { it.card.placeholder }
        if (card != null) return TreeBoardTarget.RailCard(card)
        summaries.linkAt(point)?.let { return TreeBoardTarget.SummaryLink(it) }
        geometry.nodeAt(point.x, point.y)?.let { return rowTarget(it, point) }
        return connections.at(point)?.let(TreeBoardTarget::Connection) ?: TreeBoardTarget.Empty
    }

    private fun rowTarget(
        node: TreeBoardNode,
        point: Point,
    ): TreeBoardTarget.OnRow {
        geometry.actionAt(node, point)?.let { return TreeBoardTarget.RowAction(node, it) }
        if (node.collapsible && geometry.toggleScreenBounds(node).contains(point)) return TreeBoardTarget.FoldToggle(node)
        return TreeBoardTarget.Row(node)
    }
}
