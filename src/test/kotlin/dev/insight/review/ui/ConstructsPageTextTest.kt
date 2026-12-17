package dev.insight.review.ui

import dev.insight.review.constructs.ConstructKind
import dev.insight.review.constructs.ConstructRange
import dev.insight.review.constructs.ConstructReport
import dev.insight.review.constructs.FileConstructs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class ConstructsPageTextTest {
    private val kind = ConstructKind.entries.first()

    private fun range(line: Int) = ConstructRange(line, line, kind, "label$line", "summary$line")

    private fun file(
        path: String,
        vararg lines: Int,
    ) = FileConstructs(path, "/abs/$path", lines.map(::range))

    private fun status(
        progress: Pair<Int, Int>? = null,
        question: String? = null,
        stats: ConstructAskStats? = null,
        failures: List<String> = emptyList(),
        notice: String? = null,
    ) = constructRankingStatus(progress, question, stats, 60, failures, notice)

    @Test fun `ranking status prompts for a question when idle`() {
        assertEquals("Rank by a yes/no question to keep only the occurrences it fits.", status())
    }

    @Test fun `ranking status shows preparing and progress`() {
        assertEquals("Preparing cases…", status(progress = 0 to 0, question = "q", stats = ConstructAskStats(1, 1, 0)))
        assertEquals("Ranking 3 / 10…", status(progress = 3 to 10))
        assertEquals(
            "Ranking 3 / 10… · 2 of 5 ranked cases ≥ 60%",
            status(progress = 3 to 10, question = "q", stats = ConstructAskStats(5, 2, 4)),
        )
    }

    @Test fun `ranking status reports counts and unranked only when finished`() {
        assertEquals("2 of 5 ranked cases ≥ 60% · 3 not ranked", status(question = "q", stats = ConstructAskStats(5, 2, 3)))
        assertEquals("2 of 5 ranked cases ≥ 60%", status(question = "q", stats = ConstructAskStats(5, 2, 0)))
        assertEquals("", status(question = "q"))
    }

    @Test fun `ranking status lists failures and notice`() {
        assertEquals(
            "2 failed (second); rank again to retry · be careful",
            status(failures = listOf("first", "second"), notice = "be careful"),
        )
        assertEquals("only notice", status(notice = "only notice"))
    }

    @Test fun `summary text pluralizes and compares with the kind total`() {
        assertEquals("Constructs · 1 occurrence · 1 file", constructSummaryText(1, 1, 1))
        assertEquals("Constructs · 5 occurrences · 2 files", constructSummaryText(5, 2, 5))
        assertEquals("Constructs · 34 of 1113 occurrences · 32 files", constructSummaryText(34, 32, 1113))
        assertEquals("Constructs · 0 of 1 occurrence · 1 file", constructSummaryText(0, 1, 1))
        assertEquals("Constructs · 0 occurrences · 0 files", constructSummaryText(0, 0, 0))
    }

    @Test fun `summary tooltip explains skipped files only when there are some`() {
        assertNull(constructSummaryTooltip(0))
        assertEquals("1 file was skipped: no construct support for their language", constructSummaryTooltip(1))
        assertEquals("4 files were skipped: no construct support for their language", constructSummaryTooltip(4))
    }

    @Test fun `list count text marks ranked lists`() {
        assertEquals("1 occurrence", constructListCountText(1, false))
        assertEquals("34 occurrences", constructListCountText(34, false))
        assertEquals("3 occurrences · ranked", constructListCountText(3, true))
    }

    @Test fun `filter bar button texts`() {
        assertEquals("Paths: all", pathsButtonText(0))
        assertEquals("Paths: 3 ignored", pathsButtonText(3))
        assertEquals("Rank…", rankButtonText(null, 70))
        assertEquals("Rank: ≥ 70%", rankButtonText("Does it swallow?", 70))
        assertEquals("Export", exportButtonText(0))
        assertEquals("Export 34", exportButtonText(34))
    }

    private fun empty(
        noRanges: Boolean = false,
        ignore: Boolean = false,
        hiddenByIgnore: Boolean = false,
        search: Boolean = false,
        searchEmpty: Boolean = false,
        noKinds: Boolean = false,
        hasQuestion: Boolean = false,
        ranking: Boolean = false,
        changedOnly: Boolean = false,
    ) = constructTreeEmptyText(noRanges, ignore, {
        hiddenByIgnore
    }, search, { searchEmpty }, noKinds, hasQuestion, ranking, 70, changedOnly)

    @Test fun `tree empty text picks the first matching reason`() {
        assertEquals("No constructs found in scope", empty(noRanges = true, noKinds = true))
        assertEquals("All construct occurrences are hidden by the ignored paths", empty(ignore = true, hiddenByIgnore = true))
        assertEquals("No occurrences of the selected constructs", empty(ignore = true, hiddenByIgnore = false))
        assertEquals("No occurrences match the search", empty(search = true, searchEmpty = true))
        assertEquals("No constructs selected; choose some with the Kinds button", empty(noKinds = true))
        assertEquals("Ranking occurrences…", empty(hasQuestion = true, ranking = true))
        assertEquals("No ranked occurrences at or above 70%", empty(hasQuestion = true))
        assertEquals("No selected constructs on changed lines", empty(changedOnly = true))
        assertEquals("No occurrences of the selected constructs", empty())
    }

    @Test fun `tree empty text skips lazy checks when inactive`() {
        var calls = 0
        val text =
            constructTreeEmptyText(
                reportHasNoRanges = false,
                ignoreActive = false,
                allHiddenByIgnore = { calls++ > 0 },
                searchActive = false,
                searchLeavesNothing = { calls++ > 0 },
                noKindsSelected = false,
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
        val report = ConstructReport(listOf(a, b), totalFilesScanned = 7, unsupportedFiles = 2)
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

    @Test fun `filter by score keeps occurrences the keep predicate accepts`() {
        val a = file("a.kt", 1, 2)
        val b = file("b.kt", 5)
        val report = ConstructReport(listOf(a, b), totalFilesScanned = 3, unsupportedFiles = 0)
        val scores = mapOf(("a.kt" to a.ranges[0]) to 0.9, ("a.kt" to a.ranges[1]) to 0.1)
        val filtered = filterReportByScore(report, scores, 0.5) { it == ("b.kt" to b.ranges[0]) }
        assertEquals(listOf("a.kt", "b.kt"), filtered.files.map { it.path })
        assertEquals(listOf(a.ranges[0]), filtered.files[0].ranges)
        assertEquals(listOf(b.ranges[0]), filtered.files[1].ranges)
    }
}
