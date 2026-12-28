package dev.insight.review.ui

/** What an arrow key does to the keyboard-active part. */
internal sealed interface SummaryTreeMove {
    /** Moves the frame to the part [key]. */
    data class Frame(
        val key: String,
    ) : SummaryTreeMove

    /** Folds or unfolds [part]. */
    data class Toggle(
        val part: SummaryTreePart,
    ) : SummaryTreeMove
}

/** Where the keyboard goes from the [active] part of [layout]; null results leave the frame where it is. */
internal class SummaryTreeCursor(
    private val layout: SummaryTreeLayout,
    private val active: String?,
) {
    /** The active part, while it is shown. */
    val part: SummaryTreePart? get() = layout.parts.firstOrNull { it.node.key == active }

    /** The part [step] parts along the reading order; null past either end. */
    fun step(step: Int): String? {
        val index = layout.parts.indexOfFirst { it.node.key == active }
        val next = if (index < 0) 0 else index + step
        return layout.parts
            .getOrNull(next)
            ?.node
            ?.key
    }

    /** The nearest shown part above or below at the same depth, across branches. */
    fun vertical(direction: Int): String? {
        val current =
            part ?: return layout.parts
                .firstOrNull()
                ?.node
                ?.key
        val y = layout.targets[current.node.key]?.centerY ?: return null
        return layout.parts
            .filter { it.depth == current.depth && it !== current }
            .mapNotNull { other -> layout.targets[other.node.key]?.let { other to (it.centerY - y) * direction } }
            .filter { it.second > 0 }
            .minByOrNull { it.second }
            ?.first
            ?.node
            ?.key
    }

    /** Folds an unfolded part, or moves the frame to its parent. */
    fun left(): SummaryTreeMove? {
        val current = part ?: return null
        if (current.node.expandable && !current.folded) return SummaryTreeMove.Toggle(current)
        return layout.parents[current.node.key]?.let(SummaryTreeMove::Frame)
    }

    /** Unfolds a folded part, or moves the frame to its first child. */
    fun right(): SummaryTreeMove? {
        val current = part ?: return null
        if (current.node.expandable && current.folded) return SummaryTreeMove.Toggle(current)
        return layout.parts
            .firstOrNull { layout.parents[it.node.key] == current.node.key }
            ?.let { SummaryTreeMove.Frame(it.node.key) }
    }
}
