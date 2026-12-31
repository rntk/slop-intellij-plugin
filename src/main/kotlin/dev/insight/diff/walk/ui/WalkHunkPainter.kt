package dev.insight.diff.walk.ui

import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.ui.ColorUtil
import com.intellij.ui.JBColor
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.insight.diff.walk.WalkHunk
import dev.insight.review.wall.WallSpan
import dev.insight.ui.contrastTextOn
import java.awt.Color
import java.awt.Font
import java.awt.Graphics2D
import java.awt.Rectangle

/** What a hunk card shows that the walkthrough and board don't hold; asked only for the cards being painted. */
internal class WalkHunkSources(
    val layout: (WalkHunk, WalkPlace) -> WalkHunkLayout,
    /** Null paints no chat chip. */
    val chatMark: ((hunkId: String) -> WalkChatMark)?,
    /** Null paints no summary chip. */
    val summaryChip: (cardId: String, path: String) -> WalkSummaryChip?,
    /** The syntax colours of a hunk's rows; null until they are worked out. */
    val rowSpans: (WalkHunk, WalkHunkRows) -> List<List<WallSpan>?>?,
    /** How far a card's code is scrolled sideways. */
    val side: (cardId: String) -> Int = { 0 },
)

/** Paints a hunk card: its title and place, then its caption, summary, rows and chips. */
internal class WalkHunkPainter(
    private val frame: WalkPaintFrame,
    private val sources: WalkHunkSources,
) {
    private val walkthrough = frame.walkthrough
    private val board = frame.board
    private val m = frame.metrics
    private val uiFont = frame.uiFont
    private val smallFont = frame.smallFont
    private val zoom = frame.zoom
    private val hits = frame.hits
    private val chips = WalkHunkChipsPainter(frame)
    private val rows = WalkRowsPainter(frame)

    fun paint(
        g2: Graphics2D,
        card: WalkCard,
        rect: Rectangle,
        hunk: WalkHunk,
    ) {
        val status = walkthrough.statusOf(hunk.id)
        val focused = board.focused == card.id
        hits += WalkHit.Card(card.id, rect)
        walkCardFrame(g2, rect, codeBackground(), JBColor.border(), focused)
        g2.color = walkStatusColor(status)
        g2.fillRect(rect.x + 1, rect.y + JBUI.scale(6), JBUI.scale(4), rect.height - JBUI.scale(12))
        val layout = sources.layout(hunk, WalkPlace(card.ref, card.parent, card.step))
        paintHeader(g2, card, rect, hunk, layout)
        if (layout.folded) return
        layout.caption?.let { paintCaption(g2, it, layout, rect) }
        paintSummary(g2, hunk, layout, rect)
        rows.paint(
            g2,
            card.id,
            layout.rows,
            sources.rowSpans(hunk, layout.rows),
            rect,
            rect.y + layout.rowsTop,
            frame.visible,
            sources.side(card.id),
        )
        val left = rect.x + m.pad + JBUI.scale(4)
        chips.paintLinkChips(g2, card.id, hunk, status, left, rect.x + rect.width - m.pad, rect.y + layout.chipsTop)
    }

    /** Paints [card]'s header over its rows, from [top] or as low as the card still reaches. */
    fun paintStuckHeader(
        g2: Graphics2D,
        card: WalkCard,
        rect: Rectangle,
        hunk: WalkHunk,
        top: Int,
    ) {
        val layout = sources.layout(hunk, WalkPlace(card.ref, card.parent, card.step))
        val at = Rectangle(rect.x, minOf(top, rect.y + rect.height - layout.headerHeight), rect.width, layout.headerHeight)
        hits += WalkHit.Card(card.id, at)
        g2.color = codeBackground()
        g2.fillRect(at.x + 1, at.y, at.width - 2, at.height)
        g2.color = JBColor.border()
        g2.drawLine(at.x, at.y + at.height, at.x + at.width, at.y + at.height)
        paintHeader(g2, card, at, hunk, layout)
    }

    /** The title row, with its chips, and the place below it. */
    private fun paintHeader(
        g2: Graphics2D,
        card: WalkCard,
        rect: Rectangle,
        hunk: WalkHunk,
        layout: WalkHunkLayout,
    ) {
        val status = walkthrough.statusOf(hunk.id)
        val text = uiFont.size2D * zoom >= WALK_MIN_TEXT_SIZE
        val left = rect.x + m.pad
        val right = rect.x + rect.width - m.pad
        val titleTop = rect.y + layout.titleTop
        // Title row: the status chip and counts on the right, the path in what is left.
        g2.font = smallFont
        val statusText = walkStatusLabel(status)
        val chipWidth = m.small.stringWidth(statusText) + JBUI.scale(12)
        val chip =
            Rectangle(
                right - chipWidth,
                titleTop + (m.title - m.small.height - JBUI.scale(4)) / 2,
                chipWidth,
                m.small.height + JBUI.scale(4),
            )
        g2.color = walkStatusColor(status)
        g2.fillRoundRect(chip.x, chip.y, chip.width, chip.height, chip.height, chip.height)
        hits += WalkHit.Status(card.id, chip)
        val stats = "+${hunk.added} −${hunk.removed}"
        val statsWidth = m.small.stringWidth(stats)
        val chatWidth =
            sources.chatMark?.let { chips.paintChatChip(g2, card.id, chip.x - JBUI.scale(8) - statsWidth, chip, text, it(card.id)) } ?: 0
        val summaryRight = chip.x - JBUI.scale(8) - statsWidth - chatWidth
        val summaryWidth =
            sources.summaryChip(card.id, hunk.path)?.let { chips.paintSummaryChip(g2, card.id, summaryRight, chip, text, it) } ?: 0
        val viewedWidth =
            frame.viewed?.let { chips.paintViewedChip(g2, card.id, summaryRight - summaryWidth, chip, text, it(hunk)) } ?: 0
        if (text) {
            g2.font = smallFont
            g2.color = contrastTextOn(walkStatusColor(status))
            g2.drawString(statusText, chip.x + JBUI.scale(6), chip.y + JBUI.scale(2) + m.small.ascent)
            g2.color = UIUtil.getContextHelpForeground()
            g2.drawString(stats, chip.x - JBUI.scale(8) - statsWidth, titleTop + (m.title + m.small.ascent) / 2)
            val titleRoom = chip.x - JBUI.scale(16) - statsWidth - chatWidth - summaryWidth - viewedWidth - left
            paintPath(
                g2,
                walkHunkTitle(hunk) + " #${hunk.index}",
                left + JBUI.scale(4),
                titleTop + (m.title + m.ui.ascent) / 2 - JBUI.scale(1),
                titleRoom,
            )
        }
        if (text) {
            g2.font = smallFont
            g2.color = UIUtil.getContextHelpForeground()
            g2.drawString(
                walkFitEnd(walkHunkPlace(hunk), right - left - JBUI.scale(4), m.small::stringWidth),
                left + JBUI.scale(4),
                rect.y + layout.placeTop + m.small.ascent,
            )
        }
    }

    /**
     * Paints a hunk card's caption band: its part of the step's story, or why the card it was opened from links to
     * it. The lead (step id or relation) is muted; an accent on the left takes the step's or the relation's colour.
     */
    private fun paintCaption(
        g2: Graphics2D,
        caption: WalkCaption,
        layout: WalkHunkLayout,
        rect: Rectangle,
    ) {
        val top = rect.y + layout.captionTop
        val boxHeight = layout.captionBoxHeight
        val accent = caption.relation?.let(::walkRelationColor) ?: WALK_STEP_CHIP
        g2.color = ColorUtil.mix(codeBackground(), accent, 0.08)
        g2.fillRect(rect.x + JBUI.scale(5), top, rect.width - JBUI.scale(6), boxHeight)
        g2.color = accent
        g2.fillRect(rect.x + m.pad, top + JBUI.scale(3), JBUI.scale(2), boxHeight - JBUI.scale(6))
        val textLeft = rect.x + m.pad + JBUI.scale(8)
        val textTop = rect.y + layout.captionTextTop
        val lines = layout.captionLines
        if (uiFont.size2D * zoom < WALK_MIN_TEXT_SIZE) {
            g2.color = WALK_SKETCH_TEXT
            lines.forEachIndexed { index, line ->
                g2.fillRect(textLeft, textTop + index * m.ui.height + m.ui.height / 3, m.ui.stringWidth(line), maxOf(1, m.ui.height / 3))
            }
            return
        }
        g2.font = uiFont
        lines.forEachIndexed { index, line ->
            val baseline = textTop + index * m.ui.height + m.ui.ascent
            if (index == 0 && line.startsWith(caption.lead)) {
                g2.color = UIUtil.getContextHelpForeground()
                g2.drawString(caption.lead, textLeft, baseline)
                g2.color = UIUtil.getLabelForeground()
                g2.drawString(line.substring(caption.lead.length), textLeft + m.ui.stringWidth(caption.lead), baseline)
            } else {
                g2.color = UIUtil.getLabelForeground()
                g2.drawString(line, textLeft, baseline)
            }
        }
    }

    private fun paintSummary(
        g2: Graphics2D,
        hunk: WalkHunk,
        layout: WalkHunkLayout,
        rect: Rectangle,
    ) {
        val boxHeight = layout.summaryBoxHeight
        if (boxHeight == 0) return
        val top = rect.y + layout.summaryTop
        g2.color = ColorUtil.mix(codeBackground(), JBUI.CurrentTheme.Link.Foreground.ENABLED, 0.07)
        g2.fillRect(rect.x + JBUI.scale(5), top, rect.width - JBUI.scale(6), boxHeight)
        g2.color = ColorUtil.withAlpha(JBColor.border(), 0.5)
        g2.drawLine(rect.x + JBUI.scale(5), top + boxHeight, rect.x + rect.width - JBUI.scale(2), top + boxHeight)
        val textLeft = rect.x + m.pad + JBUI.scale(4)
        val textRight = rect.x + rect.width - m.pad - JBUI.scale(4)
        val textWidth = textRight - textLeft
        val textTop = rect.y + layout.summaryTextTop
        if (uiFont.size2D * zoom < WALK_MIN_TEXT_SIZE) {
            val count = layout.summaryLineCount(textWidth)
            g2.color = WALK_SKETCH_TEXT
            val barHeight = maxOf(1, m.ui.height / 3)
            repeat(count) { index ->
                g2.fillRect(textLeft, textTop + index * m.ui.height + m.ui.height / 3, textWidth * 3 / 4, barHeight)
            }
            return
        }
        when (val summary = layout.summary) {
            is WalkSummaryText.Linked -> {
                g2.font = uiFont
                paintWalkLinkedText(g2, m, hits, summary.content, textLeft, textRight, textTop) { link, linkRect ->
                    WalkHit.SummaryLink(hunk.path, link, linkRect)
                }
            }
            is WalkSummaryText.Plain -> {
                g2.font = uiFont
                g2.color = UIUtil.getLabelForeground()
                m.wrap(summary.markdown, textWidth, plain = true).forEachIndexed { index, line ->
                    g2.drawString(line, textLeft, textTop + index * m.ui.height + m.ui.ascent)
                }
            }
            WalkSummaryText.Pending -> {
                g2.font = uiFont.deriveFont(Font.ITALIC)
                g2.color = UIUtil.getContextHelpForeground()
                g2.drawString(SUMMARIZING_TEXT, textLeft, textTop + m.ui.ascent)
            }
            null -> {}
        }
    }

    private fun paintPath(
        g2: Graphics2D,
        path: String,
        x: Int,
        baseline: Int,
        room: Int,
    ) {
        val name = path.substringAfterLast('/')
        val folder = path.dropLast(name.length)
        val nameWidth = m.bold.stringWidth(name)
        g2.font = uiFont.deriveFont(Font.BOLD)
        g2.color = UIUtil.getLabelForeground()
        if (nameWidth >= room) {
            g2.drawString(walkFitEnd(name, room, m.bold::stringWidth), x, baseline)
            return
        }
        g2.font = uiFont
        g2.color = UIUtil.getContextHelpForeground()
        val folderText = walkFitStart(folder, room - nameWidth, m.ui::stringWidth)
        g2.drawString(folderText, x, baseline)
        g2.font = uiFont.deriveFont(Font.BOLD)
        g2.color = UIUtil.getLabelForeground()
        g2.drawString(name, x + m.ui.stringWidth(folderText), baseline)
    }

    private fun codeBackground(): Color =
        try {
            EditorColorsManager.getInstance().globalScheme.defaultBackground
        } catch (e: Exception) {
            UIUtil.getPanelBackground()
        }

    private companion object {
        const val SUMMARIZING_TEXT = "Summarizing this file…"
    }
}
