package dev.insight.review.ui

import com.intellij.openapi.components.service
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.insight.context.ContextKeys
import dev.insight.context.ContextPick
import dev.insight.context.ReviewDestination
import dev.insight.linkedtext.LinkedTextActions
import dev.insight.linkedtext.LinkedTextSelection
import dev.insight.linkedtext.ReportLink
import dev.insight.linkedtext.ReportTargetKind
import dev.insight.linkedtext.ReportTextSelection

/** The production side of [LinkedTextActions]: its registration, and the picks it offers. */
class ReviewLinkedTextActionsTest : BasePlatformTestCase() {
    private val selection =
        LinkedTextSelection(
            ReportTextSelection(0, 5, "See A"),
            listOf(ReportLink(0, "A.kt", ReportTargetKind.FILE, listOf("src/A.kt"), 2..3)),
            label = "Selected text",
            absolutePath = { "/project/$it" },
        )

    fun testLinkedTextReachesTheContextPickerThroughThePluginDescriptor() {
        assertTrue(project.service<LinkedTextActions>() is ReviewLinkedTextActions)
    }

    fun testASelectionOffersAChatAndTheFilesItLinksTo() {
        val pick = reviewSelectionPick(project, { emptyMap() }, emptyList(), null)(selection)()

        assertEquals(listOf("Selected text", "Links in selection"), pick.candidates.map { it.label })
        assertNotNull(pick.data[ContextKeys.REPORT_SELECTION]?.openChat)
        assertNull(pick.data[ContextKeys.REPORT_SELECTION]?.delete)
        assertEquals("See A", pick.data[ContextKeys.REPORT_SELECTION_TEXT])
        assertEquals("/project/src/A.kt", pick.data[ContextKeys.LINKED_FILES]!!.single().absolutePath)
        assertNull(pick.data[ContextKeys.REVIEW_DESTINATIONS])
    }

    fun testAReviewsDestinationsAreReadWhenItsPickIsCaptured() {
        var reads = 0
        val capture =
            reviewSelectionPick(
                project,
                {
                    reads++
                    mapOf(ReviewDestination.TREE to {})
                },
                emptyList(),
                null,
            )
        assertEquals(0, reads)

        val build: () -> ContextPick = capture(selection)
        assertEquals(1, reads)
        assertEquals(setOf(ReviewDestination.TREE), build().data[ContextKeys.REVIEW_DESTINATIONS]!!.keys)
        assertEquals(1, reads)
    }
}
