package dev.insight.review.ui

import dev.insight.review.ScopedSummarySave
import dev.insight.review.SummaryNode
import dev.insight.review.fillSummaryRequest
import dev.insight.review.resummaryRequest
import dev.insight.review.seedTopicSummaries

/**
 * Targeted summary runs over one topic, file or level of a topic hierarchy. Called on the EDT; contains no Swing state.
 * [instructions] asks for the guidance of a regeneration, recursive or not; null calls it off.
 */
internal class TopicSummaryWorkflow(
    private val session: CanvasSummarySession,
    private val instructions: (SummaryNode, Boolean) -> String?,
) {
    /**
     * Fills the missing summaries beneath [identity] when [recursive] is null, else regenerates it, saving into the review.
     * [owner] is the card that shows the run's status.
     */
    fun summarize(
        identity: String,
        recursive: Boolean?,
        owner: Any,
        beginSave: () -> ScopedSummarySave,
        currentContent: () -> TopicsCard?,
    ) {
        val content = currentContent() ?: return
        if (!content.canRun || session.running) return
        val seeded = seedTopicSummaries(content.topicSummaries, content.summaries)
        val node = seeded.tree.byIdentity(identity) ?: return
        val request =
            if (recursive == null) {
                fillSummaryRequest(seeded, node)
            } else {
                val guidance = instructions(node, recursive) ?: return
                resummaryRequest(seeded, node, recursive, guidance) { it.isTopicBranch }
            }
        // The dialog is modal; the topics may have changed or another run started meanwhile.
        if (request.nodeIds.isEmpty() || currentContent() !== content || session.running) return
        val start = if (request.regenerate) seeded.without(request.nodeIds) else seeded
        session.startTopics(start, request, owner, beginSave())
    }
}
