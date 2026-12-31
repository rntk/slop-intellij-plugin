package dev.insight.diff.walk.ui

import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.insight.diff.walk.WalkHunk
import dev.insight.diff.walk.Walkthrough
import dev.insight.linkedtext.ReportLink
import dev.insight.review.lineLinkSpans
import java.awt.BasicStroke
import java.awt.Color
import java.awt.Font
import java.awt.Graphics2D
import java.awt.Rectangle
import java.awt.geom.RoundRectangle2D

/** Text smaller than this on screen is sketched as bars, or left out. */
internal const val WALK_MIN_TEXT_SIZE = 4.5f

/** What one paint of the canvas draws from, in canvas pixels at 100%, and the [hits] it fills. */
internal class WalkPaintFrame(
    val walkthrough: Walkthrough,
    /** Read only: which cards, arrows and groups are open, and the focused card. */
    val board: WalkBoard,
    val metrics: WalkCardMetrics,
    val codeFont: Font,
    val uiFont: Font,
    val smallFont: Font,
    val zoom: Double,
    /** The region under the pointer in the last paint. */
    val hover: WalkHit?,
    val hits: WalkHits,
    /** The part of the canvas in view. */
    val visible: Rectangle = Rectangle(Int.MIN_VALUE / 2, Int.MIN_VALUE / 2, Int.MAX_VALUE, Int.MAX_VALUE),
    /** Whether the cards are the skim column, which holds every change shown. */
    val skim: Boolean = false,
    /** Whether a change is viewed; null when the page tracks no marks. */
    val viewed: ((WalkHunk) -> Boolean)? = null,
)

internal fun walkCardFrame(
    g2: Graphics2D,
    rect: Rectangle,
    fill: Color,
    border: Color,
    focused: Boolean,
) {
    val arc = JBUI.scale(10).toDouble()
    val shape = RoundRectangle2D.Double(rect.x.toDouble(), rect.y.toDouble(), rect.width.toDouble(), rect.height.toDouble(), arc, arc)
    g2.color = fill
    g2.fill(shape)
    g2.color = if (focused) WALK_FOCUS_BORDER else border
    g2.stroke = BasicStroke(JBUI.scale(if (focused) 2 else 1).toFloat())
    g2.draw(shape)
}

internal fun paintWalkLinkedText(
    g2: Graphics2D,
    metrics: WalkCardMetrics,
    hits: WalkHits,
    content: WalkNoteContent,
    left: Int,
    right: Int,
    top: Int,
    maxLines: Int = Int.MAX_VALUE,
    hit: (ReportLink, Rectangle) -> WalkHit,
) {
    val fm = metrics.ui
    val lines = metrics.linkedWrap(content.text, right - left)
    lines.take(maxLines).forEachIndexed { index, line ->
        val y = top + index * fm.height
        val baseline = y + fm.ascent
        var start = 0
        for (span in lineLinkSpans(line, content.links)) {
            val x = left + fm.stringWidth(line.text.substring(0, span.startCol))
            val end = left + fm.stringWidth(line.text.substring(0, span.endCol))
            g2.color = UIUtil.getLabelForeground()
            g2.drawString(line.text.substring(start, span.startCol), left + fm.stringWidth(line.text.take(start)), baseline)
            g2.color = JBUI.CurrentTheme.Link.Foreground.ENABLED
            g2.drawString(line.text.substring(span.startCol, span.endCol), x, baseline)
            g2.drawLine(x, baseline + 1, end - 1, baseline + 1)
            hits += hit(span.match.link, Rectangle(x, y, end - x, fm.height))
            start = span.endCol
        }
        g2.color = UIUtil.getLabelForeground()
        val tail = line.text.substring(start) + if (index == maxLines - 1 && lines.size > maxLines) "…" else ""
        g2.drawString(tail, left + fm.stringWidth(line.text.take(start)), baseline)
    }
}
