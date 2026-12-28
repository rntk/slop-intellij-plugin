package dev.insight.diff

import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.util.ui.UIUtil
import dev.insight.agent.SourceSide
import dev.insight.canvas.relayout
import dev.insight.model.ReviewFile
import dev.insight.model.SummaryKind
import dev.insight.review.CanvasTabKey
import dev.insight.review.LineTrace
import dev.insight.review.ReviewNote
import dev.insight.review.ReviewSourceBlock
import dev.insight.review.ReviewSourceRange
import dev.insight.review.ReviewSummaries
import dev.insight.review.ReviewSummariesMode
import dev.insight.review.ReviewSymbol
import dev.insight.review.ReviewSymbolEvidence
import dev.insight.review.ReviewSymbolLinks
import dev.insight.review.ReviewTopics
import dev.insight.review.Summary
import dev.insight.review.SummarySegment
import dev.insight.review.SummarySource
import dev.insight.review.buildSummaryTree
import dev.insight.review.summarize
import dev.insight.review.ui.CanvasState
import dev.insight.review.ui.ChangeFlowDiagram
import dev.insight.review.ui.ChangeSummariesPanel
import dev.insight.review.ui.ChangeSummariesViewState
import dev.insight.review.ui.ChangeSummaryDocumentPanel
import dev.insight.review.ui.ChangeSummaryHierarchyPanel
import dev.insight.review.ui.ChangeTopicHierarchyPanel
import dev.insight.review.ui.ChangeTopicsMode
import dev.insight.review.ui.ChangeTopicsPanel
import dev.insight.review.ui.DiffSourceEditor
import dev.insight.review.ui.DiffSymbolDiagram
import dev.insight.review.ui.DocumentColumnsPanel
import dev.insight.review.ui.FileViewCard
import dev.insight.review.ui.NoteCanvas
import dev.insight.review.ui.PatchView
import dev.insight.review.ui.SourceCanvasActions
import dev.insight.review.ui.SummariesCard
import dev.insight.review.ui.SummaryCanvasActions
import dev.insight.review.ui.TopicsCard
import dev.insight.review.ui.WrappedSummaryText
import dev.insight.review.ui.clickAt
import dev.insight.review.ui.isFolderBranch
import dev.insight.review.ui.leavePointer
import dev.insight.review.ui.movePointer
import dev.insight.review.ui.selectTopicsMode
import dev.insight.review.ui.selectionMenu
import dev.insight.testing.descendants
import java.awt.Component
import java.awt.Container
import java.awt.Point
import java.awt.event.FocusEvent
import java.awt.event.InputEvent
import java.awt.event.MouseEvent
import java.awt.event.MouseWheelEvent
import java.awt.geom.Point2D
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JScrollPane
import javax.swing.SwingUtilities

class NoteCanvasTest : BasePlatformTestCase() {
    private val note = ReviewNote(listOf("src/a.kt"), "A short explanation.")

    fun testFileViewRestoresHorizontalScrollAfterDeferredRebuilds() {
        val file = ReviewFile("src/a.kt", "/repo/src/a.kt", null, "modified", "@@ -1 +1 @@\n-old\n+new\n", "1")
        val files = listOf(file)
        val summaries = ReviewSummaries(buildSummaryTree(files))
        val fileView = FileViewCard(file, null, "Wide content ".repeat(200), ReviewTopics(files), summaries, canRun = false)
        var visible = true
        val canvas =
            NoteCanvas({}, {}).apply {
                setSize(1200, 800)
                isPageVisible = { it != CanvasTabKey.FileView || visible }
            }

        fun fileScroll() =
            descendants(canvas).filterIsInstance<JScrollPane>().single {
                (it.viewport.view as? Container)?.let(::descendants)?.any { child -> child.name == "file-view-status" } == true
            }

        fun layoutCanvas() {
            relayout(canvas)
            UIUtil.dispatchAllInvocationEvents()
        }
        try {
            val state = CanvasState(fileView = fileView)
            canvas.showNotes(state)
            layoutCanvas()
            fileScroll().horizontalScrollBar.value = 180
            assertEquals(180, fileScroll().viewport.viewPosition.x)

            visible = false
            repeat(2) {
                canvas.showNotes(state)
                layoutCanvas()
                assertTrue(descendants(canvas).none { it.name == "file-view-status" })
            }

            visible = true
            canvas.selectPage(CanvasTabKey.FileView)
            layoutCanvas()
            assertEquals(180, fileScroll().viewport.viewPosition.x)
        } finally {
            canvas.dispose()
        }
    }

    fun testDiffCardsKeepABoundedNumberOfLiveViewersAndBuildHiddenPagesOnDemand() {
        val files =
            (1..12).map { index ->
                ReviewFile("src/f$index.kt", "/repo/src/f$index.kt", null, "modified", "@@ -1 +1 @@\n-old$index\n+new$index\n", "1")
            }
        val cards = DiffCanvasCards({})
        val canvas = NoteCanvas({}, {}, extension = cards).apply { setSize(1200, 800) }
        try {
            canvas.isPageVisible = { false }
            canvas.showNotes(cards, DiffCanvasContent(diffs = files))
            assertTrue("Hidden diff pages build no viewer", descendants(canvas).none { it is DiffFileEditor })

            canvas.isPageVisible = { true }
            canvas.showNotes(cards, DiffCanvasContent(diffs = files.reversed()))
            val live = descendants(canvas).filterIsInstance<DiffFileEditor>()
            assertTrue("At most 8 live viewers, got ${live.size}", live.size in 1..8)
            assertTrue(live.none { it.isDisposed })
        } finally {
            Disposer.dispose(canvas)
        }
    }

    fun testPartialCardUpdatesPreserveMetricsAndTheirScopeInputs() {
        val files =
            listOf("src/a.kt", "other/b.kt").map { path ->
                ReviewFile(path, "/repo/$path", null, "modified", "@@ -1 +1 @@\n-oldWord\n+newWord\n", "1")
            }
        val summaries = ReviewSummaries(buildSummaryTree(files))
        val topics = ReviewTopics(files).assign(files.first().path, "Product>Feature")
        val summaryCard = SummariesCard(summaries, running = false, canRun = false)
        val topicCard = TopicsCard(topics, summaries, canRun = false)
        val fileCard = FileViewCard(files.first(), null, null, topics, summaries, canRun = false)
        val model = DiffWordsModel().apply { updateFiles(files) }
        val words = wordChanges(files)
        model.setWordCount(files, model.scope, words)
        val cards = DiffCanvasCards({})
        val canvas = NoteCanvas({}, {}, extension = cards).apply { setSize(1200, 800) }
        try {
            canvas.showNotes(
                cards,
                DiffCanvasContent(
                    wordPages = mapOf(CanvasTabKey.WordChanges to model.page(DiffWordView.CHANGES)),
                    wordFiles = files,
                    semantic = SemanticResult.Counting,
                    metricPages = setOf(CanvasTabKey.MetricPage.METRICS),
                ),
                CanvasState(notes = listOf(note)),
            )
            canvas.focusCard(CanvasTabKey.WordChanges)
            val chart = descendants(canvas).filterIsInstance<WordChangeChart>().single()

            fun assertRetained() {
                assertSame(chart, descendants(canvas).filterIsInstance<WordChangeChart>().single())
                assertEquals("Word changes", canvas.tabs.getTitleAt(canvas.tabs.selectedIndex))
                assertTrue(descendants(canvas).any { it.name == "semantic-counting" })
                assertTrue((0 until canvas.tabs.tabCount).any { canvas.tabs.getTitleAt(it) == "Note · a.kt" })
            }
            // Exercise mount, in-place update and removal for every partial-update entry point.
            canvas.updateTopics(topicCard)
            assertRetained()
            canvas.updateTopics(topicCard.copy(canRun = true))
            assertRetained()
            canvas.updateTopics(null)
            assertRetained()
            canvas.updateSummaries(summaryCard)
            assertRetained()
            canvas.updateSummaries(summaryCard.copy(canRun = true))
            assertRetained()
            canvas.updateSummaries(null)
            assertRetained()
            canvas.updateFileView(fileCard)
            assertRetained()
            canvas.updateFileView(fileCard.copy(error = "Analysis failed."))
            assertRetained()
            canvas.updateFileView(null)
            assertRetained()

            // The charts' backing files must survive too, so scope selection still counts the intended file.
            val scoped = wordChanges(files.take(1))
            model.selectScope(model.scopes.single { it.path == files.first().path })
            model.setWordCount(files, model.scope, scoped)
            canvas.showNotes(
                cards,
                DiffCanvasContent(
                    wordPages = mapOf(CanvasTabKey.WordChanges to model.page(DiffWordView.CHANGES)),
                    wordFiles = files,
                    semantic = SemanticResult.Counting,
                    metricPages = setOf(CanvasTabKey.MetricPage.METRICS),
                ),
                CanvasState(notes = listOf(note)),
            )
            assertEquals(scoped, descendants(canvas).filterIsInstance<WordChangeChart>().single().changes)
            canvas.updateSummaries(summaryCard)
            assertEquals(scoped, descendants(canvas).filterIsInstance<WordChangeChart>().single().changes)
            canvas.showNotes(cards, DiffCanvasContent(), CanvasState(notes = listOf(note)))
            assertEquals(1, canvas.tabs.tabCount)
            assertTrue(descendants(canvas).none { it is WordChangeChart || it is DiffOverviewChart || it.name == "semantic-counting" })
        } finally {
            Disposer.dispose(canvas)
        }
    }

    fun testOpeningAndClosingSummarySearchTabsPreservesMetricCards() {
        val files = listOf(ReviewFile("src/a.kt", "/repo/src/a.kt", null, "modified", "@@ -1 +1 @@\n-oldWord\n+newWord\n", "1"))
        val tree = buildSummaryTree(files)
        val summaries = ReviewSummaries(tree).summarize(tree.nodes.associate { it.id to "Updates important behavior." })
        val model = DiffWordsModel().apply { updateFiles(files) }
        val words = wordChanges(files)
        model.setWordCount(files, model.scope, words)
        val cards = DiffCanvasCards({})
        val canvas =
            NoteCanvas({}, {}, summaryActions = SummaryCanvasActions(), extension = cards).apply {
                setSize(1600, 900)
                summariesView.mode = ReviewSummariesMode.OUTLINE
            }
        try {
            canvas.showNotes(
                cards,
                DiffCanvasContent(
                    wordPages = mapOf(CanvasTabKey.WordChanges to model.page(DiffWordView.CHANGES)),
                    wordFiles = files,
                    semantic = SemanticResult.Counting,
                    metricPages = setOf(CanvasTabKey.MetricPage.METRICS),
                ),
                CanvasState(summaries = SummariesCard(summaries, false, true)),
            )
            canvas.focusCard(CanvasTabKey.SummarySplit)
            relayout(canvas)
            val chart = descendants(canvas).filterIsInstance<WordChangeChart>().single()
            val row = descendants(canvas).single { it.name == "summary:root" } as Container
            val area = descendants(row).filterIsInstance<javax.swing.text.JTextComponent>().first()
            area.select(0, "Updates".length)
            selectionMenu(area)!!
                .components
                .filterIsInstance<javax.swing.JMenuItem>()
                .single { it.name == "search-tab" }
                .doClick()
            assertEquals(4, canvas.tabs.tabCount)
            assertTrue(canvas.tabs.getTitleAt(canvas.tabs.selectedIndex).startsWith("Search"))
            assertSame(chart, descendants(canvas).filterIsInstance<WordChangeChart>().single())
            assertTrue(descendants(canvas).any { it.name == "semantic-counting" })
            (descendants(canvas).single { it.name == "close-search-tab" } as com.intellij.ui.InplaceButton).doClick()
            assertEquals(3, canvas.tabs.tabCount)
            assertSame(chart, descendants(canvas).filterIsInstance<WordChangeChart>().single())
            assertTrue(descendants(canvas).any { it.name == "semantic-counting" })
            assertEquals(words, descendants(canvas).filterIsInstance<WordChangeChart>().single().changes)
        } finally {
            Disposer.dispose(canvas)
        }
    }

    fun testSummaryWordSizesUseChildFrequenciesInEveryView() =
        ReviewSummariesMode.entries
            .filter {
                it != ReviewSummariesMode.DIFF &&
                    it != ReviewSummariesMode.TREE
            }.forEach { mode ->
                val tree =
                    buildSummaryTree(
                        listOf("a.kt", "b.kt").map { path ->
                            ReviewFile(path, "/repo/$path", null, "modified", "@@ -1,2 +1,2 @@\n-token token token\n+cache\n", "1")
                        },
                    )
                val summary = "Token cache and new; Token."
                val leafSummary = "token TOKEN token cache " + "and ".repeat(50)
                val summaries =
                    ReviewSummaries(
                        tree,
                        mapOf(
                            0 to summary,
                            tree.root.children[0] to leafSummary,
                            tree.root.children[1] to "Token and",
                        ),
                    )
                val canvas =
                    NoteCanvas({}, {}).apply {
                        setSize(1600, 900)
                        summariesView.mode = mode
                    }

                fun area(): WrappedSummaryText {
                    if (mode == ReviewSummariesMode.DOCUMENT) {
                        relayout(canvas)
                        descendants(canvas).filterIsInstance<ChangeSummaryDocumentPanel>().single().focusItem("root")
                    }
                    return descendants(canvas).filterIsInstance<WrappedSummaryText>().single { it.text == summary }
                }

                fun size(word: String): Int =
                    area().let {
                        it.styledDocument.getFont(it.styledDocument.getCharacterElement(it.text.indexOf(word)).attributes).size
                    }

                fun cloud() = descendants(canvas).single { it.name == "summaries-tags-cloud" } as javax.swing.JCheckBox
                try {
                    canvas.showNotes(CanvasState(emptyList(), summaries = SummariesCard(summaries, running = false, canRun = true)))
                    relayout(canvas)
                    if (mode == ReviewSummariesMode.HIERARCHY) {
                        val toggle = descendants(canvas).single { it.name == "toggle:root" }
                        toggle.dispatchEvent(MouseEvent(toggle, MouseEvent.MOUSE_ENTERED, 0, 0, 5, 5, 0, false))
                        toggle.dispatchEvent(MouseEvent(toggle, MouseEvent.MOUSE_CLICKED, 0, 0, 5, 5, 1, false, MouseEvent.BUTTON1))
                        relayout(canvas)
                    }
                    if (mode == ReviewSummariesMode.DOCUMENT) {
                        descendants(canvas).filterIsInstance<ChangeSummaryDocumentPanel>().single().focusItem("root")
                    }
                    assertEquals(summary, area().text)
                    assertFalse("$mode starts with normal text", cloud().isSelected)
                    assertEquals(size("Token"), size("cache"))
                    assertEquals(size("Token"), size("new"))
                    val expanded = canvas.summariesView.expanded.toSet()
                    val selected = canvas.summariesView.selected
                    cloud().doClick()
                    relayout(canvas)
                    assertTrue(cloud().isSelected)
                    assertTrue(canvas.summariesView.tagsCloud)
                    assertEquals(expanded, canvas.summariesView.expanded)
                    assertEquals(selected, canvas.summariesView.selected)
                    assertTrue("$mode enlarges frequently repeated words", size("Token") > size("cache"))
                    assertTrue("$mode leaves unsupported words at their base size", size("cache") > size("new"))
                    val document = area().styledDocument
                    assertEquals(
                        size("Token"),
                        document.getFont(document.getCharacterElement(summary.lastIndexOf("Token")).attributes).size,
                    )
                    area().select(summary.indexOf("cache"), summary.indexOf("cache") + 5)
                    assertEquals("cache", area().selectedText)
                    assertWordFitsOnOneLine(area(), "Token")
                    assertWordFitsOnOneLine(area(), "cache")
                    // A leaf sizes words from its own source.
                    if (mode != ReviewSummariesMode.HIERARCHY) {
                        if (mode == ReviewSummariesMode.DOCUMENT) {
                            // The Document shows a file's summary in the margin once the file is focused.
                            val panel = descendants(canvas).filterIsInstance<ChangeSummaryDocumentPanel>().single()
                            val path = tree.nodes.single { it.id == tree.root.children[0] }.path
                            panel.focusFile((0 until panel.sectionCount).first { panel.sectionPath(it) == path })
                        }
                        val leaf = descendants(canvas).filterIsInstance<WrappedSummaryText>().first { it.text == leafSummary }
                        val leafToken =
                            leaf.styledDocument
                                .getFont(
                                    leaf.styledDocument.getCharacterElement(leaf.text.indexOf("token")).attributes,
                                ).size
                        val leafCache =
                            leaf.styledDocument
                                .getFont(
                                    leaf.styledDocument.getCharacterElement(leaf.text.indexOf("cache")).attributes,
                                ).size
                        assertTrue(leafToken > leafCache)
                        assertTrue(leafCache > leaf.font.size)
                    }
                    assertTrue(canvas.summariesView.fork().tagsCloud)
                    cloud().doClick()
                    relayout(canvas)
                    assertFalse(cloud().isSelected)
                    assertFalse(canvas.summariesView.tagsCloud)
                    assertFalse(canvas.summariesView.fork().tagsCloud)
                    assertEquals(size("Token"), size("cache"))
                    assertEquals(size("Token"), size("new"))
                    assertEquals(summary, area().text)
                    assertEquals(expanded, canvas.summariesView.expanded)
                    assertEquals(selected, canvas.summariesView.selected)
                } finally {
                    canvas.dispose()
                }
            }

    fun testTabsKeepSelectionAcrossUpdatesAndFocusSelectsTheRequestedBlock() {
        val other = ReviewNote(listOf("src/b.kt"), "Other note")
        val canvas = canvas()
        try {
            canvas.showNotes(CanvasState(listOf(note, other)))
            assertEquals(2, canvas.tabs.tabCount)
            canvas.focusNote(other)
            assertEquals(1, canvas.tabs.selectedIndex)
            canvas.showNotes(CanvasState(listOf(note.copy(text = "Updated"), other)))
            assertEquals(1, canvas.tabs.selectedIndex)
            canvas.focusNote(note)
            assertEquals(0, canvas.tabs.selectedIndex)
            canvas.showNotes(CanvasState(listOf(other)))
            assertEquals(1, canvas.tabs.tabCount)
            assertEquals("Note · b.kt", canvas.tabs.getTitleAt(0))
        } finally {
            canvas.dispose()
        }
    }

    fun testWideTabsScrollHorizontallyAndRefreshPreservesReadingPosition() {
        val canvas = canvas().apply { setSize(300, 300) }
        val longNote = note.copy(text = "Long explanation. ".repeat(2000))
        try {
            canvas.showNotes(CanvasState(listOf(longNote)))
            relayout(canvas)
            val page = canvas.tabs.selectedComponent as javax.swing.JScrollPane
            assertTrue(page.horizontalScrollBar.maximum > page.horizontalScrollBar.visibleAmount)
            page.horizontalScrollBar.value = 60
            val position = Point(page.viewport.viewPosition)
            canvas.showNotes(CanvasState(listOf(longNote.copy(text = longNote.text + "Updated."))))
            relayout(canvas)
            com.intellij.testFramework.PlatformTestUtil
                .dispatchAllInvocationEventsInIdeEventQueue()
            val refreshed = canvas.tabs.selectedComponent as javax.swing.JScrollPane
            assertEquals(position, refreshed.viewport.viewPosition)
        } finally {
            canvas.dispose()
        }
    }

    fun testDocumentZoomMovesTheCameraAndKeepsRailAndNotesReadable() {
        val file =
            ReviewFile(
                "src/feature.kt",
                "/repo/src/feature.kt",
                null,
                "modified",
                "@@ -1 +1 @@\n-old\n+new\n",
                "1",
            )
        val topics = ReviewTopics(listOf(file)).assign(file.path, "Product>Feature")
        val canvas =
            canvas().apply {
                setSize(1200, 700)
                topicsView.mode = ChangeTopicsMode.DOCUMENT
            }
        try {
            canvas.showNotes(
                CanvasState(emptyList(), topics = TopicsCard(topics, ReviewSummaries(buildSummaryTree(listOf(file))), canRun = false)),
            )
            relayout(canvas)

            fun document() = descendants(canvas).filterIsInstance<ChangeTopicsPanel>().single()

            fun percentage() = (descendants(canvas).first { it.name == "document-zoom-level" } as JLabel).text
            val panel = document()
            val size = panel.preferredDocumentSize()
            val rail = panel.railCardOnScreen("1:product > feature")!!
            val section = panel.sectionBounds(0)!!
            (descendants(canvas).first { it.name == "document-zoom-out" } as javax.swing.JButton).doClick()
            relayout(canvas)
            // Zooming only moves the camera: the same document, laid out once, keeps its size.
            assertSame(panel, document())
            assertEquals(size, panel.preferredDocumentSize())
            assertEquals("21%", percentage())
            // The diff scales with the zoom while the rail keeps a readable width.
            assertEquals(rail.width, panel.railCardOnScreen("1:product > feature")!!.width, 0.5)
            val sectionRight =
                panel
                    .screenOf(
                        Point2D
                            .Double(section.maxX, 0.0),
                    ).x
            val sectionLeft =
                panel
                    .screenOf(
                        Point2D
                            .Double(section.x.toDouble(), 0.0),
                    ).x
            val shownSection = sectionRight - sectionLeft
            assertEquals(section.width * dev.insight.codereview.DeepTopicsZoom.INITIAL / 1.2, shownSection, 1.0)
            (descendants(canvas).first { it.name == "document-zoom-reset" } as javax.swing.JButton).doClick()
            assertEquals("100%", percentage())
        } finally {
            canvas.dispose()
        }
    }

    fun testTopicAndSummarySearchFieldsFilterDocumentAndHierarchy() {
        val files =
            listOf("src/wallet.kt", "src/cart.kt").map { path ->
                ReviewFile(path, "/repo/$path", null, "modified", "@@ -1 +1 @@\n-old\n+new\n", "1")
            }
        val topics = ReviewTopics(files).assign(files[0].path, "Storage>Wallet").assign(files[1].path, "UI>Checkout")
        val tree = buildSummaryTree(files)
        val summaries =
            ReviewSummaries(tree).summarize(
                tree.nodes
                    .filter { it.kind == SummaryKind.FILE }
                    .associate { it.id to if (it.path == files[0].path) "Persists balances" else "Renders the basket" },
            )
        val canvas =
            canvas().apply {
                setSize(1200, 700)
                topicsView.mode = ChangeTopicsMode.DOCUMENT
            }
        try {
            canvas.showNotes(CanvasState(emptyList(), topics = TopicsCard(topics, summaries, canRun = false)))

            fun field(name: String) = descendants(canvas).single { it.name == name } as com.intellij.ui.SearchTextField

            fun document() = descendants(canvas).filterIsInstance<ChangeTopicsPanel>().single()

            fun shownFiles() = (0 until document().sectionCount).map { document().outline.files[it].path }.toSet()
            val topicField = field("topics-topic-search")
            topicField.text = "checkout"
            relayout(canvas)
            assertEquals(setOf(files[1].path), shownFiles())
            assertSame("The search field survives the rebuilt card", topicField, field("topics-topic-search"))
            field("topics-summary-search").text = "balances"
            relayout(canvas)
            assertTrue(descendants(canvas).any { it.name == "topics-no-matches" })
            topicField.text = ""
            selectTopicsMode(descendants(canvas), "Hierarchy")
            relayout(canvas)
            val hierarchy = descendants(canvas).filterIsInstance<ChangeTopicHierarchyPanel>().single()
            assertEquals(listOf(files[0].path), hierarchy.outline.files.map { it.path })
            assertEquals("balances", field("topics-summary-search").text)
            val summaryField = field("topics-summary-search")
            // Incoming review updates and rebuilding the page list must keep the topic card's own view state.
            val updated = TopicsCard(topics, summaries, canRun = true)
            canvas.updateTopics(updated)
            canvas.showNotes(CanvasState(notes = listOf(note), topics = updated))
            relayout(canvas)
            assertSame(topicField, field("topics-topic-search"))
            assertSame(summaryField, field("topics-summary-search"))
            assertEquals("balances", summaryField.text)
            assertEquals(ChangeTopicsMode.HIERARCHY, canvas.topicsView.mode)
            assertEquals(
                listOf(files[0].path),
                descendants(canvas)
                    .filterIsInstance<ChangeTopicHierarchyPanel>()
                    .single()
                    .outline.files
                    .map { it.path },
            )
        } finally {
            canvas.dispose()
        }
    }

    fun testDocumentClickFocusesTheCardsFilesAndBackReturns() {
        val files =
            (0..7).map { index ->
                ReviewFile(
                    "src/$index.kt",
                    "/repo/src/$index.kt",
                    null,
                    "modified",
                    "@@ -1 +1 @@\n" + "-old\n+new\n".repeat(80),
                    "1",
                )
            }
        val topics =
            ReviewTopics(files)
                .assign(files[0].path, "Earlier>Other")
                .assign(files[1].path, "Target>Details")
                .assign(files[2].path, "Target>Details")
        val canvas =
            NoteCanvas({}, {}).apply {
                setSize(1200, 700)
                topicsView.mode = ChangeTopicsMode.DOCUMENT
            }
        try {
            canvas.showNotes(CanvasState(emptyList(), topics = TopicsCard(topics, ReviewSummaries(buildSummaryTree(files)), false)))
            relayout(canvas)

            fun button(name: String) = descendants(canvas).single { it.name == name } as javax.swing.JButton

            fun percentage() = (descendants(canvas).single { it.name == "document-zoom-level" } as JLabel).text
            val panel = descendants(canvas).filterIsInstance<ChangeTopicsPanel>().single()
            repeat(4) { button("document-zoom-out").doClick() }
            val overview = panel.camera
            val overviewScale = percentage()
            assertFalse(button("document-back").isEnabled)
            val card = panel.railCardOnScreen("0:target")!!
            clickAt(panel, Point2D.Double(card.centerX, card.y + 4))
            assertEquals("100%", percentage())
            // The card's first file starts in view, below its sticky header.
            val first =
                panel.screenOf(
                    Point2D
                        .Double(panel.sectionBounds(1)!!.x.toDouble(), panel.sectionBounds(1)!!.y.toDouble()),
                )
            assertTrue(first.y >= 0 && first.y < panel.height / 2)
            assertTrue(first.x >= 0 && first.x < panel.width)
            assertEquals("0:target", panel.activeKey)
            assertTrue(button("document-back").isEnabled)
            button("document-back").doClick()
            assertEquals(overviewScale, percentage())
            assertEquals(overview, panel.camera)
            assertFalse(button("document-back").isEnabled)
        } finally {
            canvas.dispose()
        }
    }

    fun testDocumentZoomKeepsTheContentUnderThePointerAndStopsAtItsLimits() {
        val files =
            (0..23).map { index ->
                ReviewFile(
                    "src/$index.kt",
                    "/repo/src/$index.kt",
                    null,
                    "modified",
                    "@@ -1 +1 @@\n" + "-old\n+new\n".repeat(20 + index % 4 * 10),
                    "1",
                )
            }
        val topics = files.fold(ReviewTopics(files)) { acc, file -> acc.assign(file.path, "Product>Area ${file.path}") }
        val canvas =
            NoteCanvas({}, {}).apply {
                setSize(1200, 700)
                topicsView.mode = ChangeTopicsMode.DOCUMENT
            }
        try {
            canvas.showNotes(CanvasState(emptyList(), topics = TopicsCard(topics, ReviewSummaries(buildSummaryTree(files)), false)))
            relayout(canvas)

            fun button(name: String) = descendants(canvas).single { it.name == name } as javax.swing.JButton

            fun percentage() = (descendants(canvas).single { it.name == "document-zoom-level" } as JLabel).text
            val panel = descendants(canvas).filterIsInstance<ChangeTopicsPanel>().single()

            val pointer = Point(panel.width / 2, panel.height / 2)
            val under = panel.toDocument(pointer)
            // Zooming in, so the camera is not clamped to a document narrower than the view.
            wheel(panel, pointer, -2)
            val after = panel.toDocument(pointer)
            assertEquals(under.x, after.x, 0.5)
            assertEquals(under.y, after.y, 0.5)
            button("document-zoom-reset").doClick()
            // A single event is capped, so a flick steps instead of leaping; repeated events still reach the minimum.
            repeat(20) {
                wheel(panel, Point(5, 5), 100)
                if (it == 0) assertEquals("66%", percentage())
            }
            assertEquals("10%", percentage())
            assertFalse(button("document-zoom-out").isEnabled)
            assertTrue(panel.sectionCount > 0)
            button("document-zoom-in").doClick()
            assertEquals("12%", percentage())
        } finally {
            canvas.dispose()
        }
    }

    fun testDocumentLevelSwitchersLimitRailsAndKeepDiffsVisible() {
        val files =
            listOf("src/feature/one.kt", "src/feature/two.kt", "docs/readme.md", "src/other.kt").map { path ->
                ReviewFile(path, "/repo/$path", null, "modified", "@@ -1 +1 @@\n-old\n+new\n", "1")
            }
        val topics =
            ReviewTopics(files)
                .assign(files[0].path, "Product>Feature>One")
                .assign(files[1].path, "Product>Feature>Two")
        val summaries = ReviewSummaries(buildSummaryTree(files))
        val canvas =
            canvas().apply {
                setSize(1600, 700)
                summariesView.mode = ReviewSummariesMode.DOCUMENT
                topicsView.mode = ChangeTopicsMode.DOCUMENT
            }
        try {
            canvas.showNotes(
                CanvasState(
                    emptyList(),
                    topics = TopicsCard(topics, summaries, canRun = false),
                    summaries = SummariesCard(summaries, running = false, canRun = false),
                ),
            )

            fun topicLevel() = descendants(canvas).single { it.name == "topic-level-selector" } as javax.swing.JComboBox<*>

            fun topicPanel() = descendants(canvas).filterIsInstance<ChangeTopicsPanel>().single()

            fun folderPanel() = descendants(canvas).filterIsInstance<ChangeSummaryDocumentPanel>().single()

            fun summaryLevel(value: Int) {
                (descendants(canvas).single { it.name == "summary-level-selector" } as javax.swing.JComboBox<*>).selectedItem = value
            }
            topicLevel().selectedItem = "Files"
            relayout(canvas)
            val topicWidth = topicPanel().preferredDocumentSize().width
            val folderWidth = folderPanel().preferredDocumentSize().width
            topicLevel().selectedIndex = 0
            summaryLevel(1)
            relayout(canvas)
            assertEquals(0, topicLevel().selectedIndex)
            assertEquals(1, canvas.summariesView.shownLevel(summaries.tree))
            assertEquals(setOf("0:product", "pending"), topicPanel().railKeys.toSet())
            assertEquals(setOf("root", "directory:docs", "directory:src"), folderPanel().railKeys.toSet())
            assertTrue(topicPanel().preferredDocumentSize().width < topicWidth)
            assertTrue(folderPanel().preferredDocumentSize().width < folderWidth)
            for (panel in listOf(topicPanel(), folderPanel())) {
                assertEquals(files.size, panel.sectionCount)
                assertTrue((0 until panel.sectionCount).all { panel.sectionView(it) is PatchView })
            }
            topicLevel().selectedItem = "Files"
            summaryLevel(ChangeSummariesViewState.branchLevels(summaries.tree))
            relayout(canvas)
            assertEquals(topicWidth, topicPanel().preferredDocumentSize().width)
            assertEquals(folderWidth, folderPanel().preferredDocumentSize().width)
        } finally {
            canvas.dispose()
        }
    }

    fun testDocumentCardsExpandForLongLabelsAndSummaryWords() {
        val label = "AuthenticationSynchronizationPipelineCoordinatorRegistry"
        val longWord = label.repeat(3)
        val file =
            ReviewFile(
                "src/feature.kt",
                "/repo/src/feature.kt",
                null,
                "modified",
                "@@ -1 +1 @@\n-old\n+new\n",
                "1",
            )
        val topics = ReviewTopics(listOf(file)).assign(file.path, "Product>$label")
        val tree = buildSummaryTree(listOf(file))
        val summaries = ReviewSummaries(tree).summarize(mapOf(tree.nodes.single { it.path == file.path }.id to longWord))
        val canvas =
            canvas().apply {
                setSize(1200, 700)
                topicsView.mode = ChangeTopicsMode.DOCUMENT
            }
        try {
            canvas.showNotes(CanvasState(emptyList(), topics = TopicsCard(topics, summaries, canRun = false)))
            relayout(canvas)
            val panel = descendants(canvas).filterIsInstance<ChangeTopicsPanel>().single().apply { animated = false }
            repeat(4) { (descendants(canvas).first { it.name == "document-zoom-out" } as javax.swing.JButton).doClick() }
            val key = "1:product > ${label.lowercase()}"
            val rail = panel.railCardBounds(key)!!
            val baseRailWidth =
                com.intellij.util.ui.JBUI
                    .scale(DocumentColumnsPanel.RAIL_CARD_WIDTH)
            assertTrue(rail.width > baseRailWidth)
            val labelWidth =
                panel
                    .getFontMetrics(
                        com.intellij.util.ui.JBFont
                            .label()
                            .asBold(),
                    ).stringWidth(label)
            assertTrue(rail.width >= labelWidth)
            // The file's note fits the summary's longest word on one line, at any zoom.
            panel.focusFile(0)
            val summary = panel.shownNote()!!
            assertEquals("summary:src/feature.kt", summary.name)
            val baseSummaryWidth =
                com.intellij.util.ui.JBUI
                    .scale(DocumentColumnsPanel.SUMMARY_WIDTH)
            assertTrue(summary.width > baseSummaryWidth)
            relayout(summary)
            assertWordFitsOnOneLine(
                descendants(summary).filterIsInstance<javax.swing.text.JTextComponent>().single { it.text == longWord },
                longWord,
            )
            panel.focusItem(key)
            val selected = panel.shownNote()!!
            assertEquals("card-summary:$key", selected.name)
            relayout(selected)
            assertWordFitsOnOneLine(
                descendants(selected).filterIsInstance<javax.swing.text.JTextComponent>().single { it.text == longWord },
                longWord,
            )
        } finally {
            canvas.dispose()
        }
    }

    fun testFolderDocumentNotesKeepAReadableSizeAndRenderWholeWords() {
        val folder = "AuthenticationSynchronizationPipelineCoordinatorRegistryConfiguration"
        val word = folder.repeat(3)
        val sentence = "Updates $word consistently."
        val files =
            listOf("$folder/feature.kt", "$folder/extra.kt", "other.kt").map { path ->
                ReviewFile(path, "/repo/$path", null, "modified", "@@ -1 +1 @@\n-old\n+new\n", "1")
            }
        val tree = buildSummaryTree(files)
        val folderNode = tree.nodes.single { it.kind == SummaryKind.DIRECTORY }
        val summaries =
            ReviewSummaries(tree).summarize(
                tree.nodes.filter { it.kind == SummaryKind.FILE }.associate { it.id to sentence } + (folderNode.id to sentence),
            )
        val canvas =
            canvas().apply {
                setSize(1200, 700)
                summariesView.mode = ReviewSummariesMode.DOCUMENT
            }
        try {
            canvas.showNotes(CanvasState(emptyList(), summaries = SummariesCard(summaries, running = false, canRun = false)))
            relayout(canvas)
            val panel = descendants(canvas).filterIsInstance<ChangeSummaryDocumentPanel>().single().apply { animated = false }
            panel.focusItem(folderNode.identity)
            panel.zoomTo(1.0)
            val initialRail = panel.railCardOnScreen(folderNode.identity)!!.width
            val initialNote = panel.shownNote()!!.width
            var railWidth = initialRail
            var noteWidth = initialNote
            repeat(4) {
                (descendants(canvas).single { it.name == "document-zoom-out" } as javax.swing.JButton).doClick()
                // Side columns shrink slower than the document, and the margin note grows back toward a readable size.
                val rail = panel.railCardOnScreen(folderNode.identity)!!.width
                val note = panel.shownNote()!!
                assertTrue("Folder card keeps a readable width", rail >= railWidth - 0.5)
                assertTrue("Note keeps a readable width", note.width >= noteWidth - 1)
                railWidth = rail
                noteWidth = note.width
                relayout(note)
                assertWordFitsOnOneLine(
                    descendants(note).filterIsInstance<javax.swing.text.JTextComponent>().single { it.text == sentence },
                    word,
                )
            }
            assertTrue(noteWidth > initialNote)
        } finally {
            canvas.dispose()
        }
    }

    fun testTopicsDocumentAlignsRailCardsAndSummariesWithFileDiffs() {
        val files =
            listOf("src/wallet.kt", "src/auth.kt", "ui/form.kt", "docs/new.md").mapIndexed { index, path ->
                ReviewFile(
                    path,
                    "/repo/$path",
                    null,
                    "modified",
                    "@@ -1,2 +1,${2 + index * 6} @@\n ctx\n-old\n" + "+new\n".repeat(1 + index * 6),
                    "1",
                )
            }
        val topics =
            ReviewTopics(files)
                .assign("src/wallet.kt", "Storage>User>Wallet")
                .assign("src/auth.kt", "Storage>User>Auth")
                .assign("ui/form.kt", "UI>Checkout")
        val tree = buildSummaryTree(files)
        val summaries = ReviewSummaries(tree).summarize(mapOf(tree.nodes.single { it.path == "src/auth.kt" }.id to "Adds token refresh."))
        val opened = mutableListOf<String>()
        val canvas =
            NoteCanvas({ opened += it }, {}).apply {
                setSize(1600, 900)
                topicsView.mode = ChangeTopicsMode.DOCUMENT
            }
        try {
            canvas.showNotes(CanvasState(emptyList(), topics = TopicsCard(topics, summaries, canRun = true)))
            relayout(canvas)
            val panel = descendants(canvas).filterIsInstance<ChangeTopicsPanel>().single().apply { animated = false }

            fun texts(note: JComponent) = descendants(note).filterIsInstance<javax.swing.text.JTextComponent>().map { it.text }
            // Topic order, not path order; the file without a topic comes last.
            assertEquals(listOf("src/auth.kt", "src/wallet.kt", "ui/form.kt", "docs/new.md"), panel.outline.files.map { it.path })
            val sections =
                panel.outline.files.indices
                    .map { panel.sectionBounds(it)!! }
            for (node in panel.outline.nodes) {
                val card = panel.railCardBounds("${node.level}:${node.identity}")!!
                assertEquals(node.fullPath, sections[node.first].y, card.y)
                assertEquals(node.fullPath, sections[node.last].y + sections[node.last].height, card.y + card.height)
                assertTrue("Rail sits right of the document", card.x >= sections[0].x + sections[0].width)
            }
            // Broad topics are outermost; the leaf level sits next to the diffs.
            assertTrue(panel.railCardBounds("0:storage")!!.x > panel.railCardBounds("1:storage > user")!!.x)
            assertTrue(panel.railCardBounds("1:storage > user")!!.x > panel.railCardBounds("2:storage > user > auth")!!.x)
            assertEquals(sections[3].y, panel.railCardBounds("pending")!!.y)
            // A file's summary comes from the summary tree and sits left of its diff, starting level with it.
            panel.focusFile(0)
            val fileNote = panel.shownNote()!!
            assertEquals("summary:src/auth.kt", fileNote.name)
            assertTrue(texts(fileNote).contains("Adds token refresh."))
            val section =
                panel.screenOf(
                    Point2D
                        .Double(sections[0].x.toDouble(), sections[0].y.toDouble()),
                )
            assertTrue(fileNote.x + fileNote.width <= section.x + 1)
            panel.focusFile(1)
            assertTrue(texts(panel.shownNote()!!).contains("No summary yet"))

            // Selecting a topic outlines its files and survives summary updates.
            val auth = panel.railCardOnScreen("2:storage > user > auth")!!
            clickAt(panel, Point2D.Double(auth.centerX, auth.y + 4))
            assertTrue(canvas.topicsView.isSelected(panel.outline.nodes.single { it.identity == "storage > user > auth" }))
            assertTrue(panel.isFileActive(0))
            assertFalse(panel.isFileActive(1))
            // The selected topic's summary replaces its files' notes in the margin.
            val authNote = panel.shownNote()!!
            assertEquals("card-summary:2:storage > user > auth", authNote.name)
            assertTrue(texts(authNote).contains("Adds token refresh."))
            // Hovering another card shows its summary instead; leaving it returns to the pinned card.
            val storage = panel.railCardOnScreen("0:storage")!!
            movePointer(panel, Point2D.Double(storage.centerX, storage.y + 4))
            assertEquals("card-summary:0:storage", panel.shownNote()?.name)
            assertTrue(texts(panel.shownNote()!!).contains("No summary yet"))
            leavePointer(panel)
            assertEquals("card-summary:2:storage > user > auth", panel.shownNote()?.name)

            val more = summaries.summarize(mapOf(tree.nodes.single { it.path == "ui/form.kt" }.id to "Validates the card number."))
            canvas.updateTopics(TopicsCard(topics, more, canRun = false))
            relayout(canvas)
            assertEquals("storage > user > auth", canvas.topicsView.selected?.substringAfter(':'))
            val rebuilt = descendants(canvas).filterIsInstance<ChangeTopicsPanel>().single().apply { animated = false }
            rebuilt.focusFile(2)
            assertTrue(texts(rebuilt.shownNote()!!).contains("Validates the card number."))
            // The file header's title opens the file.
            rebuilt.focusFile(0)
            assertTrue(
                dev.insight.review.ui
                    .clickLink(rebuilt, "auth.kt"),
            )
            assertEquals(listOf("src/auth.kt"), opened)
            canvas.updateTopics(null)
            assertTrue(descendants(canvas).none { it is ChangeTopicsPanel })
        } finally {
            canvas.dispose()
        }
    }

    fun testPatchViewNumbersLines() {
        val view = PatchView("Binary file\n@@ -10,2 +10,3 @@\n a\n-b\n+c\n+d\n[After: no newline at end of file]\n", 400, 1.0)
        assertEquals(
            listOf(
                "note - - Binary file",
                "hunk - - @@ -10,2 +10,3 @@",
                "context 10 10  a",
                "removed 11 - -b",
                "added - 11 +c",
                "added - 12 +d",
                "note - - [After: no newline at end of file]",
            ),
            view.describe(),
        )
    }

    fun testDocumentShowsWideFilesWholeAndTheWheelMovesTheCamera() {
        val file =
            ReviewFile(
                "src/wide.kt",
                "/repo/src/wide.kt",
                null,
                "modified",
                "@@ -1,0 +1,80 @@\n" + ("+" + "wide content ".repeat(100) + "\n").repeat(80),
                "1",
            )
        val narrow =
            ReviewFile(
                "src/narrow.kt",
                "/repo/src/narrow.kt",
                null,
                "modified",
                "@@ -1,0 +1,80 @@\n" + "+short line\n".repeat(80),
                "1",
            )
        val files = listOf(file, narrow)
        val topics = files.fold(ReviewTopics(files)) { result, entry -> result.assign(entry.path, "Product>Feature") }
        val canvas =
            NoteCanvas({}, {}).apply {
                setSize(1100, 700)
                topicsView.mode = ChangeTopicsMode.DOCUMENT
            }
        try {
            canvas.showNotes(
                CanvasState(emptyList(), topics = TopicsCard(topics, ReviewSummaries(buildSummaryTree(files)), canRun = false)),
            )
            relayout(canvas)
            val document = descendants(canvas).filterIsInstance<ChangeTopicsPanel>().single().apply { animated = false }
            val wide = document.sectionView(0) as PatchView
            val section = document.sectionBounds(0)!!
            // Files show whole: the column fits the widest line and every row, with no scroll pane of its own.
            assertTrue(section.width >= wide.preferredSize.width)
            assertTrue(section.height >= wide.preferredSize.height)
            assertEquals(section.width, document.sectionBounds(1)!!.width)

            val start = document.camera
            wheel(document, Point(20, 20), 1, modifiers = 0)
            assertTrue(document.camera.y > start.y)
            assertEquals(start.x, document.camera.x, 1e-6)
            assertEquals(start.zoom, document.camera.zoom, 1e-6)
            val scrolled = document.camera
            wheel(document, Point(20, 20), 1, InputEvent.SHIFT_DOWN_MASK)
            assertTrue(document.camera.x > scrolled.x)
            assertEquals(scrolled.y, document.camera.y, 1e-6)
            wheel(document, Point(20, 20), 1)
            assertTrue(document.camera.zoom < scrolled.zoom)
            assertSame("Zooming keeps the laid-out document", document, descendants(canvas).filterIsInstance<ChangeTopicsPanel>().single())
        } finally {
            canvas.dispose()
        }
    }

    fun testTopicHeadingsStayInViewWhileLongCardsScroll() {
        val files =
            (1..24).map { index ->
                val path = "src/file$index.kt"
                ReviewFile(path, "/repo/$path", null, "modified", "@@ -1 +1 @@\n" + "+line\n".repeat(30), "1")
            }
        val topics = files.fold(ReviewTopics(files)) { result, file -> result.assign(file.path, "Storage>User") }
        val canvas =
            NoteCanvas({}, {}).apply {
                setSize(1100, 400)
                topicsView.mode = ChangeTopicsMode.DOCUMENT
            }
        try {
            canvas.showNotes(
                CanvasState(emptyList(), topics = TopicsCard(topics, ReviewSummaries(buildSummaryTree(files)), canRun = false)),
            )
            relayout(canvas)
            val document = descendants(canvas).filterIsInstance<ChangeTopicsPanel>().single().apply { animated = false }
            val outer = canvas.tabs.selectedComponent as javax.swing.JScrollPane

            // The Document paints the file's header and topic title at the top while their content continues.
            val file = document.sectionBounds(document.outline.files.indexOfFirst { it.path == "src/file1.kt" })!!
            document.zoomTo(1.0)
            while (document.toDocument(Point(0, 0)).y < file.y + 30) {
                document.navigate(dev.insight.codereview.DeepTopicsKey.DOWN)
            }
            assertTrue(document.toDocument(Point(0, 0)).y < file.y + file.height)
            assertTrue(
                dev.insight.review.ui
                    .linkLabels(document)
                    .contains("file1.kt"),
            )
            assertNotNull(document.railCardOnScreen("0:storage"))

            selectTopicsMode(descendants(canvas), "Hierarchy")
            relayout(canvas)
            val hierarchy = descendants(canvas).filterIsInstance<ChangeTopicHierarchyPanel>().single()
            val hierarchyScroll =
                javax.swing.SwingUtilities.getAncestorOfClass(
                    javax.swing.JScrollPane::class.java,
                    hierarchy,
                ) as javax.swing.JScrollPane
            val branch = hierarchy.components.single { it.name == "topic:0:storage" } as Container
            assertHeadingStaysInView(outer, hierarchyScroll, branch, past = 30)
        } finally {
            canvas.dispose()
        }
    }

    fun testSummaryHierarchyFolderHeadingStaysInView() {
        val files =
            (1..24).map { index ->
                val path = "src/file$index.kt"
                ReviewFile(path, "/repo/$path", null, "modified", "@@ -1 +1 @@\n-old\n+new\n", "1")
            }
        val tree = buildSummaryTree(files)
        val canvas = NoteCanvas({}, {}).apply { setSize(1100, 400) }
        try {
            canvas.summariesView.selectLevel(ChangeSummariesViewState.branchLevels(tree), tree)
            canvas.summariesView.mode = ReviewSummariesMode.HIERARCHY
            canvas.showNotes(CanvasState(emptyList(), summaries = SummariesCard(ReviewSummaries(tree), running = false, canRun = false)))
            relayout(canvas)
            val hierarchy = descendants(canvas).filterIsInstance<ChangeSummaryHierarchyPanel>().single()
            val scroll =
                javax.swing.SwingUtilities.getAncestorOfClass(
                    javax.swing.JScrollPane::class.java,
                    hierarchy,
                ) as javax.swing.JScrollPane
            val root = hierarchy.components.single { it.name == "node:${tree.root.identity}" } as Container
            val outer = canvas.tabs.selectedComponent as javax.swing.JScrollPane
            // Scroll past the controls and into the folder, regardless of the header's height.
            assertHeadingStaysInView(outer, scroll, root, past = 120)
        } finally {
            canvas.dispose()
        }
    }

    fun testTopicsHierarchySpansChildRowsWithSummariesBesideFilesAndFolds() {
        val files =
            listOf("src/wallet.kt", "src/auth.kt", "ui/form.kt", "docs/new.md").map { path ->
                ReviewFile(path, "/repo/$path", null, "modified", "@@ -1 +1 @@\n-old\n+new\n", "1")
            }
        val topics =
            ReviewTopics(files)
                .assign("src/wallet.kt", "Storage>User>Wallet")
                .assign("src/auth.kt", "Storage>User>Auth")
                .assign("ui/form.kt", "UI>Checkout")
        val tree = buildSummaryTree(files)
        val summaries = ReviewSummaries(tree).summarize(mapOf(tree.nodes.single { it.path == "src/auth.kt" }.id to "Adds token refresh."))
        val opened = mutableListOf<String>()
        val canvas = NoteCanvas({ opened += it }, {}).apply { setSize(1600, 900) }

        fun panel() = descendants(canvas).filterIsInstance<ChangeTopicHierarchyPanel>().single()

        fun names() = panel().components.mapNotNull { it.name }

        fun named(name: String) = panel().components.single { it.name == name }

        fun bottom(component: Component) = component.y + component.height

        fun click(component: Component) {
            component.dispatchEvent(MouseEvent(component, MouseEvent.MOUSE_CLICKED, 0, 0, 5, 5, 1, false, MouseEvent.BUTTON1))
            relayout(canvas)
        }
        try {
            canvas.showNotes(CanvasState(emptyList(), topics = TopicsCard(topics, summaries, canRun = true)))
            relayout(canvas)
            // Hierarchy is the default mode; Document is a secondary mode of the same card.
            assertEquals(ChangeTopicsMode.HIERARCHY, canvas.topicsView.mode)
            assertTrue(descendants(canvas).none { it is ChangeTopicsPanel })
            // Broad topics in the first column; each file is a leaf one column right of its deepest topic.
            val storage = named("topic:0:storage")
            val user = named("topic:1:storage > user")
            val auth = named("topic:2:storage > user > auth")
            val authFile = named("file:src/auth.kt")
            val walletFile = named("file:src/wallet.kt")
            assertTrue(storage.x < user.x && user.x < auth.x && auth.x < authFile.x)
            assertEquals(auth.x, named("file:ui/form.kt").x)
            assertEquals(
                setOf(storage.width),
                names().filter { it.startsWith("topic:") || it.startsWith("file:") }.map { named(it).width }.toSet(),
            )
            // Every topic spans exactly the rows beneath it.
            for (topic in listOf(storage, user)) {
                assertEquals(authFile.y, topic.y)
                assertEquals(bottom(walletFile), bottom(topic))
            }
            assertEquals(authFile.y, auth.y)
            assertEquals(bottom(authFile), bottom(auth))
            assertEquals(named("file:ui/form.kt").y, named("topic:0:ui").y)
            // Files without a topic come last, under a placeholder.
            val pending = named("topic:pending")
            assertTrue(pending.y >= bottom(named("topic:0:ui")))
            assertEquals(named("file:docs/new.md").y, pending.y)
            // Summaries come from the summary tree and start right of their file, level with it.
            for (file in files) {
                val note = named("summary:${file.path}")
                val leaf = named("file:${file.path}")
                assertEquals(leaf.y, note.y)
                assertTrue(note.x >= leaf.x + leaf.width)
                assertTrue(leaf.height >= note.height)
            }
            val texts = descendants(panel()).filterIsInstance<javax.swing.text.JTextComponent>().map { it.text }
            assertTrue(texts.contains("Adds token refresh."))
            assertEquals(3, texts.count { it == "No summary yet" })

            // A folded topic takes one row and shows the summary of exactly its files, else their names.
            click(descendants(panel()).single { it.name == "toggle:2:storage > user > auth" })
            assertFalse("file:src/auth.kt" in names())
            assertEquals("Adds token refresh.", (named("summary:2:storage > user > auth") as javax.swing.text.JTextComponent).text)
            click(descendants(panel()).single { it.name == "toggle:1:storage > user" })
            assertEquals("auth.kt, wallet.kt", (named("summary:1:storage > user") as javax.swing.text.JTextComponent).text)
            assertEquals(named("topic:1:storage > user").height, named("topic:0:storage").height)

            // Level 1 folds every top-level topic; Files shows every level again.
            fun level() = descendants(canvas).single { it.name == "topic-level-selector" } as javax.swing.JComboBox<*>
            assertEquals(listOf("1", "2", "3", "Files"), (0 until level().itemCount).map { level().getItemAt(it) })
            level().selectedIndex = 0
            relayout(canvas)
            assertEquals(
                listOf("topic:0:storage", "topic:0:ui"),
                names().filter { it.startsWith("topic:") && it != "topic:pending" }.sorted(),
            )
            assertEquals(0, level().selectedIndex)
            selectTopicsMode(descendants(canvas), "Document")
            relayout(canvas)
            assertEquals(0, level().selectedIndex)
            selectTopicsMode(descendants(canvas), "Hierarchy")
            relayout(canvas)
            assertEquals(0, level().selectedIndex)
            level().selectedItem = "Files"
            relayout(canvas)
            assertTrue(names().containsAll(files.map { "file:${it.path}" }))

            // Selecting a topic outlines it and its files, and survives summary updates.
            click(named("topic:2:storage > user > auth"))
            assertTrue(canvas.topicsView.isSelected(panel().outline.nodes.single { it.identity == "storage > user > auth" }))
            val bounds = canvas.components.single().bounds
            val more = summaries.summarize(mapOf(tree.nodes.single { it.path == "ui/form.kt" }.id to "Validates the card number."))
            canvas.updateTopics(TopicsCard(topics, more, canRun = false))
            assertEquals(bounds, canvas.components.single().bounds)
            assertTrue(
                descendants(canvas).filterIsInstance<javax.swing.text.JTextComponent>().any { it.text == "Validates the card number." },
            )
            assertEquals("storage > user > auth", canvas.topicsView.selected?.substringAfter(':'))
            descendants(canvas).filterIsInstance<com.intellij.ui.components.ActionLink>().first { it.text == "auth.kt" }.doClick()
            assertEquals(listOf("src/auth.kt"), opened)
            // Back in the document, the diffs return and the selection carries over.
            selectTopicsMode(descendants(canvas), "Document")
            relayout(canvas)
            val document = descendants(canvas).filterIsInstance<ChangeTopicsPanel>().single()
            assertTrue(canvas.topicsView.isSelected(document.outline.nodes.single { it.identity == "storage > user > auth" }))
            canvas.updateTopics(null)
            assertTrue(descendants(canvas).none { it is ChangeTopicsPanel || it is ChangeTopicHierarchyPanel })
        } finally {
            canvas.dispose()
        }
    }

    fun testGroupingDocumentUsesGroupingAssignmentsIndependentlyOfTopics() {
        val files =
            listOf("storage/file.kt", "network/http.kt").map { path ->
                ReviewFile(path, "/repo/$path", null, "modified", "@@ -1 +1 @@\n-old\n+new\n", "1")
            }
        val topics =
            ReviewTopics(files)
                .assign("storage/file.kt", "Storage>File>Errors handling")
                .assign("network/http.kt", "Network>Http>Errors handling")
        val grouping =
            ReviewTopics(files)
                .assign("storage/file.kt", "Errors handling>Storage>File")
                .assign("network/http.kt", "Errors handling>Network>Http")
        val summaries = ReviewSummaries(buildSummaryTree(files))
        val canvas = NoteCanvas({}, {}).apply { setSize(1600, 900) }
        try {
            canvas.showNotes(
                CanvasState(
                    emptyList(),
                    topics = TopicsCard(topics, summaries, canRun = true),
                    grouping = TopicsCard(grouping, summaries, canRun = true, pages = setOf(CanvasTabKey.GroupingPage.DOCUMENT)),
                ),
            )
            assertEquals(listOf("Topics", "Grouping · Document"), (0 until canvas.tabs.tabCount).map(canvas.tabs::getTitleAt))
            canvas.focusCard(CanvasTabKey.GroupingPage.DOCUMENT)
            relayout(canvas)
            val groupingPage = canvas.tabs.selectedComponent as Container
            assertTrue(
                descendants(groupingPage).filterIsInstance<JLabel>().any {
                    it.text.startsWith("Change grouping · 2 groups · 2 of 2 files")
                },
            )
            assertTrue(descendants(groupingPage).none { it.name == "topics-mode" })
            assertEquals(ChangeTopicsMode.HIERARCHY, canvas.topicsView.mode)
            val documentPanel = descendants(groupingPage).filterIsInstance<ChangeTopicsPanel>().single()
            assertTrue(documentPanel.railKeys.contains("0:errors handling"))
            canvas.updateGrouping(null)
            assertEquals(listOf("Topics"), (0 until canvas.tabs.tabCount).map(canvas.tabs::getTitleAt))
        } finally {
            canvas.dispose()
        }
    }

    fun testSummariesHierarchySpansFolderRowsWithSummariesBesideFilesAndFolds() {
        val files =
            listOf("src/wallet/Wallet.kt", "src/wallet/Ledger.kt", "src/auth/Auth.kt", "docs/README.md").map { path ->
                ReviewFile(path, "/repo/$path", null, "modified", "@@ -1 +1 @@\n-old\n+new\n", "1")
            }
        val tree = buildSummaryTree(files)

        fun id(identity: String) = tree.nodes.single { it.identity == identity }.id
        val written =
            listOf(
                "file:src/wallet/Ledger.kt",
                "file:src/wallet/Wallet.kt",
                "file:src/auth/Auth.kt",
                "file:docs/README.md",
                "directory:src/wallet",
            )
        val summaries = ReviewSummaries(tree).summarize(written.associate { id(it) to "Summary of $it." })
        val opened = mutableListOf<String>()
        val canvas =
            NoteCanvas({ opened += it }, {}).apply {
                setSize(1600, 900)
                summariesView.mode = ReviewSummariesMode.OUTLINE
            }

        fun panel() = descendants(canvas).filterIsInstance<ChangeSummaryHierarchyPanel>().single()

        fun names() = panel().components.mapNotNull { it.name }

        fun named(name: String) = panel().components.single { it.name == name }

        fun note(identity: String) = (named("summary:$identity") as javax.swing.text.JTextComponent).text

        fun bottom(component: Component) = component.y + component.height

        fun click(component: Component) {
            component.dispatchEvent(MouseEvent(component, MouseEvent.MOUSE_CLICKED, 0, 0, 5, 5, 1, false, MouseEvent.BUTTON1))
            relayout(canvas)
        }

        fun level() = descendants(canvas).single { it.name == "summary-level-selector" } as javax.swing.JComboBox<*>
        try {
            canvas.showNotes(CanvasState(emptyList(), summaries = SummariesCard(summaries, running = false, canRun = true)))
            relayout(canvas)
            assertEquals(1, descendants(canvas).filterIsInstance<ChangeSummariesPanel>().size)
            canvas.summariesView.mode = ReviewSummariesMode.HIERARCHY
            canvas.showNotes(CanvasState(emptyList(), summaries = SummariesCard(summaries, running = false, canRun = true)))
            relayout(canvas)
            assertTrue(descendants(canvas).none { it is ChangeSummariesPanel })
            assertEquals(ReviewSummariesMode.HIERARCHY, canvas.summariesView.mode)

            // The root folder in the first column, then its folders; each file is a leaf one column right of its folder.
            val root = named("node:root")
            val src = named("node:directory:src")
            val wallet = named("node:directory:src/wallet")
            val ledger = named("file:src/wallet/Ledger.kt")
            val walletFile = named("file:src/wallet/Wallet.kt")
            val auth = named("file:src/auth/Auth.kt")
            val readme = named("file:docs/README.md")
            val docs = named("node:directory:docs")
            assertTrue(root.x < src.x && src.x < wallet.x && wallet.x < ledger.x)
            assertEquals(src.x, docs.x)
            assertEquals(wallet.x, named("node:directory:src/auth").x)
            assertEquals(ledger.x, auth.x)
            assertEquals(wallet.x, readme.x)
            // Every folder spans exactly the rows beneath it; folders come first, then alphabetical.
            assertEquals(readme.y, root.y)
            assertEquals(bottom(walletFile), bottom(root))
            assertEquals(readme.y, docs.y)
            assertEquals(bottom(readme), bottom(docs))
            assertEquals(auth.y, src.y)
            assertEquals(bottom(walletFile), bottom(src))
            assertEquals(ledger.y, wallet.y)
            assertEquals(bottom(walletFile), bottom(wallet))
            // Summaries start right of their file, level with it.
            for (file in files) {
                val leaf = named("file:${file.path}")
                val beside = named("summary:file:${file.path}")
                assertEquals(leaf.y, beside.y)
                assertTrue(beside.x >= leaf.x + leaf.width)
                assertEquals("Summary of file:${file.path}.", note("file:${file.path}"))
            }

            // A folded folder takes one row and shows its own summary, else what it hides; the outline folds with it.
            click(descendants(panel()).single { it.name == "toggle:directory:src/wallet" })
            assertFalse("file:src/wallet/Ledger.kt" in names())
            assertEquals("Summary of directory:src/wallet.", note("directory:src/wallet"))
            assertFalse("directory:src/wallet" in canvas.summariesView.expanded)
            click(descendants(panel()).single { it.name == "toggle:directory:src" })
            assertEquals("No summary yet · auth/, wallet/", note("directory:src"))
            assertEquals(named("node:directory:src").y, named("summary:directory:src").y)

            // Picking a level immediately opens through it and folds deeper folders.
            assertEquals(listOf(1, 2, 3), (0 until level().itemCount).map { level().getItemAt(it) })
            level().selectedItem = 1
            relayout(canvas)
            assertTrue("node:directory:src" in names())
            assertFalse("file:src/wallet/Ledger.kt" in names())
            assertEquals(1, level().selectedItem)
            level().selectedItem = 3
            relayout(canvas)
            assertTrue(names().containsAll(files.map { "file:${it.path}" }))
            assertEquals(3, level().selectedItem)

            // Selecting a folder outlines it and survives summary updates.
            click(named("node:directory:src"))
            assertEquals("directory:src", canvas.summariesView.selected)
            val bounds = canvas.components.single().bounds
            val more = summaries.summarize(mapOf(id("directory:src") to "Adds wallets and auth."))
            canvas.updateSummaries(SummariesCard(more, running = false, canRun = true))
            assertEquals(bounds, canvas.components.single().bounds)
            assertEquals("directory:src", canvas.summariesView.selected)
            descendants(canvas).filterIsInstance<com.intellij.ui.components.ActionLink>().first { it.text == "Auth.kt" }.doClick()
            assertEquals(listOf("src/auth/Auth.kt"), opened)
            // Back in the outline, metadata is already in the header without opening extra rows.
            canvas.summariesView.mode = ReviewSummariesMode.OUTLINE
            canvas.showNotes(CanvasState(emptyList(), summaries = SummariesCard(more, running = false, canRun = true)))
            relayout(canvas)
            assertEquals(1, descendants(canvas).filterIsInstance<ChangeSummariesPanel>().size)
            val folderHeader = descendants(canvas).single { it.name == "summary-name:directory:src" } as JLabel
            assertEquals("src/", folderHeader.text)
            assertEquals("3 files", (descendants(canvas).single { it.name == "summary-facts:directory:src" } as JLabel).text)
            assertTrue(folderHeader.toolTipText.contains("/repo/src/"))
        } finally {
            canvas.dispose()
        }
    }

    fun testSummaryLevelSelectionKeepsDeeperFoldersFoldedAcrossModes() {
        val paths =
            listOf("root.kt") +
                (1..6).map { depth ->
                    (1..depth).joinToString("/") { "dir$it" } + "/file$depth.kt"
                }
        val files =
            paths.map { path ->
                ReviewFile(path, "/repo/$path", null, "modified", "@@ -1 +1 @@\n-old\n+new\n", "1")
            }
        val tree = buildSummaryTree(files)
        val canvas = canvas().apply { setSize(1800, 900) }

        fun selector() = descendants(canvas).single { it.name == "summary-level-selector" } as javax.swing.JComboBox<*>
        val content = CanvasState(emptyList(), summaries = SummariesCard(ReviewSummaries(tree), running = false, canRun = false))
        try {
            canvas.showNotes(content)
            for (mode in ReviewSummariesMode.entries.filter { it != ReviewSummariesMode.DIFF && it != ReviewSummariesMode.TREE }.filter {
                it !=
                    ReviewSummariesMode.EXPLORER
            }) {
                canvas.summariesView.mode = mode
                canvas.showNotes(content)
                selector().selectedItem = 4
                relayout(canvas)
                assertEquals(4, selector().selectedItem)
                for (node in tree.nodes.filter(::isFolderBranch)) {
                    assertEquals(node.identity, tree.depth(node.id) < 4, node.identity in canvas.summariesView.expanded)
                }
                if (mode == ReviewSummariesMode.SPLIT) {
                    assertTrue(
                        descendants(canvas)
                            .filterIsInstance<JComponent>()
                            .any { it.name?.startsWith("summary-tree:") == true && it.toolTipText.orEmpty().contains("Level 4") },
                    )
                } else if (mode == ReviewSummariesMode.DOCUMENT) {
                    // The Document paints its level labels on the rail cards.
                    assertTrue(
                        descendants(canvas)
                            .filterIsInstance<ChangeSummaryDocumentPanel>()
                            .single()
                            .railKeys
                            .isNotEmpty(),
                    )
                } else if (mode == ReviewSummariesMode.HIERARCHY) {
                    assertTrue(descendants(canvas).filterIsInstance<JLabel>().any { it.text == "Level 4" })
                }
                if (mode == ReviewSummariesMode.OUTLINE) {
                    // The outline shows levels by nesting; the level stays in the name's tooltip.
                    val root = descendants(canvas).single { it.name == "summary-name:root" } as JLabel
                    assertTrue(root.toolTipText, root.toolTipText.contains("Level 1"))
                    assertTrue(descendants(canvas).filterIsInstance<JLabel>().any { it.toolTipText.orEmpty().contains("Level 4") })
                }
                selector().selectedItem = 3
                for (node in tree.nodes.filter(::isFolderBranch)) {
                    assertEquals(node.identity, tree.depth(node.id) < 3, node.identity in canvas.summariesView.expanded)
                }
                assertEquals(3, selector().selectedItem)
            }
        } finally {
            canvas.dispose()
        }
    }

    fun testSummariesDocumentAlignsFolderRailAndSummariesWithFileDiffs() {
        val files =
            listOf("src/wallet/Wallet.kt", "src/wallet/Ledger.kt", "src/auth/Auth.kt", "docs/README.md").mapIndexed { index, path ->
                ReviewFile(
                    path,
                    "/repo/$path",
                    null,
                    "modified",
                    "@@ -1,2 +1,${2 + index * 6} @@\n ctx\n-old\n" + "+new\n".repeat(1 + index * 6),
                    "1",
                )
            }
        val tree = buildSummaryTree(files)

        fun id(identity: String) = tree.nodes.single { it.identity == identity }.id
        val summaries = ReviewSummaries(tree).summarize(mapOf(id("file:src/auth/Auth.kt") to "Adds token refresh."))
        val opened = mutableListOf<String>()
        val canvas =
            NoteCanvas({ opened += it }, {}).apply {
                setSize(1600, 900)
                topicsView.mode = ChangeTopicsMode.DOCUMENT
            }
        try {
            canvas.showNotes(CanvasState(emptyList(), summaries = SummariesCard(summaries, running = false, canRun = true)))
            relayout(canvas)
            canvas.summariesView.mode = ReviewSummariesMode.DOCUMENT
            canvas.showNotes(CanvasState(emptyList(), summaries = SummariesCard(summaries, running = false, canRun = true)))
            relayout(canvas)
            assertEquals(ReviewSummariesMode.DOCUMENT, canvas.summariesView.mode)
            assertTrue(descendants(canvas).none { it is ChangeSummariesPanel || it is ChangeSummaryHierarchyPanel })
            val panel = descendants(canvas).filterIsInstance<ChangeSummaryDocumentPanel>().single().apply { animated = false }

            fun texts(note: JComponent) = descendants(note).filterIsInstance<javax.swing.text.JTextComponent>().map { it.text }
            // Tree order: subfolders before files, then alphabetical.
            assertEquals(
                listOf("docs/README.md", "src/auth/Auth.kt", "src/wallet/Ledger.kt", "src/wallet/Wallet.kt"),
                panel.files.map { it.path },
            )
            val sections = panel.files.indices.map { panel.sectionBounds(it)!! }
            val root = panel.railCardBounds("root")!!
            val src = panel.railCardBounds("directory:src")!!
            val wallet = panel.railCardBounds("directory:src/wallet")!!
            // Each folder card spans the diffs of its files, with the root outermost and deepest folder next to the diffs.
            assertEquals(sections[0].y, root.y)
            assertEquals(sections[3].y + sections[3].height, root.y + root.height)
            assertEquals(sections[1].y, src.y)
            assertEquals(sections[3].y + sections[3].height, src.y + src.height)
            assertEquals(sections[2].y, wallet.y)
            assertEquals(sections[3].y + sections[3].height, wallet.y + wallet.height)
            assertTrue("Rail sits right of the document", wallet.x >= sections[0].x + sections[0].width)
            assertTrue(root.x > src.x && src.x > wallet.x)
            // A file's note sits in the margin left of its diff.
            panel.focusFile(1)
            val fileNote = panel.shownNote()!!
            assertEquals("summary:src/auth/Auth.kt", fileNote.name)
            assertTrue(texts(fileNote).contains("Adds token refresh."))
            panel.focusFile(0)
            assertTrue(texts(panel.shownNote()!!).contains("No summary yet"))

            // Selecting a folder on the rail outlines it, survives updates, and carries over to Hierarchy.
            repeat(3) { (descendants(canvas).single { it.name == "document-zoom-out" } as javax.swing.JButton).doClick() }
            val card = panel.railCardOnScreen("directory:src")!!
            clickAt(panel, Point2D.Double(card.centerX, card.y + 4))
            assertEquals("100%", (descendants(canvas).single { it.name == "document-zoom-level" } as JLabel).text)
            assertTrue((descendants(canvas).single { it.name == "document-back" } as javax.swing.JButton).isEnabled)
            assertEquals("directory:src", canvas.summariesView.selected)
            assertEquals(listOf(false, true, true, true), panel.files.indices.map(panel::isFileActive))
            // The folder's own summary replaces the notes of its files.
            val srcSummary = panel.shownNote()!!
            assertEquals("card-summary:directory:src", srcSummary.name)
            assertTrue(descendants(srcSummary).filterIsInstance<JLabel>().any { it.text == "Folder summary · 3 files" })
            val more = summaries.summarize(mapOf(id("file:docs/README.md") to "Documents the setup."))
            canvas.updateSummaries(SummariesCard(more, running = false, canRun = false))
            relayout(canvas)
            assertEquals("directory:src", canvas.summariesView.selected)
            val rebuilt = descendants(canvas).filterIsInstance<ChangeSummaryDocumentPanel>().single().apply { animated = false }
            rebuilt.focusFile(0)
            assertTrue(texts(rebuilt.shownNote()!!).contains("Documents the setup."))
            rebuilt.focusFile(1)
            assertTrue(
                dev.insight.review.ui
                    .clickLink(rebuilt, "Auth.kt"),
            )
            assertEquals(listOf("src/auth/Auth.kt"), opened)
            canvas.summariesView.mode = ReviewSummariesMode.HIERARCHY
            canvas.showNotes(CanvasState(emptyList(), summaries = SummariesCard(more, running = false, canRun = false)))
            relayout(canvas)
            assertEquals("directory:src", canvas.summariesView.selected)
            assertEquals(1, descendants(canvas).filterIsInstance<ChangeSummaryHierarchyPanel>().size)
        } finally {
            canvas.dispose()
        }
    }

    fun testLongPathsKeepDiffButtonsVisibleAndClickable() {
        val paths =
            listOf(
                "src/main/kotlin/dev/insight/deeply/nested/module/implementation/LongFeatureService.kt",
                "VeryLongFeatureServiceName".repeat(12) + ".kt",
            )
        val requested = mutableListOf<String>()
        val opened = mutableListOf<String>()
        val canvas =
            NoteCanvas(
                { opened += it },
                {},
                project = project,
                sourceActions =
                    SourceCanvasActions(showDiffCard = {
                        requested +=
                            it
                    }),
            ).apply { setSize(1400, 900) }
        try {
            canvas.showNotes(CanvasState(paths.map { ReviewNote(listOf(it), "Explanation.") }))
            run {
                relayout(canvas)
                val buttons =
                    descendants(canvas)
                        .filterIsInstance<com.intellij.ui.InplaceButton>()
                        .filter { it.toolTipText == "Show diff in tab" }
                assertEquals(2, buttons.size)
                requested.clear()
                buttons.forEach { button ->
                    assertTrue("Diff button must retain its width", button.width >= button.preferredSize.width)
                    assertTrue(
                        "Diff button must fit inside its file row",
                        button.parent.contains(
                            javax.swing.SwingUtilities.convertPoint(button, Point(button.width - 1, button.height - 1), button.parent),
                        ),
                    )
                    button.doClick()
                }
                assertEquals(paths, requested)
                opened.clear()
                descendants(canvas).filterIsInstance<com.intellij.ui.components.ActionLink>().forEach { it.doClick() }
                assertEquals(paths, opened)
            }
        } finally {
            canvas.dispose()
        }
    }

    fun testDiffViewerModeChangesKeepFontSize() {
        val file = ReviewFile("src/a.kt", "/project/src/a.kt", null, "modified", "-old\n+new\n", "1", "val a = 1\n", "val a = 2\n")
        val settings =
            com.intellij.diff.impl.DiffSettingsHolder.DiffSettings
                .getSettings()
        val originalToolOrder = settings.diffToolsOrder.toList()
        val cards = DiffCanvasCards({}, project)
        val canvas = NoteCanvas({}, {}, project = project, extension = cards).apply { setSize(1400, 900) }
        try {
            canvas.showNotes(cards, DiffCanvasContent(diffs = listOf(file)))
            val viewer = descendants(canvas).filterIsInstance<DiffFileEditor>().single()
            viewer.panel.switchToDiffTool(com.intellij.diff.tools.simple.SimpleDiffTool.INSTANCE)
            com.intellij.testFramework.PlatformTestUtil
                .dispatchAllInvocationEventsInIdeEventQueue()
            run {
                val expectedFontSize =
                    viewer.editors
                        .first()
                        .colorsScheme.editorFontSize2D
                val cardBounds = canvas.components.single().bounds
                for (tool in listOf(
                    com.intellij.diff.tools.fragmented.UnifiedDiffTool.INSTANCE,
                    com.intellij.diff.tools.simple.SimpleDiffTool.INSTANCE,
                )) {
                    val previousEditors = viewer.editors
                    viewer.panel.switchToDiffTool(tool)
                    com.intellij.testFramework.PlatformTestUtil
                        .dispatchAllInvocationEventsInIdeEventQueue()
                    val editors = viewer.editors
                    assertEquals(if (tool is com.intellij.diff.tools.fragmented.UnifiedDiffTool) 1 else 2, editors.size)
                    assertTrue(previousEditors.all { it.isDisposed })
                    editors.forEach { assertEquals(expectedFontSize, it.colorsScheme.editorFontSize2D, 0.01f) }
                    assertEquals(cardBounds, canvas.components.single().bounds)
                }
            }
        } finally {
            Disposer.dispose(canvas)
            settings.diffToolsOrder = originalToolOrder
        }
    }

    fun testSourceCardsUseNativeViewersAndReleaseOnlyRemovedEditors() {
        val source = ReviewSourceBlock(ReviewSourceRange("src/a.kt", 8, 9), "val x = 1\n  println(x)")
        val canvas = NoteCanvas({}, {}, project = project).apply { setSize(1000, 700) }
        try {
            canvas.showNotes(CanvasState(listOf(note), listOf(source)))
            assertEquals(2, canvas.tabs.tabCount)
            val viewer = descendants(canvas).filterIsInstance<DiffSourceEditor>().single().editor
            assertTrue(viewer.isViewer)
            assertEquals(source.text, viewer.document.text)
            assertEquals(8, viewer.gutterComponentEx.primaryLineNumberConverter.convert(viewer, 1))
            assertEquals(9, viewer.gutterComponentEx.primaryLineNumberConverter.convert(viewer, 2))
            assertTrue(viewer.settings.isLineNumbersShown)
            viewer.selectionModel.setSelection(0, 3)
            assertSame(viewer, descendants(canvas).filterIsInstance<DiffSourceEditor>().single().editor)
            assertEquals("val", viewer.selectionModel.selectedText)
            canvas.showNotes(CanvasState(listOf(note), listOf(source, source.copy(range = source.range.copy(side = SourceSide.BEFORE)))))
            val other = descendants(canvas).filterIsInstance<DiffSourceEditor>().single { it.editor !== viewer }.editor
            canvas.showNotes(CanvasState(listOf(note), listOf(source.copy(range = source.range.copy(side = SourceSide.BEFORE)))))
            assertTrue(viewer.isDisposed)
            assertFalse(other.isDisposed)
            canvas.dispose()
            assertTrue(other.isDisposed)
        } finally {
            canvas.dispose()
        }
    }

    fun testSnapshotTabsUseHeaderlessViewersAndReleaseWhenRemoved() {
        val settings =
            com.intellij.diff.impl.DiffSettingsHolder.DiffSettings
                .getSettings()
        val originalToolOrder = settings.diffToolsOrder.toList()
        val fileA = ReviewFile("src/a.kt", "/project/src/a.kt", null, "modified", "-old\n+new\n", "1", "val a = 1\n", "val a = 2\n")
        val fileB = ReviewFile("src/b.kt", "/project/src/b.kt", null, "added", "+added\n", "1", "", "val b = 3\n")
        val requested = mutableListOf<String>()
        val cards = DiffCanvasCards({}, project)
        val canvas =
            NoteCanvas(
                {},
                {},
                project = project,
                sourceActions = SourceCanvasActions(showDiffCard = { requested += it }),
                extension = cards,
            ).apply { setSize(1400, 900) }
        try {
            val source = ReviewSourceBlock(ReviewSourceRange("src/b.kt", 1, 1), "val b = 3")
            canvas.showNotes(CanvasState(listOf(note), listOf(source)))
            val diffButtons =
                descendants(canvas)
                    .filterIsInstance<com.intellij.ui.InplaceButton>()
                    .filter { it.toolTipText == "Show diff in tab" }
            diffButtons.single().doClick()
            assertEquals(listOf("src/a.kt"), requested)

            canvas.showNotes(cards, DiffCanvasContent(listOf(fileA, fileB)), CanvasState(listOf(note), listOf(source)))
            assertEquals(4, canvas.tabs.tabCount)
            val diffViewers = descendants(canvas).filterIsInstance<DiffFileEditor>()
            assertEquals(2, diffViewers.size)
            val viewerA = diffViewers.single { it.file == fileA }
            val viewerB = diffViewers.single { it.file == fileB }
            // This assertion inspects one document per side, independent of the persisted viewer preference.
            viewerA.panel.switchToDiffTool(com.intellij.diff.tools.simple.SimpleDiffTool.INSTANCE)
            com.intellij.testFramework.PlatformTestUtil
                .dispatchAllInvocationEventsInIdeEventQueue()
            assertTrue(viewerA.editors.isNotEmpty() && viewerA.editors.all { it.isViewer })
            assertEquals(setOf("val a = 1\n", "val a = 2\n"), viewerA.editors.map { it.document.text }.toSet())

            assertSame(viewerA, descendants(canvas).filterIsInstance<DiffFileEditor>().single { it.file == fileA })

            val sourceViewer = descendants(canvas).filterIsInstance<DiffSourceEditor>().single()
            for (viewer in listOf(sourceViewer, viewerA, viewerB)) {
                assertEquals(listOf(viewer), viewer.parent.components.toList())
            }

            canvas.showNotes(cards, DiffCanvasContent(listOf(fileB)), CanvasState(listOf(note), listOf(source)))
            assertTrue(viewerA.isDisposed && viewerA.editors.all { it.isDisposed })
            assertFalse(viewerB.isDisposed)
            Disposer.dispose(canvas)
            assertTrue(viewerB.isDisposed)
        } finally {
            Disposer.dispose(canvas)
            settings.diffToolsOrder = originalToolOrder
        }
    }

    fun testSymbolNotesHaveSeparateTabsThatKeepSelectionAcrossUpdates() {
        val symbol = ReviewSymbol("src/a.kt", "/src/a.kt", "save", "Store.save", dev.insight.graph.SymbolKind.FUNCTION, 2, 10)
        val evidence =
            ReviewSymbolEvidence(
                symbol,
                listOf(
                    ReviewSymbolLinks(
                        "Calls",
                        (1..3).map {
                            symbol.copy(name = "callee$it", qualifiedName = "Store.callee$it", offset = 10 + it)
                        },
                        20,
                    ),
                ),
            )
        val semantic = note.copy(symbol = symbol.selector, evidence = evidence)
        val canvas = canvas()
        canvas.showNotes(CanvasState(listOf(note, semantic)))
        assertEquals(2, canvas.tabs.tabCount)
        canvas.focusNote(semantic)
        val title = canvas.tabs.getTitleAt(canvas.tabs.selectedIndex)
        descendants(canvas).filterIsInstance<DiffSymbolDiagram>().single()
        canvas.showNotes(CanvasState(listOf(note, semantic.copy(text = "Updated"))))
        assertEquals(title, canvas.tabs.getTitleAt(canvas.tabs.selectedIndex))
        canvas.showNotes(CanvasState(listOf(semantic)))
        assertEquals(title, canvas.tabs.getTitleAt(canvas.tabs.selectedIndex))
    }

    fun testDiagramBoundsMixedRelationshipsAndDistinguishesOwners() {
        val symbol = ReviewSymbol("src/a.kt", "/src/a.kt", "save", "Store.save", dev.insight.graph.SymbolKind.FUNCTION, 2, 10)

        fun neighbors(owner: String) =
            (1..3).map {
                symbol.copy(qualifiedName = "$owner$it.save", offset = 10 + it)
            }
        val diagram =
            DiffSymbolDiagram(
                ReviewSymbolEvidence(
                    symbol,
                    listOf(
                        ReviewSymbolLinks("Callers in this file", neighbors("Caller"), 5, incoming = true),
                        ReviewSymbolLinks("Calls", neighbors("Target"), 4),
                        ReviewSymbolLinks("References", neighbors("Other"), 3),
                    ),
                ),
                360,
                1.0,
                {},
            )
        val links = descendants(diagram).filterIsInstance<com.intellij.ui.components.ActionLink>()
        assertEquals(7, links.size) // Root plus six neighbors across all relationship groups.
        assertTrue(links.any { it.text == "Caller1.save" })
        assertTrue(links.any { it.text == "Target1.save" })
        assertFalse(links.any { it.text.startsWith("Other") })
        val labels = descendants(diagram).filterIsInstance<JLabel>().map { it.text }
        assertTrue("+2 callers in this file not shown" in labels)
        assertTrue("+1 calls not shown" in labels)
        assertTrue("+3 references not shown" in labels)
        diagram.setSize(diagram.preferredSize)
        assertTrue(diagram.components.all { diagram.bounds.contains(it.bounds) })
    }

    fun testChangeFlowCardDrawsCallTreeWithRepeatsAndFocusesNotes() {
        val notes = changeFlowNotes()
        val canvas = canvas()
        canvas.showNotes(CanvasState(notes))
        assertEquals(5, canvas.tabs.tabCount) // Flow card plus four notes.
        val diagram = descendants(canvas).filterIsInstance<ChangeFlowDiagram>().single()
        val links = descendants(diagram).filterIsInstance<com.intellij.ui.components.ActionLink>()
        assertEquals(listOf("A.a", "A.b", "A.c", "↺ A.a", "↺ A.c"), links.map { it.text })
        assertTrue(descendants(diagram).filterIsInstance<JLabel>().any { it.text == "b does work" })
        assertTrue(descendants(diagram).filterIsInstance<JLabel>().any { it.text == "1 other symbol notes have no calls to or from these" })
        diagram.setSize(diagram.preferredSize)
        assertTrue(diagram.components.all { diagram.bounds.contains(it.bounds) })

        links[2].doClick()
        assertTrue(
            descendants(canvas.tabs.selectedComponent as Container).filterIsInstance<javax.swing.text.JTextComponent>().any {
                it.text.startsWith("c ")
            },
        )
        canvas.showNotes(CanvasState(notes.take(3)))
        assertEquals(4, canvas.tabs.tabCount)
        canvas.showNotes(CanvasState(listOf(notes[3])))
        assertEquals(1, canvas.tabs.tabCount) // The flow disappears once no calls connect notes.
    }

    fun testCancelSearchClearsTheTextFilter() {
        val file = ReviewFile("Canvas.kt", "/repo/Canvas.kt", null, "modified", "-old\n+new\n", "1")
        val summaries = ReviewSummaries(buildSummaryTree(listOf(file)))
        val canvas = NoteCanvas({}, {})
        try {
            canvas.showNotes(CanvasState(emptyList(), summaries = SummariesCard(summaries, false, true)))
            val field = descendants(canvas).single { it.name == "summaries-search" } as com.intellij.ui.SearchTextField
            field.text = "no-such-summary"
            assertTrue(descendants(canvas).any { it.name == "no-matches" })
            (descendants(canvas).single { it.name == "summaries-cancel-search" } as javax.swing.JButton).doClick()
            assertEquals("", field.text)
            assertNull(canvas.summariesView.shownNodes(summaries))
            assertTrue(descendants(canvas).none { it.name == "no-matches" })
        } finally {
            canvas.dispose()
        }
    }

    /**
     * Files cite their removed line; ui/ cites each file; docs/ repeats its only file; the root's first part cites both ui/
     * parts and its last part the guide.
     */
    private fun linkedSummaries(): ReviewSummaries {
        val files =
            listOf("ui/Canvas.kt", "ui/Hierarchy.kt", "docs/Guide.md").map { path ->
                ReviewFile(path, "/repo/$path", null, "deleted", "@@ -1 +0,0 @@\n-old\n", "1", before = "old\n", after = "")
            }
        val tree = buildSummaryTree(files)

        fun node(path: String) = tree.nodes.single { it.path == path }

        fun part(
            text: String,
            vararg sources: SummarySource,
        ) = SummarySegment(text, sources.toList())
        return ReviewSummaries(tree)
            .summarize(
                mapOf(
                    node("ui/Canvas.kt").id to Summary(listOf(part("Deletes the canvas view.", SummarySource.Rows(2, 2)))),
                    node("ui/Hierarchy.kt").id to Summary(listOf(part("Deletes the hierarchy view.", SummarySource.Rows(2, 2)))),
                    node("docs/Guide.md").id to Summary(listOf(part("Documents the views.", SummarySource.Rows(2, 2)))),
                ),
            ).summarize(
                mapOf(
                    node("ui").id to
                        Summary(
                            listOf(
                                part("Deletes the canvas view", SummarySource.Claim(0, 0)),
                                part(" and "),
                                part("the hierarchy view.", SummarySource.Claim(1, 0)),
                            ),
                        ),
                ),
            ).summarize(
                mapOf(
                    tree.root.id to
                        Summary(
                            listOf(
                                part("Removes the canvas and hierarchy views", SummarySource.Claim(1, 0), SummarySource.Claim(1, 2)),
                                part(", "),
                                part("updating the guide.", SummarySource.Claim(0, 0)),
                            ),
                        ),
                ),
            )
    }

    private fun summaryText(
        canvas: Container,
        identity: String,
    ) = descendants(descendants(canvas).single { it.name == "summary:$identity" } as Container)
        .filterIsInstance<javax.swing.text.JTextComponent>()
        .first()

    private fun pointAtWord(
        canvas: Container,
        area: javax.swing.text.JTextComponent,
        word: String,
        event: Int,
    ) {
        val box = area.modelToView2D(area.text.indexOf(word) + 1)
        area.dispatchEvent(
            MouseEvent(
                area,
                event,
                0,
                0,
                box.centerX.toInt(),
                box.centerY.toInt(),
                1,
                false,
                if (event == MouseEvent.MOUSE_CLICKED) MouseEvent.BUTTON1 else MouseEvent.NOBUTTON,
            ),
        )
        relayout(canvas)
    }

    /** Chooses [item] from the context menu of [word] in [area], as a right click on it does. */
    private fun chooseOnWord(
        canvas: Container,
        area: javax.swing.text.JTextComponent,
        word: String,
        item: String,
    ) {
        val box = area.modelToView2D(area.text.indexOf(word) + 1)
        selectionMenu(area, Point(box.centerX.toInt(), box.centerY.toInt()))!!
            .components
            .filterIsInstance<javax.swing.JMenuItem>()
            .single { it.name == item }
            .doClick()
        relayout(canvas)
    }

    private fun coloredWords(area: javax.swing.text.JTextComponent): List<String> {
        assertTrue("Hover must not add background highlights", area.highlighter.highlights.isEmpty())
        val document = area.document as javax.swing.text.StyledDocument
        return dev.insight.review.SummaryWord
            .split(area.text)
            .filter { word ->
                (word.start until word.end).all { offset ->
                    javax.swing.text.StyleConstants
                        .getForeground(document.getCharacterElement(offset).attributes) ==
                        dev.insight.review.ui.TraceStyle.HOVER_TEXT
                }
            }.map { it.text }
    }

    fun testHoverColorsTheCitedPartAndEchoesWhatItCondensesAndWhatCondensesIt() {
        val summaries = linkedSummaries()
        val tree = summaries.tree
        val canvas =
            NoteCanvas({}, {}).apply {
                setSize(1600, 900)
                summariesView.mode = ReviewSummariesMode.OUTLINE
                summariesView.expanded += tree.nodes.map { it.identity }
            }
        try {
            canvas.showNotes(CanvasState(emptyList(), summaries = SummariesCard(summaries, false, true)))
            relayout(canvas)

            fun rowBounds() =
                descendants(canvas).filter { it.name?.startsWith("summary:") == true }.associate { row ->
                    row.name to javax.swing.SwingUtilities.convertRectangle(row.parent, row.bounds, canvas)
                }
            val texts = descendants(canvas).filterIsInstance<javax.swing.text.JTextComponent>()

            fun characterBounds() = texts.map { area -> (0..area.document.length).map { area.modelToView2D(it) } }
            val beforeCharacters = characterBounds()
            val before = rowBounds()
            val root = summaryText(canvas, "root")
            pointAtWord(canvas, root, "canvas", MouseEvent.MOUSE_MOVED)
            assertEquals("Hover must not move any summary row", before, rowBounds())
            assertEquals("Hover must not shift any character", beforeCharacters, characterBounds())
            assertEquals(
                "Removes the canvas and hierarchy views",
                canvas.summariesView.tracing!!
                    .context.query,
            )
            assertEquals(listOf("Removes", "the", "canvas", "and", "hierarchy", "views"), coloredWords(root))
            // Both parts of ui/ and both of its files are echoed; the guide is not.
            assertEquals(
                listOf("Deletes", "the", "canvas", "view", "the", "hierarchy", "view"),
                coloredWords(summaryText(canvas, "directory:ui")),
            )
            assertEquals(listOf("Deletes", "the", "canvas", "view"), coloredWords(summaryText(canvas, "file:ui/Canvas.kt")))
            assertEquals(emptyList<String>(), coloredWords(summaryText(canvas, "file:docs/Guide.md")))
            // Hovering a file echoes what condenses it above, up to the root.
            pointAtWord(canvas, summaryText(canvas, "file:ui/Hierarchy.kt"), "hierarchy", MouseEvent.MOUSE_MOVED)
            assertEquals(listOf("the", "hierarchy", "view"), coloredWords(summaryText(canvas, "directory:ui")))
            assertEquals(listOf("Removes", "the", "canvas", "and", "hierarchy", "views"), coloredWords(summaryText(canvas, "root")))
            assertEquals(emptyList<String>(), coloredWords(summaryText(canvas, "file:ui/Canvas.kt")))
        } finally {
            canvas.dispose()
        }
    }

    fun testSearchShowsTheCitedSummariesAndAFileOpensItsCitedLines() {
        val summaries = linkedSummaries()
        val tree = summaries.tree
        val opened = mutableListOf<Pair<String, LineTrace>>()
        val canvas =
            NoteCanvas({}, {}, summaryActions = SummaryCanvasActions(openLines = { node, lines -> opened += node.path to lines })).apply {
                setSize(1600, 900)
                summariesView.mode = ReviewSummariesMode.OUTLINE
                summariesView.expanded += tree.nodes.map { it.identity }
            }
        try {
            canvas.showNotes(CanvasState(emptyList(), summaries = SummariesCard(summaries, false, true)))
            relayout(canvas)
            // A left click on a linked word places the caret; only the menu searches.
            pointAtWord(canvas, summaryText(canvas, "root"), "guide", MouseEvent.MOUSE_CLICKED)
            assertNull(canvas.summariesView.tracing?.trace)
            chooseOnWord(canvas, summaryText(canvas, "root"), "guide", "search-segment")
            val trace = canvas.summariesView.tracing!!.trace!!
            // docs/ only repeats its file, so the guide itself is the match one level below.
            assertEquals(listOf("file:docs/Guide.md"), trace.related.map { it.identity })
            assertEquals(4, trace.candidates)
            assertEquals("file:docs/Guide.md", canvas.summariesView.selected)

            chooseOnWord(canvas, summaryText(canvas, "file:ui/Canvas.kt"), "canvas", "search-segment")
            val (path, lines) = opened.single()
            assertEquals("ui/Canvas.kt", path)
            assertEquals(listOf(1), lines.before)
            assertTrue(lines.after.isEmpty())
        } finally {
            canvas.dispose()
        }
    }

    fun testSearchTabKeepsOnlyTheCitedSummaries() {
        val summaries = linkedSummaries()
        val tree = summaries.tree
        val canvas =
            NoteCanvas({}, {}).apply {
                setSize(1600, 900)
                summariesView.mode = ReviewSummariesMode.OUTLINE
                summariesView.expanded += tree.nodes.map { it.identity }
            }
        try {
            canvas.showNotes(CanvasState(emptyList(), summaries = SummariesCard(summaries, false, true)))
            relayout(canvas)
            chooseOnWord(canvas, summaryText(canvas, "root"), "hierarchy", "search-tab")
            assertEquals(2, canvas.tabs.tabCount)
            val tab = canvas.tabs.getComponentAt(1) as Container
            val rows = descendants(tab).mapNotNull { it.name }.filter { it.startsWith("summary:") }
            assertEquals(listOf("summary:root", "summary:directory:ui", "summary:file:ui/Canvas.kt", "summary:file:ui/Hierarchy.kt"), rows)
            val crumbs = descendants(tab).filter { it.name?.startsWith("summaries-crumb:") == true }
            assertEquals(
                listOf("Summaries", "“Removes the canvas and hierarchy views”"),
                crumbs.map {
                    (it as? JLabel)?.text
                        ?: (it as com.intellij.ui.components.ActionLink).text
                },
            )
        } finally {
            canvas.dispose()
        }
    }

    private fun canvas() =
        NoteCanvas({}, {}).apply {
            setSize(1000, 700)
            showNotes(CanvasState(listOf(note)))
        }

    private fun wheel(
        component: Component,
        at: Point,
        rotation: Int,
        modifiers: Int = InputEvent.CTRL_DOWN_MASK,
    ) = component.dispatchEvent(
        MouseWheelEvent(
            component,
            MouseEvent.MOUSE_WHEEL,
            1,
            modifiers,
            at.x,
            at.y,
            0,
            false,
            MouseWheelEvent.WHEEL_UNIT_SCROLL,
            3,
            rotation,
        ),
    )

    fun testHierarchyHasSingleHorizontalScrollbar() {
        val files =
            (1..20).map { index ->
                val path = "a/b/c/d/file$index.kt"
                ReviewFile(path, "/repo/$path", null, "modified", "@@ -1 +1 @@\n-old\n+new\n", "1")
            }
        val topics = files.fold(ReviewTopics(files)) { result, file -> result.assign(file.path, "Area>Module>Sub>Leaf") }
        val tree = buildSummaryTree(files)
        val summaries = ReviewSummaries(tree)
        val canvas = NoteCanvas({}, {}).apply { setSize(500, 400) }
        try {
            canvas.showNotes(
                CanvasState(
                    emptyList(),
                    summaries = SummariesCard(summaries, running = false, canRun = false, pages = setOf(CanvasTabKey.Hierarchy)),
                    topics = TopicsCard(topics, summaries, canRun = false),
                ),
            )
            // Topic Hierarchy
            canvas.focusCard(canvas.pageKeys.first { it is CanvasTabKey.TopicPage || it == CanvasTabKey.Topics })
            relayout(canvas)
            val topicOuter = canvas.tabs.selectedComponent as JScrollPane
            val topicHierarchy = descendants(canvas).filterIsInstance<ChangeTopicHierarchyPanel>().single()
            val topicBodyScroll = SwingUtilities.getAncestorOfClass(JScrollPane::class.java, topicHierarchy) as JScrollPane
            assertFalse("Topic Hierarchy outer horizontal scrollbar should be hidden", topicOuter.horizontalScrollBar.isVisible)
            assertFalse("Topic Hierarchy outer vertical scrollbar should be hidden", topicOuter.verticalScrollBar.isVisible)
            assertTrue("Topic Hierarchy body horizontal scrollbar should be visible", topicBodyScroll.horizontalScrollBar.isVisible)
            assertTrue(topicBodyScroll.horizontalScrollBar.maximum > topicBodyScroll.horizontalScrollBar.visibleAmount)

            // Summary Hierarchy
            canvas.focusCard(CanvasTabKey.Hierarchy)
            relayout(canvas)
            val summaryOuter = canvas.tabs.selectedComponent as JScrollPane
            val summaryHierarchy = descendants(canvas).filterIsInstance<ChangeSummaryHierarchyPanel>().single()
            val summaryBodyScroll = SwingUtilities.getAncestorOfClass(JScrollPane::class.java, summaryHierarchy) as JScrollPane
            assertFalse("Summary Hierarchy outer horizontal scrollbar should be hidden", summaryOuter.horizontalScrollBar.isVisible)
            assertFalse("Summary Hierarchy outer vertical scrollbar should be hidden", summaryOuter.verticalScrollBar.isVisible)
            assertTrue("Summary Hierarchy body horizontal scrollbar should be visible", summaryBodyScroll.horizontalScrollBar.isVisible)
            assertTrue(summaryBodyScroll.horizontalScrollBar.maximum > summaryBodyScroll.horizontalScrollBar.visibleAmount)
        } finally {
            canvas.dispose()
        }
    }

    fun testTopicHierarchyFoldAndUnfoldPreserveScrollPosition() {
        val files =
            (1..24).map { index ->
                val path = "src/area/sub/file$index.kt"
                ReviewFile(path, "/repo/$path", null, "modified", "@@ -1 +1 @@\n-old\n+new\n", "1")
            }
        val topics =
            files.foldIndexed(ReviewTopics(files)) { index, result, file ->
                if (index < 12) {
                    result.assign(file.path, "Storage>User>Auth")
                } else {
                    result.assign(file.path, "UI>Checkout>Payment")
                }
            }
        val tree = buildSummaryTree(files)
        val summaries = ReviewSummaries(tree)
        val canvas = NoteCanvas({}, {}).apply { setSize(500, 350) }
        try {
            canvas.showNotes(CanvasState(emptyList(), topics = TopicsCard(topics, summaries, canRun = false)))
            relayout(canvas)

            fun panel() = descendants(canvas).filterIsInstance<ChangeTopicHierarchyPanel>().single()

            fun bodyScroll() = SwingUtilities.getAncestorOfClass(JScrollPane::class.java, panel()) as JScrollPane

            fun click(component: Component) {
                component.dispatchEvent(MouseEvent(component, MouseEvent.MOUSE_CLICKED, 0, 0, 5, 5, 1, false, MouseEvent.BUTTON1))
                relayout(canvas)
                com.intellij.testFramework.PlatformTestUtil
                    .dispatchAllInvocationEventsInIdeEventQueue()
            }

            val initial = bodyScroll()
            val maxX = (initial.horizontalScrollBar.maximum - initial.horizontalScrollBar.visibleAmount).coerceAtLeast(0)
            val maxY = (initial.verticalScrollBar.maximum - initial.verticalScrollBar.visibleAmount).coerceAtLeast(0)
            val targetX = 80.coerceAtMost(maxX)
            val targetY = 180.coerceAtMost(maxY)
            assertTrue("Expected horizontal overflow", targetX > 0)
            assertTrue("Expected vertical overflow", targetY > 0)
            initial.viewport.viewPosition = Point(targetX, targetY)
            assertEquals(Point(targetX, targetY), initial.viewport.viewPosition)

            // Focus the toggle card via mouse click (must not jump scroll).
            val storageCard = panel().components.single { it.name == "topic:0:storage" }
            storageCard.dispatchEvent(MouseEvent(storageCard, MouseEvent.MOUSE_PRESSED, 0, 0, 5, 5, 1, false, MouseEvent.BUTTON1))
            val toggle = descendants(panel()).single { it.name == "toggle:1:storage > user" }
            click(toggle)
            val afterFold = bodyScroll().viewport.viewPosition
            assertEquals(targetX, afterFold.x)
            val maxAfterFoldY = (bodyScroll().viewport.viewSize.height - bodyScroll().viewport.extentSize.height).coerceAtLeast(0)
            assertEquals(targetY.coerceAtMost(maxAfterFoldY), afterFold.y)

            // Scroll down after folding and unfold again — scroll must stay preserved.
            val beforeUnfold = Point(targetX, maxAfterFoldY.coerceAtLeast(0))
            bodyScroll().viewport.viewPosition = beforeUnfold
            val unfoldToggle = descendants(panel()).single { it.name == "toggle:1:storage > user" }
            click(unfoldToggle)
            assertEquals(beforeUnfold, bodyScroll().viewport.viewPosition)
        } finally {
            canvas.dispose()
        }
    }

    fun testSummaryHierarchyFoldAndUnfoldPreserveScrollPosition() {
        val files =
            (1..24).map { index ->
                val folder = if (index <= 12) "alpha/nested/deep" else "beta/nested/deep"
                val path = "$folder/file$index.kt"
                ReviewFile(path, "/repo/$path", null, "modified", "@@ -1 +1 @@\n-old\n+new\n", "1")
            }
        val tree = buildSummaryTree(files)
        val summaries = ReviewSummaries(tree)
        val canvas = NoteCanvas({}, {}).apply { setSize(500, 350) }
        try {
            canvas.summariesView(CanvasTabKey.Hierarchy)?.let {
                it.selectLevel(ChangeSummariesViewState.branchLevels(tree), tree)
            }
            canvas.showNotes(
                CanvasState(
                    emptyList(),
                    summaries = SummariesCard(summaries, running = false, canRun = false, pages = setOf(CanvasTabKey.Hierarchy)),
                ),
            )
            canvas.focusCard(CanvasTabKey.Hierarchy)
            relayout(canvas)

            fun panel() = descendants(canvas).filterIsInstance<ChangeSummaryHierarchyPanel>().single()

            fun bodyScroll() = SwingUtilities.getAncestorOfClass(JScrollPane::class.java, panel()) as JScrollPane

            fun click(component: Component) {
                component.dispatchEvent(MouseEvent(component, MouseEvent.MOUSE_CLICKED, 0, 0, 5, 5, 1, false, MouseEvent.BUTTON1))
                relayout(canvas)
                com.intellij.testFramework.PlatformTestUtil
                    .dispatchAllInvocationEventsInIdeEventQueue()
            }

            val alphaToggleName =
                descendants(panel()).first { it.name?.startsWith("toggle:") == true && it.name!!.contains("alpha") }.name!!
            val initial = bodyScroll()
            val maxX = (initial.horizontalScrollBar.maximum - initial.horizontalScrollBar.visibleAmount).coerceAtLeast(0)
            val maxY = (initial.verticalScrollBar.maximum - initial.verticalScrollBar.visibleAmount).coerceAtLeast(0)
            val targetX = 80.coerceAtMost(maxX)
            val targetY = 200.coerceAtMost(maxY)
            assertTrue("Expected horizontal overflow", targetX > 0)
            assertTrue("Expected vertical overflow", targetY > 0)
            initial.viewport.viewPosition = Point(targetX, targetY)
            assertEquals(Point(targetX, targetY), initial.viewport.viewPosition)

            click(descendants(panel()).single { it.name == alphaToggleName })
            val afterFold = bodyScroll().viewport.viewPosition
            assertEquals(targetX, afterFold.x)
            val maxAfterFoldY = (bodyScroll().viewport.viewSize.height - bodyScroll().viewport.extentSize.height).coerceAtLeast(0)
            assertEquals(targetY.coerceAtMost(maxAfterFoldY), afterFold.y)

            val beforeUnfold = Point(targetX, maxAfterFoldY.coerceAtLeast(0))
            bodyScroll().viewport.viewPosition = beforeUnfold
            click(descendants(panel()).single { it.name == alphaToggleName })
            assertEquals(beforeUnfold, bodyScroll().viewport.viewPosition)
        } finally {
            canvas.dispose()
        }
    }

    fun testHierarchyMouseFocusDoesNotJumpScrollWhileKeyboardFocusRevealsHeading() {
        val files =
            (1..24).map { index ->
                val path = "src/file$index.kt"
                ReviewFile(path, "/repo/$path", null, "modified", "@@ -1 +1 @@\n-old\n+new\n", "1")
            }
        val topics = files.fold(ReviewTopics(files)) { result, file -> result.assign(file.path, "Storage>User") }
        val tree = buildSummaryTree(files)
        val summaries = ReviewSummaries(tree)
        val canvas = NoteCanvas({}, {}).apply { setSize(600, 350) }
        try {
            canvas.showNotes(CanvasState(emptyList(), topics = TopicsCard(topics, summaries, canRun = false)))
            relayout(canvas)
            val panel = descendants(canvas).filterIsInstance<ChangeTopicHierarchyPanel>().single()
            val bodyScroll = SwingUtilities.getAncestorOfClass(JScrollPane::class.java, panel) as JScrollPane
            val topLeaf = panel.components.single { it.name == "file:src/file1.kt" }
            bodyScroll.viewport.viewPosition = Point(0, 220)
            assertEquals(220, bodyScroll.viewport.viewPosition.y)

            // Mouse-caused focus on an off-screen card must not jump the scroll position.
            topLeaf.focusListeners.forEach {
                it.focusGained(FocusEvent(topLeaf, FocusEvent.FOCUS_GAINED, false, null, FocusEvent.Cause.MOUSE_EVENT))
            }
            assertEquals(220, bodyScroll.viewport.viewPosition.y)

            // Keyboard traversal focus (not restored, not mouse) still scrolls the card's heading into view.
            topLeaf.focusListeners.forEach {
                it.focusGained(FocusEvent(topLeaf, FocusEvent.FOCUS_GAINED, false, null, FocusEvent.Cause.TRAVERSAL_FORWARD))
            }
            assertTrue("Expected keyboard focus to reveal card heading", bodyScroll.viewport.viewPosition.y < 220)
        } finally {
            canvas.dispose()
        }
    }

    /** [block]'s heading stays visible while the hierarchy [inner] scrolls [block] past its top; [outer] has no scrollbars. */
    private fun assertHeadingStaysInView(
        outer: JScrollPane,
        inner: JScrollPane,
        block: Container,
        past: Int,
    ) {
        val heading = block.components.first()
        assertFalse("Hierarchy outer page should not scroll horizontally", outer.horizontalScrollBar.isVisible)
        assertFalse("Hierarchy outer page should not scroll vertically", outer.verticalScrollBar.isVisible)
        inner.verticalScrollBar.value = past.coerceAtLeast(120)
        assertTrue(heading.y > block.insets.top)
        assertTrue(SwingUtilities.convertPoint(heading, 0, 0, inner.viewport).y >= 0)
        assertTrue(heading.y + heading.height <= block.height - block.insets.bottom)
    }

    /** Check the laid out Swing text, including the wrapping performed when it is painted. */
    private fun assertWordFitsOnOneLine(
        text: javax.swing.text.JTextComponent,
        word: String,
    ) {
        val image = java.awt.image.BufferedImage(text.width, text.height, java.awt.image.BufferedImage.TYPE_INT_ARGB)
        val graphics = image.createGraphics()
        try {
            text.paint(graphics)
        } finally {
            graphics.dispose()
        }
        val start = text.text.indexOf(word)
        assertTrue(start >= 0)
        val first = text.modelToView2D(start)
        val last = text.modelToView2D(start + word.length - 1)
        assertEquals("Word was split across lines in ${text.text}", first.y, last.y, 0.01)
        assertTrue("Text is clipped vertically", last.maxY <= text.height)
    }
}
