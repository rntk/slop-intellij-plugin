package dev.insight.canvas

import com.intellij.ui.awt.RelativePoint
import com.intellij.ui.components.JBTextArea
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.insight.InsightBundle
import dev.insight.context.installContextKeys
import dev.insight.review.ui.LinkedTextPane
import dev.insight.ui.showFocusRing
import java.awt.Component
import java.awt.Container
import java.awt.Cursor
import java.awt.Dimension
import java.awt.Font
import java.awt.LayoutManager
import java.awt.event.ActionEvent
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.AbstractAction
import javax.swing.JComponent
import javax.swing.JMenuItem
import javax.swing.JPopupMenu
import javax.swing.JTextArea
import javax.swing.KeyStroke
import javax.swing.SwingUtilities

/**
 * Stacks visible children top to bottom at the container's full inner width, each as tall as it wants at that width,
 * [gap] pixels apart (read on every layout, so it follows the zoom). Children whose height depends on their width,
 * such as wrapping text, are sized to the width before they are measured.
 */
internal class StackLayout(
    private val gap: () -> Int = { 0 },
) : LayoutManager {
    override fun addLayoutComponent(
        name: String?,
        comp: Component?,
    ) = Unit

    override fun removeLayoutComponent(comp: Component?) = Unit

    override fun minimumLayoutSize(parent: Container): Dimension = preferredLayoutSize(parent)

    override fun preferredLayoutSize(parent: Container): Dimension {
        val insets = parent.insets
        val visible = parent.components.filter { it.isVisible }
        val width =
            if (parent.width > 0) {
                parent.width - insets.left - insets.right
            } else {
                visible.maxOfOrNull { it.preferredSize.width } ?: 0
            }
        var height = 0
        visible.forEachIndexed { index, child ->
            height += measure(child, width) + if (index > 0) gap() else 0
        }
        return Dimension(width + insets.left + insets.right, height + insets.top + insets.bottom)
    }

    override fun layoutContainer(parent: Container) {
        val insets = parent.insets
        val width = maxOf(parent.width - insets.left - insets.right, 0)
        var y = insets.top
        parent.components.filter { it.isVisible }.forEach { child ->
            val height = measure(child, width)
            child.setBounds(insets.left, y, width, height)
            y += height + gap()
        }
    }

    private fun measure(
        child: Component,
        width: Int,
    ): Int {
        if (width > 0 && child.width != width) child.setSize(width, maxOf(child.height, 1))
        return child.preferredSize.height
    }
}

/** Read-only wrapping text that can still be selected and copied. */
internal fun wrappedText(text: String): JTextArea =
    JBTextArea(text).apply {
        isEditable = false
        lineWrap = true
        wrapStyleWord = true
        isOpaque = false
        border = JBUI.Borders.empty()
        font = UIUtil.getLabelFont()
        foreground = UIUtil.getLabelForeground()
    }

internal const val SUMMARY_FONT_SCALE = 1.2f

/**
 * Read-only generated Markdown, such as a summary or chat reply, whose file paths, line references and code symbols link
 * as they do in the report viewer, but lead to code on the canvas from card [cardId]; shown in [base] at the canvas zoom,
 * and laying out the canvas again when its links change.
 */
internal fun CanvasCardHost.linkedText(
    cardId: String,
    base: Font = UIUtil.getLabelFont(),
): LinkedTextPane =
    zoomFont(
        LinkedTextPane(project, scope).apply {
            onRendered = { cardResized() }
            navigator = textNavigator(cardId)
        },
        base,
    )

/** Summary prose stays larger than the surrounding labels, including when zoomed. */
internal fun CanvasCardHost.linkedSummaryText(cardId: String): LinkedTextPane =
    linkedText(cardId, UIUtil.getLabelFont().let { it.deriveFont(it.size2D * SUMMARY_FONT_SCALE) })

/**
 * Runs [action] on a plain left click on this component, with a hand cursor. The component is also reachable with Tab
 * and Enter or Space runs the same [action] (with a synthesized click at its centre), so it is not mouse-only. A mouse
 * click does not move focus onto it, so clicking never steals focus from the editor or canvas, and a focus ring shows
 * while it holds keyboard focus.
 */
internal fun <T : JComponent> T.onLeftClick(action: (MouseEvent) -> Unit): T =
    apply {
        cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
        addMouseListener(
            object : MouseAdapter() {
                override fun mouseClicked(e: MouseEvent) {
                    if (SwingUtilities.isLeftMouseButton(e)) action(e)
                }
            },
        )
        isFocusable = true
        isRequestFocusEnabled = false
        showFocusRing()
        accessibleContext?.let { context -> if (context.accessibleName.isNullOrBlank()) toolTipText?.let { context.accessibleName = it } }
        val key = "insight.activate"
        actionMap.put(
            key,
            object : AbstractAction() {
                override fun actionPerformed(e: ActionEvent) {
                    action(
                        MouseEvent(
                            this@onLeftClick,
                            MouseEvent.MOUSE_CLICKED,
                            System.currentTimeMillis(),
                            0,
                            width / 2,
                            height / 2,
                            1,
                            false,
                            MouseEvent.BUTTON1,
                        ),
                    )
                }
            },
        )
        getInputMap(JComponent.WHEN_FOCUSED).apply {
            put(KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, 0), key)
            put(KeyStroke.getKeyStroke(KeyEvent.VK_SPACE, 0), key)
        }
    }

/**
 * Gives this link a context menu whose Context… opens [openContext] at the pointer, and the Context picker's shortcut and the
 * menu key the same from the keyboard, so the item a reader follows is also the one they can carry elsewhere.
 */
internal fun <T : JComponent> T.contextOnRightClick(openContext: (RelativePoint) -> Unit): T =
    apply {
        fun menu(at: RelativePoint) {
            JPopupMenu()
                .apply {
                    add(
                        JMenuItem(InsightBundle.message("canvas.context.open")).apply {
                            name = "canvas-link-action:Context"
                            addActionListener { openContext(at) }
                        },
                    )
                }.show(at.component, at.point.x, at.point.y)
        }
        addMouseListener(
            object : MouseAdapter() {
                override fun mousePressed(e: MouseEvent) = popup(e)

                override fun mouseReleased(e: MouseEvent) = popup(e)

                private fun popup(e: MouseEvent) {
                    if (!e.isPopupTrigger) return
                    e.consume()
                    menu(RelativePoint(e))
                }
            },
        )
        installContextKeys(this, showMenu = ::menu, showPicker = openContext)
    }
