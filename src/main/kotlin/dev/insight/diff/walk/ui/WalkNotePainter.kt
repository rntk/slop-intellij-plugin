package dev.insight.diff.walk.ui

import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.insight.diff.walk.HunkStatus
import dev.insight.diff.walk.WalkStepKind
import java.awt.Font
import java.awt.Graphics2D
import java.awt.Rectangle

/** Paints a step's note card: its title and badge, its explanation with links, and the chip opening its other changes. */
internal class WalkNotePainter(
    private val frame: WalkPaintFrame,
    /** A note's text with resolved links, by step; null until they are resolved. */
    private val noteContent: (stepId: String) -> WalkNoteContent?,
) {
    private val walkthrough = frame.walkthrough
    private val board = frame.board
    private val m = frame.metrics
    private val uiFont = frame.uiFont
    private val smallFont = frame.smallFont
    private val zoom = frame.zoom
    private val hover = frame.hover
    private val hits = frame.hits
    private val chips = WalkHunkChipsPainter(frame)

    fun paint(
        g2: Graphics2D,
        card: WalkCard,
        rect: Rectangle,
    ) {
        val step = walkthrough.step(card.ref) ?: return
        hits += WalkHit.Card(card.id, rect)
        walkCardFrame(g2, rect, WALK_NOTE_BACKGROUND, WALK_NOTE_BORDER, board.focused == card.id)
        if (uiFont.size2D * zoom < WALK_MIN_TEXT_SIZE) return
        val left = rect.x + m.pad
        val right = rect.x + rect.width - m.pad
        val layout = WalkNoteLayout(m, WalkSize(rect.width, rect.height))
        val titleTop = rect.y + layout.titleTop
        val badge =
            when (step.kind) {
                WalkStepKind.CHAIN -> "Step ${step.id}"
                WalkStepKind.STANDALONE -> "Standalone ${step.id}"
                WalkStepKind.UNLINKED -> "Not linked"
            }
        g2.font = smallFont
        g2.color = UIUtil.getContextHelpForeground()
        val badgeWidth = m.small.stringWidth(badge)
        g2.drawString(badge, right - badgeWidth, titleTop + (m.title + m.small.ascent) / 2)
        val viewedWidth =
            frame.viewed?.let { viewed ->
                val height = m.small.height + JBUI.scale(4)
                val row = Rectangle(0, titleTop + (m.title - height) / 2, 0, height)
                val all = step.hunks.mapNotNull(walkthrough::hunk).all(viewed)
                chips.paintViewedChip(g2, card.id, right - badgeWidth, row, true, all)
            } ?: 0
        g2.font = uiFont.deriveFont(Font.BOLD)
        g2.color = if (step.kind == WalkStepKind.UNLINKED) walkStatusColor(HunkStatus.UNLINKED) else UIUtil.getLabelForeground()
        g2.drawString(
            walkFitEnd(step.title, right - left - badgeWidth - viewedWidth - JBUI.scale(12), m.bold::stringWidth),
            left,
            titleTop + (m.title + m.ui.ascent) / 2,
        )
        g2.font = uiFont
        g2.color = UIUtil.getLabelForeground()
        val textTop = rect.y + layout.textTop
        val content = noteContent(step.id)
        if (content == null) {
            layout.lines(step.explanation).forEachIndexed { index, line ->
                g2.drawString(line, left, textTop + index * m.ui.height + m.ui.ascent)
            }
        } else {
            paintWalkLinkedText(g2, m, hits, content, left, right, textTop, layout.maxLines) { link, linkRect ->
                WalkHit.NoteLink(step.id, link, linkRect)
            }
        }
        val top = rect.y + layout.chipTop
        g2.font = smallFont
        val others = step.hunks.size - 1
        val remaining = board.remaining(step)
        if (others <= 0) return
        if (frame.skim) {
            g2.color = UIUtil.getContextHelpForeground()
            g2.drawString("${step.hunks.size} changes in this step", left, top + JBUI.scale(2) + m.small.ascent)
            return
        }
        if (remaining > 0) {
            val label =
                "open ${if (board.stepOpened(step.id)) walkMoreLabel(remaining).removePrefix("show ") else "$remaining"} " +
                    "change${if (remaining == 1) "" else "s"} of this step"
            val width = m.small.stringWidth(label) + JBUI.scale(14)
            val chip = Rectangle(left, top, width, m.small.height + JBUI.scale(4))
            g2.color = if (hover?.rect == chip) walkWithAlpha(WALK_NOTE_BORDER, 90) else walkWithAlpha(WALK_NOTE_BORDER, 40)
            g2.fillRoundRect(chip.x, chip.y, chip.width, chip.height, chip.height, chip.height)
            g2.color = UIUtil.getLabelForeground()
            g2.drawString(label, chip.x + JBUI.scale(7), chip.y + JBUI.scale(2) + m.small.ascent)
            hits += WalkHit.StepMore(step.id, chip)
        } else {
            g2.color = UIUtil.getContextHelpForeground()
            g2.drawString("All ${step.hunks.size} changes of this step are on the canvas", left, top + JBUI.scale(2) + m.small.ascent)
        }
    }
}
