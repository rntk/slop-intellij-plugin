package dev.insight.review.ui

import com.google.gson.JsonParser
import com.intellij.diff.impl.DiffSettingsHolder
import com.intellij.diff.tools.fragmented.UnifiedDiffTool
import com.intellij.diff.tools.fragmented.UnifiedDiffViewer
import com.intellij.diff.tools.simple.SimpleDiffTool
import com.intellij.diff.tools.util.base.DiffViewerBase
import com.intellij.diff.util.Side
import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.ui.CheckedTreeNode
import dev.insight.agent.SourceSide
import dev.insight.agent.projectContextTools
import dev.insight.codereview.CodeReviewWorkspace
import dev.insight.codereview.codeFile
import dev.insight.codereview.codeSnapshot
import dev.insight.context.ContextData
import dev.insight.context.ContextKeys
import dev.insight.context.ContextScopeKind
import dev.insight.decisions.DecisionAnswer
import dev.insight.decisions.DecisionRequest
import dev.insight.decisions.DecisionResponse
import dev.insight.decisions.DecisionUsage
import dev.insight.diff.DiffFileEditor
import dev.insight.diff.DiffReviewWorkspace
import dev.insight.diff.ReviewFile
import dev.insight.diff.ReviewSnapshot
import dev.insight.llm.Completion
import dev.insight.llm.LlmRole
import dev.insight.llm.LlmToolCall
import dev.insight.review.CanvasTabKey
import dev.insight.review.ReviewSource
import dev.insight.review.ReviewSummaries
import dev.insight.review.ReviewTopics
import dev.insight.review.ReviewVocabulary
import dev.insight.review.SummaryNode
import dev.insight.review.buildSummaryTree
import dev.insight.review.errors.CategoryCheckState
import dev.insight.review.errors.ConstructCategory
import dev.insight.review.errors.ConstructSearchField
import dev.insight.review.errors.ErrorChatScope
import dev.insight.review.errors.ErrorHandlingAnalyzer
import dev.insight.review.errors.ErrorHandlingKind
import dev.insight.review.errors.ErrorHandlingRange
import dev.insight.review.errors.ErrorHandlingReport
import dev.insight.review.errors.ErrorHandlingResult
import dev.insight.review.errors.ErrorHandlingSide
import dev.insight.review.errors.FileErrorHandling
import dev.insight.review.errors.categoryCheckState
import dev.insight.review.errors.errorSiteSources
import dev.insight.settings.PreferenceKeys
import dev.insight.testing.runBlockingWithTimeout
import java.awt.Component
import java.awt.Container
import java.awt.Point
import java.awt.datatransfer.DataFlavor
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import javax.swing.JCheckBoxMenuItem
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JMenu
import javax.swing.JMenuItem
import javax.swing.JPopupMenu
import javax.swing.JScrollPane
import javax.swing.SwingUtilities
import javax.swing.tree.TreePath

@Suppress("ktlint:standard:function-naming")
class ErrorHandlingPageTest : BasePlatformTestCase() {
    fun `test code review tree filtering stepping and snippet mode`() {
        val javaSource =
            """
            package demo;
            public class Alpha {
                void first() {
                    try {
                        step();
                    } catch (Exception e) {
                        throw new RuntimeException(e);
                    }
                }
            }
            """.trimIndent() + "\n"

        val ktSource =
            """
            package demo
            fun beta(x: String?) {
                requireNotNull(x)
            }
            """.trimIndent() + "\n"

        val files =
            listOf(
                codeFile("src/demo/Alpha.java", javaSource),
                codeFile("src/demo/Beta.kt", ktSource),
            )
        val report = runBlockingWithTimeout { ErrorHandlingAnalyzer(project).analyze(files) }
        assertEquals(3, report.totalRanges)

        var opened: Pair<String, Int>? = null
        val page =
            ErrorHandlingPage(
                project = project,
                onClose = {},
                onOpenInEditor = { path, line -> opened = path to line },
            )
        try {
            ApplicationManager.getApplication().invokeAndWait {
                assertEquals("Previous occurrence", page.prevButton.accessibleContext.accessibleName)
                assertEquals("Next occurrence", page.nextButton.accessibleContext.accessibleName)
                page.show(ErrorHandlingCard(files, ErrorHandlingResult.Ready(report), isDiff = false, revision = 1))
                assertEquals(3, page.itemCount())
                assertEquals("src/demo/Alpha.java", page.currentItem()?.file?.path)
                assertEquals(ErrorHandlingKind.TRY_CATCH, page.currentItem()?.range?.kind)

                val occurrence = page.tree.selectionPath
                val fileRow = occurrence.parentPath
                val folderRow = fileRow.parentPath

                fun actions(path: javax.swing.tree.TreePath) =
                    page
                        .treeContextMenu(path)
                        ?.components
                        ?.filterIsInstance<JMenuItem>()
                        ?.map { it.text }
                assertEquals(listOf("Context…", "Chat about file", "Ignore file \"Alpha.java\""), actions(fileRow))
                assertEquals(listOf("Context…", "Ignore folder \"src/demo\""), actions(folderRow))
                assertEquals(
                    listOf(
                        "Context…",
                        "Chat about occurrence",
                        "Chat about file",
                        "Score with a yes/no question…",
                        "Get an answer in Answers…",
                    ),
                    actions(occurrence),
                )
                val range = page.currentItem()!!.range
                val lines = range.startLine..range.endLine
                val source = files.first()
                val scopes = errorOccurrencePickerScopes(project, source, range, ContextData())
                assertEquals(ContextScopeKind.SELECTION, scopes.first().kind)
                assertEquals(lines, scopes.first().lines)
                assertTrue(scopes.any { it.kind == ContextScopeKind.FILE && it.lines == null })

                // Step forward through all 3 items and wrap around
                page.step(1)
                assertEquals(ErrorHandlingKind.THROW_RAISE, page.currentItem()?.range?.kind)
                page.step(1)
                assertEquals("src/demo/Beta.kt", page.currentItem()?.file?.path)
                assertEquals(ErrorHandlingKind.ASSERTION, page.currentItem()?.range?.kind)
                page.step(1)
                assertEquals("src/demo/Alpha.java", page.currentItem()?.file?.path)

                // Step backward wraps to last item
                page.step(-1)
                assertEquals("src/demo/Beta.kt", page.currentItem()?.file?.path)

                // Open in editor callback
                page.openEditorButton.doClick()
                assertEquals("src/demo/Beta.kt" to 3, opened)

                // Switch to Snippet mode
                page.setViewMode(ErrorViewMode.SNIPPET)
                assertEquals(ErrorViewMode.SNIPPET, page.viewModeCombo.selectedItem)

                // Search narrows the list; the fields menu chooses where it looks
                assertEquals("In: Construct, Code line, Path", page.searchFieldsButton.text)
                page.setSearch("runtimeex")
                assertEquals(1, page.itemCount())
                assertEquals(ErrorHandlingKind.THROW_RAISE, page.currentItem()?.range?.kind)
                assertEquals(
                    "runtimeex",
                    page
                        .currentExport()
                        .second.search
                        ?.query,
                )
                page.setSearch("step", setOf(ConstructSearchField.CODE))
                assertEquals(0, page.itemCount())
                assertEquals("No occurrences match the search", page.tree.emptyText.text)
                page.setSearch("step", setOf(ConstructSearchField.SOURCE))
                assertEquals(1, page.itemCount())
                assertEquals(ErrorHandlingKind.TRY_CATCH, page.currentItem()?.range?.kind)
                assertEquals("In: Source", page.searchFieldsButton.text)
                assertEquals(
                    listOf(false, false, true, false),
                    page
                        .searchFieldsMenu()
                        .components
                        .filterIsInstance<JCheckBoxMenuItem>()
                        .map { it.isSelected },
                )
                page.setSearch("-alpha", ConstructSearchField.DEFAULT)
                assertEquals(1, page.itemCount())
                assertEquals("src/demo/Beta.kt", page.currentItem()?.file?.path)
                page.setSearch("")
                assertEquals(3, page.itemCount())
                assertNull(page.currentExport().second.search)

                // Filter by kind
                page.setKindSelection(setOf(ErrorHandlingKind.THROW_RAISE))
                assertEquals(1, page.itemCount())
                assertEquals(ErrorHandlingKind.THROW_RAISE, page.currentItem()?.range?.kind)
            }
        } finally {
            ApplicationManager.getApplication().invokeAndWait { Disposer.dispose(page) }
        }
    }

    fun `test diff review changedOnly filter and diff mode`() {
        val before =
            """
            package demo;
            public class Diffed {
                void old() {
                    try { a(); } catch (Exception e) {}
                }
            }
            """.trimIndent() + "\n"

        val after =
            """
            package demo;
            public class Diffed {
                void old() {
                    try { a(); } catch (Exception e) {}
                }
                void added() {
                    throw new IllegalArgumentException("bad");
                }
            }
            """.trimIndent() + "\n"

        val patch =
            """
            @@ -4,2 +4,5 @@
                     try { a(); } catch (Exception e) {}
                 }
            +    void added() {
            +        throw new IllegalArgumentException("bad");
            +    }
             }
            """.trimIndent() + "\n"

        val reviewFile = ReviewFile("src/demo/Diffed.java", "/p/src/demo/Diffed.java", null, "modified", patch, "fp", before, after)
        val report = runBlockingWithTimeout { ErrorHandlingAnalyzer(project).analyze(listOf(reviewFile)) }

        val page = ErrorHandlingPage(project = project, onClose = {}, onOpenInEditor = { _, _ -> })
        try {
            ApplicationManager.getApplication().invokeAndWait {
                page.show(ErrorHandlingCard(listOf(reviewFile), ErrorHandlingResult.Ready(report), isDiff = true, revision = 1))
                assertTrue(page.changedOnlyCheckBox.isVisible)
                assertEquals(2, page.itemCount())
                assertEquals(ErrorViewMode.DIFF, page.viewModeCombo.selectedItem)

                page.changedOnlyCheckBox.doClick()
                assertEquals(1, page.itemCount())
                assertEquals(ErrorHandlingKind.THROW_RAISE, page.currentItem()?.range?.kind)
                assertTrue(page.currentItem()?.range?.inDiff == true)
                assertEquals("Context…", (page.treeContextMenu(page.tree.selectionPath)?.getComponent(0) as JMenuItem).text)
                val range = page.currentItem()!!.range
                val lines = range.startLine..range.endLine
                val scopes = errorOccurrencePickerScopes(project, reviewFile, range, ContextData())
                assertEquals(ContextScopeKind.SELECTION, scopes.first().kind)
                assertEquals(lines, scopes.first().lines)
                assertEquals(SourceSide.AFTER, scopes.first().side)
                assertTrue(scopes.any { it.kind == ContextScopeKind.FILE_DIFF })

                val removed =
                    report.files
                        .single()
                        .ranges
                        .first()
                        .copy(side = ErrorHandlingSide.BEFORE)
                val removedLines = removed.startLine..removed.endLine
                val removedScopes = errorOccurrencePickerScopes(project, reviewFile, removed, ContextData())
                assertEquals(SourceSide.BEFORE, removedScopes.first().side)
                assertEquals(removedLines, removedScopes.first().lines)
                assertTrue(removedScopes.first().text.contains("catch"))

                page.setViewMode(ErrorViewMode.FULL_FILE)
                assertEquals(ErrorViewMode.FULL_FILE, page.viewModeCombo.selectedItem)
            }
        } finally {
            ApplicationManager.getApplication().invokeAndWait { Disposer.dispose(page) }
        }
    }

    fun `test file and occurrence rows navigate in both diff tools`() {
        val path = "src/Example.kt"
        val after = (1..80).joinToString("\n") { "// line $it" }
        val before = "// removed line\n$after"
        val file = ReviewFile(path, "/p/$path", null, "modified", "", "fp", before, after)
        val ranges =
            listOf(10, 65).map {
                ErrorHandlingRange(it, it, ErrorHandlingKind.THROW_RAISE, "Throw", "", inDiff = true)
            }
        val report = ErrorHandlingReport(listOf(FileErrorHandling(path, "/p/$path", ranges)), 1, 0)
        val page = ErrorHandlingPage(project = project, onClose = {}, onOpenInEditor = { _, _ -> })
        val settings = DiffSettingsHolder.DiffSettings.getSettings()
        val originalToolOrder = settings.diffToolsOrder.toList()
        try {
            ApplicationManager.getApplication().invokeAndWait {
                page.show(ErrorHandlingCard(listOf(file), ErrorHandlingResult.Ready(report), isDiff = true, revision = 1))
                val firstRow = page.tree.selectionPath
                val fileRow = firstRow.parentPath
                val secondRow = fileRow.pathByAddingChild(page.tree.model.getChild(fileRow.lastPathComponent, 1))
                val diff = descendants(page.card).filterIsInstance<DiffFileEditor>().single()
                for (tool in listOf(SimpleDiffTool.INSTANCE, UnifiedDiffTool.INSTANCE)) {
                    diff.panel.switchToDiffTool(tool)
                    PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
                    val viewer = diff.panel.activeViewer as DiffViewerBase
                    viewer.rediff(true)
                    val editor = if (viewer is UnifiedDiffViewer) viewer.editor else diff.editors(Side.RIGHT).single()

                    fun assertAt(line: Int) {
                        val actual = editor.caretModel.logicalPosition.line
                        val sourceLine =
                            if (viewer is UnifiedDiffViewer) {
                                viewer.transferLineFromOnesideStrict(
                                    Side.RIGHT,
                                    actual,
                                )
                            } else {
                                actual
                            }
                        assertEquals(line - 1, sourceLine)
                    }

                    fun select(
                        path: TreePath,
                        line: Int,
                    ) {
                        page.tree.selectionPath = path
                        assertEquals(path, page.tree.selectionPath)
                        assertAt(line)
                    }

                    select(secondRow, 65)
                    select(fileRow, 10)
                    select(firstRow, 10)
                }
            }
        } finally {
            ApplicationManager.getApplication().invokeAndWait {
                Disposer.dispose(page)
                settings.diffToolsOrder = originalToolOrder
            }
        }
    }

    fun `test Constructs tile is present and opens card in CodeReviewWorkspace and DiffReviewWorkspace`() {
        val ktSource = "fun boom() { throw IllegalStateException(\"x\") }\n"
        val codeTab = CodeReviewWorkspace(project, { emptyList() }, { _, _ -> })
        try {
            ApplicationManager.getApplication().invokeAndWait {
                codeTab.update(codeSnapshot(codeFile("src/Boom.kt", ktSource)))
                assertTrue("view-error-handling" in codeTab.tileGrid.tiles.map { it.id })
                assertTrue("Constructs" in viewLabels(codeTab))

                chooseView(codeTab, "Constructs")
                assertEquals(CanvasTabKey.ErrorHandling, codeTab.canvas.selectedKey)
                assertTrue(codeTab.state.isShown(CanvasTabKey.ErrorHandling))
                assertEquals("Constructs", shownView(codeTab))
            }
            PlatformTestUtil.waitWithEventsDispatching("CodeReviewWorkspace error handling scan should finish", {
                tileStats(codeTab, "view-error-handling") == listOf("1 occurrence", "1 file")
            }, 10)
        } finally {
            ApplicationManager.getApplication().invokeAndWait { Disposer.dispose(codeTab) }
        }

        val diffTab = DiffReviewWorkspace(project, { emptyList() }, {})
        try {
            ApplicationManager.getApplication().invokeAndWait {
                val rf = ReviewFile("src/Boom.kt", "/p/src/Boom.kt", null, "added", "@@ -0,0 +1 @@\n+$ktSource", "fp", "", ktSource)
                diffTab.update(ReviewSnapshot(listOf(rf), emptyList()))
                assertTrue("view-error-handling" in diffTab.tileGrid.tiles.map { it.id })
                assertTrue("Constructs" in viewLabels(diffTab))

                chooseView(diffTab, "Constructs")
                assertEquals(CanvasTabKey.ErrorHandling, diffTab.canvas.selectedKey)
                assertTrue(diffTab.state.isShown(CanvasTabKey.ErrorHandling))
                assertEquals("Constructs", shownView(diffTab))
            }
            PlatformTestUtil.waitWithEventsDispatching("DiffReviewWorkspace error handling scan should finish", {
                tileStats(diffTab, "view-error-handling") == listOf("1 occurrence", "1 file")
            }, 10)
        } finally {
            ApplicationManager.getApplication().invokeAndWait { Disposer.dispose(diffTab) }
        }
    }

    fun `test ignore list filters tree, validates patterns, and skips ignored files when asking Decisions API`() {
        val prodSource =
            """
            package demo
            fun prod() {
                throw IllegalStateException("prod")
            }
            """.trimIndent() + "\n"
        val testSource =
            """
            package demo
            fun testCase() {
                try {
                    prod()
                } catch (e: Exception) {
                    throw RuntimeException(e)
                }
            }
            """.trimIndent() + "\n"
        val moduleSource =
            """
            package legacy
            fun legacyFn(x: String?) {
                requireNotNull(x)
            }
            """.trimIndent() + "\n"

        val files =
            listOf(
                codeFile("app/src/main/Prod.kt", prodSource),
                codeFile("app/src/test/ProdTest.kt", testSource),
                codeFile("legacy-module/src/Legacy.kt", moduleSource),
            )
        val report = runBlockingWithTimeout { ErrorHandlingAnalyzer(project).analyze(files) }
        assertEquals(4, report.totalRanges)

        val askedFiles = mutableListOf<String>()
        val page =
            ErrorHandlingPage(
                project = project,
                onClose = {},
                onOpenInEditor = { _, _ -> },
                decisions = {
                    { request: DecisionRequest ->
                        for (question in request.questions.values) {
                            val file =
                                question.instructions.asJsonObject
                                    .getAsJsonObject("site")["file"]
                                    .asString
                            synchronized(askedFiles) { askedFiles += file }
                        }
                        DecisionResponse(
                            "test",
                            request.questions.keys.associateWith { DecisionAnswer.Noul(0.95) },
                            DecisionUsage(1, 1),
                        )
                    }
                },
            )
        try {
            ApplicationManager.getApplication().invokeAndWait {
                page.show(ErrorHandlingCard(files, ErrorHandlingResult.Ready(report), isDiff = false, revision = 1))
                assertEquals(4, page.itemCount())

                // Toggle ignore panel and add patterns for test/ and legacy-module/
                page.ignoreToggleButton.doClick()
                assertTrue(page.ignorePanel.isVisible)
                page.setIgnorePatterns("test/\nlegacy-module/")

                assertEquals("Paths: 2 ignored", page.ignoreToggleButton.text)
                assertFalse(page.ignoreErrorLabel.isVisible)
                assertEquals(1, page.itemCount())
                assertEquals("app/src/main/Prod.kt", page.currentItem()?.file?.path)
                // Kind chooser counts reflect only non-ignored files (1 Throw / Raise)
                assertEquals(1, page.kindChooser.counts?.get(ErrorHandlingKind.THROW_RAISE))
                assertEquals(1, ErrorHandlingKind.DEFAULT_SELECTION.sumOf { page.kindChooser.counts?.get(it) ?: 0 })

                // Invalid pattern shows error and preserves prior valid ignore filter
                page.setIgnorePatterns("src/[broken")
                assertTrue(page.ignoreErrorLabel.isVisible)
                assertEquals(1, page.itemCount())

                // Restore valid ignore patterns before running rank
                page.setIgnorePatterns("test/\nlegacy-module/")
                assertFalse(page.ignoreErrorLabel.isVisible)

                // Rank Decisions API: only Prod.kt should be sent, never ProdTest.kt or Legacy.kt
                page.rank("Is this exception unhandled?")
            }

            PlatformTestUtil.waitWithEventsDispatching("Rank should finish", {
                askedFiles.isNotEmpty() && page.itemCount() == 1 && page.currentItem()?.score != null
            }, 10)

            assertEquals(listOf("app/src/main/Prod.kt"), askedFiles)

            // Clearing the ignore list restores all 4 occurrences
            ApplicationManager.getApplication().invokeAndWait {
                page.clearIgnoreButton.doClick()
                assertEquals("Paths: all", page.ignoreToggleButton.text)
                assertEquals("", page.ignorePatternsArea.text)
                // Clearing the rank filter shows all 4 occurrences again
                page.clearRank()
                assertFalse(page.isRankActive())
                assertEquals(4, page.itemCount())
            }
        } finally {
            PropertiesComponent.getInstance(project).unsetValue(PreferenceKeys.ERROR_HANDLING_IGNORE_PATTERNS)
            ApplicationManager.getApplication().invokeAndWait { Disposer.dispose(page) }
        }
    }

    fun `test Topics tab renders the topics card for the scanned sites`() {
        val files = listOf(codeFile("src/demo/Alpha.kt", TOPICS_SOURCE))
        val report = runBlockingWithTimeout { ErrorHandlingAnalyzer(project).analyze(files) }
        assertTrue(report.totalRanges > 0)

        val page = ErrorHandlingPage(project = project, onClose = {}, onOpenInEditor = { _, _ -> })
        try {
            ApplicationManager.getApplication().invokeAndWait {
                page.show(ErrorHandlingCard(files, ErrorHandlingResult.Ready(report), isDiff = false, revision = 1))
                assertFalse(page.isTopicsActive())
                page.mainTabs.selectedComponent = page.topicsTab.component
                assertTrue(page.isTopicsActive())
                val status = descendants(page.topicsTab.component).filterIsInstance<JLabel>().single { it.name == "topics-status" }
                assertTrue(status.text, status.text.contains("0 of ${report.totalRanges} sites"))
            }
        } finally {
            ApplicationManager.getApplication().invokeAndWait { Disposer.dispose(page) }
        }
    }

    fun `test Topics tab classifies every site and keeps topic headings visible while scrolling`() {
        val files = (1..8).map { codeFile("src/demo/Alpha$it.kt", TOPICS_SOURCE) }
        val report = runBlockingWithTimeout { ErrorHandlingAnalyzer(project).analyze(files) }
        val total = report.totalRanges
        assertTrue(total > 0)

        val page =
            ErrorHandlingPage(
                project = project,
                onClose = {},
                onOpenInEditor = { _, _ -> },
                completion = { { _ -> Completion("""{"topic":"Log and continue > I/O","reason":"r"}""") } },
            )
        try {
            ApplicationManager.getApplication().invokeAndWait {
                page.show(ErrorHandlingCard(files, ErrorHandlingResult.Ready(report), isDiff = false, revision = 1))
                page.mainTabs.selectedComponent = page.topicsTab.component
                page.topicsTab.classifyOrStop()
            }
            PlatformTestUtil.waitWithEventsDispatching("Topics classification should finish", {
                !page.topicsTab.isRunning()
            }, 20)
            ApplicationManager.getApplication().invokeAndWait {
                val status = descendants(page.topicsTab.component).filterIsInstance<JLabel>().single { it.name == "error-topics-status" }
                assertTrue(status.text, status.text.startsWith("$total of $total sites classified"))
                val header = descendants(page.topicsTab.component).filterIsInstance<JLabel>().single { it.name == "topics-status" }
                assertTrue(header.text, header.text.contains("$total of $total sites"))

                val tab = page.topicsTab.component
                assertStickyTopicHeading(tab)
                selectTopicsMode(descendants(tab), "Document")
                assertStickyTopicHeading(tab)
            }
        } finally {
            ApplicationManager.getApplication().invokeAndWait { Disposer.dispose(page) }
        }
    }

    fun `test errorTopicContextPick for multi-file diff topic`() {
        val fileA = ReviewFile("src/demo/A.kt", "/repo/src/demo/A.kt", null, "added", "", "fpA", before = null, after = TOPICS_SOURCE)
        val fileB = ReviewFile("src/demo/B.kt", "/repo/src/demo/B.kt", null, "added", "", "fpB", before = null, after = TOPICS_SOURCE)
        val files = listOf(fileA, fileB)
        val report = runBlockingWithTimeout { ErrorHandlingAnalyzer(project).analyze(files) }
        val sites = errorSiteSources(report, files.associateBy { it.path })
        assertTrue(sites.size >= 4)

        var wallOpened: Pair<List<ReviewSource>, String>? = null
        val pick =
            errorTopicContextPick(
                project = project,
                label = "Log and continue",
                sites = sites,
                sourcesByPath = files.associateBy { it.path },
                openOnWall = { selected, title -> wallOpened = selected to title },
            )!!

        val scope = pick.candidates.single()
        assertEquals(ContextScopeKind.CHANGE, scope.kind)
        assertEquals(listOf("src/demo/A.kt", "src/demo/B.kt"), scope.files)
        val linked = pick.data[ContextKeys.LINKED_FILES]!!
        assertEquals(listOf("src/demo/A.kt", "src/demo/B.kt"), linked.map { it.path })
        assertNotNull(linked[0].lines)

        pick.data[ContextKeys.OPEN_ON_DIFFS_WALL]!!.invoke(scope)
        assertEquals(files to "Log and continue", wallOpened)
        assertNull(pick.data[ContextKeys.OPEN_ON_CODE_WALL])
    }

    fun `test errorTopicContextPick for multi-file code topic`() {
        val fileA = codeFile("src/demo/A.kt", TOPICS_SOURCE)
        val fileB = codeFile("src/demo/B.kt", TOPICS_SOURCE)
        val files = listOf(fileA, fileB)
        val report = runBlockingWithTimeout { ErrorHandlingAnalyzer(project).analyze(files) }
        val sites = errorSiteSources(report, files.associateBy { it.path })

        var wallOpened: Pair<List<ReviewSource>, String>? = null
        val pick =
            errorTopicContextPick(
                project = project,
                label = "Log and continue",
                sites = sites,
                sourcesByPath = files.associateBy { it.path },
                openOnWall = { selected, title -> wallOpened = selected to title },
            )!!

        val scope = pick.candidates.single()
        assertEquals(ContextScopeKind.CHANGE, scope.kind)
        assertEquals(listOf("src/demo/A.kt", "src/demo/B.kt"), pick.data[ContextKeys.LINKED_FILES]!!.map { it.path })
        pick.data[ContextKeys.OPEN_ON_CODE_WALL]!!.invoke(scope)
        assertEquals(files to "Log and continue", wallOpened)
        assertNull(pick.data[ContextKeys.OPEN_ON_DIFFS_WALL])
    }

    fun `test errorTopicContextPick for single error site`() {
        val code = codeFile("src/demo/Alpha.kt", TOPICS_SOURCE)
        val diff =
            ReviewFile("src/demo/Alpha.kt", "/repo/src/demo/Alpha.kt", null, "added", "", "fpAlpha", before = null, after = TOPICS_SOURCE)
        val codeReport = runBlockingWithTimeout { ErrorHandlingAnalyzer(project).analyze(listOf(code)) }
        val codeSite = errorSiteSources(codeReport, mapOf(code.path to code)).first()

        var canvasNode: SummaryNode? = null
        var codeWallOpened: Pair<List<ReviewSource>, String>? = null
        val codePick =
            errorTopicContextPick(
                project = project,
                label = codeSite.path,
                sites = listOf(codeSite),
                sourcesByPath = mapOf(code.path to code),
                openOnCanvas = { canvasNode = it },
                openOnWall = { selected, title -> codeWallOpened = selected to title },
            )!!

        val firstScope = codePick.candidates.first()
        assertEquals(ContextScopeKind.SELECTION, firstScope.kind)
        assertEquals(codeSite.range.startLine..codeSite.range.endLine, firstScope.lines)
        assertTrue(codePick.candidates.any { it.kind == ContextScopeKind.FILE })
        codePick.data[ContextKeys.OPEN_ON_CANVAS]!!.invoke(firstScope)
        assertEquals(code.path, canvasNode?.path)
        assertEquals(codeSite.range.startLine..codeSite.range.endLine, canvasNode?.lines)
        codePick.data[ContextKeys.OPEN_ON_CODE_WALL]!!.invoke(firstScope)
        assertEquals(listOf(code) to firstScope.label, codeWallOpened)

        val diffReport = runBlockingWithTimeout { ErrorHandlingAnalyzer(project).analyze(listOf(diff)) }
        val diffSite = errorSiteSources(diffReport, mapOf(diff.path to diff)).first()
        var diffsWallOpened: Pair<List<ReviewSource>, String>? = null
        val diffPick =
            errorTopicContextPick(
                project = project,
                label = diffSite.path,
                sites = listOf(diffSite),
                sourcesByPath = mapOf(diff.path to diff),
                openOnWall = { selected, title -> diffsWallOpened = selected to title },
            )!!
        assertEquals(ContextScopeKind.SELECTION, diffPick.candidates.first().kind)
        assertTrue(diffPick.candidates.any { it.kind == ContextScopeKind.FILE_DIFF })
        diffPick.data[ContextKeys.OPEN_ON_DIFFS_WALL]!!.invoke(diffPick.candidates.first())
        assertEquals(listOf(diff) to diffPick.candidates.first().label, diffsWallOpened)
    }

    fun `test ErrorTopicsTab installs Context menu across Hierarchy Document and Radar modes`() {
        val files = listOf(codeFile("src/demo/Alpha.kt", TOPICS_SOURCE), codeFile("src/demo/Beta.kt", TOPICS_SOURCE))
        val report = runBlockingWithTimeout { ErrorHandlingAnalyzer(project).analyze(files) }
        val total = report.totalRanges
        assertTrue(total > 0)

        val page =
            ErrorHandlingPage(
                project = project,
                onClose = {},
                onOpenInEditor = { _, _ -> },
                completion = { { _ -> Completion("""{"topic":"Log and continue > I/O","reason":"r"}""") } },
            )
        try {
            ApplicationManager.getApplication().invokeAndWait {
                page.show(ErrorHandlingCard(files, ErrorHandlingResult.Ready(report), isDiff = false, revision = 1))
                page.mainTabs.selectedComponent = page.topicsTab.component
                page.topicsTab.classifyOrStop()
            }
            PlatformTestUtil.waitWithEventsDispatching("Topics classification should finish", {
                !page.topicsTab.isRunning()
            }, 20)
            ApplicationManager.getApplication().invokeAndWait {
                val tab = page.topicsTab.component
                assertHasContextMenu(descendants(tab).filterIsInstance<JComponent>().first { it.name?.startsWith("topic:0:") == true })
                assertHasContextMenu(descendants(tab).filterIsInstance<JComponent>().first { it.name?.startsWith("file:") == true })

                selectTopicsMode(descendants(tab), "Document")
                assertDocumentContextMenus(descendants(tab).filterIsInstance<ChangeTopicsPanel>().single())

                selectTopicsMode(descendants(tab), "Radar")
                val radar = descendants(tab).filterIsInstance<RadarChartPanel>().single()
                radar.setSize(520, 520)
                val radarMenu = radar.contextMenuAt(Point(radar.width / 2, radar.height / 4))
                assertNotNull(radarMenu)
                assertTrue(radarMenu!!.components.filterIsInstance<JMenuItem>().any { it.name == "summary-action:Context" })
            }
        } finally {
            ApplicationManager.getApplication().invokeAndWait { Disposer.dispose(page) }
        }
    }

    fun `test NoteCanvas Topics view installs Context menu across Hierarchy Document and Radar modes`() {
        val files = listOf(codeFile("src/demo/Alpha.kt", TOPICS_SOURCE), codeFile("src/demo/Beta.kt", TOPICS_SOURCE))
        val topics = ReviewTopics(files, mapOf("src/demo/Alpha.kt" to "Errors > Catch", "src/demo/Beta.kt" to "Errors > Catch"))
        val canvas =
            NoteCanvas(
                {},
                {},
                project = project,
                vocabulary = ReviewVocabulary.CODE,
                summaryActions = SummaryCanvasActions(openOnCanvas = {}),
            ).apply { setSize(1200, 800) }
        try {
            ApplicationManager.getApplication().invokeAndWait {
                canvas.showNotes(
                    CanvasState(emptyList(), topics = TopicsCard(topics, ReviewSummaries(buildSummaryTree(files)), canRun = true)),
                )
                assertHasContextMenu(descendants(canvas).filterIsInstance<JComponent>().first { it.name?.startsWith("topic:0:") == true })
                assertHasContextMenu(descendants(canvas).filterIsInstance<JComponent>().first { it.name?.startsWith("file:") == true })

                selectTopicsMode(descendants(canvas), "Document")
                assertDocumentContextMenus(descendants(canvas).filterIsInstance<ChangeTopicsPanel>().single())

                selectTopicsMode(descendants(canvas), "Radar")
                val radar = descendants(canvas).filterIsInstance<RadarChartPanel>().single()
                radar.setSize(520, 520)
                val radarMenu = radar.contextMenuAt(Point(radar.width / 2, radar.height / 4))
                assertNotNull(radarMenu)
                assertTrue(radarMenu!!.components.filterIsInstance<JMenuItem>().any { it.name == "summary-action:Context" })
            }
        } finally {
            ApplicationManager.getApplication().invokeAndWait { Disposer.dispose(canvas) }
        }
    }

    fun `test Context action prepares scopes after it moves into the displayed menu`() {
        val captured = codeFile("src/demo/Alpha.kt", TOPICS_SOURCE)
        val prepared = AtomicBoolean()
        val source =
            object : ReviewSource by captured {
                override val text: String?
                    get() = captured.text.also { prepared.set(true) }
            }
        ApplicationManager.getApplication().invokeAndWait {
            val owner = JLabel("Topic")
            installSummaryEntryMenu(owner) {
                JPopupMenu().apply {
                    addSummaryContextItem(this, project, fileContextNode(source), listOf(source))
                }
            }
            val displayed = owner.componentPopupMenu
            displayed.invoker = owner
            (displayed.getComponent(0) as JMenuItem).doClick(0)
        }
        PlatformTestUtil.waitWithEventsDispatching("Context should prepare scopes from the displayed menu", {
            prepared.get()
        }, 5)
    }

    /** Topic cards, files and margin notes of the Document all offer Context. */
    private fun assertDocumentContextMenus(panel: ChangeTopicsPanel) {
        panel.animated = false
        assertHasContextMenu(panel.entryMenu(panel.railKeys.first { it.startsWith("0:") }), "topic card")
        assertHasContextMenu(panel.entryMenu("file:${panel.sectionPath(0)}"), "file")
        if (panel.width <= 0) panel.setSize(1200, 800)
        panel.focusFile(0)
        assertHasContextMenu(panel.shownNote()!!)
    }

    private fun assertHasContextMenu(component: JComponent) = assertHasContextMenu(component.componentPopupMenu, component.name)

    private fun assertHasContextMenu(
        menu: JPopupMenu?,
        name: String?,
    ) {
        val popup = menu
        assertNotNull("Expected popup menu on $name", popup)
        if (popup!!.componentCount == 0) {
            popup.popupMenuListeners.forEach {
                it.popupMenuWillBecomeVisible(javax.swing.event.PopupMenuEvent(popup))
            }
        }
        assertTrue(
            "Expected summary-action:Context in popup menu of $name",
            popup.components.filterIsInstance<JMenuItem>().any { it.name == "summary-action:Context" },
        )
    }

    private fun descendants(container: Container): List<Component> =
        container.components.flatMap { listOf(it) + (it as? Container)?.let(::descendants).orEmpty() }

    /** The Document keeps a long topic's card, and the title painted on it, in view while the camera moves through its files. */
    private fun assertStickyDocumentTopic(panel: ChangeTopicsPanel) {
        panel.animated = false
        panel.setSize(1100, 200)
        panel.zoomTo(1.0)
        val key = panel.railKeys.first { it.startsWith("0:") }
        val card = panel.railCardBounds(key)!!
        val stickyThreshold = card.y + minOf(100, card.height / 4)
        while (panel.toDocument(Point(0, 0)).y < stickyThreshold) {
            panel.navigate(dev.insight.codereview.DeepTopicsKey.DOWN)
        }
        val shown = panel.railCardOnScreen(key)!!
        assertTrue(shown.y < 0)
        assertTrue(shown.maxY > 0)
    }

    private fun assertStickyTopicHeading(tab: Container) {
        descendants(tab).filterIsInstance<ChangeTopicsPanel>().firstOrNull()?.let {
            assertStickyDocumentTopic(it)
            return
        }
        val topic = descendants(tab).filterIsInstance<JComponent>().first { it.name?.startsWith("topic:0:") == true }
        val scroll = SwingUtilities.getAncestorOfClass(JScrollPane::class.java, topic) as JScrollPane
        scroll.setSize(1100, 200)

        fun layout(container: Container) {
            container.doLayout()
            container.components.filterIsInstance<Container>().forEach(::layout)
        }
        layout(scroll)

        val viewport = scroll.viewport
        viewport.viewPosition = Point()
        val heading = topic.getComponent(0)
        val start = SwingUtilities.convertPoint(heading, 0, 0, viewport.view).y
        val offset = start + heading.height + 10
        assertTrue(topic.height > heading.height + offset)
        assertTrue(scroll.verticalScrollBar.maximum - scroll.verticalScrollBar.visibleAmount >= offset)

        viewport.viewPosition = Point(0, offset)
        assertEquals(0, SwingUtilities.convertPoint(heading, 0, 0, viewport).y)
        topic.doLayout()
        assertEquals(0, SwingUtilities.convertPoint(heading, 0, 0, viewport).y)

        viewport.viewPosition = Point()
        assertEquals(start, SwingUtilities.convertPoint(heading, 0, 0, viewport).y)
    }

    fun `test docked chat opens for occurrence and file and uses project read and list tools`() {
        val mainSource =
            """
            package demo
            fun callHelper() {
                try {
                    loadData()
                } catch (e: Exception) {
                    throw IllegalStateException(e)
                }
            }
            """.trimIndent() + "\n"
        val helperSource =
            """
            package demo
            fun loadData(): String {
                throw java.io.IOException("disk error")
            }
            """.trimIndent() + "\n"
        myFixture.addFileToProject("src/demo/Main.kt", mainSource)
        myFixture.addFileToProject("src/demo/Helper.kt", helperSource)

        val files = listOf(codeFile("src/demo/Main.kt", mainSource))
        val report = runBlockingWithTimeout { ErrorHandlingAnalyzer(project).analyze(files) }
        assertTrue(report.totalRanges >= 1)

        val seenSystemPrompts = mutableListOf<String>()
        var round = 0
        val page =
            ErrorHandlingPage(
                project = project,
                onClose = {},
                onOpenInEditor = { _, _ -> },
                completion = {
                    { request ->
                        seenSystemPrompts += request.messages.first { it.role == LlmRole.SYSTEM }.content
                        round++
                        when (round) {
                            1 ->
                                Completion(
                                    "",
                                    toolCalls = listOf(LlmToolCall("t1", "list_files", JsonParser.parseString("{}").asJsonObject)),
                                )
                            2 ->
                                Completion(
                                    "",
                                    toolCalls =
                                        listOf(
                                            LlmToolCall(
                                                "t2",
                                                "read_file",
                                                JsonParser.parseString("""{"path":"src/demo/Helper.kt"}""").asJsonObject,
                                            ),
                                        ),
                                )
                            else -> Completion("`loadData()` in `src/demo/Helper.kt:3` throws `IOException`.")
                        }
                    }
                },
                chatTools = { projectContextTools(project) },
            )
        try {
            lateinit var occurrenceKey: String
            lateinit var fileKey: String
            ApplicationManager.getApplication().invokeAndWait {
                assertFalse(page.chatButton.isEnabled)
                assertNull(page.chatMenu())
                page.show(ErrorHandlingCard(files, ErrorHandlingResult.Ready(report), isDiff = false, revision = 1))
                val item = page.currentItem()!!
                occurrenceKey = ErrorChatScope.Occurrence(item.file, item.range).key
                fileKey = ErrorChatScope.File(item.file).key

                fun clickChat(name: String) {
                    page
                        .chatMenu()!!
                        .components
                        .filterIsInstance<JMenuItem>()
                        .single { it.name == name }
                        .doClick()
                }

                assertTrue(page.chatButton.isEnabled)
                assertNull(page.shownChatKey())
                assertNull(
                    page
                        .chatMenu()!!
                        .components
                        .filterIsInstance<JMenuItem>()
                        .find { it.name == "error-handling-chat-close" },
                )

                // Open occurrence chat via the Chat menu; choosing it again keeps it open.
                clickChat("error-handling-chat-occurrence")
                assertEquals(occurrenceKey, page.shownChatKey())
                assertNotNull(page.chatWindow(occurrenceKey))

                clickChat("error-handling-chat-occurrence")
                assertEquals(occurrenceKey, page.shownChatKey())

                // Close is offered while a chat is shown.
                clickChat("error-handling-chat-close")
                assertNull(page.shownChatKey())

                // Open file chat via the menu, then switch back to occurrence chat.
                clickChat("error-handling-chat-file")
                assertEquals(fileKey, page.shownChatKey())
                assertNotNull(page.chatWindow(fileKey))

                clickChat("error-handling-chat-occurrence")
                assertEquals(occurrenceKey, page.shownChatKey())
                page.chatWindow(occurrenceKey)!!.send("What can loadData() throw?")
            }

            PlatformTestUtil.waitWhileBusy {
                val win = page.chatWindow(occurrenceKey) ?: return@waitWhileBusy true
                // Wait until the assistant reply arrives.
                val sessionBusy = descendants(win).none { it.name == "error-handling-chat-status" }
                sessionBusy || seenSystemPrompts.size < 3
            }

            // Wait for EDT notification and transcript update.
            val deadline = System.currentTimeMillis() + 5_000
            var replyFound = false
            while (System.currentTimeMillis() < deadline && !replyFound) {
                ApplicationManager.getApplication().invokeAndWait {
                    PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
                    val win = page.chatWindow(occurrenceKey)
                    val texts =
                        win
                            ?.let(::descendants)
                            ?.filterIsInstance<javax.swing.JEditorPane>()
                            ?.map { it.text }
                            .orEmpty()
                    replyFound = texts.any { it.contains("Helper.kt") && it.contains("IOException") }
                }
                if (!replyFound) Thread.sleep(25)
            }
            assertTrue("Expected assistant reply referencing Helper.kt and IOException", replyFound)
            assertTrue(seenSystemPrompts.first().contains("src/demo/Main.kt"))
            assertTrue(seenSystemPrompts.first().contains("try {"))
        } finally {
            ApplicationManager.getApplication().invokeAndWait { Disposer.dispose(page) }
        }
    }

    fun `test exportButton lifecycle and exportMenu copies filtered and rank-filtered locations`() {
        val alphaSource =
            """
            package demo
            fun alpha(x: String?) {
                try {
                    step()
                } catch (e: Exception) {
                    throw RuntimeException(e)
                }
                requireNotNull(x)
            }
            """.trimIndent() + "\n"
        val betaSource =
            """
            package demo
            fun beta() {
                throw IllegalStateException("bad")
            }
            """.trimIndent() + "\n"
        val files =
            listOf(
                codeFile("src/demo/Alpha.kt", alphaSource),
                codeFile("src/demo/Beta.kt", betaSource),
            )
        val report = runBlockingWithTimeout { ErrorHandlingAnalyzer(project).analyze(files) }
        assertEquals(4, report.totalRanges)

        val page =
            ErrorHandlingPage(
                project = project,
                onClose = {},
                onOpenInEditor = { _, _ -> },
                decisions = {
                    { request: DecisionRequest ->
                        val answers =
                            request.questions.entries.associate { (id, q) ->
                                val construct =
                                    q.instructions.asJsonObject
                                        .getAsJsonObject("site")["construct"]
                                        .asString
                                val prob = if (construct.startsWith(ErrorHandlingKind.TRY_CATCH.label)) 0.90 else 0.40
                                id to DecisionAnswer.Noul(prob)
                            }
                        DecisionResponse("test", answers, DecisionUsage(1, 1))
                    }
                },
            )
        try {
            ApplicationManager.getApplication().invokeAndWait {
                assertFalse(page.exportButton.isEnabled)

                page.show(ErrorHandlingCard(files, ErrorHandlingResult.Loading, isDiff = false, revision = 1))
                assertFalse(page.exportButton.isEnabled)

                page.show(ErrorHandlingCard(files, ErrorHandlingResult.Failed("boom"), isDiff = false, revision = 2))
                assertFalse(page.exportButton.isEnabled)

                page.show(
                    ErrorHandlingCard(
                        files,
                        ErrorHandlingResult.Ready(ErrorHandlingReport(emptyList(), 2, 0)),
                        isDiff = false,
                        revision = 3,
                    ),
                )
                assertFalse(page.exportButton.isEnabled)

                page.show(ErrorHandlingCard(files, ErrorHandlingResult.Ready(report), isDiff = false, revision = 4))
                assertTrue(page.exportButton.isEnabled)

                // The Export button carries the number of occurrences it writes, in every tab.
                assertEquals("Export 4", page.exportButton.text)
                page.mainTabs.selectedComponent = page.topicsTab.component
                assertTrue(page.exportButton.isEnabled)
                assertEquals("Export 4", page.exportButton.text)
                page.mainTabs.selectedIndex = 0
                assertTrue(page.exportButton.isEnabled)

                // Filter by kind + ignore pattern and copy Paths & lines, Markdown, and JSON.
                page.setKindSelection(setOf(ErrorHandlingKind.THROW_RAISE))
                page.setIgnorePatterns("*Beta.kt")
                assertEquals(1, page.itemCount())
                assertTrue(page.exportButton.isEnabled)

                fun clickExport(text: String) {
                    val item =
                        page
                            .exportMenu()
                            .components
                            .filterIsInstance<JMenuItem>()
                            .single { it.text == text }
                    item.doClick()
                }

                fun clipboard(): String = CopyPasteManager.getInstance().getContents<String>(DataFlavor.stringFlavor) ?: ""

                clickExport("Copy as Paths & lines")
                assertEquals("src/demo/Alpha.kt:6", clipboard())

                clickExport("Copy as Markdown")
                val md = clipboard()
                assertTrue(md, md.contains("# Construct locations (1 occurrence in 1 file)"))
                assertTrue(md, md.contains("- Kinds: Throw / Raise"))
                assertTrue(md, md.contains("- Ignored: `*Beta.kt`"))
                assertTrue(md, md.contains("`src/demo/Alpha.kt:6`"))

                clickExport("Copy as JSON")
                val json = JsonParser.parseString(clipboard()).asJsonObject
                assertEquals(1, json["totalOccurrences"].asInt)
                assertEquals(1, json["totalFiles"].asInt)
                assertEquals(listOf("THROW_RAISE"), json["filters"].asJsonObject["kinds"].asJsonArray.map { it.asString })
                assertEquals("src/demo/Alpha.kt:6", json["occurrences"].asJsonArray[0].asJsonObject["location"].asString)

                // Reset filters, then rank a question so only TRY_CATCH >= 70% remains.
                page.setKindSelection(ErrorHandlingKind.DEFAULT_SELECTION)
                page.setIgnorePatterns("")
                page.rank("Is this a try/catch?")
            }

            PlatformTestUtil.waitWithEventsDispatching("Rank for export should finish", {
                page.itemCount() == 1 && page.currentItem()?.score != null
            }, 10)

            ApplicationManager.getApplication().invokeAndWait {
                assertTrue(page.exportButton.isEnabled)
                val mdItem =
                    page
                        .exportMenu()
                        .components
                        .filterIsInstance<JMenuItem>()
                        .single { it.text == "Copy as Markdown" }
                mdItem.doClick()
                val md = CopyPasteManager.getInstance().getContents<String>(DataFlavor.stringFlavor) ?: ""
                assertTrue(md, md.contains("- Question: \"Is this a try/catch?\" (threshold ≥ 70%, ranked by score)"))
                assertTrue(md, md.contains("1. `src/demo/Alpha.kt:3-7` (90%) [try / catch]"))

                // Raising threshold above 90% leaves 0 matches and disables export.
                page.thresholdSlider.value = 95
                assertEquals(0, page.itemCount())
                assertFalse(page.exportButton.isEnabled)
            }
        } finally {
            PropertiesComponent.getInstance(project).unsetValue(PreferenceKeys.ERROR_HANDLING_IGNORE_PATTERNS)
            ApplicationManager.getApplication().invokeAndWait { Disposer.dispose(page) }
        }
    }

    fun `test ErrorTopicsTab Export submenu copies only the selected topic sites with topic heading`() {
        val alphaSource =
            """
            package demo
            fun alpha() {
                try {
                    step()
                } catch (e: Exception) {
                    println(e)
                }
            }
            """.trimIndent() + "\n"
        val betaSource =
            """
            package demo
            fun beta(x: String?) {
                requireNotNull(x)
            }
            """.trimIndent() + "\n"
        val files = listOf(codeFile("src/demo/Alpha.kt", alphaSource), codeFile("src/demo/Beta.kt", betaSource))
        val report = runBlockingWithTimeout { ErrorHandlingAnalyzer(project).analyze(files) }
        assertEquals(2, report.totalRanges)

        val page =
            ErrorHandlingPage(
                project = project,
                onClose = {},
                onOpenInEditor = { _, _ -> },
                completion = {
                    { request ->
                        val topic =
                            if (request.messages.any {
                                    it.content.contains(
                                        "Alpha.kt",
                                    )
                                }
                            ) {
                                "Swallowed > I/O"
                            } else {
                                "Guarded > Precondition"
                            }
                        Completion("""{"topic":"$topic","reason":"r"}""")
                    }
                },
            )
        try {
            ApplicationManager.getApplication().invokeAndWait {
                page.show(ErrorHandlingCard(files, ErrorHandlingResult.Ready(report), isDiff = false, revision = 1))
                page.mainTabs.selectedComponent = page.topicsTab.component
                page.topicsTab.classifyOrStop()
            }
            PlatformTestUtil.waitWithEventsDispatching("Topics classification for export should finish", {
                !page.topicsTab.isRunning()
            }, 20)
            ApplicationManager.getApplication().invokeAndWait {
                val tab = page.topicsTab.component
                val topicPanels = descendants(tab).filterIsInstance<JComponent>().filter { it.name?.startsWith("topic:0:") == true }
                assertTrue(topicPanels.isNotEmpty())
                val swallowedPanel = topicPanels.first { it.name == "topic:0:swallowed" }
                val popup = swallowedPanel.componentPopupMenu as? JPopupMenu
                assertNotNull(popup)
                if (popup!!.componentCount == 0) {
                    popup.popupMenuListeners.forEach {
                        it.popupMenuWillBecomeVisible(javax.swing.event.PopupMenuEvent(popup))
                    }
                }
                val exportSubmenu = popup.components.filterIsInstance<JMenu>().single { it.name == "error-topics-export" }
                val copyPaths = exportSubmenu.menuComponents.filterIsInstance<JMenuItem>().single { it.text == "Copy as Paths & lines" }
                copyPaths.doClick()
                assertEquals("src/demo/Alpha.kt:3-7", CopyPasteManager.getInstance().getContents<String>(DataFlavor.stringFlavor))

                val copyMd = exportSubmenu.menuComponents.filterIsInstance<JMenuItem>().single { it.text == "Copy as Markdown" }
                copyMd.doClick()
                val md = CopyPasteManager.getInstance().getContents<String>(DataFlavor.stringFlavor) ?: ""
                assertTrue(md, md.startsWith("# Construct locations — Swallowed (1 occurrence in 1 file)"))
                assertTrue(md, md.contains("src/demo/Alpha.kt:3-7"))
                assertFalse(md, md.contains("Beta.kt"))
            }
        } finally {
            ApplicationManager.getApplication().invokeAndWait { Disposer.dispose(page) }
        }
    }

    fun `test Chats export follows card filters and kind selection preserves answer context`() {
        val path = "src/Mixed.kt"
        val files = listOf(codeFile(path, "fun run(value: String?) {\n    requireNotNull(value)\n    return\n}"))
        val answered = ErrorHandlingRange(2, 2, ErrorHandlingKind.ASSERTION, "assertion", "")
        val failed = ErrorHandlingRange(3, 3, ErrorHandlingKind.RETURN, "return", "")
        val report = ErrorHandlingReport(listOf(FileErrorHandling(path, "/p/$path", listOf(answered, failed))), 1, 0)
        val page =
            ErrorHandlingPage(
                project = null,
                onClose = {},
                onOpenInEditor = { _, _ -> },
                completion = {
                    { request ->
                        val prompt = request.messages.first { it.role == LlmRole.SYSTEM }.content
                        if ("lines: 3-3\n" in prompt) throw IOException("Request failed")
                        Completion("Neighbor count: ${if ("total_occurrences_in_file: 2\n" in prompt) 2 else 1}")
                    }
                },
            )
        try {
            ApplicationManager.getApplication().invokeAndWait {
                page.show(ErrorHandlingCard(files, ErrorHandlingResult.Ready(report), isDiff = false, revision = 1))
                page.setKindSelection(setOf(answered.kind, failed.kind))
                page.mainTabs.selectedComponent = page.chatsTab.component
                assertFalse(page.exportButton.isEnabled)
                page.chatsTab.stateFilterCombo.selectedItem = ErrorChatsTab.StateFilter.FAILED
                page.chatsTab.ask("What are the neighboring constructs?")
                assertFalse(page.exportButton.isEnabled)
            }
            PlatformTestUtil.waitWithEventsDispatching("Batch chat requests should finish", {
                !page.chatsTab.isRunning()
            }, 20)

            ApplicationManager.getApplication().invokeAndWait {
                assertTrue(page.exportButton.isEnabled)
                assertEquals(listOf(failed), page.currentExport().first.map { it.range })

                page.chatsTab.filterField.text = "Neighbor count: 2"
                assertFalse(page.exportButton.isEnabled)
                assertTrue(page.currentExport().first.isEmpty())
                page.chatsTab.stateFilterCombo.selectedItem = ErrorChatsTab.StateFilter.ALL
                assertTrue(page.exportButton.isEnabled)
                assertEquals(listOf(answered), page.currentExport().first.map { it.range })

                page.setKindSelection(setOf(answered.kind))
                page.chatsTab.ask("What are the neighboring constructs?")
                assertFalse(page.chatsTab.isRunning())
                assertEquals(listOf(answered), page.currentExport().first.map { it.range })
            }
        } finally {
            ApplicationManager.getApplication().invokeAndWait { Disposer.dispose(page) }
        }
    }

    fun `test construct chooser defaults to error handling and filters by categories and kinds`() {
        val path = "src/Mixed.kt"
        val text = (1..40).joinToString("\n") { "// line $it" }
        val ranges =
            listOf(
                ErrorHandlingRange(2, 4, ErrorHandlingKind.TRY_CATCH, "try", ""),
                ErrorHandlingRange(6, 9, ErrorHandlingKind.LOOP, "for", ""),
                ErrorHandlingRange(11, 11, ErrorHandlingKind.RETURN, "return", ""),
                ErrorHandlingRange(13, 15, ErrorHandlingKind.CONDITION, "if", ""),
                ErrorHandlingRange(17, 17, ErrorHandlingKind.ASYNC_AWAIT, "await", ""),
            )
        val report = ErrorHandlingReport(listOf(FileErrorHandling(path, "/p/$path", ranges)), 1, 0)
        val page = ErrorHandlingPage(project = null, onClose = {}, onOpenInEditor = { _, _ -> })
        try {
            ApplicationManager.getApplication().invokeAndWait {
                page.show(ErrorHandlingCard(listOf(codeFile(path, text)), ErrorHandlingResult.Ready(report), isDiff = false, revision = 1))
                assertEquals(ErrorHandlingKind.DEFAULT_SELECTION, page.kindChooser.selection)
                assertEquals("Kinds: Error handling", page.kindFilterButton.text)
                assertEquals(1, page.itemCount())

                // Checking the Control flow category selects all its kinds, including ones with no occurrences.
                val tree = page.kindChooser.createTree()
                val root = tree.model.root as CheckedTreeNode
                val categoryNodes = (0 until root.childCount).map { root.getChildAt(it) as CheckedTreeNode }
                val controlFlow = categoryNodes.single { it.userObject == ConstructCategory.CONTROL_FLOW }
                assertTrue(categoryNodes.single { it.userObject == ConstructCategory.ERROR_HANDLING }.isChecked)
                assertFalse(controlFlow.isChecked)
                tree.setNodeState(controlFlow, true)
                assertTrue(page.kindChooser.selection.containsAll(ConstructCategory.CONTROL_FLOW.kinds))
                assertEquals("Kinds: Error handling, Control flow", page.kindFilterButton.text)
                assertEquals(4, page.itemCount())
                val loopNode =
                    (0 until controlFlow.childCount)
                        .map { controlFlow.getChildAt(it) as CheckedTreeNode }
                        .single { it.userObject == ErrorHandlingKind.LOOP }
                assertTrue(loopNode.isChecked)

                // Unchecking one kind leaves the category partial; unchecking the category clears its kinds.
                tree.setNodeState(loopNode, false)
                assertEquals(3, page.itemCount())
                assertEquals(CategoryCheckState.PARTIAL, categoryCheckState(ConstructCategory.CONTROL_FLOW, page.kindChooser.selection))
                assertFalse(controlFlow.isChecked)
                tree.setNodeState(controlFlow, true)
                tree.setNodeState(controlFlow, false)
                assertEquals(ErrorHandlingKind.DEFAULT_SELECTION, page.kindChooser.selection)
                assertEquals(1, page.itemCount())

                // Mixed kinds across categories, and the selection survives a rescan.
                page.setKindSelection(setOf(ErrorHandlingKind.LOOP, ErrorHandlingKind.RETURN, ErrorHandlingKind.ASYNC_AWAIT))
                assertEquals("Kinds: 3 kinds", page.kindFilterButton.text)
                assertEquals(
                    listOf(ErrorHandlingKind.LOOP, ErrorHandlingKind.RETURN, ErrorHandlingKind.ASYNC_AWAIT),
                    (0 until page.itemCount())
                        .map {
                            page.step(1)
                            page.currentItem()!!.range.kind
                        }.sortedBy { it.ordinal },
                )
                assertEquals(1, page.kindChooser.counts?.get(ErrorHandlingKind.LOOP))
                assertEquals(0, page.kindChooser.counts?.get(ErrorHandlingKind.SWITCH) ?: 0)
                page.show(ErrorHandlingCard(listOf(codeFile(path, text)), ErrorHandlingResult.Loading, isDiff = false, revision = 2))
                page.show(ErrorHandlingCard(listOf(codeFile(path, text)), ErrorHandlingResult.Ready(report), isDiff = false, revision = 3))
                assertEquals(3, page.itemCount())

                val (entries, context) = page.currentExport()
                assertEquals(3, entries.size)
                assertEquals(setOf(ErrorHandlingKind.LOOP, ErrorHandlingKind.RETURN, ErrorHandlingKind.ASYNC_AWAIT), context.kinds)

                page.setKindSelection(emptySet())
                assertEquals("Kinds: No constructs", page.kindFilterButton.text)
                assertEquals(0, page.itemCount())
                page.setKindSelection(ErrorHandlingKind.entries.toSet())
                assertEquals("Kinds: All constructs", page.kindFilterButton.text)
                assertEquals(5, page.itemCount())
            }
        } finally {
            ApplicationManager.getApplication().invokeAndWait { Disposer.dispose(page) }
        }
    }

    fun `test a pending single score does not outlive its question`() {
        val path = "src/Mixed.kt"
        val files = listOf(codeFile(path, "fun run(value: String?) {\n    requireNotNull(value)\n    return\n}"))
        val first = ErrorHandlingRange(2, 2, ErrorHandlingKind.ASSERTION, "assertion", "")
        val second = ErrorHandlingRange(3, 3, ErrorHandlingKind.RETURN, "return", "")
        val report = ErrorHandlingReport(listOf(FileErrorHandling(path, "/p/$path", listOf(first, second))), 1, 0)
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val calls =
            java.util.concurrent.atomic
                .AtomicInteger()
        val page =
            ErrorHandlingPage(
                project = null,
                onClose = {},
                onOpenInEditor = { _, _ -> },
                decisions = {
                    { request: DecisionRequest ->
                        // The first request, a single score for the old question, waits; the others answer no at once.
                        if (calls.getAndIncrement() == 0) gate.await()
                        val score = if (gate.isCompleted) 0.9 else 0.0
                        DecisionResponse("test", request.questions.keys.associateWith { DecisionAnswer.Noul(score) }, DecisionUsage(1, 1))
                    }
                },
            )
        try {
            ApplicationManager.getApplication().invokeAndWait {
                page.show(ErrorHandlingCard(files, ErrorHandlingResult.Ready(report), isDiff = false, revision = 1))
                page.setKindSelection(setOf(first.kind, second.kind))
                page.step(1)
                page.rankOccurrence("Is it ignored?", page.currentItem()!!.file, second)
                // The occurrence being scored stays listed while its request is in flight.
                assertEquals(1, page.itemCount())
            }
            PlatformTestUtil.waitWithEventsDispatching("Single score should start", { calls.get() == 1 }, 10)
            ApplicationManager.getApplication().invokeAndWait {
                page.clearRank()
                page.rank("Is it logged?")
            }
            PlatformTestUtil.waitWithEventsDispatching("Batch rank should finish", {
                calls.get() >= 2 && page.rankButton.text == "Rank"
            }, 10)
            ApplicationManager.getApplication().invokeAndWait {
                // Both occurrences scored no for the new question; the old pending score does not keep one listed.
                assertEquals(0, page.itemCount())
                gate.complete(Unit)
            }
            ApplicationManager.getApplication().invokeAndWait { assertEquals(0, page.itemCount()) }
        } finally {
            ApplicationManager.getApplication().invokeAndWait { Disposer.dispose(page) }
        }
    }

    fun `test single occurrence can be scored or asked in Chats without sending the others`() {
        val path = "src/Mixed.kt"
        val files = listOf(codeFile(path, "fun run(value: String?) {\n    requireNotNull(value)\n    return\n}"))
        val first = ErrorHandlingRange(2, 2, ErrorHandlingKind.ASSERTION, "assertion", "")
        val second = ErrorHandlingRange(3, 3, ErrorHandlingKind.RETURN, "return", "")
        val report = ErrorHandlingReport(listOf(FileErrorHandling(path, "/p/$path", listOf(first, second))), 1, 0)
        val scoredConstructs = mutableListOf<String>()
        val chatPrompts = mutableListOf<String>()
        val page =
            ErrorHandlingPage(
                project = null,
                onClose = {},
                onOpenInEditor = { _, _ -> },
                decisions = {
                    { request: DecisionRequest ->
                        for (question in request.questions.values) {
                            val site = question.instructions.asJsonObject.getAsJsonObject("site")
                            synchronized(scoredConstructs) { scoredConstructs += site["construct"].asString }
                        }
                        DecisionResponse("test", request.questions.keys.associateWith { DecisionAnswer.Noul(0.9) }, DecisionUsage(1, 1))
                    }
                },
                completion = {
                    { request ->
                        val prompt = request.messages.first { it.role == LlmRole.SYSTEM }.content
                        synchronized(chatPrompts) { chatPrompts += prompt }
                        Completion("Answer for ${if ("lines: 2-2\n" in prompt) "assertion" else "return"}")
                    }
                },
            )
        try {
            ApplicationManager.getApplication().invokeAndWait {
                page.show(ErrorHandlingCard(files, ErrorHandlingResult.Ready(report), isDiff = false, revision = 1))
                page.setKindSelection(setOf(first.kind, second.kind))
                assertEquals(2, page.itemCount())
                page.step(1)
                assertEquals(second, page.currentItem()?.range)
                page.rankOccurrence("Is it   ignored?", page.currentItem()!!.file, second)
            }
            PlatformTestUtil.waitWithEventsDispatching("Single score should finish", {
                page.currentItem()?.score != null
            }, 10)

            ApplicationManager.getApplication().invokeAndWait {
                assertEquals(listOf("${second.kind.label}: return"), scoredConstructs)
                // Scoring one occurrence turns the rank filter on: the scored yes stays and the unranked one is dropped.
                assertTrue(page.isRankActive())
                assertEquals(1, page.itemCount())
                assertEquals(second, page.currentItem()?.range)
                assertEquals(0.9, page.currentItem()?.score!!, 1e-9)
                assertEquals("Is it ignored?", page.questionField.text)
                // Browse export carries the score and the question.
                val (entries, context) = page.currentExport()
                assertEquals(listOf(0.9), entries.map { it.score })
                assertEquals("Is it ignored?", context.question)

                // Clearing the rank filter lists both occurrences again, without scores or a question in the export.
                page.clearRank()
                assertFalse(page.isRankActive())
                assertEquals(2, page.itemCount())
                assertTrue(page.currentExport().first.all { it.score == null })
                assertNull(page.currentExport().second.question)
                page.step(-1)
                assertEquals(first, page.currentItem()?.range)

                page.askChatsAboutOccurrence("What does it guard?", page.currentItem()!!)
                assertTrue(page.isChatsActive())
            }
            PlatformTestUtil.waitWithEventsDispatching("Single chat should finish", {
                !page.chatsTab.isRunning() && chatPrompts.isNotEmpty()
            }, 20)

            ApplicationManager.getApplication().invokeAndWait {
                assertEquals(1, chatPrompts.size)
                assertTrue("lines: 2-2\n" in chatPrompts.single())
                assertEquals("What does it guard?", page.chatsTab.questionField.text)
                val cases = page.chatsTab.visibleCases()
                assertEquals(2, cases.size)
                val firstCase = cases.single { it.range == first }
                val secondCase = cases.single { it.range == second }
                assertEquals("Answer for assertion", page.chatsTab.cardAnswerText(firstCase.id))
                assertNull(page.chatsTab.cardAnswerText(secondCase.id))

                // Asking about all then sends only the occurrence that has no answer yet.
                page.chatsTab.ask("What does it guard?")
            }
            PlatformTestUtil.waitWithEventsDispatching("Batch chat should finish", {
                !page.chatsTab.isRunning() && chatPrompts.size >= 2
            }, 20)
            ApplicationManager.getApplication().invokeAndWait {
                assertEquals(2, chatPrompts.size)
                assertTrue("lines: 3-3\n" in chatPrompts.last())
            }
        } finally {
            ApplicationManager.getApplication().invokeAndWait { Disposer.dispose(page) }
        }
    }

    fun `test comments checkbox filters to comments and ranks them against a user query`() {
        val source =
            """
            package demo

            /** Processes incoming requests. */
            fun handle(x: Int) {
                // TODO: remove temporary workaround
                if (x < 0) throw IllegalArgumentException("negative")
                // Standard normalization step
            }
            """.trimIndent() + "\n"
        val files = listOf(codeFile("src/demo/Comments.kt", source))
        val report = runBlockingWithTimeout { ErrorHandlingAnalyzer(project).analyze(files) }
        val rankedConstructs = mutableListOf<String>()

        val page =
            ErrorHandlingPage(
                project = project,
                onClose = {},
                onOpenInEditor = { _, _ -> },
                decisions = {
                    { request: DecisionRequest ->
                        val answers =
                            request.questions.entries.associate { (id, q) ->
                                val site = q.instructions.asJsonObject.getAsJsonObject("site")
                                val construct = site["construct"].asString
                                val code = site["code"].asString
                                synchronized(rankedConstructs) { rankedConstructs += construct }
                                val hasTodo = code.lineSequence().any { it.startsWith(">") && "TODO" in it }
                                val prob = if (hasTodo) 0.92 else 0.15
                                id to DecisionAnswer.Noul(prob)
                            }
                        DecisionResponse("test", answers, DecisionUsage(1, 1))
                    }
                },
            )
        try {
            ApplicationManager.getApplication().invokeAndWait {
                page.show(ErrorHandlingCard(files, ErrorHandlingResult.Ready(report), isDiff = false, revision = 1))
                // Default selection hides comments and shows only error handling (throw).
                assertEquals(1, page.itemCount())
                assertEquals(ErrorHandlingKind.THROW_RAISE, page.currentItem()?.range?.kind)

                // Check the Comments category in the chooser tree (unchecking default Error handling).
                val tree = page.kindChooser.createTree()
                val root = tree.model.root as CheckedTreeNode
                val categoryNodes = (0 until root.childCount).map { root.getChildAt(it) as CheckedTreeNode }
                val errorHandling = categoryNodes.single { it.userObject == ConstructCategory.ERROR_HANDLING }
                val comments = categoryNodes.single { it.userObject == ConstructCategory.COMMENTS }
                tree.setNodeState(errorHandling, false)
                tree.setNodeState(comments, true)

                assertEquals(ConstructCategory.COMMENTS.kinds.toSet(), page.kindChooser.selection)
                assertEquals("Kinds: Comments", page.kindFilterButton.text)
                assertEquals(3, page.itemCount())

                // Iterate all 3 comment occurrences and verify kinds.
                val kinds = mutableListOf<ErrorHandlingKind>()
                repeat(page.itemCount()) { idx ->
                    if (idx > 0) page.step(1)
                    kinds += page.currentItem()!!.range.kind
                }
                assertEquals(
                    listOf(ErrorHandlingKind.DOC_COMMENT, ErrorHandlingKind.COMMENT, ErrorHandlingKind.COMMENT),
                    kinds,
                )

                // Rank comments against a user query.
                page.rank("Is this a TODO or temporary workaround?")
            }

            PlatformTestUtil.waitWithEventsDispatching("Comment rank should finish", {
                rankedConstructs.size == 3 && page.itemCount() > 0 && page.currentItem()?.score != null
            }, 10)

            ApplicationManager.getApplication().invokeAndWait {
                assertTrue(rankedConstructs.all { it.startsWith("Comment:") || it.startsWith("Doc comment:") })
                val top = page.currentItem()!!
                assertEquals(ErrorHandlingKind.COMMENT, top.range.kind)
                assertTrue(top.range.summary.contains("TODO"))
                assertEquals(0.92, top.score!!, 1e-9)
            }
        } finally {
            ApplicationManager.getApplication().invokeAndWait { Disposer.dispose(page) }
        }
    }

    fun `test rank filter narrows Answers Topics and Export and clearRank restores everything`() {
        val path = "src/Mixed.kt"
        val files = listOf(codeFile(path, "fun run(value: String?) {\n    requireNotNull(value)\n    return\n}"))
        val first = ErrorHandlingRange(2, 2, ErrorHandlingKind.ASSERTION, "assertion", "")
        val second = ErrorHandlingRange(3, 3, ErrorHandlingKind.RETURN, "return", "")
        val report = ErrorHandlingReport(listOf(FileErrorHandling(path, "/p/$path", listOf(first, second))), 1, 0)
        val chatPrompts = mutableListOf<String>()
        val page =
            ErrorHandlingPage(
                project = null,
                onClose = {},
                onOpenInEditor = { _, _ -> },
                decisions = {
                    { request: DecisionRequest ->
                        val answers =
                            request.questions.mapValues { (_, q) ->
                                val construct =
                                    q.instructions.asJsonObject
                                        .getAsJsonObject("site")["construct"]
                                        .asString
                                DecisionAnswer.Noul(if (construct.endsWith(": return")) 0.9 else 0.1)
                            }
                        DecisionResponse("test", answers, DecisionUsage(1, 1))
                    }
                },
                completion = {
                    { request ->
                        synchronized(chatPrompts) { chatPrompts += request.messages.first { it.role == LlmRole.SYSTEM }.content }
                        Completion("An answer")
                    }
                },
            )
        try {
            ApplicationManager.getApplication().invokeAndWait {
                page.show(ErrorHandlingCard(files, ErrorHandlingResult.Ready(report), isDiff = false, revision = 1))
                page.setKindSelection(setOf(first.kind, second.kind))
                // Before any question is ranked, everything is listed and the rank filter is off.
                assertFalse(page.isRankActive())
                assertEquals(2, page.itemCount())
                assertFalse(page.listOrderCombo.isVisible)
                assertEquals("Rank…", page.rankToggleButton.text)
                assertEquals("Export 2", page.exportButton.text)
                assertEquals(ErrorHandlingPage.ListOrder.SCORE, page.listOrderCombo.selectedItem)
                page.rank("Is it a return?")
            }
            PlatformTestUtil.waitWithEventsDispatching("Rank should finish", {
                page.isRankActive() && page.itemCount() == 1 && page.currentItem()?.score != null
            }, 10)

            ApplicationManager.getApplication().invokeAndWait {
                assertEquals(second, page.currentItem()?.range)
                assertTrue(page.listOrderCombo.isVisible)
                assertEquals("Rank: ≥ 70%", page.rankToggleButton.text)
                assertEquals("Export 1", page.exportButton.text)
                val (browse, browseContext) = page.currentExport()
                assertEquals(listOf(second), browse.map { it.range })
                assertEquals("Is it a return?", browseContext.question)
                assertEquals(70, browseContext.thresholdPercent)
                assertTrue(browseContext.rankedByScore)

                // The folders order keeps the filter but no longer ranks the export by score.
                page.listOrderCombo.selectedItem = ErrorHandlingPage.ListOrder.FOLDERS
                assertEquals(1, page.itemCount())
                assertFalse(page.currentExport().second.rankedByScore)
                page.listOrderCombo.selectedItem = ErrorHandlingPage.ListOrder.SCORE

                // The Answers tab asks only about the occurrences the rank question kept.
                page.mainTabs.selectedComponent = page.chatsTab.component
                page.chatsTab.ask("What does it do?")
            }
            PlatformTestUtil.waitWithEventsDispatching("Answers should finish", {
                !page.chatsTab.isRunning() && chatPrompts.isNotEmpty()
            }, 20)

            ApplicationManager.getApplication().invokeAndWait {
                assertEquals(1, chatPrompts.size)
                assertTrue("lines: 3-3\n" in chatPrompts.single())
                assertEquals(listOf(second), page.chatsTab.visibleCases().map { it.range })
                val (answers, answersContext) = page.currentExport()
                assertEquals(listOf(second), answers.map { it.range })
                assertEquals(listOf(0.9), answers.map { it.score })
                assertEquals("Is it a return?", answersContext.question)
                assertFalse(answersContext.rankedByScore)

                // Topics and its export use the rank-filtered set as well.
                page.mainTabs.selectedComponent = page.topicsTab.component
                val (topics, topicsContext) = page.currentExport()
                assertEquals(listOf(second), topics.map { it.range })
                assertEquals(listOf(0.9), topics.map { it.score })
                assertEquals("Is it a return?", topicsContext.question)
                assertFalse(topicsContext.rankedByScore)

                // Clearing the rank restores the full list, the export, and drops the question everywhere.
                page.clearRank()
                assertFalse(page.isRankActive())
                assertEquals("Rank…", page.rankToggleButton.text)
                assertFalse(page.listOrderCombo.isVisible)
                assertEquals(listOf(first, second), page.currentExport().first.map { it.range })
                assertTrue(page.currentExport().first.all { it.score == null })
                assertNull(page.currentExport().second.question)
                assertNull(page.currentExport().second.thresholdPercent)
                assertEquals("Export 2", page.exportButton.text)
                page.mainTabs.selectedIndex = 0
                assertEquals(2, page.itemCount())
                assertTrue(page.currentItem()?.score == null)
            }
        } finally {
            ApplicationManager.getApplication().invokeAndWait { Disposer.dispose(page) }
        }
    }

    fun `test Paths and Export buttons follow the ignore filter`() {
        val files =
            listOf(
                codeFile("src/demo/Alpha.kt", "fun a() {\n    throw IllegalStateException()\n}\n"),
                codeFile("src/demo/Beta.kt", "fun b() {\n    throw IllegalStateException()\n}\n"),
            )
        val report = runBlockingWithTimeout { ErrorHandlingAnalyzer(project).analyze(files) }
        val page = ErrorHandlingPage(project = project, onClose = {}, onOpenInEditor = { _, _ -> })
        try {
            ApplicationManager.getApplication().invokeAndWait {
                page.show(ErrorHandlingCard(files, ErrorHandlingResult.Ready(report), isDiff = false, revision = 1))
                assertEquals("Paths: all", page.ignoreToggleButton.text)
                assertEquals("Export 2", page.exportButton.text)

                page.setIgnorePatterns("*Beta.kt")
                assertEquals("Paths: 1 ignored", page.ignoreToggleButton.text)
                assertEquals("Export 1", page.exportButton.text)
            }
        } finally {
            PropertiesComponent.getInstance(project).unsetValue(PreferenceKeys.ERROR_HANDLING_IGNORE_PATTERNS)
            ApplicationManager.getApplication().invokeAndWait { Disposer.dispose(page) }
        }
    }

    private companion object {
        val TOPICS_SOURCE =
            """
            package demo
            fun alpha() {
                try {
                    step()
                } catch (e: Exception) {
                    println(e)
                }
                requireNotNull(null as String?)
            }
            """.trimIndent() + "\n"
    }
}
