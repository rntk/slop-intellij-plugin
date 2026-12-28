package dev.insight.review.ui

import dev.insight.review.TreeBoardViewport
import org.junit.Assert.assertEquals
import org.junit.Test
import java.awt.Point
import java.awt.event.MouseEvent
import javax.swing.JPanel

class TreeBoardGesturesTest {
    private val canvas = JPanel()
    private val viewport = TreeBoardViewport(10.0, 20.0, 1.0)
    private val calls = mutableListOf<String>()
    private var menu = false
    private val gestures =
        TreeBoardGestures(
            canvas,
            viewport,
            object : TreeBoardGestureTarget {
                override fun pressed() = Unit

                override fun hover(point: Point) = Unit

                override fun exit(point: Point) = Unit

                override fun popup(event: MouseEvent): Boolean {
                    calls += "popup"
                    return menu
                }

                override fun click(
                    event: MouseEvent,
                    pointerMoved: Boolean,
                ) {
                    calls += "click moved=$pointerMoved"
                }

                override fun viewportMoved() {
                    calls += "pan"
                }

                override fun zoomTo(
                    zoom: Double,
                    anchor: Point,
                ) = Unit
            },
        )

    private fun event(
        id: Int,
        x: Int,
        popup: Boolean = false,
        button: Int = MouseEvent.BUTTON1,
    ) = MouseEvent(canvas, id, 0, 0, x, 0, 1, popup, button)

    private fun gesture(
        toX: Int,
        popupOnPress: Boolean = false,
    ) {
        gestures.mousePressed(event(MouseEvent.MOUSE_PRESSED, 0, popupOnPress))
        gestures.mouseDragged(event(MouseEvent.MOUSE_DRAGGED, toX))
        gestures.mouseReleased(event(MouseEvent.MOUSE_RELEASED, toX))
        gestures.mouseClicked(event(MouseEvent.MOUSE_CLICKED, toX))
    }

    @Test
    fun `a small drag stays a click that remembers the pointer moved`() {
        gesture(toX = 3)

        assertEquals(listOf("click moved=true"), calls)
        assertEquals(10.0, viewport.panX, 0.0)
    }

    @Test
    fun `a drag past the threshold pans and is not a click`() {
        gesture(toX = 30)

        assertEquals(listOf("pan"), calls)
        assertEquals(40.0, viewport.panX, 0.0)
    }

    @Test
    fun `a popup taken on press neither pans nor clicks`() {
        menu = true

        gesture(toX = 30, popupOnPress = true)

        assertEquals(listOf("popup"), calls)
        assertEquals(10.0, viewport.panX, 0.0)
    }
}
