package dev.insight.ui

import com.intellij.util.ui.JBUI
import com.intellij.util.ui.JBUI.CurrentTheme
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.Rectangle
import java.awt.event.FocusAdapter
import java.awt.event.FocusEvent
import java.awt.event.KeyEvent
import javax.swing.JComponent
import javax.swing.JList
import javax.swing.JTree

/*
 * A tree or list without a selection shows nothing when it takes the focus. These outline the row its keys start from instead of
 * selecting it, as a selection means more than the focus: it scopes the review's chat and highlights files on its canvas.
 */

/** The row the keys of this focused tree start from while none is selected; -1 when there is none to outline. */
internal fun JTree.unselectedFocusRow(): Int = if (selectionCount > 0 || rowCount == 0) -1 else leadSelectionRow.coerceAtLeast(0)

/** Like [JTree.unselectedFocusRow]. */
internal fun JList<*>.unselectedFocusRow(): Int =
    if (!isSelectionEmpty || model.size == 0) -1 else leadSelectionIndex.coerceIn(0, model.size - 1)

/** Outlines the [unselectedFocusRow] over the painted rows while this tree has the focus. */
internal fun JTree.paintRowFocus(g: Graphics) {
    if (hasFocus()) getRowBounds(unselectedFocusRow())?.let { outlineRow(g, it) }
}

/** Like [JTree.paintRowFocus]. */
internal fun JList<*>.paintRowFocus(g: Graphics) {
    val row = unselectedFocusRow()
    if (hasFocus() && row >= 0) getCellBounds(row, row)?.let { outlineRow(g, it) }
}

private fun JComponent.outlineRow(
    g: Graphics,
    row: Rectangle,
) {
    val g2 = g.create() as Graphics2D
    try {
        g2.color = CurrentTheme.Focus.focusColor()
        val visible = visibleRect
        val thickness = JBUI.scale(1)
        repeat(thickness) { g2.drawRect(visible.x + it, row.y + it, visible.width - 1 - 2 * it, row.height - 1 - 2 * it) }
    } finally {
        g2.dispose()
    }
}

/** Selects the outlined row before Space or Enter acts on the selection. */
internal fun JTree.selectFocusRowFor(event: KeyEvent) {
    if (event.id != KeyEvent.KEY_PRESSED || event.modifiersEx != 0) return
    if (event.keyCode != KeyEvent.VK_SPACE && event.keyCode != KeyEvent.VK_ENTER) return
    unselectedFocusRow().takeIf { it >= 0 }?.let(::setSelectionRow)
}

/** Repaints this tree as the focus comes and goes, and scrolls to its current row when Tab moves to it. */
internal fun JTree.followRowFocus() =
    followRowFocus {
        val row = if (selectionCount > 0) leadSelectionRow else unselectedFocusRow()
        if (row >= 0) scrollRowToVisible(row)
    }

/** Like [JTree.followRowFocus]. */
internal fun JList<*>.followRowFocus() =
    followRowFocus {
        val row = if (isSelectionEmpty) unselectedFocusRow() else leadSelectionIndex
        if (row >= 0) ensureIndexIsVisible(row)
    }

private fun JComponent.followRowFocus(showRow: () -> Unit) =
    addFocusListener(
        object : FocusAdapter() {
            override fun focusGained(e: FocusEvent) {
                if (e.cause == FocusEvent.Cause.TRAVERSAL_FORWARD || e.cause == FocusEvent.Cause.TRAVERSAL_BACKWARD) showRow()
                repaint()
            }

            override fun focusLost(e: FocusEvent) = repaint()
        },
    )
