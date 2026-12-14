package dev.insight.diff

import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.panels.VerticalLayout
import com.intellij.util.ui.JBFont
import dev.insight.review.SummaryNode
import dev.insight.review.ui.ChangeSummariesViewState
import dev.insight.review.ui.ChangeSummaryActions
import dev.insight.review.ui.ClampedSummary
import dev.insight.review.ui.WrappedSummaryText
import dev.insight.ui.zoomScaled
import dev.insight.ui.zoomed
import java.awt.Font
import javax.swing.JPanel

/**
 * A summary in Diff mode, clamped to [lines] until the reader asks for more. The choice is kept per entry in
 * [ChangeSummariesViewState.unclamped], so it survives rebuilds; toggling relays out in place and keeps the scroll position.
 */
internal class SummaryDiffProse(
    private val node: SummaryNode,
    text: String,
    private val lines: Int,
    font: Font,
    wrapWidth: Int,
    private val state: ChangeSummariesViewState,
    actions: ChangeSummaryActions,
    zoom: Double,
    /** Prefixes the names of the prose and its toggle, so the sticky copy of a header stays apart from the one in the list. */
    key: String = "summary-diff",
    /** Called after the reader shows more or less, so other copies of the same summary can follow. */
    private val onToggle: () -> Unit = {},
    /** Keeps a sticky copy clamped to [lines] even when the entry is expanded in [ChangeSummariesViewState.unclamped]. */
    private val forceClamped: Boolean = false,
) : JPanel(VerticalLayout(zoomScaled(2, zoom))) {
    internal val area =
        WrappedSummaryText(text, wrapWidth, font, emptyMap()).also { area ->
            area.name = "$key-prose:${node.identity}"
            actions.installTextLinks(area, node, text)
            actions.review?.decorate(area, node)
        }
    private val clamp = ClampedSummary(area, lines)
    private val more =
        ActionLink("Show more") {
            if (!state.unclamped.remove(node.identity)) state.unclamped += node.identity
            sync()
            onToggle()
        }.apply {
            name = "$key-more:${node.identity}"
            this.font = JBFont.small().zoomed(zoom)
        }

    init {
        isOpaque = false
        sync()
    }

    internal val expanded: Boolean get() = node.identity in state.unclamped

    /** Rewraps the prose at [width], as when the pane is resized, and shows the toggle only while there is more to show. */
    fun wrapAt(width: Int) {
        if (width == wrapped) return
        wrapped = width
        area.wrapAt(width)
        sync()
    }

    private var wrapped = wrapWidth

    /** Shows the prose clamped or whole, as [ChangeSummariesViewState.unclamped] says. */
    fun sync() {
        removeAll()
        if (expanded && !forceClamped) {
            add(area)
        } else {
            if (area.parent !== clamp) clamp.add(area)
            add(clamp)
        }
        more.text = if (expanded) "Show less" else "Show more"
        if (expanded || clamp.clamped) add(more)
        revalidate()
        repaint()
    }
}
