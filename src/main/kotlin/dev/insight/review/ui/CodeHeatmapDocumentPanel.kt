package dev.insight.review.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.project.Project
import com.intellij.ui.JBColor
import com.intellij.ui.components.ActionLink
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.insight.agent.SourceSide
import dev.insight.codereview.HeatBlock
import dev.insight.codereview.HeatFile
import dev.insight.ui.pixelBorder
import dev.insight.ui.zoomScaled
import dev.insight.ui.zoomed
import java.awt.BasicStroke
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Cursor
import java.awt.Dimension
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.Rectangle
import java.awt.RenderingHints
import java.awt.Toolkit
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.geom.Point2D
import javax.swing.Box
import javax.swing.BoxLayout
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.SwingUtilities
import javax.swing.Timer
import kotlin.math.roundToInt

/** What the heatmap knows about each block: scores and failures by [HeatBlock.id], and the threshold that marks a hit. */
internal data class HeatScores(
    val scores: Map<String, Double> = emptyMap(),
    val failures: Map<String, String> = emptyMap(),
    val threshold: Double = 0.5,
    /** The block a jump selected, by [HeatBlock.key]; outlined until another one is. */
    val current: String? = null,
)

/**
 * The heatmap read as its source: every file whole down the middle, each block tinted by how likely it is to match the
 * query, and a histogram rail on the right with one bar per block beside exactly its lines. Blocks below the threshold
 * keep only their gutter mark, so the hits stand out at any zoom.
 */
internal class CodeHeatmapDocumentPanel(
    val files: List<HeatFile>,
    private val zoom: Double,
    private val project: Project?,
    private val syntaxHighlights: SourceSyntaxHighlights?,
    private val openBlock: (HeatBlock) -> Unit,
) : ZoomableDocumentPanel() {
    private val stickyHeaders = StickyCardHeaders()
    private val views = mutableListOf<SourceTextView>()
    private val rails = mutableListOf<HeatRail>()
    private val headers = mutableListOf<JLabel>()
    private val sections = mutableListOf<JComponent>()
    private val codeTops = mutableListOf<Int>()
    private var railX = 0
    private val rulerFont = JBFont.small().zoomed(DocumentColumnsPanel.cardScale(zoom))
    private val rulerMetrics = getFontMetrics(rulerFont)
    private val rulerTickHeight = scaled(4)
    private val rulerHeight = rulerMetrics.height + rulerTickHeight + JBUI.scale(4)
    private val tickLabelWidth = rulerMetrics.stringWidth(percent(1.0))
    private val axisInset = (tickLabelWidth + 1) / 2 + JBUI.scale(2)
    private val railWidth =
        maxOf(
            zoomScaled(RAIL_WIDTH, maxOf(zoom, 1.0)),
            2 * axisInset + (TICK_COUNT - 1) * (tickLabelWidth + JBUI.scale(4)) + 1,
        )
    private var hovered: HeatBlock? = null
    private var heat = HeatScores()

    /** How long a single click on code waits for a second one before it focuses, in milliseconds. */
    internal var codeClickDelay: Int = (Toolkit.getDefaultToolkit().getDesktopProperty("awt.multiClickInterval") as? Int) ?: 500

    init {
        isOpaque = false
        val gap = scaled(GAP)
        var width = 0
        var y = 0
        for ((index, file) in files.withIndex()) {
            val section = section(index, file)
            val size = section.preferredSize
            section.setBounds(0, y, size.width, size.height)
            add(section)
            sections += section
            width = maxOf(width, size.width)
            codeTops += y + section.insets.top + (section.getClientProperty(HEADER_HEIGHT) as Int)
            y += size.height + scaled(SECTION_GAP)
        }
        railX = width + gap
        for ((index, section) in sections.withIndex()) {
            val rail =
                HeatRail(index).apply {
                    setBounds(railX, section.y, railWidth, section.height)
                    doLayout()
                }
            rails += rail
            add(rail)
        }
        preferredSize = Dimension(railX + railWidth, (y - scaled(SECTION_GAP)).coerceAtLeast(0))
    }

    fun updateStickyHeaders(top: Int) = stickyHeaders.update(top)

    /** Shows [scores] without rebuilding: tints, gutter marks, rail bars and file headers. */
    fun applyScores(scores: HeatScores) {
        heat = scores
        for ((index, file) in files.withIndex()) {
            val view = views[index]
            view.marks = file.blocks.map { SourceTextView.LineBand(it.lines, markColor(it)) }
            view.bands =
                file.blocks.mapNotNull { block ->
                    val score = heat.scores[block.id]
                    when {
                        block === hovered -> SourceTextView.LineBand(block.lines, HOVER)
                        block.key == heat.current -> SourceTextView.LineBand(block.lines, CURRENT)
                        score != null && score >= heat.threshold -> SourceTextView.LineBand(block.lines, heatColor(score, BAND_ALPHA))
                        else -> null
                    }
                }
            headers[index].text = fileFacts(file)
            rails[index].repaint()
        }
    }

    /** The code block of [block], spanning its file section's width and its lines. */
    fun blockBounds(block: HeatBlock): Rectangle? {
        val file = fileOf(block).takeIf { it >= 0 } ?: return null
        return blockBounds(file, block)
    }

    private fun blockBounds(
        file: Int,
        block: HeatBlock,
    ): Rectangle {
        val view = views[file]
        val top = codeTops[file] + view.lineTop(block.lines.first)
        val bottom = codeTops[file] + view.lineTop(block.lines.last) + view.rowHeight
        return Rectangle(0, top, railX + railWidth, bottom - top)
    }

    fun fileOf(block: HeatBlock): Int = files.indexOfFirst { it.absolutePath == block.absolutePath }

    /** Zooms onto [block] through the navigation, remembering the way back. */
    fun focus(block: HeatBlock) {
        focusBlock?.invoke { panel ->
            val heatmap = panel as? CodeHeatmapDocumentPanel ?: return@invoke null
            val file = heatmap.fileOf(block).takeIf { it >= 0 } ?: return@invoke null
            DocumentFocusTarget(file, heatmap.blockBounds(file, block))
        }
    }

    override fun focusTopInset(file: Int): Int =
        (sections.getOrNull(file)?.getClientProperty(HEADER_HEIGHT) as? Int ?: 0) + (views.getOrNull(file)?.lineTop(1) ?: 0)

    override fun zoomAnchor(
        x: Double,
        y: Double,
    ): DeepTopicsZoomAnchor? {
        val (rows, owners) = zoomRows()
        if (rows.isEmpty()) return null
        val row = documentBandAnchor(rows, y.coerceIn(rows.first().first.toDouble(), rows.last().second.toDouble())) ?: return null
        return DeepTopicsZoomAnchor(row, documentBandAnchor(zoomColumns(owners[row.band]), x))
    }

    override fun resolveZoomAnchor(
        anchor: DeepTopicsZoomAnchor,
        fallbackX: Double,
    ): Point2D.Double? {
        val (rows, owners) = zoomRows()
        val y = resolveDocumentBandAnchor(anchor.row, rows) ?: return null
        val x = anchor.column?.let { resolveDocumentBandAnchor(it, zoomColumns(owners[anchor.row.band])) } ?: fallbackX
        return Point2D.Double(x, y)
    }

    private fun zoomRows(): Pair<List<Pair<Int, Int>>, List<Int>> {
        val rows = ArrayList<Pair<Int, Int>>()
        val owners = ArrayList<Int>()
        for ((index, section) in sections.withIndex()) {
            val view = views[index]
            val code = codeTops[index]
            rows += section.y to code + view.lineTop(1)
            owners += index
            for (line in 1..view.lineCount) {
                val top = code + view.lineTop(line)
                rows += top to top + view.rowHeight
                owners += index
            }
        }
        return rows to owners
    }

    private fun zoomColumns(file: Int): List<Pair<Int, Int>> {
        val section = sections[file]
        return listOf(section.x to section.x + section.width, railX to railX + railWidth)
    }

    private fun section(
        index: Int,
        file: HeatFile,
    ): JComponent =
        JPanel(stickyHeaders.layout()).apply {
            name = "heat-file:${file.absolutePath}"
            background = UIUtil.getListBackground()
            border = JBUI.Borders.compound(JBUI.Borders.customLine(JBColor.border(), 1), JBUI.Borders.empty(1))
            val heading = fileHeader(file)
            add(heading, BorderLayout.NORTH)
            stickyHeaders.add(this, heading)
            val view =
                SourceTextView(file.text, 0, zoom) { line -> hover(line?.let(file::blockAt)) }.apply {
                    name = "heat-source:${file.absolutePath}"
                    enableNavigation(project, file.filePath, file.text, file.absolutePath, SourceSide.CURRENT, null)
                    addMouseListener(clicks { e -> lineAt(e.y)?.let(file::blockAt) })
                }
            syntaxHighlights?.attach(file.filePath, file.text, view)
            views += view
            add(view, BorderLayout.CENTER)
            putClientProperty(HEADER_HEIGHT, heading.preferredSize.height)
        }

    /** Single click focuses the block after the double-click interval; double click opens it in the editor. */
    private fun clicks(blockAt: (MouseEvent) -> HeatBlock?) =
        object : MouseAdapter() {
            private var pending: Timer? = null

            override fun mouseClicked(e: MouseEvent) {
                if (!SwingUtilities.isLeftMouseButton(e) || e.modifiersEx != 0 || e.isConsumed) return
                pending?.stop()
                pending = null
                val block = blockAt(e) ?: return
                if (e.clickCount == 2) {
                    openBlock(block)
                } else if (e.clickCount ==
                    1
                ) {
                    pending =
                        Timer(codeClickDelay) {
                            pending = null
                            focus(block)
                        }.apply {
                            isRepeats = false
                            start()
                        }
                }
            }
        }

    private fun fileHeader(file: HeatFile): JComponent =
        object : JPanel(BorderLayout(scaled(6), 0)) {
            override fun getPreferredSize(): Dimension = super.getPreferredSize().apply { height = maxOf(height, rulerHeight) }
        }.apply {
            background = UIUtil.getPanelBackground()
            border =
                JBUI.Borders.compound(
                    JBUI.Borders.customLineBottom(JBColor.border()),
                    pixelBorder(scaled(4), scaled(8), scaled(4), scaled(4)),
                )
            toolTipText = file.filePath
            add(
                JPanel().apply {
                    layout = BoxLayout(this, BoxLayout.X_AXIS)
                    isOpaque = false
                    val fileName = file.filePath.substringAfterLast('/')
                    add(JLabel(FileTypeManager.getInstance().getFileTypeByFileName(fileName).icon ?: AllIcons.FileTypes.Any_type))
                    add(Box.createHorizontalStrut(scaled(6)))
                    add(
                        ActionLink(file.filePath) { file.blocks.firstOrNull()?.let(openBlock) }.apply {
                            font =
                                JBFont
                                    .label()
                                    .asBold()
                                    .forReviewName()
                                    .zoomed(zoom)
                            toolTipText = "Open ${file.filePath}"
                            minimumSize = Dimension(0, preferredSize.height)
                        },
                    )
                    add(Box.createHorizontalStrut(scaled(6)))
                    add(
                        JLabel(fileFacts(file)).apply {
                            name = "heat-file-facts"
                            font = JBFont.small().zoomed(zoom)
                            foreground = UIUtil.getContextHelpForeground()
                            minimumSize = Dimension(0, preferredSize.height)
                            headers += this
                        },
                    )
                },
                BorderLayout.CENTER,
            )
        }

    private fun fileFacts(file: HeatFile): String {
        val scored = file.blocks.mapNotNull { heat.scores[it.id] }
        val blocks = if (file.blocks.size == 1) "1 block" else "${file.blocks.size} blocks"
        if (scored.isEmpty()) return blocks
        val hits = scored.count { it >= heat.threshold }
        return "$blocks · best ${percent(scored.max())} · $hits ≥ ${percent(heat.threshold)}" +
            if (scored.size < file.blocks.size) " · ${file.blocks.size - scored.size} not scored" else ""
    }

    private fun hover(block: HeatBlock?) {
        if (block === hovered) return
        hovered = block
        for (view in views) view.cursor = if (block != null) Cursor.getPredefinedCursor(Cursor.HAND_CURSOR) else Cursor.getDefaultCursor()
        val index = block?.let(::fileOf)
        views.forEachIndexed { i, view -> view.toolTipText = if (i == index) block?.let(::describe) else null }
        applyScores(heat)
    }

    private fun describe(block: HeatBlock): String {
        val score = heat.scores[block.id]?.let(::percent) ?: heat.failures[block.id]?.let { "failed: $it" } ?: "not scored"
        return "${block.name} · lines ${block.lines.first}-${block.lines.last} · $score"
    }

    private fun markColor(block: HeatBlock): Color =
        heat.scores[block.id]?.let { heatColor(it, 255) }
            ?: if (block.id in heat.failures) JBColor.RED else JBColor.border()

    /** One file's histogram: a bar per block beside its lines, as long as its score. */
    private inner class HeatRail(
        private val file: Int,
    ) : JPanel(stickyHeaders.layout()) {
        private val ruler: JComponent

        init {
            name = "heat-rail:$file"
            isOpaque = false
            val section = sections[file]
            border = pixelBorder(section.insets.top, 0, section.insets.bottom, 0)
            ruler =
                object : JPanel() {
                    override fun paintComponent(g: Graphics) {
                        super.paintComponent(g)
                        val g2 = g as Graphics2D
                        g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
                        g2.font = font
                        val baseline = height - rulerTickHeight - JBUI.scale(2) - rulerMetrics.descent
                        for (tick in 0 until TICK_COUNT) {
                            val fraction = tick.toDouble() / (TICK_COUNT - 1)
                            val x = scoreX(fraction)
                            val label = percent(fraction)
                            g2.color = UIUtil.getContextHelpForeground()
                            g2.drawString(label, x - rulerMetrics.stringWidth(label) / 2, baseline)
                            g2.color = JBColor.border()
                            g2.drawLine(x, height - rulerTickHeight, x, height - 1)
                        }
                        g2.drawLine(scoreX(0.0), height - 1, scoreX(1.0), height - 1)
                    }
                }.apply {
                    name = "heat-ruler:$file"
                    font = rulerFont
                    background = UIUtil.getPanelBackground()
                    cursor = Cursor.getDefaultCursor()
                    preferredSize = Dimension(railWidth, section.getClientProperty(HEADER_HEIGHT) as Int)
                }
            add(ruler, BorderLayout.NORTH)
            stickyHeaders.add(this, ruler)
            cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
            val listener =
                object : MouseAdapter() {
                    override fun mouseMoved(e: MouseEvent) = hover(blockAt(e.y))

                    override fun mouseExited(e: MouseEvent) = hover(null)
                }
            addMouseListener(listener)
            addMouseMotionListener(listener)
            addMouseListener(clicks { blockAt(it.y) })
        }

        private fun top(line: Int) = codeTops[file] - sections[file].y + views[file].lineTop(line)

        private fun scoreX(score: Double) = axisInset + ((width - 2 * axisInset - 1) * score).roundToInt()

        private fun blockAt(y: Int): HeatBlock? {
            if (y >= ruler.y && y < ruler.y + ruler.height) return null
            return files[file].blocks.firstOrNull { y >= top(it.lines.first) && y < top(it.lines.last) + views[file].rowHeight }
        }

        override fun getToolTipText(event: MouseEvent): String? = blockAt(event.y)?.let(::describe)

        override fun paintComponent(g: Graphics) {
            val g2 = g.create() as Graphics2D
            try {
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
                val view = views[file]
                val axisStart = scoreX(0.0)
                val axisEnd = scoreX(1.0)
                // The axis the bars grow from, and a faint line at the threshold.
                g2.color = JBColor.border()
                g2.drawLine(axisStart, top(1), axisStart, top(view.lineCount.coerceAtLeast(1)) + view.rowHeight)
                val thresholdX = scoreX(heat.threshold)
                g2.stroke = BasicStroke(1f, BasicStroke.CAP_BUTT, BasicStroke.JOIN_MITER, 10f, floatArrayOf(3f, 3f), 0f)
                g2.drawLine(thresholdX, top(1), thresholdX, top(view.lineCount.coerceAtLeast(1)) + view.rowHeight)
                g2.stroke = BasicStroke(1f)
                val labelFont = JBFont.small().zoomed(zoom.coerceAtMost(1.4))
                g2.font = labelFont
                val metrics = g2.fontMetrics
                for (block in files[file].blocks) {
                    val y = top(block.lines.first) + 1
                    val height = (top(block.lines.last) + view.rowHeight - 1 - y).coerceAtLeast(1)
                    val score = heat.scores[block.id]
                    when {
                        score == null && block.id in heat.failures -> {
                            g2.color = JBColor.RED
                            g2.drawRect(axisStart, y, axisEnd - axisStart, height - 1)
                        }
                        score == null -> {
                            g2.color = JBColor.border()
                            g2.drawRect(axisStart, y, axisEnd - axisStart, height - 1)
                        }
                        else -> {
                            val barEnd = scoreX(score)
                            val barWidth = (barEnd - axisStart).coerceAtLeast(scaled(2))
                            g2.color = heatColor(score, if (score >= heat.threshold) 230 else 90)
                            g2.fillRect(axisStart, y, barWidth, height)
                            if (height >= metrics.ascent) {
                                val label = percent(score)
                                val inside = barWidth > metrics.stringWidth(label) + scaled(8)
                                val textX = if (inside) axisStart + scaled(4) else axisStart + barWidth + scaled(4)
                                g2.color = if (inside && score >= heat.threshold) Color.WHITE else UIUtil.getContextHelpForeground()
                                g2.drawString(label, textX, y + minOf(height, metrics.height) - metrics.descent)
                            }
                        }
                    }
                    if (block === hovered || block.key == heat.current) {
                        g2.color = JBUI.CurrentTheme.Focus.focusColor()
                        g2.drawRect(axisStart, y - 1, axisEnd - axisStart, height + 1)
                    }
                }
            } finally {
                g2.dispose()
            }
        }
    }

    private fun scaled(value: Int) = zoomScaled(value, zoom)

    companion object {
        private const val HEADER_HEIGHT = "code-heatmap.header-height"
        private const val GAP = 10
        private const val SECTION_GAP = 18
        private const val RAIL_WIDTH = 150
        private const val TICK_COUNT = 5
        private const val BAND_ALPHA = 110
        private val HOVER = JBColor(Color(0x40, 0x80, 0xff, 48), Color(0x58, 0x9d, 0xf6, 56))
        private val CURRENT = JBColor(Color(0x40, 0x80, 0xff, 72), Color(0x58, 0x9d, 0xf6, 80))
        private val COLD = Color(0xf2, 0xc9, 0x4c)
        private val HOT = Color(0xe0, 0x3a, 0x2f)

        /** Yellow for a weak match through red for a strong one, at [alpha]. */
        internal fun heatColor(
            score: Double,
            alpha: Int,
        ): Color {
            val t = score.coerceIn(0.0, 1.0)

            fun mix(
                a: Int,
                b: Int,
            ) = (a + (b - a) * t).roundToInt()
            return Color(mix(COLD.red, HOT.red), mix(COLD.green, HOT.green), mix(COLD.blue, HOT.blue), alpha)
        }

        internal fun percent(value: Double) = "${(value * 100).roundToInt()}%"
    }
}
