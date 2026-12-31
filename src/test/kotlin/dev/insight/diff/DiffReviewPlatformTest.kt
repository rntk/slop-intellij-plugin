package dev.insight.diff

import com.google.gson.JsonParser
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.vcs.changes.Change
import com.intellij.openapi.vcs.changes.ContentRevision
import com.intellij.openapi.vcs.history.VcsRevisionNumber
import com.intellij.testFramework.ExtensionTestUtil
import com.intellij.testFramework.FileEditorManagerTestCase
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.ui.InplaceButton
import com.intellij.util.ui.JBUI
import com.intellij.vcsUtil.VcsUtil
import dev.insight.agent.ChatRole
import dev.insight.agent.SourceSide
import dev.insight.agent.ToolChatRunner
import dev.insight.agent.ToolInputException
import dev.insight.callgraph.DiffService
import dev.insight.callgraph.LineChange
import dev.insight.chat.ChatPanel
import dev.insight.codereview.CodeHeatmapFile
import dev.insight.codereview.CodeHeatmapSource
import dev.insight.codereview.CodeMatchFile
import dev.insight.codereview.CodeMatchSource
import dev.insight.context.ContextActionRegistry
import dev.insight.context.ContextData
import dev.insight.context.ContextOrigin
import dev.insight.context.ContextRequest
import dev.insight.context.ContextScopeKind
import dev.insight.context.ReviewDestination
import dev.insight.context.reviewDiffPick
import dev.insight.core.ProjectOpenedSignal
import dev.insight.llm.Completion
import dev.insight.llm.LlmMessage
import dev.insight.llm.LlmRole
import dev.insight.llm.LlmToolCall
import dev.insight.model.CodeFile
import dev.insight.model.ReviewFile
import dev.insight.model.SummaryKind
import dev.insight.review.AtomScope
import dev.insight.review.CanvasTabKey
import dev.insight.review.ReviewDiskCache
import dev.insight.review.ReviewNote
import dev.insight.review.ReviewPipeline
import dev.insight.review.ReviewSourceRange
import dev.insight.review.summarize
import dev.insight.review.ui.ChangeSummaryTreePanel
import dev.insight.review.ui.ChangeTopicHierarchyPanel
import dev.insight.review.ui.ChangeTopicsPanel
import dev.insight.review.ui.DiffSourceEditor
import dev.insight.review.ui.NoteCanvas
import dev.insight.review.ui.RadarChartPanel
import dev.insight.review.ui.ReviewCanvasEditorProvider
import dev.insight.review.ui.ReviewCanvasFile
import dev.insight.review.ui.ReviewSidePages
import dev.insight.review.ui.SourcePreviewViewers
import dev.insight.review.ui.chooseCategorySubView
import dev.insight.review.ui.chooseSummarySubView
import dev.insight.review.ui.chooseView
import dev.insight.review.ui.chooseWordsSubView
import dev.insight.review.ui.shownView
import dev.insight.review.ui.tileStats
import dev.insight.review.ui.viewLabels
import dev.insight.review.ui.viewTileId
import dev.insight.review.ui.viewsEnabled
import dev.insight.review.wall.WallBlockView
import dev.insight.storage.clearDirectory
import dev.insight.testing.pageDescendants
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.BorderLayout
import java.awt.Container
import java.nio.file.Files
import javax.swing.JButton
import javax.swing.JComboBox
import javax.swing.JLabel
import javax.swing.JMenuItem
import javax.swing.JRootPane
import javax.swing.JTree
import javax.swing.SwingUtilities
import javax.swing.tree.TreePath
import kotlin.math.roundToInt

@Suppress("ktlint:standard:function-naming")
class DiffReviewPlatformTest : FileEditorManagerTestCase() {
    fun testSummariesAndTopicsUseIndependentNativeEditorTabs() {
        val tab = DiffReviewWorkspace(project, { emptyList() }, {})
        val manager = FileEditorManager.getInstance(project)
        try {
            tab.update(ReviewSnapshot(listOf(file("native-tabs.kt")), emptyList()))
            tab.state.summarize(
                tab.state.revision,
                tab.state.summaries.tree.nodes
                    .associate { it.id to "Summary" },
            )
            tab.state.assignTopic(tab.state.revision, "native-tabs.kt", "Review>Editors")
            tab.openSummaries()
            val summariesEditor = manager.getEditors(tab.canvasFile).single()
            tab.canvas.summariesView.fuzzy = "preserve this filter"
            chooseView(tab, "Topics")
            val category = tab.categoryScreen(CanvasTabKey.Topics)
            assertTrue(manager.isFileOpen(category.file))
            assertTrue(
                tab.state.pages.visibleTopicPages
                    .isEmpty(),
            )
            assertEquals(listOf("Hierarchy", "Tree", "Radar", "Document"), category.tileGrid.tiles.map { it.title })
            for (page in CanvasTabKey.TopicPage.entries) {
                category.tileGrid.click(viewTileId(page))
                val file = manager.openFiles.filterIsInstance<ReviewCanvasFile>().single { it.name.endsWith("Topics · ${page.mode.label}") }
                val editor = manager.getEditors(file).single()
                val presentation =
                    when (page) {
                        CanvasTabKey.TopicPage.HIERARCHY -> ChangeTopicHierarchyPanel::class.java
                        CanvasTabKey.TopicPage.TREE -> ChangeSummaryTreePanel::class.java
                        CanvasTabKey.TopicPage.RADAR -> RadarChartPanel::class.java
                        CanvasTabKey.TopicPage.DOCUMENT -> ChangeTopicsPanel::class.java
                    }
                val components = pageDescendants(editor.component)
                assertTrue(components.any(presentation::isInstance))
                val target = editor.preferredFocusedComponent!!
                assertTrue(
                    "$page opens with the keys on its content, not on ${target.javaClass.simpleName}",
                    presentation.isInstance(target) || SwingUtilities.getAncestorOfClass(presentation, target) != null,
                )
                assertTrue(components.none { it.name == "topics-mode" })
                assertEquals(page, tab.canvas.selectedKey)
                assertEquals("Topics", shownView(tab))
                assertEquals(viewTileId(page), category.tileGrid.selectedId)
            }
            assertEquals(CanvasTabKey.TopicPage.entries.toSet(), tab.state.pages.visibleTopicPages)
            tab.openTopics()
            val topicsFile = manager.openFiles.filterIsInstance<ReviewCanvasFile>().single { it.name.endsWith("Topics · Hierarchy") }
            val topicsEditor = manager.getEditors(topicsFile).single()
            assertTrue(topicsEditor.preferredFocusedComponent!!.isVisible)
            assertNotSame(tab.canvasFile, topicsFile)
            assertTrue(manager.isFileOpen(tab.canvasFile))
            assertFalse(pageDescendants(summariesEditor.component).any { it is javax.swing.JTabbedPane })
            assertFalse(pageDescendants(topicsEditor.component).any { it is javax.swing.JTabbedPane })
            assertTrue(topicsEditor.preferredFocusedComponent!!.parent is ChangeTopicHierarchyPanel)

            // Rebuilding the review updates both open editors without moving their pages into each other.
            tab.update(ReviewSnapshot(listOf(file("native-tabs.kt")), emptyList()))
            assertTrue(pageDescendants(summariesEditor.component).any { it.name == "summary-split-panels" })
            assertTrue(pageDescendants(topicsEditor.component).filterIsInstance<JLabel>().any { it.text.startsWith("Change topics ·") })
            assertEquals("Diff Review: Split", tab.canvasFile.name)
            assertEquals("Diff Review: Topics · Hierarchy", topicsFile.name)

            manager.closeFile(topicsFile)
            assertTrue(manager.isFileOpen(tab.canvasFile))
            tab.openTopics()
            assertTrue(manager.isFileOpen(topicsFile))
            assertEquals("preserve this filter", tab.canvas.summariesView.fuzzy)
            assertFalse(tab.session.busy)
            tab.state.hide(CanvasTabKey.TopicPage.HIERARCHY)
            tab.update(ReviewSnapshot(listOf(file("native-tabs.kt")), emptyList()))
            assertFalse(manager.isFileOpen(topicsFile))
            assertFalse(topicsFile.isValid)
            assertTrue(CanvasTabKey.TopicPage.DOCUMENT in tab.canvas.pageKeys)
            assertTrue(manager.isFileOpen(tab.canvasFile))
        } finally {
            Disposer.dispose(tab)
        }
        assertTrue(manager.openFiles.none { it is ReviewCanvasFile })
    }

    fun `test the view tiles open each view follow the focused page and reopen a closed page`() {
        val tab = DiffReviewWorkspace(project, { emptyList() }, {})
        val manager = FileEditorManager.getInstance(project)
        try {
            assertEquals(
                listOf(
                    "Diff",
                    "Summaries",
                    "File tree",
                    "Topics",
                    "Deep topics",
                    "Grouping",
                    "Atoms",
                    "Charts",
                    "Constructs",
                    "Heatmap",
                    "Diffs wall",
                    "Words",
                    "Metrics",
                    "Safety",
                    "Moves",
                    "Walkthrough",
                    "Open chat",
                ),
                tab.tileGrid.tiles.map { it.title },
            )
            assertFalse("No files, nothing to open", viewsEnabled(tab))
            assertTrue("The source and chat tiles stay enabled", tab.tileGrid.isTileEnabled("source") && tab.tileGrid.isTileEnabled("chat"))
            tab.update(ReviewSnapshot(listOf(file("a.kt").copy(patch = "@@ -1 +1 @@\n-oldWord\n+newWord\n")), emptyList()))
            assertTrue(viewsEnabled(tab))
            assertEquals("Summaries", shownView(tab))

            // Stats come only from what is already in memory: nothing is counted for a tile before its view counts it.
            assertEquals(listOf("1 file"), tileStats(tab, "source"))
            assertEquals(listOf("0 / 2 summaries written"), tileStats(tab, "view-summaries"))
            assertEquals(listOf("1 file"), tileStats(tab, "view-wall"))
            assertTrue(tileStats(tab, "view-words").isEmpty())
            assertTrue(tileStats(tab, "view-moves").isEmpty())
            assertTrue(tileStats(tab, "view-walkthrough").isEmpty())
            assertTrue(tileStats(tab, "view-metrics").isEmpty())
            assertTrue(tileStats(tab, "view-topics").isEmpty())
            assertTrue(tileStats(tab, "chat").isEmpty())

            chooseWordsSubView(tab, "Word changes")
            PlatformTestUtil.waitWithEventsDispatching("Words should be counted", { tab.state.countedWords != null }, 20)
            assertEquals(listOf("+1 added", "−1 deleted"), tileStats(tab, "view-words"))
            assertTrue(tab.state.isShown(CanvasTabKey.WordChanges))
            assertEquals(CanvasTabKey.WordChanges, tab.canvas.selectedKey)
            chooseView(tab, "Metrics")
            val metricsCategory = tab.categoryScreen(CanvasTabKey.Metrics)
            assertTrue(manager.isFileOpen(metricsCategory.file))
            assertTrue(
                tab.state.pages.visibleMetricPages
                    .isEmpty(),
            )
            assertEquals(listOf("Metrics", "Complexity", "Trend"), metricsCategory.tileGrid.tiles.map { it.title })
            chooseCategorySubView(tab, "Metrics", CanvasTabKey.Metrics, "Metrics")
            assertTrue(tab.state.isShown(CanvasTabKey.MetricPage.METRICS))
            assertEquals(CanvasTabKey.MetricPage.METRICS, tab.canvas.selectedKey)

            dev.insight.review.ui
                .chooseFileTreeSubView(tab, "Hierarchy")
            assertEquals(dev.insight.review.CanvasTabKey.Hierarchy, tab.canvas.selectedKey)
            val hierarchy = manager.openFiles.filterIsInstance<ReviewCanvasFile>().single { it.name.endsWith("Hierarchy") }
            assertTrue(
                pageDescendants(manager.getEditors(hierarchy).single().component)
                    .any { it is dev.insight.review.ui.ChangeSummaryHierarchyPanel },
            )

            tab.reviewDestinations().getValue(dev.insight.context.ReviewDestination.DOCUMENT)()
            assertEquals("File tree", shownView(tab))
            assertEquals(dev.insight.review.CanvasTabKey.Document, tab.canvas.selectedKey)
            val document = manager.openFiles.filterIsInstance<ReviewCanvasFile>().single { it.name.endsWith("Document") }
            assertTrue(
                pageDescendants(manager.getEditors(document).single().component)
                    .any { it is dev.insight.review.ui.ChangeSummaryDocumentPanel },
            )
            assertTrue(manager.isFileOpen(hierarchy))
            assertFalse(tab.session.busy)

            // Focusing a page from the canvas selects its tile without running its open action.
            tab.canvas.focusCard(CanvasTabKey.WordChanges)
            assertEquals("Words", shownView(tab))

            // A tile reopens the page of its view once its editor tab is closed.
            manager.openFiles.filterIsInstance<ReviewCanvasFile>().forEach(manager::closeFile)
            chooseWordsSubView(tab, "Word changes")
            assertTrue(manager.openFiles.any { it is ReviewCanvasFile && it.name.endsWith("Word changes") })

            // While the files refresh nothing can be chosen, and the tiles say why.
            tab.invalidate(false)
            assertFalse(viewsEnabled(tab))
            assertTrue(
                tab.tileGrid.tileComponents
                    .getValue("view-words")
                    .toolTipText
                    .startsWith("Loading"),
            )
            chooseView(tab, "Summaries")
            assertEquals("Words", shownView(tab))
        } finally {
            Disposer.dispose(tab)
        }
    }

    fun testMovesTileOpensCategoryWithChartAndDocumentSubviewTiles() {
        val tab = DiffReviewWorkspace(project, { emptyList() }, {})
        val manager = FileEditorManager.getInstance(project)
        try {
            val moved = "val orderTotal = order.items.sumOf { it.price }\ncheck(orderTotal >= 0)\nrecordTotal(orderTotal)"

            fun change(
                path: String,
                before: String,
                after: String,
            ): ReviewFile =
                file(path).copy(
                    patch = reviewPatch(before, after, listOf(LineChange(0, before.lines().size, 0, after.lines().size))),
                    before = before,
                    after = after,
                )

            val files = listOf(change("Source.kt", moved, "val valid = true"), change("Target.kt", "val old = 1", moved))
            tab.update(ReviewSnapshot(files, emptyList()))

            fun cards(name: String) = pageDescendants(tab.canvas).filter { it.name == name }

            fun charts() = pageDescendants(tab.canvas).filterIsInstance<CodeMoveChart>()

            chooseView(tab, "Moves")
            val category = tab.categoryScreen(CanvasTabKey.Moves)
            assertTrue(manager.isFileOpen(category.file))
            assertEquals("Diff Review: Moves", category.file.name)
            assertEquals(listOf("Chart", "Document"), category.tileGrid.tiles.map { it.title })
            assertTrue(
                tab.state.pages.visibleMovePages
                    .isEmpty(),
            )
            assertFalse(tab.state.movesWanted)

            chooseCategorySubView(tab, "Moves", CanvasTabKey.Moves, "Document")
            assertEquals(setOf(CanvasTabKey.MovePage.DOCUMENT), tab.state.pages.visibleMovePages)
            assertEquals(CanvasTabKey.MovePage.DOCUMENT, tab.canvas.selectedKey)
            assertEquals("Moves", shownView(tab))
            PlatformTestUtil.waitWithEventsDispatching("Moves should be found", { tab.state.foundMoves != null }, 20)
            assertEquals(1, cards("moves-document").size)
            assertEquals(1, pageDescendants(tab.canvas).filterIsInstance<MovesDocumentPanel>().size)
            assertTrue(charts().isEmpty())

            chooseCategorySubView(tab, "Moves", CanvasTabKey.Moves, "Chart")
            assertTrue(tab.state.isShown(CanvasTabKey.MovePage.CHART))
            assertTrue(tab.state.isShown(CanvasTabKey.MovePage.DOCUMENT))
            assertEquals(CanvasTabKey.MovePage.CHART, tab.canvas.selectedKey)
            assertEquals(1, charts().size)
            assertEquals(1, cards("moves-document").size)
            val names = manager.openFiles.filterIsInstance<ReviewCanvasFile>().map { it.name }
            assertTrue(names.toString(), names.containsAll(listOf("Diff Review: Moved code", "Diff Review: Moves · Document")))

            pageDescendants(tab.canvas).filterIsInstance<InplaceButton>().single { it.toolTipText == "Remove moved code" }.doClick()
            assertEquals(setOf(CanvasTabKey.MovePage.DOCUMENT), tab.state.pages.visibleMovePages)
            assertTrue(tab.state.movesWanted)
            assertTrue(charts().isEmpty())
            assertTrue(pageDescendants(tab.canvas).none { it is CodeMoveDetail })
            assertEquals(1, cards("moves-document").size)

            chooseCategorySubView(tab, "Moves", CanvasTabKey.Moves, "Chart")
            (cards("moves-document-remove").single() as InplaceButton).doClick()
            assertEquals(setOf(CanvasTabKey.MovePage.CHART), tab.state.pages.visibleMovePages)
            assertEquals(1, charts().size)
            assertTrue(cards("moves-document").isEmpty())
        } finally {
            Disposer.dispose(tab)
        }
        assertTrue(manager.openFiles.none { it is ReviewCanvasFile })
    }

    fun testMovesActionOpensThePickedFileAndFindsMovesInBothDirections() {
        val tab = DiffReviewWorkspace(project, { emptyList() }, {})
        try {
            val validate = "val orderTotal = order.items.sumOf { it.price }\ncheck(orderTotal >= 0)\nrecordTotal(orderTotal)"
            val format =
                """
                val customerName = order.customer.name.trim()
                val invoice = createInvoice(order)
                sendInvoice(customerName, invoice)
                """.trimIndent()

            fun change(
                path: String,
                before: String,
                after: String,
            ): ReviewFile =
                file(path).copy(
                    patch = reviewPatch(before, after, listOf(LineChange(0, before.lines().size, 0, after.lines().size))),
                    before = before,
                    after = after,
                )

            val source = change("Source.kt", validate, "val valid = true")
            val intermediate = change("Intermediate.kt", format, validate)
            val destination = change("dest/Receiver.kt", "val ready = true", format)
            val noMoves = change("other/Receiver.kt", "val old = 1", "val new = 2")
            val files = listOf(source, intermediate, destination, noMoves)
            tab.update(ReviewSnapshot(files, emptyList()))

            fun openMoves(
                file: ReviewFile,
                action: String = "review.moves",
            ) {
                val data = ContextData()
                tab.diffSession().addPickerActions(data, file, null)
                val pick = reviewDiffPick(project, ContextOrigin.IDE_DIFF, file, null, SourceSide.AFTER, files, data)
                val picked = pick.candidates.single { it.kind == ContextScopeKind.FILE_DIFF }
                val request = ContextRequest(project, picked, pick.candidates, pick.origin, pick.data, null)
                val actions = ContextActionRegistry.getInstance().actions(request)
                actions.single { it.id == action }.perform(request)
            }

            fun chart() = pageDescendants(tab.canvas).filterIsInstance<CodeMoveChart>().single()

            val firstMove = MoveSelection(source.path, intermediate.path)
            val secondMove = MoveSelection(intermediate.path, destination.path)
            openMoves(destination)
            PlatformTestUtil.waitWithEventsDispatching(
                "Moves should be shown for the picked destination",
                { pageDescendants(tab.canvas).any { it is CodeMoveChart } },
                20,
            )
            assertEquals(CanvasTabKey.MovePage.CHART, tab.canvas.selectedKey)
            assertEquals(listOf(secondMove), chart().links.map { it.selection })
            assertEquals(secondMove, chart().selected)

            openMoves(intermediate)
            assertEquals(setOf(firstMove, secondMove), chart().links.map { it.selection }.toSet())

            openMoves(source)
            assertEquals(source.path, chart().focus)
            assertEquals(firstMove, chart().selected)

            openMoves(noMoves)
            assertTrue(pageDescendants(tab.canvas).none { it is CodeMoveChart })
            assertTrue(pageDescendants(tab.canvas).filterIsInstance<JLabel>().any { it.text == "No moves found for other/Receiver.kt." })

            val filter = pageDescendants(tab.canvas).filterIsInstance<JComboBox<*>>().single { it.name == "move-focus" }
            assertEquals(noMoves.path, filter.selectedItem)
            filter.selectedItem = null
            assertEquals(setOf(firstMove, secondMove), chart().links.map { it.selection }.toSet())

            fun documentPanel() = pageDescendants(tab.canvas).filterIsInstance<MovesDocumentPanel>().single()

            openMoves(destination, "review.moves_document")
            assertEquals(CanvasTabKey.MovePage.DOCUMENT, tab.canvas.selectedKey)
            assertEquals(listOf(intermediate.path), documentPanel().relatedPane.sectionPaths())
            assertEquals(listOf(destination.path), documentPanel().mainPane.sectionPaths())
            assertNull("The chart keeps its own file", chart().focus)

            openMoves(source, "review.moves_document")
            assertEquals(listOf(source.path), documentPanel().mainPane.sectionPaths())

            openMoves(noMoves, "review.moves_document")
            val note = pageDescendants(tab.canvas).single { it.name == "moves-document-empty-file" } as JLabel
            assertEquals("No moves found for other/Receiver.kt.", note.text)
        } finally {
            Disposer.dispose(tab)
        }
    }

    fun testOverviewShortcutOpensWordsAndRefreshKeepsItsSelectedView() {
        val tab = DiffReviewWorkspace(project, { emptyList() }, {})
        val manager = FileEditorManager.getInstance(project)
        try {
            tab.update(ReviewSnapshot(listOf(file("a.kt").copy(patch = "@@ -1 +1 @@\n-oldWord\n+newWord\n")), emptyList()))
            chooseWordsSubView(tab, "Word changes")
            PlatformTestUtil.waitWithEventsDispatching(
                "Word chart should appear",
                { pageDescendants(tab.canvas).filterIsInstance<WordChangeChart>().size == 1 },
                20,
            )
            tab.reviewDestinations().getValue(ReviewDestination.DIFF_OVERVIEW)()
            val overviewFile = manager.openFiles.filterIsInstance<ReviewCanvasFile>().single { it.name.endsWith("Diff overview") }
            assertEquals(CanvasTabKey.DiffOverview, tab.canvas.selectedKey)
            assertEquals("Words", shownView(tab))
            assertEquals(overviewFile, manager.selectedFiles.single())
            assertEquals(1, pageDescendants(tab.canvas).filterIsInstance<DiffOverviewChart>().size)
            tab.update(
                ReviewSnapshot(
                    listOf(file("a.kt").copy(patch = "@@ -1 +1 @@\n-oldWord\n+updatedWord\n", fingerprint = "updated")),
                    emptyList(),
                ),
            )
            PlatformTestUtil.waitWithEventsDispatching(
                "Overview chart should update",
                {
                    pageDescendants(tab.canvas).filterIsInstance<DiffOverviewChart>().singleOrNull()?.changes?.words?.any {
                        it.word ==
                            "updatedWord"
                    } ==
                        true
                },
                20,
            )
            pageDescendants(tab.canvas).filterIsInstance<InplaceButton>().single { it.toolTipText == "Remove diff overview" }.doClick()
            assertFalse(tab.state.isShown(CanvasTabKey.DiffOverview))
            assertTrue(tab.state.isShown(CanvasTabKey.WordChanges))
            assertTrue(pageDescendants(tab.canvas).none { it is DiffOverviewChart })

            pageDescendants(tab.canvas).filterIsInstance<InplaceButton>().single { it.toolTipText == "Remove word changes" }.doClick()
            assertFalse(tab.state.isShown(CanvasTabKey.WordChanges))
            assertTrue(pageDescendants(tab.canvas).none { it is WordChangeChart })

            chooseWordsSubView(tab, "Diff overview")
            tab.clearCanvas()
            assertFalse(tab.state.isShown(CanvasTabKey.DiffOverview))
        } finally {
            Disposer.dispose(tab)
        }
    }

    fun testWordsScopesAndConstructsDoNotCountWordsWhenConstructsIsSelected() {
        val tab = DiffReviewWorkspace(project, { emptyList() }, {})
        try {
            val files =
                listOf(
                    file(
                        "src/a.kt",
                    ).copy(
                        patch = "@@ -1 +1 @@\n-oldOne\n+newOne\n",
                        before = "fun a() = 1\n",
                        after = "fun a(x: Int) = if (x > 0) 1 else 0\n",
                    ),
                    file("src/b.kt").copy(patch = "@@ -1 +1 @@\n-oldTwo\n+newTwo\n", before = "fun b() {}\n", after = "fun b() {}\n"),
                )
            tab.update(ReviewSnapshot(files, emptyList()))
            tab.openWords(CanvasTabKey.WordConstructs)
            PlatformTestUtil.waitWithEventsDispatching(
                "Constructs should be counted",
                { pageDescendants(tab.canvas).filterIsInstance<WordChangeChart>().size == 1 },
                20,
            )
            assertNull("Constructs should not count patch words", tab.state.countedWords)
            assertEquals(
                listOf("if"),
                pageDescendants(tab.canvas)
                    .filterIsInstance<WordChangeChart>()
                    .single()
                    .changes.words
                    .map { it.word },
            )

            tab.chooseWordScope(
                tab.state.wordsModel.scopes
                    .single { it.path == "src/b.kt" },
            )
            assertNull("Scoping in Constructs should not count patch words", tab.state.countedWords)
            assertEquals(
                emptyList<String>(),
                pageDescendants(tab.canvas).filterIsInstance<WordChangeChart>().flatMap {
                    it.changes.words.map { w ->
                        w.word
                    }
                },
            )

            tab.openWords(CanvasTabKey.WordChanges)
            PlatformTestUtil.waitWithEventsDispatching(
                "Scoped words should be counted",
                {
                    pageDescendants(
                        tab.canvas,
                    ).filterIsInstance<WordChangeChart>().any { chart -> chart.changes.words.any { it.word == "newTwo" } }
                },
                20,
            )
        } finally {
            Disposer.dispose(tab)
        }
    }

    fun testDiffsWallKeepsMovedBlocksUntilItsScopeChanges() {
        val tab = DiffReviewWorkspace(project, { emptyList() }, {})
        try {
            val files = listOf("src/a.kt", "src/b.kt", "src/c.kt").map { file(it).copy(patch = "@@ -1 +1 @@\n-old\n+new\n") }
            tab.update(ReviewSnapshot(files, emptyList()))
            chooseView(tab, "Diffs wall")
            assertEquals("Diffs wall", shownView(tab))
            assertNull(
                tab.state.pages.wallScope!!
                    .paths,
            )

            fun blocks() = pageDescendants(tab.canvas).filterIsInstance<WallBlockView>().onEach { it.parent.doLayout() }
            assertEquals(files.map { it.path }, blocks().map { it.block.path })
            val moved = blocks().first()
            val start = moved.location

            fun mouse(
                id: Int,
                x: Int,
                y: Int,
            ) = moved.dispatchEvent(
                java.awt.event.MouseEvent(
                    moved,
                    id,
                    0L,
                    java.awt.event.InputEvent.BUTTON1_DOWN_MASK,
                    x,
                    y,
                    1,
                    false,
                    java.awt.event.MouseEvent.BUTTON1,
                ),
            )
            mouse(java.awt.event.MouseEvent.MOUSE_PRESSED, 5, 5)
            mouse(java.awt.event.MouseEvent.MOUSE_DRAGGED, 405, 305)
            mouse(java.awt.event.MouseEvent.MOUSE_RELEASED, 405, 305)
            val target = java.awt.Point(start.x + 400, start.y + 300)
            // The dragged block comes to front and keeps its place across a canvas rebuild and a return to the wall.
            assertSame(moved, moved.parent.getComponent(0))
            chooseView(tab, "Words")
            chooseView(tab, "Diffs wall")
            assertEquals(target, blocks().single { it.block.path == "src/a.kt" }.location)

            tab.openDiffsWall(listOf(files[2], files[1]), "Subset")
            assertEquals("Diffs wall", shownView(tab))
            assertEquals(
                listOf("src/c.kt", "src/b.kt"),
                tab.state.pages.wallScope!!
                    .paths,
            )
            assertEquals(listOf("src/c.kt", "src/b.kt"), blocks().map { it.block.path })
            assertTrue("A new scope starts with its own first block active", blocks().first().active)
            assertEquals(start, blocks().first().location)
            assertTrue(pageDescendants(tab.canvas).filterIsInstance<JLabel>().any { it.text == "Diffs wall · Subset · 2 files" })

            tab.clearCanvas()
            assertNull(tab.state.pages.wallScope)
            assertTrue(pageDescendants(tab.canvas).none { it is WallBlockView })
        } finally {
            Disposer.dispose(tab)
        }
    }

    fun testDiffsWallShowsAFileSummaryInPlaceOfItsDiffWhenItHasOne() {
        val tab = DiffReviewWorkspace(project, { emptyList() }, {})
        try {
            val files = listOf("src/a.kt", "src/b.kt").map { file(it).copy(patch = "@@ -1 +1 @@\n-old\n+new\n") }
            tab.update(ReviewSnapshot(files, emptyList()))
            chooseView(tab, "Diffs wall")

            fun blocks() = pageDescendants(tab.canvas).filterIsInstance<WallBlockView>().onEach { it.parent.doLayout() }

            fun press(
                block: WallBlockView,
                at: java.awt.Point,
            ) = block.dispatchEvent(
                java.awt.event.MouseEvent(
                    block,
                    java.awt.event.MouseEvent.MOUSE_PRESSED,
                    0L,
                    java.awt.event.InputEvent.BUTTON1_DOWN_MASK,
                    at.x,
                    at.y,
                    1,
                    false,
                    java.awt.event.MouseEvent.BUTTON1,
                ),
            )
            // Without summaries every file still has the link, which asks for its summary; none shows one yet.
            assertTrue(blocks().all { it.summaryToggle != null && !it.showsSummary })

            // The summary arrives while the wall is open; the file without one keeps the link that asks for it.
            val tree = tab.state.summaries.tree
            tab.state.summarize(
                tab.state.revision,
                tree.nodes.filter { it.kind == SummaryKind.FILE && it.path == "src/a.kt" }.associate {
                    it.id to
                        "Adds the new behaviour."
                },
            )
            tab.update(ReviewSnapshot(files, emptyList()))
            val before = blocks().single { it.block.path == "src/a.kt" }.size
            val withSummary = blocks().single { it.block.path == "src/a.kt" }
            assertNotNull(blocks().single { it.block.path == "src/b.kt" }.summaryToggle)
            val link = withSummary.summaryToggle!!
            val at = java.awt.Point(link.centerX.toInt(), link.centerY.toInt())

            press(withSummary, at)
            assertTrue(withSummary.showsSummary)
            assertEquals(before, withSummary.size)
            assertNull(withSummary.lineAt(at.y))
            press(withSummary, at)
            assertFalse(withSummary.showsSummary)
        } finally {
            Disposer.dispose(tab)
        }
    }

    fun testDiffsWallTakesKeyboardFocusAndZoomsToTheBlockTabSelects() {
        val tab = DiffReviewWorkspace(project, { emptyList() }, {})
        try {
            val tall = "@@ -1,300 +1,300 @@\n" + (1..300).joinToString("\n") { "+line $it" } + "\n"
            val files = listOf(file("src/a.kt").copy(patch = tall), file("src/b.kt").copy(patch = "@@ -1 +1 @@\n-old\n+new\n"))
            tab.update(ReviewSnapshot(files, emptyList()))
            chooseView(tab, "Diffs wall")

            fun blocks() = pageDescendants(tab.canvas).filterIsInstance<WallBlockView>()
            val surface = blocks().first().parent as javax.swing.JComponent
            val wallFile =
                FileEditorManager
                    .getInstance(project)
                    .openFiles
                    .filterIsInstance<ReviewCanvasFile>()
                    .single { it.name.endsWith("Diffs wall") }
            assertSame(
                "Opening the wall gives its keyboard surface focus",
                surface,
                FileEditorManager
                    .getInstance(project)
                    .getEditors(wallFile)
                    .single()
                    .preferredFocusedComponent,
            )
            val pane =
                javax.swing.SwingUtilities.getAncestorOfClass(
                    javax.swing.JScrollPane::class.java,
                    surface,
                ) as javax.swing.JScrollPane
            pane.setSize(1400, 900)
            // Headless, the page is laid out by hand.
            pane.doLayout()
            pane.viewport.doLayout()
            surface.doLayout()

            fun zoom() = pageDescendants(tab.canvas).filterIsInstance<JLabel>().single { it.name == "diffs-wall-zoom" }.text

            fun press(stroke: String) =
                surface
                    .getActionForKeyStroke(javax.swing.KeyStroke.getKeyStroke(stroke))!!
                    .actionPerformed(java.awt.event.ActionEvent(surface, 0, null))
            assertTrue(surface.isFocusable)
            assertFalse(
                java.awt.AWTKeyStroke.getAWTKeyStroke("TAB") in
                    surface.getFocusTraversalKeys(java.awt.KeyboardFocusManager.FORWARD_TRAVERSAL_KEYS),
            )
            assertTrue(
                java.awt.AWTKeyStroke.getAWTKeyStroke("ctrl TAB") in
                    surface.getFocusTraversalKeys(java.awt.KeyboardFocusManager.FORWARD_TRAVERSAL_KEYS),
            )
            assertEquals(
                "zoom-in",
                surface.getInputMap(javax.swing.JComponent.WHEN_FOCUSED).get(javax.swing.KeyStroke.getKeyStroke("ctrl EQUALS")),
            )
            assertEquals("100%", zoom())

            val a = blocks().single { it.block.path == "src/a.kt" }
            assertTrue("The first block starts active before Tab is pressed", a.active)

            // Tab zooms to fit the focused block.
            fun expectedFocusZoom(block: WallBlockView): String {
                val margin = block.metrics.gap
                val widthFit = (pane.viewport.width - 2.0 * margin) / block.logical.width
                val heightFit = (pane.viewport.height - 2.0 * margin) / block.logical.height
                return "${(minOf(widthFit, heightFit).coerceIn(1.0, 1.5) * 100).roundToInt()}%"
            }
            val firstFocusZoom = expectedFocusZoom(a)
            press("TAB")
            assertTrue(a.active)
            assertEquals(firstFocusZoom, zoom())
            surface.doLayout()

            // Tab steps in reading order and Escape returns to the overview.
            val b = blocks().single { it.block.path == "src/b.kt" }
            val secondFocusZoom = expectedFocusZoom(b)
            press("TAB")
            assertTrue(b.active && !a.active)
            assertEquals(secondFocusZoom, zoom())
            press("ESCAPE")
            assertEquals("100%", zoom())
            assertTrue(b.active)
            press("ctrl EQUALS")
            assertEquals("125%", zoom())
            press("ctrl 0")
            assertEquals("100%", zoom())
        } finally {
            Disposer.dispose(tab)
        }
    }

    fun `test chat tools point at exact snapshot sides of reviewed files only`() {
        val tab = DiffReviewWorkspace(project, { emptyList() }, {})
        val manager = FileEditorManager.getInstance(project)
        try {
            val source = file("src/deleted-or-historical.kt").copy(before = "old first\nold second", after = "new first\nnew second")
            tab.update(ReviewSnapshot(listOf(source), emptyList()))
            val context = tab.captureContext()
            val tools = diffChatTools(context)
            val names = tools.map { it.definition.name }.toSet()
            assertEquals(
                setOf(
                    "point_to_code",
                    "get_current_diff",
                    "read_diff_files",
                    "find_diff_symbols",
                    "show_diff_source",
                    "add_diff_notes",
                    "get_change_summaries",
                ),
                names,
            )
            val point = tools.single { it.definition.name == "point_to_code" }
            runWithEvents {
                point.call(
                    JsonParser
                        .parseString(
                            """{"path":"${source.path}","line":2,"side":"before","comment":"Removed behavior"}""",
                        ).asJsonObject,
                )
                point.call(JsonParser.parseString("""{"path":"${source.path}","line":1,"end_line":2}""").asJsonObject)
                try {
                    point.call(JsonParser.parseString("""{"path":"outside.kt","line":1}""").asJsonObject)
                    fail("Out-of-scope source must be rejected")
                } catch (_: ToolInputException) {
                }
            }
            val view = manager.openFiles.filterIsInstance<dev.insight.chat.SourcePointsFile>().single()
            assertEquals(listOf(source.before, source.after), view.source.points.map { it.content.text })
            assertEquals(listOf(SourceSide.BEFORE, SourceSide.AFTER), view.source.points.map { it.point.side })
            assertEquals(
                "Removed behavior",
                view.source.points
                    .first()
                    .point.comment,
            )
            pageDescendants(tab.chat).filterIsInstance<JButton>().single { it.text == "New chat" }.doClick()
            assertTrue(tab.session.messages.isEmpty())
            assertFalse(manager.isFileOpen(view))
            assertTrue(view.source.points.isEmpty())
            runWithEvents {
                point.call(JsonParser.parseString("""{"path":"${source.path}","line":1,"comment":"New conversation"}""").asJsonObject)
            }
            assertTrue(manager.isFileOpen(view))
            assertEquals(
                "New conversation",
                view.source.points
                    .single()
                    .point.comment,
            )
            tab.update(ReviewSnapshot(listOf(source.copy(fingerprint = "changed")), emptyList()))
            assertFalse(manager.isFileOpen(view))
            assertTrue(view.source.points.isEmpty())
            runWithEvents {
                try {
                    point.call(JsonParser.parseString("""{"path":"${source.path}","line":1}""").asJsonObject)
                    fail("Stale context")
                } catch (
                    _: ToolInputException,
                ) {
                }
            }
            assertFalse(manager.isFileOpen(view))
        } finally {
            Disposer.dispose(tab)
        }
    }

    fun `test canvas fills native editor and survives closing and reopening independently of chat`() {
        val tab = DiffReviewWorkspace(project, { emptyList() }, {})
        val manager = FileEditorManager.getInstance(project)
        try {
            val file = file("src/a.kt").copy(after = "val a = 1\n")
            tab.update(ReviewSnapshot(listOf(file), emptyList()))
            runWithEvents {
                tab.captureContext().addNotes(listOf(ReviewNote(listOf(file.path), "Keep this card")))
                tab.captureContext().showSource(ReviewSourceRange(file.path, 1, 1))
            }
            val sourceEditor = pageDescendants(tab.canvas).filterIsInstance<DiffSourceEditor>().single().editor
            val chat = tab.chat
            chat.input.text = "Keep this draft"
            tab.canvas.tabs.selectedIndex = 0
            val bounds = tab.canvas.components.map { it.bounds }
            tab.openCanvas()
            tab.openCanvas()
            assertEquals(1, manager.getEditors(tab.canvasFile).size)
            val editor = manager.getEditors(tab.canvasFile).single()
            assertEquals(listOf(tab.canvas.editorPage(dev.insight.review.CanvasTabKey.SummarySplit)), editor.component.components.toList())
            assertEquals("summary-split-tree", editor.preferredFocusedComponent?.name)
            assertFalse(pageDescendants(tab).any { it is NoteCanvas })
            assertFalse(pageDescendants(editor.component).any { it is ChatPanel })

            // Closing the view must not stop a queued reply or dispose the review's source viewers.
            tab.session.send("Keep this queued reply")
            manager.closeFile(tab.canvasFile)
            assertFalse(manager.isFileOpen(tab.canvasFile))
            assertFalse(sourceEditor.isDisposed)
            assertTrue(tab.session.busy)
            assertEquals("Keep this draft", chat.input.text)
            assertEquals(
                "Keep this card",
                tab.state.notes
                    .single()
                    .text,
            )
            tab.openCanvas()
            assertEquals(0, tab.canvas.tabs.selectedIndex)
            assertEquals(bounds, tab.canvas.components.map { it.bounds })
            assertSame(sourceEditor, pageDescendants(tab.canvas).filterIsInstance<DiffSourceEditor>().single().editor)
            tab.session.stop()
            Disposer.dispose(tab)
            assertFalse(manager.isFileOpen(tab.canvasFile))
            assertTrue(sourceEditor.isDisposed)
            assertFalse(editor.isValid)
            assertFalse(ReviewCanvasEditorProvider().accept(project, tab.canvasFile))
        } finally {
            Disposer.dispose(tab)
        }
    }

    fun `test native canvas opens from the hub and review deletion closes its canvas`() {
        val panel = DiffReviewPanel(project)
        JRootPane().contentPane.add(panel)
        val manager = FileEditorManager.getInstance(project)
        try {
            val first = panel.review
            // The Start page opens first, on its list of sources; Start opens the hub with the review and its tiles,
            // and the Diff tile opens the Start page again.
            assertEquals("Review: Start", panel.start.file.name)
            assertTrue(manager.isFileOpen(panel.start.file))
            assertFalse(manager.isFileOpen(panel.hub.file))
            assertFalse(manager.isFileOpen(first.canvasFile))
            assertEquals(
                ReviewDiffMode.entries.map { it.title }.toSet(),
                panel.start.sources.options
                    .map { it.title }
                    .toSet(),
            )
            panel.start.start()
            assertFalse("Start closes the Start page", manager.isFileOpen(panel.start.file))
            assertEquals("Diff Review: Views", panel.hub.file.name)
            assertTrue("Start opens the hub", manager.isFileOpen(panel.hub.file))
            assertFalse(manager.isFileOpen(first.canvasFile))
            first.tileGrid.click("source")
            assertTrue(manager.isFileOpen(panel.start.file))
            manager.closeFile(panel.start.file)
            manager.closeFile(panel.hub.file)
            // Without changed files the view tiles are disabled, so the canvas is opened directly.
            panel.openCanvas(true)
            assertTrue(manager.isFileOpen(first.canvasFile))
            assertTrue(first.state.isShown(CanvasTabKey.SummarySplit))
            assertEquals(dev.insight.review.ReviewSummariesMode.SPLIT, first.canvas.summariesView.mode)
            assertEquals(ReviewDiffMode.LOCAL, first.state.snapshot.comparison.request.mode)
            assertFalse(first.session.busy)
            assertTrue(first.session.messages.none { it.role == ChatRole.USER })
            manager.openFile(first.canvasFile, true)
            assertTrue(withStart(panel).any { it === first })
        } finally {
            Disposer.dispose(panel)
        }
        assertTrue(manager.openFiles.none { it is ReviewCanvasFile })
    }

    fun `test the Start page can list the files while it opens`() {
        val launcher =
            dev.insight.review.ui.ReviewLauncher
                .getInstance(project)
        val manager = FileEditorManager.getInstance(project)
        var preview: Result<Unit>? = null

        // Opening an editor dispatches events, so the page's preview can run before the panel's constructor returns.
        fun previewOnceOpen() {
            if (project.isDisposed || preview != null) return
            if (manager.isFileOpen(launcher.file)) {
                preview = runCatching { launcher.showSources(dev.insight.review.ui.ReviewLauncher.Side.DIFF) }
            } else {
                javax.swing.SwingUtilities.invokeLater(::previewOnceOpen)
            }
        }
        javax.swing.SwingUtilities.invokeLater(::previewOnceOpen)
        val panel = DiffReviewPanel(project)
        try {
            assertNotNull("The page should open, and dispatch events, in the constructor", preview)
            preview?.getOrThrow()
            awaitLoaded(panel)
        } finally {
            preview = preview ?: Result.success(Unit)
            Disposer.dispose(panel)
        }
    }

    fun `test opening the Start page while it opens does not open it again`() {
        val launcher =
            dev.insight.review.ui.ReviewLauncher
                .getInstance(project)
        val manager = FileEditorManager.getInstance(project)
        val panel = DiffReviewPanel(project)
        try {
            awaitLoaded(panel)
            launcher.close()
            var opening = 0
            project.messageBus.connect(panel).subscribe(
                com.intellij.openapi.fileEditor.FileEditorManagerListener.Before.FILE_EDITOR_MANAGER,
                object : com.intellij.openapi.fileEditor.FileEditorManagerListener.Before {
                    override fun beforeFileOpened(
                        source: FileEditorManager,
                        file: com.intellij.openapi.vfs.VirtualFile,
                    ) {
                        // The second review can hear here that the tool window was shown. A second opening would never return.
                        if (file === launcher.file && ++opening == 1) launcher.open()
                    }
                },
            )
            launcher.open()
            assertEquals(1, opening)
            assertTrue(manager.isFileOpen(launcher.file))
            launcher.close()
            launcher.open()
            assertEquals("A closed page opens again", 2, opening)
        } finally {
            Disposer.dispose(panel)
        }
    }

    fun `test a comparison that cannot load brings the Start page back with the reason`() {
        val repository = ReviewRepository(project.basePath!!, listOf("HEAD", "main"))
        ExtensionTestUtil.maskExtensions(
            ReviewDiffProvider.EP_NAME,
            listOf(
                object : ReviewDiffProvider {
                    override suspend fun repositories(project: com.intellij.openapi.project.Project) = listOf(repository)

                    override fun changes(
                        project: com.intellij.openapi.project.Project,
                        request: ReviewDiffRequest,
                    ): ReviewChanges? = if (request.mode == ReviewDiffMode.LOCAL) null else throw java.io.IOException("Unknown revision")
                },
            ),
            testRootDisposable,
        )
        val panel = DiffReviewPanel(project)
        val manager = FileEditorManager.getInstance(project)
        try {
            awaitLoaded(panel)
            val sources = panel.start.sources
            val combo = pageDescendants(sources.fields).filterIsInstance<JComboBox<*>>().single { it.name == "diffRepository" }
            PlatformTestUtil.waitWithEventsDispatching("The repository should be found", { combo.itemCount == 1 }, 10)
            val launcher =
                dev.insight.review.ui.ReviewLauncher
                    .getInstance(project)
            launcher.sourceButtons.getValue("diff-revisions").doClick()
            PlatformTestUtil.waitWithEventsDispatching(
                "Picking the source should say why it has no files",
                { "Unknown revision" in panel.start.status.text },
                10,
            )
            assertEquals("The review stays on its own diff", "diff-local", sources.applied.id)
            assertFalse(panel.review.state.refreshing)
            launcher.sourceButtons.getValue("diff-local").doClick()
            assertTrue(
                panel.start.status.text,
                panel.start.status.text
                    .startsWith("0 files"),
            )
            launcher.sourceButtons.getValue("diff-revisions").doClick()

            launcher.startButton.doClick()
            assertTrue(manager.isFileOpen(panel.hub.file))
            PlatformTestUtil.waitWithEventsDispatching("The Start page should come back", { manager.isFileOpen(panel.start.file) }, 10)
            assertEquals("diff-revisions", sources.applied.id)
            assertTrue(panel.start.status.text, "Unknown revision" in panel.start.status.text)
        } finally {
            Disposer.dispose(panel)
            com.intellij.ide.util.PropertiesComponent
                .getInstance(project)
                .unsetValue(dev.insight.settings.PreferenceKeys.START_SOURCE)
        }
    }

    fun `test startup waits for editor restoration and showing the tool window opens the Start page`() {
        val manager = FileEditorManager.getInstance(project)
        val panel = DiffReviewPanel(project, startupReady = false)
        JRootPane().contentPane.add(panel)
        try {
            val first = panel.review
            assertFalse("Startup must queue opening the Start page", manager.isFileOpen(panel.start.file))
            assertFalse(manager.isFileOpen(first.canvasFile))
            project.service<ProjectOpenedSignal>().markOpened()
            PlatformTestUtil.waitWithEventsDispatching("The Start page must open after startup", {
                manager.isFileOpen(panel.start.file)
            }, 10)
            assertFalse("The views open from their tiles", manager.isFileOpen(first.canvasFile))
            var hidden = 0

            fun shownWindow() =
                object : com.intellij.toolWindow.ToolWindowHeadlessManagerImpl.MockToolWindow(project) {
                    override fun getId() = "Code Review"

                    override fun hide(runnable: Runnable?) {
                        hidden++
                    }

                    override fun hide() {
                        hidden++
                    }
                }.also { Disposer.register(testRootDisposable, it.disposable) }
            manager.closeFile(panel.start.file)
            project.messageBus.syncPublisher(com.intellij.openapi.wm.ex.ToolWindowManagerListener.TOPIC).toolWindowShown(shownWindow())
            assertTrue("Showing the tool window opens the Start page", manager.isFileOpen(panel.start.file))
            assertEquals("The side panel stays hidden until a chat is opened", 1, hidden)
            assertFalse(manager.isFileOpen(first.canvasFile))
            panel.start.start()
            assertTrue("Start opens the hub", manager.isFileOpen(panel.hub.file))
            assertFalse("Start opens the hub, not a view", manager.isFileOpen(first.canvasFile))

            // Showing the tool window again opens the Start page rather than a view.
            manager.closeFile(panel.start.file)
            project.messageBus.syncPublisher(com.intellij.openapi.wm.ex.ToolWindowManagerListener.TOPIC).toolWindowShown(shownWindow())
            assertTrue("Showing the review tool window must reopen a closed Start page", manager.isFileOpen(panel.start.file))
            assertFalse(manager.isFileOpen(first.canvasFile))
            assertEquals(2, hidden)
        } finally {
            Disposer.dispose(panel)
        }
    }

    fun `test open canvas reopens a closed canvas and heals detached editor windows`() {
        val manager =
            com.intellij.openapi.fileEditor.ex.FileEditorManagerEx
                .getInstanceEx(project)
        val panel = DiffReviewPanel(project)
        JRootPane().contentPane.add(panel)
        try {
            awaitLoaded(panel)
            val first = panel.review
            // Without changed files the view tiles are disabled, so the canvas is opened directly.
            panel.openCanvas(true)
            assertTrue("Opening the canvas must show it", manager.isFileOpen(first.canvasFile))
            manager.closeFile(first.canvasFile)
            assertFalse(manager.isFileOpen(first.canvasFile))
            panel.openCanvas(true)
            assertTrue("Opening the canvas must reopen a closed canvas tab", manager.isFileOpen(first.canvasFile))

            // Simulate EditorsSplitters.restoreEditors replacing BorderLayout.CENTER with a new EditorWindow while
            // leaving the earlier EditorWindow (with canvasFile open) detached in splitters.windows and currentWindow.
            val orphaned = manager.currentWindow!!
            val splitters = orphaned.owner
            val scope =
                orphaned.javaClass
                    .getDeclaredField("coroutineScope")
                    .apply { isAccessible = true }
                    .get(orphaned)
            val visible =
                orphaned.javaClass.declaredConstructors
                    .single()
                    .apply { isAccessible = true }
                    .newInstance(splitters, scope) as com.intellij.openapi.fileEditor.impl.EditorWindow
            splitters.add(visible.tabbedPane.component, BorderLayout.CENTER)
            @Suppress("UNCHECKED_CAST")
            val windows =
                splitters.javaClass
                    .getDeclaredField("windows")
                    .apply { isAccessible = true }
                    .get(splitters) as MutableCollection<Any>
            windows.add(visible)
            assertTrue(orphaned.isFileOpen(first.canvasFile))
            assertFalse(visible.isFileOpen(first.canvasFile))
            panel.openCanvas(true)
            assertFalse("Detached window must no longer hold the canvas tab", orphaned.isFileOpen(first.canvasFile))
            assertTrue("Visible editor window must own the reopened canvas tab", visible.isFileOpen(first.canvasFile))
            assertSame(visible, manager.currentWindow)
            assertTrue(
                javax.swing.SwingUtilities.isDescendingFrom(
                    first.canvas.editorPage(dev.insight.review.CanvasTabKey.SummarySplit),
                    visible.tabbedPane.component,
                ),
            )
        } finally {
            Disposer.dispose(panel)
        }
    }

    fun `test repository list reloads when VCS mappings change after opening the panel`() {
        val available =
            java.util.concurrent.atomic
                .AtomicReference(emptyList<ReviewRepository>())
        val loads =
            java.util.concurrent.atomic
                .AtomicInteger()
        ExtensionTestUtil.maskExtensions(
            ReviewDiffProvider.EP_NAME,
            listOf(
                object : ReviewDiffProvider {
                    override suspend fun repositories(project: com.intellij.openapi.project.Project): List<ReviewRepository> {
                        loads.incrementAndGet()
                        return available.get()
                    }

                    override fun changes(
                        project: com.intellij.openapi.project.Project,
                        request: ReviewDiffRequest,
                    ): ReviewChanges? = null
                },
            ),
            testRootDisposable,
        )
        val panel = DiffReviewPanel(project)
        try {
            val combo =
                pageDescendants(panel.start.sources.fields).filterIsInstance<JComboBox<*>>().single { it.name == "diffRepository" }
            PlatformTestUtil.waitWithEventsDispatching("Initial discovery should finish", {
                loads.get() > 0 && withStart(panel).filterIsInstance<JLabel>().any { it.text.startsWith("0 files") }
            }, 10)
            assertEquals(0, combo.itemCount)
            val current = ReviewRepository(project.basePath!!, listOf("HEAD", "main"))
            available.set(listOf(ReviewRepository("/another-root", listOf("HEAD")), current))
            project.messageBus
                .syncPublisher(
                    com.intellij.openapi.vcs.ProjectLevelVcsManager.VCS_CONFIGURATION_CHANGED,
                ).directoryMappingChanged()
            PlatformTestUtil.waitWithEventsDispatching(
                "New roots should appear without a manual refresh",
                { combo.itemCount == 2 },
                10, // seconds
            )
            assertEquals(current.path, (combo.selectedItem as ReviewRepository).path)
        } finally {
            Disposer.dispose(panel)
        }
    }

    fun `test historical loader uses revision content while working tree loader includes editor text`() {
        val psi = myFixture.configureByText("sample.txt", "unsaved working copy\n")
        // The fixture uses an in-memory file, which a local FilePath cannot rediscover by path.
        val path =
            object : com.intellij.openapi.vcs.FilePath by VcsUtil.getFilePath(psi.virtualFile) {
                override fun getVirtualFile() = psi.virtualFile
            }

        fun revision(text: String) =
            object : ContentRevision {
                override fun getFile() = path

                override fun getRevisionNumber() = VcsRevisionNumber.NULL

                override fun getContent() = text
            }
        val change = Change(revision("base content\n"), revision("committed target\n"))
        ExtensionTestUtil.maskExtensions(
            ReviewDiffProvider.EP_NAME,
            listOf(
                object : ReviewDiffProvider {
                    override suspend fun repositories(project: com.intellij.openapi.project.Project) = emptyList<ReviewRepository>()

                    override fun changes(
                        project: com.intellij.openapi.project.Project,
                        request: ReviewDiffRequest,
                    ) = ReviewChanges(
                        listOf(change),
                        ReviewComparison(request, "base-sha", if (request.mode.usesWorkingTree) null else "target-sha"),
                    )
                },
            ),
            testRootDisposable,
        )
        runWithEvents {
            for (mode in listOf(ReviewDiffMode.REVISIONS, ReviewDiffMode.MERGE_BASE, ReviewDiffMode.WORKING_TREE)) {
                val request = ReviewDiffRequest(mode, "/repo", "main", "topic")
                val snapshot = withContext(Dispatchers.IO) { DiffReviewLoader(project).load(emptySet(), request) }
                val file = snapshot.files.single()
                assertEquals("base content\n", file.before)
                assertEquals(if (mode.usesWorkingTree) "unsaved working copy\n" else "committed target\n", file.after)
                assertTrue(file.patch.contains("-base content"))
                assertEquals(mode, snapshot.comparison.request.mode)
                assertTrue(snapshot.untracked.isEmpty())
                val diff = createDiffRequest(project, file)
                assertTrue(diff.contentTitles[0]!!.contains("base-sha"))
                assertTrue(diff.contentTitles[1]!!.contains(if (mode.usesWorkingTree) "Working tree" else "target-sha"))
                val tab = DiffReviewWorkspace(project, { emptyList() }, {})
                try {
                    tab.update(snapshot)
                    val context = tab.captureContext()
                    val data = JsonParser.parseString(context.state(0)).asJsonObject
                    assertEquals(mode.name, data["comparison"].asJsonObject["request"].asJsonObject["mode"].asString)
                    context.showSource(ReviewSourceRange(file.path, 1, 1))
                    assertEquals(
                        file.after!!.trimEnd(),
                        tab.state.sources
                            .single()
                            .text,
                    )
                    context.addNotes(listOf(ReviewNote(listOf(file.path), "Snapshot note")))
                    assertEquals(1, tab.state.notes.size)
                    tab.update(snapshot.copy(comparison = snapshot.comparison.copy(baseRevision = "another-base")))
                    assertEquals(1, tab.state.notes.size)
                    assertEquals(1, tab.state.sources.size)
                    rejected { context.read(listOf(file.path), 0) }
                    tab.update(snapshot.copy(comparison = snapshot.comparison.copy(request = request.copy(base = "another-ref"))))
                    assertTrue(tab.state.notes.isEmpty())
                    assertTrue(tab.state.sources.isEmpty())
                } finally {
                    Disposer.dispose(tab)
                }
            }
        }
    }

    fun `test source tool renders snapshot lines and rejects stale out of scope and closed requests`() {
        val tab = DiffReviewWorkspace(project, { emptyList() }, {})
        try {
            val snapshot =
                ReviewSnapshot(
                    listOf(
                        file("src/a.kt").copy(after = "val a = 1\nprintln(a)\n"),
                        file("src/b.kt").copy(after = "outside"),
                    ),
                    emptyList(),
                )
            tab.update(snapshot)
            val context = tab.captureContext()
            val range = ReviewSourceRange("src/a.kt", 2, 2)
            runWithEvents {
                context.showSource(range)
                val viewer = pageDescendants(tab.canvas).filterIsInstance<DiffSourceEditor>().single().editor
                assertEquals("println(a)", viewer.document.text)
                val data = JsonParser.parseString(context.state(0)).asJsonObject
                assertEquals(1, data["source_blocks_count"].asInt)
                rejected { context.showSource(range.copy(path = "src/b.kt")) }
                tab.update(snapshot.copy(files = listOf(snapshot.files.first().copy(fingerprint = "2", after = "changed"))))
                assertTrue(viewer.isDisposed)
                assertTrue(tab.state.sources.isEmpty())
                rejected { context.showSource(range) }
                val current = tab.captureContext()
                Disposer.dispose(tab)
                rejected { current.showSource(range) }
            }
        } finally {
            Disposer.dispose(tab)
        }
    }

    fun `test opening diffs wall during refresh explains why it cannot open`() {
        val tab = DiffReviewWorkspace(project, { emptyList() }, {})
        val files = listOf(file("src/a.kt"))
        val shown = mutableListOf<com.intellij.notification.Notification>()
        project.messageBus.connect(testRootDisposable).subscribe(
            com.intellij.notification.Notifications.TOPIC,
            object : com.intellij.notification.Notifications {
                override fun notify(notification: com.intellij.notification.Notification) {
                    shown += notification
                }
            },
        )
        try {
            tab.update(ReviewSnapshot(files, emptyList()))
            tab.state.refreshing = true
            tab.openDiffsWall(files, "Selection")
            assertEquals(listOf("The diff is refreshing. Retry after refresh completes."), shown.map { it.content })
            assertNull(tab.state.pages.wallScope)
        } finally {
            Disposer.dispose(tab)
        }
    }

    fun `test block diff button adds native diff card to tab canvas and expires on file change`() {
        val tab = DiffReviewWorkspace(project, { emptyList() }, {})
        try {
            val fileA = file("src/a.kt").copy(before = "val a = 1\n", after = "val a = 2\n")
            val fileB = file("src/b.kt").copy(before = "val b = 1\n", after = "val b = 2\n")
            val snapshot = ReviewSnapshot(listOf(fileA, fileB), emptyList())
            tab.update(snapshot)
            val context = tab.captureContext()
            runWithEvents {
                context.addNotes(listOf(ReviewNote(listOf("src/a.kt"), "Explains A.")))
                val noteKey =
                    tab.canvas.pageKeys
                        .filterIsInstance<dev.insight.review.ReviewNoteKey>()
                        .single()
                val showButton =
                    pageDescendants(tab.canvas.editorPage(noteKey))
                        .filterIsInstance<InplaceButton>()
                        .single { it.toolTipText == "Show diff in tab" }
                // A card first rendered during refresh must not retain an empty destination map.
                tab.state.refreshing = true
                showButton.doClick()
                assertEquals(listOf(fileA), tab.state.diffs)
                val diffViewer = pageDescendants(tab.canvas).filterIsInstance<DiffFileEditor>().single()
                assertEquals(setOf("val a = 1\n", "val a = 2\n"), diffViewer.editors.map { it.document.text }.toSet())
                val data =
                    com.intellij.openapi.actionSystem.impl.Utils
                        .createAsyncDataContext(diffViewer.editors.first().contentComponent)
                val event =
                    com.intellij.testFramework.TestActionEvent
                        .createTestEvent(data)
                val request = event.getData(com.intellij.diff.tools.util.DiffDataKeys.DIFF_REQUEST)!!
                val currentSession = request.getUserData(REVIEW_DIFF_SESSION)!!
                assertTrue(currentSession()!!.destinations.isEmpty())

                // Unchanged evidence for src/a.kt keeps the diff card alive when another file changes.
                val updatedFiles = listOf(fileA, fileB.copy(fingerprint = "2"))
                tab.update(snapshot.copy(files = updatedFiles))
                assertEquals(listOf(fileA), tab.state.diffs)
                assertFalse(diffViewer.isDisposed)
                assertFalse(currentSession()!!.destinations.isEmpty())
                assertEquals(updatedFiles, currentSession()!!.files)

                // Changed evidence for src/a.kt removes and disposes the diff card.
                tab.update(snapshot.copy(files = listOf(fileA.copy(fingerprint = "2"), fileB.copy(fingerprint = "2"))))
                assertTrue(tab.state.diffs.isEmpty())
                assertTrue(diffViewer.isDisposed)
            }
        } finally {
            Disposer.dispose(tab)
        }
    }

    fun `test grouped notes and selected paths cannot truncate file discovery through the tool runner`() {
        val files = (1..60).map { file("src/" + "long-directory/".repeat(5) + "$it.kt") }
        val selected = files.map { it.path }
        val tab = DiffReviewWorkspace(project, { selected }, {})
        try {
            tab.update(ReviewSnapshot(files, emptyList()))
            val notes =
                (0..19).map { index ->
                    ReviewNote(
                        listOf(files.first().path) + files.drop(index + 1).take(29).map { it.path },
                        "\"\\\t\u0001".repeat(40),
                    )
                }
            tab.state.addNotes(tab.state.revision, notes)
            val context = tab.captureContext()
            runWithEvents {
                val discovered = mutableListOf<String>()
                val runner =
                    ToolChatRunner({ request ->
                        val last = request.messages.last()
                        val offset =
                            if (last.role == LlmRole.TOOL) {
                                val json = JsonParser.parseString(last.content).asJsonObject
                                assertTrue(last.content.length <= ToolChatRunner.DEFAULT_MAX_TOOL_RESULT_CHARS)
                                val page = json["files"].asJsonArray.map { it.asJsonObject }
                                assertEquals(files.size, json["selected_count"].asInt)
                                assertTrue(page.all { it["selected"].asBoolean })
                                if (discovered.isEmpty()) {
                                    assertEquals(20, json["notes_count"].asInt)
                                    assertTrue((json["notes"]?.asJsonArray?.size() ?: 0) < 20)
                                    assertTrue(page.first()["has_note"].asBoolean)
                                }
                                discovered += page.map { it["path"].asString }
                                json["next_offset"]?.asInt ?: return@ToolChatRunner Completion("Done.")
                            } else {
                                0
                            }
                        Completion(
                            "",
                            toolCalls =
                                listOf(
                                    LlmToolCall(
                                        "page-$offset",
                                        "get_current_diff",
                                        JsonParser.parseString("""{"offset":$offset}""").asJsonObject,
                                    ),
                                ),
                        )
                    }, diffReviewTools(context))
                runner.run(listOf(LlmMessage.user("List all changed files")))
                assertEquals(selected, discovered)
            }
        } finally {
            Disposer.dispose(tab)
        }
    }

    fun `test unrelated edits preserve tools while changed revisions invalidate them`() {
        val tab = DiffReviewWorkspace(project, { emptyList() }, {})
        try {
            val initial = ReviewSnapshot(listOf(file("src/a.kt"), file("src/b.kt")), emptyList())
            tab.update(initial)
            val context = tab.captureContext()
            // An edit that touches no path leaves the review usable.
            tab.invalidate(stop = true, emptySet())
            assertFalse(tab.state.refreshing)
            runWithEvents {
                context.read(listOf("src/a.kt"), 0)
                context.addNotes(listOf(ReviewNote(listOf("src/a.kt"), "Still valid")))
                val revision = tab.state.revision
                // An edit to a reviewed path blocks stale-data actions until the reload ends.
                tab.invalidate(stop = true, setOf("/project/src/b.kt"))
                assertTrue(tab.state.refreshing)
                rejected { context.read(listOf("src/a.kt"), 0) }
                tab.update(initial)
                assertEquals(revision, tab.state.revision)
                context.read(listOf("src/a.kt"), 0)
                // A refresh with no paths must still invalidate evidence when its revision changes.
                tab.update(initial.copy(files = listOf(file("src/a.kt").copy(patch = "+changed", fingerprint = "2"))))
                rejected { context.read(listOf("src/a.kt"), 0) }
                val current = tab.captureContext()
                tab.invalidate(stop = true, setOf("/project/src/a.kt"))
                rejected { current.read(listOf("src/a.kt"), 0) }
                tab.update(ReviewSnapshot(emptyList(), emptyList()))
                tab.invalidate(stop = true, setOf("src/a.kt", "/project/src/a.kt"))
                assertTrue("Re-including a file also invalidates the review", tab.state.refreshing)
            }
        } finally {
            Disposer.dispose(tab)
        }
    }

    fun `test only intersecting edits stop queued replies`() {
        val tab = DiffReviewWorkspace(project, { emptyList() }, {})
        try {
            tab.update(ReviewSnapshot(listOf(file("src/a.kt"), file("src/b.kt")), emptyList()))
            // Stay on the EDT so the started run cannot contact a backend during this test.
            tab.session.send("Review A")
            assertTrue(tab.session.busy)
            tab.invalidate(stop = true, emptySet())
            assertFalse(tab.session.messages.any { it.text == "Stopped." })
            tab.invalidate(stop = true, setOf("/project/src/a.kt", "/project/src/b.kt"))
            assertTrue(tab.session.messages.any { it.text == "Stopped." })
            tab.update(tab.state.snapshot)
            tab.invalidate(stop = false)
            assertTrue(tab.state.refreshing)
        } finally {
            Disposer.dispose(tab)
        }
    }

    fun `test a chat turn uses the injected completion`() {
        val requests = java.util.concurrent.CopyOnWriteArrayList<dev.insight.llm.CompletionRequest>()
        val tab =
            DiffReviewWorkspace(project, { emptyList() }, {}, complete = {
                requests += it
                Completion("Injected reply.")
            })
        try {
            tab.update(ReviewSnapshot(listOf(file("src/a.kt")), emptyList()))
            tab.session.send("What changed?")
            PlatformTestUtil.waitWithEventsDispatching("The reply should finish", { !tab.session.busy }, 10)
            assertEquals(1, requests.size)
            assertTrue(tab.session.messages.any { it.text == "Injected reply." })
        } finally {
            Disposer.dispose(tab)
        }
    }

    fun `test scheduled walkthrough waits for the diff and runs after the other selected pipeline`() {
        val tab = DiffReviewWorkspace(project, { emptyList() }, {}, complete = { Completion("Done.") })
        try {
            val pipelines = listOf(ReviewPipeline.WALKTHROUGH, ReviewPipeline.SUMMARIES)
            tab.schedule(pipelines)
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
            assertEquals(pipelines.toSet(), tab.scheduledPipelines)
            assertFalse(tab.workBusy)

            tab.update(ReviewSnapshot(listOf(file("src/a.kt").copy(patch = "@@ -1 +1 @@\n-old\n+new\n")), emptyList()))
            PlatformTestUtil.waitWithEventsDispatching(
                "The scheduled pipelines should finish",
                { tab.scheduledPipelines.isEmpty() && !tab.workBusy },
                20,
            )
            assertTrue(tab.state.walkthrough?.complete == true)
            assertFalse("A scheduled walkthrough does not open its view", tab.state.isShown(CanvasTabKey.Walkthrough))
            assertTrue(tab.session.messages.none { it.role == ChatRole.USER })

            val walkthrough = tab.state.walkthrough
            tab.schedule(listOf(ReviewPipeline.WALKTHROUGH))
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
            assertTrue(tab.scheduledPipelines.isEmpty())
            assertFalse("A finished walkthrough is not rebuilt", tab.workBusy)
            assertSame(walkthrough, tab.state.walkthrough)
        } finally {
            Disposer.dispose(tab)
        }
    }

    fun `test the walkthrough view shows every change pending, then runs and lists what the assistant did not link`() {
        val requests = java.util.concurrent.CopyOnWriteArrayList<dev.insight.llm.CompletionRequest>()
        val tab =
            DiffReviewWorkspace(project, { emptyList() }, {}, complete = {
                requests += it
                Completion("Done.")
            })
        try {
            tab.update(ReviewSnapshot(listOf(file("src/a.kt").copy(patch = "@@ -1 +1 @@\n-old\n+new\n")), emptyList()))
            chooseView(tab, "Walkthrough")
            assertEquals(dev.insight.review.CanvasTabKey.Walkthrough, tab.canvas.selectedKey)
            assertNull(tab.state.walkthrough)
            val job = tab.startWalkthrough()!!
            assertSame("A second start joins the run", job, tab.startWalkthrough())
            PlatformTestUtil.waitWithEventsDispatching("The walkthrough should finish", { job.isCompleted }, 20)
            val walkthrough = tab.state.walkthrough!!
            assertTrue(walkthrough.complete)
            assertEquals(dev.insight.diff.walk.HunkStatus.UNLINKED, walkthrough.statusOf("src/a.kt#1"))
            assertTrue(requests.isNotEmpty())
            assertEquals(listOf("0 steps", "0 / 1 changes linked"), tileStats(tab, "view-walkthrough"))

            tab.update(ReviewSnapshot(listOf(file("src/b.kt").copy(patch = "@@ -1 +1 @@\n-x\n+y\n")), emptyList()))
            assertNull("A new diff hides the old walkthrough", tab.state.walkthrough)
        } finally {
            Disposer.dispose(tab)
        }
    }

    fun `test the atoms view summarizes every change and keeps summaries only for unchanged files`() {
        val directory = Files.createTempDirectory("diff-atoms-cache")
        val requested =
            java.util.Collections
                .synchronizedList(mutableListOf<String>())

        fun openTab() =
            DiffReviewWorkspace(project, { emptyList() }, {}, cache = ReviewDiskCache(directory), complete = { request ->
                val path =
                    request.messages
                        .last()
                        .content
                        .lineSequence()
                        .first { it.startsWith("File: ") }
                        .removePrefix("File: ")
                requested += path
                Completion("Changes the value.")
            })
        val tab = openTab()
        try {
            val a = file("src/a.kt").copy(patch = "@@ -1,2 +1,2 @@\n-old\n+new\n keep\n")
            val b = file("src/b.kt").copy(patch = "@@ -4,1 +4,1 @@\n-x\n+y\n", fingerprint = "b1")
            tab.update(ReviewSnapshot(listOf(a, b), emptyList()))
            chooseView(tab, "Atoms")
            assertEquals(dev.insight.review.CanvasTabKey.Atoms, tab.canvas.selectedKey)
            assertTrue(tab.state.isShown(CanvasTabKey.Atoms))
            val status = pageDescendants(tab.canvas).filterIsInstance<JLabel>().single { it.name == "atoms-status" }
            assertTrue(status.text, "not summarized yet" in status.text)
            val job = tab.startAtoms()!!
            assertSame("A second start joins the run", job, tab.startAtoms())
            PlatformTestUtil.waitWithEventsDispatching("The atoms should be summarized", { job.isCompleted }, 20)
            val shown = tab.state.atoms.shownFor(tab.state.snapshot.files)!!
            assertTrue(shown.complete)
            assertEquals(2, shown.total)
            assertEquals(listOf("2 / 2 atoms summarized"), tileStats(tab, "view-atoms"))

            tab.update(ReviewSnapshot(listOf(a, b.copy(patch = "@@ -4,1 +4,1 @@\n-x\n+z\n", fingerprint = "b2")), emptyList()))
            val kept = tab.state.atoms.shownFor(tab.state.snapshot.files)!!
            assertEquals(listOf("src/a.kt"), kept.units.map { it.path })
            assertEquals(listOf("1 / 1 atoms summarized"), tileStats(tab, "view-atoms"))
            val button = pageDescendants(tab.canvas).filterIsInstance<JButton>().single { it.name == "atoms-generate" }
            assertEquals("Continue", button.text)

            requested.clear()
            val reopened = openTab()
            try {
                reopened.update(tab.state.snapshot)
                chooseView(reopened, "Atoms")
                PlatformTestUtil.waitWithEventsDispatching("Unchanged atoms should be restored", {
                    reopened.state.atoms
                        .shownFor(reopened.state.snapshot.files)
                        ?.total == 1
                }, 20)
                assertTrue(requested.isEmpty())
                val continued = reopened.startAtoms()!!
                PlatformTestUtil.waitWithEventsDispatching("Changed atoms should be summarized", { continued.isCompleted }, 20)
                assertEquals(listOf(b.path), requested)
                assertTrue(reopened.state.atoms.isCompleteFor(reopened.state.snapshot.files))
                val cached = reopened.startAtoms()!!
                PlatformTestUtil.waitWithEventsDispatching("A cached run should finish", { cached.isCompleted }, 20)
                assertEquals(listOf(b.path), requested)

                requested.clear()
                val regenerated = reopened.startAtoms(fresh = true)!!
                PlatformTestUtil.waitWithEventsDispatching("Regenerate should refresh all atoms", { regenerated.isCompleted }, 20)
                assertEquals(listOf(a.path, b.path), requested.sorted())
            } finally {
                Disposer.dispose(reopened)
            }
        } finally {
            Disposer.dispose(tab)
            clearDirectory(directory)
        }
    }

    fun `test diff preview reserves room for both sides of a replacement`() {
        val before = (1..10).joinToString("\n") { "old$it" }
        val after = (1..10).joinToString("\n") { "new$it" }
        val patch =
            buildString {
                appendLine("@@ -1,10 +1,10 @@")
                before.lineSequence().forEach { appendLine("-$it") }
                after.lineSequence().forEach { appendLine("+$it") }
            }
        val viewer = DiffFileEditor(file("src/replaced.kt").copy(before = before, after = after, patch = patch), project)
        try {
            val lineHeight = viewer.editors.firstOrNull()?.lineHeight ?: JBUI.scale(18)
            assertTrue(SourcePreviewViewers.naturalHeight(viewer) >= 20 * lineHeight + JBUI.scale(64))
        } finally {
            Disposer.dispose(viewer)
        }
    }

    fun `test large atoms run asks for confirmation for its original scope and cancels when declined`() {
        val directory = Files.createTempDirectory("atoms-large-run")
        var completionCalls = 0
        val tab =
            DiffReviewWorkspace(
                project,
                { emptyList() },
                {},
                cache = ReviewDiskCache(directory),
                complete = {
                    completionCalls++
                    Completion("{}")
                },
            )
        try {
            val patch =
                (0 until 5010).joinToString("\n") { index ->
                    val line = index * 4 + 1
                    "@@ -$line,1 +$line,1 @@\n-old$index\n+new$index"
                }
            val huge = file("src/huge.kt").copy(patch = patch, fingerprint = "huge-1")
            val other = file("src/other.kt")
            val snapshot = ReviewSnapshot(listOf(huge, other), emptyList())
            tab.update(snapshot)
            chooseView(tab, "Atoms")

            var askedRequests = 0
            var askedWhat: String? = null
            var askedScope: String? = null
            tab.confirmLargeRun = { requests, what, scopeLabel ->
                askedRequests = requests
                askedWhat = what
                askedScope = scopeLabel
                false
            }

            val job = tab.startAtoms()!!
            tab.openAtoms(AtomScope("Other topic", setOf(other.path)))
            PlatformTestUtil.waitWithEventsDispatching("Declined atoms run should finish", { job.isCompleted }, 20)

            assertTrue("Expected estimated requests > 500, got $askedRequests", askedRequests > 500)
            assertEquals("atom summaries", askedWhat)
            assertEquals(snapshot.comparison.summary, askedScope)
            assertEquals(0, completionCalls)
            assertNull(tab.state.atoms.shownFor(tab.state.snapshot.files))
        } finally {
            Disposer.dispose(tab)
            clearDirectory(directory)
        }
    }

    fun `test untracked inclusion and exclusion reload the review and leave it usable after the panel refresh`() {
        val panel = DiffReviewPanel(project)
        try {
            awaitLoaded(panel)
            val review = panel.review
            val state = review.state
            state.update(ReviewSnapshot(listOf(file("src/a.kt")), listOf(UntrackedFile("new.kt", "/project/new.kt"))))
            DiffReviewPanel::class.java
                .getDeclaredMethod("renderFiles")
                .apply { isAccessible = true }
                .invoke(panel)
            val untracked = withStart(panel).filterIsInstance<UntrackedFilesTree>().single()
            val untrackedRoot = untracked.model.root as com.intellij.ui.CheckedTreeNode
            val checkbox = untrackedRoot.firstChild as com.intellij.ui.CheckedTreeNode
            repeat(2) {
                untracked.setNodeState(checkbox, !checkbox.isChecked)
                assertTrue("The review reloads with the untracked change", state.refreshing)
                PlatformTestUtil.waitWithEventsDispatching("The review should load", { !state.refreshing }, 10)
                review.captureContext()
            }
        } finally {
            Disposer.dispose(panel)
        }
    }

    fun `test diff file tree folds directories by default and retains expanded directories on refresh`() {
        val panel = DiffReviewPanel(project)
        try {
            awaitLoaded(panel)
            val state = panel.review.state
            val renderFiles =
                DiffReviewPanel::class.java
                    .getDeclaredMethod("renderFiles")
                    .apply { isAccessible = true }
            val page = panel.start.page as Container
            val untracked = pageDescendants(page).filterIsInstance<UntrackedFilesTree>().single()
            val changed = pageDescendants(page).filterIsInstance<JTree>().single { it !== untracked }

            fun folder(name: String) =
                (changed.model.root as javax.swing.tree.DefaultMutableTreeNode)
                    .depthFirstEnumeration()
                    .toList()
                    .filterIsInstance<javax.swing.tree.DefaultMutableTreeNode>()
                    .single { it.userObject == name }

            state.update(ReviewSnapshot(listOf(file("src/a.kt"), file("src/nested/b.kt"), file("README.md")), emptyList()))
            renderFiles.invoke(panel)
            assertFalse(changed.isExpanded(TreePath(folder("src").path)))
            assertFalse(changed.isExpanded(TreePath(folder("nested").path)))

            changed.expandPath(TreePath(folder("src").path))
            state.update(
                ReviewSnapshot(
                    listOf(file("src/a.kt"), file("src/nested/b.kt"), file("other/c.kt"), file("README.md")),
                    emptyList(),
                ),
            )
            renderFiles.invoke(panel)
            assertTrue(changed.isExpanded(TreePath(folder("src").path)))
            assertFalse(changed.isExpanded(TreePath(folder("nested").path)))
            assertFalse(changed.isExpanded(TreePath(folder("other").path)))
        } finally {
            Disposer.dispose(panel)
        }
    }

    fun `test real IDE comparisons produce evidence for empty files EOF changes and deletions`() {
        val cases =
            listOf(
                Triple("", "one\ntwo\n", "+one\n+two\n"),
                Triple("one\ntwo\n", "", "-one\n-two\n"),
                Triple("a\nb\n", "a\nnew\nb\n", "+new\n"),
                Triple("a\nb\n", "a\n", "-b\n"),
                Triple("a\n", "a", "[After: no newline at end of file]"),
                Triple("a", "a\n", "[Before: no newline at end of file]"),
                Triple("", "a", "+a\n"),
                Triple("a", "", "-a\n"),
                Triple("\n", "", "@@ -1,1 +0,0 @@\n"),
                Triple("a\nremove\nb\n", "a\nb\n", "-remove\n"),
            )
        for ((before, after, evidence) in cases) {
            val patch = reviewPatch(before, after, DiffService.lineChanges(before, after))
            assertTrue("<$before> -> <$after>: $patch", evidence in patch)
        }
    }

    fun `test diff panel loads an empty project and owns its chat controls`() {
        val panel = DiffReviewPanel(project)
        try {
            awaitLoaded(panel)
            val buttons = withStart(panel).filterIsInstance<JButton>()
            assertFalse(
                viewsEnabled(panel.review),
            )
            assertTrue(buttons.any { it.text == "Send" })
            assertTrue(buttons.any { it.text == "LLM settings" })
            assertTrue(withStart(panel).filterIsInstance<JLabel>().any { it.text == "Untracked · include in review" })
        } finally {
            Disposer.dispose(panel)
        }
    }

    fun `test files sit on the Start page beside the review controls with its draft notes and chat reset`() {
        val panel = DiffReviewPanel(project)
        JRootPane().contentPane.add(panel)
        try {
            awaitLoaded(panel)
            val chatPage = (panel.layout as BorderLayout).getLayoutComponent(BorderLayout.CENTER) as ReviewSidePages
            val hub = panel.hub.page as Container
            // Laid out offscreen in a root pane, like the side panel used to be; the hub's editor belongs to no window here.
            FileEditorManager.getInstance(project).closeFile(panel.hub.file)
            JRootPane().contentPane.add(hub)
            // The files are browsed on the Start page and the review on the hub; the side panel holds only the chat.
            assertFalse(pageDescendants(chatPage).any { it is JTree })
            assertTrue(pageDescendants(panel.start.page as Container).any { it is JTree })
            assertFalse(pageDescendants(hub).any { it is JTree })
            assertFalse(pageDescendants(hub).any { it is ChatPanel })
            val first = panel.review
            assertTrue(pageDescendants(hub).any { it === first })
            assertTrue(pageDescendants(first).any { it === first.tileGrid })
            assertTrue(pageDescendants(first).none { it is JComboBox<*> })
            assertTrue(pageDescendants(first).none { it is JButton && it.text in viewLabels(first) })
            assertFalse(pageDescendants(first).any { it is ChatPanel })
            val firstChat = first.chat
            assertSame(firstChat, pageDescendants(chatPage).filterIsInstance<ChatPanel>().single())
            firstChat.input.text = "First topic draft"
            val snapshot = ReviewSnapshot(listOf(file("src/a.kt"), file("src/b.kt")), emptyList())
            first.update(snapshot)
            first.state.addNote(first.state.revision, listOf("src/a.kt"), "First note")
            assertEquals("First topic draft", firstChat.input.text)
            assertEquals(
                "First note",
                first.state.notes
                    .single()
                    .text,
            )
            pageDescendants(first.chat).filterIsInstance<JButton>().single { it.text == "New chat" }.doClick()
            panel.hub
                .actionsMenu()
                .components
                .filterIsInstance<JMenuItem>()
                .single { it.text == "Clear canvas" }
                .doClick()
            assertTrue(first.session.messages.isEmpty())
            assertTrue(first.state.notes.isEmpty())
            assertEquals("The review stays the panel's one review", first, panel.review)
        } finally {
            Disposer.dispose(panel)
        }
    }

    fun `test summary split view reopens with completed summaries without regenerating them`() {
        val panel = DiffReviewPanel(project)
        JRootPane().contentPane.add(panel)
        try {
            awaitLoaded(panel)
            val tab = panel.review
            val snapshot = ReviewSnapshot(listOf(file("src/app/a.kt"), file("src/app/b.kt"), file("docs/guide.md")), emptyList())
            tab.update(snapshot)
            assertTrue(withStart(panel).none { it.name == "summary-split-panels" })

            val nodes = tab.state.summaries.tree.nodes
            assertEquals(
                listOf("./", "docs/", "docs/guide.md", "src/", "src/app/", "src/app/a.kt", "src/app/b.kt"),
                nodes.map { it.location },
            )
            tab.state.summarize(tab.state.revision, nodes.associate { it.id to "Summary of ${it.location} & more" })
            val manager = FileEditorManager.getInstance(project)

            fun open() = chooseSummarySubView(tab, "Split")
            manager.closeFile(tab.canvasFile)
            open()
            assertTrue("Summaries must show the canvas editor", manager.isFileOpen(tab.canvasFile))
            assertTrue(tab.state.isShown(CanvasTabKey.SummarySplit))
            assertFalse(tab.session.busy)
            assertEquals(1, pageDescendants(tab.canvas).count { it.name == "summary-split-panels" })
            assertTrue(pageDescendants(tab.canvas).filterIsInstance<JButton>().single { it.text == "Regenerate" }.isEnabled)
            panel.hub
                .actionsMenu()
                .components
                .filterIsInstance<JMenuItem>()
                .single { it.text == "Clear canvas" }
                .doClick()
            assertFalse(tab.state.isShown(CanvasTabKey.SummarySplit))
            assertTrue(pageDescendants(tab.canvas).none { it.name == "summary-split-panels" })
            open()
            assertTrue(tab.state.isShown(CanvasTabKey.SummarySplit))
            assertTrue(tab.state.summaries.complete)
            assertEquals(1, pageDescendants(tab.canvas).count { it.name == "summary-split-panels" })
            assertFalse("Reopening completed summaries must not start a run", tab.workBusy)

            // Stay on the EDT so the queued turn cannot contact a backend during this test.
            pageDescendants(tab.canvas).filterIsInstance<JButton>().single { it.text == "Regenerate" }.doClick()
            assertTrue(tab.workBusy)
            assertTrue("Summaries run outside the chat", tab.session.messages.none { it.role == ChatRole.USER })
            open()
            assertTrue(tab.workBusy)
        } finally {
            Disposer.dispose(panel)
        }
    }

    fun `test tools read and annotate only the reviewed files and closed reviews reject captured tools`() {
        var selection = listOf("src/a.kt", "src/b.kt")
        val tab = DiffReviewWorkspace(project, { selection }, {})
        try {
            val snapshot = ReviewSnapshot(listOf(file("src/a.kt"), file("src/b.kt")), emptyList())
            tab.update(snapshot)
            val context = tab.captureContext()
            selection = listOf("src/b.kt")
            runWithEvents {
                val data = JsonParser.parseString(context.state(0)).asJsonObject
                assertEquals(2, data["total_files"].asInt)
                assertEquals(listOf("src/a.kt", "src/b.kt"), data["selected_paths"].asJsonArray.map { it.asString })
                assertEquals(listOf("src/a.kt", "src/b.kt"), data["files"].asJsonArray.map { it.asJsonObject["path"].asString })
                rejected { context.read(listOf("src/c.kt"), 0) }
                rejected { context.addNotes(listOf(ReviewNote(listOf("src/a.kt", "src/c.kt"), "Not reviewed"))) }
                context.addNotes(listOf(ReviewNote(listOf("src/a.kt"), "Reviewed note")))
                assertEquals(1, tab.state.notes.size)
                Disposer.dispose(tab)
                rejected { context.state(0) }
                rejected { context.read(listOf("src/a.kt"), 0) }
                rejected { context.addNotes(listOf(ReviewNote(listOf("src/a.kt"), "Closed review"))) }
            }
        } finally {
            Disposer.dispose(tab)
        }
    }

    fun `test snapshot inlines small patches omits defaults and reads several files within a budget`() {
        val big = "+" + "x".repeat(9000) + "\n"
        val tab = DiffReviewWorkspace(project, { listOf("src/b.kt") }, {})
        try {
            tab.update(
                ReviewSnapshot(
                    listOf(
                        file("src/a.kt"),
                        file("src/b.kt"),
                        ReviewFile("src/c.kt", "/project/src/c.kt", "src/old.kt", "renamed", big, "1"),
                    ),
                    emptyList(),
                ),
            )
            val context = tab.captureContext()
            runWithEvents {
                val data = JsonParser.parseString(context.state(0, 100)).asJsonObject
                assertFalse(data.has("next_offset") || data.has("notes") || data.has("revision"))
                val files = data["files"].asJsonArray.map { it.asJsonObject }
                assertEquals("-old\n+new\n", files[0]["patch"].asString)
                assertFalse(files[0].has("selected") || files[0].has("has_note") || files[0].has("previous_path"))
                assertTrue(files[1]["selected"].asBoolean)
                assertEquals(big.length, files[2]["patch_characters"].asInt)
                assertEquals("src/old.kt", files[2]["previous_path"].asString)

                val read = JsonParser.parseString(context.read(listOf("src/c.kt", "src/a.kt", "src/b.kt"), 0)).asJsonObject
                val slices = read["files"].asJsonArray.map { it.asJsonObject }
                assertEquals(listOf("src/c.kt", "src/a.kt", "src/b.kt"), slices.map { it["path"].asString })
                assertEquals(6000, slices[0]["next_offset"].asInt)
                assertFalse(read.has("not_read"))

                val added = context.addNotes(listOf(ReviewNote(listOf("src/a.kt", "src/b.kt"), "Changes both.")))
                assertEquals("Added 1 note.", added)
            }
        } finally {
            Disposer.dispose(tab)
        }
    }

    fun `test diff review builds deep topics files and opens deep topics subviews`() {
        val modified = ReviewFile("src/Mod.kt", "/p/src/Mod.kt", null, "modified", "-a\n+b\n", "1", "fun old() {}", "fun updated() {}")
        val deleted = ReviewFile("src/Del.kt", "/p/src/Del.kt", null, "deleted", "-gone\n", "2", "fun gone() {}", null)
        val noSource = ReviewFile("src/Empty.kt", "/p/src/Empty.kt", null, "modified", "", "3", null, null)
        assertEquals(
            listOf(
                CodeFile("src/Mod.kt", "/p/src/Mod.kt", "fun updated() {}"),
                CodeFile("src/Del.kt", "/p/src/Del.kt", "fun gone() {}"),
            ),
            diffDeepTopicsFiles(listOf(modified, deleted, noSource)),
        )
        val local = diffDeepTopicsEvidence(listOf(modified, deleted, noSource))
        assertTrue(local.workingTree)
        assertEquals(setOf("src/Mod.kt", "src/Del.kt"), local.sources.keys)
        assertTrue(local.sources.getValue("src/Mod.kt").isCurrentCheckout())
        assertFalse(local.sources.getValue("src/Del.kt").isCurrentCheckout())
        // A comparison of two revisions keeps its topics out of the live index and navigates the reviewed sides.
        val historical = diffDeepTopicsEvidence(listOf(modified.copy(workingTree = false)))
        assertFalse(historical.workingTree)
        assertFalse(historical.sources.getValue("src/Mod.kt").isCurrentCheckout())

        val tab = DiffReviewWorkspace(project, { emptyList() }, {})
        val manager = FileEditorManager.getInstance(project)
        try {
            tab.update(ReviewSnapshot(listOf(modified, deleted), emptyList()))
            assertTrue(ReviewDestination.DEEP_TOPICS in tab.reviewDestinations())
            assertTrue("Deep topics" in viewLabels(tab))

            chooseView(tab, "Deep topics")
            val category = tab.categoryScreen(CanvasTabKey.DeepTopics)
            assertTrue(manager.isFileOpen(category.file))
            assertTrue(
                tab.state.pages.visibleDeepTopicsPages
                    .isEmpty(),
            )
            val radar = CanvasTabKey.DeepTopicsPage.RADAR
            category.tileGrid.click(viewTileId(radar))
            assertEquals(radar, tab.canvas.selectedKey)
            assertEquals(setOf(radar), tab.state.pages.visibleDeepTopicsPages)
            val file = manager.openFiles.single { it.name == "Diff Review: Deep topics · Radar" }
            val editor = manager.getEditors(file).single()
            PlatformTestUtil.waitWithEventsDispatching("Deep topics should render the selected radar", {
                pageDescendants(editor.component).any { it is RadarChartPanel }
            }, 10)
            assertTrue(pageDescendants(editor.component).none { it.name == "topics-mode" })
            assertEquals("Deep topics", shownView(tab))
        } finally {
            Disposer.dispose(tab)
        }
    }

    fun testSummariesTileOpensCategoryWithFiveSubviewTilesAndNoViewSelector() =
        assertCategoryOpensSubviews(
            "Summaries",
            CanvasTabKey.Summaries,
            listOf(
                Subview("Split", CanvasTabKey.SummarySplit),
                Subview("Outline", CanvasTabKey.SummaryOutline),
                Subview("Explorer", CanvasTabKey.SummaryExplorer),
                Subview("Tree", CanvasTabKey.SummaryTree),
                Subview("Diff", CanvasTabKey.SummaryDiff),
            ),
            prepare = { tab ->
                tab.state.summarize(
                    tab.state.revision,
                    tab.state.summaries.tree.nodes
                        .associate { it.id to "Summary" },
                )
            },
        )

    fun testGroupingTileOpensCategoryWithFourSubviewTabs() {
        val presentations =
            mapOf(
                CanvasTabKey.GroupingPage.HIERARCHY to ChangeTopicHierarchyPanel::class.java,
                CanvasTabKey.GroupingPage.TREE to ChangeSummaryTreePanel::class.java,
                CanvasTabKey.GroupingPage.RADAR to RadarChartPanel::class.java,
                CanvasTabKey.GroupingPage.DOCUMENT to ChangeTopicsPanel::class.java,
            )
        assertCategoryOpensSubviews(
            "Grouping",
            CanvasTabKey.Grouping,
            presentations.keys.map { Subview(it.mode.label, it, "Grouping · ${it.mode.label}") },
            prepare = { tab ->
                tab.state.assignGrouping(tab.state.revision, "a.kt", "Storage > Files")
                assertTrue(
                    tab.state.pages.visibleGroupingPages
                        .isEmpty(),
                )
            },
            opened = { tab, key, editor ->
                val components = pageDescendants(editor)
                assertTrue("$key presentation", components.any(presentations.getValue(key as CanvasTabKey.GroupingPage)::isInstance))
                assertTrue("$key mode selector", components.none { it.name == "topics-mode" })
                assertEquals(viewTileId(key), tab.categoryScreen(CanvasTabKey.Grouping).tileGrid.selectedId)
            },
        ) { tab, manager ->
            assertEquals(presentations.keys, tab.state.pages.visibleGroupingPages)
            val document = CanvasTabKey.GroupingPage.DOCUMENT
            pageDescendants(tab.canvas.editorPage(document))
                .filterIsInstance<InplaceButton>()
                .single { it.toolTipText == "Close Grouping · Document" }
                .doClick()
            assertEquals(presentations.keys - document, tab.state.pages.visibleGroupingPages)
            assertFalse(manager.openFiles.any { it.name == "Diff Review: Grouping · Document" })
            assertTrue(manager.isFileOpen(tab.categoryScreen(CanvasTabKey.Grouping).file))
        }
    }

    fun testWordsTileOpensCategoryWithThreeSubviewTilesAndNoViewSelector() =
        assertCategoryOpensSubviews(
            "Words",
            CanvasTabKey.Words,
            listOf(
                Subview("Word changes", CanvasTabKey.WordChanges),
                Subview("Diff overview", CanvasTabKey.DiffOverview),
                Subview("Constructs", CanvasTabKey.WordConstructs),
            ),
        )

    fun testChartsTileOpensCategoryWithThreeSubviewTiles() =
        assertCategoryOpensSubviews(
            "Charts",
            CanvasTabKey.Charts,
            listOf(
                Subview("Changed lines", CanvasTabKey.ChartLines),
                Subview("Circles", CanvasTabKey.ChartCircles),
                Subview("Radar", CanvasTabKey.ChartRadar),
            ),
        )

    fun testFileTreeTileOpensCategoryWithThreeSubviewTiles() =
        assertCategoryOpensSubviews(
            "File tree",
            CanvasTabKey.FileTree,
            listOf(
                Subview("Hierarchy", CanvasTabKey.Hierarchy),
                Subview("Tree", CanvasTabKey.ChartTree),
                Subview("Document", CanvasTabKey.Document),
            ),
        )

    fun testHeatmapTileOpensCategoryWithHeatmapSubviewTile() {
        val tab = DiffReviewWorkspace(project, { emptyList() }, {})
        val manager = FileEditorManager.getInstance(project)
        try {
            tab.update(ReviewSnapshot(listOf(file("a.kt")), emptyList()))

            chooseView(tab, "Heatmap")
            assertTrue(manager.isFileOpen(tab.categoryScreen(CanvasTabKey.Heatmap).file))
            assertEquals("Diff Review: Heatmap", tab.categoryScreen(CanvasTabKey.Heatmap).file.name)
            assertEquals(
                listOf("Heatmap", "Code match"),
                tab
                    .categoryScreen(CanvasTabKey.Heatmap)
                    .tileGrid.tiles
                    .map { it.title },
            )
            assertEquals("Heatmap", shownView(tab))

            tab.categoryScreen(CanvasTabKey.Heatmap).tileGrid.click(viewTileId(CanvasTabKey.HeatmapPage.HEATMAP))
            val heatmapFile = manager.openFiles.filterIsInstance<CodeHeatmapFile>().single()
            val source = heatmapFile.source as CodeHeatmapSource.ReviewFiles
            assertEquals("diff-review", source.key)

            tab.categoryScreen(CanvasTabKey.Heatmap).tileGrid.click(viewTileId(CanvasTabKey.HeatmapPage.MATCH))
            val matchFile = manager.openFiles.filterIsInstance<CodeMatchFile>().single()
            val matchSource = matchFile.source as CodeMatchSource.ReviewFiles
            assertEquals("diff-review", matchSource.key)
        } finally {
            manager.openFiles.filterIsInstance<CodeHeatmapFile>().forEach(manager::closeFile)
            manager.openFiles.filterIsInstance<CodeMatchFile>().forEach(manager::closeFile)
            Disposer.dispose(tab)
        }
        assertTrue(manager.openFiles.none { it is ReviewCanvasFile })
        assertTrue(manager.openFiles.none { it is CodeHeatmapFile })
        assertTrue(manager.openFiles.none { it is CodeMatchFile })
    }

    private fun file(path: String) = ReviewFile(path, "/project/$path", null, "modified", "-old\n+new\n", "1")

    /** A tile of a category screen: its [title], the [key] of the page it opens and that page's [fileTitle]. */
    private class Subview(
        val title: String,
        val key: CanvasTabKey,
        val fileTitle: String = title,
    )

    /** Opens the [label] category of a one-file review, clicks each of its subview tiles, then disposes the review. */
    private fun assertCategoryOpensSubviews(
        label: String,
        category: CanvasTabKey,
        subviews: List<Subview>,
        prepare: (DiffReviewWorkspace) -> Unit = {},
        opened: (DiffReviewWorkspace, CanvasTabKey, java.awt.Container) -> Unit = { _, _, _ -> },
        finish: (DiffReviewWorkspace, FileEditorManager) -> Unit = { _, _ -> },
    ) {
        val tab = DiffReviewWorkspace(project, { emptyList() }, {})
        val manager = FileEditorManager.getInstance(project)
        try {
            tab.update(ReviewSnapshot(listOf(file("a.kt")), emptyList()))
            prepare(tab)

            chooseView(tab, label)
            val screen = tab.categoryScreen(category)
            assertTrue(manager.isFileOpen(screen.file))
            assertEquals("Diff Review: $label", screen.file.name)
            assertEquals(subviews.map { it.title }, screen.tileGrid.tiles.map { it.title })

            for (subview in subviews) {
                val message = "$label: ${subview.title}"
                screen.tileGrid.click(viewTileId(subview.key))
                assertTrue(message, tab.state.isShown(subview.key))
                assertEquals(message, subview.key, tab.canvas.selectedKey)
                assertEquals(message, label, shownView(tab))
                val openFile =
                    manager.openFiles.filterIsInstance<ReviewCanvasFile>().single { it.name == "Diff Review: ${subview.fileTitle}" }
                opened(tab, subview.key, manager.getEditors(openFile).single().component)
            }
            finish(tab, manager)
        } finally {
            Disposer.dispose(tab)
        }
        assertTrue(manager.openFiles.none { it is ReviewCanvasFile })
    }

    private fun runWithEvents(action: suspend () -> Unit) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.EDT)
        var failure: Throwable? = null
        val job =
            scope.launch {
                try {
                    action()
                } catch (e: Throwable) {
                    failure = e
                }
            }
        try {
            PlatformTestUtil.waitWithEventsDispatching("Review tools should finish", { job.isCompleted }, 5)
            failure?.let { throw it }
        } finally {
            scope.cancel()
        }
    }

    private suspend fun rejected(action: suspend () -> Unit) {
        try {
            action()
            fail("Expected a rejected tool call")
        } catch (_: ToolInputException) {
        }
    }

    private fun awaitLoaded(panel: DiffReviewPanel) =
        PlatformTestUtil.waitWithEventsDispatching("Local changes should load", {
            withStart(panel).filterIsInstance<JLabel>().any { it.text.startsWith("0 files") }
        }, 10)

    /** The side panel, its Start page and its hub in the editor area. */
    private fun withStart(panel: DiffReviewPanel): List<java.awt.Component> =
        pageDescendants(panel) + pageDescendants(panel.start.page as Container) + pageDescendants(panel.hub.page as Container)
}
