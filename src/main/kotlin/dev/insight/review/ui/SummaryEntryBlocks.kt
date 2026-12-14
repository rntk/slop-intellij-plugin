package dev.insight.review.ui

import com.intellij.ui.JBColor
import java.awt.BasicStroke
import java.awt.Color
import java.awt.Component
import java.awt.Container
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.Insets
import java.awt.RenderingHints
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.SwingUtilities
import javax.swing.border.EmptyBorder

/** Colors that separate summary entries in the Outline and Explorer without competing with their prose. */
internal object SummaryEntryStyle {
    /** A section's card: a top-level folder in the outline, a folder or the file list on an explorer page. */
    val SECTION_BACKGROUND = JBColor(Color(0xF7F8FA), Color(0x2B2D30))
    val SECTION_BORDER = JBColor(Color(0xE3E5EA), Color(0x3C3F44))

    /** The bar that marks the scope or page summary as the lead of what follows. */
    val LEAD_ACCENT = JBColor(Color(0x3574F0), Color(0x548AF7))
    val LEAD_BACKGROUND = JBColor(Color(0xF2F6FE), Color(0x25324D))

    /** Tree guide lines that tie nested entries to their folder. */
    val RAIL = JBColor(Color(0xD5D8DE), Color(0x45484D))
    val CHIP_BACKGROUND = JBColor(Color(0xEBECF0), Color(0x393B40))
    val SEPARATOR = JBColor(Color(0xEBECF0), Color(0x393B40))
}

/**
 * A rounded card around a group of entries, leaving [marginBottom] pixels below it so cards read as separate blocks.
 * [fill] and [line] default to the section colors.
 */
internal open class SummarySection(
    layout: java.awt.LayoutManager,
    private val arc: Int,
    private val marginBottom: Int,
    private val fill: Color = SummaryEntryStyle.SECTION_BACKGROUND,
    private val line: Color? = SummaryEntryStyle.SECTION_BORDER,
) : JPanel(layout) {
    init {
        isOpaque = false
    }

    override fun paintComponent(g: Graphics) {
        val g2 = g.create() as Graphics2D
        try {
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            val h = height - marginBottom
            g2.color = fill
            g2.fillRoundRect(0, 0, width - 1, h - 1, arc, arc)
            line?.let {
                g2.color = it
                g2.drawRoundRect(0, 0, width - 1, h - 1, arc, arc)
            }
        } finally {
            g2.dispose()
        }
        super.paintComponent(g)
    }
}

/** A lead block: an accent bar on the left and a faint tint, so the summary above its entries reads as their headline. */
internal class SummaryLead(
    layout: java.awt.LayoutManager,
    private val bar: Int,
    private val arc: Int,
    private val marginBottom: Int,
) : JPanel(layout) {
    init {
        isOpaque = false
    }

    override fun paintComponent(g: Graphics) {
        val g2 = g.create() as Graphics2D
        try {
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            val h = height - marginBottom
            g2.color = SummaryEntryStyle.LEAD_BACKGROUND
            g2.fillRoundRect(0, 0, width, h, arc, arc)
            g2.color = SummaryEntryStyle.LEAD_ACCENT
            g2.fillRoundRect(0, 0, bar * 2, h, bar, bar)
            g2.fillRect(bar, 0, bar, h)
        } finally {
            g2.dispose()
        }
        super.paintComponent(g)
    }
}

/**
 * Padding with tree guide lines: one vertical line per ancestor level at [centers], so nested entries visibly hang from
 * their folder. The lines span the whole row, so consecutive rows join them up.
 */
internal class SummaryRailBorder(
    top: Int,
    left: Int,
    bottom: Int,
    right: Int,
    private val centers: List<Int>,
    private val stroke: Float,
) : EmptyBorder(top, left, bottom, right) {
    override fun paintBorder(
        c: Component,
        g: Graphics,
        x: Int,
        y: Int,
        width: Int,
        height: Int,
    ) {
        if (centers.isEmpty()) return
        val g2 = g.create() as Graphics2D
        try {
            g2.color = SummaryEntryStyle.RAIL
            g2.stroke = BasicStroke(stroke)
            for (center in centers) g2.drawLine(x + center, y, x + center, y + height)
        } finally {
            g2.dispose()
        }
    }

    override fun isBorderOpaque() = false
}

/** A small rounded tag for counts and file facts beside an entry's name. */
internal class SummaryChip(
    text: String,
    private val padX: Int,
    private val padY: Int,
) : JLabel(text) {
    init {
        isOpaque = false
        border = EmptyBorder(padY, padX, padY, padX)
    }

    override fun paintComponent(g: Graphics) {
        val g2 = g.create() as Graphics2D
        try {
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g2.color = SummaryEntryStyle.CHIP_BACKGROUND
            g2.fillRoundRect(0, 0, width, height, height, height)
        } finally {
            g2.dispose()
        }
        super.paintComponent(g)
    }
}

/**
 * Entry actions that appear while the pointer is over their entry or it is selected. The panel keeps the size it has with
 * every action shown, so revealing them never moves the entry's text.
 */
internal class SummaryHoverActions(
    gap: Int,
) : JPanel(FlowLayout(FlowLayout.RIGHT, gap, 0)) {
    private var fixed: Dimension? = null

    /** Pinned entries, such as the selected one, keep their actions shown. */
    var pinned = false
        set(value) {
            field = value
            reveal(value)
        }

    init {
        isOpaque = false
    }

    /** Measures the panel with every action and hides them until the entry is hovered. */
    fun freeze() {
        fixed = super.getPreferredSize()
        reveal(pinned)
    }

    fun reveal(shown: Boolean) {
        val visible = shown || pinned
        components.forEach { it.isVisible = visible }
        repaint()
    }

    override fun getPreferredSize(): Dimension = fixed ?: super.getPreferredSize()

    override fun getMinimumSize(): Dimension = preferredSize
}

/**
 * Shows [actions] while the pointer is over [row]. Only [targets] (components that already take the row's clicks or have
 * listeners of their own) get the listener, so components without one keep passing clicks to the row.
 */
internal fun installHoverReveal(
    row: JComponent,
    actions: SummaryHoverActions,
    targets: List<Component>,
) {
    val hover =
        object : MouseAdapter() {
            override fun mouseEntered(e: MouseEvent) = actions.reveal(true)

            override fun mouseExited(e: MouseEvent) {
                // Moving onto a child fires an exit on its parent; only leaving the row hides the actions.
                SwingUtilities.invokeLater { if (row.getMousePosition(true) == null) actions.reveal(false) }
            }
        }
    (listOf<Component>(row) + targets + actions.components).distinct().forEach { it.addMouseListener(hover) }
}

/**
 * Summary prose limited to [lines] lines. The full text stays in [area] so word tracing, review marks and offsets keep
 * working; only its visible height is cut. [clamped] tells whether anything was cut.
 */
internal class ClampedSummary(
    private val area: JComponent,
    private val lines: Int,
) : JPanel(null) {
    init {
        isOpaque = false
        add(area)
    }

    private val limit: Int
        get() {
            val metrics = area.getFontMetrics(area.font)
            val insets: Insets = area.insets
            return metrics.height * lines + insets.top + insets.bottom
        }

    val clamped: Boolean get() = area.preferredSize.height > limit + 1

    override fun getPreferredSize(): Dimension {
        val full = area.preferredSize
        return Dimension(full.width, minOf(full.height, limit))
    }

    override fun getMinimumSize(): Dimension = preferredSize

    override fun doLayout() {
        area.setBounds(0, 0, width, area.preferredSize.height)
    }
}

internal fun descendantsOfComponent(component: Container): List<Component> =
    component.components.flatMap { listOf(it) + ((it as? Container)?.let(::descendantsOfComponent) ?: emptyList()) }
