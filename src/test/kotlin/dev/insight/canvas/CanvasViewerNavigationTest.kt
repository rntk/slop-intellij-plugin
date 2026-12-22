package dev.insight.canvas

import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase
import com.intellij.ui.awt.RelativePoint
import java.awt.Point
import java.awt.datatransfer.DataFlavor
import java.awt.event.InputEvent
import java.awt.event.MouseWheelEvent
import javax.swing.JMenuItem

class CanvasViewerNavigationTest : LightJavaCodeInsightFixtureTestCase() {
    private fun viewer(test: (CanvasDiffPane) -> Unit) {
        val pane =
            CanvasDiffPane(
                project,
                "Example.java",
                (1..100).map {
                    CanvasDiffRow(CanvasDiffRow.Kind.CONTEXT, "line $it " + "long text ".repeat(40), it, it)
                },
            ) { forwarded++ }
        try {
            pane.maxHeight = 180
            pane.setSize(300, 200)
            relayout(pane)
            test(pane)
        } finally {
            Disposer.dispose(pane)
        }
    }

    private var forwarded = 0

    fun testKeysScrollBothAxesAndKeepOwnershipAtEdges() =
        viewer { pane ->
            val editor = pane.editor
            assertEquals(Point(0, 0), scrollCanvasViewer(editor, 50, 50))
            assertTrue(editor.scrollingModel.visibleArea.x > 0)
            assertTrue(editor.scrollingModel.visibleArea.y > 0)
            scrollCanvasViewer(editor, 1, 1, edge = true)
            val end = editor.scrollingModel.visibleArea.location
            assertEquals(Point(0, 0), scrollCanvasViewer(editor, 50, 50))
            assertEquals(end, editor.scrollingModel.visibleArea.location)
            scrollCanvasViewer(editor, -1, -1, edge = true)
            assertEquals(Point(0, 0), editor.scrollingModel.visibleArea.location)
            scrollCanvasViewer(editor, 0, 1, page = true)
            assertTrue(editor.scrollingModel.visibleArea.y > editor.lineHeight)
        }

    fun testWheelAlwaysForwardsWithoutScrollingOnHover() =
        viewer { pane ->
            val editor = pane.editor

            fun wheel(modifiers: Int) {
                val event =
                    MouseWheelEvent(
                        editor.contentComponent,
                        MouseWheelEvent.MOUSE_WHEEL,
                        0,
                        modifiers,
                        10,
                        10,
                        0,
                        false,
                        MouseWheelEvent.WHEEL_UNIT_SCROLL,
                        3,
                        1,
                    )
                editor.contentComponent.mouseWheelListeners.forEach { it.mouseWheelMoved(event) }
                assertTrue(event.isConsumed)
            }
            wheel(0)
            wheel(InputEvent.SHIFT_DOWN_MASK)
            wheel(InputEvent.CTRL_DOWN_MASK)
            wheel(InputEvent.META_DOWN_MASK)
            assertEquals(4, forwarded)
            assertEquals(Point(0, 0), editor.scrollingModel.visibleArea.location)
        }

    fun testCanScrollCanvasViewerReportsAxes() {
        val narrow =
            CanvasDiffPane(
                project,
                "Short.java",
                (1..100).map {
                    CanvasDiffRow(CanvasDiffRow.Kind.CONTEXT, "line $it", it, it)
                },
            ) {}
        try {
            narrow.maxHeight = 180
            narrow.setSize(300, 200)
            relayout(narrow)
            assertFalse(canScrollCanvasViewer(narrow.editor, horizontal = true))
            assertTrue(canScrollCanvasViewer(narrow.editor, horizontal = false))

            narrow.maxHeight = Int.MAX_VALUE
            assertFalse(canScrollCanvasViewer(narrow.editor, horizontal = true))
            assertFalse(canScrollCanvasViewer(narrow.editor, horizontal = false))
        } finally {
            Disposer.dispose(narrow)
        }

        viewer { wide ->
            assertTrue(canScrollCanvasViewer(wide.editor, horizontal = true))
            assertTrue(canScrollCanvasViewer(wide.editor, horizontal = false))
            wide.maxHeight = Int.MAX_VALUE
            assertTrue(canScrollCanvasViewer(wide.editor, horizontal = true))
            assertFalse(canScrollCanvasViewer(wide.editor, horizontal = false))
        }
    }

    fun testUnboundedVerticalAxisBelongsToCanvas() =
        viewer { pane ->
            pane.maxHeight = Int.MAX_VALUE
            assertEquals(Point(0, 50), scrollCanvasViewer(pane.editor, 0, 50))
            assertEquals(0, pane.editor.scrollingModel.visibleArea.y)
        }

    fun testContextMenuOffersTheNewSideLineAndCopiesTheSelection() {
        val rows =
            listOf(
                CanvasDiffRow(CanvasDiffRow.Kind.GAP, "@@ -1 +1 @@", null, null),
                CanvasDiffRow(CanvasDiffRow.Kind.ADDED, "added line", null, 1),
            )
        val asked = mutableListOf<Int?>()
        val pane = CanvasDiffPane(project, "Short.java", rows, openContext = { line, _ -> asked += line }) {}
        try {
            fun items(row: Int) =
                pane
                    .contextMenu(row, RelativePoint(pane, Point(0, 0)))
                    .components
                    .filterIsInstance<JMenuItem>()
                    .associateBy { it.name }

            val onAdded = items(1)
            assertFalse("Nothing is selected", onAdded.getValue("canvas-diff-action:Copy").isEnabled)
            onAdded.getValue("canvas-diff-action:Context").doClick()
            assertEquals(listOf<Int?>(1), asked)

            pane.editor.selectionModel.setSelection(pane.editor.document.textLength - 4, pane.editor.document.textLength)
            items(1).getValue("canvas-diff-action:Copy").doClick()
            assertEquals("line", CopyPasteManager.getInstance().getContents<String>(DataFlavor.stringFlavor))
        } finally {
            Disposer.dispose(pane)
        }
    }
}
