package dev.insight.review.ui

import com.intellij.openapi.ui.Splitter
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.insight.codereview.codeFile
import dev.insight.review.safety.SafetyEvidence
import dev.insight.review.safety.SafetyRun
import dev.insight.review.safety.SafetyScore
import dev.insight.review.safety.SafetySource
import java.awt.Component
import java.awt.Container
import java.awt.event.ActionEvent
import javax.swing.JComponent
import javax.swing.JScrollPane
import javax.swing.KeyStroke

@Suppress("ktlint:standard:function-naming")
class SafetyChecksPageTest : BasePlatformTestCase() {
    private fun scores(vararg values: Pair<IntRange, Double>) =
        SafetyRun(SafetySource.CHECK, scores = values.map { SafetyScore("Deletes files?", "src/A.kt", it.first, it.second) })

    private fun session(run: SafetyRun? = scores(1..2 to 0.9, 3..4 to 0.2)) =
        SafetyFakeSession(project).apply {
            evidence["src/A.kt"] = checkNotNull(SafetyEvidence.of(codeFile("src/A.kt", "one\ntwo\nthree\nfour\n")))
            if (run != null) {
                checkQuestions = listOf("Deletes files?")
                runs[SafetySource.CHECK] = run
            }
        }

    /** The page's editor must be released before the test ends. */
    private fun withPage(
        session: SafetyFakeSession,
        block: (SafetyChecksPage) -> Unit,
    ) {
        val parent = Disposer.newDisposable()
        try {
            block(SafetyChecksPage(session, parent, estimateDelayMs = 0))
        } finally {
            Disposer.dispose(parent)
        }
    }

    private fun await(condition: () -> Boolean) =
        PlatformTestUtil
            .waitWithEventsDispatching("Page did not update", { condition() }, 10)

    fun `test a preview leaves the question list three rows and a wide page sets blocks beside it`() {
        val session = session()
        withPage(session) { page ->
            // Selected before the first layout, when the wrapped title has no width yet.
            page.blockList.selectedIndex = 1
            await { page.previewText != null }
            layOut(page.component, 1100, 700)

            val questions = scrollPaneOf(page.questionList)
            assertTrue(questions.height >= 3 * page.questionList.fixedCellHeight)
            val blocks = scrollPaneOf(page.blockList)
            val preview = previewOf(page)
            assertFalse((blocks.parent as Splitter).orientation)
            assertTrue(blocks.width >= JBUI.scale(200))
            assertTrue(preview.width >= JBUI.scale(200))
            assertTrue(preview.height >= JBUI.scale(120))
        }
    }

    fun `test a narrow page stacks the blocks over the preview`() {
        val session = session()
        withPage(session) { page ->
            page.blockList.selectedIndex = 1
            await { page.previewText != null }
            layOut(page.component, 430, 760)

            val blocks = scrollPaneOf(page.blockList)
            val preview = previewOf(page)
            assertTrue((blocks.parent as Splitter).orientation)
            assertTrue(blocks.height >= JBUI.scale(100))
            assertTrue(preview.height >= JBUI.scale(120))
            assertTrue(preview.width >= JBUI.scale(400))
            assertTrue(scrollPaneOf(page.questionList).height >= 3 * page.questionList.fixedCellHeight)
        }
    }

    private fun previewOf(page: SafetyChecksPage) =
        checkNotNull(UIUtil.uiTraverser(page.component).filter { it.name == "safety-checks-preview" }.first()).parent

    fun `test threshold only calls the setter`() {
        val session = session()
        withPage(session) { page ->
            page.slider.value = 10

            assertEquals(listOf("threshold 0.1"), session.calls)
            assertEquals(2, page.blockList.model.size)
        }
    }

    fun `test questions that differ from the results are noted`() =
        withPage(session()) { page ->
            assertFalse(page.differs.isVisible)
            page.questions.text = "Deletes files?\nLogs secrets?"
            assertTrue(page.differs.isVisible)
        }

    fun `test unavailable checks disable run but allow editing`() {
        val session = session(null).apply { checksUnavailable = "set a Decisions model" }
        withPage(session) { page ->
            page.questions.text = "Is it bad?"

            assertFalse(page.runButton.isEnabled)
            assertTrue(page.questions.isEditable)
            assertEquals("Checks cannot run yet: set a Decisions model", page.unavailable.text)
        }
    }

    fun `test run sends the typed questions after the estimate`() {
        val session = session(null)
        withPage(session) { page ->
            page.questions.text = " Is it bad? \n\nIs it bad?"
            await { page.estimateLabel.text == "About 5 requests" }
            page.runButton.doClick()

            assertEquals(listOf("runChecks [Is it bad?]"), session.calls)
        }
    }

    fun `test the selected block stays while results arrive`() {
        val session = session()
        withPage(session) { page ->
            page.blockList.selectedIndex = 1
            await { page.previewText == "three\nfour" }

            session.runs[SafetySource.CHECK] = scores(1..2 to 0.9, 3..4 to 0.2, 2..2 to 0.95)
            session.fireChanged()

            assertEquals(3..4, page.blockList.selectedValue.rows)
            assertEquals("three\nfour", page.previewText)
        }
    }

    fun `test enter opens a block below the threshold`() {
        val session = session()
        withPage(session) { page ->
            page.blockList.selectedIndex = 1
            val key = page.blockList.inputMap[KeyStroke.getKeyStroke("ENTER")]
            page.blockList.actionMap[key].actionPerformed(ActionEvent(page.blockList, 0, ""))
            await { session.calls.isNotEmpty() }

            assertEquals(listOf("open src/A.kt:3-4"), session.calls)
        }
    }

    fun `test no answers are never called safe`() {
        val session = session(SafetyRun(SafetySource.CHECK, cancelled = true))
        withPage(session) { page ->
            assertEquals("Not everything was asked: the run was stopped.", page.notAskedLabel.text)
            assertTrue(
                page.blockList.emptyText.text
                    .contains("does not mean"),
            )
        }
    }
}

/** Lays out a component that is not on screen, parents before children. */
internal fun layOut(
    component: Component,
    width: Int,
    height: Int,
) {
    fun layOut(component: Component) {
        if (component !is Container) return
        component.doLayout()
        component.components.forEach(::layOut)
    }
    component.setSize(width, height)
    // Twice: wrapped texts know their height only once they have a width.
    repeat(2) { layOut(component) }
}

internal fun scrollPaneOf(view: JComponent): JScrollPane = view.parent.parent as JScrollPane
