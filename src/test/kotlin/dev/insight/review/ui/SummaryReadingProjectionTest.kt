package dev.insight.review.ui

import dev.insight.codereview.CodeFile
import dev.insight.review.ReviewSummaries
import dev.insight.review.ReviewedFiles
import dev.insight.review.buildSummaryTree
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SummaryReadingProjectionTest {
    private fun summaries(paths: List<String>): ReviewSummaries =
        ReviewSummaries(buildSummaryTree(paths.map { CodeFile(it, "/repo/$it", "val answer = 42\n") }))

    @Test
    fun hierarchyPagesInReadingOrderAndResetsForLevelAndSearchChanges() {
        val pageSize = HIERARCHY_PAGE_ROWS
        val paths = List(2 * pageSize) { "pkg/f${it.toString().padStart(5, '0')}.kt" }
        val summaries = summaries(paths)
        val state = ChangeSummariesViewState()

        fun page() = requireNotNull(SummaryReadingProjection(summaries, state).hierarchy().root)

        assertEquals(paths.take(pageSize - 1), page().children.map { it.node.path })
        assertEquals(pageSize + 1, page().remainingChildren)
        state.showMoreRows()
        assertEquals(1, page().remainingChildren)
        state.selectLevel(2, summaries.tree)
        assertEquals(pageSize + 1, page().remainingChildren)
        state.showMoreRows()
        state.fuzzy = "pkg"
        assertEquals(pageSize + 1, page().remainingChildren)

        val exactPage = summaries(paths.take(pageSize - 1))
        val root = requireNotNull(SummaryReadingProjection(exactPage, ChangeSummariesViewState()).hierarchy().root)
        assertEquals(pageSize - 1, root.children.size)
        assertEquals(0, root.remainingChildren)
    }

    @Test
    fun hierarchyRevealUsesTheSameOrderAsThePageIncludingItsBranches() {
        val paths = List(HIERARCHY_PAGE_ROWS) { "pkg/f${it.toString().padStart(5, '0')}.kt" } + "other.kt"
        val summaries = summaries(paths)
        val state = ChangeSummariesViewState().apply { reveal = "file:${paths[HIERARCHY_PAGE_ROWS - 1]}" }
        val folded = SummaryReadingProjection(summaries, state).hierarchy()
        assertNull(folded.revealedIndex)
        assertTrue(requireNotNull(folded.root).children.first().folded)

        state.selectLevel(2, summaries.tree)
        val open = SummaryReadingProjection(summaries, state).hierarchy()
        assertEquals(HIERARCHY_PAGE_ROWS + 1, open.revealedIndex)
        val folder = requireNotNull(open.root).children.first()
        assertFalse(folder.folded)
        assertEquals(
            state.reveal,
            folder.children
                .last()
                .node.identity,
        )
        assertEquals(0, folder.remainingChildren)
    }

    @Test
    fun filteredViewsRetainAncestorsAndUseTheMergedFolderIdentity() {
        val summaries = summaries(listOf("project/deep/storage/target.kt", "project/deep/storage/other.kt", "project/top.kt"))
        val state = ChangeSummariesViewState().apply { fuzzy = "target" }
        val projection = SummaryReadingProjection(summaries, state)
        val root = requireNotNull(projection.hierarchy().root)
        val folder = root.children.single()
        assertEquals("project", summaries.tree.rootDirectoryPrefix)
        assertEquals("directory:project/deep/storage", folder.node.identity)
        assertEquals(
            "file:project/deep/storage/target.kt",
            folder.children
                .single()
                .node.identity,
        )
        assertEquals(
            listOf(
                root.node.identity,
                folder.node.identity,
                folder.children
                    .single()
                    .node.identity,
            ),
            projection.document().rail.map { it.node.identity },
        )
        assertTrue(projection.document().rail.all { it.files == 0..0 })
    }

    @Test
    fun unviewedFilterIntersectsSearchAndUpdatesWhenReviewMarksChange() {
        val reviewedMatch = "project/docs/target-reviewed.kt"
        val unviewedMatch = "project/src/target-open.kt"
        val unviewedNonMatch = "project/src/notes.kt"
        val summaries = summaries(listOf(reviewedMatch, unviewedMatch, unviewedNonMatch))
        val reviewed =
            ReviewedFiles().apply {
                restore(summaries.tree.fileNodes.map { requireNotNull(it.file) })
                set(listOf(reviewedMatch), true)
            }
        val state =
            ChangeSummariesViewState(reviewed).apply {
                showOnlyUnviewed = true
                fuzzy = "target"
            }
        val filtered = SummaryReadingProjection(summaries, state)
        val root = requireNotNull(filtered.hierarchy().root)
        val folder = root.children.single()
        assertEquals("directory:project/src", folder.node.identity)
        assertEquals(
            unviewedMatch,
            folder.children
                .single()
                .node.path,
        )
        assertEquals(listOf(unviewedMatch), filtered.fileNodes.map { it.path })
        assertEquals(
            listOf(root.node.identity, folder.node.identity, "file:$unviewedMatch"),
            filtered.document().rail.map { it.node.identity },
        )

        reviewed.set(listOf(unviewedMatch), true)
        val emptySearch = SummaryReadingProjection(summaries, state)
        assertNull(emptySearch.hierarchy().root)
        assertEquals(0, emptySearch.document().loaded)
        assertEquals("No summaries match the search.", state.emptyFilterMessage())

        state.fuzzy = ""
        assertEquals(listOf(unviewedNonMatch), SummaryReadingProjection(summaries, state).fileNodes.map { it.path })
        reviewed.set(listOf(unviewedNonMatch), true)
        val allViewed = SummaryReadingProjection(summaries, state)
        assertNull(allViewed.hierarchy().root)
        assertTrue(allViewed.document().rail.isEmpty())
        assertEquals("No unviewed files.", state.emptyFilterMessage())
    }

    @Test
    fun documentPagesFilesAndKeepsTheFullFolderRangeAcrossReveal() {
        val pageSize = DOCUMENT_PAGE_FILES
        val paths = List(pageSize + 5) { "pkg/f${it.toString().padStart(5, '0')}.kt" }
        val summaries = summaries(paths)
        val state = ChangeSummariesViewState()
        val first = SummaryReadingProjection(summaries, state)
        val firstPage = first.document()
        assertEquals(paths, first.fileNodes.map { it.path })
        assertEquals(pageSize, firstPage.loaded)
        assertEquals(paths.indices, firstPage.rail.first().files)
        assertEquals(paths.take(pageSize), firstPage.rail.drop(1).map { it.node.path })

        state.reveal = "file:${paths.last()}"
        val revealed = SummaryReadingProjection(summaries, state).document()
        assertEquals(paths.lastIndex, revealed.revealedIndex)
        assertEquals(paths.size, revealed.loaded)
        assertEquals(paths.indices, revealed.rail.first().files)
        assertEquals(2 * pageSize, state.documentFiles)
    }
}
