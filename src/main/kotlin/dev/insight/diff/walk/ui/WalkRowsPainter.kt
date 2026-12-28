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
    ) {
        val sketch = codeFont.size2D * zoom < WALK_MIN_TEXT_SIZE
        val clip = g2.create() as Graphics2D
        try {
            clip.clipRect(rect.x + 1, top, rect.width - 2, (rows.lines.size + 1) * m.line)
            clip.font = codeFont
            val textX = rect.x + m.pad + m.gutter
            rows.lines.forEachIndexed { index, line ->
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
                    return@forEachIndexed
                }
                clip.color = UIUtil.getContextHelpForeground()
                line.old?.let { clip.drawString(it.toString().padStart(4), rect.x + m.pad, y + m.code.ascent) }
                line.new?.let { clip.drawString(it.toString().padStart(4), rect.x + m.pad + m.char * 5, y + m.code.ascent) }
                var x = textX
                val plain = codeForeground(line.kind)
                wallSegments(line.text, rowSpans?.getOrNull(index)).forEach { (piece, style) ->
                    clip.color = style?.color ?: plain
                    clip.font = if (style == null || style.fontStyle == Font.PLAIN) codeFont else codeFont.deriveFont(style.fontStyle)
                    clip.drawString(piece, x, y + m.code.ascent)
                    x += clip.fontMetrics.stringWidth(piece)
                }
                clip.font = codeFont
            }
            if (rows.hidden > 0 && !sketch) {
                clip.font = smallFont
                clip.color = UIUtil.getContextHelpForeground()
                clip.drawString(
                    "… ${rows.hidden} more rows · double-click to open the diff",
                    textX,
                    top + rows.lines.size * m.line + m.code.ascent,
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
