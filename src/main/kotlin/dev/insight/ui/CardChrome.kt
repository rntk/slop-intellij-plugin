package dev.insight.ui

import com.intellij.ide.ui.UISettings
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.components.panels.VerticalLayout
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import java.awt.BasicStroke
import java.awt.Color
import java.awt.Component
import java.awt.Dimension
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.GridBagLayout
import java.awt.Insets
import java.awt.RenderingHints
import java.awt.geom.RoundRectangle2D
import javax.swing.BorderFactory
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.border.Border

/**
 * Shared visual tokens, rounded card borders, and empty-state chrome so cards and panels share a cohesive
 * IntelliJ-native appearance instead of mixing sharp 1px boxes with rounded surfaces.
 */
internal object CardChrome {
    const val CORNER_ARC = 10
    const val READABLE_PROSE_MAX_WIDTH = 720

    val SURFACE_BACKGROUND: Color = JBColor.namedColor("InsightCard.background", JBColor(0xFFFFFF, 0x2B2D30))
    val ELEVATED_BACKGROUND: Color = JBColor.namedColor("InsightCard.elevatedBackground", JBColor(0xF7F8FA, 0x313338))
    val HEADER_BACKGROUND: Color = JBColor.namedColor("InsightCard.headerBackground", JBColor(0xF4F6FA, 0x2F3237))
    val HOVER_BACKGROUND: Color = JBColor.namedColor("InsightCard.hoverBackground", JBColor(0xEEF3FD, 0x393C42))
    val BORDER_COLOR: Color = JBColor.namedColor("InsightCard.borderColor", JBColor.border())

    fun cardBorder(
        focused: Boolean = false,
        arc: Int = CORNER_ARC,
    ): Border =
        BorderFactory.createCompoundBorder(
            RoundedCardBorder(
                color = if (focused) JBUI.CurrentTheme.Focus.focusColor() else BORDER_COLOR,
                arc = JBUI.scale(arc),
                strokeWidth = JBUI.scale(if (focused) 2 else 1),
            ),
            JBUI.Borders.empty(1),
        )

    fun cardHeaderBorder(): Border =
        BorderFactory.createCompoundBorder(
            JBUI.Borders.customLineBottom(BORDER_COLOR),
            JBUI.Borders.empty(8, 12, 8, 8),
        )

    /** Caps [component]'s maximum width to keep prose comfortable to scan on wide monitors. */
    fun constrainProseWidth(
        component: JComponent,
        maxWidthDp: Int = READABLE_PROSE_MAX_WIDTH,
    ) {
        val maxPx = JBUI.scale(maxWidthDp)
        val current = component.maximumSize
        component.maximumSize = Dimension(maxPx, current?.height ?: Int.MAX_VALUE)
    }

    /** Creates a centered, keyboard-accessible empty state with an optional primary action button. */
    fun emptyState(
        title: String,
        message: String,
        actionLabel: String? = null,
        onAction: (() -> Unit)? = null,
    ): JComponent {
        val stack =
            JPanel(VerticalLayout(JBUI.scale(8))).apply {
                isOpaque = false
                border = JBUI.Borders.empty(24)
                add(
                    JLabel(title).apply {
                        font = JBFont.label().asBold().biggerOn(2f)
                        foreground = UIUtil.getLabelForeground()
                        alignmentX = Component.CENTER_ALIGNMENT
                    },
                )
                add(
                    JBTextArea(message).apply {
                        isEditable = false
                        isFocusable = false
                        isOpaque = false
                        lineWrap = true
                        wrapStyleWord = true
                        border = null
                        font = JBFont.label()
                        foreground = UIUtil.getContextHelpForeground()
                        preferredSize = Dimension(JBUI.scale(380), preferredSize.height)
                        constrainProseWidth(this, 420)
                    },
                )
                if (!actionLabel.isNullOrBlank() && onAction != null) {
                    add(
                        JButton(actionLabel).apply {
                            keyboardReachable()
                            accessibleAs(actionLabel, message)
                            addActionListener { onAction() }
                        },
                    )
                }
            }
        return JPanel(GridBagLayout()).apply {
            isOpaque = false
            accessibleAs(title, message)
            add(stack)
        }
    }
}

/** Antialiased rounded outline border. All dimensions are in already-scaled pixels. */
internal class RoundedCardBorder(
    private val color: Color,
    private val arc: Int,
    private val strokeWidth: Int,
) : Border {
    override fun paintBorder(
        c: Component,
        g: Graphics,
        x: Int,
        y: Int,
        width: Int,
        height: Int,
    ) {
        if (width <= strokeWidth || height <= strokeWidth) return
        val g2 = g.create() as Graphics2D
        try {
            UISettings.setupAntialiasing(g2)
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g2.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE)
            val sw = strokeWidth.toFloat()
            g2.color = color
            g2.stroke = BasicStroke(sw)
            val half = sw / 2f
            g2.draw(
                RoundRectangle2D.Float(
                    x + half,
                    y + half,
                    width - sw,
                    height - sw,
                    arc.toFloat(),
                    arc.toFloat(),
                ),
            )
        } finally {
            g2.dispose()
        }
    }

    override fun getBorderInsets(c: Component): Insets = Insets(strokeWidth, strokeWidth, strokeWidth, strokeWidth)

    override fun isBorderOpaque(): Boolean = false
}
