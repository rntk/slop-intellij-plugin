package dev.insight.review.ui

import com.intellij.icons.AllIcons
import com.intellij.ide.ui.UISettings
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.project.Project
import com.intellij.ui.JBColor
import com.intellij.ui.awt.RelativePoint
import com.intellij.ui.components.panels.VerticalLayout
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.insight.agent.SourceSide
import dev.insight.codereview.DeepTopicDocument
import dev.insight.codereview.DeepTopicDocumentFile
import dev.insight.codereview.DeepTopicSource
import dev.insight.codereview.DeepTopicSpan
import dev.insight.codereview.DeepTopicTexts
import dev.insight.codereview.deepTopicDocument
import dev.insight.context.ContextData
import dev.insight.context.ContextPick
import dev.insight.context.installContextKeys
import dev.insight.review.ReviewCodeLocation
import dev.insight.review.ReviewCodeNavigation
import dev.insight.review.ReviewSource
import dev.insight.review.TopicOutline
import dev.insight.ui.pixelBorder
import java.awt.Color
import java.awt.Cursor
import java.awt.Dimension
import java.awt.Font
import java.awt.Graphics2D
import java.awt.Point
import java.awt.Rectangle
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.geom.Point2D
import java.awt.geom.Rectangle2D
import javax.swing.CellRendererPane
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.JPopupMenu
import javax.swing.border.MatteBorder
import kotlin.math.roundToInt

/**
 * Deep topics read as their source: every file whole and in its own order down the middle, and the topic rail on the right
 * with each card beside exactly the lines of the declarations it classifies, broad topics outermost. Hovering a card
 * highlights every declaration of its topic; hovering a declaration highlights it and the cards that hold it. The hovered
 * topic's summary, or the declaration's classification reason, shows in the left margin beside it.
 *
 * The document is laid out once and shown through a camera ([CameraCanvas]). The code scales with the zoom; the margin and
 * the rail keep a readable width when zoomed out, so an overview reads as its topics beside a minimap of the code. Clicking a
 * card or a declaration focuses it.
 */
internal class DeepTopicsDocumentPanel(
    card: TopicsCard,
    private val state: ChangeTopicsViewState,
    private val outline: TopicOutline,
    private val actions: ChangeTopicActions,
    private val project: Project? = null,
    private val syntaxHighlights: SourceSyntaxHighlights? = null,
    memory: CameraMemory = CameraMemory(),
    texts: DeepTopicTexts? = null,
) : CameraCanvas(memory) {
    private val depth = maxOf(state.railDepth(outline), if (outline.pending != null) 1 else 0)
    internal val document: DeepTopicDocument = deepTopicDocument(outline.files, card.topics.labels, depth, texts)
    private val labels = card.topics.labels
    private val host get() = actions.contextHost

    /** The whole file of each path, for the Context picker: the review's own source, else the one a declaration came from. */
    private val sourcesByPath: Map<String, ReviewSource> =
        buildMap {
            card.summaries.tree.nodes
                .forEach { node -> node.file?.let { putIfAbsent(it.path, it) } }
            document.files.forEach { file -> file.atoms.firstNotNullOfOrNull { it.sourceFile }?.let { putIfAbsent(file.filePath, it) } }
        }
    private val reasons = card.summaries.fileTexts
    private val topicTexts =
        card.reading.let { reading ->
            reading.tree.nodes
                .mapNotNull { node -> reading.text(node.id)?.let { node.identity to it } }
                .toMap()
        }

    /** One file at 100%: its [section] (border, header band and code) and the source [view] inside it. */
    private class Laid(
        val file: DeepTopicDocumentFile,
        val view: SourceTextView,
        val section: Rectangle,
        val codeTop: Int,
    ) {
        fun lineTop(line: Int) = codeTop + view.lineTop(line)

        fun linesBottom(lines: IntRange) = lineTop(lines.last) + view.rowHeight
    }

    private val pad = JBUI.scale(PAD)
    private val marginWidth = JBUI.scale(DocumentColumnsPanel.SUMMARY_WIDTH)
    private val gap = JBUI.scale(DocumentColumnsPanel.COLUMN_GAP)
    private val cardWidth = JBUI.scale(DocumentColumnsPanel.RAIL_CARD_WIDTH)
    private val railGap = JBUI.scale(DocumentColumnsPanel.RAIL_GAP)
    private val railWidth = if (depth <= 0) 0 else depth * cardWidth + (depth - 1) * railGap
    private val headerFont = JBFont.label().asBold().forReviewName()
    private val factsFont = JBFont.small()
    private val headerHeight =
        maxOf(getFontMetrics(headerFont).height + JBUI.scale(8), JBUI.scale(24))
    private val codeLeft = pad + marginWidth + gap
    private val laid: List<Laid>
    private val codeWidth: Int
    private val railLeft: Int
    private val documentSize: Dimension

    /** The margin and rail keep a readable width; the code scales with the camera. */
    private val columns: CameraColumns

    private var hoveredSpan: DeepTopicSpan? = null
    private var hoveredAtom: Pair<Int, DeepTopicSource>? = null
    private val renderer = CellRendererPane().also { add(it) }
    private var note: Pair<Any, JComponent>? = null

    /** Header links drawn in the last frame, in screen pixels, with the file each opens. */
    private val links = mutableListOf<Pair<Rectangle2D, DeepTopicDocumentFile>>()
    private val headerAreas = mutableListOf<Pair<Rectangle2D, DeepTopicDocumentFile>>()

    /** Called when a click selects a topic card, after the view starts focusing it; for tests and hosts. */
    var focusedTopic: ((DeepTopicSpan) -> Unit)? = null

    /** Called when a click selects a declaration in source code, after the view starts focusing it. */
    var focusedCode: ((Int, DeepTopicSource) -> Unit)? = null

    override val contentSize: Dimension get() = documentSize

    init {
        name = "deep-topics-document"
        val views =
            document.files.map { file ->
                SourceTextView(file.text, 0, 1.0).apply {
                    name = "deep-source:${file.absolutePath}"
                    this.size = preferredSize
                    onChange = ::repaint
                    marks =
                        file.atoms.map { atom ->
                            SourceTextView.LineBand(atom.lines, family(atom)?.let(DocumentColumnsPanel::accent) ?: JBColor.border())
                        }
                    syntaxHighlights?.attach(file.filePath, this)
                }
            }
        codeWidth = (views.maxOfOrNull { it.width } ?: 0) + 2
        var y = pad
        laid =
            document.files.zip(views).map { (file, view) ->
                val section = Rectangle(codeLeft, y, codeWidth, headerHeight + view.height + 2)
                y += section.height + JBUI.scale(DocumentColumnsPanel.SECTION_GAP)
                Laid(file, view, section, section.y + 1 + headerHeight)
            }
        railLeft = codeLeft + codeWidth + gap
        documentSize =
            Dimension(railLeft + railWidth + pad, if (laid.isEmpty()) 0 else y - JBUI.scale(DocumentColumnsPanel.SECTION_GAP) + pad)
        val uniform = CameraColumns.UNIFORM
        columns =
            CameraColumns(
                listOf(
                    CameraColumns.Column(pad.toDouble(), uniform),
                    CameraColumns.Column(marginWidth.toDouble()) { z -> DocumentColumnsPanel.cardScale(z) },
                    CameraColumns.Column((gap + codeWidth + gap).toDouble(), uniform),
                    CameraColumns.Column(railWidth.toDouble()) { z -> railScale(z) },
                    CameraColumns.Column(pad.toDouble(), uniform),
                ),
            )
        // Code shows the navigation menu with its declaration selected; headers and rail cards show their own entry menus.
        ReviewCodeNavigation.useContext(
            this,
        ) { location -> sourcesByPath[location.path]?.let { hostContextData(host, it) } ?: ContextData() }
        ReviewCodeNavigation.install(this, project, { point -> locationAt(point) }, keys = false) { location -> atomLines(location) }
        addMouseListener(
            object : MouseAdapter() {
                override fun mousePressed(e: MouseEvent) = menu(e)

                override fun mouseReleased(e: MouseEvent) = menu(e)

                private fun menu(e: MouseEvent) {
                    if (!e.isPopupTrigger) return
                    val target = targetAt(e.point) ?: return
                    val popup = menuFor(target, RelativePoint(this@DeepTopicsDocumentPanel, e.point)) ?: return
                    popup.show(this@DeepTopicsDocumentPanel, e.x, e.y)
                    e.consume()
                }
            },
        )
        installContextKeys(
            this,
            focusedBounds = { focused()?.second },
            showMenu = { at -> focused()?.first?.let { target -> showMenu(target, at) } },
            showPicker = { at -> focused()?.first?.let { target -> showPicker(target, at) } },
        )
        applyActive()
    }

    // Columns that keep a readable width

    private fun railScale(zoom: Double) = maxOf(zoom, 1.0)

    private fun cardScale(zoom: Double) = DocumentColumnsPanel.cardScale(zoom)

    override fun layoutX(
        x: Double,
        zoom: Double,
    ): Double = columns.layoutX(x, zoom)

    override fun documentX(
        layout: Double,
        zoom: Double,
    ): Double = columns.documentX(layout, zoom)

    override fun documentOrigin(zoom: Double): Double = layoutX(codeLeft.toDouble(), zoom) - codeLeft * zoom

    override fun stickyInset(zoom: Double): Double = headerHeight * headerScale(zoom)

    private fun headerScale(zoom: Double) = maxOf(zoom, HEADER_MIN_SCALE)

    // Geometry

    /** The pixel rows of [span]'s lines, inset by a pixel so neighboring cards stay apart. */
    private fun spanBounds(span: DeepTopicSpan): Pair<Int, Int> {
        val item = laid[span.file]
        return item.lineTop(span.lines.first) + 1 to item.linesBottom(span.lines) - 1
    }

    private fun cardLeft(span: DeepTopicSpan) = railLeft + (depth - 1 - span.level) * (cardWidth + railGap)

    /** [span]'s rail card in document pixels. */
    private fun cardBounds(span: DeepTopicSpan): Rectangle {
        val (top, bottom) = spanBounds(span)
        return Rectangle(cardLeft(span), top, cardWidth, bottom - top)
    }

    /** The code and rail card of the span with [key], from the code's left edge to the card's right edge. */
    fun topicBounds(key: String): Rectangle? {
        val span = document.spans.firstOrNull { it.key == key } ?: return null
        val card = cardBounds(span)
        return Rectangle(codeLeft, card.y, card.x + card.width - codeLeft, card.height)
    }

    /** The code block of [path] in [file], spanning the file section's width and the declaration's lines. */
    fun codeBounds(
        file: Int,
        path: String,
    ): Rectangle? {
        val item = laid.getOrNull(file) ?: return null
        val atom = item.file.atoms.firstOrNull { it.path == path } ?: return null
        val top = item.lineTop(atom.lines.first)
        return Rectangle(codeLeft, top, codeWidth, item.linesBottom(atom.lines) - top)
    }

    /** The document at 100%. */
    internal fun preferredDocumentSize() = Dimension(documentSize)

    /** The source view of [file], laid out at 100%; for tests. */
    internal fun sourceView(file: Int): SourceTextView? = laid.getOrNull(file)?.view

    /** Where [document] (document pixels) is on screen now; for tests. */
    internal fun screenOf(document: Point2D): Point2D.Double = Point2D.Double(screenX(document.x), screenY(document.y))

    /** [span]'s rail card on screen. */
    internal fun cardOnScreen(span: DeepTopicSpan): Rectangle2D.Double {
        val card = cardBounds(span)
        val zoom = camera.zoom
        return Rectangle2D.Double(screenX(card.x.toDouble()), screenY(card.y.toDouble()), card.width * railScale(zoom), card.height * zoom)
    }

    // Hit testing

    private fun headerAt(screen: Point2D): DeepTopicDocumentFile? = headerAreas.firstOrNull { it.first.contains(screen) }?.second

    /**
     * One rail column's cards in document pixels, sorted by top, with their index in [DeepTopicDocument.spans]. [reach] is
     * the lowest bottom among each card and those above it, so a lookup stops once no earlier card can hold the row.
     */
    private class RailColumn(
        val cards: List<IndexedValue<DeepTopicSpan>>,
        val tops: IntArray,
        val reach: IntArray,
    )

    private val railColumns: List<RailColumn> by lazy {
        document.spans
            .withIndex()
            .groupBy { it.value.level }
            .values
            .map { column ->
                val bounds = column.associate { it.index to cardBounds(it.value) }
                val cards = column.sortedBy { bounds.getValue(it.index).y }
                val tops = IntArray(cards.size) { bounds.getValue(cards[it].index).y }
                val reach = IntArray(cards.size)
                var lowest = Int.MIN_VALUE
                for ((i, card) in cards.withIndex()) {
                    lowest = maxOf(lowest, bounds.getValue(card.index).let { it.y + it.height })
                    reach[i] = lowest
                }
                RailColumn(cards, tops, reach)
            }
    }

    /** The card under [screen]; the first in [DeepTopicDocument.spans] order if cards overlap. */
    private fun spanAt(screen: Point2D): DeepTopicSpan? {
        if (headerAt(screen) != null) return null
        // A pixel of slack keeps cards whose exact screen bounds round onto the row.
        val y = toDocument(screen).y
        var best: IndexedValue<DeepTopicSpan>? = null
        for (column in railColumns) {
            var i = upperBound(column.tops, y + 1)
            while (--i >= 0 && column.reach[i] + 1 > y) {
                val card = column.cards[i]
                if ((best == null || card.index < best.index) && cardOnScreen(card.value).contains(screen)) best = card
            }
        }
        return best?.value
    }

    /** The number of [sorted] values that are at most [y]. */
    private fun upperBound(
        sorted: IntArray,
        y: Double,
    ): Int {
        var low = 0
        var high = sorted.size
        while (low < high) {
            val mid = (low + high) ushr 1
            if (sorted[mid] <= y) low = mid + 1 else high = mid
        }
        return low
    }

    /** The index of the laid file whose code (below its header) holds document row [y], or -1. */
    private fun codeAt(y: Double): Int {
        val index = laid.sectionIndexAt(y) { it.section }
        return if (index >= 0 && y >= laid[index].codeTop) index else -1
    }

    private fun atomAt(screen: Point2D): Pair<Int, DeepTopicSource>? {
        if (headerAt(screen) != null) return null
        val point = toDocument(screen)
        if (point.x < codeLeft || point.x >= codeLeft + codeWidth) return null
        val index = codeAt(point.y)
        if (index < 0) return null
        val line = laid[index].view.lineAt((point.y - laid[index].codeTop).toInt()) ?: return null
        return laid[index].file.atomAt(line)?.let { index to it }
    }

    private fun locationAt(screen: Point): ReviewCodeLocation? {
        if (headerAt(screen) != null) return null
        val point = toDocument(screen)
        if (point.x < codeLeft || point.x >= codeLeft + codeWidth) return null
        val item = laid.getOrNull(codeAt(point.y)) ?: return null
        val row = item.view.lineAt((point.y - item.codeTop).toInt()) ?: return null
        val column = item.view.columnAt(row, (point.x - codeLeft - 1).toInt()) ?: return null
        return ReviewCodeLocation(item.file.filePath, item.file.text, row, column, item.file.absolutePath, SourceSide.CURRENT, null)
    }

    /** What a context menu or the Context picker acts on: a file header, a rail card, or code. */
    private sealed interface Target {
        class Header(
            val file: DeepTopicDocumentFile,
        ) : Target

        class Span(
            val span: DeepTopicSpan,
        ) : Target

        class Code(
            val location: ReviewCodeLocation,
        ) : Target
    }

    /** The last place the pointer was over the document, which the keyboard acts on until a card is selected. */
    private var pointer: Point? = null

    private fun targetAt(screen: Point): Target? =
        headerAt(screen)?.let { Target.Header(it) }
            ?: spanAt(screen)?.let { Target.Span(it) }
            ?: locationAt(screen)?.let { Target.Code(it) }

    /** The lines of the declaration holding [location], so a pick from its code selects exactly that declaration. */
    private fun atomLines(location: ReviewCodeLocation): IntRange? =
        laid
            .firstOrNull { it.file.filePath == location.path }
            ?.file
            ?.atomAt(location.line)
            ?.lines

    /** What the keyboard acts on with its screen bounds: what the pointer last rested on, else the selected card, else the first header. */
    private fun focused(): Pair<Target, Rectangle>? {
        pointer?.let { point ->
            val target = targetAt(point) ?: return@let
            val bounds =
                when (target) {
                    is Target.Header -> headerAreas.firstOrNull { it.second === target.file }?.first?.bounds
                    is Target.Span -> cardOnScreen(target.span).bounds
                    is Target.Code -> Rectangle(point.x, point.y, 0, 0)
                }
            return target to (bounds ?: Rectangle(point.x, point.y, 0, 0))
        }
        document.spans.firstOrNull { isSelected(it) }?.let { return Target.Span(it) to cardOnScreen(it).bounds }
        return headerAreas.firstOrNull()?.let { (area, file) -> Target.Header(file) to area.bounds }
    }

    /** The menu of [target], whose Context picker opens at [at]; none for code, which shows the navigation menu. */
    private fun menuFor(
        target: Target,
        at: RelativePoint,
    ): JPopupMenu? {
        val menu =
            when (target) {
                is Target.Header ->
                    project?.let { JPopupMenu().also { menu -> addReviewContextItem(menu, it, at) { filePick(target.file) } } }
                is Target.Span -> {
                    val identity = target.span.identity
                    if (identity != null) {
                        actions.entryMenu?.invoke(ChangeTopicsViewState.TOPIC + identity)?.also { it.anchorContextItems(at) }
                    } else {
                        project?.let { JPopupMenu().also { menu -> addReviewContextItem(menu, it, at) { pendingPick(target.span) } } }
                    }
                }
                is Target.Code -> null
            }
        return menu?.takeIf { it.componentCount > 0 }
    }

    private fun showMenu(
        target: Target,
        at: RelativePoint,
    ) {
        val point = at.getPoint(this)
        if (target is Target.Code) {
            project?.let { ReviewCodeNavigation.showMenu(it, target.location, this, point, atomLines(target.location)) }
        } else {
            menuFor(target, at)?.show(this, point.x, point.y)
        }
    }

    private fun showPicker(
        target: Target,
        at: RelativePoint,
    ) {
        if (target is Target.Code) {
            project?.let { ReviewCodeNavigation.pick(it, target.location, this, at.getPoint(this), atomLines(target.location)) }
        } else {
            menuFor(target, at)?.pickContext(this, at)
        }
    }

    /** The picker's scopes for a whole file of the document. */
    private fun filePick(file: DeepTopicDocumentFile): ContextPick? =
        project?.let {
            deepTopicContextPick(
                it,
                file.filePath,
                file.atoms,
                sourcesByPath,
                host.openOnCanvas,
                host.openOnWall,
                host.reviewDestinations(),
                host.summaryActions,
            )
        }

    /** The picker's scopes for the declarations of a card still awaiting a topic: one declaration, or the lines the run covers. */
    private fun pendingPick(span: DeepTopicSpan): ContextPick? {
        val project = project ?: return null
        val file = document.files[span.file]
        return if (span.atoms.size == 1) {
            deepTopicContextPick(
                project,
                "Awaiting topic",
                span.atoms,
                sourcesByPath,
                host.openOnCanvas,
                host.openOnWall,
                host.reviewDestinations(),
                host.summaryActions,
            )
        } else {
            sourcesByPath[file.filePath]?.let { sourceRangeContextPick(project, it, span.lines, host) }
        }
    }

    override fun hover(
        document: Point2D.Double?,
        screen: Point?,
    ) {
        if (screen != null) pointer = screen
        val span = screen?.let(::spanAt)
        val atom = if (span == null) screen?.let(::atomAt) else null
        val link = screen != null && links.any { it.first.contains(screen) }
        cursor =
            if (link || atom != null || (span != null && span.path != null)) {
                Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
            } else {
                Cursor.getDefaultCursor()
            }
        if (span == hoveredSpan && atom?.first == hoveredAtom?.first && atom?.second?.path == hoveredAtom?.second?.path) return
        hoveredSpan = span
        hoveredAtom = atom
        applyActive()
    }

    override fun click(
        document: Point2D.Double,
        screen: Point,
    ) {
        links.firstOrNull { it.first.contains(screen) }?.let { (_, file) ->
            actions.openFile(file.atoms.first().path)
            return
        }
        spanAt(screen)?.let { span ->
            if (span.path == null) return
            node(span)?.let(state::select)
            applyActive()
            if (isSelected(span)) focusTopic(span, screen)
            return
        }
        atomAt(screen)?.let { (file, atom) -> focusCode(file, atom, screen) }
    }

    /** Brings [span]'s code and card into view at a readable zoom; [anchor] is the click that asked for it, if any. */
    fun focusTopic(
        span: DeepTopicSpan,
        anchor: Point2D? = null,
    ) {
        val bounds = topicBounds(span.key) ?: return
        focusOn(bounds, anchor)
        focusedTopic?.invoke(span)
    }

    /** Brings [atom]'s code block in [file] into view at a readable zoom; [anchor] is the click that asked for it, if any. */
    fun focusCode(
        file: Int,
        atom: DeepTopicSource,
        anchor: Point2D? = null,
    ) {
        val bounds = codeBounds(file, atom.path) ?: return
        focusOn(bounds, anchor)
        focusedCode?.invoke(file, atom)
    }

    override fun getToolTipText(event: MouseEvent): String? {
        headerAt(event.point)?.let { file ->
            return if (links.any { it.first.contains(event.point) }) "Open ${file.filePath}" else file.filePath
        }
        note?.second?.takeIf { it.bounds.contains(event.point) }?.let { return "LLM interpretation" }
        val span = spanAt(event.point) ?: return null
        return span.path?.joinToString(" > ") ?: "Classify to give these symbols a topic"
    }

    // State

    private fun node(span: DeepTopicSpan) = outline.nodes.firstOrNull { it.level == span.level && it.identity == span.identity }

    private fun isSelected(span: DeepTopicSpan) = span.identity != null && state.selected == "${span.level}:${span.identity}"

    /** The topic a hovered card, else the selected card, stands for: its level and identity, null identity while awaiting one. */
    private fun activeTopic(): Pair<Int, String?>? =
        hoveredSpan?.let { it.level to it.identity }
            ?: state.selected?.let { key -> key.substringBefore(':').toIntOrNull()?.let { it to key.substringAfter(':') } }

    /** Highlights the declarations of the active topic, or the hovered declaration; cards and the margin follow on paint. */
    private fun applyActive() {
        val topic = activeTopic()
        val hovering = hoveredSpan != null
        val topicAtoms = topic?.let { (level, identity) -> document.atomsOf(level, identity) }.orEmpty()
        val atom = hoveredAtom?.second?.takeUnless { hovering }
        val bandColor =
            topic?.let { (_, identity) ->
                if (hovering || identity == null) hoverColor(identity?.substringBefore(" > ")) else UIUtil.getListSelectionBackground(false)
            }
        for (item in laid) {
            item.view.bands =
                buildList {
                    for (it in item.file.atoms) {
                        if (it.path in topicAtoms && bandColor != null) {
                            add(SourceTextView.LineBand(it.lines, bandColor))
                        } else if (it.path == atom?.path) {
                            add(SourceTextView.LineBand(it.lines, hoverColor(family(it))))
                        }
                    }
                }
        }
        repaint()
    }

    private fun isActive(span: DeepTopicSpan): Boolean {
        val topic = activeTopic()
        val atom = hoveredAtom?.second?.takeIf { hoveredSpan == null }
        return topic?.let { (level, identity) -> span.level == level && span.identity == identity } == true ||
            (atom != null && span.atoms.any { it.path == atom.path })
    }

    // Painting

    override fun paintDocument(
        g: Graphics2D,
        visible: Rectangle2D,
        zoom: Double,
    ) {
        val simplified =
            laid
                .firstOrNull()
                ?.view
                ?.rowHeight
                ?.let { it * zoom < JBUI.scale(MIN_READABLE_ROW) } ?: false
        for (item in laid) {
            val section = item.section
            if (section.y > visible.maxY || section.y + section.height < visible.y) continue
            g.color = UIUtil.getListBackground()
            g.fill(section)
            g.color = UIUtil.getPanelBackground()
            g.fillRect(section.x, section.y, section.width, headerHeight + 1)
            val view = item.view
            view.simplified = simplified
            val code = g.create() as Graphics2D
            try {
                code.translate(section.x + 1, item.codeTop)
                code.clip(Rectangle(0, 0, view.width, view.height))
                view.paintTo(code)
            } finally {
                code.dispose()
            }
            g.color = JBColor.border()
            g.stroke = hairline(zoom)
            g.draw(Rectangle2D.Double(section.x.toDouble(), section.y.toDouble(), section.width.toDouble(), section.height.toDouble()))
        }
    }

    override fun paintScreen(g: Graphics2D) {
        UISettings.setupAntialiasing(g)
        links.clear()
        headerAreas.clear()
        val zoom = camera.zoom
        for (span in document.spans) {
            val bounds = cardOnScreen(span)
            if (bounds.y > height || bounds.maxY < 0 || bounds.x > width || bounds.maxX < 0) continue
            paintCard(g, span, bounds, zoom)
        }
        for (item in laid) {
            val section = toScreen(item.section)
            if (section.y > height || section.maxY < 0) continue
            paintHeader(g, item, section, headerScale(zoom))
        }
        paintNote(g, zoom)
    }

    private fun paintCard(
        g: Graphics2D,
        span: DeepTopicSpan,
        bounds: Rectangle2D.Double,
        zoom: Double,
    ) {
        val pending = span.path == null
        val r =
            Rectangle(bounds.x.roundToInt(), bounds.y.roundToInt(), bounds.width.roundToInt(), bounds.height.roundToInt().coerceAtLeast(1))
        g.color = if (isSelected(span)) UIUtil.getListSelectionBackground(false) else UIUtil.getListBackground()
        g.fill(r)
        val scale = railScale(zoom)
        g.color = span.path?.first()?.let(DocumentColumnsPanel::accent) ?: JBColor.border()
        val accent = (JBUI.scale(DocumentColumnsPanel.RAIL_ACCENT) * scale).roundToInt().coerceAtLeast(1)
        g.fillRect(r.x, r.y, accent, r.height)
        g.color = if (isActive(span)) JBUI.CurrentTheme.Focus.focusColor() else JBColor.border()
        g.drawRect(r.x, r.y, r.width - 1, r.height - 1)
        val textScale = cardScale(zoom)
        val left = r.x + accent + (JBUI.scale(6) * scale).roundToInt()
        val inset = (JBUI.scale(1) * scale).roundToInt()
        val available = r.height - 2 * inset
        val short = available < JBUI.scale(36) * textScale
        val base = if (short) JBFont.small() else JBFont.label()
        val styled = if (pending) base.deriveFont(Font.ITALIC) else base.deriveFont(Font.BOLD)
        val titleFont =
            fitting(
                g,
                (
                    if (short ||
                        pending
                    ) {
                        styled
                    } else {
                        styled.forReviewName()
                    }
                ).deriveFont((base.size2D * textScale).toFloat()),
                available,
            )
        val titleMetrics = g.getFontMetrics(titleFont)
        if (titleMetrics.height > available || titleFont.size2D < MIN_TITLE_SIZE) return
        val clip = g.clip
        g.clipRect(r.x, r.y, r.width - JBUI.scale(2), r.height)
        // The title sticks to the top of the viewport while its card is in view.
        val meta = factsFont.deriveFont((factsFont.size2D * textScale).toFloat())
        val metaMetrics = g.getFontMetrics(meta)
        val showMeta = !short && titleMetrics.height + metaMetrics.height <= available
        val block = titleMetrics.height + if (showMeta) metaMetrics.height else 0
        val top = (r.y + inset).coerceAtLeast(0).coerceAtMost(r.y + r.height - inset - block)
        g.font = titleFont
        g.color = if (pending) UIUtil.getContextHelpForeground() else UIUtil.getLabelForeground()
        g.drawString(span.path?.last() ?: "Awaiting topic", left, top + titleMetrics.ascent)
        if (showMeta) {
            g.font = meta
            g.color = UIUtil.getContextHelpForeground()
            g.drawString(
                "${count(span.atoms.size, "symbol")} · ${count(span.lines.count(), "line")}",
                left,
                top + titleMetrics.height + metaMetrics.ascent,
            )
        }
        g.clip = clip
    }

    private fun fitting(
        g: Graphics2D,
        font: Font,
        height: Int,
    ): Font {
        var fitted = font
        while (fitted.size2D > MIN_TITLE_SIZE && g.getFontMetrics(fitted).height > height) {
            fitted = font.deriveFont((fitted.size2D - 1f).coerceAtLeast(MIN_TITLE_SIZE))
        }
        return fitted
    }

    private fun paintHeader(
        g: Graphics2D,
        item: Laid,
        section: Rectangle2D,
        scale: Double,
    ) {
        val height = headerHeight * scale
        val top = section.y.coerceAtLeast(0.0).coerceAtMost(section.maxY - height)
        val area = Rectangle2D.Double(section.x, top, section.width, height)
        headerAreas += area to item.file
        val clip = g.clip
        g.clip(area)
        g.color = UIUtil.getPanelBackground()
        g.fill(area)
        g.color = JBColor.border()
        g.draw(Rectangle2D.Double(area.x, area.y, area.width - 1, area.height - 1))
        var x = area.x + JBUI.scale(8) * scale
        val name = item.file.filePath.substringAfterLast('/')
        val icon = FileTypeManager.getInstance().getFileTypeByFileName(name).icon ?: AllIcons.FileTypes.Any_type
        val centerY = area.y + area.height / 2
        icon.paintIcon(this, g, x.roundToInt(), (centerY - icon.iconHeight / 2.0).roundToInt())
        x += icon.iconWidth + JBUI.scale(6) * scale
        val nameFont = headerFont.deriveFont((headerFont.size2D * scale).toFloat())
        val nameMetrics = g.getFontMetrics(nameFont)
        val nameBaseline = (centerY + (nameMetrics.ascent - nameMetrics.descent) / 2.0).toFloat()
        g.font = nameFont
        g.color = JBUI.CurrentTheme.Link.Foreground.ENABLED
        g.drawString(name, x.toFloat(), nameBaseline)
        val nameWidth = nameMetrics.stringWidth(name)
        links += Rectangle2D.Double(x, area.y, nameWidth.toDouble(), area.height).createIntersection(area) to item.file
        x += nameWidth + JBUI.scale(8) * scale
        // The folder and facts are secondary: smaller and muted beside the name.
        val small = factsFont.deriveFont((factsFont.size2D * scale).toFloat())
        val smallMetrics = g.getFontMetrics(small)
        val baseline = (centerY + (smallMetrics.ascent - smallMetrics.descent) / 2.0).toFloat()
        val classified = item.file.atoms.count { it.path in labels }
        val details =
            listOfNotNull(
                item.file.filePath
                    .substringBeforeLast('/', "")
                    .takeIf { it.isNotEmpty() },
                "${count(item.file.atoms.size, "symbol")} · $classified classified",
            ).joinToString(" · ")
        g.font = small
        g.color = UIUtil.getContextHelpForeground()
        g.drawString(details, x.toFloat(), baseline)
        g.clip = clip
    }

    /** The hovered card's topic summary, or the hovered declaration's reason, in the margin beside it. */
    private fun paintNote(
        g: Graphics2D,
        zoom: Double,
    ) {
        val span = hoveredSpan
        val atom = hoveredAtom.takeIf { span == null }
        val target: Any = span ?: atom ?: return
        val scale = cardScale(zoom)
        val key = target to (scale * NOTE_SCALE_STEPS).roundToInt()
        val component = note?.takeIf { it.first == key }?.second ?: noteFor(span, atom, scale).also { note = key to it }
        val documentTop =
            if (span != null) {
                spanBounds(span).first
            } else {
                val (file, declaration) = atom!!
                laid[file].lineTop(declaration.lines.first)
            }
        val width = (marginWidth * scale).roundToInt()
        component.setSize(width, Int.MAX_VALUE / 2)
        val noteHeight = component.preferredSize.height
        val x = screenX(pad.toDouble()).roundToInt()
        // Readers look for the note beside what they hover, so it stays in view.
        val y = screenY(documentTop.toDouble()).roundToInt().coerceAtMost(height - noteHeight).coerceAtLeast(0)
        renderer.paintComponent(g, component, this, x, y, width, noteHeight, true)
        // The renderer parks what it painted out of sight; keep where the note is for tooltips.
        component.bounds = Rectangle(x, y, width, noteHeight)
    }

    private fun noteFor(
        span: DeepTopicSpan?,
        atom: Pair<Int, DeepTopicSource>?,
        scale: Double,
    ): JComponent =
        if (span != null) {
            marginNote(
                span.path?.joinToString(" > ") ?: "Awaiting topic",
                "Topic summary · ${count(span.atoms.size, "symbol")}",
                span.identity?.let { topicTexts[ChangeTopicsViewState.TOPIC + it] },
                if (span.identity == null) "Classify to give these symbols a topic" else "No summary yet",
                scale,
            )
        } else {
            val declaration = atom!!.second
            marginNote(
                declaration.qualifiedName,
                listOfNotNull(labels[declaration.path], declaration.facts.joinToString(" · ")).joinToString(" · "),
                reasons[declaration.path],
                if (declaration.path in labels) "No reason recorded" else "Not classified yet",
                scale,
            )
        }

    /** The note shown for the current hover, if any; for tests. */
    internal fun shownNote(): JComponent? = if (hoveredSpan != null || hoveredAtom != null) note?.second else null

    private fun marginNote(
        title: String,
        facts: String,
        text: String?,
        missing: String,
        scale: Double,
    ): JComponent {
        fun scaled(value: Int) = (JBUI.scale(value) * scale).roundToInt().coerceAtLeast(1)
        val width = (marginWidth * scale).roundToInt()
        return JPanel(VerticalLayout(scaled(4))).apply {
            name = "deep-note"
            background = UIUtil.getListBackground()
            border =
                JBUI.Borders.compound(
                    MatteBorder(0, scaled(2), 0, 0, JBUI.CurrentTheme.Focus.focusColor()),
                    pixelBorder(scaled(2), scaled(DocumentColumnsPanel.NOTE_INSET), scaled(2), 0),
                )
            val inner = width - insets.left - insets.right
            add(
                wrapped(
                    title,
                    inner,
                    JBFont
                        .label()
                        .asBold()
                        .forReviewName()
                        .deriveFont((JBFont.label().size2D * scale).toFloat()),
                    null,
                ),
            )
            add(
                wrapped(
                    facts,
                    inner,
                    JBFont.small().deriveFont((JBFont.small().size2D * scale).toFloat()),
                    UIUtil.getContextHelpForeground(),
                ),
            )
            add(
                if (text != null) {
                    wrapped(text, inner, JBFont.label().asPlain().deriveFont((JBFont.label().size2D * scale).toFloat()), null)
                } else {
                    wrapped(
                        missing,
                        inner,
                        JBFont.small().deriveFont(Font.ITALIC, (JBFont.small().size2D * scale).toFloat()),
                        UIUtil.getContextHelpForeground(),
                    )
                },
            )
            setSize(width, preferredSize.height)
            preferredSize = Dimension(width, preferredSize.height)
        }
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

    private companion object {
        const val PAD = 12
        const val HOVER_ALPHA = 56

        /** Headers shrink with the document only down to this scale, so they stay readable in an overview. */
        const val HEADER_MIN_SCALE = 0.85

        /** Below this many screen pixels per line, code is drawn as bars instead of unreadable text. */
        const val MIN_READABLE_ROW = 6
        const val MIN_TITLE_SIZE = 7f

        /** Notes are rebuilt when their scale changes by this fraction (1 / steps) or more. */
        const val NOTE_SCALE_STEPS = 40
    }
}
