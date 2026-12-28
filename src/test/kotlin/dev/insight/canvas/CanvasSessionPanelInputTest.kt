package dev.insight.canvas

import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase
import com.intellij.util.ui.JBUI
import dev.insight.agent.ChatRole
import dev.insight.testing.descendants
import java.awt.Component
import java.awt.Cursor
import java.awt.Point
import java.awt.event.ActionEvent
import java.awt.event.InputEvent
import java.awt.event.MouseEvent
import java.awt.event.MouseWheelEvent
import javax.swing.JButton
import javax.swing.JLabel
import javax.swing.JViewport

/** Keyboard, pointer and wheel input of a canvas session, and resizing its cards. */
class CanvasSessionPanelInputTest : LightJavaCodeInsightFixtureTestCase() {
    private val source =
        """
        class Flow {
            void entry() {
                helper();
            }
            void helper() {
                int x = 1;
            }
        }
        """.trimIndent()

    private fun withPanel(test: (CanvasSessionPanel) -> Unit) {
        val file = myFixture.configureByText("Flow.java", source)
        val opened = runInCanvasBackground { openCanvasSessionFile(project, file.virtualFile, store = null) }!!
        val services = CanvasSessionServices(null, { error("No summary requested") }) { _, _ -> error("No chat requested") }
        val panel = CanvasSessionPanel(project, opened, opened.session, services) {}
        try {
            panel.setSize(1400, 900)
            relayout(panel)
            PlatformTestUtil.waitWithEventsDispatching("The root file should be shown", { panel.ready }, 30)
            relayout(panel)
            test(panel)
        } finally {
            Disposer.dispose(panel)
        }
    }

    private val CanvasSessionPanel.scrollViewport get() = canvas.parent as JViewport

    private fun CanvasSessionPanel.press(name: String) {
        val action = canvas.actionMap.get(name)
        assertTrue("$name is enabled", action.isEnabled)
        action.actionPerformed(ActionEvent(canvas, ActionEvent.ACTION_PERFORMED, name))
    }

    private fun mouse(
        on: Component,
        id: Int,
        at: Point,
        screen: Point = at,
        modifiers: Int = 0,
        clicks: Int = 1,
    ) = on.dispatchEvent(
        MouseEvent(on, id, 0, modifiers, at.x, at.y, screen.x, screen.y, clicks, false, MouseEvent.BUTTON1),
    )

    fun testArrowsHomeAndZoomKeysMoveAndScaleTheCanvas() =
        withPanel { panel ->
            val start = panel.scrollViewport.viewPosition
            panel.press("down")
            panel.press("right")
            assertEquals(Point(start.x + JBUI.scale(72), start.y + JBUI.scale(72)), panel.scrollViewport.viewPosition)
            panel.press("top")
            assertEquals(0, panel.scrollViewport.viewPosition.y)
            panel.press("up")
            assertTrue("Stepping past the top grows the canvas", panel.scrollViewport.viewPosition.y >= 0)

            panel.press("zoom-in")
            assertEquals(1.2, panel.zoom, 1e-9)
            panel.press("zoom-out")
            panel.press("zoom-out")
            assertTrue(panel.zoom < 1.0)
            panel.press("zoom-reset")
            assertEquals(1.0, panel.zoom, 1e-9)
        }

    fun testAPlainWheelScrollsTheCanvas() =
        withPanel { panel ->
            val canvas = panel.canvas
            val before = panel.scrollViewport.viewPosition
            canvas.dispatchEvent(
                MouseWheelEvent(canvas, MouseEvent.MOUSE_WHEEL, 0, 0, 5, 5, 0, false, MouseWheelEvent.WHEEL_UNIT_SCROLL, 3, 2),
            )
            assertTrue(panel.scrollViewport.viewPosition.y > before.y)
        }

    fun testDraggingEmptyCanvasPansItUnderThePointer() =
        withPanel { panel ->
            val canvas = panel.canvas
            panel.press("down")
            panel.press("down")
            panel.press("right")
            panel.press("right")
            val before = panel.scrollViewport.viewPosition
            // The canvas's far corner holds no card.
            val at = Point(canvas.width - 2, canvas.height - 2)
            val held = InputEvent.BUTTON1_DOWN_MASK
            mouse(canvas, MouseEvent.MOUSE_PRESSED, at, Point(500, 500), held)
            mouse(canvas, MouseEvent.MOUSE_DRAGGED, at, Point(460, 470), held)
            assertEquals(Cursor.MOVE_CURSOR, canvas.cursor.type)
            assertEquals(Point(before.x + 40, before.y + 30), panel.scrollViewport.viewPosition)
            mouse(canvas, MouseEvent.MOUSE_RELEASED, at, Point(460, 470))
            assertEquals(Cursor.DEFAULT_CURSOR, canvas.cursor.type)
        }

    fun testPressingACardFocusesItAndEscapeReturnsToTheCanvas() =
        withPanel { panel ->
            val view = panel.cardViews.getValue(CANVAS_ROOT)
            mouse(view, MouseEvent.MOUSE_PRESSED, Point(view.width / 2, 2))
            assertEquals(CANVAS_ROOT, panel.focusedCard)
            assertTrue(panel.hasFocusedCard)
            panel.press("escape")
            assertFalse(panel.hasFocusedCard)
        }

    fun testDraggingACardsRightEdgeResizesItAndDoubleClickingTheEdgeResetsIt() =
        withPanel { panel ->
            val view = panel.cardViews.getValue(CANVAS_ROOT)
            val startWidth = view.width
            val edge = Point(view.width - 2, view.height / 2)
            val held = InputEvent.BUTTON1_DOWN_MASK

            mouse(view, MouseEvent.MOUSE_MOVED, edge)
            assertEquals(Cursor.E_RESIZE_CURSOR, view.cursor.type)
            mouse(view, MouseEvent.MOUSE_MOVED, Point(view.width / 2, view.height / 2))
            assertEquals(Cursor.DEFAULT_CURSOR, view.cursor.type)

            mouse(view, MouseEvent.MOUSE_PRESSED, edge, Point(1000, 300), held)
            mouse(view, MouseEvent.MOUSE_DRAGGED, edge, Point(1001, 300), held)
            assertNull("A jitter resizes nothing", view.resize.live?.width)
            mouse(view, MouseEvent.MOUSE_DRAGGED, edge, Point(1100, 300), held)
            assertEquals(startWidth + 100, view.resize.live?.width)
            assertNull("Saved on release only", panel.model.card(CANVAS_ROOT)!!.size)
            mouse(view, MouseEvent.MOUSE_RELEASED, edge, Point(1100, 300))
            assertFalse(view.resize.active)
            assertEquals(CardSize(width = startWidth + 100), panel.model.card(CANVAS_ROOT)!!.size)

            relayout(panel)
            mouse(view, MouseEvent.MOUSE_CLICKED, Point(view.width - 2, view.height / 2), clicks = 2)
            assertNull(panel.model.card(CANVAS_ROOT)!!.size)
        }

    fun testSelectedCodeGetsAButtonThatOpensItAsACardWhichClosesBackToItsParent() =
        withPanel { panel ->
            val pane = panel.rootSourcePane!!
            val from = source.indexOf("int x")
            pane.editor.selectionModel.setSelection(from, from + "int x = 1;".length)
            val button =
                panel.canvas.components
                    .filterIsInstance<JButton>()
                    .single { it.toolTipText == "Open a card for the selected code" }
            assertTrue(button.isVisible)
            button.doClick()
            assertFalse(button.isVisible)
            PlatformTestUtil.waitWithEventsDispatching("The selection should open", { panel.cardViews.size == 2 }, 30)
            val card = panel.model.cards.last()
            assertEquals(CardKind.SELECTION, card.kind)
            assertEquals("int x = 1;", card.text)

            panel.close(card.id)
            assertEquals(listOf(CANVAS_ROOT), panel.model.cards.map { it.id })
        }

    fun testAShownAssistantIsRestoredWithItsSavedReplies() {
        val file = myFixture.configureByText("Flow.java", source)
        val replies =
            listOf(
                SavedMessage(ChatRole.USER, "What does entry do?"),
                SavedMessage(ChatRole.ASSISTANT, "It calls `helper()`, see Flow.java:5."),
            )
        val session = CanvasSession.new("Flow.java").let { it.copy(assistant = it.assistant.copy(messages = replies)) }
        val services =
            CanvasSessionServices(
                null,
                { error("No summary requested") },
                assistantBackend = { _, _, _ -> error("No assistant reply requested") },
            ) { _, _ -> error("No chat requested") }
        val properties = PropertiesComponent.getInstance(project)
        val openKey = "insight.canvas.assistant.open"
        val savedOpen = properties.getValue(openKey)
        properties.setValue(openKey, true)
        try {
            withCanvasPanel(project, canvasSessionFile(project, file, session), session, services) { panel ->
                assertTrue(panel.assistantOpen)
            }
        } finally {
            properties.setValue(openKey, savedOpen)
        }
    }

    fun testGoingToAMissingFileSaysSo() =
        withPanel { panel ->
            panel.navigate(null, "gone/Missing.java", 0)
            val shown = descendants(panel).filterIsInstance<JLabel>().filter { it.isVisible }.map { it.text }
            assertTrue(shown.toString(), "Cannot find gone/Missing.java." in shown)
        }
}
