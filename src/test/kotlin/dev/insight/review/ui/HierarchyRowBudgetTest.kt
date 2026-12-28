package dev.insight.review.ui

import com.intellij.ui.components.ActionLink
import dev.insight.model.ReviewSource
import dev.insight.review.ReviewSummaries
import dev.insight.review.ReviewTopics
import dev.insight.review.buildSummaryTree
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import javax.swing.JMenuItem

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

    @Test
    fun testFolderMenuUnfoldsNestedFoldersAndLeavesSiblingsFolded() {
        val scope = listOf("src/api/nested/a.kt", "src/api/b.kt", "src/c.kt", "docs/d.md", "docs/e.md").map(::Source)
        val tree = buildSummaryTree(scope)
        val state =
            ChangeSummariesViewState().apply {
                update(tree)
                selectLevel(1, tree)
            }
        val branch = tree.shownChildren(tree.root).single { it.path == "src" }
        val panel = summaryPanel(state, scope)
        assertFalse("file:src/api/nested/a.kt" in panel.anchors)
        unfoldAll(panel, branch.identity)

        assertEquals(1, refreshes)
        val rebuilt = summaryPanel(state, scope)
        assertTrue("file:src/api/nested/a.kt" in rebuilt.anchors)
        assertFalse("file:docs/d.md" in rebuilt.anchors)
    }

    @Test
    fun testTopicMenuUnfoldsNestedTopicsAndLeavesSiblingsFolded() {
        val scope = files.take(2)
        val card = topicCard(scope) { if (it == 0) "Product>Storage>Cache" else "Tools>Build" }
        val state = ChangeTopicsViewState().apply { selectLevel(0, outline(card)) }
        val panel = topicPanel(state, card)
        assertFalse("file:${scope[0].path}" in panel.anchors)
        unfoldAll(panel, "topic:product")

        assertEquals(1, refreshes)
        val rebuilt = topicPanel(state, card)
        assertTrue("file:${scope[0].path}" in rebuilt.anchors)
        assertFalse("file:${scope[1].path}" in rebuilt.anchors)
    }

    private fun unfoldAll(
        panel: HierarchyColumnsPanel,
        identity: String,
    ) {
        panel.anchors
            .getValue(identity)
            .componentPopupMenu.components
            .filterIsInstance<JMenuItem>()
            .single { it.name == "hierarchy-unfold-all" }
            .doClick()
    }
}
