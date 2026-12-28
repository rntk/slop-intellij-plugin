package dev.insight.diff

import dev.insight.agent.ProjectToolDefinitions
import dev.insight.agent.asPromptTools
import dev.insight.diff.walk.WALK_PIPELINES
import dev.insight.prompts.PromptContributor
import dev.insight.prompts.PromptGroups
import dev.insight.prompts.PromptPipeline
import dev.insight.review.ChartSearchPipeline
import dev.insight.review.atoms.AtomChatPipeline
import dev.insight.review.atoms.ReviewDialect

/** The pipelines of the shared review pages that use the tools of a diff review. */
internal object DiffPagePrompts {
    val ATOMS_CHAT =
        AtomChatPipeline(ReviewDialect.DIFF, (DiffToolDefinitions.WALL_CHAT + ProjectToolDefinitions.CONTEXT).asPromptTools())

    /** Nothing can be found without a list of the files. */
    val CHART_SEARCH =
        ChartSearchPipeline(
            "diff-review.chart-search",
            PromptGroups.DIFF_REVIEW,
            "changed files of the diff under review",
            DiffToolDefinitions.CHART_SEARCH.asPromptTools(required = setOf(DiffToolDefinitions.GET_CURRENT_DIFF.name)),
        )
}

internal class DiffPromptContributor : PromptContributor {
    override fun pipelines(): List<PromptPipeline> =
        listOf(
            DiffChatPrompts.REVIEW,
            DiffChatPrompts.WALL_FILE,
            DiffChatPrompts.WALL_CANVAS,
            DiffSummaryPrompts.SUMMARIES.pipeline,
            DiffTopicPrompts.TOPICS.pipeline,
            DiffTopicPrompts.GROUPING.pipeline,
            CodeMovePrompts.PIPELINE,
            DiffPagePrompts.ATOMS_CHAT.pipeline,
            DiffPagePrompts.CHART_SEARCH.pipeline,
        ) + WALK_PIPELINES
}
