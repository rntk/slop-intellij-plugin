package dev.insight.canvas

import com.intellij.util.ui.JBUI
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.awt.Rectangle
import java.awt.event.ActionEvent
import javax.swing.JComponent
import javax.swing.KeyStroke

class CanvasKeysTest {
    private class FakeCommands : CanvasCommands {
        val calls = mutableListOf<String>()
        override var active = true
        override var canEscape = false

        override fun navigate(
            dx: Int,
            dy: Int,
            page: Boolean,
            edge: Boolean,
        ) {
            calls += "navigate $dx $dy" + (if (page) " page" else "") + if (edge) " edge" else ""
        }

        override fun escape() {
            calls += "escape"
        }

        override fun step(forward: Boolean) {
            calls += "step $forward"
        }
    }

    private val model = CanvasSessionModel(CanvasSession.new("src/A.kt"))
    private val surface = CanvasSurface(model, CanvasSessionPresentation(model, 1), emptyMap(), emptyMap()) {}
    private val viewport = CanvasViewport(surface) {}
    private val commands = FakeCommands()
    private val keys = CanvasKeys(surface, viewport, commands).also { it.install() }

    private fun action(stroke: String) =
        surface.actionMap.get(surface.getInputMap(JComponent.WHEN_FOCUSED).get(KeyStroke.getKeyStroke(stroke)))

    private fun press(stroke: String): String {
        commands.calls.clear()
        action(stroke).actionPerformed(ActionEvent(surface, ActionEvent.ACTION_PERFORMED, stroke))
        return commands.calls.joinToString()
    }

    @Test
    fun `every stroke runs one command and every name is unique`() {
        val strokes = keys.all.flatMap { it.strokes }
        assertEquals(strokes.size, strokes.toSet().size)
        assertEquals(
            keys.all.size,
            keys.all
                .map { it.name }
                .toSet()
                .size,
        )
    }

    @Test
    fun `arrows scroll by a zoomed step, pages by the view less a step, and Home and End to the edges`() {
        val step = JBUI.scale(72)
        assertEquals("navigate 0 -$step", press("UP"))
        assertEquals("navigate $step 0", press("shift DOWN"))
        assertEquals("A page is at least a step", "navigate 0 $step page", press("SPACE"))
        viewport.component.viewport.bounds = Rectangle(0, 0, 1000, 800)
        assertEquals("navigate 0 ${800 - step} page", press("PAGE_DOWN"))
        assertEquals("navigate ${step - 1000} 0 page", press("shift PAGE_UP"))
        val far = Int.MAX_VALUE / 2
        assertEquals("navigate 0 $far edge", press("END"))
        assertEquals("navigate -$far -$far edge", press("ctrl HOME"))
        surface.zoom = 2.0
        assertEquals("navigate 0 ${step * 2}", press("DOWN"))
    }

    @Test
    fun `zoom keys zoom the view and Tab steps through the cards`() {
        press("typed +")
        assertEquals(CANVAS_ZOOM_STEP, surface.zoom, 1e-9)
        press("ctrl 0")
        assertEquals(1.0, surface.zoom, 1e-9)
        assertEquals("step true", press("TAB"))
        assertEquals("step false", press("shift TAB"))
    }

    @Test
    fun `Escape needs something to leave, and no key works while the canvas is inactive`() {
        assertFalse(action("ESCAPE").isEnabled)
        assertEquals("", press("ESCAPE"))
        commands.canEscape = true
        assertTrue(action("ESCAPE").isEnabled)
        assertEquals("escape", press("ESCAPE"))
        commands.active = false
        assertFalse(action("ESCAPE").isEnabled)
        assertEquals("", press("DOWN"))
    }
}
