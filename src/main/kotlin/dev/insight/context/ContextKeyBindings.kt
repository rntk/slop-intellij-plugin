package dev.insight.context

import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CustomShortcutSet
import com.intellij.openapi.actionSystem.KeyboardShortcut
import com.intellij.openapi.actionSystem.Shortcut
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.ui.awt.RelativePoint
import java.awt.Point
import java.awt.Rectangle
import java.awt.event.KeyEvent
import javax.swing.JComponent
import javax.swing.KeyStroke

/** The action id of the Context picker, whose keymap shortcut opens the picker inside plugin views too. */
const val PICK_CONTEXT_ACTION_ID = "Insight.PickContext"

/**
 * Keyboard access to context menus and the Context picker for a view whose items are drawn or laid out by hand, so the
 * platform cannot find the item under focus: the menu keys (the context-menu key and the keymap's Show Context Menu, usually
 * Shift+F10) call [showMenu], and the Context picker's shortcut (Alt+Shift+K by default) calls [showPicker], both while
 * focus is in [component]. Each callback receives where to anchor its popup, the focused item's bounds from [focusedBounds]
 * in [component] coordinates, or the component's center when nothing is focused.
 */
internal fun installContextKeys(
    component: JComponent,
    focusedBounds: () -> Rectangle? = { null },
    showMenu: ((RelativePoint) -> Unit)? = null,
    showPicker: ((RelativePoint) -> Unit)? = null,
) {
    fun anchor(): RelativePoint {
        val bounds = focusedBounds()
        val point =
            bounds?.let { Point(it.x + minOf(it.width, 24), it.y + it.height) }
                ?: Point(component.width / 2, component.height / 2)
        return RelativePoint(component, point)
    }
    val actionManager = if (ApplicationManager.getApplication() != null) ActionManager.getInstance() else null
    if (showMenu != null) {
        val menuShortcuts =
            actionManager
                ?.getAction("ShowPopupMenu")
                ?.shortcutSet
                ?.shortcuts
                .orEmpty()
                .toList() +
                KeyboardShortcut(KeyStroke.getKeyStroke(KeyEvent.VK_CONTEXT_MENU, 0), null)
        bind(component, menuShortcuts) { showMenu(anchor()) }
    }
    if (showPicker != null) {
        val pickerShortcuts =
            actionManager
                ?.getAction(PICK_CONTEXT_ACTION_ID)
                ?.shortcutSet
                ?.shortcuts
                .orEmpty()
                .toList()
        bind(component, pickerShortcuts) { showPicker(anchor()) }
    }
}

private fun bind(
    component: JComponent,
    shortcuts: List<Shortcut>,
    perform: () -> Unit,
) {
    if (shortcuts.isEmpty()) return
    object : DumbAwareAction() {
        override fun actionPerformed(e: AnActionEvent) {
            perform()
        }
    }.registerCustomShortcutSet(CustomShortcutSet(*shortcuts.distinct().toTypedArray()), component)
}
