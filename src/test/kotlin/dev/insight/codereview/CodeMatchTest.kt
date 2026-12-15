package dev.insight.codereview

import dev.insight.decisions.DecisionAnswer
import dev.insight.decisions.DecisionQuestion
import dev.insight.decisions.DecisionRequest
import dev.insight.decisions.DecisionResponse
import dev.insight.decisions.DecisionUsage
import dev.insight.review.RadarSymbolKind
import dev.insight.review.errors.RankBatchResult
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class CodeMatchTest {
    private val text = (1..40).joinToString("\n") { "line $it" }

    private fun atom(
        name: String,
        lines: IntRange,
        file: String = "A.kt",
        source: String = text,
    ) = DeepTopicSource(
        path = "$file#$name:${lines.first}",
        filePath = file,
        absolutePath = "/root/$file",
        qualifiedName = name,
        symbolKind = RadarSymbolKind.FUNCTION,
        lines = lines,
        fileText = source,
        text = "",
        symbolCounts = null,
        fingerprint = "$file$name",
    )

    @Test
    fun `reference identity and summary reflect metadata and trimmed code`() {
        val a = CodeMatchReference("  fun foo() = 1  ", label = "foo", filePath = "A.kt", kind = RadarSymbolKind.FUNCTION, lines = 10..12)
        val b = CodeMatchReference("fun foo() = 1", label = "foo", filePath = "A.kt", kind = RadarSymbolKind.FUNCTION, lines = 10..12)
        assertEquals(a.id, b.id)
        assertEquals("Function foo · A.kt:10-12", a.displaySummary())

        val snippet = CodeMatchReference("val x = 1\nval y = 2")
        assertEquals("Custom code snippet (2 lines)", snippet.displaySummary())
        assertNotEquals(a.id, snippet.id)
    }

    @Test
    fun `cache key normalizes query and falls back to default query when blank`() {
        val ref = CodeMatchReference("fun foo() = 1", label = "foo")
        assertEquals(codeMatchCacheKey(ref, "  same   retry "), codeMatchCacheKey(ref, "same retry"))
        assertEquals(codeMatchCacheKey(ref, ""), codeMatchCacheKey(ref, DEFAULT_MATCH_QUERY))
        assertNotEquals(codeMatchCacheKey(ref, "retry"), codeMatchCacheKey(ref, "error"))
    }

    @Test
    fun `scope notice states scoped search clearly`() {
        assertEquals(
            "Scoped search: searches only the 3 files in Diff review, not the whole project.",
            codeMatchScopeNotice("Diff review", 3),
        )
        assertEquals(
            "Scoped search: changed files in this diff only, not the whole project. (2 files)",
            codeMatchScopeNotice("Diff review", 2, "Scoped search: changed files in this diff only, not the whole project."),
        )
        assertEquals(
            "Scoped search: searches only the files in the current scope, not the whole project.",
            codeMatchScopeNotice(null, 0),
        )
    }

    @Test
    fun `ranker sends reference and query in state and candidate blocks as noul questions`() =
        runBlocking {
            val requests = mutableListOf<DecisionRequest>()
            val ranker =
                CodeMatchRanker({ request ->
                    synchronized(requests) { requests += request }
                    DecisionResponse("jev", request.questions.keys.associateWith { DecisionAnswer.Noul(0.8) }, DecisionUsage(1, 1))
                }, batchSize = 2)
            val blocks = heatFiles(listOf(atom("a", 5..10), atom("b", 20..30)), minGapLines = Int.MAX_VALUE).single().blocks
            val ref = CodeMatchReference("retryWithBackoff()", label = "retryWithBackoff", filePath = "Retry.kt", kind = RadarSymbolKind.FUNCTION, lines = 3..3)
            val results = mutableListOf<RankBatchResult>()
            ranker.rank(ref, "  uses   same retry? ", blocks) { results += it }

            assertEquals(1, requests.size)
            val state = requests.single().state.asJsonObject
            assertEquals("uses same retry?", state["query"].asString)
            val refJson = state.getAsJsonObject("reference")
            assertEquals("Retry.kt", refJson["file"].asString)
            assertEquals("retryWithBackoff", refJson["declaration"].asString)
            assertEquals("3 | retryWithBackoff()", refJson["code"].asString)

            val question = requests.single().questions.values.first()
            assertTrue(question is DecisionQuestion.Noul && question.criteria != null)
            assertEquals(blocks.associate { it.id to 0.8 }, results.flatMap { it.scores.entries }.associate { it.key to it.value })
        }

    @Test
    fun `ranker uses default query when query is blank and reports failures per block`() =
        runBlocking {
            val requests = mutableListOf<DecisionRequest>()
            val blocks = heatFiles(listOf(atom("a", 5..10)), minGapLines = Int.MAX_VALUE).single().blocks
            val ref = CodeMatchReference("fun x() = 1")

            CodeMatchRanker({ request ->
                requests += request
                DecisionResponse("jev", request.questions.keys.associateWith { DecisionAnswer.Noul(0.6) }, DecisionUsage(1, 1))
            }).rank(ref, "   ", blocks) {}
            assertEquals(DEFAULT_MATCH_QUERY, requests.single().state.asJsonObject["query"].asString)

            val failures = mutableListOf<RankBatchResult>()
            CodeMatchRanker({ throw IOException("down") }).rank(ref, "q", blocks) { failures += it }
            assertTrue(failures.single().scores.isEmpty())
            assertEquals(blocks.map { it.id }.toSet(), failures.single().failures.keys)
        }
}
