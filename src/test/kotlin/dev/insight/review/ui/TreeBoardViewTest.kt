package dev.insight.review.ui

import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.project.DumbService
import com.intellij.openapi.roots.ProjectFileIndex
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.ui.components.JBTabbedPane
import com.intellij.util.ui.JBUI
import dev.insight.linkedtext.ReportTargetKind
import dev.insight.links.ProjectSymbols
import dev.insight.model.CodeFile
import dev.insight.model.ReviewFile
import dev.insight.model.SummaryKind
import dev.insight.review.ReviewLineChart
import dev.insight.review.ReviewSummaries
import dev.insight.review.ReviewVocabulary
import dev.insight.review.ReviewedFiles
import dev.insight.review.Summary
import dev.insight.review.TreeFocusLinks
import dev.insight.review.buildSummaryTree
import dev.insight.testing.selfAndDescendants
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import java.awt.Cursor
import java.awt.event.KeyEvent
import java.awt.event.MouseEvent
import javax.swing.JButton
import javax.swing.JCheckBox
import javax.swing.JLabel
import javax.swing.JScrollPane
import javax.swing.JToggleButton
import javax.swing.SwingUtilities

class TreeBoardViewTest : BasePlatformTestCase() {
    fun testSummaryReviewControlRefreshesFilteredChartsTree() {
        val files = listOf(CodeFile("src/a.kt", "/repo/src/a.kt", "a\n"), CodeFile("src/b.kt", "/repo/src/b.kt", "b\n"))
        val tree = buildSummaryTree(files)
        val summaries = ReviewSummaries(tree, tree.nodes.associate { it.id to "Summary for ${it.path}" })
        val marks = ReviewedFiles().apply { restore(files) }
        val canvas = NoteCanvas({}, {}, reviewed = marks).apply { setSize(1200, 800) }
        try {
            canvas.showNotes(CanvasState(summaries = SummariesCard(summaries, false, true), charts = treeChartsCard(summaries)))

            fun components() = selfAndDescendants(canvas)
            val board = components().filterIsInstance<TreeBoardPanel>().single()
            val toggle = components().filterIsInstance<PillToggleButton>().single { it.name == "charts-tree-show-only-unviewed" }
            toggle.doClick()
            val check = components().filterIsInstance<JCheckBox>().single { it.name == "reviewed:file:src/a.kt" }
            check.doClick()
            assertEquals(listOf("src", "src/b.kt"), board.board.nodes.map { it.entry.path })
            check.doClick()
            assertEquals(listOf("src", "src/a.kt", "src/b.kt"), board.board.nodes.map { it.entry.path })
        } finally {
            canvas.dispose()
        }
    }

    fun testViewedActionsAndUnviewedFilterTrackLiveMarks() {
        val files =
            listOf(
                CodeFile("src/a.kt", "/repo/src/a.kt", "a\n"),
                CodeFile("src/b.kt", "/repo/src/b.kt", "b\n"),
                CodeFile("docs/c.kt", "/repo/docs/c.kt", "c\n"),
            )
        val reviewed = ReviewedFiles().apply { restore(files) }
        val changes = mutableListOf<Pair<List<String>, Boolean>>()
        lateinit var panel: TreeBoardPanel
        panel =
            TreeBoardPanel(
                TreeBoardContent(ReviewLineChart(buildSummaryTree(files)), "Project", reviewed = reviewed),
                actions =
                    TreeBoardActions(markViewed = { paths, value ->
                        changes += paths to value
                        reviewed.set(paths, value)
                        panel.refreshViewed()
                    }),
            )
        panel.setSize(900, 600)
        panel.layoutAll()

        fun paths() = panel.board.nodes.map { it.entry.path }

        fun clickViewed(path: String) {
            val row = checkNotNull(panel.rowScreenBounds(path))
            panel.moveOnBoard(row)
            val button = checkNotNull(panel.viewedButtonScreenBounds(path))
            panel.clickOnBoard(button)
        }

        panel.foldAll()
        clickViewed("src")
        assertEquals(setOf("src/a.kt", "src/b.kt"), changes.last().first.toSet())
        assertTrue(changes.last().second)
        assertTrue(reviewed.isReviewed("src/a.kt"))
        assertTrue(reviewed.isReviewed("src/b.kt"))
        clickViewed("src")
        assertFalse(changes.last().second)
        assertFalse(reviewed.isReviewed("src/a.kt"))
        panel.unfoldAll()
        clickViewed("src/a.kt")
        assertEquals(listOf("src/a.kt") to true, changes.last())
        assertTrue(reviewed.isReviewed("src/a.kt"))
        val toggle =
            selfAndDescendants(panel.controls)
                .filterIsInstance<PillToggleButton>()
                .single { it.name == "charts-tree-show-only-unviewed" }
        toggle.doClick()
        assertEquals(listOf("", "src", "src/b.kt", "docs", "docs/c.kt"), paths())
        reviewed.set(listOf("src/b.kt"), true)
        panel.refreshViewed()
        assertEquals(listOf("", "docs", "docs/c.kt"), paths())
        reviewed.set(listOf("src/a.kt"), false)
        panel.refreshViewed()
        assertEquals(listOf("", "src", "src/a.kt", "docs", "docs/c.kt"), paths())
        toggle.doClick()
        assertEquals(listOf("", "src", "src/a.kt", "src/b.kt", "docs", "docs/c.kt"), paths())
    }

    fun testTreeToolbarKeepsSearchAndBoardControlsOnOneRow() {
        val file = CodeFile("a.kt", "/repo/a.kt", "one\n")
        val scope = CoroutineScope(SupervisorJob())
        val builder =
            ChartsCanvasCard(
                ReviewVocabulary.CODE,
                {},
                {},
                search = ChartSearchActions(scope) { error("Unused") },
                reviewed = ReviewedFiles().apply { restore(listOf(file)) },
            )
        try {
            builder.view.searchStatus = "The search failed. ${"Long message. ".repeat(20)}"
            val card = builder.card(treeChartsCard(ReviewSummaries(buildSummaryTree(listOf(file)))), ChartType.TREE)
            card.setSize(JBUI.scale(900), JBUI.scale(740))
            card.layoutAll()
            val components = selfAndDescendants(card)

            fun component(name: String) = components.single { it.name == name }
            val tabs = component("charts-lines-metric-tabs").let { SwingUtilities.convertRectangle(it.parent, it.bounds, card) }
            val toolbar = component("charts-controls")
            val controls =
                listOf(
                    "charts-tree-source-preview-toggle",
                    "charts-tree-unfold-all",
                    "charts-tree-fold-all",
                    "charts-tree-show-only-unviewed",
                    "charts-search-field",
                    "charts-search-send",
                ).map(::component)
            val bounds = controls.map { SwingUtilities.convertRectangle(it.parent, it.bounds, card) }

            assertTrue(bounds.all { it.width > 0 && it.x >= 0 && it.maxX <= card.width && it.maxY <= tabs.y })
            assertTrue(bounds.maxOf { it.y } < bounds.minOf { it.maxY })
            assertEquals(toolbar.y + toolbar.height, tabs.y)
            val board = components.filterIsInstance<TreeBoardPanel>().single()
            val hudControls = listOf("charts-tree-fit", "charts-tree-zoom-in", "charts-tree-total").map(::component)
            val hudBounds = hudControls.map { SwingUtilities.convertRectangle(it.parent, it.bounds, board.canvas) }
            assertTrue(hudBounds.all { it.width > 0 && it.height > 0 && board.canvas.bounds.contains(it) })
            assertEquals(0, board.canvas.x)
            assertEquals(0, board.canvas.y)
            assertEquals(board.size, board.canvas.size)
            val canvasBounds = SwingUtilities.convertRectangle(board, board.canvas.bounds, card)
            assertEquals(0, canvasBounds.x)
            assertEquals(card.width, canvasBounds.width)
            assertEquals(card.height, canvasBounds.y + canvasBounds.height)
            assertEquals(0, checkNotNull(board.rowScreenBounds("")).y)

            val boardBounds = board.canvas.bounds
            board.connectionSelection = TreeConnectionSelection("${"nested/".repeat(30)}a.kt", message = "Resolving code connections…")
            card.layoutAll()
            val status = component("charts-tree-connections") as JLabel
            assertTrue(status.isVisible)
            assertEquals(status.text, status.toolTipText)
            assertEquals(boardBounds, board.canvas.bounds)
        } finally {
            builder.dispose()
            scope.cancel()
        }
    }

    /** A Code Review tree chart in a small canvas page, its board sized 900 by 600; the list collects opened paths. */
    private fun withTreeBoard(test: (NoteCanvas, TreeBoardPanel, List<String>) -> Unit) {
        val files =
            listOf(
                CodeFile("src/a.kt", "/repo/src/a.kt", "one\ntwo\n"),
                CodeFile("src/nested/b.kt", "/repo/src/nested/b.kt", "three\nfour\nfive\n"),
                CodeFile("readme.md", "/repo/readme.md", "six\n"),
            )
        val opened = mutableListOf<String>()
        val canvas =
            NoteCanvas(
                { opened += it },
                {},
                vocabulary = ReviewVocabulary.CODE,
                reviewed = ReviewedFiles().apply { restore(files) },
            ).apply { setSize(1600, 900) }

        try {
            canvas.showNotes(CanvasState(emptyList(), charts = treeChartsCard(ReviewSummaries(buildSummaryTree(files)))))
            canvas.setSize(JBUI.scale(640), JBUI.scale(480))
            canvas.layoutAll()
            val board =
                selfAndDescendants(canvas).filterIsInstance<TreeBoardPanel>().single().apply {
                    setSize(900, 600)
                    doLayout()
                }
            test(canvas, board, opened)
        } finally {
            canvas.dispose()
        }
    }

    fun testTreeBoardFillsItsPageAndHoverAndDoubleClickTargetTheRow() {
        withTreeBoard { canvas, board, opened ->
            fun components() = selfAndDescendants(canvas)

            val page = canvas.tabs.selectedComponent as JScrollPane
            assertEquals(page.viewport.extentSize, page.viewport.view.size)
            assertFalse(page.horizontalScrollBar.isVisible)
            assertFalse(page.verticalScrollBar.isVisible)
            assertEquals("6 lines · 3 files", components().filterIsInstance<JLabel>().single { it.name == "charts-tree-total" }.text)
            assertEquals("", board.cursorPath)

            // Hover updates hoveredPath and status label.
            val bBounds = checkNotNull(board.rowScreenBounds("src/nested/b.kt"))
            board.moveOnBoard(bBounds)
            assertEquals("src/nested/b.kt", board.hoveredPath)
            assertTrue(
                components()
                    .filterIsInstance<JLabel>()
                    .single { it.name == "charts-tree-status" }
                    .text
                    .contains("src/nested/b.kt"),
            )

            // Double-click opens a file.
            board.clickOnBoard(bBounds.x + JBUI.scale(3), bBounds.centerY.toInt(), clickCount = 2)
            assertEquals(listOf("src/nested/b.kt"), opened)
        }
    }

    fun testFoldedDirectoriesSurviveAMetricSwitchAndFoldAllUnfoldAllApply() {
        withTreeBoard { canvas, board, _ ->
            fun components() = selfAndDescendants(canvas)

            fun button(name: String) = components().filterIsInstance<JButton>().single { it.name == name }

            // Clicking the chevron folds the directory.
            val srcToggle = checkNotNull(board.toggleScreenBounds("src"))
            board.clickOnBoard(srcToggle)
            assertEquals(-1, board.board.indexOf("src/nested/b.kt"))
            assertEquals(setOf("src"), canvas.chartsView.tree.collapsed)

            // Switching metric tabs keeps collapsed directories and cursor.
            components().filterIsInstance<JBTabbedPane>().single { it.name == "charts-lines-metric-tabs" }.selectedIndex = 1
            val afterMetricSwitch =
                components().filterIsInstance<TreeBoardPanel>().single().apply {
                    setSize(900, 600)
                    doLayout()
                }
            assertEquals(setOf("src"), canvas.chartsView.tree.collapsed)
            assertEquals(-1, afterMetricSwitch.board.indexOf("src/nested/b.kt"))
            assertEquals("src", afterMetricSwitch.cursorPath)

            // Unfold all restores full tree; Fold all collapses directories.
            button("charts-tree-unfold-all").doClick()
            assertTrue(afterMetricSwitch.board.indexOf("src/nested/b.kt") >= 0)
            button("charts-tree-fold-all").doClick()
            assertEquals(-1, afterMetricSwitch.board.indexOf("src/nested/b.kt"))
            button("charts-tree-unfold-all").doClick()
            assertTrue(afterMetricSwitch.board.indexOf("src/nested/b.kt") >= 0)
        }
    }

    fun testTreeBoardKeyboardMovesFoldsAndOpens() {
        withTreeBoard { _, board, opened ->
            board.pressBoardKey(KeyEvent.VK_HOME)
            assertEquals("", board.cursorPath)
            board.pressBoardKey(KeyEvent.VK_DOWN)
            assertEquals("src", board.cursorPath)
            board.pressBoardKey(KeyEvent.VK_LEFT)
            assertEquals(-1, board.board.indexOf("src/a.kt"))
            board.pressBoardKey(KeyEvent.VK_RIGHT)
            assertTrue(board.board.indexOf("src/a.kt") >= 0)
            board.pressBoardKey(KeyEvent.VK_END)
            assertEquals("readme.md", board.cursorPath)
            board.pressBoardKey(KeyEvent.VK_ENTER)
            assertEquals(listOf("readme.md"), opened)
        }
    }

    fun testPanKeepsTheSelectionWhileABackgroundClickOrEscapeClearsIt() {
        withTreeBoard { canvas, board, _ ->
            board.moveCursor(board.board.indexOf("readme.md"))

            // A pan gesture keeps the selection, even when the pointer moves less than the pan threshold.
            fun backgroundEvent(
                id: Int,
                x: Int,
                button: Int = MouseEvent.BUTTON1,
            ) {
                board.canvas.dispatchEvent(board.boardEvent(id, x, 500, button, clickCount = 1))
            }
            backgroundEvent(MouseEvent.MOUSE_PRESSED, 800)
            backgroundEvent(MouseEvent.MOUSE_DRAGGED, 801, MouseEvent.NOBUTTON)
            backgroundEvent(MouseEvent.MOUSE_RELEASED, 801)
            backgroundEvent(MouseEvent.MOUSE_CLICKED, 801)
            assertEquals("readme.md", board.cursorPath)

            backgroundEvent(MouseEvent.MOUSE_PRESSED, 800)
            backgroundEvent(MouseEvent.MOUSE_RELEASED, 800)
            backgroundEvent(MouseEvent.MOUSE_CLICKED, 800)
            assertNull(board.cursorPath)
            assertNull(canvas.chartsView.tree.cursor)

            board.pressBoardKey(KeyEvent.VK_DOWN)
            assertEquals("", board.cursorPath)
            val hovered = checkNotNull(board.rowScreenBounds("src/a.kt"))
            board.moveOnBoard(hovered)
            assertEquals("src/a.kt", board.hoveredPath)
            board.pressBoardKey(KeyEvent.VK_ESCAPE)
            assertNull(board.cursorPath)
            assertNull(board.hoveredPath)
            assertNull(board.summaryPanel?.display)
        }
    }

    fun testTreeZoomButtonsStepInAndOutAndFit() {
        withTreeBoard { canvas, board, _ ->
            fun button(name: String) = selfAndDescendants(canvas).filterIsInstance<JButton>().single { it.name == name }

            val baseZoom = board.zoom
            button("charts-tree-zoom-in").doClick()
            assertTrue(board.zoom > baseZoom)
            button("charts-tree-zoom-out").doClick()
            assertEquals(baseZoom, board.zoom, 1e-4)
            button("charts-tree-fit").doClick()
            assertTrue(board.zoom > 0.0)
        }
    }

    fun testTreeBoardDiffSummariesTogglePerFileAndAll() {
        val files =
            listOf(
                ReviewFile("src/a.kt", "/repo/src/a.kt", null, "modified", "@@ -1 +1,2 @@\n-old\n+one\n+two\n", "fp1"),
                ReviewFile("src/nested/b.kt", "/repo/src/nested/b.kt", null, "added", "@@ -0,0 +1 @@\n+three\n", "fp2"),
                ReviewFile("readme.md", "/repo/readme.md", null, "modified", "@@ -1 +1 @@\n-a\n+b\n", "fp3"),
            )
        val tree = buildSummaryTree(files)
        val emptySummaries = ReviewSummaries(tree)
        val aNode = tree.scopeNode("src/a.kt", SummaryKind.FILE)!!
        val bNode = tree.scopeNode("src/nested/b.kt", SummaryKind.FILE)!!
        val withSummaries =
            emptySummaries.summarize(
                mapOf(
                    aNode.id to Summary.plain("Adds validation for incoming diff payloads and updates the handler."),
                    bNode.id to Summary.plain("Introduces helper utilities for nested diff parsing."),
                ),
            )
        val canvas = NoteCanvas({}, {}, project = project, vocabulary = ReviewVocabulary.DIFF).apply { setSize(1400, 900) }

        fun components() = selfAndDescendants(canvas)

        fun tabs() = components().filterIsInstance<JBTabbedPane>().single { it.name == "charts-lines-metric-tabs" }

        fun boardPanel() = components().filterIsInstance<TreeBoardPanel>().single()

        fun summaryToggle() = components().filterIsInstance<PillToggleButton>().single { it.name == "charts-tree-toggle-summaries" }

        try {
            canvas.showNotes(CanvasState(emptyList(), charts = treeChartsCard(emptySummaries)))
            val emptyBoard =
                boardPanel().apply {
                    setSize(1000, 700)
                    doLayout()
                }
            assertFalse(summaryToggle().isVisible)
            assertNull(emptyBoard.summaryButtonScreenBounds("src/a.kt"))

            canvas.showNotes(CanvasState(emptyList(), charts = treeChartsCard(withSummaries, revision = 1)))
            val board =
                boardPanel().apply {
                    setSize(1000, 700)
                    doLayout()
                }
            val toggleAll = summaryToggle()
            assertTrue(toggleAll.isVisible)
            assertFalse(toggleAll.isSelected)
            assertFalse(toggleAll.partial)
            assertNull(board.summaryButtonScreenBounds("src"))
            assertNull(board.summaryButtonScreenBounds("readme.md"))
            val aSummaryBtn = checkNotNull(board.summaryButtonScreenBounds("src/a.kt"))
            assertNotNull(board.summaryButtonScreenBounds("src/nested/b.kt"))
            assertFalse(aSummaryBtn.intersects(checkNotNull(board.connectionButtonScreenBounds("src/a.kt"))))
            assertFalse(aSummaryBtn.intersects(checkNotNull(board.focusButtonScreenBounds("src/a.kt"))))
            assertFalse(board.tooltipAt(aSummaryBtn).contains("Show diff summary"))
            board.moveOnBoard(aSummaryBtn)
            assertTrue(board.tooltipAt(aSummaryBtn).contains("Show diff summary"))

            val bRowYBefore = checkNotNull(board.rowScreenBounds("src/nested/b.kt")).y
            board.clickOnBoard(aSummaryBtn)
            assertEquals(setOf("src/a.kt"), board.shownSummaryPaths)
            assertNotNull(board.summaryBlockScreenBounds("src/a.kt"))
            assertTrue(checkNotNull(board.rowScreenBounds("src/nested/b.kt")).y > bRowYBefore)
            assertFalse(toggleAll.isSelected)
            assertTrue(toggleAll.partial)
            assertTrue(board.tooltipAt(aSummaryBtn).contains("Hide diff summary"))

            // Click again collapses the file summary and restores row positions.
            board.clickOnBoard(aSummaryBtn)
            assertTrue(board.shownSummaryPaths.isEmpty())
            assertFalse(toggleAll.partial)
            assertNull(board.summaryBlockScreenBounds("src/a.kt"))
            assertEquals(bRowYBefore, checkNotNull(board.rowScreenBounds("src/nested/b.kt")).y)

            // Pressing D toggles the summary for the cursor file.
            board.moveCursor(board.board.indexOf("src/a.kt"))
            board.pressBoardKey(KeyEvent.VK_D)
            assertEquals(setOf("src/a.kt"), board.shownSummaryPaths)

            // Control panel toggle shows all available summaries and selects the pill.
            toggleAll.doClick()
            assertEquals(setOf("src/a.kt", "src/nested/b.kt"), board.shownSummaryPaths)
            assertTrue(summaryToggle().isSelected)
            assertFalse(summaryToggle().partial)
            assertNotNull(board.summaryBlockScreenBounds("src/a.kt"))
            assertNotNull(board.summaryBlockScreenBounds("src/nested/b.kt"))

            // Survives metric tab switch (Added lines -> Removed lines) and paints cleanly at normal & zoomed scales.
            tabs().selectedIndex = 1
            val afterTab =
                boardPanel().apply {
                    setSize(1000, 700)
                    doLayout()
                }
            assertEquals(setOf("src/a.kt", "src/nested/b.kt"), afterTab.shownSummaryPaths)
            assertTrue(summaryToggle().isSelected)
            afterTab.paintToImage(1000, 700)
            afterTab.zoomTo(1.5)
            afterTab.paintToImage(1000, 700)

            // Control panel toggle hides all summaries again.
            summaryToggle().doClick()
            assertTrue(afterTab.shownSummaryPaths.isEmpty())
            assertFalse(summaryToggle().isSelected)
            assertFalse(summaryToggle().partial)
            assertNull(afterTab.summaryBlockScreenBounds("src/a.kt"))
        } finally {
            canvas.dispose()
        }
    }

    fun testTreeBoardSummaryLinksResolveHoverAndOpenFile() {
        val aPsi = myFixture.addFileToProject("src/A.kt", "fun alpha() = 1\nfun second() = 2\n")
        val bPsi = myFixture.addFileToProject("src/B.kt", "fun computeHelper(x: Int) = x + 1\n")
        val files =
            listOf(
                ReviewFile(
                    "src/A.kt",
                    aPsi.virtualFile.path,
                    null,
                    "modified",
                    "@@ -1 +1,2 @@\n-fun old() = 0\n+fun second() = 2\n",
                    "fp1",
                ),
                ReviewFile("src/B.kt", bPsi.virtualFile.path, null, "modified", "@@ -1 +1 @@\n+fun computeHelper(x: Int) = x + 1\n", "fp2"),
            )
        val tree = buildSummaryTree(files)
        val aNode = tree.scopeNode("src/A.kt", SummaryKind.FILE)!!
        val summaryText = "The guard at L2 returns early, then calls `computeHelper` from src/B.kt."
        val summaries = ReviewSummaries(tree).summarize(mapOf(aNode.id to Summary.plain(summaryText)))
        val canvas = NoteCanvas({}, {}, project = project, vocabulary = ReviewVocabulary.DIFF).apply { setSize(1200, 800) }

        fun components() = selfAndDescendants(canvas)

        fun boardPanel() = components().filterIsInstance<TreeBoardPanel>().single()

        try {
            canvas.showNotes(CanvasState(emptyList(), charts = treeChartsCard(summaries)))
            val board =
                boardPanel().apply {
                    setSize(1000, 700)
                    doLayout()
                }
            addTestPeer(board, testRootDisposable)
            board.toggleSummary("src/A.kt")

            try {
                PlatformTestUtil.waitWithEventsDispatching("Tree summary links should resolve", {
                    val links = board.summaryLinksFor("src/A.kt")
                    links.any { it.link.kind == ReportTargetKind.SYMBOL } &&
                        links.any { it.link.primaryPath == "src/B.kt" && !it.link.contextual } &&
                        links.any { it.link.contextual && it.link.primaryPath == "src/A.kt" && it.link.lines == 2..2 }
                }, 20)
            } catch (failure: AssertionError) {
                val diagnostics =
                    ReadAction.compute<String, RuntimeException> {
                        val dumb = DumbService.isDumb(project)
                        val symbol =
                            if (dumb) {
                                "unavailable during indexing"
                            } else {
                                runCatching { ProjectSymbols.namesNow(project).contains("computeHelper").toString() }
                                    .getOrElse { it.toString() }
                            }
                        val index = ProjectFileIndex.getInstance(project)
                        val sources =
                            listOf(aPsi.virtualFile, bPsi.virtualFile).joinToString { file ->
                                "${file.url} (valid=${file.isValid}, inContent=${index.isInContent(file)})"
                            }
                        "dumb=$dumb, computeHelper indexed=$symbol, files=$sources"
                    }
                throw AssertionError("Tree summary links should resolve. Links=${board.summaryLinksFor("src/A.kt")}; $diagnostics", failure)
            }

            val fileLink = board.summaryLinksFor("src/A.kt").first { it.link.primaryPath == "src/B.kt" && !it.link.contextual }
            val linkBounds = checkNotNull(board.summaryLinkScreenBounds("src/A.kt", fileLink))
            board.moveOnBoard(linkBounds)
            assertEquals(Cursor.HAND_CURSOR, board.canvas.cursor.type)
            assertTrue(board.tooltipAt(linkBounds).contains("src/B.kt"))

            board.paintToImage(1000, 700)

            board.clickOnBoard(linkBounds)
            PlatformTestUtil.waitWithEventsDispatching("Clicking summary file link should open src/B.kt", {
                FileEditorManager.getInstance(project).selectedFiles.any { it.path.endsWith("src/B.kt") }
            }, 20)
        } finally {
            canvas.dispose()
        }
    }

    fun testHoveringRowAfterClearingSelectionRestoresStatusHudVisibility() {
        val files =
            listOf(
                CodeFile("src/a.kt", "/repo/src/a.kt", "one\n"),
                CodeFile("src/b.kt", "/repo/src/b.kt", "two\n"),
            )
        val builder = ChartsCanvasCard(ReviewVocabulary.CODE, {}, {})
        try {
            val card = builder.card(treeChartsCard(ReviewSummaries(buildSummaryTree(files))), ChartType.TREE)
            card.setSize(JBUI.scale(900), JBUI.scale(600))
            card.layoutAll()
            val board = selfAndDescendants(card).filterIsInstance<TreeBoardPanel>().single()
            val statusLabel = selfAndDescendants(card).filterIsInstance<JLabel>().single { it.name == "charts-tree-status" }
            val totalLabel = selfAndDescendants(card).filterIsInstance<JLabel>().single { it.name == "charts-tree-total" }
            val statusHud = selfAndDescendants(card).single { it.name == "charts-tree-status-hud" }

            board.pressBoardKey(KeyEvent.VK_ESCAPE)
            assertNull(board.cursorPath)
            assertEquals("", statusLabel.text)
            assertFalse(statusLabel.parent.isVisible)
            val collapsedHudWidth = statusHud.width

            val rowBounds = checkNotNull(board.rowScreenBounds("src/a.kt"))
            board.moveOnBoard(rowBounds)
            assertTrue(statusLabel.text.contains("src/a.kt"))
            assertTrue(statusLabel.parent.isVisible)
            assertTrue(statusHud.width > collapsedHudWidth)
            assertTrue(statusHud.width > totalLabel.width)
        } finally {
            builder.dispose()
        }
    }

    fun testFocusChipKeepsShowAllVisibleOnOneRowForLongFilename() {
        val longPath = "src/${"very_long_segment_".repeat(8)}File.kt"
        val file = CodeFile(longPath, "/repo/$longPath", "one\n")
        val chart = ReviewLineChart(buildSummaryTree(listOf(file)), dev.insight.review.LineChartMetric.LINES)
        val board =
            TreeBoardPanel(
                TreeBoardContent(
                    chart,
                    "Project",
                    focusSelection = TreeFocusSelection(longPath, false, TreeFocusLinks(setOf(longPath), emptySet(), emptySet())),
                ),
            )
        board.setSize(JBUI.scale(260), JBUI.scale(400))
        board.layoutAll()

        val exitButton = selfAndDescendants(board).filterIsInstance<JButton>().single { it.name == "charts-tree-exit-focus" }
        val chip = selfAndDescendants(board).filterIsInstance<FocusModeChip>().single()
        assertTrue(chip.isVisible)
        assertTrue(exitButton.isVisible)
        val exitInChip = SwingUtilities.convertRectangle(exitButton.parent, exitButton.bounds, chip)
        assertTrue(exitInChip.width > 0 && exitInChip.height > 0)
        assertTrue(chip.bounds.let { java.awt.Rectangle(0, 0, it.width, it.height) }.contains(exitInChip))
        assertTrue(chip.height <= JBUI.scale(36))
    }

    fun testWideSourcePreviewKeepsZoomAndStatusHudsReachableAndNonOverlapping() {
        val longCode = (1..200).joinToString("\n") { "val line$it = $it" }
        val file = CodeFile("src/long.kt", "/repo/src/long.kt", longCode)

        for (previewWidth in listOf(JBUI.scale(700), JBUI.scale(900))) {
            val builder = ChartsCanvasCard(ReviewVocabulary.CODE, {}, {}, project = project)
            try {
                builder.view.tree.previewWidth = previewWidth
                val card = builder.card(treeChartsCard(ReviewSummaries(buildSummaryTree(listOf(file)))), ChartType.TREE)
                card.setSize(JBUI.scale(900), JBUI.scale(400))
                card.layoutAll()
                val board = selfAndDescendants(card).filterIsInstance<TreeBoardPanel>().single()
                val previewToggle =
                    selfAndDescendants(card)
                        .filterIsInstance<JToggleButton>()
                        .single { it.name == "charts-tree-source-preview-toggle" }
                previewToggle.doClick()

                val rowBounds = checkNotNull(board.rowScreenBounds("src/long.kt"))
                board.moveOnBoard(rowBounds.x + JBUI.scale(4), rowBounds.centerY.toInt())
                board.sourcePreview.flush()
                card.layoutAll()

                val preview = checkNotNull(board.sourcePreview.shown)
                val zoomHud = selfAndDescendants(card).single { it.name == "charts-tree-zoom-hud" }
                val statusHud = selfAndDescendants(card).single { it.name == "charts-tree-status-hud" }
                assertTrue(board.canvas.bounds.contains(zoomHud.bounds))
                assertTrue(board.canvas.bounds.contains(statusHud.bounds))
                assertFalse(
                    "HUDs overlapped for previewWidth=$previewWidth: status=${statusHud.bounds}, zoom=${zoomHud.bounds}",
                    statusHud.bounds.intersects(zoomHud.bounds),
                )
                if (preview.bounds.intersects(zoomHud.bounds)) {
                    assertTrue(board.canvas.getComponentZOrder(zoomHud) < board.canvas.getComponentZOrder(preview))
                }
            } finally {
                builder.dispose()
            }
        }
    }
}
