package dev.insight.review.ui

import dev.insight.review.CanvasTabKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.reflect.KClass

/** The objects and enum constants among [type] and its sealed subtypes. */
private fun tabKeyObjects(type: KClass<out CanvasTabKey>): List<CanvasTabKey> =
    type.sealedSubclasses.flatMap { sub ->
        listOfNotNull<CanvasTabKey>(sub.objectInstance) +
            sub.java.enumConstants
                .orEmpty()
                .filterIsInstance<CanvasTabKey>() +
            tabKeyObjects(sub)
    }

class ReviewViewTilesTest {
    @Test fun `view tiles have stable ids distinct from the source and chat tiles`() {
        val keys =
            listOf(
                CanvasTabKey.Summaries,
                CanvasTabKey.SummarySplit,
                CanvasTabKey.SummaryOutline,
                CanvasTabKey.SummaryExplorer,
                CanvasTabKey.SummaryTree,
                CanvasTabKey.SummaryDiff,
                CanvasTabKey.FileTree,
                CanvasTabKey.Hierarchy,
                CanvasTabKey.Document,
                CanvasTabKey.Charts,
                CanvasTabKey.ChartLines,
                CanvasTabKey.ChartTree,
                CanvasTabKey.ChartCircles,
                CanvasTabKey.ChartRadar,
                CanvasTabKey.Constructs,
                CanvasTabKey.ReportViewer,
                CanvasTabKey.Topics,
                CanvasTabKey.Grouping,
                CanvasTabKey.Atoms,
                CanvasTabKey.Heatmap,
                CanvasTabKey.HeatmapPage.HEATMAP,
                CanvasTabKey.HeatmapPage.MATCH,
                CanvasTabKey.Wall,
                CanvasTabKey.Words,
                CanvasTabKey.WordChanges,
                CanvasTabKey.DiffOverview,
                CanvasTabKey.WordConstructs,
                CanvasTabKey.Metrics,
                CanvasTabKey.MetricPage.METRICS,
                CanvasTabKey.MetricPage.COMPLEXITY,
                CanvasTabKey.MetricPage.TREND,
                CanvasTabKey.Moves,
                CanvasTabKey.Walkthrough,
            )
        assertEquals(
            listOf(
                "view-summaries",
                "view-summary-split",
                "view-summary-outline",
                "view-summary-explorer",
                "view-summary-tree",
                "view-summary-diff",
                "view-file-tree",
                "view-hierarchy",
                "view-document",
                "view-charts",
                "view-chart-lines",
                "view-chart-tree",
                "view-chart-circles",
                "view-chart-radar",
                "view-constructs",
                "view-report-viewer",
                "view-topics",
                "view-grouping",
                "view-atoms",
                "view-heatmap",
                "view-heatmap-page-heatmap",
                "view-heatmap-page-match",
                "view-wall",
                "view-words",
                "view-word-changes",
                "view-diff-overview",
                "view-word-constructs",
                "view-metrics",
                "view-metric-page-metrics",
                "view-metric-page-complexity",
                "view-metric-page-trend",
                "view-moves",
                "view-walkthrough",
            ),
            keys.map(::viewTileId),
        )
        assertTrue(keys.map(::viewTileId).none { it == SOURCE_TILE || it == CHAT_TILE })
    }

    @Test fun `every category, enum page and page object has its own tile id`() {
        val keys = tabKeyObjects(CanvasTabKey::class)
        assertTrue("found only ${keys.size} keys", keys.size > 40)
        val clashes = keys.groupBy(::viewTileId).filterValues { it.size > 1 }
        assertTrue("Tile ids shared by several keys: $clashes", clashes.isEmpty())
    }

    @Test fun `counts read as numbers with singular or plural labels`() {
        assertEquals(ReviewTileStat("1", "file"), countStat(1, "file"))
        assertEquals(ReviewTileStat("12,345", "files"), countStat(12_345, "file"))
        assertEquals(ReviewTileStat("2", "untracked included"), countStat(2, "untracked included", "untracked included"))
    }

    @Test fun `an idle empty chat shows nothing and a busy one says it is replying`() {
        assertTrue(chatStats(0, busy = false).isEmpty())
        assertEquals(listOf(ReviewTileStat("…", "replying")), chatStats(0, busy = true))
        assertEquals(listOf(ReviewTileStat("3", "messages"), ReviewTileStat("…", "replying")), chatStats(3, busy = true))
    }
}
