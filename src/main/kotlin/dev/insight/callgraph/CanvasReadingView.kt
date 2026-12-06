package dev.insight.callgraph

import com.intellij.ide.ui.UISettings
import com.intellij.ui.JBColor
import com.intellij.util.ui.JBUI
import dev.insight.InsightBundle
import dev.insight.enrichment.CanvasData
import dev.insight.enrichment.CanvasLine
import dev.insight.ui.AccessibleCanvas
import dev.insight.ui.accessibleAs
import dev.insight.ui.editorCodeFont
import java.awt.Color
import java.awt.Cursor
import java.awt.Dimension
import java.awt.Font
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.Point
import java.awt.Rectangle
import java.awt.event.ActionEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.event.MouseMotionAdapter
import javax.swing.AbstractAction
import javax.swing.JScrollPane
import javax.swing.JViewport
import javax.swing.KeyStroke
import javax.swing.SwingUtilities
import javax.swing.UIManager
import kotlin.math.roundToInt

/** A single scrolling surface keeps topic spans aligned with the code or summaries they describe. */
internal class CanvasReadingView(
    private val openSource: (CanvasLine) -> Unit,
) : AccessibleCanvas() {
    var data: CanvasData? = null
        set(value) {
            field = value
            selectedTopic = 0
            describe()
            rebuild()
        }
    var summaryMode = false
        set(value) {
            field = value
            rebuild()
            scrollToTopic()
        }
    var depth = 3
        set(value) {
            field = value
            rebuild()
        }
    var zoom = 1.0
        set(value) {
            val old = field
            field = value.coerceIn(0.25, 2.0)
            rebuild()
            firePropertyChange("zoom", old, field)
        }
    internal var selectedTopic = 0
        private set

    private data class Card(
        val bounds: Rectangle,
        val label: String,
        val topic: Int,
        val level: Int,
    )

    private val cards = mutableListOf<Card>()
    private var unitY = IntArray(0)
    private var topicY = IntArray(0)
    private var lineHeight = JBUI.scale(18)
    private var centerX = 0
    private var centerWidth = JBUI.scale(600)
    private var sideX = 0
    private var contentHeight = JBUI.scale(200)
    private var drag: Point? = null
    private var dragView: Point? = null
    private val accent = JBColor(Color(45, 114, 190), Color(100, 165, 230))

    init {
        isOpaque = true
        isFocusable = true
        accessibleAs(InsightBundle.message("reading.view.accessible.name"), InsightBundle.message("reading.view.empty"))
        toolTipText = InsightBundle.message("reading.view.tooltip")
        addMouseListener(
            object : MouseAdapter() {
                override fun mousePressed(e: MouseEvent) {
                    requestFocusInWindow()
                    val point = Point((e.x / zoom).toInt(), (e.y / zoom).toInt())
                    cards.lastOrNull { it.bounds.contains(point) }?.let {
                        selectTopic(it.topic)
                        return
                    }
                    if (summaryMode && point.x in centerX until centerX + centerWidth) {
                        topicY.indexOfLast { it <= point.y }.takeIf { it >= 0 }?.let {
                            selectTopic(it)
                            return
                        }
                    }
                    if (e.clickCount == 2) sourceAt(point)?.let(openSource)
                    drag = e.locationOnScreen
                    dragView = (parent as? JViewport)?.viewPosition
                }

                override fun mouseReleased(e: MouseEvent) {
                    drag = null
                    dragView = null
                    cursor = Cursor.getDefaultCursor()
                }
            },
        )
        addMouseMotionListener(
            object : MouseMotionAdapter() {
                override fun mouseDragged(e: MouseEvent) {
                    val from = drag ?: return
                    val start = dragView ?: return
                    val viewport = parent as? JViewport ?: return
                    val now = e.locationOnScreen
                    viewport.viewPosition =
                        Point(
                            (start.x + from.x - now.x).coerceIn(0, maxOf(0, width - viewport.width)),
                            (start.y + from.y - now.y).coerceIn(0, maxOf(0, height - viewport.height)),
                        )
                    cursor = Cursor.getPredefinedCursor(Cursor.MOVE_CURSOR)
                }
            },
        )
        addMouseWheelListener { e ->
            if (e.isControlDown || e.isMetaDown) {
                zoom *= if (e.wheelRotation < 0) 1.1 else 1 / 1.1
                e.consume()
            } else {
                (SwingUtilities.getAncestorOfClass(JScrollPane::class.java, this) as? JScrollPane)?.let {
                    it.dispatchEvent(SwingUtilities.convertMouseEvent(this, e, it))
                }
            }
        }
        for ((key, delta) in listOf("UP" to -1, "DOWN" to 1)) {
            inputMap.put(KeyStroke.getKeyStroke(key), key)
            actionMap.put(
                key,
                object : AbstractAction() {
                    override fun actionPerformed(e: ActionEvent?) {
                        selectTopic(selectedTopic + delta)
                    }
                },
            )
        }
        inputMap.put(KeyStroke.getKeyStroke("ENTER"), "open")
        actionMap.put(
            "open",
            object : AbstractAction() {
                override fun actionPerformed(e: ActionEvent?) {
                    selectedLines().firstOrNull { !it.header }?.let(openSource)
                }
            },
        )
    }

    fun selectTopic(index: Int) {
        val topics = data?.topics.orEmpty()
        if (topics.isEmpty()) return
        selectedTopic = index.coerceIn(topics.indices)
        rebuild()
        scrollToTopic()
    }

    private fun scrollToTopic() {
        if (selectedTopic !in topicY.indices) return
        scrollRectToVisible(
            Rectangle(
                (centerX * zoom).toInt(),
                (topicY[selectedTopic] * zoom).toInt(),
                (minOf(centerWidth, JBUI.scale(400)) * zoom).toInt(),
                (JBUI.scale(100) * zoom).toInt(),
            ),
        )
    }

    private fun selectedLines(): List<CanvasLine> {
        val value = data ?: return emptyList()
        val topic = value.topics.getOrNull(selectedTopic) ?: return emptyList()
        return topic.ranges.flatMap { range -> (range.start..range.end).mapNotNull { value.document.lines.getOrNull(it) } }
    }

    private fun sourceAt(point: Point): CanvasLine? {
        val value = data ?: return null
        if (!summaryMode && point.x in centerX until centerX + centerWidth) {
            val index = unitY.indexOfLast { it <= point.y }
            return value.document.lines
                .getOrNull(index)
                ?.takeUnless { it.header }
        }
        if (summaryMode && point.x in sideX until sideX + JBUI.scale(520) && point.y >= topicY[selectedTopic] + JBUI.scale(48)) {
            return selectedLines().getOrNull((point.y - topicY[selectedTopic] - JBUI.scale(48)) / lineHeight)?.takeUnless { it.header }
        }
        return null
    }

    /** Keeps the accessible description in step with the code and topics shown. */
    private fun describe() {
        accessibleContext.accessibleDescription =
            data?.let { InsightBundle.message("reading.view.description", it.topics.size) } ?: InsightBundle.message("reading.view.empty")
    }

    private fun rebuild() {
        cards.clear()
        val value = data
        font = UIManager.getFont("Label.font") ?: Font(Font.SANS_SERIF, Font.PLAIN, JBUI.scale(12))
        val code = codeFont()
        lineHeight = getFontMetrics(code).height + JBUI.scale(3)
        val levels = value?.topics?.maxOfOrNull { it.path.split('>').size }?.coerceAtMost(depth) ?: 1
        centerX = JBUI.scale(16) + levels * JBUI.scale(180)
        centerWidth =
            if (summaryMode) {
                JBUI.scale(520)
            } else {
                maxOf(
                    JBUI.scale(600),
                    (
                        value?.document?.lines?.maxOfOrNull {
                            getFontMetrics(
                                code,
                            ).stringWidth(it.text)
                        } ?: JBUI.scale(500)
                    ) + JBUI.scale(100),
                )
            }
        sideX = centerX + centerWidth + JBUI.scale(20)
        unitY = IntArray(value?.document?.lines?.size ?: 0) { JBUI.scale(40) + it * lineHeight }
        var y = JBUI.scale(40)
        topicY = IntArray(value?.topics?.size ?: 0)
        value?.topics?.forEachIndexed { index, topic ->
            topicY[index] = if (summaryMode) y else unitY[topic.ranges.minOf { it.start }]
            if (summaryMode) {
                y +=
                    maxOf(
                        JBUI.scale(100),
                        JBUI.scale(52) +
                            wrap(topic.summary.ifBlank { InsightBundle.message("reading.view.no.summary") }, JBUI.scale(480)).size *
                            lineHeight,
                    ) +
                    JBUI.scale(12)
            }
        }
        val groups = linkedMapOf<String, MutableList<Int>>()
        value?.topics?.forEachIndexed { index, topic ->
            val parts = topic.path.split('>')
            for (level in 1..minOf(levels, parts.size)) groups.getOrPut(parts.take(level).joinToString(">")) { mutableListOf() }.add(index)
        }
        groups.forEach { (path, indices) ->
            val level = path.split('>').size
            val spans =
                indices
                    .flatMap { index ->
                        if (summaryMode) {
                            listOf(Triple(topicY[index], topicY.getOrNull(index + 1) ?: y, index))
                        } else {
                            value!!.topics[index].ranges.map { Triple(unitY[it.start], unitY[it.end] + lineHeight, index) }
                        }
                    }.sortedBy { it.first }
            val merged = mutableListOf<Triple<Int, Int, Int>>()
            spans.forEach { span ->
                val last = merged.lastOrNull()
                if (last != null &&
                    span.first <= last.second
                ) {
                    merged[merged.lastIndex] = Triple(last.first, maxOf(last.second, span.second), last.third)
                } else {
                    merged += span
                }
            }
            merged.forEach { (top, bottom, index) ->
                cards +=
                    Card(
                        Rectangle(
                            JBUI.scale(16) + (level - 1) * JBUI.scale(180),
                            top,
                            JBUI.scale(168),
                            maxOf(lineHeight, bottom - top - if (summaryMode) JBUI.scale(12) else 0),
                        ),
                        path.substringAfterLast('>'),
                        index,
                        level,
                    )
            }
        }
        contentHeight =
            maxOf(
                JBUI.scale(200),
                if (summaryMode) y else JBUI.scale(40) + unitY.size * lineHeight,
                (topicY.getOrNull(selectedTopic) ?: JBUI.scale(40)) + JBUI.scale(60) + selectedLines().size * lineHeight,
            )
        preferredSize = Dimension(((sideX + JBUI.scale(540)) * zoom).roundToInt(), ((contentHeight + JBUI.scale(30)) * zoom).roundToInt())
        revalidate()
        repaint()
    }

    private fun codeFont() = editorCodeFont()

    private fun wrap(
        text: String,
        width: Int,
    ): List<String> {
        val fm = getFontMetrics(font)
        return text.lines().flatMap { paragraph ->
            val result = mutableListOf<String>()
            var line = ""
            paragraph.split(' ').forEach { word ->
                if (line.isNotEmpty() && fm.stringWidth("$line $word") > width) {
                    result += line
                    line = word
                } else {
                    line = if (line.isEmpty()) word else "$line $word"
                }
            }
            result + line
        }
    }

    override fun paintComponent(graphics: Graphics) {
        super.paintComponent(graphics)
        val g = graphics.create() as Graphics2D
        try {
            g.color = background
            g.fillRect(0, 0, width, height)
            g.scale(zoom, zoom)
            val visible = g.clipBounds ?: Rectangle(0, 0, preferredSize.width, preferredSize.height)
            UISettings.setupAntialiasing(g)
            g.font = font
            val value = data
            if (value == null) {
                g.color = foreground
                g.drawString(InsightBundle.message("reading.view.no.data"), JBUI.scale(24), JBUI.scale(40))
                return
            }
            val arc = JBUI.scale(8)

            fun box(
                rect: Rectangle,
                selected: Boolean = false,
            ) {
                g.color =
                    if (selected) JBColor(Color(229, 240, 255), Color(43, 58, 78)) else JBColor(Color(246, 247, 249), Color(43, 45, 49))
                g.fillRoundRect(rect.x, rect.y, rect.width, rect.height, arc, arc)
                g.color = if (selected) accent else JBColor.border()
                g.drawRoundRect(rect.x, rect.y, rect.width, rect.height, arc, arc)
            }
            g.color = foreground
            val headerY = JBUI.scale(24)
            for (level in 1..depth.coerceAtMost(value.topics.maxOfOrNull { it.path.split('>').size } ?: 1)) {
                g.drawString(
                    InsightBundle.message("reading.view.header.level", level),
                    JBUI.scale(16) + (level - 1) * JBUI.scale(180),
                    headerY,
                )
            }
            g.drawString(
                InsightBundle.message(if (summaryMode) "reading.view.header.summaries" else "reading.view.header.source"),
                centerX,
                headerY,
            )
            g.drawString(
                InsightBundle.message(if (summaryMode) "reading.view.header.selected.source" else "reading.view.header.selected.summary"),
                sideX,
                headerY,
            )
            val cardPad = JBUI.scale(12)
            val cardInset = JBUI.scale(16)
            val cardTextX = JBUI.scale(10)
            cards.forEach { card ->
                if (!card.bounds.intersects(visible)) return@forEach
                val activePath =
                    value.topics
                        .getOrNull(selectedTopic)
                        ?.path
                        .orEmpty()
                val path =
                    value.topics[card.topic]
                        .path
                        .split('>')
                        .take(card.level)
                        .joinToString(">")
                box(card.bounds, activePath == path || activePath.startsWith("$path>"))
                g.color = foreground
                val titleLines = wrap(card.label, JBUI.scale(145)).take(maxOf(1, (card.bounds.height - cardPad) / lineHeight))
                val titleY =
                    maxOf(card.bounds.y + cardInset, visible.y + cardInset).coerceAtMost(
                        maxOf(
                            card.bounds.y + cardInset,
                            card.bounds.y + card.bounds.height - titleLines.size * lineHeight,
                        ),
                    )
                val oldClip = g.clip
                g.clip(card.bounds)
                titleLines.forEachIndexed { i, line -> g.drawString(line, card.bounds.x + cardTextX, titleY + i * lineHeight) }
                g.clip = oldClip
            }
            if (summaryMode) {
                value.topics.forEachIndexed { index, topic ->
                    val height = (topicY.getOrNull(index + 1) ?: (contentHeight - JBUI.scale(20))) - topicY[index] - JBUI.scale(12)
                    if (topicY[index] > visible.y + visible.height || topicY[index] + height < visible.y) return@forEachIndexed
                    val lines = wrap(topic.summary.ifBlank { InsightBundle.message("reading.view.no.summary") }, JBUI.scale(480))
                    box(
                        Rectangle(
                            centerX,
                            topicY[index],
                            centerWidth,
                            minOf(
                                height,
                                maxOf(
                                    JBUI.scale(100),
                                    JBUI.scale(52) + lines.size * lineHeight,
                                ),
                            ),
                        ),
                        index == selectedTopic,
                    )
                    g.color = accent
                    g.drawString(topic.path.substringAfterLast('>'), centerX + JBUI.scale(14), topicY[index] + JBUI.scale(22))
                    g.color = foreground
                    lines.forEachIndexed { i, line ->
                        g.drawString(
                            line,
                            centerX + JBUI.scale(14),
                            topicY[index] + JBUI.scale(46) + i * lineHeight,
                        )
                    }
                }
            } else {
                g.font = codeFont()
                value.document.lines.forEachIndexed { index, line ->
                    if (unitY[index] > visible.y + visible.height || unitY[index] + lineHeight < visible.y) return@forEachIndexed
                    val selected =
                        value.topics
                            .getOrNull(selectedTopic)
                            ?.ranges
                            ?.any { index in it.start..it.end } == true
                    if (selected) {
                        g.color = JBColor(Color(230, 241, 255), Color(35, 53, 72))
                        g.fillRect(centerX, unitY[index], centerWidth, lineHeight)
                    }
                    g.color = if (line.header) accent else foreground
                    g.drawString(
                        if (line.header) line.text else "${line.fileLine.toString().padStart(5)}  ${line.text}",
                        centerX + JBUI.scale(8),
                        unitY[index] + lineHeight - JBUI.scale(4),
                    )
                }
            }
            val topic = value.topics.getOrNull(selectedTopic) ?: return
            val top = topicY[selectedTopic]
            val sideLines =
                if (summaryMode) {
                    selectedLines().map { if (it.header) it.text else "${it.fileLine}: ${it.text}" }
                } else {
                    wrap(topic.summary.ifBlank { InsightBundle.message("reading.view.no.summary") }, JBUI.scale(490))
                }
            box(Rectangle(sideX, top, JBUI.scale(520), JBUI.scale(58) + sideLines.size * lineHeight), true)
            g.font = font
            g.color = accent
            wrap(topic.path.replace(">", " / "), JBUI.scale(490)).take(2).forEachIndexed { i, line ->
                g.drawString(
                    line,
                    sideX + JBUI.scale(12),
                    top + JBUI.scale(20) + i * JBUI.scale(15),
                )
            }
            g.font = if (summaryMode) codeFont() else font
            g.color = foreground
            sideLines.forEachIndexed {
                index,
                line,
                ->
                g.drawString(line, sideX + JBUI.scale(12), top + JBUI.scale(48) + index * lineHeight)
            }
        } finally {
            g.dispose()
        }
    }
}
