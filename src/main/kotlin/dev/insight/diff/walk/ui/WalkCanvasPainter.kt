package dev.insight.diff.walk.ui

import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.insight.diff.walk.Walkthrough
import java.awt.AlphaComposite
import java.awt.Font
import java.awt.Graphics2D
import java.awt.Rectangle

/** A card where this frame shows it, mid-glide or fading in. */
internal class WalkPlacedCard(
    val card: WalkCard,
    val rect: Rectangle,
    val opacity: Float,
)

/** Paints one frame of the open cards and what joins them, onto a graphics already moved and scaled by the camera. */
internal class WalkCanvasPainter(
    private val frame: WalkPaintFrame,
    private val sources: WalkHunkSources,
    private val noteContent: (stepId: String) -> WalkNoteContent?,
) {
    /** Paints the [cards] that meet [visible], filling the frame's hits; returns the hunks it painted. */
    fun paint(
        g2: Graphics2D,
        cards: List<WalkPlacedCard>,
        visible: Rectangle,
    ): List<String> {
        val placed = cards.associate { it.card.id to it.rect }
        val edges = WalkEdgePainter(frame)
        edges.paintNoteConnectors(g2, placed)
        frame.board.edges.forEach { edges.paintEdge(g2, it, placed) }
        val hunks = WalkHunkPainter(frame, sources)
        val notes = WalkNotePainter(frame, noteContent)
        val painted = mutableListOf<String>()
        cards.forEach { placedCard ->
            val card = placedCard.card
            val rect = placedCard.rect
            if (!rect.intersects(visible)) return@forEach
            val opacity = placedCard.opacity
            val cg = g2.create() as Graphics2D
            try {
                if (opacity < 1f) cg.composite = AlphaComposite.SrcOver.derive(opacity.coerceIn(0f, 1f))
                when (card.kind) {
                    WalkCard.Kind.HUNK ->
                        frame.walkthrough.hunk(card.ref)?.let {
                            hunks.paint(cg, card, rect, it)
                            painted += it.id
                        }
                    WalkCard.Kind.NOTE -> notes.paint(cg, card, rect)
                }
            } finally {
                cg.dispose()
            }
        }
        return painted
    }
}

/** Says what to do on a canvas with no cards. */
internal fun paintWalkHint(
    g2: Graphics2D,
    walkthrough: Walkthrough,
    uiFont: Font,
    width: Int,
    height: Int,
) {
    g2.font = uiFont
    g2.color = UIUtil.getContextHelpForeground()
    val text =
        if (walkthrough.hunks.isEmpty()) {
            "No changes to walk through."
        } else {
            "Pick a step or a change on the left to open it here; its chips open what it is linked to."
        }
    val fm = g2.fontMetrics
    g2.drawString(text, ((width - fm.stringWidth(text)) / 2).coerceAtLeast(JBUI.scale(12)), height / 2)
}
