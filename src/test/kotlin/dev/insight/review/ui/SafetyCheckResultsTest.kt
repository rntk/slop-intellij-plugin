package dev.insight.review.ui

import dev.insight.review.safety.SafetyCoverage
import dev.insight.review.safety.SafetyProblem
import dev.insight.review.safety.SafetyRun
import dev.insight.review.safety.SafetyScore
import dev.insight.review.safety.SafetySource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SafetyCheckResultsTest {
    @Test
    fun blocksSortByScoreThenPlaceAndCountFromTheThreshold() {
        val results =
            CheckResults(
                listOf(
                    SafetyScore("q", "b", 1..2, 0.5),
                    SafetyScore("q", "a", 3..4, 0.5),
                    SafetyScore("q", "a", 1..2, 0.9),
                    SafetyScore("other", "a", 1..2, 1.0),
                ),
            )
        assertEquals(listOf("a" to 1..2, "a" to 3..4, "b" to 1..2), results.blocks("q").map { it.path to it.rows })
        assertEquals(3, results.atLeast("q", 0.5))
        assertEquals(1, results.atLeast("q", 0.51))
        assertEquals(0, results.atLeast("missing", 0.0))
    }

    @Test
    fun percentNeverRoundsUpToTheThreshold() {
        assertEquals(69, scorePercent(0.699))
        assertEquals(57, scorePercent(0.57))
    }

    @Test
    fun questionsDifferOnlyInContent() {
        assertFalse(questionsDiffer(listOf("b?", "a?"), listOf("a?", "b?")))
        assertTrue(questionsDiffer(listOf("a?"), listOf("a?", "b?")))
        assertFalse(questionsDiffer(listOf("a?"), emptyList()))
    }

    @Test
    fun whatWasNotAskedIsCounted() {
        assertNull(notAsked(SafetyRun(SafetySource.CHECK)))
        val run =
            SafetyRun(
                SafetySource.CHECK,
                coverage = listOf(SafetyCoverage("a", 10, sent = emptyList(), partial = listOf(1..1), missing = listOf(2..5))),
                problems = listOf(SafetyProblem("Request failed", "a", 2..5), SafetyProblem("No text to check", "b")),
                cancelled = true,
            )
        val missed = checkNotNull(notAsked(run))
        assertEquals(
            "Not everything was asked: the run was stopped, 1 failed block, 1 skipped file, 4 rows not sent, 1 row only partly asked.",
            missed.summary,
        )
        assertEquals(listOf("a:2-5: Request failed", "b: No text to check", "a: not sent: rows 2-5; partly asked: rows 1"), missed.details)
    }

    @Test
    fun `a file that keeps earlier answers is not called skipped`() {
        val problem = SafetyProblem("Earlier results are shown", "a.kt")
        val run = SafetyRun(SafetySource.CHECK, coverage = listOf(SafetyCoverage("a.kt", 2, listOf(1..2))), problems = listOf(problem))
        assertEquals("Not everything was asked: 1 file with a problem.", notAsked(run)?.summary)
    }
}
