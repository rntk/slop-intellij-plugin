package dev.insight.ui

import java.awt.Component
import java.awt.Container
import java.awt.EventQueue
import java.awt.FocusTraversalPolicy
import java.awt.KeyboardFocusManager
import java.awt.event.FocusEvent
import java.beans.PropertyChangeListener
import javax.swing.AbstractButton
import javax.swing.JComboBox
import javax.swing.JComponent
import javax.swing.JList
import javax.swing.JRadioButton
import javax.swing.JScrollPane
import javax.swing.JTable
import javax.swing.JTree
import javax.swing.SwingUtilities
import javax.swing.text.JTextComponent

/**
 * Makes Tab and Shift+Tab go round the controls of this page in the order they were added to it, see [ReadingOrderFocusPolicy].
 * An IDE editor tab otherwise answers every Tab with the one component it prefers, so a form in it cannot be walked through.
 */
internal fun <T : JComponent> T.tabInReadingOrder(): T =
    apply {
        isFocusCycleRoot = true
        focusTraversalPolicy = ReadingOrderFocusPolicy()
    }

/**
 * Stops at every enabled, visible control, in the order the containers hold them. A group of radio buttons is one stop, at its
 * selected button, as the arrow keys move within it. An editable combo box is one stop, at its text. An empty tree, list or
 * table is passed over, as it could not show the focus.
 */
internal class ReadingOrderFocusPolicy : FocusTraversalPolicy() {
    override fun getComponentAfter(
        root: Container,
        component: Component,
    ): Component? = next(root, component, 1)

    override fun getComponentBefore(
        root: Container,
        component: Component,
    ): Component? = next(root, component, -1)

    override fun getFirstComponent(root: Container): Component? = controls(root).firstOrNull { it.isStop(root) }

    override fun getLastComponent(root: Container): Component? = controls(root).lastOrNull { it.isStop(root) }

    override fun getDefaultComponent(root: Container): Component? = getFirstComponent(root)

    /** The stop [step] away from [component], which need not be a stop itself: it may just have been disabled or hidden. */
    private fun next(
        root: Container,
        component: Component,
        step: Int,
    ): Component? {
        val controls = controls(root)
        val from = generateSequence(component) { it.parent }.map { controls.indexOf(it.groupStop()) }.firstOrNull { it >= 0 }
        if (from == null) return if (step > 0) getFirstComponent(root) else getLastComponent(root)
        return (1..controls.size)
            .map { controls[Math.floorMod(from + step * it, controls.size)] }
            .firstOrNull { it.isStop(root) }
    }

    /** Every control under [root], shown or not, in order. */
    private fun controls(root: Container): List<Component> =
        root.components.flatMap { child ->
            when {
                child is JComboBox<*> && child.isEditable -> listOf(child.editor.editorComponent)
                child.isControl() -> listOf(child)
                child is Container -> controls(child)
                else -> emptyList()
            }
        }

    private fun Component.isControl() =
        this is AbstractButton || this is JComboBox<*> || this is JTextComponent || this is JTree || this is JList<*> || this is JTable

    private fun Component.isStop(root: Container): Boolean =
        isFocusable &&
            isEnabled &&
            groupStop() === this &&
            generateSequence(this) { it.parent }.takeWhile { it !== root }.all { it.isVisible } &&
            when (this) {
                is JTextComponent -> isEditable
                is JTree -> rowCount > 0
                is JList<*> -> model.size > 0
                is JTable -> rowCount > 0
                else -> true
            }

    /** The selected button of this radio button's group, the text of an editable combo box, else this component. */
    private fun Component.groupStop(): Component =
        when {
            this is JRadioButton -> {
                val buttons =
                    model.group
                        ?.elements
                        ?.toList()
                        .orEmpty()
                buttons.firstOrNull { it.isSelected } ?: buttons.firstOrNull { it.isEnabled && it.isVisible } ?: this
            }
            this is JComboBox<*> && isEditable -> editor.editorComponent
            else -> this
        }
}

/**
 * Scrolls this pane to the control under it that Tab moves to. A tree or list with a scroll pane of its own is brought into view
 * with that pane, leaving its own position alone. A mouse press never scrolls, as the control would move from under the pointer.
 */
internal class RevealFocusOnTab(
    private val pane: JScrollPane,
) {
    private val listener =
        PropertyChangeListener { event ->
            val cause = (EventQueue.getCurrentEvent() as? FocusEvent)?.cause
            if (cause == FocusEvent.Cause.TRAVERSAL_FORWARD || cause == FocusEvent.Cause.TRAVERSAL_BACKWARD) {
                (event.newValue as? Component)?.let(::reveal)
            }
        }

    /** Follows the focus while the pane is in a window; the focus manager would otherwise keep the page alive. */
    fun attach() {
        detach()
        KeyboardFocusManager.getCurrentKeyboardFocusManager().addPropertyChangeListener(FOCUS_OWNER, listener)
    }

    fun detach() = KeyboardFocusManager.getCurrentKeyboardFocusManager().removePropertyChangeListener(FOCUS_OWNER, listener)

    internal fun reveal(component: Component) {
        val view = pane.viewport.view ?: return
        if (component === view || !SwingUtilities.isDescendingFrom(component, view)) return
        val shown =
            generateSequence(component) { it.parent }
                .takeWhile { it !== view }
                .lastOrNull { it is JScrollPane } ?: component
        (shown.parent as? JComponent)?.scrollRectToVisible(shown.bounds)
    }

    private companion object {
        const val FOCUS_OWNER = "focusOwner"
    }
}
