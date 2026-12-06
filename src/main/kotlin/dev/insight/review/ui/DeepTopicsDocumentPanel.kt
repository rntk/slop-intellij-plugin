package dev.insight.review.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.project.Project
import com.intellij.ui.JBColor
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.panels.VerticalLayout
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.insight.agent.SourceSide
import dev.insight.codereview.DeepTopicDocument
import dev.insight.codereview.DeepTopicDocumentFile
import dev.insight.codereview.DeepTopicSource
import dev.insight.codereview.DeepTopicSpan
import dev.insight.codereview.deepTopicDocument
import dev.insight.review.TopicOutline
import dev.insight.ui.pixelBorder
import dev.insight.ui.zoomScaled
import dev.insight.ui.zoomed
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Component
import java.awt.Container
import java.awt.Cursor
import java.awt.Dimension
import java.awt.Font
import java.awt.Rectangle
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
import javax.swing.border.Border
import javax.swing.border.MatteBorder

/** A spot in the Document view by file row and column, which survives re-layout at another zoom. */
internal data class DeepTopicsZoomAnchor(
    val row: DocumentBandAnchor,
    val column: DocumentBandAnchor?,
)

/**
 * Deep topics read as their source: every file whole and in its own order down the middle, and the topic rail on the right
 * with each card beside exactly the lines of the declarations it classifies, broad topics outermost. Hovering a card
 * highlights every declaration of its topic; hovering a declaration highlights it and the cards that hold it. The hovered
 * topic's summary, or the declaration's classification reason, shows in the left margin beside it.
 */
internal class DeepTopicsDocumentPanel(
    card: TopicsCard,
    private val state: ChangeTopicsViewState,
    private val outline: TopicOutline,
    private val zoom: Double,
    private val actions: ChangeTopicActions,
    private val project: Project? = null,
    private val syntaxHighlights: SourceSyntaxHighlights? = null,
) : ZoomableDocumentPanel() {
    private val depth = maxOf(state.railDepth(outline), if (outline.pending != null) 1 else 0)
    internal val document: DeepTopicDocument = deepTopicDocument(outline.files, card.topics.labels, depth)
    private val labels = card.topics.labels
    private val reasons = card.summaries.fileTexts
    private val topicTexts =
        card.reading.let { reading ->
            reading.tree.nodes
                .mapNotNull { node -> reading.text(node.id)?.let { node.identity to it } }
                .toMap()
        }
    private val stickyHeaders = StickyCardHeaders()
    private val views = mutableListOf<SourceTextView>()
    private val codeTops = mutableListOf<Int>()
    private val sections = mutableListOf<JComponent>()
    private var railStarts = IntArray(0)
    private var cardWidth = 0
    private var railStep = 0
    private val cards = mutableListOf<Pair<DeepTopicSpan, JComponent>>()
    private val cardZoom = DocumentColumnsPanel.cardScale(zoom)
    private val marginWidth = noteScaled(DocumentColumnsPanel.SUMMARY_WIDTH)
    private var documentHeight = 0
    private var hoveredSpan: DeepTopicSpan? = null
    private var hoveredAtom: Pair<Int, DeepTopicSource>? = null
    private var note: JComponent? = null
    private var noteFor: Any? = null
    private var docX = 0

    /** Called when a click selects a topic card, so the host can zoom the view onto it. */
    var focusTopic: ((DeepTopicSpan) -> Unit)? = null

    /** Called when a click selects a declaration in source code, so the host can zoom the view onto it. */
    var focusCode: ((Int, DeepTopicSource) -> Unit)? = null

    /** How long a single click on code waits for a second one before [focusCode] runs, in milliseconds. */
    internal var codeClickDelay: Int = (Toolkit.getDefaultToolkit().getDesktopProperty("awt.multiClickInterval") as? Int) ?: 500

    fun updateStickyHeaders(top: Int) = stickyHeaders.update(top)

    init {
        isOpaque = false
        val gap = scaled(DocumentColumnsPanel.COLUMN_GAP)
        cardWidth = zoomScaled(DocumentColumnsPanel.RAIL_CARD_WIDTH, maxOf(zoom, 1.0))
        val railGap = scaled(DocumentColumnsPanel.RAIL_GAP)
        val railWidth = if (depth <= 0) 0 else depth * cardWidth + (depth - 1) * railGap
        docX = marginWidth + gap
        railStarts = IntArray(document.files.size)
        var right = 0
        var y = 0
        for ((index, file) in document.files.withIndex()) {
            val section = section(index, file)
            val size = section.preferredSize
            section.setBounds(docX, y, size.width, size.height)
            add(section)
            sections += section
            railStarts[index] = docX + size.width + gap
            right = maxOf(right, railStarts[index] + railWidth)
            codeTops += y + section.insets.top + (section.getClientProperty(HEADER_HEIGHT) as Int)
            y += size.height + scaled(DocumentColumnsPanel.SECTION_GAP)
        }
        documentHeight = (y - scaled(DocumentColumnsPanel.SECTION_GAP)).coerceAtLeast(0)
        val step = cardWidth + railGap
        railStep = step
        for (span in document.spans) {
            val (top, bottom) = spanBounds(span)
            val component = railCard(span, bottom - top)
            component.setBounds(railStarts[span.file] + (depth - 1 - span.level) * step, top, cardWidth, bottom - top)
            add(component)
            cards += span to component
        }
        preferredSize = Dimension(right, documentHeight)
        applyActive()
    }

    /** The code and rail card of the span with [key], from the code's left edge to the card's right edge. */
    fun topicBounds(key: String): Rectangle? {
        val (span, card) = cards.firstOrNull { it.first.key == key } ?: return null
        val (top, bottom) = spanBounds(span)
        return Rectangle(docX, top, card.x + card.width - docX, bottom - top)
    }

    /** The code block of [path] in [file], spanning the file section's width and the declaration's lines. */
    fun codeBounds(
        file: Int,
        path: String,
    ): Rectangle? {
        val docFile = document.files.getOrNull(file) ?: return null
        val atom = docFile.atoms.firstOrNull { it.path == path } ?: return null
        val view = views.getOrNull(file) ?: return null
        val section = sections.getOrNull(file) ?: return null
        val top = codeTops[file] + view.lineTop(atom.lines.first)
        val bottom = codeTops[file] + view.lineTop(atom.lines.last) + view.rowHeight
        return Rectangle(docX, top, section.width, bottom - top)
    }

    /** Space to leave above a focused block in [file] so the sticky file header stays clear of its first line. */
    override fun focusTopInset(file: Int): Int =
        (sections.getOrNull(file)?.getClientProperty(HEADER_HEIGHT) as? Int ?: 0) + (views.getOrNull(file)?.lineTop(1) ?: 0)

    /**
     * The content at [x], [y] in this panel's pixels as its file row (header or source line) and its column (margin, code
     * or a rail level), so it can be found again after a rebuild at another zoom, whose layout does not scale uniformly.
     */
    override fun zoomAnchor(
        x: Double,
        y: Double,
    ): DeepTopicsZoomAnchor? {
        val (rows, files) = zoomRows()
        if (rows.isEmpty()) return null
        val row = documentBandAnchor(rows, y.coerceIn(rows.first().first.toDouble(), rows.last().second.toDouble())) ?: return null
        return DeepTopicsZoomAnchor(row, documentBandAnchor(zoomColumns(files[row.band]), x))
    }

    /** Where [anchor] lies in this panel's pixels; without a column, x stays [fallbackX]. */
    override fun resolveZoomAnchor(
        anchor: DeepTopicsZoomAnchor,
        fallbackX: Double,
    ): Point2D.Double? {
        val (rows, files) = zoomRows()
        val y = resolveDocumentBandAnchor(anchor.row, rows) ?: return null
        val x = anchor.column?.let { resolveDocumentBandAnchor(it, zoomColumns(files[anchor.row.band])) } ?: fallbackX
        return Point2D.Double(x, y)
    }

    /** Each file's header, then each of its source lines, top to bottom; the second list names each row's file. */
    private fun zoomRows(): Pair<List<Pair<Int, Int>>, List<Int>> {
        val rows = ArrayList<Pair<Int, Int>>()
        val files = ArrayList<Int>()
        for ((index, section) in sections.withIndex()) {
            val view = views[index]
            val code = codeTops[index]
            rows += section.y to code + view.lineTop(1)
            files += index
            for (line in 1..view.lineCount) {
                val top = code + view.lineTop(line)
                rows += top to top + view.rowHeight
                files += index
            }
        }
        return rows to files
    }

    /** The margin, [file]'s code and each rail level, left to right. */
    private fun zoomColumns(file: Int): List<Pair<Int, Int>> =
        buildList {
            add(0 to marginWidth)
            val section = sections[file]
            add(section.x to section.x + section.width)
            for (level in 0 until depth) {
                val left = railStarts[file] + level * railStep
                add(left to left + cardWidth)
            }
        }

    /** The pixel rows of [span]'s lines, inset by a pixel so neighboring cards stay apart. */
    private fun spanBounds(span: DeepTopicSpan): Pair<Int, Int> {
        val view = views[span.file]
        val top = codeTops[span.file] + view.lineTop(span.lines.first)
        val bottom = codeTops[span.file] + view.lineTop(span.lines.last) + view.rowHeight
        return top + 1 to bottom - 1
    }

    private fun section(
        index: Int,
        file: DeepTopicDocumentFile,
    ): JComponent =
        JPanel(stickyHeaders.layout()).apply {
            name = "deep-file:${file.absolutePath}"
            background = UIUtil.getListBackground()
            border = JBUI.Borders.compound(JBUI.Borders.customLine(JBColor.border(), 1), JBUI.Borders.empty(1))
            val heading = fileHeader(file)
            add(heading, BorderLayout.NORTH)
            stickyHeaders.add(this, heading)
            val view =
                SourceTextView(file.text, 0, zoom) { line -> hoverLine(index, line) }.apply {
                    name = "deep-source:${file.absolutePath}"
                    enableNavigation(project, file.filePath, file.text, file.absolutePath, SourceSide.CURRENT, null)
                    marks =
                        file.atoms.map { atom ->
                            SourceTextView.LineBand(
                                atom.lines,
                                family(atom)?.let(DocumentColumnsPanel::accent) ?: JBColor.border(),
                            )
                        }
                    addMouseListener(
                        object : MouseAdapter() {
                            // Focusing moves the code, so a single click waits out the double-click interval: otherwise the second
                            // click of a double click would land on whatever the focus scrolled under the pointer.
                            private var pending: Timer? = null

                            override fun mouseClicked(e: MouseEvent) {
                                if (!SwingUtilities.isLeftMouseButton(e) || e.modifiersEx != 0 || e.isConsumed) return
                                pending?.stop()
                                pending = null
                                val atom = lineAt(e.y)?.let { file.atomAt(it) } ?: return
                                if (e.clickCount == 2) {
                                    actions.openFile(atom.path)
                                } else if (e.clickCount == 1) {
                                    pending =
                                        Timer(codeClickDelay) {
                                            pending = null
                                            focusCode?.invoke(index, atom)
                                        }.apply {
                                            isRepeats = false
                                            start()
                                        }
                                }
                            }
                        },
                    )
                }
            syntaxHighlights?.attach(file.filePath, file.text, view)
            views += view
            add(view, BorderLayout.CENTER)
            putClientProperty(HEADER_HEIGHT, heading.preferredSize.height)
        }

    private fun fileHeader(file: DeepTopicDocumentFile): JComponent =
        JPanel(BorderLayout(scaled(6), 0)).apply {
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
                    val name = file.filePath.substringAfterLast('/')
                    add(JLabel(FileTypeManager.getInstance().getFileTypeByFileName(name).icon ?: AllIcons.FileTypes.Any_type))
                    add(Box.createHorizontalStrut(scaled(6)))
                    add(
                        ActionLink(file.filePath) { actions.openFile(file.atoms.first().path) }.apply {
                            font = font(JBFont.label().asBold()).forReviewName()
                            toolTipText = "Open ${file.filePath}"
                            minimumSize = Dimension(0, preferredSize.height)
                        },
                    )
                    add(Box.createHorizontalStrut(scaled(6)))
                    val classified = file.atoms.count { it.path in labels }
                    add(
                        JLabel("${count(file.atoms.size, "symbol")} · $classified classified").apply {
                            font = font(JBFont.small())
                            foreground = UIUtil.getContextHelpForeground()
                            minimumSize = Dimension(0, preferredSize.height)
                        },
                    )
                },
                BorderLayout.CENTER,
            )
        }

    private fun railCard(
        span: DeepTopicSpan,
        height: Int,
    ): JComponent =
        JPanel(stickyHeaders.layout()).apply {
            val pending = span.path == null
            name = if (pending) "deep-topic:pending:${span.key}" else "deep-topic:${span.level}:${span.identity}:${span.key}"
            isOpaque = true
            background = UIUtil.getListBackground()
            border = railBorder(span, false)
            val title = span.path?.last() ?: "Awaiting topic"
            // Use the canvas title scale and give the title first claim on the height of its source rows.
            val short = height < scaled(36)
            val base = if (short) JBFont.small() else JBFont.label()
            val styled = if (pending) base.deriveFont(Font.ITALIC) else base.deriveFont(Font.BOLD)
            val titleFont = (if (short || pending) styled else styled.forReviewName()).zoomed(cardZoom)
            val availableHeight = height - insets.top - insets.bottom
            val metaFont = font(JBFont.small())
            val heading =
                JPanel(VerticalLayout(0)).apply {
                    isOpaque = false
                    add(
                        JLabel(title).apply {
                            font = fittingTitleFont(titleFont, availableHeight)
                            if (pending) foreground = UIUtil.getContextHelpForeground()
                            minimumSize = Dimension(0, preferredSize.height)
                        },
                    )
                    if (!short && getFontMetrics(titleFont).height + getFontMetrics(metaFont).height <= availableHeight) {
                        add(
                            JLabel("${count(span.atoms.size, "symbol")} · ${count(span.lines.count(), "line")}").apply {
                                font = metaFont
                                foreground = UIUtil.getContextHelpForeground()
                            },
                        )
                    }
                }
            add(heading, BorderLayout.NORTH)
            stickyHeaders.add(this, heading)
            val tooltip = span.path?.joinToString(" > ") ?: "Classify to give these symbols a topic"
            if (!pending) actions.installEntryMenu(this, ChangeTopicsViewState.TOPIC + span.identity)
            cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
            val card = this
            // Children cover most of the card, so each forwards hover and clicks; leaving into a child is not leaving the card.
            val listener =
                object : MouseAdapter() {
                    override fun mouseEntered(e: MouseEvent) {
                        if (hoveredSpan != span) {
                            hoveredSpan = span
                            applyActive()
                        }
                    }

                    override fun mouseExited(e: MouseEvent) {
                        if (hoveredSpan == span &&
                            !card.contains(SwingUtilities.convertPoint(e.component, e.point, card))
                        ) {
                            hoveredSpan = null
                            applyActive()
                        }
                    }

                    override fun mouseClicked(e: MouseEvent) {
                        if (!SwingUtilities.isLeftMouseButton(e) || e.modifiersEx != 0 || e.isConsumed) return
                        if (e.clickCount == 2) {
                            actions.openFile(span.atoms.first().path)
                        } else if (e.clickCount == 1 && !pending) {
                            node(span)?.let(state::select)
                            applyActive()
                            if (isSelected(span)) focusTopic?.invoke(span)
                        }
                    }
                }

            fun attach(component: Component) {
                component.addMouseListener(listener)
                (component as? JComponent)?.toolTipText = tooltip
                if (component is Container) component.components.forEach(::attach)
            }
            attach(this)
        }

    private fun fittingTitleFont(
        font: Font,
        height: Int,
    ): Font {
        if (height <= 0) return font.deriveFont(1f)
        var fitted = font
        while (fitted.size2D > 1f && getFontMetrics(fitted).height > height) {
            fitted = font.deriveFont((fitted.size2D - 1f).coerceAtLeast(1f))
        }
        return fitted
    }

    private fun hoverLine(
        file: Int,
        line: Int?,
    ) {
        val atom = line?.let { document.files[file].atomAt(it) }?.let { file to it }
        views[file].cursor = if (atom != null) Cursor.getPredefinedCursor(Cursor.HAND_CURSOR) else Cursor.getDefaultCursor()
        if (atom?.second?.path == hoveredAtom?.second?.path && atom?.first == hoveredAtom?.first) return
        hoveredAtom = atom
        applyActive()
    }

    private fun node(span: DeepTopicSpan) = outline.nodes.firstOrNull { it.level == span.level && it.identity == span.identity }

    private fun isSelected(span: DeepTopicSpan) = span.identity != null && state.selected == "${span.level}:${span.identity}"

    /** The topic a hovered card, else the selected card, stands for: its level and identity, null identity while awaiting one. */
    private fun activeTopic(): Pair<Int, String?>? =
        hoveredSpan?.let { it.level to it.identity }
            ?: state.selected?.let { key -> key.substringBefore(':').toIntOrNull()?.let { it to key.substringAfter(':') } }

    /**
     * Highlights the declarations of the active topic, or the hovered declaration, and outlines the cards that hold them; the
     * margin shows the hovered card's topic summary, else the hovered declaration's reason.
     */
    private fun applyActive() {
        val topic = activeTopic()
        val hovering = hoveredSpan != null
        val topicAtoms = topic?.let { (level, identity) -> document.atomsOf(level, identity) }.orEmpty()
        val atom = hoveredAtom?.second?.takeUnless { hovering }
        val bandColor =
            topic?.let { (level, identity) ->
                if (hovering || identity == null) hoverColor(identity?.substringBefore(" > ")) else UIUtil.getListSelectionBackground(false)
            }
        for ((index, file) in document.files.withIndex()) {
            views[index].bands =
                buildList {
                    for (it in file.atoms) {
                        if (it.path in topicAtoms && bandColor != null) {
                            add(SourceTextView.LineBand(it.lines, bandColor))
                        } else if (it.path == atom?.path) {
                            add(SourceTextView.LineBand(it.lines, hoverColor(family(it))))
                        }
                    }
                }
        }
        for ((span, component) in cards) {
            val active =
                topic?.let { (level, identity) -> span.level == level && span.identity == identity } == true ||
                    (atom != null && span.atoms.any { it.path == atom.path })
            component.border = railBorder(span, active)
            component.background = if (isSelected(span)) UIUtil.getListSelectionBackground(false) else UIUtil.getListBackground()
        }
        showNote()
        repaint()
    }

    /** Places the hovered card's topic summary, or the hovered declaration's reason, in the margin beside it. */
    private fun showNote() {
        val span = hoveredSpan
        val atom = hoveredAtom.takeIf { span == null }
        val target: Any? = span ?: atom
        if (target == noteFor) return
        note?.let { remove(it) }
        note = null
        noteFor = target
        val (top, component) =
            when {
                span != null ->
                    spanBounds(span).first to
                        marginNote(
                            span.path?.joinToString(" > ") ?: "Awaiting topic",
                            "Topic summary · ${count(span.atoms.size, "symbol")}",
                            span.identity?.let { topicTexts[ChangeTopicsViewState.TOPIC + it] },
                            if (span.identity == null) "Classify to give these symbols a topic" else "No summary yet",
                        )
                atom != null ->
                    (codeTops[atom.first] + views[atom.first].lineTop(atom.second.lines.first)) to
                        marginNote(
                            atom.second.qualifiedName,
                            listOfNotNull(labels[atom.second.path], atom.second.facts.joinToString(" · ")).joinToString(" · "),
                            reasons[atom.second.path],
                            if (atom.second.path in labels) "No reason recorded" else "Not classified yet",
                        )
                else -> return
            }
        val noteHeight = component.preferredSize.height
        val clampedTop = top.coerceAtMost((documentHeight - noteHeight).coerceAtLeast(0))
        component.setBounds(0, clampedTop, marginWidth, noteHeight)
        // A readable note can be taller than a short file at overview zoom. Keep that space until the next rebuild.
        if (noteHeight > preferredSize.height) preferredSize = Dimension(preferredSize.width, noteHeight)
        add(component, 0)
        component.validate()
        note = component
    }

    private fun marginNote(
        title: String,
        facts: String,
        text: String?,
        missing: String,
    ): JComponent =
        JPanel(VerticalLayout(noteScaled(4))).apply {
            name = "deep-note"
            background = UIUtil.getListBackground()
            border =
                JBUI.Borders.compound(
                    MatteBorder(0, noteScaled(2), 0, 0, JBUI.CurrentTheme.Focus.focusColor()),
                    pixelBorder(noteScaled(2), noteScaled(DocumentColumnsPanel.NOTE_INSET), noteScaled(2), 0),
                )
            val inner = marginWidth - insets.left - insets.right
            add(
                wrapped(
                    title,
                    inner,
                    JBFont
                        .label()
                        .asBold()
                        .forReviewName()
                        .zoomed(cardZoom),
                    null,
                ),
            )
            add(wrapped(facts, inner, JBFont.small().zoomed(cardZoom), UIUtil.getContextHelpForeground()))
            add(
                if (text != null) {
                    wrapped(text, inner, JBFont.label().asPlain().zoomed(cardZoom), null)
                } else {
                    wrapped(missing, inner, JBFont.small().deriveFont(Font.ITALIC).zoomed(cardZoom), UIUtil.getContextHelpForeground())
                },
            )
            toolTipText = "LLM interpretation"
            preferredSize = Dimension(marginWidth, preferredSize.height)
        }

    private fun wrapped(
        value: String,
        width: Int,
        font: Font,
        color: Color?,
    ): JComponent =
        WrappedText(value, width).apply {
            isEditable = false
            isOpaque = false
            lineWrap = true
            wrapStyleWord = true
            border = null
            isFocusable = false
            this.font = font
            color?.let { foreground = it }
        }

    private fun railBorder(
        span: DeepTopicSpan,
        active: Boolean,
    ): Border? =
        JBUI.Borders.compound(
            MatteBorder(1, 1, 1, 1, if (active) JBUI.CurrentTheme.Focus.focusColor() else JBColor.border()),
            MatteBorder(
                0,
                scaled(DocumentColumnsPanel.RAIL_ACCENT),
                0,
                0,
                span.path?.first()?.let(DocumentColumnsPanel::accent) ?: JBColor.border(),
            ),
            pixelBorder(scaled(1), scaled(6), scaled(1), scaled(4)),
        )

    private fun family(atom: DeepTopicSource): String? = labels[atom.path]?.substringBefore(" > ")

    /** The topic family's accent, faint enough to read the code over it. */
    private fun hoverColor(family: String?): Color {
        val base = family?.let(DocumentColumnsPanel::accent) ?: JBColor.GRAY
        return Color(base.red, base.green, base.blue, HOVER_ALPHA)
    }

    private fun count(
        value: Int,
        unit: String,
    ) = if (value == 1) "1 $unit" else "$value ${unit}s"

    private fun scaled(value: Int) = zoomScaled(value, zoom)

    private fun noteScaled(value: Int) = zoomScaled(value, cardZoom)

    private fun font(base: Font) = base.zoomed(zoom)

    private companion object {
        const val HEADER_HEIGHT = "deep-topics.header-height"
        const val HOVER_ALPHA = 56
    }
}
