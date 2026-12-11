package dev.insight.review.ui

import dev.insight.review.TopicOutline
import dev.insight.review.TopicRailSummaries
import dev.insight.review.TreeRailMode
import dev.insight.review.ui.DocumentColumnsPanel.RailItem

internal fun topicDocumentRailItems(
    outline: TopicOutline,
    depth: Int,
    mode: TreeRailMode,
    summaries: TopicRailSummaries,
    summaryLabel: String,
    pendingTooltip: String = mode.pendingTooltip,
): List<RailItem> =
    buildList {
        for (node in outline.nodes) {
            if (node.level >= depth) continue
            val key = "${node.level}:${node.identity}"
            add(
                RailItem(
                    key = key,
                    name = "${mode.singular}:$key",
                    title = node.name,
                    family = node.path.first(),
                    level = node.level,
                    first = node.first,
                    last = node.last,
                    tooltip = node.fullPath,
                    summary = summaries.text(node) { (node.first..node.last).mapTo(hashSetOf()) { outline.files[it].path } },
                    summaryLabel = summaryLabel,
                ),
            )
        }
        outline.pending?.let { pending ->
            add(
                RailItem(
                    key = "pending",
                    name = "${mode.singular}:pending",
                    title = mode.pendingTitle,
                    family = null,
                    level = depth - 1,
                    first = pending.first,
                    last = pending.last,
                    tooltip = pendingTooltip,
                    placeholder = true,
                    summaryLabel = summaryLabel,
                ),
            )
        }
    }
