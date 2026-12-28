package dev.insight.canvas

import com.intellij.ui.components.ActionLink
import dev.insight.testing.descendants
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JLabel

/** The controls and the trail that float over the canvas. */
class CanvasFloatingBarsTest {
    private val model = CanvasSessionModel(CanvasSession.new("src/A.kt", "A.kt"))

    @Test
    fun `loading more is offered while cards remain, and not twice at once`() {
        val controls = controls()
        val button = descendants(controls).filterIsInstance<JButton>().single { it.name == "canvas-load-more" }
        assertFalse(button.isVisible)

        controls.showLoadMore(loaded = 3, remaining = 12, loading = false)
        assertTrue(button.isVisible && button.isEnabled)
        assertEquals("Load more (3 / 15)", button.text)
        assertEquals("Load the next 10 of 12 remaining cards", button.toolTipText)

        controls.showLoadMore(loaded = 3, remaining = 10, loading = true)
        assertFalse(button.isEnabled)
        assertEquals("Loading…", button.text)
        assertEquals("Load the remaining 10 cards", button.toolTipText)

        controls.showLoadMore(loaded = 13, remaining = 0, loading = false)
        assertFalse(button.isVisible)
    }

    @Test
    fun `the status line shows only while it says something`() {
        val controls = controls()
        val status = descendants(controls).filterIsInstance<JLabel>().single { it.name == "canvas-status" }
        controls.showStatus("Reading…")
        assertTrue(status.isVisible)
        assertEquals("Reading…", status.text)
        controls.showStatus("")
        assertFalse(status.isVisible)
    }

    @Test
    fun `crumbs name the open cards of the trail`() {
        val card = model.open(CANVAS_ROOT, CardKind.SELECTION, CardAnchor(0, 1, 0), "src/A.kt", 0, "x")
        val crumbs = canvasCrumbs(model, listOf(CANVAS_ROOT, card.id, "closed"), "src/A.kt")
        assertEquals(
            listOf(
                CanvasCrumb(CANVAS_ROOT, "A.kt", "Move to src/A.kt"),
                CanvasCrumb(card.id, card.title, "Move to ${describe(card)}"),
            ),
            crumbs,
        )
    }

    @Test
    fun `a crumb leads to its card and the context button to the last one's context`() {
        val followed = mutableListOf<String>()
        val trail = CanvasTrailBar({ followed += "card $it" }) { id, _ -> followed += "context $id" }
        val crumbs = listOf(CanvasCrumb("a", "A", "Move to A"), CanvasCrumb("b", "B", "Move to B"))

        trail.show(crumbs, offerContext = true)
        val links = descendants(trail).filterIsInstance<ActionLink>()
        assertEquals(listOf("A", "B"), links.map { it.text })
        links.first().doClick()
        descendants(trail).filterIsInstance<JButton>().single { it.name == "canvas-open-context" }.doClick()
        assertEquals(listOf("card a", "context b"), followed)

        assertTrue("A scroll bar needs more height", trail.heightAt(trail.wantedWidth - 1) > trail.heightAt(trail.wantedWidth))
        trail.show(crumbs, offerContext = false)
        assertTrue(descendants(trail).none { it.name == "canvas-open-context" })
    }

    private fun controls(): CanvasControls {
        val surface = CanvasSurface(model, CanvasSessionPresentation(model, 1), emptyMap(), emptyMap()) {}
        return CanvasControls(CanvasViewport(surface) {}, loadChunk = 10, hasAssistant = false, NoCommands)
    }

    private object NoCommands : CanvasControlCommands {
        override fun toggleAssistant() = Unit

        override fun openSessions() = Unit

        override fun showSessionMenu(anchor: JComponent) = Unit

        override fun findCard() = Unit

        override fun refresh() = Unit

        override fun loadMore() = Unit

        override fun foldAll() = Unit
    }
}
