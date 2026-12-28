package dev.insight.review.ui

import com.intellij.ide.ui.UISettings
import com.intellij.openapi.diff.DiffColors
import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.openapi.editor.colors.EditorFontType
import com.intellij.openapi.project.Project
import com.intellij.ui.JBColor
import com.intellij.ui.awt.RelativePoint
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.insight.agent.SourceSide
import dev.insight.model.PatchSource
import dev.insight.model.ReviewFile
import dev.insight.model.ReviewSource
import dev.insight.review.CanvasTabKey
import dev.insight.review.PatchLineKind
import dev.insight.review.RadarSeries
import dev.insight.review.ReviewCodeLocation
import dev.insight.review.ReviewSummaries
import dev.insight.review.ReviewSummaryTree
import dev.insight.review.ReviewTopics
import dev.insight.review.ReviewVocabulary
import dev.insight.review.ReviewedFiles
import dev.insight.review.SummaryNode
import dev.insight.review.TopicMode
import dev.insight.review.TopicNode
import dev.insight.review.TopicOutline
import dev.insight.review.TopicRailSummaries
import dev.insight.review.TreeRailMode
import dev.insight.review.buildTopicSummaryTree
import dev.insight.review.fuzzyMatches
import dev.insight.review.topicOutline
import dev.insight.review.topicReadingSummaries
import java.awt.Color
import java.awt.Dimension
import java.awt.Font
import java.awt.FontMetrics
import java.awt.Graphics
import java.awt.Graphics2D
import javax.swing.JComponent
import javax.swing.JPopupMenu
import javax.swing.text.JTextComponent
import kotlin.math.roundToInt

/** What the canvas shows for a tab's topics: the labels so far, the summaries beside each file, and whether a turn can run. */
internal data class TopicsCard(
    val topics: ReviewTopics,
    val summaries: ReviewSummaries,
    val canRun: Boolean,
    val topicSummaries: ReviewSummaries = ReviewSummaries(buildTopicSummaryTree(topics)),
    /** Editor pages to show. An embedded card can use its own selector instead. */
    val pages: Set<CanvasTabKey.TopicViewPage> = emptySet(),
) {
    /** What the hierarchy shows and traces; built once per card. */
    val reading: ReviewSummaries by lazy { topicReadingSummaries(topicSummaries, summaries) }
}

/**
 * The document reads every file in topic order; the hierarchy reads the topics left to right with each file's summary; the
 * radar compares how many lines the topics at the picked level hold; the tree reads each topic and its summary left to right,
 * unfolding to its subtopics and files.
 */
internal typealias ChangeTopicsMode = TopicMode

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

    fun unfoldSubtree(
        node: TopicNode,
        outline: TopicOutline,
    ) {
        val foldedTopics = folds
        for (topic in outline.nodes) {
            if (topic.level >= node.level && topic.first >= node.first && topic.last <= node.last) {
                foldedTopics -= key(topic)
            }
        }
    }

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
    /** The review's callbacks a Context picker opened on a file or declaration carries into other views. */
    val contextHost: AtomsContextHost = AtomsContextHost(),
    /** Links the paths, line references and symbols of the summary [String] of the entry with the reading identity [String] in the text; null leaves them plain. */
    val textLinks: ((JTextComponent, String, String) -> Unit)? = null,
) {
    /** Links what the summary [text] of [identity] refers to; call before [installEntryMenu] so the link menu holds the entry's items. */
    fun installTextLinks(
        area: JTextComponent,
        identity: String,
        text: String,
    ) = textLinks?.invoke(area, identity, text)

    fun installEntryMenu(
        component: JComponent,
        identity: String,
        at: RelativePoint? = null,
        unfoldAll: (() -> Unit)? = null,
    ) {
        if (entryMenu == null && unfoldAll == null) return
        installSummaryEntryMenu(component) {
            (entryMenu?.invoke(identity) ?: JPopupMenu()).also { menu ->
                menu.anchorContextItems(at)
                unfoldAll?.let(menu::addUnfoldAll)
            }
        }
    }
}

/**
 * The review read as one document, like an article with its topic rail: every file in topic order down the middle,
 * its summary in the left margin and the topic hierarchy on the right, broad topics outermost. Each rail card spans exactly
 * the diffs of its files, and a summary shows in the margin while its file or card is hovered or was clicked.
 */
internal class ChangeTopicsPanel(
    card: TopicsCard,
    private val state: ChangeTopicsViewState,
    private val actions: ChangeTopicActions,
    vocabulary: ReviewVocabulary = ReviewVocabulary.DIFF,
    project: Project? = null,
    memory: CameraMemory = CameraMemory(),
) : DocumentColumnsPanel(vocabulary, project, memory) {
    val outline = state.outline(card)
    private val nodesByKey = outline.nodes.associateBy { "${it.level}:${it.identity}" }
    private val reading = card.reading
    private val readingIds = reading.tree.nodes.associate { it.identity to it.id }
    private val wordWeights = SummaryWordWeights(reading)

    init {
        // Files awaiting a topic still get a placeholder in the leaf column.
        val depth = maxOf(state.railDepth(outline), if (outline.pending != null) 1 else 0)
        // A topic reads its own summary, else the summary of exactly its files, as in the hierarchy.
        val items = topicDocumentRailItems(outline, depth, TreeRailMode.TOPICS, TopicRailSummaries(reading), "Topic summary")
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
        layoutDocument(outline.files, card.summaries.fileTexts, items, depth, loaded = state.documentFiles) { next ->
            state.documentFiles = next
            actions.refresh()
        }
    }

    /** A rail card, file section, or margin note offers the same entry actions as the hierarchy. */
    override fun installEntryMenu(
        component: JComponent,
        target: EntryTarget,
    ) = installEntryMenu(component, target, null)

    /** As above; a menu opened from a pointer event opens its Context picker at [at], not at a corner of the canvas. */
    override fun installEntryMenu(
        component: JComponent,
        target: EntryTarget,
        at: RelativePoint?,
    ) {
        val identity =
            when (target) {
                is EntryTarget.OfItem -> nodesByKey[target.item.key]?.let(ChangeTopicsViewState::identity)
                is EntryTarget.OfFile -> "file:${target.file.path}"
                is EntryTarget.OfPart -> "file:${target.part.file.path}"
            } ?: return
        actions.installEntryMenu(component, identity, at)
    }

    /** A topic's reading identity names its card. */
    override fun revealItem(target: String): RailItem? =
        outline.nodes
            .firstOrNull { ChangeTopicsViewState.identity(it) == target }
            ?.let { node -> super.revealItem("${node.level}:${node.identity}") }
            ?: super.revealItem(target)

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
            if (summary != null) actions.installTextLinks(area as JTextComponent, readingIdentity, summary)
            if (summary != null) installWordTracing(area as JTextComponent, readingIdentity, summary, state, actions.trace)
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
        internal fun accent(topLevel: String): Color = DocumentColumnsPanel.accent(topLevel)
    }
}

/**
 * A unified patch painted as editor-styled lines with old and new line numbers. It paints only the visible rows, so a long
 * document of many files stays cheap; very long patches stop at [maxLines] ([MAX_LINES] by default) and link to the full diff.
 *
 * A [window] of 1-based patch rows shows only those rows, after the nearest hunk header above them so their line numbers
 * read in context; the rows before it are parsed for the numbers but not shown. [highlighted] patch rows are marked as cited.
 */
internal class PatchView(
    patch: String,
    private val viewWidth: Int,
    private val zoom: Double,
    window: IntRange? = null,
    private val highlighted: Set<Int> = emptySet(),
    maxLines: Int = MAX_LINES,
    index: PatchLineIndex? = null,
) : JComponent() {
    private enum class Kind { CONTEXT, ADDED, REMOVED, HUNK, NOTE }

    private class Line(
        val text: String,
        val kind: Kind,
        val old: Int?,
        val new: Int?,
        val source: String = "",
        /** The 1-based row of this line in the patch. */
        val row: Int = 0,
    )

    /** The whole patch from its first row, up to [MAX_LINES] lines; keeps the original signature for existing callers. */
    constructor(patch: String, viewWidth: Int, zoom: Double) : this(patch, viewWidth, zoom, null)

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
        if (index != null) {
            fun lineFromIndex(i: Int): Line {
                val raw = index.rawLine(i)
                val text = raw.replace("\t", "    ")
                val kind =
                    when (index.kind(i)) {
                        PatchLineKind.CONTEXT -> Kind.CONTEXT
                        PatchLineKind.ADDED -> Kind.ADDED
                        PatchLineKind.REMOVED -> Kind.REMOVED
                        PatchLineKind.HUNK -> Kind.HUNK
                        PatchLineKind.NOTE -> Kind.NOTE
                    }
                val source = if (kind == Kind.ADDED || kind == Kind.REMOVED || kind == Kind.CONTEXT) raw.drop(1) else ""
                return Line(text, kind, index.oldLine(i), index.newLine(i), source, row = i + 1)
            }
            if (window == null) {
                val count = minOf(index.lineCount, maxOf(maxLines, 0))
                lines = (0 until count).map(::lineFromIndex)
                hiddenLines = (index.lineCount - count).coerceAtLeast(0)
            } else {
                val from = (window.first - 1).coerceIn(0, index.lineCount)
                val to = window.last.coerceIn(from, index.lineCount)
                val shownCount = minOf(to - from, maxOf(maxLines, 0))
                val headerIndex =
                    if (from > 0 && (from >= to || index.kind(from) != PatchLineKind.HUNK)) index.hunkRowAt(from - 1) else -1
                val header = if (headerIndex >= 0) lineFromIndex(headerIndex) else null
                val shown = (from until from + shownCount).map(::lineFromIndex)
                lines = listOfNotNull(header) + shown
                hiddenLines = (to - from) - shownCount
            }
        } else {
            // Only the painted lines (or those up to the window) are split and parsed; the rest of a huge patch is just counted.
            val limit = window?.last ?: maxLines
            val all = ArrayList<String>(minOf(limit, 64).coerceAtLeast(0))
            var start = 0
            while (start < patch.length && all.size < limit) {
                val end = patch.indexOf('\n', start).let { if (it < 0) patch.length else it }
                all += patch.substring(start, end)
                start = end + 1
            }
            // A final separator ends the last line rather than starting an empty one, as with split and dropping the empty tail.
            var remaining = 0
            if (window == null && start < patch.length) {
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
                all.mapIndexed { rowIndex, raw ->
                    val text = raw.replace("\t", "    ")
                    val hunk = HUNK.find(raw)
                    val row = rowIndex + 1
                    when {
                        hunk != null -> {
                            old = hunk.groupValues[1].toInt()
                            new = hunk.groupValues[2].toInt()
                            inHunk = true
                            Line(text, Kind.HUNK, null, null, row = row)
                        }
                        !inHunk || raw.startsWith("[") || raw.startsWith("\\") -> Line(text, Kind.NOTE, null, null, row = row)
                        raw.startsWith("+") -> Line(text, Kind.ADDED, null, new++, raw.drop(1), row)
                        raw.startsWith("-") -> Line(text, Kind.REMOVED, old++, null, raw.drop(1), row)
                        else -> Line(text, Kind.CONTEXT, old++, new++, raw.drop(1), row)
                    }
                }
            if (window == null) {
                lines = parsed
                hiddenLines = remaining
            } else {
                val from = (window.first - 1).coerceIn(0, parsed.size)
                val inWindow = parsed.subList(from, parsed.size)
                val header =
                    if (inWindow.firstOrNull()?.kind == Kind.HUNK) null else parsed.subList(0, from).lastOrNull { it.kind == Kind.HUNK }
                val shown = inWindow.take(maxOf(maxLines, 0))
                lines = listOfNotNull(header) + shown
                hiddenLines = inWindow.size - shown.size
            }
        }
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

    val rowHeight: Int get() = lineHeight

    /**
     * Patch rows ([rows] is 1-based) filled with [color] behind their text. A banded row has the band over the plain editor
     * background instead of the added or removed one, so a color looks the same on both sides of a diff; the last band wins.
     */
    internal class RowBand(
        val rows: IntRange,
        val color: Color,
    )

    internal var bands: List<RowBand> = emptyList()
        set(value) {
            field = value
            repaint()
        }

    /** The top of patch row [row] (1-based) in this view's pixels, for a view of the whole patch. */
    internal fun rowTop(row: Int): Int = pad + (row - 1) * lineHeight

    /** The patch row (1-based) at [y] in this view's pixels, if any, for a view of the whole patch. */
    internal fun rowAt(y: Int): Int? = if (y < pad) null else ((y - pad) / lineHeight + 1).takeIf { it <= lines.size }

    /** Paints each line as a bar of its indentation and length instead of text, for overviews too small to read. */
    internal var simplified = false

    /** Paints this view into [g] (in this view's pixels), for hosts that draw it under their own transform. */
    internal fun paintTo(g: Graphics) = paintComponent(g)

    /** The code location at a point in this view's pixels, once navigation is enabled; for hosts that paint this view. */
    internal var locator: ((java.awt.Point) -> ReviewCodeLocation?)? = null
        private set

    fun enableNavigation(
        project: Project?,
        file: PatchSource,
    ) {
        locator = { point -> location(file, point) }
        ReviewCodeNavigation.install(this, project) { point -> location(file, point) }
    }

    private fun location(
        file: PatchSource,
        point: java.awt.Point,
    ): ReviewCodeLocation? =
        point.let { point ->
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
            val charWidth = metrics.charWidth('m').toDouble()
            val plain = scheme.defaultForeground
            val bar = Color(plain.red, plain.green, plain.blue, BAR_ALPHA)
            val shownBands = bands.filter { it.rows.first <= to && it.rows.last > from }
            for (index in from until to) {
                val line = lines[index]
                val top = pad + index * lineHeight
                (shownBands.lastOrNull { line.row in it.rows }?.color ?: background(line.kind))?.let {
                    g2.color = it
                    g2.fillRect(0, top, width, lineHeight)
                }
                if (line.row in highlighted) {
                    val selection = UIUtil.getListSelectionBackground(false)
                    g2.color = Color(selection.red, selection.green, selection.blue, HIGHLIGHT_ALPHA)
                    g2.fillRect(0, top, width, lineHeight)
                    g2.color = JBUI.CurrentTheme.Focus.focusColor()
                    g2.fillRect(0, top, maxOf(pad / 2, 2), lineHeight)
                }
                if (simplified) {
                    val indent = line.text.indexOfFirst { !it.isWhitespace() }
                    if (indent < 0) continue
                    val barHeight = (lineHeight / 2).coerceAtLeast(1)
                    g2.color = bar
                    g2.fillRect(
                        gutter + pad + (indent * charWidth).roundToInt(),
                        top + (lineHeight - barHeight) / 2,
                        ((line.text.trimEnd().length - indent) * charWidth).roundToInt().coerceAtLeast(1),
                        barHeight,
                    )
                    continue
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

    /** Test hook: the 1-based patch rows shown, in order, and those marked as cited. */
    internal fun shownRows(): List<Int> = lines.map { it.row }

    internal fun highlightedRows(): List<Int> = lines.map { it.row }.filter { it in highlighted }

    companion object {
        const val MAX_LINES = 400
        private const val BAR_ALPHA = 90
        private const val HIGHLIGHT_ALPHA = 150
        private val HUNK = Regex("""^@@ -(\d+)(?:,\d+)? \+(\d+)(?:,\d+)? @@""")
    }
}
