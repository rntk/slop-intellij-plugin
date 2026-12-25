package dev.insight.review.ui

import com.intellij.openapi.project.Project
import com.intellij.openapi.util.text.StringUtil
import dev.insight.linkedtext.LinkedTextPane
import dev.insight.linkedtext.ReportLink
import dev.insight.linkedtext.reportLinkAtOffset
import kotlinx.coroutines.CoroutineScope
import java.awt.Point
import javax.swing.JComponent
import javax.swing.plaf.TextUI
import javax.swing.text.Position

/** A report-linked summary measured at the width of the Atoms document or its preview card. */
internal class AtomSummaryPane(
    project: Project,
    scope: CoroutineScope,
    summary: String,
    width: Int,
) : LinkedTextPane(project, scope) {
    private var measurement: WrappedTextMeasurement? = null

    init {
        measurement = WrappedTextMeasurement(this, width)
        // Keep the summary readable while its Markdown and project links are processed.
        text = "<html><body>${StringUtil.escapeXmlEntities(summary).replace("\n", "<br>")}</body></html>"
    }

    fun wrapAt(width: Int) {
        measurement?.wrapAt(width)
    }

    override fun getPreferredSize() = measurement?.preferredSize() ?: super.getPreferredSize()

    fun linksOn(host: JComponent) = followerFor(host)

    /** A painted pane has no Swing mouse dispatch. Hit-test its anchor's character bounds in local pixels. */
    fun linkAtPoint(point: Point): ReportLink? {
        if (!contains(point)) return null
        val textUi = ui as TextUI
        val offset = viewToModel2D(point)
        for (index in offset downTo offset - 1) {
            if (index !in 0 until document.length) continue
            val link = reportLinkAtOffset(document, index, renderedLinks) ?: continue
            val start = textUi.modelToView2D(this, index, Position.Bias.Forward) ?: continue
            val end = textUi.modelToView2D(this, index + 1, Position.Bias.Backward) ?: continue
            if (start.y == end.y &&
                point.y >= start.y &&
                point.y < start.maxY &&
                point.x >= minOf(start.x, end.x) &&
                point.x < maxOf(start.x, end.x)
            ) {
                return link
            }
        }
        return null
    }
}
