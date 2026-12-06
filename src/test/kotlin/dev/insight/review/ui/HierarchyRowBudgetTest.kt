package dev.insight.review.ui

import com.intellij.ui.components.ActionLink
import dev.insight.review.ReviewSource
import dev.insight.review.ReviewSummaries
import dev.insight.review.ReviewTopics
import dev.insight.review.buildSummaryTree
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** A huge scope places a bounded number of cards and offers to show more, a page at a time. */
class HierarchyRowBudgetTest {
    private data class Source(
        override val path: String,
        override val facts: List<String> = emptyList(),
    ) : ReviewSource {
        override val absolutePath: String get() = "/repo/$path"
        override val fingerprint: String get() = "1"
        override val text: String get() = "val answer = 42\n"
    }

    private val page = HierarchyColumnsPanel.MAX_ROWS
    private val files = List(2 * page + 300) { Source("pkg/f${it.toString().padStart(5, '0')}.kt") }
    private var refreshes = 0

    private fun cards(panel: HierarchyColumnsPanel) =
        panel.components.count {
            val name = it.name.orEmpty()
            name.startsWith("node:") || name.startsWith("file:") || name.startsWith("topic:")
        }

    private fun links(panel: HierarchyColumnsPanel) = panel.components.filter { it.name?.startsWith("more:") == true }

    private fun summaryPanel(
        state: ChangeSummariesViewState,
        scope: List<Source> = files,
    ): ChangeSummaryHierarchyPanel {
        val tree = buildSummaryTree(scope, maxChildren = scope.size + 1)
        state.update(tree)
        return ChangeSummaryHierarchyPanel(
            SummariesCard(ReviewSummaries(tree), false, true),
            state,
            1200,
            1.0,
            ChangeSummaryActions({}, {}, {}, {}, refresh = { refreshes++ }),
        )
    }

    private fun topicCard(
        scope: List<Source>,
        label: (Int) -> String,
    ): TopicsCard {
        var topics = ReviewTopics(scope)
        scope.forEachIndexed { index, file -> topics = topics.assign(file.path, label(index)) }
        return TopicsCard(topics, ReviewSummaries(buildSummaryTree(scope, maxChildren = scope.size + 1)), canRun = true)
    }

    private fun topicPanel(
        state: ChangeTopicsViewState,
        card: TopicsCard,
    ) = ChangeTopicHierarchyPanel(card, state, 1200, 1.0, ChangeTopicActions({}, {}, refresh = { refreshes++ }))

    @Test
    fun testSummaryHierarchyShowMoreRefreshesThePanelWithMoreCards() {
        val state = ChangeSummariesViewState()
        val scope = files.take(page)
        val panel = summaryPanel(state, scope)
        assertEquals(page, cards(panel))
        val link = links(panel).single() as ActionLink
        link.doClick()
        assertEquals(1, refreshes)
        val rebuilt = summaryPanel(state, scope)
        assertEquals(scope.size + 1, cards(rebuilt))
        assertTrue(links(rebuilt).isEmpty())
    }

    @Test
    fun testTopicHierarchyCountsTopicCardsAndShowsMoreAPageAtATime() {
        val card = topicCard(files) { "Product>Storage" }
        val state = ChangeTopicsViewState()
        var panel = topicPanel(state, card)
        assertEquals(page, cards(panel))
        assertTrue(panel.components.any { it.name?.startsWith("topic:") == true })
        val link = links(panel).single() as ActionLink
        assertTrue(link.text, link.text.contains("more"))
        link.doClick()
        assertEquals(1, refreshes)
        panel = topicPanel(state, card)
        assertTrue(cards(panel) > page)
        assertTrue(cards(panel) <= 2 * page)
        assertEquals(1, links(panel).size)
    }

    @Test
    fun testTopicBudgetCoversEveryCardOfADeepTopicTree() {
        // Many small topics: branch cards alone would exceed the cap if only leaf rows counted.
        val card = topicCard(files.take(3000)) { "T${it / 3}>S${it / 3}>U${it / 3}" }
        val panel = topicPanel(ChangeTopicsViewState(), card)
        assertEquals(page, cards(panel))
        assertTrue(links(panel).isNotEmpty())
    }

    @Test
    fun testTopicRevealOfAFileBeyondTheBudgetExtendsIt() {
        val card = topicCard(files) { "Product>Storage" }
        val state = ChangeTopicsViewState()
        val last = files.last()
        assertFalse(topicPanel(state, card).anchors.containsKey("file:${last.path}"))
        state.reveal = "file:${last.path}"
        assertTrue(topicPanel(state, card).anchors.containsKey("file:${last.path}"))
    }

    @Test
    fun testSmallTopicTreesShowNoLink() {
        val small = files.take(20)
        assertTrue(links(topicPanel(ChangeTopicsViewState(), topicCard(small) { "Product>Storage" })).isEmpty())
    }
}
