package dev.insight.codereview

import dev.insight.agent.ProjectToolDefinitions
import dev.insight.agent.asPromptTools
import dev.insight.prompts.PromptGroups
import dev.insight.review.ChartSearchPipeline
import dev.insight.review.atoms.AtomChatPipeline
import dev.insight.review.atoms.ReviewDialect

/** The pipelines of the shared review pages that use the tools of a code review. */
internal object CodePagePrompts {
    val ATOMS_CHAT =
        AtomChatPipeline(ReviewDialect.CODE, (CodeToolDefinitions.WALL_CHAT + ProjectToolDefinitions.CONTEXT).asPromptTools())

    /** Nothing can be found without a list of the files. */
    val CHART_SEARCH =
        ChartSearchPipeline(
            "code-review.chart-search",
            PromptGroups.CODE_REVIEW,
            "files in the review's scope",
            CodeToolDefinitions.CHART_SEARCH.asPromptTools(required = setOf(CodeToolDefinitions.LIST_FILES.name)),
        )
}
