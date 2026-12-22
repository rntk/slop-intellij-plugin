package dev.insight.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.awt.Dimension
import java.awt.event.FocusEvent
import java.awt.event.InputEvent
import java.awt.event.MouseEvent
import javax.swing.BorderFactory
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JPanel

class FocusRingAndSplitterTest {
    private fun focus(
        component: JComponent,
        gained: Boolean,
    ) {
        val event = FocusEvent(component, if (gained) FocusEvent.FOCUS_GAINED else FocusEvent.FOCUS_LOST)
        component.focusListeners.forEach { if (gained) it.focusGained(event) else it.focusLost(event) }
    }

    @Test fun `the focus ring wraps the border only while focused and keeps its insets`() {
        val original = BorderFactory.createEmptyBorder(1, 2, 3, 4)
        val label = JLabel("x").apply { border = original }.showFocusRing()
        focus(label, false)
        assertSame(original, label.border)
        focus(label, true)
        focus(label, true)
        val ring = label.border as FocusRingBorder
        assertEquals(original.getBorderInsets(label), ring.getBorderInsets(label))
        assertFalse(ring.isBorderOpaque)
        focus(label, false)
        assertSame(original, label.border)
    }

    @Test fun `a focus ring over no border has no insets`() {
        val ring = FocusRingBorder(null)
        val insets = ring.getBorderInsets(JLabel())
        assertEquals(listOf(0, 0, 0, 0), listOf(insets.top, insets.left, insets.bottom, insets.right))
        assertFalse(ring.isBorderOpaque)
    }

    @Test fun `a canvas has its own accessible name and description`() {
        val canvas = AccessibleCanvas().accessibleAs("Chart", "Two series")
        assertEquals("Chart", canvas.accessibleContext.accessibleName)
        assertEquals("Two series", canvas.accessibleContext.accessibleDescription)
    }

    private fun box(
        preferred: Int,
        minimum: Int,
        height: Int = 10,
    ) = JPanel().apply {
        preferredSize = Dimension(preferred, height)
        minimumSize = Dimension(minimum, height)
    }

    @Test fun `dragging the divider resizes the first component within both minimum widths`() {
        val sizes = mutableListOf<Int>()
        val first = box(100, 40)
        val second = box(100, 60)
        val splitter = FirstSizeSplitter(first, second, 100, onFirstSizeChanged = { sizes += it })
        splitter.dividerWidth = 10
        splitter.setSize(300, 50)
        splitter.doLayout()
        val divider = splitter.components.first { it.name == "first-size-splitter-divider" }

        fun drag(
            type: Int,
            x: Int,
        ) = divider.dispatchEvent(MouseEvent(divider, type, 0, InputEvent.BUTTON1_DOWN_MASK, x, 5, 1, false, MouseEvent.BUTTON1))
        drag(MouseEvent.MOUSE_PRESSED, 5)
        drag(MouseEvent.MOUSE_DRAGGED, 35)
        assertEquals(listOf(130), sizes)
        drag(MouseEvent.MOUSE_DRAGGED, 1000)
        assertEquals(230, splitter.firstSize)
        drag(MouseEvent.MOUSE_DRAGGED, -1000)
        assertEquals(40, splitter.firstSize)
        splitter.doLayout()
        assertEquals(40, first.width)
        assertEquals(250, second.width)
    }

    @Test fun `preferred and minimum sizes add up both components and the divider`() {
        val splitter = FirstSizeSplitter(box(100, 40, 20), box(80, 60, 30), 120)
        splitter.dividerWidth = 10
        assertEquals(Dimension(210, 30), splitter.preferredSize)
        assertEquals(Dimension(110, 30), splitter.minimumSize)
        splitter.preferredSize = Dimension(1, 2)
        splitter.minimumSize = Dimension(3, 4)
        assertEquals(Dimension(1, 2), splitter.preferredSize)
        assertEquals(Dimension(3, 4), splitter.minimumSize)
        assertTrue(splitter.componentCount == 3)
    }
}
