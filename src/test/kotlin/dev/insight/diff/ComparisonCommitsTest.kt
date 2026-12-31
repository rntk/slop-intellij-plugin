package dev.insight.diff

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.awt.Component
import java.awt.Container
import java.awt.Dimension
import javax.swing.JLabel
import javax.swing.JList
import javax.swing.JScrollPane
import javax.swing.plaf.basic.BasicHTML

class ComparisonCommitsTest {
    private val now = 1_700_000_000L

    @Test
    fun parsesEmptyAndSingleCommitOutput() {
        assertTrue(parseComparisonCommitsOutput("").isEmpty())
        assertTrue(parseComparisonCommitsOutput("   \n\n").isEmpty())

        val raw = "\u001eabcdef1234567890\u001fabcdef1\u001f1699999900\u001fAlice\u001fAdd parser\u001f"
        val commits = parseComparisonCommitsOutput(raw)
        assertEquals(1, commits.size)
        assertEquals(
            ComparisonCommit(
                hash = "abcdef1234567890",
                shortHash = "abcdef1",
                subject = "Add parser",
                body = "",
                author = "Alice",
                timestampSeconds = 1699999900L,
            ),
            commits.single(),
        )
    }

    @Test
    fun parsesMultilineBodyAndSpecialCharacters() {
        val raw =
            buildString {
                append('\u001e')
                append("1111111111111111\u001f1111111\u001f1699990000\u001fBob <b@x>\u001fFix <html & \"quotes\">\u001f")
                append("First detail line\n\nSecond detail line\n")
                append('\u001e')
                append("2222222222222222\u001f\u001f1699980000\u001fCarol\u001fSecond\u001f  trailing body  ")
            }
        val commits = parseComparisonCommitsOutput(raw)
        assertEquals(2, commits.size)
        assertEquals("First detail line\n\nSecond detail line", commits[0].body)
        assertEquals("Fix <html & \"quotes\">", commits[0].subject)
        assertEquals("2222222", commits[1].shortHash)
        assertEquals("trailing body", commits[1].body)
    }

    @Test
    fun formatsRelativeTimeBuckets() {
        assertEquals("", formatRelativeTime(0L, now))
        assertEquals("just now", formatRelativeTime(now - 10L, now))
        assertEquals("5m ago", formatRelativeTime(now - 5 * 60L, now))
        assertEquals("3h ago", formatRelativeTime(now - 3 * 3_600L, now))
        assertEquals("2d ago", formatRelativeTime(now - 2 * 86_400L, now))
        assertEquals("2w ago", formatRelativeTime(now - 14 * 86_400L, now))
        assertEquals("2023-09-15", formatRelativeTime(now - 60 * 86_400L, now))
    }

    @Test
    fun localModeIsHidden() {
        val presentation =
            buildComparisonCommitsPresentation(
                mode = ReviewDiffMode.LOCAL,
                comparison = ReviewComparison(),
                commits = ComparisonCommits.EMPTY,
                loading = false,
                error = null,
                nowEpochSeconds = now,
            )
        assertFalse(presentation.visible)
    }

    @Test
    fun loadingAndErrorStates() {
        val loading =
            buildComparisonCommitsPresentation(
                mode = ReviewDiffMode.REVISIONS,
                comparison = null,
                commits = null,
                loading = true,
                error = null,
                nowEpochSeconds = now,
            )
        assertTrue(loading.visible)
        assertEquals("Loading…", loading.countBadge)
        assertTrue(loading.rows.isEmpty())

        val error =
            buildComparisonCommitsPresentation(
                mode = ReviewDiffMode.REVISIONS,
                comparison = null,
                commits = null,
                loading = false,
                error = "Unknown revision",
                nowEpochSeconds = now,
            )
        assertTrue(error.visible)
        assertEquals("Unavailable", error.countBadge)
        assertEquals("Unknown revision", error.footerNote)
    }

    @Test
    fun emptyRangeStates() {
        val revsComparison =
            ReviewComparison(ReviewDiffRequest(ReviewDiffMode.REVISIONS, "/repo", "main", "main"), "1111111aaa", "1111111aaa")
        val revs =
            buildComparisonCommitsPresentation(
                mode = ReviewDiffMode.REVISIONS,
                comparison = revsComparison,
                commits = ComparisonCommits.EMPTY,
                loading = false,
                error = null,
                nowEpochSeconds = now,
            )
        assertEquals("0 commits", revs.countBadge)
        assertEquals("main (1111111) → main (1111111)", revs.rangeSummary)
        assertEquals("No commits in this range.", revs.footerNote)

        val wtComparison = ReviewComparison(ReviewDiffRequest(ReviewDiffMode.WORKING_TREE, "/repo", "HEAD"), "1111111aaa", null)
        val wt =
            buildComparisonCommitsPresentation(
                mode = ReviewDiffMode.WORKING_TREE,
                comparison = wtComparison,
                commits = ComparisonCommits.EMPTY,
                loading = false,
                error = null,
                nowEpochSeconds = now,
            )
        assertTrue(wt.footerNote!!.contains("working tree changes only"))
    }

    @Test
    fun forwardCommitsWithBodyAndTruncation() {
        val c1 = ComparisonCommit("a".repeat(40), "aaaaaaa", "Add <x>", "\nFirst comment\nSecond line", "Alice", now - 120L)
        val comparison =
            ReviewComparison(ReviewDiffRequest(ReviewDiffMode.MERGE_BASE, "/repo", "main", "feat"), "1111111bbb", "2222222ccc")
        val presentation =
            buildComparisonCommitsPresentation(
                mode = ReviewDiffMode.MERGE_BASE,
                comparison = comparison,
                commits = ComparisonCommits(included = listOf(c1), includedTruncated = true),
                loading = false,
                error = null,
                nowEpochSeconds = now,
            )
        assertEquals("1+ commit", presentation.countBadge)
        assertEquals("merge-base (1111111) → feat (2222222)", presentation.rangeSummary)
        assertNull(presentation.warningBanner)
        assertFalse(presentation.canSwap)
        val row = presentation.rows.single()
        assertEquals("First comment", row.bodyPreview)
        assertEquals("2m ago", row.relativeTime)
        assertTrue(row.tooltipHtml.contains("Add &lt;x&gt;"))
        assertTrue(row.tooltipHtml.contains("First comment<br/>Second line"))
        assertEquals("Showing the most recent 1 commit.", presentation.footerNote)
    }

    @Test
    fun reversedOnlyOffersSwapForRevisionsAndNotWorkingTree() {
        val c1 = ComparisonCommit("a".repeat(40), "aaaaaaa", "Latest", "", "Alice", now - 60L)
        val c2 = ComparisonCommit("b".repeat(40), "bbbbbbb", "Older", "", "Bob", now - 120L)
        val revs =
            ReviewComparison(ReviewDiffRequest(ReviewDiffMode.REVISIONS, "/repo", "HEAD", "HEAD~2"), "aaaaaaa111", "ccccccc222")
        val revPresentation =
            buildComparisonCommitsPresentation(
                mode = ReviewDiffMode.REVISIONS,
                comparison = revs,
                commits = ComparisonCommits(reversed = listOf(c1, c2)),
                loading = false,
                error = null,
                nowEpochSeconds = now,
            )
        assertEquals("2 reversed", revPresentation.countBadge)
        assertTrue(revPresentation.canSwap)
        assertNotNull(revPresentation.warningBanner)
        assertTrue(revPresentation.warningBanner!!.contains("Base (HEAD) is ahead of Target (HEAD~2) by 2 commits"))
        assertTrue(revPresentation.rows.all { it.reversed })

        val wt = ReviewComparison(ReviewDiffRequest(ReviewDiffMode.WORKING_TREE, "/repo", "topic"), "aaaaaaa111", null)
        val wtPresentation =
            buildComparisonCommitsPresentation(
                mode = ReviewDiffMode.WORKING_TREE,
                comparison = wt,
                commits = ComparisonCommits(reversed = listOf(c1)),
                loading = false,
                error = null,
                nowEpochSeconds = now,
            )
        assertFalse(wtPresentation.canSwap)
        assertTrue(wtPresentation.warningBanner!!.contains("ahead of HEAD by 1 commit"))
    }

    @Test
    fun divergedBranchesShowTipAndBothSides() {
        val inc = ComparisonCommit("a".repeat(40), "aaaaaaa", "Topic work", "", "Alice", now - 60L)
        val rev = ComparisonCommit("b".repeat(40), "bbbbbbb", "Main work", "", "Bob", now - 90L)
        val comparison =
            ReviewComparison(ReviewDiffRequest(ReviewDiffMode.REVISIONS, "/repo", "main", "topic"), "bbbbbbb111", "aaaaaaa222")
        val presentation =
            buildComparisonCommitsPresentation(
                mode = ReviewDiffMode.REVISIONS,
                comparison = comparison,
                commits = ComparisonCommits(included = listOf(inc), reversed = listOf(rev)),
                loading = false,
                error = null,
                nowEpochSeconds = now,
            )
        assertEquals("+1 / −1", presentation.countBadge)
        assertFalse(presentation.canSwap)
        assertNotNull(presentation.tip)
        assertTrue(presentation.tip!!.contains("Branch changes"))
        assertEquals(listOf(false, true), presentation.rows.map { it.reversed })
        assertEquals(listOf("Topic work", "Main work"), presentation.rows.map { it.commit.subject })
    }

    @Test
    fun workingTreeForwardAppendsSuffix() {
        val inc = ComparisonCommit("a".repeat(40), "aaaaaaa", "Commit 1", "", "Alice", now - 60L)
        val comparison =
            ReviewComparison(ReviewDiffRequest(ReviewDiffMode.WORKING_TREE, "/repo", "HEAD~1"), "bbbbbbb111", null)
        val presentation =
            buildComparisonCommitsPresentation(
                mode = ReviewDiffMode.WORKING_TREE,
                comparison = comparison,
                commits = ComparisonCommits(included = listOf(inc)),
                loading = false,
                error = null,
                nowEpochSeconds = now,
            )
        assertEquals("1 commit + working tree", presentation.countBadge)
        assertEquals("HEAD~1 (bbbbbbb) → working tree", presentation.rangeSummary)
    }

    @Test
    fun rendererAndRangeLabelsDisableHtml() {
        val htmlPayload = "<html><img src='http://example.invalid/x.png'>payload"
        val commit = ComparisonCommit("a".repeat(40), "aaaaaaa", htmlPayload, htmlPayload, htmlPayload, now - 60L)
        val comparison =
            ReviewComparison(
                ReviewDiffRequest(ReviewDiffMode.REVISIONS, "/repo", "<html>base", "<html>target"),
                "bbbbbbb111",
                "aaaaaaa222",
            )
        val presentation =
            buildComparisonCommitsPresentation(
                mode = ReviewDiffMode.REVISIONS,
                comparison = comparison,
                commits = ComparisonCommits(included = listOf(commit)),
                loading = false,
                error = null,
                nowEpochSeconds = now,
            )
        val panel = ComparisonCommitsPanel()
        panel.render(presentation)

        val rangeLabel = collectComponents(panel).filterIsInstance<JLabel>().firstOrNull { it.text == presentation.rangeSummary }
        assertNotNull("Expected range label to be present", rangeLabel)
        assertEquals(true, rangeLabel!!.getClientProperty("html.disable"))
        assertNull(rangeLabel.getClientProperty(BasicHTML.propertyKey))

        @Suppress("UNCHECKED_CAST")
        val list = collectComponents(panel).filterIsInstance<JList<ComparisonCommitRow>>().single { it.name == "diff-commits-list" }
        val rowComponent = list.cellRenderer.getListCellRendererComponent(list, presentation.rows.single(), 0, false, false)
        val rowLabels = collectComponents(rowComponent).filterIsInstance<JLabel>()
        assertTrue(rowLabels.isNotEmpty())
        for (label in rowLabels) {
            if (label.text.isNullOrEmpty() || label.text == "−") continue
            assertEquals("html.disable must be true on label with text '${label.text}'", true, label.getClientProperty("html.disable"))
            assertNull(
                "BasicHTML view must not be installed on label with text '${label.text}'",
                label.getClientProperty(BasicHTML.propertyKey),
            )
        }
    }

    @Test
    fun resolveCommitsHidesStaleSnapshotAfterFailedReload() {
        val reqA = ReviewDiffRequest(ReviewDiffMode.REVISIONS, "/repo", "main", "feature-a")
        val reqB = ReviewDiffRequest(ReviewDiffMode.REVISIONS, "/repo", "main", "missing-ref")
        val commitA = ComparisonCommit("a".repeat(40), "aaaaaaa", "Feature A commit", "", "Alice", now - 60L)
        val snapA =
            ReviewSnapshot(
                files = emptyList(),
                untracked = emptyList(),
                comparison = ReviewComparison(reqA, "1111111aaa", "2222222bbb"),
                commits = ComparisonCommits(included = listOf(commitA)),
            )

        val failed =
            resolveComparisonCommitsPresentation(
                mode = ReviewDiffMode.REVISIONS,
                validationError = null,
                previewActive = false,
                previewRequest = null,
                previewSnapshot = null,
                previewLoading = false,
                previewError = null,
                reloaderRequest = reqB,
                reviewSnapshot = snapA,
                reviewLoading = false,
                reviewError = "Could not load diff: Unknown revision",
                nowEpochSeconds = now,
            )
        assertEquals("Unavailable", failed.countBadge)
        assertTrue(failed.rows.isEmpty())
        assertEquals("Could not load diff: Unknown revision", failed.footerNote)

        val mismatched =
            resolveComparisonCommitsPresentation(
                mode = ReviewDiffMode.REVISIONS,
                validationError = null,
                previewActive = false,
                previewRequest = null,
                previewSnapshot = null,
                previewLoading = false,
                previewError = null,
                reloaderRequest = reqB,
                reviewSnapshot = snapA,
                reviewLoading = false,
                reviewError = null,
                nowEpochSeconds = now,
            )
        assertEquals("Unavailable", mismatched.countBadge)
        assertTrue(mismatched.rows.isEmpty())
    }

    @Test
    fun combineCommitLogsPreservesFailureInsteadOfEmptyOrPartialDirection() {
        val sampleCommit = ComparisonCommit("a".repeat(40), "aaaaaaa", "Commit", "", "Alice", now - 60L)

        val forwardFailed =
            combineComparisonCommitLogs(
                included = CommitLogQueryResult(error = "Could not load commit history: git failed"),
                reversed = CommitLogQueryResult(commits = listOf(sampleCommit)),
            )
        assertTrue(forwardFailed.isUnavailable)
        assertFalse(forwardFailed.isEmpty)
        assertFalse(forwardFailed.isReversedOnly)
        assertFalse(forwardFailed.isDiverged)
        assertEquals("Could not load commit history: git failed", forwardFailed.error)

        val reversedFailed =
            combineComparisonCommitLogs(
                included = CommitLogQueryResult(commits = listOf(sampleCommit)),
                reversed = CommitLogQueryResult(error = "Could not load commit history: reverse log failed"),
            )
        assertTrue(reversedFailed.isUnavailable)
        assertFalse(reversedFailed.isEmpty)
        assertFalse(reversedFailed.isReversedOnly)
        assertFalse(reversedFailed.isDiverged)
        assertEquals("Could not load commit history: reverse log failed", reversedFailed.error)

        val comparison = ReviewComparison(ReviewDiffRequest(ReviewDiffMode.REVISIONS, "/repo", "main", "topic"), "1111111aaa", "2222222bbb")
        val presentation =
            buildComparisonCommitsPresentation(
                mode = ReviewDiffMode.REVISIONS,
                comparison = comparison,
                commits = ComparisonCommits.unavailable("Could not load commit history: git failed"),
                loading = false,
                error = null,
                nowEpochSeconds = now,
            )
        assertEquals("Unavailable", presentation.countBadge)
        assertEquals("main (1111111) → topic (2222222)", presentation.rangeSummary)
        assertTrue(presentation.rows.isEmpty())
        assertFalse(presentation.canSwap)
        assertEquals("Could not load commit history: git failed", presentation.footerNote)
    }

    @Test
    fun longCommitMessageTracksViewportWidth() {
        val longLine = "word ".repeat(40).trim()
        val commit = ComparisonCommit("a".repeat(40), "aaaaaaa", longLine, longLine, "Alice", now - 60L)
        val comparison =
            ReviewComparison(
                ReviewDiffRequest(ReviewDiffMode.REVISIONS, "/repo", "main", "topic"),
                "bbbbbbb111",
                "aaaaaaa222",
            )
        val presentation =
            buildComparisonCommitsPresentation(
                mode = ReviewDiffMode.REVISIONS,
                comparison = comparison,
                commits = ComparisonCommits(included = listOf(commit)),
                loading = false,
                error = null,
                nowEpochSeconds = now,
            )
        val panel = ComparisonCommitsPanel()
        panel.size = Dimension(450, 300)
        panel.render(presentation)
        layoutRecursively(panel)

        @Suppress("UNCHECKED_CAST")
        val list = collectComponents(panel).filterIsInstance<JList<ComparisonCommitRow>>().single { it.name == "diff-commits-list" }
        val scroll = generateSequence<Container>(list.parent) { it.parent }.filterIsInstance<JScrollPane>().first()
        assertTrue(list.scrollableTracksViewportWidth)
        assertEquals(scroll.viewport.width, list.width)
        assertTrue("Expected list width (${list.width}) <= 450", list.width <= 450)
    }

    @Test
    fun resolveCommitsKeepsMatchingSnapshotWhileLoading() {
        val reqA = ReviewDiffRequest(ReviewDiffMode.REVISIONS, "/repo", "main", "feature-a")
        val reqB = ReviewDiffRequest(ReviewDiffMode.REVISIONS, "/repo", "main", "feature-b")
        val commitA = ComparisonCommit("a".repeat(40), "aaaaaaa", "Feature A commit", "Body line", "Alice", now - 60L)
        val snapA =
            ReviewSnapshot(
                files = emptyList(),
                untracked = emptyList(),
                comparison = ReviewComparison(reqA, "1111111aaa", "2222222bbb"),
                commits = ComparisonCommits(included = listOf(commitA)),
            )

        val previewReload =
            resolveComparisonCommitsPresentation(
                mode = ReviewDiffMode.REVISIONS,
                validationError = null,
                previewActive = true,
                previewRequest = reqA,
                previewSnapshot = snapA,
                previewLoading = true,
                previewError = null,
                reloaderRequest = null,
                reviewSnapshot = null,
                reviewLoading = false,
                reviewError = null,
                nowEpochSeconds = now,
            )
        assertEquals("Loading…", previewReload.countBadge)
        assertEquals("main (1111111) → feature-a (2222222)", previewReload.rangeSummary)
        assertEquals(listOf("Feature A commit"), previewReload.rows.map { it.commit.subject })

        val reviewReload =
            resolveComparisonCommitsPresentation(
                mode = ReviewDiffMode.REVISIONS,
                validationError = null,
                previewActive = false,
                previewRequest = null,
                previewSnapshot = null,
                previewLoading = false,
                previewError = null,
                reloaderRequest = reqA,
                reviewSnapshot = snapA,
                reviewLoading = true,
                reviewError = "Previous transient error",
                nowEpochSeconds = now,
            )
        assertEquals("Loading…", reviewReload.countBadge)
        assertEquals("main (1111111) → feature-a (2222222)", reviewReload.rangeSummary)
        assertEquals(listOf("Feature A commit"), reviewReload.rows.map { it.commit.subject })

        val mismatchedLoading =
            resolveComparisonCommitsPresentation(
                mode = ReviewDiffMode.REVISIONS,
                validationError = null,
                previewActive = true,
                previewRequest = reqB,
                previewSnapshot = snapA,
                previewLoading = true,
                previewError = null,
                reloaderRequest = null,
                reviewSnapshot = null,
                reviewLoading = false,
                reviewError = null,
                nowEpochSeconds = now,
            )
        assertEquals("Loading…", mismatchedLoading.countBadge)
        assertTrue(mismatchedLoading.rows.isEmpty())
    }

    @Test
    fun renderPreservesSelectionAndDetailAcrossLoadingWithSameRows() {
        val commit = ComparisonCommit("a".repeat(40), "aaaaaaa", "Feature commit", "Detailed body text", "Alice", now - 60L)
        val comparison =
            ReviewComparison(
                ReviewDiffRequest(ReviewDiffMode.WORKING_TREE, "/repo", "HEAD~1"),
                "1111111aaa",
                null,
            )
        val loaded =
            buildComparisonCommitsPresentation(
                mode = ReviewDiffMode.WORKING_TREE,
                comparison = comparison,
                commits = ComparisonCommits(included = listOf(commit)),
                loading = false,
                error = null,
                nowEpochSeconds = now,
            )
        val loading =
            buildComparisonCommitsPresentation(
                mode = ReviewDiffMode.WORKING_TREE,
                comparison = comparison,
                commits = ComparisonCommits(included = listOf(commit)),
                loading = true,
                error = null,
                nowEpochSeconds = now,
            )

        val panel = ComparisonCommitsPanel()
        panel.render(loaded)

        @Suppress("UNCHECKED_CAST")
        val list = collectComponents(panel).filterIsInstance<JList<ComparisonCommitRow>>().single { it.name == "diff-commits-list" }
        val scrollPanes = collectComponents(panel).filterIsInstance<JScrollPane>()
        val listScroll = scrollPanes.single { it.viewport.view === list }
        val detailScroll = scrollPanes.single { it.viewport.view !== list }

        list.selectedIndex = 0
        assertTrue(listScroll.isVisible)
        assertTrue(detailScroll.isVisible)

        panel.render(loading)
        assertEquals(0, list.selectedIndex)
        assertTrue(listScroll.isVisible)
        assertTrue(detailScroll.isVisible)

        panel.render(loaded)
        assertEquals(0, list.selectedIndex)
        assertTrue(listScroll.isVisible)
        assertTrue(detailScroll.isVisible)
    }

    @Test
    fun mergeBaseReversedOnlyWarnsEmptyDiffAndOffersSwap() {
        val commit = ComparisonCommit("a".repeat(40), "aaaaaaa", "Topic commit", "", "Alice", now - 60L)
        val comparison =
            ReviewComparison(
                ReviewDiffRequest(ReviewDiffMode.MERGE_BASE, "/repo", "topic", "main"),
                "1111111aaa",
                "1111111aaa",
            )
        val presentation =
            buildComparisonCommitsPresentation(
                mode = ReviewDiffMode.MERGE_BASE,
                comparison = comparison,
                commits = ComparisonCommits(reversed = listOf(commit)),
                loading = false,
                error = null,
                nowEpochSeconds = now,
            )
        assertEquals("1 reversed", presentation.countBadge)
        assertTrue(presentation.canSwap)
        assertNotNull(presentation.warningBanner)
        assertTrue(presentation.warningBanner!!.contains("diff is empty"))
        assertFalse(presentation.warningBanner!!.contains("appear reversed in the diff"))
        assertTrue(presentation.rows.all { it.reversed })
    }

    private fun layoutRecursively(component: Component) {
        if (component is Container) {
            component.doLayout()
            for (child in component.components) {
                layoutRecursively(child)
            }
        }
    }

    private fun collectComponents(root: Component): List<Component> {
        val result = mutableListOf(root)
        if (root is Container) {
            for (child in root.components) {
                result += collectComponents(child)
            }
        }
        return result
    }
}
