package dev.insight.diff

import dev.insight.agent.ChatTool
import dev.insight.llm.CompletionFn
import dev.insight.model.ReviewFile
import dev.insight.model.ReviewSource
import dev.insight.prompts.Prompts
import dev.insight.review.ReviewTopicGenerator
import dev.insight.review.ReviewTopics
import dev.insight.review.TopicEvidence

/** Supplies VCS patch evidence and instructions to the shared topic pipeline. */
internal fun diffTopicGenerator(
    complete: CompletionFn,
    readTool: ChatTool?,
    prompts: Prompts,
    patchChars: Int = 12_000,
    attempts: Int = 5,
    evidence: (ReviewSource, ReviewTopics) -> TopicEvidence = { source, _ -> diffTopicEvidence(source as ReviewFile, patchChars) },
    concurrency: Int = 1,
    maxContextChars: Int = 48_000,
    contextCharsForOutput: (Int) -> Int = { maxContextChars },
): ReviewTopicGenerator =
    ReviewTopicGenerator(
        complete,
        readTool,
        patchChars,
        attempts,
        DiffTopicPrompts.TOPICS.prompts(prompts),
        evidence,
        concurrency,
        maxContextChars,
        contextCharsForOutput,
    )

/** Supplies VCS patch evidence and change-first grouping instructions to the shared topic pipeline. */
internal fun diffGroupingGenerator(
    complete: CompletionFn,
    readTool: ChatTool?,
    prompts: Prompts,
    patchChars: Int = 12_000,
    attempts: Int = 5,
    evidence: (ReviewSource, ReviewTopics) -> TopicEvidence = { source, _ -> diffTopicEvidence(source as ReviewFile, patchChars) },
    concurrency: Int = 1,
    maxContextChars: Int = 48_000,
    contextCharsForOutput: (Int) -> Int = { maxContextChars },
): ReviewTopicGenerator =
    ReviewTopicGenerator(
        complete,
        readTool,
        patchChars,
        attempts,
        DiffTopicPrompts.GROUPING.prompts(prompts),
        evidence,
        concurrency,
        maxContextChars,
        contextCharsForOutput,
    )

/** A changed file's status and patch, cut at [patchChars]. */
internal fun diffTopicEvidence(
    file: ReviewFile,
    patchChars: Int,
): TopicEvidence =
    TopicEvidence(
        mapOf(
            "path" to file.path,
            "previous_path" to file.previousPath,
            "status" to file.status,
            "patch" to file.patch.take(patchChars),
            "patch_length" to file.patch.length,
            "patch_cut_at" to patchChars.takeIf { file.patch.length > patchChars },
        ),
        cut = file.patch.length > patchChars,
    )
