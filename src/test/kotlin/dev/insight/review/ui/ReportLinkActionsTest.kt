package dev.insight.review.ui

import dev.insight.linkedtext.ReportLink
import dev.insight.linkedtext.ReportProjectIndex
import dev.insight.linkedtext.ReportTargetKind
import dev.insight.model.CodeFile
import dev.insight.review.ReviewVocabulary
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.awt.Point
import javax.swing.JEditorPane
import javax.swing.JPopupMenu

class ReportLinkActionsTest {
    private var index: ReportProjectIndex? = null
    private val actions =
        ReportLinkActions(
            project = null,
            vocabulary = ReviewVocabulary.DIFF,
            host = AtomsContextHost(),
            scope = { error("No work without a project") },
            index = { index },
            notice = { error("Unexpected notice: $it") },
            openDiff = { _, _, _, _ -> error("Unexpected diff") },
        )
    private val link = ReportLink(0, "src/A.kt", ReportTargetKind.FILE, listOf("src/A.kt"), null)
    private val empty = ReportViewerCard(emptyList(), null)

    @Test fun `a tooltip follows the index and the review's files as they are now`() {
        val outside = actions.tooltip(link, empty)
        val reviewed = actions.tooltip(link, ReportViewerCard(listOf(CodeFile("src/A.kt", "/repo/src/A.kt", "x\n")), null))
        assertNotEquals(outside, reviewed)

        index = ReportProjectIndex(files = listOf("src/A.kt"), reviewScopeFiles = setOf("src/A.kt"))
        assertEquals(reviewed, actions.tooltip(link, empty))
    }

    @Test fun `without a project file links do nothing`() {
        val pane = JEditorPane()
        val menu = JPopupMenu()

        actions.activate(link, pane, Point(), shiftDown = false, empty)
        actions.showContextPicker(link, pane, Point(), empty)
        actions.addContextItems(menu, link, pane, Point(), empty, hasSelection = false)

        assertEquals(0, menu.componentCount)
        assertNull(actions.filePick("src/A.kt", empty)())
    }
}
