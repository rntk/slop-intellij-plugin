package dev.insight.chat

import dev.insight.linkedtext.LinkedTextPane
import java.awt.Component
import java.awt.Container
import java.awt.Dimension
import java.awt.KeyboardFocusManager
import java.awt.Point
import java.awt.event.HierarchyEvent
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.JScrollPane
import javax.swing.SwingUtilities
import javax.swing.text.JTextComponent

/**
 * The body of a transcript row, made by [build] only while [ViewportBodies] keeps it live. While released it holds no text
 * component and reserves its last height, or one estimated from [text] before it was first built.
 */
internal class DeferredBody(
    val text: String,
    private val build: () -> JComponent,
) : JPanel(WidthPropagatingStackLayout()) {
    /** The built component; null while released. */
    var content: JComponent? = null
        private set
    private var lastSize: Dimension? = null
    internal val usesReservedSize: Boolean
        get() {
            val shown = content
            return shown == null || (shown is LinkedTextPane && !shown.hasRenderedMarkdown)
        }

    /** The width the content needed unwrapped, kept while released so horizontal scrolling does not come and go. */
    var reservedMinWidth: Int = 0
        private set

    init {
        isOpaque = false
    }

    fun materialize() {
        if (content != null) return
        content = build().also(::add)
        revalidate()
        repaint()
    }

    fun release() {
        if (content == null) return
        if (!usesReservedSize) {
            // Rendering may have finished since the last layout. Measure the rendered body at the current width.
            if (width > 0) {
                val measured = preferredSize.height
                if (measured > 0) lastSize = Dimension(width, measured)
            }
            reservedMinWidth = componentMinUnwrappedWidth(this)
        }
        content = null
        removeAll()
        revalidate()
        repaint()
    }

    /** Whether releasing the body would lose the reader's text selection or the keyboard focus. */
    fun inUse(): Boolean {
        val shown = content ?: return false
        val focused = KeyboardFocusManager.getCurrentKeyboardFocusManager().focusOwner
        return (focused != null && SwingUtilities.isDescendingFrom(focused, shown)) || hasSelection(shown)
    }

    private fun hasSelection(component: Component): Boolean =
        (component is JTextComponent && component.selectionStart != component.selectionEnd) ||
            (component is Container && component.components.any(::hasSelection))

    override fun getPreferredSize(): Dimension {
        if (!usesReservedSize || isPreferredSizeSet) return super.getPreferredSize()
        val last = lastSize
        val height =
            when {
                last == null -> estimatedTextHeight(text, width, getFontMetrics(font).averageCharWidth(), getFontMetrics(font).height)
                width <= 0 || width == last.width -> last.height
                else -> (last.height.toLong() * last.width / width).toInt().coerceAtLeast(1)
            }
        return Dimension(width, height)
    }

    private fun java.awt.FontMetrics.averageCharWidth(): Int = charWidth('n').coerceAtLeast(1)
}

/** The height [text] takes wrapped at [width], from its line lengths alone. */
internal fun estimatedTextHeight(
    text: String,
    width: Int,
    charWidth: Int,
    lineHeight: Int,
): Int {
    val perLine = if (width > 0) (width / charWidth).coerceAtLeast(1) else Int.MAX_VALUE
    val lines = text.lineSequence().sumOf { line -> if (line.isEmpty()) 1 else (line.length - 1) / perLine + 1 }
    return lines * lineHeight
}

/**
 * Keeps the [DeferredBody] of each row of [transcript] live only near the viewport of [scroll], so a long list holds text
 * components for a few screens rather than for every row. The first visible row stays in place while bodies above it change
 * height, or the end does when [followEnd] and it is shown. Without a laid-out viewport only a few rows are built: the last
 * ones when [followEnd], else the first. Use on the EDT, outside layout.
 */
internal class ViewportBodies(
    private val scroll: JScrollPane,
    private val transcript: Container,
    private val followEnd: Boolean,
    private val active: () -> Boolean = { true },
    private val bodyOf: (Component) -> DeferredBody?,
) {
    private var updating = false
    private var scheduled = false

    private class Anchor(
        val row: Component,
        val offset: Int,
    )

    init {
        // Scrolling and layout both report here; layout must finish before rows change.
        scroll.viewport.addChangeListener { schedule() }
        scroll.addHierarchyListener { event ->
            if (event.changeFlags and HierarchyEvent.SHOWING_CHANGED.toLong() != 0L && scroll.isShowing) schedule()
        }
    }

    private fun schedule() {
        if (updating || scheduled) return
        scheduled = true
        SwingUtilities.invokeLater {
            scheduled = false
            update()
        }
    }

    /**
     * Lays the rows out and builds or releases bodies for the current position. [toEnd] scrolls to the end; without
     * [keepPosition], as after the rows were replaced, the scroll offset is left alone instead of following a row.
     */
    fun update(
        toEnd: Boolean = false,
        keepPosition: Boolean = true,
    ) {
        if (updating || !active()) return
        updating = true
        try {
            val atEnd = toEnd || (followEnd && isScrollAtBottom(scroll))
            val anchor = if (atEnd || !keepPosition) null else firstVisibleRow()
            for (pass in 0 until MAX_PASSES) {
                scroll.validate()
                // A scroll pane without a peer never becomes valid, and its rows have no meaningful bounds.
                if (!scroll.isValid || scroll.viewport.height <= 0) {
                    showWithoutLayout()
                    return
                }
                restorePosition(atEnd, anchor)
                if (!syncBodies()) return
            }
            scroll.validate()
            restorePosition(atEnd, anchor)
        } finally {
            updating = false
        }
    }

    private fun firstVisibleRow(): Anchor? {
        val top = scroll.viewport.viewPosition.y
        val row = transcript.components.firstOrNull { it.isVisible && it.height > 0 && it.y + it.height > top } ?: return null
        return Anchor(row, row.y - top)
    }

    private fun restorePosition(
        atEnd: Boolean,
        anchor: Anchor?,
    ) {
        val viewport = scroll.viewport
        val last = (transcript.height - viewport.height).coerceAtLeast(0)
        val y =
            when {
                atEnd -> last
                anchor != null && anchor.row.parent === transcript -> (anchor.row.y - anchor.offset).coerceIn(0, last)
                else -> return
            }
        if (viewport.viewPosition.y != y) viewport.viewPosition = Point(viewport.viewPosition.x, y)
    }

    private fun syncBodies(): Boolean {
        val screen = scroll.viewport.height
        val top = scroll.viewport.viewPosition.y
        val bottom = top + screen
        var changed = false
        for (row in transcript.components) {
            val body = bodyOf(row) ?: continue
            val distance = maxOf(top - (row.y + row.height), row.y - bottom, 0)
            if (body.content == null) {
                if (distance <= screen) {
                    body.materialize()
                    changed = true
                }
            } else if (distance > screen * RELEASE_SCREENS && !body.inUse()) {
                body.release()
                changed = true
            }
        }
        return changed
    }

    private fun showWithoutLayout() {
        val bodies = transcript.components.mapNotNull(bodyOf)
        val shown = if (followEnd) bodies.takeLast(ROWS_WITHOUT_LAYOUT) else bodies.take(ROWS_WITHOUT_LAYOUT)
        shown.forEach(DeferredBody::materialize)
    }

    internal companion object {
        /** Rows built before the list has a size. */
        const val ROWS_WITHOUT_LAYOUT = 12

        /** Bodies are built within one screen of the viewport and released past this many, so small scrolls rebuild nothing. */
        private const val RELEASE_SCREENS = 3

        /** Built bodies can be shorter than their estimates and bring more rows near the viewport. */
        private const val MAX_PASSES = 4
    }
}
