package dev.insight.review.ui

import dev.insight.model.ReviewFile
import dev.insight.review.ContextSummaryLauncher
import dev.insight.review.ContextSummaryRequest
import dev.insight.review.ReviewSummaries
import dev.insight.review.ReviewTopics
import dev.insight.review.buildSummaryTree
import kotlinx.coroutines.Job
import org.junit.Assert.assertEquals
import org.junit.Test

class TopicSummaryWorkflowTest {
    private val file = ReviewFile("a.kt", "/repo/a.kt", null, "modified", "-old\n+new\n", "1")
    private val requests = mutableListOf<ContextSummaryRequest>()
    private val session =
        CanvasSummarySession(
            ContextSummaryLauncher { _, request, _, _ ->
                requests += request
                Job()
            },
            { null },
            {},
        )
    private var content: TopicsCard? = card(canRun = true)

    private fun card(canRun: Boolean) =
        TopicsCard(ReviewTopics(listOf(file), mapOf("a.kt" to "Storage")), ReviewSummaries(buildSummaryTree(listOf(file))), canRun)

    private fun summarize(
        recursive: Boolean?,
        instructions: () -> String? = { "guidance" },
    ) = TopicSummaryWorkflow(session) { _, _ -> instructions() }
        .summarize("topic:storage", recursive, "owner", { { _, _ -> } }) { content }

    @Test fun `filling asks for no instructions and one run blocks the next`() {
        summarize(null) { error("No dialog for a fill") }
        summarize(true) { error("No dialog while a run is active") }

        assertEquals(1, requests.size)
        assertEquals(true, session.topicsRunning)
    }

    @Test fun `nothing starts when the dialog is cancelled or the card cannot run`() {
        summarize(false) { null }
        content = card(canRun = false)
        summarize(null)

        assertEquals(0, requests.size)
    }

    @Test fun `nothing starts when the topics changed while the dialog was open`() {
        summarize(false) {
            content = card(canRun = true)
            "guidance"
        }

        assertEquals(0, requests.size)
    }

    @Test fun `regenerating passes the instructions on`() {
        summarize(true)

        assertEquals(listOf(true), requests.map { it.regenerate })
    }
}
