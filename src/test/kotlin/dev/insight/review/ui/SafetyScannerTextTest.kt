package dev.insight.review.ui

import dev.insight.review.safety.SafetyProblem
import dev.insight.review.safety.SafetyRun
import dev.insight.review.safety.SafetySource
import dev.insight.review.safety.scanner.BUILT_IN_SCANNERS
import dev.insight.review.safety.scanner.ScannerResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SafetyScannerTextTest {
    private val scanner = BUILT_IN_SCANNERS.first()

    private fun result(
        failure: String? = null,
        problems: List<SafetyProblem> = emptyList(),
    ) = ScannerResult(scanner, SafetyRun(SafetySource.SCANNER, problems = problems), failure = failure)

    @Test
    fun failureNeverReadsAsNoFindings() {
        assertEquals(ScannerStatus(ScannerOutcome.FAILED, "Failed: boom"), scannerStatus(result("boom"), false))
        assertEquals(ScannerStatus(ScannerOutcome.NO_FINDINGS, "0 findings"), scannerStatus(result(), false))
        assertEquals(ScannerOutcome.INCOMPLETE, scannerStatus(result(problems = listOf(SafetyProblem("skipped"))), false).outcome)
        assertEquals(ScannerOutcome.NOT_RUN, scannerStatus(null, false).outcome)
        assertEquals(ScannerOutcome.RUNNING, scannerStatus(result(), true).outcome)
    }

    @Test
    fun formRoundTripsEveryBuiltIn() {
        for (builtIn in BUILT_IN_SCANNERS) {
            val form = ScannerForm.of(builtIn)
            assertNull(form.problem(emptyList()))
            assertEquals(builtIn, form.toConfig(builtIn.id, builtIn.enabled))
        }
    }

    @Test
    fun formRejectsWhatCannotRun() {
        val good = ScannerForm(name = "Mine", executable = "/usr/bin/mine")

        fun field(form: ScannerForm) = form.problem(listOf("Semgrep"))?.field
        assertNull(field(good))
        assertNull(field(good.copy(executable = "C:\\tools\\mine.exe")))
        assertEquals(ScannerField.NAME, field(good.copy(name = " ")))
        assertEquals(ScannerField.NAME, field(good.copy(name = "semgrep")))
        assertEquals(ScannerField.EXECUTABLE, field(good.copy(executable = "")))
        assertEquals(ScannerField.EXECUTABLE, field(good.copy(executable = "./mine")))
        assertEquals(ScannerField.TIMEOUT, field(good.copy(timeoutSeconds = "0")))
        assertEquals(ScannerField.EXIT_CODES, field(good.copy(findingExitCodes = "1, x")))
    }

    @Test
    fun argumentsAreOnePerLineAndQuotedInThePreview() {
        val form = ScannerForm(arguments = "--flag\n\na b\n{dir}")
        assertEquals(listOf("--flag", "a b", "{dir}"), form.argumentList)
        assertEquals("tool --flag 'a b' {dir}", commandPreview("tool", form.argumentList))
    }

    @Test
    fun duplicateGetsAFreeNameAndIsOff() {
        val first = duplicateScanner(scanner.copy(enabled = true), BUILT_IN_SCANNERS, "x")
        val second = duplicateScanner(scanner, BUILT_IN_SCANNERS + first, "y")
        assertEquals("Semgrep (copy)", first.name)
        assertEquals("Semgrep (copy 2)", second.name)
        assertEquals(false, first.enabled)
    }
}
