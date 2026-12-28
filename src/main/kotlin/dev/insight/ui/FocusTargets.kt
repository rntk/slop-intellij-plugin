package dev.insight.ui

import java.awt.Component
import java.awt.Container
import java.awt.KeyboardFocusManager
import java.awt.event.ActionEvent
import java.awt.event.FocusAdapter
import java.awt.event.FocusEvent
import java.awt.event.HierarchyEvent
import java.awt.event.HierarchyListener
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.lang.ref.WeakReference
import java.util.Collections
import java.util.WeakHashMap
import javax.swing.AbstractAction
import javax.swing.JComponent
import javax.swing.JList
import javax.swing.JScrollPane
import javax.swing.JTable
import javax.swing.JTextField
import javax.swing.JTree
import javax.swing.KeyStroke
import javax.swing.SwingUtilities

private const val FIRST_FOCUS = "insight.firstFocus"
private const val ITEM_FOCUS = "insight.itemFocus"
private val restoringFocus = Collections.newSetFromMap(WeakHashMap<Component, Boolean>())
private var lastRestoredFocus: WeakReference<Component>? = null

internal fun requestRestoredFocus(target: Component): Boolean {
    restoringFocus += target
    lastRestoredFocus = WeakReference(target)
    val accepted = target.requestFocusInWindow()
    if (!accepted) {
        restoringFocus -= target
        if (lastRestoredFocus?.get() === target) lastRestoredFocus = null
    }
    return accepted
}

internal fun consumeRestoredFocus(component: Component): Boolean {
    val restored = restoringFocus.remove(component)
    if (!restored || lastRestoredFocus?.get() === component) {
        restoringFocus.clear()
        lastRestoredFocus = null
    }
    return restored
}

/**
 * Declares what takes the keyboard when the view under this component opens: its logical first item, such as a topic card,
 * a node or a tree. It must be a component that carries the view's keys. Null while the view has nothing to focus yet.
 */
internal fun <T : JComponent> T.firstFocus(target: () -> JComponent?): T = apply { putClientProperty(FIRST_FOCUS, target) }

/** Marks a chart or table that can take the keyboard when its view declares no [firstFocus]. */
internal fun JComponent.markItemFocus() = putClientProperty(ITEM_FOCUS, true)

/** The visible components under this one, itself included, outermost first. */
private fun Component.visibleTree(): Sequence<Component> =
    sequence {
        val queue = ArrayDeque<Component>().apply { add(this@visibleTree) }
        while (queue.isNotEmpty()) {
            val next = queue.removeFirst()
            yield(next)
            (next as? Container)?.components?.filterTo(queue) { it.isVisible }
        }
    }

private fun Component.canTakeFocus() = isFocusable && isEnabled

private fun JComponent.visibleWithin(root: Component): Boolean =
    generateSequence<Component>(this) { it.parent }.takeWhile { it !== root }.all { it.isVisible }

/** The logical first item of the view under this component; null while it shows none. */
internal fun Component.firstItem(): JComponent? {
    val shown = visibleTree().filterIsInstance<JComponent>().toList()
    return shown.firstNotNullOfOrNull { part ->
        @Suppress("UNCHECKED_CAST")
        (part.getClientProperty(FIRST_FOCUS) as? () -> JComponent?)
            ?.invoke()
            ?.takeIf { it.canTakeFocus() && SwingUtilities.isDescendingFrom(it, this) && it.visibleWithin(this) }
    }
        ?: shown.firstOrNull { it.getClientProperty(ITEM_FOCUS) == true && it.canTakeFocus() }
        ?: shown.firstOrNull { (it is JTree || it is JTable || it is JList<*>) && it.canTakeFocus() }
}

/** The [firstItem], or else a scroll pane, whose own keys scroll the view. */
internal fun Component.focusTarget(): JComponent? =
    firstItem() ?: visibleTree().filterIsInstance<JScrollPane>().filter { it.canTakeFocus() }.toList().let { panes ->
        panes.firstOrNull { pane -> pane.viewport?.let { it.viewSize.height > it.height } == true } ?: panes.firstOrNull()
    }

/**
 * Runs [change], which rebuilds content under [host], without losing the keyboard. Swing drops focus when the focused
 * component is removed, which leaves the view's keys dead and hides the editor tab from IDE actions such as Close Tab.
 *
 * When focus was lost it returns to the same component if it is back, else to the one of the same type and name, else to the
 * view's [focusTarget], else to [fallback]. Focus waiting on an empty page moves on to the first item once there is one.
 * Focus outside [host], or not disturbed by [change], stays where it is.
 */
internal fun <R> keepFocusWithin(
    host: JComponent,
    fallback: JComponent? = null,
    change: () -> R,
): R {
    val owner = KeyboardFocusManager.getCurrentKeyboardFocusManager().focusOwner
    if (owner == null || !SwingUtilities.isDescendingFrom(owner, host)) return change()
    val waiting = (owner === host || owner is JScrollPane) && host.firstItem() == null
    var removed = false
    val listener =
        HierarchyListener { event ->
            val flags = HierarchyEvent.PARENT_CHANGED or HierarchyEvent.DISPLAYABILITY_CHANGED
            if (event.changeFlags and flags.toLong() != 0L) removed = true
        }
    owner.addHierarchyListener(listener)
    val result =
        try {
            change()
        } finally {
            owner.removeHierarchyListener(listener)
        }
    val target =
        when {
            removed -> restoredFocus(host, owner) ?: fallback ?: host
            waiting -> host.firstItem()
            else -> null
        }
    if (target != null) requestRestoredFocus(target)
    return result
}

/** Where focus returns under [host] after its [owner] was removed. */
internal fun restoredFocus(
    host: JComponent,
    owner: Component,
): Component? {
    if (owner !== host && SwingUtilities.isDescendingFrom(owner, host) && owner.canTakeFocus()) {
        if (owner !is JComponent || owner.visibleWithin(host)) return owner
    }
    return owner.name?.let { name ->
        host.visibleTree().firstOrNull { it !== host && it.name == name && it.javaClass == owner.javaClass && it.canTakeFocus() }
    } ?: host.focusTarget()
}

/** Down in a query field moves on to the results it leads to, when there are any. */
internal fun JTextField.moveDownTo(results: () -> JComponent?) {
    getInputMap(JComponent.WHEN_FOCUSED).put(KeyStroke.getKeyStroke(KeyEvent.VK_DOWN, 0), "insight.focusResults")
    actionMap.put(
        "insight.focusResults",
        object : AbstractAction() {
            override fun actionPerformed(e: ActionEvent) {
                results()?.requestFocusInWindow()
            }
        },
    )
}

/** Takes the keyboard on a click too, for the charts of a page of their own; see [keyboardReachable]. */
internal fun <T : JComponent> T.focusOnPress(): T =
    apply {
        addMouseListener(
            object : MouseAdapter() {
                override fun mousePressed(e: MouseEvent) {
                    if (SwingUtilities.isLeftMouseButton(e)) requestFocusInWindow()
                }
            },
        )
    }

/**
 * Brings the keyboard into [page] on a click on this component while focus is elsewhere: Swing leaves focus where it was on a
 * click on a panel or a plain text, and IDE actions such as Close Tab then miss the page's tab.
 */
internal fun JComponent.focusOnBackgroundPress(page: () -> JComponent = { this }) {
    addMouseListener(
        object : MouseAdapter() {
            override fun mousePressed(e: MouseEvent) {
                val target = page()
                val owner = KeyboardFocusManager.getCurrentKeyboardFocusManager().focusOwner
                if (owner != null && SwingUtilities.isDescendingFrom(owner, target)) return
                (target.focusTarget() ?: target).requestFocusInWindow()
            }
        },
    )
}

/**
 * Hands focus that lands on this container on to its first item, as when the IDE chose the container before the content was
 * built. Shift+Tab may still pass through it, so the keyboard can leave the view.
 */
internal fun <T : JComponent> T.passFocusToFirstItem(): T =
    apply {
        addFocusListener(
            object : FocusAdapter() {
                override fun focusGained(e: FocusEvent) {
                    if (e.cause != FocusEvent.Cause.TRAVERSAL_BACKWARD) firstItem()?.takeIf { it !== e.component }?.requestFocusInWindow()
                }
            },
        )
    }
