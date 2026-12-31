package dev.insight.review.safety.scanner

import dev.insight.review.safety.SafetySeverity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class SarifParserTest {
    private fun fixture(name: String) = checkNotNull(javaClass.getResource(name)).readText()

    @Test
    fun semgrepReport() {
        val report = parseSarif(fixture("semgrep.sarif"))
        val issue = report.issues.single()
        assertEquals("src/my app/run.py", issue.path)
        assertEquals(2..2, issue.lines)
        assertEquals(SafetySeverity.HIGH, issue.severity)
        assertEquals("Detected subprocess with shell=True.", issue.title)
        assertEquals("Pass a list instead.", issue.suggestion)
        assertEquals(1, report.suppressed)
        assertEquals(listOf("src/broken.py: Syntax error at line 3"), report.problems)
    }

    @Test
    fun severitiesBasesAndMultipleRuns() {
        val (cve, root, other) = parseSarif(fixture("trivy.sarif")).issues
        assertEquals(SafetySeverity.CRITICAL, cve.severity)
        assertEquals("lodash: prototype pollution", cve.title)
        assertEquals("/work/scan/package-lock.json", cve.path)
        assertEquals("DS002", root.rule)
        assertEquals(SafetySeverity.MEDIUM, root.severity)
        assertNull(root.lines)
        assertEquals("C:/x/é++.txt", other.path)
        assertEquals(SafetySeverity.UNRATED, other.severity)
    }

    @Test
    fun gitleaksReportHasNoSeverity() {
        val issue = parseSarif(fixture("gitleaks.sarif")).issues.single()
        assertEquals(SafetySeverity.UNRATED, issue.severity)
        assertEquals("AWS credentials were found", issue.title)
        assertEquals(1..1, issue.lines)
    }

    @Test
    fun rejectsWhatIsNotSarif() {
        for (text in listOf("", "nope", "[]", "{}", """{"runs":[]}""", "{\"runs\":[")) {
            assertThrows(text, ReportFormatException::class.java) { parseSarif(text) }
        }
    }

    @Test
    fun malformedResultsNeverPassForACleanScan() {
        for (results in listOf("""{"ruleId":"R1"}""", "\"none\"", "3")) {
            assertThrows(results, ReportFormatException::class.java) { parseSarif("""{"runs":[{"results":$results}]}""") }
        }
        val report = parseSarif("""{"runs":[{"results":["R1",{"message":{"text":"x"}},null]},7]}""")
        assertEquals(listOf("x"), report.issues.map { it.title })
        assertEquals(
            listOf("runs" to 1, "results" to 2).map { (name, count) ->
                "The report has malformed entries in \"$name\" that could not be read: $count"
            },
            report.problems,
        )
        for (run in listOf("{}", """{"results":null}""", """{"results":[]}""")) {
            assertEquals(ScannerReport(emptyList()), parseSarif("""{"runs":[$run]}"""))
        }
    }

    @Test
    fun lines() {
        val issues = parseLines("Checking...\n./a/b.py:3:7: E1 bad thing\nC:\\x\\y.go:9: other\n").issues
        assertEquals(listOf("a/b.py", "C:/x/y.go"), issues.map { it.path })
        assertEquals(listOf(3..3, 9..9), issues.map { it.lines })
        assertEquals("E1 bad thing", issues[0].title)
        assertEquals(emptyList<ReportedIssue>(), parseLines("\n").issues)
        assertThrows(ReportFormatException::class.java) { parseLines("fatal: no config") }
    }
}
