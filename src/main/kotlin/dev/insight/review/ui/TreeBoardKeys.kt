package dev.insight.review.ui

import com.intellij.ui.awt.RelativePoint
import com.intellij.util.ui.JBUI
import dev.insight.review.ReviewTreeBoard
import dev.insight.review.TreeBoardNode
import dev.insight.review.TreeBoardViewport
import dev.insight.ui.installContextKeys
import java.awt.KeyboardFocusManager
import java.awt.Rectangle
import java.awt.event.ActionEvent
import java.awt.event.InputEvent
import java.awt.event.KeyEvent
import javax.swing.AbstractAction
import javax.swing.JComponent
import javax.swing.JPopupMenu
import javax.swing.KeyStroke
import javax.swing.SwingUtilities

private const val PAGE_ROWS = 12

/** What the keyboard's menu acts on: its screen bounds on the canvas, and the menu, whose Context… opens at the point it is given. */
internal class TreeMenuTarget(
    val bounds: Rectangle?,
    val menu: (RelativePoint) -> JPopupMenu?,
)

/** What the Tree board's keys act on. Every value is live. */
internal interface TreeBoardKeyTarget {
    /** The tree canvas, which holds the board's focus as the board itself does. */
    val canvas: JComponent
    val board: ReviewTreeBoard
    val cursorIndex: Int
    val zoom: Double

    /** Whether a floating preview or link window holds the focus, and with it the keys. */
    val previewHasFocus: Boolean

    fun moveCursor(index: Int)

    fun toggleCollapsed(path: String)

    /** Opens the file, or folds or unfolds the directory, at row [index]. */
    fun activate(index: Int)

    /** Whether the board offers [action] on any row. */
    fun offers(action: TreeRowAction): Boolean

    fun hasAction(
        node: TreeBoardNode,
        action: TreeRowAction,
    ): Boolean

    fun runRowAction(
        action: TreeRowAction,
        node: TreeBoardNode,
    )

    fun panHorizontally(dx: Double)

    fun zoomTo(zoom: Double)

    fun resetView()

    fun escape()

    fun menuTarget(): TreeMenuTarget?
}

/** Binds the Tree board's keys on [panel]. */
internal fun installTreeBoardKeys(
    panel: JComponent,
    target: TreeBoardKeyTarget,
) {
    fun bind(
        key: Int,
        id: String,
        modifiers: Int = 0,
        action: () -> Unit,
    ) {
        val stroke = KeyStroke.getKeyStroke(key, modifiers)
        panel.getInputMap(JComponent.WHEN_ANCESTOR_OF_FOCUSED_COMPONENT).put(stroke, id)
        panel.actionMap.put(
            id,
            object : AbstractAction() {
                // Keys typed in toolbar controls, summary panel, or previews belong to them, not to the tree.
                override fun isEnabled(): Boolean {
                    if (target.previewHasFocus) return false
                    val owner = KeyboardFocusManager.getCurrentKeyboardFocusManager().focusOwner ?: return true
                    return owner === panel || owner === target.canvas
                }

                override fun actionPerformed(e: ActionEvent) = action()
            },
        )
    }

    fun cursorNode() = target.board.nodes.getOrNull(target.cursorIndex)

    bind(KeyEvent.VK_UP, "charts-tree-up") { target.moveCursor(target.cursorIndex - 1) }
    bind(KeyEvent.VK_DOWN, "charts-tree-down") { target.moveCursor(target.cursorIndex + 1) }
    bind(KeyEvent.VK_HOME, "charts-tree-home") { target.moveCursor(0) }
    bind(KeyEvent.VK_END, "charts-tree-end") { target.moveCursor(target.board.nodes.lastIndex) }
    bind(KeyEvent.VK_PAGE_UP, "charts-tree-page-up") { target.moveCursor(target.cursorIndex - PAGE_ROWS) }
    bind(KeyEvent.VK_PAGE_DOWN, "charts-tree-page-down") { target.moveCursor(target.cursorIndex + PAGE_ROWS) }
    bind(KeyEvent.VK_LEFT, "charts-tree-pan-left", InputEvent.SHIFT_DOWN_MASK) {
        target.panHorizontally(JBUI.scale(48).toDouble())
    }
    bind(KeyEvent.VK_RIGHT, "charts-tree-pan-right", InputEvent.SHIFT_DOWN_MASK) {
        target.panHorizontally(-JBUI.scale(48).toDouble())
    }
    bind(KeyEvent.VK_PAGE_UP, "charts-tree-pan-page-left", InputEvent.SHIFT_DOWN_MASK) {
        target.panHorizontally((target.canvas.width * 0.8).coerceAtLeast(JBUI.scale(80).toDouble()))
    }
    bind(KeyEvent.VK_PAGE_DOWN, "charts-tree-pan-page-right", InputEvent.SHIFT_DOWN_MASK) {
        target.panHorizontally(-(target.canvas.width * 0.8).coerceAtLeast(JBUI.scale(80).toDouble()))
    }
    bind(KeyEvent.VK_LEFT, "charts-tree-left") {
        val node = cursorNode() ?: return@bind
        if (node.collapsible && !node.collapsed) {
            target.toggleCollapsed(node.entry.path)
        } else {
            node.parentIndex?.let { target.moveCursor(it) }
        }
    }
    bind(KeyEvent.VK_RIGHT, "charts-tree-right") {
        val node = cursorNode() ?: return@bind
        if (node.collapsible && node.collapsed) {
            target.toggleCollapsed(node.entry.path)
        } else {
            target.board.firstChildIndex(target.cursorIndex)?.let { target.moveCursor(it) }
        }
    }
    bind(KeyEvent.VK_SPACE, "charts-tree-toggle") {
        val node = cursorNode() ?: return@bind
        if (node.collapsible) target.toggleCollapsed(node.entry.path)
    }
    bind(KeyEvent.VK_ENTER, "charts-tree-activate") { target.activate(target.cursorIndex) }
    for (action in TreeRowAction.entries) {
        val key = action.key ?: continue
        if (!target.offers(action)) continue
        bind(key, checkNotNull(action.bindingId)) {
            val node = cursorNode() ?: return@bind
            if (target.hasAction(node, action)) target.runRowAction(action, node)
        }
    }

    fun zoomIn() = target.zoomTo(target.zoom * TreeBoardViewport.ZOOM_STEP)

    fun zoomOut() = target.zoomTo(target.zoom / TreeBoardViewport.ZOOM_STEP)
    bind(KeyEvent.VK_EQUALS, "charts-tree-zoom-eq") { zoomIn() }
    bind(KeyEvent.VK_PLUS, "charts-tree-zoom-plus") { zoomIn() }
    bind(KeyEvent.VK_ADD, "charts-tree-zoom-add") { zoomIn() }
    bind(KeyEvent.VK_MINUS, "charts-tree-zoom-minus") { zoomOut() }
    bind(KeyEvent.VK_SUBTRACT, "charts-tree-zoom-sub") { zoomOut() }
    bind(KeyEvent.VK_0, "charts-tree-zoom-reset") { target.resetView() }
    bind(KeyEvent.VK_NUMPAD0, "charts-tree-zoom-reset-num") { target.resetView() }
    for (mod in listOf(InputEvent.CTRL_DOWN_MASK, InputEvent.META_DOWN_MASK)) {
        bind(KeyEvent.VK_EQUALS, "charts-tree-zoom-eq-$mod", mod) { zoomIn() }
        bind(KeyEvent.VK_PLUS, "charts-tree-zoom-plus-$mod", mod) { zoomIn() }
        bind(KeyEvent.VK_ADD, "charts-tree-zoom-add-$mod", mod) { zoomIn() }
        bind(KeyEvent.VK_MINUS, "charts-tree-zoom-minus-$mod", mod) { zoomOut() }
        bind(KeyEvent.VK_SUBTRACT, "charts-tree-zoom-sub-$mod", mod) { zoomOut() }
        bind(KeyEvent.VK_0, "charts-tree-zoom-reset-$mod", mod) { target.resetView() }
        bind(KeyEvent.VK_NUMPAD0, "charts-tree-zoom-reset-num-$mod", mod) { target.resetView() }
    }
    // The menu key and Alt+Shift+K act on the row under the cursor, else the selected Topic or Group card.
    installContextKeys(
        panel,
        focusedBounds = { target.menuTarget()?.bounds?.let { SwingUtilities.convertRectangle(target.canvas, it, panel) } },
        showMenu = { at ->
            target.menuTarget()?.menu?.invoke(at)?.let { menu ->
                val point = at.getPoint(panel)
                menu.show(panel, point.x, point.y)
            }
        },
        showPicker = { at ->
            target
                .menuTarget()
                ?.menu
                ?.invoke(at)
                ?.pickContext(target.canvas, at)
        },
    )
    bind(KeyEvent.VK_ESCAPE, "charts-tree-clear-selection") { target.escape() }
}
