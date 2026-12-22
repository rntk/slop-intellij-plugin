package dev.insight.callgraph

import dev.insight.graph.CallGraph
import dev.insight.graph.CallGraphNode
import org.junit.Assert.assertEquals
import org.junit.Test
import java.awt.event.MouseEvent

class CallGraphCanvasMenuTest {
    private val asked = mutableListOf<Int>()

    private fun canvas(menuOnClick: Boolean) =
        CallGraphCanvas({}, {}, popup = {
            asked += it
            null
        }, menuOnClick = menuOnClick).apply {
            show(CallGraph(listOf(CallGraphNode(0, "a", "", "", 0, true)), emptySet(), false))
            javax.swing.JViewport().view = this
            size = preferredSize
        }

    private fun CallGraphCanvas.mouse(
        type: Int,
        popup: Boolean,
        inside: Boolean = true,
    ) {
        val box = nodeBounds(0)!!
        val x = if (inside) box.centerX.toInt() else 0
        val y = if (inside) box.centerY.toInt() else 0
        dispatchEvent(MouseEvent(this, type, 0, 0, x, y, 1, popup, if (popup) MouseEvent.BUTTON3 else MouseEvent.BUTTON1))
    }

    @Test fun `a popup trigger selects the node and asks for its menu`() {
        val canvas = canvas(menuOnClick = false)
        canvas.mouse(MouseEvent.MOUSE_PRESSED, popup = true, inside = false)
        assertEquals(emptyList<Int>(), asked)
        canvas.mouse(MouseEvent.MOUSE_PRESSED, popup = true)
        assertEquals(listOf(0), asked)
        assertEquals(0, canvas.selected)
    }

    @Test fun `a plain click asks for the menu only when configured`() {
        for (menuOnClick in listOf(false, true)) {
            val canvas = canvas(menuOnClick)
            canvas.mouse(MouseEvent.MOUSE_PRESSED, popup = false)
            canvas.mouse(MouseEvent.MOUSE_RELEASED, popup = false)
        }
        assertEquals(listOf(0), asked)
    }
}
