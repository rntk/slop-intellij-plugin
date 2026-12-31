package dev.insight.review.ui

import dev.insight.review.safety.SafetyCoverage
import dev.insight.review.safety.SafetyProblem
import dev.insight.review.safety.SafetyRun
import dev.insight.review.safety.SafetySource
import dev.insight.review.safety.keyFindings
import dev.insight.review.safety.llm.SafetyContextRead
import dev.insight.review.safety.llm.SafetyReadKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SafetyLlmTextTest {
    private val full = SafetyCoverage("full.kt", 10, listOf(1..10))
    private val gap = SafetyCoverage("gap.kt", 10, listOf(1..4), missing = listOf(5..10))
    private val cut = SafetyCoverage("cut.kt", 10, listOf(1..9), partial = listOf(10..10))
    private val none = SafetyCoverage("none.kt", 10, emptyList(), missing = listOf(1..3))

    @Test
    fun `an incomplete file never shows 100 percent`() {
        assertEquals("100%", safetyCoveragePercentText(full))
        assertEquals("99%", safetyCoveragePercentText(SafetyCoverage("a", 100_000, listOf(1..99_999), missing = listOf(100_000..100_000))))
        assertEquals("<1%", safetyCoveragePercentText(SafetyCoverage("a", 100_000, listOf(1..1), missing = listOf(2..100_000))))
        assertEquals("<1%", safetyCoveragePercentText(SafetyCoverage("a", 1, emptyList(), partial = listOf(1..1))))
    }

    @Test
    fun `blank rows do not count for a file that was not sent`() {
        assertEquals("0%", safetyCoveragePercentText(none))
    }

    @Test
    fun `files with gaps come first with their reason`() {
        val run =
            SafetyRun(
                SafetySource.LLM,
                coverage = listOf(full, gap, cut, none),
                problems =
                    listOf(
                        SafetyProblem("Not scanned: timed out", "gap.kt", 5..10),
                        SafetyProblem("Not scanned: no text", "logo.png"),
                    ),
            )
        val rows =
            safetyFileRows(
                run,
                keyFindings(
                    listOf(
                        safetyFinding("a", "full.kt", source = SafetySource.LLM),
                        safetyFinding("b", "full.kt", source = SafetySource.SCANNER),
                    ),
                ),
            )
        assertEquals(listOf("logo.png", "none.kt", "gap.kt", "cut.kt", "full.kt"), rows.map { it.path })
        assertEquals(
            listOf("Skipped: no text", "Not sent", "Partly sent: timed out", "Partly sent", "Sent in full"),
            rows.map { it.status },
        )
        assertEquals(1, rows.last().findings)
        assertEquals(
            "1 of 5 files sent in full; 2 files have rows the model never saw; 1 file has rows that were cut; 1 file was skipped.",
            safetyCoverageSummary(rows),
        )
        assertEquals("1 of 1 file sent in full.", safetyCoverageSummary(rows.takeLast(1)))
        assertEquals("No file was sent.", safetyCoverageSummary(emptyList()))
    }

    @Test
    fun `notes tell about failures, old results and another focus`() {
        val run = SafetyRun(SafetySource.LLM, problems = listOf(SafetyProblem("The scan stopped: bad key")), cancelled = true)
        val notes = safetyScanNotes(run, SafetyProgress(stale = true), "secrets", "races")
        assertEquals(4, notes.size)
        assertTrue(notes.last(), "bad key" in notes.last())
        assertTrue(safetyScanNotes(run.copy(problems = emptyList(), cancelled = false), SafetyProgress(), " a", "a ").isEmpty())
        assertTrue(safetyScanNotes(null, SafetyProgress(), "", "typed before the first scan").isEmpty())
    }

    @Test
    fun `the run button and progress count requests`() {
        assertEquals("Run scan (about 1 request)", safetyRunLabel(false, 1))
        assertEquals("Run scan", safetyRunLabel(false, null))
        assertEquals("Stop", safetyRunLabel(true, 9))
        assertNull(safetyProgressText(SafetyProgress()))
        assertEquals("2 of 9 requests done", safetyProgressText(SafetyProgress(true, "requests", 2, 9)))
    }

    @Test
    fun `context reads name the text and lines`() {
        val read = SafetyContextRead("src/B.kt", SafetyReadKind.PROJECT, listOf(1..20, 40..40), listOf(50..50))
        assertEquals("src/B.kt · project file · lines 1–20, 40 · part of lines 50", safetyContextReadText(read))
    }
}
