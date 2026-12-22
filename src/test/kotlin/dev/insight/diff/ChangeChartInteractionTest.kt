package dev.insight.diff

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.awt.Cursor
import java.awt.Point
import java.awt.Rectangle
import java.awt.event.ActionEvent
import java.awt.event.KeyEvent
import java.awt.event.MouseEvent
import javax.swing.JComponent
import javax.swing.KeyStroke

/** Pointer, tooltip and keyboard behaviour of the changed-word charts. */
class ChangeChartInteractionTest {
    private val paths = (1..12).map { "src/<$it>.kt".padStart(12) }.toSet()
    private val word = WordChange("a<b", removed = 2, added = 3, paths = paths)
    private val changes = WordChanges(listOf(word), 2, 3, ChangedLineCounts(deleted = 4, added = 5))

    private fun mouse(
        chart: JComponent,
        id: Int,
        at: Point,
        button: Int = MouseEvent.BUTTON1,
    ) = MouseEvent(chart, id, 0, 0, at.x, at.y, 1, false, button)

    private fun center(bounds: Rectangle) = Point(bounds.centerX.toInt(), bounds.centerY.toInt())

    private fun press(
        chart: JComponent,
        key: Int,
    ) {
        val name = chart.getInputMap(JComponent.WHEN_FOCUSED).get(KeyStroke.getKeyStroke(key, 0))
        chart.actionMap.get(name).actionPerformed(ActionEvent(chart, ActionEvent.ACTION_PERFORMED, ""))
    }

    private fun checkWord(
        chart: JComponent,
        bounds: Rectangle,
        opened: List<WordChange>,
    ) {
        val on = center(bounds)
        val tooltip = chart.getToolTipText(mouse(chart, MouseEvent.MOUSE_MOVED, on))
        assertTrue(tooltip, tooltip.startsWith("<html><b>a&lt;b</b> · −2 removed · +3 added<br>"))
        assertTrue(tooltip, "&lt;1&gt;.kt" in tooltip)
        assertTrue(tooltip, tooltip.endsWith("<br>… 2 more</html>"))

        chart.dispatchEvent(mouse(chart, MouseEvent.MOUSE_MOVED, on))
        assertEquals(Cursor.HAND_CURSOR, chart.cursor.type)
        chart.dispatchEvent(mouse(chart, MouseEvent.MOUSE_MOVED, Point(-5, -5)))
        assertEquals(Cursor.DEFAULT_CURSOR, chart.cursor.type)

        chart.dispatchEvent(mouse(chart, MouseEvent.MOUSE_CLICKED, on, MouseEvent.BUTTON3))
        chart.dispatchEvent(mouse(chart, MouseEvent.MOUSE_CLICKED, Point(-5, -5)))
        assertTrue(opened.isEmpty())
        chart.dispatchEvent(mouse(chart, MouseEvent.MOUSE_CLICKED, on))
        assertEquals(listOf(word), opened)
    }

    @Test
    fun `the word chart describes, opens and announces its words`() {
        val opened = mutableListOf<WordChange>()
        val chart = WordChangeChart(changes, 600, 400) { opened += it }.apply { setSize(preferredSize) }
        checkWord(chart, chart.placedWords().getValue("a<b"), opened)
        assertNull(chart.getToolTipText(mouse(chart, MouseEvent.MOUSE_MOVED, Point(-5, -5))))

        press(chart, KeyEvent.VK_END)
        assertTrue(chart.accessibleContext.accessibleDescription.startsWith("a<b, 2 removed, 3 added, 1 of 1."))
        press(chart, KeyEvent.VK_ENTER)
        assertEquals(listOf(word, word), opened)
    }

    @Test
    fun `the overview chart visits its words and then the line counts`() {
        val opened = mutableListOf<WordChange>()
        val chart = DiffOverviewChart(changes, 1000, 600, open = { opened += it }).apply { setSize(preferredSize) }
        checkWord(chart, chart.placedWords().first().bounds, opened)

        press(chart, KeyEvent.VK_HOME)
        assertTrue(chart.accessibleContext.accessibleDescription.startsWith("a<b, 2 removed, 3 added, 1 of 3."))
        press(chart, KeyEvent.VK_END)
        assertTrue(chart.accessibleContext.accessibleDescription.startsWith("line counts, 3 of 3."))
        // The line counts open nothing.
        press(chart, KeyEvent.VK_ENTER)
        assertEquals(1, opened.size)
    }
}
