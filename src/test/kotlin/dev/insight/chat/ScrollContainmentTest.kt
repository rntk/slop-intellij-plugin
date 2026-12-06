package dev.insight.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.awt.Dimension
import java.awt.event.MouseWheelEvent
import javax.swing.JPanel
import javax.swing.JScrollPane

class ScrollContainmentTest {
    @Test
    fun `target stays at the end instead of passing it`() {
        assertEquals(80, wheelScrollTarget(80, 0, 100, 20, 1.0, 16))
        assertEquals(80, wheelScrollTarget(70, 0, 100, 20, 1.0, 16))
        assertEquals(0, wheelScrollTarget(0, 0, 100, 20, -1.0, 16))
        assertEquals(0, wheelScrollTarget(5, 0, 100, 20, -1.0, 16))
    }

    @Test
    fun `tiny turns still move a pixel`() {
        assertEquals(11, wheelScrollTarget(10, 0, 100, 20, 0.001, 16))
        assertEquals(9, wheelScrollTarget(10, 0, 100, 20, -0.001, 16))
    }

    @Test
    fun `wheel at the end of a pane is consumed and not forwarded`() {
        val parentSaw = mutableListOf<MouseWheelEvent>()
        val parent = JPanel().apply { addMouseWheelListener { parentSaw += it } }
        val view = JPanel().apply { preferredSize = Dimension(100, 400) }
        val pane =
            JScrollPane(view).apply {
                containWheel()
                size = Dimension(100, 100)
            }
        parent.add(pane)
        pane.doLayout()
        pane.viewport.doLayout()
        val bar = pane.verticalScrollBar
        bar.value = bar.maximum - bar.visibleAmount
        assertTrue(bar.maximum - bar.minimum > bar.visibleAmount)
        val event =
            MouseWheelEvent(pane, java.awt.event.MouseEvent.MOUSE_WHEEL, 0L, 0, 5, 5, 0, false, MouseWheelEvent.WHEEL_UNIT_SCROLL, 3, 1)
        pane.dispatchEvent(event)
        assertTrue(event.isConsumed)
        assertTrue(parentSaw.isEmpty())
        assertEquals(bar.maximum - bar.visibleAmount, bar.value)
    }

    @Test
    fun `wheel on an axis that cannot scroll goes to the parent`() {
        val parentSaw = mutableListOf<MouseWheelEvent>()
        val parent = JPanel().apply { addMouseWheelListener { parentSaw += it } }
        val pane =
            JScrollPane(JPanel().apply { preferredSize = Dimension(50, 50) }).apply {
                containWheel()
                size = Dimension(100, 100)
            }
        parent.add(pane)
        pane.doLayout()
        pane.dispatchEvent(
            MouseWheelEvent(pane, java.awt.event.MouseEvent.MOUSE_WHEEL, 0L, 0, 5, 5, 0, false, MouseWheelEvent.WHEEL_UNIT_SCROLL, 3, 1),
        )
        assertFalse(parentSaw.isEmpty())
    }

    @Test
    fun `absorbing window keeps wheels from parts that do not scroll and passes zoom on`() {
        val parentSaw = mutableListOf<MouseWheelEvent>()
        val parent = JPanel().apply { addMouseWheelListener { parentSaw += it } }
        val window = JPanel().apply { absorbWheel() }
        val idle =
            JScrollPane(JPanel().apply { preferredSize = Dimension(50, 50) }).apply {
                containWheel()
                size = Dimension(100, 100)
            }
        window.add(idle)
        parent.add(window)
        idle.doLayout()

        fun wheel(modifiers: Int) =
            MouseWheelEvent(
                idle,
                java.awt.event.MouseEvent.MOUSE_WHEEL,
                0L,
                modifiers,
                5,
                5,
                0,
                false,
                MouseWheelEvent.WHEEL_UNIT_SCROLL,
                3,
                1,
            )
        idle.dispatchEvent(wheel(0))
        assertTrue(parentSaw.isEmpty())
        idle.dispatchEvent(wheel(java.awt.event.InputEvent.CTRL_DOWN_MASK))
        assertEquals(1, parentSaw.size)
    }
}
