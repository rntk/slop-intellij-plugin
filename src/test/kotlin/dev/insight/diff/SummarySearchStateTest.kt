package dev.insight.diff

import dev.insight.model.ReviewFile
import dev.insight.review.ReviewSummaries
import dev.insight.review.buildSummaryTree
import dev.insight.review.fuzzyMatches
import dev.insight.review.summarize
import dev.insight.review.ui.ChangeSummariesViewState
import dev.insight.review.ui.SummaryMatch
import dev.insight.review.ui.SummaryTrace
import dev.insight.review.ui.selectionContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SummarySearchStateTest {
    @Test
    fun `a search with no matches hides all summaries and keeps its breadcrumb`() {
        val tree =
            buildSummaryTree(
                listOf("a.kt", "b.kt").map { path ->
                    ReviewFile(path, "/repo/$path", null, "deleted", "@@ -1 +0,0 @@\n-old\n", "1")
                },
            )
        val summaries = ReviewSummaries(tree).summarize(tree.nodes.associate { it.id to "Deletes ${it.label}." })
        val state = ChangeSummariesViewState(filtering = true)
        val context = selectionContext(tree.root.identity, summaries.text(tree.root.id)!!, 0, 7)!!
        val trace =
            SummaryTrace(
                context.identity,
                context.summary,
                context.word,
                context.context,
                context.query,
                tree.root.children.map { SummaryMatch(it, tree[it].identity, false, 1) },
            )
        state.shownNodes(summaries)
        state.showTrace(tree, trace)
        assertEquals(emptySet<String>(), state.shownNodes(summaries))
        assertEquals(context.query, state.crumbs.single().query)
        assertNull(state.resummaryRequest(summaries))
        state.backTo(0)
        assertNull(state.shownNodes(summaries))
    }

    @Test
    fun `fuzzy matching forgives gaps and one typo but needs every word`() {
        assertTrue(fuzzyMatches("summary", "ChangeSummaryModel.kt"))
        assertTrue("Letters in order of one word", fuzzyMatches("chsum", "ChangeSummaryModel.kt builds the tree"))
        assertTrue("One typo from four letters on", fuzzyMatches("trea", "builds the tree"))
        assertTrue("Every word must match", fuzzyMatches("tree builds", "builds the tree"))
        assertFalse(fuzzyMatches("tree parser", "builds the tree"))
        assertFalse("Short words need an exact substring", fuzzyMatches("tx", "builds the tree"))
    }
}
