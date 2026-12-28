package dev.insight.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.awt.Component
import java.awt.Dimension
import javax.swing.ButtonGroup
import javax.swing.JButton
import javax.swing.JComboBox
import javax.swing.JList
import javax.swing.JPanel
import javax.swing.JRadioButton
import javax.swing.JScrollPane
import javax.swing.JTextArea
import javax.swing.JTextField

class ReadingOrderFocusTest {
    private val policy = ReadingOrderFocusPolicy()

    private fun page(vararg parts: Component) = JPanel().apply { parts.forEach(::add) }

    @Test
    fun testRadioGroupIsOneStopFollowedByWhatItsButtonsShow() {
        val radios = List(3) { JRadioButton() }
        ButtonGroup().apply { radios.forEach(::add) }
        radios[1].isSelected = true
        val field = JTextField()
        val button = JButton()
        val page = page(radios[0], page(radios[1], page(field)), radios[2], button)
        assertSame(radios[1], policy.getDefaultComponent(page))
        // The look and feel may leave the group from any of its buttons.
        radios.forEach {
            assertSame(field, policy.getComponentAfter(page, it))
            assertSame(button, policy.getComponentBefore(page, it))
        }
        assertSame(button, policy.getComponentAfter(page, field))
        assertSame(radios[1], policy.getComponentBefore(page, field))
        assertSame(radios[1], policy.getComponentAfter(page, button))
    }

    @Test
    fun testEditableComboBoxIsOneStopAtItsText() {
        val combos = List(2) { JComboBox(arrayOf("HEAD")).apply { isEditable = true } }
        val texts = combos.map { it.editor.editorComponent }
        val page = page(*combos.toTypedArray())
        assertSame(texts[1], policy.getComponentAfter(page, texts[0]))
        assertSame(texts[1], policy.getComponentAfter(page, combos[0]))
        assertSame(texts[0], policy.getComponentBefore(page, texts[1]))
    }

    @Test
    fun testControlsThatCannotBeUsedArePassedOver() {
        val first = JButton()
        val disabled = JButton().apply { isEnabled = false }
        val hidden = page(JButton()).apply { isVisible = false }
        val last = JButton()
        val page = page(first, disabled, hidden, JTextArea().apply { isEditable = false }, JScrollPane(JList<String>()), last)
        assertSame(last, policy.getComponentAfter(page, first))
        assertSame("A control disabled by its own action keeps its place", last, policy.getComponentAfter(page, disabled))
        assertSame(first, policy.getComponentBefore(page, hidden.getComponent(0)))
        assertNull(policy.getComponentAfter(page(disabled), disabled))
    }

    @Test
    fun testRevealScrollsToTheControl() {
        val target = JButton().apply { setBounds(0, 900, 50, 20) }
        val content =
            JPanel(null).apply {
                preferredSize = Dimension(100, 1000)
                add(target)
            }
        val pane = JScrollPane(content).apply { setSize(120, 200) }
        pane.doLayout()
        pane.viewport.doLayout()
        assertEquals(0, pane.viewport.viewPosition.y)
        RevealFocusOnTab(pane).reveal(target)
        assertTrue(pane.viewport.viewRect.contains(target.bounds))
    }
}
