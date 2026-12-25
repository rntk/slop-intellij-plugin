package dev.insight.diff

import dev.insight.model.ReviewFile
import dev.insight.review.WallLine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.awt.Cursor
import java.awt.event.ActionEvent
import java.awt.event.InputEvent
import java.awt.event.KeyEvent
import java.awt.event.MouseEvent
import javax.swing.JComponent
import javax.swing.KeyStroke

class SummaryDiffBlockViewTest {
    private fun file(lines: Int) =
        ReviewFile("src/a.kt", "/src/a.kt", null, "modified", "@@ -0,0 +1,$lines @@\n" + (1..lines).joinToString("") { "+l$it\n" }, "1")

    private val opened = mutableListOf<WallLine?>()

    private fun view(lines: Int) =
        SummaryDiffBlockView(file(lines), 1.0, onDoubleClickLine = { _, line -> opened += line }).apply { setSize(preferredSize) }

    private fun SummaryDiffBlockView.rowY(row: Int): Int = (0 until height).first { lineAt(it) == block.lines[row] } + 1

    private fun SummaryDiffBlockView.footerY(): Int = (0 until height).first(::isFooterAt) + 1

    private fun SummaryDiffBlockView.mouse(
        id: Int,
        y: Int,
        clicks: Int = 1,
        button: Int = MouseEvent.BUTTON1,
    ) = dispatchEvent(MouseEvent(this, id, 0, 0, 5, y, clicks, false, button))

    private fun SummaryDiffBlockView.press(stroke: KeyStroke) {
        actionMap.get(getInputMap(JComponent.WHEN_FOCUSED).get(stroke)).actionPerformed(ActionEvent(this, ActionEvent.ACTION_PERFORMED, ""))
    }

    @Test
    fun `double-clicking a row or pressing Enter opens the diff there`() {
        val view = view(3)
        view.mouse(MouseEvent.MOUSE_CLICKED, view.rowY(2), clicks = 2)
        view.mouse(MouseEvent.MOUSE_CLICKED, view.rowY(2), clicks = 2, button = MouseEvent.BUTTON3)
        view.press(KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, 0))
        assertEquals(listOf(view.block.lines[2], null), opened)
        assertNull(view.lineAt(0))
        assertFalse(view.canLoadMore())
        assertFalse(view.loadMoreLines())
    }

    @Test
    fun `the footer of a long diff shows a hand and loads the rest on click`() {
        val view = view(2500)
        assertTrue(view.canLoadMore())
        val shown = view.block.lines.size
        assertTrue(view.accessibleContext.accessibleDescription.contains("more hidden"))
        val footer = view.footerY()

        view.mouse(MouseEvent.MOUSE_MOVED, footer)
        assertEquals(Cursor.HAND_CURSOR, view.cursor.type)
        view.mouse(MouseEvent.MOUSE_EXITED, footer)
        assertEquals(Cursor.DEFAULT_CURSOR, view.cursor.type)

        view.mouse(MouseEvent.MOUSE_CLICKED, footer)
        assertTrue(view.block.lines.size > shown)
        assertTrue(opened.isEmpty())
    }

    @Test
    fun `keys load the hidden lines`() {
        for (stroke in listOf(
            KeyStroke.getKeyStroke('l'),
            KeyStroke.getKeyStroke('L'),
            KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, InputEvent.SHIFT_DOWN_MASK),
        )) {
            val view = view(2500)
            val shown = view.block.lines.size
            view.press(stroke)
            assertTrue("$stroke", view.block.lines.size > shown)
        }
    }
}
