package dev.insight.review.ui

import com.intellij.ui.JBColor
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.insight.review.dotLeader
import java.awt.BasicStroke
import java.awt.Color
import java.awt.Graphics2D
import java.awt.Polygon
import java.awt.geom.Ellipse2D
import java.awt.geom.Path2D
import java.awt.geom.RoundRectangle2D
import kotlin.math.floor
import kotlin.math.roundToInt

/** Paints the tree itself: the dotted grid, and each row's band, metric, branches, label, buttons, briefs, and summary. */
internal class TreeBoardRowPainter(
    private val state: TreeBoardState,
    private val geometry: TreeBoardGeometry,
    private val summaries: TreeBoardSummaries,
) {
    private val board get() = state.board
    private val viewport get() = state.viewport
    private val metric = state.chart.metric

    /** Paints the dots behind the tree on a [width] × [height] canvas. */
    fun paintGrid(
        g: Graphics2D,
        width: Int,
        height: Int,
    ) {
        val stepWorld = geometry.rowHeight
        val stepScreen = stepWorld * viewport.zoom
        if (stepScreen < 8.0) return
        val dotColor = TreeBoardPalette.gridDot
        g.color = dotColor
        val startWX = floor(viewport.screenToWorldX(0.0) / stepWorld) * stepWorld
        val endWX = viewport.screenToWorldX(width.toDouble())
        val startWY = floor(viewport.screenToWorldY(0.0) / stepWorld) * stepWorld
        val endWY = viewport.screenToWorldY(height.toDouble())
        val dotSize = (1.5 * viewport.zoom).roundToInt().coerceIn(1, 3)
        var wx = startWX
        while (wx <= endWX) {
            val sx = viewport.worldToScreenX(wx).roundToInt()
            var wy = startWY
            while (wy <= endWY) {
                val sy = viewport.worldToScreenY(wy).roundToInt()
                g.fillRect(sx, sy, dotSize, dotSize)
                wy += stepWorld
            }
            wx += stepWorld
        }
    }

    /** Paints the rows in [visibleRange]; the cursor row looks active while the board is [focused]. */
    fun paint(
        g: Graphics2D,
        visibleRange: IntRange,
        focused: Boolean,
    ) {
        val layout = geometry.rowLayout()

        val cursorHl = board.highlight(state.cursorIndex)
        val hoverHl = state.hoveredIndex.takeIf { it >= 0 && it != state.cursorIndex }?.let(board::highlight)
        val groupHl = state.groupHighlight

        val plainFont = geometry.scaledFont(bold = false)
        val boldFont = geometry.scaledFont(bold = true)
        val summaryFont = geometry.scaledSummaryFont()
        val plainMetrics = g.getFontMetrics(plainFont)
        val boldMetrics = g.getFontMetrics(boldFont)

        val baseLineColor = JBColor(Color(0xB0B7C0), Color(0x525964))
        val primaryAccent = state.accentColor
        val hoverAccent = TreeBoardPalette.alpha(primaryAccent, 195)
        val groupColor = state.activeRailFamily?.let(DocumentColumnsPanel::accent) ?: primaryAccent
        val groupBranchColor = TreeBoardPalette.alpha(groupColor, 175)
        val normalStroke = BasicStroke((1.0f * viewport.zoom.toFloat()).coerceAtLeast(1.0f))
        val highlightStroke =
            BasicStroke((2.0f * viewport.zoom.toFloat()).coerceAtLeast(1.8f), BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
        val treeRightScreen = viewport.worldToScreenX(geometry.treeRightWorldX())
        val hoveredLinkRow =
            summaries.hovered
                ?.text
                ?.path
                ?.let(board::indexOf) ?: -1
        val metricColumns = geometry.metricColumnChars()
        val metricLeftWorld = -(geometry.metricColumnWorldWidth() + geometry.metricGapWorld)
        val metricRightScreen = viewport.worldToScreenX(-geometry.metricGapWorld)

        for (i in visibleRange) {
            val node = board.nodes[i]
            val topY = viewport.worldToScreenY(geometry.rowTopWorld(i))
            val headerBottomY = viewport.worldToScreenY(geometry.rowHeaderBottomWorld(i))
            val bottomY = viewport.worldToScreenY(geometry.rowBottomWorld(i))
            val centerY = viewport.worldToScreenY(geometry.rowCenterWorld(i))
            val startX = viewport.worldToScreenX(geometry.nodeContentStartWorldX(node.depth))

            // Full-row highlight band
            val isHoveredRow = i == state.hoveredIndex || i == hoveredLinkRow
            val isActiveTarget =
                node.entry.path == state.requestedBriefPath ||
                    node.entry.path == state.connectionSelection?.path ||
                    node.entry.path == state.pinnedPreviewPath ||
                    node.entry.path == state.focusSelection?.path
            val isGroupRow = groupHl != null && (i in groupHl.matchingRows || i in groupHl.collapsedContainers)
            if (i == state.cursorIndex || isHoveredRow || isActiveTarget || isGroupRow) {
                val padX = 4.0 * viewport.zoom
                val padY = 1.5 * viewport.zoom
                val arc = 6.0 * viewport.zoom
                val bandLeft = viewport.worldToScreenX(metricLeftWorld) - padX
                val rowRightScreen =
                    geometry.briefRightUnpanned(node, boldMetrics, plainMetrics)?.let { it + viewport.panX }
                        ?: (startX + geometry.rowContentScreenWidth(node, boldMetrics, plainMetrics))
                val bandRight = maxOf(treeRightScreen, rowRightScreen) + padX
                val band =
                    RoundRectangle2D.Double(
                        bandLeft,
                        topY + padY,
                        (bandRight - bandLeft).coerceAtLeast(16.0),
                        (headerBottomY - topY) - padY * 2,
                        arc,
                        arc,
                    )
                when {
                    i == state.cursorIndex -> {
                        g.color =
                            JBUI.CurrentTheme.List.Selection
                                .background(focused)
                        g.fill(band)
                        g.color = primaryAccent
                        g.stroke = BasicStroke((1.2f * viewport.zoom.toFloat()).coerceAtLeast(1.0f))
                        g.draw(band)
                    }
                    isHoveredRow -> {
                        g.color =
                            JBUI.CurrentTheme.List.Hover
                                .background(true)
                        g.fill(band)
                    }
                    isActiveTarget -> {
                        g.color = TreeBoardPalette.alpha(primaryAccent, 26)
                        g.fill(band)
                        g.color = TreeBoardPalette.alpha(primaryAccent, 110)
                        g.stroke = BasicStroke((1.0f * viewport.zoom.toFloat()).coerceAtLeast(1.0f))
                        g.draw(band)
                    }
                    isGroupRow -> {
                        g.color = TreeBoardPalette.alpha(groupColor, 38)
                        g.fill(band)
                        g.color = TreeBoardPalette.alpha(groupColor, 160)
                        g.stroke = BasicStroke((1.0f * viewport.zoom.toFloat()).coerceAtLeast(1.0f))
                        g.draw(band)
                    }
                }
            }

            // Left-side dot-leader metric column matching the Lines of code chart
            g.font = plainFont
            val metricCell = plainMetrics.charWidth('0').coerceAtLeast(1)
            val metricNumText = treeNumber(node.entry.value)
            val metricLine = dotLeader(metricNumText, metricColumns)
            val metricLeaderLen = metricLine.length - metricNumText.length
            val metricNumX = (metricRightScreen - metricLine.length * metricCell).toFloat()
            val metricBaselineY = (centerY + (plainMetrics.ascent - plainMetrics.descent) / 2.0).toFloat()
            g.color = TreeBoardPalette.alpha(UIUtil.getContextHelpForeground(), 150)
            g.drawString(metricLine.substring(0, metricLeaderLen), metricNumX, metricBaselineY)
            g.color = state.numberColor
            g.drawString(metricNumText, metricNumX + metricLeaderLen * metricCell, metricBaselineY)

            // Ancestor vertical trunks
            for (col in 0 until (node.depth - 1).coerceAtLeast(0)) {
                if (!node.ancestorHasNextSibling[col]) continue
                val x = viewport.worldToScreenX(geometry.columnWorldX(col)).toInt()
                val lineColor =
                    when {
                        cursorHl?.verticalLineHighlighted(node, col, board.nodes) == true -> primaryAccent
                        hoverHl?.verticalLineHighlighted(node, col, board.nodes) == true -> hoverAccent
                        groupHl?.verticalLineHighlighted(node, col, board.nodes) == true -> groupBranchColor
                        else -> null
                    }
                g.color = lineColor ?: baseLineColor
                g.stroke = if (lineColor != null) highlightStroke else normalStroke
                g.drawLine(x, topY.toInt(), x, bottomY.toInt())
            }

            // Own elbow / tee connector
            if (node.depth > 0) {
                val col = node.depth - 1
                val x = viewport.worldToScreenX(geometry.columnWorldX(col)).toInt()
                val midY = centerY.toInt()
                val rightX = (startX - 3.0 * viewport.zoom).toInt().coerceAtLeast(x + 2)

                val topColor =
                    when {
                        cursorHl?.let {
                            it.connectorHighlighted(
                                node,
                            ) ||
                                it.verticalLineHighlighted(node, col, board.nodes)
                        } == true -> primaryAccent
                        hoverHl?.let {
                            it.connectorHighlighted(
                                node,
                            ) ||
                                it.verticalLineHighlighted(node, col, board.nodes)
                        } == true -> hoverAccent
                        groupHl?.let {
                            it.connectorHighlighted(
                                node,
                            ) ||
                                it.verticalLineHighlighted(node, col, board.nodes)
                        } == true -> groupBranchColor
                        else -> null
                    }
                g.color = topColor ?: baseLineColor
                g.stroke = if (topColor != null) highlightStroke else normalStroke
                g.drawLine(x, topY.toInt(), x, midY)

                if (!node.isLastChild) {
                    val bottomColor =
                        when {
                            cursorHl?.verticalLineHighlighted(node, col, board.nodes) == true -> primaryAccent
                            hoverHl?.verticalLineHighlighted(node, col, board.nodes) == true -> hoverAccent
                            groupHl?.verticalLineHighlighted(node, col, board.nodes) == true -> groupBranchColor
                            else -> null
                        }
                    g.color = bottomColor ?: baseLineColor
                    g.stroke = if (bottomColor != null) highlightStroke else normalStroke
                    g.drawLine(x, midY, x, bottomY.toInt())
                }

                val horizColor =
                    when {
                        cursorHl?.connectorHighlighted(node) == true -> primaryAccent
                        hoverHl?.connectorHighlighted(node) == true -> hoverAccent
                        groupHl?.connectorHighlighted(node) == true -> groupBranchColor
                        else -> null
                    }
                g.color = horizColor ?: baseLineColor
                g.stroke = if (horizColor != null) highlightStroke else normalStroke
                g.drawLine(x, midY, rightX, midY)
            }

            // Fold chevron
            var textX = startX.toFloat()
            if (node.collapsible) {
                val chevronColor =
                    if (cursorHl?.contains(i) == true || hoverHl?.contains(i) == true) {
                        primaryAccent
                    } else if (groupHl?.contains(i) == true) {
                        groupColor
                    } else {
                        UIUtil.getContextHelpForeground()
                    }
                drawChevron(g, startX, centerY, node.collapsed, chevronColor)
                textX += (geometry.toggleWidth * viewport.zoom).toFloat()
            }

            // Topic/Group family dot for files
            if (geometry.hasFamilyDot(node)) {
                val family = state.railFamily(node.entry.path)
                if (family != null) {
                    val dotSize = (JBUI.scale(5) * viewport.zoom).roundToInt().coerceAtLeast(3)
                    val dotX = textX.roundToInt()
                    val dotY = (centerY - dotSize / 2.0).roundToInt()
                    g.color = DocumentColumnsPanel.accent(family)
                    g.fillOval(dotX, dotY, dotSize, dotSize)
                }
                textX += (geometry.familyDotSpace * viewport.zoom).toFloat()
            }

            // Label & metric badge
            val isBranchActive = cursorHl?.contains(i) == true || hoverHl?.contains(i) == true
            val useBold = i == state.cursorIndex || i == state.hoveredIndex || (node.entry.directory && isBranchActive)
            val labelFont = if (useBold) boldFont else plainFont
            val lm = if (useBold) boldMetrics else plainMetrics
            val baselineY = (centerY + (lm.ascent - lm.descent) / 2.0).toFloat()

            val labelText = geometry.nodeLabel(node)
            g.font = labelFont
            val viewed = state.isViewed(node)
            g.color = if (viewed) UIUtil.getContextHelpForeground() else UIUtil.getLabelForeground()
            g.drawString(labelText, textX, baselineY)

            val badgeX = textX + lm.stringWidth(labelText)
            val badgeText = geometry.nodeBadge(node)
            g.font = plainFont
            g.color = if (metric.diffSeries != null) state.numberColor else UIUtil.getContextHelpForeground()
            g.drawString(badgeText, badgeX, baselineY)
            var visibleRowEndX = (badgeX + plainMetrics.stringWidth(badgeText)).toDouble()
            if (groupHl != null && i in groupHl.collapsedContainers) {
                val dotSize = (JBUI.scale(5) * viewport.zoom).roundToInt().coerceAtLeast(3)
                val dotX = (visibleRowEndX + JBUI.scale(3) * viewport.zoom).roundToInt()
                val dotY = (centerY - dotSize / 2.0).roundToInt()
                g.color = groupColor
                g.fillOval(dotX, dotY, dotSize, dotSize)
                visibleRowEndX = (dotX + dotSize).toDouble()
            }
            if (state.canMarkViewed(node)) {
                val rowEnd = startX + geometry.rowContentScreenWidth(node, boldMetrics, plainMetrics)
                val viewedWidth = (geometry.viewedButtonWidth * viewport.zoom).roundToInt()
                val left = rowEnd - geometry.buttonScreenWidth(node)
                paintViewedButton(g, left + viewedWidth / 2.0, centerY, viewed)
                visibleRowEndX = left + viewedWidth
            }
            if (geometry.showRowActions(node)) {
                val rowWidth = geometry.rowContentScreenWidth(node, boldMetrics, plainMetrics)
                visibleRowEndX = startX + rowWidth
                var buttonRightX = visibleRowEndX
                if (geometry.hasConnectionButton(node)) {
                    val connWidth = (geometry.connectionButtonWidth * viewport.zoom).roundToInt()
                    paintConnectionButton(g, buttonRightX - connWidth / 2.0, centerY, node.entry.path)
                    buttonRightX -= connWidth
                }
                if (geometry.hasFocusButton(node)) {
                    val focusW = (geometry.focusButtonWidth * viewport.zoom).roundToInt()
                    paintFocusButton(g, buttonRightX - focusW / 2.0, centerY, node.entry.path)
                    buttonRightX -= focusW
                }
                if (geometry.hasBriefButton(node)) {
                    val briefW = (geometry.briefButtonWidth * viewport.zoom).roundToInt()
                    paintBriefButton(g, buttonRightX - briefW / 2.0, centerY, node.entry.path)
                    buttonRightX -= briefW
                }
                if (geometry.hasSummaryButton(node)) {
                    val summaryW = (geometry.summaryButtonWidth * viewport.zoom).roundToInt()
                    paintSummaryButton(g, buttonRightX - summaryW / 2.0, centerY, node.entry.path)
                    buttonRightX -= summaryW
                }
                if (geometry.hasPreviewButton(node)) {
                    val previewW = (geometry.previewButtonWidth * viewport.zoom).roundToInt()
                    paintPreviewButton(g, buttonRightX - previewW / 2.0, centerY, node.entry.path)
                }
            }
            summaries.paintBriefs(
                g,
                node,
                centerY,
                plainFont,
                visibleRowEndX,
                emphasized = i == state.cursorIndex || isHoveredRow || isActiveTarget,
            )
            layout.summaries[i]?.let { block ->
                summaries.paintBlock(g, node, block, summaryFont)
            }
        }
    }

    private fun paintViewedButton(
        g: Graphics2D,
        x: Double,
        y: Double,
        viewed: Boolean,
    ) {
        val radius = (JBUI.scale(5) * viewport.zoom).coerceAtLeast(2.0)
        val size = radius * 2
        g.color = if (viewed) state.accentColor else UIUtil.getContextHelpForeground()
        g.stroke = BasicStroke(viewport.zoom.toFloat().coerceAtLeast(1f))
        g.draw(RoundRectangle2D.Double(x - radius, y - radius, size, size, radius * 0.4, radius * 0.4))
        if (viewed) {
            g.draw(
                Path2D.Double().apply {
                    moveTo(x - radius * 0.55, y)
                    lineTo(x - radius * 0.13, y + radius * 0.4)
                    lineTo(x + radius * 0.6, y - radius * 0.4)
                },
            )
        }
    }

    /** An eye: preview this row's source or diff. Filled while pinned, accented while shown. */
    private fun paintPreviewButton(
        g: Graphics2D,
        x: Double,
        y: Double,
        path: String,
    ) {
        val pinned = state.pinnedPreviewPath == path
        val shown = state.shownPreviewPath == path
        val halfW = (JBUI.scale(6) * viewport.zoom).coerceAtLeast(3.0)
        val halfH = (JBUI.scale(4) * viewport.zoom).coerceAtLeast(2.0)
        val strokeBase = viewport.zoom.toFloat().coerceAtLeast(1f)
        g.color = if (pinned || shown) state.accentColor else UIUtil.getContextHelpForeground()
        g.stroke = BasicStroke(if (pinned) strokeBase * 1.4f else strokeBase, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
        g.draw(
            Path2D.Double().apply {
                moveTo(x - halfW, y)
                quadTo(x, y - halfH * 2, x + halfW, y)
                quadTo(x, y + halfH * 2, x - halfW, y)
                closePath()
            },
        )
        val pupil = (JBUI.scale(2) * viewport.zoom).coerceAtLeast(1.5)
        val eye = Ellipse2D.Double(x - pupil, y - pupil, pupil * 2, pupil * 2)
        if (pinned) g.fill(eye) else g.draw(eye)
    }

    private fun paintFocusButton(
        g: Graphics2D,
        x: Double,
        y: Double,
        path: String,
    ) {
        val active = state.focusSelection?.path == path
        val radius = (JBUI.scale(4) * viewport.zoom).coerceAtLeast(2.0)
        val tick = (JBUI.scale(2) * viewport.zoom).coerceAtLeast(1.0)
        val cx = x.roundToInt()
        val cy = y.roundToInt()
        val r = radius.roundToInt()
        val t = tick.roundToInt()
        val dot = (JBUI.scale(2) * viewport.zoom).roundToInt().coerceAtLeast(2)
        val strokeBase = viewport.zoom.toFloat().coerceAtLeast(1f)
        g.color = if (active) state.accentColor else UIUtil.getContextHelpForeground()
        g.stroke = BasicStroke(if (active) strokeBase * 1.4f else strokeBase)
        g.drawOval(cx - r, cy - r, r * 2, r * 2)
        g.fillOval(cx - dot / 2, cy - dot / 2, dot, dot)
        g.drawLine(cx, cy - r - t, cx, cy - r + 1)
        g.drawLine(cx, cy + r - 1, cx, cy + r + t)
        g.drawLine(cx - r - t, cy, cx - r + 1, cy)
        g.drawLine(cx + r - 1, cy, cx + r + t, cy)
    }

    private fun paintSummaryButton(
        g: Graphics2D,
        x: Double,
        y: Double,
        path: String,
    ) {
        val active = path in state.expandedSummaryPaths
        val halfW = (JBUI.scale(4) * viewport.zoom).coerceAtLeast(2.0)
        val halfH = (JBUI.scale(5) * viewport.zoom).coerceAtLeast(2.5)
        val left = (x - halfW).roundToInt()
        val top = (y - halfH).roundToInt()
        val width = (halfW * 2).roundToInt().coerceAtLeast(4)
        val height = (halfH * 2).roundToInt().coerceAtLeast(5)
        val arc = (JBUI.scale(2) * viewport.zoom).roundToInt().coerceAtLeast(1)
        val strokeBase = viewport.zoom.toFloat().coerceAtLeast(1f)
        g.color = if (active) state.accentColor else UIUtil.getContextHelpForeground()
        g.stroke = BasicStroke(if (active) strokeBase * 1.35f else strokeBase, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
        g.drawRoundRect(left, top, width, height, arc, arc)
        val pad = (JBUI.scale(2) * viewport.zoom).roundToInt().coerceAtLeast(1)
        val textRight = (left + width - pad).coerceAtLeast(left + pad + 1)
        val line1Y = (y - halfH * 0.28).roundToInt()
        val line2Y = (y + halfH * 0.28).roundToInt()
        g.drawLine(left + pad, line1Y, textRight, line1Y)
        g.drawLine(left + pad, line2Y, (left + pad + (textRight - left - pad) * 0.7).roundToInt(), line2Y)
    }

    private fun paintBriefButton(
        g: Graphics2D,
        x: Double,
        y: Double,
        path: String,
    ) {
        val active = state.requestedBriefPath == path
        val half = (JBUI.scale(5) * viewport.zoom).coerceAtLeast(2.0)
        val gap = (JBUI.scale(3) * viewport.zoom).coerceAtLeast(1.5)
        val left = (x - half).roundToInt()
        g.color = if (active) state.accentColor else UIUtil.getContextHelpForeground()
        g.stroke =
            BasicStroke(
                viewport.zoom.toFloat().coerceAtLeast(1f) * if (active) 1.4f else 1f,
                BasicStroke.CAP_ROUND,
                BasicStroke.JOIN_ROUND,
            )
        // Three text lines of decreasing length.
        for ((row, length) in listOf(1.0, 0.75, 0.5).withIndex()) {
            val lineY = (y + (row - 1) * gap).roundToInt()
            g.drawLine(left, lineY, (left + 2 * half * length).roundToInt(), lineY)
        }
    }

    private fun paintConnectionButton(
        g: Graphics2D,
        x: Double,
        y: Double,
        path: String,
    ) {
        val active = state.connectionSelection?.path == path
        val radius = (JBUI.scale(5) * viewport.zoom).coerceAtLeast(2.0)
        val dot = (JBUI.scale(3) * viewport.zoom).roundToInt().coerceAtLeast(2)
        val left = (x - radius).roundToInt()
        val right = (x + radius).roundToInt()
        val upper = (y - radius).roundToInt()
        val lower = (y + radius).roundToInt()
        val middle = y.roundToInt()
        g.color = if (active) TreeBoardPalette.outgoing else UIUtil.getContextHelpForeground()
        g.stroke = BasicStroke(viewport.zoom.toFloat().coerceAtLeast(1f))
        g.drawLine(left, middle, right, upper)
        g.drawLine(left, middle, right, lower)
        g.fillOval(left - dot / 2, middle - dot / 2, dot, dot)
        g.fillOval(right - dot / 2, upper - dot / 2, dot, dot)
        g.fillOval(right - dot / 2, lower - dot / 2, dot, dot)
    }

    private fun drawChevron(
        g: Graphics2D,
        startX: Double,
        centerY: Double,
        collapsed: Boolean,
        color: Color,
    ) {
        val cx = startX + (geometry.toggleWidth * viewport.zoom) * 0.42
        val cy = centerY
        val r = (3.6 * viewport.zoom).coerceAtLeast(2.5)
        val poly =
            if (collapsed) {
                Polygon(
                    intArrayOf((cx - r * 0.5).roundToInt(), (cx + r * 0.8).roundToInt(), (cx - r * 0.5).roundToInt()),
                    intArrayOf((cy - r).roundToInt(), cy.roundToInt(), (cy + r).roundToInt()),
                    3,
                )
            } else {
                Polygon(
                    intArrayOf((cx - r).roundToInt(), (cx + r).roundToInt(), cx.roundToInt()),
                    intArrayOf((cy - r * 0.5).roundToInt(), (cy - r * 0.5).roundToInt(), (cy + r * 0.8).roundToInt()),
                    3,
                )
            }
        g.color = color
        g.fillPolygon(poly)
    }
}
