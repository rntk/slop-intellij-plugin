package dev.insight.codereview

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBScrollPane
import com.intellij.util.ui.UIUtil
import dev.insight.model.SkipReason
import dev.insight.model.SkippedFile
import javax.swing.JButton

@Suppress("ktlint:standard:function-naming")
class SkippedFilesPanelTest : BasePlatformTestCase() {
    private fun newPanel() = SkippedFilesPanel(project, destinations = { emptyMap() })

    private fun SkippedFilesPanel.toggleButton() = components.filterIsInstance<JButton>().single()

    private fun SkippedFilesPanel.scrollPane() = components.filterIsInstance<JBScrollPane>().single()

    private fun SkippedFilesPanel.rowCount() =
        UIUtil
            .findComponentsOfType(this, JBList::class.java)
            .single()
            .model
            .size

    fun `test count and rows follow the files last shown`() {
        val panel = newPanel()
        panel.show(listOf(SkippedFile("src/A.kt", SkipReason.BINARY), SkippedFile("src/B.kt", SkipReason.TOO_LARGE)))
        assertTrue(panel.isVisible)
        assertEquals("Skipped · 2", panel.toggleButton().text)
        assertEquals(2, panel.rowCount())
        assertFalse(panel.scrollPane().isVisible)

        panel.toggleButton().doClick()
        assertTrue(panel.scrollPane().isVisible)
        assertEquals("Skipped · 2", panel.toggleButton().text)
        assertEquals(2, panel.rowCount())

        panel.show(
            listOf(
                SkippedFile("src/C.kt", SkipReason.MINIFIED),
                SkippedFile("src/D.kt", SkipReason.GENERATED),
                SkippedFile("src/E.kt", SkipReason.UNREADABLE),
            ),
        )
        assertTrue(panel.isVisible)
        assertEquals("Skipped · 3", panel.toggleButton().text)
        assertEquals(3, panel.rowCount())
    }

    fun `test panel hides when no files are shown`() {
        val panel = newPanel()
        panel.show(listOf(SkippedFile("src/A.kt", SkipReason.BINARY)))
        assertTrue(panel.isVisible)

        panel.show(emptyList())
        assertFalse(panel.isVisible)
        assertEquals("Skipped · 0", panel.toggleButton().text)
        assertEquals(0, panel.rowCount())
    }
}
