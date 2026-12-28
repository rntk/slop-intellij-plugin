package dev.insight.settings.prompts

import com.intellij.ui.EditorTextField
import com.intellij.ui.components.JBTextArea
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import java.awt.Component
import java.awt.Container
import java.awt.Dimension
import java.awt.LayoutManager
import java.awt.Rectangle
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import javax.swing.JPanel
import javax.swing.Scrollable
import javax.swing.SwingConstants

/** Stacks components at the full width, each as high as its wrapped text needs at that width. */
internal class WrappingColumn(
    private val gap: Int,
) : JPanel(null),
    Scrollable {
    private var layoutWidth = -1

    init {
        isOpaque = false
        layout = ColumnLayout()
        addComponentListener(
            object : ComponentAdapter() {
                // The container above asked for the height before it set the new width.
                override fun componentResized(e: ComponentEvent) {
                    if (width != layoutWidth) {
                        layoutWidth = width
                        revalidate()
                    }
                }
            },
        )
    }

    override fun getScrollableTracksViewportWidth() = true

    override fun getScrollableTracksViewportHeight() = false

    override fun getPreferredScrollableViewportSize(): Dimension = preferredSize

    override fun getScrollableUnitIncrement(
        visible: Rectangle,
        orientation: Int,
        direction: Int,
    ) = getFontMetrics(font).height * 2

    override fun getScrollableBlockIncrement(
        visible: Rectangle,
        orientation: Int,
        direction: Int,
    ) = if (orientation == SwingConstants.VERTICAL) visible.height else visible.width

    private inner class ColumnLayout : LayoutManager {
        override fun preferredLayoutSize(parent: Container): Dimension {
            val shown = parent.components.filter { it.isVisible }
            val insets = parent.insets
            val available = parent.width - insets.left - insets.right
            val height = shown.sumOf { heightAt(it, available) } + JBUI.scale(gap) * (shown.size - 1).coerceAtLeast(0)
            return Dimension(
                (shown.maxOfOrNull { it.minimumSize.width } ?: 0) + insets.left + insets.right,
                height + insets.top + insets.bottom,
            )
        }

        override fun minimumLayoutSize(parent: Container): Dimension = preferredLayoutSize(parent)

        override fun layoutContainer(parent: Container) {
            val insets = parent.insets
            val available = parent.width - insets.left - insets.right
            var y = insets.top
            for (child in parent.components) {
                if (!child.isVisible) continue
                val height = heightAt(child, available)
                child.setBounds(insets.left, y, available, height)
                y += height + JBUI.scale(gap)
            }
        }

        private fun heightAt(
            child: Component,
            width: Int,
        ): Int {
            if (width <= 0) return child.preferredSize.height
            if (child.width != width || child.height == 0) child.setSize(width, child.height.coerceAtLeast(MEASURING_HEIGHT))
            layOut(child)
            return child.preferredSize.height
        }

        /** Gives wrapped text nested in plain panels its width too. */
        private fun layOut(child: Component) {
            if (child !is JPanel) return
            child.doLayout()
            if (child !is EditorTextField) child.components.forEach(::layOut)
        }

        override fun addLayoutComponent(
            name: String?,
            component: Component,
        ) = Unit

        override fun removeLayoutComponent(component: Component) = Unit
    }

    private companion object {
        const val MEASURING_HEIGHT = 1000
    }
}

/** Secondary text that wraps, unlike a label. */
internal fun wrappingText(text: String): JBTextArea =
    JBTextArea(text).apply {
        isEditable = false
        isFocusable = false
        isOpaque = false
        lineWrap = true
        wrapStyleWord = true
        border = JBUI.Borders.empty()
        font = JBUI.Fonts.smallFont()
        foreground = UIUtil.getContextHelpForeground()
    }
