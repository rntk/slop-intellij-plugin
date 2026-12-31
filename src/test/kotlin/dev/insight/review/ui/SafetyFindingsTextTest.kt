package dev.insight.review.ui

import dev.insight.codereview.codeFile
import dev.insight.model.ReviewFile
import dev.insight.review.LineSide
import dev.insight.review.safety.SafetyCoverage
import dev.insight.review.safety.SafetyDismissal
import dev.insight.review.safety.SafetyEvidence
import dev.insight.review.safety.SafetyLocation
import dev.insight.review.safety.SafetyOrder
import dev.insight.review.safety.SafetyProblem
import dev.insight.review.safety.SafetyRun
import dev.insight.review.safety.SafetySeverity
import dev.insight.review.safety.SafetySource
import dev.insight.review.safety.TriagedFinding
import dev.insight.review.safety.keyFindings
import dev.insight.review.safety.scanner.ScannerConfig
import dev.insight.review.safety.scanner.ScannerResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SafetyFindingsTextTest {
    private fun items(vararg titles: String) = keyFindings(titles.map { safetyFinding(it) }).map { TriagedFinding(it) }

    private fun state(
        source: SafetySource,
        run: SafetyRun? = null,
        progress: SafetyProgress = SafetyProgress(),
        notRun: List<String> = emptyList(),
    ) = SafetyCheckState(source, run, progress, notRun)

    @Test
    fun `rows are grouped and folded groups keep their count`() {
        val items =
            keyFindings(
                listOf(
                    safetyFinding("a", severity = SafetySeverity.CRITICAL),
                    safetyFinding("b", severity = SafetySeverity.LOW),
                    safetyFinding("c", severity = SafetySeverity.LOW),
                ),
            ).map { TriagedFinding(it) }
        val rows = safetyListRows(items, SafetyOrder.SEVERITY, setOf("severity/LOW"))
        assertEquals(
            listOf("Critical (1), expanded", "Critical, a, src/A.kt:1, Scanner: demo", "Low (2), collapsed"),
            rows.map { it.toString() },
        )
        assertEquals("src/A.kt (3), expanded", safetyListRows(items, SafetyOrder.FILE, emptySet()).first().toString())
    }

    @Test
    fun `a row says that it is dismissed and keeps a title on one line`() {
        val item = items("two\n lines").single().copy(dismissal = SafetyDismissal(null, 1))
        assertEquals("High, two lines, src/A.kt:1, Scanner: demo, dismissed", SafetyFindingRow(item, "g").toString())
    }

    @Test
    fun `the next row is below the last selected one, else above it`() {
        val rows = safetyListRows(items("a", "b", "c", "d"), SafetyOrder.SEVERITY, emptySet())
        val ids = rows.map { it.id }
        assertEquals(ids[3], nextSafetyRow(rows, setOf(ids[1], ids[2])))
        assertEquals(ids[3], nextSafetyRow(rows, setOf(ids[4])))
        assertEquals(ids[4], nextSafetyRow(rows, setOf(ids[2])) { it != ids[3] })
        assertNull(nextSafetyRow(rows, ids.toSet()))
        assertNull(nextSafetyRow(rows, emptySet()))
    }

    @Test
    fun `the status line names every gap`() {
        val scan =
            SafetyRun(
                SafetySource.LLM,
                coverage =
                    listOf(
                        SafetyCoverage("a", 9, listOf(1..9)),
                        SafetyCoverage("b", 9, listOf(1..5), missing = listOf(6..9)),
                        SafetyCoverage("c", 9, listOf(1..8), partial = listOf(9..9)),
                    ),
                problems = listOf(SafetyProblem("cut", "c"), SafetyProblem("Not scanned: binary", "d")),
            )
        assertEquals(
            "Scanners: trivy did not finish · LLM scan: 3 files not fully sent · Checks: not run",
            safetyNotCheckedLine(
                listOf(
                    state(SafetySource.SCANNER, SafetyRun(SafetySource.SCANNER), notRun = listOf("trivy")),
                    state(SafetySource.LLM, scan),
                    state(SafetySource.CHECK),
                ),
            ),
        )
        assertEquals("LLM scan: failed to run", safetyGapText(state(SafetySource.LLM, progress = SafetyProgress(failure = "no key"))))
        assertEquals(
            "LLM scan: stopped early, 3 files not fully sent, results are of earlier files",
            safetyGapText(state(SafetySource.LLM, scan.copy(cancelled = true), SafetyProgress(stale = true))),
        )
        assertEquals("Checks: no file was sent", safetyGapText(state(SafetySource.CHECK, SafetyRun(SafetySource.CHECK))))
    }

    @Test
    fun `nothing missing is not called safe`() {
        val states = SafetySource.entries.map { state(it, SafetyRun(it, coverage = listOf(SafetyCoverage("a", 1, listOf(1..1))))) }
        assertEquals("All checks ran and reported no gaps", safetyNotCheckedLine(states))
        assertEquals("The checks that ran reported nothing", safetyEmptyTitle(states, total = 0, filtered = false))
        val text = safetyEmptyText(states, scannersEnabled = true, checksUnavailable = null)
        assertTrue(text, text.endsWith("No finding does not mean that the code is safe."))
        assertTrue(text, "LLM scan: ran, nothing reported" in text)
    }

    @Test
    fun `the empty list says what did not run and why`() {
        val states = SafetySource.entries.map { state(it) }
        assertEquals("Nothing has been checked yet", safetyEmptyTitle(states, 0, filtered = false))
        assertEquals("No open findings", safetyEmptyTitle(states, 4, filtered = false))
        assertEquals("No finding matches the filters", safetyEmptyTitle(states, 4, filtered = true))
        val text = safetyEmptyText(states, scannersEnabled = false, checksUnavailable = "Add a key")
        assertTrue(text, "Scanners: not run (no scanner is turned on)\nLLM scan: not run\nChecks: not run (Add a key)" in text)
    }

    @Test
    fun `details list rows that were not sent`() {
        val run =
            SafetyRun(
                SafetySource.LLM,
                coverage = listOf(SafetyCoverage("b", 9, listOf(1..5), missing = listOf(6..6, 8..9))),
                problems = listOf(SafetyProblem("Timed out", "b", 8..9)),
            )
        val text = safetyNotCheckedDetails(listOf(state(SafetySource.LLM, run)), isDiff = true)
        assertTrue(text, "b: patch rows 6, 8–9 not sent" in text)
        assertTrue(text, "b, patch rows 8–9: Timed out" in text)
    }

    @Test
    fun `scanners that failed or have no result did not run`() {
        fun scanner(
            id: String,
            enabled: Boolean = true,
        ) = ScannerConfig(id, id, enabled, executable = id)
        val scanners = listOf(scanner("ok"), scanner("failed"), scanner("waiting"), scanner("off", enabled = false))
        val results =
            mapOf(
                "ok" to ScannerResult(scanners[0], SafetyRun(SafetySource.SCANNER)),
                "failed" to ScannerResult(scanners[1], SafetyRun(SafetySource.SCANNER), failure = "crashed"),
            )
        assertEquals(listOf("waiting", "failed"), scannersNotRun(scanners, results))
    }

    @Test
    fun `an export takes several selected findings, else all shown ones`() {
        val shown = items("a", "b", "c")
        assertEquals(shown, safetyExportItems(shown, shown.take(1)))
        assertEquals(shown.take(2), safetyExportItems(shown, shown.take(2)))
        assertEquals("Exports the 2 selected findings", safetyExportScopeText(3, 2))
        assertEquals("Exports the 3 findings shown", safetyExportScopeText(3, 1))
        assertEquals("Exports the finding shown", safetyExportScopeText(1, 1))
    }

    @Test
    fun `filter buttons name a small choice`() {
        val all = SafetySeverity.entries.toList()
        assertEquals("Severity", safetyChoiceText("Severity", all, all.toSet()) { it.label })
        assertEquals("Severity: Critical, High", safetyChoiceText("Severity", all, setOf(all[1], all[0])) { it.label })
        assertEquals("Severity: 3 of 6", safetyChoiceText("Severity", all, all.take(3).toSet()) { it.label })
        assertEquals("Severity: none", safetyChoiceText("Severity", all, emptySet()) { it.label })
    }

    @Test
    fun `details warn about lines the model never had`() {
        val finding = safetyFinding("t", source = SafetySource.LLM).copy(citedLinesSent = false, score = 0.879, suggestion = " ")
        val text = safetyDetailsText(TriagedFinding(keyFindings(listOf(finding)).single(), SafetyDismissal("test data", 1)))
        assertEquals(1, text.warnings.size)
        assertTrue(text.facts, text.facts.startsWith("High · LLM scan: demo · score 87%\nRule: t"))
        assertNull(text.suggestion)
        assertEquals("Dismissed: test data", text.dismissal)
        assertTrue(safetyDetailsText(TriagedFinding(keyFindings(listOf(finding.copy(citedLinesSent = null))).single())).warnings.isEmpty())
    }

    @Test
    fun `a score is never rounded up`() {
        assertEquals(49, safetyScorePercent(0.499))
        assertEquals(29, safetyScorePercent(0.29))
        assertEquals(100, safetyScorePercent(1.0))
    }

    @Test
    fun `cited lines are found in a patch on their own side`() {
        val patch = "--- a/A.kt\n+++ b/A.kt\n@@ -10,3 +10,3 @@\n same\n-old\n+new\n tail\n"
        val evidence = checkNotNull(SafetyEvidence.of(ReviewFile("A.kt", "", null, "modified", patch, "")))
        assertTrue(evidence.isPatch)
        assertEquals(listOf(6..6), safetyEvidenceRows(evidence, SafetyLocation("A.kt", 11..11)))
        assertEquals(listOf(5..5), safetyEvidenceRows(evidence, SafetyLocation("A.kt", 11..11, LineSide.BEFORE)))
        assertEquals(listOf(4..4, 6..7), safetyEvidenceRows(evidence, SafetyLocation("A.kt", 10..12)))
        assertTrue(safetyEvidenceRows(evidence, SafetyLocation("A.kt", 40..41)).isEmpty())
        assertEquals(listOf(0, 0, 0, 10, 11, 11, 12), safetyRowLines(evidence).toList().take(7))
    }

    @Test
    fun `cited lines past the end of a source are cut off`() {
        val evidence = checkNotNull(SafetyEvidence.of(codeFile("A.kt", "a\nb\nc")))
        assertFalse(evidence.isPatch)
        assertEquals(listOf(2..3), safetyEvidenceRows(evidence, SafetyLocation("A.kt", 2..9)))
        assertTrue(safetyEvidenceRows(evidence, SafetyLocation("A.kt", null)).isEmpty())
    }
}
