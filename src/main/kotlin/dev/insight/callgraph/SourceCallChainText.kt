package dev.insight.callgraph

import dev.insight.graph.CallDirection

// Pure texts and decisions of the view, kept free of Swing.

/** How a column relates to the source: callers have negative depths, the source's own functions zero. */
internal fun columnRole(depth: Int) =
    when {
        depth < 0 -> "caller depth ${-depth}"
        depth == 0 -> "selected"
        else -> "call depth $depth"
    }

internal fun columnTitle(
    number: Int,
    name: String,
    depth: Int,
) = "$number. $name · ${columnRole(depth)}"

/** The line above the columns. */
internal fun chainSummary(
    rootName: String,
    chain: SourceCallChain,
) = "$rootName · ${chain.depths.values.count { it < 0 }} callers · ${chain.nodes.size} source columns · ${chain.edges.size} calls"

/** The button that shows more of [hiddenCount] callers or called functions, at most [limit] at a time. */
internal fun showMoreLabel(
    hiddenCount: Int,
    what: String,
    limit: Int = SIDE_BY_SIDE_LIMIT,
): String {
    val count = minOf(limit, hiddenCount)
    return if (count == hiddenCount) "+ Show $count more $what" else "+ Show $count of $hiddenCount more $what"
}

/** The title of a tab that opens only the callers or only the called functions of [name]. */
internal fun chainTabTitle(
    name: String,
    direction: CallDirection,
) = when (direction) {
    CallDirection.BOTH -> name
    CallDirection.CALLERS -> "callers of $name"
    CallDirection.CALLEES -> "calls from $name"
}

/** The index [delta] columns from [current], staying within [count] columns; [current] when there are none. */
internal fun movedColumn(
    current: Int,
    delta: Int,
    count: Int,
) = if (count == 0) current else (current + delta).coerceIn(0, count - 1)

/** Whether the column at [index] is within one column's width of the viewport [left]..[right] and should hold its editor. */
internal fun columnNearViewport(
    index: Int,
    columnWidth: Int,
    left: Int,
    right: Int,
) = (index + 1) * columnWidth >= left - columnWidth && index * columnWidth <= right + columnWidth

/** The summary of a call graph view; an incomplete graph is flagged. */
internal fun callGraphSummary(
    functions: Int,
    calls: Int,
    truncated: Boolean,
) = "$functions functions · $calls calls${if (truncated) " · incomplete" else ""}"

/** Whether the selected node can become the new root: a project function other than the current root. */
internal fun canFocusOnNode(
    id: Int?,
    inProject: Boolean?,
) = id != null && id != 0 && inProject == true

/** Whether the selection can be explored as a flow: nothing selected means the root, otherwise a project function. */
internal fun canExploreFlow(
    id: Int?,
    inProject: Boolean?,
) = id == null || inProject == true
