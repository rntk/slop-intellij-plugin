package dev.insight.diff

import com.intellij.openapi.util.Disposer
import dev.insight.graph.SymbolKind
import dev.insight.model.ReviewFile
import dev.insight.review.CanvasTabKey
import dev.insight.review.ui.NoteCanvas
import dev.insight.testing.descendants
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.awt.Container
import java.awt.event.MouseEvent
import java.awt.image.BufferedImage
import javax.swing.JComboBox
import javax.swing.JLabel

class SemanticChangesViewTest {
    private fun file(path: String) = ReviewFile(path, "/$path", null, "modified", "", path)

    private val modified =
        DeclarationMetrics(
            "a.kt",
            "A.run",
            SymbolKind.FUNCTION,
            5,
            mapOf(Metric.CYCLOMATIC to 3, Metric.BRANCHES to 2, Metric.LOOPS to 1, Metric.CODE_LINES to 10),
            mapOf(Metric.CYCLOMATIC to 6, Metric.BRANCHES to 5, Metric.CODE_LINES to 12),
        )
    private val added =
        DeclarationMetrics(
            "a.kt",
            "A.fresh",
            SymbolKind.FUNCTION,
            20,
            null,
            mapOf(
                Metric.CYCLOMATIC to 2,
                Metric.BRANCHES to 1,
                Metric.CODE_LINES to 4,
            ),
        )
    private val removed =
        DeclarationMetrics("a.kt", "A.gone", SymbolKind.FUNCTION, 30, mapOf(Metric.CYCLOMATIC to 4, Metric.CODE_LINES to 6), null)
    private val owner = DeclarationMetrics("a.kt", "A", SymbolKind.CLASS, 1, mapOf(Metric.CYCLOMATIC to 1), mapOf(Metric.CYCLOMATIC to 9))

    private val changes =
        SemanticChanges(
            listOf(
                FileMetrics(
                    "a.kt",
                    "modified",
                    mapOf(
                        Metric.BRANCHES to 2,
                        Metric.LOOPS to 1,
                        Metric.CYCLOMATIC to 3,
                        Metric.CODE_LINES to 20,
                        Metric.COMMENT_LINES to 0,
                    ),
                    mapOf(Metric.BRANCHES to 5, Metric.CYCLOMATIC to 6, Metric.CODE_LINES to 22, Metric.COMMENT_LINES to 0),
                    listOf(owner, modified, added, removed),
                ),
                FileMetrics("b.kt", "added", null, mapOf(Metric.TODOS to 2, Metric.CODE_LINES to 3), emptyList()),
                FileMetrics("logo.png", "modified", null, null, emptyList(), skipped = "binary file"),
            ),
        )

    @Test
    fun testConstructChangesSumDeclarationDeltasAndFallBackToFileDeltas() {
        val words = constructChanges(changes)
        assertEquals(
            listOf(
                WordChange("if", 0, 4, setOf("a.kt")),
                WordChange("TODO", 0, 2, setOf("b.kt")),
                WordChange("loop", 1, 0, setOf("a.kt")),
            ),
            words.words,
        )
        assertEquals(1, words.removedWords)
        assertEquals(6, words.addedWords)
        assertTrue(
            "unchanged and non-construct metrics are omitted",
            words.words.none {
                it.word == "cyclomatic complexity" ||
                    it.word == "return"
            },
        )
        assertTrue(constructChanges(SemanticChanges(emptyList())).words.isEmpty())
    }

    @Test
    fun testMetricsAndComplexityHaveSeparateTabs() {
        val opened = mutableListOf<String>()
        val directories = mutableListOf<List<String>>()
        val files = listOf(file("a.kt"), file("b.kt"))
        val cards = DiffCanvasCards({ opened += it }, openDirectoryDiff = { directories += it.map { f -> f.path } })
        val canvas = NoteCanvas({ opened += it }, {}, extension = cards).apply { setSize(1200, 800) }
        try {
            canvas.showNotes(
                cards,
                DiffCanvasContent(
                    wordFiles = files,
                    semantic = SemanticResult.Ready(changes),
                    metricPages = setOf(CanvasTabKey.MetricPage.METRICS, CanvasTabKey.MetricPage.COMPLEXITY),
                ),
            )
            assertEquals(2, canvas.tabs.tabCount)
            assertEquals("Metrics · Overview", canvas.tabs.getTitleAt(0))
            assertEquals("Metrics · Complexity", canvas.tabs.getTitleAt(1))
            val overview = canvas.tabs.getComponentAt(0) as Container
            val skipped = descendants(overview).filterIsInstance<JLabel>().single { it.name == "semantic-skipped" }
            assertEquals("1 file skipped", skipped.text)
            assertTrue(skipped.toolTipText.contains("logo.png"))

            val table = descendants(canvas).filterIsInstance<SemanticMetricsTable>().single()

            fun click(metric: Metric) {
                val index = table.rows().indexOfFirst { it.metric == metric }
                val bounds = table.rowBounds(index)
                table.dispatchEvent(
                    MouseEvent(
                        table,
                        MouseEvent.MOUSE_CLICKED,
                        0,
                        0,
                        bounds.centerX.toInt(),
                        bounds.centerY.toInt(),
                        1,
                        false,
                        MouseEvent.BUTTON1,
                    ),
                )
            }
            click(Metric.TODOS)
            assertEquals(listOf("b.kt"), opened)
            click(Metric.CODE_LINES)
            assertEquals(listOf(listOf("a.kt", "b.kt")), directories)

            canvas.focusCard(CanvasTabKey.MetricPage.COMPLEXITY)
            assertTrue(descendants(canvas.tabs.selectedComponent as Container).none { it is SemanticMetricsTable })
            assertEquals(Metric.CYCLOMATIC, descendants(canvas).filterIsInstance<SemanticComplexityChart>().single().metric)
            @Suppress("UNCHECKED_CAST")
            val selector = descendants(canvas).filterIsInstance<JComboBox<*>>().single { it.name == "semantic-metric" } as JComboBox<Metric>
            assertEquals(
                listOf(Metric.CYCLOMATIC, Metric.COGNITIVE, Metric.MAX_NESTING, Metric.CODE_LINES, Metric.PARAMETERS, Metric.FAN_OUT),
                (0 until selector.itemCount).map { selector.getItemAt(it) },
            )
            selector.selectedItem = Metric.CODE_LINES
            assertEquals(Metric.CODE_LINES, descendants(canvas).filterIsInstance<SemanticComplexityChart>().single().metric)

            assertTrue("constructs moved to Words", descendants(canvas).none { it is WordChangeChart })
        } finally {
            Disposer.dispose(canvas)
        }
    }

    @Test
    fun testConstructsTabRendersAndRebuildsAcrossStates() {
        val opened = mutableListOf<String>()
        val files = listOf(file("a.kt"), file("b.kt"))
        val model = DiffWordsModel().apply { updateFiles(files) }
        val words = WordChanges(listOf(WordChange("x", 1, 1, setOf("a.kt"))), 1, 1)
        model.setWordCount(files, model.scope, words)
        val cards = DiffCanvasCards({ opened += it })
        val canvas = NoteCanvas({ opened += it }, {}, extension = cards).apply { setSize(1200, 800) }

        fun content(semantic: SemanticResult?) =
            DiffCanvasContent(
                wordPages = mapOf(dev.insight.review.CanvasTabKey.WordConstructs to model.page(DiffWordView.CONSTRUCTS, semantic)),
                wordFiles = files,
            )
        try {
            canvas.showNotes(cards, content(null))
            assertEquals("Constructs", canvas.tabs.getTitleAt(0))
            assertEquals("Counting…", descendants(canvas).filterIsInstance<JLabel>().single { it.name == "semantic-counting" }.text)

            val semantic = SemanticResult.Ready(changes)
            canvas.showNotes(cards, content(semantic))
            assertEquals(
                listOf("if", "TODO", "loop"),
                descendants(canvas)
                    .filterIsInstance<WordChangeChart>()
                    .single()
                    .changes.words
                    .map { it.word },
            )
            canvas.showNotes(cards, content(semantic))
            assertEquals("the view survives a rebuild", 1, descendants(canvas).filterIsInstance<WordChangeChart>().size)

            canvas.showNotes(cards, content(SemanticResult.Failed("boom")))
            assertEquals(
                "Could not count constructs: boom",
                descendants(canvas)
                    .filterIsInstance<JLabel>()
                    .single {
                        it.name ==
                            "semantic-error"
                    }.text,
            )
        } finally {
            Disposer.dispose(canvas)
        }
    }

    @Test
    fun testCardShowsCountingAndErrorPlaceholders() {
        val cards = DiffCanvasCards({})
        val canvas = NoteCanvas({}, {}, extension = cards).apply { setSize(1200, 800) }
        try {
            canvas.showNotes(
                cards,
                DiffCanvasContent(semantic = SemanticResult.Counting, metricPages = setOf(CanvasTabKey.MetricPage.METRICS)),
            )
            assertEquals("Counting…", descendants(canvas).filterIsInstance<JLabel>().single { it.name == "semantic-counting" }.text)
            canvas.showNotes(
                cards,
                DiffCanvasContent(semantic = SemanticResult.Failed("boom"), metricPages = setOf(CanvasTabKey.MetricPage.METRICS)),
            )
            assertEquals(
                "Could not count semantic changes: boom",
                descendants(canvas)
                    .filterIsInstance<JLabel>()
                    .single {
                        it.name ==
                            "semantic-error"
                    }.text,
            )
            assertEquals("Metrics · Overview", canvas.tabs.getTitleAt(0))
            canvas.showNotes(cards, DiffCanvasContent())
            assertTrue(descendants(canvas).none { it.name == "semantic-error" })
        } finally {
            Disposer.dispose(canvas)
        }
    }

    @Test
    fun testTableHidesZeroRowsAndShowsSignedDeltas() {
        val table = SemanticMetricsTable(changes, 900) {}.apply { setSize(preferredSize) }
        table.paint(BufferedImage(table.width, table.height, BufferedImage.TYPE_INT_ARGB).createGraphics())
        val rows = table.rows()
        assertEquals(listOf("Structure", "Control flow", "Complexity", "Hygiene"), rows.filter { it.metric == null }.map { it.group.label })
        val metrics = rows.filter { it.metric != null }
        assertEquals(listOf("code lines", "if", "loop", "cyclomatic complexity", "TODO"), metrics.map { it.metric!!.label })
        assertEquals(listOf("+5", "+3", "−1", "+3", "+2"), metrics.map { it.deltaText })
        assertEquals(listOf(20 to 25, 2 to 5, 1 to 0, 3 to 6, 0 to 2), metrics.map { it.before to it.after })
        assertTrue("comment lines are 0 on both sides", rows.none { it.metric == Metric.COMMENT_LINES })
        val tooltip =
            table.getToolTipText(
                MouseEvent(
                    table,
                    MouseEvent.MOUSE_MOVED,
                    0,
                    0,
                    10,
                    table
                        .rowBounds(
                            rows.indexOfFirst {
                                it.metric ==
                                    Metric.BRANCHES
                            },
                        ).centerY
                        .toInt(),
                    0,
                    false,
                ),
            )!!
        assertTrue(tooltip, tooltip.contains(Metric.BRANCHES.description))
        assertNull(table.getToolTipText(MouseEvent(table, MouseEvent.MOUSE_MOVED, 0, 0, 10, table.rowBounds(0).centerY.toInt(), 0, false)))

        val fanOut =
            SemanticChanges(listOf(FileMetrics("a.kt", "modified", mapOf(Metric.FAN_OUT to 1), mapOf(Metric.FAN_OUT to 4), emptyList())))
        val approximate = SemanticMetricsTable(fanOut, 900) {}
        val y = approximate.rowBounds(1).centerY.toInt()
        val hint = approximate.getToolTipText(MouseEvent(approximate, MouseEvent.MOUSE_MOVED, 0, 0, 10, y, 0, false))!!
        assertTrue("approximate metrics are marked: $hint", hint.contains("≈"))
    }

    @Test
    fun testScatterPlacesAddedFunctionsOnXZeroAndRemovedOnYZeroAndHitTestsPoints() {
        val opened = mutableListOf<DeclarationMetrics>()
        val chart = SemanticComplexityChart(changes, Metric.CYCLOMATIC, 900, 500) { opened += it }.apply { setSize(preferredSize) }
        chart.paint(BufferedImage(chart.width, chart.height, BufferedImage.TYPE_INT_ARGB).createGraphics())
        val points = chart.placedPoints().associateBy { it.declaration.qualifiedName }
        assertEquals("only functions are plotted", setOf("A.run", "A.fresh", "A.gone"), points.keys)
        assertEquals(3 to 6, points.getValue("A.run").let { it.before to it.after })
        assertTrue(points.getValue("A.fresh").added && points.getValue("A.fresh").before == 0 && points.getValue("A.fresh").after == 2)
        assertTrue(points.getValue("A.gone").removed && points.getValue("A.gone").after == 0 && points.getValue("A.gone").before == 4)
        val left = points.values.minOf { it.center.x }
        val bottom = points.values.maxOf { it.center.y }
        assertEquals(left, points.getValue("A.fresh").center.x)
        assertEquals(bottom, points.getValue("A.gone").center.y)
        assertTrue(points.getValue("A.run").center.y < points.getValue("A.gone").center.y)
        assertTrue("larger functions get larger points", points.getValue("A.run").radius > points.getValue("A.fresh").radius)

        val gone = points.getValue("A.gone")
        assertSame(gone, chart.at(gone.center))
        assertNull(chart.at(java.awt.Point(2, 2)))
        val click = MouseEvent(chart, MouseEvent.MOUSE_CLICKED, 0, 0, gone.center.x, gone.center.y, 1, false, MouseEvent.BUTTON1)
        chart.dispatchEvent(click)
        assertEquals(listOf(removed), opened)
        val tooltip = chart.getToolTipText(click)!!
        assertTrue(tooltip, tooltip.contains("A.gone") && tooltip.contains("a.kt:30") && tooltip.contains("4 → –"))
    }

    @Test
    fun testKeyboardMovesBetweenPointsAndEnterOpensTheCurrentOneLikeAClick() {
        val opened = mutableListOf<DeclarationMetrics>()
        val chart = SemanticComplexityChart(changes, Metric.CYCLOMATIC, 900, 500) { opened += it }.apply { setSize(preferredSize) }

        fun press(action: String) = chart.actionMap.get(action).actionPerformed(java.awt.event.ActionEvent(chart, 0, action))
        assertTrue(chart.isFocusable)
        press("insight.item.next")
        press("insight.item.activate")
        // Ordered by the value before the change: the added function (0) comes first, then A.run (3), then A.gone (4).
        assertEquals(listOf("A.fresh"), opened.map { it.qualifiedName })
        assertTrue(chart.accessibleContext.accessibleDescription, chart.accessibleContext.accessibleDescription.startsWith("A.fresh, "))
        assertTrue(chart.accessibleContext.accessibleDescription.contains("added, 1 of 3."))
        press("insight.item.next")
        press("insight.item.next")
        press("insight.item.activate")
        assertEquals("A.gone", opened.last().qualifiedName)
        assertTrue(chart.accessibleContext.accessibleDescription.contains("removed, 3 of 3."))
        chart.paint(BufferedImage(chart.width, chart.height, BufferedImage.TYPE_INT_ARGB).createGraphics())
    }

    @Test
    fun testScatterSeparatesFunctionsWithTheSameValuesDeterministically() {
        val twins =
            (1..6).map {
                DeclarationMetrics(
                    "a.kt",
                    "T.f$it",
                    SymbolKind.FUNCTION,
                    it,
                    mapOf(Metric.CYCLOMATIC to 2),
                    mapOf(
                        Metric.CYCLOMATIC to 5,
                    ),
                )
            }
        val data = SemanticChanges(listOf(FileMetrics("a.kt", "modified", null, null, twins)))

        fun centers() =
            SemanticComplexityChart(data, Metric.CYCLOMATIC, 900, 500) {}.placedPoints().map {
                it.declaration.qualifiedName to
                    it.center
            }
        assertEquals(6, centers().map { it.second }.toSet().size)
        assertEquals(centers(), centers())
    }

    @Test
    fun testScatterShowsEmptyStateWithoutFunctions() {
        val data = SemanticChanges(listOf(FileMetrics("a.kt", "modified", null, null, listOf(owner))))
        val cards = DiffCanvasCards({})
        val canvas = NoteCanvas({}, {}, extension = cards).apply { setSize(1200, 800) }
        try {
            canvas.showNotes(
                cards,
                DiffCanvasContent(semantic = SemanticResult.Ready(data), metricPages = setOf(CanvasTabKey.MetricPage.COMPLEXITY)),
            )
            assertTrue(descendants(canvas).none { it is SemanticComplexityChart })
            assertTrue(descendants(canvas).filterIsInstance<JLabel>().any { it.text == "No functions in the changed files." })
        } finally {
            Disposer.dispose(canvas)
        }
    }

    @Test
    fun testClearedTrendRangeReturnsToDefaultOnRebuild() {
        val cards = DiffCanvasCards(open = {})
        val canvas = NoteCanvas({}, {}, extension = cards).apply { setSize(1200, 800) }
        try {
            canvas.showNotes(
                cards,
                DiffCanvasContent(
                    semantic = SemanticResult.Counting,
                    metricPages = setOf(CanvasTabKey.MetricPage.TREND),
                    defaultTrendRange = "main..topic",
                ),
            )

            fun rangeBox() = descendants(canvas).filterIsInstance<JComboBox<*>>().single { it.name == "trend-range" }

            val cleared = rangeBox()
            cleared.editor.item = ""

            @Suppress("UNCHECKED_CAST")
            val metricBox = descendants(canvas).filterIsInstance<JComboBox<*>>().single { it.name == "trend-metric" } as JComboBox<Metric>
            metricBox.selectedItem = Metric.CODE_LINES

            assertNotSame("changing the metric should rebuild the range bar", cleared, rangeBox())
            assertEquals("main..topic", rangeBox().editor.item)
        } finally {
            Disposer.dispose(canvas)
        }
    }

    @Test
    fun testTrendPageStatesMetricSwitchingAndAnalyzeSubmission() {
        val requested = mutableListOf<String>()
        val openedCommits = mutableListOf<MetricTrendPoint>()
        lateinit var canvas: NoteCanvas
        val cards =
            DiffCanvasCards(
                open = {},
                metricActions =
                    MetricCardActions(
                        loadMetricTrend = { requested += it },
                        openTrendCommit = { openedCommits += it },
                    ),
            )
        canvas = NoteCanvas({}, {}, extension = cards).apply { setSize(1200, 800) }
        try {
            canvas.showNotes(
                cards,
                DiffCanvasContent(
                    semantic = SemanticResult.Counting,
                    metricPages = setOf(CanvasTabKey.MetricPage.TREND),
                    defaultTrendRange = "main..topic",
                ),
            )

            assertEquals(
                "Calculating… / Idle should be reachable even while semantic diff counts",
                "Enter a Git commit range such as HEAD~10..HEAD or HEAD~10..main and click Analyze.",
                descendants(canvas)
                    .filterIsInstance<JLabel>()
                    .single {
                        it.name ==
                            "trend-idle"
                    }.text,
            )

            val rangeBox = descendants(canvas).filterIsInstance<JComboBox<*>>().single { it.name == "trend-range" }
            assertEquals("main..topic", rangeBox.editor.item)
            rangeBox.editor.item = "HEAD~5..HEAD"
            val analyze = descendants(canvas).filterIsInstance<javax.swing.JButton>().single { it.name == "trend-analyze" }
            analyze.doClick()
            assertEquals(listOf("HEAD~5..HEAD"), requested)

            canvas.showNotes(
                cards,
                DiffCanvasContent(
                    semantic = SemanticResult.Counting,
                    metricPages = setOf(CanvasTabKey.MetricPage.TREND),
                    metricTrend = MetricTrendResult.Loading("HEAD~5..HEAD", 2, 5),
                ),
            )
            assertEquals(
                "Calculating metrics for HEAD~5..HEAD (2/5)…",
                descendants(canvas).filterIsInstance<JLabel>().single { it.name == "trend-loading" }.text,
            )

            canvas.showNotes(
                cards,
                DiffCanvasContent(
                    semantic = SemanticResult.Counting,
                    metricPages = setOf(CanvasTabKey.MetricPage.TREND),
                    metricTrend = MetricTrendResult.Failed("HEAD~5..HEAD", "bad revision"),
                ),
            )
            assertEquals(
                "Could not calculate metric trend: bad revision",
                descendants(canvas).filterIsInstance<JLabel>().single { it.name == "trend-error" }.text,
            )

            val trend =
                MetricTrend(
                    range = "HEAD~5..HEAD",
                    repository = "/repo",
                    points =
                        listOf(
                            MetricTrendPoint(
                                "0000000",
                                "0000000",
                                "base",
                                "dev",
                                1_700_000_000L,
                                true,
                                mapOf(
                                    Metric.CYCLOMATIC to 4,
                                    Metric.CODE_LINES to 20,
                                ),
                                emptyList(),
                            ),
                            MetricTrendPoint(
                                "1111111",
                                "1111111",
                                "add branch",
                                "dev",
                                1_700_000_100L,
                                false,
                                mapOf(
                                    Metric.CYCLOMATIC to 7,
                                    Metric.CODE_LINES to 25,
                                ),
                                listOf("a.kt"),
                            ),
                        ),
                    trackedFilesCount = 1,
                    skippedFilesCount = 1,
                )
            canvas.showNotes(
                cards,
                DiffCanvasContent(
                    semantic = SemanticResult.Ready(changes),
                    metricPages = setOf(CanvasTabKey.MetricPage.TREND),
                    metricTrend = MetricTrendResult.Ready(trend),
                ),
            )
            assertEquals("1 file skipped", descendants(canvas).filterIsInstance<JLabel>().single { it.name == "trend-skipped" }.text)
            val chart = descendants(canvas).filterIsInstance<MetricTrendChart>().single()
            assertEquals(Metric.CYCLOMATIC, chart.metric)

            @Suppress("UNCHECKED_CAST")
            val metricBox = descendants(canvas).filterIsInstance<JComboBox<*>>().single { it.name == "trend-metric" } as JComboBox<Metric>
            metricBox.selectedItem = Metric.CODE_LINES
            assertEquals(Metric.CODE_LINES, descendants(canvas).filterIsInstance<MetricTrendChart>().single().metric)
        } finally {
            Disposer.dispose(canvas)
        }
    }
}
