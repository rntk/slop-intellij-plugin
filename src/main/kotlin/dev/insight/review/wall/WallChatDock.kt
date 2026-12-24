package dev.insight.review.wall

import com.intellij.openapi.Disposable
import com.intellij.openapi.ui.Splitter
import com.intellij.openapi.util.Disposer
import java.awt.BorderLayout
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.SwingUtilities

/**
 * Docks one chat window at a time in [component], below the caller's [header]. Each key's window is made when first shown.
 * Showing another key disposes the earlier windows, except those holding unsent text; conversations live in [WallChats].
 * With a [split], the dock is its second side while a chat is shown; without one the caller places [component]. EDT.
 */
internal class WallChatDock(
    /** The dock's panel, named and styled by the caller; its layout becomes a [BorderLayout]. */
    val component: JPanel,
    header: JComponent,
    private val split: Splitter? = null,
    /** Runs when the shown window asks to fold; a window that is no longer shown is ignored. */
    private val onClose: () -> Unit,
    private val focusInput: (WallChatPanel) -> Unit = { it.input.requestFocusInWindow() },
) : Disposable {
    private val windows = HashMap<String, WallChatPanel>()

    /** The key of the chat shown now, or null while none is. */
    var shownKey: String? = null
        private set

    val shownWindow: WallChatPanel? get() = shownKey?.let(windows::get)

    init {
        component.layout = BorderLayout()
        component.add(header, BorderLayout.NORTH)
    }

    /** The window under [key], while it is the last one shown or holds unsent text. */
    fun window(key: String): WallChatPanel? = windows[key]

    /** Shows the chat under [key] and focuses its input. [create] makes its window, which must fold through the given callback. */
    fun show(
        key: String,
        create: (onClose: () -> Unit) -> WallChatPanel,
    ) {
        val window = windows.getOrPut(key) { create { if (shownKey == key) onClose() } }
        val previous = shownWindow
        shownKey = key
        if (window.parent !== component) {
            previous?.let(component::remove)
            windows.releaseInactive { it == key }
            component.add(window, BorderLayout.CENTER)
        }
        if (split != null && split.secondComponent !== component) split.secondComponent = component
        refresh(component)
        // Later, so the dock is on the page by then; the chat may also have been folded or switched in the meantime.
        SwingUtilities.invokeLater { if (shownWindow === window) focusInput(window) }
    }

    /** Takes the shown window off the dock, and the dock off its [split]. The window is kept until another one is shown. */
    fun hide() {
        val previous = shownWindow
        shownKey = null
        previous?.let(component::remove)
        refresh(component)
        split?.let {
            it.secondComponent = null
            refresh(it)
        }
    }

    /** Hides the shown window and disposes every window without unsent text. */
    fun clear() {
        hide()
        windows.releaseInactive { false }
    }

    private fun refresh(target: JComponent) {
        target.revalidate()
        target.repaint()
    }

    override fun dispose() {
        shownKey = null
        windows.values.forEach(Disposer::dispose)
        windows.clear()
    }
}
