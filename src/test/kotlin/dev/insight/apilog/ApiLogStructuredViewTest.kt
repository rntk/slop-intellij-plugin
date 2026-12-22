package dev.insight.apilog

import com.google.gson.JsonParser
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBTextArea
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.awt.Component
import java.awt.Container
import java.awt.event.ActionEvent
import java.awt.event.KeyEvent
import javax.swing.JComponent
import javax.swing.JToggleButton
import javax.swing.JViewport
import javax.swing.KeyStroke
import javax.swing.SwingUtilities

class ApiLogStructuredViewTest {
    private val view = ApiLogStructuredView()

    private fun all(root: Component): List<Component> = listOf(root) + (root as? Container)?.components.orEmpty().flatMap(::all)

    private fun toggles() = all(view).filterIsInstance<JToggleButton>()

    private fun show(json: String) = view.show(JsonParser.parseString(json))

    private fun press(
        toggle: JToggleButton,
        key: Int,
    ) {
        val id = toggle.getInputMap(JComponent.WHEN_FOCUSED).get(KeyStroke.getKeyStroke(key, 0))
        toggle.actionMap.get(id).actionPerformed(ActionEvent(toggle, ActionEvent.ACTION_PERFORMED, ""))
    }

    @Test fun `blocks build their children when first unfolded`() {
        show("""{"url":"u","body":{"items":[],"nested":"{\"a\":1}"}}""")
        assertEquals(listOf("u"), all(view).filterIsInstance<JBTextArea>().map { it.text })
        val body = toggles().single()
        assertEquals("▶ body · Object · 2 fields", body.text)

        body.doClick()
        assertEquals("▼ body · Object · 2 fields", body.text)
        assertEquals(
            listOf("▼ body · Object · 2 fields", "▶ items · Array · 0 items", "▶ nested (decoded JSON) · Object · 1 fields"),
            toggles().map { it.text },
        )
        toggles()[1].doClick()
        assertTrue(all(view).filterIsInstance<JBLabel>().any { it.text == "(empty)" })

        body.doClick()
        assertEquals("▶ body · Object · 2 fields", body.text)
        body.doClick()
        assertEquals(3, toggles().size)
    }

    @Test fun `arrow keys and enter fold blocks`() {
        show("""{"body":{"a":1}}""")
        val body = toggles().single()
        press(body, KeyEvent.VK_LEFT)
        assertEquals(false, body.isSelected)
        press(body, KeyEvent.VK_RIGHT)
        press(body, KeyEvent.VK_RIGHT)
        assertTrue(body.isSelected)
        press(body, KeyEvent.VK_LEFT)
        assertEquals(false, body.isSelected)
        press(body, KeyEvent.VK_ENTER)
        assertTrue(body.isSelected)
    }

    @Test fun `home, end and page keys scroll the focused block into view`() {
        show((1..40).joinToString(",", "{", "}") { "\"b$it\":{}" })
        val viewport = all(view).filterIsInstance<JViewport>().single()
        view.setSize(200, 100)
        layout(view)
        val toggles = toggles()

        fun shows(index: Int) =
            viewport.viewRect.intersects(SwingUtilities.convertRectangle(toggles[index].parent, toggles[index].bounds, viewport.view))
        press(toggles.first(), KeyEvent.VK_END)
        assertTrue(shows(39))
        press(toggles.last(), KeyEvent.VK_HOME)
        assertTrue(shows(0))
        press(toggles[10], KeyEvent.VK_DOWN)
        assertTrue(shows(11))
        press(toggles[30], KeyEvent.VK_UP)
        assertTrue(shows(29))
        press(toggles[0], KeyEvent.VK_PAGE_DOWN)
        assertTrue(viewport.viewPosition.y > 0)
        press(toggles[39], KeyEvent.VK_PAGE_DOWN)
        assertTrue(shows(39))
        press(toggles[0], KeyEvent.VK_PAGE_UP)
        assertTrue(shows(0))
    }

    private fun layout(component: Component) {
        if (component is Container) {
            component.doLayout()
            component.components.forEach(::layout)
        }
    }

    @Test fun `showing nothing clears the view`() {
        show("""{"body":{}}""")
        view.show(null)
        assertTrue(toggles().isEmpty())
    }
}
