package dev.insight.diff.walk.ui

import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.insight.diff.walk.HunkStatus
import dev.insight.diff.walk.WalkHunk
import dev.insight.diff.walk.WalkStep
import dev.insight.diff.walk.WalkStepKind
import java.awt.BasicStroke
import java.awt.Color
import java.awt.Graphics2D
import java.awt.Rectangle

/** A hunk card's summary chip: whether its file's summary is being written, and whether the card shows it. */
internal data class WalkSummaryChip(
    val pending: Boolean,
    val open: Boolean,
)

/** Paints a hunk card's chips: chat and summary in its title row, and at its bottom the steps and links it leads to. */
internal class WalkHunkChipsPainter(
    private val frame: WalkPaintFrame,
) {
    private val walkthrough = frame.walkthrough
    private val board = frame.board
    private val m = frame.metrics
    private val smallFont = frame.smallFont
    private val zoom = frame.zoom
    private val hover = frame.hover
    private val hits = frame.hits

    /**
     * Paints a hunk card's chat chip ending at [right] (before the counts), as tall as the status [chip]: outlined until a chat
     * has a question, marked while it answers and filled while it is open. Returns the room it takes, gap included.
     */
    fun paintChatChip(
        g2: Graphics2D,
        cardId: String,
        right: Int,
        chip: Rectangle,
        text: Boolean,
        mark: WalkChatMark,
    ): Int {
        val label =
            when {
                mark.busy -> "chat …"
                mark.started -> "chat ●"
                else -> "chat"
            }
        return paintActionChip(g2, label, right, chip, text, mark.open) { WalkHit.Chat(cardId, it) }
    }

    /** Paints a hunk card's summary chip ending at [right], filled while its summary is open. Returns the room it takes, gap included. */
    fun paintSummaryChip(
        g2: Graphics2D,
        cardId: String,
        right: Int,
        chip: Rectangle,
        text: Boolean,
        summary: WalkSummaryChip,
    ): Int {
        val label = if (summary.pending) "summary …" else "summary"
        return paintActionChip(g2, label, right, chip, text, summary.open) { WalkHit.Summary(cardId, it) }
    }

    /** Paints a card's viewed chip ending at [right], filled once it is [viewed]. Returns the room it takes, gap included. */
    fun paintViewedChip(
        g2: Graphics2D,
        cardId: String,
        right: Int,
        chip: Rectangle,
        text: Boolean,
        viewed: Boolean,
    ): Int = paintActionChip(g2, if (viewed) "✓ viewed" else "viewed", right, chip, text, viewed) { WalkHit.Viewed(cardId, it) }

    private fun paintActionChip(
        g2: Graphics2D,
        label: String,
        right: Int,
        chip: Rectangle,
        text: Boolean,
        active: Boolean,
        hit: (Rectangle) -> WalkHit,
    ): Int {
        val width = m.small.stringWidth(label) + JBUI.scale(12)
        val rect = Rectangle(right - JBUI.scale(8) - width, chip.y, width, chip.height)
        val color = JBUI.CurrentTheme.Link.Foreground.ENABLED
        val hovered = hover?.rect == rect
        if (active || hovered) {
            g2.color = walkWithAlpha(color, if (active) 60 else 35)
            g2.fillRoundRect(rect.x, rect.y, rect.width, rect.height, rect.height, rect.height)
        }
        g2.color = color
        g2.stroke = BasicStroke(1f)
        g2.drawRoundRect(rect.x, rect.y, rect.width, rect.height, rect.height, rect.height)
        if (text) {
            g2.font = smallFont
            g2.drawString(label, rect.x + JBUI.scale(6), rect.y + JBUI.scale(2) + m.small.ascent)
        }
        hits += hit(rect)
        return width + JBUI.scale(8)
    }

    fun paintLinkChips(
        g2: Graphics2D,
        cardId: String,
        hunk: WalkHunk,
        status: HunkStatus,
        left: Int,
        right: Int,
        top: Int,
    ) {
        val text = smallFont.size2D * zoom >= WALK_MIN_TEXT_SIZE
        g2.font = smallFont
        val height = m.small.height + JBUI.scale(4)
        val groups = walkthrough.linksOf(hunk.id)
        val steps = backSteps(hunk.id)
        if (groups.isEmpty() && steps.isEmpty()) {
            if (text) {
                g2.color = UIUtil.getContextHelpForeground()
                g2.drawString(
                    if (status ==
                        HunkStatus.PENDING
                    ) {
                        "Not walked yet"
                    } else {
                        "No links"
                    },
                    left,
                    top + JBUI.scale(2) + m.small.ascent,
                )
            }
            return
        }
        val unopened = groups.sumOf { board.remaining(it) }
        val openAllWidth = if (!frame.skim && groups.size > 1 && unopened > 0) m.small.stringWidth(OPEN_ALL) + JBUI.scale(14) else 0
        var x = left
        val limit = right - openAllWidth - JBUI.scale(6)

        fun chip(
            label: String,
            color: Color,
            filled: Boolean,
            dashed: Boolean,
            hit: (Rectangle) -> WalkHit,
        ): Boolean {
            val width = m.small.stringWidth(label) + JBUI.scale(14)
            if (x + width > limit) return false
            val rect = Rectangle(x, top, width, height)
            val hovered = hover?.rect == rect
            if (filled || hovered) {
                g2.color = walkWithAlpha(color, if (hovered) 70 else 40)
                g2.fillRoundRect(rect.x, rect.y, rect.width, rect.height, height, height)
            }
            g2.color = color
            g2.stroke =
                if (dashed) {
                    BasicStroke(
                        1f,
                        BasicStroke.CAP_ROUND,
                        BasicStroke.JOIN_ROUND,
                        1f,
                        floatArrayOf(3f, 3f),
                        0f,
                    )
                } else {
                    BasicStroke(1f)
                }
            g2.drawRoundRect(rect.x, rect.y, rect.width, rect.height, height, height)
            if (text) g2.drawString(label, rect.x + JBUI.scale(7), rect.y + JBUI.scale(2) + m.small.ascent)
            hits += hit(rect)
            x += width + JBUI.scale(6)
            return true
        }
        // Steps first, so a card can always lead back to the story it is part of.
        for (step in steps) {
            val label = if (step.rootHunk == hunk.id) "step ${step.id} note" else "in step ${step.id}"
            if (step.rootHunk == hunk.id && board.stepShownFor(cardId, step)) continue
            if (!chip(label, WALK_STEP_CHIP, board.stepShownFor(cardId, step), false) { WalkHit.Step(cardId, step.id, it) }) break
        }
        for (group in groups) {
            val key = group.key
            val opened = board.opened(cardId, key)
            val color = walkRelationColor(group.relation)
            if (!chip(walkChipLabel(group), color, opened, group.links.all { it.weak }) { WalkHit.Chip(cardId, key, it) }) break
            val remaining = board.remaining(group)
            if (opened && remaining > 0 && !chip(walkMoreLabel(remaining), color, false, false) { WalkHit.More(cardId, key, it) }) break
        }
        if (openAllWidth > 0) {
            x = right - openAllWidth
            chip(OPEN_ALL, UIUtil.getLabelForeground(), false, false) { WalkHit.OpenAll(cardId, it) }
        }
    }

    /** The steps a hunk card leads back to: those showing it, the unlinked list left out. */
    private fun backSteps(hunkId: String): List<WalkStep> = walkthrough.stepsOf(hunkId).filter { it.kind != WalkStepKind.UNLINKED }

    private companion object {
        const val OPEN_ALL = "open all"
    }
}
