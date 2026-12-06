package dev.insight.review.ui

import com.intellij.testFramework.ApplicationRule
import com.intellij.testFramework.runInEdtAndWait
import com.intellij.util.ui.UIUtil
import dev.insight.diff.ReviewFile
import dev.insight.review.CanvasTabKey
import dev.insight.review.ReviewSummaries
import dev.insight.review.ReviewTopics
import dev.insight.review.ReviewVocabulary
import dev.insight.review.ReviewedFiles
import dev.insight.review.buildSummaryTree
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.ClassRule
import org.junit.Test
import java.awt.Component
import java.awt.Container
import java.awt.Dimension
import java.awt.Font
import java.awt.Point
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JScrollPane
import javax.swing.border.EmptyBorder
import javax.swing.text.DefaultCaret

class CanvasRefreshOptimizationTest {
    companion object {
        @ClassRule
        @JvmField
        val application = ApplicationRule()
    }

    @Test
    fun testWrappedSummaryTextDoesNotScrollViewportOnCreation() =
        runInEdtAndWait {
            val summary =
                WrappedSummaryText(
                    "Long summary text that wraps across multiple lines. ".repeat(25),
                    200,
                    Font(Font.DIALOG, Font.PLAIN, 14),
                    emptyMap(),
                )
            assertEquals(DefaultCaret.NEVER_UPDATE, (summary.caret as DefaultCaret).updatePolicy)
            assertEquals(0, summary.caretPosition)

            val content =
                JPanel(null).apply {
                    preferredSize = Dimension(400, 2400)
                    add(summary.apply { setBounds(0, 2000, 200, preferredSize.height) })
                }
            val scroll =
                JScrollPane(content).apply {
                    setSize(400, 300)
                    doLayout()
                    viewport.doLayout()
                    viewport.viewPosition = Point(0, 0)
                }
            var changeEvents = 0
            scroll.viewport.addChangeListener { changeEvents++ }

            UIUtil.dispatchAllInvocationEvents()

            assertEquals(Point(0, 0), scroll.viewport.viewPosition)
            assertEquals(0, changeEvents)
        }

    @Test
    fun testStickyCardHeadersSkipsRedundantTopUpdatesAndUpdatesWhenTopChanges() {
        val headers = StickyCardHeaders()
        val heading = JLabel("Topic").apply { setBounds(0, 4, 200, 24) }
        val card =
            JPanel(null).apply {
                border = EmptyBorder(4, 0, 4, 0)
                setBounds(0, 100, 200, 300)
                add(heading)
            }
        headers.add(card, heading)

        headers.update(150)
        assertEquals(50, heading.y)

        // Same top short-circuits without touching headings again.
        heading.setLocation(0, 12)
        headers.update(150)
        assertEquals(12, heading.y)

        headers.update(180)
        assertEquals(80, heading.y)
    }

    @Test
    fun testTopicsCanvasCardUpdateDoesNotComputeLazyReadingWhenTracingInactive() {
        val files =
            listOf("src/a.kt", "src/b.kt").map {
                ReviewFile(it, "/repo/$it", null, "modified", "@@ -1 +1 @@\n-old\n+new\n", "1")
            }
        val summaries = ReviewSummaries(buildSummaryTree(files))
        val topics = ReviewTopics(files).assign(files.first().path, "Product>Storage")
        val card = TopicsCard(topics, summaries, canRun = true)
        val builder =
            TopicsCanvasCard(
                ReviewVocabulary.DIFF,
                ReviewedFiles(),
                SourceCanvasActions(),
                SummaryCanvasActions(),
                TopicCanvasActions(),
                TopicsCanvasActions({}, {}, {}, { _, _ -> }, { _, _ -> }, {}),
            )
        try {
            builder.update(card)
            val delegate =
                TopicsCard::class.java
                    .getDeclaredField("reading\$delegate")
                    .apply { isAccessible = true }
                    .get(card) as Lazy<*>
            assertFalse("TopicsCard.reading should stay lazy when tracing is inactive", delegate.isInitialized())
        } finally {
            builder.dispose()
        }
    }

    @Test
    fun testNoteCanvasDefersHiddenPagesAndBuildsLatestStateWhenShown() =
        runInEdtAndWait {
            val files =
                listOf("src/a.kt", "src/b.kt").map {
                    ReviewFile(it, "/repo/$it", null, "modified", "@@ -1 +1 @@\n-old\n+new\n", "1")
                }
            val summaries = ReviewSummaries(buildSummaryTree(files))
            val firstCard = TopicsCard(ReviewTopics(files).assign("src/a.kt", "Product>First"), summaries, canRun = true)
            val secondCard =
                TopicsCard(
                    ReviewTopics(files).assign("src/a.kt", "Product>Second").assign("src/b.kt", "Product>Second"),
                    summaries,
                    canRun = true,
                )

            var topicsVisible = false
            var summariesVisible = false
            val canvas =
                NoteCanvas({}, {}).apply {
                    setSize(1200, 800)
                    isPageVisible = { key ->
                        when (key) {
                            CanvasTabKey.Topics -> topicsVisible
                            is CanvasTabKey.SummaryPage -> summariesVisible
                            else -> true
                        }
                    }
                }
            try {
                canvas.showNotes(CanvasState(emptyList(), summaries = SummariesCard(summaries, false, true), topics = firstCard))
                assertTrue(
                    "Hidden Topics card should not build ChangeTopicHierarchyPanel eagerly",
                    descendants(canvas).filterIsInstance<ChangeTopicHierarchyPanel>().isEmpty(),
                )
                assertFalse(
                    "Hidden Summaries card should not build summaries-controls eagerly",
                    descendants(canvas).any { it.name == "summaries-controls" },
                )

                canvas.updateTopics(secondCard)
                assertTrue(
                    "Hidden Topics card should still defer rebuilds on updateTopics",
                    descendants(canvas).filterIsInstance<ChangeTopicHierarchyPanel>().isEmpty(),
                )

                topicsVisible = true
                canvas.selectPage(CanvasTabKey.Topics)
                val topicPanels = descendants(canvas).filterIsInstance<ChangeTopicHierarchyPanel>()
                assertEquals(1, topicPanels.size)
                assertTrue(
                    topicPanels
                        .single()
                        .outline.nodes
                        .any { it.name == "Second" },
                )
                assertFalse(
                    topicPanels
                        .single()
                        .outline.nodes
                        .any { it.name == "First" },
                )

                summariesVisible = true
                canvas.selectPage(CanvasTabKey.Summaries)
                assertEquals(1, descendants(canvas).count { it.name == "summaries-controls" })
            } finally {
                canvas.dispose()
                UIUtil.dispatchAllInvocationEvents()
            }
        }

    private fun descendants(container: Container): List<Component> =
        container.components.flatMap { listOf(it) + ((it as? Container)?.let(::descendants) ?: emptyList()) }
}
