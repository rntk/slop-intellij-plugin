package dev.insight.diff

import com.intellij.diff.util.Side
import com.intellij.openapi.editor.LogicalPosition
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.ui.InplaceButton
import com.intellij.ui.components.ActionLink
import dev.insight.callgraph.LineChange
import dev.insight.decisions.DecisionAnswer
import dev.insight.decisions.DecisionResponse
import dev.insight.decisions.DecisionUsage
import dev.insight.model.ReviewFile
import dev.insight.review.CanvasTabKey
import dev.insight.review.ReviewedFiles
import dev.insight.review.ui.NoteCanvas
import dev.insight.testing.descendants
import dev.insight.ui.FirstSizeSplitter
import java.awt.Container
import java.awt.event.ActionEvent
import java.awt.event.MouseEvent
import javax.swing.AbstractButton
import javax.swing.JCheckBox
import javax.swing.JComboBox
import javax.swing.JLabel

class CodeMoveCardTest : BasePlatformTestCase() {
    private val code = "fun validate(order: Order): Boolean {\n    val total = order.items.sumOf { it.price }\n    return total >= 0\n}\n"
    private val other =
        "fun format(order: Order): String {\n    val name = order.customer.name.uppercase()\n    return \"order for \$name\"\n}\n"
    private val kept = "class Service {\n    fun keep() = 1\n}\n"

    private fun files(): List<ReviewFile> {
        val before = kept + code + other
        return listOf(
            ReviewFile(
                "Service.kt",
                "/Service.kt",
                null,
                "modified",
                reviewPatch(before, kept, listOf(LineChange(3, 11, 3, 3))),
                "Service.kt",
                before,
                kept,
            ),
            ReviewFile(
                "Validator.kt",
                "/Validator.kt",
                null,
                "added",
                reviewPatch("", code, listOf(LineChange(0, 0, 0, 4))),
                "Validator.kt",
                "",
                code,
            ),
            ReviewFile(
                "Format.kt",
                "/Format.kt",
                null,
                "added",
                reviewPatch("", other, listOf(LineChange(0, 0, 0, 4))),
                "Format.kt",
                "",
                other,
            ),
        )
    }

    fun testClickingTheChartShowsTheSourceAndDestinationDiffsBesideIt() {
        val files = files()
        var removed = 0
        val opened = mutableListOf<String>()
        val wallScopes = mutableListOf<List<String>>()
        val documents = mutableListOf<Pair<String, MovedBlock?>>()
        val cards =
            DiffCanvasCards(
                { opened += it },
                project,
                openMovesOnWall = { wallScopes += it.map(ReviewFile::path) },
                metricActions =
                    MetricCardActions(
                        removePage = { if (it == CanvasTabKey.MovePage.CHART) removed++ },
                        openMovesDocument = { source, block -> documents += source to block },
                    ),
            )
        val canvas = NoteCanvas({}, {}, extension = cards)
        try {
            val moves = codeMoves(files)
            canvas.showNotes(cards, DiffCanvasContent(wordFiles = files, moves = moves))
            assertEquals("Moved code", canvas.tabs.getTitleAt(0))
            val chart = descendants(canvas).filterIsInstance<CodeMoveChart>().single()
            assertNull(chart.focus)
            // The largest move is shown first: the source file's diff above the destination's, at the moved lines.
            val first = detail(canvas)
            assertEquals(MoveSelection("Service.kt", "Validator.kt"), chart.selected)
            assertEquals(listOf("Service.kt", "Validator.kt"), first.shown.map { it.file.path })
            assertEquals(4..6, first.block?.fromLines)
            assertTrue(
                first.shown[0]
                    .editors(Side.LEFT)
                    .single()
                    .markupModel.allHighlighters
                    .isNotEmpty(),
            )
            assertTrue(
                first.shown[1]
                    .editors(Side.RIGHT)
                    .single()
                    .markupModel.allHighlighters
                    .isNotEmpty(),
            )

            val link = chart.links.single { it.selection.target == "Format.kt" }
            clickAt(chart, (link.from.y + link.to.y) / 2)
            assertEquals(MoveSelection("Service.kt", "Format.kt"), chart.selected)
            val second = detail(canvas)
            assertEquals(listOf("Service.kt", "Format.kt"), second.shown.map { it.file.path })
            (descendants(canvas).single { it.name == "move-open-wall" } as ActionLink).doClick()
            assertEquals(listOf("Service.kt", "Format.kt"), wallScopes.last())
            (descendants(canvas).single { it.name == "move-open-document" } as ActionLink).doClick()
            assertEquals("Service.kt" to second.block, documents.last())
            assertTrue("The replaced viewers are released", first.shown.isEmpty())
            assertEquals("In place, without another tab", 1, canvas.tabs.tabCount)

            // A rebuild keeps the chosen move and its viewers.
            canvas.showNotes(cards, DiffCanvasContent(wordFiles = files, moves = moves))
            assertSame(second, detail(canvas))
            assertEquals(MoveSelection("Service.kt", "Format.kt"), descendants(canvas).filterIsInstance<CodeMoveChart>().single().selected)

            @Suppress("UNCHECKED_CAST")
            (descendants(canvas).single { it.name == "move-focus" } as JComboBox<String?>).selectedItem = "Service.kt"
            val fan = descendants(canvas).filterIsInstance<CodeMoveChart>().single()
            assertEquals("Service.kt", fan.focus)
            val stayed = fan.links.single { it.to.label.endsWith("Stayed") }
            fan.dispatchEvent(
                MouseEvent(fan, MouseEvent.MOUSE_CLICKED, 0, 0, stayed.to.bounds.x + 2, stayed.to.y, 1, false, MouseEvent.BUTTON1),
            )
            assertEquals(listOf("Service.kt"), detail(canvas).shown.map { it.file.path })
            (descendants(canvas).single { it.name == "move-open-wall" } as ActionLink).doClick()
            assertEquals(listOf("Service.kt"), wallScopes.last())
            (descendants(canvas).single { it.name == "move-open-document" } as ActionLink).doClick()
            assertEquals("Service.kt" to null, documents.last())

            descendants(canvas).filterIsInstance<InplaceButton>().single { it.toolTipText == "Remove moved code" }.doClick()
            assertEquals(1, removed)
            val last = detail(canvas)
            canvas.showNotes(cards, DiffCanvasContent(wordFiles = files, moves = CodeMoves(emptyList())))
            assertTrue(descendants(canvas).none { it is CodeMoveChart })
            assertTrue("Viewers are released when the moves change", last.shown.isEmpty())
        } finally {
            Disposer.dispose(canvas)
        }
    }

    fun testDraggingTheDividerResizesTheChartAndKeepsItsWidthAcrossRebuilds() {
        val files = files()
        val cards = DiffCanvasCards({}, project)
        val canvas = NoteCanvas({}, {}, extension = cards)
        try {
            val moves = codeMoves(files)

            fun show() = canvas.showNotes(cards, DiffCanvasContent(wordFiles = files, moves = moves))

            fun split() = descendants(canvas).single { it.name == "move-split" } as FirstSizeSplitter
            show()
            val split = split()
            val card = split.preferredSize
            split.size = card
            split.doLayout()
            val chart = descendants(canvas).filterIsInstance<CodeMoveChart>().single()
            val before = split.firstSize
            assertEquals(before, chart.chartWidth)
            val selected = chart.selected
            val columns =
                chart.nodes
                    .last()
                    .bounds.x

            val divider = split.components.single { it.name == "first-size-splitter-divider" }
            for ((type, x) in listOf(MouseEvent.MOUSE_PRESSED to 2, MouseEvent.MOUSE_DRAGGED to 202)) {
                divider.dispatchEvent(MouseEvent(divider, type, 0, MouseEvent.BUTTON1_DOWN_MASK, x, 5, 1, false, MouseEvent.BUTTON1))
            }
            assertEquals(before + 200, split.firstSize)
            assertEquals(before + 200, chart.chartWidth)
            assertTrue(
                "The columns spread over the new width",
                chart.nodes
                    .last()
                    .bounds.x > columns,
            )
            assertEquals(selected, chart.selected)

            show()
            assertEquals(before + 200, split().firstSize)
            assertEquals(before + 200, descendants(canvas).filterIsInstance<CodeMoveChart>().single().chartWidth)
            assertEquals("The card keeps its size", card, split().preferredSize)
        } finally {
            Disposer.dispose(canvas)
        }
    }

    fun testVerifyAsksTheDecisionsApiAndKeepsTheVerdictAcrossSelections() {
        val files = files()
        var requests = 0
        val cards =
            DiffCanvasCards(
                {},
                project,
                metricActions =
                    MetricCardActions(
                        decisions = {
                            { request ->
                                requests++
                                DecisionResponse(
                                    "jev",
                                    request.questions.keys.associateWith { DecisionAnswer.Noul(0.1, 0.8) },
                                    DecisionUsage(1, 1),
                                )
                            }
                        },
                    ),
            )
        val canvas = NoteCanvas({}, {}, extension = cards)
        try {
            val moves = codeMoves(files)
            canvas.showNotes(cards, DiffCanvasContent(wordFiles = files, moves = moves))
            val verify = descendants(canvas).single { it.name == "move-verify" } as ActionLink
            assertEquals("Verify move", verify.text)
            assertFalse("No verdict before asking", descendants(canvas).single { it.name == "move-verdict" }.isVisible)

            verify.doClick()
            PlatformTestUtil.waitWithEventsDispatching("The move is not verified", { verdict(canvas).text.startsWith("Likely") }, 10)
            assertEquals("Likely not a move · 10%", verdict(canvas).text)
            assertEquals("Check again", (descendants(canvas).single { it.name == "move-verify" } as ActionLink).text)

            // Another move has its own Verify action; coming back shows the kept verdict without asking again.
            val chart = descendants(canvas).filterIsInstance<CodeMoveChart>().single()
            val other = chart.links.single { it.selection.target == "Format.kt" }
            val first = chart.selected!!
            clickAt(chart, (other.from.y + other.to.y) / 2)
            assertFalse(verdict(canvas).isVisible)
            val back = chart.links.single { it.selection == first }
            clickAt(chart, (back.from.y + back.to.y) / 2)
            assertEquals("Likely not a move · 10%", verdict(canvas).text)
            assertEquals(1, requests)
        } finally {
            Disposer.dispose(canvas)
        }
    }

    fun testTheDocumentVerifiesAllMovesOfItsFileForTheChartToo() {
        val files = files()
        val cards =
            DiffCanvasCards(
                {},
                project,
                metricActions =
                    MetricCardActions(
                        decisions = {
                            { request ->
                                DecisionResponse(
                                    "jev",
                                    request.questions.keys.associateWith { DecisionAnswer.Noul(0.82, 0.9) },
                                    DecisionUsage(1, 1),
                                )
                            }
                        },
                    ),
            )
        val canvas = NoteCanvas({}, {}, extension = cards)
        try {
            val pages = setOf(CanvasTabKey.MovePage.CHART, CanvasTabKey.MovePage.DOCUMENT)
            canvas.showNotes(cards, DiffCanvasContent(wordFiles = files, moves = codeMoves(files), movePages = pages))
            val view = descendants(canvas).filterIsInstance<MovesDocumentView>().single()
            val button = descendants(view).single { it.name == "moves-document-verify" } as AbstractButton
            button.doClick()
            PlatformTestUtil.waitWithEventsDispatching("Not verified", { button.text == "Check again" }, 10)
            val panel = view.panel!!
            assertTrue(panel.items.all { panel.verdict(it.index)?.moved == 0.82 })
            assertEquals("Likely moved · 82%", verdict(canvas).text)
        } finally {
            Disposer.dispose(canvas)
        }
    }

    fun testChartClicksScrollBothDiffsToTheChosenCode() = checkChartScrolling(patchOnly = false)

    fun testChartClicksScrollPatchOnlyDiffsToTheRowsOfTheChosenCode() = checkChartScrolling(patchOnly = true)

    private fun checkChartScrolling(patchOnly: Boolean) {
        fun filler(name: String) = (1..150).joinToString("") { "val $name$it = compute$name($it)\n" }
        val gone = "fun obsolete(): String {\n    val legacy = \"unused legacy text\"\n    return legacy.reversed()\n}\n"
        val head = filler("head")
        val middle = filler("middle")
        val tail = filler("tail")
        val before = head + code + middle + gone + tail
        val after = head + middle + tail
        val targetBefore = filler("first") + filler("second")
        val targetAfter = filler("first") + code + filler("second")
        val files =
            listOf(
                ReviewFile(
                    "Service.kt",
                    "/Service.kt",
                    null,
                    "modified",
                    reviewPatch(before, after, listOf(LineChange(150, 154, 150, 150), LineChange(304, 308, 300, 300))),
                    "Service.kt",
                    before,
                    after,
                ),
                ReviewFile(
                    "Validator.kt",
                    "/Validator.kt",
                    null,
                    "modified",
                    reviewPatch(targetBefore, targetAfter, listOf(LineChange(150, 150, 150, 154))),
                    "Validator.kt",
                    targetBefore,
                    targetAfter,
                ),
            ).map { if (patchOnly) it.copy(before = null, after = null, textOmitted = true) else it }
        val cards = DiffCanvasCards({}, project)
        val canvas = NoteCanvas({}, {}, extension = cards)
        try {
            canvas.showNotes(cards, DiffCanvasContent(wordFiles = files, moves = codeMoves(files)))

            fun chart() = descendants(canvas).filterIsInstance<CodeMoveChart>().single()

            fun layOut(component: Container) {
                component.doLayout()
                component.components.filterIsInstance<Container>().forEach(::layOut)
            }

            fun awaitLine(
                index: Int,
                side: Side,
                line: Int,
            ) {
                val file = detail(canvas).shown[index].file
                val shownSide = if (patchOnly) Side.RIGHT else side
                val row = if (patchOnly) rowsInPatch(file.patch, side == Side.LEFT, line..line).single() else line
                // The viewers get their size only after they are created, as when the card is opened.
                detail(canvas).let {
                    it.setSize(900, 700)
                    layOut(it)
                }
                PlatformTestUtil.waitWithEventsDispatching(
                    "Diff $index does not show line $line",
                    {
                        val editor = detail(canvas).shown[index].editors(shownSide).single()
                        val y = editor.logicalPositionToXY(LogicalPosition(row - 1, 0)).y
                        val area = editor.scrollingModel.visibleArea
                        area.height > 0 && editor.caretModel.logicalPosition.line == row - 1 && y in area.y until area.y + area.height
                    },
                    10,
                )
            }
            awaitLine(0, Side.LEFT, 151)
            awaitLine(1, Side.RIGHT, 151)

            // Clicking the shown move again returns both diffs to it.
            val shown = detail(canvas)
            shown.shown.flatMap { it.editors }.forEach { it.scrollingModel.scrollVertically(0) }
            val link = chart().links.single()
            clickAt(chart(), (link.from.y + link.to.y) / 2)
            assertSame(shown, detail(canvas))
            awaitLine(0, Side.LEFT, 151)
            awaitLine(1, Side.RIGHT, 151)

            @Suppress("UNCHECKED_CAST")
            (descendants(canvas).single { it.name == "move-focus" } as JComboBox<String?>).selectedItem = "Service.kt"
            val removed = chart().links.single { it.to.label.endsWith("Removed") }
            clickAt(chart(), (removed.from.y + removed.to.y) / 2)
            assertEquals(SourcePart.REMOVED, chart().selected?.part)
            awaitLine(0, Side.LEFT, 305)
        } finally {
            Disposer.dispose(canvas)
        }
    }

    /** Clicks halfway across [chart], where the links between the two columns run. */
    private fun clickAt(
        chart: CodeMoveChart,
        y: Int,
    ) = chart.dispatchEvent(
        MouseEvent(chart, MouseEvent.MOUSE_CLICKED, 0, 0, chart.preferredSize.width / 2, y, 1, false, MouseEvent.BUTTON1),
    )

    private fun verdict(canvas: Container) = descendants(canvas).single { it.name == "move-verdict" } as JLabel

    fun testMovesCardShowsLoadingStateUntilMovesArrive() {
        val files = files()
        val cards = DiffCanvasCards({}, project)
        val canvas = NoteCanvas({}, {}, extension = cards)
        try {
            canvas.showNotes(cards, DiffCanvasContent(wordFiles = files, moves = null, movePages = setOf(CanvasTabKey.MovePage.CHART)))
            assertEquals("Moved code", canvas.tabs.getTitleAt(0))
            assertTrue(descendants(canvas).any { it.name == "moves-loading" })
            assertTrue(descendants(canvas).none { it is CodeMoveChart })

            val content = DiffCanvasContent(wordFiles = files, moves = codeMoves(files), movePages = setOf(CanvasTabKey.MovePage.CHART))
            canvas.showNotes(cards, content)
            assertTrue(descendants(canvas).none { it.name == "moves-loading" })
            assertEquals(1, descendants(canvas).count { it is CodeMoveChart })
        } finally {
            Disposer.dispose(canvas)
        }
    }

    fun testTheMovePagesCloseSeparatelyAndShareTheUnviewedFilter() {
        val files = files()
        val removed = mutableListOf<CanvasTabKey>()
        val reviewed = ReviewedFiles().apply { restore(files) }
        val cards = DiffCanvasCards({}, project, metricActions = MetricCardActions(removePage = { removed += it }))
        val canvas = NoteCanvas({}, {}, reviewed = reviewed, extension = cards)
        try {
            val moves = codeMoves(files)
            val both = setOf(CanvasTabKey.MovePage.CHART, CanvasTabKey.MovePage.DOCUMENT)

            fun show(pages: Set<CanvasTabKey.MovePage>) {
                canvas.showNotes(cards, DiffCanvasContent(wordFiles = files, moves = moves, movePages = pages))
                canvas.setSize(1400, 800)

                fun layOut(component: Container) {
                    component.doLayout()
                    component.components.filterIsInstance<Container>().forEach(::layOut)
                }
                layOut(canvas)
            }

            fun charts() = descendants(canvas).filterIsInstance<CodeMoveChart>()

            fun documents() = descendants(canvas).filterIsInstance<MovesDocumentPanel>()

            fun box(name: String) = descendants(canvas).single { it.name == name } as JCheckBox
            show(both)
            assertEquals(1, charts().size)
            val view = descendants(canvas).filterIsInstance<MovesDocumentView>().single()

            // Toggled in either page, both follow, also while no file is viewed yet.
            box("moves-document-only-unviewed").doClick()
            assertTrue(box("move-only-unviewed").isSelected)
            box("move-only-unviewed").doClick()
            assertFalse(box("moves-document-only-unviewed").isSelected)

            view.panel!!.align(1, null, null)
            val source = descendants(canvas).single { it.name == "moves-document-file" } as JComboBox<*>
            val shown = (source.selectedItem as DocumentFile).path

            (descendants(canvas).single { it.name == "moves-document-remove" } as InplaceButton).doClick()
            descendants(canvas).filterIsInstance<InplaceButton>().single { it.toolTipText == "Remove moved code" }.doClick()
            assertEquals(listOf(CanvasTabKey.MovePage.DOCUMENT, CanvasTabKey.MovePage.CHART), removed)

            show(setOf(CanvasTabKey.MovePage.CHART))
            assertEquals(1, charts().size)
            assertTrue(documents().isEmpty())
            assertNull("The closed page holds no documents", view.panel)

            show(setOf(CanvasTabKey.MovePage.DOCUMENT))
            assertTrue(charts().isEmpty())
            assertTrue(descendants(canvas).none { it is CodeMoveDetail })
            assertSame(view, descendants(canvas).filterIsInstance<MovesDocumentView>().single())
            assertEquals(1, documents().single().selectedIndex())
            val again = descendants(canvas).single { it.name == "moves-document-file" } as JComboBox<*>
            assertEquals(shown, (again.selectedItem as DocumentFile).path)
        } finally {
            Disposer.dispose(canvas)
        }
    }

    fun testMarkingAFileInTheDocumentUpdatesTheReviewAndTheFilter() {
        val files = files()
        val reviewed = ReviewedFiles().apply { restore(files) }
        val cards = DiffCanvasCards({}, project)
        val canvas = NoteCanvas({}, {}, reviewed = reviewed, extension = cards)
        try {
            val pages = setOf(CanvasTabKey.MovePage.DOCUMENT)
            canvas.showNotes(cards, DiffCanvasContent(wordFiles = files, moves = codeMoves(files), movePages = pages))

            fun panel() = descendants(canvas).filterIsInstance<MovesDocumentPanel>().single()
            val shown = panel()
            assertEquals(listOf("Service.kt"), shown.mainPane.sectionPaths())
            shown.mainPane.toggleViewed("Service.kt")
            assertTrue(reviewed.isReviewed("Service.kt"))
            assertSame("Marks don't rebuild the documents", shown, panel())
            shown.mainPane.toggleViewed("Service.kt")
            assertFalse(reviewed.isReviewed("Service.kt"))

            (descendants(canvas).single { it.name == "moves-document-only-unviewed" } as JCheckBox).doClick()
            assertEquals(setOf("Validator.kt", "Format.kt"), panel().relatedPane.sectionPaths().toSet())
            panel().relatedPane.toggleViewed("Validator.kt")
            assertTrue(reviewed.isReviewed("Validator.kt"))
            assertEquals(listOf("Format.kt"), panel().relatedPane.sectionPaths())

            (descendants(canvas).single { it.name == "moves-document-mark-all" } as AbstractButton).doClick()
            assertTrue(files.all { reviewed.isReviewed(it.path) })
            assertTrue(descendants(canvas).any { it.name == "moves-document-empty-unviewed" })
        } finally {
            Disposer.dispose(canvas)
        }
    }

    fun testFilesCanBeMarkedAsViewedInTheChart() {
        val files = files()
        val reviewed = ReviewedFiles().apply { restore(files) }
        val cards = DiffCanvasCards({}, project)
        val canvas = NoteCanvas({}, {}, reviewed = reviewed, extension = cards)
        try {
            val pages = setOf(CanvasTabKey.MovePage.CHART, CanvasTabKey.MovePage.DOCUMENT)
            canvas.showNotes(cards, DiffCanvasContent(wordFiles = files, moves = codeMoves(files), movePages = pages))

            fun chart() = descendants(canvas).filterIsInstance<CodeMoveChart>().single()

            fun box(path: String) = descendants(canvas).single { it.name == "move-viewed:$path" } as JCheckBox

            fun button(name: String) = descendants(canvas).single { it.name == name } as AbstractButton

            fun viewed() = files.map { it.path }.filter(reviewed::isReviewed).toSet()
            val chart = chart()
            val shown = detail(canvas)

            // Either diff's file, above the diff.
            box("Service.kt").doClick()
            box("Validator.kt").doClick()
            assertEquals(setOf("Service.kt", "Validator.kt"), viewed())
            assertEquals(2, chart.nodes.count(chart::isViewed))
            assertSame("Marks don't rebuild the chart", chart, chart())
            assertSame(shown, detail(canvas))

            // Without a pointer, V marks the file selected by the keyboard.
            fun press(action: String) = chart.actionMap.get(action).actionPerformed(ActionEvent(chart, 0, action))
            press("move-chart-viewed")
            assertEquals("No file selected, no mark changed", setOf("Service.kt", "Validator.kt"), viewed())
            press("insight.item.next")
            press("insight.item.next")
            assertTrue(chart.accessibleContext.accessibleDescription.contains("Format.kt"))
            press("move-chart-viewed")
            assertEquals(files.map { it.path }.toSet(), viewed())
            assertEquals("Mark all unviewed", button("move-mark-all").text)
            assertEquals("The document follows", "Mark all unviewed", button("moves-document-mark-all").text)
            press("insight.item.next")
            assertTrue(chart.accessibleContext.accessibleDescription.contains("Validator.kt"))
            press("move-chart-viewed")
            assertFalse(box("Validator.kt").isSelected)
            assertEquals("Mark all viewed", button("move-mark-all").text)

            button("moves-document-mark-all").doClick()
            assertTrue("The chart follows the document", box("Validator.kt").isSelected)
            button("move-mark-all").doClick()
            assertEquals(emptySet<String>(), viewed())

            // With the filter on, a marked file's moves leave the chart.
            button("move-only-unviewed").doClick()
            box("Validator.kt").doClick()
            assertEquals(listOf("Format.kt"), chart().links.map { it.selection.target })
            button("move-mark-all").doClick()
            assertEquals("Files hidden by the filter keep their marks", files.map { it.path }.toSet(), viewed())
            assertTrue(descendants(canvas).any { it.name == "moves-empty-unviewed" })
        } finally {
            Disposer.dispose(canvas)
        }
    }

    private fun detail(canvas: Container) = descendants(canvas).filterIsInstance<CodeMoveDetail>().single()

    fun testShowOnlyUnviewedFiltersMovesAndPreservesVerdicts() {
        val files = files()
        val reviewed = ReviewedFiles().apply { restore(files) }
        val cards =
            DiffCanvasCards(
                {},
                project,
                metricActions =
                    MetricCardActions(
                        decisions = {
                            { request ->
                                DecisionResponse(
                                    "jev",
                                    request.questions.keys.associateWith { DecisionAnswer.Noul(0.82, 0.9) },
                                    DecisionUsage(1, 1),
                                )
                            }
                        },
                    ),
            )
        val canvas = NoteCanvas({}, {}, reviewed = reviewed, extension = cards)
        try {
            val moves = codeMoves(files)
            canvas.showNotes(cards, DiffCanvasContent(wordFiles = files, moves = moves))
            val initialChart = descendants(canvas).filterIsInstance<CodeMoveChart>().single()
            assertEquals(setOf("Validator.kt", "Format.kt"), initialChart.links.mapNotNull { it.selection.target }.toSet())

            // Verify Format.kt before filtering so we confirm the verdict survives filter toggles.
            val formatLink = initialChart.links.single { it.selection.target == "Format.kt" }
            clickAt(initialChart, (formatLink.from.y + formatLink.to.y) / 2)
            (descendants(canvas).single { it.name == "move-verify" } as ActionLink).doClick()
            PlatformTestUtil.waitWithEventsDispatching("Format move verified", { verdict(canvas).text.startsWith("Likely") }, 10)
            assertEquals("Likely moved · 82%", verdict(canvas).text)

            // Mark Validator.kt viewed and enable "Show only unviewed": only Service.kt -> Format.kt remains.
            reviewed.set(listOf("Validator.kt"), true)
            (descendants(canvas).single { it.name == "move-only-unviewed" } as JCheckBox).doClick()
            val filteredChart = descendants(canvas).filterIsInstance<CodeMoveChart>().single()
            assertEquals(listOf("Format.kt"), filteredChart.links.mapNotNull { it.selection.target })
            assertEquals("Likely moved · 82%", verdict(canvas).text)
            @Suppress("UNCHECKED_CAST")
            val focusBox = descendants(canvas).single { it.name == "move-focus" } as JComboBox<String?>
            assertEquals(listOf(null, "Format.kt", "Service.kt"), (0 until focusBox.itemCount).map(focusBox::getItemAt))

            // Mark Format.kt viewed and sync: empty state shows, viewers are released, and toggle remains accessible.
            val previousDetail = detail(canvas)
            reviewed.set(listOf("Format.kt"), true)
            cards.syncReviewed()
            assertTrue(descendants(canvas).any { it.name == "moves-empty-unviewed" })
            assertTrue(descendants(canvas).none { it is CodeMoveChart })
            assertTrue("Viewers are released when all moves are hidden", previousDetail.shown.isEmpty())

            // Toggle off: all moves reappear with the kept verdict on Format.kt.
            val toggle = descendants(canvas).single { it.name == "move-only-unviewed" } as JCheckBox
            assertTrue(toggle.isVisible)
            assertTrue(toggle.isSelected)
            toggle.doClick()
            val restoredChart = descendants(canvas).filterIsInstance<CodeMoveChart>().single()
            assertEquals(setOf("Validator.kt", "Format.kt"), restoredChart.links.mapNotNull { it.selection.target }.toSet())
            assertEquals("Likely moved · 82%", verdict(canvas).text)
        } finally {
            Disposer.dispose(canvas)
        }
    }

    fun testMultiBlockMoveShowsSelectedBlockVerdictBesideSelector() {
        val gap = (1..10).joinToString("\n") { "val untouchedLine$it = $it * 2" }
        val inserted = (1..5).joinToString("\n") { "val insertedLine$it = $it + 10" } + "\n"
        val before = kept + code + gap + "\n" + other
        val after = gap + "\n" + code + inserted + other
        val files =
            listOf(
                ReviewFile(
                    "Old.kt",
                    "/Old.kt",
                    null,
                    "modified",
                    reviewPatch(before, kept + gap + "\n", listOf(LineChange(3, 7, 3, 3), LineChange(17, 21, 13, 13))),
                    "Old.kt",
                    before,
                    kept + gap + "\n",
                ),
                ReviewFile(
                    "New.kt",
                    "/New.kt",
                    null,
                    "modified",
                    reviewPatch(gap + "\n", after, listOf(LineChange(10, 10, 10, 23))),
                    "New.kt",
                    gap + "\n",
                    after,
                ),
            )
        val moves = codeMoves(files)
        assertEquals("Expected two separate moved blocks", 2, moves.blocks.size)
        var documentBlock: MovedBlock? = null

        val cards =
            DiffCanvasCards(
                {},
                project,
                metricActions =
                    MetricCardActions(
                        openMovesDocument = { _, block -> documentBlock = block },
                        decisions = {
                            { request ->
                                DecisionResponse(
                                    "jev",
                                    mapOf(
                                        "block_1" to DecisionAnswer.Noul(0.87, 0.9),
                                        "block_2" to DecisionAnswer.Noul(0.12, 0.8),
                                    ).filterKeys { it in request.questions },
                                    DecisionUsage(1, 1),
                                )
                            }
                        },
                    ),
            )
        val canvas = NoteCanvas({}, {}, extension = cards)
        try {
            canvas.showNotes(cards, DiffCanvasContent(wordFiles = files, moves = moves))
            @Suppress("UNCHECKED_CAST")
            val picker = descendants(canvas).single { it.name == "move-block" } as JComboBox<MovedBlock>
            assertEquals(2, picker.itemCount)
            val blockVerdict = descendants(canvas).single { it.name == "move-block-verdict" } as JLabel
            assertFalse("No per-block verdict before verifying", blockVerdict.isVisible)

            (descendants(canvas).single { it.name == "move-verify" } as ActionLink).doClick()
            PlatformTestUtil.waitWithEventsDispatching("Both blocks verified", { blockVerdict.isVisible }, 10)
            assertEquals("Likely moved · 87%", blockVerdict.text)
            assertEquals("(1 of 2 blocks likely moved)", verdict(canvas).text)

            picker.selectedIndex = 1
            (descendants(canvas).single { it.name == "move-open-document" } as ActionLink).doClick()
            assertEquals("The document opens at the shown block", picker.selectedItem, documentBlock)
            assertTrue(blockVerdict.isVisible)
            assertEquals("Likely not a move · 12%", blockVerdict.text)
            assertEquals("(1 of 2 blocks likely moved)", verdict(canvas).text)
        } finally {
            Disposer.dispose(canvas)
        }
    }
}
