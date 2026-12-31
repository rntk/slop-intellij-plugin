package dev.insight.diff.walk.ui

import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.util.ui.UIUtil
import dev.insight.review.WallLine
import dev.insight.review.wall.WallSpan
import dev.insight.review.wall.wallSegments
import java.awt.Color
import java.awt.Font
import java.awt.Graphics2D
import java.awt.Rectangle

/** Paints a hunk card's diff rows with their line numbers and syntax colours, as the Diffs wall shows them. */
internal class WalkRowsPainter(
    frame: WalkPaintFrame,
) {
    private val m = frame.metrics
    private val codeFont = frame.codeFont
    private val smallFont = frame.smallFont
    private val zoom = frame.zoom
    private val hits = frame.hits

    fun paint(
        g2: Graphics2D,
        cardId: String,
        rows: WalkHunkRows,
        rowSpans: List<List<WallSpan>?>?,
        rect: Rectangle,
        top: Int,
        /** The part of the canvas in view; rows outside it are skipped. */
        visible: Rectangle,
        /** How far the code is scrolled sideways. */
        side: Int,
    ) {
        val sketch = codeFont.size2D * zoom < WALK_MIN_TEXT_SIZE
        val clip = g2.create() as Graphics2D
        try {
            clip.clipRect(rect.x + 1, top, rect.width - 2, (rows.count + 1) * m.line)
            clip.font = codeFont
            val textX = rect.x + m.pad + m.gutter
            val code = clip.create() as Graphics2D
            code.clipRect(textX, top, rect.x + rect.width - 1 - textX, rows.count * m.line)
            val from = ((visible.y - top) / m.line).coerceIn(0, rows.count)
            val to = ((visible.y + visible.height - top) / m.line + 1).coerceIn(from, rows.count)
            for (index in from until to) {
                val line = rows.block.lines[rows.first + index]
                val y = top + index * m.line
                val row = Rectangle(rect.x + 1, y, rect.width - 2, m.line)
                hits += WalkHit.Row(cardId, line, row)
                rowTint(line.kind)?.let {
                    clip.color = it
                    clip.fillRect(row.x, row.y, row.width, row.height)
                }
                if (sketch) {
                    clip.color = WALK_SKETCH_TEXT
                    val length = minOf(line.text.trimEnd().length, 84) * m.char
                    clip.fillRect(textX, y + m.line / 3, length, maxOf(1, m.line / 3))
                    continue
                }
                clip.color = UIUtil.getContextHelpForeground()
                line.old?.let { clip.drawString(it.toString().padStart(4), rect.x + m.pad, y + m.code.ascent) }
                line.new?.let { clip.drawString(it.toString().padStart(4), rect.x + m.pad + m.char * 5, y + m.code.ascent) }
                var x = textX - side
                val plain = codeForeground(line.kind)
                wallSegments(line.text, rowSpans?.getOrNull(rows.first + index)).forEach { (piece, style) ->
                    code.color = style?.color ?: plain
                    code.font = if (style == null || style.fontStyle == Font.PLAIN) codeFont else codeFont.deriveFont(style.fontStyle)
                    code.drawString(piece, x, y + m.code.ascent)
                    x += code.fontMetrics.stringWidth(piece)
                }
            }
            code.dispose()
            if (!rows.clipped) return
            val footer = Rectangle(rect.x + 1, top + rows.count * m.line, rect.width - 2, m.line)
            if (rows.count < rows.block.lines.size) hits += WalkHit.Expand(cardId, footer)
            if (!sketch) {
                clip.font = smallFont
                clip.color = UIUtil.getContextHelpForeground()
                clip.drawString(
                    "… ${walkRowsText(rows)}",
                    textX,
                    footer.y + m.code.ascent,
                )
            }
        } finally {
            clip.dispose()
        }
    }

    private fun codeForeground(kind: WallLine.Kind): Color =
        when (kind) {
            WallLine.Kind.HUNK, WallLine.Kind.NOTE -> UIUtil.getContextHelpForeground()
            else ->
                try {
                    EditorColorsManager.getInstance().globalScheme.defaultForeground
                } catch (
                    e: Exception,
                ) {
                    UIUtil.getLabelForeground()
                }
        }

    private fun rowTint(kind: WallLine.Kind): Color? =
        when (kind) {
            WallLine.Kind.ADDED -> WALK_ADDED
            WallLine.Kind.REMOVED -> WALK_REMOVED
            else -> null
        }
}
