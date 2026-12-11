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
import dev.insight.diff.SemanticMode
import dev.insight.diff.SemanticResult
import dev.insight.graph.SymbolKind
import dev.insight.review.CanvasTabKey
import dev.insight.review.ui.NoteCanvas
import dev.insight.review.ui.selectView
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

    @Test
    fun testCodeCanvasCardsMetricsModesAndTrendStates() {
        val openedFiles = mutableListOf<Pair<String, Int?>>()
        val requestedTrends = mutableListOf<String>()
        val cards =
            CodeCanvasCards(
                open = { openedFiles += it to null },
                openWallFile = { path, line -> openedFiles += path to line },
                metricActions =
                    CodeMetricCardActions(
                        loadMetricTrend = { requestedTrends += it },
                    ),
            )
        val canvas = NoteCanvas({ openedFiles += it to null }, {}, extension = cards).apply { setSize(1200, 800) }
        try {
            cards.semantic = SemanticResult.Counting
            canvas.showNotes(
                dev.insight.review.ui
                    .CanvasState(emptyList()),
            )
            assertEquals(setOf(CanvasTabKey.Semantic), canvas.pageKeys)
            assertEquals("Metrics", canvas.tabs.getTitleAt(0))
            assertEquals("Counting…", descendants(canvas).filterIsInstance<JLabel>().single { it.name == "semantic-counting" }.text)

            val modes = descendants(canvas).filterIsInstance<JComboBox<*>>().single { it.name == "semantic-mode" }
            assertEquals(
                listOf("Metrics", "Complexity", "Trend"),
                (0 until modes.itemCount).map { (modes.getItemAt(it) as SemanticMode).label },
            )

            // Trend mode works even while initial metric counting is in progress.
            selectView(descendants(canvas), "semantic-mode", "TREND")
            assertEquals(
                "Enter a Git commit range such as HEAD~10..HEAD or HEAD~10..main and click Analyze.",
                descendants(canvas).filterIsInstance<JLabel>().single { it.name == "trend-idle" }.text,
            )

            val rangeBox = descendants(canvas).filterIsInstance<JComboBox<*>>().single { it.name == "trend-range" }
            rangeBox.editor.item = "HEAD~5..HEAD"
            descendants(canvas).filterIsInstance<JButton>().single { it.name == "trend-analyze" }.doClick()
            assertEquals(listOf("HEAD~5..HEAD"), requestedTrends)

            cards.metricTrend = MetricTrendResult.Loading("HEAD~5..HEAD", 2, 5)
            canvas.showNotes(
                dev.insight.review.ui
                    .CanvasState(emptyList()),
            )
            assertEquals(
                "Calculating metrics for HEAD~5..HEAD (2/5)…",
                descendants(canvas).filterIsInstance<JLabel>().single { it.name == "trend-loading" }.text,
            )

            cards.metricTrend = MetricTrendResult.Failed("HEAD~5..HEAD", "bad revision")
            canvas.showNotes(
                dev.insight.review.ui
                    .CanvasState(emptyList()),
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
                                "add",
                                "dev",
                                1_700_000_100L,
                                false,
                                mapOf(
                                    Metric.CYCLOMATIC to 7,
                                    Metric.CODE_LINES to 25,
                                ),
                                listOf("src/a.kt"),
                            ),
                        ),
                    trackedFilesCount = 1,
                    skippedFilesCount = 1,
                )
            cards.semantic = SemanticResult.Ready(changes)
            cards.metricTrend = MetricTrendResult.Ready(trend)
            canvas.showNotes(
                dev.insight.review.ui
                    .CanvasState(emptyList()),
            )
            assertEquals("1 file skipped", descendants(canvas).filterIsInstance<JLabel>().single { it.name == "trend-skipped" }.text)
            assertEquals(Metric.CYCLOMATIC, descendants(canvas).filterIsInstance<MetricTrendChart>().single().metric)

            @Suppress("UNCHECKED_CAST")
            val trendMetricBox =
                descendants(
                    canvas,
                ).filterIsInstance<JComboBox<*>>().single { it.name == "trend-metric" } as JComboBox<Metric>
            trendMetricBox.selectedItem = Metric.CODE_LINES
            assertEquals(Metric.CODE_LINES, descendants(canvas).filterIsInstance<MetricTrendChart>().single().metric)

            // Switch to Complexity mode and verify ranked chart & metric switcher.
            selectView(descendants(canvas), "semantic-mode", "COMPLEXITY")
            assertEquals("1 file skipped", descendants(canvas).filterIsInstance<JLabel>().single { it.name == "semantic-skipped" }.text)
            val complexity = descendants(canvas).filterIsInstance<CodeComplexityChart>().single()
            assertEquals(listOf("B.beta", "A.alpha"), complexity.rows().map { it.qualifiedName })

            @Suppress("UNCHECKED_CAST")
            val complexityMetricBox =
                descendants(
                    canvas,
                ).filterIsInstance<JComboBox<*>>().single { it.name == "semantic-metric" } as JComboBox<Metric>
            complexityMetricBox.selectedItem = Metric.CODE_LINES
            assertEquals(
                listOf("A.alpha", "B.beta"),
                descendants(canvas).filterIsInstance<CodeComplexityChart>().single().rows().map {
                    it.qualifiedName
                },
            )

            // Switch back to Metrics and click a single-file metric (TODOS -> src/b.kt).
            selectView(descendants(canvas), "semantic-mode", "METRICS")
            val table = descendants(canvas).filterIsInstance<CodeMetricsTable>().single()
            val todosBounds = table.rowBounds(table.rows().indexOfFirst { it.metric == Metric.TODOS })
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
            assertEquals(listOf("src/b.kt" to null), openedFiles)
        } finally {
            Disposer.dispose(canvas)
        }
    }

    @Test
    fun testTrendPathSpecsRespectsScopeAndSelectedPaths() {
        val fileA = CodeFile("src/a.kt", "/repo/src/a.kt", "fun a() = 1\n")
        val fileB = CodeFile("lib/b.kt", "/repo/lib/b.kt", "fun b() = 2\n")

        assertEquals(
            emptyList<String>(),
            trendPathSpecs("/repo", CodeSnapshot(CodeScope("", "/repo"), listOf(fileA, fileB)), null),
        )
        assertEquals(
            listOf("src"),
            trendPathSpecs("/repo", CodeSnapshot(CodeScope("src", "/repo/src"), listOf(fileA)), null),
        )
        assertEquals(
            listOf("src/a.kt"),
            trendPathSpecs("/repo", CodeSnapshot(CodeScope("src/a.kt", "/repo/src/a.kt", entry = true), listOf(fileA)), null),
        )
        assertEquals(
            listOf("src/a.kt", "lib/b.kt"),
            trendPathSpecs(
                "/repo",
                CodeSnapshot(CodeScope("walk", "", filePaths = listOf("src/a.kt", "lib/b.kt")), listOf(fileA, fileB)),
                null,
            ),
        )
        assertEquals(
            listOf("src/sub", "lib/b.kt"),
            trendPathSpecs(
                "/repo",
                CodeSnapshot(CodeScope("", "/repo"), listOf(fileB)),
                setOf("src/sub", "lib/b.kt"),
            ),
        )
        assertEquals(
            listOf("src"),
            trendPathSpecs("/repo", CodeSnapshot(CodeScope("src", "/repo/src"), listOf(fileA)), setOf("")),
        )
        assertEquals(
            listOf("subproj/src"),
            trendPathSpecs(
                "/gitroot",
                CodeSnapshot(CodeScope("src", "/gitroot/subproj/src"), listOf(CodeFile("src/a.kt", "/gitroot/subproj/src/a.kt", ""))),
                null,
            ),
        )
    }

    private fun descendants(component: Container): List<java.awt.Component> =
        component.components.flatMap {
            listOf(it) + if (it is Container) descendants(it) else emptyList()
        }
}
