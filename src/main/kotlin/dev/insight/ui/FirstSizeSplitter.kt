package dev.insight.ui

import com.intellij.ui.JBColor
import com.intellij.util.ui.JBUI
import java.awt.Cursor
import java.awt.Dimension
import java.awt.Graphics
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.SwingUtilities
import kotlin.math.roundToInt

/**
 * Two components side by side with a draggable divider, sized by the pixel width of the first one ([firstSize]) rather
 * than a proportion, so a remembered width survives rebuilding the view. With [keepFirstSize] the first component keeps
 * its width when the splitter is resized and the second one takes up the difference; without it both keep their
 * proportion. Layout respects both components' minimum widths when there is room for them. [onFirstSizeChanged] is
 * called whenever [firstSize] changes, by dragging, by resizing or by setting it.
 */
open class FirstSizeSplitter(
    val firstComponent: JComponent,
    val secondComponent: JComponent,
    initialFirstSize: Int,
    private val keepFirstSize: Boolean = true,
    private val onFirstSizeChanged: (Int) -> Unit = {},
) : JPanel(null) {
    /** Width of the divider between the components, in pixels. */
    var dividerWidth: Int = JBUI.scale(5)
        set(value) {
            field = value.coerceAtLeast(0)
            revalidate()
            repaint()
        }

    /** Requested width of [firstComponent], in pixels; layout clamps it to the available space. */
    var firstSize: Int = initialFirstSize.coerceAtLeast(0)
        set(value) {
            val size = value.coerceAtLeast(0)
            if (field == size) return
            field = size
            proportionWidth = 0
            onFirstSizeChanged(size)
            revalidate()
            repaint()
        }

    /** The width [firstSize] was set for, so a resize without [keepFirstSize] can keep its proportion; 0 before layout. */
    private var proportionWidth = 0

    private val divider =
        object : JComponent() {
            init {
                cursor = Cursor.getPredefinedCursor(Cursor.E_RESIZE_CURSOR)
                name = "first-size-splitter-divider"
            }

            override fun paintComponent(g: Graphics) {
                g.color = JBColor.border()
                g.fillRect(width / 2, 0, 1, height)
            }
        }

    init {
        isOpaque = false
        add(firstComponent)
        add(divider)
        add(secondComponent)
        val drag =
            object : MouseAdapter() {
                private var pressX = 0
                private var pressSize = 0

                override fun mousePressed(e: MouseEvent) {
                    pressX = SwingUtilities.convertPoint(divider, e.point, this@FirstSizeSplitter).x
                    pressSize = firstComponent.width
                }

                override fun mouseDragged(e: MouseEvent) {
                    val x = SwingUtilities.convertPoint(divider, e.point, this@FirstSizeSplitter).x
                    firstSize = clamp(pressSize + x - pressX, width)
                    proportionWidth = width
                }
            }
        divider.addMouseListener(drag)
        divider.addMouseMotionListener(drag)
    }

    /** [size] within the room left by the divider and the second component's minimum width, then the first one's minimum. */
    private fun clamp(
        size: Int,
        total: Int,
    ): Int {
        val available = (total - dividerWidth).coerceAtLeast(0)
        val max = (available - secondComponent.minimumSize.width).coerceAtLeast(0)
        val min = firstComponent.minimumSize.width.coerceAtMost(max)
        return size.coerceIn(min, max)
    }

    override fun doLayout() {
        val total = width
        if (total <= 0) return
        if (!keepFirstSize) {
            if (proportionWidth > 0 && proportionWidth != total) {
                val scaled = (firstSize.toDouble() * total / proportionWidth).roundToInt()
                firstSize = scaled
            }
            proportionWidth = total
        }
        val first = clamp(firstSize, total)
        val dividerSize = dividerWidth.coerceAtMost((total - first).coerceAtLeast(0))
        firstComponent.setBounds(0, 0, first, height)
        divider.setBounds(first, 0, dividerSize, height)
        secondComponent.setBounds(first + dividerSize, 0, (total - first - dividerSize).coerceAtLeast(0), height)
    }

    override fun getPreferredSize(): Dimension {
        if (isPreferredSizeSet) return super.getPreferredSize()
        val first = firstComponent.preferredSize
        val second = secondComponent.preferredSize
        val insets = insets
        return Dimension(
            firstSize + dividerWidth + second.width + insets.left + insets.right,
            maxOf(first.height, second.height) + insets.top + insets.bottom,
        )
    }

    override fun getMinimumSize(): Dimension {
        if (isMinimumSizeSet) return super.getMinimumSize()
        val first = firstComponent.minimumSize
        val second = secondComponent.minimumSize
        return Dimension(first.width + dividerWidth + second.width, maxOf(first.height, second.height))
    }
}
