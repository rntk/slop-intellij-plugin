package dev.insight.diff.walk.ui

import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.insight.diff.walk.WalkHunk
import dev.insight.diff.walk.Walkthrough
import dev.insight.ui.accessibleAs
import dev.insight.ui.installContextKeys
import dev.insight.ui.keyboardReachable
import dev.insight.ui.showFocusRing
import java.awt.Cursor
import java.awt.FlowLayout
import java.awt.Point
import java.awt.Rectangle
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.AbstractAction
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.KeyStroke
import javax.swing.SwingUtilities

/**
 * The trail above the canvas, from the focused card's root to it: a crumb each, which [reveal]s its card and offers its hunk's
 * Context through [showMenu].
 */
internal class WalkTrail(
    private val reveal: (cardId: String) -> Unit,
    private val showMenu: (owner: JComponent, at: Point, hunk: WalkHunk?) -> Unit,
) : JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(2), JBUI.scale(2))) {
    init {
        name = "walkthrough-trail"
        isOpaque = false
    }

    /** Shows the trail to [board]'s focused card, naming its cards from [walkthrough]. */
    fun show(
        walkthrough: Walkthrough,
        board: WalkBoard,
    ) {
        removeAll()
        val focused = board.focused
        val chain = focused?.let(board::trail).orEmpty()
        if (chain.isEmpty()) {
            add(
                JLabel("Drag to pan, Alt+drag over cards, Ctrl/Cmd+wheel to zoom; chips open linked changes").apply {
                    font = JBFont.small()
                    foreground = UIUtil.getContextHelpForeground()
                },
            )
        }
        chain.forEachIndexed { index, card ->
            if (index > 0) add(JLabel("›").apply { foreground = UIUtil.getContextHelpForeground() })
            val text =
                when (card.kind) {
                    WalkCard.Kind.NOTE -> walkthrough.step(card.ref)?.title ?: card.ref
                    WalkCard.Kind.HUNK -> walkthrough.hunk(card.ref)?.let(::walkHunkName) ?: card.ref
                }
            val edge =
                chain.getOrNull(index - 1)?.let { parent ->
                    board.edges.firstOrNull { it.from == parent.id && it.to == card.id }
                }
            add(
                JLabel(
                    (
                        edge
                            ?.group
                            ?.label
                            ?.let { "$it " }
                            .orEmpty()
                    ) + text,
                ).apply {
                    name = "walkthrough-crumb:${card.id}"
                    font = if (card.id == focused) JBFont.small().asBold() else JBFont.small()
                    foreground = if (card.id == focused) UIUtil.getLabelForeground() else JBUI.CurrentTheme.Link.Foreground.ENABLED
                    cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
                    toolTipText = walkthrough.hunk(card.ref)?.let { "${walkHunkTitle(it)} · ${walkHunkPlace(it)}" }
                    accessibleAs(this.text, toolTipText)
                    keyboardReachable()
                    showFocusRing()
                    for (key in listOf(KeyEvent.VK_ENTER, KeyEvent.VK_SPACE)) {
                        val id = "walkthrough-crumb-open-$key"
                        getInputMap(JComponent.WHEN_FOCUSED).put(KeyStroke.getKeyStroke(key, 0), id)
                        actionMap.put(
                            id,
                            object : AbstractAction() {
                                override fun actionPerformed(e: java.awt.event.ActionEvent) = reveal(card.id)
                            },
                        )
                    }
                    installContextKeys(
                        this,
                        focusedBounds = { Rectangle(0, 0, width, height) },
                        showMenu = { at -> showMenu(this, at.getPoint(this), crumbHunk(walkthrough, card)) },
                        showPicker = { at -> showMenu(this, at.getPoint(this), crumbHunk(walkthrough, card)) },
                    )
                    addMouseListener(
                        object : MouseAdapter() {
                            override fun mouseClicked(e: MouseEvent) {
                                if (SwingUtilities.isLeftMouseButton(e)) reveal(card.id)
                            }

                            override fun mousePressed(e: MouseEvent) = popup(e)

                            override fun mouseReleased(e: MouseEvent) = popup(e)

                            private fun popup(e: MouseEvent) {
                                if (!e.isPopupTrigger) return
                                showMenu(e.component as JComponent, e.point, crumbHunk(walkthrough, card))
                                e.consume()
                            }
                        },
                    )
                },
            )
        }
        revalidate()
        repaint()
    }

    /** The hunk a trail crumb stands for: the card's, or the root hunk of the step a note card introduces. */
    private fun crumbHunk(
        walkthrough: Walkthrough,
        card: WalkCard,
    ): WalkHunk? =
        when (card.kind) {
            WalkCard.Kind.HUNK -> walkthrough.hunk(card.ref)
            WalkCard.Kind.NOTE -> walkthrough.step(card.ref)?.let { walkthrough.hunk(it.rootHunk) }
        }
}
