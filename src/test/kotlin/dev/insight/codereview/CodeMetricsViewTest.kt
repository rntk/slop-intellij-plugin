package dev.insight.codereview

import com.intellij.openapi.util.Disposer
import dev.insight.diff.DeclarationMetrics
import dev.insight.diff.FileMetrics
import dev.insight.diff.Metric
import dev.insight.diff.MetricGroup
import dev.insight.diff.MetricTrend
import dev.insight.diff.MetricTrendChart
import dev.insight.diff.MetricTrendPoint
import dev.insight.diff.MetricTrendResult
import dev.insight.diff.SemanticChanges
import dev.insight.diff.SemanticResult
import dev.insight.graph.SymbolKind
import dev.insight.review.CanvasTabKey
import dev.insight.review.WordScope
import dev.insight.review.ui.NoteCanvas
import dev.insight.testing.descendants
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.awt.Container
import java.awt.event.MouseEvent
import java.awt.image.BufferedImage
import javax.swing.JButton
import javax.swing.JComboBox
import javax.swing.JLabel

class CodeMetricsViewTest {
    private val fnAlpha =
        DeclarationMetrics(
            "src/a.kt",
            "A.alpha",
            SymbolKind.FUNCTION,
            5,
            null,
            mapOf(Metric.CYCLOMATIC to 3, Metric.CODE_LINES to 25, Metric.BRANCHES to 2),
        )
    private val fnBeta =
        DeclarationMetrics(
            "src/b.kt",
            "B.beta",
            SymbolKind.FUNCTION,
            12,
            null,
            mapOf(Metric.CYCLOMATIC to 8, Metric.CODE_LINES to 10, Metric.BRANCHES to 5),
        )
    private val clsA =
        DeclarationMetrics(
            "src/a.kt",
            "A",
            SymbolKind.CLASS,
            1,
            null,
            mapOf(Metric.CYCLOMATIC to 1, Metric.CODE_LINES to 30),
        )

    private val changes =
        SemanticChanges(
            listOf(
                FileMetrics(
                    "src/a.kt",
                    "added",
                    null,
                    mapOf(
                        Metric.CLASSES to 1,
                        Metric.FUNCTIONS to 1,
                        Metric.BRANCHES to 2,
                        Metric.CYCLOMATIC to 3,
                        Metric.MAX_NESTING to 2,
                        Metric.CODE_LINES to 25,
                        Metric.COMMENT_LINES to 0,
                    ),
                    listOf(clsA, fnAlpha),
                ),
                FileMetrics(
                    "src/b.kt",
                    "added",
                    null,
                    mapOf(
                        Metric.FUNCTIONS to 1,
                        Metric.BRANCHES to 5,
                        Metric.CYCLOMATIC to 8,
                        Metric.MAX_NESTING to 4,
                        Metric.CODE_LINES to 10,
                        Metric.TODOS to 1,
                    ),
                    listOf(fnBeta),
                ),
                FileMetrics("logo.png", "added", null, null, emptyList(), skipped = "binary file"),
            ),
        )

    @Test
    fun testCodeMetricsTableGroupsOmitsZeroesTracksFilesAndHandlesClicks() {
        val clicked = mutableListOf<Metric>()
        val table = CodeMetricsTable(changes, 900) { metric, _ -> clicked += metric }
        val rows = table.rows()

        assertTrue(rows.any { it.metric == null && it.group == MetricGroup.STRUCTURE })
        assertTrue(rows.any { it.metric == null && it.group == MetricGroup.HYGIENE })
        assertFalse("zero metrics should be omitted", rows.any { it.metric == Metric.COMMENT_LINES })

        val branchesRow = rows.single { it.metric == Metric.BRANCHES }
        assertEquals(7, branchesRow.value)
        assertEquals(2, branchesRow.fileCount)

        val todosRow = rows.single { it.metric == Metric.TODOS }
        assertEquals(1, todosRow.value)
        assertEquals(1, todosRow.fileCount)

        val maxNestingRow = rows.single { it.metric == Metric.MAX_NESTING }
        assertEquals(4, maxNestingRow.value)
        val nestingIndex = rows.indexOf(maxNestingRow)
        val nestingBounds = table.rowBounds(nestingIndex)
        val tip =
            table.getToolTipText(
                MouseEvent(table, MouseEvent.MOUSE_MOVED, 0, 0, nestingBounds.centerX.toInt(), nestingBounds.centerY.toInt(), 0, false),
            )
        assertTrue(tip!!.contains("Largest value over all files"))
        assertTrue(tip.contains("2 files"))

        val todosIndex = rows.indexOf(todosRow)
        val todosBounds = table.rowBounds(todosIndex)
        table.dispatchEvent(
            MouseEvent(
                table,
                MouseEvent.MOUSE_CLICKED,
                0,
                0,
                todosBounds.centerX.toInt(),
                todosBounds.centerY.toInt(),
                1,
                false,
                MouseEvent.BUTTON1,
            ),
        )
        assertEquals(listOf(Metric.TODOS), clicked)

        // Ensure painting completes cleanly with no exceptions.
        val image = BufferedImage(900, table.preferredSize.height, BufferedImage.TYPE_INT_ARGB)
        table.setSize(900, table.preferredSize.height)
        table.paint(image.createGraphics())
    }

    @Test
    fun testCodeComplexityChartRanksFunctionsAndActivatesOnClick() {
        val opened = mutableListOf<DeclarationMetrics>()
        val byCyclomatic = CodeComplexityChart(changes, Metric.CYCLOMATIC, 900) { opened += it }
        assertTrue(byCyclomatic.hasFunctions())
        assertEquals(listOf("B.beta", "A.alpha"), byCyclomatic.rows().map { it.qualifiedName })

        val bounds = byCyclomatic.rowBounds(1)
        byCyclomatic.dispatchEvent(
            MouseEvent(
                byCyclomatic,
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
        assertEquals(listOf("A.alpha"), opened.map { it.qualifiedName })

        val byLines = CodeComplexityChart(changes, Metric.CODE_LINES, 900) { opened += it }
        assertEquals(listOf("A.alpha", "B.beta"), byLines.rows().map { it.qualifiedName })

        val image = BufferedImage(900, byLines.preferredSize.height, BufferedImage.TYPE_INT_ARGB)
        byLines.setSize(900, byLines.preferredSize.height)
        byLines.paint(image.createGraphics())
    }

    /** A canvas showing metric [pages]; the test changes [cards] and calls [show] to render them. */
    private class MetricsCanvas(
        pages: Set<CanvasTabKey.MetricPage>,
    ) {
        val openedFiles = mutableListOf<Pair<String, Int?>>()
        val requestedTrends = mutableListOf<String>()
        val cards =
            CodeCanvasCards(
                open = { openedFiles += it to null },
                openWallFile = { path, line -> openedFiles += path to line },
                metricActions = CodeMetricCardActions(loadMetricTrend = { requestedTrends += it }),
            ).apply { metricPages = pages }
        val canvas = NoteCanvas({ openedFiles += it to null }, {}, extension = cards).apply { setSize(1200, 800) }

        fun show() =
            canvas.showNotes(
                dev.insight.review.ui
                    .CanvasState(emptyList()),
            )
    }

    private fun withMetricsCanvas(
        pages: Set<CanvasTabKey.MetricPage>,
        test: MetricsCanvas.() -> Unit,
    ) {
        val fixture = MetricsCanvas(pages)
        try {
            fixture.test()
        } finally {
            Disposer.dispose(fixture.canvas)
        }
    }

    private inline fun <reified T : java.awt.Component> Container.named(name: String): T =
        descendants(this).filterIsInstance<T>().single { it.name == name }

    @Test
    fun testTrendPageFollowsTheTrendStateWhileMetricsAreStillCounted() =
        withMetricsCanvas(setOf(CanvasTabKey.MetricPage.METRICS)) {
            cards.semantic = SemanticResult.Counting
            show()
            assertEquals(setOf(CanvasTabKey.MetricPage.METRICS), canvas.pageKeys)
            assertEquals("Metrics · Overview", canvas.tabs.getTitleAt(0))
            canvas.named<JLabel>("semantic-counting")

            cards.metricPages = CanvasTabKey.MetricPage.entries.toSet()
            show()
            assertEquals(CanvasTabKey.MetricPage.entries.toSet(), canvas.pageKeys)
            canvas.focusCard(CanvasTabKey.MetricPage.TREND)
            canvas.named<JLabel>("trend-idle")

            canvas.named<JComboBox<*>>("trend-range").editor.item = "HEAD~5..HEAD"
            canvas.named<JButton>("trend-analyze").doClick()
            assertEquals(listOf("HEAD~5..HEAD"), requestedTrends)

            cards.metricTrend = MetricTrendResult.Loading("HEAD~5..HEAD", 2, 5)
            show()
            val loading = canvas.named<JLabel>("trend-loading").text
            assertTrue(loading, "HEAD~5..HEAD" in loading && "2/5" in loading)

            cards.metricTrend = MetricTrendResult.Failed("HEAD~5..HEAD", "bad revision")
            show()
            val error = canvas.named<JLabel>("trend-error").text
            assertTrue(error, "bad revision" in error)

            fun point(
                hash: String,
                base: Boolean,
                cyclomatic: Int,
                lines: Int,
            ) = MetricTrendPoint(
                hash,
                hash,
                "commit $hash",
                "dev",
                1_700_000_000L,
                base,
                mapOf(Metric.CYCLOMATIC to cyclomatic, Metric.CODE_LINES to lines),
                emptyList(),
            )
            cards.semantic = SemanticResult.Ready(changes)
            cards.metricTrend =
                MetricTrendResult.Ready(
                    MetricTrend(
                        range = "HEAD~5..HEAD",
                        repository = "/repo",
                        points = listOf(point("0000000", true, 4, 20), point("1111111", false, 7, 25)),
                        trackedFilesCount = 1,
                        skippedFilesCount = 1,
                    ),
                )
            show()
            assertEquals("1 file skipped", canvas.named<JLabel>("trend-skipped").text)

            fun chartMetric() = descendants(canvas).filterIsInstance<MetricTrendChart>().single().metric
            assertEquals(Metric.CYCLOMATIC, chartMetric())
            canvas.named<JComboBox<*>>("trend-metric").selectedItem = Metric.CODE_LINES
            assertEquals(Metric.CODE_LINES, chartMetric())
        }

    @Test
    fun testComplexityPageReportsSkippedFilesAndRanksByTheSelectedMetric() =
        withMetricsCanvas(setOf(CanvasTabKey.MetricPage.COMPLEXITY)) {
            cards.semantic = SemanticResult.Ready(changes)
            show()
            canvas.focusCard(CanvasTabKey.MetricPage.COMPLEXITY)
            assertEquals("1 file skipped", canvas.named<JLabel>("semantic-skipped").text)

            fun ranked() =
                descendants(canvas)
                    .filterIsInstance<CodeComplexityChart>()
                    .single()
                    .rows()
                    .map { it.qualifiedName }
            assertEquals(listOf("B.beta", "A.alpha"), ranked())
            canvas.named<JComboBox<*>>("semantic-metric").selectedItem = Metric.CODE_LINES
            assertEquals(listOf("A.alpha", "B.beta"), ranked())
        }

    @Test
    fun testOverviewPageOpensTheFileOfASingleFileMetric() =
        withMetricsCanvas(setOf(CanvasTabKey.MetricPage.METRICS)) {
            cards.semantic = SemanticResult.Ready(changes)
            show()
            val table = descendants(canvas).filterIsInstance<CodeMetricsTable>().single()
            val bounds = table.rowBounds(table.rows().indexOfFirst { it.metric == Metric.TODOS })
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
            assertEquals(listOf("src/b.kt" to null), openedFiles)
        }

    @Test
    fun `an initial construct count failure is shown in the header and body`() {
        val cards = CodeCanvasCards(open = {})
        try {
            val scope = WordScope("", true, 1, CodeReviewWorkspace.ALL_FILES)
            cards.words =
                mapOf(
                    CanvasTabKey.CodeWordPage.CONSTRUCTS to
                        CodeWordsPage(
                            scope = scope,
                            scopes = listOf(scope),
                            view = CodeWordView.CONSTRUCTS,
                            count = CodeWordCountState.Failed("Test error"),
                        ),
                )
            val card = cards.leadingCards().getValue(CanvasTabKey.CodeWordPage.CONSTRUCTS)
            val labels = descendants(card).filterIsInstance<JLabel>().mapNotNull { it.text }
            assertTrue(labels.contains("Constructs · Count failed"))
            assertTrue(labels.contains("Could not count constructs: Test error"))
            assertFalse(labels.any { "Counting" in it })
        } finally {
            Disposer.dispose(cards)
        }
    }
}
