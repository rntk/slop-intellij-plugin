package dev.insight.diff.walk.ui

import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.insight.InsightBundle
import dev.insight.diff.walk.HunkStatus
import dev.insight.diff.walk.WalkCoverage
import dev.insight.ui.keyboardReachable
import dev.insight.ui.paintFocusRing
import java.awt.Cursor
import java.awt.Dimension
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.RenderingHints
import javax.swing.JButton
import javax.swing.JPanel

/** The coverage bar: a segment per status, sized by its hunks; clicking one shows those hunks in the list. */
internal class WalkCoverageBar(
    select: (HunkStatus) -> Unit,
) : JPanel(null) {
    private var segments: List<WalkCoverageSegment> = emptyList()
    private val buttons =
        WALK_COVERAGE_ORDER.associateWith { status ->
            object : JButton() {
                override fun paintComponent(g: Graphics) {
                    g.color = WalkCanvas.statusColor(status)
                    g.fillRect(0, 0, width, height)
                    paintFocusRing(g, this, arc = 4)
                }
            }.apply {
                isBorderPainted = false
                isOpaque = false
                isVisible = false
                cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
                keyboardReachable()
                addActionListener { select(status) }
            }
        }

    var coverage: WalkCoverage = WalkCoverage(0, emptyMap())
        set(value) {
            if (field == value) return
            field = value
            segments = walkCoverageSegments(value)
            val byStatus = segments.associateBy { it.status }
            buttons.forEach { (status, button) ->
                val segment = byStatus[status]
                button.isVisible = segment != null
                if (segment != null) {
                    button.accessibleContext.accessibleName = segment.label
                    button.accessibleContext.accessibleDescription = walkStatusTooltip(status)
                    button.toolTipText = "${segment.label}: ${walkStatusTooltip(status)}. Click to list them."
                }
            }
            toolTipText = walkCoverageText(value)
            getAccessibleContext().accessibleDescription = toolTipText
            revalidate()
            repaint()
        }

    init {
        name = "walkthrough-coverage"
        isOpaque = false
        getAccessibleContext().accessibleName = InsightBundle.message("walkthrough.coverage.accessible.name")
        toolTipText = walkCoverageText(coverage)
        getAccessibleContext().accessibleDescription = toolTipText
        preferredSize = Dimension(JBUI.scale(200), JBUI.scale(12))
        minimumSize = Dimension(JBUI.scale(60), JBUI.scale(12))
        buttons.values.forEach(::add)
    }

    override fun doLayout() {
        walkSegmentSpans(segments, width).forEachIndexed { index, span ->
            buttons.getValue(segments[index].status).setBounds(span.first, 0, span.last - span.first + 1, height)
        }
    }

    override fun paintComponent(g: Graphics) {
        val g2 = g.create() as Graphics2D
        try {
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g2.color = UIUtil.getPanelBackground().darker()
            g2.fillRoundRect(0, 0, width, height, height, height)
        } finally {
            g2.dispose()
        }
    }
}
