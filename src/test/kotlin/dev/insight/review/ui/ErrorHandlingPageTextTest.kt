package dev.insight.review.ui

import dev.insight.review.errors.ErrorHandlingKind
import dev.insight.review.errors.ErrorHandlingRange
import dev.insight.review.errors.ErrorHandlingReport
import dev.insight.review.errors.FileErrorHandling
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class ErrorHandlingPageTextTest {
    private val kind = ErrorHandlingKind.entries.first()

    private fun range(line: Int) = ErrorHandlingRange(line, line, kind, "label$line", "summary$line")

    private fun file(
        path: String,
        vararg lines: Int,
    ) = FileErrorHandling(path, "/abs/$path", lines.map(::range))

    private fun status(
        progress: Pair<Int, Int>? = null,
        question: String? = null,
        stats: ErrorAskStats? = null,
        failures: List<String> = emptyList(),
        notice: String? = null,
    ) = errorRankingStatus(progress, question, stats, 60, failures, notice)

    @Test fun `ranking status prompts for a question when idle`() {
        assertEquals("Ask a yes/no question to keep only the cases it fits.", status())
    }

    @Test fun `ranking status shows preparing and progress`() {
        assertEquals("Preparing cases…", status(progress = 0 to 0, question = "q", stats = ErrorAskStats(1, 1, 0)))
        assertEquals("Ranking 3 / 10…", status(progress = 3 to 10))
        assertEquals(
            "Ranking 3 / 10… · 2 of 5 ranked cases ≥ 60%",
            status(progress = 3 to 10, question = "q", stats = ErrorAskStats(5, 2, 4)),
        )
    }

    @Test fun `ranking status reports counts and unranked only when finished`() {
        assertEquals("2 of 5 ranked cases ≥ 60% · 3 not ranked", status(question = "q", stats = ErrorAskStats(5, 2, 3)))
        assertEquals("2 of 5 ranked cases ≥ 60%", status(question = "q", stats = ErrorAskStats(5, 2, 0)))
        assertEquals("", status(question = "q"))
    }

    @Test fun `ranking status lists failures and notice`() {
        assertEquals(
            "2 failed (second); ask again to retry · be careful",
            status(failures = listOf("first", "second"), notice = "be careful"),
        )
        assertEquals("only notice", status(notice = "only notice"))
    }

    @Test fun `summary text pluralizes and appends notes`() {
        assertEquals("Constructs · 1 occurrence in 1 file", errorSummaryText(1, 1, false, 0, false, 0))
        assertEquals(
            "Constructs · 2 occurrences in 3 files match the question · 1 file ignored · search on · 4 unsupported",
            errorSummaryText(2, 3, true, 1, true, 4),
        )
        assertEquals("Constructs · 0 occurrences in 0 files · 2 files ignored", errorSummaryText(0, 0, false, 2, false, 0))
    }

    private fun empty(
        noRanges: Boolean = false,
        ignore: Boolean = false,
        hiddenByIgnore: Boolean = false,
        search: Boolean = false,
        searchEmpty: Boolean = false,
        noKinds: Boolean = false,
        asking: Boolean = false,
        hasQuestion: Boolean = false,
        ranking: Boolean = false,
        changedOnly: Boolean = false,
    ) = errorTreeEmptyText(noRanges, ignore, {
        hiddenByIgnore
    }, search, { searchEmpty }, noKinds, asking, hasQuestion, ranking, 70, changedOnly)

    @Test fun `tree empty text picks the first matching reason`() {
        assertEquals("No constructs found in scope", empty(noRanges = true, noKinds = true))
        assertEquals("All construct occurrences are hidden by the ignore list", empty(ignore = true, hiddenByIgnore = true))
        assertEquals("No occurrences of the selected constructs", empty(ignore = true, hiddenByIgnore = false))
        assertEquals("No occurrences match the search", empty(search = true, searchEmpty = true))
        assertEquals("No constructs selected; choose some with the constructs button", empty(noKinds = true))
        assertEquals("Ask a question above to filter occurrences", empty(asking = true))
        assertEquals("Ranking occurrences…", empty(asking = true, hasQuestion = true, ranking = true))
        assertEquals("No ranked occurrences at or above 70%", empty(asking = true, hasQuestion = true))
        assertEquals("No selected constructs on changed lines", empty(changedOnly = true))
        assertEquals("No occurrences of the selected constructs", empty())
    }

    @Test fun `tree empty text skips lazy checks when inactive`() {
        var calls = 0
        val text =
            errorTreeEmptyText(
                reportHasNoRanges = false,
                ignoreActive = false,
                allHiddenByIgnore = { calls++ > 0 },
                searchActive = false,
                searchLeavesNothing = { calls++ > 0 },
                noKindsSelected = false,
                asking = false,
                hasQuestion = false,
                ranking = false,
                thresholdPercent = 50,
                changedOnly = false,
            )
        assertEquals("No occurrences of the selected constructs", text)
        assertEquals(0, calls)
    }

    @Test fun `filter by score keeps ranges at or above threshold`() {
        val a = file("a.kt", 1, 2)
        val b = file("b.kt", 5)
        val report = ErrorHandlingReport(listOf(a, b), totalFilesScanned = 7, unsupportedFiles = 2)
        val scores =
            mapOf(
                ("a.kt" to a.ranges[0]) to 0.9,
                ("a.kt" to a.ranges[1]) to 0.4,
                ("b.kt" to b.ranges[0]) to 0.5,
            )
        val filtered = filterReportByScore(report, scores, 0.5)
        assertEquals(listOf("a.kt", "b.kt"), filtered.files.map { it.path })
        assertEquals(listOf(a.ranges[0]), filtered.files[0].ranges)
        assertEquals(7, filtered.totalFilesScanned)
        assertEquals(2, filtered.unsupportedFiles)
        val strict = filterReportByScore(report, scores, 0.95)
        assertFalse(strict.files.isNotEmpty())
        assertEquals(0, filterReportByScore(report, emptyMap(), 0.0).totalRanges)
    }
}
