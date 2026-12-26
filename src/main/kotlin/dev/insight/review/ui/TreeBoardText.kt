package dev.insight.review.ui

import dev.insight.review.LineChartMetric
import dev.insight.review.ReviewLineChart
import dev.insight.review.TreeBoardNode
import dev.insight.review.TreeBriefs
import dev.insight.review.TreeRailCard
import dev.insight.review.TreeRailMode
import dev.insight.review.TreeRailModel
import java.awt.Color
import java.util.Locale

// What the Tree board says: its totals, status line, tooltips and summary card.

internal fun treeNumber(value: Long) = String.format(Locale.US, "%,d", value)

internal fun treeFileCount(files: Int) = "${treeNumber(files.toLong())} ${if (files == 1) "file" else "files"}"

internal fun treeValueText(
    metric: LineChartMetric,
    value: Long,
) = "${treeNumber(value)} ${metric.unitText(value)}"

internal fun treeTotalText(
    metric: LineChartMetric,
    root: ReviewLineChart.Entry,
): String {
    val count = treeValueText(metric, root.value)
    return if (metric == LineChartMetric.ITEMS) count else "$count · ${treeFileCount(root.files)}"
}

/** The tooltip of the total: the metric, and the mouse and keys the board answers to. */
internal fun treeBoardHint(
    metric: LineChartMetric,
    offersConnections: Boolean,
    offersFocus: Boolean,
    offersBriefs: Boolean,
    hasSummaries: Boolean,
    diffMode: Boolean,
): String =
    "${metric.description} · Drag to pan · Ctrl/⌘+wheel to zoom · ↑↓ move, ←→ fold, Enter opens · Esc clears selection" +
        (if (offersConnections) " · C shows code connections" else "") +
        (if (offersFocus) " · F focuses on related files" else "") +
        (if (offersBriefs) " · S summarizes a file and its links" else "") +
        (if (hasSummaries) " · D toggles ${if (diffMode) "diff " else ""}summary" else "") +
        " · P pins a ${if (diffMode) "diff" else "source"} preview"

internal fun treeSummariesTooltip(
    shownCount: Int,
    total: Int,
    allShown: Boolean,
    diffMode: Boolean,
): String {
    val kind = if (diffMode) "diff summaries" else "file summaries"
    return when {
        allShown -> "Hide all inline $kind (D toggles current row)"
        shownCount > 0 -> "$shownCount of $total inline $kind shown · Click to show all (D toggles current row)"
        else -> "Show inline $kind under all summarized files (D toggles current row)"
    }
}

/** The status line for the hovered or current row [node]. */
internal fun treeRowStatus(
    metric: LineChartMetric,
    rootLabel: String,
    noUnviewedFiles: Boolean,
    emptyBoard: Boolean,
    node: TreeBoardNode?,
): String =
    if (noUnviewedFiles) {
        "No unviewed files"
    } else if (node == null) {
        when {
            !emptyBoard -> ""
            metric.hidesEmpty -> "No ${metric.plural} here"
            else -> "No files in scope"
        }
    } else {
        val path = node.entry.path.ifEmpty { rootLabel }
        val files = if (node.entry.directory && metric != LineChartMetric.ITEMS) " · ${treeFileCount(node.entry.files)}" else ""
        "$path · ${treeValueText(metric, node.entry.value)}$files"
    }

/** The board's accessible description: the row under the keyboard cursor, then the total. */
internal fun treeBoardDescription(
    metric: LineChartMetric,
    rootLabel: String,
    noUnviewedFiles: Boolean,
    node: TreeBoardNode?,
    cursorIndex: Int,
    rowCount: Int,
    root: ReviewLineChart.Entry,
): String {
    val current =
        when {
            noUnviewedFiles -> "No unviewed files"
            node == null -> "No row selected"
            else -> {
                val kind = if (node.entry.directory) "Directory" else "File"
                "$kind ${node.entry.path.ifEmpty { rootLabel }}, ${treeValueText(metric, node.entry.value)}, " +
                    "row ${cursorIndex + 1} of $rowCount"
            }
        }
    return "$current. ${treeTotalText(metric, root)}"
}

/** The status of the shown code connections; [isShown] tells whether a path has a row on the board. */
internal fun treeConnectionStatus(
    selection: TreeConnectionSelection?,
    briefs: TreeBriefs?,
    isShown: (String) -> Boolean,
): String {
    val links = selection?.connections
    return when {
        selection == null -> ""
        selection.message != null -> "${selection.message} · ${selection.path}"
        links == null || (links.incoming.isEmpty() && links.outgoing.isEmpty()) ->
            "No code connections within this review · ${selection.path}"
        else -> {
            val hidden = (links.incoming.keys + links.outgoing.keys).count { !isShown(it) }
            val hint =
                when {
                    !isShown(selection.path) -> " · Selected file is hidden"
                    hidden > 0 -> " · $hidden hidden by folds or the current tab"
                    else -> ""
                }
            "${links.incoming.size} incoming · ${links.outgoing.size} outgoing$hint${treeBriefStatus(
                briefs,
                selection.path,
            )} · ${selection.path}"
        }
    }
}

internal fun treeConnectionTooltip(
    selection: TreeConnectionSelection?,
    status: String,
): String? {
    val links = selection?.connections
    return when {
        selection == null -> null
        links == null || (links.incoming.isEmpty() && links.outgoing.isEmpty()) -> status
        else -> "$status · Incoming links are dashed. Outgoing links are solid. Arrows point to the referenced file."
    }
}

private fun treeBriefStatus(
    briefs: TreeBriefs?,
    path: String,
): String {
    val current = briefs?.takeIf { it.requested && it.path == path } ?: return ""
    val failed = if (current.failed > 0) " · ${current.failed} unavailable" else ""
    return if (current.running) " · Summarizing ${current.done} of ${current.total}…$failed" else " · Summarized$failed"
}

/** The status of focus mode; [hiddenOutsideFolds] counts the linked files the current tab leaves out. */
internal fun treeFocusStatus(
    selection: TreeFocusSelection?,
    hiddenOutsideFolds: (Set<String>) -> Int,
): String {
    val links = selection?.links
    return when {
        selection == null -> ""
        selection.message != null -> "${selection.message} · ${selection.path}"
        links == null || links.linkedFiles.isEmpty() -> "Focused: ${selection.path} · No linked files within this review"
        else -> {
            val hiddenByTab = hiddenOutsideFolds(links.visibleFiles)
            val hiddenHint = if (hiddenByTab > 0) " · $hiddenByTab hidden by current tab" else ""
            "Focused: ${selection.path} · ${links.incoming.size} incoming · ${links.outgoing.size} outgoing$hiddenHint"
        }
    }
}

internal fun treeViewedActionLabel(
    viewed: Boolean,
    directory: Boolean,
): String {
    val action = if (viewed) "Mark as unviewed" else "Mark as viewed"
    return if (directory) "$action (files in current scope)" else action
}

/** The tooltip of a row button; [on] says that running [action] would undo it. */
internal fun treeRowActionTooltip(
    action: TreeRowAction,
    on: Boolean,
    directory: Boolean,
    diffMode: Boolean,
): String =
    when (action) {
        TreeRowAction.VIEWED -> treeViewedActionLabel(on, directory)
        TreeRowAction.FOCUS -> if (on) "Exit focus mode (F)" else "Focus tree on linked files (F)"
        TreeRowAction.CONNECTIONS ->
            if (on) "Hide code connections (C)" else "Show incoming and outgoing code connections (C)"
        TreeRowAction.BRIEF ->
            if (on) {
                "Hide one-line summaries (S)"
            } else {
                "Summarize this file and how each linked file relates to it, beside the rows (S)"
            }
        TreeRowAction.SUMMARY -> {
            val label = if (diffMode) "diff summary" else "file summary"
            if (on) "Hide $label (D)" else "Show $label (D)"
        }
        TreeRowAction.PREVIEW -> {
            val what = if (diffMode) "diff" else "source"
            when {
                on -> "Close the pinned $what preview (P)"
                directory -> "Pin a $what preview of this folder's files (P)"
                else -> "Pin a $what preview of this file (P)"
            }
        }
    }

/** The tooltip of a row away from its buttons. */
internal fun treeRowTooltip(
    metric: LineChartMetric,
    rootLabel: String,
    node: TreeBoardNode,
): String {
    val entry = node.entry
    val files = if (entry.directory && metric != LineChartMetric.ITEMS) " · ${treeFileCount(entry.files)}" else ""
    val action =
        when {
            node.collapsible ->
                if (node.collapsed) {
                    " · Click chevron or double-click to unfold"
                } else {
                    " · Click chevron or double-click to fold"
                }
            !entry.directory && metric.diffSeries == null -> " · Double-click to open file"
            !entry.directory -> " · Double-click to view diff"
            else -> ""
        }
    return "${entry.path.ifEmpty { rootLabel }} · ${treeValueText(metric, entry.value)}$files$action"
}

/** What the floating summary shows for a Topic or Group card. */
internal fun treeRailSummary(
    card: TreeRailCard,
    mode: TreeRailMode,
    accent: (String) -> Color,
): TreeSummaryDisplay {
    val kindLabel = if (mode == TreeRailMode.GROUPING) "Group summary" else "Topic summary"
    val countText = treeFileCount(card.files.size)
    val subtitle = if (card.fullPath != card.name) "${card.fullPath} · $countText" else countText
    val missingText = if (card.placeholder) card.fullPath else "No ${mode.singular} summary yet"
    return TreeSummaryDisplay(
        kindLabel = kindLabel,
        title = card.name,
        subtitle = subtitle,
        summary = card.summary,
        missingText = missingText,
        accent = card.family?.let(accent),
        linkSourcePath = card.files.singleOrNull(),
        linkEntryFiles = card.files.toList(),
    )
}

/** What the floating summary shows for a row; [folderFiles] are the shown files of a folder row. */
internal fun treeNodeSummary(
    node: TreeBoardNode,
    rootLabel: String,
    diffMode: Boolean,
    summary: String?,
    railModel: TreeRailModel?,
    folderFiles: (String) -> List<String>,
    accent: (String) -> Color,
): TreeSummaryDisplay {
    val path = node.entry.path
    if (node.entry.kind == ReviewLineChart.Kind.FILE) {
        val label = railModel?.fileLabels?.get(path)
        val prefix = if (railModel?.mode == TreeRailMode.GROUPING) "Group: " else "Topic: "
        val family = railModel?.fileFamilies?.get(path)
        return TreeSummaryDisplay(
            kindLabel = if (diffMode) "Diff summary" else "File summary",
            title = node.entry.label,
            subtitle = path.takeIf { it != node.entry.label },
            topicBadge = label?.let { "$prefix$it" },
            summary = summary,
            accent = family?.let(accent),
            linkSourcePath = path,
            linkEntryFiles = listOf(path),
        )
    }
    val filesText = treeFileCount(node.entry.files)
    val dirFiles = folderFiles(path)
    return TreeSummaryDisplay(
        kindLabel = if (node.depth == 0) "Scope summary" else "Folder summary",
        title = if (node.depth == 0) rootLabel else "${node.entry.label}/",
        subtitle = if (node.depth == 0 || path == node.entry.label) filesText else "$path · $filesText",
        summary = summary,
        linkSourcePath = null,
        linkEntryFiles = dirFiles,
    )
}
