package dev.insight.diff

import dev.insight.agent.ChatTool
import dev.insight.agent.intArg
import dev.insight.agent.objectTool
import dev.insight.model.ReviewFile
import dev.insight.model.SummaryKind
import dev.insight.review.ReviewSummaries
import dev.insight.review.ReviewSummarizer
import dev.insight.review.reviewSummariesJson

/** Reads the summary tree in chat. Code writes it on /summaries (see [ReviewSummarizer]); the model never pages or tracks it. */
fun changeSummaryTools(context: DiffReviewContext): List<ChatTool> =
    listOf(
        objectTool(DiffToolDefinitions.GET_SUMMARIES) {
            context.summaries(it.intArg("offset", 0))
        },
    )

/** One size-bounded page of the tree in pre-order. */
internal fun changeSummariesJson(
    summaries: ReviewSummaries,
    offset: Int,
): String =
    reviewSummariesJson(
        summaries = summaries,
        offset = offset,
        evidence = "The tree comes from the changed paths. Summaries are model interpretation.",
        useTreeTotals = true,
    ) { node, map ->
        when (val file = node.file) {
            is ReviewFile -> {
                map["status"] = file.status
                file.previousPath?.let { map["previous_path"] = it }
                map["lines"] = changedLines(file)
            }
            null -> {}
            else -> {
                if (node.kind == SummaryKind.FILE && file.facts.isNotEmpty()) map["facts"] = file.facts
                node.lines?.let { map["lines"] = mapOf("start" to it.first, "end" to it.last) }
            }
        }
        if (node.children.isNotEmpty() || node.file == null) {
            map["files"] = node.files.size
            map["children"] = node.children
        }
    }
