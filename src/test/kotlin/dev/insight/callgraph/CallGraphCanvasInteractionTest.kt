package dev.insight.callgraph

import dev.insight.graph.CallGraph
import dev.insight.graph.CallGraphEdge
import dev.insight.graph.CallGraphNode
import dev.insight.graph.FileGraphHighlight
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.awt.Dimension
import java.awt.Point
import java.awt.event.ActionEvent
import java.awt.event.InputEvent
import java.awt.event.MouseEvent
import java.awt.event.MouseWheelEvent
import javax.swing.JViewport
import javax.swing.KeyStroke
import javax.swing.SwingConstants

class CallGraphCanvasInteractionTest {
    private val selections = mutableListOf<Int?>()
    private val opened = mutableListOf<Int>()
    private val canvas = CallGraphCanvas({ selections += it }, { opened += it })

    // A chain wide enough to scroll: 0 -> 1 -> 2 -> 3, plus a second callee of 0.
    private val graph =
        CallGraph(
            List(5) { CallGraphNode(it, "n$it", "pkg", "f.kt:$it", if (it == 4) 1 else it, true) },
            setOf(CallGraphEdge(0, 1), CallGraphEdge(1, 2), CallGraphEdge(2, 3), CallGraphEdge(0, 4)),
            false,
        )

    private fun inViewport(): JViewport {
        val viewport = JViewport()
        viewport.view = canvas
        canvas.show(graph)
        viewport.size = Dimension(300, 40)
        viewport.doLayout()
        canvas.size = canvas.preferredSize
        return viewport
    }

    private fun press(stroke: String) {
        val id = canvas.getInputMap(javax.swing.JComponent.WHEN_FOCUSED).get(KeyStroke.getKeyStroke(stroke))
        assertNotNull("No binding for $stroke", id)
        canvas.actionMap.get(id).actionPerformed(ActionEvent(canvas, ActionEvent.ACTION_PERFORMED, stroke))
    }

    private fun centre(id: Int): Point = canvas.nodeBounds(id)!!.let { Point(it.centerX.toInt(), it.centerY.toInt()) }

    private fun mouse(
        type: Int,
        at: Point,
        clicks: Int = 1,
    ) {
        val button = if (type == MouseEvent.MOUSE_DRAGGED) MouseEvent.NOBUTTON else MouseEvent.BUTTON1
        val mask = InputEvent.BUTTON1_DOWN_MASK
        canvas.dispatchEvent(MouseEvent(canvas, type, 0, mask, at.x, at.y, clicks, false, button))
    }

    private fun click(
        at: Point,
        clicks: Int = 1,
    ) {
        mouse(MouseEvent.MOUSE_PRESSED, at, clicks)
        mouse(MouseEvent.MOUSE_RELEASED, at, clicks)
    }

    @Test fun `clicking selects a node, double clicking opens it and clicking outside clears`() {
        inViewport()
        click(centre(1))
        assertEquals(1, canvas.selected)
        assertTrue(canvas.accessibleContext.accessibleDescription.endsWith("selected n1"))
        click(centre(1), clicks = 2)
        assertEquals(listOf(1), opened)
        click(Point(0, 0))
        assertNull(canvas.selected)
        assertEquals(listOf<Int?>(1, null), selections)
    }

    @Test fun `tab steps through nodes, enter opens and escape clears`() {
        inViewport()
        press("TAB")
        assertEquals(0, canvas.selected)
        press("TAB")
        press("ENTER")
        assertEquals(listOf(canvas.selected), opened)
        press("shift TAB")
        assertEquals(0, canvas.selected)
        press("ESCAPE")
        assertNull(canvas.selected)
    }

    @Test fun `keys scroll within the graph`() {
        val viewport = inViewport()
        val max = Point(canvas.preferredSize.width - 300, canvas.preferredSize.height - 40)
        press("RIGHT")
        val step = viewport.viewPosition.x
        assertTrue(step > 0)
        press("shift RIGHT")
        assertEquals(step * 5, viewport.viewPosition.x)
        press("LEFT")
        assertEquals(step * 4, viewport.viewPosition.x)
        press("DOWN")
        assertEquals(minOf(step, max.y), viewport.viewPosition.y)
        press("END")
        assertEquals(max.y, viewport.viewPosition.y)
        press("HOME")
        assertEquals(0, viewport.viewPosition.y)
        press("PAGE_DOWN")
        assertTrue(viewport.viewPosition.y > 0)
        press("PAGE_UP")
        assertEquals(0, viewport.viewPosition.y)
        press("ctrl END")
        assertEquals(max, viewport.viewPosition)
        press("ctrl HOME")
        assertEquals(Point(0, 0), viewport.viewPosition)
        press("shift PAGE_DOWN")
        val page = viewport.viewPosition.x
        assertTrue(page > 0)
        press("shift PAGE_UP")
        assertEquals(0, viewport.viewPosition.x)
    }

    @Test fun `dragging pans without selecting`() {
        val viewport = inViewport()
        val start = centre(1)
        mouse(MouseEvent.MOUSE_PRESSED, start)
        mouse(MouseEvent.MOUSE_DRAGGED, Point(start.x - 50, start.y))
        assertEquals(Point(50, 0), viewport.viewPosition)
        mouse(MouseEvent.MOUSE_RELEASED, Point(start.x - 50, start.y))
        assertNull(canvas.selected)
    }

    @Test fun `zoom keys and the wheel stay within limits`() {
        inViewport()
        val full = canvas.preferredSize
        press("ctrl MINUS")
        assertEquals(1 / 1.15, canvas.zoom, 1e-9)
        assertTrue(canvas.preferredSize.width < full.width)
        press("ctrl EQUALS")
        press("ctrl EQUALS")
        assertEquals(1.15, canvas.zoom, 1e-9)
        press("ctrl 0")
        assertEquals(1.0, canvas.zoom, 0.0)
        canvas.dispatchEvent(
            MouseWheelEvent(canvas, MouseEvent.MOUSE_WHEEL, 0, 0, 10, 10, 0, false, MouseWheelEvent.WHEEL_UNIT_SCROLL, 1, 1),
        )
        assertEquals(1 / 1.15, canvas.zoom, 1e-9)
        canvas.zoom = 50.0
        assertEquals(2.0, canvas.zoom, 0.0)
    }

    @Test fun `zooming to a node zooms in and centres it`() {
        val viewport = inViewport()
        canvas.zoom = 0.5
        canvas.zoomTo(2)
        assertEquals(1.0, canvas.zoom, 0.0)
        val box = canvas.nodeBounds(2)!!
        assertEquals(box.centerX - 150, viewport.viewPosition.x.toDouble(), 1.0)
        canvas.zoomTo(99)
        assertNull(canvas.nodeBounds(99))
    }

    @Test fun `revealing a highlighted file scrolls to its node`() {
        val viewport = inViewport()
        canvas.highlight(FileGraphHighlight(setOf(3), emptySet()))
        canvas.revealFile()
        assertTrue(viewport.viewRect.intersects(canvas.nodeBounds(3)!!))
    }

    @Test fun `tooltips describe the node under the pointer only`() {
        inViewport()

        fun tooltip(at: Point) = canvas.getToolTipText(MouseEvent(canvas, MouseEvent.MOUSE_MOVED, 0, 0, at.x, at.y, 0, false))
        assertEquals("<html><b>n1</b><br>pkg<br>f.kt:1<br>function</html>", tooltip(centre(1)))
        assertNull(tooltip(Point(0, 0)))
    }

    @Test fun `scroll increments leave some overlap`() {
        val visible = java.awt.Rectangle(0, 0, 500, 300)
        val unit = canvas.getScrollableUnitIncrement(visible, SwingConstants.VERTICAL, 1)
        assertEquals(300 - unit, canvas.getScrollableBlockIncrement(visible, SwingConstants.VERTICAL, 1))
        assertEquals(500 - unit, canvas.getScrollableBlockIncrement(visible, SwingConstants.HORIZONTAL, 1))
    }
}
