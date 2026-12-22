package dev.insight.canvas

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import java.awt.Dimension
import java.awt.event.ActionEvent
import java.awt.event.KeyEvent
import java.awt.event.MouseEvent
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.KeyStroke

class CanvasSwingTest {
    @Test
    fun `a clickable label runs on left clicks and on Enter or Space, not on other buttons`() {
        val clicks = mutableListOf<Pair<Int, Int>>()
        val label =
            JLabel("Open")
                .apply {
                    toolTipText = "Open the card"
                    setSize(40, 20)
                }.onLeftClick { clicks += it.x to it.y }

        fun click(button: Int) = label.dispatchEvent(MouseEvent(label, MouseEvent.MOUSE_CLICKED, 0, 0, 3, 4, 1, false, button))
        click(MouseEvent.BUTTON3)
        click(MouseEvent.BUTTON1)
        for (key in listOf(KeyEvent.VK_ENTER, KeyEvent.VK_SPACE)) {
            val name = label.getInputMap(JComponent.WHEN_FOCUSED).get(KeyStroke.getKeyStroke(key, 0))
            assertNotNull(name)
            label.actionMap.get(name).actionPerformed(ActionEvent(label, ActionEvent.ACTION_PERFORMED, ""))
        }

        assertEquals(listOf(3 to 4, 20 to 10, 20 to 10), clicks)
    }

    @Test
    fun `a stack needs at least its preferred size, hidden children aside`() {
        val panel = JPanel(StackLayout { 5 })
        for (height in listOf(10, 20, 30)) {
            panel.add(JPanel().apply { preferredSize = Dimension(height * 2, height) })
        }
        panel.components[1].isVisible = false
        assertEquals(Dimension(60, 45), panel.layout.minimumLayoutSize(panel))
    }
}
