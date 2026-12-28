package dev.insight.diff

import dev.insight.agent.asPromptTools
import dev.insight.decisions.toPromptPreview
import dev.insight.prompts.PromptApi
import dev.insight.prompts.PromptGroups
import dev.insight.prompts.PromptPart
import dev.insight.prompts.PromptPipeline
import dev.insight.prompts.PromptRole
import dev.insight.review.ReviewPrompts
import dev.insight.review.SummaryPipeline
import dev.insight.review.SummaryPrompts
import dev.insight.review.SummarySample
import dev.insight.review.TopicPipeline
import dev.insight.review.TopicSample

/** The Topics and Grouping of the changed files. */
internal object DiffTopicPrompts {
    private const val TOPICS_ID = "diff-review.topics"
    private const val GROUPING_ID = "diff-review.grouping"

    val TOPICS_SYSTEM = system(TOPICS_ID, "diff-topic-system.md")
    val TOPICS =
        TopicPipeline(
            TOPICS_ID,
            "Topics",
            PromptGroups.DIFF_REVIEW,
            "Sorts the changed files into topics by the part of the code they belong to.",
            TOPICS_SYSTEM,
            listOf(DiffToolDefinitions.READ_FILES).asPromptTools(),
            ::sample,
        )

    val GROUPING_SYSTEM = system(GROUPING_ID, "diff-grouping-system.md")
    val GROUPING =
        TopicPipeline(
            GROUPING_ID,
            "Grouping",
            PromptGroups.DIFF_REVIEW,
            "Groups the changed files by what the change is for.",
            GROUPING_SYSTEM,
            listOf(DiffToolDefinitions.READ_FILES).asPromptTools(),
            ::sample,
        )

    private fun system(
        id: String,
        resource: String,
    ) = PromptPart("$id.system", "Instructions", PromptRole.SYSTEM, resource, listOf(ReviewPrompts.CODE_AS_DATA_VARIABLE))

    private fun sample() = TopicSample(diffTopicEvidence(SAMPLE_CHANGE.first(), patchChars = 12_000))
}

/** The Summaries of a change, and those of its topics and groups. */
internal object DiffSummaryPrompts {
    private const val ID = "diff-review.summary"

    /** Without a read tool: a patch too long for one request is always sent in pages, see [DiffSummaryEvidence.pages]. */
    val SUMMARIES =
        SummaryPipeline(
            ID,
            "Summaries",
            PromptGroups.DIFF_REVIEW,
            "Summarizes the change from its files up to folders, topics and the whole change.",
            opening = PromptPart("$ID.opening", "Role", PromptRole.SYSTEM, "diff-summary-prefix.md", SummaryPrompts.OPENING_VARIABLES),
            leaf = PromptPart("$ID.files", "Files", PromptRole.SYSTEM, "diff-summary-leaf.md"),
            branch = PromptPart("$ID.folders", "Folders", PromptRole.SYSTEM, "diff-summary-branch.md"),
        ) { SummarySample(SAMPLE_CHANGE, DiffSummaryEvidence()) }
}

/** The Decisions check of whether matched blocks are really moved code. */
internal object CodeMovePrompts {
    private const val ID = "diff-review.move-check"

    val STATE =
        PromptPart("$ID.state", "Context", PromptRole.STATE, "diff/move-about.md", description = "Introduces the files and the blocks.")
    val QUESTION =
        PromptPart("$ID.question", "Question", PromptRole.QUESTION, "diff/move-question.md", description = "Asked about each block.")
    val MATCH = PromptPart("$ID.match", "Yes: the code was moved", PromptRole.CRITERION, "diff/move-match.md")
    val OTHER = PromptPart("$ID.other", "No: the code only looks alike", PromptRole.CRITERION, "diff/move-other.md")

    val PIPELINE =
        PromptPipeline(
            ID,
            "Moved code check",
            PromptGroups.DIFF_REVIEW,
            "Checks whether code that disappeared from one file and appeared in another was really moved.",
            PromptApi.DECISIONS,
            listOf(STATE, QUESTION, MATCH, OTHER),
        ) { prompts ->
            val code = "fun <T> retry(times: Int, block: () -> T): T =\n    if (times <= 1) block() else retry(times - 1, block)\n"
            val source = SAMPLE_CHANGE.first().copy(before = code)
            val target = SAMPLE_CHANGE.last().copy(after = code)
            CodeMoveRequest(source, target, prompts)
                .run { of(listOf(question(MovedBlock(source.path, target.path, 1..2, 1..2, 2)))) }
                .toPromptPreview()
        }
}
