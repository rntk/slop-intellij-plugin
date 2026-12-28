package dev.insight.canvas

import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBScrollPane
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.insight.InsightBundle
import dev.insight.ui.FloatingPanel
import dev.insight.ui.keyboardReachable
import java.awt.BorderLayout
import java.awt.FlowLayout
import java.awt.Font
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.ScrollPaneConstants

/** One card of the trail from the root file to the current card. */
internal data class CanvasCrumb(
    val cardId: String,
    val title: String,
    val tooltip: String,
)

/** The crumbs of the cards on [trail] that are still open. The root card's names [rootPath]. */
internal fun canvasCrumbs(
    model: CanvasSessionModel,
    trail: List<String>,
    rootPath: String,
): List<CanvasCrumb> =
    trail.mapNotNull { id ->
        model.card(id)?.let { CanvasCrumb(id, it.title, "Move to ${if (id == CANVAS_ROOT) rootPath else describe(it)}") }
    }

/**
 * The trail floating over the canvas's top left corner. [onCrumb] follows a crumb to its card, and [onContext] opens the
 * context of the last one from the button given to it. Hidden until first shown.
 */
internal class CanvasTrailBar(
    private val onCrumb: (cardId: String) -> Unit,
    private val onContext: (cardId: String, button: JComponent) -> Unit,
) : FloatingPanel(BorderLayout()) {
    private val breadcrumbs =
        JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(4), 0)).apply {
            name = "canvas-breadcrumbs"
            isOpaque = false
        }
    private val scroll =
        JBScrollPane(
            breadcrumbs,
            ScrollPaneConstants.VERTICAL_SCROLLBAR_NEVER,
            ScrollPaneConstants.HORIZONTAL_SCROLLBAR_AS_NEEDED,
        ).apply {
            border = JBUI.Borders.empty()
            isOpaque = false
            viewport.isOpaque = false
        }

    /** The width that shows every crumb without scrolling. */
    val wantedWidth: Int get() = breadcrumbs.preferredSize.width + JBUI.scale(16)

    init {
        isVisible = false
        add(scroll, BorderLayout.CENTER)
    }

    /** The height at [width], with room for the scroll bar when the crumbs do not fit. */
    fun heightAt(width: Int): Int =
        breadcrumbs.preferredSize.height + JBUI.scale(8) +
            if (wantedWidth > width) scroll.horizontalScrollBar.preferredSize.height else 0

    /** Shows [crumbs], the last one as the current card, and with [offerContext] the button for its context. */
    fun show(
        crumbs: List<CanvasCrumb>,
        offerContext: Boolean,
    ) {
        breadcrumbs.removeAll()
        crumbs.forEachIndexed { index, crumb ->
            if (index > 0) breadcrumbs.add(JLabel("›").apply { foreground = UIUtil.getContextHelpForeground() })
            breadcrumbs.add(
                ActionLink(crumb.title) { onCrumb(crumb.cardId) }.apply {
                    name = "canvas-crumb"
                    keyboardReachable()
                    toolTipText = crumb.tooltip
                    if (index == crumbs.lastIndex) font = font.deriveFont(Font.BOLD)
                },
            )
        }
        crumbs.lastOrNull()?.takeIf { offerContext }?.let { crumb ->
            breadcrumbs.add(
                JButton(InsightBundle.message("canvas.context.open")).apply {
                    name = "canvas-open-context"
                    keyboardReachable()
                    addActionListener { onContext(crumb.cardId, this) }
                },
            )
        }
        breadcrumbs.revalidate()
    }
}
