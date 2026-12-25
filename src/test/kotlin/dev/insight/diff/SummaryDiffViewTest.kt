package dev.insight.diff

import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.ui.InplaceButton
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBScrollPane
import dev.insight.model.ReviewFile
import dev.insight.review.ReviewSummaries
import dev.insight.review.ReviewSummariesMode
import dev.insight.review.ReviewedFiles
import dev.insight.review.Summary
import dev.insight.review.SummarySegment
import dev.insight.review.WallLine
import dev.insight.review.buildSummaryTree
import dev.insight.review.ui.CanvasState
import dev.insight.review.ui.ChangeSummariesViewState
import dev.insight.review.ui.ChangeSummaryActions
import dev.insight.review.ui.NoteCanvas
import dev.insight.review.ui.SummariesCard
import dev.insight.review.ui.SummaryReviewPresentation
import dev.insight.review.wall.WALL_MAX_SKIM_LINES
import dev.insight.testing.selfAndDescendants
import java.awt.Component
import java.awt.Container
import java.awt.event.ActionEvent
import java.awt.event.InputEvent
import java.awt.event.KeyEvent
import java.awt.event.MouseEvent
import javax.swing.JCheckBox
import javax.swing.JComponent
import javax.swing.JMenuItem
import javax.swing.JScrollPane
import javax.swing.JViewport
import javax.swing.KeyStroke
import javax.swing.SwingUtilities
import javax.swing.event.PopupMenuEvent

class SummaryDiffViewTest : BasePlatformTestCase() {
    private val files get() =
        listOf("src/Alpha.kt", "src/Beta.kt", "docs/readme.md").map { path ->
            ReviewFile(path, "/repo/$path", null, "modified", "@@ -1 +1 @@\n-old\n+new\n", path, "old\n", "new\n")
        }

    fun testFullHeightDiffSelectionAndDisposalAcrossRebuildsAndModes() {
        val summaries = ReviewSummaries(buildSummaryTree(files))
        val canvas =
            NoteCanvas({}, {}, project = project, extension = DiffCanvasCards({}, project)).apply {
                setSize(1600, 900)
                summariesView.mode = ReviewSummariesMode.DIFF
                summariesView.selected = "file:src/Alpha.kt"
            }

        fun viewer() = selfAndDescendants(canvas).filterIsInstance<SummaryDiffBlockView>().single()
        val content = CanvasState(emptyList(), summaries = SummariesCard(summaries, false, true))
        try {
            canvas.showNotes(content)
            val first = viewer()
            assertEquals(files.first(), first.file)
            assertTrue(first.block.lines.isNotEmpty())
            click(canvas, "summary-diff-tree:file:src/Beta.kt")
            assertFalse(SwingUtilities.isDescendingFrom(first, canvas))
            val second = viewer()
            assertEquals(files[1], second.file)
            click(canvas, "summary-diff-tree:file:src/Beta.kt")
            assertSame(second, viewer())
            click(canvas, "summary-diff-tree:directory:docs")
            assertFalse(SwingUtilities.isDescendingFrom(second, canvas))
            val third = viewer()
            assertEquals(files[2], third.file)
            assertEquals("directory:docs", canvas.summariesView.selected)
            canvas.showNotes(content)
            assertFalse(SwingUtilities.isDescendingFrom(third, canvas))
            val rebuilt = viewer()
            assertEquals(files[2], rebuilt.file)
            canvas.summariesView.mode = ReviewSummariesMode.OUTLINE
            canvas.showNotes(content)
            assertFalse(SwingUtilities.isDescendingFrom(rebuilt, canvas))
            assertTrue(selfAndDescendants(canvas).none { it is SummaryDiffBlockView })
            canvas.summariesView.mode = ReviewSummariesMode.DIFF
            canvas.showNotes(content)
            val restored = viewer()
            assertEquals(files[2], restored.file)
            canvas.showNotes(CanvasState())
            assertFalse(SwingUtilities.isDescendingFrom(restored, canvas))
            canvas.showNotes(content)
            assertEquals(files[2], viewer().file)
        } finally {
            Disposer.dispose(canvas)
        }
    }

    fun testFilteringUsesOnlyMatchingFilesAndEmptyResultsReleaseTheViewer() {
        val summaries = ReviewSummaries(buildSummaryTree(files))
        val canvas =
            NoteCanvas({}, {}, project = project, extension = DiffCanvasCards({}, project)).apply {
                summariesView.mode = ReviewSummariesMode.DIFF
            }
        val content = CanvasState(emptyList(), summaries = SummariesCard(summaries, false, true))
        try {
            canvas.summariesView.fuzzy = "Beta.kt"
            canvas.showNotes(content)
            val viewer = selfAndDescendants(canvas).filterIsInstance<SummaryDiffBlockView>().single()
            assertEquals(files[1], viewer.file)
            click(canvas, "summary-diff-tree:directory:src")
            assertSame(viewer, selfAndDescendants(canvas).filterIsInstance<SummaryDiffBlockView>().single())
            canvas.summariesView.fuzzy = "no-such-file"
            canvas.showNotes(content)
            assertFalse(SwingUtilities.isDescendingFrom(viewer, canvas))
            assertTrue(selfAndDescendants(canvas).none { it is SummaryDiffBlockView })
        } finally {
            Disposer.dispose(canvas)
        }
    }

    fun testContextMenusKeepSummaryActionsWithoutReplacingBlockMenus() {
        val tree = buildSummaryTree(files)
        val summaries = ReviewSummaries(tree)
        val state = diffState(summaries, "file:src/Alpha.kt")
        val calls = mutableListOf<Pair<String, String>>()
        val marks = ReviewedFiles().apply { restore(files) }
        val review = SummaryReviewPresentation(summaries, marks, emptyMap()) { node, value -> marks.set(node.files, value) }
        val actions =
            ChangeSummaryActions(
                {},
                {},
                {},
                {},
                openNode = { calls += "diff" to it.identity },
                showNode = { calls += "show" to it.identity },
                openWholeFile = { calls += "file" to it.path },
                openDirectory = { calls += "directory" to it.identity },
                openOnWall = { calls += "wall" to it.identity },
                toChat = { calls += "chat" to it.identity },
                resummarize = { node, recursive -> calls += "resummarize:$recursive" to node.identity },
                review = review,
            )
        val panel = ChangeSummaryDiffPanel(SummariesCard(summaries, false, true), state, 1.0, actions, project)
        val split = panel.withTree(1000, 600, null) {}

        fun menu(name: String) =
            named(split, name).componentPopupMenu.also { popup ->
                popup.popupMenuListeners.forEach { it.popupMenuWillBecomeVisible(PopupMenuEvent(popup)) }
            }

        fun item(
            name: String,
            text: String,
        ) = menu(name).components.filterIsInstance<JMenuItem>().single { it.text == text }
        val file = "file:src/Alpha.kt"
        val folder = "directory:src"
        val row = "summary-diff-tree:$file"
        val heading = "summary-diff:$file"
        val folderRow = "summary-diff-tree:$folder"
        try {
            for (name in listOf(row, heading)) {
                item(name, "To Chat").doClick()
                assertEquals("chat" to file, calls.last())
            }
            item(row, "Open diff").doClick()
            assertEquals("diff" to file, calls.last())
            item(heading, "Open file").doClick()
            assertEquals("file" to "src/Alpha.kt", calls.last())
            item(heading, "Resummarize").doClick()
            assertEquals("resummarize:false" to file, calls.last())
            assertFalse(menu(row).components.filterIsInstance<JMenuItem>().any { it.text in listOf("Fold", "Resummarize all") })
            item(folderRow, "Open on diffs wall").doClick()
            assertEquals("wall" to folder, calls.last())
            assertFalse(menu(row).components.filterIsInstance<JMenuItem>().any { it.text == "Open on diffs wall" })
            item(folderRow, "Open diff").doClick()
            assertEquals("directory" to folder, calls.last())
            item(folderRow, "Resummarize all").doClick()
            assertEquals("resummarize:true" to folder, calls.last())
            val viewer = panel.viewers.single()
            item(folderRow, "Fold").doClick()
            assertTrue(selfAndDescendants(split).none { it.name == row })
            assertSame(viewer, panel.viewers.single())
            item(folderRow, "Unfold").doClick()
            assertNotNull(named(split, row))
            item(heading, "Mark as reviewed").doClick()
            assertTrue(marks.isReviewed(tree.nodes.single { it.identity == file }))
            item(heading, "Mark as not reviewed").doClick()
            assertFalse(marks.isReviewed(tree.nodes.single { it.identity == file }))
            val checkbox = selfAndDescendants(split).filterIsInstance<JCheckBox>().single { it.name == "reviewed:$file" }
            checkbox.doClick()
            assertNotNull(item(heading, "Mark as not reviewed"))
            assertNull(viewer.componentPopupMenu)
            assertFalse(viewer.inheritsPopupMenu)
        } finally {
            Disposer.dispose(panel)
            assertTrue(panel.isDisposed)
        }
    }

    fun testRootAndDirectoriesStackEveryMatchingFullHeightDiff() {
        val many =
            files +
                (1..6).map {
                    ReviewFile(
                        "lib/Gen$it.kt",
                        "/repo/lib/Gen$it.kt",
                        null,
                        "modified",
                        "@@ -1 +1 @@\n-old\n+new\n",
                        "lib/Gen$it.kt",
                        "old\n",
                        "new\n",
                    )
                }
        val summaries = ReviewSummaries(buildSummaryTree(many))
        val canvas =
            NoteCanvas({}, {}, project = project, extension = DiffCanvasCards({}, project)).apply {
                setSize(1600, 900)
                summariesView.mode = ReviewSummariesMode.DIFF
                summariesView.selected = "file:src/Alpha.kt"
            }

        fun viewers() = selfAndDescendants(canvas).filterIsInstance<SummaryDiffBlockView>()
        try {
            canvas.showNotes(CanvasState(emptyList(), summaries = SummariesCard(summaries, false, true)))
            val alpha = viewers().single()
            click(canvas, "summary-diff-tree:directory:src")
            assertEquals(listOf(many[0], many[1]), viewers().map { it.file })
            assertSame(alpha, viewers().first())
            assertNotNull(named(canvas, "summary-diff:directory:src"))
            assertNotNull(named(canvas, "summary-diff:file:src/Beta.kt"))
            click(canvas, "summary-diff-tree:root")
            assertEquals("root", canvas.summariesView.selected)
            assertEquals(many.map { it.path }.toSet(), viewers().map { it.file.path }.toSet())
            val contentArea = named(canvas, "summary-diff-content")
            assertEquals(listOf("summary-diff-scroll"), selfAndDescendants(contentArea).filterIsInstance<JScrollPane>().map { it.name })
            click(canvas, "summary-diff-tree:file:docs/readme.md")
            assertEquals(listOf("docs/readme.md"), viewers().map { it.file.path })
        } finally {
            Disposer.dispose(canvas)
        }
    }

    fun testDoubleClickLineInvokesOpenDiffWithMatchingWallLine() {
        val tree = buildSummaryTree(files)
        val summaries = ReviewSummaries(tree)
        val state = diffState(summaries, "file:src/Alpha.kt")
        var opened: Pair<ReviewFile, WallLine?>? = null
        val panel =
            diffPanel(summaries, state) { file, line -> opened = file to line }
        try {
            val viewer = panel.viewers.single()
            // Rows are: 0 = @@ -1 +1 @@, 1 = -old, 2 = +new
            val rowHeight = (viewer.preferredSize.height - 16) / viewer.block.lines.size
            val thirdRowY = 8 + 2 * rowHeight + rowHeight / 2
            viewer.dispatchEvent(MouseEvent(viewer, MouseEvent.MOUSE_CLICKED, 0, 0, 12, thirdRowY, 2, false, MouseEvent.BUTTON1))
            assertNotNull(opened)
            assertEquals(files.first(), opened!!.first)
            assertEquals(WallLine.Kind.ADDED, opened!!.second?.kind)
            assertEquals("+new", opened!!.second?.text)
        } finally {
            Disposer.dispose(panel)
        }
    }

    fun testDiffPaneScrollingHotkeysWorkForArrowsPageHomeEnd() {
        val tallFile = addedFile("src/WideTall.kt", 120) { "x".repeat(200) + it }
        val tree = buildSummaryTree(listOf(tallFile))
        val summaries = ReviewSummaries(tree)
        val state = diffState(summaries, "file:src/WideTall.kt")
        val panel = diffPanel(summaries, state)
        val split = panel.withTree(900, 320, null) {}
        try {
            layoutTree(split, 900, 320)
            val scroll = named(split, "summary-diff-scroll") as JBScrollPane
            val viewer = panel.viewers.single()
            assertTrue("Expected vertical overflow", scroll.verticalScrollBar.maximum > scroll.verticalScrollBar.visibleAmount)
            assertTrue("Expected horizontal overflow", scroll.horizontalScrollBar.maximum > scroll.horizontalScrollBar.visibleAmount)

            fireKey(viewer, JComponent.WHEN_ANCESTOR_OF_FOCUSED_COMPONENT, KeyStroke.getKeyStroke(KeyEvent.VK_DOWN, 0))
            assertTrue(scroll.verticalScrollBar.value > 0)
            val afterDown = scroll.verticalScrollBar.value

            fireKey(viewer, JComponent.WHEN_ANCESTOR_OF_FOCUSED_COMPONENT, KeyStroke.getKeyStroke(KeyEvent.VK_UP, 0))
            assertTrue(scroll.verticalScrollBar.value < afterDown)

            fireKey(viewer, JComponent.WHEN_ANCESTOR_OF_FOCUSED_COMPONENT, KeyStroke.getKeyStroke(KeyEvent.VK_PAGE_DOWN, 0))
            val afterPageDown = scroll.verticalScrollBar.value
            assertTrue(afterPageDown > afterDown)

            fireKey(viewer, JComponent.WHEN_ANCESTOR_OF_FOCUSED_COMPONENT, KeyStroke.getKeyStroke(KeyEvent.VK_SPACE, 0))
            assertTrue(scroll.verticalScrollBar.value > afterPageDown)

            fireKey(viewer, JComponent.WHEN_ANCESTOR_OF_FOCUSED_COMPONENT, KeyStroke.getKeyStroke(KeyEvent.VK_PAGE_UP, 0))
            assertTrue(scroll.verticalScrollBar.value <= afterPageDown)

            fireKey(
                viewer,
                JComponent.WHEN_ANCESTOR_OF_FOCUSED_COMPONENT,
                KeyStroke.getKeyStroke(KeyEvent.VK_SPACE, InputEvent.SHIFT_DOWN_MASK),
            )
            assertEquals(0, scroll.verticalScrollBar.value)

            fireKey(viewer, JComponent.WHEN_ANCESTOR_OF_FOCUSED_COMPONENT, KeyStroke.getKeyStroke(KeyEvent.VK_RIGHT, 0))
            assertTrue(scroll.horizontalScrollBar.value > 0)
            val afterRight = scroll.horizontalScrollBar.value

            fireKey(viewer, JComponent.WHEN_ANCESTOR_OF_FOCUSED_COMPONENT, KeyStroke.getKeyStroke(KeyEvent.VK_LEFT, 0))
            assertTrue(scroll.horizontalScrollBar.value < afterRight)

            fireKey(viewer, JComponent.WHEN_ANCESTOR_OF_FOCUSED_COMPONENT, KeyStroke.getKeyStroke(KeyEvent.VK_RIGHT, 0))
            fireKey(viewer, JComponent.WHEN_ANCESTOR_OF_FOCUSED_COMPONENT, KeyStroke.getKeyStroke(KeyEvent.VK_END, 0))
            val maxV = scroll.verticalScrollBar.maximum - scroll.verticalScrollBar.visibleAmount
            assertEquals(maxV, scroll.verticalScrollBar.value)

            fireKey(viewer, JComponent.WHEN_ANCESTOR_OF_FOCUSED_COMPONENT, KeyStroke.getKeyStroke(KeyEvent.VK_HOME, 0))
            assertEquals(0, scroll.verticalScrollBar.value)

            fireKey(
                viewer,
                JComponent.WHEN_ANCESTOR_OF_FOCUSED_COMPONENT,
                KeyStroke.getKeyStroke(KeyEvent.VK_END, InputEvent.CTRL_DOWN_MASK),
            )
            assertEquals(maxV, scroll.verticalScrollBar.value)
            assertEquals(0, scroll.horizontalScrollBar.value)

            fireKey(
                viewer,
                JComponent.WHEN_ANCESTOR_OF_FOCUSED_COMPONENT,
                KeyStroke.getKeyStroke(KeyEvent.VK_HOME, InputEvent.CTRL_DOWN_MASK),
            )
            assertEquals(0, scroll.verticalScrollBar.value)
            assertEquals(0, scroll.horizontalScrollBar.value)
        } finally {
            Disposer.dispose(panel)
        }
    }

    fun testTabAndShiftTabSwitchAndScrollBetweenDiffBlocks() {
        val stackedFiles = listOf("src/A.kt", "src/B.kt", "src/C.kt").map { addedFile(it, 40) }
        val tree = buildSummaryTree(stackedFiles)
        val summaries = ReviewSummaries(tree)
        val state = diffState(summaries, "root")
        val panel = diffPanel(summaries, state)
        val split = panel.withTree(1000, 320, null) {}
        try {
            layoutTree(split, 1000, 320)
            val scroll = named(split, "summary-diff-scroll") as JBScrollPane
            val secondHeading = named(split, "summary-diff-header:file:src/B.kt")
            assertEquals(0, panel.currentBlockIndex)
            assertEquals(0, scroll.verticalScrollBar.value)

            fireKey(scroll, JComponent.WHEN_FOCUSED, KeyStroke.getKeyStroke(KeyEvent.VK_TAB, 0))
            assertEquals(1, panel.currentBlockIndex)
            assertEquals(secondHeading.y, scroll.verticalScrollBar.value)

            fireKey(scroll, JComponent.WHEN_FOCUSED, KeyStroke.getKeyStroke(KeyEvent.VK_TAB, 0))
            assertEquals(2, panel.currentBlockIndex)
            assertTrue(scroll.verticalScrollBar.value >= secondHeading.y)

            fireKey(scroll, JComponent.WHEN_FOCUSED, KeyStroke.getKeyStroke(KeyEvent.VK_TAB, InputEvent.SHIFT_DOWN_MASK))
            assertEquals(1, panel.currentBlockIndex)
            assertEquals(secondHeading.y, scroll.verticalScrollBar.value)

            fireKey(scroll, JComponent.WHEN_FOCUSED, KeyStroke.getKeyStroke(KeyEvent.VK_TAB, InputEvent.SHIFT_DOWN_MASK))
            assertEquals(0, panel.currentBlockIndex)

            fireKey(scroll, JComponent.WHEN_FOCUSED, KeyStroke.getKeyStroke(KeyEvent.VK_TAB, InputEvent.SHIFT_DOWN_MASK))
            assertEquals(2, panel.currentBlockIndex)
        } finally {
            Disposer.dispose(panel)
        }
    }

    fun testLongDiffBlockOpensOnEnterAndLoadsHiddenLinesByKeyOrFooterClick() {
        val totalPatchLines = WALL_MAX_SKIM_LINES + 20
        val hugeFile = addedFile("src/Huge.kt", totalPatchLines - 1)
        val tree = buildSummaryTree(listOf(hugeFile))
        val summaries = ReviewSummaries(tree)
        val state = diffState(summaries, "file:src/Huge.kt")
        var opened: Pair<ReviewFile, WallLine?>? = null
        val panel =
            diffPanel(summaries, state) { file, line -> opened = file to line }
        val split = panel.withTree(1000, 400, null) {}
        try {
            val treePanel = named(split, "summary-diff-tree")
            val scroll = named(split, "summary-diff-scroll")
            val viewer = panel.viewers.single()
            assertTrue(treePanel.isFocusable)
            assertTrue(scroll.isFocusable)
            assertTrue(viewer.isFocusable)
            assertEquals("Diff files", treePanel.accessibleContext.accessibleName)
            assertEquals("Diff content", scroll.accessibleContext.accessibleName)
            assertEquals("Diff for src/Huge.kt", viewer.accessibleContext.accessibleName)
            assertTrue(viewer.accessibleContext.accessibleDescription.contains("hidden"))

            fireKey(viewer, JComponent.WHEN_FOCUSED, KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, 0))
            assertEquals(hugeFile, opened?.first)
            assertNull(opened?.second)

            assertEquals(WALL_MAX_SKIM_LINES, viewer.block.lines.size)
            assertEquals(20, viewer.block.hiddenLines)
            assertTrue(viewer.canLoadMore())
            assertTrue(selfAndDescendants(viewer).none { it is JScrollPane })
            fireKey(viewer, JComponent.WHEN_FOCUSED, KeyStroke.getKeyStroke('l'))
            assertFalse(viewer.canLoadMore())
            assertEquals(totalPatchLines, viewer.block.lines.size)
            assertFalse(viewer.accessibleContext.accessibleDescription.contains("hidden"))

            val clicked = diffPanel(summaries, diffState(summaries, "file:src/Huge.kt"))
            try {
                val footer = clicked.viewers.single()
                val initialHeight = footer.preferredSize.height
                val footerY = initialHeight - 12
                assertTrue(footer.isFooterAt(footerY))
                footer.dispatchEvent(MouseEvent(footer, MouseEvent.MOUSE_CLICKED, 0, 0, 12, footerY, 1, false, MouseEvent.BUTTON1))
                assertEquals(totalPatchLines, footer.block.lines.size)
                assertEquals(0, footer.block.hiddenLines)
                assertFalse(footer.canLoadMore())
                assertTrue(footer.preferredSize.height > initialHeight)
            } finally {
                Disposer.dispose(clicked)
            }
        } finally {
            Disposer.dispose(panel)
        }
    }

    fun testTreeKeyboardNavigationMovesSelectionAndFoldsDirectories() {
        val tree = buildSummaryTree(files)
        val summaries = ReviewSummaries(tree)
        val state = diffState(summaries, "root")
        val panel = diffPanel(summaries, state)
        val split = panel.withTree(1000, 500, null) {}
        try {
            layoutTree(split, 1000, 500)
            val treePanel = named(split, "summary-diff-tree")

            fireKey(treePanel, JComponent.WHEN_FOCUSED, KeyStroke.getKeyStroke(KeyEvent.VK_DOWN, 0))
            assertEquals("directory:docs", state.selected)

            fireKey(treePanel, JComponent.WHEN_FOCUSED, KeyStroke.getKeyStroke(KeyEvent.VK_DOWN, 0))
            assertEquals("file:docs/readme.md", state.selected)

            fireKey(treePanel, JComponent.WHEN_FOCUSED, KeyStroke.getKeyStroke(KeyEvent.VK_END, 0))
            assertEquals("file:src/Beta.kt", state.selected)

            fireKey(treePanel, JComponent.WHEN_FOCUSED, KeyStroke.getKeyStroke(KeyEvent.VK_HOME, 0))
            assertEquals("root", state.selected)

            fireKey(treePanel, JComponent.WHEN_FOCUSED, KeyStroke.getKeyStroke(KeyEvent.VK_DOWN, 0))
            assertEquals("directory:docs", state.selected)
            assertNotNull(selfAndDescendants(split).firstOrNull { it.name == "summary-diff-tree:file:docs/readme.md" })

            fireKey(treePanel, JComponent.WHEN_FOCUSED, KeyStroke.getKeyStroke(KeyEvent.VK_LEFT, 0))
            assertTrue(selfAndDescendants(split).none { it.name == "summary-diff-tree:file:docs/readme.md" })

            fireKey(treePanel, JComponent.WHEN_FOCUSED, KeyStroke.getKeyStroke(KeyEvent.VK_RIGHT, 0))
            assertNotNull(selfAndDescendants(split).firstOrNull { it.name == "summary-diff-tree:file:docs/readme.md" })
        } finally {
            Disposer.dispose(panel)
        }
    }

    fun testTagsCloudToggleIsOfferedInEveryModeButDiff() {
        val summaries = ReviewSummaries(buildSummaryTree(files))
        val canvas =
            NoteCanvas({}, {}, project = project, extension = DiffCanvasCards({}, project)).apply {
                setSize(1600, 900)
            }
        val content = CanvasState(emptyList(), summaries = SummariesCard(summaries, false, true))
        try {
            for (mode in listOf(
                ReviewSummariesMode.DIFF,
                ReviewSummariesMode.OUTLINE,
                ReviewSummariesMode.SPLIT,
                ReviewSummariesMode.EXPLORER,
            )) {
                canvas.summariesView.mode = mode
                canvas.showNotes(content)
                val header = named(canvas, "summaries-controls")
                assertEquals(
                    mode.name,
                    mode != ReviewSummariesMode.DIFF,
                    selfAndDescendants(header).any { it.name == "summaries-tags-cloud" },
                )
            }
        } finally {
            Disposer.dispose(canvas)
        }
    }

    fun testFileSummariesShowAboveTheirDiffsAndFollowTheToggle() {
        val tree = buildSummaryTree(files)
        val alpha = tree.nodes.single { it.identity == "file:src/Alpha.kt" }
        val long = (1..40).joinToString(" ") { "Alpha changes word$it." }
        val summaries = ReviewSummaries(tree, mapOf(alpha.id to Summary(listOf(SummarySegment(long)))))
        val state = diffState(summaries, "directory:src")
        val panel = diffPanel(summaries, state)
        val split = panel.withTree(1000, 600, null) {}
        try {
            layoutTree(split, 1000, 600)
            val list = named(split, "summary-diff-files")
            val header = named(split, "summary-diff-header:file:src/Alpha.kt")
            assertSame(list, header.parent)
            assertTrue(SwingUtilities.isDescendingFrom(named(split, "summary-diff:file:src/Alpha.kt"), header))
            assertTrue(SwingUtilities.isDescendingFrom(named(split, "summary-diff-summary:file:src/Alpha.kt"), header))
            val order = list.components.map { it.name }
            assertTrue(order.indexOf(header.name) < order.indexOf("summary-diff-viewer:src/Alpha.kt"))
            assertNotNull(named(split, "summary-diff-prose:file:src/Alpha.kt"))
            assertNotNull(named(split, "summary-diff-summary:file:src/Beta.kt"))

            val more = named(split, "summary-diff-more:file:src/Alpha.kt") as ActionLink
            assertEquals("Show more", more.text)
            more.doClick()
            assertTrue("file:src/Alpha.kt" in state.unclamped)
            assertEquals("Show less", more.text)
        } finally {
            Disposer.dispose(panel)
        }

        state.diffSummaries = false
        val hidden = diffPanel(summaries, state)
        try {
            val hiddenSplit = hidden.withTree(1000, 600, null) {}
            assertTrue(selfAndDescendants(hiddenSplit).none { it.name?.startsWith("summary-diff-summary:") == true })
        } finally {
            Disposer.dispose(hidden)
        }
    }

    fun testDirectorySummaryStaysAboveScrollingDiffsAndTracksTheFileInView() {
        val stackedFiles = listOf("src/A.kt", "src/B.kt", "src/C.kt", "docs/readme.md").map { addedFile(it, 40) }
        val tree = buildSummaryTree(stackedFiles)
        val src = tree.nodes.single { it.identity == "directory:src" }
        val summaries = ReviewSummaries(tree, mapOf(src.id to Summary(listOf(SummarySegment("The src folder adds three files.")))))
        val state = diffState(summaries, "directory:src")
        val panel = diffPanel(summaries, state)
        val split = panel.withTree(1000, 400, null) {}
        try {
            layoutTree(split, 1000, 400)
            val scroll = named(split, "summary-diff-scroll") as JBScrollPane
            val lead = named(split, "summary-diff-directory-summary:directory:src")
            assertTrue(SwingUtilities.isDescendingFrom(lead, named(split, "summary-diff-heading")))
            assertFalse(SwingUtilities.isDescendingFrom(lead, scroll))
            val position = named(split, "summary-diff-position") as javax.swing.JLabel
            assertEquals("A.kt · 1 of 3", position.text)

            (named(split, "summary-diff-next") as InplaceButton).doClick()
            assertEquals(1, panel.blockInView())
            assertEquals("B.kt · 2 of 3", position.text)
            assertEquals(named(split, "summary-diff-header:file:src/B.kt").y, scroll.verticalScrollBar.value)

            (named(split, "summary-diff-previous") as InplaceButton).doClick()
            assertEquals("A.kt · 1 of 3", position.text)

            click(split, "summary-diff-tree:file:src/C.kt")
            assertTrue(
                selfAndDescendants(split).none {
                    it.name == "summary-diff-position" ||
                        it.name?.startsWith("summary-diff-directory-summary") == true
                },
            )
        } finally {
            Disposer.dispose(panel)
        }
    }

    fun testFileHeaderSticksWhileItsDiffScrollsAndTheNextHeaderPushesItOut() {
        val stackedFiles = listOf("src/A.kt", "src/B.kt", "src/C.kt", "docs/readme.md").map { addedFile(it, 60) }
        val tree = buildSummaryTree(stackedFiles)
        val src = tree.nodes.single { it.identity == "directory:src" }
        val b = tree.nodes.single { it.identity == "file:src/B.kt" }
        val summaries =
            ReviewSummaries(
                tree,
                mapOf(
                    src.id to Summary(listOf(SummarySegment("The src folder updates three files."))),
                    b.id to Summary(listOf(SummarySegment("B wires the new parser."))),
                ),
            )
        val state = diffState(summaries, "directory:src")
        val panel = diffPanel(summaries, state)
        val split = panel.withTree(1000, 400, null) {}
        try {
            layoutTree(split, 1000, 400)
            val scroll = named(split, "summary-diff-scroll") as JBScrollPane
            assertEquals(JViewport.SIMPLE_SCROLL_MODE, scroll.viewport.scrollMode)
            val slot = named(split, "summary-diff-sticky")
            assertFalse(slot.isVisible)
            // The slot must sit above the scroll pane in z-order, or the pinned header is laid out but never seen.
            val layers = slot.parent as javax.swing.JLayeredPane
            assertTrue(layers.getLayer(slot) > layers.getLayer(scroll))
            assertTrue(layers.getIndexOf(slot) < layers.getIndexOf(scroll))

            val bHeader = named(split, "summary-diff-header:file:src/B.kt")
            val cHeader = named(split, "summary-diff-header:file:src/C.kt")
            scroll.verticalScrollBar.value = bHeader.y + 200
            assertEquals(1, panel.stickyFile())
            assertTrue(slot.isVisible)
            assertEquals(scroll.viewport.y, slot.y)
            val stickyTitle = named(slot, "summary-diff-sticky:file:src/B.kt")
            val stickySummary = named(slot, "summary-diff-sticky-summary:file:src/B.kt")
            val stickyProse = named(slot, "summary-diff-sticky-prose:file:src/B.kt")
            assertTrue(stickyTitle.width > 0 && stickyTitle.height > 0)
            assertTrue(stickySummary.width > 0 && stickySummary.height > 0)
            assertTrue(stickyProse.width > 0 && stickyProse.height > 0)
            assertTrue(
                SwingUtilities.convertPoint(stickySummary, 0, 0, slot).y >
                    SwingUtilities.convertPoint(stickyTitle, 0, 0, slot).y,
            )

            // Just before C's header reaches the top, B's sticky header is pushed up by it.
            scroll.verticalScrollBar.value = cHeader.y - 5
            assertTrue(slot.isVisible)
            assertTrue(slot.y < scroll.viewport.y)

            scroll.verticalScrollBar.value = 0
            assertFalse(slot.isVisible)
        } finally {
            Disposer.dispose(panel)
        }
    }

    fun testTallFileSummaryStaysStickyAndClampedWhenViewportIsShort() {
        val longSummary = (1..40).joinToString(" ") { "Detailed change note number $it explaining the refactor." }
        val cases =
            listOf(
                Triple(listOf("src/A.kt", "src/B.kt", "docs/readme.md"), "directory:src", "src/A.kt"),
                Triple(listOf("src/Solo.kt"), "file:src/Solo.kt", "src/Solo.kt"),
            )
        for ((paths, selected, path) in cases) {
            val (height, offset) = if (paths.size == 1) 260 to 180 else 300 to 120
            val tree = buildSummaryTree(paths.map { addedFile(it, 80) })
            val node = tree.nodes.single { it.identity == "file:$path" }
            val summaries = ReviewSummaries(tree, mapOf(node.id to Summary(listOf(SummarySegment(longSummary)))))
            val state = diffState(summaries, selected)
            val panel = diffPanel(summaries, state)
            val split = panel.withTree(900, height, null) {}
            try {
                layoutTree(split, 900, height)
                val scroll = named(split, "summary-diff-scroll") as JBScrollPane
                val slot = named(split, "summary-diff-sticky")
                val header = named(split, "summary-diff-header:file:$path")
                assertFalse(selected, slot.isVisible)

                fun assertStickySummaryShows() {
                    assertTrue(selected, slot.isVisible)
                    // A file shown alone has no title of its own to stick.
                    val parts = listOfNotNull("summary-diff-sticky".takeIf { paths.size > 1 }, "summary-diff-sticky-summary")
                    for (part in parts) {
                        val shown = named(slot, "$part:file:$path")
                        assertTrue("$selected: $part", shown.width > 0 && shown.height > 0)
                    }
                }

                fun stickyMore() = named(slot, "summary-diff-sticky-more:file:$path") as ActionLink

                scroll.verticalScrollBar.value = header.y + offset
                assertEquals(selected, 0, panel.stickyFile())
                assertStickySummaryShows()
                val clampedSlotHeight = slot.height

                stickyMore().doClick()
                assertTrue(selected, "file:$path" in state.unclamped)
                assertStickySummaryShows()
                assertTrue(selected, slot.height <= clampedSlotHeight + 4)
                assertEquals(selected, "Show less", stickyMore().text)

                val listMore = named(split, "summary-diff-more:file:$path") as ActionLink
                assertEquals(selected, "Show less", listMore.text)
                listMore.doClick()
                assertFalse(selected, "file:$path" in state.unclamped)
                assertStickySummaryShows()
            } finally {
                Disposer.dispose(panel)
            }
        }
    }

    private fun addedFile(
        path: String,
        lines: Int,
        line: (Int) -> String = { "line $it" },
    ): ReviewFile {
        val after = (1..lines).map(line)
        val patch = "@@ -1,0 +1,$lines @@\n" + after.joinToString("") { "+$it\n" }
        return ReviewFile(path, "/repo/$path", null, "added", patch, path, "", after.joinToString("") { "$it\n" })
    }

    private fun diffState(
        summaries: ReviewSummaries,
        selection: String,
    ) = ChangeSummariesViewState().apply {
        mode = ReviewSummariesMode.DIFF
        update(summaries.tree)
        selected = selection
    }

    private fun diffPanel(
        summaries: ReviewSummaries,
        state: ChangeSummariesViewState,
        openDiff: ((ReviewFile, WallLine?) -> Unit)? = null,
    ) = ChangeSummaryDiffPanel(SummariesCard(summaries, false, true), state, 1.0, noOpActions(), project, openDiff)

    private fun layoutTree(
        root: Component,
        width: Int,
        height: Int,
    ) {
        root.setSize(width, height)

        fun visit(c: Component) {
            if (c is Container) {
                c.doLayout()
                c.components.forEach(::visit)
            }
        }
        visit(root)
    }

    private fun fireKey(
        target: JComponent,
        condition: Int,
        stroke: KeyStroke,
    ) {
        var current: Component? = target
        while (current != null) {
            if (current is JComponent) {
                val actionKey = current.getInputMap(condition).get(stroke)
                if (actionKey != null) {
                    val action = current.actionMap.get(actionKey)
                    assertNotNull("Expected action for $actionKey on ${current.name}", action)
                    action.actionPerformed(ActionEvent(current, ActionEvent.ACTION_PERFORMED, actionKey.toString()))
                    return
                }
            }
            if (condition != JComponent.WHEN_ANCESTOR_OF_FOCUSED_COMPONENT) break
            current = current.parent
        }
        fail("Expected key binding for $stroke on ${target.name}")
    }

    private fun noOpActions() = ChangeSummaryActions({}, {}, {}, {})

    private fun named(
        root: Component,
        name: String,
    ) = selfAndDescendants(root).single { it.name == name } as JComponent

    private fun click(
        root: Component,
        name: String,
    ) {
        named(root, name).dispatchEvent(MouseEvent(named(root, name), MouseEvent.MOUSE_CLICKED, 0, 0, 2, 2, 1, false, MouseEvent.BUTTON1))
    }
}
