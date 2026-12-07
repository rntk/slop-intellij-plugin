package dev.insight.review.ui

import com.intellij.icons.AllIcons
import com.intellij.ide.ui.UISettings
import com.intellij.openapi.diff.DiffColors
import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.openapi.editor.colors.EditorFontType
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.popup.IconButton
import com.intellij.ui.InplaceButton
import com.intellij.ui.JBColor
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.panels.VerticalLayout
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.insight.agent.SourceSide
import dev.insight.codereview.DeepTopicSource
import dev.insight.diff.ReviewFile
import dev.insight.review.PatchSource
import dev.insight.review.RadarSeries
import dev.insight.review.ReviewCodeLocation
import dev.insight.review.ReviewCodeNavigation
import dev.insight.review.ReviewSource
import dev.insight.review.ReviewSummaries
import dev.insight.review.ReviewSummaryTree
import dev.insight.review.ReviewTopics
import dev.insight.review.ReviewVocabulary
import dev.insight.review.ReviewedFiles
import dev.insight.review.SummaryNode
import dev.insight.review.TopicNode
import dev.insight.review.TopicOutline
import dev.insight.review.buildTopicSummaryTree
import dev.insight.review.errors.ErrorHandlingSide
import dev.insight.review.errors.ErrorSiteSource
import dev.insight.review.explainLink
import dev.insight.review.topicOutline
import dev.insight.review.topicReadingSummaries
import dev.insight.ui.pixelBorder
import dev.insight.ui.zoomScaled
import dev.insight.ui.zoomed
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Component
import java.awt.Container
import java.awt.Cursor
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Font
import java.awt.FontMetrics
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.event.FocusAdapter
import java.awt.event.FocusEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.Box
import javax.swing.BoxLayout
import javax.swing.Icon
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JPopupMenu
import javax.swing.SwingConstants
import javax.swing.SwingUtilities
import javax.swing.border.Border
import javax.swing.border.MatteBorder
import kotlin.math.roundToInt

/** What the canvas shows for a tab's topics: the labels so far, the summaries beside each file, and whether a turn can run. */
internal data class TopicsCard(
    val topics: ReviewTopics,
    val summaries: ReviewSummaries,
    val canRun: Boolean,
    val topicSummaries: ReviewSummaries = ReviewSummaries(buildTopicSummaryTree(topics)),
) {
    /** What the hierarchy shows and traces; built once per card. */
    val reading: ReviewSummaries by lazy { topicReadingSummaries(topicSummaries, summaries) }
}

/**
 * The document reads every file in topic order; the hierarchy reads the topics left to right with each file's summary; the
 * radar compares how many lines the topics at the picked level hold; the tree reads each topic and its summary left to right,
 * unfolding to its subtopics and files.
 */
internal enum class ChangeTopicsMode { HIERARCHY, TREE, RADAR, DOCUMENT }

/** What the shown outline was filtered for: the card, both trimmed queries, and the unviewed filter. */
private data class OutlineFilter(
    val card: TopicsCard,
    val topicQuery: String,
    val summaryQuery: String,
    val showOnlyUnviewed: Boolean,
    val reviewedRevision: Int,
)

/**
 * The selected topic survives re-rendering and snapshot changes while a node with the same level and path exists, and is
 * shared by both modes. Folded topics and the chosen level belong to the hierarchy; topics that appear after a level was
 * chosen fold to that level too. Word tracing reads the hierarchy's summaries, whose root is not shown. The two search
 * fields hide the files whose topic, or whose name, path and summary, do not match, with the topics left without files.
 */
internal class ChangeTopicsViewState(
    /** A large outline starts at its first level, as thousands of cards are slow to build and hard to read. */
    private val foldLargeOutline: Boolean = false,
    var mode: ChangeTopicsMode = ChangeTopicsMode.HIERARCHY,
) : SummaryTraceState(traceRoot = false) {
    private var reviewed: ReviewedFiles? = null

    constructor(foldLargeOutline: Boolean, reviewed: ReviewedFiles?) : this(foldLargeOutline) {
        this.reviewed = reviewed
    }

    var tagsCloud = false
    var showOnlyUnviewed = false

    /** Whether the radar spaces its rings logarithmically, so small topics stay visible beside a huge one. */
    var radarSymbols = true
    var radarLog = false
    var radarSeries: RadarSeries? = null
    var selected: String? = null
        private set

    /** The level picked in the hierarchy's switcher; null shows every level until the reader picks one. */
    var level: Int? = null
        private set
    private val collapsed = hashSetOf<String>()
    private val seen = hashSetOf<String>()
    private var folded = false

    /** The text of the topic search field, matched against each file's whole topic. */
    var topicFilter = ""

    /** The text of the summary search field. Topics above its matches open while it is typed, unless folded by hand meanwhile. */
    var summaryFilter = ""
        set(value) {
            if (field.trim() != value.trim()) handFolded.clear()
            field = value
        }
    private val handFolded = hashSetOf<String>()

    /** While the summary field opens the topics above its matches, only topics folded by hand since then fold. */
    private val folds get() = if (summaryFilter.isBlank()) collapsed else handFolded
    val filtering get() = topicFilter.isNotBlank() || summaryFilter.isNotBlank() || showOnlyUnviewed

    private var filterFor: OutlineFilter? = null
    private var full: TopicOutline? = null
    private var shown: TopicOutline? = null

    /** Files the document builds, a page at a time; survives rebuilds and starts again at one page when a search changes. */
    var documentFiles = DOCUMENT_PAGE_FILES

    /** Every file of [card] in topic order. Like [outline], it updates this state. */
    fun fullOutline(card: TopicsCard): TopicOutline = outlines(card).first

    /** The files of [card] the search fields leave, in topic order, with only the topics above them. */
    fun outline(card: TopicsCard): TopicOutline = outlines(card).second

    private fun outlines(card: TopicsCard): Pair<TopicOutline, TopicOutline> {
        val topicQuery = topicFilter.trim()
        val summaryQuery = summaryFilter.trim()
        val onlyUnviewed = showOnlyUnviewed && reviewed != null
        val reviewedRevision = if (onlyUnviewed) reviewed!!.revision else -1
        val previous = filterFor
        if (previous == null ||
            previous.card !== card ||
            previous.topicQuery != topicQuery ||
            previous.summaryQuery != summaryQuery ||
            previous.showOnlyUnviewed != onlyUnviewed ||
            previous.reviewedRevision != reviewedRevision
        ) {
            filterFor = OutlineFilter(card, topicQuery, summaryQuery, onlyUnviewed, reviewedRevision)
            if (previous != null &&
                (
                    previous.topicQuery != topicQuery ||
                        previous.summaryQuery != summaryQuery ||
                        previous.showOnlyUnviewed != onlyUnviewed
                )
            ) {
                documentFiles = DOCUMENT_PAGE_FILES
            }
            val outline = full.takeIf { previous?.card?.topics === card.topics } ?: topicOutline(card.topics)
            full = outline
            shown =
                if (topicQuery.isEmpty() && summaryQuery.isEmpty() && !onlyUnviewed) {
                    outline
                } else {
                    val texts = card.summaries.fileTexts
                    val kept =
                        card.topics.files.filter { file ->
                            (!onlyUnviewed || !reviewed!!.isReviewed(file.path)) &&
                                (topicQuery.isEmpty() || card.topics.labels[file.path]?.let { fuzzyMatches(topicQuery, it) } == true) &&
                                (
                                    summaryQuery.isEmpty() ||
                                        fuzzyMatches(summaryQuery, listOfNotNull(file.path, texts[file.path]).joinToString(" "))
                                )
                        }
                    val paths = kept.mapTo(hashSetOf()) { it.path }
                    topicOutline(ReviewTopics(kept, card.topics.labels.filterKeys { it in paths }))
                }
        }
        update(full!!)
        return full!! to shown!!
    }

    fun update(outline: TopicOutline) {
        val keys = outline.nodes.mapTo(hashSetOf(), ::key)
        if (selected !in keys) selected = null
        collapsed.retainAll(keys)
        handFolded.retainAll(keys)
        seen.retainAll(keys)
        // Nothing was chosen yet and the outline is huge: start at level 1, the topics beneath fold.
        if (this.level == null && foldLargeOutline && !folded && outline.files.size > LARGE_OUTLINE && outline.nodes.isNotEmpty()) {
            folded = true
            this.level = 1
        }
        val level = level
        for (node in outline.nodes) if (seen.add(key(node)) && level != null && node.level >= level) collapsed += key(node)
    }

    fun select(node: TopicNode) {
        selected = key(node).takeUnless { it == selected }
    }

    fun isSelected(node: TopicNode) = key(node) == selected

    fun toggle(node: TopicNode) {
        if (!folds.remove(key(node))) folds += key(node)
    }

    fun isCollapsed(node: TopicNode) = key(node) in folds

    /** Level n keeps levels 0..n visible and folds the topics at n and below; the outline's depth shows every file. */
    fun selectLevel(
        level: Int,
        outline: TopicOutline,
    ) {
        this.level = level
        collapsed.clear()
        outline.nodes.filter { it.level >= level }.mapTo(collapsed, ::key)
        handFolded.clear()
        handFolded += collapsed
    }

    fun effectiveLevel(outline: TopicOutline) = level?.coerceAtMost(outline.depth) ?: outline.depth

    /** The radar starts at the broadest topics until a level is picked. */
    fun radarLevel(outline: TopicOutline) = level?.coerceAtMost(outline.depth) ?: 0

    /** Document mode keeps every file visible and limits the rail to the picked levels. */
    fun railDepth(outline: TopicOutline) = minOf(outline.depth, effectiveLevel(outline) + 1)

    /**
     * Opens the topics down to the matches and folds related topics with no related entry beneath, so their summary shows.
     * [tree] is the reading tree: its topics are `topic:` identities one level below the hidden root.
     */
    override fun showTrace(
        tree: ReviewSummaryTree,
        trace: SummaryTrace,
    ) {
        fun keys(identities: Set<String>) =
            tree.nodes
                .filter { it.identity in identities && it.identity.startsWith(TOPIC) }
                .map { "${tree.depth(it.id) - 1}:${it.identity.removePrefix(TOPIC)}" }
        tracePath(tree, trace)?.let { path ->
            folds -= keys(path.open).toSet()
            folds += keys(path.fold)
        }
        val best = trace.best ?: return
        selected = keys(setOf(best.identity)).firstOrNull()
        reveal = best.identity
    }

    private fun key(node: TopicNode) = "${node.level}:${node.identity}"

    companion object {
        /** The reading tree's identity prefix of a topic, see [buildTopicSummaryTree]. */
        const val TOPIC = "topic:"

        /** Files in an outline beyond which [foldLargeOutline] starts at level 1. */
        const val LARGE_OUTLINE = 200

        fun identity(node: TopicNode) = TOPIC + node.identity
    }
}

/**
 * [refresh] rebuilds the card after the hierarchy changed the view state, as folding changes the layout. [trace] shows the context of word
 * [Int] of a summary; with `true`, it also searches what that word's segment cites and opens the path to the matches.
 */
internal class ChangeTopicActions(
    val openFile: (String) -> Unit,
    val showDiffCard: ((String) -> Unit)?,
    val refresh: () -> Unit = {},
    val trace: (String, Int, Boolean) -> Unit = { _, _, _ -> },
    /** Open or show a file node of the summary tree; by default by its path. A null [showNode] hides the canvas button. */
    val openNode: (SummaryNode) -> Unit = { openFile(it.path) },
    val showNode: ((SummaryNode) -> Unit)? = showDiffCard?.let { show -> { node -> show(node.path) } },
    val review: SummaryReviewPresentation? = null,
    /** Summary actions for the entry with this reading identity, such as filling or regenerating its summaries; null hides them. */
    val entryMenu: ((String) -> JPopupMenu)? = null,
) {
    fun installEntryMenu(
        component: JComponent,
        identity: String,
    ) {
        val menu = entryMenu ?: return
        installSummaryEntryMenu(component) { menu(identity) }
    }
}

/**
 * A review read as one document: every file's diff or source down the middle, its summary in the left margin and the
 * hierarchy on the right, broadest level outermost. Each rail card spans its files, and summaries appear on hover or focus without enlarging the source sections.
 */
internal abstract class DocumentColumnsPanel(
    protected val zoom: Double,
    protected val vocabulary: ReviewVocabulary = ReviewVocabulary.DIFF,
    private val project: Project? = null,
) : JPanel(null) {
    protected class RailItem(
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
    )

    /** The canvas owns zoom and navigation history; this panel identifies the clicked file. */
    var focusFile: (Int) -> Unit = {}

    fun fileSection(index: Int): JComponent? = sections.getOrNull(index)

    /** File rows top to bottom, in panel coordinates; zooming keeps the reader's place within a row. */
    internal fun zoomRows(): List<Pair<Int, Int>> = tops.indices.map { tops[it] to bottoms[it] }

    /** Summary, diff and rail columns left to right, in panel coordinates. */
    internal fun zoomColumns(): List<Pair<Int, Int>> {
        val doc = sections.firstOrNull() ?: return emptyList()
        return listOf(0 to doc.x, doc.x to doc.x + doc.width, doc.x + doc.width to maxOf(width, preferredSize.width))
    }

    internal val navigation by lazy { DocumentNavigation(this) }

    private val sections = mutableListOf<JComponent>()
    private val notes = mutableListOf<JComponent>()
    private val noteColumns = mutableListOf<JComponent>()
    private var tops = IntArray(0)
    private var bottoms = IntArray(0)
    private var summaryWidth = 0
    private var documentHeight = 0

    /** The active rail card with its summary laid over the margin of its files. */
    private var cardSummary: Pair<RailItem, JComponent>? = null
    private val rail = mutableListOf<Pair<RailItem, JComponent>>()
    private val stickyHeaders = StickyCardHeaders()

    fun updateStickyHeaders(top: Int) = stickyHeaders.update(top)

    private var hovered: RailItem? = null
    private var sourceSummary: RailItem? = null
    private var sourceCards: Set<String> = emptySet()

    /** Summaries occupy the margin only while their source or rail card is active. */
    protected open val hoverSummariesOnly: Boolean = true
    private var focusedRail: RailItem? = null
    private var hoveredFile: Int? = null
    private var focusedFile: Int? = null

    protected open fun activeChanged(item: RailItem?) {}

    protected fun hoverSource(
        item: RailItem?,
        cards: Set<String> = emptySet(),
    ) {
        if (sourceSummary == item && sourceCards == cards) return
        sourceSummary = item
        sourceCards = cards
        applyActive()
    }

    protected fun scaled(n: Int) = zoomScaled(n, zoom)

    protected fun cardScaled(n: Int) = cardScaledBy(zoom, n)

    protected fun font(base: Font) = base.zoomed(zoom)

    /** Match the example canvas's inverse scale: card text stays legible and grows gently on zoom out. */
    protected fun cardFont(base: Font) = base.zoomed(cardScale(zoom))

    protected val help: Color get() = UIUtil.getContextHelpForeground()

    init {
        isOpaque = false
        isFocusable = true
        addMouseListener(
            object : MouseAdapter() {
                override fun mousePressed(e: MouseEvent) {
                    if (SwingUtilities.isLeftMouseButton(e)) requestFocusInWindow()
                }
            },
        )
    }

    protected abstract fun openFile(file: ReviewSource)

    protected open fun showFileAction(file: ReviewSource): (() -> Unit)? = null

    protected open fun wholeFileAction(file: ReviewSource): (() -> Unit)? = null

    protected open fun directoryDiffAction(item: RailItem): (() -> Unit)? = null

    protected open fun explainFileAction(file: ReviewSource): (() -> Unit)? = null

    protected open fun explainItemAction(item: RailItem): (() -> Unit)? = null

    protected open val explainEnabled: Boolean get() = true

    protected abstract fun isSelected(item: RailItem): Boolean

    protected abstract fun select(item: RailItem)

    protected open fun selectedFiles(): IntRange? = null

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

    private fun markResult(
        component: JComponent,
        identity: String,
    ) {
        val color = resultColor(identity) ?: return
        val opaque = component.isOpaque
        val background = component.background
        component.isOpaque = true
        component.background = color
        installTraceDecorationReset(component) {
            component.isOpaque = opaque
            component.background = background
            component.repaint()
        }
    }

    private fun resultBadge(identity: String): JLabel? {
        val trace = resultTrace() ?: return null
        val match = resultMatch(trace, identity) ?: return null
        val title = if (trace.best?.identity == identity) "● Best match" else "● Related"
        return JLabel("$title · ${levelsBelow(match)}").apply {
            name = "match:$identity"
            font = cardFont(JBFont.small())
            foreground = TraceStyle.MATCH_TEXT
            toolTipText = matchLabel(match, trace)
            installTraceDecorationReset(this) {
                preferredSize = preferredSize
                text = ""
                name = null
                toolTipText = null
            }
        }
    }

    /** "1 file", "3 files": what a rail card or its summary spans. */
    protected open fun countLabel(count: Int): String = if (count == 1) "1 file" else "$count files"

    /** The sticky heading of a section; a file's path and facts by default. */
    protected open fun sectionHeader(file: ReviewSource): JComponent = fileHeader(file)

    /** What a section shows under its heading; null shows the file's diff or complete source. */
    protected open fun sectionBody(
        file: ReviewSource,
        width: Int,
    ): JComponent? = null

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
    ): Int = summary.split(Regex("\\s+")).maxOfOrNull(getFontMetrics(summaryFont())::stringWidth) ?: 0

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

    /**
     * Lays out the first [loaded] [files] with the rail cards that start among them; a card reaching past them spans the ones
     * built. With fewer than all files built, [showMore] receives the next page's count from the link below the last section.
     */
    protected fun layoutDocument(
        files: List<ReviewSource>,
        summaries: Map<String, String?>,
        allItems: List<RailItem>,
        depth: Int,
        width: Int,
        missingSummary: String = "No summary yet",
        loaded: Int = files.size,
        showMore: ((Int) -> Unit)? = null,
    ) = layoutDocumentWithEmpty(files, summaries, allItems, depth, width, missingSummary, loaded, vocabulary.noFiles, showMore)

    protected fun layoutDocumentWithEmpty(
        files: List<ReviewSource>,
        summaries: Map<String, String?>,
        allItems: List<RailItem>,
        depth: Int,
        width: Int,
        missingSummary: String = "No summary yet",
        loaded: Int = files.size,
        emptyMessage: String = vocabulary.noFiles,
        showMore: ((Int) -> Unit)? = null,
    ) {
        val built = if (showMore == null) files.size else loaded.coerceIn(minOf(files.size, 1), files.size)
        val items = if (built == files.size) allItems else allItems.filter { it.first < built }
        val allFiles = files

        @Suppress("NAME_SHADOWING")
        val files = if (built == files.size) files else files.subList(0, built)
        if (files.isEmpty()) {
            val empty =
                text(emptyMessage, scaled(320), font(JBFont.label()), help).apply {
                    if (emptyMessage != vocabulary.noFiles) name = "no-matches"
                }
            add(empty.apply { setBounds(0, 0, scaled(320), preferredSize.height) })
            preferredSize = Dimension(scaled(320), empty.height)
            applyActive()
            return
        }
        val railTitleMetrics = getFontMetrics(cardFont(JBFont.label().asBold()).forReviewName())
        val wordBoundary = Regex("\\s+")

        fun longestWord(
            value: String,
            metrics: java.awt.FontMetrics,
        ): Int = value.split(wordBoundary).maxOfOrNull(metrics::stringWidth) ?: 0

        fun titleWidth(item: RailItem) =
            longestWord(item.title, railTitleMetrics) +
                (item.icon?.let { it.iconWidth + cardScaled(4) } ?: 0)
        val railInsets = 2 + cardScaled(RAIL_ACCENT) + cardScaled(8) + cardScaled(6)
        val cardWidth =
            maxOf(
                cardScaled(RAIL_CARD_WIDTH),
                (items.maxOfOrNull(::titleWidth) ?: 0) + railInsets + JBUI.scale(2),
            )
        val summaryWordWidth =
            (
                files.mapNotNull { file -> summaries[file.path]?.let { summaryWordWidth("file:${file.path}", it) } } +
                    items.mapNotNull { item -> item.summary?.let { summaryWordWidth(item.key, it) } }
            ).maxOrNull() ?: 0
        val summaryTitleWidth = items.maxOfOrNull(::titleWidth) ?: 0
        val summaryWidth =
            maxOf(
                cardScaled(SUMMARY_WIDTH),
                maxOf(summaryWordWidth, summaryTitleWidth) + cardScaled(NOTE_INSET) + cardScaled(2) + JBUI.scale(2),
            )
        val railWidth = if (depth <= 0) 0 else depth * cardWidth + (depth - 1) * scaled(RAIL_GAP)
        this.summaryWidth = summaryWidth
        val gap = scaled(COLUMN_GAP)
        val docWidth = (width - summaryWidth - railWidth - 2 * gap).coerceAtLeast(scaled(MIN_DOC_WIDTH))
        val docX = summaryWidth + gap
        val railX = docX + docWidth + gap
        val preparedRail = items.map { it to railCard(it, cardWidth) }
        val rowMinimums = IntArray(files.size)
        preparedRail.forEach { (item, component) ->
            rowMinimums[item.first] = maxOf(rowMinimums[item.first], component.preferredSize.height)
        }
        tops = IntArray(files.size)
        bottoms = IntArray(files.size)
        var y = 0
        files.forEachIndexed { index, file ->
            val section = section(file, docWidth)
            installSectionZoom(section, index)
            val note = note(file, summaries[file.path], missingSummary, summaryWidth)
            val height = maxOf(section.preferredSize.height, rowMinimums[index])
            section.setBounds(docX, y, docWidth, height)
            val column =
                noteColumn(file, note).apply {
                    setBounds(0, y, summaryWidth, height)
                    isVisible = !hoverSummariesOnly
                }
            add(section)
            add(column)
            sections += section
            notes += note
            noteColumns += column
            installActivation(
                section,
                {
                    hoveredFile = if (it) index else hoveredFile?.takeUnless { it == index }
                    applyActive()
                },
                {
                    focusedFile = if (it) index else focusedFile?.takeUnless { it == index }
                    applyActive()
                },
            )
            tops[index] = y
            bottoms[index] = y + height
            y += height + scaled(SECTION_GAP)
        }
        if (showMore != null && built < allFiles.size) {
            val more = moreFiles(built, allFiles.size, showMore)
            more.setBounds(docX, y, docWidth, more.preferredSize.height)
            add(more)
            y += more.height + scaled(SECTION_GAP)
        }
        val step = cardWidth + scaled(RAIL_GAP)
        // The leaf level sits next to the diffs; the broadest level is outermost, as in the article canvas.
        for ((item, component) in preparedRail) {
            component.setBounds(
                railX + (depth - 1 - item.level) * step,
                tops[item.first],
                cardWidth,
                bottoms[shownLast(item)] - tops[item.first],
            )
            add(component)
            rail += item to component
        }
        documentHeight = (y - scaled(SECTION_GAP)).coerceAtLeast(0)
        preferredSize = Dimension(railX + railWidth, documentHeight)
        applyActive()
        navigation
    }

    /**
     * The hovered rail card, else the selected one, outlines its card and the diffs and summaries of its files, and shows its
     * own summary in the margin in place of theirs.
     */
    protected fun applyActive() {
        val active =
            hovered ?: focusedRail ?: sourceSummary ?: rail.firstOrNull { (item, _) -> !item.placeholder && isSelected(item) }?.first
        val range = active?.let { it.first..it.last } ?: selectedFiles()
        sections.forEachIndexed { index, section -> section.border = frame(range != null && index in range) }
        notes.forEachIndexed { index, note -> note.border = noteBorder(range != null && index in range) }
        showCardSummary((hovered ?: focusedRail ?: sourceSummary)?.takeUnless { it.placeholder })
        if (cardSummary == null) {
            val index = hoveredFile ?: focusedFile
            noteColumns.forEachIndexed { i, column ->
                column.isVisible = i == index
                column.setSize(column.width, maxOf(bottoms[i] - tops[i], notes[i].preferredSize.height))
            }
            preferredSize =
                Dimension(
                    preferredSize.width,
                    maxOf(documentHeight, index?.let { noteColumns[it].let { c -> c.y + c.height } } ?: 0),
                )
            revalidate()
        }
        rail.forEach { (item, component) ->
            component.border = railBorder(item, item == active || (hovered == null && item.key in sourceCards))
            component.background = resultColor(item.key)
                ?: if (!item.placeholder && isSelected(item)) UIUtil.getListSelectionBackground(false) else UIUtil.getListBackground()
        }
        activeChanged(active)
        repaint()
    }

    /** Swaps the margin of [item]'s files for its summary, sticky like the file notes, and restores them when it goes. */
    private fun showCardSummary(item: RailItem?) {
        if (cardSummary?.first == item) return
        cardSummary?.second?.let {
            remove(it)
            stickyHeaders.remove(it)
        }
        cardSummary = null
        noteColumns.forEach { it.isVisible = !hoverSummariesOnly }
        if (hoverSummariesOnly) {
            preferredSize = Dimension(preferredSize.width, documentHeight)
            revalidate()
        }
        if (item == null || noteColumns.isEmpty()) return
        val last = shownLast(item)
        for (index in item.first..last) noteColumns[index].isVisible = false
        val note = cardNote(item, summaryWidth)
        // Opaque and on top, so a summary longer than its files' margin covers the notes below rather than mixing with them.
        val column =
            JPanel(stickyHeaders.layout()).apply {
                name = "card-summary:${item.key}"
                background = UIUtil.getListBackground()
                add(note, BorderLayout.NORTH)
                setBounds(0, tops[item.first], summaryWidth, maxOf(bottoms[last] - tops[item.first], note.preferredSize.height))
            }
        stickyHeaders.add(column, note)
        add(column, 0)
        column.validate()
        cardSummary = item to column
        if (hoverSummariesOnly) {
            preferredSize = Dimension(preferredSize.width, maxOf(documentHeight, column.y + column.height))
            revalidate()
        }
    }

    /** The last built file of [item]; a card can reach past the files built so far. */
    private fun shownLast(item: RailItem) = minOf(item.last, tops.size - 1)

    /** How many files are built, and the link that builds the next page. */
    private fun moreFiles(
        built: Int,
        total: Int,
        showMore: (Int) -> Unit,
    ): JComponent =
        JPanel(FlowLayout(FlowLayout.LEFT, scaled(8), scaled(4))).apply {
            name = "document-more-files"
            isOpaque = false
            val next = minOf(DOCUMENT_PAGE_FILES, total - built)
            add(
                JLabel("$built of ${countLabel(total)} shown").apply {
                    font = font(JBFont.small())
                    foreground = help
                },
            )
            add(
                ActionLink("Show next ${countLabel(next)}") { showMore(built + next) }.apply {
                    name = "document-more"
                    font = font(JBFont.small())
                    toolTipText = "Large documents build ${countLabel(DOCUMENT_PAGE_FILES)} at a time"
                },
            )
        }

    protected open fun cardNote(
        item: RailItem,
        width: Int,
    ): JComponent =
        JPanel(VerticalLayout(cardScaled(4))).apply {
            background = UIUtil.getListBackground()
            border = noteBorder(true)
            val inner = width - cardScaled(NOTE_INSET) - cardScaled(2)
            val icon = item.icon
            val title =
                text(
                    item.title,
                    inner -
                        if (icon !=
                            null
                        ) {
                            icon.iconWidth + cardScaled(4)
                        } else {
                            0
                        },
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
                JLabel("${item.summaryLabel} · ${countLabel(item.last - item.first + 1)}").apply {
                    font = cardFont(JBFont.small())
                    foreground =
                        help
                },
            )
            val summary = item.summary
            add(summaryBody(item.key, summary, item.missingSummary, inner))
            markResult(this, item.key)
            toolTipText = "Summary of ${item.tooltip} · LLM interpretation"
            preferredSize = Dimension(width, preferredSize.height)
        }

    private fun section(
        file: ReviewSource,
        width: Int,
    ): JComponent =
        JPanel(stickyHeaders.layout()).apply {
            name = "file:${file.path}"
            background = UIUtil.getListBackground()
            border = frame(false)
            val inner = width - scaled(4)
            val heading = sectionHeader(file)
            add(heading, BorderLayout.NORTH)
            stickyHeaders.add(this, heading)
            val body = sectionBody(file, inner)
            if (body != null) {
                add(body, BorderLayout.CENTER)
            } else if (file is PatchSource) {
                val patch = PatchView(file.patch, 0, zoom)
                patch.enableNavigation(project, file)
                add(scrollableSource(patch, inner), BorderLayout.CENTER)
                if (patch.hiddenLines > 0) {
                    add(
                        JPanel(FlowLayout(FlowLayout.LEFT, scaled(8), scaled(4))).apply {
                            isOpaque = false
                            add(
                                JLabel("… ${patch.hiddenLines} more lines").apply {
                                    font = font(JBFont.small())
                                    foreground = help
                                },
                            )
                            add(ActionLink("View full diff") { openFile(file) }.apply { font = font(JBFont.small()) })
                        },
                        BorderLayout.SOUTH,
                    )
                }
            } else if (file is ErrorSiteSource) {
                val side =
                    if (file.sourceFile is PatchSource) {
                        if (file.range.side == ErrorHandlingSide.BEFORE) SourceSide.BEFORE else SourceSide.AFTER
                    } else {
                        SourceSide.CURRENT
                    }
                val sourceView =
                    SourceTextView(file.text, 0, zoom, firstLine = file.firstLine).apply {
                        enableNavigation(
                            project,
                            file.file.path,
                            file.fileText ?: file.text,
                            file.absolutePath,
                            side,
                            file.sourceFile as? ReviewFile,
                        )
                    }
                add(scrollableSource(sourceView, inner), BorderLayout.CENTER)
            } else if (file is DeepTopicSource) {
                val sourceView =
                    SourceTextView(file.text, 0, zoom, firstLine = file.firstLine).apply {
                        enableNavigation(project, file.filePath, file.fileText ?: file.text, file.absolutePath, SourceSide.CURRENT, null)
                    }
                add(scrollableSource(sourceView, inner), BorderLayout.CENTER)
            } else {
                add(
                    scrollableSource(SourceTextView(file.text, 0, zoom).apply { enableNavigation(project, file) }, inner),
                    BorderLayout.CENTER,
                )
            }
            preferredSize = Dimension(width, preferredSize.height)
        }

    private fun scrollableSource(
        view: JComponent,
        width: Int,
    ): JComponent =
        JBScrollPane(view).apply {
            name = "document-source-scroll"
            border = null
            verticalScrollBar.unitIncrement = view.getFontMetrics(view.font).height
            horizontalScrollBar.unitIncrement = scaled(24)
            val viewportWidth =
                width - if (view.preferredSize.height > scaled(MAX_SOURCE_HEIGHT)) verticalScrollBar.preferredSize.width else 0
            val horizontal = if (view.preferredSize.width > viewportWidth) horizontalScrollBar.preferredSize.height else 0
            preferredSize = Dimension(width, minOf(view.preferredSize.height + horizontal, scaled(MAX_SOURCE_HEIGHT)))
        }

    /** A source file's full path, or a diff's file name, followed by its snapshot facts. */
    private fun fileHeader(file: ReviewSource): JComponent =
        JPanel(BorderLayout(scaled(6), 0)).apply {
            background = UIUtil.getPanelBackground()
            border =
                JBUI.Borders.compound(
                    JBUI.Borders.customLineBottom(JBColor.border()),
                    pixelBorder(scaled(4), scaled(8), scaled(4), scaled(4)),
                )
            toolTipText = file.path
            val name = file.path.substringAfterLast('/')
            val iconName = (file as? DeepTopicSource)?.filePath?.substringAfterLast('/') ?: name
            add(
                JPanel().apply {
                    layout = BoxLayout(this, BoxLayout.X_AXIS)
                    isOpaque = false
                    add(JLabel(FileTypeManager.getInstance().getFileTypeByFileName(iconName).icon ?: AllIcons.FileTypes.Any_type))
                    add(Box.createHorizontalStrut(scaled(6)))
                    add(
                        ActionLink(if (file is PatchSource) name else file.path) { openFile(file) }.apply {
                            font = cardFont(JBFont.label().asBold()).forReviewName()
                            toolTipText = vocabulary.openTooltip(file.path)
                            minimumSize = Dimension(0, preferredSize.height)
                        },
                    )
                    val details =
                        listOfNotNull(file.path.substringBeforeLast('/', "").takeIf { file is PatchSource && it.isNotEmpty() }) + file.facts
                    add(Box.createHorizontalStrut(scaled(6)))
                    add(
                        JLabel(details.joinToString(" · ")).apply {
                            font = font(JBFont.small())
                            foreground = help
                            toolTipText = file.path
                            minimumSize = Dimension(0, preferredSize.height)
                        },
                    )
                },
                BorderLayout.CENTER,
            )
            add(
                JPanel(FlowLayout(FlowLayout.LEFT, scaled(8), 0)).apply {
                    isOpaque = false
                    resultBadge("file:${file.path}")?.let(::add)
                    wholeFileAction(file)?.let { open ->
                        add(ActionLink("Open file") { open() }.apply { font = cardFont(JBFont.small()) })
                    }
                    explainFileAction(file)?.let { add(explainLink(it, explainEnabled, cardFont(JBFont.small()))) }
                    val label = vocabulary.showOnCanvas
                    val show = showFileAction(file)
                    if (label != null && show != null) {
                        add(
                            InplaceButton(IconButton(label, vocabulary.showOnCanvasIcon, vocabulary.showOnCanvasIcon)) { show() }
                                .apply {
                                    cursor = Cursor.getDefaultCursor()
                                    toolTipText = label
                                },
                        )
                    }
                },
                BorderLayout.WEST,
            )
            markResult(this, "file:${file.path}")
        }

    /** The summary's margin beside its whole section, so the note stays in view while the diff beside it scrolls. */
    private fun noteColumn(
        file: ReviewSource,
        note: JComponent,
    ): JComponent =
        JPanel(stickyHeaders.layout()).apply {
            name = "summary:${file.path}"
            isOpaque = false
            add(note, BorderLayout.NORTH)
            stickyHeaders.add(this, note)
        }

    private fun note(
        file: ReviewSource,
        summary: String?,
        missingSummary: String,
        width: Int,
    ): JComponent =
        JPanel(BorderLayout()).apply {
            isOpaque = false
            border = noteBorder(false)
            toolTipText = "Summary of ${file.path} · LLM interpretation"
            add(noteBody(file, summary, missingSummary, width - cardScaled(NOTE_INSET) - cardScaled(2)), BorderLayout.CENTER)
            markResult(this, "file:${file.path}")
            preferredSize = Dimension(width, preferredSize.height)
        }

    private fun railCard(
        item: RailItem,
        width: Int,
    ): JComponent =
        JPanel(stickyHeaders.layout()).apply {
            name = item.name
            isOpaque = true
            background = UIUtil.getListBackground()
            border = railBorder(item, false)
            val inner = width - cardScaled(RAIL_ACCENT) - cardScaled(8) - cardScaled(6) - 2
            val icon = item.icon
            val title =
                text(
                    item.title,
                    inner - if (icon != null) icon.iconWidth + cardScaled(4) else 0,
                    (
                        if (item.placeholder) {
                            cardFont(
                                JBFont.label(),
                            ).deriveFont(Font.ITALIC)
                        } else {
                            cardFont(JBFont.label().asBold())
                        }
                    ).forReviewName(),
                    if (item.placeholder) help else null,
                )
            val heading =
                JPanel(VerticalLayout(cardScaled(2))).apply {
                    isOpaque = false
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
                        JLabel(countLabel(item.last - item.first + 1)).apply {
                            font = cardFont(JBFont.small())
                            foreground = help
                        },
                    )
                    item.levelLabel?.let { level ->
                        add(
                            JLabel(level).apply {
                                font = cardFont(JBFont.small())
                                foreground = help
                            },
                        )
                    }
                    resultBadge(item.key)?.let(::add)
                    directoryDiffAction(item)?.let { open ->
                        add(ActionLink("View diff") { open() }.apply { font = cardFont(JBFont.small()) })
                    }
                    explainItemAction(item)?.let { add(explainLink(it, explainEnabled, cardFont(JBFont.small()))) }
                }
            add(heading, BorderLayout.NORTH)
            stickyHeaders.add(this, heading)
            markResult(this, item.key)
            toolTipText = item.tooltip
            if (item.placeholder) return@apply
            cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
            val card = this
            // Children cover most of the card, so each forwards hover and clicks; leaving into a child is not leaving the card.
            val listener =
                object : MouseAdapter() {
                    override fun mouseEntered(e: MouseEvent) {
                        if (hovered != item) {
                            hovered = item
                            applyActive()
                        }
                    }

                    override fun mouseExited(e: MouseEvent) {
                        if (hovered == item &&
                            !card.contains(SwingUtilities.convertPoint(e.component, e.point, card))
                        ) {
                            hovered = null
                            applyActive()
                        }
                    }

                    override fun mouseClicked(e: MouseEvent) {
                        if (SwingUtilities.isLeftMouseButton(e) && e.clickCount == 1 && e.modifiersEx == 0 && !e.isConsumed) {
                            select(item)
                            applyActive()
                            focusFile(item.first)
                        }
                    }
                }

            fun attach(component: Component) {
                if (component is ActionLink) return
                component.addMouseListener(listener)
                (component as? JComponent)?.toolTipText = item.tooltip
                if (component is Container) component.components.forEach(::attach)
            }
            attach(this)
            installActivation(this, {}, {
                focusedRail = if (it) item else focusedRail?.takeUnless { it == item }
                applyActive()
            })
        }

    /** Plain clicks on the diff focus it; links, scrollbars and other controls keep their own actions. */
    private fun installSectionZoom(
        root: JComponent,
        index: Int,
    ) {
        val listener =
            object : MouseAdapter() {
                override fun mouseClicked(e: MouseEvent) {
                    if (SwingUtilities.isLeftMouseButton(e) && e.clickCount == 1 && e.modifiersEx == 0 && !e.isConsumed) {
                        focusFile(index)
                    }
                }
            }

        fun attach(component: Component) {
            if (component is javax.swing.AbstractButton || component is ActionLink || component is javax.swing.JScrollBar) return
            component.addMouseListener(listener)
            if (component is Container) component.components.forEach(::attach)
        }
        attach(root)
    }

    /** Descendants include source controls and keyboard navigation targets. */
    private fun installActivation(
        root: JComponent,
        hover: (Boolean) -> Unit,
        focus: (Boolean) -> Unit,
    ) {
        root.isFocusable = true
        val mouse =
            object : MouseAdapter() {
                override fun mouseEntered(e: MouseEvent) = hover(true)

                override fun mouseExited(e: MouseEvent) {
                    if (!root.contains(SwingUtilities.convertPoint(e.component, e.point, root))) hover(false)
                }
            }
        val keyboard =
            object : FocusAdapter() {
                override fun focusGained(e: FocusEvent) = focus(true)

                override fun focusLost(e: FocusEvent) {
                    if (e.oppositeComponent == null || !SwingUtilities.isDescendingFrom(e.oppositeComponent, root)) focus(false)
                }
            }

        fun attach(component: Component) {
            component.addMouseListener(mouse)
            component.addFocusListener(keyboard)
            if (component is Container) component.components.forEach(::attach)
        }
        attach(root)
    }

    private fun frame(active: Boolean): Border? =
        if (active) {
            JBUI.Borders.customLine(JBUI.CurrentTheme.Focus.focusColor(), 2)
        } else {
            JBUI.Borders.compound(JBUI.Borders.customLine(JBColor.border(), 1), JBUI.Borders.empty(1))
        }

    /** A left rule beside the summary; both states keep the same insets so the text never shifts. */
    private fun noteBorder(active: Boolean): Border? =
        JBUI.Borders.compound(
            MatteBorder(0, cardScaled(2), 0, 0, if (active) JBUI.CurrentTheme.Focus.focusColor() else JBColor.border()),
            pixelBorder(cardScaled(2), cardScaled(NOTE_INSET), cardScaled(2), 0),
        )

    private fun railBorder(
        item: RailItem,
        active: Boolean,
    ): Border? =
        JBUI.Borders.compound(
            MatteBorder(1, 1, 1, 1, if (active) JBUI.CurrentTheme.Focus.focusColor() else JBColor.border()),
            MatteBorder(0, cardScaled(RAIL_ACCENT), 0, 0, item.family?.let(::accent) ?: JBColor.border()),
            pixelBorder(cardScaled(6), cardScaled(8), cardScaled(6), cardScaled(6)),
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

    companion object {
        const val SUMMARY_WIDTH = 418
        const val MIN_DOC_WIDTH = 360
        const val DOC_WIDTH = 1240
        const val MAX_SOURCE_HEIGHT = 420
        const val COLUMN_GAP = 16
        const val SECTION_GAP = 12
        const val RAIL_CARD_WIDTH = 240
        const val RAIL_GAP = 6
        const val RAIL_ACCENT = 4
        const val NOTE_INSET = 10

        private fun scaledBy(
            zoom: Double,
            n: Int,
        ) = zoomScaled(n, zoom)

        /** Card geometry and typography must grow together, including during zoom out. */
        internal fun cardScale(zoom: Double) = maxOf(zoom, 1.25 - 0.25 * zoom)

        private fun cardScaledBy(
            zoom: Double,
            n: Int,
        ) = scaledBy(cardScale(zoom), n)

        fun defaultWidth(
            depth: Int,
            zoom: Double,
        ): Int {
            val levels = maxOf(depth, 1)
            return cardScaledBy(zoom, SUMMARY_WIDTH) + scaledBy(zoom, DOC_WIDTH + 2 * COLUMN_GAP) +
                levels * cardScaledBy(zoom, RAIL_CARD_WIDTH) + (levels - 1) * scaledBy(zoom, RAIL_GAP)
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

/**
 * The review read as one document, like an article with its topic rail: every file in topic order down the middle,
 * its summary in the left margin and the topic hierarchy on the right, broad topics outermost. Each rail card spans exactly
 * the diffs of its files, and summaries grow freely in the margin while their block or card is active.
 */
internal class ChangeTopicsPanel(
    card: TopicsCard,
    private val state: ChangeTopicsViewState,
    width: Int,
    zoom: Double,
    private val actions: ChangeTopicActions,
    vocabulary: ReviewVocabulary = ReviewVocabulary.DIFF,
    project: Project? = null,
) : DocumentColumnsPanel(zoom, vocabulary, project) {
    val outline = state.outline(card)
    private val nodesByKey = outline.nodes.associateBy { "${it.level}:${it.identity}" }
    private val reading = card.reading
    private val readingIds = reading.tree.nodes.associate { it.identity to it.id }
    private val wordWeights = SummaryWordWeights(reading)

    init {
        // Files awaiting a topic still get a placeholder in the leaf column.
        val depth = maxOf(state.railDepth(outline), if (outline.pending != null) 1 else 0)
        // A topic reads its own summary, else the summary of exactly its files, as in the hierarchy.
        val topicTexts =
            reading.tree.nodes
                .mapNotNull { node -> reading.text(node.id)?.let { node.identity to it } }
                .toMap()
        val items =
            outline.nodes.filter { it.level < depth }.map { node ->
                RailItem(
                    key = "${node.level}:${node.identity}",
                    name = "topic:${node.level}:${node.identity}",
                    title = node.name,
                    family = node.path.first(),
                    level = node.level,
                    first = node.first,
                    last = node.last,
                    tooltip = node.fullPath,
                    summary = topicTexts[ChangeTopicsViewState.identity(node)],
                    summaryLabel = "Topic summary",
                )
            } +
                listOfNotNull(
                    outline.pending?.let { pending ->
                        RailItem(
                            key = "pending",
                            name = "topic:pending",
                            title = "Awaiting topic",
                            family = null,
                            level = depth - 1,
                            first = pending.first,
                            last = pending.last,
                            tooltip = "Run /topics to classify these files",
                            placeholder = true,
                        )
                    },
                )
        // A traced match beyond the files built so far extends the document down to it.
        val revealed =
            state.reveal?.let { target ->
                if (target.startsWith(ChangeTopicsViewState.TOPIC)) {
                    outline.nodes.firstOrNull { ChangeTopicsViewState.identity(it) == target }?.first
                } else {
                    outline.files.indexOfFirst { "file:${it.path}" == target }.takeIf { it >= 0 }
                }
            }
        state.documentFiles = documentPage(state.documentFiles, revealed)
        layoutDocument(outline.files, card.summaries.fileTexts, items, depth, width, loaded = state.documentFiles) { next ->
            state.documentFiles = next
            actions.refresh()
        }
        // A rail card, file section, or margin note offers the same entry actions as the hierarchy.
        for (component in components) {
            val name = component.name ?: continue
            val identity =
                when {
                    name.startsWith("topic:") -> nodesByKey[name.removePrefix("topic:")]?.let(ChangeTopicsViewState::identity)
                    name.startsWith("file:") -> name
                    name.startsWith("summary:") -> "file:${name.removePrefix("summary:")}"
                    else -> null
                }
            if (identity != null && component is JComponent) actions.installEntryMenu(component, identity)
        }
    }

    override fun openFile(file: ReviewSource) = actions.openFile(file.path)

    override fun showFileAction(file: ReviewSource): (() -> Unit)? = actions.showDiffCard?.let { show -> { show(file.path) } }

    override fun summaryBody(
        identity: String,
        summary: String?,
        missingSummary: String,
        width: Int,
    ): JComponent =
        (
            if (summary != null) {
                summaryText(identity, summary, width)
            } else {
                super.summaryBody(identity, summary, missingSummary, width)
            }
        ).also { area ->
            val readingIdentity = nodesByKey[identity]?.let(ChangeTopicsViewState::identity) ?: identity
            if (summary != null) installWordTracing(area as javax.swing.text.JTextComponent, readingIdentity, summary, state, actions.trace)
        }.let { area ->
            val readingIdentity = nodesByKey[identity]?.let(ChangeTopicsViewState::identity) ?: identity
            actions.review?.body(readingIdentity, area) ?: area
        }

    private fun summaryText(
        identity: String,
        summary: String,
        width: Int,
    ): WrappedSummaryText {
        val readingIdentity = nodesByKey[identity]?.let(ChangeTopicsViewState::identity) ?: identity
        return WrappedSummaryText(
            summary,
            width,
            summaryFont(),
            if (state.tagsCloud) readingIds[readingIdentity]?.let { wordWeights[it] }.orEmpty() else emptyMap(),
        )
    }

    override fun summaryWordWidth(
        identity: String,
        summary: String,
    ): Int = summaryText(identity, summary, 1).longestWordWidth()

    override fun isSelected(item: RailItem): Boolean = nodesByKey[item.key]?.let(state::isSelected) == true

    override fun select(item: RailItem) {
        nodesByKey[item.key]?.let(state::select)
    }

    companion object {
        fun defaultWidth(
            depth: Int,
            zoom: Double,
        ) = DocumentColumnsPanel.defaultWidth(depth, zoom)

        internal fun accent(topLevel: String): Color = DocumentColumnsPanel.accent(topLevel)
    }
}

/**
 * A unified patch painted as editor-styled lines with old and new line numbers. It paints only the visible rows, so a long
 * document of many files stays cheap; very long patches stop at [MAX_LINES] and link to the full diff.
 */
internal class PatchView(
    patch: String,
    private val viewWidth: Int,
    private val zoom: Double,
) : JComponent() {
    private enum class Kind { CONTEXT, ADDED, REMOVED, HUNK, NOTE }

    private class Line(
        val text: String,
        val kind: Kind,
        val old: Int?,
        val new: Int?,
        val source: String = "",
    )

    private var initialized = false
    private val lines: List<Line>
    val hiddenLines: Int
    private val scheme get() = EditorColorsManager.getInstance().globalScheme
    private lateinit var lineFont: Font
    private lateinit var metrics: FontMetrics
    private var lineHeight = 0
    private var pad = 0
    private var numberWidth = 0

    init {
        // Only the painted lines are split and parsed; the rest of a huge patch is just counted.
        val all = ArrayList<String>(minOf(MAX_LINES, 64))
        var start = 0
        while (start < patch.length && all.size < MAX_LINES) {
            val end = patch.indexOf('\n', start).let { if (it < 0) patch.length else it }
            all += patch.substring(start, end)
            start = end + 1
        }
        // A final separator ends the last line rather than starting an empty one, as with split and dropping the empty tail.
        var remaining = 0
        if (start < patch.length) {
            var at = patch.indexOf('\n', start)
            while (at >= 0) {
                remaining++
                at = patch.indexOf('\n', at + 1)
            }
            if (!patch.endsWith('\n')) remaining++
        }
        var old = 0
        var new = 0
        var inHunk = false
        val parsed =
            all.map { raw ->
                val text = raw.replace("\t", "    ")
                val hunk = HUNK.find(raw)
                when {
                    hunk != null -> {
                        old = hunk.groupValues[1].toInt()
                        new = hunk.groupValues[2].toInt()
                        inHunk = true
                        Line(text, Kind.HUNK, null, null)
                    }
                    !inHunk || raw.startsWith("[") || raw.startsWith("\\") -> Line(text, Kind.NOTE, null, null)
                    raw.startsWith("+") -> Line(text, Kind.ADDED, null, new++, raw.drop(1))
                    raw.startsWith("-") -> Line(text, Kind.REMOVED, old++, null, raw.drop(1))
                    else -> Line(text, Kind.CONTEXT, old++, new++, raw.drop(1))
                }
            }
        lines = parsed
        hiddenLines = remaining
        refreshMetrics()
        initialized = true
    }

    override fun updateUI() {
        super.updateUI()
        if (initialized) refreshMetrics()
    }

    private fun refreshMetrics() {
        val currentScheme = scheme
        lineFont = currentScheme.getFont(EditorFontType.PLAIN).deriveFont((currentScheme.editorFontSize2D * zoom).toFloat())
        metrics = getFontMetrics(lineFont)
        lineHeight = metrics.height
        pad = (JBUI.scale(4) * zoom).roundToInt()
        val largest = lines.maxOfOrNull { maxOf(it.old ?: 0, it.new ?: 0) } ?: 0
        numberWidth =
            if (lines.none { it.old != null || it.new != null }) {
                0
            } else {
                metrics.stringWidth("0".repeat(maxOf(3, largest.toString().length)))
            }
        font = lineFont
        val gutter = if (numberWidth == 0) 0 else 2 * numberWidth + 3 * pad
        val contentWidth = (lines.maxOfOrNull { metrics.stringWidth(it.text) } ?: 0) + gutter + 2 * pad
        preferredSize = Dimension(maxOf(viewWidth, contentWidth), maxOf(lines.size, 1) * lineHeight + 2 * pad)
        revalidate()
        repaint()
    }

    val lineCount: Int get() = lines.size

    fun enableNavigation(
        project: Project?,
        file: PatchSource,
    ) {
        ReviewCodeNavigation.install(this, project) { point ->
            val index = if (point.y < pad) -1 else (point.y - pad) / lineHeight
            val row = lines.getOrNull(index)
            val gutter = if (numberWidth == 0) 0 else 2 * numberWidth + 3 * pad
            val column =
                row?.let {
                    ReviewCodeNavigation.columnAt(it.source, point.x - gutter - pad - metrics.stringWidth(" "), metrics::stringWidth)
                }
            val before = row?.kind == Kind.REMOVED
            val line = if (before) row.old else row?.new
            val text = if (before) file.before else file.after
            if (column == null || line == null || text == null) {
                null
            } else {
                ReviewCodeLocation(
                    if (before) file.previousPath ?: file.path else file.path,
                    text,
                    line,
                    column,
                    if (before && file.previousPath != null) null else file.absolutePath,
                    if (before) dev.insight.agent.SourceSide.BEFORE else dev.insight.agent.SourceSide.AFTER,
                    reviewFile = file as? ReviewFile,
                )
            }
        }
    }

    override fun paintComponent(g: Graphics) {
        val g2 = g.create() as Graphics2D
        try {
            UISettings.setupAntialiasing(g2)
            g2.font = lineFont
            g2.color = scheme.defaultBackground
            g2.fillRect(0, 0, width, height)
            val clip = g2.clipBounds ?: java.awt.Rectangle(0, 0, width, height)
            val gutter = if (numberWidth == 0) 0 else 2 * numberWidth + 3 * pad
            val from = ((clip.y - pad) / lineHeight).coerceAtLeast(0)
            val to = ((clip.y + clip.height - pad) / lineHeight + 1).coerceAtMost(lines.size)
            if (lines.isEmpty()) {
                g2.color = UIUtil.getContextHelpForeground()
                g2.drawString("No textual changes", pad, pad + metrics.ascent)
            }
            for (index in from until to) {
                val line = lines[index]
                val top = pad + index * lineHeight
                background(line.kind)?.let {
                    g2.color = it
                    g2.fillRect(0, top, width, lineHeight)
                }
                val baseline = top + metrics.ascent
                if (gutter > 0) {
                    g2.color = UIUtil.getContextHelpForeground()
                    line.old?.let { g2.drawString(it.toString(), pad + numberWidth - metrics.stringWidth(it.toString()), baseline) }
                    line.new?.let { g2.drawString(it.toString(), 2 * pad + 2 * numberWidth - metrics.stringWidth(it.toString()), baseline) }
                }
                g2.color =
                    when (line.kind) {
                        Kind.HUNK, Kind.NOTE -> UIUtil.getContextHelpForeground()
                        else -> scheme.defaultForeground
                    }
                // The containing viewport scrolls horizontally to reveal long lines.
                g2.drawString(line.text, gutter + pad, baseline)
            }
        } finally {
            g2.dispose()
        }
    }

    private fun background(kind: Kind): Color? =
        when (kind) {
            Kind.ADDED -> scheme.getAttributes(DiffColors.DIFF_INSERTED)?.backgroundColor ?: JBColor(0xDDF5E3, 0x2D4535)
            Kind.REMOVED -> scheme.getAttributes(DiffColors.DIFF_DELETED)?.backgroundColor ?: JBColor(0xF9DEDE, 0x4D3134)
            Kind.HUNK -> JBColor(0xEEF2F8, 0x2E3239)
            else -> null
        }

    /** Test hook: the painted rows as `kind old new text`. */
    internal fun describe(): List<String> = lines.map { "${it.kind.name.lowercase()} ${it.old ?: "-"} ${it.new ?: "-"} ${it.text}" }

    companion object {
        const val MAX_LINES = 400
        private val HUNK = Regex("""^@@ -(\d+)(?:,\d+)? \+(\d+)(?:,\d+)? @@""")
    }
}
