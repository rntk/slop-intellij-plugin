package dev.insight.review.safety.checks

import com.google.gson.JsonObject
import dev.insight.decisions.DecisionAnswer
import dev.insight.decisions.DecisionApiException
import dev.insight.decisions.DecisionContextLimitException
import dev.insight.decisions.DecisionRequest
import dev.insight.decisions.DecisionResponse
import dev.insight.decisions.DecisionUsage
import dev.insight.model.CodeFile
import dev.insight.model.PatchSource
import dev.insight.model.ReviewSource
import dev.insight.prompts.PromptCatalog
import dev.insight.prompts.Prompts
import dev.insight.review.LineSide
import dev.insight.review.safety.SafetyCoverage
import dev.insight.review.safety.SafetyEvidence
import dev.insight.review.safety.SafetyRun
import dev.insight.review.safety.SafetySeverity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections

class SafetyChecksTest {
    private val requests = Collections.synchronizedList(mutableListOf<DecisionRequest>())

    private fun answer(
        request: DecisionRequest,
        score: Double = 0.9,
    ) = DecisionResponse("fake", request.questions.mapValues { DecisionAnswer.Noul(score) }, DecisionUsage(1, 1))

    private fun checks(
        cache: SafetyScoreCache = SafetyScoreCache(),
        requestTokens: Int = 64_000,
        questionTokens: Int = 32_000,
        parallelism: Int = 4,
        decide: suspend (DecisionRequest) -> DecisionResponse = { answer(it) },
    ) = SafetyChecks(
        {
            requests += it
            decide(it)
        },
        Prompts.BUNDLED,
        cache,
        requestTokens,
        questionTokens,
        parallelism,
    )

    private fun file(
        lines: Int,
        path: String = "A.kt",
    ) = CodeFile(path, "/p/$path", (1..lines).joinToString("") { "val value$it = $it\n" })

    private fun code(request: DecisionRequest) = (request.state as JsonObject)["code"].asString

    private fun rows(request: DecisionRequest) = code(request).lines().map { it.substringBefore('|').toInt() }

    private fun covered(ranges: List<IntRange>) = ranges.flatMap { it.toList() }

    /** Every row with text is in exactly one of sent, partial and missing. */
    private fun assertAccounted(
        file: ReviewSource,
        coverage: SafetyCoverage,
    ) {
        val evidence = SafetyEvidence.of(file)!!
        val listed = covered(coverage.sent + coverage.partial + coverage.missing)
        assertEquals(listed.size, listed.toSet().size)
        val expected =
            evidence.rows.indices
                .filter { evidence.rows[it].isNotBlank() }
                .map { it + 1 }
        assertTrue(listed.toSet().containsAll(expected))
    }

    @Test
    fun asksAllQuestionsAboutEveryRowInReadableBlocks() =
        runBlocking {
            val file = file(500)
            val progress = mutableListOf<SafetyCheckProgress>()

            val run = checks().run(listOf(file), listOf(" one? ", "two?", "one?", "")) { progress += it }

            assertEquals((1..500).toList(), requests.flatMap(::rows).sorted())
            assertTrue(requests.all { it.questions.size == 2 && rows(it).size <= 80 })
            assertEquals(requests.size * 2, run.scores.size)
            assertEquals(listOf(1..500), run.coverage.single().sent)
            assertTrue(run.coverage.single().complete && run.problems.isEmpty() && !run.cancelled)
            assertEquals(run.scores.toSet(), progress.flatMap { it.scores }.toSet())
            assertEquals(1, progress.last().filesDone)
        }

    @Test
    fun splitsQuestionsOverRequestsAtTheLimit() =
        runBlocking {
            val questions = (1..6).map { "Question $it ${"x".repeat(600)}?" }

            val run = checks(requestTokens = 1_200, questionTokens = 1_200).run(listOf(file(10)), questions)

            assertTrue(requests.size > 1)
            assertEquals(6, requests.sumOf { it.questions.size })
            assertEquals(6, run.scores.size)
            assertTrue(run.coverage.single().complete)
        }

    @Test
    fun sizeErrorsSplitDownToSingleRows() =
        runBlocking {
            val file = file(20)
            val run =
                checks(decide = {
                    if (rows(it).size > 1) throw DecisionApiException(413, "", null)
                    answer(it)
                }).run(listOf(file), listOf("q?"))

            assertEquals((1..20).toList(), run.scores.flatMap { it.rows.toList() })
            assertEquals(listOf(1..20), run.coverage.single().sent)
            assertTrue(run.problems.isEmpty())
        }

    @Test
    fun aRowThatNeverFitsIsMissingAndReported() =
        runBlocking {
            val file = file(8)
            val run =
                checks(decide = {
                    if (5 in rows(it)) throw DecisionContextLimitException("too big")
                    answer(it)
                }).run(listOf(file), listOf("q?"))

            assertEquals(listOf(5..5), run.coverage.single().missing)
            assertEquals(5..5, run.problems.single().rows)
            assertAccounted(file, run.coverage.single())
        }

    @Test
    fun anOverlongRowIsCutAndPartial() =
        runBlocking {
            val file = CodeFile("min.js", "/p/min.js", "a\n" + "x".repeat(50_000) + "\nb\n")

            val run = checks().run(listOf(file), listOf("q?"))

            assertTrue(requests.all { code(it).length < 9_000 })
            assertEquals(listOf(2..2), run.coverage.single().partial)
            assertEquals(listOf(1, 3), covered(run.coverage.single().sent))
        }

    @Test
    fun aSmallContextWindowCutsTheRowBeforeSending() =
        runBlocking {
            val file = CodeFile("min.js", "/p/min.js", "x".repeat(7_000))

            val run = checks(requestTokens = 1_000, questionTokens = 1_000).run(listOf(file), listOf("q?"))

            assertEquals(1, requests.size)
            assertEquals(listOf(1..1), run.coverage.single().partial)
        }

    @Test
    fun failedBlocksAndFilesWithoutTextAreReportedAndTheRunContinues() =
        runBlocking {
            val files = listOf(file(10, "bad.kt"), CodeFile("empty.kt", "/p/empty.kt", ""), Stale, file(10, "good.kt"))

            val run =
                checks(decide = {
                    if ((it.state as JsonObject)["file"].asString == "bad.kt") throw DecisionApiException(500, "", null)
                    answer(it)
                }).run(files, listOf("q?"))

            assertEquals(listOf("bad.kt", "empty.kt", "stale.kt"), run.problems.map { it.path })
            assertEquals("changed", run.problems.last().message)
            assertEquals(listOf(1..10), run.coverage.first { it.path == "bad.kt" }.missing)
            assertEquals(listOf("good.kt"), run.scores.map { it.path })
        }

    @Test
    fun aMissingAnswerIsAProblemAndPartialCoverage() =
        runBlocking {
            val run =
                checks(decide = {
                    DecisionResponse("fake", mapOf(safetyQuestionId(0) to DecisionAnswer.Noul(0.2)), DecisionUsage(1, 1))
                }).run(listOf(file(5)), listOf("one?", "two?"))

            assertEquals("No answer for: two?", run.problems.single().message)
            assertEquals(listOf(1..5), run.coverage.single().partial)
        }

    @Test
    fun authenticationFailureStopsWithOneProblem() =
        runBlocking {
            val files = (1..30).map { file(10, "F$it.kt") }

            val run = checks(parallelism = 1, decide = { throw DecisionApiException(401, "", null) }).run(files, listOf("q?"))

            assertEquals(1, requests.size)
            assertEquals(1, run.problems.size)
            assertFalse(run.cancelled)
            assertEquals(files.map { it.path }, run.coverage.map { it.path })
            assertTrue(run.coverage.all { it.missing == listOf(1..10) })
        }

    @Test
    fun cancellationKeepsFinishedWork() =
        runBlocking {
            val files = listOf(file(10, "first.kt"), file(10, "second.kt"))
            var result: SafetyRun? = null
            val workflow =
                checks(parallelism = 1, decide = {
                    if (requests.size > 1) awaitCancellation()
                    answer(it)
                })
            val job = async { workflow.run(files, listOf("q?")).also { result = it } }
            while (requests.size < 2) yield()
            job.cancel()
            job.join()

            val run = result!!
            assertTrue(run.cancelled)
            assertEquals(1, run.scores.size)
            assertEquals(listOf(1..10), run.coverage.last().missing)
        }

    @Test
    fun aCancelledPortIsNotSilentlyDropped() =
        runBlocking {
            val run = checks(decide = { throw CancellationException("stop") }).run(listOf(file(10)), listOf("q?"))

            assertTrue(run.cancelled)
            assertEquals(listOf(1..10), run.coverage.single().missing)
        }

    @Test
    fun knownAnswersAreReused() =
        runBlocking {
            val cache = SafetyScoreCache()
            val file = file(200)
            checks(cache).run(listOf(file), listOf("one?"))
            val blocks = requests.size
            requests.clear()

            assertEquals(blocks, checks(cache).estimate(listOf(file), listOf("one?", "two?")).requests)
            val run = checks(cache).run(listOf(file), listOf("one?", "two?"))

            assertEquals(blocks, requests.size)
            val sent = requests.map { it.questions.values.single() }
            assertTrue(sent.all { "two?" in it.instructions.asString })
            assertEquals(blocks * 2, run.scores.size)
            assertTrue(run.coverage.single().complete)
            assertEquals(0, checks(cache).estimate(listOf(file), listOf("one?", "two?")).requests)

            requests.clear()
            checks(cache).run(listOf(file(201)), listOf("one?"))
            assertTrue("changed evidence is asked again", requests.isNotEmpty())
        }

    @Test
    fun diffFindingsPointAtFileLinesAndExplainRows() =
        runBlocking {
            val diff = Diff("@@ -3,3 +3,2 @@\n context()\n-check()\n run()\n")

            val run = checks().run(listOf(diff), listOf("Removed?"))
            val findings = safetyCheckFindings(run.scores, listOf(SafetyEvidence.of(diff)!!), 0.5)

            assertNotNull((requests.single().state as JsonObject)["diff"])
            val finding = findings.single()
            assertEquals("Removed?", finding.title)
            assertEquals(SafetySeverity.UNRATED, finding.severity)
            assertEquals(LineSide.BEFORE, finding.location.side)
            assertEquals(true, finding.onChangedLine)
            assertEquals(diff.patch.trimEnd('\n'), finding.excerpt)
            assertTrue(safetyCheckFindings(run.scores, listOf(SafetyEvidence.of(diff)!!), 0.95).isEmpty())
        }

    @Test
    fun codeStateHasNoDiffExplanation() =
        runBlocking {
            val run = checks().run(listOf(file(3)), listOf("q?"))

            assertNull((requests.single().state as JsonObject)["diff"])
            assertNull(safetyCheckFindings(run.scores, listOf(SafetyEvidence.of(file(3))!!), 0.5).single().onChangedLine)
        }

    @Test
    fun thePromptPipelineIsUsable() {
        val catalog = PromptCatalog.of(listOf(SafetyCheckPromptContributor()))
        val preview =
            catalog.pipelines
                .single()
                .preview(Prompts.BUNDLED)
                .blocks
                .single()
                .text
        assertTrue("unified diff" in preview && "Answer this about the block" in preview)
    }

    @Test
    fun aDiffWithoutLinesIsAProblemAndNotCovered() =
        runBlocking {
            val note = Diff("[Diff content unavailable: binary, unreadable, or over the text size limit.]")

            val run = checks().run(listOf(note), listOf("q?"))

            assertTrue(requests.isEmpty())
            assertTrue(run.coverage.isEmpty() && run.scores.isEmpty())
            assertEquals("D.kt", run.problems.single().path)
            assertTrue(run.problems.single().message, "Diff content unavailable" in run.problems.single().message)
            assertEquals(1, checks().estimate(listOf(note), listOf("q?")).unreadable)
        }

    private open class Diff(
        override val patch: String,
        override val path: String = "D.kt",
    ) : PatchSource {
        override val absolutePath get() = "/p/$path"
        override val previousPath: String? = null
        override val before: String? = null
        override val after: String? = null
        override val fullFileText: String? = null
        override val fingerprint get() = patch
        override val facts = emptyList<String>()
    }

    private object Stale : ReviewSource {
        override val path = "stale.kt"
        override val absolutePath = "/p/stale.kt"
        override val text: String get() = error("changed")
        override val fingerprint = "stale"
        override val facts = emptyList<String>()
    }
}
