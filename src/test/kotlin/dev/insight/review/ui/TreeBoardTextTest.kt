package dev.insight.review.ui

import dev.insight.review.LineChartMetric
import dev.insight.review.TreeConnectionSite
import dev.insight.review.TreeFileConnections
import dev.insight.review.TreeFocusLinks
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TreeBoardTextTest {
    @Test
    fun numbersAreGroupedAndFilesCounted() {
        assertEquals("1,234,567", treeNumber(1_234_567))
        assertEquals("1 file", treeFileCount(1))
        assertEquals("0 files", treeFileCount(0))
    }

    @Test
    fun statusWithoutARowSaysWhyNothingIsShown() {
        val metric = LineChartMetric.LINES
        assertEquals("No unviewed files", treeRowStatus(metric, "Root", true, true, null))
        assertEquals("", treeRowStatus(metric, "Root", false, false, null))
        assertEquals("No files in scope", treeRowStatus(metric, "Root", false, true, null))
    }

    @Test
    fun hintListsOnlyTheOfferedKeys() {
        val metric = LineChartMetric.LINES
        val none = treeBoardHint(metric, false, false, false, false, false)
        assertEquals(false, listOf("C shows", "F focuses", "S summarizes", "D toggles").any { it in none })
        assertEquals(true, none.endsWith(" · P pins a source preview"))
        val all = treeBoardHint(metric, true, true, true, true, true)
        assertEquals(true, listOf("C shows", "F focuses", "S summarizes", "D toggles diff summary").all { it in all })
    }

    @Test
    fun connectionStatusReportsMessagesEmptinessAndHiddenEnds() {
        assertEquals("", treeConnectionStatus(null, null) { true })
        assertNull(treeConnectionTooltip(null, ""))
        assertEquals("Failed · a.kt", treeConnectionStatus(TreeConnectionSelection("a.kt", message = "Failed"), null) { true })
        val empty = TreeConnectionSelection("a.kt", TreeFileConnections(emptyMap(), emptyMap()))
        assertEquals("No code connections within this review · a.kt", treeConnectionStatus(empty, null) { true })
        val linked = TreeConnectionSelection("a.kt", TreeFileConnections(emptyMap(), mapOf("b.kt" to TreeConnectionSite(null, null))))
        assertEquals("0 incoming · 1 outgoing · a.kt", treeConnectionStatus(linked, null) { true })
        assertEquals(
            "0 incoming · 1 outgoing · 1 hidden by folds or the current tab · a.kt",
            treeConnectionStatus(linked, null) {
                it ==
                    "a.kt"
            },
        )
        assertEquals("0 incoming · 1 outgoing · Selected file is hidden · a.kt", treeConnectionStatus(linked, null) { false })
    }

    @Test
    fun focusStatusCountsFilesHiddenByTheTab() {
        val selection = TreeFocusSelection("a.kt", false, TreeFocusLinks(setOf("a.kt"), setOf("b.kt"), emptySet()))
        assertEquals("", treeFocusStatus(null) { 0 })
        assertEquals("Focused: a.kt · 1 incoming · 0 outgoing", treeFocusStatus(selection) { 0 })
        assertEquals("Focused: a.kt · 1 incoming · 0 outgoing · 2 hidden by current tab", treeFocusStatus(selection) { 2 })
    }

    @Test
    fun viewedLabelNamesTheScopeForFolders() {
        assertEquals("Mark as viewed", treeViewedActionLabel(viewed = false, directory = false))
        assertEquals("Mark as unviewed (files in current scope)", treeViewedActionLabel(viewed = true, directory = true))
    }

    @Test
    fun rowButtonTooltipsSayWhetherClickingUndoes() {
        assertEquals("Exit focus mode (F)", treeRowActionTooltip(TreeRowAction.FOCUS, true, false, false))
        assertEquals("Show diff summary (D)", treeRowActionTooltip(TreeRowAction.SUMMARY, false, false, true))
        assertEquals("Pin a source preview of this folder's files (P)", treeRowActionTooltip(TreeRowAction.PREVIEW, false, true, false))
        assertEquals("Close the pinned source preview (P)", treeRowActionTooltip(TreeRowAction.PREVIEW, true, true, false))
    }
}
