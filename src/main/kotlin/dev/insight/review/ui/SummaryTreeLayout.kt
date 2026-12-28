package dev.insight.review.ui

import java.awt.Dimension
import java.awt.Point
import java.awt.Rectangle

/** A shown part of the claim tree; a folded one hides its children, or its viewer when it is a file leaf. */
internal class SummaryTreePart(
    val node: SummaryLinkNode,
    val folded: Boolean,
    val depth: Int,
)

/** The size an opened file's viewer takes, and where the reader moved it to; one beside its leaf has no [moved] point. */
internal class SummaryTreeViewerSize(
    val size: Dimension,
    val moved: Point?,
)

/** The gaps of a layout, already zoomed. */
internal class SummaryTreeSpacing(
    val edge: Int,
    /** Between a part and its children, or its viewer. */
    val column: Int,
    /** Between sibling parts. */
    val gap: Int,
)

/** One layout's parts: where each ends up and its parent, which is what a transition to the next layout is built from. */
internal class SummaryTreeLayout(
    /** In reading order: a part, then what is beneath it. */
    val parts: List<SummaryTreePart> = emptyList(),
    /** Each part's bounds, children before their parent; the parts are painted in this order. */
    val targets: Map<String, Rectangle> = emptyMap(),
    val parents: Map<String, String?> = emptyMap(),
    val branches: List<Pair<String, String>> = emptyList(),
    /** The bounds of each opened file's viewer. */
    val viewers: Map<String, Rectangle> = emptyMap(),
    /** The right and bottom edge of the parts and their viewers. */
    val extent: Dimension = Dimension(),
)

/**
 * Places the parts of [root] in columns by depth, each centered beside its unfolded children. [measure] sizes a part, called in
 * reading order; [viewer] sizes the viewer of an opened file leaf and is null for every other part.
 */
internal fun summaryTreeLayout(
    root: SummaryLinkNode,
    spacing: SummaryTreeSpacing,
    folded: (node: SummaryLinkNode, depth: Int) -> Boolean,
    measure: (SummaryTreePart) -> Dimension,
    viewer: (SummaryTreePart) -> SummaryTreeViewerSize?,
): SummaryTreeLayout {
    val parts = mutableListOf<SummaryTreePart>()
    val targets = LinkedHashMap<String, Rectangle>()
    val parents = mutableMapOf<String, String?>()
    val branches = mutableListOf<Pair<String, String>>()
    val viewers = LinkedHashMap<String, Rectangle>()
    var bottom = 0
    var right = 0

    /** Returns the bottom of the space the part takes, with everything beneath it. */
    fun place(
        node: SummaryLinkNode,
        x: Int,
        top: Int,
        depth: Int,
        parent: String?,
    ): Int {
        val part = SummaryTreePart(node, folded(node, depth), depth)
        parts += part
        val size = measure(part)
        var y = top
        val children = if (part.folded) emptyList() else node.children
        for (child in children) y = place(child, x + size.width + spacing.column, y, depth + 1, node.key) + spacing.gap
        var end = maxOf(top + size.height, y - spacing.gap)
        targets[node.key] = Rectangle(x, top + (end - top - size.height) / 2, size.width, size.height)
        parents[node.key] = parent
        children.forEach { branches += node.key to it.key }
        right = maxOf(right, x + size.width)
        viewer(part)?.let { opened ->
            val bounds = Rectangle(opened.moved ?: Point(x + size.width + spacing.column, top), opened.size)
            viewers[node.key] = bounds
            right = maxOf(right, bounds.x + bounds.width)
            // A moved viewer no longer takes room beside its file leaf.
            if (opened.moved == null) {
                end = maxOf(end, top + bounds.height)
            } else {
                bottom = maxOf(bottom, bounds.y + bounds.height)
            }
        }
        bottom = maxOf(bottom, end)
        return end
    }
    place(root, spacing.edge, spacing.edge, 0, null)
    return SummaryTreeLayout(parts, targets, parents, branches, viewers, Dimension(right, bottom))
}
