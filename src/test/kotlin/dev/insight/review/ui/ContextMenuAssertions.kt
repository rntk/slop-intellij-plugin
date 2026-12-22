package dev.insight.review.ui

import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import javax.swing.JComponent
import javax.swing.JMenuItem
import javax.swing.JPopupMenu
import javax.swing.event.PopupMenuEvent

internal fun assertHasContextMenu(component: JComponent) = assertHasContextMenu(component.componentPopupMenu, component.name)

internal fun assertHasContextMenu(
    menu: JPopupMenu?,
    name: String?,
) {
    assertNotNull("Expected popup menu on $name", menu)
    if (menu!!.componentCount == 0) {
        menu.popupMenuListeners.forEach { it.popupMenuWillBecomeVisible(PopupMenuEvent(menu)) }
    }
    assertTrue(
        "Expected summary-action:Context in popup menu of $name",
        menu.components.filterIsInstance<JMenuItem>().any { it.name == "summary-action:Context" },
    )
}

/** Topic cards, files and margin notes of the Document all offer Context. */
internal fun assertDocumentContextMenus(panel: ChangeTopicsPanel) {
    panel.animated = false
    assertHasContextMenu(panel.entryMenu(panel.railKeys.first { it.startsWith("0:") }), "topic card")
    assertHasContextMenu(panel.entryMenu("file:${panel.sectionPath(0)}"), "file")
    if (panel.width <= 0) panel.setSize(1200, 800)
    panel.focusFile(0)
    assertHasContextMenu(panel.shownNote()!!)
}
