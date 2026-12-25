package dev.insight.diff

import com.intellij.openapi.util.Disposer
import dev.insight.model.ReviewFile
import dev.insight.review.ui.NoteCanvas
import dev.insight.testing.descendants
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.awt.Color
import java.awt.Rectangle
import java.awt.event.MouseEvent
import java.awt.image.BufferedImage

class DiffOverviewChartTest {
    private fun file(
        path: String,
        patch: String,
    ) = ReviewFile(path, "/$path", null, "modified", patch, path)

    private fun chart(words: List<WordChange>) =
        DiffOverviewChart(
            WordChanges(words, words.sumOf { it.removed }, words.sumOf { it.added }),
            1000,
            600,
            open = {},
        ).apply { setSize(preferredSize) }

    @Test
    fun testDenseListsFillOppositeCornersWithoutOverlappingTheChartOrEachOther() {
        val words = (1..100).map { WordChange("word" + "Long".repeat(it % 4) + it, it % 5 + 1, it % 3 + 1, setOf("a.kt")) }
        val chart = chart(words)
        val placed = chart.placedWords()
        assertEquals(200, placed.size)
        placed.forEachIndexed { i, entry ->
            assertTrue(chart.bounds.contains(entry.bounds))
            assertFalse(chart.lineChartBounds.intersects(entry.bounds))
            placed.drop(i + 1).forEach { assertFalse("${entry.text} and ${it.text}", entry.bounds.intersects(it.bounds)) }
        }
        val removed = placed.filterNot { it.added }
        val added = placed.filter { it.added }
        assertTrue(removed.first().bounds.x < 10)
        assertTrue(removed.first().bounds.y < 40)
        assertTrue(added.first().bounds.maxX > chart.width - 10)
        assertTrue(added.first().bounds.maxY > chart.height - 50)
        assertEquals(
            words.maxOf { it.word.length },
            removed
                .first()
                .change.word.length,
        )
        assertEquals(
            words.maxOf { it.word.length },
            added
                .first()
                .change.word.length,
        )
        assertTrue("Removed rows extend downwards", removed.last().bounds.y > removed.first().bounds.y)
        assertTrue("Added rows extend upwards", added.last().bounds.y < added.first().bounds.y)
        val graphics = BufferedImage(chart.width, chart.height, BufferedImage.TYPE_INT_ARGB).createGraphics()
        try {
            chart.paint(graphics)
        } finally {
            graphics.dispose()
        }
    }

    @Test
    fun testEachListUsesOnlyItsOwnWordsIncludingSharedWords() {
        val chart =
            chart(
                listOf(
                    WordChange("removed", 3, 0, setOf("a.kt")),
                    WordChange("added", 0, 4, setOf("a.kt")),
                    WordChange("shared", 2, 8, setOf("a.kt")),
                ),
            )
        assertEquals(
            setOf("removed", "shared"),
            chart
                .placedWords()
                .filterNot { it.added }
                .map { it.text }
                .toSet(),
        )
        assertEquals(
            setOf("added", "shared"),
            chart
                .placedWords()
                .filter { it.added }
                .map { it.text }
                .toSet(),
        )
        assertTrue(chart(listOf(WordChange("onlyAdded", 0, 1, setOf("a.kt")))).placedWords().all { it.added })
        assertTrue(chart(emptyList()).placedWords().isEmpty())
    }

    @Test
    fun testWordChangesAndDiffOverviewOpenAsSeparateTabsAndFollowScopeChanges() {
        val files = listOf(file("a.kt", "@@ -1 +1 @@\n-oldOne\n+newOne\n"), file("b.kt", "@@ -0,0 +1 @@\n+newTwo\n"))
        val model = DiffWordsModel().apply { updateFiles(files) }

        fun syncWords() {
            model.pendingWordCount()?.let { req ->
                val scoped = if (req.scope.path.isEmpty()) req.files else req.files.filter { req.scope.contains(it.path) }
                model.setWordCount(req.files, req.scope, wordChanges(scoped))
            }
        }

        fun content() =
            DiffCanvasContent(
                wordPages =
                    mapOf(
                        dev.insight.review.CanvasTabKey.WordChanges to model.page(DiffWordView.CHANGES),
                        dev.insight.review.CanvasTabKey.DiffOverview to model.page(DiffWordView.OVERVIEW),
                    ),
                wordFiles = files,
            )

        syncWords()
        val counts = model.page(DiffWordView.CHANGES).words!!
        lateinit var canvas: NoteCanvas
        lateinit var cards: DiffCanvasCards
        cards =
            DiffCanvasCards(
                {},
                metricActions =
                    MetricCardActions(
                        chooseWordScope = {
                            if (model.selectScope(it)) {
                                syncWords()
                                canvas.showNotes(cards, content())
                            }
                        },
                    ),
            )
        canvas = NoteCanvas({}, {}, extension = cards)
        try {
            canvas.showNotes(cards, content())
            assertEquals(2, canvas.tabs.tabCount)
            assertEquals("Word changes", canvas.tabs.getTitleAt(0))
            assertEquals("Diff overview", canvas.tabs.getTitleAt(1))
            val chart = descendants(canvas).filterIsInstance<WordChangeChart>().single()
            val overview = descendants(canvas).filterIsInstance<DiffOverviewChart>().single()
            assertSame(counts, overview.changes)
            assertTrue(descendants(canvas).any { it is WordBalanceChart })

            canvas.showNotes(cards, content())
            assertSame(chart, descendants(canvas).filterIsInstance<WordChangeChart>().single())
            assertSame(overview, descendants(canvas).filterIsInstance<DiffOverviewChart>().single())

            model.selectScope(model.scopes.single { it.path == "b.kt" })
            syncWords()
            canvas.showNotes(cards, content())
            val scoped = descendants(canvas).filterIsInstance<DiffOverviewChart>().single().changes
            assertEquals(setOf("newTwo"), scoped.words.map { it.word }.toSet())
            assertEquals(ChangedLineCounts(0, 1), scoped.lines)
            assertSame(scoped, descendants(canvas).filterIsInstance<WordChangeChart>().single().changes)
        } finally {
            Disposer.dispose(canvas)
        }
    }

    @Test
    fun testWordClicksAndTooltipsRemainAvailableAroundTheLineChart() {
        val changes = wordChanges(listOf(file("a.kt", "@@ -1 +1 @@\n-oldWord\n+newWord\n")))
        val opened = mutableListOf<WordChange>()
        val chart = DiffOverviewChart(changes, 1000, 600) { opened += it }.apply { setSize(preferredSize) }
        val word = chart.placedWords().single { it.change.word == "newWord" }.bounds

        fun event(
            x: Int,
            y: Int,
        ) = MouseEvent(chart, MouseEvent.MOUSE_CLICKED, 0, 0, x, y, 1, false, MouseEvent.BUTTON1)
        val click = event(word.centerX.toInt(), word.centerY.toInt())
        chart.dispatchEvent(click)
        assertEquals(listOf("newWord"), opened.map { it.word })
        assertTrue(chart.getToolTipText(click)!!.contains("+1 added"))
        val center = chart.lineChartBounds
        val chartClick = event(center.centerX.toInt(), center.centerY.toInt())
        chart.dispatchEvent(chartClick)
        assertEquals(1, opened.size)
        assertEquals("Deleted lines: 1 · Added lines: 1 in this scope", chart.getToolTipText(chartClick))
    }

    @Test
    fun testChangesWithoutWordsStillShowTheLineChart() {
        val files = listOf(file("a.kt", "@@ -1 +1,2 @@\n-\n+\n+}\n"))
        val counts = wordChanges(files)
        assertTrue(counts.words.isEmpty())
        val cards = DiffCanvasCards({})
        val canvas = NoteCanvas({}, {}, extension = cards)
        try {
            canvas.showNotes(
                cards,
                DiffCanvasContent(
                    wordPages =
                        mapOf(
                            dev.insight.review.CanvasTabKey.DiffOverview to
                                DiffWordsPage(view = DiffWordView.OVERVIEW, words = counts),
                        ),
                    wordFiles = files,
                ),
            )
            val chart = descendants(canvas).filterIsInstance<DiffOverviewChart>().single()
            assertEquals(ChangedLineCounts(1, 2), chart.changes.lines)
            chart.setSize(chart.preferredSize)
            val graphics = BufferedImage(chart.width, chart.height, BufferedImage.TYPE_INT_ARGB).createGraphics()
            try {
                chart.paint(graphics)
            } finally {
                graphics.dispose()
            }
        } finally {
            Disposer.dispose(canvas)
        }
    }

    @Test fun testHalfCircleAreasAreProportionalToTheCounts() {
        val (deleted, added) = halfCircleRadii(ChangedLineCounts(deleted = 40, added = 10), 100.0)
        assertEquals(100.0, deleted, 1e-9)
        assertEquals(50.0, added, 1e-9)
        assertEquals(4.0, deleted * deleted / (added * added), 1e-9)
    }

    @Test fun testMissingSideHasNoHalfCircle() {
        assertEquals(0.0 to 80.0, halfCircleRadii(ChangedLineCounts(deleted = 0, added = 3), 80.0))
        assertEquals(0.0 to 0.0, halfCircleRadii(ChangedLineCounts(), 80.0))
    }

    @Test fun testPaintsInSmallAndEmptyBounds() {
        listOf(ChangedLineCounts(40, 10), ChangedLineCounts(), ChangedLineCounts(0, 7)).forEach { counts ->
            listOf(Rectangle(0, 0, 280, 180), Rectangle(10, 10, 40, 30)).forEach { bounds ->
                val graphics = BufferedImage(300, 200, BufferedImage.TYPE_INT_ARGB).createGraphics()
                try {
                    DiffLineChart(counts).paint(graphics, bounds, Color.RED, Color.GREEN)
                } finally {
                    graphics.dispose()
                }
            }
        }
    }
}
