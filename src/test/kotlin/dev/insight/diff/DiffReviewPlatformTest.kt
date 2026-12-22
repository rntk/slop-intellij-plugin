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
import dev.insight.chat.ChatPanel
import dev.insight.codereview.CodeFile
import dev.insight.codereview.CodeHeatmapFile
import dev.insight.codereview.CodeHeatmapSource
import dev.insight.codereview.CodeMatchFile
import dev.insight.codereview.CodeMatchSource
import dev.insight.context.ReviewDestination
import dev.insight.core.ProjectOpenedSignal
import dev.insight.llm.Completion
import dev.insight.llm.LlmMessage
import dev.insight.llm.LlmRole
import dev.insight.llm.LlmToolCall
import dev.insight.review.AtomScope
import dev.insight.review.CanvasTabKey
import dev.insight.review.ReviewAtoms
import dev.insight.review.ReviewCanvasEditorProvider
import dev.insight.review.ReviewCanvasFile
import dev.insight.review.ReviewDiskCache
import dev.insight.review.ReviewNote
import dev.insight.review.ReviewPipeline
import dev.insight.review.ReviewSourceRange
import dev.insight.review.ReviewVocabulary
import dev.insight.review.SummaryKind
import dev.insight.review.SummarySegment
import dev.insight.review.SummarySource
import dev.insight.review.atoms.AtomKind
import dev.insight.review.atoms.AtomSummaries
import dev.insight.review.atoms.AtomUnit
import dev.insight.review.atoms.ReviewAtom
import dev.insight.review.summarize
import dev.insight.review.ui.API_LOGS_TOOL
import dev.insight.review.ui.AtomsRunner
import dev.insight.review.ui.CANVAS_SESSIONS_TOOL
import dev.insight.review.ui.ChangeSummaryTreePanel
import dev.insight.review.ui.ChangeTopicHierarchyPanel
import dev.insight.review.ui.ChangeTopicsPanel
import dev.insight.review.ui.DiffSourceEditor
import dev.insight.review.ui.NoteCanvas
import dev.insight.review.ui.REPORT_VIEWER_TOOL
import dev.insight.review.ui.RadarChartPanel
import dev.insight.review.ui.ReviewHubScreen
import dev.insight.review.ui.ReviewSidePages
import dev.insight.review.ui.SourcePreviewViewers
import dev.insight.review.ui.WorkbenchToolPages
import dev.insight.review.ui.chooseCategorySubView
import dev.insight.review.ui.chooseSummarySubView
import dev.insight.review.ui.chooseView
import dev.insight.review.ui.chooseWordsSubView
import dev.insight.review.ui.shownView
import dev.insight.review.ui.tileStats
import dev.insight.review.ui.viewLabels
import dev.insight.review.ui.viewTileId
import dev.insight.review.ui.viewsEnabled
import dev.insight.review.wall.WallView
import dev.insight.settings.ChatSettings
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
import javax.swing.JRootPane
import javax.swing.JTree
import javax.swing.tree.TreePath
import kotlin.math.roundToInt

@Suppress("ktlint:standard:function-naming")
class DiffReviewPlatformTest : FileEditorManagerTestCase() {
    fun testHubOverviewUsesEightyPercentOfHeaderWidth() {
        val hub = ReviewHubScreen(project, ReviewVocabulary.DIFF, {})
        try {
            val overviewRow = hub.overview.parent
            val header = overviewRow.parent
            assertFalse(overviewRow.isVisible)
            hub.showOverview("A summary of the changes. ".repeat(80))
            assertTrue(overviewRow.isVisible)
            for (pageWidth in listOf(1500, 400, 1000)) {
                hub.page.setSize(JBUI.scale(pageWidth), JBUI.scale(600))
                hub.page.doLayout()
                header.doLayout()
                overviewRow.doLayout()
                hub.overview.doLayout()
                val viewport = hub.overview.viewport
                viewport.doLayout()

                assertEquals((header.width * 0.8).roundToInt(), hub.overview.width)
                assertTrue(viewport.width > 0)
                assertEquals(viewport.width, viewport.view.width)
            }
            hub.showOverview(null)
            assertFalse(overviewRow.isVisible)
        } finally {
            Disposer.dispose(hub)
        }
    }

    fun testHubToolsOpenScopeIndependentPagesInTheEditor() {
        var reportViewerOpened = 0
        val hub = ReviewHubScreen(project, ReviewVocabulary.DIFF, { reportViewerOpened++ })
        val manager = FileEditorManager.getInstance(project)
        try {
            assertEquals(
                listOf("Report viewer", "Canvas sessions", "API logs"),
                hub.toolsGrid.tiles.map { it.title },
            )
            hub.toolsGrid.click(REPORT_VIEWER_TOOL)
            assertEquals(1, reportViewerOpened)

            hub.toolsGrid.click(CANVAS_SESSIONS_TOOL)
            assertTrue(manager.openFiles.any { it is ReviewCanvasFile && it.name == WorkbenchToolPages.CANVAS_SESSIONS_TITLE })
            hub.toolsGrid.click(API_LOGS_TOOL)
            assertTrue(manager.openFiles.any { it is ReviewCanvasFile && it.name == WorkbenchToolPages.API_LOGS_TITLE })

            // Opening a tool again reuses its page.
            hub.toolsGrid.click(CANVAS_SESSIONS_TOOL)
            assertEquals(1, manager.openFiles.count { it.name == WorkbenchToolPages.CANVAS_SESSIONS_TITLE })
        } finally {
            manager.openFiles.filterIsInstance<ReviewCanvasFile>().forEach(manager::closeFile)
            Disposer.dispose(hub)
        }
    }

    fun testClosedToolPageIsReleasedAndRebuiltOnReopen() {
        val pages = WorkbenchToolPages.getInstance(project)
        val manager = FileEditorManager.getInstance(project)

        fun openPage() = manager.openFiles.filterIsInstance<ReviewCanvasFile>().single { it.name == WorkbenchToolPages.API_LOGS_TITLE }
        try {
            pages.openApiLogs()
            val first = openPage()
            manager.closeFile(first)
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
            assertFalse("A closed page must be released", first.isValid)
            assertTrue(first.review.isDisposed)

            pages.openApiLogs()
            val second = openPage()
            assertNotSame(first, second)
            assertTrue(second.isValid)
            assertFalse(second.review.isDisposed)
        } finally {
            manager.openFiles.filterIsInstance<ReviewCanvasFile>().forEach(manager::closeFile)
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
        }
    }

    fun testHubApiLogsCheckboxTogglesAndSyncsRecordingSetting() {
        val settings = ChatSettings.getInstance()
        val previous = settings.recordApiTraffic
        settings.recordApiTraffic = false
        val hub1 = ReviewHubScreen(project, ReviewVocabulary.DIFF, {})
        val hub2 = ReviewHubScreen(project, ReviewVocabulary.CODE, {})
        val manager = FileEditorManager.getInstance(project)
        try {
            assertFalse(hub1.apiLogsRecordCheckBox.isSelected)
            assertFalse(hub2.apiLogsRecordCheckBox.isSelected)

            hub1.apiLogsRecordCheckBox.doClick()
            assertTrue(settings.recordApiTraffic)
            assertTrue(hub1.apiLogsRecordCheckBox.isSelected)
            assertTrue(hub2.apiLogsRecordCheckBox.isSelected)
            assertFalse(manager.openFiles.any { it is ReviewCanvasFile && it.name == WorkbenchToolPages.API_LOGS_TITLE })

            settings.recordApiTraffic = false
            assertFalse(hub1.apiLogsRecordCheckBox.isSelected)
            assertFalse(hub2.apiLogsRecordCheckBox.isSelected)

            Disposer.dispose(hub1)
            settings.recordApiTraffic = true
            assertTrue(hub2.apiLogsRecordCheckBox.isSelected)
        } finally {
            settings.recordApiTraffic = previous
            manager.openFiles.filterIsInstance<ReviewCanvasFile>().forEach(manager::closeFile)
            Disposer.dispose(hub1)
            Disposer.dispose(hub2)
        }
    }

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
            assertTrue(tab.state.visibleTopicPages.isEmpty())
            assertEquals(listOf("Hierarchy", "Tree", "Radar", "Document"), category.tileGrid.tiles.map { it.title })
            for (page in CanvasTabKey.TopicPage.entries) {
                category.tileGrid.click(viewTileId(page))
                val file = manager.openFiles.filterIsInstance<ReviewCanvasFile>().single { it.name.endsWith("Topics · ${page.mode.label}") }
                val editor = manager.getEditors(file).single()
                assertSame(tab.canvas.editorPage(page), editor.preferredFocusedComponent)
                val presentation =
                    when (page) {
                        CanvasTabKey.TopicPage.HIERARCHY -> ChangeTopicHierarchyPanel::class.java
                        CanvasTabKey.TopicPage.TREE -> ChangeSummaryTreePanel::class.java
                        CanvasTabKey.TopicPage.RADAR -> RadarChartPanel::class.java
                        CanvasTabKey.TopicPage.DOCUMENT -> ChangeTopicsPanel::class.java
                    }
                val components = descendants(editor.component)
                assertTrue(components.any(presentation::isInstance))
                assertTrue(components.none { it.name == "topics-mode" })
                assertEquals(page, tab.canvas.selectedKey)
                assertEquals("Topics", shownView(tab))
                assertEquals(viewTileId(page), category.tileGrid.selectedId)
            }
            assertEquals(CanvasTabKey.TopicPage.entries.toSet(), tab.state.visibleTopicPages)
            tab.openTopics()
            val topicsFile = manager.openFiles.filterIsInstance<ReviewCanvasFile>().single { it.name.endsWith("Topics · Hierarchy") }
            val topicsEditor = manager.getEditors(topicsFile).single()
            assertTrue(topicsEditor.preferredFocusedComponent!!.isVisible)
            assertNotSame(tab.canvasFile, topicsFile)
            assertTrue(manager.isFileOpen(tab.canvasFile))
            assertFalse(descendants(summariesEditor.component).any { it is javax.swing.JTabbedPane })
            assertFalse(descendants(topicsEditor.component).any { it is javax.swing.JTabbedPane })
            assertSame(tab.canvas.editorPage(CanvasTabKey.TopicPage.HIERARCHY), topicsEditor.preferredFocusedComponent)

            // Rebuilding the review updates both open editors without moving their pages into each other.
            tab.update(ReviewSnapshot(listOf(file("native-tabs.kt")), emptyList()))
            assertTrue(descendants(summariesEditor.component).any { it.name == "summary-split-panels" })
            assertTrue(descendants(topicsEditor.component).filterIsInstance<JLabel>().any { it.text.startsWith("Change topics ·") })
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
            assertTrue(tab.state.visibleMetricPages.isEmpty())
            assertEquals(listOf("Metrics", "Complexity", "Trend"), metricsCategory.tileGrid.tiles.map { it.title })
            chooseCategorySubView(tab, "Metrics", CanvasTabKey.Metrics, "Metrics")
            assertTrue(tab.state.isShown(CanvasTabKey.MetricPage.METRICS))
            assertEquals(CanvasTabKey.MetricPage.METRICS, tab.canvas.selectedKey)
            chooseSummarySubView(tab, "Split")
            assertTrue(tab.state.isShown(CanvasTabKey.SummarySplit))
            assertEquals(dev.insight.review.CanvasTabKey.SummarySplit, tab.canvas.selectedKey)

            dev.insight.review.ui
                .chooseFileTreeSubView(tab, "Hierarchy")
            assertEquals(dev.insight.review.CanvasTabKey.Hierarchy, tab.canvas.selectedKey)
            val hierarchy = manager.openFiles.filterIsInstance<ReviewCanvasFile>().single { it.name.endsWith("Hierarchy") }
            assertTrue(
                descendants(manager.getEditors(hierarchy).single().component)
                    .any { it is dev.insight.review.ui.ChangeSummaryHierarchyPanel },
            )

            tab.reviewDestinations().getValue(dev.insight.context.ReviewDestination.DOCUMENT)()
            assertEquals("File tree", shownView(tab))
            assertEquals(dev.insight.review.CanvasTabKey.Document, tab.canvas.selectedKey)
            val document = manager.openFiles.filterIsInstance<ReviewCanvasFile>().single { it.name.endsWith("Document") }
            assertTrue(
                descendants(manager.getEditors(document).single().component)
                    .any { it is dev.insight.review.ui.ChangeSummaryDocumentPanel },
            )
            assertTrue(manager.isFileOpen(hierarchy))
            assertTrue(manager.isFileOpen(tab.canvasFile))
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

    fun testOverviewShortcutOpensWordsAndRefreshKeepsItsSelectedView() {
        val tab = DiffReviewWorkspace(project, { emptyList() }, {})
        val manager = FileEditorManager.getInstance(project)
        try {
            tab.update(ReviewSnapshot(listOf(file("a.kt").copy(patch = "@@ -1 +1 @@\n-oldWord\n+newWord\n")), emptyList()))
            chooseWordsSubView(tab, "Word changes")
            PlatformTestUtil.waitWithEventsDispatching(
                "Word chart should appear",
                { descendants(tab.canvas).filterIsInstance<WordChangeChart>().size == 1 },
                20,
            )
            tab.reviewDestinations().getValue(ReviewDestination.DIFF_OVERVIEW)()
            val overviewFile = manager.openFiles.filterIsInstance<ReviewCanvasFile>().single { it.name.endsWith("Diff overview") }
            assertEquals(CanvasTabKey.DiffOverview, tab.canvas.selectedKey)
            assertEquals("Words", shownView(tab))
            assertEquals(overviewFile, manager.selectedFiles.single())
            assertEquals(1, descendants(tab.canvas).filterIsInstance<DiffOverviewChart>().size)
            tab.update(
                ReviewSnapshot(
                    listOf(file("a.kt").copy(patch = "@@ -1 +1 @@\n-oldWord\n+updatedWord\n", fingerprint = "updated")),
                    emptyList(),
                ),
            )
            PlatformTestUtil.waitWithEventsDispatching(
                "Overview chart should update",
                {
                    descendants(tab.canvas).filterIsInstance<DiffOverviewChart>().singleOrNull()?.changes?.words?.any {
                        it.word ==
                            "updatedWord"
                    } ==
                        true
                },
                20,
            )
            descendants(tab.canvas).filterIsInstance<InplaceButton>().single { it.toolTipText == "Remove diff overview" }.doClick()
            assertFalse(tab.state.isShown(CanvasTabKey.DiffOverview))
            assertTrue(tab.state.isShown(CanvasTabKey.WordChanges))
            assertTrue(descendants(tab.canvas).none { it is DiffOverviewChart })

            descendants(tab.canvas).filterIsInstance<InplaceButton>().single { it.toolTipText == "Remove word changes" }.doClick()
            assertFalse(tab.state.isShown(CanvasTabKey.WordChanges))
            assertTrue(descendants(tab.canvas).none { it is WordChangeChart })

            chooseWordsSubView(tab, "Diff overview")
            descendants(tab).filterIsInstance<JButton>().single { it.text == "Clear canvas" }.doClick()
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
                { descendants(tab.canvas).filterIsInstance<WordChangeChart>().size == 1 },
                20,
            )
            assertNull("Constructs should not count patch words", tab.state.countedWords)
            assertEquals(
                listOf("if"),
                descendants(tab.canvas)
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
                descendants(tab.canvas).filterIsInstance<WordChangeChart>().flatMap {
                    it.changes.words.map { w ->
                        w.word
                    }
                },
            )

            tab.openWords(CanvasTabKey.WordChanges)
            PlatformTestUtil.waitWithEventsDispatching(
                "Scoped words should be counted",
                {
                    descendants(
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
            assertNull(tab.state.wallScope!!.paths)

            fun blocks() = descendants(tab.canvas).filterIsInstance<WallView.BlockView>().onEach { it.parent.doLayout() }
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
            assertEquals(listOf("src/c.kt", "src/b.kt"), tab.state.wallScope!!.paths)
            assertEquals(listOf("src/c.kt", "src/b.kt"), blocks().map { it.block.path })
            assertTrue("A new scope starts with its own first block active", blocks().first().active)
            assertEquals(start, blocks().first().location)
            assertTrue(descendants(tab.canvas).filterIsInstance<JLabel>().any { it.text == "Diffs wall · Subset · 2 files" })

            descendants(tab).filterIsInstance<JButton>().single { it.text == "Clear canvas" }.doClick()
            assertNull(tab.state.wallScope)
            assertTrue(descendants(tab.canvas).none { it is WallView.BlockView })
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

            fun blocks() = descendants(tab.canvas).filterIsInstance<WallView.BlockView>().onEach { it.parent.doLayout() }

            fun press(
                block: WallView.BlockView,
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

    fun testDiffsWallZoomsStepsThroughBlocksAndCompactsFromTheKeyboard() {
        val tab = DiffReviewWorkspace(project, { emptyList() }, {})
        try {
            val tall = "@@ -1,300 +1,300 @@\n" + (1..300).joinToString("\n") { "+line $it" } + "\n"
            val files = listOf(file("src/a.kt").copy(patch = tall), file("src/b.kt").copy(patch = "@@ -1 +1 @@\n-old\n+new\n"))
            tab.update(ReviewSnapshot(files, emptyList()))
            chooseView(tab, "Diffs wall")

            fun blocks() = descendants(tab.canvas).filterIsInstance<WallView.BlockView>()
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

            fun zoom() = descendants(tab.canvas).filterIsInstance<JLabel>().single { it.name == "diffs-wall-zoom" }.text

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

            // A diff far taller than the viewport opens compact, capped below it.
            val a = blocks().single { it.block.path == "src/a.kt" }
            assertTrue("The first block starts active before Tab is pressed", a.active)
            assertTrue(a.isCompact)
            assertTrue(a.preferredSize.height < pane.height)

            // Tab focuses the card so its body scrolls under the wheel.
            fun expectedFocusZoom(block: WallView.BlockView): String {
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
            val y = a.preferredSize.height / 2
            val before = a.lineAt(y)!!
            a.dispatchEvent(
                java.awt.event.MouseWheelEvent(
                    a,
                    java.awt.event.MouseEvent.MOUSE_WHEEL,
                    0L,
                    0,
                    10,
                    y,
                    0,
                    false,
                    java.awt.event.MouseWheelEvent.WHEEL_UNIT_SCROLL,
                    1,
                    2,
                ),
            )
            assertTrue(a.lineAt(y)!!.new!! > before.new!!)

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

            // C toggles compact on the active block; a short block has nothing to compact.
            press("C")
            assertFalse(b.isCompact)
            press("shift TAB")
            assertTrue(a.active)
            press("C")
            assertFalse(blocks().single { it.block.path == "src/a.kt" }.isCompact)
            press("C")
            assertTrue(blocks().single { it.block.path == "src/a.kt" }.isCompact)
        } finally {
            Disposer.dispose(tab)
        }
    }

    fun `test chat tools point at exact snapshot sides and flow tools require an explicit flow turn`() {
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
            descendants(tab.chat).filterIsInstance<JButton>().single { it.text == "New chat" }.doClick()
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
            val sourceEditor = descendants(tab.canvas).filterIsInstance<DiffSourceEditor>().single().editor
            val chat = tab.chat
            chat.input.text = "Keep this draft"
            tab.canvas.tabs.selectedIndex = 0
            val bounds = tab.canvas.components.map { it.bounds }
            tab.openCanvas()
            tab.openCanvas()
            assertEquals(1, manager.getEditors(tab.canvasFile).size)
            val editor = manager.getEditors(tab.canvasFile).single()
            assertEquals(listOf(tab.canvas.editorPage(dev.insight.review.CanvasTabKey.SummarySplit)), editor.component.components.toList())
            assertSame(tab.canvas.editorPage(dev.insight.review.CanvasTabKey.SummarySplit), editor.preferredFocusedComponent)
            assertFalse(descendants(tab).any { it is NoteCanvas })
            assertFalse(descendants(editor.component).any { it is ChatPanel })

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
            assertSame(sourceEditor, descendants(tab.canvas).filterIsInstance<DiffSourceEditor>().single().editor)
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
            // The Start page opens first, with the diff beside the code scope; Start opens the hub with the review and its tiles,
            // and the Diff tile opens the Start page again.
            assertEquals("Review: Start", panel.start.file.name)
            assertTrue(manager.isFileOpen(panel.start.file))
            assertFalse(manager.isFileOpen(panel.hub.file))
            assertFalse(manager.isFileOpen(first.canvasFile))
            assertTrue(descendants(panel.start.page as Container).filterIsInstance<JComboBox<*>>().any { it.name == "diffMode" })
            panel.start.continueButton.doClick()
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

    fun `test startup waits for editor restoration and open canvas heals detached windows and reopens a closed canvas`() {
        val manager =
            com.intellij.openapi.fileEditor.ex.FileEditorManagerEx
                .getInstanceEx(project)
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
            panel.start.continueButton.doClick()
            assertTrue("Start opens the hub", manager.isFileOpen(panel.hub.file))
            assertFalse("Start opens the hub, not a view", manager.isFileOpen(first.canvasFile))

            // The canvas opens, and reopens once closed; without changed files the view tiles are disabled, so it opens directly.
            val openCanvasButton =
                object {
                    fun doClick() = panel.openCanvas(true)
                }
            openCanvasButton.doClick()
            assertTrue("Opening the canvas must show it", manager.isFileOpen(first.canvasFile))
            manager.closeFile(first.canvasFile)
            assertFalse(manager.isFileOpen(first.canvasFile))
            openCanvasButton.doClick()
            assertTrue("Opening the canvas must reopen a closed canvas tab", manager.isFileOpen(first.canvasFile))

            // Showing the tool window opens the Start page rather than a view.
            manager.closeFile(first.canvasFile)
            assertFalse(manager.isFileOpen(first.canvasFile))
            manager.closeFile(panel.start.file)
            project.messageBus.syncPublisher(com.intellij.openapi.wm.ex.ToolWindowManagerListener.TOPIC).toolWindowShown(shownWindow())
            assertTrue("Showing the review tool window must reopen a closed Start page", manager.isFileOpen(panel.start.file))
            assertFalse(manager.isFileOpen(first.canvasFile))
            assertEquals(2, hidden)
            openCanvasButton.doClick()
            assertTrue(manager.isFileOpen(first.canvasFile))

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
            openCanvasButton.doClick()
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

    fun `test untracked tree groups paths toggles folders and retains collapsed folders on refresh`() {
        val included = linkedSetOf("/project/src/a.kt")
        var changes = 0
        val tree =
            UntrackedFilesTree { file, selected ->
                changes++
                if (selected) included += file.absolutePath else included -= file.absolutePath
            }
        val files =
            listOf(
                UntrackedFile("src/a.kt", "/project/src/a.kt"),
                UntrackedFile("src/nested/b.kt", "/project/src/nested/b.kt"),
                UntrackedFile("README.md", "/project/README.md"),
            )

        fun folder(name: String) =
            (tree.model.root as com.intellij.ui.CheckedTreeNode)
                .depthFirstEnumeration()
                .toList()
                .filterIsInstance<com.intellij.ui.CheckedTreeNode>()
                .single { it.userObject == name }
        tree.showFiles(files, included)
        assertEquals(0, changes)
        val src = folder("src")
        assertEquals(2, src.childCount)
        assertFalse(tree.isExpanded(TreePath(src.path)))
        assertFalse(tree.isExpanded(TreePath(folder("nested").path)))
        assertSame(src, folder("nested").parent)
        tree.setNodeState(src, true)
        assertEquals(files.take(2).map { it.absolutePath }.toSet(), included)
        tree.setNodeState(src, false)
        assertTrue(included.isEmpty())
        tree.expandPath(TreePath(src.path))
        val previousChanges = changes
        tree.showFiles(
            files + UntrackedFile("src/new.kt", "/project/src/new.kt") + UntrackedFile("other/c.kt", "/project/other/c.kt"),
            included,
        )
        assertEquals(previousChanges, changes)
        assertTrue(tree.isExpanded(TreePath(folder("src").path)))
        assertFalse(tree.isExpanded(TreePath(folder("nested").path)))
        assertFalse(tree.isExpanded(TreePath(folder("other").path)))
        tree.collapsePath(TreePath(folder("src").path))
        tree.showFiles(files, included)
        assertFalse(tree.isExpanded(TreePath(folder("src").path)))
        tree.showFiles(emptyList(), emptySet())
        assertEquals(0, (tree.model.root as com.intellij.ui.CheckedTreeNode).childCount)
    }

    fun `test repository controls default to current root and preserve explicit selection on reload`() {
        val controls = DiffReviewSourceControls { }
        val repositories = listOf(ReviewRepository("/other", listOf("HEAD")), ReviewRepository("/current", listOf("HEAD", "main")))
        controls.setRepositories(repositories, "/current")
        val combo = descendants(controls).filterIsInstance<JComboBox<*>>().single { it.name == "diffRepository" }
        assertEquals("/current", (combo.selectedItem as ReviewRepository).path)
        combo.selectedItem = repositories.first()
        controls.setRepositories(repositories, "/current")
        assertEquals("/other", (combo.selectedItem as ReviewRepository).path)
        controls.setRepositories(repositories.drop(1), "/current")
        assertEquals("/current", (combo.selectedItem as ReviewRepository).path)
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
            val combo = descendants(panel.start.page as Container).filterIsInstance<JComboBox<*>>().single { it.name == "diffRepository" }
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

    fun `test diff source controls apply drafts and preserve typed commit expressions`() {
        var applied: ReviewDiffRequest? = null
        val controls = DiffReviewSourceControls { applied = it.validated() }
        controls.setRepositories(listOf(ReviewRepository("/repo", listOf("HEAD", "main", "origin/topic"))))
        val combos = descendants(controls).filterIsInstance<JComboBox<*>>().associateBy { it.name }
        val mode = combos.getValue("diffMode")
        val base = combos.getValue("diffBase")
        val target = combos.getValue("diffTarget")
        mode.selectedItem = ReviewDiffMode.REVISIONS
        base.editor.item = "HEAD~3"
        target.editor.item = "origin/topic"
        assertNull(applied)
        descendants(controls).filterIsInstance<JButton>().single { it.text == "Apply diff" }.doClick()
        assertEquals(ReviewDiffRequest(ReviewDiffMode.REVISIONS, "/repo", "HEAD~3", "origin/topic"), applied)
        // Refreshing the suggestions must retain a manually entered commit expression.
        controls.setRepositories(listOf(ReviewRepository("/repo", listOf("HEAD", "main"))))
        assertEquals("HEAD~3", base.editor.item)
        mode.selectedItem = ReviewDiffMode.LOCAL
        descendants(controls).filterIsInstance<JButton>().single { it.text == "Apply diff" }.doClick()
        assertEquals(ReviewDiffRequest(), applied)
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
                val viewer = descendants(tab.canvas).filterIsInstance<DiffSourceEditor>().single().editor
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
            assertNull(tab.state.wallScope)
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
                    descendants(tab.canvas.editorPage(noteKey))
                        .filterIsInstance<InplaceButton>()
                        .single { it.toolTipText == "Show diff in tab" }
                // A card first rendered during refresh must not retain an empty destination map.
                tab.state.refreshing = true
                showButton.doClick()
                assertEquals(listOf(fileA), tab.state.diffs)
                val diffViewer = descendants(tab.canvas).filterIsInstance<DiffFileEditor>().single()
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
            val status = descendants(tab.canvas).filterIsInstance<JLabel>().single { it.name == "atoms-status" }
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
            val button = descendants(tab.canvas).filterIsInstance<JButton>().single { it.name == "atoms-generate" }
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
            ReviewDiskCache.clearDirectory(directory)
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
            ReviewDiskCache.clearDirectory(directory)
        }
    }

    fun `test resuming atoms run on unchanged snapshot skips extraction and decisions`() {
        val atom1 = ReviewAtom("src/a.kt#1", "src/a.kt", AtomKind.HUNK, "Hunk 1", 1..2, "@@ -1,1 +1,1 @@\n-a\n+b")
        val atom2 = ReviewAtom("src/a.kt#2", "src/a.kt", AtomKind.HUNK, "Hunk 2", 10..11, "@@ -10,1 +10,1 @@\n-c\n+d")
        val unit1 = AtomUnit.of(listOf(atom1))
        val unit2 = AtomUnit.of(listOf(atom2))
        val partial =
            AtomSummaries(
                listOf(unit1, unit2),
                mapOf(
                    unit1.id to dev.insight.review.Summary(listOf(SummarySegment("Changes a.", listOf(SummarySource.Rows(1, 2))))),
                ),
            )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.EDT)
        try {
            val runner = AtomsRunner(project, scope) {}
            val file = file("src/a.kt")
            val stored = ReviewAtoms().apply { save(partial, mapOf(file.path to file.fingerprint)) }
            var extractCalls = 0
            var decisionCalls = 0
            val summarizedDiffs = mutableListOf<String>()
            var saved: AtomSummaries? = null
            val job =
                runner.start(
                    files = listOf(file),
                    stored = stored,
                    current = { true },
                    extract = {
                        extractCalls++
                        listOf(atom1, atom2)
                    },
                    completion = {
                        { request ->
                            summarizedDiffs += request.messages.last().content
                            Completion("Updates line.")
                        }
                    },
                    decisions = {
                        decisionCalls++
                        null
                    },
                    save = { saved = it },
                )!!
            PlatformTestUtil.waitWithEventsDispatching("Resumed atoms run should finish", { job.isCompleted }, 20)
            assertEquals(0, extractCalls)
            assertEquals(0, decisionCalls)
            assertEquals(1, summarizedDiffs.size)
            assertTrue(summarizedDiffs.single().contains("-c\n+d"))
            assertFalse(summarizedDiffs.single().contains("-a\n+b"))
            assertTrue(saved!!.complete)
        } finally {
            scope.cancel()
        }
    }

    fun `test a regeneration that fails before its first batch keeps the shown summaries`() {
        val atom = ReviewAtom("src/a.kt#1", "src/a.kt", AtomKind.HUNK, "Hunk 1", 1..2, "@@ -1,1 +1,1 @@\n-a\n+b")
        val unit = AtomUnit.of(listOf(atom))
        val complete =
            AtomSummaries(
                listOf(unit),
                mapOf(unit.id to dev.insight.review.Summary(listOf(SummarySegment("Changes a.", listOf(SummarySource.Rows(1, 2)))))),
            )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.EDT)
        try {
            val runner = AtomsRunner(project, scope) {}
            val file = file("src/a.kt")
            val fingerprints = mapOf(file.path to file.fingerprint)
            val stored = ReviewAtoms().apply { save(complete, fingerprints) }
            val job =
                runner.start(
                    files = listOf(file),
                    stored = stored,
                    current = { true },
                    extract = { listOf(atom) },
                    completion = { { throw RuntimeException("offline") } },
                    decisions = { null },
                    fresh = true,
                    save = { stored.merge(it, fingerprints) },
                )!!
            PlatformTestUtil.waitWithEventsDispatching("Failed regeneration should finish", { job.isCompleted }, 20)
            assertTrue(stored.isCompleteFor(listOf(file)))
            assertEquals(complete.summary(unit.id), stored.summaries!!.summary(unit.id))
        } finally {
            scope.cancel()
        }
    }

    fun `test untracked inclusion and exclusion reload the review and leave it usable after the panel refresh`() {
        val panel = DiffReviewPanel(project)
        try {
            PlatformTestUtil.waitWithEventsDispatching("Local changes should load", {
                withStart(panel).filterIsInstance<JLabel>().any { it.text.startsWith("0 files") }
            }, 10)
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
            PlatformTestUtil.waitWithEventsDispatching("Local changes should load", {
                withStart(panel).filterIsInstance<JLabel>().any { it.text.startsWith("0 files") }
            }, 10)
            val state = panel.review.state
            val renderFiles =
                DiffReviewPanel::class.java
                    .getDeclaredMethod("renderFiles")
                    .apply { isAccessible = true }
            val page = panel.start.page as Container
            val untracked = descendants(page).filterIsInstance<UntrackedFilesTree>().single()
            val changed = descendants(page).filterIsInstance<JTree>().single { it !== untracked }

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
                "" to "one\ntwo\n",
                "one\ntwo\n" to "",
                "a\nb\n" to "a\nnew\nb\n",
                "a\nb\n" to "a\n",
                "a\n" to "a",
                "a" to "a\n",
                "" to "a",
                "a" to "",
                "\n" to "",
            )
        for ((before, after) in cases) {
            val patch = reviewPatch(before, after, DiffService.lineChanges(before, after))
            assertTrue("Missing evidence for <$before> -> <$after>", patch.isNotEmpty())
        }
        val patch = reviewPatch("a\nremove\nb\n", "a\nb\n", DiffService.lineChanges("a\nremove\nb\n", "a\nb\n"))
        assertTrue(patch, patch.contains("-remove\n"))
    }

    fun `test diff panel loads an empty project and owns its chat controls`() {
        val panel = DiffReviewPanel(project)
        try {
            PlatformTestUtil.waitWithEventsDispatching("Local changes should load", {
                withStart(panel).filterIsInstance<JLabel>().any { it.text.startsWith("0 files") }
            }, 10)
            val buttons = withStart(panel).filterIsInstance<JButton>()
            assertFalse(
                viewsEnabled(panel.review),
            )
            assertTrue(buttons.any { it.text == "Send" })
            assertTrue(buttons.any { it.text == "LLM settings" })
            assertTrue(withStart(panel).filterIsInstance<JLabel>().any { it.text == "Untracked · include in review" })
            val page = panel.start.page as Container
            val untracked = descendants(page).filterIsInstance<UntrackedFilesTree>().single()
            val changed = descendants(page).filterIsInstance<JTree>().single { it !== untracked }

            fun layout(container: Container) {
                container.doLayout()
                container.components.filterIsInstance<Container>().forEach(::layout)
            }
            for ((width, height) in listOf(960 to 720, 760 to 600, 1200 to 800)) {
                page.setSize(width, height)
                layout(page)
                val left = javax.swing.SwingUtilities.convertRectangle(changed.parent, changed.bounds, page)
                val right = javax.swing.SwingUtilities.convertRectangle(untracked.parent, untracked.bounds, page)
                assertTrue("Untracked files stay to the right at $width x $height", right.x >= left.x + left.width)
                assertTrue("Both file trees have usable height at $width x $height", left.height > 100 && right.height > 100)
                assertTrue("Both file trees have usable width at $width x $height", left.width > 150 && right.width > 150)
            }
        } finally {
            Disposer.dispose(panel)
        }
    }

    fun `test files sit on the Start page beside the review controls with its draft notes and chat reset`() {
        val panel = DiffReviewPanel(project)
        JRootPane().contentPane.add(panel)
        try {
            PlatformTestUtil.waitWithEventsDispatching("Local changes should load", {
                withStart(panel).filterIsInstance<JLabel>().any { it.text.startsWith("0 files") }
            }, 10)
            val chatPage = (panel.layout as BorderLayout).getLayoutComponent(BorderLayout.CENTER) as ReviewSidePages
            val hub = panel.hub.page as Container
            // Laid out offscreen in a root pane, like the side panel used to be; the hub's editor belongs to no window here.
            FileEditorManager.getInstance(project).closeFile(panel.hub.file)
            JRootPane().contentPane.add(hub)
            // The files are browsed on the Start page and the review on the hub; the side panel holds only the chat.
            assertFalse(descendants(chatPage).any { it is JTree })
            assertTrue(descendants(panel.start.page as Container).any { it is JTree })
            assertFalse(descendants(hub).any { it is JTree })
            assertFalse(descendants(hub).any { it is ChatPanel })
            val first = panel.review
            assertTrue(descendants(hub).any { it === first })
            assertEquals(
                listOf(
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
                    "Moves",
                    "Walkthrough",
                ),
                viewLabels(first),
            )
            assertTrue(descendants(first).any { it === first.tileGrid })
            assertTrue(descendants(first).none { it is JComboBox<*> })
            assertTrue(descendants(first).none { it is JButton && it.text in viewLabels(first) })
            assertFalse(descendants(first).any { it is ChatPanel })
            val firstChat = first.chat
            assertSame(firstChat, descendants(chatPage).filterIsInstance<ChatPanel>().single())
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
            descendants(first.chat).filterIsInstance<JButton>().single { it.text == "New chat" }.doClick()
            descendants(first).filterIsInstance<JButton>().single { it.text == "Clear canvas" }.doClick()
            assertTrue(first.session.messages.isEmpty())
            assertTrue(first.state.notes.isEmpty())
            assertEquals("The review stays the panel's one review", first, panel.review)
        } finally {
            Disposer.dispose(panel)
        }
    }

    fun `test summaries button opens a canvas card and preserves completed summaries when reopened`() {
        val panel = DiffReviewPanel(project)
        JRootPane().contentPane.add(panel)
        try {
            PlatformTestUtil.waitWithEventsDispatching("Local changes should load", {
                withStart(panel).filterIsInstance<JLabel>().any { it.text.startsWith("0 files") }
            }, 10)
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
            val open =
                object {
                    fun doClick() = chooseSummarySubView(tab, "Split")
                }
            val manager = FileEditorManager.getInstance(project)
            manager.closeFile(tab.canvasFile)
            open.doClick()
            assertTrue("Summaries must show the canvas editor", manager.isFileOpen(tab.canvasFile))
            assertTrue(tab.state.isShown(CanvasTabKey.SummarySplit))
            assertFalse(tab.session.busy)
            assertEquals(1, descendants(tab.canvas).count { it.name == "summary-split-panels" })
            assertTrue(descendants(tab.canvas).filterIsInstance<JButton>().single { it.text == "Regenerate" }.isEnabled)
            descendants(tab).filterIsInstance<JButton>().single { it.text == "Clear canvas" }.doClick()
            assertFalse(tab.state.isShown(CanvasTabKey.SummarySplit))
            assertTrue(descendants(tab.canvas).none { it.name == "summary-split-panels" })
            open.doClick()
            assertTrue(tab.state.isShown(CanvasTabKey.SummarySplit))
            assertTrue(tab.state.summaries.complete)
            assertEquals(1, descendants(tab.canvas).count { it.name == "summary-split-panels" })
            assertFalse("Reopening completed summaries must not start a run", tab.workBusy)

            // Stay on the EDT so the queued turn cannot contact a backend during this test.
            descendants(tab.canvas).filterIsInstance<JButton>().single { it.text == "Regenerate" }.doClick()
            assertTrue(tab.workBusy)
            assertTrue("Summaries run outside the chat", tab.session.messages.none { it.role == ChatRole.USER })
            open.doClick()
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
                val rest =
                    JsonParser
                        .parseString(
                            context.read(listOf("src/c.kt"), 6000),
                        ).asJsonObject["files"]
                        .asJsonArray
                        .single()
                        .asJsonObject
                // A line longer than a page is split; its rest keeps the line's number.
                assertEquals("1|" + big.substring(6000).removeSuffix("\n"), rest["patch"].asString)
                assertTrue(rest["first_line_continues"].asBoolean)
                assertFalse(rest.has("next_offset"))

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
            assertTrue(tab.state.visibleDeepTopicsPages.isEmpty())
            val radar = CanvasTabKey.DeepTopicsPage.RADAR
            category.tileGrid.click(viewTileId(radar))
            assertEquals(radar, tab.canvas.selectedKey)
            assertEquals(setOf(radar), tab.state.visibleDeepTopicsPages)
            val file = manager.openFiles.single { it.name == "Diff Review: Deep topics · Radar" }
            val editor = manager.getEditors(file).single()
            PlatformTestUtil.waitWithEventsDispatching("Deep topics should render the selected radar", {
                descendants(editor.component).any { it is RadarChartPanel }
            }, 10)
            assertTrue(descendants(editor.component).none { it.name == "topics-mode" })
            assertEquals("Deep topics", shownView(tab))
        } finally {
            Disposer.dispose(tab)
        }
    }

    fun testSummariesTileOpensCategoryWithFiveSubviewTilesAndNoViewSelector() {
        val tab = DiffReviewWorkspace(project, { emptyList() }, {})
        val manager = FileEditorManager.getInstance(project)
        try {
            tab.update(ReviewSnapshot(listOf(file("a.kt")), emptyList()))
            tab.state.summarize(
                tab.state.revision,
                tab.state.summaries.tree.nodes
                    .associate { it.id to "Summary" },
            )

            chooseView(tab, "Summaries")
            assertTrue(manager.isFileOpen(tab.categoryScreen(CanvasTabKey.Summaries).file))
            assertEquals("Diff Review: Summaries", tab.categoryScreen(CanvasTabKey.Summaries).file.name)
            assertEquals(
                listOf("Split", "Outline", "Explorer", "Tree", "Diff"),
                tab
                    .categoryScreen(CanvasTabKey.Summaries)
                    .tileGrid.tiles
                    .map { it.title },
            )

            for ((title, key) in listOf(
                "Split" to CanvasTabKey.SummarySplit,
                "Outline" to CanvasTabKey.SummaryOutline,
                "Explorer" to CanvasTabKey.SummaryExplorer,
                "Tree" to CanvasTabKey.SummaryTree,
                "Diff" to CanvasTabKey.SummaryDiff,
            )) {
                tab.categoryScreen(CanvasTabKey.Summaries).tileGrid.click(
                    dev.insight.review.ui
                        .viewTileId(key),
                )
                assertTrue(tab.state.isShown(key))
                assertEquals(key, tab.canvas.selectedKey)
                val openFile = manager.openFiles.filterIsInstance<ReviewCanvasFile>().single { it.name == "Diff Review: $title" }
                assertTrue(manager.isFileOpen(openFile))
                assertTrue(descendants(tab.canvas.editorPage(key)).none { it.name == "summaries-mode" })
            }
        } finally {
            Disposer.dispose(tab)
        }
        assertTrue(manager.openFiles.none { it is ReviewCanvasFile })
    }

    fun testGroupingTileOpensCategoryWithFourSubviewTabs() {
        val tab = DiffReviewWorkspace(project, { emptyList() }, {})
        val manager = FileEditorManager.getInstance(project)
        try {
            tab.update(ReviewSnapshot(listOf(file("grouped.kt")), emptyList()))
            tab.state.assignGrouping(tab.state.revision, "grouped.kt", "Storage > Files")

            chooseView(tab, "Grouping")
            val category = tab.categoryScreen(CanvasTabKey.Grouping)
            assertTrue(manager.isFileOpen(category.file))
            assertEquals("Diff Review: Grouping", category.file.name)
            assertTrue(tab.state.visibleGroupingPages.isEmpty())
            assertEquals(listOf("Hierarchy", "Tree", "Radar", "Document"), category.tileGrid.tiles.map { it.title })

            val presentations =
                mapOf(
                    CanvasTabKey.GroupingPage.HIERARCHY to ChangeTopicHierarchyPanel::class.java,
                    CanvasTabKey.GroupingPage.TREE to ChangeSummaryTreePanel::class.java,
                    CanvasTabKey.GroupingPage.RADAR to RadarChartPanel::class.java,
                    CanvasTabKey.GroupingPage.DOCUMENT to ChangeTopicsPanel::class.java,
                )
            for ((key, presentation) in presentations) {
                category.tileGrid.click(viewTileId(key))
                assertEquals(key, tab.canvas.selectedKey)
                assertEquals("Grouping", shownView(tab))
                assertEquals(viewTileId(key), category.tileGrid.selectedId)
                val editorFile = manager.openFiles.single { it.name == "Diff Review: Grouping · ${key.mode.label}" }
                val components = descendants(manager.getEditors(editorFile).single().component)
                assertTrue(components.any(presentation::isInstance))
                assertTrue(components.none { it.name == "topics-mode" })
            }
            assertEquals(presentations.keys, tab.state.visibleGroupingPages)

            val document = CanvasTabKey.GroupingPage.DOCUMENT
            descendants(tab.canvas.editorPage(document))
                .filterIsInstance<InplaceButton>()
                .single { it.toolTipText == "Close Grouping · Document" }
                .doClick()
            assertEquals(presentations.keys - document, tab.state.visibleGroupingPages)
            assertFalse(manager.openFiles.any { it.name == "Diff Review: Grouping · Document" })
            assertTrue(manager.isFileOpen(category.file))
        } finally {
            Disposer.dispose(tab)
        }
        assertTrue(manager.openFiles.none { it is ReviewCanvasFile })
    }

    fun testWordsTileOpensCategoryWithThreeSubviewTilesAndNoViewSelector() {
        val tab = DiffReviewWorkspace(project, { emptyList() }, {})
        val manager = FileEditorManager.getInstance(project)
        try {
            tab.update(ReviewSnapshot(listOf(file("a.kt")), emptyList()))

            chooseView(tab, "Words")
            assertTrue(manager.isFileOpen(tab.categoryScreen(CanvasTabKey.Words).file))
            assertEquals("Diff Review: Words", tab.categoryScreen(CanvasTabKey.Words).file.name)
            assertEquals(
                listOf("Word changes", "Diff overview", "Constructs"),
                tab
                    .categoryScreen(CanvasTabKey.Words)
                    .tileGrid.tiles
                    .map { it.title },
            )

            for ((title, key) in listOf(
                "Word changes" to CanvasTabKey.WordChanges,
                "Diff overview" to CanvasTabKey.DiffOverview,
                "Constructs" to CanvasTabKey.WordConstructs,
            )) {
                tab.categoryScreen(CanvasTabKey.Words).tileGrid.click(
                    dev.insight.review.ui
                        .viewTileId(key),
                )
                assertTrue(tab.state.isShown(key))
                assertEquals(key, tab.canvas.selectedKey)
                assertEquals("Words", shownView(tab))
                val openFile = manager.openFiles.filterIsInstance<ReviewCanvasFile>().single { it.name == "Diff Review: $title" }
                assertTrue(manager.isFileOpen(openFile))
                assertTrue(descendants(tab.canvas.editorPage(key)).none { it.name == "words-view" })
            }
        } finally {
            Disposer.dispose(tab)
        }
        assertTrue(manager.openFiles.none { it is ReviewCanvasFile })
    }

    fun testChartsTileOpensCategoryWithThreeSubviewTilesAndNoChartSelector() {
        val tab = DiffReviewWorkspace(project, { emptyList() }, {})
        val manager = FileEditorManager.getInstance(project)
        try {
            tab.update(ReviewSnapshot(listOf(file("a.kt")), emptyList()))

            chooseView(tab, "Charts")
            assertTrue(manager.isFileOpen(tab.categoryScreen(CanvasTabKey.Charts).file))
            assertEquals("Diff Review: Charts", tab.categoryScreen(CanvasTabKey.Charts).file.name)
            assertEquals(
                listOf("Changed lines", "Circles", "Radar"),
                tab
                    .categoryScreen(CanvasTabKey.Charts)
                    .tileGrid.tiles
                    .map { it.title },
            )

            for ((title, key) in listOf(
                "Changed lines" to CanvasTabKey.ChartLines,
                "Circles" to CanvasTabKey.ChartCircles,
                "Radar" to CanvasTabKey.ChartRadar,
            )) {
                tab.categoryScreen(CanvasTabKey.Charts).tileGrid.click(
                    dev.insight.review.ui
                        .viewTileId(key),
                )
                assertTrue(tab.state.isShown(key))
                assertEquals(key, tab.canvas.selectedKey)
                val openFile = manager.openFiles.filterIsInstance<ReviewCanvasFile>().single { it.name == "Diff Review: $title" }
                assertTrue(manager.isFileOpen(openFile))
                assertTrue(descendants(tab.canvas.editorPage(key)).none { it.name == "charts-type-selector" })
            }
        } finally {
            Disposer.dispose(tab)
        }
        assertTrue(manager.openFiles.none { it is ReviewCanvasFile })
    }

    fun testFileTreeTileOpensCategoryWithThreeSubviewTiles() {
        val tab = DiffReviewWorkspace(project, { emptyList() }, {})
        val manager = FileEditorManager.getInstance(project)
        try {
            tab.update(ReviewSnapshot(listOf(file("a.kt")), emptyList()))

            chooseView(tab, "File tree")
            assertTrue(manager.isFileOpen(tab.categoryScreen(CanvasTabKey.FileTree).file))
            assertEquals("Diff Review: File tree", tab.categoryScreen(CanvasTabKey.FileTree).file.name)
            assertEquals(
                listOf("Hierarchy", "Tree", "Document"),
                tab
                    .categoryScreen(CanvasTabKey.FileTree)
                    .tileGrid.tiles
                    .map { it.title },
            )

            for ((title, key) in listOf(
                "Hierarchy" to CanvasTabKey.Hierarchy,
                "Tree" to CanvasTabKey.ChartTree,
                "Document" to CanvasTabKey.Document,
            )) {
                tab.categoryScreen(CanvasTabKey.FileTree).tileGrid.click(
                    dev.insight.review.ui
                        .viewTileId(key),
                )
                assertTrue(tab.state.isShown(key))
                assertEquals(key, tab.canvas.selectedKey)
                assertEquals("File tree", shownView(tab))
                val openFile = manager.openFiles.filterIsInstance<ReviewCanvasFile>().single { it.name == "Diff Review: $title" }
                assertTrue(manager.isFileOpen(openFile))
            }
        } finally {
            Disposer.dispose(tab)
        }
        assertTrue(manager.openFiles.none { it is ReviewCanvasFile })
    }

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

    /** The side panel, its Start page and its hub in the editor area. */
    private fun withStart(panel: DiffReviewPanel): List<java.awt.Component> =
        descendants(panel) + descendants(panel.start.page as Container) + descendants(panel.hub.page as Container)

    private fun descendants(container: Container): List<java.awt.Component> =
        (
            if (container is dev.insight.review.ui.NoteCanvas) {
                container.pageKeys.map(container::editorPage)
            } else {
                container.components.toList()
            }
        ).flatMap {
            listOf(it) + if (it is Container) descendants(it) else emptyList()
        }
}
