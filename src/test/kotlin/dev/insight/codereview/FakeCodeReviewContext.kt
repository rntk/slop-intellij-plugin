package dev.insight.codereview

import dev.insight.model.CodeSnapshot
import dev.insight.review.ReviewNote
import dev.insight.review.ReviewSummaries
import dev.insight.review.ReviewTopics
import dev.insight.review.Summary

/** Reads and writes [state] without the EDT; its overview is "Overview". */
internal class FakeCodeReviewContext(
    private val state: CodeReviewState,
) : CodeReviewContext {
    private val revision = state.revision
    override val snapshot: CodeSnapshot = state.snapshot

    override suspend fun overview() = "Overview"

    override suspend fun startTopics(): ReviewTopics = state.startTopics()

    override suspend fun assignTopic(
        path: String,
        label: String,
    ): ReviewTopics = state.assignTopic(revision, path, label)

    override suspend fun startSummaries(): ReviewSummaries = state.startSummaries(revision)

    override suspend fun summarize(entries: Map<Int, Summary>): ReviewSummaries = state.summarize(revision, entries)

    override suspend fun startTopicSummaries(): ReviewSummaries = state.startTopicSummaries(revision)

    override suspend fun summarizeTopics(entries: Map<Int, Summary>): ReviewSummaries = state.summarizeTopics(revision, entries)

    override suspend fun addNotes(notes: List<ReviewNote>): String = error("Not used")

    override suspend fun listFiles(
        directory: String,
        glob: String?,
        offset: Int,
    ): String = error("Not used")

    override suspend fun read(ranges: List<CodeRange>): String = error("Not used")

    override suspend fun search(
        query: String,
        regex: Boolean,
        directory: String,
        glob: String?,
        offset: Int,
    ): String = error("Not used")

    override suspend fun summaries(
        offset: Int,
        path: String?,
    ): String = error("Not used")
}
