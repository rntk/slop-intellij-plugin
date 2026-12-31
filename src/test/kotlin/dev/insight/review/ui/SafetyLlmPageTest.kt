package dev.insight.review.ui

import com.intellij.openapi.ui.TestDialogManager
import com.intellij.openapi.ui.TestInputDialog
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.ui.components.JBTextArea
import dev.insight.codereview.codeFile
import dev.insight.review.safety.SafetyCoverage
import dev.insight.review.safety.SafetyEvidence
import dev.insight.review.safety.SafetyProblem
import dev.insight.review.safety.SafetyRun
import dev.insight.review.safety.SafetySource
import dev.insight.review.safety.checks.SafetyPresetKind
import dev.insight.review.safety.checks.SafetyPresetSettings
import dev.insight.review.safety.checks.SafetyPresets
import dev.insight.review.safety.llm.SafetyContextRead
import dev.insight.review.safety.llm.SafetyReadKind
import dev.insight.testing.descendants
import dev.insight.ui.firstItem
import javax.swing.AbstractButton
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.JPopupMenu
import javax.swing.JTextArea

@Suppress("ktlint:standard:function-naming")
class SafetyLlmPageTest : BasePlatformTestCase() {
    private lateinit var session: SafetyFakeSession
    private lateinit var page: SafetyLlmPage

    private fun open() {
        session = SafetyFakeSession(project)
        page = SafetyLlmPage(session, testRootDisposable)
    }

    private fun waitForUpdate(done: () -> Boolean) = PlatformTestUtil.waitWithEventsDispatching("The page should update", done, 10)

    private fun named(name: String) = descendants(page.component).first { it.name == name } as JComponent

    private fun paths() = (0 until page.table.rowCount).map { page.table.getValueAt(it, 0) }

    private fun source(
        path: String,
        lines: Int,
    ) {
        session.evidence[path] = checkNotNull(SafetyEvidence.of(codeFile(path, (1..lines).joinToString("\n") { "line $it" })))
    }

    private fun showRun() {
        source("full.kt", 4)
        source("gap.kt", 6)
        session.runs[SafetySource.LLM] =
            SafetyRun(
                SafetySource.LLM,
                coverage =
                    listOf(
                        SafetyCoverage("full.kt", 4, listOf(1..4)),
                        SafetyCoverage("gap.kt", 6, listOf(1..3), partial = listOf(4..4), missing = listOf(5..6)),
                    ),
                problems = listOf(SafetyProblem("Not scanned: no text", "logo.png")),
            )
        session.fireChanged()
        waitForUpdate { page.table.rowCount == 3 }
    }

    fun `test coverage is marked for the selected file`() {
        open()
        showRun()
        assertEquals(listOf("logo.png", "gap.kt", "full.kt"), paths())
        page.table.setRowSelectionInterval(1, 1)
        waitForUpdate {
            page.evidenceView.editor
                ?.document
                ?.lineCount == 6
        }
        assertEquals(listOf(1..3), page.evidenceView.marked(SafetyRowMark.SENT))
        assertEquals(listOf(4..4), page.evidenceView.marked(SafetyRowMark.PARTLY))
        assertEquals(listOf(5..6), page.evidenceView.marked(SafetyRowMark.NOT_SENT))
        assertEquals(
            3,
            page.evidenceView.editor!!
                .markupModel.allHighlighters.size,
        )
        assertTrue(named("safety-scan-legend").isVisible)
        assertEquals(
            "1 of 3 files sent in full; 1 file has rows the model never saw; 1 file was skipped.",
            (named("safety-scan-summary") as JTextArea).text,
        )
    }

    fun `test rows of a changed file are not marked`() {
        open()
        showRun()
        source("gap.kt", 9)
        page.table.setRowSelectionInterval(1, 1)
        waitForUpdate {
            page.evidenceView.editor
                ?.document
                ?.lineCount == 9
        }
        assertTrue(page.evidenceView.marked(SafetyRowMark.SENT).isEmpty())
        assertFalse(named("safety-scan-legend").isVisible)
    }

    fun `test an update keeps the selected file and the gaps filter hides complete files`() {
        open()
        showRun()
        page.table.setRowSelectionInterval(2, 2)
        val run = session.runs.getValue(SafetySource.LLM)
        session.runs[SafetySource.LLM] = run.copy(coverage = run.coverage + SafetyCoverage("a.kt", 2, emptyList(), missing = listOf(1..2)))
        session.fireChanged()
        waitForUpdate { page.table.rowCount == 4 }
        assertEquals("full.kt", page.table.getValueAt(page.table.selectedRow, 0))
        page.gapsOnlyBox.doClick()
        assertFalse("full.kt" in paths())
    }

    fun `test files are scanned again by selection or by gaps`() {
        open()
        showRun()
        page.focusArea.text = " races "
        page.table.setRowSelectionInterval(1, 2)
        page.rescanButton.doClick()
        page.rescanGapsButton.doClick()
        page.runButton.doClick()
        assertEquals(listOf("runScan 'races' [gap.kt, full.kt]", "runScan 'races' [gap.kt]", "runScan 'races' null"), session.calls)
    }

    fun `test the run button shows the estimate and stops a run`() {
        open()
        waitForUpdate { page.runButton.text == "Run scan (about 3 requests)" }
        assertSame(page.focusArea, page.component.firstItem())
        session.progress[SafetySource.LLM] = SafetyProgress(running = true, unit = "requests", done = 1, total = 3)
        session.fireChanged()
        waitForUpdate { page.runButton.text == "Stop" }
        assertFalse(page.rescanButton.isEnabled)
        page.runButton.doClick()
        assertEquals(listOf("stop LLM"), session.calls)
    }

    fun `test extra context is listed apart from coverage`() {
        open()
        assertFalse(named("safety-scan-reads-panel").isVisible)
        session.contextReads = listOf(SafetyContextRead("src/B.kt", SafetyReadKind.PROJECT, listOf(1..2)))
        showRun()
        waitForUpdate { named("safety-scan-reads-panel").isVisible }
        assertTrue("does not count as coverage" in (named("safety-scan-reads-title") as JTextArea).text)
        assertFalse("src/B.kt" in paths())
    }

    fun `test paths that look like HTML are shown literally`() {
        open()
        session.runs[SafetySource.LLM] = SafetyRun(SafetySource.LLM, coverage = listOf(SafetyCoverage("<html><b>x", 1, listOf(1..1))))
        session.fireChanged()
        waitForUpdate { page.table.rowCount == 1 }
        val cell = page.table.prepareRenderer(page.table.getCellRenderer(0, 0), 0, 0) as JComponent
        assertNull(cell.getClientProperty("html"))
    }

    fun `test a preset goes in at the caret on lines of its own`() {
        val area = JBTextArea("first\nsecond").apply { caretPosition = 5 }
        val preset = SafetyPresets.BUILT_IN.first { it.kind == SafetyPresetKind.LLM_FOCUS }
        safetyPresetMenu(SafetyPresetKind.LLM_FOCUS, area, JPanel()).item(preset.name).doClick()
        assertEquals("first\n${preset.text}\nsecond", area.text)
        assertEquals("first\n".length + preset.text.length, area.caretPosition)
        area.text = ""
        insertPresetText(area, "x")
        assertEquals("x", area.text)
        area.text = "ab"
        area.caretPosition = 1
        insertPresetText(area, "x")
        assertEquals("a\nx\nb", area.text)
    }

    fun `test a text can be saved as a preset of its kind`() {
        val settings = SafetyPresetSettings.getInstance()
        val area = JBTextArea("Look at <b>locks</b>")
        try {
            TestDialogManager.setTestInputDialog(TestInputDialog { "<html>Mine" })
            safetyPresetMenu(SafetyPresetKind.LLM_FOCUS, area, JPanel()).item("Save as preset…").doClick()
            val saved = settings.presets(SafetyPresetKind.LLM_FOCUS).single { !settings.isBuiltIn(it.id) }
            assertEquals("<html>Mine" to "Look at <b>locks</b>", saved.name to saved.text)
            val menu = safetyPresetMenu(SafetyPresetKind.LLM_FOCUS, area, JPanel())
            assertNull(menu.item("<html>Mine").getClientProperty("html"))
            assertTrue(menu.item("Manage presets…").isEnabled)
            val other = safetyPresetMenu(SafetyPresetKind.CHECKS, area, JPanel())
            assertFalse(other.components.filterIsInstance<AbstractButton>().any { it.text == "<html>Mine" })
        } finally {
            TestDialogManager.setTestInputDialog(TestInputDialog.DEFAULT)
            settings.presets().filterNot { settings.isBuiltIn(it.id) }.forEach { settings.delete(it.id) }
        }
    }

    private fun JPopupMenu.item(text: String) = components.filterIsInstance<AbstractButton>().first { it.text == text }
}
