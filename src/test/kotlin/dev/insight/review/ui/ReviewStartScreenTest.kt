package dev.insight.review.ui

import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.util.ui.JBUI
import dev.insight.review.ReviewPipeline
import dev.insight.review.ReviewVocabulary
import dev.insight.settings.PreferenceKeys
import java.awt.Container
import javax.swing.JPanel
import javax.swing.SwingUtilities

class ReviewStartScreenTest : BasePlatformTestCase() {
    fun testDiffStartButtonSitsBelowVisiblePipelineCheckboxes() {
        val screen = createScreen(ReviewVocabulary.DIFF, ReviewPipeline.diff)
        try {
            // The column shows on the shared Start page, beside the code column; lay out the whole page at about twice its width.
            val page = ReviewLauncher.getInstance(project).page
            page.setSize(JBUI.scale(1560), JBUI.scale(900))

            fun layout(container: Container) {
                container.doLayout()
                container.components.filterIsInstance<Container>().forEach(::layout)
            }
            layout(page)

            val button = screen.continueButton
            val buttonBounds = SwingUtilities.convertRectangle(button.parent, button.bounds, page)
            for ((pipeline, box) in screen.pipelineBoxes) {
                val bounds = SwingUtilities.convertRectangle(box.parent, box.bounds, page)
                assertTrue("$pipeline should be above Start", bounds.y + bounds.height <= buttonBounds.y)
                assertEquals("$pipeline should be fully visible", box.size, box.visibleRect.size)
            }
        } finally {
            Disposer.dispose(screen)
        }
    }

    fun testBulkSelectionUsesThePipelinesOfferedByEachReview() {
        for ((vocabulary, pipelines) in listOf(
            ReviewVocabulary.CODE to ReviewPipeline.code,
            ReviewVocabulary.DIFF to ReviewPipeline.diff,
        )) {
            val preferences = PropertiesComponent.getInstance(project)
            val key = PreferenceKeys.startPipelines(vocabulary.canvasTitle)
            preferences.setValue(key, ReviewPipeline.SUMMARIES.name)
            val screen = createScreen(vocabulary, pipelines)
            try {
                assertEquals("Check all", screen.toggleAllButton.text)
                screen.toggleAllButton.doClick()
                assertEquals(pipelines, screen.selectedPipelines.toList())
                assertEquals(pipelines.toSet(), ReviewPipeline.parse(preferences.getValue(key)))
                assertEquals("Uncheck all", screen.toggleAllButton.text)
                assertEquals("Start review and generate", screen.continueButton.text)

                screen.toggleAllButton.doClick()
                assertTrue(screen.selectedPipelines.isEmpty())
                assertTrue(ReviewPipeline.parse(preferences.getValue(key)).isEmpty())
                assertEquals("Check all", screen.toggleAllButton.text)
                assertEquals("Start review", screen.continueButton.text)
            } finally {
                Disposer.dispose(screen)
                preferences.unsetValue(key)
            }
        }
    }

    fun testFillSelectionsRequireTheirOwnParent() {
        val key = PreferenceKeys.startPipelines(ReviewVocabulary.DIFF.canvasTitle)
        val preferences = PropertiesComponent.getInstance(project)
        preferences.setValue(key, "TOPIC_SUMMARIES,GROUPING,GROUPING_SUMMARIES")
        val screen = createScreen(ReviewVocabulary.DIFF, ReviewPipeline.diff)
        try {
            val topics = screen.pipelineBoxes.getValue(ReviewPipeline.TOPICS)
            val topicSummaries = screen.pipelineBoxes.getValue(ReviewPipeline.TOPIC_SUMMARIES)
            val grouping = screen.pipelineBoxes.getValue(ReviewPipeline.GROUPING)
            val groupingSummaries = screen.pipelineBoxes.getValue(ReviewPipeline.GROUPING_SUMMARIES)
            assertFalse(topicSummaries.isSelected)
            assertFalse(topicSummaries.isEnabled)
            assertTrue(groupingSummaries.isSelected)
            assertTrue(groupingSummaries.isEnabled)

            topics.doClick()
            assertTrue(topicSummaries.isEnabled)
            assertFalse(topicSummaries.isSelected)
            topicSummaries.doClick()
            grouping.doClick()
            assertFalse(groupingSummaries.isSelected)
            assertFalse(groupingSummaries.isEnabled)
            assertTrue(topicSummaries.isSelected)
            assertEquals(
                setOf(ReviewPipeline.TOPICS, ReviewPipeline.TOPIC_SUMMARIES),
                ReviewPipeline.parse(preferences.getValue(key)),
            )

            topics.doClick()
            assertFalse(topicSummaries.isSelected)
            assertFalse(topicSummaries.isEnabled)
            assertTrue(screen.selectedPipelines.isEmpty())
        } finally {
            Disposer.dispose(screen)
            preferences.unsetValue(key)
        }
    }

    private fun createScreen(
        vocabulary: ReviewVocabulary,
        pipelines: List<ReviewPipeline>,
    ) = ReviewStartScreen(
        project,
        vocabulary,
        ReviewStartText("Review", "", "Source", "", "Files", ""),
        JPanel(),
        JPanel(),
        pipelines,
    ) {}
}
