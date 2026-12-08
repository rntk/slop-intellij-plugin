package dev.insight.review.ui

import dev.insight.review.ChartSearchResult
import dev.insight.review.LineChartMetric
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ChartSearchTextTest {
    @Test fun `metric tab shows the metric itself without a search`() {
        assertEquals(LineChartMetric.LINES.label to LineChartMetric.LINES.description, chartMetricTabText(LineChartMetric.LINES, null))
        val search = ChartSearchResult("q", listOf("a"), setOf("a"))
        assertEquals(LineChartMetric.LINES.label to LineChartMetric.LINES.description, chartMetricTabText(LineChartMetric.LINES, search))
    }

    @Test fun `found tab names the search and its file count`() {
        val query = "x".repeat(40)
        val (title, tooltip) = chartMetricTabText(LineChartMetric.FOUND, ChartSearchResult(query, listOf("a", "b"), setOf("a", "b")))
        assertEquals("Search: " + "x".repeat(27) + "…", title)
        assertEquals("2 files found for “$query”", tooltip)
    }

    @Test fun `search hint depends on the review kind`() {
        assertTrue(chartSearchHint(true).startsWith("Find changed files"))
        assertTrue(chartSearchHint(false).startsWith("Find files"))
    }

    @Test fun `search failure falls back to the exception class`() {
        assertEquals("The search failed: boom", chartSearchFailure(IllegalStateException("boom")))
        assertEquals("The search failed: IllegalStateException", chartSearchFailure(IllegalStateException()))
    }
}
