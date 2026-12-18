package dev.insight.codereview

import dev.insight.decisions.DecisionAnswer
import dev.insight.decisions.DecisionContextLimitException
import dev.insight.decisions.DecisionQuestion
import dev.insight.decisions.DecisionRequest
import dev.insight.decisions.DecisionResponse
import dev.insight.decisions.DecisionUsage
import dev.insight.review.RadarSymbolKind
import dev.insight.review.constructs.RankBatchResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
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
    fun `scope notice is short and tooltip explains scoped search`() {
        assertEquals("Diff review · 3 files", codeMatchScopeNotice("Diff review", 3))
        assertEquals("Diff review · 1 file", codeMatchScopeNotice("Diff review", 1))
        assertEquals("Current scope", codeMatchScopeNotice(null, 0))
        assertEquals(
            "Scoped search: changed files in this diff only, not the whole project.",
            codeMatchScopeTooltip("Scoped search: changed files in this diff only, not the whole project."),
        )
        assertTrue("not the whole project" in codeMatchScopeTooltip())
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
            val ref =
                CodeMatchReference(
                    "retryWithBackoff()",
                    label = "retryWithBackoff",
                    filePath = "Retry.kt",
                    kind = RadarSymbolKind.FUNCTION,
                    lines =
                        3..3,
                )
            val results = mutableListOf<RankBatchResult>()
            ranker.rank(ref, "  uses   same retry? ", blocks) { results += it }

            assertEquals(1, requests.size)
            val state = requests.single().state.asJsonObject
            assertEquals("uses same retry?", state["query"].asString)
            val refJson = state.getAsJsonObject("reference")
            assertEquals("Retry.kt", refJson["file"].asString)
            assertEquals("retryWithBackoff", refJson["declaration"].asString)
            assertEquals("3 | retryWithBackoff()", refJson["code"].asString)

            val question =
                requests
                    .single()
                    .questions.values
                    .first()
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
            assertEquals(
                DEFAULT_MATCH_QUERY,
                requests
                    .single()
                    .state.asJsonObject["query"]
                    .asString,
            )

            val failures = mutableListOf<RankBatchResult>()
            CodeMatchRanker({ throw IOException("down") }).rank(ref, "q", blocks) { failures += it }
            assertTrue(failures.single().scores.isEmpty())
            assertEquals(blocks.map { it.id }.toSet(), failures.single().failures.keys)
        }

    @Test
    fun `ranker splits context limit failures and reports each block once`() =
        runBlocking {
            val blocks =
                heatFiles(
                    listOf(atom("a", 1..2), atom("b", 5..6), atom("c", 10..11), atom("oversized", 15..30)),
                    minGapLines = Int.MAX_VALUE,
                ).single().blocks
            val attempts = mutableListOf<List<String>>()
            val results = mutableListOf<RankBatchResult>()
            val scores = mapOf("a" to 0.1, "b" to 0.2, "c" to 0.3)
            val ranker =
                CodeMatchRanker({ request ->
                    val names =
                        request.questions.mapValues { (_, question) ->
                            question.instructions.asJsonObject
                                .getAsJsonObject("block")["declaration"]
                                .asString
                        }
                    attempts += names.values.toList()
                    if ("oversized" in names.values) throw DecisionContextLimitException("context window exceeded")
                    val answers = names.mapValues { (_, name) -> DecisionAnswer.Noul(scores.getValue(name)) }
                    DecisionResponse("jev", answers, DecisionUsage(1, 1))
                }, batchSize = 4, parallelism = 1)

            ranker.rank(CodeMatchReference("fun x() = 1"), "q", blocks) { results += it }

            assertEquals(
                listOf(listOf("a", "b", "c", "oversized"), listOf("a", "b"), listOf("c", "oversized"), listOf("c"), listOf("oversized")),
                attempts,
            )
            assertEquals(
                listOf(
                    RankBatchResult(mapOf(blocks[0].id to 0.1, blocks[1].id to 0.2), emptyMap()),
                    RankBatchResult(mapOf(blocks[2].id to 0.3), emptyMap()),
                    RankBatchResult(emptyMap(), mapOf(blocks[3].id to "context window exceeded")),
                ),
                results,
            )
        }

    @Test
    fun `ranker recovers all scores when the context limit only affects the original batch`() =
        runBlocking {
            val blocks =
                heatFiles(
                    listOf(atom("a", 1..2), atom("b", 5..6), atom("c", 10..11)),
                    minGapLines = Int.MAX_VALUE,
                ).single().blocks
            val attempts = mutableListOf<Int>()
            val results = mutableListOf<RankBatchResult>()
            val ranker =
                CodeMatchRanker({ request ->
                    attempts += request.questions.size
                    if (request.questions.size > 2) throw DecisionContextLimitException("context window exceeded")
                    DecisionResponse("jev", request.questions.keys.associateWith { DecisionAnswer.Noul(0.8) }, DecisionUsage(1, 1))
                }, batchSize = 3, parallelism = 1)

            ranker.rank(CodeMatchReference("fun x() = 1"), "q", blocks) { results += it }

            assertEquals(listOf(3, 1, 2), attempts)
            assertEquals(blocks.map { it.id to 0.8 }, results.flatMap { result -> result.scores.map { it.toPair() } })
            assertTrue(results.all { it.failures.isEmpty() })
        }

    @Test
    fun `ranker propagates cancellation during a split retry`() {
        val blocks = heatFiles(listOf(atom("a", 5..10), atom("b", 20..30)), minGapLines = Int.MAX_VALUE).single().blocks
        val cancellation = CancellationException("cancel retry")
        val attempts = mutableListOf<Int>()
        val results = mutableListOf<RankBatchResult>()
        val ranker =
            CodeMatchRanker({ request ->
                attempts += request.questions.size
                if (request.questions.size > 1) throw DecisionContextLimitException("context window exceeded")
                throw cancellation
            }, batchSize = 2, parallelism = 1)

        val thrown =
            assertThrows(CancellationException::class.java) {
                runBlocking {
                    ranker.rank(CodeMatchReference("fun x() = 1"), "q", blocks) { results += it }
                }
            }

        assertEquals(cancellation.message, thrown.message)
        assertEquals(listOf(2, 1), attempts)
        assertTrue(results.isEmpty())
    }

    private fun heatBlock(
        file: String,
        lines: IntRange,
    ) = HeatBlock(file, "/root/$file", "fn", RadarSymbolKind.FUNCTION, lines, "code")

    @Test
    fun `reference block is the same file with overlapping lines`() {
        val reference = CodeMatchReference(code = "code", filePath = "A.kt", lines = 10..20)

        assertTrue(isReferenceBlock(reference, heatBlock("A.kt", 10..20)))
        assertTrue(isReferenceBlock(reference, heatBlock("A.kt", 20..30)))
        assertTrue(isReferenceBlock(reference, heatBlock("A.kt", 1..48)))
        assertFalse(isReferenceBlock(reference, heatBlock("A.kt", 21..30)))
        assertFalse(isReferenceBlock(reference, heatBlock("B.kt", 10..20)))
    }

    @Test
    fun `pasted reference without file or lines matches no block`() {
        val block = heatBlock("A.kt", 1..10)

        assertFalse(isReferenceBlock(CodeMatchReference(code = "code"), block))
        assertFalse(isReferenceBlock(CodeMatchReference(code = "code", filePath = "A.kt"), block))
        assertFalse(isReferenceBlock(CodeMatchReference(code = "code", lines = 1..10), block))
    }
}
