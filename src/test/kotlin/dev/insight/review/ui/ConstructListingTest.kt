package dev.insight.review.ui

import dev.insight.review.constructs.ConstructDirectoryNode
import dev.insight.review.constructs.ConstructFileNode
import dev.insight.review.constructs.ConstructKind
import dev.insight.review.constructs.ConstructRange
import dev.insight.review.constructs.ConstructReport
import dev.insight.review.constructs.FileConstructs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ConstructListingTest {
    private val early = range(2)
    private val late = range(9)
    private val other = range(4)
    private val report =
        ConstructReport(
            listOf(FileConstructs("src/b/B.kt", "/B.kt", listOf(early, late)), FileConstructs("src/a/A.kt", "/A.kt", listOf(other))),
            totalFilesScanned = 3,
            unsupportedFiles = 1,
        )

    private fun range(line: Int) = ConstructRange(line, line, ConstructKind.RETURN, "return", "")

    private fun List<ConstructListRow>.leaves(): List<Any> =
        flatMap { if (it.children.isEmpty()) listOf(it.content) else it.children.leaves() }

    @Test fun `without a question every occurrence is listed in folders`() {
        val listing = constructListing(report, scores = null, threshold = 0.7, byScore = true)
        assertEquals(report, listing.report)
        assertNull(listing.askStats)
        assertEquals(listOf(other, early, late), listing.items.map { it.range })
        assertEquals(listOf(0, 1, 2), listing.items.map { it.globalIndex })
        assertEquals("rows and items share one order", listing.items, listing.rows.leaves())
        assertTrue(listing.rows.single().content is ConstructDirectoryNode)
        assertTrue(listing.items.none { it.showPath || it.score != null })
    }

    @Test fun `by score lists the best first and breaks ties by path and line`() {
        val scores = mapOf(("src/b/B.kt" to early) to 0.8, ("src/b/B.kt" to late) to 0.9, ("src/a/A.kt" to other) to 0.8)
        val listing = constructListing(report, scores, threshold = 0.7, byScore = true)
        assertEquals(listOf(0.9, 0.8, 0.8), listing.items.map { it.score })
        assertEquals(listOf(late, other, early), listing.items.map { it.range })
        assertEquals(listing.items, listing.rows.map { it.content })
        assertTrue(listing.items.all { it.showPath })
    }

    @Test fun `the threshold is inclusive and kept occurrences stay without a score`() {
        val scores = mapOf(("src/b/B.kt" to early) to 0.7, ("src/b/B.kt" to late) to 0.69)
        val filtered = constructListing(report, scores, threshold = 0.7, byScore = false)
        assertEquals(listOf(early), filtered.items.map { it.range })
        assertEquals(ConstructAskStats(ranked = 2, matching = 1, unranked = 1), filtered.askStats)

        val kept = constructListing(report, scores, threshold = 0.7, byScore = true) { it.second == other }
        assertEquals(listOf(early, other), kept.items.map { it.range })
        assertNull(kept.items.last().score)
    }

    @Test fun `folders of a ranked list keep the scores and drop emptied files`() {
        val listing = constructListing(report, mapOf(("src/a/A.kt" to other) to 1.0), threshold = 0.5, byScore = false)
        assertEquals(1.0, listing.items.single().score!!, 0.0)
        val folder = listing.rows.single().content as ConstructDirectoryNode
        assertEquals(1, folder.rangeCount)
        assertTrue(listing.rows.none { it.content is ConstructFileNode })
        assertEquals(1, listing.report.files.size)
        assertEquals(3, listing.report.totalFilesScanned)
    }

    @Test fun `selection follows its occurrence and falls back to the first`() {
        val all = constructListing(report, null, 0.7, byScore = false).items
        val narrowed = constructListing(report, mapOf(("src/b/B.kt" to late) to 0.9), 0.7, byScore = true).items
        assertEquals(all.indexOfFirst { it.range == late }, restoredSelection(all, narrowed.single()))
        assertEquals(0, restoredSelection(narrowed, all.first()))
        assertEquals(0, restoredSelection(all, null))
    }
}
