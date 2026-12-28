package dev.insight.review

import dev.insight.prompts.PromptContributor
import dev.insight.prompts.PromptPipeline
import dev.insight.review.atoms.AtomMergePipeline
import dev.insight.review.atoms.AtomSummaryPipeline
import dev.insight.review.atoms.AtomTopicPrompts
import dev.insight.review.atoms.ReviewDialect
import dev.insight.review.constructs.ConstructAnswerPrompts
import dev.insight.review.constructs.ConstructChatPrompts
import dev.insight.review.constructs.ConstructRankingPrompts
import dev.insight.review.constructs.ConstructTopicPrompts

/**
 * The pipelines of this package. Those whose tools or evidence belong to one kind of review, such as the Atoms chat and the
 * Charts search, are declared and registered by the `diff` and `codereview` packages.
 */
internal class ReviewPromptContributor : PromptContributor {
    override fun pipelines(): List<PromptPipeline> =
        ReviewDialect.entries.flatMap { listOf(AtomSummaryPipeline.of(it).pipeline, AtomMergePipeline.of(it).pipeline) } +
            listOf(
                AtomTopicPrompts.TOPICS.pipeline,
                TreeBriefPrompts.LINK_PIPELINE,
                TreeBriefPrompts.OCCURRENCE_PIPELINE,
                ConstructChatPrompts.PIPELINE,
                ConstructAnswerPrompts.PIPELINE,
                ConstructRankingPrompts.PIPELINE,
                ConstructTopicPrompts.TOPICS.pipeline,
            )
}
