package dev.insight.diff

import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.ui.UiInterceptors
import dev.insight.review.PatchSource
import dev.insight.review.ReviewSummaries
import dev.insight.review.ReviewSummariesMode
import dev.insight.review.ReviewVocabulary
import dev.insight.review.ReviewedFiles
import dev.insight.review.SourceChunk
import dev.insight.review.buildSummaryTree
import dev.insight.review.ui.CanvasState
import dev.insight.review.ui.ChangeSummariesViewState
import dev.insight.review.ui.ChangeSummaryActions
import dev.insight.review.ui.ChangeSummarySplitPanel
import dev.insight.review.ui.HierarchyColumnsPanel
import dev.insight.review.ui.NoteCanvas
import dev.insight.review.ui.SummariesCard
import dev.insight.review.ui.SummaryCanvasActions
import dev.insight.review.ui.SummaryTextDialog
import dev.insight.review.ui.WrappedSummaryText
import dev.insight.review.ui.selectionMenu
import dev.insight.ui.FirstSizeSplitter
import dev.insight.ui.zoomScaled
import java.awt.Component
import java.awt.Container
import java.awt.event.MouseEvent
import java.awt.event.MouseWheelEvent
import javax.swing.JCheckBox
import javax.swing.JComboBox
import javax.swing.JComponent
import javax.swing.JMenuItem
import javax.swing.JScrollPane
import javax.swing.JTextPane
import javax.swing.JToggleButton
import javax.swing.ScrollPaneConstants
import javax.swing.SwingUtilities
import javax.swing.event.PopupMenuEvent

class SummarySplitViewTest : BasePlatformTestCase() {
    private fun file(path: String) = ReviewFile(path, "/repo/$path", null, "modified", "-old\n+new\n", "1")

    private val files get() = listOf("src/a.kt", "src/nested/b.kt", "docs/readme.md").map(::file)

    fun testChunkedFileMenuHasNoFoldAction() {
        val tree = buildSummaryTree(listOf(file("big.kt")), chunks = { listOf(SourceChunk(0, 1..2, "part")) })
        val canvas =
            NoteCanvas({}, {}).apply {
                setSize(1600, 900)
                summariesView.mode = ReviewSummariesMode.SPLIT
                summariesView.showDirectorySummaries = true
            }
        try {
            canvas.showNotes(CanvasState(emptyList(), summaries = SummariesCard(ReviewSummaries(tree), false, false)))
            val row = descendants(canvas).filterIsInstance<JComponent>().single { it.name == "summary-tree:file:big.kt" }
            val actions =
                row.componentPopupMenu.components
                    .filterIsInstance<JMenuItem>()
                    .map { it.text }
            assertTrue("Open diff" in actions)
            assertFalse(actions.any { it == "Fold" || it == "Unfold" })
        } finally {
            canvas.dispose()
        }
    }

    fun testSoftWrapExpandsAlignedRowsAndCanBeTurnedOff() {
        val tree = buildSummaryTree(files)
        val long = "A summary whose words continue on the next line. ".repeat(20)
        val summaries = ReviewSummaries(tree, tree.nodes.associate { it.id to if (it.path == "src/a.kt") long else "Short summary." })
        val canvas =
            NoteCanvas({}, {}).apply {
                setSize(1600, 900)
                summariesView.mode = ReviewSummariesMode.SPLIT
                summariesView.showDirectorySummaries = true
            }

        fun named(name: String) = descendants(canvas).single { it.name == name } as JComponent

        fun checkbox() = named("summaries-soft-wrap") as JCheckBox

        fun area() = descendants(named("summary:file:src/a.kt")).filterIsInstance<WrappedSummaryText>().single()

        fun layout() = repeat(4) { layoutTree(canvas) }

        fun assertAligned() {
            val rows = descendants(named("summary-split-summaries")).filter { it.name?.startsWith("summary:") == true }
            var bottom = 0
            for (row in rows) {
                val left = named("summary-tree:${row.name.removePrefix("summary:")}")
                assertEquals(row.name, left.y, row.y)
                assertEquals(row.name, left.height, row.height)
                assertTrue("${row.name} starts below the previous summary", row.y >= bottom)
                bottom = row.y + row.height
            }
        }
        try {
            canvas.showNotes(CanvasState(emptyList(), summaries = SummariesCard(summaries, false, true)))
            layout()
            assertFalse(checkbox().isSelected)
            val originalHeight = named("summary:file:src/a.kt").height
            val originalPanelHeight = named("summary-split-panels").preferredSize.height
            val expanded = canvas.summariesView.expanded.toSet()
            checkbox().doClick()
            layout()
            assertTrue(canvas.summariesView.softWrap)
            assertTrue(canvas.summariesView.fork().softWrap)
            assertEquals(expanded, canvas.summariesView.expanded)
            assertEquals(long, area().text)
            assertTrue(area().modelToView2D(0).y < area().modelToView2D(long.length - 1).y)
            assertTrue(named("summary:file:src/a.kt").height > originalHeight * 2)
            assertTrue(
                "the reading pane also grows for multiline summaries",
                named("summary-split-panels").preferredSize.height > originalPanelHeight,
            )
            assertAligned()
            val name = named("summary-name:file:src/a.kt")
            val summaryRow = named("summary:file:src/a.kt")
            assertTrue(
                "filename stays beside the first line",
                SwingUtilities.convertPoint(name, 0, 0, canvas).y -
                    SwingUtilities.convertPoint(summaryRow, 0, 0, canvas).y < originalHeight,
            )
            area().select(0, long.length)
            assertEquals("wrapping preserves copied text and tracing offsets", long, area().selectedText)

            fun fold() {
                val toggle = named("toggle:directory:src")
                toggle.dispatchEvent(MouseEvent(toggle, MouseEvent.MOUSE_CLICKED, 0, 0, 2, 2, 1, false, MouseEvent.BUTTON1))
                layout()
            }
            fold()
            assertTrue(checkbox().isSelected)
            assertAligned()
            assertTrue(descendants(canvas).none { it.name == "summary:file:src/a.kt" })
            fold()
            assertAligned()
            assertTrue(named("summary:file:src/a.kt").height > originalHeight * 2)

            checkbox().doClick()
            layout()
            assertFalse(canvas.summariesView.fork().softWrap)
            assertEquals(originalHeight, named("summary:file:src/a.kt").height)
            assertEquals(area().modelToView2D(0).y, area().modelToView2D(long.length - 1).y)
            assertAligned()
        } finally {
            canvas.dispose()
        }
    }

    fun testSoftWrapRemeasuresOnResizeAndKeepsScrolledRowsAlignedWithTagsCloud() {
        val tree = buildSummaryTree((1..24).map { file("src/longFileName$it.kt") })
        val long = "Important summary words. ".repeat(12) + "LongIdentifier".repeat(30)
        val summaries = ReviewSummaries(tree, tree.nodes.associate { it.id to long })
        val canvas =
            NoteCanvas({}, {}).apply {
                setSize(1600, 900)
                summariesView.mode = ReviewSummariesMode.SPLIT
                summariesView.softWrap = true
                summariesView.tagsCloud = true
                summariesView.showDirectorySummaries = true
                summariesView.selectLevel(ChangeSummariesViewState.branchLevels(tree), tree)
            }

        fun named(name: String) = descendants(canvas).single { it.name == name } as JComponent

        fun layout() = repeat(5) { layoutTree(canvas) }
        try {
            canvas.showNotes(CanvasState(emptyList(), summaries = SummariesCard(summaries, false, true)))
            layout()
            val left = named("summary-split-tree-scroll") as JScrollPane
            val right = named("summary-split-summary-scroll") as JScrollPane
            val panels = named("summary-split-panels") as FirstSizeSplitter

            fun assertAlignedAndWithinViewport() {
                assertEquals(right.viewport.viewPosition.y, left.viewport.viewPosition.y)
                assertEquals("wrapped summaries fit the viewport", right.viewport.width, right.viewport.view.width)
                assertEquals(0, right.viewport.viewPosition.x)
                for (node in tree.nodes.filterNot { tree.isHidden(it.id) }) {
                    val treeRow = named("summary-tree:${node.identity}")
                    val summaryRow = named("summary:${node.identity}")
                    assertEquals(node.identity, treeRow.height, summaryRow.height)
                    assertEquals(
                        node.identity,
                        SwingUtilities.convertPoint(treeRow, 0, 0, canvas).y,
                        SwingUtilities.convertPoint(summaryRow, 0, 0, canvas).y,
                    )
                    val area = descendants(summaryRow).filterIsInstance<WrappedSummaryText>().single()
                    assertTrue("text fits within its row", area.y + area.height <= summaryRow.height)
                    assertTrue("long identifiers wrap", area.modelToView2D(long.length - 1).maxX <= area.width + 1)
                    assertTrue("the last line fits in the allocated height", area.modelToView2D(long.length - 1).maxY <= area.height)
                }
            }
            panels.firstSize = 180
            layout()
            assertAlignedAndWithinViewport()
            val wideHeight = named("summary:root").height
            panels.firstSize = 430
            layout()
            assertTrue("narrower summaries need taller rows", named("summary:root").height > wideHeight)
            right.verticalScrollBar.value = 400
            assertAlignedAndWithinViewport()
            panels.firstSize = 180
            layout()
            assertEquals("widening shrinks the rows again", wideHeight, named("summary:root").height)
            assertAlignedAndWithinViewport()
        } finally {
            canvas.dispose()
        }
    }

    fun testTreeAndOneLineSummariesShareRowsHoverAndFolding() {
        val tree = buildSummaryTree(files)
        val long = "A long summary that stays on one line however wide it gets, never wrapping. ".repeat(12).trim()
        val summaries =
            ReviewSummaries(
                tree,
                tree.nodes.associate {
                    it.id to
                        if (it.path == "src/a.kt") long else "Summary of ${it.identity}."
                },
            )
        val canvas =
            NoteCanvas({}, {}).apply {
                setSize(1600, 900)
                summariesView.mode = ReviewSummariesMode.SPLIT
                summariesView.showDirectorySummaries = true
            }

        fun named(name: String) = descendants(canvas).single { it.name == name } as JComponent

        fun treeRows() =
            descendants(canvas)
                .mapNotNull {
                    it.name
                }.filter { it.startsWith("summary-tree:") }
                .map { it.removePrefix("summary-tree:") }

        fun summaryRows() =
            descendants(canvas).mapNotNull { it.name }.filter { it.startsWith("summary:") }.map { it.removePrefix("summary:") }

        fun click(component: Component) {
            component.dispatchEvent(MouseEvent(component, MouseEvent.MOUSE_CLICKED, 0, 0, 2, 2, 1, false, MouseEvent.BUTTON1))
            layoutTree(canvas)
        }
        try {
            canvas.showNotes(CanvasState(emptyList(), summaries = SummariesCard(summaries, false, true)))
            layoutTree(canvas)
            val all =
                listOf(
                    "root",
                    "directory:src",
                    "file:src/a.kt",
                    "directory:src/nested",
                    "file:src/nested/b.kt",
                    "directory:src",
                    "file:docs/readme.md",
                ).filter { identity -> tree.nodes.any { it.identity == identity } }
            assertEquals(treeRows(), summaryRows())
            assertTrue(treeRows().containsAll(listOf("root", "file:src/a.kt", "file:docs/readme.md")))
            assertTrue(all.size <= treeRows().size)

            // Separate, resizable panels scroll horizontally on their own and vertically together.
            val scroll = SwingUtilities.getAncestorOfClass(JScrollPane::class.java, named("summary:root")) as JScrollPane
            val treeScroll = named("summary-split-tree-scroll") as JScrollPane
            val panels = named("summary-split-panels") as FirstSizeSplitter
            assertSame(treeScroll, panels.firstComponent)
            assertSame(scroll, panels.secondComponent)
            assertSame(named("summary-split-tree"), treeScroll.viewport.view)
            assertSame(named("summary-split-summaries"), scroll.viewport.view)
            val treeX = treeScroll.viewport.viewPosition.x
            scroll.horizontalScrollBar.value = 200
            assertEquals(200, scroll.viewport.viewPosition.x)
            assertEquals(treeX, treeScroll.viewport.viewPosition.x)
            panels.firstSize = 240
            layoutTree(canvas)
            assertEquals(240, panels.firstSize)

            // Each summary sits at exactly the height and position of its tree row, on a single line.
            for (identity in treeRows()) {
                val left = named("summary-tree:$identity")
                val right = named("summary:$identity")
                assertEquals(identity, left.y, right.y)
                assertEquals(identity, left.height, right.height)
            }
            val area = descendants(named("summary:file:src/a.kt")).filterIsInstance<WrappedSummaryText>().single()
            assertEquals(long, area.text)
            val lineHeight = area.getFontMetrics(area.font).height
            assertTrue("one line, not wrapped", area.preferredSize.height < lineHeight * 2)
            assertTrue("wider than the viewport, so it scrolls", area.preferredSize.width > scroll.viewport.width)
            assertEquals(area.text.length, area.document.length)
            assertEquals(area.modelToView2D(0).y, area.modelToView2D(area.text.length - 1).y)

            // Hovering a file highlights its summary, and the other way round.
            val fileRow = named("summary-tree:file:src/a.kt")
            val summaryRow = named("summary:file:src/a.kt")
            assertFalse(summaryRow.isOpaque)
            val fileName = named("summary-name:file:src/a.kt")
            fileName.dispatchEvent(MouseEvent(fileName, MouseEvent.MOUSE_ENTERED, 0, 0, 2, 2, 0, false))
            assertTrue(summaryRow.isOpaque)
            assertEquals(fileRow.background, summaryRow.background)
            assertFalse(named("summary:file:docs/readme.md").isOpaque)
            fileName.dispatchEvent(MouseEvent(fileName, MouseEvent.MOUSE_EXITED, 0, 0, -500, -500, 0, false))
            assertFalse(summaryRow.isOpaque)
            assertFalse(fileRow.isOpaque)
            area.dispatchEvent(MouseEvent(area, MouseEvent.MOUSE_ENTERED, 0, 0, 2, 2, 0, false))
            assertTrue(named("summary-tree:file:src/a.kt").isOpaque)

            // Folding a folder hides its entries on both sides; unfolding brings them back.
            click(named("toggle:directory:src"))
            assertEquals("divider width survives folding", 240, (named("summary-split-panels") as FirstSizeSplitter).firstSize)
            assertFalse("directory:src" in canvas.summariesView.expanded)
            assertEquals(treeRows(), summaryRows())
            assertTrue("directory:src" in treeRows())
            assertTrue(treeRows().none { it.startsWith("file:src/") || it.startsWith("directory:src/") })
            click(named("summary-name:directory:src"))
            PlatformTestUtil.waitWithEventsDispatching(
                "Unfold the folder after the double-click interval",
                { "file:src/a.kt" in summaryRows() },
                5,
            )
            assertTrue("file:src/a.kt" in summaryRows())
            assertEquals(treeRows(), summaryRows())
        } finally {
            canvas.dispose()
        }
    }

    fun testSummariesWithLineBreaksStayOnOneLine() {
        val tree = buildSummaryTree(files)
        val text = "First sentence.\r\nSecond sentence.\u2028Third sentence.\u2029Last sentence on the same line."
        val summaries = ReviewSummaries(tree, mapOf(tree.root.id to text))
        val canvas =
            NoteCanvas({}, {}).apply {
                setSize(1600, 900)
                summariesView.mode = ReviewSummariesMode.SPLIT
                summariesView.showDirectorySummaries = true
            }
        try {
            canvas.showNotes(CanvasState(emptyList(), summaries = SummariesCard(summaries, false, true)))
            layoutTree(canvas)
            val area = descendants(canvas).filterIsInstance<WrappedSummaryText>().single()
            assertEquals(text.map { if (it in "\r\n\u2028\u2029") ' ' else it }.joinToString(""), area.text)
            assertEquals(area.modelToView2D(0).y, area.modelToView2D(text.length - 1).y)
        } finally {
            canvas.dispose()
        }
    }

    fun testBothPanelsKeepRowsAlignedWhileScrollingAndResizingWithTagsCloud() {
        val tree = buildSummaryTree((1..80).map { file("src/${"longFileName".repeat(8)}$it.kt") })
        val summaries = ReviewSummaries(tree, tree.nodes.associate { it.id to "Summary words. ".repeat(40) })
        val canvas =
            NoteCanvas({}, {}).apply {
                setSize(1600, 900)
                summariesView.mode = ReviewSummariesMode.SPLIT
                summariesView.tagsCloud = true
                summariesView.selectLevel(ChangeSummariesViewState.branchLevels(tree), tree)
            }

        fun named(name: String) = descendants(canvas).single { it.name == name } as JComponent
        try {
            canvas.showNotes(CanvasState(emptyList(), summaries = SummariesCard(summaries, false, true)))
            repeat(3) { layoutTree(canvas) }
            val left = named("summary-split-tree-scroll") as JScrollPane
            val right = named("summary-split-summary-scroll") as JScrollPane
            val panels = named("summary-split-panels") as FirstSizeSplitter
            right.verticalScrollBar.value = 200
            assertEquals(200, right.viewport.viewPosition.y)
            assertEquals(right.viewport.viewPosition.y, left.viewport.viewPosition.y)
            right.verticalScrollBar.value = 400
            assertEquals(400, right.viewport.viewPosition.y)
            left.dispatchEvent(
                MouseWheelEvent(
                    left,
                    MouseEvent.MOUSE_WHEEL,
                    0,
                    0,
                    2,
                    2,
                    0,
                    false,
                    MouseWheelEvent.WHEEL_UNIT_SCROLL,
                    3,
                    1,
                ),
            )
            assertTrue("wheel over the tree scrolls down", right.viewport.viewPosition.y > 400)
            assertEquals(right.viewport.viewPosition.y, left.viewport.viewPosition.y)
            assertEquals("ordinary wheel keeps the tree's horizontal position", 0, left.viewport.viewPosition.x)
            left.horizontalScrollBar.value = 100
            right.horizontalScrollBar.value = 300
            assertEquals(100, left.viewport.viewPosition.x)
            assertEquals(300, right.viewport.viewPosition.x)
            panels.firstSize = 300
            repeat(3) { layoutTree(canvas) }
            for (node in tree.nodes.filterNot { tree.isHidden(it.id) }) {
                val treeRow = named("summary-tree:${node.identity}")
                val summaryRow = named("summary:${node.identity}")
                assertEquals(
                    node.identity,
                    SwingUtilities.convertPoint(treeRow, 0, 0, canvas).y,
                    SwingUtilities.convertPoint(summaryRow, 0, 0, canvas).y,
                )
                assertEquals(node.identity, treeRow.height, summaryRow.height)
            }
            for (area in descendants(right).filterIsInstance<WrappedSummaryText>()) {
                assertEquals(area.modelToView2D(0).y, area.modelToView2D(area.text.length - 1).y)
            }
        } finally {
            canvas.dispose()
        }
    }

    fun testEveryUnfoldedEntryHasASummaryBeyondTheOtherViewsRowLimit() {
        val tree =
            buildSummaryTree(
                (1..HierarchyColumnsPanel.MAX_ROWS + 1).map { file("file$it.kt") },
                maxChildren = HierarchyColumnsPanel.MAX_ROWS + 1,
            )
        val state =
            ChangeSummariesViewState().apply {
                mode = ReviewSummariesMode.SPLIT
                selectLevel(ChangeSummariesViewState.branchLevels(tree), tree)
            }
        val split =
            ChangeSummarySplitPanel(
                SummariesCard(ReviewSummaries(tree), false, true),
                state,
                1.0,
                ChangeSummaryActions({}, {}, {}, {}),
            )
        assertEquals(tree.nodes.size, split.summariesColumn.componentCount)
        assertTrue(split.summariesColumn.components.any { it.name == "summary:${tree.nodes.last().identity}" })
    }

    fun testContextMenuMarksAndUnmarksAnEntryAsReviewed() {
        val tree = buildSummaryTree(files)
        val node = tree.nodes.single { it.identity == "directory:src" }
        val reviewed = ReviewedFiles().apply { restore(files) }
        val canvas =
            NoteCanvas({}, {}, reviewed = reviewed).apply {
                setSize(1600, 900)
                summariesView.mode = ReviewSummariesMode.SPLIT
            }
        try {
            canvas.showNotes(CanvasState(emptyList(), summaries = SummariesCard(ReviewSummaries(tree), false, true)))
            val row = descendants(canvas).single { it.name == "summary-tree:${node.identity}" } as JComponent
            val menu = row.componentPopupMenu

            fun item() = menu.components.filterIsInstance<JMenuItem>().single { it.name == "reviewed-menu:${node.identity}" }

            fun open() = menu.popupMenuListeners.forEach { it.popupMenuWillBecomeVisible(PopupMenuEvent(menu)) }

            fun checkbox() = descendants(canvas).filterIsInstance<JCheckBox>().single { it.name == "reviewed:${node.identity}" }
            assertEquals("Mark as reviewed", item().text)
            item().doClick()
            assertTrue(reviewed.isReviewed(node))
            assertTrue(checkbox().isSelected)
            open()
            assertEquals("Mark as not reviewed", item().text)
            item().doClick()
            assertFalse(reviewed.isReviewed(node))
            // A checkbox toggle relabels the menu the next time it opens.
            checkbox().doClick()
            open()
            assertEquals("Mark as not reviewed", item().text)
        } finally {
            canvas.dispose()
        }
    }

    fun testClickOpensACompactReaderWithOriginalParagraphsAndWrapping() {
        val tree = buildSummaryTree(files)
        val original =
            "A readable summary with words that should wrap naturally. ".repeat(20) +
                "\n\n- First detail\n- Second detail\n" + "LongIdentifier".repeat(40)
        val summaries = ReviewSummaries(tree, tree.nodes.associate { it.id to original })
        val canvas =
            NoteCanvas({}, {}).apply {
                setSize(1600, 900)
                summariesView.mode = ReviewSummariesMode.SPLIT
                summariesView.showDirectorySummaries = true
            }
        var dialogs = 0
        try {
            canvas.showNotes(CanvasState(emptyList(), summaries = SummariesCard(summaries, false, true)))
            layoutTree(canvas)
            for (identity in listOf("root", "file:src/a.kt")) {
                UiInterceptors.register(
                    object : UiInterceptors.UiInterceptor<SummaryTextDialog>(SummaryTextDialog::class.java) {
                        override fun doIntercept(dialog: SummaryTextDialog) {
                            try {
                                val scroll =
                                    dialog.createCenterPanel().let {
                                        it as? JScrollPane
                                            ?: descendants(it).single { c -> c.name == "summary-reader-scroll" } as JScrollPane
                                    }
                                val area = scroll.viewport.view as JTextPane
                                assertEquals(original, area.text)
                                assertFalse(area.isEditable)
                                assertTrue(area.scrollableTracksViewportWidth)
                                assertEquals(ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER, scroll.horizontalScrollBarPolicy)
                                assertTrue(scroll.preferredSize.width <= 700)
                                assertTrue(scroll.preferredSize.height <= 450)
                                scroll.setSize(scroll.preferredSize)
                                repeat(3) { layoutTree(scroll) }
                                assertTrue("Prose wraps to multiple lines", area.modelToView2D(0).y < area.modelToView2D(250).y)
                                assertTrue("Long summaries scroll vertically", area.preferredSize.height > scroll.viewport.height)
                                assertTrue(
                                    "Long identifiers wrap inside the reader",
                                    area.modelToView2D(area.document.length - 1).maxX <= area.width,
                                )
                                dialogs++
                            } finally {
                                dialog.close(0)
                            }
                        }
                    },
                )
                val row = descendants(canvas).single { it.name == "summary:$identity" } as Container
                val area = descendants(row).filterIsInstance<WrappedSummaryText>().single()
                area.dispatchEvent(MouseEvent(area, MouseEvent.MOUSE_CLICKED, 0, 0, 5, 5, 1, false, MouseEvent.BUTTON1))
                val expected = dialogs + 1
                PlatformTestUtil.waitWithEventsDispatching("Open summary reader", { dialogs == expected }, 5)
            }
            assertNull("Reading a summary does not select or fold its tree entry", canvas.summariesView.selected)
        } finally {
            UiInterceptors.clear()
            canvas.dispose()
        }
    }

    fun testReaderShowsTheDiffOfAFileBeneathItsSummaryAndNothingForAFolder() {
        val tree = buildSummaryTree(files.map { it.copy(before = "old\n", after = "new\n") })
        val summaries = ReviewSummaries(tree, tree.nodes.associate { it.id to "Summary of ${it.identity}." })
        val canvas =
            NoteCanvas({}, {}, project = project).apply {
                setSize(1600, 900)
                summariesView.mode = ReviewSummariesMode.SPLIT
                summariesView.showDirectorySummaries = true
            }
        val viewers = mutableMapOf<String, List<String>>()
        val heights = mutableMapOf<String, Pair<Int, Int>>()
        try {
            canvas.showNotes(CanvasState(emptyList(), summaries = SummariesCard(summaries, false, true)))
            layoutTree(canvas)
            for (identity in listOf("file:src/a.kt", "directory:src")) {
                UiInterceptors.register(
                    object : UiInterceptors.UiInterceptor<SummaryTextDialog>(SummaryTextDialog::class.java) {
                        override fun doIntercept(dialog: SummaryTextDialog) {
                            try {
                                val panel = dialog.createCenterPanel()
                                panel.setSize(panel.preferredSize)
                                repeat(3) { layoutTree(panel) }
                                descendants(panel).firstOrNull { it.name == "summary-reader-scroll" }?.let {
                                    heights[identity] =
                                        it.height to panel.height
                                }
                                viewers[identity] = descendants(panel).mapNotNull { it.name } +
                                    descendants(panel).filterIsInstance<DiffFileEditor>().map { "diff:${it.file.path}" }
                            } finally {
                                dialog.close(0)
                            }
                        }
                    },
                )
                val row = descendants(canvas).single { it.name == "summary:$identity" } as Container
                val area = descendants(row).filterIsInstance<WrappedSummaryText>().single()
                area.dispatchEvent(MouseEvent(area, MouseEvent.MOUSE_CLICKED, 0, 0, 5, 5, 1, false, MouseEvent.BUTTON1))
                PlatformTestUtil.waitWithEventsDispatching("Open summary reader", { identity in viewers }, 5)
            }
            val file = viewers.getValue("file:src/a.kt")
            assertTrue("The summary stays on top", "summary-reader-scroll" in file)
            assertTrue(
                "The viewer leaves the summary room to be read: ${heights["file:src/a.kt"]}",
                heights.getValue("file:src/a.kt").first >= 120,
            )
            assertTrue("The diff is shown beneath it, in the same window", "diff:src/a.kt" in file && "summary-reader-source" in file)
            assertFalse("A folder has no single diff to show", viewers.getValue("directory:src").any { it.startsWith("diff:") })
        } finally {
            UiInterceptors.clear()
            canvas.dispose()
        }
    }

    fun testDoubleClickAndContextMenusNavigateInDiffAndCodeReviews() {
        for (vocabulary in listOf(ReviewVocabulary.DIFF, ReviewVocabulary.CODE)) {
            val sources = if (vocabulary == ReviewVocabulary.DIFF) files.map { it.copy(before = "old\n", after = "new\n") } else files
            val tree = buildSummaryTree(sources)
            val opened = mutableListOf<String>()
            val whole = mutableListOf<String>()
            val folders = mutableListOf<List<PatchSource>>()
            val summaries = ReviewSummaries(tree, tree.nodes.associate { it.id to "Summary of ${it.identity}." })
            val canvas =
                NoteCanvas(
                    {},
                    {},
                    vocabulary = vocabulary,
                    summaryActions =
                        SummaryCanvasActions(
                            openNode = { opened += it.identity },
                            openWholeFile = { whole += it.path },
                            openDirectoryDiff = if (vocabulary == ReviewVocabulary.DIFF) ({ folders += it }) else null,
                        ),
                ).apply {
                    setSize(1600, 900)
                    summariesView.mode = ReviewSummariesMode.SPLIT
                    summariesView.showDirectorySummaries = true
                }
            var dialogOpened = false
            val interception = Disposer.newDisposable()
            UiInterceptors.registerPossible(
                interception,
                object : UiInterceptors.UiInterceptor<SummaryTextDialog>(SummaryTextDialog::class.java) {
                    override fun doIntercept(dialog: SummaryTextDialog) {
                        dialogOpened = true
                        dialog.close(0)
                    }
                },
            )
            try {
                canvas.showNotes(CanvasState(emptyList(), summaries = SummariesCard(summaries, false, true)))
                layoutTree(canvas)
                val row = descendants(canvas).single { it.name == "summary:file:src/a.kt" } as Container
                val area = descendants(row).filterIsInstance<WrappedSummaryText>().single()
                for (clicks in 1..2) {
                    area.dispatchEvent(
                        MouseEvent(
                            area,
                            MouseEvent.MOUSE_CLICKED,
                            0,
                            0,
                            5,
                            5,
                            clicks,
                            false,
                            MouseEvent.BUTTON1,
                        ),
                    )
                }
                assertEquals(listOf("file:src/a.kt"), opened)
                PlatformTestUtil.waitForAlarm(650)
                assertFalse("Double-click cancels the reader", dialogOpened)
                val menu = selectionMenu(area)!!
                val items = menu.components.filterIsInstance<JMenuItem>()
                items.single { it.text == if (vocabulary == ReviewVocabulary.DIFF) "Open diff" else "Open file" }.doClick()
                assertEquals(2, opened.size)
                if (vocabulary == ReviewVocabulary.DIFF) {
                    items.single { it.text == "Open file" }.doClick()
                    assertEquals(listOf("src/a.kt"), whole)
                }
                if (vocabulary == ReviewVocabulary.DIFF) {
                    val folderRow = descendants(canvas).single { it.name == "summary:directory:src" } as Container
                    val folderText = descendants(folderRow).filterIsInstance<WrappedSummaryText>().single()
                    for (clicks in 1..2) {
                        folderText.dispatchEvent(
                            MouseEvent(
                                folderText,
                                MouseEvent.MOUSE_CLICKED,
                                0,
                                0,
                                5,
                                5,
                                clicks,
                                false,
                                MouseEvent.BUTTON1,
                            ),
                        )
                    }
                    assertEquals(setOf("src/a.kt", "src/nested/b.kt"), folders.single().map { it.path }.toSet())
                }
            } finally {
                Disposer.dispose(interception)
                UiInterceptors.clear()
                canvas.dispose()
            }
        }
    }

    fun testTreeKeepsItsFullHeightWhenSummariesScrollToTheBottom() {
        for (wrap in listOf(false, true)) {
            val tree = buildSummaryTree((1..80).map { file("src/pkg${it % 7}/longFileName$it.kt") })
            val summaries = ReviewSummaries(tree, tree.nodes.associate { it.id to "Important summary words. ".repeat(12) })
            val canvas =
                NoteCanvas({}, {}).apply {
                    setSize(1600, 900)
                    summariesView.mode = ReviewSummariesMode.SPLIT
                    summariesView.softWrap = wrap
                    summariesView.selectLevel(ChangeSummariesViewState.branchLevels(tree), tree)
                }

            fun named(name: String) = descendants(canvas).single { it.name == name } as JComponent
            try {
                canvas.showNotes(CanvasState(emptyList(), summaries = SummariesCard(summaries, false, true)))
                repeat(5) { layoutTree(canvas) }
                val left = named("summary-split-tree-scroll") as JScrollPane
                val right = named("summary-split-summary-scroll") as JScrollPane
                assertTrue("the rows outgrow the viewport", right.viewport.view.height > right.viewport.height)
                right.verticalScrollBar.value = right.verticalScrollBar.maximum
                repeat(5) { layoutTree(canvas) }
                assertEquals("wrap=$wrap: the tree is as tall as the summaries", right.viewport.view.height, left.viewport.view.height)
                assertEquals(right.viewport.viewPosition.y, left.viewport.viewPosition.y)
                val row = descendants(named("summary-split-tree")).filter { it.name?.startsWith("summary-tree:") == true }.maxBy { it.y }
                assertTrue(
                    "wrap=$wrap: the last file is visible beside its summary",
                    row.y >= left.viewport.viewRect.y && row.y + row.height <= left.viewport.viewRect.let { it.y + it.height },
                )
            } finally {
                canvas.dispose()
            }
        }
    }

    private fun descendants(component: Container): List<Component> =
        component.components.flatMap {
            listOf(it) + if (it is Container) descendants(it) else emptyList()
        }

    fun testOpenFolderWithOneFileLeavesItsSummaryToTheFile() {
        val tree = buildSummaryTree(files)
        val summaries = ReviewSummaries(tree, tree.nodes.associate { it.id to "Summary of ${it.identity}." })
        val canvas =
            NoteCanvas({}, {}).apply {
                setSize(1600, 900)
                summariesView.mode = ReviewSummariesMode.SPLIT
                summariesView.showDirectorySummaries = true
            }

        fun named(name: String) = descendants(canvas).single { it.name == name } as JComponent

        fun text(identity: String) = descendants(named("summary:$identity")).filterIsInstance<WrappedSummaryText>().singleOrNull()?.text

        fun show() {
            canvas.showNotes(CanvasState(emptyList(), summaries = SummariesCard(summaries, false, true)))
            repeat(4) { layoutTree(canvas) }
        }
        try {
            canvas.summariesView.expanded += listOf("root", "directory:src", "directory:src/nested")
            show()
            assertNull("the file row below already says it", text("directory:src/nested"))
            assertEquals("Summary of file:src/nested/b.kt.", text("file:src/nested/b.kt"))
            assertEquals("folders with several entries keep their summary", "Summary of directory:src.", text("directory:src"))
            assertEquals(named("summary-tree:directory:src/nested").height, named("summary:directory:src/nested").height)

            canvas.summariesView.expanded -= "directory:src/nested"
            show()
            assertEquals("a folded folder shows its summary", "Summary of directory:src/nested.", text("directory:src/nested"))
        } finally {
            canvas.dispose()
        }
    }

    fun testSplitIsDefaultAndFirstInSummariesModeSelector() {
        val tree = buildSummaryTree(files)
        val summaries = ReviewSummaries(tree, tree.nodes.associate { it.id to "Summary of ${it.identity}." })
        for (vocabulary in listOf(ReviewVocabulary.DIFF, ReviewVocabulary.CODE)) {
            val canvas = NoteCanvas({}, {}, vocabulary = vocabulary).apply { setSize(1600, 900) }
            try {
                canvas.showNotes(CanvasState(emptyList(), summaries = SummariesCard(summaries, false, true)))
                layoutTree(canvas)
                assertEquals(ReviewSummariesMode.SPLIT, canvas.summariesView.mode)
                assertTrue(descendants(canvas).any { it.name == "summary-split-panels" })
                val selector = descendants(canvas).filterIsInstance<JComboBox<*>>().single { it.name == "summaries-mode" }
                assertEquals(ReviewSummariesMode.SPLIT, selector.getItemAt(0))
                assertEquals(0, selector.selectedIndex)
                assertEquals(ReviewSummariesMode.SPLIT, selector.selectedItem)
            } finally {
                canvas.dispose()
            }
        }
    }

    fun testSplitRowsKeepConfiguredVerticalGapBetweenRows() {
        val tree = buildSummaryTree(files)
        val long = "A summary that wraps across multiple lines when soft wrap is enabled. ".repeat(6)
        val summaries =
            ReviewSummaries(
                tree,
                tree.nodes.associate {
                    it.id to
                        if (it.path == "src/a.kt") long else "Summary of ${it.identity}."
                },
            )
        for (wrap in listOf(false, true)) {
            val canvas =
                NoteCanvas({}, {}).apply {
                    setSize(1600, 900)
                    summariesView.mode = ReviewSummariesMode.SPLIT
                    summariesView.softWrap = wrap
                }

            fun named(name: String) = descendants(canvas).single { it.name == name } as JComponent
            try {
                canvas.showNotes(CanvasState(emptyList(), summaries = SummariesCard(summaries, false, true)))
                repeat(4) { layoutTree(canvas) }
                val expectedGap = zoomScaled(ChangeSummarySplitPanel.ROW_GAP, 1.0)
                val treeColumn = named("summary-split-tree")
                val summaryColumn = named("summary-split-summaries")
                val treeRows = treeColumn.components.toList()
                val summaryRows = summaryColumn.components.toList()
                assertTrue(treeRows.size > 1)
                assertEquals(treeRows.size, summaryRows.size)
                for (rows in listOf(treeRows, summaryRows)) {
                    for ((prev, next) in rows.zipWithNext()) {
                        assertEquals("wrap=$wrap gap between ${prev.name} and ${next.name}", expectedGap, next.y - (prev.y + prev.height))
                    }
                }
                val lastTree = treeRows.last()
                val lastSummary = summaryRows.last()
                assertEquals("wrap=$wrap column preferred heights", treeColumn.preferredSize.height, summaryColumn.preferredSize.height)
                assertEquals("wrap=$wrap last row bottoms match", lastTree.y + lastTree.height, lastSummary.y + lastSummary.height)
                assertEquals(
                    "wrap=$wrap tree bottom vs preferred",
                    lastTree.y + lastTree.height + treeColumn.insets.bottom,
                    treeColumn.preferredSize.height,
                )
                assertEquals(
                    "wrap=$wrap summary bottom vs preferred",
                    lastSummary.y + lastSummary.height + summaryColumn.insets.bottom,
                    summaryColumn.preferredSize.height,
                )
            } finally {
                canvas.dispose()
            }
        }
    }

    fun testDirectorySummariesHiddenByDefaultAndToggledGlobally() {
        val tree = buildSummaryTree(files)
        val summaries = ReviewSummaries(tree, tree.nodes.associate { it.id to "Summary of ${it.identity}." })
        val canvas =
            NoteCanvas({}, {}).apply {
                setSize(1600, 900)
                summariesView.mode = ReviewSummariesMode.SPLIT
            }

        fun named(name: String) = descendants(canvas).single { it.name == name } as JComponent

        fun toggle() = named("summaries-show-directories") as JCheckBox

        fun text(identity: String) = descendants(named("summary:$identity")).filterIsInstance<WrappedSummaryText>().singleOrNull()?.text

        fun layout() = repeat(4) { layoutTree(canvas) }
        try {
            canvas.summariesView.expanded += listOf("root", "directory:src", "directory:src/nested")
            canvas.showNotes(CanvasState(emptyList(), summaries = SummariesCard(summaries, false, true)))
            layout()
            assertFalse(canvas.summariesView.showDirectorySummaries)
            assertFalse(toggle().isSelected)
            assertEquals("Summary of root.", text("root"))
            assertEquals("Summary of file:src/a.kt.", text("file:src/a.kt"))
            assertEquals("Summary of file:src/nested/b.kt.", text("file:src/nested/b.kt"))
            assertEquals("Summary of file:docs/readme.md.", text("file:docs/readme.md"))
            assertNull("directory summaries are hidden by default", text("directory:src"))
            assertNull(text("directory:src/nested"))
            for (identity in listOf("root", "directory:src", "file:src/a.kt", "directory:src/nested")) {
                assertEquals(named("summary-tree:$identity").height, named("summary:$identity").height)
            }

            toggle().doClick()
            layout()
            assertTrue(canvas.summariesView.showDirectorySummaries)
            assertTrue(canvas.summariesView.fork().showDirectorySummaries)
            assertTrue(toggle().isSelected)
            assertEquals("Summary of directory:src.", text("directory:src"))
            assertTrue(descendants(canvas).none { it.name?.startsWith("summary-dir-toggle:") == true })

            toggle().doClick()
            layout()
            assertFalse(canvas.summariesView.showDirectorySummaries)
            assertFalse(canvas.summariesView.fork().showDirectorySummaries)
            assertNull(text("directory:src"))
            assertTrue(descendants(canvas).any { it.name == "summary-dir-toggle:directory:src" })
        } finally {
            canvas.dispose()
        }
    }

    fun testDirectorySummaryIconTogglesSingleDirectorySummary() {
        val tree = buildSummaryTree(files)
        val summaries = ReviewSummaries(tree, tree.nodes.associate { it.id to "Summary of ${it.identity}." })
        val canvas =
            NoteCanvas({}, {}).apply {
                setSize(1600, 900)
                summariesView.mode = ReviewSummariesMode.SPLIT
            }

        fun named(name: String) = descendants(canvas).single { it.name == name } as JComponent

        fun dirToggle(identity: String) = named("summary-dir-toggle:$identity") as JToggleButton

        fun text(identity: String) = descendants(named("summary:$identity")).filterIsInstance<WrappedSummaryText>().singleOrNull()?.text

        fun layout() = repeat(4) { layoutTree(canvas) }
        try {
            canvas.summariesView.expanded += listOf("root", "directory:src", "directory:src/nested")
            canvas.showNotes(CanvasState(emptyList(), summaries = SummariesCard(summaries, false, true)))
            layout()
            assertTrue(descendants(canvas).none { it.name == "summary-dir-toggle:root" })
            assertTrue(descendants(canvas).none { it.name == "summary-dir-toggle:file:src/a.kt" })
            val srcToggle = dirToggle("directory:src")
            val nestedToggle = dirToggle("directory:src/nested")
            assertEquals("S", srcToggle.text)
            assertFalse(srcToggle.isSelected)
            assertFalse(nestedToggle.isSelected)
            assertNull(text("directory:src"))
            assertNull(text("directory:src/nested"))

            srcToggle.doClick()
            layout()
            assertTrue("directory:src" in canvas.summariesView.shownDirectorySummaries)
            assertTrue("directory:src" in canvas.summariesView.fork().shownDirectorySummaries)
            assertTrue("clicking S does not fold the directory", "directory:src" in canvas.summariesView.expanded)
            assertTrue(dirToggle("directory:src").isSelected)
            assertEquals("Summary of directory:src.", text("directory:src"))
            assertNull("other directories stay hidden", text("directory:src/nested"))

            dirToggle("directory:src").doClick()
            layout()
            assertFalse("directory:src" in canvas.summariesView.shownDirectorySummaries)
            assertFalse(dirToggle("directory:src").isSelected)
            assertNull(text("directory:src"))

            dirToggle("directory:src/nested").doClick()
            layout()
            assertTrue(dirToggle("directory:src/nested").isSelected)
            assertEquals(
                "explicit S toggle shows even a single-file directory summary",
                "Summary of directory:src/nested.",
                text("directory:src/nested"),
            )
        } finally {
            canvas.dispose()
        }
    }

    private fun layoutTree(component: Container) {
        component.doLayout()
        component.components.filterIsInstance<Container>().forEach(::layoutTree)
    }
}
