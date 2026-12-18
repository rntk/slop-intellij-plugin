package dev.insight.canvas

import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.insight.ui.zoomed
import java.awt.BorderLayout
import java.awt.FlowLayout
import java.awt.Font
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JMenuItem
import javax.swing.JPanel
import javax.swing.JPopupMenu

private const val CARD_HEADER_BUTTON_SCALE = 1.2

/** One entry of a card's ⋯ menu; [separated] starts a new group. */
internal data class CanvasCardAction(
    val name: String,
    val label: String,
    val tooltip: String? = null,
    val enabled: Boolean = true,
    val separated: Boolean = false,
    val run: () -> Unit,
)

/** The ⋯ menu of [actions], also shown on right-click. */
internal fun canvasActionMenu(actions: List<CanvasCardAction>): JPopupMenu =
    JPopupMenu().apply {
        actions.forEachIndexed { index, action ->
            if (action.separated && index > 0) addSeparator()
            add(
                JMenuItem(action.label).apply {
                    name = action.name
                    toolTipText = action.tooltip
                    isEnabled = action.enabled
                    addActionListener { action.run() }
                },
            )
        }
    }

/** A glyph button that scales with the surrounding text. */
internal fun canvasGlyphButton(
    host: CanvasCardHost,
    glyph: String,
    tooltip: String,
    name: String,
    fontScale: Double = 1.0,
    action: (JComponent) -> Unit,
): JLabel =
    host
        .zoomFont(
            JLabel(glyph).apply {
                this.name = name
                toolTipText = tooltip
                foreground = UIUtil.getContextHelpForeground()
            },
            UIUtil.getLabelFont().deriveFont(Font.BOLD).zoomed(fontScale),
        ).let { label -> label.onLeftClick { action(label) } }

/**
 * Card header with [title], optional [badge], action menu and optional close button.
 * Commands live in the menu to preserve title width at any zoom.
 */
internal class CanvasCardHeader(
    host: CanvasCardHost,
    title: CanvasTitleLabel,
    badge: JComponent?,
    private val actions: () -> List<CanvasCardAction>,
    closeTooltip: String? = null,
    onClose: (() -> Unit)? = null,
) : JPanel(BorderLayout(JBUI.scale(6), 0)) {
    val menuButton = canvasGlyphButton(host, "⋯", "More actions", "canvas-card-menu", CARD_HEADER_BUTTON_SCALE) { showMenu(it) }
    val closeButton =
        onClose?.let { close ->
            canvasGlyphButton(host, "×", closeTooltip ?: "Close", "canvas-close-card", CARD_HEADER_BUTTON_SCALE) { close() }
        }

    init {
        isOpaque = false
        add(
            JPanel(BorderLayout(JBUI.scale(6), 0)).apply {
                isOpaque = false
                add(title, BorderLayout.CENTER)
                badge?.let { add(it, BorderLayout.EAST) }
            },
            BorderLayout.CENTER,
        )
        add(
            JPanel(FlowLayout(FlowLayout.RIGHT, JBUI.scale(6), 0)).apply {
                isOpaque = false
                add(menuButton)
                closeButton?.let(::add)
            },
            BorderLayout.EAST,
        )
    }

    /** The menu's current entries. */
    fun menuActions(): List<CanvasCardAction> = actions()

    fun showMenu(
        invoker: JComponent = menuButton,
        x: Int = 0,
        y: Int = invoker.height,
    ) = canvasActionMenu(actions()).show(invoker, x, y)
}
