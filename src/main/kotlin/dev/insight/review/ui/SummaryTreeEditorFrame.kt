package dev.insight.review.ui

import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import java.awt.BorderLayout
import java.awt.Component
import java.awt.Cursor
import java.awt.Dimension
import java.awt.Point
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JPopupMenu
import javax.swing.SwingUtilities

/** A native viewer of one file: its [component], which is disposable, and what the tree asks of it. */
internal class SummaryTreeViewer(
    val component: JComponent,
    val zoomText: (zoom: Double) -> Unit,
    val hasSelection: () -> Boolean,
)

/**
 * A movable, resizable box around a viewer on the tree's canvas.
 * Retained while moving and resizing so the native editor and active drag keep their state.
 */
internal class SummaryTreeEditorFrame(
    private val key: String,
    val viewer: SummaryTreeViewer,
    title: String,
    titleMenu: (() -> JPopupMenu?)?,
    /** Brings the frame above the others. */
    private val front: (SummaryTreeEditorFrame) -> Unit,
    private val onMove: (Point) -> Unit,
    /** Returns the frame beside its file leaf. */
    private val dock: () -> Unit,
    /** Takes the dragged size in canvas pixels. */
    private val onResize: (Dimension) -> Unit,
    private val onResizeEnd: () -> Unit,
    /** Called once a move or resize is over and no longer keeps the viewer in use. */
    private val onDragEnd: () -> Unit,
) : JPanel(BorderLayout()) {
    private var dragging = false

    fun inUse(focusOwner: Component?): Boolean =
        dragging ||
            (focusOwner != null && SwingUtilities.isDescendingFrom(focusOwner, this)) ||
            viewer.hasSelection()

    private fun endDrag() {
        dragging = false
        onDragEnd()
    }

    init {
        add(viewer.component, BorderLayout.CENTER)
        add(
            JLabel(title).apply {
                name = "summary-diff-move:$key"
                font = UIUtil.getLabelFont(UIUtil.FontSize.SMALL)
                foreground = UIUtil.getContextHelpForeground()
                background = UIUtil.getPanelBackground()
                isOpaque = true
                border = JBUI.Borders.empty(2, 6)
                toolTipText = "Drag to move the editor; double-click to return it beside its file"
                cursor = Cursor.getPredefinedCursor(Cursor.MOVE_CURSOR)
                installTitleMenu(titleMenu)
                val move =
                    object : MouseAdapter() {
                        private var pressed: Point? = null
                        private var initial = Point()

                        override fun mousePressed(e: MouseEvent) {
                            front(this@SummaryTreeEditorFrame)
                            if (!SwingUtilities.isLeftMouseButton(e)) return
                            dragging = true
                            pressed = e.locationOnScreen
                            initial = this@SummaryTreeEditorFrame.location
                            e.consume()
                        }

                        override fun mouseDragged(e: MouseEvent) {
                            val start = pressed ?: return
                            onMove(
                                Point(
                                    maxOf(0, initial.x + e.locationOnScreen.x - start.x),
                                    maxOf(0, initial.y + e.locationOnScreen.y - start.y),
                                ),
                            )
                            e.consume()
                        }

                        override fun mouseReleased(e: MouseEvent) {
                            if (!SwingUtilities.isLeftMouseButton(e) || pressed == null) return
                            pressed = null
                            endDrag()
                        }

                        override fun mouseClicked(e: MouseEvent) {
                            if (SwingUtilities.isLeftMouseButton(e) && e.clickCount == 2) dock()
                        }
                    }
                addMouseListener(move)
                addMouseMotionListener(move)
            },
            BorderLayout.NORTH,
        )
        add(
            JPanel(BorderLayout()).apply {
                isOpaque = false
                add(
                    JLabel("◢").apply {
                        name = "summary-diff-resize:$key"
                        toolTipText = "Drag to resize the editor"
                        cursor = Cursor.getPredefinedCursor(Cursor.SE_RESIZE_CURSOR)
                        val resize =
                            object : MouseAdapter() {
                                private var pressed: Point? = null
                                private var initial = Dimension()

                                override fun mousePressed(e: MouseEvent) {
                                    front(this@SummaryTreeEditorFrame)
                                    if (!SwingUtilities.isLeftMouseButton(e)) return
                                    dragging = true
                                    pressed = e.locationOnScreen
                                    initial = Dimension(this@SummaryTreeEditorFrame.size)
                                    e.consume()
                                }

                                override fun mouseDragged(e: MouseEvent) {
                                    val start = pressed ?: return
                                    val now = e.locationOnScreen
                                    onResize(Dimension(initial.width + now.x - start.x, initial.height + now.y - start.y))
                                    e.consume()
                                }

                                override fun mouseReleased(e: MouseEvent) {
                                    if (!SwingUtilities.isLeftMouseButton(e) || pressed == null) return
                                    pressed = null
                                    onResizeEnd()
                                    endDrag()
                                }
                            }
                        addMouseListener(resize)
                        addMouseMotionListener(resize)
                    },
                    BorderLayout.EAST,
                )
            },
            BorderLayout.SOUTH,
        )
    }
}
