package dev.insight.review.ui

import com.intellij.openapi.Disposable
import com.intellij.openapi.util.Disposer
import com.intellij.ui.OnePixelSplitter
import com.intellij.util.ui.JBUI
import dev.insight.review.atoms.AtomChatFocus
import javax.swing.JComponent

/** Keeps the dock and its conversations while the Atoms document and its splitter are rebuilt. */
internal class AtomChatSplit(
    private val chats: () -> AtomChats?,
    private val reveal: (AtomChatFocus) -> Unit,
    private val onChanged: (Boolean) -> Unit,
) : Disposable {
    private var splitter: OnePixelSplitter? = null
    private var dock: AtomChatDock? = null
    val isOpen: Boolean get() = dock?.let { splitter?.secondComponent === it } == true
    val shownKey: String? get() = dock?.key?.takeIf { isOpen }

    /** The share of the width the document keeps. Null sizes the dock to its default width on first open. */
    private var proportion: Float? = null

    fun attach(
        reading: JComponent,
        enabled: Boolean,
    ): JComponent {
        val reopen = isOpen
        if (reopen) {
            splitter?.let {
                proportion = it.proportion
                it.secondComponent = null
            }
        }
        splitter =
            if (enabled) {
                OnePixelSplitter(false, proportion ?: DEFAULT_PROPORTION).apply {
                    name = "atoms-chat-split"
                    firstComponent = reading
                    setHonorComponentsMinimumSize(true)
                    if (reopen) secondComponent = dock
                }
            } else {
                null
            }
        return splitter ?: reading
    }

    fun open(focus: AtomChatFocus) {
        val chats = chats() ?: return
        val pane = dock ?: AtomChatDock(chats, onClose = ::close, reveal = reveal).also { dock = it }
        val split = splitter
        if (!isOpen && split != null) {
            split.secondComponent = pane
            split.proportion = proportion ?: defaultProportion(split.width)
        }
        pane.show(focus)
        onChanged(isOpen)
    }

    fun close() {
        if (!isOpen) return
        splitter?.let {
            proportion = it.proportion
            it.secondComponent = null
            it.revalidate()
        }
        onChanged(false)
    }

    fun toggle(focus: AtomChatFocus) {
        if (shownKey == focus.key) close() else open(focus)
    }

    private fun defaultProportion(width: Int): Float =
        if (width <= 0) DEFAULT_PROPORTION else (1f - JBUI.scale(AtomChatDock.WIDTH).toFloat() / width).coerceIn(0.4f, 0.85f)

    override fun dispose() {
        splitter?.secondComponent = null
        splitter = null
        dock?.let(Disposer::dispose)
        dock = null
    }

    private companion object {
        const val DEFAULT_PROPORTION = 0.68f
    }
}
