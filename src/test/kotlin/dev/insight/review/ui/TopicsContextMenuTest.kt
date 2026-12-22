package dev.insight.review.ui

import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.insight.codereview.codeFile
import dev.insight.review.ReviewSource
import dev.insight.review.ReviewSummaries
import dev.insight.review.ReviewTopics
import dev.insight.review.ReviewVocabulary
import dev.insight.review.buildSummaryTree
import dev.insight.testing.descendants
import java.awt.Point
import java.util.concurrent.atomic.AtomicBoolean
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JMenuItem
import javax.swing.JPopupMenu

@Suppress("ktlint:standard:function-naming")
class TopicsContextMenuTest : BasePlatformTestCase() {
    fun `test NoteCanvas Topics view installs Context menu across Hierarchy Document and Radar modes`() {
        val files = listOf(codeFile("src/demo/Alpha.kt", SOURCE), codeFile("src/demo/Beta.kt", SOURCE))
        val topics = ReviewTopics(files, mapOf("src/demo/Alpha.kt" to "Errors > Catch", "src/demo/Beta.kt" to "Errors > Catch"))
        val canvas =
            NoteCanvas(
                {},
                {},
                project = project,
                vocabulary = ReviewVocabulary.CODE,
                summaryActions = SummaryCanvasActions(openOnCanvas = {}),
            ).apply { setSize(1200, 800) }
        try {
            canvas.showNotes(
                CanvasState(emptyList(), topics = TopicsCard(topics, ReviewSummaries(buildSummaryTree(files)), canRun = true)),
            )
            assertHasContextMenu(descendants(canvas).filterIsInstance<JComponent>().first { it.name?.startsWith("topic:0:") == true })
            assertHasContextMenu(descendants(canvas).filterIsInstance<JComponent>().first { it.name?.startsWith("file:") == true })

            selectTopicsMode(descendants(canvas), "Document")
            assertDocumentContextMenus(descendants(canvas).filterIsInstance<ChangeTopicsPanel>().single())

            selectTopicsMode(descendants(canvas), "Radar")
            val radar = descendants(canvas).filterIsInstance<RadarChartPanel>().single()
            radar.setSize(520, 520)
            val radarMenu = radar.contextMenuAt(Point(radar.width / 2, radar.height / 4))
            assertNotNull(radarMenu)
            assertTrue(radarMenu!!.components.filterIsInstance<JMenuItem>().any { it.name == "summary-action:Context" })
        } finally {
            Disposer.dispose(canvas)
        }
    }

    fun `test Context action prepares scopes after it moves into the displayed menu`() {
        val captured = codeFile("src/demo/Alpha.kt", SOURCE)
        val prepared = AtomicBoolean()
        val source =
            object : ReviewSource by captured {
                override val text: String?
                    get() = captured.text.also { prepared.set(true) }
            }
        val owner = JLabel("Topic")
        installSummaryEntryMenu(owner) {
            JPopupMenu().apply {
                addSummaryContextItem(this, project, fileContextNode(source), listOf(source))
            }
        }
        val displayed = owner.componentPopupMenu
        displayed.invoker = owner
        (displayed.getComponent(0) as JMenuItem).doClick(0)
        PlatformTestUtil.waitWithEventsDispatching("Context should prepare scopes from the displayed menu", {
            prepared.get()
        }, 5)
    }

    private companion object {
        const val SOURCE = "fun alpha(x: String?) {\n    requireNotNull(x)\n}\n"
    }
}
