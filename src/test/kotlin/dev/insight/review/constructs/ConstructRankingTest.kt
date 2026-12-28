package dev.insight.review.constructs

import dev.insight.decisions.DecisionAnswer
import dev.insight.decisions.DecisionQuestion
import dev.insight.decisions.DecisionRequest
import dev.insight.decisions.DecisionResponse
import dev.insight.decisions.DecisionUsage
import dev.insight.prompts.Prompts
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class ConstructRankingTest {
    private val text = (1..20).joinToString("\n") { "line $it" }
    private val file =
        FileConstructs(
            "src/A.kt",
            "/p/src/A.kt",
            listOf(
                ConstructRange(5, 6, ConstructKind.TRY_CATCH, "catch IOException", "try {"),
                ConstructRange(12, 12, ConstructKind.THROW_RAISE, "throw", "throw e"),
                ConstructRange(15, 15, ConstructKind.ASSERTION, "require", "require(x)"),
            ),
        )

    private fun cases() = file.ranges.map { buildRankCase(file, it, text) }

    @Test fun `case code numbers lines and marks the site`() {
        val case = buildRankCase(file, file.ranges[0], text, contextLines = 1)
        assertEquals(listOf("  4 | line 4", "> 5 | line 5", "> 6 | line 6", "  7 | line 7"), case.code.lines())
    }

    @Test fun `case id changes with file text so stale answers are not reused`() {
        val range = file.ranges[0]
        assertEquals(rankCaseId(file, range, text), buildRankCase(file, range, text).id)
        assertNotEquals(rankCaseId(file, range, text), rankCaseId(file, range, "$text\nmore"))
    }

    @Test fun `ranker asks one noul per site and reports scores per case`() =
        runBlocking {
            val requests = mutableListOf<DecisionRequest>()
            val ranker =
                ConstructRanker({ request ->
                    synchronized(requests) { requests += request }
                    DecisionResponse("jev", request.questions.keys.associateWith { DecisionAnswer.Noul(0.8) }, DecisionUsage(1, 1))
                }, Prompts.BUNDLED, batchSize = 2)
            val results = mutableListOf<RankBatchResult>()
            ranker.rank("  Is the  exception ignored? ", cases()) { results += it }

            assertEquals(2, requests.size)
            assertTrue(requests.flatMap { it.questions.values }.all { it is DecisionQuestion.Noul })
            val instructions =
                requests
                    .first()
                    .questions.values
                    .first()
                    .instructions.asJsonObject
            assertEquals("Is the exception ignored?", instructions["question"].asString)
            assertEquals("src/A.kt", instructions.getAsJsonObject("site")["file"].asString)
            assertEquals(cases().associate { it.id to 0.8 }, results.flatMap { it.scores.entries }.associate { it.key to it.value })
        }

    @Test fun `failed requests are failures, not low scores`() =
        runBlocking {
            val ranker = ConstructRanker({ throw IOException("down") }, Prompts.BUNDLED, batchSize = 10)
            val results = mutableListOf<RankBatchResult>()
            ranker.rank("Q?", cases()) { results += it }
            assertTrue(results.single().scores.isEmpty())
            assertEquals(cases().associate { it.id to "down" }, results.single().failures)
        }

    @Test fun `cache keeps scores per normalized question and evicts the oldest`() {
        val cache = ConstructRankingCache(maxQuestions = 2)
        cache.record("Is it  ignored?", mapOf("a" to 0.9))
        cache.record("Is it ignored?", mapOf("b" to 0.1))
        assertEquals(mapOf("a" to 0.9, "b" to 0.1), cache.scores(" Is it ignored? "))
        cache.record("Second?", mapOf("a" to 0.2))
        cache.record("Third?", mapOf("a" to 0.3))
        assertFalse("Is it ignored?" in cache.questions())
        assertEquals(listOf("Third?", "Second?"), cache.questions())
    }
}
