package dev.insight.review.ui

import com.intellij.ui.JBSplitter
import com.intellij.ui.components.JBTextArea
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import java.awt.KeyboardFocusManager
import java.awt.Point
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import javax.swing.AbstractListModel
import javax.swing.JList
import javax.swing.JTextArea
import javax.swing.JViewport

/*
 * View helpers of the Safety scanners and checks pages. Text from tools and models is untrusted, so everything that shows
 * it goes through components that never read HTML.
 */

/** Read-only wrapping text; unlike a label it never renders HTML. Make it focusable where the reader may want to copy. */
internal fun plainText(name: String): JBTextArea =
    JBTextArea().apply {
        this.name = name
        isEditable = false
        isFocusable = false
        isOpaque = false
        lineWrap = true
        wrapStyleWord = true
        border = JBUI.Borders.empty()
        font = JBFont.label()
        // The preferred height of wrapped text depends on the width, which is known only after a layout.
        addComponentListener(
            object : ComponentAdapter() {
                private var width = 0

                override fun componentResized(e: ComponentEvent) {
                    if (width == e.component.width) return
                    width = e.component.width
                    revalidate()
                }
            },
        )
    }

/** Lets Tab leave a text area: none of these texts needs a tab character. */
internal fun JTextArea.focusByTab() {
    setFocusTraversalKeys(KeyboardFocusManager.FORWARD_TRAVERSAL_KEYS, null)
    setFocusTraversalKeys(KeyboardFocusManager.BACKWARD_TRAVERSAL_KEYS, null)
}

/**
 * A side-by-side splitter that stacks its parts when it gets too narrow for both. Give both parts a minimum size: without one
 * a part can be squeezed to a sliver, and wrapped text that has no width yet asks for a very large height.
 */
internal fun adaptiveSplitter(
    proportion: Float,
    narrowBelow: Int = 640,
): JBSplitter =
    object : JBSplitter(false, proportion) {
        // Decided during layout, not on a resize event, so that the parts are never laid out in the wrong direction.
        override fun doLayout() {
            val narrow = width > 0 && width < JBUI.scale(narrowBelow)
            if (orientation != narrow) orientation = narrow
            super.doLayout()
        }
    }

/** A list model replaced as a whole, so a list of thousands of items gets one event per update. */
internal class ReplaceableListModel<T> : AbstractListModel<T>() {
    var items: List<T> = emptyList()
        private set

    override fun getSize(): Int = items.size

    override fun getElementAt(index: Int): T = items[index]

    fun replace(next: List<T>) {
        val old = items.size
        items = next
        if (old > next.size) fireIntervalRemoved(this, next.size, old - 1)
        if (next.size > old) fireIntervalAdded(this, old, next.size - 1)
        if (next.isNotEmpty() && old > 0) fireContentsChanged(this, 0, minOf(old, next.size) - 1)
    }
}

/**
 * Replaces the items while the reader's place stays: the selection follows its [key], and the item they look at stays where
 * it is on screen, also when new ones sort above it. A list scrolled to the top stays at the top.
 */
internal fun <T, K> JList<T>.replaceKeepingPlace(
    model: ReplaceableListModel<T>,
    next: List<T>,
    selectedKey: K?,
    key: (T) -> K,
) {
    val viewport = parent as? JViewport
    val top = viewport?.viewPosition?.y ?: 0
    var anchor: K? = null
    var offset = 0
    if (top > 0) {
        val visible = firstVisibleIndex..lastVisibleIndex
        val index = selectedIndex.takeIf { it in visible } ?: visible.first
        if (index in 0 until model.size) {
            anchor = key(model.getElementAt(index))
            offset = top - (getCellBounds(index, index)?.y ?: top)
        }
    }
    model.replace(next)
    val selected = selectedKey?.let { wanted -> next.indexOfFirst { key(it) == wanted } } ?: -1
    if (selected < 0) clearSelection() else selectedIndex = selected
    if (viewport == null || anchor == null) return
    val index = next.indexOfFirst { key(it) == anchor }
    val bounds = if (index < 0) null else getCellBounds(index, index)
    if (bounds != null) {
        setSize(width, preferredSize.height)
        viewport.viewPosition = Point(viewport.viewPosition.x, maxOf(0, bounds.y + offset))
    }
}
