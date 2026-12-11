package dev.insight.diff

import dev.insight.review.ExplainTarget
import dev.insight.review.ReviewSummaries
import dev.insight.review.SummaryLevel
import dev.insight.review.buildSummaryTree
import dev.insight.review.chainTo
import dev.insight.review.explainHeading
import dev.insight.review.explainRequest
import dev.insight.review.summarize
import dev.insight.review.textOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ExplainTest {
    private fun file(path: String) = ReviewFile(path, "/repo/$path", null, "modified", "-old\n+new\n", "1")

    private val paths = listOf("src/app/Cache.kt", "src/app/Store.kt", "docs/README.md")
    private val tree = buildSummaryTree(paths.map(::file))
    private val summaries = ReviewSummaries(tree).summarize(tree.nodes.associate { it.id to "Summary of ${it.identity}." })

    @Test fun `the heading keeps the location on its first line and the instructions below`() {
        assertEquals("Explain src/app/", explainHeading("src/app/", "  "))
        assertEquals("Explain src/app/\nWhy a cache?\nFocus on errors.", explainHeading("src/app/", " Why a cache?\nFocus on errors. "))
    }

    @Test fun `a link target is the summary entry with what the dialog asked`() {
        val node = tree.nodes.single { it.location == "src/app/Store.kt" }
        assertEquals("Summary of file:src/app/Store.kt.", summaries.textOf(node))
        // A version of the tree that is not summarized yet has no text for the entry.
        assertNull(ReviewSummaries(tree).textOf(node))
    }

    @Test fun `the context chains the summaries from the root down to the entry`() {
        val node = tree.nodes.single { it.location == "src/app/Store.kt" }
        assertEquals(listOf("All changes", "src/", "src/app/", "src/app/Store.kt"), summaries.chainTo(node).map { it.label })
        assertEquals(
            listOf("Summary of root.", "Summary of directory:src.", "Summary of directory:src/app.", "Summary of file:src/app/Store.kt."),
            summaries.chainTo(node).map { it.text },
        )
        // Missing levels are skipped, and a level that repeats the one below adds nothing.
        val folder = tree.nodes.single { it.location == "src/app/" }
        val partial =
            ReviewSummaries(tree).summarize(
                tree.nodes
                    .filter { it.id != tree.root.id }
                    .associate { it.id to if (it.id == folder.id) "Same." else "Summary of ${it.identity}." },
                reuseSingleChildren = false,
            )
        assertEquals(listOf("src/", "src/app/", "src/app/Store.kt"), partial.chainTo(node).map { it.label })
        val repeated = summaries.summarize(mapOf(node.id to "Same.", folder.id to "Same."), reuseSingleChildren = false)
        assertEquals(listOf("All changes", "src/", "src/app/Store.kt"), repeated.chainTo(node).map { it.label })
        assertEquals(emptyList<SummaryLevel>(), ReviewSummaries(tree).chainTo(node))
    }

    @Test fun `the request asks what, how and why, with the context chain and the user's instructions first`() {
        val target =
            ExplainTarget(
                "src/app/",
                listOf("src/app/Cache.kt", "src/app/Store.kt"),
                context = listOf(SummaryLevel("All changes", "Adds offline mode."), SummaryLevel("src/app/", "Caches reads.")),
                instructions = "Why is the store separate?",
            )
        val request = explainRequest(target, diff = true)
        assertTrue(request.startsWith("Explain src/app/ (2 files):\n- src/app/Cache.kt\n- src/app/Store.kt"))
        assertTrue(request.contains("1. All changes: Adds offline mode.\n2. src/app/ (this entry): Caches reads."))
        assertTrue(request.indexOf("Adds offline mode.") < request.indexOf("Why is the store separate?"))
        assertTrue(request.indexOf("Why is the store separate?") < request.indexOf("What: "))
        assertTrue(request.contains("How: ") && request.contains("Why: "))
        assertTrue(request.contains("say so instead of guessing"))
        assertTrue(request.contains("read_diff_files"))
        assertTrue(request.contains("add_diff_notes"))
        val code = explainRequest(target.copy(lines = 5..9, context = emptyList(), instructions = ""), diff = false)
        assertTrue(code.startsWith("Explain src/app/, lines 5-9"))
        assertTrue(code.contains("read_code"))
        assertTrue(code.contains("add_code_notes"))
        assertFalse(code.contains("The user asks"))
        assertFalse(code.contains("Context, from"))
    }

    @Test fun `long scopes list a bounded number of files`() {
        val many = (1..100).map { "src/F$it.kt" }
        val request = explainRequest(ExplainTarget("src/", many), diff = false)
        assertTrue(request.contains("- src/F40.kt\n- … and 60 more"))
        assertFalse(request.contains("src/F41.kt"))
    }
}
