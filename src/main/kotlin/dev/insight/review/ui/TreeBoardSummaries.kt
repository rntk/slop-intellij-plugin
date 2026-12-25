package dev.insight.review.ui

import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.ui.JBColor
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.insight.linkedtext.ContextualLinkedTextNavigator
import dev.insight.linkedtext.LineLinkMatch
import dev.insight.linkedtext.LinkedTextFollower
import dev.insight.linkedtext.LinkedTextLinks
import dev.insight.linkedtext.PlainTextLinks
import dev.insight.review.SummaryLinkSpan
import dev.insight.review.TreeBoardNode
import dev.insight.review.WrappedSummaryLine
import dev.insight.review.lineLinkSpans
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import java.awt.BasicStroke
import java.awt.Font
import java.awt.FontMetrics
import java.awt.Graphics2D
import java.awt.Point
import java.awt.Rectangle
import java.awt.geom.RoundRectangle2D
import javax.swing.JComponent
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

/** A summary or brief shown at the row of [path]; its links are found once per text. */
internal data class SummaryText(
    val path: String,
    val text: String,
)

/** A code link in a summary or brief on the canvas. */
internal data class SummaryLinkHit(
    val text: SummaryText,
    val match: LineLinkMatch,
)

private data class SummaryBlockGeometry(
    val boxX: Double,
    val boxY: Double,
    val boxW: Double,
    val boxH: Double,
    val padX: Double,
    val padY: Double,
    val barW: Double,
    val stepY: Double,
    val textX: Float,
    val firstBaseline: Double,
    val metrics: FontMetrics,
)

/** Finds the code links in the summaries and briefs that [shownTexts] lists, and opens them. The [canvas] repaints as they resolve. */
internal class TreeBoardSummaryLinks(
    private val project: Project?,
    private val canvas: JComponent,
    private val summaryLinkNavigator: ((String) -> ContextualLinkedTextNavigator)?,
    private val shownTexts: () -> Set<SummaryText>,
) {
    private val resolved = HashMap<SummaryText, PlainTextLinks>()
    private val jobs = HashMap<SummaryText, Job>()
    private var listening = false
    private val linksChanged: () -> Unit = { load() }

    fun matches(key: SummaryText): List<LineLinkMatch> = resolved[key]?.matches.orEmpty()

    fun start() {
        listen(true)
        load()
    }

    fun stop() {
        listen(false)
        jobs.values.forEach { it.cancel() }
        jobs.clear()
    }

    private fun listen(on: Boolean) {
        val ownerProject = project?.takeUnless { it.isDisposed } ?: return
        if (on == listening) return
        listening = on
        val links = ownerProject.service<LinkedTextLinks>()
        if (on) links.addListener(linksChanged) else links.removeListener(linksChanged)
    }

    fun load() {
        val ownerProject = project?.takeUnless { it.isDisposed } ?: return
        val texts = shownTexts()
        resolved.keys.retainAll(texts)
        for (key in jobs.keys - texts) jobs.remove(key)?.cancel()
        if (texts.isEmpty()) return
        val links = ownerProject.service<LinkedTextLinks>()
        for (key in texts) {
            val (path, text) = key
            val navigator = summaryLinkNavigator?.invoke(path)
            val defaultFile = navigator?.defaultFile() ?: path
            val extras = navigator?.extraFiles().orEmpty()
            val cached = links.cachedPlain(text, defaultFile, extras)
            if (cached != null) {
                if (resolved[key] !== cached) {
                    resolved[key] = cached
                    canvas.repaint()
                }
                continue
            }
            if (jobs[key]?.isActive == true) continue
            jobs[key] =
                links.coroutineScope.launch(Dispatchers.EDT) {
                    while (true) {
                        val next =
                            try {
                                links.findPlain(text, defaultFile, extras)
                            } catch (e: CancellationException) {
                                currentCoroutineContext().ensureActive()
                                continue
                            }
                        if (resolved[key] !== next) {
                            resolved[key] = next
                            canvas.repaint()
                        }
                        break
                    }
                }
        }
    }

    fun follower(key: SummaryText): LinkedTextFollower? {
        val ownerProject = project?.takeUnless { it.isDisposed } ?: return null
        val links = ownerProject.service<LinkedTextLinks>()
        return LinkedTextFollower(
            ownerProject,
            links.coroutineScope,
            canvas,
            { summaryLinkNavigator?.invoke(key.path) },
            { resolved[key]?.index },
        )
    }
}

/** The inline summary blocks beneath files and the one-line briefs beside rows: their drawing and the links in them. */
internal class TreeBoardSummaries(
    private val state: TreeBoardState,
    private val geometry: TreeBoardGeometry,
    private val links: TreeBoardSummaryLinks,
    private val fontMetrics: (Font) -> FontMetrics,
) {
    private val board get() = state.board
    private val viewport get() = state.viewport

    /** The link under the pointer. */
    var hovered: SummaryLinkHit? = null

    private fun blockGeometry(
        node: TreeBoardNode,
        block: WrappedSummaryBlock,
        metrics: FontMetrics,
    ): SummaryBlockGeometry {
        val boxX = viewport.worldToScreenX(geometry.nodeContentStartWorldX(node.depth) + geometry.summaryIndent)
        val boxY = viewport.worldToScreenY(geometry.rowHeaderBottomWorld(node.index) + geometry.summaryTopGap)
        val padX = geometry.summaryPadX * viewport.zoom
        val padY = geometry.summaryPadY * viewport.zoom
        val barW = (JBUI.scale(2) * viewport.zoom).coerceAtLeast(1.5)
        val maxScreenLineW = block.lines.maxOf { metrics.stringWidth(it.text) }.toDouble()
        val boxW = maxOf(block.blockWidth * viewport.zoom, maxScreenLineW + padX * 2 + barW * 0.5)
        val boxH = block.blockHeight * viewport.zoom
        val stepY = block.lineHeight * viewport.zoom
        val textX = (boxX + padX + barW * 0.5).toFloat()
        val firstBaseline = boxY + padY + (stepY - metrics.height) / 2.0 + metrics.ascent
        return SummaryBlockGeometry(boxX, boxY, boxW, boxH, padX, padY, barW, stepY, textX, firstBaseline, metrics)
    }

    fun linkScreenBounds(
        node: TreeBoardNode,
        match: LineLinkMatch,
    ): Rectangle? {
        val block = geometry.rowLayout().summaries[node.index] ?: return null
        val metrics = fontMetrics(geometry.scaledSummaryFont())
        val geom = blockGeometry(node, block, metrics)
        var result: Rectangle? = null
        for ((idx, line) in block.lines.withIndex()) {
            val span = lineLinkSpans(line, listOf(match)).firstOrNull() ?: continue
            val startX = geom.textX + geom.metrics.stringWidth(line.text.substring(0, span.startCol))
            val endX = geom.textX + geom.metrics.stringWidth(line.text.substring(0, span.endCol))
            val topY = geom.boxY + geom.padY + idx * geom.stepY
            val rect =
                Rectangle(
                    floor(startX.toDouble()).toInt(),
                    floor(topY).toInt(),
                    ceil((endX - startX).toDouble()).toInt().coerceAtLeast(1),
                    ceil(geom.stepY).toInt().coerceAtLeast(1),
                )
            result = result?.union(rect) ?: rect
        }
        return result
    }

    fun linkAt(point: Point): SummaryLinkHit? {
        val wy = viewport.screenToWorldY(point.y.toDouble())
        val node = board.nodes.getOrNull(geometry.rowIndexAtWorldY(wy)) ?: return null
        if (wy >= geometry.rowHeaderBottomWorld(node.index)) return blockLinkAt(node, point)
        if (state.briefs == null) return null
        val metrics = fontMetrics(geometry.scaledFont(bold = false))
        for ((segment, x) in positionedBriefs(node, metrics)) {
            val key = SummaryText(node.entry.path, segment.text)
            val match =
                briefLinkSpans(key, segment).firstOrNull {
                    val start = x + metrics.stringWidth(segment.text.substring(0, it.startCol))
                    val end = x + metrics.stringWidth(segment.text.substring(0, it.endCol))
                    point.x >= start && point.x < end
                }
            if (match != null) return SummaryLinkHit(key, match.match)
        }
        return null
    }

    private fun blockLinkAt(
        node: TreeBoardNode,
        point: Point,
    ): SummaryLinkHit? {
        val block = geometry.rowLayout().summaries[node.index] ?: return null
        val path = node.entry.path
        val key = SummaryText(path, state.fileSummaries.getValue(path))
        val matches = links.matches(key)
        if (matches.isEmpty()) return null
        val metrics = fontMetrics(geometry.scaledSummaryFont())
        val geom = blockGeometry(node, block, metrics)
        if (point.x < geom.boxX || point.x > geom.boxX + geom.boxW || point.y < geom.boxY || point.y > geom.boxY + geom.boxH) {
            return null
        }
        val lineIdx = floor((point.y - (geom.boxY + geom.padY)) / geom.stepY).toInt()
        val line = block.lines.getOrNull(lineIdx) ?: return null
        for (span in lineLinkSpans(line, matches)) {
            val startX = geom.textX + geom.metrics.stringWidth(line.text.substring(0, span.startCol))
            val endX = geom.textX + geom.metrics.stringWidth(line.text.substring(0, span.endCol))
            if (point.x >= startX && point.x <= endX) {
                return SummaryLinkHit(key, span.match)
            }
        }
        return null
    }

    fun paintBlock(
        g: Graphics2D,
        node: TreeBoardNode,
        block: WrappedSummaryBlock,
        font: Font,
    ) {
        g.font = font
        val geom = blockGeometry(node, block, g.getFontMetrics(font))
        val arc = 6.0 * viewport.zoom
        val shape = RoundRectangle2D.Double(geom.boxX, geom.boxY, geom.boxW, geom.boxH, arc, arc)
        g.color = TreeBoardPalette.card
        g.fill(shape)
        g.color = JBColor.border()
        g.stroke = BasicStroke((1.0f * viewport.zoom.toFloat()).coerceAtLeast(1.0f))
        g.draw(shape)
        val barMargin = 2.0 * viewport.zoom
        g.color = TreeBoardPalette.alpha(state.accentColor, 180)
        g.fill(
            RoundRectangle2D.Double(
                geom.boxX,
                geom.boxY + barMargin,
                geom.barW,
                (geom.boxH - barMargin * 2).coerceAtLeast(1.0),
                geom.barW,
                geom.barW,
            ),
        )
        val path = node.entry.path
        val key = SummaryText(path, state.fileSummaries.getValue(path))
        val matches = links.matches(key)
        for ((idx, line) in block.lines.withIndex()) {
            val baseline = (geom.firstBaseline + idx * geom.stepY).toFloat()
            paintLinkedLine(g, key, line.text, lineLinkSpans(line, matches), geom.textX, baseline, geom.metrics)
        }
    }

    private fun paintLinkedLine(
        g: Graphics2D,
        key: SummaryText,
        text: String,
        spans: List<SummaryLinkSpan>,
        x: Float,
        baseline: Float,
        metrics: FontMetrics,
    ) {
        var col = 0
        var start = x
        val underlineY = (baseline + 1.5f * viewport.zoom.toFloat()).roundToInt()
        for (span in spans) {
            g.color = UIUtil.getLabelForeground()
            g.drawString(text.substring(col, span.startCol), start, baseline)
            start = x + metrics.stringWidth(text.substring(0, span.startCol))
            val end = x + metrics.stringWidth(text.substring(0, span.endCol))
            val isHovered = hovered == SummaryLinkHit(key, span.match)
            g.color = JBUI.CurrentTheme.Link.Foreground.ENABLED
            g.drawString(text.substring(span.startCol, span.endCol), start, baseline)
            val weight = if (isHovered) 1.6f else 1.0f
            val minimum = if (isHovered) 1.5f else 1.0f
            g.stroke = BasicStroke((weight * viewport.zoom.toFloat()).coerceAtLeast(minimum))
            g.drawLine(start.roundToInt(), underlineY, end.roundToInt().coerceAtLeast(start.roundToInt() + 1), underlineY)
            start = end
            col = span.endCol
        }
        g.color = UIUtil.getLabelForeground()
        g.drawString(text.substring(col), start, baseline)
    }

    private fun positionedBriefs(
        node: TreeBoardNode,
        metrics: FontMetrics,
    ): List<Pair<BriefSegment, Float>> {
        val segments = geometry.briefSegments(node.entry.path)
        if (segments.isEmpty()) return emptyList()
        val startUnpanned =
            geometry.briefStartUnpanned(node, fontMetrics(geometry.scaledFont(bold = true)), metrics) ?: return emptyList()
        var x = (startUnpanned + viewport.panX).toFloat()
        val separatorWidth = metrics.stringWidth(TREE_BRIEF_SEPARATOR)
        return segments.map { segment ->
            val textStart = x + metrics.stringWidth(segment.prefix)
            x = textStart + metrics.stringWidth(segment.text) + separatorWidth
            segment to textStart
        }
    }

    private fun briefLinkSpans(
        key: SummaryText,
        segment: BriefSegment,
    ): List<SummaryLinkSpan> {
        if (!segment.ready) return emptyList()
        val matches = links.matches(key)
        if (matches.isEmpty()) return emptyList()
        val text = segment.text
        return lineLinkSpans(WrappedSummaryLine(text, 0, text.length, IntArray(text.length) { it }), matches)
    }

    private fun paintBriefLeader(
        g: Graphics2D,
        path: String,
        visibleRowEndX: Double,
        briefStartX: Double,
        centerY: Double,
        emphasized: Boolean,
    ) {
        val current = state.briefs ?: return
        val leaderStartX = visibleRowEndX + JBUI.scale(6) * viewport.zoom
        val leaderEndX = briefStartX - JBUI.scale(6) * viewport.zoom
        if (leaderEndX - leaderStartX < JBUI.scale(4) * viewport.zoom) return
        val strokeWidth = (JBUI.scale(if (emphasized) 2 else 1) * viewport.zoom).toFloat().coerceAtLeast(if (emphasized) 1.6f else 1.2f)
        val solid = BasicStroke(strokeWidth, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
        val dashed =
            BasicStroke(
                strokeWidth,
                BasicStroke.CAP_BUTT,
                BasicStroke.JOIN_ROUND,
                1f,
                floatArrayOf(strokeWidth * 3, strokeWidth * 2),
                0f,
            )
        val x1 = leaderStartX.roundToInt()
        val x2 = leaderEndX.roundToInt()
        val yMid = centerY.roundToInt()
        if (path == current.path) {
            g.color = TreeBoardPalette.alpha(state.accentColor, if (emphasized) 220 else 150)
            g.stroke = solid
            g.drawLine(x1, yMid, x2, yMid)
            return
        }
        val hasIncoming = path in current.incoming
        val hasOutgoing = path in current.outgoing
        when {
            hasIncoming && hasOutgoing -> {
                val dy = (2.0 * viewport.zoom).roundToInt().coerceAtLeast(2)
                g.color = TreeBoardPalette.alpha(TreeBoardPalette.incoming, if (emphasized) 235 else 175)
                g.stroke = dashed
                g.drawLine(x1, yMid - dy, x2, yMid - dy)
                g.color = TreeBoardPalette.alpha(TreeBoardPalette.outgoing, if (emphasized) 235 else 175)
                g.stroke = solid
                g.drawLine(x1, yMid + dy, x2, yMid + dy)
            }
            hasIncoming -> {
                g.color = TreeBoardPalette.alpha(TreeBoardPalette.incoming, if (emphasized) 235 else 175)
                g.stroke = dashed
                g.drawLine(x1, yMid, x2, yMid)
            }
            hasOutgoing -> {
                g.color = TreeBoardPalette.alpha(TreeBoardPalette.outgoing, if (emphasized) 235 else 175)
                g.stroke = solid
                g.drawLine(x1, yMid, x2, yMid)
            }
        }
    }

    fun paintBriefs(
        g: Graphics2D,
        node: TreeBoardNode,
        centerY: Double,
        font: Font,
        visibleRowEndX: Double,
        emphasized: Boolean,
    ) {
        g.font = font
        val metrics = g.getFontMetrics(font)
        val positioned = positionedBriefs(node, metrics)
        if (positioned.isEmpty()) return
        val first = positioned.first()
        val briefStartX = (first.second - metrics.stringWidth(first.first.prefix)).toDouble()
        paintBriefLeader(g, node.entry.path, visibleRowEndX, briefStartX, centerY, emphasized)
        val baseline = (centerY + (metrics.ascent - metrics.descent) / 2.0).toFloat()
        for ((index, entry) in positioned.withIndex()) {
            val (segment, x) = entry
            val prefixX = x - metrics.stringWidth(segment.prefix)
            if (index > 0) {
                g.color = UIUtil.getContextHelpForeground()
                g.drawString(TREE_BRIEF_SEPARATOR, prefixX - metrics.stringWidth(TREE_BRIEF_SEPARATOR), baseline)
            }
            g.color = segment.color
            g.drawString(segment.prefix, prefixX, baseline)
            val key = SummaryText(node.entry.path, segment.text)
            paintLinkedLine(g, key, segment.text, briefLinkSpans(key, segment), x, baseline, metrics)
        }
    }
}
