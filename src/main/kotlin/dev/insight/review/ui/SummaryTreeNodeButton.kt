package dev.insight.review.ui

import com.intellij.ui.ColorUtil
import com.intellij.xml.util.XmlStringUtil
import java.awt.AlphaComposite
import java.awt.Color
import java.awt.Graphics
import java.awt.Graphics2D
import javax.swing.JButton
import javax.swing.JPopupMenu

private const val MAX_DIRECTORY = 48

/** The longest text shown on one line. */
private const val MAX_LINE = 60

/** A part's button; [alpha] fades it while it appears or leaves, and a [leaving] button no longer reacts. */
internal class SummaryTreeNodeButton : JButton() {
    var alpha = 1f
    var leaving = false

    /**
     * Makes this part's context menu when it is first asked for. Every resize or zoom tick makes the buttons again,
     * so building each menu eagerly made (and dropped) one popup per node per tick.
     */
    var menuFactory: (() -> JPopupMenu)? = null
    private var menu: JPopupMenu? = null

    override fun getComponentPopupMenu(): JPopupMenu? =
        menu ?: menuFactory?.invoke()?.also {
            menu = it
            menuFactory = null
        } ?: super.getComponentPopupMenu()

    override fun paint(g: Graphics) {
        if (alpha >= 1f) return super.paint(g)
        val faded = g.create() as Graphics2D
        faded.composite = AlphaComposite.SrcOver.derive(alpha.coerceIn(0f, 1f))
        super.paint(faded)
        faded.dispose()
    }
}

/**
 * A part's button text: its fold marker, heading, text and directory. Only a short text on its own stays plain; [cloud] is the
 * text's tag cloud HTML, when it is shown as one, and longer texts wrap at [wrapWidth].
 */
internal fun summaryTreeLabelText(
    node: SummaryLinkNode,
    folded: Boolean,
    cloud: String?,
    directoryColor: Color,
    wrapWidth: Int,
): String {
    val marker =
        if (node.expandable) {
            if (folded) {
                "▸ "
            } else {
                "▾ "
            }
        } else {
            ""
        }
    val directory = node.directory().let { if (it.length > MAX_DIRECTORY) "…" + it.takeLast(MAX_DIRECTORY - 1) else it }
    if (directory.isEmpty() &&
        node.text.length <= MAX_LINE &&
        cloud == null &&
        node.heading.isEmpty()
    ) {
        return marker + node.text
    }
    val width = if (node.text.length > MAX_LINE) " style='width:${wrapWidth}px'" else ""
    val below =
        if (directory.isEmpty()) {
            ""
        } else {
            "<br><small><font color='" + ColorUtil.toHtmlColor(directoryColor) + "'>" +
                XmlStringUtil.escapeString(directory) + "</font></small>"
        }
    val heading =
        if (node.heading.isEmpty()) {
            ""
        } else {
            "<b>" + XmlStringUtil.escapeString(node.heading) + "</b>" +
                if (node.text.isEmpty()) "" else "<br>"
        }
    return "<html><div" + width + ">" + marker + heading + (cloud ?: XmlStringUtil.escapeString(node.text)) + below + "</div></html>"
}
