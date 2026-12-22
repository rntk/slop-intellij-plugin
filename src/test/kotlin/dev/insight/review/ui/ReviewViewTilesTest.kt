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
        val ids =
            mapOf(
                CanvasTabKey.Summaries to "view-summaries",
                CanvasTabKey.SummarySplit to "view-summary-split",
                CanvasTabKey.HeatmapPage.HEATMAP to "view-heatmap-page-heatmap",
                CanvasTabKey.MetricPage.TREND to "view-metric-page-trend",
            )
        for ((key, id) in ids) assertEquals(key.toString(), id, viewTileId(key))
        assertTrue(tabKeyObjects(CanvasTabKey::class).map(::viewTileId).none { it == SOURCE_TILE || it == CHAT_TILE })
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
