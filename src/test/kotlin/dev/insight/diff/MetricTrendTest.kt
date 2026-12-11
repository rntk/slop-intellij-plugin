package dev.insight.diff

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.awt.event.ActionEvent
import java.awt.event.MouseEvent
import java.awt.image.BufferedImage

class MetricTrendTest {
    @Test
    fun testValidateCommitRangeAndDefaultTrendRange() {
        assertEquals("HEAD~10..main", validateCommitRange("  HEAD~10..main  "))
        assertEquals("abc1234", validateCommitRange("abc1234"))

        for (bad in listOf("", "   ", "-p", "HEAD~5..HEAD --all", "a\nb", "a".repeat(201))) {
            var failed = false
            try {
                validateCommitRange(bad)
            } catch (_: IllegalArgumentException) {
                failed = true
            }
            assertTrue("Expected failure for '$bad'", failed)
        }

        assertEquals(
            "HEAD~10..HEAD",
            defaultTrendRange(ReviewComparison(ReviewDiffRequest(ReviewDiffMode.LOCAL))),
        )
        assertEquals(
            "HEAD~10..HEAD",
            defaultTrendRange(ReviewComparison(ReviewDiffRequest(ReviewDiffMode.WORKING_TREE, "/repo", "main"))),
        )
        assertEquals(
            "main..topic",
            defaultTrendRange(ReviewComparison(ReviewDiffRequest(ReviewDiffMode.REVISIONS, "/repo", "main", "topic"))),
        )
        assertEquals(
            "main..feat",
            defaultTrendRange(ReviewComparison(ReviewDiffRequest(ReviewDiffMode.MERGE_BASE, "/repo", "main", "feat"))),
        )
    }

    @Test
    fun testParseCommitLogOutputHandlesStatusesRenamesCopiesAndQuotedPaths() {
        val raw =
            buildString {
                append('\u001e')
                append("aaaa1111\u001faaaa111\u001f1700000200\u001fAlice\u001ffeat: rename and copy\n\n")
                append("R100\tsrc/Old.kt\tsrc/New.kt\n")
                append("C090\tsrc/Base.kt\tsrc/Copy.kt\n")
                append("D\tsrc/Removed.kt\n")
                append('\u001e')
                append("bbbb2222\u001fbbbb222\u001f1700000100\u001fBob\u001ffix: \"quoted\" path\n\n")
                append("M\t\"dir/with \\\"quote\\\".kt\"\n")
                append("A\tdir/Added.kt\n")
            }

        val parsed = parseCommitLogOutput(raw)
        assertEquals(2, parsed.size)

        val first = parsed[0]
        assertEquals("aaaa1111", first.hash)
        assertEquals("aaaa111", first.shortHash)
        assertEquals(1700000200L, first.timestampSeconds)
        assertEquals("Alice", first.author)
        assertEquals("feat: rename and copy", first.subject)
        assertEquals(
            listOf(
                CommitFileChange("src/New.kt", CommitFileStatus.RENAMED, "src/Old.kt"),
                CommitFileChange("src/Copy.kt", CommitFileStatus.ADDED),
                CommitFileChange("src/Removed.kt", CommitFileStatus.DELETED),
            ),
            first.changes,
        )

        val second = parsed[1]
        assertEquals(
            listOf(
                CommitFileChange("dir/with \"quote\".kt", CommitFileStatus.MODIFIED),
                CommitFileChange("dir/Added.kt", CommitFileStatus.ADDED),
            ),
            second.changes,
        )
    }

    @Test
    fun testComputeMetricTrendTracksBaselineAddsModifiesRenamesDeletesAndMaxMetrics() =
        runBlocking {
            val filesByRev =
                mapOf(
                    "base" to
                        mapOf(
                            "a.kt" to "v1",
                            "del.kt" to "del1",
                            "old.kt" to "old1",
                        ),
                    "c1" to
                        mapOf(
                            "a.kt" to "v2",
                            "added.kt" to "add1",
                            "empty_commit_unused.kt" to "x",
                        ),
                    "c2" to
                        mapOf(
                            "new.kt" to "old1_plus",
                        ),
                    "c3" to
                        mapOf(
                            "a.kt" to "v3",
                            "logo.png" to "binary",
                        ),
                )
            val metricsByText =
                mapOf(
                    "v1" to mapOf(Metric.CYCLOMATIC to 3, Metric.MAX_NESTING to 1),
                    "del1" to mapOf(Metric.CYCLOMATIC to 4, Metric.MAX_NESTING to 3),
                    "old1" to mapOf(Metric.CYCLOMATIC to 2, Metric.MAX_NESTING to 2),
                    "v2" to mapOf(Metric.CYCLOMATIC to 6, Metric.MAX_NESTING to 2),
                    "add1" to mapOf(Metric.CYCLOMATIC to 5, Metric.MAX_NESTING to 4),
                    "old1_plus" to mapOf(Metric.CYCLOMATIC to 7, Metric.MAX_NESTING to 2),
                    "v3" to mapOf(Metric.CYCLOMATIC to 1, Metric.MAX_NESTING to 1),
                )
            val history =
                CommitRangeHistory(
                    range = "base..c3",
                    repository = "/repo",
                    baselineHash = "base",
                    baselineShortHash = "base",
                    baselineSubject = "baseline commit",
                    baselineTimestampSeconds = 1000L,
                    commits =
                        listOf(
                            CommitSummary(
                                "c1",
                                "c1",
                                "modify a and add added",
                                "dev",
                                1010L,
                                listOf(
                                    CommitFileChange("a.kt", CommitFileStatus.MODIFIED),
                                    CommitFileChange("added.kt", CommitFileStatus.ADDED),
                                ),
                            ),
                            CommitSummary(
                                "c2",
                                "c2",
                                "rename old to new and delete del",
                                "dev",
                                1020L,
                                listOf(
                                    CommitFileChange("new.kt", CommitFileStatus.RENAMED, "old.kt"),
                                    CommitFileChange("del.kt", CommitFileStatus.DELETED),
                                ),
                            ),
                            CommitSummary(
                                "c3",
                                "c3",
                                "simplify a and touch png",
                                "dev",
                                1030L,
                                listOf(
                                    CommitFileChange("a.kt", CommitFileStatus.MODIFIED),
                                    CommitFileChange("logo.png", CommitFileStatus.ADDED),
                                ),
                            ),
                        ),
                )
            val progress = mutableListOf<Pair<Int, Int>>()
            val trend =
                computeMetricTrend(
                    history = history,
                    readFile = { rev, path -> filesByRev[rev]?.get(path) },
                    countFile = { _, text -> metricsByText[text] },
                    onProgress = { done, total -> progress += done to total },
                )

            assertEquals(listOf(0 to 4, 1 to 4, 2 to 4, 3 to 4, 4 to 4), progress)
            assertEquals(4, trend.points.size)
            assertEquals(5, trend.trackedFilesCount)
            assertEquals(1, trend.skippedFilesCount)

            // Baseline: a(3) + del(4) + old(2) = 9 cyclomatic; max nesting = 3
            assertTrue(trend.points[0].isBaseline)
            assertEquals(9, trend.points[0].value(Metric.CYCLOMATIC))
            assertEquals(3, trend.points[0].value(Metric.MAX_NESTING))

            // c1: a(6) + del(4) + old(2) + added(5) = 17; max nesting = 4
            assertFalse(trend.points[1].isBaseline)
            assertEquals(17, trend.points[1].value(Metric.CYCLOMATIC))
            assertEquals(4, trend.points[1].value(Metric.MAX_NESTING))
            assertEquals(8, trend.stepDelta(1, Metric.CYCLOMATIC))

            // c2: a(6) + added(5) + new(7) = 18; max nesting = 4
            assertEquals(18, trend.points[2].value(Metric.CYCLOMATIC))
            assertEquals(4, trend.points[2].value(Metric.MAX_NESTING))

            // c3: a(1) + added(5) + new(7) = 13; overall delta = 13 - 9 = +4
            assertEquals(13, trend.points[3].value(Metric.CYCLOMATIC))
            assertEquals(-5, trend.stepDelta(3, Metric.CYCLOMATIC))
            assertEquals(4, trend.totalDelta(3, Metric.CYCLOMATIC))
            assertEquals(4, trend.overallDelta(Metric.CYCLOMATIC))
        }

    @Test
    fun testComputeMetricTrendHandlesRootCommitAndEmptyHistory() =
        runBlocking {
            val emptyHistory = CommitRangeHistory("HEAD..HEAD", "/repo", null, null, null, null, emptyList())
            val emptyTrend = computeMetricTrend(emptyHistory, { _, _ -> null }, { _, _ -> null })
            assertTrue(emptyTrend.points.isEmpty())

            val rootHistory =
                CommitRangeHistory(
                    range = "root",
                    repository = "/repo",
                    baselineHash = null,
                    baselineShortHash = null,
                    baselineSubject = null,
                    baselineTimestampSeconds = null,
                    commits =
                        listOf(
                            CommitSummary(
                                "r1",
                                "r1",
                                "root commit",
                                "dev",
                                1000L,
                                listOf(CommitFileChange("a.kt", CommitFileStatus.ADDED)),
                            ),
                            CommitSummary(
                                "r2",
                                "r2",
                                "second commit",
                                "dev",
                                1010L,
                                emptyList(),
                            ),
                        ),
                )
            val rootTrend =
                computeMetricTrend(
                    rootHistory,
                    readFile = { rev, _ -> if (rev == "r1") "body" else null },
                    countFile = { _, _ -> mapOf(Metric.CYCLOMATIC to 4) },
                )
            assertEquals(2, rootTrend.points.size)
            assertFalse(rootTrend.points[0].isBaseline)
            assertEquals(4, rootTrend.points[0].value(Metric.CYCLOMATIC))
            assertEquals(4, rootTrend.points[1].value(Metric.CYCLOMATIC))
            assertEquals(0, rootTrend.overallDelta(Metric.CYCLOMATIC))
        }

    @Test
    fun testComputeTrendAxisScalesZeroAndZoomedRangesCleanly() {
        val zero = computeTrendAxis(0, 0)
        assertEquals(0, zero.min)
        assertTrue(zero.max > 0)

        val wide = computeTrendAxis(10, 18)
        assertEquals(0, wide.min)
        assertEquals(20, wide.max)
        assertEquals(5, wide.step)

        val zoomed = computeTrendAxis(100, 110)
        assertEquals(100, zoomed.min)
        assertEquals(110, zoomed.max)
        assertEquals(2, zoomed.step)

        val flat = computeTrendAxis(5, 5)
        assertTrue(flat.min < 5)
        assertTrue(flat.max > 5)
        assertTrue(flat.ticks.size <= 9)
    }

    @Test
    fun testMetricTrendChartPaintsTooltipsClickAndKeyboardNavigation() {
        val trend =
            MetricTrend(
                range = "HEAD~2..HEAD",
                repository = "/repo",
                points =
                    listOf(
                        MetricTrendPoint(
                            "000",
                            "0000000",
                            "baseline",
                            "",
                            1_700_000_000L,
                            true,
                            mapOf(Metric.CYCLOMATIC to 5),
                            emptyList(),
                        ),
                        MetricTrendPoint(
                            "111",
                            "1111111",
                            "add ifs",
                            "Alice",
                            1_700_000_100L,
                            false,
                            mapOf(Metric.CYCLOMATIC to 11),
                            listOf("a.kt"),
                        ),
                        MetricTrendPoint(
                            "222",
                            "2222222",
                            "refactor",
                            "Bob",
                            1_700_000_200L,
                            false,
                            mapOf(Metric.CYCLOMATIC to 8),
                            listOf("a.kt", "b.kt"),
                        ),
                    ),
                trackedFilesCount = 2,
                skippedFilesCount = 0,
            )
        val selected = mutableListOf<MetricTrendPoint>()
        val chart = MetricTrendChart(trend, Metric.CYCLOMATIC, 900, 500) { selected += it }.apply { setSize(preferredSize) }
        chart.paint(BufferedImage(chart.width, chart.height, BufferedImage.TYPE_INT_ARGB).createGraphics())

        assertEquals(3, chart.placedCount())
        val p0 = chart.pointAt(0)!!
        val p1 = chart.pointAt(1)!!
        val p2 = chart.pointAt(2)!!
        assertTrue(p0.x < p1.x && p1.x < p2.x)
        assertTrue("higher value should be plotted higher on screen (smaller y)", p1.y < p2.y && p2.y < p0.y)

        // Clicking baseline does not invoke callback
        chart.dispatchEvent(MouseEvent(chart, MouseEvent.MOUSE_CLICKED, 0, 0, p0.x, p0.y, 1, false, MouseEvent.BUTTON1))
        assertTrue(selected.isEmpty())

        // Clicking non-baseline commit selects it
        chart.dispatchEvent(MouseEvent(chart, MouseEvent.MOUSE_CLICKED, 0, 0, p1.x, p1.y, 1, false, MouseEvent.BUTTON1))
        assertEquals(listOf("111"), selected.map { it.hash })

        val tooltip = chart.getToolTipText(MouseEvent(chart, MouseEvent.MOUSE_MOVED, 0, 0, p1.x, p1.y, 0, false))!!
        assertTrue(tooltip, tooltip.contains("1111111") && tooltip.contains("add ifs") && tooltip.contains("+6"))
        assertNull(chart.getToolTipText(MouseEvent(chart, MouseEvent.MOUSE_MOVED, 0, 0, 2, 2, 0, false)))

        // Keyboard navigation
        chart.actionMap.get("insight.item.next").actionPerformed(ActionEvent(chart, 0, "insight.item.next"))
        chart.actionMap.get("insight.item.next").actionPerformed(ActionEvent(chart, 0, "insight.item.next"))
        chart.actionMap.get("insight.item.next").actionPerformed(ActionEvent(chart, 0, "insight.item.next"))
        chart.actionMap.get("insight.item.activate").actionPerformed(ActionEvent(chart, 0, "insight.item.activate"))
        assertEquals(listOf("111", "222"), selected.map { it.hash })
    }
}
