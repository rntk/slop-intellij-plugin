package dev.insight.review.ui

import dev.insight.codereview.CodeFile
import dev.insight.review.ChartSearchResult
import dev.insight.review.LineChartMetric
import dev.insight.review.RadarSymbolKind
import dev.insight.review.RadarSymbols
import dev.insight.review.ReviewLineChart
import dev.insight.review.buildSummaryTree
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChartsPresentationTest {
    private fun file(
        path: String,
        counts: RadarSymbols? = null,
    ) = CodeFile(path, "/repo/$path", "x\n", symbolCounts = counts)

    private val functions = RadarSymbols(mapOf(RadarSymbolKind.FUNCTION to 2))
    private val withLens = listOf(file("src/a.kt", functions), file("src/b.kt"))
    private val withoutLens = listOf(file("src/a.kt"), file("src/b.kt"))

    @Test fun `offers diff or code metrics, and lenses only for declarations in scope`() {
        val diff = ChartsPresentation(ChartsViewState(), diff = true, searchable = true)
        assertEquals(listOf(LineChartMetric.ADDED, LineChartMetric.REMOVED), diff.page(ChartType.LINES, withLens, 0).metrics)
        val code = ChartsPresentation(ChartsViewState(), diff = false, searchable = true)
        val lens = LineChartMetric.lens(RadarSymbolKind.FUNCTION)
        assertEquals(
            listOf(LineChartMetric.LINES, LineChartMetric.SIZE, LineChartMetric.ITEMS, lens),
            code.page(ChartType.LINES, withLens, 0).metrics,
        )
        assertFalse(lens in code.page(ChartType.LINES, withoutLens, 0).metrics)
    }

    @Test fun `switching metrics keeps an open preview while its entry remains`() {
        val view = ChartsViewState()
        val presentation = ChartsPresentation(view, diff = false, searchable = false)
        val tree = buildSummaryTree(withLens)
        val summary = LineChartPreview("src/a.kt", LineChartPreviewKind.SUMMARY)
        presentation.togglePreview(summary)
        view.lineMetric = LineChartMetric.SIZE
        val page = presentation.page(ChartType.LINES, withLens, 0)
        assertEquals(LineChartMetric.SIZE, page.metric)
        assertEquals(summary, presentation.preview(ReviewLineChart(tree, page.metric)))
        assertTrue(view.followsContent(ChartType.LINES))
        // Toggling the same selection closes it.
        presentation.togglePreview(summary)
        assertNull(view.linesPreview)
        assertFalse(view.followsContent(ChartType.LINES))
    }

    @Test fun `a preview whose entry vanished closes`() {
        val view = ChartsViewState()
        val presentation = ChartsPresentation(view, diff = false, searchable = false)
        view.linesPreview = LineChartPreview("src/gone.kt", LineChartPreviewKind.SOURCE)
        assertNull(presentation.preview(ReviewLineChart(buildSummaryTree(withLens))))
        assertNull(view.linesPreview)
        view.linesPreview = LineChartPreview("src/gone", LineChartPreviewKind.CIRCLES)
        assertNull(presentation.preview(ReviewLineChart(buildSummaryTree(withLens))))
    }

    @Test fun `a lens that disappears falls back to the first metric`() {
        val view = ChartsViewState().apply { lineMetric = LineChartMetric.lens(RadarSymbolKind.FUNCTION) }
        val presentation = ChartsPresentation(view, diff = false, searchable = false)
        assertEquals(LineChartMetric.lens(RadarSymbolKind.FUNCTION), presentation.page(ChartType.LINES, withLens, 0).metric)
        assertEquals(LineChartMetric.LINES, presentation.page(ChartType.LINES, withoutLens, 1).metric)
        // The choice is kept, so the lens returns once its declarations do.
        assertEquals(LineChartMetric.lens(RadarSymbolKind.FUNCTION), presentation.page(ChartType.LINES, withLens, 2).metric)
    }

    @Test fun `a finished search adds the Search tab and its files`() {
        val view = ChartsViewState().apply { lineMetric = LineChartMetric.FOUND }
        val presentation = ChartsPresentation(view, diff = false, searchable = true)
        assertEquals(LineChartMetric.LINES, presentation.page(ChartType.LINES, withLens, 3).metric)
        presentation.searchFinished("handlers", listOf("src/a.kt"), withLens, searchRevision = 3, currentRevision = 3)
        val page = presentation.page(ChartType.LINES, withLens, 3)
        assertEquals(LineChartMetric.FOUND, page.metrics.last())
        assertEquals(LineChartMetric.FOUND, page.metric)
        assertEquals(setOf("src/a.kt"), presentation.only(page.metric))
        assertNull(presentation.only(LineChartMetric.LINES))
        assertEquals("1 file found — see the Search tab.", view.searchStatus)
    }

    @Test fun `a search that finished after the review changed is rejected`() {
        val view = ChartsViewState()
        val presentation = ChartsPresentation(view, diff = false, searchable = true)
        presentation.searchFinished("handlers", listOf("src/a.kt"), withLens, searchRevision = 3, currentRevision = 4)
        assertNull(view.searchResult)
        assertFalse(LineChartMetric.FOUND in presentation.page(ChartType.LINES, withLens, 4).metrics)
        assertEquals("The review changed during the search. Send again to search the current files.", view.searchStatus)
    }

    @Test fun `a new revision drops the previous search`() {
        val view = ChartsViewState()
        val presentation = ChartsPresentation(view, diff = false, searchable = true)
        presentation.searchFinished("handlers", listOf("src/a.kt"), withLens, searchRevision = 3, currentRevision = 3)
        assertTrue(LineChartMetric.FOUND in presentation.page(ChartType.LINES, withLens, 3).metrics)
        assertFalse(LineChartMetric.FOUND in presentation.page(ChartType.LINES, withLens, 4).metrics)
        assertNull(view.searchResult)
        assertNull(view.searchStatus)
    }

    @Test fun `a search without matches keeps the previous result`() {
        val view = ChartsViewState()
        val presentation = ChartsPresentation(view, diff = false, searchable = true)
        view.searchResult = ChartSearchResult("old", listOf("src/b.kt"), setOf("src/b.kt"), 1)
        presentation.searchFinished("nothing", listOf("missing.kt"), withLens, searchRevision = 1, currentRevision = 1)
        assertEquals("old", view.searchResult?.query)
        assertEquals("No matching files for “nothing”.", view.searchStatus)
    }

    @Test fun `only the Tree and an open summary preview of the lines follow content of the same tree`() {
        val view = ChartsViewState()
        assertFalse(view.followsContent(ChartType.LINES))
        assertTrue(view.followsContent(ChartType.TREE))
        view.linesPreview = LineChartPreview("src", LineChartPreviewKind.SUMMARY)
        assertTrue(view.followsContent(ChartType.LINES))
        assertFalse(view.followsContent(ChartType.RADAR))
        assertFalse(view.followsContent(ChartType.CIRCLES))
    }

    @Test fun `metric tab shows the metric itself, whether or not a search ran`() {
        val lines = LineChartMetric.LINES.label to LineChartMetric.LINES.description
        assertEquals(lines, chartMetricTabText(LineChartMetric.LINES, null))
        assertEquals(lines, chartMetricTabText(LineChartMetric.LINES, ChartSearchResult("q", listOf("a"), setOf("a"))))
    }

    @Test fun `found tab names the search and its file count`() {
        val query = "x".repeat(40)
        val (title, tooltip) = chartMetricTabText(LineChartMetric.FOUND, ChartSearchResult(query, listOf("a", "b"), setOf("a", "b")))
        assertEquals("Search: " + "x".repeat(27) + "…", title)
        assertEquals("2 files found for “$query”", tooltip)
    }

    @Test fun `search failure falls back to the exception class`() {
        assertEquals("The search failed: boom", chartSearchFailure(IllegalStateException("boom")))
        assertEquals("The search failed: IllegalStateException", chartSearchFailure(IllegalStateException()))
    }

    @Test fun `chart types round trip through their tab keys`() {
        for (type in ChartType.entries) assertEquals(type, type.toTabKey().toChartType())
    }
}
