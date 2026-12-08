package dev.insight.callgraph

import dev.insight.graph.SymbolKind

// Texts of the flow chart panel, kept free of Swing.

/** The status line: [shape] is the columns, function steps and subflows of the drawn chart, or null when there is none. */
internal fun chartStatus(
    graphBuilt: Boolean,
    shape: Triple<Int, Int, Int>?,
): String =
    when {
        !graphBuilt -> "Building application graph…"
        shape == null -> "Add a function or flow to start a chart."
        else -> "${shape.first} columns · ${shape.second} function steps · ${shape.third} subflows · static in-project calls"
    }

/** Search progress: empty without a query, "n of m" while a match is selected. */
internal fun chartMatchCountText(
    queryBlank: Boolean,
    matches: Int,
    index: Int,
) = when {
    queryBlank -> ""
    matches == 0 -> "No matches"
    index >= 0 -> "${index + 1} of $matches"
    else -> "$matches matches"
}

/** Where the story is: 1-based [index] of [count] beats. */
internal fun storyPositionText(
    index: Int,
    count: Int,
) = "${index + 1}/$count"

/** The line describing a selected step; [details] is the lens's text for the function, if any. */
internal fun stepDescription(
    kind: SymbolKind,
    name: String,
    location: String,
    details: String?,
) = listOfNotNull("${kind.name.lowercase()} $name", location.ifEmpty { null }, details).joinToString(" · ")

/** The line describing a selected subflow of the function titled [ownerTitle] (null when unknown). */
internal fun regionDescription(
    title: String,
    sites: Int,
    ownerTitle: String?,
) = "$title · $sites call occurrences in ${ownerTitle ?: "function"} · right-click for source evidence"
