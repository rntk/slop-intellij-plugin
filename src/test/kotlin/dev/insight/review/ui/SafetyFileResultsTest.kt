package dev.insight.review.ui

import dev.insight.codereview.codeFile
import dev.insight.review.safety.SafetyCoverage
import dev.insight.review.safety.SafetyProblem
import dev.insight.review.safety.SafetyRun
import dev.insight.review.safety.SafetySource
import dev.insight.review.safety.scanner.BUILT_IN_SCANNERS
import dev.insight.review.safety.scanner.ScannerResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SafetyFileResultsTest {
    private val file = codeFile("a.kt", "one\ntwo\n")
    private val other = codeFile("b.kt", "three\n")
    private val old = safetyFinding("old", "a.kt", source = SafetySource.LLM)
    private val new = safetyFinding("new", "a.kt", source = SafetySource.LLM)
    private val whole = SafetyCoverage("a.kt", 2, listOf(1..2))
    private val half = SafetyCoverage("a.kt", 2, listOf(1..1), missing = listOf(2..2))

    @Test
    fun `an interrupted rescan adds its findings and says that earlier results are shown`() {
        var results = mergeSafetyRun(null, SafetyRun(SafetySource.LLM, listOf(old), coverage = listOf(whole)), listOf(file))
        repeat(2) {
            results = mergeSafetyRun(results, SafetyRun(SafetySource.LLM, listOf(new, old), coverage = listOf(half)), listOf(file))
        }
        val run = results.run(listOf(file))
        assertEquals(listOf(old, new), run.findings)
        assertEquals(listOf(whole), run.coverage)
        val problem = run.problems.single()
        assertEquals("a.kt", problem.path)
        assertTrue(problem.message, problem.message.startsWith("Earlier results are shown"))

        val failed = SafetyRun(SafetySource.LLM, coverage = listOf(half), problems = listOf(SafetyProblem("Timed out", "a.kt", 2..2)))
        val problems = mergeSafetyRun(results, failed, listOf(file)).run(listOf(file)).problems
        assertEquals(listOf(problem, SafetyProblem("Timed out", "a.kt", 2..2)), problems)
    }

    @Test
    fun `an interrupted rescan of other rows keeps the findings of both`() {
        val rest = SafetyCoverage("a.kt", 2, listOf(2..2), missing = listOf(1..1))
        val first = mergeSafetyRun(null, SafetyRun(SafetySource.LLM, listOf(old), coverage = listOf(half)), listOf(file))
        val run = mergeSafetyRun(first, SafetyRun(SafetySource.LLM, listOf(new), coverage = listOf(rest)), listOf(file)).run(listOf(file))
        assertEquals(listOf(old, new), run.findings)
        assertEquals(listOf(whole), run.coverage)
    }

    @Test
    fun `a failed or stopped scanner leaves every file not fully checked`() {
        val review = listOf(file, other)
        val run = SafetyRun(SafetySource.SCANNER)
        val works = ScannerResult(BUILT_IN_SCANNERS[0], run)
        val broken = ScannerResult(BUILT_IN_SCANNERS[1], run, failure = "boom")
        assertEquals(0, filesNotFullyChecked(review, listOf(run), listOf(works)))
        assertEquals(2, filesNotFullyChecked(review, listOf(run), listOf(works, broken)))
        assertEquals(2, filesNotFullyChecked(review, listOf(run.copy(cancelled = true)), listOf(works)))
    }
}
