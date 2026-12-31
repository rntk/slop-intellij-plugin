package dev.insight.review.ui

import com.intellij.icons.AllIcons
import com.intellij.ide.ui.UISettings
import com.intellij.ui.JBColor
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.insight.review.safety.SafetySeverity
import dev.insight.ui.AccessibleCanvas
import dev.insight.ui.accessibleAs
import java.awt.BasicStroke
import java.awt.Color
import java.awt.Component
import java.awt.Dimension
import java.awt.FontMetrics
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.geom.Ellipse2D
import javax.swing.JList
import javax.swing.ListCellRenderer

internal fun safetySeverityColor(severity: SafetySeverity): Color =
    when (severity) {
        SafetySeverity.CRITICAL -> JBColor(0xB3141F, 0xFF6B6B)
        SafetySeverity.HIGH -> JBColor(0xD9541E, 0xF2915A)
        SafetySeverity.MEDIUM -> JBColor(0xC99A00, 0xE0BC4A)
        SafetySeverity.LOW -> JBColor(0x3574F0, 0x6B9BFA)
        SafetySeverity.INFO, SafetySeverity.UNRATED -> JBColor(0x818594, 0x9DA0A8)
    }

/**
 * Draws a finding on two lines: severity and title, then where it is and who reported it. It paints the text itself, which
 * keeps long lists fast, never reads tool text as HTML, and shortens a path from its start so that the line number stays.
 */
internal class SafetyFindingRenderer :
    AccessibleCanvas(),
    ListCellRenderer<SafetyListRow> {
    private var row: SafetyListRow? = null
    private var selected = false
    private var focused = false

    fun rowHeight(list: JList<*>): Int = 2 * list.getFontMetrics(list.font).height + JBUI.scale(8)

    override fun getListCellRendererComponent(
        list: JList<out SafetyListRow>,
        value: SafetyListRow?,
        index: Int,
        isSelected: Boolean,
        cellHasFocus: Boolean,
    ): Component {
        row = value
        selected = isSelected
        focused = list.hasFocus()
        font = list.font
        isEnabled = list.isEnabled
        accessibleAs(value?.toString().orEmpty())
        return this
    }

    // The list has a fixed row height and gives each row its own width.
    override fun getPreferredSize() = Dimension(JBUI.scale(200), 2 * getFontMetrics(font).height + JBUI.scale(8))

    override fun paintComponent(g: Graphics) {
        val g2 = g.create() as Graphics2D
        try {
            UISettings.setupAntialiasing(g2)
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g2.color = UIUtil.getListBackground(selected, focused)
            g2.fillRect(0, 0, width, height)
            when (val shown = row) {
                is SafetyGroupRow -> paintGroup(g2, shown)
                is SafetyFindingRow -> paintFinding(g2, shown)
                null -> Unit
            }
        } finally {
            g2.dispose()
        }
    }

    private fun paintGroup(
        g: Graphics2D,
        group: SafetyGroupRow,
    ) {
        val icon = if (group.expanded) AllIcons.General.ArrowDown else AllIcons.General.ArrowRight
        icon.paintIcon(this, g, JBUI.scale(4), (height - icon.iconHeight) / 2)
        g.font = JBFont.create(font).asBold()
        g.color = UIUtil.getListForeground(selected, focused)
        val metrics = g.fontMetrics
        val count = "  ${group.count}"
        val x = JBUI.scale(GROUP_TEXT_X)
        val label = fitStart(group.label, metrics, width - x - metrics.stringWidth(count) - JBUI.scale(8))
        val y = (height - metrics.height) / 2 + metrics.ascent
        g.drawString(label, x, y)
        g.color = secondary()
        g.drawString(count, x + metrics.stringWidth(label), y)
    }

    private fun paintFinding(
        g: Graphics2D,
        finding: SafetyFindingRow,
    ) {
        val item = finding.item
        val dismissed = item.dismissal != null
        val metrics = g.getFontMetrics(font)
        val top = JBUI.scale(4) + metrics.ascent
        val bottom = top + metrics.height
        val left = JBUI.scale(20)
        val right = width - JBUI.scale(8)

        val dot = JBUI.scale(8).toDouble()
        val shape = Ellipse2D.Double(left.toDouble(), top - metrics.ascent + (metrics.height - dot) / 2, dot, dot)
        g.color = safetySeverityColor(item.finding.severity)
        // Unrated is hollow: the tool gave no severity, which is not the same as a low one.
        g.stroke = BasicStroke(JBUI.scale(1.5f))
        if (dismissed || item.finding.severity == SafetySeverity.UNRATED) g.draw(shape) else g.fill(shape)

        val primary = if (dismissed && !selected) UIUtil.getLabelDisabledForeground() else UIUtil.getListForeground(selected, focused)
        val severityX = left + JBUI.scale(13)
        g.font = JBFont.create(font).asBold()
        val bold = g.fontMetrics
        g.color = primary
        g.drawString(finding.severity, severityX, top)
        val titleX = severityX + bold.stringWidth(finding.severity) + JBUI.scale(8)
        g.font = font
        g.drawString(fitEnd(finding.title, metrics, right - titleX), titleX, top)

        g.color = if (dismissed && !selected) UIUtil.getLabelDisabledForeground() else secondary()
        val note = if (dismissed) "Dismissed · ${finding.source}" else finding.source
        val source = fitEnd(note, metrics, (right - severityX) / 2)
        val sourceX = right - metrics.stringWidth(source)
        g.drawString(source, sourceX, bottom)
        g.drawString(fitStart(finding.location, metrics, sourceX - severityX - JBUI.scale(10)), severityX, bottom)
    }

    private fun secondary(): Color = if (selected) UIUtil.getListForeground(true, focused) else UIUtil.getContextHelpForeground()

    companion object {
        /** Clicks left of this fold a group. */
        const val GROUP_TEXT_X = 24
    }
}

/** The longest start of [text] that fits in [width], ending in "…" when it is cut. */
internal fun fitEnd(
    text: String,
    metrics: FontMetrics,
    width: Int,
): String = fit(text, metrics, width) { kept -> text.take(kept).trimEnd() + "…" }

/** The longest end of [text] that fits in [width], after a "…" when it is cut. */
internal fun fitStart(
    text: String,
    metrics: FontMetrics,
    width: Int,
): String = fit(text, metrics, width) { kept -> "…" + text.takeLast(kept) }

private fun fit(
    text: String,
    metrics: FontMetrics,
    width: Int,
    cut: (Int) -> String,
): String {
    // A title can be a whole minified line; measuring more than could ever fit would be wasted.
    if (text.length <= MAX_MEASURED && metrics.stringWidth(text) <= width) return text
    var low = 0
    var high = minOf(text.length, MAX_MEASURED)
    while (low < high) {
        val middle = (low + high + 1) / 2
        if (metrics.stringWidth(cut(middle)) <= width) low = middle else high = middle - 1
    }
    return if (low == 0) "" else cut(low)
}

private const val MAX_MEASURED = 1_000
