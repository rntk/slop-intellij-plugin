package dev.insight.review.ui

import com.intellij.openapi.util.Key
import com.intellij.ui.ClientProperty
import com.intellij.ui.JBColor
import com.intellij.ui.awt.RelativePoint
import dev.insight.InsightBundle
import dev.insight.review.ReviewSummaries
import dev.insight.review.ReviewSummaryTree
import dev.insight.review.SummaryKind
import dev.insight.review.SummaryNode
import java.awt.Color
import java.awt.Cursor
import java.awt.Point
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.JComponent
import javax.swing.JMenu
import javax.swing.JMenuItem
import javax.swing.JPopupMenu
import javax.swing.SwingUtilities
import javax.swing.text.DefaultHighlighter
import javax.swing.text.JTextComponent
import javax.swing.text.SimpleAttributeSet
import javax.swing.text.StyleConstants
import javax.swing.text.StyledDocument

/**
 * The current trace and hover echo of one card's summaries. Every word context comes from the summaries' own citations
 * ([links]), so hovering and searching never need a request. [traceRoot] is false where the root summary is not shown.
 */
internal abstract class SummaryTraceState(
    private val traceRoot: Boolean = true,
) {
    var tracing: SummaryTracing? = null
    open val resultTrace: SummaryTrace? get() = tracing?.trace

    /** A node to scroll into view once the card is laid out again. */
    var reveal: String? = null

    private var rowBudget = HIERARCHY_PAGE_ROWS
    private var budgetScope: Any? = null

    /**
     * The cards the hierarchy of [scope] may place. Panels are rebuilt often, so the budget lives here: it grows by a page
     * with [showMoreRows] and starts over when [scope] (the level, searches and the like) changes.
     */
    fun rowBudget(scope: Any?): Int {
        if (scope != budgetScope) {
            budgetScope = scope
            rowBudget = HIERARCHY_PAGE_ROWS
        }
        return rowBudget
    }

    fun showMoreRows() {
        rowBudget += HIERARCHY_PAGE_ROWS
    }

    /** Grows the budget, in whole pages, to hold [rows] cards, so a traced entry beyond it is placed. */
    fun ensureRows(rows: Int) {
        val page = HIERARCHY_PAGE_ROWS
        if (rows > rowBudget) rowBudget = (rows + page - 1) / page * page
    }

    /** The segments linked to the last hover or selection, shown in the same color in the summaries below and above it. */
    var echo: SummaryEcho? = null
        private set

    /** Set by the session that owns this state: the citations of the current summaries, and how to repaint in place. */
    var links: () -> SummaryLinks? = { null }
    var echoChanged: () -> Unit = {}

    /** Set by the owning session: opens, selects and scrolls to the file or folder [String] that a context cites. */
    var goTo: (SummaryContext, SummaryKind, String) -> Unit = { _, _, _ -> }

    /**
     * Opens the Context picker for a file or folder summary that a word's context cites, over the component at the point; set by
     * the host that knows the review's sources, null leaves Context… out of the word menu's To file and To directory entries.
     */
    var pickNode: ((SummaryNode, JComponent, RelativePoint) -> Unit)? = null

    /**
     * Echoes the segments of [identity]'s summary that hold [words]: every segment they cite below, at any depth, and every
     * segment above that cites them. Repaints only when that changes.
     */
    fun echo(
        identity: String,
        words: Collection<SummaryWord>,
        selection: Boolean = false,
    ) {
        val links = links() ?: return clearEcho()
        val node = links.node(identity) ?: return clearEcho()
        val segments = links.segmentsOf(node.id, words.filter { it.meaningful })
        if (segments.isEmpty()) return clearEcho()
        val current = echo
        if (current != null && current.identity == identity && current.segments == segments && current.selection == selection) return
        val refs = segments.map { SegmentRef(node.id, it) }
        val ranges = HashMap<String, MutableList<IntRange>>()
        for (ref in links.descendants(refs) + links.ancestors(refs)) {
            val range =
                links.summaries
                    .summary(ref.id)
                    ?.ranges
                    ?.getOrNull(ref.segment) ?: continue
            ranges.getOrPut(links.summaries.tree[ref.id].identity) { mutableListOf() } += range
        }
        echo = SummaryEcho(identity, segments, ranges, selection)
        echoChanged()
    }

    /** Clears the echo; with [identity], only a selection's echo from that summary. */
    fun clearEcho(identity: String? = null) {
        val current = echo ?: return
        if (identity != null && (current.identity != identity || !current.selection)) return
        echo = null
        echoChanged()
    }

    /** The context of [word] in [identity]'s [summary]: the words of the cited segment it lies in, if any. */
    fun cached(
        identity: String,
        summary: String,
        word: Int,
    ): SummaryContext? {
        val links = links() ?: return null
        val node = links.node(identity)?.takeIf { links.summaries.text(it.id) == summary } ?: return null
        return links.context(node, word)
    }

    /** Whether [node]'s summary takes part in tracing: every summary, except the root where it is not shown. */
    fun traced(node: SummaryNode): Boolean = traceRoot || node.kind != SummaryKind.ROOT

    /** A trace stays only while the traced summary is unchanged; matches whose node is gone are dropped. */
    fun retain(summaries: ReviewSummaries) {
        val current = tracing ?: return
        val nodes = summaries.tree.nodes.associateBy { it.identity }
        val node = nodes[current.identity]
        tracing =
            if (node == null || summaries.text(node.id) != current.summary) {
                null
            } else {
                current.copy(trace = current.trace?.let { trace -> trace.copy(matches = trace.matches.filter { it.identity in nodes }) })
            }
    }

    /** Opens the levels between the traced summary and its related ones, so every match is visible, and selects the best. */
    abstract fun showTrace(
        tree: ReviewSummaryTree,
        trace: SummaryTrace,
    )

    /** Clears the current word context and result decorations. */
    open fun clearTrace() {
        tracing = null
        echo = null
    }
}

/**
 * The [segments] of [identity]'s summary under the pointer or selection, and the character [ranges], by node identity, of
 * every segment linked to them in the summaries below and above; [selection] when selected by hand.
 */
internal data class SummaryEcho(
    val identity: String,
    val segments: List<Int>,
    val ranges: Map<String, List<IntRange>>,
    val selection: Boolean,
)

/**
 * The nodes a trace marks: the traced one, every node on the way down to a related one, and the related ones. [open] must be
 * expanded for every match to show; [fold] are related branches with no related node beneath, which a hierarchy folds so
 * their own summary shows beside them.
 */
internal class TracePath(
    val traced: String,
    val path: Set<String>,
    val open: Set<String>,
    val fold: Set<String>,
)

internal fun tracePath(
    tree: ReviewSummaryTree,
    trace: SummaryTrace,
): TracePath? {
    val byIdentity = tree.nodes.associateBy { it.identity }
    val traced = byIdentity[trace.identity] ?: return null
    val path = linkedSetOf(traced.identity)
    val open = hashSetOf<String>()
    for (match in trace.related) {
        val node = byIdentity[match.identity] ?: continue
        val above = generateSequence(node.parent) { tree[it].parent }.map(tree::get).toList()
        val toTraced = above.indexOfFirst { it.id == traced.id }.takeIf { it >= 0 } ?: continue
        path += node.identity
        above.take(toTraced + 1).forEach {
            path += it.identity
            open += it.identity
        }
    }
    val fold =
        trace.related.mapNotNullTo(hashSetOf()) { match ->
            match.identity.takeIf { it in path && it !in open && byIdentity[it]?.let(::isFolderBranch) == true }
        }
    return TracePath(traced.identity, path, open, fold)
}

/** How a trace marks a hierarchy card: its traced summary, a node on the way to a match, or a match. */
internal enum class TraceMark { TRACED, PATH, RELATED, BEST }

/** The marks of [trace] by node identity. */
internal fun traceMarks(
    tree: ReviewSummaryTree,
    trace: SummaryTrace?,
): Map<String, TraceMark> {
    val path = trace?.let { tracePath(tree, it) } ?: return emptyMap()
    val related = trace.related.map { it.identity }.toSet()
    return path.path.associateWith { identity ->
        when {
            identity == trace.best?.identity -> TraceMark.BEST
            identity in related -> TraceMark.RELATED
            identity == path.traced -> TraceMark.TRACED
            else -> TraceMark.PATH
        }
    }
}

/** Colors of word tracing, shared by the outline and both hierarchies. */
internal object TraceStyle {
    /** Shared foreground for the hovered passage and every linked summary passage. */
    val HOVER_TEXT = JBColor(Color(0x006B76), Color(0x6ACBD4))
    val CONTEXT_WORD = JBColor(Color(0xD6E8FF), Color(0x2F4A6B))
    val BEST_MATCH = JBColor(Color(0xFFF1C2), Color(0x4A4126))
    val RELATED = JBColor(Color(0xEEF5FF), Color(0x2B3545))
    val MATCH_TEXT = JBColor(Color(0x8A6100), Color(0xD9B44A))

    /** The words of a match that continue the search below it, clicked to follow it. */
    val TRAIL_WORD = JBColor(Color(0xCDEFC4), Color(0x2F5A33))

    /** The outline of the traced card and every card on the way to a match. */
    val PATH = JBColor(Color(0xE0A800), Color(0xC9A227))
}

internal fun matchLabel(
    match: SummaryMatch,
    trace: SummaryTrace,
): String =
    (if (match.identity == trace.best?.identity) "● Best match for “${trace.query}”" else "● Cited by “${trace.query}”") +
        " · " + levelsBelow(match)

/** "1 level below", "2 levels below". */
internal fun levelsBelow(match: SummaryMatch): String = "${match.levelsBelow} level${if (match.levelsBelow == 1) "" else "s"} below"

/**
 * Moving the pointer over a word of [summary] immediately shows its context: the words of the cited segment it lies in. A
 * left click on such a word does not search, so the reader can place the caret or select words there; searching starts
 * only from the context menu: right-clicking a word offers searches for its whole segment, that word alone, and selected
 * text. The traced word and its context share a text color with their related passages. A click beside the words calls [select]. With
 * [searchSelection], right-clicking selected text offers to search for it. With [searchTab], both menus also offer Search
 * tab, which searches in a new tab of its own. With [follow], a summary the current search found related marks the words
 * that continue it, and clicking one, or choosing Search on it, searches further down from them.
 * [click] overrides left clicks for views with a summary reader; [entryMenu] adds navigation to the word menu.
 * Hovering a word, or selecting text, echoes its segments: the segments they cite in the summaries below, at any depth,
 * and the segments citing them in the summaries above, up to the root.
 */
internal fun installWordTracing(
    area: JTextComponent,
    identity: String,
    summary: String,
    state: SummaryTraceState,
    trace: (String, Int, Boolean) -> Unit,
    searchSelection: ((String, Int, Int) -> Unit)? = null,
    searchTab: ((SummaryContext) -> Unit)? = null,
    follow: ((SummaryContext) -> Unit)? = null,
    click: ((MouseEvent) -> Unit)? = null,
    entryMenu: (() -> JPopupMenu)? = null,
    select: () -> Unit = {},
) {
    val words = SummaryWord.split(summary)

    fun tracing() = state.tracing?.takeIf { it.identity == identity && it.summary == summary }

    fun trail() =
        follow?.let {
            state.resultTrace
                ?.related
                ?.firstOrNull { it.identity == identity }
                ?.next
                ?.takeIf { it.summary == summary }
        }
    val highlights = mutableListOf<Any>()
    val document = area.document as? StyledDocument

    // Preserve each word's normal color, including reviewed text, without changing font metrics.
    fun colors() =
        document?.let { doc ->
            Array(doc.length) {
                StyleConstants.getForeground(doc.getCharacterElement(it).attributes)
            }
        }
    var originalColors = colors()
    var coloredOffsets = emptySet<Int>()
    var painted: SummaryTracing? = null
    var paintedTrail: SummaryContext? = null
    var paintedEcho: List<IntRange>? = null

    fun updateHighlights(resetColors: Boolean) {
        // Review decoration has replaced all foregrounds; capture its new baseline before applying hover colors.
        if (resetColors) {
            originalColors = colors()
            coloredOffsets = emptySet()
        }
        val current = tracing()
        val next = trail()
        val echo = state.echo?.ranges?.get(identity)
        if (!resetColors && current === painted && next === paintedTrail && echo == paintedEcho) return
        painted = current
        paintedTrail = next
        paintedEcho = echo
        highlights.forEach(area.highlighter::removeHighlight)
        highlights.clear()

        fun mark(
            start: Int,
            end: Int,
            color: Color,
        ) {
            if (start < end && end <= area.document.length) {
                highlights += area.highlighter.addHighlight(start, end, DefaultHighlighter.DefaultHighlightPainter(color))
            }
        }
        // Only words are emphasized; spaces and punctuation keep their original style.
        val emphasized =
            echo
                ?.let { ranges ->
                    words.filter { word -> ranges.any { word.start <= it.last && word.end > it.first } }
                }.orEmpty() + current?.context?.context.orEmpty()
        val offsets = emphasized.flatMap { it.start until it.end }.toSet()
        val baseline = originalColors
        if (document != null && baseline != null) {
            val changed = ((coloredOffsets - offsets) + (offsets - coloredOffsets)).sorted()
            var index = 0
            while (index < changed.size) {
                val start = changed[index]
                val color = if (start in offsets) TraceStyle.HOVER_TEXT else baseline[start]
                var end = start + 1
                index++
                while (index < changed.size &&
                    changed[index] == end &&
                    (if (end in offsets) TraceStyle.HOVER_TEXT else baseline[end]) == color
                ) {
                    end++
                    index++
                }
                val attributes = SimpleAttributeSet().apply { StyleConstants.setForeground(this, color) }
                document.setCharacterAttributes(start, end - start, attributes, false)
            }
        }
        coloredOffsets = offsets
        next?.context?.forEach { mark(it.start, it.end, TraceStyle.TRAIL_WORD) }
    }
    ClientProperty.put(area, WORD_TRACING_UPDATE, ::updateHighlights)
    updateHighlights(false)

    /** The word of [candidates] under [point]: the nearest offset is not enough, the pointer must be on the word itself. */
    fun hit(
        point: Point,
        candidates: (SummaryWord) -> Boolean,
    ): SummaryWord? {
        val offset = area.viewToModel2D(point)
        val word = words.firstOrNull { offset in it.start..it.end }?.takeIf(candidates) ?: return null
        val start = area.modelToView2D(word.start) ?: return null
        val end = area.modelToView2D(word.end) ?: return null
        val onLine = point.y >= start.y && point.y <= end.maxY
        val inWord =
            if (start.y ==
                end.y
            ) {
                point.x >= start.x && point.x <= end.x
            } else {
                point.y <= start.maxY &&
                    point.x >= start.x ||
                    point.y >= end.y &&
                    point.x <= end.x
            }
        return word.takeIf { onLine && inWord }
    }

    fun wordAt(point: Point): SummaryWord? = hit(point) { it.meaningful && state.cached(identity, summary, it.index) != null }

    /** The search to follow when [point] is on one of the words that continue it. */
    fun trailAt(point: Point): SummaryContext? =
        trail()?.takeIf { next ->
            hit(point) { word ->
                next.context.any { it.index == word.index }
            } != null
        }

    fun highlighted(word: SummaryWord) =
        tracing()?.let { current ->
            val context = state.cached(identity, summary, word.index) ?: return@let false
            current.context.context == context.context && current.context.query == context.query
        } == true

    fun JPopupMenu.addSearchTab(context: SummaryContext?) {
        if (searchTab == null) return
        add(
            JMenuItem("Search tab").apply {
                name = "search-tab"
                isEnabled = context != null
                toolTipText = context?.let { "Show what “${it.query}” cites in a new tab that hides everything else" }
                    ?: "Show what a part of this summary cites in a new tab"
                addActionListener { context?.let(searchTab) }
            },
        )
    }

    /** Where a keyboard-opened menu anchors: the caret, or the start of the text. */
    fun caretPoint(): Point =
        runCatching { area.modelToView2D(area.caretPosition)?.bounds?.let { Point(it.x, it.y + it.height) } }.getOrNull()
            ?: Point(0, area.height)

    /** To file and To directory: one item for a single cited file or folder, else a submenu naming each. */
    fun JPopupMenu.addGoTo(
        context: SummaryContext,
        point: Point?,
    ) {
        val links = state.links() ?: return
        val node = links.node(identity)?.takeIf { links.summaries.text(it.id) == summary } ?: return
        for ((kind, key, noun) in listOf(Triple(SummaryKind.FILE, "file", "file"), Triple(SummaryKind.DIRECTORY, "directory", "folder"))) {
            val targets = links.targets(node.id, context, kind)
            val label = "To $key"

            fun item(
                text: String,
                target: SummaryNode,
            ) = JMenuItem(text).apply {
                toolTipText = "Open, highlight and scroll to the $noun ${target.path} that “${context.query}” cites"
                addActionListener { state.goTo(context, kind, target.identity) }
            }
            val pick = state.pickNode
            val at = RelativePoint(area, point ?: caretPoint())

            fun contextItem(
                text: String,
                target: SummaryNode,
            ) = JMenuItem(text).apply {
                toolTipText = "Pick the $noun ${target.path} that “${context.query}” cites as context for chat, Git or another view"
                addActionListener { pick?.invoke(target, area, at) }
            }
            val contextLabel = InsightBundle.message("action.Insight.PickContext.text")
            when (targets.size) {
                0 -> continue
                1 -> {
                    add(item(label, targets.single()).apply { name = "to-$key" })
                    if (pick != null) {
                        val single = targets.single()
                        val shown = single.path.ifEmpty { single.label }.substringAfterLast('/')
                        add(contextItem("$contextLabel · $shown", single).apply { name = "context-$key" })
                    }
                }
                else ->
                    add(
                        JMenu(label).apply {
                            name = "to-$key"
                            toolTipText = "The ${targets.size} ${noun}s “${context.query}” cites"
                            targets.take(GO_TO_LIMIT).forEachIndexed { index, target ->
                                add(item(target.path.ifEmpty { target.label }, target).apply { name = "to-$key:$index" })
                            }
                            if (targets.size >
                                GO_TO_LIMIT
                            ) {
                                add(JMenuItem("${targets.size - GO_TO_LIMIT} more…").apply { isEnabled = false })
                            }
                        },
                    )
            }
            if (targets.size > 1 && pick != null) {
                add(
                    JMenu("$contextLabel · ${noun}s").apply {
                        name = "context-$key"
                        toolTipText = "Pick one of the ${targets.size} ${noun}s “${context.query}” cites as context"
                        targets.take(GO_TO_LIMIT).forEachIndexed { index, target ->
                            add(contextItem(target.path.ifEmpty { target.label }, target).apply { name = "context-$key:$index" })
                        }
                    },
                )
            }
        }
    }

    fun contextMenu(point: Point?): JPopupMenu? {
        // A linked summary puts the pointed link's and the selection's items first, as the report viewer does.
        val menu = JPopupMenu()
        val linkItems = summaryTextLinks(area)?.addItems(menu, point) == true
        (entryMenu?.invoke() ?: summaryEntryMenu(area)?.invoke())?.takeIf { it.componentCount > 0 }?.let { entry ->
            if (linkItems) menu.addSeparator()
            entry.components.toList().forEach(menu::add)
        }
        if (menu.componentCount > 0) menu.addSeparator()
        val start = area.selectionStart
        val end = area.selectionEnd
        // Resolve the pointed word independently of selected text so all applicable scopes remain available.
        val word =
            if (point != null) {
                hit(point) { it.meaningful }
            } else {
                (if (start == end) tracing()?.word?.let { words.getOrNull(it.index) } else null)
                    ?: words
                        .firstOrNull { (if (start != end) start else area.caretPosition) in it.start until it.end }
                        ?.takeIf { it.meaningful }
            }
        val linked = word?.let { state.cached(identity, summary, it.index) }
        val selected = selectionContext(identity, summary, start, end).takeIf { start != end }
        val next = point?.let(::trailAt)
        if (linked != null) {
            menu.add(
                JMenuItem("Search").apply {
                    name = "search-segment"
                    toolTipText = "Show what “${linked.query}” cites"
                    addActionListener { trace(identity, linked.word.index, true) }
                },
            )
        }
        if (searchSelection != null && start != end) {
            menu.add(
                JMenuItem("Search selected text").apply {
                    name = "search-selection"
                    isEnabled = selected != null
                    toolTipText =
                        selected?.let { "Show what the parts holding “${it.query}” cite" } ?: "Select text containing a meaningful word"
                    addActionListener { searchSelection(identity, start, end) }
                },
            )
        }
        if (follow != null && next != null) {
            menu.add(
                JMenuItem("Search continuation").apply {
                    name = "search-trail"
                    toolTipText = "Follow the citations further down: “${next.query}”"
                    addActionListener { follow(next) }
                },
            )
        }
        val tabContext = if (start != end) selected else next ?: linked
        if (linked != null || start != end || next != null) menu.addSearchTab(tabContext)
        (if (start != end) selected else linked)?.let { menu.addGoTo(it, point) }
        return menu.takeIf { it.componentCount > 0 }
    }
    val tooltip = area.toolTipText
    val pointer =
        object : MouseAdapter() {
            override fun mouseMoved(e: MouseEvent) {
                // A link keeps its own cursor and tooltip; see installSummaryTextLinks.
                if (summaryTextLinks(area)?.linkAt?.invoke(e.point) == true) return
                // A word that continues the search stays put on hover, so reaching it never replaces the search it belongs to.
                val next = trailAt(e.point)
                area.toolTipText = next?.let { "Click to follow the citations further down: “${it.query}”" } ?: tooltip
                if (next != null) {
                    area.cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
                    return
                }
                val word = wordAt(e.point)
                area.cursor = Cursor.getPredefinedCursor(if (word != null) Cursor.HAND_CURSOR else Cursor.TEXT_CURSOR)
                if (word != null && !highlighted(word)) trace(identity, word.index, false)
                // A manual selection keeps its echo until it is cleared.
                if (area.selectionStart != area.selectionEnd && state.echo?.let { it.identity == identity && it.selection } == true) return
                if (word != null) state.echo(identity, listOf(word))
            }

            override fun mouseClicked(e: MouseEvent) {
                if (!SwingUtilities.isLeftMouseButton(e) || e.isConsumed) return
                if (click != null) {
                    click(e)
                    return
                }
                if (e.clickCount != 1) return
                val next = trailAt(e.point)
                if (follow != null && next != null && area.selectionStart == area.selectionEnd) {
                    follow(next)
                    return
                }
                // A linked word is left alone so the click can place the caret or start a manual selection instead of searching.
                if (wordAt(e.point) == null) select()
            }

            override fun mousePressed(e: MouseEvent) = popup(e)

            override fun mouseReleased(e: MouseEvent) = popup(e)

            private fun popup(e: MouseEvent) {
                if (!e.isPopupTrigger || !area.isShowing) return
                val menu = contextMenu(e.point) ?: return
                menu.show(area, e.x, e.y)
                e.consume()
            }
        }
    ClientProperty.put(area, SELECTION_MENU) { point: Point? -> contextMenu(point) }
    area.addCaretListener { event ->
        val start = minOf(event.dot, event.mark)
        val end = maxOf(event.dot, event.mark)
        if (start == end) {
            state.clearEcho(identity)
        } else {
            state.echo(identity, words.filter { it.end > start && it.start < end }, selection = true)
        }
    }
    area.addMouseListener(pointer)
    area.addMouseMotionListener(pointer)
}

/** Files or folders a To file or To directory submenu names; a menu cannot scroll. */
private const val GO_TO_LIMIT = 25

private val SELECTION_MENU = Key.create<(Point?) -> JPopupMenu?>("insight.summary.selectionMenu")
private val SUMMARY_ENTRY_MENU = Key.create<() -> JPopupMenu>("insight.summary.entryMenu")

private fun summaryEntryMenu(area: JComponent): (() -> JPopupMenu)? = ClientProperty.get(area, SUMMARY_ENTRY_MENU)

/** A fresh copy of the entry menu given to [area], or null when it has none. */
internal fun summaryEntryMenuItems(area: JComponent): JPopupMenu? = summaryEntryMenu(area)?.invoke()?.takeIf { it.componentCount > 0 }

/** Whether [area] shows a traced summary's word menu, which includes its link items. */
internal fun hasSelectionMenu(area: JComponent): Boolean = ClientProperty.get(area, SELECTION_MENU) != null

/** Gives [component] and everything in it the entry's [menu]; a traced summary puts it above its own word actions. */
internal fun installSummaryEntryMenu(
    component: JComponent,
    menu: () -> JPopupMenu,
) {
    // One menu per entry, built when it first opens: cards rebuild often during a run and most menus never open.
    val shared by lazy(LazyThreadSafetyMode.NONE) { LazyPopupMenu(menu) }

    fun install(part: java.awt.Component) {
        if (part is JComponent) {
            ClientProperty.put(part, SUMMARY_ENTRY_MENU, menu)
            // Traced and linked summaries show the entry's items within their own menus.
            if (part !is JTextComponent || ClientProperty.get(part, SELECTION_MENU) == null && summaryTextLinks(part) == null) {
                part.componentPopupMenu = shared
            }
        }
        if (part is java.awt.Container) part.components.forEach(::install)
    }
    install(component)
}

/** The context menu for a summary: search the pointed segment, selected text, or a continuation. Null when no actions are available. */
internal fun selectionMenu(area: JTextComponent): JPopupMenu? = selectionMenu(area, null)

/** The context menu for a summary at [point]; see [selectionMenu]. */
internal fun selectionMenu(
    area: JTextComponent,
    point: Point?,
): JPopupMenu? = ClientProperty.get(area, SELECTION_MENU)?.invoke(point)

private val WORD_TRACING_UPDATE = Key.create<(Boolean) -> Unit>("insight.summary.wordTracingUpdate")

/** Repaint word contexts and echoes without replacing text components or their scroll panes. */
internal fun updateWordTracing(
    area: JTextComponent,
    resetColors: Boolean = false,
) {
    ClientProperty.get(area, WORD_TRACING_UPDATE)?.invoke(resetColors)
}

private val TRACE_DECORATION_RESET = Key.create<() -> Unit>("insight.summary.traceDecorationReset")

/** Search decorations can be cleared by a new hover without changing the row's geometry. */
internal fun installTraceDecorationReset(
    component: JComponent,
    reset: () -> Unit,
) {
    ClientProperty.put(component, TRACE_DECORATION_RESET, reset)
}

internal fun resetTraceDecoration(component: JComponent) {
    val reset = ClientProperty.get(component, TRACE_DECORATION_RESET) ?: return
    ClientProperty.put(component, TRACE_DECORATION_RESET, null)
    reset()
}

/**
 * A word's [context] and, once searched, what it cites: the summaries below ([trace]), or for the summary of a [file] or
 * part, its [lines].
 */
internal data class SummaryTracing(
    val identity: String,
    val summary: String,
    val word: SummaryWord,
    val context: SummaryContext,
    val trace: SummaryTrace? = null,
    val file: String? = null,
    val lines: LineTrace? = null,
    /** Set when [trace] holds the files or folders the context cites, from To file or To directory. */
    val target: SummaryKind? = null,
    val token: Any = Any(),
)

/**
 * Tracing for one card's [content], kept in [state]; [update] repaints contexts in place, [refresh] rebuilds changed search
 * results. Everything is read from the summaries' citations on the EDT: choosing Search from a word's context menu shows
 * the summaries below that its segment cites, or the lines of a file, which [openLines] opens.
 */
internal class SummaryTraceSession(
    private val state: SummaryTraceState,
    private val content: () -> ReviewSummaries?,
    private val openLines: (SummaryNode, LineTrace) -> Unit = { _, _ -> },
    private val update: (() -> Unit)? = null,
    private val refresh: () -> Unit,
) {
    private var links: SummaryLinks? = null

    init {
        state.links = ::currentLinks
        state.echoChanged = ::updatePresentation
        state.goTo = ::goTo
    }

    /**
     * Marks every [kind] of node that [context] cites and opens the levels down to them, selecting and scrolling to the one
     * with [target] identity, as long as the context's summary is unchanged.
     */
    fun goTo(
        context: SummaryContext,
        kind: SummaryKind,
        target: String,
    ) {
        val links = currentLinks() ?: return
        val node = links.node(context.identity) ?: return
        val text = links.summaries.text(node.id)?.takeIf { it == context.summary } ?: return
        val targets = links.targets(node.id, context, kind)
        val best = targets.firstOrNull { it.identity == target } ?: return
        val trace = links.reach(node.id, context, targets, best)
        state.tracing = SummaryTracing(context.identity, text, context.word, context, trace = trace, target = kind)
        state.showTrace(links.summaries.tree, trace)
        refresh()
    }

    /** The citations of the current summaries, built once per summaries value. */
    private fun currentLinks(): SummaryLinks? {
        val summaries = content() ?: return null
        return links?.takeIf { it.summaries === summaries } ?: SummaryLinks(summaries).also { links = it }
    }

    fun trace(
        identity: String,
        word: Int,
        search: Boolean,
    ) {
        val links = currentLinks() ?: return
        val node = links.node(identity) ?: return
        val text = links.summaries.text(node.id) ?: return
        val current = state.tracing?.takeIf { it.identity == identity && it.summary == text }
        val context = links.context(node, word) ?: return
        if (current != null && current.word.index == word && current.context == context && !search) return
        val file = node.path.takeIf { !isFolderBranch(node) && node.file != null }
        state.tracing =
            if (current != null && current.word.index == word && current.context == context) {
                current
            } else {
                SummaryTracing(identity, text, context.word, context, file = file)
            }
        if (search) search() else updatePresentation()
    }

    /** Searches what the segments holding the words selected in [identity]'s summary cite. */
    fun searchSelection(
        identity: String,
        start: Int,
        end: Int,
    ) {
        val links = currentLinks() ?: return
        val text = links.node(identity)?.let { links.summaries.text(it.id) } ?: return
        searchContext(selectionContext(identity, text, start, end) ?: return)
    }

    /** Searches a word's or a selection's [context], as long as its summary is unchanged. */
    fun searchContext(context: SummaryContext) {
        val links = currentLinks() ?: return
        val node = links.node(context.identity) ?: return
        val text = links.summaries.text(node.id)?.takeIf { it == context.summary } ?: return
        val file = node.path.takeIf { !isFolderBranch(node) && node.file != null }
        state.tracing = SummaryTracing(context.identity, text, context.word, context, file = file)
        search()
    }

    private fun search() {
        val links = currentLinks() ?: return
        val current = state.tracing ?: return
        val node = links.node(current.identity) ?: return
        if (current.file != null) {
            val lines = links.searchLines(node.id, current.context)
            state.tracing = current.copy(lines = lines)
            if (lines.best != null) openLines(node, lines)
            updatePresentation()
            return
        }
        val trace = links.search(node.id, current.context)
        state.tracing = current.copy(trace = trace)
        state.showTrace(links.summaries.tree, trace)
        refresh()
    }

    /** Summary updates keep a trace while its summary is unchanged. */
    fun retain(content: ReviewSummaries) = state.retain(content)

    /** Drops the current trace and its marks. */
    fun clear() {
        state.clearTrace()
        updatePresentation()
    }

    private fun updatePresentation() {
        (update ?: refresh)()
    }

    fun stop() {
        state.tracing = null
    }
}
