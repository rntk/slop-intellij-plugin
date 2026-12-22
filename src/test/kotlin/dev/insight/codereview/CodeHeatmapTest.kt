package dev.insight.codereview

import dev.insight.decisions.DecisionAnswer
import dev.insight.decisions.DecisionFn
import dev.insight.decisions.DecisionQuestion
import dev.insight.decisions.DecisionRequest
import dev.insight.decisions.DecisionResponse
import dev.insight.decisions.DecisionUsage
import dev.insight.review.RadarSymbolKind
import dev.insight.review.constructs.RankBatchResult
import dev.insight.review.reviewFingerprint
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class CodeHeatmapTest {
    private val text = (1..100).joinToString("\n") { "line $it" }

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
    fun `declarations become blocks and code between them becomes its own block`() {
        val file = heatFiles(listOf(atom("b", 20..60), atom("a", 5..10))).single()
        assertEquals(listOf("other code", "a", "other code", "b", "other code"), file.blocks.map { it.name })
        assertEquals(listOf(1..4, 5..10, 11..19, 20..60, 61..100), file.blocks.map { it.lines })
        assertEquals("line 5\nline 6\nline 7\nline 8\nline 9\nline 10", file.blocks[1].code)
    }

    @Test
    fun `short or blank gaps are not blocks`() {
        val source = "x\n\n\nfun a\nend\n\nfun b\nend"
        val file = heatFiles(listOf(atom("a", 4..5, source = source), atom("b", 7..8, source = source))).single()
        assertEquals(listOf("a", "b"), file.blocks.map { it.name })
    }

    @Test
    fun `board search prefers file paths and finds the exact line outside scored blocks`() =
        runBlocking {
            val path = "network/RetryPolicy.kt"
            val file = heatFiles(listOf(atom("retry", 1..1, path, "fun retry() {}\n\tlog(\"attempt failed\")"))).single()
            val other = HeatFile("Notes.txt", "/root/Notes.txt", "network/RetryPolicy.kt", emptyList())
            val files = listOf(other, file)

            assertEquals(HeatBoardHit(file, "RetryPolicy.kt"), searchHeatBoard(files, "network\\RetryPolicy.kt").first())
            val code = searchHeatBoard(files, "attempt failed").single()
            assertEquals(file, code.file)
            assertEquals(2, code.line)
            assertEquals(6, code.column)
        }

    @Test
    fun `board search matches camel humps in symbols and source identifiers`() =
        runBlocking {
            val source = "fun retryWithBackoff() {}\n    scheduleNextAttempt()"
            val file = heatFiles(listOf(atom("Retry.retryWithBackoff", 1..1, source = source))).single()

            assertEquals(HeatBoardHit(file, "Retry.retryWithBackoff", 1), searchHeatBoard(listOf(file), "RWB").first())
            val code = searchHeatBoard(listOf(file), "SNA").single()
            assertEquals(2, code.line)
            assertEquals(4, code.column)
            assertTrue(searchHeatBoard(listOf(file), "doesNotExist").isEmpty())
        }

    @Test
    fun `long declarations split into windows and a short tail joins the last one`() {
        assertEquals(listOf(1..32, 33..70), heatWindows(1..70, maxLines = 48, window = 32))
        assertEquals(listOf(1..32, 33..64, 65..90), heatWindows(1..90, maxLines = 48, window = 32))
        assertEquals(listOf(5..40), heatWindows(5..40, maxLines = 48, window = 32))
        val file = heatFiles(listOf(atom("big", 1..100)), maxLines = 48, window = 32).single()
        assertEquals("big (lines 1-32)", file.blocks.first().name)
    }

    @Test
    fun `block ids follow content, not position`() {
        val before = heatFiles(listOf(atom("a", 5..10))).single().blocks.first { it.name == "a" }
        val shifted = "inserted\n$text"
        val after = heatFiles(listOf(atom("a", 6..11, source = shifted))).single().blocks.first { it.name == "a" }
        assertEquals(before.id, after.id)
        assertTrue(before.key != after.key)
    }

    @Test
    fun `files sort by their best score and hits by score then document order`() {
        val files =
            heatFiles(listOf(atom("a", 1..10, "A.kt"), atom("b", 1..10, "B.kt"), atom("c", 1..10, "C.kt")), minGapLines = Int.MAX_VALUE)
        val (a, b, c) = files.map { it.blocks.single() }
        val scores = mapOf(a.id to 0.2, b.id to 0.9, c.id to 0.9)
        assertEquals(listOf("B.kt", "C.kt", "A.kt"), heatFileOrder(files, scores).map { it.filePath })
        assertEquals(listOf(b, c), heatHits(files, scores, 0.5))
    }

    @Test
    fun `ranker asks one noul per block with its query and code`() =
        runBlocking {
            val requests = mutableListOf<DecisionRequest>()
            val ranker =
                CodeHeatmapRanker({ request ->
                    synchronized(requests) { requests += request }
                    DecisionResponse("jev", request.questions.keys.associateWith { DecisionAnswer.Noul(0.7) }, DecisionUsage(1, 1))
                }, batchSize = 2)
            val blocks = heatFiles(listOf(atom("a", 5..10), atom("b", 20..30))).single().blocks
            val results = mutableListOf<RankBatchResult>()
            ranker.rank("  where are   retries? ", blocks) { results += it }

            assertEquals(3, requests.size)
            val question =
                requests
                    .first()
                    .questions.values
                    .first()
            assertTrue(question is DecisionQuestion.Noul && question.criteria != null)
            val instructions = question.instructions.asJsonObject
            assertEquals("where are retries?", instructions["query"].asString)
            assertEquals(
                "1 | line 1",
                instructions
                    .getAsJsonObject("block")["code"]
                    .asString
                    .lines()
                    .first(),
            )
            assertEquals(blocks.associate { it.id to 0.7 }, results.flatMap { it.scores.entries }.associate { it.key to it.value })
        }

    @Test
    fun `failed requests are failures, not low scores`() =
        runBlocking {
            val blocks = heatFiles(listOf(atom("a", 5..10))).single().blocks
            val results = mutableListOf<RankBatchResult>()
            CodeHeatmapRanker({ throw IOException("down") }).rank("q", blocks) { results += it }
            assertTrue(results.single().scores.isEmpty())
            assertEquals(blocks.map { it.id }.toSet(), results.single().failures.keys)
        }

    @Test
    fun `lazy heat blocks isolate a changed source in both rankers`() {
        val sample = (1..20).joinToString("\n") { "line $it" }
        var diskText = sample
        var reads = 0
        val codeFile =
            CodeFile.deferred(
                path = "Lazy.kt",
                absolutePath = "/root/Lazy.kt",
                fingerprint = reviewFingerprint("code", "Lazy.kt", sample),
                chunks = emptyList(),
                stamp = 1L,
                length = sample.length.toLong(),
                fileTypeName = "Kotlin",
                lineCount = 20,
                textLength = sample.length,
                utf8Size = sample.length,
                store = null,
            ) {
                reads++
                diskText
            }
        val unit =
            DeepTopicSource(
                path = "Lazy.kt#fn:5",
                filePath = "Lazy.kt",
                absolutePath = "/root/Lazy.kt",
                qualifiedName = "fn",
                symbolKind = RadarSymbolKind.FUNCTION,
                lines = 5..10,
                fileText = sample,
                text = "",
                symbolCounts = null,
                fingerprint = codeFile.fingerprint,
                sourceFile = codeFile,
            )
        val file = heatFiles(listOf(unit)).single()
        val eager = HeatBlock("Lazy.kt", "/root/Lazy.kt", "fn", RadarSymbolKind.FUNCTION, 5..10, (5..10).joinToString("\n") { "line $it" })
        val lazyBlock = file.blocks.first { it.name == "fn" }

        assertEquals(0, reads)
        assertEquals(eager.id, lazyBlock.id)
        assertEquals(codeFile.fingerprint, file.fingerprint)

        assertEquals(eager.code, lazyBlock.code)
        assertEquals(1, reads)

        codeFile.dropText()
        assertEquals(sample, file.text)
        assertEquals(2, reads)

        codeFile.dropText()
        assertEquals(eager.code, lazyBlock.code)
        assertEquals(3, reads)

        diskText += "\nnew line"
        codeFile.dropText()
        val blocks = listOf(lazyBlock, HeatBlock("Other.kt", "/root/Other.kt", "other", null, 1..1, "val count = 1"))
        val decide: DecisionFn = { request ->
            assertEquals(setOf("block_2"), request.questions.keys)
            DecisionResponse("jev", mapOf("block_2" to DecisionAnswer.Noul(0.7)), DecisionUsage(1, 1))
        }
        val expected =
            RankBatchResult(
                mapOf(blocks[1].id to 0.7),
                mapOf(lazyBlock.id to "Lazy.kt changed or became unavailable. Reload the code review to use it."),
            )
        runBlocking {
            val results = mutableListOf<RankBatchResult>()
            CodeHeatmapRanker(decide).rank("q", blocks) { results += it }
            CodeMatchRanker(decide).rank(CodeMatchReference("val count = 2"), "q", blocks) { results += it }
            assertEquals(listOf(expected, expected), results)
        }
    }
}
