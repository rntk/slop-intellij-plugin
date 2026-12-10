package dev.insight.diff

import com.intellij.testFramework.ApplicationRule
import com.intellij.testFramework.runInEdtAndWait
import dev.insight.review.ChatFocus
import dev.insight.review.ContextSummaryLauncher
import dev.insight.review.ContextSummaryRequest
import dev.insight.review.ReviewSummaries
import dev.insight.review.ReviewSummariesMode
import dev.insight.review.ReviewSummaryRun
import dev.insight.review.ReviewTopics
import dev.insight.review.Summary
import dev.insight.review.SummaryNode
import dev.insight.review.SummarySegment
import dev.insight.review.SummarySource
import dev.insight.review.buildSummaryTree
import dev.insight.review.buildTopicSummaryTree
import dev.insight.review.chatFocus
import dev.insight.review.summarize
import dev.insight.review.ui.CanvasState
import dev.insight.review.ui.ChangeSummaryActions
import dev.insight.review.ui.ChangeTopicsMode
import dev.insight.review.ui.NoteCanvas
import dev.insight.review.ui.ResummaryDestination
import dev.insight.review.ui.SummariesCard
import dev.insight.review.ui.SummaryCanvasActions
import dev.insight.review.ui.TopicCanvasActions
import dev.insight.review.ui.TopicsCard
import dev.insight.review.ui.selectionMenu
import kotlinx.coroutines.Job
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.ClassRule
import org.junit.Test
import java.awt.Component
import java.awt.Container
import javax.swing.JButton
import javax.swing.JComboBox
import javax.swing.JMenuItem
import javax.swing.text.JTextComponent

class ContextSummariesTest {
    companion object {
        @ClassRule
        @JvmField
        val application = ApplicationRule()
    }

    private val files =
        listOf("app/a.kt", "app/b.kt", "docs/c.kt", "docs/d.kt").map {
            ReviewFile(it, "/repo/$it", null, "modified", "-old\n+new\n", "1")
        }
    private val tree = buildSummaryTree(files)
    private val app = tree.nodes.single { it.location == "app/" }

    /** Files cite their patch, folders their files, and the root only app/, so searching the root finds app/ and its files. */
    private val original =
        run {
            fun summary(
                node: SummaryNode,
                vararg sources: SummarySource,
            ) = Summary(listOf(SummarySegment("Original ${node.location}", sources.toList())))
            val docs = tree.nodes.single { it.location == "docs/" }
            ReviewSummaries(tree)
                .summarize(
                    tree.nodes.filter { it.children.isEmpty() }.associate {
                        it.id to
                            summary(it, SummarySource.Rows(1, 2))
                    },
                ).summarize(
                    listOf(app, docs).associate { node ->
                        node.id to
                            summary(
                                node,
                                *node.children.indices
                                    .map { SummarySource.Claim(it, 0) }
                                    .toTypedArray(),
                            )
                    },
                ).summarize(mapOf(tree.root.id to summary(tree.root, SummarySource.Claim(0, 0))))
        }

    private class ContextLauncher : ContextSummaryLauncher {
        lateinit var start: ReviewSummaries
        lateinit var request: ContextSummaryRequest
        lateinit var updated: (ReviewSummaries) -> Unit
        lateinit var done: (Result<ReviewSummaryRun>) -> Unit
        lateinit var job: Job

        override fun launch(
            start: ReviewSummaries,
            request: ContextSummaryRequest,
            updated: (ReviewSummaries) -> Unit,
            done: (Result<ReviewSummaryRun>) -> Unit,
        ): Job {
            this.start = start
            this.request = request
            this.updated = updated
            this.done = done
            return Job().also { job = it }
        }

        fun finish() {
            val rewritten =
                start.summarize(
                    request.nodeIds.associateWith {
                        Summary.plain("Context ${start.tree[it].location}")
                    },
                    reuseSingleChildren = false,
                )
            updated(rewritten)
            done(Result.success(ReviewSummaryRun(rewritten, 2, null)))
        }
    }

    private fun canvas(launcher: ContextLauncher): NoteCanvas =
        NoteCanvas({}, {}, summaryActions = SummaryCanvasActions(contextSummaries = launcher)).apply {
            summariesView.mode = ReviewSummariesMode.SPLIT
            summariesView.showDirectorySummaries = true
            showNotes(CanvasState(emptyList(), summaries = SummariesCard(original, running = false, canRun = true)))
        }

    private fun descendants(root: Container): List<Component> =
        root.components.flatMap {
            listOf(it) + ((it as? Container)?.let(::descendants) ?: emptyList())
        }

    private fun named(
        canvas: NoteCanvas,
        tab: Int,
        name: String,
    ) = descendants(canvas.tabs.getComponentAt(tab) as Container).single { it.name == name }

    private fun button(
        canvas: NoteCanvas,
        tab: Int,
        name: String,
    ) = named(canvas, tab, name) as JButton

    private fun versions(
        canvas: NoteCanvas,
        tab: Int,
    ) = named(canvas, tab, "summaries-version") as JComboBox<*>

    private fun hasVersions(
        canvas: NoteCanvas,
        tab: Int,
    ) = descendants(canvas.tabs.getComponentAt(tab) as Container).any {
        it.name == "summaries-version" ||
            it.name == "delete-summary-version"
    }

    private fun summary(
        canvas: NoteCanvas,
        tab: Int,
        identity: String,
    ): JTextComponent = descendants(named(canvas, tab, "summary:$identity") as Container).filterIsInstance<JTextComponent>().first()

    private fun openSearch(canvas: NoteCanvas) {
        val root = summary(canvas, 0, tree.root.identity)
        root.select(0, "Original".length)
        selectionMenu(root)!!
            .components
            .filterIsInstance<JMenuItem>()
            .single { it.name == "search-tab" }
            .doClick()
        assertEquals(2, canvas.tabs.tabCount)
    }

    // Tree renders claim occurrences; its branch and diff interactions are covered by SummaryTreeViewTest.
    @Test
    fun testEntryActionsSelectScopeAndPassInstructionsInEveryLayout() =
        runInEdtAndWait {
            for (mode in ReviewSummariesMode.entries.filter { it != ReviewSummariesMode.DIFF && it != ReviewSummariesMode.TREE }) {
                val launcher = ContextLauncher()
                val canvas = canvas(launcher)
                try {
                    canvas.summariesView.mode = mode
                    if (mode == ReviewSummariesMode.EXPLORER) canvas.summariesView.browse(tree.root.identity, tree)
                    canvas.showNotes(CanvasState(emptyList(), summaries = SummariesCard(original, false, true)))
                    canvas.requestResummaryInstructions = { node, recursive, destination ->
                        assertEquals(ResummaryDestination.VERSION, destination)
                        assertEquals(app.identity, node.identity)
                        assertFalse(recursive)
                        "Focus on failures\nPreserve qualifications"
                    }
                    val name =
                        if (mode == ReviewSummariesMode.SPLIT) {
                            "summary-tree:${app.identity}"
                        } else if (mode == ReviewSummariesMode.HIERARCHY || mode == ReviewSummariesMode.DOCUMENT) {
                            "node:${app.identity}"
                        } else {
                            "summary:${app.identity}"
                        }
                    val menu =
                        if (mode == ReviewSummariesMode.DOCUMENT) {
                            descendants(canvas.tabs.getComponentAt(0) as Container)
                                .filterIsInstance<dev.insight.review.ui.ChangeSummaryDocumentPanel>()
                                .single()
                                .entryMenu(app.identity)!!
                        } else {
                            (named(canvas, 0, name) as javax.swing.JComponent).componentPopupMenu
                        }
                    menu.components
                        .filterIsInstance<JMenuItem>()
                        .single { it.text == "Resummarize" }
                        .doClick()
                    assertEquals(setOf(app.id), launcher.request.nodeIds)
                    assertEquals("Focus on failures\nPreserve qualifications", launcher.request.instructions)
                    assertTrue(launcher.request.regenerate)
                    assertEquals(original.text(app.children.first()), launcher.start.text(app.children.first()))
                    launcher.finish()
                    assertEquals(2, versions(canvas, 0).itemCount)
                } finally {
                    canvas.dispose()
                }
            }
        }

    @Test
    fun testResummarizeAllIncludesFoldedDescendantsAndCanBeCancelled() {
        val launcher = ContextLauncher()
        val canvas = canvas(launcher)
        try {
            canvas.summariesView.toggle(app.identity)
            canvas.showNotes(CanvasState(emptyList(), summaries = SummariesCard(original, false, true)))
            canvas.requestResummaryInstructions = { _, _, _ -> null }
            val entry = named(canvas, 0, "summary:${app.identity}") as javax.swing.JComponent

            fun all() =
                entry.componentPopupMenu.components
                    .filterIsInstance<JMenuItem>()
                    .single { it.text == "Resummarize all" }
                    .doClick()
            all()
            assertFalse(hasVersions(canvas, 0))
            canvas.requestResummaryInstructions = { node, recursive, destination ->
                assertEquals(ResummaryDestination.VERSION, destination)
                assertEquals(app.identity, node.identity)
                assertTrue(recursive)
                ""
            }
            all()
            assertEquals(setOf(app.id) + app.children, launcher.request.nodeIds)
            assertEquals(original.text(tree.root.id), launcher.start.text(tree.root.id))
            launcher.request.nodeIds.forEach { assertNull(launcher.start.text(it)) }
        } finally {
            canvas.dispose()
        }
    }

    @Test
    fun testResummarizeIgnoresSummariesReplacedWhileDialogIsOpen() {
        val launcher = ContextLauncher()
        val canvas = canvas(launcher)
        try {
            val refreshedTree =
                buildSummaryTree(
                    listOf(ReviewFile("aaa/z.kt", "/repo/aaa/z.kt", null, "modified", "-old\n+new\n", "1")) + files,
                )
            val refreshed =
                ReviewSummaries(refreshedTree).summarize(
                    refreshedTree.nodes.associate { it.id to "Refreshed ${it.location}" },
                    reuseSingleChildren = false,
                )
            val refreshedApp = refreshedTree.byIdentity(app.identity)!!
            assertNotEquals(app.id, refreshedApp.id)

            fun resummarize() =
                (named(canvas, 0, "summary:${app.identity}") as javax.swing.JComponent)
                    .componentPopupMenu
                    .components
                    .filterIsInstance<JMenuItem>()
                    .single { it.text == "Resummarize" }
                    .doClick()
            canvas.requestResummaryInstructions = { _, _, _ ->
                canvas.updateSummaries(SummariesCard(refreshed, running = false, canRun = true))
                ""
            }
            resummarize()
            assertFalse(hasVersions(canvas, 0))

            canvas.requestResummaryInstructions = { _, _, _ -> "" }
            resummarize()
            assertEquals(setOf(refreshedApp.id), launcher.request.nodeIds)
            assertSame(refreshedTree, launcher.start.tree)
        } finally {
            canvas.dispose()
        }
    }

    @Test
    fun testTopicFileChatKeepsItsDisplayedAncestry() {
        val topics = ReviewTopics(files, files.associate { it.path to "Storage > Wallet" })
        val topicTree = buildTopicSummaryTree(topics)
        val topicSummaries =
            ReviewSummaries(topicTree).summarize(
                topicTree.nodes.associate { it.id to "Topic ${it.identity}" },
                reuseSingleChildren = false,
            )
        var focus: ChatFocus? = null
        var origin: ReviewSummaries? = null
        val card = TopicsCard(topics, original, canRun = false, topicSummaries = topicSummaries)
        val canvas =
            NoteCanvas(
                {},
                {},
                summaryActions =
                    SummaryCanvasActions(chatNode = { node, summaries ->
                        origin = summaries
                        focus = chatFocus(node, summaries)
                    }),
            )
        try {
            canvas.summariesView.mode = ReviewSummariesMode.SPLIT
            canvas.topicsView.mode = ChangeTopicsMode.HIERARCHY
            canvas.showNotes(CanvasState(emptyList(), topics = card))
            val entry = named(canvas, 0, "summary:app/a.kt") as JTextComponent
            selectionMenu(entry)!!
                .components
                .filterIsInstance<JMenuItem>()
                .single { it.text == "To Chat" }
                .doClick()
            assertSame(card.reading, origin)
            assertEquals(listOf("app/a.kt"), focus!!.files)
            assertEquals(
                listOf(
                    "Topic topic-root",
                    "Topic topic:storage",
                    "Topic topic:storage > wallet",
                    original.text(tree.nodes.single { it.path == "app/a.kt" }.id),
                ),
                focus.context.map { it.text },
            )
        } finally {
            canvas.dispose()
        }
    }

    @Test
    fun testTopicHierarchyEntriesFillAndResummarizeOneTopic() {
        val topics =
            ReviewTopics(
                files,
                mapOf(
                    "app/a.kt" to "Storage > Wallet",
                    "app/b.kt" to "Storage > Wallet",
                    "docs/c.kt" to "UI",
                    "docs/d.kt" to "UI",
                ),
            )
        val topicTree = buildTopicSummaryTree(topics)
        val storage = topicTree.nodes.single { it.identity == "topic:storage" }
        val wallet = topicTree.nodes.single { it.identity == "topic:storage > wallet" }
        val launcher = ContextLauncher()
        val saved = mutableListOf<Pair<ReviewSummaries, Set<Int>>>()
        val canvas =
            NoteCanvas(
                {},
                {},
                summaryActions = SummaryCanvasActions(contextSummaries = launcher),
                topicActions =
                    TopicCanvasActions(beginTopicSummarySave = {
                        { summaries, ids ->
                            saved +=
                                summaries to ids
                        }
                    }),
            )
        try {
            canvas.summariesView.mode = ReviewSummariesMode.SPLIT
            canvas.topicsView.mode = ChangeTopicsMode.HIERARCHY
            canvas.showNotes(CanvasState(emptyList(), topics = TopicsCard(topics, ReviewSummaries(tree), canRun = true)))

            fun item(
                entry: String,
                label: String,
            ) = (named(canvas, 0, entry) as javax.swing.JComponent)
                .componentPopupMenu
                .components
                .filterIsInstance<JMenuItem>()
                .single { it.text == label }
            // File summaries are shared with the Summaries card, so files only fill.
            assertEquals(
                listOf("Fill summaries"),
                (named(canvas, 0, "summary:app/a.kt") as javax.swing.JComponent)
                    .componentPopupMenu
                    .components
                    .filterIsInstance<JMenuItem>()
                    .map { it.text },
            )
            item("topic:1:storage > wallet", "Fill summaries").doClick()
            assertEquals(setOf(wallet.id) + wallet.children, launcher.request.nodeIds)
            assertFalse(launcher.request.regenerate)
            assertTrue(canvas.topicSummariesRunning)
            assertFalse(item("topic:0:ui", "Fill summaries").isEnabled)
            launcher.finish()
            assertFalse(canvas.topicSummariesRunning)
            assertEquals(launcher.request.nodeIds, saved.last().second)
            assertEquals("Context Storage > Wallet/", saved.last().first.text(wallet.id))
            assertNull(saved.last().first.text(storage.id))

            val complete = ReviewSummaries(topicTree).summarize(topicTree.nodes.associate { it.id to "Original ${it.identity}" })
            canvas.updateTopics(TopicsCard(topics, ReviewSummaries(tree), canRun = true, topicSummaries = complete))
            assertFalse(item("topic:0:storage", "Fill summaries").isEnabled)
            canvas.requestResummaryInstructions = { node, recursive, destination ->
                assertEquals(ResummaryDestination.TOPICS, destination)
                assertEquals(storage.identity, node.identity)
                assertTrue(recursive)
                "Focus on balances"
            }
            item("topic:0:storage", "Resummarize all").doClick()
            assertEquals(setOf(storage.id, wallet.id), launcher.request.nodeIds)
            assertEquals("Focus on balances", launcher.request.instructions)
            assertTrue(launcher.request.regenerate)
            assertNull(launcher.start.text(wallet.id))
            assertEquals(complete.text(wallet.children.first()), launcher.start.text(wallet.children.first()))
            assertTrue((named(canvas, 0, "topics-status") as javax.swing.JLabel).toolTipText.contains("Resummarize all · Storage…"))
        } finally {
            canvas.dispose()
        }
    }

    @Test
    fun testTopicAndVersionRunsExcludeEachOtherIncludingStaleMenus() {
        val launcher = ContextLauncher()
        val canvas =
            NoteCanvas(
                {},
                {},
                summaryActions = SummaryCanvasActions(contextSummaries = launcher),
                topicActions =
                    TopicCanvasActions(beginTopicSummarySave = {
                        {
                            _,
                            _,
                            ->
                        }
                    }),
            )
        val topics = ReviewTopics(files, files.associate { it.path to "Storage" })
        try {
            canvas.summariesView.mode = ReviewSummariesMode.SPLIT
            canvas.topicsView.mode = ChangeTopicsMode.HIERARCHY
            canvas.showNotes(
                CanvasState(
                    emptyList(),
                    summaries = SummariesCard(original, false, true),
                    topics = TopicsCard(topics, ReviewSummaries(tree), canRun = true),
                ),
            )

            fun item(
                name: String,
                label: String,
            ): JMenuItem {
                val entry = descendants(canvas).single { it.name == name } as javax.swing.JComponent
                return entry.componentPopupMenu.components
                    .filterIsInstance<JMenuItem>()
                    .single { it.text == label }
            }
            canvas.requestResummaryInstructions = { _, _, _ -> "" }
            val staleFill = item("topic:0:storage", "Fill summaries")
            item("summary:${app.identity}", "Resummarize").doClick()
            val versionRequest = launcher.request
            assertFalse(item("topic:0:storage", "Fill summaries").isEnabled)
            staleFill.doClick()
            assertSame(versionRequest, launcher.request)
            assertFalse(canvas.topicSummariesRunning)
            launcher.finish()
            val staleVersion = item("summary:${app.identity}", "Resummarize")
            item("topic:0:storage", "Fill summaries").doClick()
            val topicRequest = launcher.request
            assertTrue(canvas.topicSummariesRunning)
            assertFalse(item("summary:${app.identity}", "Resummarize").isEnabled)
            staleVersion.doClick()
            assertSame(topicRequest, launcher.request)
            launcher.finish()
            assertTrue(item("summary:${app.identity}", "Resummarize").isEnabled)
        } finally {
            canvas.dispose()
        }
    }

    @Test
    fun testLeavesHaveOnlyOneResummaryAction() {
        val actions = ChangeSummaryActions({}, {}, {}, {}, resummarize = { _, _ -> })
        for (node in tree.nodes) {
            val menu = javax.swing.JPopupMenu()
            actions.addEntryItems(menu, node)
            assertEquals(
                if (node.children.isEmpty()) listOf("Resummarize") else listOf("Resummarize", "Resummarize all"),
                menu.components.filterIsInstance<JMenuItem>().map { it.text },
            )
        }
    }

    @Test
    fun testContextVersionsKeepOriginalSwitchPerTabAndDeleteAcrossTabs() {
        val launcher = ContextLauncher()
        val canvas = canvas(launcher)
        try {
            assertFalse(button(canvas, 0, "resummarize-with-context").isEnabled)
            openSearch(canvas)
            button(canvas, 1, "resummarize-with-context").doClick()
            assertEquals("Original", launcher.request.query)
            assertEquals(
                setOf("app/", "app/a.kt", "app/b.kt"),
                launcher.request.nodeIds
                    .map { tree[it].location }
                    .toSet(),
            )
            assertEquals(original.text(tree.root.id), launcher.start.text(tree.root.id))
            assertFalse(button(canvas, 1, "resummarize-with-context").isEnabled)
            launcher.finish()
            assertEquals("Original app/", summary(canvas, 0, app.identity).text)
            assertEquals("Context app/", summary(canvas, 1, app.identity).text)
            assertEquals(2, versions(canvas, 0).itemCount)
            assertEquals(0, versions(canvas, 0).selectedIndex)
            assertEquals(1, versions(canvas, 1).selectedIndex)
            versions(canvas, 1).selectedIndex = 0
            assertEquals("Original app/", summary(canvas, 1, app.identity).text)
            versions(canvas, 1).selectedIndex = 1
            versions(canvas, 0).selectedIndex = 1
            assertEquals("Context app/", summary(canvas, 0, app.identity).text)
            // Closing and reopening the summaries card keeps its versions in this review.
            canvas.showNotes(CanvasState(emptyList()))
            canvas.showNotes(CanvasState(emptyList(), summaries = SummariesCard(original, false, true)))
            assertEquals(2, versions(canvas, 0).itemCount)
            button(canvas, 0, "delete-summary-version").doClick()
            assertFalse(hasVersions(canvas, 0))
            assertEquals("Original app/", summary(canvas, 0, app.identity).text)
            tree.nodes.forEach { assertEquals("Original ${it.location}", original.text(it.id)) }
        } finally {
            canvas.dispose()
        }
    }

    @Test
    fun testDeletingRunningVersionCancelsAndIgnoresLateResults() {
        val launcher = ContextLauncher()
        val canvas = canvas(launcher)
        try {
            openSearch(canvas)
            button(canvas, 1, "resummarize-with-context").doClick()
            versions(canvas, 0).selectedIndex = 1
            button(canvas, 1, "delete-summary-version").doClick()
            assertTrue(launcher.job.isCancelled)
            launcher.finish()
            assertFalse(hasVersions(canvas, 0))
            assertFalse(hasVersions(canvas, 1))
            assertEquals("Original app/", summary(canvas, 1, app.identity).text)
        } finally {
            canvas.dispose()
        }
    }

    @Test
    fun testSourceChangesCancelRewriteAndLateResultsCannotReplaceNewSnapshot() {
        val launcher = ContextLauncher()
        val canvas = canvas(launcher)
        try {
            openSearch(canvas)
            button(canvas, 1, "resummarize-with-context").doClick()
            val nextTree = buildSummaryTree(files.map { if (it.path == "app/a.kt") it.copy(fingerprint = "2") else it })
            canvas.updateSummaries(SummariesCard(original.retainedIn(nextTree), false, true))
            assertTrue(launcher.job.isCancelled)
            assertTrue((named(canvas, 1, "summary-version-status") as javax.swing.JLabel).text.startsWith("Source changed"))
            launcher.finish()
            assertTrue((named(canvas, 1, "summary-version-status") as javax.swing.JLabel).text.startsWith("Source changed"))
            assertFalse(descendants(canvas).filterIsInstance<JTextComponent>().any { it.text == "Context app/" })
        } finally {
            canvas.dispose()
        }
    }

    @Test
    fun testFailedRewriteKeepsOriginalAndAllowsAnotherVersion() {
        val launcher = ContextLauncher()
        val canvas = canvas(launcher)
        try {
            openSearch(canvas)
            button(canvas, 1, "resummarize-with-context").doClick()
            launcher.done(Result.failure(IllegalStateException("Unavailable")))
            assertEquals("Unavailable", (named(canvas, 1, "summary-version-status") as javax.swing.JLabel).text)
            assertEquals("Original app/", summary(canvas, 0, app.identity).text)
            assertTrue(button(canvas, 1, "resummarize-with-context").isEnabled)
            button(canvas, 1, "resummarize-with-context").doClick()
            launcher.finish()
            assertEquals(3, versions(canvas, 1).itemCount)
            assertEquals("Context app/", summary(canvas, 1, app.identity).text)
        } finally {
            canvas.dispose()
        }
    }
}
