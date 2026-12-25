package dev.insight.linkedtext

import com.intellij.openapi.util.Key
import com.intellij.ui.ClientProperty
import java.awt.Point
import javax.swing.JComponent
import javax.swing.JPopupMenu

internal val SELECTION_MENU = Key.create<(Point?) -> JPopupMenu?>("insight.summary.selectionMenu")
internal val SUMMARY_ENTRY_MENU = Key.create<() -> JPopupMenu>("insight.summary.entryMenu")

internal fun summaryEntryMenu(area: JComponent): (() -> JPopupMenu)? = ClientProperty.get(area, SUMMARY_ENTRY_MENU)

/** A fresh copy of the entry menu given to [area], or null when it has none. */
internal fun summaryEntryMenuItems(area: JComponent): JPopupMenu? = summaryEntryMenu(area)?.invoke()?.takeIf { it.componentCount > 0 }

/** Whether [area] shows a traced summary's word menu, which includes its link items. */
internal fun hasSelectionMenu(area: JComponent): Boolean = ClientProperty.get(area, SELECTION_MENU) != null
