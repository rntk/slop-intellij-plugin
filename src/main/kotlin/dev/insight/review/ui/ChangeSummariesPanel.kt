package dev.insight.review.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.panels.VerticalLayout
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.UIUtil
import dev.insight.context.installContextKeys
import dev.insight.review.ReviewVocabulary
import dev.insight.review.SummaryKind
import dev.insight.review.SummaryNode
import dev.insight.ui.FocusRingBorder
import dev.insight.ui.accessibleAs
import dev.insight.ui.firstFocus
import dev.insight.ui.itemAnnouncement
import dev.insight.ui.pixelBorder
import dev.insight.ui.zoomScaled
import dev.insight.ui.zoomed
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Component
import java.awt.Cursor
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Font
import java.awt.event.ActionEvent
import java.awt.event.FocusAdapter
import java.awt.event.FocusEvent
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.AbstractAction
import javax.swing.AbstractButton
import javax.swing.BorderFactory
import javax.swing.Icon
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JViewport
import javax.swing.KeyStroke
import javax.swing.SwingUtilities
import javax.swing.border.Border
import javax.swing.text.JTextComponent

/** Most rows the summary outline places; it has no "show more", so it shows more than one hierarchy page. */
internal const val SUMMARY_OUTLINE_ROWS = 2000

/**
 * The summary tree in two reading modes that share one entry style.
 *
 * The **Outline** is a one-pager: the scope summary leads, each top-level folder is its own card, and nested entries
 * hang from their folder on guide lines. Folders keep their whole summary while file summaries are clamped to a couple of
 * lines; a folder that holds a single file shows once, as that file. Clicking a folder folds or unfolds it.
 *
 * The **Explorer** ([browse] set) walks the tree a page at a time: the page's own summary leads, then its folders as
 * cards to step into and its files as a list to open.
 *
 * Names and file facts sit in each entry's header; its actions show while the pointer is over it.
 */
internal class ChangeSummariesPanel(
    private val card: SummariesCard,
    private val state: ChangeSummariesViewState,
    private val cardWidth: Int,
    private val zoom: Double,
    private val actions: ChangeSummaryActions,
    private val vocabulary: ReviewVocabulary = ReviewVocabulary.DIFF,
    private val browse: ((String) -> Unit)? = null,
    /** Leaves the Explorer's page for the one before it; null on the first page. */
    private val back: (() -> Unit)? = null,
) : JPanel(VerticalLayout(0)) {
    private val summaries = card.summaries
    private val wordWeights = SummaryWordWeights(summaries)
    private val tree = summaries.tree
    private val files = tree.nodes.mapNotNull { it.file }.associateBy { it.path }

    private fun scaled(n: Int) = zoomScaled(n, zoom)

    private fun font(base: Font) = base.zoomed(zoom)

    private val help get() = UIUtil.getContextHelpForeground()
    private val trace = state.resultTrace
    private val matches = trace?.related.orEmpty().associateBy { it.identity }
    private val best = trace?.best?.identity

    /** Rows added so far; a huge tree stops at [SUMMARY_OUTLINE_ROWS] and says how many entries it left out. */
    private var rows = 0
    private var skipped = 0

    private class RenderedRow(
        val panel: JPanel,
        val node: SummaryNode,
        val open: Boolean,
        val toggle: (() -> Unit)?,
        val activate: () -> Unit,
        val drill: (() -> Unit)?,
        val hoverActions: SummaryHoverActions,
        val baseBorder: Border,
    )

    private val renderedRows = mutableListOf<RenderedRow>()
    private var focusedIndex = -1

    /**
     * An entry as it shows: [node] itself, or a file standing in for [via], the folder that holds only it and so repeats
     * its summary.
     */
    private class Entry(
        val node: SummaryNode,
        val via: SummaryNode?,
    )

    private enum class Role { LEAD, FOLDER, FILE }

    private fun entry(node: SummaryNode): Entry =
        if (node.kind == SummaryKind.DIRECTORY && isFolderBranch(node) && tree.holdsOnlyFile(node.id)) {
            Entry(tree.shownChildren(node).single(), node)
        } else {
            Entry(node, null)
        }

    init {
        isOpaque = false
        isFocusable = true
        accessibleAs("Summaries", "Summary entries")
        add(
            text(summariesStatus(card, vocabulary.noFiles), cardWidth, font(JBFont.small()), help).apply {
                isFocusable = false
                border = pad(bottom = scaled(8))
            },
        )
        if (summaries.total > 0 && state.shows(tree.root, summaries)) {
            if (browse != null) explorerPage(browse) else outline()
        } else if (summaries.total > 0) {
            add(noMatches())
        }
        if (skipped > 0) {
            add(
                text("+$skipped more — fold or pick a level", cardWidth, italic(JBFont.small()), help).apply {
                    isFocusable = false
                    name = "more"
                    border = pad(scaled(4), scaled(TOGGLE), scaled(4), 0)
                },
            )
        }
        add(
            text(
                if (browse != null) {
                    "Click a folder card to step into it, or a file to open it. Use Back or the breadcrumbs to return."
                } else {
                    vocabulary.summariesFooter
                },
                cardWidth,
                font(JBFont.small()),
                help,
            ).apply {
                isFocusable = false
                border = pad(top = scaled(10))
            },
        )
        focusedIndex =
            listOfNotNull(state.cursor, state.selected)
                .firstNotNullOfOrNull { key -> renderedRows.indexOfFirst { it.node.identity == key }.takeIf { it >= 0 } } ?: -1
        firstFocus { takeIf { renderedRows.isNotEmpty() } }
        installKeyboardSupport()
    }

    private fun noMatches() = text(state.emptyFilterMessage(), cardWidth, italic(JBFont.label()), help).apply { name = "no-matches" }

    // ---- Outline ------------------------------------------------------------------------------------------------------

    private val sectionPad get() = scaled(8)
    private val sectionWidth get() = cardWidth - 2 * sectionPad

    private fun outline() {
        val root = tree.root
        val open = isFolderBranch(root) && state.isOpen(root, summaries)
        rows++
        add(
            lead(
                Entry(root, null),
                rowName = "summary:${root.identity}",
                open = open,
                toggle = { actions.toggle(root.identity) }.takeIf { isFolderBranch(root) },
                activate = { if (isFolderBranch(root)) actions.toggle(root.identity) else actions.select(root.identity) },
            ),
        )
        if (!open) return
        val rootText = summaries.text(root.id)
        val children = tree.shownChildren(root).filter { state.shows(it, summaries) }
        // Consecutive top-level files share one card; every top-level folder gets its own.
        var loose: JPanel? = null
        for ((index, child) in children.withIndex()) {
            if (rows >= SUMMARY_OUTLINE_ROWS) {
                skipped += children.size - index
                return
            }
            val shown = entry(child)
            val container =
                if (shown.via == null && isFolderBranch(child)) {
                    loose = null
                    section().also(::add)
                } else {
                    loose ?: section().also {
                        add(it)
                        loose = it
                    }
                }
            addOutline(container, child, 0, rootText)
        }
    }

    private fun addOutline(
        container: JPanel,
        node: SummaryNode,
        depth: Int,
        parentText: String?,
    ) {
        rows++
        val shown = entry(node)
        val folder = shown.via == null && isFolderBranch(node)
        val open = folder && state.isOpen(node, summaries)
        container.add(
            row(
                shown,
                if (folder) Role.FOLDER else Role.FILE,
                depth,
                sectionWidth,
                parentText,
                open = open,
                clampLines = if (folder) null else FILE_LINES,
                toggle = { actions.toggle(node.identity) }.takeIf { folder },
                activate = { if (folder) actions.toggle(node.identity) else actions.select(shown.node.identity) },
            ),
        )
        if (!open) return
        val text = summaries.text(node.id)
        val children = tree.shownChildren(node).filter { state.shows(it, summaries) }
        for ((index, child) in children.withIndex()) {
            if (rows >= SUMMARY_OUTLINE_ROWS) {
                skipped += children.size - index
                return
            }
            addOutline(container, child, depth + 1, text)
        }
    }

    // ---- Explorer -----------------------------------------------------------------------------------------------------

    private fun explorerPage(browse: (String) -> Unit) {
        val page = state.explorerPage(summaries)
        add(
            lead(
                Entry(page, null),
                rowName = "summary-page:${page.identity}",
                open = true,
                toggle = null,
                activate = { if (page.file != null) actions.openNode(page) },
            ),
        )
        val pageText = summaries.text(page.id)
        val entries = state.explorerEntries(summaries).map(::entry)
        if (entries.isEmpty()) {
            if (isFolderBranch(page)) add(noMatches())
            return
        }
        val (folders, fileEntries) = entries.partition { it.via == null && isFolderBranch(it.node) }
        if (folders.isNotEmpty()) {
            add(groupLabel("Folders", folders.size, "folders"))
            for (folder in folders) {
                add(
                    section().apply {
                        add(
                            row(
                                folder,
                                Role.FOLDER,
                                0,
                                sectionWidth,
                                pageText,
                                open = false,
                                clampLines = FOLDER_CARD_LINES,
                                toggle = null,
                                activate = { browse(folder.node.identity) },
                                drill = { browse(folder.node.identity) },
                            ),
                        )
                    },
                )
            }
        }
        if (fileEntries.isNotEmpty()) {
            add(groupLabel("Files", fileEntries.size, "files"))
            add(
                section().apply {
                    fileEntries.forEachIndexed { index, file ->
                        add(
                            row(
                                file,
                                Role.FILE,
                                0,
                                sectionWidth,
                                pageText,
                                open = false,
                                clampLines = FILE_LINES,
                                toggle = null,
                                activate = { actions.openNode(file.node) },
                                separated = index > 0,
                            ),
                        )
                    }
                },
            )
        }
    }

    private fun groupLabel(
        title: String,
        count: Int,
        key: String,
    ) = label("${title.uppercase()} · $count", font(JBFont.small().asBold()), help).apply {
        name = "summary-group:$key"
        border = pad(scaled(4), scaled(4), scaled(6), 0)
    }

    // ---- Entries ------------------------------------------------------------------------------------------------------

    private fun section(): JPanel =
        SummarySection(VerticalLayout(0), scaled(10), scaled(SECTION_GAP)).apply {
            border = pad(scaled(4), sectionPad, scaled(4) + scaled(SECTION_GAP), sectionPad)
        }

    /** The scope or page summary above its entries, set apart by an accent bar. */
    private fun lead(
        entry: Entry,
        rowName: String,
        open: Boolean,
        toggle: (() -> Unit)?,
        activate: () -> Unit,
    ): JComponent {
        val bar = scaled(3)
        return SummaryLead(BorderLayout(), bar, scaled(8), scaled(LEAD_GAP)).apply {
            border = pad(scaled(6), bar + scaled(6), scaled(6) + scaled(LEAD_GAP), scaled(8))
            add(
                row(
                    entry,
                    Role.LEAD,
                    0,
                    cardWidth - bar - scaled(14),
                    null,
                    open = open,
                    clampLines = null,
                    toggle = toggle,
                    activate = activate,
                    rowName = rowName,
                ),
                BorderLayout.CENTER,
            )
        }
    }

    private fun row(
        entry: Entry,
        role: Role,
        depth: Int,
        width: Int,
        parentText: String?,
        open: Boolean,
        clampLines: Int?,
        toggle: (() -> Unit)?,
        activate: () -> Unit,
        drill: (() -> Unit)? = null,
        separated: Boolean = false,
        rowName: String = "summary:${entry.node.identity}",
    ): JComponent {
        val node = entry.node
        val identities = listOfNotNull(node.identity, entry.via?.identity)
        val selected = state.selected in identities
        val match = identities.firstNotNullOfOrNull(matches::get)
        val indent = depth * scaled(INDENT)
        val gutter = scaled(TOGGLE) + scaled(ICON) + scaled(8)
        val textWidth = (width - indent - gutter - scaled(8)).coerceAtLeast(scaled(160))
        // A merged folder lends its summary to its file until the file has its own.
        val owner = if (summaries.text(node.id) == null && entry.via != null && summaries.text(entry.via.id) != null) entry.via else node
        val summary = summaries.text(owner.id)
        // The parent already says it word for word, as a folder holding only this entry usually does.
        val repeats = summary != null && summary == parentText
        val header = header(entry, role, textWidth, selected, drill)
        val clickTargets = mutableListOf<Component>()
        val body: JComponent? =
            when {
                repeats -> null
                summary != null -> summaryBody(owner, summary, role, textWidth, clampLines, match != null, activate, clickTargets)
                else -> actions.fillLink(node, font(JBFont.small())) ?: text(missing, textWidth, italic(JBFont.label()), help)
            }
        val content =
            JPanel(VerticalLayout(scaled(if (role == Role.FILE) 2 else 4))).apply {
                isOpaque = false
                add(header.panel)
                body?.let(::add)
            }
        val gutterPanel =
            JPanel(FlowLayout(FlowLayout.LEFT, 0, 0)).apply {
                isOpaque = false
                add(
                    if (toggle == null) {
                        JLabel().apply { preferredSize = Dimension(scaled(TOGGLE), 1) }
                    } else {
                        label(if (open) "▾" else "▸", font(JBFont.label()), help).apply {
                            preferredSize = Dimension(scaled(TOGGLE), preferredSize.height)
                            cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
                            toolTipText = if (open) "Collapse" else "Expand"
                            name = "toggle:${node.identity}"
                            addMouseListener(
                                object : MouseAdapter() {
                                    override fun mouseClicked(e: MouseEvent) {
                                        if (SwingUtilities.isLeftMouseButton(e) && e.clickCount == 1) toggle()
                                    }
                                },
                            )
                        }
                    },
                )
                add(JLabel(icon(node)).apply { preferredSize = Dimension(scaled(ICON) + scaled(8), preferredSize.height) })
            }
        val vertical = scaled(if (role == Role.FILE) 5 else 6)
        val rails = (0 until depth).map { it * scaled(INDENT) + scaled(TOGGLE) / 2 }
        val railBorder = SummaryRailBorder(vertical, indent, vertical, scaled(4), rails, scaled(1).toFloat())
        return JPanel(BorderLayout()).apply {
            val row = this
            name = rowName
            entry.via?.let { putClientProperty(SUMMARY_ALIASES, setOf(it.identity)) }
            if (rowName != "summary:${node.identity}") putClientProperty(SUMMARY_ALIASES, setOf(node.identity))
            isOpaque = selected || match != null
            background =
                when {
                    match != null && match.identity == best -> TraceStyle.BEST_MATCH
                    match != null -> TraceStyle.RELATED
                    else -> UIUtil.getListSelectionBackground(false)
                }
            if (match != null) {
                installTraceDecorationReset(this) {
                    isOpaque = selected
                    background = UIUtil.getListSelectionBackground(false)
                    repaint()
                }
            }
            border =
                if (separated) {
                    BorderFactory.createCompoundBorder(
                        BorderFactory.createMatteBorder(scaled(1).coerceAtLeast(1), 0, 0, 0, SummaryEntryStyle.SEPARATOR),
                        railBorder,
                    )
                } else {
                    railBorder
                }
            toolTipText = entry.via?.location ?: node.location
            add(gutterPanel, BorderLayout.WEST)
            add(content, BorderLayout.CENTER)
            // Linked words keep their trace action; the rest of the row opens, steps into or folds the entry.
            val click =
                object : MouseAdapter() {
                    override fun mousePressed(e: MouseEvent) {
                        // The keys go on from the row that was clicked.
                        if (!SwingUtilities.isLeftMouseButton(e)) return
                        moveFocus(renderedRows.indexOfFirst { it.panel === row }, reveal = false)
                        // Not away from summary text, which takes focus itself so it can be selected and copied.
                        if (e.component !is JTextComponent) this@ChangeSummariesPanel.requestFocusInWindow()
                    }

                    override fun mouseClicked(e: MouseEvent) {
                        // A followed link consumes its click, so it never also selects the entry.
                        if (!e.isConsumed && SwingUtilities.isLeftMouseButton(e) && e.clickCount == 1) activate()
                    }
                }
            val targets =
                listOf(this, gutterPanel, content, header.panel) + header.targets +
                    gutterPanel.components.filterIsInstance<JLabel>().filter { it.name == null } +
                    listOfNotNull(body?.takeIf { summary == null && it !is AbstractButton }) +
                    clickTargets
            targets.forEach { it.addMouseListener(click) }
            cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
            actions.installEntryMenu(this, node)
            // Components that already listen (summary text, links, the review mark) also keep the actions shown.
            val listening = descendantsOfComponent(this).filter { it.mouseListeners.isNotEmpty() }
            installHoverReveal(this, header.actions, targets + listening)
            renderedRows +=
                RenderedRow(
                    panel = this,
                    node = node,
                    open = open,
                    toggle = toggle,
                    activate = activate,
                    drill = drill,
                    hoverActions = header.actions,
                    baseBorder = border,
                )
        }
    }

    private fun installKeyboardSupport() {
        addFocusListener(
            object : FocusAdapter() {
                override fun focusGained(e: FocusEvent) {
                    if (focusedIndex !in renderedRows.indices && renderedRows.isNotEmpty()) {
                        moveFocus(0, reveal = false)
                    } else {
                        updateRowFocusVisual(focusedIndex, focused = true)
                    }
                }

                override fun focusLost(e: FocusEvent) = updateRowFocusVisual(focusedIndex, focused = false)
            },
        )

        fun bind(
            key: Int,
            id: String,
            action: () -> Unit,
        ) {
            getInputMap(JComponent.WHEN_FOCUSED).put(KeyStroke.getKeyStroke(key, 0), id)
            actionMap.put(
                id,
                object : AbstractAction() {
                    override fun actionPerformed(e: ActionEvent) = action()
                },
            )
        }

        fun pageRows(): Int {
            val viewport = SwingUtilities.getAncestorOfClass(JViewport::class.java, this) as? JViewport ?: return 5
            val avg = (height / renderedRows.size.coerceAtLeast(1)).coerceAtLeast(scaled(32))
            return (viewport.extentSize.height / avg).coerceAtLeast(1)
        }
        bind(KeyEvent.VK_UP, "summaries-up") { moveFocus(focusedIndex - 1) }
        bind(KeyEvent.VK_KP_UP, "summaries-kp-up") { moveFocus(focusedIndex - 1) }
        bind(KeyEvent.VK_DOWN, "summaries-down") { moveFocus(focusedIndex + 1) }
        bind(KeyEvent.VK_KP_DOWN, "summaries-kp-down") { moveFocus(focusedIndex + 1) }
        bind(KeyEvent.VK_PAGE_UP, "summaries-page-up") { moveFocus(focusedIndex - pageRows()) }
        bind(KeyEvent.VK_PAGE_DOWN, "summaries-page-down") { moveFocus(focusedIndex + pageRows()) }
        bind(KeyEvent.VK_HOME, "summaries-home") { moveFocus(0) }
        bind(KeyEvent.VK_END, "summaries-end") { moveFocus(renderedRows.lastIndex) }
        bind(KeyEvent.VK_LEFT, "summaries-left") {
            val row = renderedRows.getOrNull(focusedIndex) ?: return@bind
            if (row.toggle != null && row.open) row.toggle.invoke()
        }
        bind(KeyEvent.VK_KP_LEFT, "summaries-kp-left") {
            val row = renderedRows.getOrNull(focusedIndex) ?: return@bind
            if (row.toggle != null && row.open) row.toggle.invoke()
        }
        bind(KeyEvent.VK_RIGHT, "summaries-right") {
            val row = renderedRows.getOrNull(focusedIndex) ?: return@bind
            if (row.toggle != null && !row.open) row.toggle.invoke() else row.drill?.invoke()
        }
        bind(KeyEvent.VK_KP_RIGHT, "summaries-kp-right") {
            val row = renderedRows.getOrNull(focusedIndex) ?: return@bind
            if (row.toggle != null && !row.open) row.toggle.invoke() else row.drill?.invoke()
        }
        bind(KeyEvent.VK_SPACE, "summaries-space") {
            val row = renderedRows.getOrNull(focusedIndex) ?: return@bind
            row.toggle?.invoke() ?: row.activate()
        }
        back?.let { leave -> bind(KeyEvent.VK_BACK_SPACE, "summaries-back", leave) }
        bind(KeyEvent.VK_ENTER, "summaries-enter") {
            val row = renderedRows.getOrNull(focusedIndex) ?: return@bind
            (row.drill ?: row.activate)()
        }
        installContextKeys(
            this,
            focusedBounds = {
                val row = renderedRows.getOrNull(focusedIndex) ?: return@installContextKeys null
                SwingUtilities.convertRectangle(row.panel.parent ?: this, row.panel.bounds, this)
            },
            showMenu = { at ->
                val row = renderedRows.getOrNull(focusedIndex) ?: return@installContextKeys
                val menu = row.panel.componentPopupMenu ?: return@installContextKeys
                val point = at.getPoint(this)
                menu.show(this, point.x, point.y)
            },
            showPicker = { at ->
                val row = renderedRows.getOrNull(focusedIndex) ?: return@installContextKeys
                row.panel.componentPopupMenu?.pickContext(this, at)
            },
        )
    }

    private fun moveFocus(
        index: Int,
        reveal: Boolean = true,
    ) {
        if (renderedRows.isEmpty()) return
        val next = index.coerceIn(0, renderedRows.lastIndex)
        val previous = focusedIndex
        focusedIndex = next
        if (previous in renderedRows.indices && previous != next) {
            updateRowFocusVisual(previous, focused = false)
        }
        updateRowFocusVisual(next, focused = hasFocus())
        val row = renderedRows[next]
        state.cursor = row.node.identity
        accessibleContext.accessibleDescription =
            itemAnnouncement("Summary entries", summaryNodeTitle(row.node, tree), next, renderedRows.size)
        if (reveal) {
            val bounds = SwingUtilities.convertRectangle(row.panel.parent ?: this, row.panel.bounds, this)
            scrollRectToVisible(bounds)
        }
    }

    private fun updateRowFocusVisual(
        index: Int,
        focused: Boolean,
    ) {
        val row = renderedRows.getOrNull(index) ?: return
        row.panel.border = if (focused) FocusRingBorder(row.baseBorder) else row.baseBorder
        row.hoverActions.reveal(focused)
        row.panel.repaint()
    }

    private val missing get() = if (card.running) "summarizing…" else "no summary yet"

    /** Summary prose, clamped to [clampLines] unless the reader expanded it or it holds a match. */
    private fun summaryBody(
        owner: SummaryNode,
        summary: String,
        role: Role,
        width: Int,
        clampLines: Int?,
        matched: Boolean,
        activate: () -> Unit,
        clickTargets: MutableList<Component>,
    ): JComponent {
        val area =
            WrappedSummaryText(
                summary,
                width,
                summaryFont(role),
                if (state.tagsCloud) wordWeights[owner.id] else emptyMap(),
            ).also { area ->
                actions.review?.decorate(area, owner)
                actions.installTextLinks(area, owner, summary)
                if (state.traced(owner)) {
                    installWordTracing(
                        area,
                        owner.identity,
                        summary,
                        state,
                        actions.trace,
                        actions.searchSelection,
                        actions.searchTab.takeIf { isFolderBranch(owner) },
                        actions.follow,
                        select = activate,
                    )
                }
            }
        // Untraced prose takes the row's clicks; traced prose selects through its own listener.
        if (!state.traced(owner)) clickTargets += area
        if (clampLines == null) return area
        val expanded = owner.identity in state.unclamped
        val clamp = ClampedSummary(area, clampLines)
        if (!clamp.clamped) return area
        val searching = matched || state.fuzzy.isNotBlank() || state.selected == owner.identity
        val full = expanded || searching
        val toggle =
            ActionLink(if (full) "Show less" else "Show more") {
                if (!state.unclamped.remove(owner.identity)) state.unclamped += owner.identity
                actions.refresh()
            }.apply {
                name = "summary-more:${owner.identity}"
                font = font(JBFont.small())
                isVisible = !searching
            }
        return JPanel(VerticalLayout(scaled(2))).apply {
            isOpaque = false
            add(if (full) area else clamp)
            add(toggle)
        }
    }

    private fun summaryFont(role: Role): Font {
        val base = font(JBFont.label().asPlain())
        return when (role) {
            Role.LEAD -> base.forSummaryText().let { it.deriveFont(it.size2D * 1.08f) }
            Role.FOLDER -> base.forSummaryText()
            Role.FILE -> base.deriveFont(base.size2D * 1.05f)
        }
    }

    private class Header(
        val panel: JPanel,
        val targets: List<Component>,
        val actions: SummaryHoverActions,
    )

    /** The entry's name and facts on the left; its actions, review mark and match badge on the right. */
    private fun header(
        entry: Entry,
        role: Role,
        width: Int,
        selected: Boolean,
        drill: (() -> Unit)?,
    ): Header {
        val node = entry.node
        val nameFont =
            when (role) {
                Role.LEAD -> font(JBFont.label().asBold()).forReviewName()
                Role.FOLDER -> font(JBFont.label().asBold()).let { it.deriveFont(it.size2D * 1.1f) }
                Role.FILE -> font(JBFont.label().asPlain()).let { it.deriveFont(it.size2D * 1.05f) }
            }
        val nameText =
            label(heading(entry, role), nameFont).apply {
                name = "summary-name:${node.identity}"
                toolTipText = metadata(entry)
            }
        val facts = facts(entry, role)
        val left =
            JPanel(FlowLayout(FlowLayout.LEFT, scaled(6), 0)).apply {
                isOpaque = false
                add(nameText)
                facts?.let(::add)
            }
        val hover =
            SummaryHoverActions(scaled(8)).apply {
                if (node.kind == SummaryKind.FILE || node.kind == SummaryKind.CHUNK) {
                    add(link(if (node.kind == SummaryKind.CHUNK) "Open lines" else vocabulary.openLabel) { actions.openNode(node) })
                    val show = actions.showNode
                    val showText = vocabulary.showOnCanvas
                    if (show != null && showText != null) add(link(showText) { show(node) })
                }
                actions.wholeFileAction(node)?.let { open -> add(link("Open file") { open() }) }
                actions.directoryAction(node)?.let { open -> add(link("View diff") { open() }) }
                freeze()
                pinned = selected
            }
        val right =
            JPanel(FlowLayout(FlowLayout.RIGHT, scaled(8), 0)).apply {
                isOpaque = false
                add(hover)
                actions.review?.control(node, font(JBFont.small()))?.let { box ->
                    (box as? AbstractButton)?.text = null
                    box.accessibleContext?.accessibleName = "Reviewed"
                    add(box)
                }
                listOfNotNull(node.identity, entry.via?.identity).firstNotNullOfOrNull(matches::get)?.let { match ->
                    val badge = if (match.identity == best) "● Best match" else "● Related"
                    add(
                        label("$badge · ${levelsBelow(match)}", font(JBFont.small()), TraceStyle.MATCH_TEXT).apply {
                            name = "match:${node.identity}"
                            toolTipText = matchLabel(match, trace!!)
                            installTraceDecorationReset(this) {
                                preferredSize = preferredSize
                                text = ""
                                name = null
                                toolTipText = null
                            }
                        },
                    )
                }
                drill?.let {
                    add(
                        label("›", font(JBFont.label().asBold()).forReviewName(), help).apply {
                            name = "summary-drill:${node.identity}"
                            toolTipText = "Open this folder's page"
                        },
                    )
                }
            }
        val panel =
            JPanel(BorderLayout(scaled(8), 0)).apply {
                name = "summary-header:${node.identity}"
                isOpaque = false
                add(left, BorderLayout.CENTER)
                add(right, BorderLayout.EAST)
                preferredSize = Dimension(width, maxOf(left.preferredSize.height, right.preferredSize.height))
            }
        // The panels around the labels take the row's clicks too; match badges keep their own tooltip only.
        val targets =
            listOf<Component>(nameText, left, right, hover) + listOfNotNull(facts) +
                right.components.filterIsInstance<JLabel>().filter { it.name?.startsWith("match:") != true }
        return Header(panel, targets, hover)
    }

    /** Local names only; the scope's name for the root, the merged folder before a lone file. */
    private fun heading(
        entry: Entry,
        role: Role,
    ): String {
        val node = entry.node
        entry.via?.let { return "${tree.shownLabel(it)}/${node.label}" }
        return when (node.kind) {
            SummaryKind.FILE -> node.label
            SummaryKind.CHUNK -> "${node.label} of ${node.path.substringAfterLast('/')}"
            SummaryKind.DIRECTORY -> "${tree.shownLabel(node)}/"
            SummaryKind.GROUP -> node.label
            SummaryKind.ROOT -> if (role == Role.LEAD) vocabulary.rootName else node.location
        }
    }

    /** A file-count chip for folders, the change facts for files; nothing that only repeats the name. */
    private fun facts(
        entry: Entry,
        role: Role,
    ): JLabel? {
        val node = entry.node
        if (node.kind == SummaryKind.FILE || node.kind == SummaryKind.CHUNK) {
            val described = vocabulary.describeFile(node.file).removeSuffix(" file").replace(" file · ", " · ")
            if (described.isBlank() || described == "file" || described == "changed") return null
            return label(described, font(JBFont.small()), help).apply { name = "summary-facts:${node.identity}" }
        }
        val count = node.files.size
        val text =
            buildString {
                if (role == Role.LEAD && node.kind == SummaryKind.ROOT) {
                    tree.rootDirectoryPrefix.takeIf { it.isNotEmpty() }?.let { append("$it/ · ") }
                }
                append("$count file${if (count == 1) "" else "s"}")
            }
        return SummaryChip(text, scaled(6), scaled(1)).apply {
            name = "summary-facts:${node.identity}"
            font = font(JBFont.small())
            foreground = help
        }
    }

    /** The entry's kind, location and absolute path, for its name's tooltip. */
    private fun metadata(entry: Entry): String {
        val node = entry.node
        val kind =
            when (node.kind) {
                SummaryKind.FILE -> vocabulary.describeFile(node.file)
                SummaryKind.CHUNK -> "part of ${node.path.substringAfterLast('/')}"
                SummaryKind.DIRECTORY -> "folder · ${node.files.size} files"
                SummaryKind.GROUP -> "${node.children.size} entries · ${node.files.size} files"
                SummaryKind.ROOT -> "${vocabulary.rootName} · ${node.files.size} files"
            }
        // Folders have no review file of their own; their location follows from any file beneath them.
        val absolute =
            node.file?.absolutePath ?: files[node.files.firstOrNull()]?.let { file ->
                val base = file.absolutePath.removeSuffix(file.path).removeSuffix("/")
                if (node.path.isEmpty()) "$base/" else "$base/${node.path}/"
            }
        val preview =
            if (isFolderBranch(node) && browse != null) {
                tree.shownChildren(node).take(PREVIEW_ENTRIES).joinToString(", ") { it.label } +
                    if (tree.shownChildren(node).size > PREVIEW_ENTRIES) ", …" else ""
            } else {
                null
            }
        val level = "Level ${tree.shownDepth((entry.via ?: node).id) + 1}"
        return listOfNotNull(kind, level, node.location, absolute, preview?.let { "Contains: $it" })
            .distinct()
            .joinToString(" · ")
    }

    private fun icon(node: SummaryNode): Icon =
        when (node.kind) {
            SummaryKind.FILE ->
                FileTypeManager.getInstance().getFileTypeByFileName(node.path.substringAfterLast('/')).icon
                    ?: AllIcons.FileTypes.Any_type
            SummaryKind.CHUNK -> AllIcons.FileTypes.Text
            SummaryKind.DIRECTORY -> AllIcons.Nodes.Folder
            SummaryKind.GROUP -> AllIcons.Actions.GroupBy
            SummaryKind.ROOT -> AllIcons.Vcs.Changelist
        }

    private fun link(
        text: String,
        run: () -> Unit,
    ) = ActionLink(text) { run() }.apply { font = font(JBFont.small()) }

    /** Pixel insets: values here are already scaled for the screen and the canvas zoom, unlike JBUI's self-scaling borders. */
    private fun pad(
        top: Int = 0,
        left: Int = 0,
        bottom: Int = 0,
        right: Int = 0,
    ) = pixelBorder(top, left, bottom, right)

    private fun italic(base: Font) = font(base).deriveFont(font(base).style or Font.ITALIC)

    private fun label(
        text: String,
        font: Font,
        color: Color? = null,
    ) = JLabel(text).apply {
        this.font = font
        color?.let { foreground = it }
    }

    private fun text(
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
        const val INDENT = 20
        const val TOGGLE = 14
        const val ICON = 16

        /** File summaries show this many lines until expanded; folder cards on an explorer page a few more. */
        const val FILE_LINES = 2
        const val FOLDER_CARD_LINES = 3
        private const val SECTION_GAP = 10
        private const val LEAD_GAP = 14
        private const val PREVIEW_ENTRIES = 8
    }
}

/** Identities a row also stands for: a folder shown as its only file, or the node an explorer page leads with. */
internal const val SUMMARY_ALIASES = "summary-aliases"
