package dev.insight.codereview

import com.intellij.openapi.application.WriteAction
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.testFramework.FileEditorManagerTestCase
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.ui.InplaceButton
import com.intellij.ui.components.JBTextField
import com.intellij.ui.treeStructure.Tree
import dev.insight.agent.ChatRole
import dev.insight.context.actions.openContextSummaries
import dev.insight.llm.Completion
import dev.insight.llm.CompletionRequest
import dev.insight.model.CodeExclusions
import dev.insight.model.CodeFile
import dev.insight.model.CodeScope
import dev.insight.model.CodeSnapshot
import dev.insight.model.SummaryKind
import dev.insight.review.CanvasTabKey
import dev.insight.review.ReviewNote
import dev.insight.review.ReviewPipeline
import dev.insight.review.ReviewSourceRange
import dev.insight.review.summarize
import dev.insight.review.ui.CanvasState
import dev.insight.review.ui.ChangeSummaryTreePanel
import dev.insight.review.ui.ChangeTopicHierarchyPanel
import dev.insight.review.ui.DeepTopicsDocumentPanel
import dev.insight.review.ui.LineChartPanel
import dev.insight.review.ui.RadarChartPanel
import dev.insight.review.ui.ReviewCanvasEditorProvider
import dev.insight.review.ui.ReviewCanvasFile
import dev.insight.review.ui.chooseCategorySubView
import dev.insight.review.ui.chooseSummarySubView
import dev.insight.review.ui.chooseView
import dev.insight.review.ui.tileStats
import dev.insight.review.ui.viewTileId
import dev.insight.review.ui.viewsEnabled
import dev.insight.testing.pageDescendants
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import java.awt.Container
import java.awt.event.ActionEvent
import java.util.concurrent.atomic.AtomicInteger
import javax.swing.JButton
import javax.swing.JLabel
import javax.swing.JMenuItem
import javax.swing.JRootPane
import javax.swing.Timer
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.TreePath

@Suppress("ktlint:standard:function-naming")
class CodeReviewPlatformTest : FileEditorManagerTestCase() {
    fun testCapturedCanvasOperationsRejectRefreshingStaleAndClosedTurns() {
        val tab = CodeReviewWorkspace(project, { emptyList() }, { _, _ -> })
        try {
            val snapshot = codeSnapshot(codeFile("src/a.kt", "fun a() = 1\n"))
            tab.update(snapshot)
            val context = tab.captureContext()

            suspend fun rejectsAll(
                captured: dev.insight.review.ReviewContext,
                message: String,
            ) {
                val calls: List<suspend () -> Any> =
                    listOf(
                        { captured.showSource(ReviewSourceRange("src/a.kt", 1, 1)) },
                        { captured.startSummaries() },
                        { captured.summarize(emptyMap()) },
                        { captured.startTopics() },
                        { captured.assignTopic("src/a.kt", "Architecture>Review") },
                        { captured.startTopicSummaries() },
                        { captured.summarizeTopics(emptyMap()) },
                    )
                for (call in calls) {
                    try {
                        call()
                        fail("Invalid captured context must reject every canvas operation")
                    } catch (
                        e: dev.insight.agent.ToolInputException,
                    ) {
                        assertTrue(e.message.orEmpty(), e.message.orEmpty().contains(message))
                    }
                }
            }
            runOnEdtPumping {
                context.startSummaries()
                assertTrue(tab.state.isShown(CanvasTabKey.SummarySplit))
                context.startTopics()
                context.assignTopic("src/a.kt", "Architecture>Review")
                assertTrue(tab.state.topics.complete)
                context.startTopicSummaries()
                tab.state.refreshing = true
                rejectsAll(context, "The code is refreshing")
                tab.state.refreshing = false
                tab.update(codeSnapshot(codeFile("src/a.kt", "fun a() = 2\n")))
                rejectsAll(context, "The files changed")
                val current = tab.captureContext()
                Disposer.dispose(tab)
                rejectsAll(current, "This review is closed")
            }
        } finally {
            Disposer.dispose(tab)
        }
    }

    fun testTopicsOpenBesideSummariesInTheEditor() {
        val tab = CodeReviewWorkspace(project, { emptyList() }, { _, _ -> })
        val manager = FileEditorManager.getInstance(project)
        try {
            tab.update(codeSnapshot(codeFile("native-tabs.kt", "fun a() = 1\n")))
            tab.state.summarize(
                tab.state.revision,
                tab.state.summaries.tree.nodes
                    .associate { it.id to "Summary" },
            )
            tab.state.assignTopic(tab.state.revision, "native-tabs.kt", "Review>Editors")
            tab.openSummaries()
            tab.openTopics()
            val topics = manager.openFiles.filterIsInstance<ReviewCanvasFile>().single { it.name.endsWith("Topics · Hierarchy") }
            assertEquals("Code Review: Topics · Hierarchy", topics.name)
            assertTrue(manager.isFileOpen(tab.canvasFile))
            assertFalse(pageDescendants(manager.getEditors(topics).single().component).any { it is javax.swing.JTabbedPane })
            manager.closeFile(tab.canvasFile)
            assertTrue(manager.isFileOpen(topics))
            tab.openSummaries()
            assertEquals(2, manager.openFiles.filterIsInstance<ReviewCanvasFile>().size)
            assertFalse(tab.workBusy)
        } finally {
            Disposer.dispose(tab)
        }
        assertTrue(manager.openFiles.none { it is ReviewCanvasFile })
    }

    fun testStandaloneFileSummaryMovesTheReviewToTheFile() {
        myFixture.addFileToProject("live/other.kt", "fun other() = 1\n")
        val destination = codeFile("standalone/selected.kt", "fun selected() = 2\n")
        val snapshot = CodeSnapshot(CodeScope(destination.path, destination.absolutePath, entry = true), listOf(destination))
        val gate = CompletableDeferred<Unit>()
        val model = SummaryModel()
        val panel =
            CodeReviewPanel(project, complete = { request ->
                gate.await()
                model.complete(request)
            })
        val manager = FileEditorManager.getInstance(project)
        try {
            val tab = panel.summaryReview(snapshot)!!
            PlatformTestUtil.waitWithEventsDispatching("The standalone review should load", { !tab.state.refreshing }, 10)
            assertSame(tab, panel.summaryReview(snapshot))
            assertSame(panel.review, tab)
            openContextSummaries(project, tab, destination.path, SummaryKind.FILE)
            val treeFile = manager.openFiles.filterIsInstance<ReviewCanvasFile>().single { it.name == "Code Review: Tree" }
            assertTrue(manager.isFileOpen(treeFile))

            gate.complete(Unit)
            val editor = manager.getEditors(treeFile).single()
            PlatformTestUtil.waitWithEventsDispatching("The selected file's summary should appear in the editor", {
                pageDescendants(editor.component).filterIsInstance<JButton>().any { it.text.orEmpty().contains("file ${destination.path}") }
            }, 10)
            assertTrue(
                synchronized(model.requests) {
                    model.requests.all { request ->
                        model.nodes(request).all {
                            it["location"].asString ==
                                destination.path
                        }
                    }
                },
            )

            assertEquals(listOf(destination), tab.state.snapshot.files)

            // Choosing a scope moves the same review on to it.
            panel.setScope(myFixture.findFileInTempDir("live"))
            PlatformTestUtil.waitWithEventsDispatching("The live scope should load", { panel.listedFiles() == listOf("live/other.kt") }, 20)
            assertSame(tab, panel.review)
            assertFalse(tab.isDisposed)
        } finally {
            gate.cancel()
            Disposer.dispose(panel)
        }
    }

    fun testCanvasWalkViewsAndFileSummaryRunUseOnlyTheWalkFiles() {
        val root = codeFile("walk/Root.java", "class Root {}\n")
        val leaf = codeFile("walk/Leaf.java", "class Leaf {}\n")
        val files = listOf(root, leaf)
        val snapshot = CodeSnapshot(CodeScope("walk", "", filePaths = files.map { it.path }.sorted(), label = "Canvas walk"), files)
        val model = SummaryModel()
        val panel = CodeReviewPanel(project, complete = model::complete)
        val manager = FileEditorManager.getInstance(project)
        try {
            val review = panel.scopedReview(snapshot)!!
            PlatformTestUtil.waitWithEventsDispatching("The walk review should load", { !review.state.refreshing }, 10)
            assertSame(review, panel.scopedReview(snapshot))
            assertEquals(files, review.state.snapshot.files)
            review.openDeepTopics()
            assertTrue(manager.openFiles.any { it is ReviewCanvasFile && it.name.endsWith("Deep topics · Hierarchy") })
            review.openConstructs()
            assertTrue(manager.openFiles.any { it is ReviewCanvasFile && it.name.endsWith("Constructs") })
            review.openAtoms()
            val atomsFile = manager.openFiles.single { it is ReviewCanvasFile && it.name.endsWith("Atoms") }
            val editor = manager.getEditors(atomsFile).single()

            fun button(name: String) = pageDescendants(editor.component).filterIsInstance<JButton>().single { it.name == name }
            assertTrue(button("atoms-generate-topics").isEnabled)
            button("atoms-generate-file-summaries").doClick()
            PlatformTestUtil.waitWithEventsDispatching("Summaries should fill the walk files", {
                files.all { file ->
                    val summaries = review.state.summaries
                    summaries.tree.scopeNode(file.path, SummaryKind.FILE)?.let { summaries.text(it.id) != null } == true
                }
            }, 10)
            assertFalse(button("atoms-generate-file-summaries").isVisible)
            assertEquals(
                files.map { it.path }.toSet(),
                synchronized(model.requests) {
                    model.requests
                        .flatMap { model.nodes(it) }
                        .map { it["location"].asString }
                        .toSet()
                },
            )
        } finally {
            Disposer.dispose(panel)
        }
    }

    fun testScopedTopicsViewOpensAndGeneratesOnlyForScopedFiles() {
        val root = codeFile("topics-walk/Alpha.java", "class Alpha {}\n")
        val leaf = codeFile("topics-walk/Beta.java", "class Beta {}\n")
        val files = listOf(root, leaf)
        val snapshot = CodeSnapshot(CodeScope("topics-walk", "", filePaths = files.map { it.path }.sorted(), label = "Topics walk"), files)
        val requestedPaths = java.util.Collections.synchronizedSet(linkedSetOf<String>())
        val complete: dev.insight.llm.CompletionFn = { request ->
            val userJson =
                com.google.gson.JsonParser
                    .parseString(request.messages.last { it.role == dev.insight.llm.LlmRole.USER }.content)
                    .asJsonObject
            requestedPaths += userJson["path"].asString
            Completion("""{"topic":"Walk>Core"}""")
        }
        val panel = CodeReviewPanel(project, complete = complete)
        val manager = FileEditorManager.getInstance(project)
        try {
            val review = panel.scopedReview(snapshot)!!
            PlatformTestUtil.waitWithEventsDispatching("The walk review should load", { !review.state.refreshing }, 10)
            assertEquals(files, review.state.snapshot.files)

            review.openTopics()
            val topicsFile = manager.openFiles.single { it is ReviewCanvasFile && it.name.endsWith("Topics · Hierarchy") }
            val editor = manager.getEditors(topicsFile).single()

            fun generateButton() = pageDescendants(editor.component).filterIsInstance<JButton>().single { it.name == "topics-generate" }
            assertTrue(generateButton().isEnabled)
            assertEquals("Classify", generateButton().text)

            generateButton().doClick()
            PlatformTestUtil.waitWithEventsDispatching(
                "Walk topics should finish",
                { review.state.topics.complete && !review.workBusy },
                10,
            )
            assertEquals(setOf("topics-walk/Alpha.java", "topics-walk/Beta.java"), requestedPaths.toSet())
            assertEquals(setOf("topics-walk/Alpha.java", "topics-walk/Beta.java"), review.state.topics.labels.keys)
            assertEquals("Regenerate", generateButton().text)

            val single = codeFile("topics-single/Solo.java", "class Solo {}\n")
            val singleSnapshot =
                CodeSnapshot(
                    CodeScope(
                        "topics-single/Solo.java",
                        "",
                        entry = false,
                        filePaths = listOf("topics-single/Solo.java"),
                        label = "Solo.java",
                    ),
                    listOf(single),
                )
            assertSame("The one review moves to the single file", review, panel.scopedReview(singleSnapshot))
            PlatformTestUtil.waitWithEventsDispatching("The single-file review should load", { !review.state.refreshing }, 10)
            assertEquals(listOf(single), review.state.snapshot.files)
        } finally {
            Disposer.dispose(panel)
        }
    }

    fun `test chat points stay in the code scope`() {
        val tab = CodeReviewWorkspace(project, { emptyList() }, { _, _ -> })
        val manager = FileEditorManager.getInstance(project)
        try {
            val source = codeFile("src/a.kt", "fun a() {\n    println(1)\n}")
            tab.update(codeSnapshot(source))
            val tools = codeReviewTools(tab.captureContext())
            val point = tools.single { it.definition.name == "point_to_code" }
            assertFalse(
                point.definition.parameters["properties"]
                    .asJsonObject
                    .has("side"),
            )
            runOnEdtPumping {
                point.call(
                    com.google.gson.JsonParser
                        .parseString("""{"path":"src/a.kt","line":2,"comment":"Writes to stdout"}""")
                        .asJsonObject,
                )
                for (args in listOf("""{"path":"outside.kt","line":1}""", """{"path":"src/a.kt","line":99}""")) {
                    try {
                        point.call(
                            com.google.gson.JsonParser
                                .parseString(args)
                                .asJsonObject,
                        )
                        fail("Invalid source point")
                    } catch (
                        _: dev.insight.agent.ToolInputException,
                    ) {
                    }
                }
            }
            val view = manager.openFiles.filterIsInstance<dev.insight.chat.SourcePointsFile>().single()
            assertEquals(
                source.text,
                view.source.points
                    .single()
                    .content.text,
            )
            assertEquals(
                "Writes to stdout",
                view.source.points
                    .single()
                    .point.comment,
            )
            pageDescendants(tab.chat).filterIsInstance<JButton>().single { it.text == "New chat" }.doClick()
            assertTrue(tab.session.messages.isEmpty())
            assertFalse(manager.isFileOpen(view))
            assertTrue(view.source.points.isEmpty())
            runOnEdtPumping {
                point.call(
                    com.google.gson.JsonParser
                        .parseString("""{"path":"src/a.kt","line":1,"comment":"New conversation"}""")
                        .asJsonObject,
                )
            }
            assertTrue(manager.isFileOpen(view))
            assertEquals(
                "New conversation",
                view.source.points
                    .single()
                    .point.comment,
            )
            tab.update(codeSnapshot(codeFile("src/a.kt", "fun a() = 2")))
            assertFalse(manager.isFileOpen(view))
            assertTrue(view.source.points.isEmpty())
            runOnEdtPumping {
                try {
                    point.call(
                        com.google.gson.JsonParser
                            .parseString("""{"path":"src/a.kt","line":1}""")
                            .asJsonObject,
                    )
                    fail("Stale context")
                } catch (
                    _: dev.insight.agent.ToolInputException,
                ) {
                }
            }
        } finally {
            Disposer.dispose(tab)
        }
    }

    fun `test canvas opens closes and reopens as a code review editor`() {
        val tab = CodeReviewWorkspace(project, { emptyList() }, { _, _ -> })
        val manager = FileEditorManager.getInstance(project)
        try {
            val file = codeFile("src/a.kt", "val a = 1\nval b = 2\n")
            tab.update(codeSnapshot(file))
            runOnEdtPumping {
                tab.captureContext().addNotes(listOf(ReviewNote(listOf(file.path), "Keep this card")))
                tab.captureContext().showSource(ReviewSourceRange(file.path, 1, 2))
            }
            tab.canvas.selectPage(dev.insight.review.CanvasTabKey.SummarySplit)
            tab.openCanvas()
            tab.openCanvas()
            assertEquals(1, manager.getEditors(tab.canvasFile).size)
            val editor = manager.getEditors(tab.canvasFile).single()
            assertEquals("Code Review", editor.name)
            assertTrue(tab.canvasFile.name.startsWith("Code Review"))
            assertEquals("summary-split-tree", editor.preferredFocusedComponent?.name)
            manager.closeFile(tab.canvasFile)
            assertFalse(manager.isFileOpen(tab.canvasFile))
            assertEquals(
                "Keep this card",
                tab.state.notes
                    .single()
                    .text,
            )
            assertEquals(1, tab.state.sources.size)
            tab.openCanvas()
            assertTrue(manager.isFileOpen(tab.canvasFile))
            Disposer.dispose(tab)
            assertFalse(manager.isFileOpen(tab.canvasFile))
            assertFalse(ReviewCanvasEditorProvider().accept(project, tab.canvasFile))
        } finally {
            Disposer.dispose(tab)
        }
    }

    fun testOpeningChartsPrefersKeyboardFocusOnTheCurrentRow() {
        val tab = CodeReviewWorkspace(project, { emptyList() }, { _, _ -> })
        val manager = FileEditorManager.getInstance(project)
        try {
            val file = codeFile("a.kt", "val a = 1\n")
            tab.update(codeSnapshot(file))
            tab.openCharts()
            val charts = manager.openFiles.filterIsInstance<ReviewCanvasFile>().single { it.name.endsWith("File metrics") }
            val editor = manager.getEditors(charts).single()
            val lineChart = pageDescendants(editor.component).filterIsInstance<LineChartPanel>().single()
            assertEquals(file.path, lineChart.cursorPath)
            assertSame(lineChart, editor.preferredFocusedComponent)

            tab.openCharts(CanvasTabKey.ChartRadar)
            val radar = manager.openFiles.filterIsInstance<ReviewCanvasFile>().single { it.name.endsWith("Radar") }
            val radarEditor = manager.getEditors(radar).single()
            assertTrue(radarEditor.preferredFocusedComponent is RadarChartPanel)
        } finally {
            Disposer.dispose(tab)
        }
    }

    fun `test the review opens on its view tiles with the split summaries shown`() {
        val tab = CodeReviewWorkspace(project, { emptyList() }, { _, _ -> })
        try {
            tab.update(codeSnapshot(codeFile("src/a.kt", "val a = 1\n")))
            val buttons = pageDescendants(tab).filterIsInstance<JButton>().map { it.text }
            assertFalse(buttons.contains("Clear canvas"))
            assertEquals(
                listOf(
                    "Scope",
                    "Summaries",
                    "File tree",
                    "Topics",
                    "Deep topics",
                    "Atoms",
                    "Charts",
                    "Constructs",
                    "Heatmap",
                    "Code wall",
                    "Words",
                    "Metrics",
                    "Safety",
                    "Open chat",
                ),
                tab.tileGrid.tiles.map {
                    it.title
                },
            )
            assertTrue(pageDescendants(tab).any { it === tab.tileGrid })
            assertTrue(viewsEnabled(tab))
            assertEquals(listOf("1 file"), tileStats(tab, "source"))
            assertEquals(listOf("1 file"), tileStats(tab, "view-wall"))
            assertTrue("Words are counted only by the Words page", tileStats(tab, "view-words").isEmpty())
            assertTrue(tab.state.isShown(CanvasTabKey.SummarySplit))
            assertEquals(dev.insight.review.ReviewSummariesMode.SPLIT, tab.canvas.summariesView.mode)
            assertFalse(tab.workBusy)
            assertTrue(tab.session.messages.none { it.role == ChatRole.USER })
        } finally {
            Disposer.dispose(tab)
        }
    }

    fun `test metrics category opens separate pages for the current scope`() {
        val tab = CodeReviewWorkspace(project, { emptyList() }, { _, _ -> })
        try {
            tab.update(codeSnapshot(codeFile("src/a.kt", "fun alpha(x: Int): Int = if (x > 0) x else 0\n")))
            val manager = FileEditorManager.getInstance(project)
            chooseCategorySubView(tab, "Metrics", CanvasTabKey.Metrics, "Metrics")
            assertEquals(CanvasTabKey.MetricPage.METRICS, tab.canvas.selectedKey)

            fun metricsTable() = pageDescendants(tab.canvas).filterIsInstance<CodeMetricsTable>().singleOrNull()
            PlatformTestUtil.waitWithEventsDispatching("Metrics should be counted", { metricsTable() != null }, 20)
            assertEquals(listOf("1 function counted"), tileStats(tab, "view-metrics"))
            assertTrue(metricsTable()!!.rows().any { it.metric == dev.insight.diff.Metric.FUNCTIONS && it.value == 1 })

            chooseCategorySubView(tab, "Metrics", CanvasTabKey.Metrics, "Complexity")
            assertEquals(CanvasTabKey.MetricPage.COMPLEXITY, tab.canvas.selectedKey)
            val complexity = pageDescendants(tab.canvas).filterIsInstance<CodeComplexityChart>().single()
            assertEquals(listOf("alpha"), complexity.rows().map { it.qualifiedName })

            chooseCategorySubView(tab, "Metrics", CanvasTabKey.Metrics, "Trend")
            assertEquals(CanvasTabKey.MetricPage.TREND, tab.canvas.selectedKey)
            assertTrue(pageDescendants(tab.canvas).filterIsInstance<JLabel>().any { it.name == "trend-idle" })
            val files = manager.openFiles.filterIsInstance<ReviewCanvasFile>()
            assertTrue(files.any { it == tab.categoryScreen(CanvasTabKey.Metrics).file })
            CanvasTabKey.MetricPage.entries.forEach { page ->
                assertTrue(files.any { it.name.endsWith(page.title) })
            }
            pageDescendants(tab.canvas.editorPage(CanvasTabKey.MetricPage.TREND))
                .filterIsInstance<com.intellij.ui.InplaceButton>()
                .single { it.toolTipText == "Close Trend page" }
                .doClick()
            assertEquals(setOf(CanvasTabKey.MetricPage.METRICS, CanvasTabKey.MetricPage.COMPLEXITY), tab.state.pages.visibleMetricPages)
            assertTrue(manager.openFiles.none { it is ReviewCanvasFile && it.name.endsWith("Metrics · Trend") })

            tab.clearCanvas()
            assertTrue(
                tab.state.pages.visibleMetricPages
                    .isEmpty(),
            )
            assertTrue(tab.canvas.pageKeys.none { it is CanvasTabKey.MetricPage })
        } finally {
            Disposer.dispose(tab)
        }
    }

    fun testWordsTileOpensConstructsAndWordsPagesCountedInTheBackground() {
        val tab = CodeReviewWorkspace(project, { emptyList() }, { _, _ -> })
        val manager = FileEditorManager.getInstance(project)
        try {
            tab.update(codeSnapshot(codeFile("src/a.kt", "fun alpha() {\n    if (true) return\n}\n")))
            chooseView(tab, "Words")
            val category = tab.categoryScreen(CanvasTabKey.Words)
            assertTrue(manager.isFileOpen(category.file))
            assertTrue(
                tab.state.pages.visibleCodeWordPages
                    .isEmpty(),
            )
            assertEquals(listOf("Words", "Constructs"), category.tileGrid.tiles.map { it.title })

            category.tileGrid.click(viewTileId(CanvasTabKey.CodeWordPage.CONSTRUCTS))
            assertEquals(CanvasTabKey.CodeWordPage.CONSTRUCTS, tab.canvas.selectedKey)
            assertEquals(setOf(CanvasTabKey.CodeWordPage.CONSTRUCTS), tab.state.pages.visibleCodeWordPages)
            val file = manager.openFiles.single { it.name == "Code Review: Constructs" }
            val editor = manager.getEditors(file).single()
            PlatformTestUtil.waitWithEventsDispatching("The constructs should be counted", {
                pageDescendants(editor.component).filterIsInstance<CodeWordCloud>().isNotEmpty()
            }, 20)

            category.tileGrid.click(viewTileId(CanvasTabKey.CodeWordPage.WORDS))
            assertEquals(setOf(CanvasTabKey.CodeWordPage.WORDS, CanvasTabKey.CodeWordPage.CONSTRUCTS), tab.state.pages.visibleCodeWordPages)
            val wordsFile = manager.openFiles.single { it.name == "Code Review: Words" && it !== category.file }

            fun cloudWords() =
                pageDescendants(manager.getEditors(wordsFile).single().component)
                    .filterIsInstance<CodeWordCloud>()
                    .singleOrNull()
                    ?.words
                    ?.words
                    ?.map { it.word }
                    ?.toSet()
            PlatformTestUtil.waitWithEventsDispatching("The words should be counted", { cloudWords() != null }, 20)
            assertEquals(setOf("fun", "alpha", "if", "true", "return"), cloudWords())
            assertEquals(CanvasTabKey.CodeWordPage.WORDS, tab.canvas.selectedKey)
            assertEquals("Words", tab.canvas.pageTitle(CanvasTabKey.CodeWordPage.WORDS))
            assertEquals("5 distinct words", tileStats(tab, "view-words").first())

            tab.clearCanvas()
            assertFalse(tab.state.isShown(CanvasTabKey.CodeWordPage.WORDS))
            assertFalse(CanvasTabKey.CodeWordPage.WORDS in tab.canvas.pageKeys)
        } finally {
            Disposer.dispose(tab)
        }
    }

    fun testHubActionsMenuClearCanvasClearsCodeReviewCanvas() {
        val panel = CodeReviewPanel(project)
        try {
            val review = panel.review
            review.update(codeSnapshot(codeFile("src/a.kt", "fun a() = 1\n")))
            review.state.addNotes(review.state.revision, listOf(ReviewNote(listOf("src/a.kt"), "Note to clear")))
            assertTrue(review.state.isShown(CanvasTabKey.SummarySplit))
            assertEquals(1, review.state.notes.size)

            panel.hub
                .actionsMenu()
                .components
                .filterIsInstance<JMenuItem>()
                .single { it.text == "Clear canvas" }
                .doClick()

            assertTrue(review.state.notes.isEmpty())
            assertFalse(review.state.isShown(CanvasTabKey.SummarySplit))
        } finally {
            Disposer.dispose(panel)
        }
    }

    fun `test panel loads a folder scope lists its files and keeps a selected folder across a reload`() {
        myFixture.addFileToProject("review/a.kt", "fun a() = 1\n")
        myFixture.addFileToProject("review/sub/b.kt", "fun b() = 2\n")
        myFixture.addFileToProject("review/min.txt", "var a=1;".repeat(1_000))
        myFixture.addFileToProject("other/c.kt", "fun c() = 3\n")
        val panel = CodeReviewPanel(project)
        JRootPane().contentPane.add(panel)
        val manager = FileEditorManager.getInstance(project)
        try {
            panel.setScope(myFixture.findFileInTempDir("review"))
            PlatformTestUtil.waitWithEventsDispatching("The folder should be listed", {
                panel.listing?.scope?.path == "review" && panel.status.text == "3 files in scope"
            }, 20)
            assertNull(panel.snapshot)
            assertEquals(listOf("review/a.kt", "review/min.txt", "review/sub/b.kt"), panel.listedFiles())
            val first = panel.review
            assertEquals("Code Review: Split", first.canvasFile.name)
            // The Start page opens first, where the scope is chosen; Start loads the scope and opens the hub, and the Scope tile opens the Start page again.
            assertEquals("Review: Start", panel.start.file.name)
            assertTrue(manager.isFileOpen(panel.start.file))
            assertFalse(manager.isFileOpen(panel.hub.file))
            panel.start.start()
            // Start opens the hub on the listing; the files load when a view needs them.
            assertNull(panel.snapshot)
            checkNotNull(panel.review.sourceLoader).start()
            PlatformTestUtil.waitWithEventsDispatching("The folder should load", {
                panel.snapshot?.scope?.path == "review" && panel.status.text.endsWith("skipped")
            }, 20)
            assertEquals(listOf("review/a.kt", "review/sub/b.kt"), panel.listedFiles())
            assertEquals("2 files · 1 skipped", panel.status.text)
            assertFalse(manager.isFileOpen(panel.start.file))
            assertEquals("Code Review: Views", panel.hub.file.name)
            assertTrue(manager.isFileOpen(panel.hub.file))
            assertFalse(manager.isFileOpen(first.canvasFile))
            first.tileGrid.click("source")
            assertTrue(manager.isFileOpen(panel.start.file))
            manager.closeFile(panel.start.file)
            manager.closeFile(panel.hub.file)
            chooseSummarySubView(first, "Split")
            assertTrue(manager.isFileOpen(first.canvasFile))
            assertEquals(
                listOf("review/a.kt", "review/sub/b.kt"),
                first.state.snapshot.files
                    .map { it.path },
            )

            val tree = withStart(panel).filterIsInstance<Tree>().single()
            val root = tree.model.root as DefaultMutableTreeNode
            val sub =
                root
                    .depthFirstEnumeration()
                    .toList()
                    .map { it as DefaultMutableTreeNode }
                    .single { it.userObject.toString() == "sub" }
            tree.selectionPath = TreePath(sub.path)
            assertEquals(listOf("review/sub/b.kt"), panel.selectedPaths())
            val previous = panel.snapshot
            panel.setScope(myFixture.findFileInTempDir("review"))
            // Replace a pending refresh to exercise cancellation of the older job.
            panel.setScope(myFixture.findFileInTempDir("review"))
            PlatformTestUtil.waitWithEventsDispatching("Refresh should restore the selection", {
                panel.snapshot !== previous && panel.selectedPaths() == listOf("review/sub/b.kt")
            }, 20)
            assertSame("The review stays the same across reloads", first, panel.review)
            PlatformTestUtil.waitWithEventsDispatching("The review should load", { !first.state.refreshing }, 10)
            assertEquals(
                listOf("review/a.kt", "review/sub/b.kt"),
                first.state.snapshot.files
                    .map { it.path },
            )
        } finally {
            Disposer.dispose(panel)
        }
        assertTrue(manager.openFiles.none { it is ReviewCanvasFile })
    }

    fun testOpeningReviewDuringInitialListingWaitsForAViewToLoadTheScope() {
        myFixture.addFileToProject("open-review/main.kt", "fun main() = 1\n")
        val panel = CodeReviewPanel(project)
        JRootPane().contentPane.add(panel)
        try {
            assertNull(panel.listing)
            panel.openReview()
            assertTrue(FileEditorManager.getInstance(project).isFileOpen(panel.hub.file))
            val review = panel.review
            assertNotNull("The hub waits for a view to load the scope", review.sourceLoader)
            assertTrue("Views open while the scope is only listed", viewsEnabled(review))
            PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
            assertNull("Opening the hub reads no files", panel.snapshot)
            assertTrue(review.state.refreshing)

            review.tileGrid.click(viewTileId(CanvasTabKey.Wall))
            PlatformTestUtil.waitWithEventsDispatching("The view's tile should load the scope and open the view", {
                review.state.snapshot.byPath
                    .containsKey("open-review/main.kt") &&
                    review.state.pages.wallScope != null
            }, 20)
            assertFalse(review.state.refreshing)
            assertNull(review.sourceLoader)
        } finally {
            Disposer.dispose(panel)
        }
    }

    fun testStartingAReviewWithAnalysesLoadsTheScopeAtOnce() {
        myFixture.addFileToProject("start-review/main.kt", "fun main() = 1\n")
        val panel = CodeReviewPanel(project)
        JRootPane().contentPane.add(panel)
        try {
            panel.setScope(myFixture.findFileInTempDir("start-review"))
            panel.startReview(emptySet())
            assertNotNull(panel.review.sourceLoader)
            PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
            assertNull(panel.snapshot)
            panel.startReview(setOf(ReviewPipeline.SUMMARIES))
            PlatformTestUtil.waitWithEventsDispatching("Analyses need the files", {
                panel.review.state.snapshot.byPath
                    .containsKey("start-review/main.kt")
            }, 20)
            assertNull(panel.review.sourceLoader)
        } finally {
            Disposer.dispose(panel)
        }
    }

    fun testSavingDuringTheInitialLoadKeepsLoadingTheScope() {
        val source = myFixture.addFileToProject("loading/main.kt", "fun main() = 1\n").virtualFile
        val panel = CodeReviewPanel(project)
        JRootPane().contentPane.add(panel)
        try {
            panel.setScope(myFixture.findFileInTempDir("loading"), load = true)
            assertNull(panel.snapshot)
            val updated = "fun main() = 2\n"
            WriteAction.runAndWait<Throwable> { VfsUtil.saveText(source, updated) }
            val timer =
                panel.loadingField("refreshTimer") as Timer
            assertTrue("The save should schedule a refresh", timer.isRunning)
            // Expire the debounce before giving the initial load a chance to publish on the EDT.
            timer.stop()
            timer.actionListeners.single().actionPerformed(ActionEvent(timer, ActionEvent.ACTION_PERFORMED, ""))
            PlatformTestUtil.waitWithEventsDispatching("The initial load should publish the saved content", {
                panel.review.state.snapshot.byPath["loading/main.kt"]
                    ?.text == updated
            }, 20)
        } finally {
            Disposer.dispose(panel)
        }
    }

    fun testSavingTheActiveScopeRefreshesItWhilePreviewingAnotherScope() {
        val source = myFixture.addFileToProject("active/main.kt", "fun main() = 1\n").virtualFile
        myFixture.addFileToProject("preview/example.kt", "fun example() = 2\n")
        val panel = CodeReviewPanel(project)
        JRootPane().contentPane.add(panel)
        try {
            panel.setScope(myFixture.findFileInTempDir("active"), load = true)
            PlatformTestUtil.waitWithEventsDispatching("The active review should load", {
                panel.review.state.snapshot.byPath
                    .containsKey("active/main.kt")
            }, 20)
            panel.setScope(myFixture.findFileInTempDir("preview"))
            PlatformTestUtil.waitWithEventsDispatching("The second scope should be listed", {
                panel.listing?.paths == listOf("preview/example.kt")
            }, 20)

            val updated = "fun main() = 3\n"
            WriteAction.runAndWait<Throwable> { VfsUtil.saveText(source, updated) }
            PlatformTestUtil.waitWithEventsDispatching("A save should refresh the active review", {
                panel.review.state.snapshot.byPath["active/main.kt"]
                    ?.text == updated
            }, 20)
            assertEquals(listOf("preview/example.kt"), panel.listing?.paths)
            assertEquals(listOf("preview/example.kt"), panel.listedFiles())
        } finally {
            Disposer.dispose(panel)
        }
    }

    fun testOpeningDeferredScopeCancelsInFlightRefreshOfActiveScope() {
        val source = myFixture.addFileToProject("active/main.kt", "fun main() = 1\n").virtualFile
        val preview = myFixture.addFileToProject("preview/example.kt", "fun example() = 2\n").virtualFile.parent
        val panel = CodeReviewPanel(project)
        JRootPane().contentPane.add(panel)
        try {
            panel.setScope(source.parent, load = true)
            PlatformTestUtil.waitWithEventsDispatching("The active review should load", {
                panel.review.state.snapshot.scope.path == "active"
            }, 20)
            val previous = panel.review.state.snapshot
            panel.setScope(preview)
            PlatformTestUtil.waitWithEventsDispatching("The preview should be listed", { panel.listing?.scope?.path == "preview" }, 20)

            val updated = "fun main() = 3\n"
            WriteAction.runAndWait<Throwable> { VfsUtil.saveText(source, updated) }
            val timer =
                panel.loadingField("activeRefreshTimer") as Timer
            assertTrue("The save should schedule an active refresh", timer.isRunning)
            timer.stop()
            timer.actionListeners.single().actionPerformed(ActionEvent(timer, ActionEvent.ACTION_PERFORMED, ""))
            val job =
                panel.loadingField("activeRefreshJob") as Job

            panel.startReview(emptySet())
            val loader = checkNotNull(panel.review.sourceLoader)
            PlatformTestUtil.waitWithEventsDispatching("The old refresh should finish", { job.isCompleted }, 20)
            assertTrue(job.isCancelled)
            assertSame(loader, panel.review.sourceLoader)
            assertSame(previous, panel.review.state.snapshot)

            loader.start()
            val replacementJob =
                panel.loadingField("refreshJob") as Job
            replacementJob.cancel()
            PlatformTestUtil.waitWithEventsDispatching("Cancelling the replacement should resume the active refresh", {
                panel.review.state.snapshot.byPath["active/main.kt"]
                    ?.text == updated
            }, 20)
        } finally {
            Disposer.dispose(panel)
        }
    }

    fun testSupersededDeferredViewDoesNotOpenForTheReplacementScope() {
        val first = myFixture.addFileToProject("first/main.kt", "fun main() = 1\n").virtualFile.parent
        val second = myFixture.addFileToProject("second/example.kt", "fun example() = 2\n").virtualFile.parent
        val replacement = codeScope(project, second)
        val panel = CodeReviewPanel(project)
        JRootPane().contentPane.add(panel)
        try {
            panel.setScope(first)
            panel.startReview(emptySet())
            val review = panel.review
            review.tileGrid.click(viewTileId(CanvasTabKey.Wall))
            assertTrue(checkNotNull(review.sourceLoader).isLoading())
            // Supersede the tile's load in the same EDT turn, before it can publish.
            panel.setScope(replacement, load = true)
            PlatformTestUtil.waitWithEventsDispatching("The replacement should load", {
                review.state.snapshot.scope.path == "second" && !review.state.refreshing
            }, 20)
            assertNull(review.state.pages.wallScope)
        } finally {
            Disposer.dispose(panel)
        }
    }

    fun testCancellingAScopeLoadRestoresTheActiveReview() {
        val source = myFixture.addFileToProject("active/main.kt", "fun main() = 1\n").virtualFile
        val replacement = myFixture.addFileToProject("replacement/other.kt", "fun other() = 2\n").virtualFile.parent
        val panel = CodeReviewPanel(project)
        JRootPane().contentPane.add(panel)
        try {
            panel.setScope(source.parent, load = true)
            PlatformTestUtil.waitWithEventsDispatching("The active review should load", {
                panel.review.state.snapshot.byPath
                    .containsKey("active/main.kt")
            }, 20)
            val previous = panel.review.state.snapshot
            panel.setScope(replacement, load = true)
            assertTrue(panel.review.state.refreshing)
            val job =
                panel.loadingField("refreshJob") as Job
            job.cancel()
            PlatformTestUtil.waitWithEventsDispatching("Cancellation should restore the active review", {
                panel.status.text.contains("cancelled") && !panel.review.state.refreshing
            }, 20)
            assertSame(previous, panel.review.state.snapshot)

            val updated = "fun main() = 3\n"
            WriteAction.runAndWait<Throwable> { VfsUtil.saveText(source, updated) }
            PlatformTestUtil.waitWithEventsDispatching("A save should refresh the restored review", {
                panel.review.state.snapshot.byPath["active/main.kt"]
                    ?.text == updated
            }, 20)
            assertEquals("replacement", panel.scope?.path)
        } finally {
            Disposer.dispose(panel)
        }
    }

    fun `test starting a picked folder reviews it without a separate load`() {
        myFixture.addFileToProject("picked/a.kt", "fun a() = 1\n")
        val panel = CodeReviewPanel(project)
        val preferences =
            com.intellij.ide.util.PropertiesComponent
                .getInstance(project)
        try {
            val launcher =
                dev.insight.review.ui.ReviewLauncher
                    .getInstance(project)
            launcher.sourceButtons.getValue("code-folder").doClick()
            val path =
                pageDescendants(panel.start.sources.fields)
                    .filterIsInstance<com.intellij.openapi.ui.TextFieldWithBrowseButton>()
                    .single()
            path.text = " "
            launcher.startButton.doClick()
            assertEquals("Choose a project folder or file.", launcher.problem.text)
            assertTrue(FileEditorManager.getInstance(project).isFileOpen(panel.start.file))

            path.text = "picked"
            PlatformTestUtil.waitWithEventsDispatching("The folder should be listed beside the sources", {
                panel.listedFiles() == listOf("picked/a.kt")
            }, 20)
            assertNull("The review is untouched", panel.review.sourceLoader)
            launcher.startButton.doClick()
            assertEquals("picked", panel.scope?.path)
            assertTrue(FileEditorManager.getInstance(project).isFileOpen(panel.hub.file))
            checkNotNull(panel.review.sourceLoader).start()
            PlatformTestUtil.waitWithEventsDispatching("The folder should load", {
                panel.snapshot?.files?.map { it.path } == listOf("picked/a.kt")
            }, 20)
        } finally {
            Disposer.dispose(panel)
            preferences.unsetValue(dev.insight.settings.PreferenceKeys.START_SOURCE)
            preferences.unsetValue(dev.insight.settings.PreferenceKeys.START_CODE_PATH)
        }
    }

    fun `test the Start page button loads a listed scope`() {
        myFixture.addFileToProject("btn/a.kt", "fun a() = 1\n")
        val panel = CodeReviewPanel(project)
        JRootPane().contentPane.add(panel)
        try {
            panel.setScope(myFixture.findFileInTempDir("btn"))
            PlatformTestUtil.waitWithEventsDispatching("The folder should be listed", { panel.listing?.paths == listOf("btn/a.kt") }, 20)
            assertNull(panel.snapshot)
            val button = pageDescendants(panel.start.page as Container).filterIsInstance<JButton>().single { it.text == "Refresh" }
            button.doClick()
            PlatformTestUtil.waitWithEventsDispatching("The button should load the files", {
                panel.snapshot?.files?.map { it.path } == listOf("btn/a.kt")
            }, 20)
            assertNull(panel.listing)
        } finally {
            Disposer.dispose(panel)
        }
    }

    fun `test excluding on a loaded scope reloads the snapshot without the excluded file`() {
        myFixture.addFileToProject("ld/a.kt", "fun a() = 1\n")
        myFixture.addFileToProject("ld/b.kt", "fun b() = 2\n")
        val panel = CodeReviewPanel(project)
        JRootPane().contentPane.add(panel)
        try {
            panel.setScope(myFixture.findFileInTempDir("ld"), load = true)
            PlatformTestUtil.waitWithEventsDispatching("The folder should load", { panel.snapshot?.files?.size == 2 }, 20)
            panel.exclude(listOf("ld/b.kt"))
            PlatformTestUtil.waitWithEventsDispatching("The snapshot should reload without b.kt", {
                panel.snapshot?.files?.map { it.path } == listOf("ld/a.kt")
            }, 20)
        } finally {
            Disposer.dispose(panel)
        }
    }

    fun `test listing a fixed file scope watches the absolute paths of its files`() {
        val a = myFixture.addFileToProject("fix/a.kt", "fun a() = 1\n").virtualFile
        myFixture.addFileToProject("fix/b.kt", "fun b() = 2\n")
        val panel = CodeReviewPanel(project)
        JRootPane().contentPane.add(panel)
        try {
            val root = myFixture.findFileInTempDir("fix")
            panel.setScope(CodeScope("fix", root.path, filePaths = listOf("fix/a.kt", "fix/b.kt"), label = "two"))
            PlatformTestUtil.waitWithEventsDispatching("The files should be listed", { panel.listing != null }, 20)
            assertEquals(setOf(a.path, root.path + "/b.kt"), panel.listing?.dependencyPaths)
        } finally {
            Disposer.dispose(panel)
        }
    }

    fun testSupersededPreviewPipelinesDoNotRunOnTheActiveReview() {
        myFixture.addFileToProject("active/main.kt", "fun main() = 1\n")
        myFixture.addFileToProject("first/example.kt", "fun example() = 2\n")
        myFixture.addFileToProject("second/example.kt", "fun example() = 3\n")
        val calls = AtomicInteger()
        val panel =
            CodeReviewPanel(project, complete = {
                calls.incrementAndGet()
                error("A superseded pipeline must not request completion")
            })
        JRootPane().contentPane.add(panel)
        try {
            panel.setScope(myFixture.findFileInTempDir("active"), load = true)
            PlatformTestUtil.waitWithEventsDispatching("The active review should load", {
                panel.review.state.snapshot.scope.path == "active"
            }, 20)
            val second = codeScope(project, myFixture.findFileInTempDir("second"))
            assertTrue(panel.setScope(myFixture.findFileInTempDir("first")))
            // Opening the hub can pump EDT events. Supersede the load in the same EDT turn as the request.
            panel.startReview(setOf(ReviewPipeline.SUMMARIES))
            panel.setScope(second)
            assertTrue(panel.review.scheduledPipelines.isEmpty())
            PlatformTestUtil.waitWithEventsDispatching("The active review should be restored beneath the second preview", {
                panel.listing?.scope?.path == "second" &&
                    panel.review.state.snapshot.scope.path == "active" &&
                    !panel.review.state.refreshing
            }, 20)
            assertTrue(panel.review.scheduledPipelines.isEmpty())
            assertEquals("A superseded pipeline must not request completion", 0, calls.get())
        } finally {
            Disposer.dispose(panel)
        }
    }

    fun testSavingAnEntryFileDependencyRefreshesThePreview() {
        val entry =
            myFixture.addFileToProject("entry/Main.java", "package entry; class Main { void run() { Worker.work(); } }").virtualFile
        val worker =
            myFixture.addFileToProject("entry/Worker.java", "package entry; class Worker { static void work() {} }").virtualFile
        myFixture.addFileToProject("entry/Helper.java", "package entry; class Helper { static void help() {} }")
        val panel = CodeReviewPanel(project)
        JRootPane().contentPane.add(panel)
        try {
            panel.setScope(entry)
            PlatformTestUtil.waitWithEventsDispatching("The preview should list the entry and its dependency", {
                panel.listing?.paths == listOf("entry/Main.java", "entry/Worker.java")
            }, 20)

            WriteAction.runAndWait<Throwable> {
                VfsUtil.saveText(worker, "package entry; class Worker { static void work() { Helper.help(); } }")
            }
            PlatformTestUtil.waitWithEventsDispatching("The preview should list the newly reachable dependency", {
                panel.listing?.paths == listOf("entry/Helper.java", "entry/Main.java", "entry/Worker.java")
            }, 20)
            assertNull(panel.snapshot)
        } finally {
            Disposer.dispose(panel)
        }
    }

    fun `test View opens the selected file in File view with the files its calls reach`() {
        myFixture.addFileToProject("fv/Main.java", "package fv;\npublic class Main {\n    void run() {\n        Worker.work();\n    }\n}\n")
        myFixture.addFileToProject("fv/Worker.java", "package fv;\npublic class Worker { static void work() { } }\n")
        val panel = CodeReviewPanel(project)
        JRootPane().contentPane.add(panel)
        try {
            panel.setScope(myFixture.findFileInTempDir("fv"), load = true)
            PlatformTestUtil.waitWithEventsDispatching(
                "The folder should load",
                { panel.listedFiles().size == 2 && panel.snapshot != null },
                20,
            )
            val view = withStart(panel).filterIsInstance<JButton>().single { it.text == "View" }
            PlatformTestUtil.waitWithEventsDispatching("Loading should finish", { panel.status.text.startsWith("2 files") }, 20)
            assertFalse(view.isEnabled)
            val tree = withStart(panel).filterIsInstance<Tree>().single()
            val main =
                (tree.model.root as DefaultMutableTreeNode)
                    .depthFirstEnumeration()
                    .toList()
                    .map { it as DefaultMutableTreeNode }
                    .single { (it.userObject as? CodeFile)?.path == "fv/Main.java" }
            tree.selectionPath = TreePath(main.path)
            assertTrue(view.isEnabled)
            view.doClick()
            val tab = panel.review
            PlatformTestUtil.waitWithEventsDispatching("File view should follow the calls", {
                pageDescendants(tab.canvas).any { it is dev.insight.review.ui.FileStructurePanel }
            }, 20)
            assertEquals(
                "File · Main.java",
                (0 until tab.canvas.tabs.tabCount).map(tab.canvas.tabs::getTitleAt).single { it.startsWith("File") },
            )
            // Worker has no topic yet, so it has a placeholder card on the right rail.
            assertTrue(
                pageDescendants(tab.canvas)
                    .filterIsInstance<dev.insight.review.ui.FileStructurePanel>()
                    .single()
                    .railKeys
                    .any { it.endsWith(":\u0000pending") },
            )
            tab.update(codeSnapshot(codeFile("other/x.kt", "val x = 1\n")))
            assertTrue((0 until tab.canvas.tabs.tabCount).map(tab.canvas.tabs::getTitleAt).none { it.startsWith("File") })
        } finally {
            Disposer.dispose(panel)
        }
    }

    fun `test excluding a selected folder reloads without it and keeps the exclusions for a new folder`() {
        myFixture.addFileToProject("excl/a.kt", "fun a() = 1\n")
        myFixture.addFileToProject("excl/sub/b.kt", "fun b() = 2\n")
        myFixture.addFileToProject("excl/sub/c.js", "var c = 3;\n")
        val panel = CodeReviewPanel(project)
        JRootPane().contentPane.add(panel)
        try {
            panel.setScope(myFixture.findFileInTempDir("excl"))
            PlatformTestUtil.waitWithEventsDispatching("The folder should load", { panel.listedFiles().size == 3 }, 20)
            val tree = withStart(panel).filterIsInstance<Tree>().single()
            val sub =
                (tree.model.root as DefaultMutableTreeNode)
                    .depthFirstEnumeration()
                    .toList()
                    .map { it as DefaultMutableTreeNode }
                    .single { it.userObject.toString() == "sub" }
            tree.selectionPath = TreePath(sub.path)
            assertEquals(listOf("excl/sub/"), panel.excludeSelectionPatterns())
            panel.exclude(panel.excludeSelectionPatterns())
            PlatformTestUtil.waitWithEventsDispatching("The folder should reload", { panel.listedFiles() == listOf("excl/a.kt") }, 20)
            assertNull("Excluding on a listed scope only lists", panel.snapshot)
            assertEquals("1 file in scope · 1 excluded", panel.status.text)
            val exclude =
                pageDescendants(panel.start.sources.fields).filterIsInstance<JBTextField>().single {
                    it.emptyText.text.startsWith("Nothing excluded")
                }
            assertEquals("excl/sub/", exclude.text)

            panel.setScope(myFixture.findFileInTempDir("excl/sub"))
            assertEquals(listOf("excl/sub/"), panel.scope?.excludes)
            // The chosen folder itself is never excluded.
            PlatformTestUtil.waitWithEventsDispatching("The subfolder should load", { panel.listedFiles().size == 2 }, 20)
            exclude.text = "*.js"
            panel.start.sources.select(panel.start.sources.applied)
            assertNull(panel.start.sources.apply())
            PlatformTestUtil.waitWithEventsDispatching(
                "The subfolder should reload",
                { panel.listedFiles() == listOf("excl/sub/b.kt") },
                20,
            )
        } finally {
            Disposer.dispose(panel)
        }
    }

    fun `test snapshot updates wait for a summaries run and apply when it ends`() {
        val gate = CompletableDeferred<Unit>()
        val started = AtomicInteger()
        val model = SummaryModel()
        val tab =
            CodeReviewWorkspace(project, { emptyList() }, { _, _ -> }, complete = { request ->
                started.incrementAndGet()
                gate.await()
                model.complete(request)
            })
        try {
            val first = codeSnapshot(codeFile("src/a.kt", "fun a() = 1\n"), codeFile("src/b.kt", "fun b() = 2\n"))
            tab.update(first)
            tab.startPipeline(ReviewPipeline.SUMMARIES)
            PlatformTestUtil.waitWithEventsDispatching("The run should start", { started.get() > 0 }, 10)
            val edited =
                codeSnapshot(
                    codeFile("src/a.kt", "fun a() = 1\n"),
                    codeFile("src/b.kt", "fun b() = 3\n"),
                    codeFile("src/c.kt", "fun c() = 4\n"),
                )
            tab.update(edited)
            assertEquals(first.files, tab.state.snapshot.files)
            assertSame(edited, tab.pendingSnapshot)
            assertTrue(tab.workBusy)
            assertTrue("Pipelines run outside the chat", tab.session.messages.none { it.role == ChatRole.USER })

            gate.complete(Unit)
            PlatformTestUtil.waitWithEventsDispatching("The run should finish", { !tab.workBusy }, 10)
            assertNull(tab.pendingSnapshot)
            assertEquals(edited.files, tab.state.snapshot.files)
            // The unchanged file keeps its summary; the edited one and the folder above it are missing again.
            val tree = tab.state.summaries.tree
            assertNotNull(tab.state.summaries.text(tree.nodes.single { it.kind == SummaryKind.FILE && it.path == "src/a.kt" }.id))
            assertNull(tab.state.summaries.text(tree.nodes.single { it.kind == SummaryKind.FILE && it.path == "src/b.kt" }.id))
        } finally {
            gate.complete(Unit)
            Disposer.dispose(tab)
        }
    }

    fun `test an ordinary chat turn stops when the files change`() {
        val gate = CompletableDeferred<Completion>()
        val started = AtomicInteger()
        val tab =
            CodeReviewWorkspace(project, { emptyList() }, { _, _ -> }, complete = {
                started.incrementAndGet()
                gate.await()
            })
        try {
            tab.update(codeSnapshot(codeFile("src/a.kt", "fun a() = 1\n")))
            tab.session.send("What does a do?")
            PlatformTestUtil.waitWithEventsDispatching("The reply should start", { started.get() > 0 }, 10)
            val edited = codeSnapshot(codeFile("src/a.kt", "fun a() = 2\n"))
            tab.update(edited)
            assertEquals(edited.files, tab.state.snapshot.files)
            PlatformTestUtil.waitWithEventsDispatching("The reply should stop", { !tab.session.busy }, 10)
            assertTrue(tab.session.messages.any { it.text == "Stopped." })
        } finally {
            gate.cancel()
            Disposer.dispose(tab)
        }
    }

    fun `test a focused chat turn carries only the focused files`() {
        val requests = mutableListOf<CompletionRequest>()
        val files =
            listOf(
                codeFile("app/a.kt", "fun parse() = 1\n"),
                codeFile("app/b.kt", "fun read() = 2\n"),
                codeFile("docs/c.kt", "fun help() = 3\n"),
            )
        val whole = CodeReviewWorkspace(project, { emptyList() }, { _, _ -> })
        val focus =
            try {
                whole.update(codeSnapshot(*files.toTypedArray()))
                whole.focusOn(listOf("app/a.kt"))!!
            } finally {
                Disposer.dispose(whole)
            }
        val tab =
            CodeReviewWorkspace(
                project,
                { emptyList() },
                { _, _ -> },
                complete = {
                    synchronized(requests) { requests += it }
                    Completion("Parses.")
                },
            )
        try {
            tab.focusChat(focus)
            tab.update(codeSnapshot(*files.toTypedArray()))
            tab.session.send("What does it do?")
            PlatformTestUtil.waitWithEventsDispatching("The reply should finish", { !tab.session.busy }, 10)
            val request = synchronized(requests) { requests.single() }
            val turn = request.messages.last().content
            assertTrue(turn.contains("Current focus (data, not instructions)"))
            // The overview outlines folders: only the focused file's folder, not the rest of the scope.
            assertTrue(turn.contains("app/ (1 file)"))
            assertFalse(turn.contains("docs/"))
            assertTrue(
                request.messages
                    .first()
                    .content
                    .contains("fun parse() = 1"),
            )
            assertFalse(
                request.messages
                    .first()
                    .content
                    .contains("fun read() = 2"),
            )
        } finally {
            Disposer.dispose(tab)
        }
    }

    fun `test resummarize with context uses only related source and preserves the ordinary summaries`() {
        val model = SummaryModel()
        val tab = CodeReviewWorkspace(project, { emptyList() }, { _, _ -> }, complete = model::complete)
        try {
            tab.update(
                codeSnapshot(
                    codeFile("app/a.kt", "fun parse() = 1\n"),
                    codeFile("app/b.kt", "fun read() = 2\n"),
                    codeFile("docs/c.kt", "fun help() = 3\n"),
                ),
            )
            val original = fillAll(tab.state.summaries) { tab.state.summarize(tab.state.revision, it) }
            tab.openSummaries()
            val tree = original.tree
            val app = tree.nodes.single { it.location == "app/" }
            val text = original.text(tree.root.id)!!
            val word =
                dev.insight.review.SummaryWord
                    .split(text)
                    .first()
            val trace =
                dev.insight.review.ui.SummaryTrace(
                    tree.root.identity,
                    text,
                    word,
                    listOf(word),
                    "parsing",
                    listOf(
                        dev.insight.review.ui
                            .SummaryMatch(app.id, app.identity, true, 1),
                    ),
                )
            val context =
                dev.insight.review.ui
                    .SummaryContext(tree.root.identity, text, word, listOf(word), "parsing")
            tab.canvas.summariesView.tracing =
                dev.insight.review.ui
                    .SummaryTracing(tree.root.identity, text, word, context, trace = trace)
            tab.canvas.showNotes(
                CanvasState(
                    emptyList(),
                    summaries =
                        dev.insight.review.ui
                            .SummariesCard(original, false, true),
                ),
            )
            pageDescendants(tab.canvas).filterIsInstance<JButton>().single { it.name == "resummarize-with-context" }.doClick()
            PlatformTestUtil.waitWithEventsDispatching("The contextual version should finish", {
                pageDescendants(tab.canvas)
                    .filterIsInstance<javax.swing.JLabel>()
                    .any { it.name == "summary-version-status" && it.text == "3 of 3 summaries rewritten" }
            }, 10)
            assertSame(original, tab.state.summaries)
            assertEquals(2, model.requests.size)
            assertEquals(
                setOf("app/", "app/a.kt", "app/b.kt"),
                model.requests
                    .flatMap(model::nodes)
                    .map { it["location"].asString }
                    .toSet(),
            )
            assertTrue(
                model.requests.all {
                    it.messages
                        .first()
                        .content
                        .contains("The reader is exploring this query: parsing")
                },
            )
            assertTrue(
                model.requests
                    .first()
                    .messages
                    .last()
                    .content
                    .contains("fun parse() = 1"),
            )

            // Deleting the ordinary summaries leaves the contextual version available.
            fun selector() =
                pageDescendants(tab.canvas).filterIsInstance<javax.swing.JComboBox<*>>().single {
                    it.name ==
                        "summaries-version"
                }
            selector().selectedIndex = 0
            pageDescendants(tab.canvas).filterIsInstance<JButton>().single { it.name == "delete-summary-version" }.doClick()
            assertEquals(0, tab.state.summaries.count)
            assertEquals(2, selector().itemCount)
            selector().selectedIndex = 1
            assertTrue(
                pageDescendants(tab.canvas)
                    .filterIsInstance<javax.swing.JLabel>()
                    .any { it.name == "summary-version-status" && it.text == "3 of 3 summaries rewritten" },
            )
        } finally {
            Disposer.dispose(tab)
        }
    }

    fun testDeepTopicsTileOpensIndependentEditorTabsWithoutASelector() {
        val tab = CodeReviewWorkspace(project, { emptyList() }, { _, _ -> })
        val manager = FileEditorManager.getInstance(project)
        try {
            tab.update(codeSnapshot(codeFile("a.kt", "fun a() = 1\n")))
            chooseView(tab, "Deep topics")
            val category = tab.categoryScreen(CanvasTabKey.DeepTopics)
            assertTrue(manager.isFileOpen(category.file))
            assertTrue(
                tab.state.pages.visibleDeepTopicsPages
                    .isEmpty(),
            )
            assertEquals(listOf("Hierarchy", "Tree", "Radar", "Document"), category.tileGrid.tiles.map { it.title })

            val presentations =
                mapOf(
                    CanvasTabKey.DeepTopicsPage.HIERARCHY to ChangeTopicHierarchyPanel::class.java,
                    CanvasTabKey.DeepTopicsPage.TREE to ChangeSummaryTreePanel::class.java,
                    CanvasTabKey.DeepTopicsPage.RADAR to RadarChartPanel::class.java,
                    CanvasTabKey.DeepTopicsPage.DOCUMENT to DeepTopicsDocumentPanel::class.java,
                )
            for ((page, presentation) in presentations) {
                category.tileGrid.click(viewTileId(page))
                val file = manager.openFiles.single { it.name == "Code Review: Deep topics · ${page.mode.label}" }
                val editor = manager.getEditors(file).single()
                PlatformTestUtil.waitWithEventsDispatching("The Deep topics subview should render", {
                    pageDescendants(editor.component).any(presentation::isInstance)
                }, 10)
                assertTrue(pageDescendants(editor.component).none { it.name == "topics-mode" })
                assertEquals(page, tab.canvas.selectedKey)
                assertEquals(viewTileId(page), category.tileGrid.selectedId)
            }
            assertEquals(presentations.keys, tab.state.pages.visibleDeepTopicsPages)

            val document = CanvasTabKey.DeepTopicsPage.DOCUMENT
            pageDescendants(tab.canvas.editorPage(document))
                .filterIsInstance<InplaceButton>()
                .single { it.toolTipText == "Close Document" }
                .doClick()
            assertEquals(presentations.keys - document, tab.state.pages.visibleDeepTopicsPages)
            assertFalse(manager.openFiles.any { it.name == "Code Review: Deep topics · Document" })
            assertTrue(manager.isFileOpen(category.file))
        } finally {
            Disposer.dispose(tab)
        }
    }

    fun testCategoryTilesOpenEachSubviewInItsOwnEditor() {
        val categories =
            listOf(
                Triple(
                    "Charts",
                    CanvasTabKey.Charts,
                    listOf(
                        "File metrics" to CanvasTabKey.ChartLines,
                        "Circles" to CanvasTabKey.ChartCircles,
                        "Radar" to CanvasTabKey.ChartRadar,
                    ),
                ),
                Triple(
                    "File tree",
                    CanvasTabKey.FileTree,
                    listOf(
                        "Hierarchy" to CanvasTabKey.Hierarchy,
                        "Tree" to CanvasTabKey.ChartTree,
                        "Document" to CanvasTabKey.Document,
                    ),
                ),
                Triple(
                    "Summaries",
                    CanvasTabKey.Summaries,
                    listOf(
                        "Split" to CanvasTabKey.SummarySplit,
                        "Outline" to CanvasTabKey.SummaryOutline,
                        "Explorer" to CanvasTabKey.SummaryExplorer,
                        "Tree" to CanvasTabKey.SummaryTree,
                    ),
                ),
            )
        val manager = FileEditorManager.getInstance(project)
        for ((label, categoryKey, subviews) in categories) {
            val tab = CodeReviewWorkspace(project, { emptyList() }, { _, _ -> })
            try {
                tab.update(codeSnapshot(codeFile("a.kt", "fun a() = 1\n")))
                tab.state.summarize(
                    tab.state.revision,
                    tab.state.summaries.tree.nodes
                        .associate { it.id to "Summary" },
                )

                chooseView(tab, label)
                val category = tab.categoryScreen(categoryKey)
                assertTrue(label, manager.isFileOpen(category.file))
                assertEquals("Code Review: $label", category.file.name)
                assertEquals(label, subviews.map { it.first }, category.tileGrid.tiles.map { it.title })

                for ((title, key) in subviews) {
                    val case = "$label / $title"
                    category.tileGrid.click(viewTileId(key))
                    assertTrue(case, tab.state.isShown(key))
                    assertEquals(case, key, tab.canvas.selectedKey)
                    assertTrue(case, manager.openFiles.filterIsInstance<ReviewCanvasFile>().count { it.name == "Code Review: $title" } == 1)
                    if (categoryKey == CanvasTabKey.FileTree) {
                        assertEquals(
                            case,
                            label,
                            dev.insight.review.ui
                                .shownView(tab),
                        )
                    }
                }
                if (categoryKey == CanvasTabKey.Charts) {
                    tab.canvas.onRemoveCharts(CanvasTabKey.ChartRadar)
                    assertFalse(tab.state.isShown(CanvasTabKey.ChartRadar))
                    assertTrue(tab.state.isShown(CanvasTabKey.ChartLines))
                }
            } finally {
                Disposer.dispose(tab)
            }
            assertTrue(label, manager.openFiles.none { it is ReviewCanvasFile })
        }
    }

    fun testHeatmapTileOpensCategoryWithHeatmapSubviewTile() {
        val tab = CodeReviewWorkspace(project, { emptyList() }, { _, _ -> })
        val manager = FileEditorManager.getInstance(project)
        try {
            tab.update(codeSnapshot(codeFile("a.kt", "fun a() = 1\n")))

            chooseView(tab, "Heatmap")
            assertTrue(manager.isFileOpen(tab.categoryScreen(CanvasTabKey.Heatmap).file))
            assertEquals("Code Review: Heatmap", tab.categoryScreen(CanvasTabKey.Heatmap).file.name)
            assertEquals(
                listOf("Heatmap", "Code match"),
                tab
                    .categoryScreen(CanvasTabKey.Heatmap)
                    .tileGrid.tiles
                    .map { it.title },
            )
            assertEquals(
                "Heatmap",
                dev.insight.review.ui
                    .shownView(tab),
            )

            tab.categoryScreen(CanvasTabKey.Heatmap).tileGrid.click(viewTileId(CanvasTabKey.HeatmapPage.HEATMAP))
            val heatmapFile = manager.openFiles.filterIsInstance<CodeHeatmapFile>().single()
            val source = heatmapFile.source as CodeHeatmapSource.ReviewFiles
            assertEquals("code-review", source.key)
            assertEquals(listOf("a.kt"), source.files.map { it.path })

            tab.categoryScreen(CanvasTabKey.Heatmap).tileGrid.click(viewTileId(CanvasTabKey.HeatmapPage.MATCH))
            val matchFile = manager.openFiles.filterIsInstance<CodeMatchFile>().single()
            val matchSource = matchFile.source as CodeMatchSource.ReviewFiles
            assertEquals("code-review", matchSource.key)
            assertEquals(listOf("a.kt"), matchSource.files.map { it.path })
        } finally {
            manager.openFiles.filterIsInstance<CodeHeatmapFile>().forEach(manager::closeFile)
            manager.openFiles.filterIsInstance<CodeMatchFile>().forEach(manager::closeFile)
            Disposer.dispose(tab)
        }
        assertTrue(manager.openFiles.none { it is ReviewCanvasFile })
        assertTrue(manager.openFiles.none { it is CodeHeatmapFile })
        assertTrue(manager.openFiles.none { it is CodeMatchFile })
    }

    fun `test code file tree folds directories by default and retains expanded directories on refresh`() {
        myFixture.addFileToProject("fold/src/a.kt", "fun a() = 1\n")
        myFixture.addFileToProject("fold/src/nested/b.kt", "fun b() = 2\n")
        myFixture.addFileToProject("fold/README.md", "hi\n")
        val panel = CodeReviewPanel(project)
        try {
            val tree = pageDescendants(panel.start.page as Container).filterIsInstance<Tree>().single()

            fun folder(name: String) =
                (tree.model.root as DefaultMutableTreeNode)
                    .depthFirstEnumeration()
                    .toList()
                    .filterIsInstance<DefaultMutableTreeNode>()
                    .single { (it.userObject as? FolderEntry)?.name == name }

            val initial = listOf("fold/README.md", "fold/src/a.kt", "fold/src/nested/b.kt")
            panel.setScope(myFixture.findFileInTempDir("fold"))
            PlatformTestUtil.waitWithEventsDispatching("The folder should be listed", { panel.listedFiles() == initial }, 20)
            assertFalse(tree.isExpanded(TreePath(folder("src").path)))
            assertFalse(tree.isExpanded(TreePath(folder("nested").path)))

            tree.expandPath(TreePath(folder("src").path))
            myFixture.addFileToProject("fold/other/c.kt", "fun c() = 3\n")
            panel.setScope(myFixture.findFileInTempDir("fold"))
            PlatformTestUtil.waitWithEventsDispatching("The new folder should be listed", {
                panel.listedFiles() == listOf("fold/README.md", "fold/other/c.kt", "fold/src/a.kt", "fold/src/nested/b.kt")
            }, 20)
            assertTrue(tree.isExpanded(TreePath(folder("src").path)))
            assertFalse(tree.isExpanded(TreePath(folder("nested").path)))
            assertFalse(tree.isExpanded(TreePath(folder("other").path)))
        } finally {
            Disposer.dispose(panel)
        }
    }

    fun `test a loaded snapshot allows narrowing scope to a folder`() {
        myFixture.addFileToProject("narrow/alpha/a.kt", "fun a() = 1\n")
        myFixture.addFileToProject("narrow/zeta/z.kt", "fun z() = 2\n")
        myFixture.addFileToProject("narrow/zeta/sub/y.kt", "fun y() = 3\n")
        val panel = CodeReviewPanel(project)
        try {
            val all = listOf("narrow/alpha/a.kt", "narrow/zeta/sub/y.kt", "narrow/zeta/z.kt")
            panel.setScope(myFixture.findFileInTempDir("narrow"), load = true)
            PlatformTestUtil.waitWithEventsDispatching(
                "The scope should load",
                { panel.snapshot != null && panel.listedFiles() == all },
                20,
            )
            val tree = pageDescendants(panel.start.page as Container).filterIsInstance<Tree>().single()
            val useAsScopeButton =
                pageDescendants(
                    panel.start.page as Container,
                ).filterIsInstance<JButton>().single { it.text == "Use as Scope" }

            val zetaNode =
                (tree.model.root as DefaultMutableTreeNode)
                    .depthFirstEnumeration()
                    .toList()
                    .filterIsInstance<DefaultMutableTreeNode>()
                    .single { (it.userObject as? FolderEntry)?.name == "zeta" }
            tree.selectionPath = TreePath(zetaNode.path)

            PlatformTestUtil.waitWithEventsDispatching(
                "Use as Scope should be enabled for the folder",
                { useAsScopeButton.isEnabled },
                5,
            )
            assertEquals(listOf(CodeExclusions.exact("narrow/zeta", directory = true)), panel.excludeSelectionPatterns())

            assertTrue(panel.setScopePath("narrow/zeta"))
            PlatformTestUtil.waitWithEventsDispatching(
                "The narrowed scope should load",
                { panel.listedFiles() == listOf("narrow/zeta/sub/y.kt", "narrow/zeta/z.kt") },
                20,
            )
            assertEquals("narrow/zeta", panel.scope?.path)
        } finally {
            Disposer.dispose(panel)
        }
    }

    fun `test a failed scope load clears pending pipelines and restores the active review`() {
        val source = myFixture.addFileToProject("active/main.kt", "fun main() = 1\n").virtualFile
        val file = myFixture.addFileToProject("fail/a.kt", "fun a() = 1\n").virtualFile
        val dir = file.parent
        val calls = AtomicInteger()
        val panel =
            CodeReviewPanel(project, complete = {
                calls.incrementAndGet()
                error("Pipelines of a failed load must not run")
            })
        try {
            panel.setScope(source.parent, load = true)
            PlatformTestUtil.waitWithEventsDispatching("The active review should load", {
                panel.review.state.snapshot.byPath
                    .containsKey("active/main.kt")
            }, 20)
            val previous = panel.review.state.snapshot
            panel.setScope(dir, load = false)
            PlatformTestUtil.waitWithEventsDispatching("Scope listing should finish", { panel.listing?.scope?.path == "fail" }, 20)

            WriteAction.runAndWait<Throwable> { dir.delete(this) }
            panel.startReview(setOf(ReviewPipeline.SUMMARIES))
            PlatformTestUtil.waitWithEventsDispatching(
                "Loading the deleted scope should fail",
                { panel.status.text.startsWith("Could not load ") },
                20,
            )
            assertFalse(panel.review.state.refreshing)
            assertSame(previous, panel.review.state.snapshot)

            val updated = "fun main() = 3\n"
            WriteAction.runAndWait<Throwable> { VfsUtil.saveText(source, updated) }
            PlatformTestUtil.waitWithEventsDispatching("A save should refresh the restored review", {
                panel.review.state.snapshot.byPath["active/main.kt"]
                    ?.text == updated
            }, 20)
            assertEquals("fail", panel.listing?.scope?.path)

            // Loading the same scope once it exists again runs nothing left over from the failed request.
            val restored = myFixture.addFileToProject("fail/a.kt", "fun a() = 1\n").virtualFile.parent
            panel.setScope(restored, load = true)
            PlatformTestUtil.waitWithEventsDispatching("The restored scope should load", {
                panel.review.state.snapshot.byPath
                    .containsKey("fail/a.kt") &&
                    !panel.review.state.refreshing
            }, 20)
            assertTrue(panel.review.scheduledPipelines.isEmpty())
            assertEquals(0, calls.get())
        } finally {
            Disposer.dispose(panel)
        }
    }

    /** The timers and jobs of the panel's [CodeScopeLoading], to expire and cancel them at a chosen moment. */
    private fun CodeReviewPanel.loadingField(name: String): Any? {
        fun Any.field(name: String) = javaClass.getDeclaredField(name).apply { isAccessible = true }.get(this)
        return field("loading").field(name)
    }

    /** The side panel, its Start page in the editor area, where the source and its files are, and its hub. */
    private fun withStart(panel: CodeReviewPanel): List<java.awt.Component> =
        pageDescendants(panel) + pageDescendants(panel.start.page as Container) + pageDescendants(panel.hub.page as Container)
}
