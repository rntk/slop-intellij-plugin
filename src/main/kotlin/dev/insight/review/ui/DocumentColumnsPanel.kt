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
import dev.insight.codereview.DeepTopicSource
import dev.insight.codereview.DeepTopicsZoom
import dev.insight.context.installContextKeys
import dev.insight.core.WHITESPACE_RUN
import dev.insight.diff.ReviewFile
import dev.insight.review.PatchSource
import dev.insight.review.ReviewCodeLocation
import dev.insight.review.ReviewCodeNavigation
import dev.insight.review.ReviewSource
import dev.insight.review.ReviewVocabulary
import dev.insight.review.constructs.ConstructSide
import dev.insight.review.constructs.ConstructSiteSource
import dev.insight.ui.pixelBorder
import dev.insight.ui.zoomScaled
import dev.insight.ui.zoomed
import org.jetbrains.annotations.TestOnly
import java.awt.BasicStroke
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Component
import java.awt.Container
import java.awt.Cursor
import java.awt.Dimension
import java.awt.Font
import java.awt.FontMetrics
import java.awt.Graphics2D
import java.awt.Point
import java.awt.Rectangle
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.geom.Point2D
import java.awt.geom.Rectangle2D
import javax.swing.Icon
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.MenuSelectionManager
import javax.swing.SwingConstants
import javax.swing.SwingUtilities
import javax.swing.Timer
import javax.swing.border.Border
import javax.swing.border.MatteBorder
import kotlin.math.ceil
import kotlin.math.roundToInt

/**
 * A review read as one document: every file's diff or source down the middle, its summary in the left margin and the
 * hierarchy on the right, broadest level outermost. Each rail card spans its files, and a summary appears in the margin
 * while its file or card is hovered or was clicked.
 *
 * The document is laid out once at 100% and shown through a camera ([CameraCanvas]), as the Deep topics Document view:
 * zooming, scrolling and focusing only move the camera. Files show whole and scale with the zoom; the rail, the file headers
 * and the margin note keep a readable size in an overview. The margin note is a live component, so its words can be traced,
 * its links followed and its text selected.
 */
internal abstract class DocumentColumnsPanel(
    protected val vocabulary: ReviewVocabulary = ReviewVocabulary.DIFF,
    protected val project: Project? = null,
    memory: CameraMemory = CameraMemory(),
) : CameraCanvas(memory) {
    internal class RailItem(
        val key: String,
        val name: String,
        val title: String,
        val family: String?,
        val level: Int,
        val first: Int,
        val last: Int,
        val tooltip: String,
        val icon: Icon? = null,
        val placeholder: Boolean = false,
        /** The card's own summary, shown in the margin beside its files while the card is hovered or selected. */
        val summary: String? = null,
        val missingSummary: String = "No summary yet",
        val summaryLabel: String = "Summary",
        val levelLabel: String? = null,
        /** What the card counts, in place of its file count, such as atoms for a card beside part of its files. */
        val countText: String? = null,
        /**
         * The subclass's own data placing the card beside parts of its files rather than whole files; see [itemSpan].
         * Such cards don't stretch whole sections for their titles; subclasses can stretch their parts via [stretchAnchoredItems].
         */
        val anchor: Any? = null,
    )

    /** What a context menu or margin note stands for: a file section or a rail card. */
    protected sealed interface EntryTarget {
        class OfFile(
            val file: ReviewSource,
        ) : EntryTarget

        class OfItem(
            val item: RailItem,
        ) : EntryTarget

        /** A part of a file's body, such as one sentence of a summary; see [partAt]. */
        class OfPart(
            val part: DocumentPart,
        ) : EntryTarget
    }

    /**
     * A hoverable piece of a section body that shows its own margin note, identified by [key] (unique in the document);
     * [data] is the subclass's own.
     */
    protected class DocumentPart(
        val file: ReviewSource,
        val key: String,
        val data: Any? = null,
    ) {
        override fun equals(other: Any?) = other is DocumentPart && other.key == key

        override fun hashCode() = key.hashCode()
    }

    /** One file at 100%: its [bounds] (header band, [body] and an optional [footer]), with the body starting at [bodyTop]. */
    private class Section(
        val index: Int,
        val file: ReviewSource,
        val body: JComponent,
        val bounds: Rectangle,
        val bodyTop: Int,
        val footer: DocumentLink?,
    )

    /** A link painted with the document, with [prefix] text before it; [bounds] is the link text in document pixels. */
    private class DocumentLink(
        val prefix: String,
        val label: String,
        val tooltip: String?,
        val bounds: Rectangle,
        val action: () -> Unit,
    )

    /** A link or control painted in the last frame, in screen pixels; null [action] only explains itself in a tooltip. */
    private class Hit(
        val label: String,
        val area: Rectangle2D,
        val tooltip: String?,
        val action: (() -> Unit)?,
    )

    /**
     * What a margin note is placed against, in screen pixels: its column's span, and the span of what it describes
     * ([top] of the part or the first file, [bottom] of the last file). [part] is set for a part's note.
     */
    protected class NoteAnchor(
        val columnLeft: Int,
        val columnWidth: Int,
        val top: Double,
        val bottom: Double,
        val part: Boolean,
    )

    private class Note(
        val key: String,
        val scale: Double,
        val component: JComponent,
        val target: EntryTarget,
    )

    private data class Hover(
        val rail: RailItem? = null,
        val file: Int? = null,
        val part: DocumentPart? = null,
        val header: Boolean = false,
    )

    private val pad = JBUI.scale(PAD)
    private val gap = JBUI.scale(COLUMN_GAP)
    private val railGap = JBUI.scale(RAIL_GAP)
    private val sectionGap = JBUI.scale(SECTION_GAP)
    private val headerFont = JBFont.label().asBold().forReviewName()
    private val smallFont = JBFont.small()
    private val headerHeight = maxOf(getFontMetrics(headerFont).height + JBUI.scale(8), JBUI.scale(24))
    private val footerHeight = getFontMetrics(smallFont).height + JBUI.scale(8)

    private var sections: List<Section> = emptyList()
    private var items: List<RailItem> = emptyList()
    private var depth = 0
    private var cardWidth = 0
    private var summaryWidth = 0
    private var docLeft = 0
    private var docWidth = 0
    private var railLeft = 0
    private var documentSize = Dimension()
    private var columns = CameraColumns(emptyList())
    private var summaries: Map<String, String?> = emptyMap()
    private var missingSummary = ""
    private var more: DocumentLink? = null

    /** Builds the "show next" link at a top, when not every file is built. */
    private var moreLink: ((Int, FontMetrics) -> DocumentLink)? = null

    /** Extra height per section so rail card titles fit when zoomed out; see [titleStretch]. */
    private var stretch: List<Int> = emptyList()
    private var emptyMessage: String? = null

    private val noHover = Hover()
    private var hovered = noHover
    private var pendingHover: Hover? = null
    private val hoverTimer = Timer(0) { applyPendingHover() }.apply { isRepeats = false }
    private var disposed = false
    private var pinnedRail: RailItem? = null
    private var pinnedFile: Int? = null
    private var pinnedPart: DocumentPart? = null
    private var shownPart: DocumentPart? = null
    private var sourceItem: RailItem? = null
    private var sourceCards: Set<String> = emptySet()
    private var hoveredLines: SourceTextView? = null
    private var activeItem: RailItem? = null
    private var activeRange: IntRange? = null
    private var note: Note? = null
    private val noteHoverListener =
        object : MouseAdapter() {
            override fun mouseEntered(e: MouseEvent) {
                val component = note?.component ?: return
                if (SwingUtilities.isDescendingFrom(e.component, component)) cancelPendingHover()
            }

            override fun mouseExited(e: MouseEvent) {
                val component = note?.component ?: return
                SwingUtilities.invokeLater {
                    if (disposed || component !== note?.component || !component.isShowing) return@invokeLater
                    if (menuOpen()) return@invokeLater
                    if (!pointerOver(component) && !pointerOver(this@DocumentColumnsPanel)) clearHover()
                }
            }
        }
    private val hits = mutableListOf<Hit>()
    private val headerAreas = mutableListOf<Pair<Rectangle2D, Section>>()

    /** The scale margin notes are built at; [cardFont] and [cardScaled] follow it. */
    private var noteScale = 1.0

    override val contentSize: Dimension get() = documentSize

    init {
        name = "document-columns"
        // Code shows its navigation menu; the rail cards, headings and notes show entry menus. The keys serve both, so install them here.
        ReviewCodeNavigation.install(this, project, { point -> locationAt(point) }, keys = false)
        installContextKeys(
            this,
            focusedBounds = { keyTarget()?.bounds },
            showMenu = { at -> keyTarget()?.let { showKeyMenu(it, at) } },
            showPicker = { at -> keyTarget()?.let { pickKeyTarget(it, at) } },
        )
        addMouseListener(
            object : MouseAdapter() {
                override fun mouseEntered(e: MouseEvent) {
                    if (delayHoverPreview) hover(toDocument(e.point), e.point)
                }

                override fun mousePressed(e: MouseEvent) = menu(e)

                override fun mouseReleased(e: MouseEvent) = menu(e)
            },
        )
        onCameraChange(::placeNote)
    }

    override fun removeNotify() {
        super.removeNotify()
        cancelPendingHover()
    }

    override fun dispose() {
        disposed = true
        cancelPendingHover()
        super.dispose()
    }

    protected open fun activeChanged(item: RailItem?) {}

    /** Source lines under the pointer stand for [item] and highlight the rail [cards] they reach. */
    protected fun hoverSource(
        item: RailItem?,
        cards: Set<String> = emptySet(),
    ) {
        if (sourceItem == item && sourceCards == cards) return
        sourceItem = item
        sourceCards = cards
        applyActive()
    }

    /** Document geometry at 100%. */
    protected fun scaled(n: Int) = JBUI.scale(n)

    /** Margin note geometry, at the scale the note is built at. */
    protected fun cardScaled(n: Int) = zoomScaled(n, noteScale)

    /** The scale the margin note being built is built at. */
    protected val noteBuildScale: Double get() = noteScale

    protected fun font(base: Font) = base

    /** Margin note typography, at the scale the note is built at: legible and growing gently on zoom out. */
    protected fun cardFont(base: Font) = base.zoomed(noteScale)

    protected val help: Color get() = UIUtil.getContextHelpForeground()

    protected abstract fun openFile(file: ReviewSource)

    protected open fun showFileAction(file: ReviewSource): (() -> Unit)? = null

    protected open fun wholeFileAction(file: ReviewSource): (() -> Unit)? = null

    protected open fun directoryDiffAction(item: RailItem): (() -> Unit)? = null

    protected abstract fun isSelected(item: RailItem): Boolean

    protected abstract fun select(item: RailItem)

    protected open fun selectedFiles(): IntRange? = null

    /** Context menu entries for [target], installed on [component] like a summary entry's menu; none by default. */
    protected open fun installEntryMenu(
        component: JComponent,
        target: EntryTarget,
    ) {}

    /** Context menu entries for [target] anchored near [at] when opened from a pointer event. */
    protected open fun installEntryMenu(
        component: JComponent,
        target: EntryTarget,
        at: RelativePoint?,
    ) = installEntryMenu(component, target)

    /** The rail card a reveal target names; a card's key by default. */
    protected open fun revealItem(target: String): RailItem? = items.firstOrNull { it.key == target }

    /** Reading views can mark semantic search results beside the source and on the folder rail. */
    protected open fun resultTrace(): SummaryTrace? = null

    /** The related matches of the last [resultTrace] by identity, so marking every section and card stays linear. */
    private var resultIndex: Pair<SummaryTrace, Map<String, SummaryMatch>>? = null

    private fun resultMatch(
        trace: SummaryTrace,
        identity: String,
    ): SummaryMatch? {
        val index =
            resultIndex?.takeIf { it.first === trace }?.second
                ?: LinkedHashMap<String, SummaryMatch>().also { map ->
                    trace.related.forEach { map.putIfAbsent(it.identity, it) }
                    resultIndex = trace to map
                }
        return index[identity]
    }

    private fun resultColor(identity: String): Color? {
        val trace = resultTrace() ?: return null
        if (resultMatch(trace, identity) == null) return null
        return if (trace.best?.identity == identity) TraceStyle.BEST_MATCH else TraceStyle.RELATED
    }

    /** "● Best match · 1 level below" and its tooltip, for a search result. */
    private fun resultBadge(identity: String): Pair<String, String>? {
        val trace = resultTrace() ?: return null
        val match = resultMatch(trace, identity) ?: return null
        val title = if (trace.best?.identity == identity) "● Best match" else "● Related"
        return "$title · ${levelsBelow(match)}" to matchLabel(match, trace)
    }

    private fun markResult(
        component: JComponent,
        identity: String,
    ) {
        val color = resultColor(identity) ?: return
        component.isOpaque = true
        component.background = color
    }

    /** "1 file", "3 files": what a rail card or its summary spans. */
    protected open fun countLabel(count: Int): String = pluralCount(count, "file")

    private fun itemCount(item: RailItem): String = item.countText ?: countLabel(item.last - item.first + 1)

    /**
     * The document pixels from top to bottom that a card with an [RailItem.anchor] stands beside, as its sections are laid
     * out now; null spans its files' whole sections.
     */
    protected open fun itemSpan(item: RailItem): Pair<Int, Int>? = null

    /** A section heading's link text: the file name, with its folder left to [headerDetails]. */
    protected open fun headerTitle(file: ReviewSource): String = file.path.substringAfterLast('/')

    /** The dimmed text after a section heading's link: the file's folder and facts. */
    protected open fun headerDetails(file: ReviewSource): String =
        (listOfNotNull(file.path.substringBeforeLast('/', "").takeIf { it.isNotEmpty() }) + file.facts).joinToString(" · ")

    protected open fun headerIcon(file: ReviewSource): Icon? {
        val name = (file as? DeepTopicSource)?.filePath?.substringAfterLast('/') ?: file.path.substringAfterLast('/')
        return FileTypeManager.getInstance().getFileTypeByFileName(name).icon ?: AllIcons.FileTypes.Any_type
    }

    /**
     * What a section shows under its heading; null shows the file's diff or complete source. A body other than a source or
     * diff view is painted with [JComponent.paint] and asks for a repaint of this panel itself.
     */
    protected open fun sectionBody(file: ReviewSource): JComponent? = null

    /** The narrowest the document column is laid out, at 100%. */
    protected open val docMinWidth: Int get() = scaled(DOC_WIDTH)

    /** The narrowest the margin column is laid out, at 100%. */
    protected open val marginMinWidth: Int get() = scaled(SUMMARY_WIDTH)

    /** The part of [file]'s [body] at [point] (the body's pixels) that shows its own note; none by default. */
    protected open fun partAt(
        file: ReviewSource,
        body: JComponent,
        point: Point,
    ): DocumentPart? = null

    /** The margin note of [part], [width] pixels wide at the note scale. */
    protected open fun partNote(
        part: DocumentPart,
        width: Int,
    ): JComponent = JPanel()

    /** Where [part] starts in its body's pixels, so its note can stand beside it; null keeps the note at the section's top. */
    protected open fun partTop(part: DocumentPart): Int? = null

    /** The part whose note is shown changed, e.g. to highlight it in the body. */
    protected open fun partChanged(part: DocumentPart?) {}

    /** A small selectable tab rendered in a section's header. */
    protected class HeaderTab(
        val label: String,
        val selected: Boolean,
        val tooltip: String,
        val action: () -> Unit,
    )

    /** Optional tabs painted at the right of [file]'s header when they fit alongside the title. */
    protected open fun headerTabs(file: ReviewSource): List<HeaderTab> = emptyList()

    /** A chat icon at the right end of a section's header: [talked] adds a dot, [open] marks the chat shown now. */
    protected class HeaderChat(
        val tooltip: String,
        val talked: Boolean,
        val busy: Boolean,
        val open: Boolean,
        val action: () -> Unit,
    )

    /** The chat icon of [file]'s header; null leaves it out. */
    protected open fun headerChat(file: ReviewSource): HeaderChat? = null

    /** A "Chat" link on [item]'s rail card, with its tooltip; null leaves it out. */
    protected open fun itemChatAction(item: RailItem): Pair<String, () -> Unit>? = null

    /** Extra leading space reserved at the left of [file]'s header (e.g. for an overlay checkbox), in screen pixels at [scale]. */
    protected open fun headerLeadingInset(
        file: ReviewSource,
        scale: Double,
    ): Double = 0.0

    /** Whether leaving the canvas keeps the current hover (e.g. when the pointer moved onto an overlay control). */
    protected open fun keepHoverOnExit(): Boolean = false

    /** Whether hovering shows its note even while something else is pinned by a click. */
    protected open val previewOverridesPin: Boolean get() = false

    /** Gives the pointer time to settle on a target or reach the preview that is already open. */
    protected open val delayHoverPreview: Boolean get() = false

    /** Whether only a section's header, not its body, shows the file's note on hover and pins it on click. */
    protected open val fileNoteFromHeaderOnly: Boolean get() = false

    /**
     * Whether rail cards keep their title when zoomed out: cards widen to fit their title's words and the sections stretch
     * so that every card fits its whole title down to the farthest zoom, and below [OVERVIEW_ZOOM] a card shows only that
     * title, without its count, badge and links.
     */
    protected open val overviewTitles: Boolean get() = false

    /** Whether a click pinned a rail card, file or part. */
    protected val hasPins: Boolean get() = pinnedRail != null || pinnedFile != null || pinnedPart != null

    /** The pinned part's key, if a part is pinned. */
    internal val pinnedPartKey: String? get() = pinnedPart?.key

    /** The pinned file's path, if a file is pinned. */
    internal val pinnedFilePath: String? get() = pinnedFile?.let(sections::getOrNull)?.file?.path

    /** Pins [part] as a click on it would. */
    protected fun pinPart(part: DocumentPart) {
        resetHoverForPin()
        pinnedPart = part
        pinnedRail = null
        pinnedFile = null
        applyActive()
        notifyChanged()
    }

    /** Pins file section [index] as a click on its header would. */
    protected fun pinFile(index: Int) {
        if (index !in sections.indices) return
        resetHoverForPin()
        pinnedFile = index
        pinnedRail = null
        pinnedPart = null
        applyActive()
        notifyChanged()
    }

    /** Unpins whatever a click pinned; false when nothing was. */
    protected fun clearPins(): Boolean {
        if (!hasPins) return false
        pinnedRail = null
        pinnedFile = null
        pinnedPart = null
        applyActive()
        notifyChanged()
        return true
    }

    /** Whether hovering or clicking [file]'s section shows a note in the margin. */
    protected open fun hasFileNote(file: ReviewSource): Boolean = true

    /** The margin beside a section, inside its rule; the file's summary by default. */
    protected open fun noteBody(
        file: ReviewSource,
        summary: String?,
        missingSummary: String,
        width: Int,
    ): JComponent = summaryBody("file:${file.path}", summary, missingSummary, width)

    protected open fun summaryFont(): Font = cardFont(JBFont.label().asPlain())

    protected open fun summaryWordWidth(
        identity: String,
        summary: String,
    ): Int = summary.split(WHITESPACE_RUN).maxOfOrNull(getFontMetrics(summaryFont())::stringWidth) ?: 0

    /** A file or rail card's summary; reading views attach cached word tracing here. */
    protected open fun summaryBody(
        identity: String,
        summary: String?,
        missingSummary: String,
        width: Int,
    ): JComponent =
        if (summary != null) {
            text(summary, width, summaryFont(), null)
        } else {
            text(missingSummary, width, cardFont(JBFont.small()).deriveFont(Font.ITALIC), help)
        }

    /** A rail card's summary in the margin: its title, what it spans, and its text. */
    protected open fun cardNote(
        item: RailItem,
        width: Int,
    ): JComponent =
        JPanel(VerticalLayout(cardScaled(4))).apply {
            background = UIUtil.getListBackground()
            border = noteBorder()
            val inner = width - cardScaled(NOTE_INSET) - cardScaled(2)
            val icon = item.icon
            val iconSpace = if (icon != null) icon.iconWidth + cardScaled(4) else 0
            val title =
                text(
                    item.title,
                    inner - iconSpace,
                    cardFont(JBFont.label().asBold()).forReviewName(),
                    null,
                )
            add(
                if (icon == null) {
                    title
                } else {
                    JPanel(BorderLayout(cardScaled(4), 0)).apply {
                        isOpaque = false
                        add(JLabel(icon).apply { verticalAlignment = SwingConstants.TOP }, BorderLayout.WEST)
                        add(title, BorderLayout.CENTER)
                    }
                },
            )
            add(
                JLabel("${item.summaryLabel} · ${itemCount(item)}").apply {
                    font = cardFont(JBFont.small())
                    foreground = help
                },
            )
            add(summaryBody(item.key, item.summary, item.missingSummary, inner))
            toolTipText = "Summary of ${item.tooltip} · LLM interpretation"
            preferredSize = Dimension(width, preferredSize.height)
        }

    /** A file's summary in the margin. */
    protected open fun fileNote(
        file: ReviewSource,
        width: Int,
    ): JComponent =
        JPanel(BorderLayout()).apply {
            background = UIUtil.getListBackground()
            border = noteBorder()
            toolTipText = "Summary of ${file.path} · LLM interpretation"
            add(noteBody(file, summaries[file.path], missingSummary, width - cardScaled(NOTE_INSET) - cardScaled(2)), BorderLayout.CENTER)
            preferredSize = Dimension(width, preferredSize.height)
        }

    /** A left rule beside the summary. */
    private fun noteBorder(): Border? =
        JBUI.Borders.compound(
            MatteBorder(0, cardScaled(2), 0, 0, JBUI.CurrentTheme.Focus.focusColor()),
            pixelBorder(cardScaled(2), cardScaled(NOTE_INSET), cardScaled(2), 0),
        )

    protected fun text(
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
            this.font = font
            color?.let { foreground = it }
        }

    // Layout

    /**
     * Lays out the first [loaded] [files] with the rail cards that start among them; a card reaching past them spans the ones
     * built. With fewer than all files built, [showMore] receives the next page's count from the link below the last section.
     */
    protected fun layoutDocument(
        files: List<ReviewSource>,
        summaries: Map<String, String?>,
        allItems: List<RailItem>,
        depth: Int,
        missingSummary: String = "No summary yet",
        loaded: Int = files.size,
        showMore: ((Int) -> Unit)? = null,
    ) = layoutDocumentWithEmpty(files, summaries, allItems, depth, missingSummary, loaded, vocabulary.noFiles, showMore)

    protected fun layoutDocumentWithEmpty(
        files: List<ReviewSource>,
        summaries: Map<String, String?>,
        allItems: List<RailItem>,
        depth: Int,
        missingSummary: String = "No summary yet",
        loaded: Int = files.size,
        emptyMessage: String = vocabulary.noFiles,
        showMore: ((Int) -> Unit)? = null,
    ) {
        val built = if (showMore == null) files.size else loaded.coerceIn(minOf(files.size, 1), files.size)
        this.summaries = summaries
        this.missingSummary = missingSummary
        this.depth = depth
        items = if (built == files.size) allItems else allItems.filter { it.first < built }
        val shown = files.subList(0, built)
        if (shown.isEmpty()) {
            this.emptyMessage = emptyMessage
            documentSize = Dimension(scaled(EMPTY_WIDTH), headerHeight + 2 * pad)
            contentChanged()
            applyActive()
            return
        }
        val titleMetrics = getFontMetrics(cardFont(JBFont.label().asBold()).forReviewName())

        fun titleWidth(item: RailItem) =
            (item.title.split(WHITESPACE_RUN).maxOfOrNull(titleMetrics::stringWidth) ?: 0) +
                (item.icon?.let { it.iconWidth + scaled(4) } ?: 0)
        val railInsets = 2 + scaled(RAIL_ACCENT) + scaled(8) + scaled(6)
        cardWidth = maxOf(scaled(RAIL_CARD_WIDTH), (items.maxOfOrNull(::titleWidth) ?: 0) + railInsets + JBUI.scale(2))
        if (overviewTitles) cardWidth = maxOf(cardWidth, items.maxOfOrNull(::overviewCardWidth) ?: 0)
        val summaryWordWidth =
            (
                shown.mapNotNull { file -> summaries[file.path]?.let { summaryWordWidth("file:${file.path}", it) } } +
                    items.mapNotNull { item -> item.summary?.let { summaryWordWidth(item.key, it) } }
            ).maxOrNull() ?: 0
        summaryWidth =
            maxOf(
                marginMinWidth,
                maxOf(summaryWordWidth, items.maxOfOrNull(::titleWidth) ?: 0) + scaled(NOTE_INSET) + scaled(2) + JBUI.scale(2),
            )
        val railWidth = if (depth <= 0) 0 else depth * cardWidth + (depth - 1) * railGap
        val bodies = shown.map { file -> sectionBody(file) ?: defaultBody(file) }
        docWidth = maxOf(docMinWidth, (bodies.maxOfOrNull { it.preferredSize.width } ?: 0) + 2).coerceAtMost(scaled(MAX_DOC_WIDTH))
        docLeft = pad + summaryWidth + gap
        railLeft = docLeft + docWidth + gap
        stretch = if (overviewTitles) titleStretch(bodies) else emptyList()
        bodies.forEach { (it as? SourceTextView)?.onChange = ::repaint }
        moreLink =
            if (showMore != null && built < files.size) {
                val next = minOf(DOCUMENT_PAGE_FILES, files.size - built)
                val link: (Int, FontMetrics) -> DocumentLink = { top, metrics ->
                    documentLink(
                        "$built of ${countLabel(files.size)} shown",
                        "Show next ${countLabel(next)}",
                        "Large documents build ${countLabel(DOCUMENT_PAGE_FILES)} at a time",
                        top,
                        metrics,
                    ) { showMore(built + next) }
                }
                link
            } else {
                null
            }
        placeSections(shown, bodies, railWidth)
        val uniform = CameraColumns.UNIFORM
        columns =
            CameraColumns(
                listOf(
                    CameraColumns.Column(pad.toDouble(), uniform),
                    CameraColumns.Column(summaryWidth.toDouble()) { z -> cardScale(z) },
                    CameraColumns.Column((gap + docWidth + gap).toDouble(), uniform),
                    CameraColumns.Column(railWidth.toDouble()) { z -> railScale(z) },
                    CameraColumns.Column(pad.toDouble(), uniform),
                ),
            )
        contentChanged()
        applyActive()
    }

    /**
     * Places [files]' sections down the document from their [bodies]' current heights, each taking [sectionShown] of its
     * room, and the "show next" link below them. A section shown 0 takes no room, so the layout equals one without it.
     */
    private fun placeSections(
        files: List<ReviewSource>,
        bodies: List<JComponent>,
        railWidth: Int,
    ) {
        val smallMetrics = getFontMetrics(smallFont)
        var y = pad.toDouble()
        var maxShown = 0.0
        sections =
            files.mapIndexed { index, file ->
                val body = bodies[index]
                body.setSize(docWidth - 2, body.preferredSize.height)
                val top = y.roundToInt()
                val bodyTop = top + 1 + headerHeight
                val hidden = (body as? PatchView)?.hiddenLines ?: 0
                val footer =
                    if (hidden > 0) {
                        documentLink("… $hidden more lines", "View full diff", null, bodyTop + body.height, smallMetrics) { openFile(file) }
                    } else {
                        null
                    }
                val full = sectionHeight(body, footer != null) + stretch.getOrElse(index) { 0 }
                val shown = sectionShown(index, file).coerceIn(0.0, 1.0)
                y += (full + sectionGap) * shown
                maxShown = maxOf(maxShown, shown)
                Section(index, file, body, Rectangle(docLeft, top, docWidth, (full * shown).roundToInt()), bodyTop, footer)
            }
        var end = y.roundToInt()
        more = moreLink?.invoke(end, smallMetrics)?.also { end += footerHeight + sectionGap }
        val trailingGap = if (more != null) sectionGap.toDouble() else sectionGap * maxShown
        documentSize = Dimension(railLeft + railWidth + pad, (end - trailingGap).roundToInt() + pad)
    }

    /** How much of section [index] ([file]) is laid out, from 0 (folded away) to 1; see [relayoutSections]. */
    protected open fun sectionShown(
        index: Int,
        file: ReviewSource,
    ): Double = 1.0

    /** How opaque section [index] is painted, as while it folds away. */
    protected open fun sectionAlpha(index: Int): Double = 1.0

    /**
     * Lays the sections out again from their bodies' current heights and [sectionShown], keeping the bodies, the camera and
     * what is shown, as after rows of a body folded away or back.
     */
    protected fun relayoutSections() {
        if (sections.isEmpty()) return
        val railWidth = if (depth <= 0) 0 else depth * cardWidth + (depth - 1) * railGap
        placeSections(sections.map { it.file }, sections.map { it.body }, railWidth)
        contentChanged()
        placeNote()
    }

    private fun sectionHeight(
        body: JComponent,
        footer: Boolean,
    ) = 1 + headerHeight + body.height + (if (footer) footerHeight else 0) + 1

    /** The card width that fits each word of [item]'s title on its own line at the farthest zoom, where its font is largest. */
    private fun overviewCardWidth(item: RailItem): Int {
        val zoom = OVERVIEW_TITLE_ZOOM
        val metrics = getFontMetrics(cardTitleFont(item, cardScale(zoom)))
        val word = item.title.split(' ').maxOfOrNull(metrics::stringWidth) ?: 0
        return word + titleInsets(item, railScale(zoom)) + 2
    }

    /**
     * Stretches parts inside [bodies] so anchored rail cards ([RailItem.anchor] != null) fit their titles down to
     * [OVERVIEW_TITLE_ZOOM], before whole-section heights are measured. [neededHeight] returns the minimum document-pixel
     * span a card needs, and [interBodyGap] is the document-pixel distance from one body's bottom to the next body's top.
     */
    protected open fun stretchAnchoredItems(
        bodies: List<JComponent>,
        items: List<RailItem>,
        neededHeight: (RailItem) -> Int,
        interBodyGap: Int,
    ) {}

    private fun overviewTitleHeight(item: RailItem): Int {
        val zoom = OVERVIEW_TITLE_ZOOM
        val inset = scaled(6)
        val metrics = getFontMetrics(cardTitleFont(item, cardScale(zoom)))
        val lines = wrap(item.title, metrics, cardWidth - titleInsets(item, railScale(zoom)))
        // The card's border and the rounding to whole screen pixels take a pixel or two each side.
        val pixels = 2 * inset + lines.size * metrics.height + 4
        return ceil(pixels / zoom).toInt()
    }

    /**
     * Extra height per section so that each card's whole title fits down to the farthest zoom: cards are as tall as their
     * sections, so a card over one small file would otherwise be too short to show it when zoomed out. The sections grow
     * with their cards, so each card keeps standing beside exactly its own files.
     */
    private fun titleStretch(bodies: List<JComponent>): List<Int> {
        stretchAnchoredItems(bodies, items, ::overviewTitleHeight, 2 * SECTION_BORDER + sectionGap + headerHeight)
        val heights =
            bodies.map { body ->
                body.setSize(docWidth - 2, body.preferredSize.height)
                sectionHeight(body, ((body as? PatchView)?.hiddenLines ?: 0) > 0)
            }
        val needs =
            items.filter { it.anchor == null }.map { item ->
                CardNeed(item.first..minOf(item.last, bodies.lastIndex), overviewTitleHeight(item))
            }
        return sectionStretch(heights, sectionGap, needs)
    }

    /** What a card's title shares its width with: the accent, the insets and the icon, at rail scale [scale]. */
    private fun titleInsets(
        item: RailItem,
        scale: Double,
    ): Int {
        val accent = (JBUI.scale(RAIL_ACCENT) * scale).roundToInt().coerceAtLeast(1)
        val icon = item.icon?.let { it.iconWidth + (JBUI.scale(4) * scale).roundToInt() } ?: 0
        return accent + (JBUI.scale(8) * scale).roundToInt() + icon + (JBUI.scale(6) * scale).roundToInt()
    }

    private fun cardTitleFont(
        item: RailItem,
        textScale: Double,
    ): Font =
        (if (item.placeholder) JBFont.label().deriveFont(Font.ITALIC) else JBFont.label().asBold())
            .forReviewName()
            .let { it.deriveFont((it.size2D * textScale).toFloat()) }

    private fun documentLink(
        prefix: String,
        label: String,
        tooltip: String?,
        top: Int,
        metrics: FontMetrics,
        action: () -> Unit,
    ): DocumentLink {
        val x = docLeft + scaled(8) + metrics.stringWidth(prefix) + scaled(8)
        return DocumentLink(prefix, label, tooltip, Rectangle(x, top, metrics.stringWidth(label), footerHeight), action)
    }

    private fun defaultBody(file: ReviewSource): JComponent =
        when (file) {
            is PatchSource -> PatchView(file.patch, 0, 1.0).apply { enableNavigation(project, file) }
            is ConstructSiteSource -> {
                val side =
                    if (file.sourceFile is PatchSource) {
                        if (file.range.side == ConstructSide.BEFORE) SourceSide.BEFORE else SourceSide.AFTER
                    } else {
                        SourceSide.CURRENT
                    }
                SourceTextView(file.text, 0, 1.0, firstLine = file.firstLine).apply {
                    enableNavigation(
                        project,
                        file.file.path,
                        file.fileText ?: file.text,
                        file.absolutePath,
                        side,
                        file.sourceFile as? ReviewFile,
                    )
                }
            }
            is DeepTopicSource -> deepTopicBody(file)
            else -> SourceTextView(file.text, 0, 1.0).apply { enableNavigation(project, file) }
        }

    private fun deepTopicBody(file: DeepTopicSource): SourceTextView {
        val text =
            try {
                file.text
            } catch (e: IllegalStateException) {
                return SourceTextView(e.message, 0, 1.0, firstLine = file.firstLine)
            }
        val view = SourceTextView(text, 0, 1.0, firstLine = file.firstLine)
        val fileText =
            try {
                file.fileText ?: text
            } catch (_: IllegalStateException) {
                return view
            }
        view.enableNavigation(project, file.filePath, fileText, file.absolutePath, SourceSide.CURRENT, null)
        return view
    }

    // Columns that keep a readable size

    private fun railScale(zoom: Double) = maxOf(zoom, 1.0)

    private fun headerScale(zoom: Double) = maxOf(zoom, HEADER_MIN_SCALE)

    override fun layoutX(
        x: Double,
        zoom: Double,
    ): Double = columns.layoutX(x, zoom)

    override fun documentX(
        layout: Double,
        zoom: Double,
    ): Double = columns.documentX(layout, zoom)

    override fun documentOrigin(zoom: Double): Double = layoutX(docLeft.toDouble(), zoom) - docLeft * zoom

    override fun stickyInset(zoom: Double): Double = headerHeight * headerScale(zoom)

    // Geometry

    /** The last built file of [item]; a card can reach past the files built so far. */
    private fun shownLast(item: RailItem) = minOf(item.last, sections.size - 1)

    /** [item]'s rail card in document pixels. */
    private fun cardBounds(item: RailItem): Rectangle {
        val (top, bottom) =
            itemSpan(item) ?: (sections[item.first].bounds.y to sections[shownLast(item)].bounds.let { it.y + it.height })
        return Rectangle(railLeft + (depth - 1 - item.level) * (cardWidth + railGap), top, cardWidth, bottom - top)
    }

    private fun cardOnScreen(item: RailItem): Rectangle2D.Double {
        val card = cardBounds(item)
        val zoom = camera.zoom
        return Rectangle2D.Double(screenX(card.x.toDouble()), screenY(card.y.toDouble()), card.width * railScale(zoom), card.height * zoom)
    }

    /** [item]'s files and card, from the files' left edge to the card's right edge. */
    private fun itemBounds(item: RailItem): Rectangle {
        val card = cardBounds(item)
        return Rectangle(docLeft, card.y, card.x + card.width - docLeft, card.height)
    }

    /** Built file sections; for tests and hosts. */
    internal val sectionCount: Int get() = sections.size

    /** The section of file [index] in document pixels. */
    internal fun sectionBounds(index: Int): Rectangle? = sections.getOrNull(index)?.bounds?.let(::Rectangle)

    /** The diff or source view of file [index], laid out at 100%; for tests. */
    internal fun sectionView(index: Int): JComponent? = sections.getOrNull(index)?.body

    /** Where the body of file [index] starts, in document pixels; for tests. */
    internal fun sectionBodyTop(index: Int): Int? = sections.getOrNull(index)?.bodyTop

    /** The path of file [index]. */
    internal fun sectionPath(index: Int): String? = sections.getOrNull(index)?.file?.path

    /** The rail cards' keys top to bottom, outermost level first. */
    internal val railKeys: List<String> get() = items.map { it.key }

    /** The rail card with [key] in document pixels, or on screen now. */
    internal fun railCardBounds(key: String): Rectangle? = items.firstOrNull { it.key == key }?.let(::cardBounds)

    internal fun railCardOnScreen(key: String): Rectangle2D.Double? = items.firstOrNull { it.key == key }?.let(::cardOnScreen)

    /** Where [document] (document pixels) is on screen now. */
    internal fun screenOf(document: Point2D): Point2D.Double = Point2D.Double(screenX(document.x), screenY(document.y))

    /** The document at 100%. */
    internal fun preferredDocumentSize() = Dimension(documentSize)

    /** The message shown instead of files, if none are. */
    internal val emptyText: String? get() = emptyMessage.takeIf { sections.isEmpty() }

    /** The margin note shown now, if any. */
    internal fun shownNote(): JComponent? = note?.component

    /** Labels and screen areas of the links painted in the last frame. */
    internal fun linkAreas(): List<Pair<String, Rectangle2D>> = hits.filter { it.action != null }.map { it.label to it.area }

    /** Where the middle of [line] of file [index]'s source is on screen now, a little into the text. */
    internal fun linePoint(
        index: Int,
        line: Int,
    ): Point2D.Double? {
        val section = sections.getOrNull(index) ?: return null
        val view = section.body as? SourceTextView ?: return null
        return screenOf(Point2D.Double(section.bounds.x + view.width / 2.0, section.bodyTop + view.lineTop(line) + view.rowHeight / 2.0))
    }

    /** Whether file [index] is outlined as part of the active card's range. */
    internal fun isFileActive(index: Int): Boolean = activeRange?.contains(index) == true

    /** The outlined rail card, if any. */
    internal val activeKey: String? get() = activeItem?.key

    // Hit testing

    private fun hitAt(screen: Point2D): Hit? = hits.lastOrNull { it.area.contains(screen) }

    private fun itemAt(screen: Point2D): RailItem? =
        if (headerAreas.any { it.first.contains(screen) }) null else items.lastOrNull { cardOnScreen(it).contains(screen) }

    private fun sectionAt(screen: Point2D): Section? {
        headerAreas.lastOrNull { it.first.contains(screen) }?.let { return it.second }
        val point = toDocument(screen)
        return sections.firstOrNull { it.bounds.contains(point) }
    }

    /** The body point under [screen] in its view's pixels, with its section. */
    private fun bodyPoint(screen: Point2D): Pair<Section, Point>? {
        if (headerAreas.any { it.first.contains(screen) }) return null
        val point = toDocument(screen)
        val section = sections.firstOrNull { it.bounds.contains(point) } ?: return null
        val x = (point.x - section.bounds.x - SECTION_BORDER).toInt()
        val y = (point.y - section.bodyTop).toInt()
        if (y < 0 || y >= section.body.height || x < 0 || x >= section.body.width) return null
        return section to Point(x, y)
    }

    private fun locationAt(screen: Point): ReviewCodeLocation? {
        val (section, point) = bodyPoint(screen) ?: return null
        return when (val body = section.body) {
            is SourceTextView -> body.locator?.invoke(point)
            is PatchView -> body.locator?.invoke(point)
            else -> null
        }
    }

    protected fun <T> sectionBodyAt(
        screen: Point,
        hit: (JComponent, Point) -> T?,
    ): T? = bodyPoint(screen)?.let { (section, point) -> hit(section.body, point) }

    protected open fun showBodyPopup(event: MouseEvent): Boolean = false

    /** The entry menu of the rail card [key], or of the file `file:<path>`, as a right click would show it. */
    internal fun entryMenu(key: String): javax.swing.JPopupMenu? {
        val target =
            items.firstOrNull { it.key == key && !it.placeholder }?.let { EntryTarget.OfItem(it) }
                ?: sections.firstOrNull { "file:${it.file.path}" == key }?.let { EntryTarget.OfFile(it.file) }
                ?: return null
        val stub = JPanel()
        installEntryMenu(stub, target, null)
        return stub.componentPopupMenu
    }

    /** The rail card, part of a file or file under [point] whose entry menu a click there shows; null over nothing. */
    private fun entryTargetAt(point: Point): EntryTarget? {
        val item = itemAt(point)?.takeUnless { it.placeholder }
        if (item != null) return EntryTarget.OfItem(item)
        val section = sectionAt(point) ?: return null
        val part = bodyPoint(point)?.takeIf { it.first === section }?.let { (laid, at) -> partAt(laid.file, laid.body, at) }
        return if (part != null) EntryTarget.OfPart(part) else EntryTarget.OfFile(section.file)
    }

    /** What the keyboard's menu and Context picker act on: [code] under the pointer, else the [entry] card, part or file; at [bounds] on screen. */
    private class KeyTarget(
        val code: ReviewCodeLocation?,
        val entry: EntryTarget?,
        val bounds: Rectangle,
    )

    /** Where the pointer last was over the document; the keyboard acts there until it leaves, then on the active card. */
    private var pointer: Point? = null

    private fun keyTarget(): KeyTarget? {
        val view = Rectangle(0, 0, width, height)
        pointer?.takeIf { view.contains(it) }?.let { point ->
            val here = Rectangle(point.x, point.y, 0, 0)
            if (project != null) locationAt(point)?.let { return KeyTarget(it, null, here) }
            entryTargetAt(point)?.let { entry -> return KeyTarget(null, entry, entryBounds(entry) ?: here) }
        }
        val item =
            activeItem?.takeUnless { it.placeholder }
                ?: items.firstOrNull { !it.placeholder && cardOnScreen(it).intersects(view) }
        val entry =
            item?.let { EntryTarget.OfItem(it) }
                ?: sections.firstOrNull { toScreen(it.bounds).intersects(view) }?.let { EntryTarget.OfFile(it.file) }
                ?: return null
        return entryBounds(entry)?.let { KeyTarget(null, entry, it) }
    }

    /** The on-screen bounds of the card or file [entry] stands for, clipped to the view. */
    private fun entryBounds(entry: EntryTarget): Rectangle? {
        val bounds =
            when (entry) {
                is EntryTarget.OfItem -> cardOnScreen(entry.item)
                is EntryTarget.OfFile -> sections.firstOrNull { it.file === entry.file }?.let { toScreen(it.bounds) }
                is EntryTarget.OfPart -> sections.firstOrNull { it.file.path == entry.part.file.path }?.let { toScreen(it.bounds) }
            } ?: return null
        return bounds.bounds.intersection(Rectangle(0, 0, width, height)).takeIf { !it.isEmpty }
    }

    private fun showKeyMenu(
        target: KeyTarget,
        at: RelativePoint,
    ) {
        val point = at.getPoint(this)
        val code = target.code
        if (code != null) {
            project?.let { ReviewCodeNavigation.showMenu(it, code, this, point) }
            return
        }
        val popup = entryPopup(target.entry ?: return, at) ?: return
        popup.show(this, point.x, point.y)
    }

    private fun pickKeyTarget(
        target: KeyTarget,
        at: RelativePoint,
    ) {
        val code = target.code
        if (code != null) {
            project?.let { ReviewCodeNavigation.pick(it, code, this, at.getPoint(this)) }
            return
        }
        entryPopup(target.entry ?: return, at)?.pickContext(this, at)
    }

    /** The entry menu of [target] with its Context picker anchored at [at], as a right click there would show it. */
    private fun entryPopup(
        target: EntryTarget,
        at: RelativePoint,
    ): javax.swing.JPopupMenu? {
        val stub = JPanel()
        installEntryMenu(stub, target, at)
        return stub.componentPopupMenu?.takeIf { it.componentCount > 0 }
    }

    private fun menuOpen(): Boolean = MenuSelectionManager.defaultManager().selectedPath.isNotEmpty()

    private fun menu(e: MouseEvent) {
        if (!e.isPopupTrigger) return
        if (showBodyPopup(e)) {
            e.consume()
            return
        }
        // Code shows its own navigation menu.
        if (project != null && locationAt(e.point) != null) return
        val target = entryTargetAt(e.point) ?: return
        val stub = JPanel()
        installEntryMenu(stub, target, RelativePoint(this, e.point))
        val popup = stub.componentPopupMenu ?: return
        popup.show(this, e.x, e.y)
        e.consume()
    }

    override fun hover(
        document: Point2D.Double?,
        screen: Point?,
    ) {
        if (screen != null) pointer = screen
        if (document == null || screen == null) {
            if (menuOpen()) return
            // Moving onto the margin note leaves the canvas but keeps what it shows.
            if (pointerOver(note?.component)) {
                cancelPendingHover()
                return
            }
            if (keepHoverOnExit()) return
            clearHover()
            return
        }
        val item = itemAt(screen)?.takeUnless { it.placeholder }
        val section = if (item == null) sectionAt(screen) else null
        val header = section != null && headerAreas.any { it.first.contains(screen) }
        val lines = section?.let { bodyPoint(screen) }?.takeIf { it.first === section }
        val part = lines?.let { (laid, point) -> partAt(laid.file, laid.body, point) }
        cursor =
            if (hitAt(screen) != null || item != null || part != null) {
                Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
            } else {
                Cursor.getDefaultCursor()
            }
        val view = lines?.first?.body as? SourceTextView
        if (view !== hoveredLines) hoveredLines?.hover(null)
        hoveredLines = view
        view?.hover(view.lineAt(lines.second.y))
        val file = section?.index?.takeIf { !delayHoverPreview || !fileNoteFromHeaderOnly || header || part != null }
        updateHover(Hover(item, file, part, header))
    }

    /** Previews [part] in [sectionIndex] when the pointer enters an overlay control belonging to it. */
    protected fun hoverPart(
        sectionIndex: Int,
        part: DocumentPart,
    ) = hoverOverlay(sectionIndex, part, header = false)

    /** Previews section [sectionIndex]'s file when the pointer enters an overlay control in its header. */
    protected fun hoverFileHeader(sectionIndex: Int) = hoverOverlay(sectionIndex, part = null, header = true)

    private fun hoverOverlay(
        sectionIndex: Int,
        part: DocumentPart?,
        header: Boolean,
    ) {
        hoveredLines?.hover(null)
        hoveredLines = null
        updateHover(Hover(file = sectionIndex, part = part, header = header))
    }

    /** Clears hover when the pointer leaves an overlay control without moving onto the canvas or note. */
    protected fun clearOverlayHover() {
        if (pointerOver(note?.component)) {
            cancelPendingHover()
        } else if (!pointerOver(this)) {
            clearHover()
        }
    }

    private fun clearHover() {
        hoveredLines?.hover(null)
        hoveredLines = null
        updateHover(noHover)
    }

    private fun updateHover(next: Hover) {
        if (disposed) return
        if (!delayHoverPreview) {
            applyHover(next)
            return
        }
        // Repeated motion on the same sentence should not postpone its preview.
        if (next == pendingHover) return
        cancelPendingHover()
        if (next == hovered) return
        pendingHover = next
        hoverTimer.initialDelay = if (next == noHover) PREVIEW_LEAVE_MS else PREVIEW_HOVER_MS
        hoverTimer.start()
    }

    private fun applyPendingHover() {
        val next = pendingHover ?: return
        cancelPendingHover()
        if (!pointerOver(note?.component)) applyHover(next)
    }

    @TestOnly
    internal fun finishHoverDelay() = applyPendingHover()

    private fun cancelPendingHover() {
        hoverTimer.stop()
        pendingHover = null
    }

    private fun applyHover(next: Hover) {
        if (hovered == next) return
        hovered = next
        applyActive()
    }

    private fun resetHoverForPin() {
        if (!delayHoverPreview) return
        cancelPendingHover()
        hovered = noHover
    }

    protected fun pointerOver(component: Component?): Boolean =
        component != null &&
            component.isShowing &&
            runCatching { ((component as? Container)?.getMousePosition(true) ?: component.mousePosition) != null }.getOrDefault(false)

    override fun click(
        document: Point2D.Double,
        screen: Point,
    ) {
        hitAt(screen)?.let { hit ->
            hit.action?.invoke()
            return
        }
        itemAt(screen)?.let { item ->
            if (item.placeholder) return
            resetHoverForPin()
            select(item)
            pinnedRail = item
            pinnedFile = null
            pinnedPart = null
            applyActive()
            notifyChanged()
            focusOn(itemBounds(item), screen)
            return
        }
        val section = sectionAt(screen)
        val header = section != null && headerAreas.any { it.first.contains(screen) }
        val lines = if (section == null || header) null else bodyPoint(screen)?.takeIf { it.first === section }
        val part = lines?.let { (laid, point) -> partAt(laid.file, laid.body, point) }
        if (part != null) {
            // A part pins its note where the reader is; the camera stays.
            pinPart(part)
            return
        }
        resetHoverForPin()
        pinnedRail = null
        pinnedPart = null
        pinnedFile = section?.index?.takeIf { header || !fileNoteFromHeaderOnly }
        applyActive()
        notifyChanged()
        if (section == null) return
        if (header) {
            focusOn(section.bounds, screen)
        } else if (camera.zoom < DeepTopicsZoom.FOCUS - ZOOM_EPSILON) {
            // Zoom into what was clicked, not to the top of a long file.
            val band = scaled(FOCUS_BAND)
            val top =
                (document.y - band / 2.0).toInt().coerceIn(
                    section.bounds.y,
                    maxOf(
                        section.bounds.y,
                        section.bounds.y + section.bounds.height - band,
                    ),
                )
            focusOn(Rectangle(section.bounds.x, top, section.bounds.width, minOf(band, section.bounds.height)), screen)
        }
    }

    /** Brings file [index] into view at a readable zoom and shows its note. */
    fun focusFile(index: Int) {
        val section = sections.getOrNull(index) ?: return
        resetHoverForPin()
        pinnedFile = index
        pinnedRail = null
        pinnedPart = null
        applyActive()
        focusOn(section.bounds, null)
    }

    /** Brings the rail card with [key] and its files into view at a readable zoom and shows its note. */
    fun focusItem(key: String) {
        val item = items.firstOrNull { it.key == key } ?: return
        resetHoverForPin()
        pinnedRail = item
        pinnedFile = null
        pinnedPart = null
        applyActive()
        focusOn(itemBounds(item), null)
    }

    /** Focuses the file (`file:<path>`) or rail card a search [target] names, once the view has a size; false if none. */
    fun reveal(target: String): Boolean {
        val index = sections.indexOfFirst { "file:${it.file.path}" == target }
        val item = if (index < 0) revealItem(target) ?: return false else null
        whenSized { if (item != null) focusItem(item.key) else focusFile(index) }
        return true
    }

    private fun whenSized(action: () -> Unit) {
        if (width > 0 && height > 0) {
            action()
            return
        }
        addComponentListener(
            object : ComponentAdapter() {
                override fun componentResized(e: ComponentEvent) {
                    if (width <= 0 || height <= 0) return
                    removeComponentListener(this)
                    action()
                }
            },
        )
    }

    override fun getToolTipText(event: MouseEvent): String? {
        hitAt(event.point)?.let { return it.tooltip }
        headerAreas.lastOrNull { it.first.contains(event.point) }?.let { return it.second.file.path }
        return itemAt(event.point)?.tooltip
    }

    // State

    /**
     * The hovered rail card, else the clicked one, the hovered source line's, or the selected one, outlines its card and its
     * files; the hovered or clicked card, else part, else file, shows its summary in the margin.
     */
    private fun applyActive() {
        val active =
            hovered.rail ?: pinnedRail ?: sourceItem ?: items.firstOrNull { !it.placeholder && isSelected(it) }
        activeItem = active
        activeRange = active?.let { it.first..shownLast(it) } ?: selectedFiles()
        activeChanged(active)
        val part = (noteTarget() as? EntryTarget.OfPart)?.part
        if (part != shownPart) {
            shownPart = part
            partChanged(part)
        }
        placeNote()
        repaint()
    }

    private fun isActive(item: RailItem) = item == activeItem || (hovered.rail == null && item.key in sourceCards)

    private fun noteTarget(): EntryTarget? {
        fun item(item: RailItem?) = item?.takeUnless { it.placeholder }?.let { EntryTarget.OfItem(it) }

        fun file(index: Int?) =
            index
                ?.let(sections::getOrNull)
                ?.file
                ?.takeIf(::hasFileNote)
                ?.let { EntryTarget.OfFile(it) }
        val hoveredSection = hovered.file?.takeIf { !fileNoteFromHeaderOnly || hovered.header }
        if (previewOverridesPin) {
            return item(hovered.rail)
                ?: hovered.part?.let { EntryTarget.OfPart(it) }
                ?: file(hoveredSection)
                ?: item(pinnedRail)
                ?: pinnedPart?.let { EntryTarget.OfPart(it) }
                ?: file(pinnedFile)
                ?: item(sourceItem)
        }
        item(hovered.rail ?: pinnedRail ?: sourceItem)?.let { return it }
        (hovered.part ?: pinnedPart)?.let { return EntryTarget.OfPart(it) }
        return file(hoveredSection ?: pinnedFile)
    }

    /** Builds the note for what is active at the current scale, and keeps it beside its files and in view. */
    private fun placeNote() {
        val target = noteTarget()
        if (target == null || sections.isEmpty()) {
            removeNote()
            return
        }
        val scale = (cardScale(camera.zoom) * NOTE_SCALE_STEPS).roundToInt() / NOTE_SCALE_STEPS.toDouble()
        val key =
            when (target) {
                is EntryTarget.OfItem -> "card-summary:${target.item.key}"
                is EntryTarget.OfFile -> "summary:${target.file.path}"
                is EntryTarget.OfPart -> "part:${target.part.key}"
            }
        val shown = note?.takeIf { it.key == key && it.scale == scale } ?: buildNote(target, key, scale)
        val component = shown.component
        val (spanTop, spanBottom) = noteSpan(shown.target)
        val left = screenX(pad.toDouble())
        val width = (screenX((pad + summaryWidth).toDouble()) - left).roundToInt().coerceAtLeast(1)
        val anchor =
            NoteAnchor(
                left.roundToInt(),
                width,
                screenY(spanTop.toDouble()),
                screenY(spanBottom.toDouble()),
                part = target is EntryTarget.OfPart,
            )
        component.bounds = noteBounds(component, anchor)
        component.validate()
        repaint()
    }

    /** Places the margin note again, such as after it asked for another width. */
    protected fun relayoutNote() = placeNote()

    /**
     * Screen bounds of the margin note [component] for [anchor]. By default it fills its column: a part's note stands
     * beside its part, kept inside the view, and other notes stick to the top of the view while their files continue,
     * then leave with them.
     */
    protected open fun noteBounds(
        component: JComponent,
        anchor: NoteAnchor,
    ): Rectangle {
        if (component.width != anchor.columnWidth) {
            component.setSize(anchor.columnWidth, Int.MAX_VALUE / 2)
            component.validate()
        }
        val noteHeight = component.preferredSize.height
        val y =
            if (anchor.part) {
                anchor.top
                    .coerceAtMost((height - noteHeight).toDouble())
                    .coerceAtLeast(0.0)
                    .roundToInt()
            } else {
                stickyNoteY(anchor.top, anchor.bottom, noteHeight).roundToInt()
            }
        return Rectangle(anchor.columnLeft, y, anchor.columnWidth, noteHeight)
    }

    /** Called once the margin note [component] has left the view, so a subclass can release what it built for it. */
    protected open fun noteRemoved(component: JComponent) {}

    private fun buildNote(
        target: EntryTarget,
        key: String,
        scale: Double,
    ): Note {
        removeNote()
        val width = (summaryWidth * scale).roundToInt()
        noteScale = scale
        val component =
            try {
                when (target) {
                    is EntryTarget.OfItem -> cardNote(target.item, width)
                    is EntryTarget.OfFile -> fileNote(target.file, width)
                    is EntryTarget.OfPart -> partNote(target.part, width)
                }
            } finally {
                noteScale = 1.0
            }
        component.name = key
        component.isOpaque = true
        markResult(component, noteIdentity(target).first)
        installEntryMenu(component, target, null)
        installNoteHover(component)
        val note = Note(key, scale, component, target)
        this.note = note
        add(component)
        return note
    }

    private fun noteIdentity(target: EntryTarget): Pair<String, IntRange> =
        when (target) {
            is EntryTarget.OfItem -> target.item.key to (target.item.first..shownLast(target.item))
            is EntryTarget.OfFile -> "file:${target.file.path}" to sections.indexOfFirst { it.file === target.file }.let { it..it }
            is EntryTarget.OfPart ->
                "file:${target.part.file.path}" to
                    sections.indexOfFirst { it.file.path == target.part.file.path }.coerceAtLeast(0).let { it..it }
        }

    /** What [target]'s note stands beside, in document pixels, as the sections are laid out now. */
    private fun noteSpan(target: EntryTarget): Pair<Int, Int> {
        val range = noteIdentity(target).second
        val section = sections.getOrNull(range.first) ?: return 0 to 0
        (target as? EntryTarget.OfItem)?.let { itemSpan(it.item) }?.let { return it }
        val top = (target as? EntryTarget.OfPart)?.let { partTop(it.part) }?.let { section.bodyTop + it } ?: section.bounds.y
        return top to (sections.getOrNull(range.last) ?: section).bounds.let { it.y + it.height }
    }

    private fun removeNote() {
        val shown = note ?: return
        note = null
        remove(shown.component)
        noteRemoved(shown.component)
        repaint()
    }

    /** A note holds its preview while the pointer is over it, including over its child controls. */
    protected fun installNoteHover(component: Component) {
        // Native viewers can be reused in the next note.
        component.removeMouseListener(noteHoverListener)
        component.addMouseListener(noteHoverListener)
        if (component is Container) component.components.forEach(::installNoteHover)
    }

    // Painting

    override fun paintDocument(
        g: Graphics2D,
        visible: Rectangle2D,
        zoom: Double,
    ) {
        hits.clear()
        headerAreas.clear()
        UISettings.setupAntialiasing(g)
        val simplified = (sections.firstOrNull()?.body?.let(::rowHeight) ?: 0) * zoom < JBUI.scale(MIN_READABLE_ROW)
        for (section in sections) {
            val bounds = section.bounds
            if (bounds.height <= 0 || bounds.y > visible.maxY || bounds.y + bounds.height < visible.y) continue
            val alpha = sectionAlpha(section.index).coerceIn(0.0, 1.0)
            if (alpha <= 0.0) continue
            val g = g.create() as Graphics2D
            if (alpha < 1.0) {
                g.composite =
                    java.awt.AlphaComposite.SrcOver
                        .derive(alpha.toFloat())
            }
            g.color = UIUtil.getListBackground()
            g.fill(bounds)
            val body = section.body
            val code = g.create() as Graphics2D
            try {
                code.translate(bounds.x + SECTION_BORDER, section.bodyTop)
                // A folding section shows only as much of its body as it still takes room for.
                code.clip(Rectangle(0, 0, body.width, minOf(body.height, bounds.y + bounds.height - section.bodyTop).coerceAtLeast(0)))
                when (body) {
                    is SourceTextView -> {
                        body.simplified = simplified
                        body.paintTo(code)
                    }
                    is PatchView -> {
                        body.simplified = simplified
                        body.paintTo(code)
                    }
                    else -> body.paint(code)
                }
            } finally {
                code.dispose()
            }
            section.footer?.takeIf { it.bounds.y + it.bounds.height <= bounds.y + bounds.height }?.let { paintLink(g, it) }
            val active = section.index in (activeRange ?: IntRange.EMPTY)
            val stroke = (if (active) 2.0 else 1.0) / zoom
            g.color = if (active) JBUI.CurrentTheme.Focus.focusColor() else JBColor.border()
            g.stroke = BasicStroke(stroke.toFloat())
            g.draw(
                Rectangle2D.Double(
                    bounds.x + stroke / 2,
                    bounds.y + stroke / 2,
                    bounds.width - stroke,
                    bounds.height - stroke,
                ),
            )
            g.dispose()
        }
        more?.let { paintLink(g, it) }
    }

    private fun rowHeight(body: JComponent): Int =
        when (body) {
            is SourceTextView -> body.rowHeight
            is PatchView -> body.rowHeight
            else -> Int.MAX_VALUE / 4
        }

    private fun paintLink(
        g: Graphics2D,
        link: DocumentLink,
    ) {
        val metrics = g.getFontMetrics(smallFont)
        val baseline = link.bounds.y + (link.bounds.height + metrics.ascent - metrics.descent) / 2
        g.font = smallFont
        g.color = help
        g.drawString(link.prefix, docLeft + scaled(8), baseline)
        g.color = JBUI.CurrentTheme.Link.Foreground.ENABLED
        g.drawString(link.label, link.bounds.x, baseline)
        hits += Hit(link.label, toScreen(link.bounds), link.tooltip ?: link.label, link.action)
    }

    override fun paintScreen(g: Graphics2D) {
        UISettings.setupAntialiasing(g)
        emptyText?.let { message ->
            g.font = JBFont.label()
            g.color = help
            g.drawString(message, pad, pad + g.fontMetrics.ascent)
            return
        }
        val zoom = camera.zoom
        for (item in items) {
            val bounds = cardOnScreen(item)
            if (bounds.height < 1.0 || bounds.y > height || bounds.maxY < 0 || bounds.x > width || bounds.maxX < 0) continue
            paintCard(g, item, bounds, zoom)
        }
        for (section in sections) {
            val alpha = sectionAlpha(section.index).coerceIn(0.0, 1.0)
            if (alpha <= 0.0) continue
            if (alpha >= 1.0) {
                paintHeader(g, section, zoom)
                continue
            }
            val layer = g.create() as Graphics2D
            try {
                layer.composite =
                    java.awt.AlphaComposite.SrcOver
                        .derive(alpha.toFloat())
                paintHeader(layer, section, zoom)
            } finally {
                layer.dispose()
            }
        }
    }

    /** A line of a rail card: text in a font and color, with an icon before it, or a row of links. */
    private class CardLine(
        val text: String,
        val font: Font,
        val color: Color,
        val icon: Icon? = null,
        val links: List<Hit> = emptyList(),
        val tooltip: String? = null,
        val title: Boolean = false,
    )

    private fun paintCard(
        g: Graphics2D,
        item: RailItem,
        bounds: Rectangle2D.Double,
        zoom: Double,
    ) {
        val r =
            Rectangle(bounds.x.roundToInt(), bounds.y.roundToInt(), bounds.width.roundToInt(), bounds.height.roundToInt().coerceAtLeast(1))
        g.color =
            resultColor(item.key)
                ?: if (!item.placeholder && isSelected(item)) UIUtil.getListSelectionBackground(false) else UIUtil.getListBackground()
        g.fill(r)
        val scale = railScale(zoom)
        val accent = (JBUI.scale(RAIL_ACCENT) * scale).roundToInt().coerceAtLeast(1)
        g.color = item.family?.let(::accent) ?: JBColor.border()
        g.fillRect(r.x, r.y, accent, r.height)
        g.color = if (isActive(item)) JBUI.CurrentTheme.Focus.focusColor() else JBColor.border()
        g.drawRect(r.x, r.y, r.width - 1, r.height - 1)
        val textScale = cardScale(zoom)
        val inset = (JBUI.scale(6) * scale).roundToInt()
        val left = r.x + accent + (JBUI.scale(8) * scale).roundToInt()
        val right = r.x + r.width - inset
        val titleFont = cardTitleFont(item, textScale)
        val small = smallFont.deriveFont((smallFont.size2D * textScale).toFloat())
        val lines = mutableListOf<CardLine>()
        val icon = item.icon
        val titleLeft = left + if (icon != null) icon.iconWidth + (JBUI.scale(4) * scale).roundToInt() else 0
        wrap(item.title, g.getFontMetrics(titleFont), right - titleLeft).forEachIndexed { index, line ->
            lines +=
                CardLine(
                    line,
                    titleFont,
                    if (item.placeholder) help else UIUtil.getLabelForeground(),
                    icon.takeIf { index == 0 },
                    title = true,
                )
        }
        val overview = overviewTitles && zoom < OVERVIEW_ZOOM - ZOOM_EPSILON
        if (!overview) {
            lines +=
                CardLine(listOfNotNull(itemCount(item), item.levelLabel).joinToString(" · "), small, help)
        }
        if (!overview) {
            resultBadge(item.key)?.let { (badge, tooltip) ->
                lines +=
                    CardLine(badge, small, TraceStyle.MATCH_TEXT, tooltip = tooltip)
            }
        }
        val links =
            listOfNotNull(
                directoryDiffAction(item)?.let { Hit("View diff", Rectangle2D.Double(), "View the diff of these files", it) },
                itemChatAction(item)?.let { (tooltip, action) -> Hit("Chat", Rectangle2D.Double(), tooltip, action) },
            )
        if (links.isNotEmpty() && !item.placeholder && !overview) lines += CardLine("", small, help, links = links)
        val heights = lines.map { g.getFontMetrics(it.font).height }
        val bottom = r.y + r.height - inset
        val block = heights.sum()
        // The heading sticks to the top of the view while its card is in view.
        var y = (r.y + inset).coerceAtLeast(0).coerceAtMost(maxOf(r.y + inset, bottom - block))
        val clip = g.clip
        g.clipRect(r.x + 1, r.y + 1, r.width - 2, r.height - 2)
        for ((index, line) in lines.withIndex()) {
            val lineHeight = heights[index]
            // A card too short for its title still shows the title's first line.
            if (y + lineHeight > bottom && !(overviewTitles && index == 0 && line.title)) break
            val metrics = g.getFontMetrics(line.font)
            val baseline = y + metrics.ascent
            line.icon?.paintIcon(this, g, left, y + (lineHeight - line.icon.iconHeight) / 2)
            g.font = line.font
            if (line.links.isEmpty()) {
                g.color = line.color
                g.drawString(line.text, if (line.title) titleLeft else left, baseline)
                if (line.tooltip != null) {
                    hits +=
                        Hit(
                            line.text,
                            Rectangle2D.Double(
                                left.toDouble(),
                                y.toDouble(),
                                metrics.stringWidth(line.text).toDouble(),
                                lineHeight.toDouble(),
                            ),
                            line.tooltip,
                            null,
                        )
                }
            } else {
                var x = left
                for (link in line.links) {
                    val linkWidth = metrics.stringWidth(link.label)
                    g.color = if (link.action != null) JBUI.CurrentTheme.Link.Foreground.ENABLED else help
                    g.drawString(link.label, x, baseline)
                    hits +=
                        Hit(
                            link.label,
                            Rectangle2D.Double(x.toDouble(), y.toDouble(), linkWidth.toDouble(), lineHeight.toDouble()),
                            link.tooltip,
                            link.action,
                        )
                    x += linkWidth + (JBUI.scale(8) * scale).roundToInt()
                }
            }
            y += lineHeight
        }
        g.clip = clip
    }

    /** [text] broken at spaces into lines no wider than [width]; a word longer than that keeps its own line. */
    private fun wrap(
        text: String,
        metrics: FontMetrics,
        width: Int,
    ): List<String> = wrapWords(text, width, metrics::stringWidth)

    protected fun sectionHeaderBottom(index: Int): Double? = headerArea(sections[index].bounds, camera.zoom)?.maxY

    protected fun sectionHeaderArea(index: Int): Rectangle2D.Double? = sections.getOrNull(index)?.let { headerArea(it.bounds, camera.zoom) }

    protected val sectionHeaderHeight: Int get() = headerHeight

    private fun headerArea(
        bounds: Rectangle,
        zoom: Double,
    ): Rectangle2D.Double? {
        val screen = toScreen(bounds)
        if (screen.y > height || screen.maxY < 0) return null
        // A header never covers more than its own section.
        val scale = minOf(headerScale(zoom), screen.height / headerHeight)
        val headerPixels = headerHeight * scale
        if (headerPixels < JBUI.scale(MIN_HEADER)) return null
        val top = screen.y.coerceAtLeast(0.0).coerceAtMost(screen.maxY - headerPixels)
        return Rectangle2D.Double(screen.x, top, screen.width, headerPixels)
    }

    private fun paintHeader(
        g: Graphics2D,
        section: Section,
        zoom: Double,
    ) {
        val area = headerArea(section.bounds, zoom) ?: return
        val scale = area.height / headerHeight
        headerAreas += area to section
        val file = section.file
        val clip = g.clip
        g.clip(area)
        g.color = resultColor("file:${file.path}") ?: UIUtil.getPanelBackground()
        g.fill(area)
        g.color = JBColor.border()
        g.draw(Rectangle2D.Double(area.x, area.y, area.width - 1, area.height - 1))
        val inset = JBUI.scale(8) * scale
        val centerY = area.y + area.height / 2
        val small = smallFont.deriveFont((smallFont.size2D * scale).toFloat())
        val smallMetrics = g.getFontMetrics(small)
        val baseline = (centerY + (smallMetrics.ascent - smallMetrics.descent) / 2.0).toFloat()
        // Actions sit at the right edge, the path fills the rest.
        var right = area.maxX - inset
        g.font = small

        fun action(
            label: String,
            tooltip: String,
            enabled: Boolean,
            run: () -> Unit,
        ) {
            val textWidth = smallMetrics.stringWidth(label)
            val x = right - textWidth
            g.color = if (enabled) JBUI.CurrentTheme.Link.Foreground.ENABLED else help
            g.drawString(label, x.toFloat(), baseline)
            hits += Hit(label, Rectangle2D.Double(x, area.y, textWidth.toDouble(), area.height), tooltip, run.takeIf { enabled })
            right = x - inset
        }
        headerChat(file)?.let { chat ->
            // The rightmost control, so it lines up with the chat buttons of the file's sentences below.
            val side = (JBUI.scale(HEADER_CHAT) * minOf(scale, 1.25)).coerceAtMost(area.height)
            val x = right - side
            val y = centerY - side / 2
            if (chat.open) {
                g.color =
                    com.intellij.ui.ColorUtil
                        .withAlpha(JBUI.CurrentTheme.Link.Foreground.ENABLED, 0.18)
                val arc = JBUI.scale(6) * scale
                g.fill(
                    java.awt.geom.RoundRectangle2D
                        .Double(x, y, side, side, arc, arc),
                )
            }
            val icon = AllIcons.Toolwindows.ToolWindowMessages
            val iconScale = side * 0.72 / icon.iconWidth
            val inner = g.create() as Graphics2D
            try {
                inner.translate(x + (side - icon.iconWidth * iconScale) / 2, y + (side - icon.iconHeight * iconScale) / 2)
                inner.scale(iconScale, iconScale)
                icon.paintIcon(this, inner, 0, 0)
            } finally {
                inner.dispose()
            }
            if ((chat.talked || chat.busy) && !chat.open) {
                val dot = maxOf(side * 0.32, 3.0)
                g.color = if (chat.busy) JBUI.CurrentTheme.Focus.focusColor() else JBUI.CurrentTheme.Link.Foreground.ENABLED
                g.fill(
                    java.awt.geom.Ellipse2D
                        .Double(x + side - dot, y, dot, dot),
                )
            }
            hits += Hit("Chat", Rectangle2D.Double(x, area.y, side, area.height), chat.tooltip, chat.action)
            right = x - inset
        }
        val show = showFileAction(file)
        val showLabel = vocabulary.showOnCanvas
        if (show != null && showLabel != null) {
            val icon = vocabulary.showOnCanvasIcon
            val x = right - icon.iconWidth
            icon.paintIcon(this, g, x.roundToInt(), (centerY - icon.iconHeight / 2.0).roundToInt())
            hits += Hit(showLabel, Rectangle2D.Double(x, area.y, icon.iconWidth.toDouble(), area.height), showLabel, show)
            right = x - inset
        }
        wholeFileAction(file)?.let { action("Open file", "Open the whole file", true, it) }
        resultBadge("file:${file.path}")?.let { (badge, tooltip) ->
            val textWidth = smallMetrics.stringWidth(badge)
            val x = right - textWidth
            g.color = TraceStyle.MATCH_TEXT
            g.drawString(badge, x.toFloat(), baseline)
            hits += Hit(badge, Rectangle2D.Double(x, area.y, textWidth.toDouble(), area.height), tooltip, null)
            right = x - inset
        }
        val icon = headerIcon(file)
        val leading = area.x + inset + headerLeadingInset(file, scale)
        val titleX = leading + (icon?.let { it.iconWidth + JBUI.scale(6) * scale } ?: 0.0)
        val titleFont = headerFont.deriveFont((headerFont.size2D * scale).toFloat())
        val titleMetrics = g.getFontMetrics(titleFont)
        val title = headerTitle(file)
        val titleWidth = titleMetrics.stringWidth(title).toDouble()

        val tabs = headerTabs(file)
        if (tabs.isNotEmpty()) {
            val bold = small.deriveFont(Font.BOLD)
            val boldMetrics = g.getFontMetrics(bold)
            val tabPad = JBUI.scale(5) * scale
            val tabGap = JBUI.scale(4) * scale
            // Reserve the same space for either selection so switching tabs cannot hide the strip.
            val tabWidths = tabs.map { maxOf(boldMetrics.stringWidth(it.label), smallMetrics.stringWidth(it.label)) + 2 * tabPad }
            val stripWidth = tabWidths.sum() + (tabs.size - 1) * tabGap
            if (titleX + titleWidth + inset + stripWidth <= right) {
                val barHeight = maxOf((JBUI.scale(2) * scale).roundToInt(), 1).toDouble()
                for (i in tabs.indices.reversed()) {
                    val tab = tabs[i]
                    val tabWidth = tabWidths[i]
                    val tabX = right - tabWidth
                    g.font = if (tab.selected) bold else small
                    g.color = if (tab.selected) UIUtil.getLabelForeground() else help
                    g.drawString(tab.label, (tabX + tabPad).toFloat(), baseline)
                    if (tab.selected) {
                        g.color = JBUI.CurrentTheme.Focus.focusColor()
                        g.fill(Rectangle2D.Double(tabX, area.maxY - barHeight, tabWidth, barHeight))
                    }
                    hits += Hit(tab.label, Rectangle2D.Double(tabX, area.y, tabWidth, area.height), tab.tooltip, tab.action)
                    right = tabX - if (i > 0) tabGap else inset
                }
            }
        }
        val titleArea = Rectangle2D.Double(area.x, area.y, (right - area.x).coerceAtLeast(0.0), area.height)
        g.clip(titleArea)
        icon?.paintIcon(this, g, leading.roundToInt(), (centerY - icon.iconHeight / 2.0).roundToInt())
        val titleBaseline = (centerY + (titleMetrics.ascent - titleMetrics.descent) / 2.0).toFloat()
        g.font = titleFont
        g.color = JBUI.CurrentTheme.Link.Foreground.ENABLED
        g.drawString(title, titleX.toFloat(), titleBaseline)
        hits +=
            Hit(
                title,
                Rectangle2D.Double(titleX, area.y, titleWidth, area.height).createIntersection(titleArea),
                vocabulary.openTooltip(file.path),
            ) { openFile(file) }
        val detailsX = titleX + titleWidth + JBUI.scale(6) * scale
        g.font = small
        g.color = help
        g.drawString(headerDetails(file), detailsX.toFloat(), baseline)
        g.clip = clip
    }

    companion object {
        const val SUMMARY_WIDTH = 418
        const val MIN_DOC_WIDTH = 360
        const val DOC_WIDTH = 1240
        const val COLUMN_GAP = 16
        const val SECTION_GAP = 12
        const val RAIL_CARD_WIDTH = 240
        const val RAIL_GAP = 6
        const val RAIL_ACCENT = 4
        const val SECTION_BORDER = 1
        const val NOTE_INSET = 10

        /** A header's chat icon button, at 100%. */
        private const val HEADER_CHAT = 20
        private const val PAD = 12
        private const val EMPTY_WIDTH = 320
        private const val PREVIEW_HOVER_MS = 200
        private const val PREVIEW_LEAVE_MS = 320

        /** Files wider than this many pixels are cut at the right edge rather than widening the whole document. */
        private const val MAX_DOC_WIDTH = 4000

        /** Clicking zoomed-out code zooms in on this many pixels around the click. */
        private const val FOCUS_BAND = 160

        /** Headers shrink with the document only down to this scale, so they stay readable in an overview. */
        private const val HEADER_MIN_SCALE = 0.85

        /** Headers smaller than this many pixels are left out. */
        private const val MIN_HEADER = 8

        /** Below this many screen pixels per line, code is drawn as bars instead of unreadable text. */
        private const val MIN_READABLE_ROW = 6

        /** Notes are rebuilt when their scale changes by this fraction (1 / steps) or more. */
        private const val NOTE_SCALE_STEPS = 20
        private const val ZOOM_EPSILON = 1e-6

        /** Below this zoom, cards that [overviewTitles] show only their title. */
        private const val OVERVIEW_ZOOM = 0.5

        /** Cards fit their whole title down to this zoom, the farthest out the camera goes. */
        private const val OVERVIEW_TITLE_ZOOM = DeepTopicsZoom.MIN

        /** Card geometry and typography must grow together, including during zoom out. */
        internal fun cardScale(zoom: Double) = maxOf(zoom, 1.25 - 0.25 * zoom)

        /** The width of a document at 100% with [depth] rail levels, for hosts sizing a card around it. */
        fun defaultWidth(depth: Int): Int {
            val levels = maxOf(depth, 1)
            return JBUI.scale(SUMMARY_WIDTH + DOC_WIDTH + 2 * COLUMN_GAP + 2 * PAD) +
                levels * JBUI.scale(RAIL_CARD_WIDTH) + (levels - 1) * JBUI.scale(RAIL_GAP)
        }

        /** One hue per top-level branch, so a subsystem reads as one family down the rail. */
        private val ACCENTS =
            listOf(
                JBColor(0x4C7DD9, 0x5F8FE6),
                JBColor(0x2E9E6B, 0x4DB383),
                JBColor(0xD9822B, 0xE09A50),
                JBColor(0xB04FC2, 0xC27AD1),
                JBColor(0xD04A5A, 0xDB6B78),
                JBColor(0x1F9AA8, 0x45B4C0),
                JBColor(0x8A7A2E, 0xB0A050),
                JBColor(0x6A62D4, 0x8A84E0),
            )

        internal fun accent(topLevel: String): Color = ACCENTS[Math.floorMod(topLevel.lowercase().hashCode(), ACCENTS.size)]
    }
}
