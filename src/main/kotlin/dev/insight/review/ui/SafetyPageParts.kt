package dev.insight.review.ui

import com.intellij.openapi.Disposable
import com.intellij.openapi.util.Disposer
import com.intellij.util.ui.JBUI
import dev.insight.ui.runOnEdtWithWriteIntent
import java.awt.Component
import java.awt.Container
import java.awt.Dimension
import java.awt.LayoutManager
import javax.swing.Timer

/** Runs [refresh] at most once per [delayMs] however often [request] is called, so a busy run cannot flood the EDT. */
internal class SafetyRefresh(
    parent: Disposable,
    delayMs: Int = 150,
    private val refresh: () -> Unit,
) {
    // Not restarted by further requests: a run that reports faster than the delay would then never show anything.
    private val timer = Timer(delayMs) { runOnEdtWithWriteIntent { refresh() } }.apply { isRepeats = false }

    init {
        Disposer.register(parent) { timer.stop() }
    }

    fun request() {
        if (!timer.isRunning) timer.start()
    }

    fun now() {
        timer.stop()
        refresh()
    }
}

/**
 * One row of a leading component, a growing field and controls. When they do not fit, the controls move below and wrap, so
 * nothing is cut off in a narrow tab. The first child is the lead and the second the field.
 */
internal class SafetyHeaderLayout(
    private val minFieldWidth: Int = 140,
) : LayoutManager {
    private val gap get() = JBUI.scale(6)

    override fun addLayoutComponent(
        name: String?,
        component: Component,
    ) = Unit

    override fun removeLayoutComponent(component: Component) = Unit

    override fun minimumLayoutSize(parent: Container) = Dimension(0, arrange(parent, apply = false))

    override fun preferredLayoutSize(parent: Container) = Dimension(parent.width, arrange(parent, apply = false))

    override fun layoutContainer(parent: Container) {
        arrange(parent, apply = true)
    }

    /** The height needed at the parent's width; places the children when [apply] is set. */
    private fun arrange(
        parent: Container,
        apply: Boolean,
    ): Int {
        val insets = parent.insets
        val shown = parent.components.filter { it.isVisible }
        if (shown.size < 2) return insets.top + insets.bottom
        val width = (parent.width - insets.left - insets.right).coerceAtLeast(0)
        val (lead, field) = shown
        val controls = shown.drop(2)
        val leadWidth = minOf(lead.preferredSize.width, width)
        val controlsWidth = controls.sumOf { it.preferredSize.width + gap }
        val single = width == 0 || leadWidth + gap + JBUI.scale(minFieldWidth) + controlsWidth <= width
        var y = insets.top
        var rowHeight =
            maxOf(
                lead.preferredSize.height,
                field.preferredSize.height,
                if (single) controls.maxOfOrNull { it.preferredSize.height } ?: 0 else 0,
            )

        fun place(
            component: Component,
            x: Int,
            componentWidth: Int,
        ) {
            if (!apply) return
            val height = component.preferredSize.height
            component.setBounds(insets.left + x, y + (rowHeight - height) / 2, componentWidth.coerceAtLeast(0), height)
        }
        place(lead, 0, leadWidth)
        place(field, leadWidth + gap, width - leadWidth - gap - if (single) controlsWidth else 0)
        var x = if (single) width - controlsWidth + gap else 0
        if (!single) {
            y += rowHeight + gap
            rowHeight = controls.maxOf { it.preferredSize.height }
        }
        for (control in controls) {
            val size = minOf(control.preferredSize.width, width)
            if (!single && x > 0 && x + size > width) {
                x = 0
                y += rowHeight + gap
            }
            place(control, x, size)
            x += size + gap
        }
        return y + rowHeight + insets.bottom
    }
}
