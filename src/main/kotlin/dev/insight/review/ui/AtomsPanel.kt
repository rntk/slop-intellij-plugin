package dev.insight.review.ui

import com.intellij.openapi.project.Project
import com.intellij.ui.awt.RelativePoint
import com.intellij.util.concurrency.AppExecutorUtil
import com.intellij.util.ui.JBUI
import dev.insight.InsightBundle
import dev.insight.linkedtext.LinkedTextFollower
import dev.insight.linkedtext.ReportLink
import dev.insight.linkedtext.summaryTextNavigator
import dev.insight.model.PatchSource
import dev.insight.model.ReviewSource
import dev.insight.review.AtomGrouping
import dev.insight.review.ReviewVocabulary
import dev.insight.review.ReviewedFiles
import dev.insight.review.TopicOutline
import dev.insight.review.atoms.AtomChatFocus
import dev.insight.review.atoms.AtomDocument
import dev.insight.review.atoms.AtomEntry
import dev.insight.review.atoms.AtomRef
import dev.insight.review.atoms.AtomUnit
import dev.insight.review.followingTop
import dev.insight.ui.uiCoroutineScope
import kotlinx.coroutines.cancel
import java.awt.KeyboardFocusManager
import java.awt.Point
import java.awt.Rectangle
import java.awt.event.MouseEvent
import java.awt.geom.Rectangle2D
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicBoolean
import javax.accessibility.Accessible
import javax.accessibility.AccessibleContext
import javax.swing.JComponent
import javax.swing.JMenuItem
import javax.swing.JPanel
import javax.swing.JPopupMenu
import javax.swing.SwingUtilities
import kotlin.math.ceil
import kotlin.math.roundToInt

internal class AtomsPanelActions(
    val openFile: (String) -> Unit = {},
    val showDiffCard: ((String) -> Unit)? = null,
    val setViewed: ((String, Boolean) -> Unit)? = null,
    /** Rebuilds the page, e.g. after the next page of files was asked for. */
    val refresh: () -> Unit = {},
    /** Chats about the page's parts; null leaves the chat buttons out. */
    val chat: AtomChatPort? = null,
    val contextHost: AtomsContextHost = AtomsContextHost(),
)

/**
 * The Atoms view: a document whose middle column is a wall of brief atom summaries per file, grouped by the topic or
 * grouping rail on the right. The left margin shows source instead of summaries: a rail card's files, a file heading's
 * whole file or diff, or the snippet a summary sentence cites with those rows highlighted. Hovering previews over what a
 * click pinned; Back (Escape) unpins before it moves the camera back.
 */
internal class AtomsPanel(
    private val card: AtomsContent,
    private val view: AtomsReadingState,
    private val actions: AtomsPanelActions,
    vocabulary: ReviewVocabulary = ReviewVocabulary.DIFF,
    project: Project? = null,
    memory: CameraMemory = CameraMemory(),
    highlights: SourceSyntaxHighlights? = null,
    private val indexes: AtomSourceIndexCache = AtomSourceIndexCache(),
    reviewed: ReviewedFiles? = null,
    /** The IDE's own viewers for whole files and diffs; without them the cards paint their code. */
    nativeViewers: ((ReviewSource) -> JComponent)? = null,
) : DocumentColumnsPanel(vocabulary, project, memory),
    Accessible {
    val document: AtomDocument? = card.summaries?.let(::AtomDocument)

    /** Whether the rail shows atom topics beside each unit's block rather than file topics beside whole files. */
    private val atomTopicRail = card.grouping == AtomGrouping.ATOM_TOPICS
    private val fileMarks = card.files.associate { it.path to view.viewed.forFile(it, reviewed) }
    private val rail =
        atomsRailPlan(
            card,
            view.showOnlyUnviewed,
            if (view.showOnlyUnviewed) {
                fileMarks.mapValues { (path, marks) -> marks.fileViewed(document?.file(path)?.entries.orEmpty()) }
            } else {
                emptyMap()
            },
            atomEntries = ::wallEntries,
        )
    val outline: TopicOutline get() = rail.outline
    private val fileSummaries: Map<String, String> get() = rail.fileSummaries

    /** The units [path]'s wall builds blocks for, in order: viewed ones are left out while only unviewed ones show. */
    private fun wallEntries(path: String): List<AtomEntry> {
        val entries = document?.file(path)?.entries.orEmpty()
        val marks = fileMarks[path]
        if (!view.showOnlyUnviewed || marks == null) return entries
        return entries.filterNot { marks.viewed(it, null) == true }
    }

    private class SectionOverlay(
        val file: ReviewSource,
        val body: AtomWallBody,
        val fileMark: AtomFileMark,
        val chat: AtomWallChatButtons?,
    )

    /** Where section [index]'s body shows now, in document pixels: cut short while the section folds away. */
    private fun bodyBounds(index: Int): Rectangle {
        val bounds = checkNotNull(sectionBounds(index))
        val bodyTop = checkNotNull(sectionBodyTop(index))
        val body = overlays.getOrNull(index)?.body ?: sectionView(index) as AtomWallBody
        val shown = minOf(body.height, bounds.y + bounds.height - bodyTop).coerceAtLeast(0)
        return Rectangle(bounds.x + SECTION_BORDER, bodyTop, body.width, shown)
    }

    private fun markBounds(index: Int): Rectangle {
        val body = bodyBounds(index)
        return Rectangle(body.x + scaled(AtomWallBody.PAD), body.y, overlays[index].body.marks.gutterWidth, body.height)
    }

    private fun chatBounds(index: Int): Rectangle {
        val body = bodyBounds(index)
        val stripWidth = AtomWallChatButtons.stripWidth()
        return Rectangle(body.x + body.width - scaled(AtomWallBody.PAD) - stripWidth, body.y, stripWidth, body.height)
    }

    /** The time transitions run on; tests step it by hand. */
    internal var clock: () -> Long = System::currentTimeMillis

    /** How rows, blocks and whole files fold away and back on this page. */
    private val transitions = AtomRowTransitions()
    private val transitionTimer = javax.swing.Timer(FRAME_MS) { stepTransitions() }.apply { isCoalesce = true }

    /** Set once the rail no longer matches the page, as when a whole file folded away; rebuilds once rows settle. */
    private var rebuildWhenSettled = false

    /** Rows that start gone and unfold from the first frame on, as after the filter turned off. */
    private var revealOnFirstFrame: List<String> = emptyList()

    /** The part whose note is shown, to keep its block's height current while rows move. */
    private var shownAtomPart: DocumentPart? = null

    private var overlays: List<SectionOverlay> = emptyList()

    private val chatPort = actions.chat
    private var chatSubscription: com.intellij.openapi.Disposable? = null
    private val cardMargin = JBUI.scale(CARD_MARGIN)
    private val summaryScope = project?.let { uiCoroutineScope(it) }
    private val summaryPaths = card.files.map { it.path }
    private val sources =
        AtomSourceCards(
            project,
            highlights,
            actions.openFile,
            indexes,
            nativeViewers,
            AtomCardResize(drag = { widen, _ -> widenCard(widen) }, reset = { resizeCard(null) }),
            installFileMenu = { component, file -> installEntryMenu(component, EntryTarget.OfFile(file), null) },
            summaryPane = ::summaryPane,
            onSummaryRendered = ::relayoutNote,
            onSourceRendered = { body ->
                installNoteHover(body)
                relayoutNote()
            },
        ) { atomCardMaxHeight(height, cardMargin, JBUI.scale(MIN_CARD_HEIGHT)) }

    private fun summaryPane(
        summary: String,
        width: Int,
        path: String?,
        entryPaths: List<String>,
    ): AtomSummaryPane? {
        val project = project?.takeUnless { it.isDisposed } ?: return null
        val scope = summaryScope ?: return null
        val host = actions.contextHost
        return AtomSummaryPane(project, scope, summary, width).apply {
            navigator =
                summaryTextNavigator(
                    project,
                    path,
                    entryPaths,
                    summaryPaths,
                    vocabulary == ReviewVocabulary.DIFF,
                ) { link, target, absolute ->
                    captureReportLinkContextPick(
                        project,
                        link.kind,
                        target,
                        link.lines,
                        card.files,
                        card.reviewSummaries?.tree,
                        host.reviewDestinations(),
                        host.summaryActions,
                        host.openOnWall,
                        host.openOnCanvas,
                        absolute,
                    )
                }
            markdown = summary
        }
    }

    /** The height of the block the shown sentence belongs to, in document pixels; 0 when no part is shown. */
    private var shownBlockHeight = 0
    private var placedWidth = -1
    private var placedHeight = -1
    private val itemsByKey = HashMap<String, RailItem>()
    private val disposed = AtomicBoolean(false)
    private var prewarmTask: Future<*>? = null

    override val docMinWidth: Int get() = scaled(ATOM_DOC_WIDTH)
    override val marginMinWidth: Int get() = scaled(ATOM_MARGIN_WIDTH)
    override val previewOverridesPin: Boolean get() = true
    override val delayHoverPreview: Boolean get() = true
    override val fileNoteFromHeaderOnly: Boolean get() = true
    override val overviewTitles: Boolean get() = true

    init {
        name = "atoms-document"
        val items = rail.items
        items.associateByTo(itemsByKey) { it.key }
        view.documentFiles = documentPage(view.documentFiles, null)
        val emptyMessage =
            if (card.files.isNotEmpty() && outline.files.isEmpty()) InsightBundle.message("atoms.no.unviewed") else vocabulary.noFiles
        // Turning the filter off unfolds what it hid: those rows start gone and unfold once the page is built.
        val revealed = if (view.revealViewed && !view.showOnlyUnviewed) hiddenByFilter() else emptyList()
        view.revealViewed = false
        revealed.forEach(transitions::startGone)
        layoutDocumentWithEmpty(
            outline.files,
            emptyMap(),
            items,
            rail.depth,
            loaded = view.documentFiles,
            emptyMessage = emptyMessage,
        ) { next ->
            view.documentFiles = next
            actions.refresh()
        }
        overlays = List(sectionCount, ::createOverlay)
        // Keep gutters first in the component order for accessibility.
        overlays.forEach { add(it.body.marks) }
        overlays.forEach { add(it.fileMark) }
        overlays.forEach { it.chat?.let(::add) }
        chatSubscription = chatPort?.chats?.subscribe { chatsChanged() }
        onCameraChange(::placeMarks)
        addComponentListener(
            object : java.awt.event.ComponentAdapter() {
                override fun componentResized(e: java.awt.event.ComponentEvent) = placeMarks()
            },
        )
        placeMarks()
        onCameraChange {
            view.pinned = pinnedPartKey
            view.pinnedFile = pinnedFilePath
        }
        view.pinned?.let(::findPart)?.let(::pinPart)
            ?: view.pinnedFile?.let { path -> outline.files.indexOfFirst { it.path == path }.takeIf { it >= 0 } }?.let(::pinFile)
        if (revealed.isNotEmpty()) {
            // Unfolding starts with the first frame, so a slow first build does not eat into it.
            revealOnFirstFrame = revealed
            transitionTimer.start()
        }
        val patchFiles = outline.files.take(sectionCount).filterIsInstance<PatchSource>()
        if (patchFiles.isNotEmpty()) {
            prewarmTask =
                AppExecutorUtil.getAppExecutorService().submit {
                    indexes.prewarmPatches(patchFiles) { disposed.get() || Thread.currentThread().isInterrupted }
                }
        }
    }

    private fun createOverlay(index: Int): SectionOverlay {
        val file = outline.files[index]
        val body = sectionView(index) as AtomWallBody
        val marks = body.marks
        marks.onToggle = { hit -> toggleMark(file, body, hit) }
        marks.onHover = { hit ->
            if (hit != null) hoverPart(index, part(file, hit)) else clearOverlayHover()
        }
        marks.onFocus = { row ->
            materializeAround(index)
            val gutter = markBounds(index)
            revealFocusedRow(index, Rectangle(gutter.x, gutter.y + row.y, row.width, row.height))
        }
        val entries = document?.file(file.path)?.entries.orEmpty()
        val fileMark =
            AtomFileMark(file.path) { fileMarks.getValue(file.path).fileViewed(entries) }.apply {
                sync()
                onToggle = { toggleFileMark(index, file.path) }
                onHover = { entered -> if (entered) hoverFileHeader(index) else clearOverlayHover() }
                onFocus = {
                    materializeAround(index)
                    if (sectionHeaderArea(index) == null) sectionBounds(index)?.let { focusOn(it, null) }
                }
            }
        val chat = createChatStrip(index, file, body)
        return SectionOverlay(file, body, fileMark, chat)
    }

    private fun createChatStrip(
        index: Int,
        file: ReviewSource,
        body: AtomWallBody,
    ): AtomWallChatButtons? {
        val port = chatPort ?: return null
        if (body.showingFileSummary || body.blocks.isEmpty()) return null
        return AtomWallChatButtons(body, port, key = { hit -> chatFocus(hit).key }) { hit -> openPartChat(file, hit) }.apply {
            onHover = { hit ->
                if (hit != null) hoverPart(index, part(file, hit)) else clearOverlayHover()
            }
            onFocus = { row ->
                materializeAround(index)
                val strip = chatBounds(index)
                revealFocusedRow(index, Rectangle(strip.x, strip.y + row.y, row.width, row.height))
            }
        }
    }

    private fun revealFocusedRow(
        index: Int,
        target: Rectangle,
    ) {
        val visible = Rectangle2D.Double(0.0, 0.0, width.toDouble(), height.toDouble())
        val screen = toScreen(target)
        if (screen.y < (sectionHeaderBottom(index) ?: 0.0) || !visible.contains(screen)) {
            focusOn(target, null)
        }
    }

    private fun overlay(path: String): SectionOverlay? = overlays.firstOrNull { it.file.path == path }

    override fun getAccessibleContext(): AccessibleContext {
        if (accessibleContext == null) accessibleContext = object : AccessibleJComponent() {}
        return accessibleContext
    }

    override fun isOptimizedDrawingEnabled() = false

    override fun headerTabs(file: ReviewSource): List<HeaderTab> {
        if (atomTopicRail || fileSummaries[file.path] == null) return emptyList()
        val active = view.fileTab(file.path)
        return listOf(
            HeaderTab(
                label = InsightBundle.message("atoms.file.tab.atoms"),
                selected = active == AtomFileTab.ATOMS,
                tooltip = InsightBundle.message("atoms.file.tab.atoms.tooltip"),
            ) { selectFileTab(file.path, AtomFileTab.ATOMS) },
            HeaderTab(
                label = InsightBundle.message("atoms.file.tab.summary"),
                selected = active == AtomFileTab.SUMMARY,
                tooltip = InsightBundle.message("atoms.file.tab.summary.tooltip"),
            ) { selectFileTab(file.path, AtomFileTab.SUMMARY) },
        )
    }

    private fun selectFileTab(
        path: String,
        tab: AtomFileTab,
    ) {
        if (view.fileTab(path) == tab) return
        view.setFileTab(path, tab)
        if (view.pinned?.startsWith("$path#") == true) {
            view.pinned = null
            clearPins()
        }
        actions.refresh()
    }

    override fun headerLeadingInset(
        file: ReviewSource,
        scale: Double,
    ): Double = (overlay(file.path)?.fileMark?.markWidth ?: 0).takeIf { it > 0 }?.let { (it + JBUI.scale(FILE_MARK_GAP)) * scale } ?: 0.0

    override fun keepHoverOnExit(): Boolean =
        overlays.any { pointerOver(it.body.marks) || pointerOver(it.fileMark) || it.chat?.let(::pointerOver) == true }

    override fun hover(
        document: java.awt.geom.Point2D.Double?,
        screen: Point?,
    ) {
        super.hover(document, screen)
        // Chat buttons follow the pointer at once; the source card waits for its hover delay.
        for ((index, overlay) in overlays.withIndex()) {
            val chat = overlay.chat ?: continue
            val row =
                screen?.let { point ->
                    toScreen(bodyBounds(index)).takeIf { it.contains(point) }?.let { ((point.y - it.y) / camera.zoom).toInt() }
                }
            chat.hover(row)
        }
    }

    // Chats

    /** The chat focus of a wall row: a summary sentence, or a whole atom for its heading. */
    private fun chatFocus(hit: AtomRef): AtomChatFocus {
        val summary = hit.entry.summary
        return hit.segment?.let { AtomChatFocus.Sentence(hit.unit, it, summary) } ?: AtomChatFocus.Block(hit.unit, summary)
    }

    private fun fileChatFocus(path: String) = AtomChatFocus.File(path, document?.file(path)?.entries.orEmpty(), fileSummaries[path])

    /** The files [item] spans, in document order. */
    private fun itemFiles(item: RailItem): List<ReviewSource> =
        outline.files.subList(item.first, (item.last + 1).coerceAtMost(outline.files.size))

    /** The units [item] stands beside per file: an atom topic card's own units, else its files' every unit. */
    private fun itemEntries(item: RailItem): Map<String, List<AtomEntry>> =
        (item.anchor as? AtomTopicSpan)?.entriesByPath
            ?: itemFiles(item).associate { it.path to document?.file(it.path)?.entries.orEmpty() }

    private fun topicChatFocus(item: RailItem): AtomChatFocus.Topic {
        val entries = itemEntries(item)
        return AtomChatFocus.Topic(
            id = item.name,
            title = item.title,
            outline = item.tooltip.orEmpty(),
            files = entries.keys.toList(),
            entries = entries,
            summary = item.summary,
            noun = card.grouping.noun.replaceFirstChar(Char::titlecase),
        )
    }

    /** A chat about everything the page shows. */
    fun reviewChatFocus(): AtomChatFocus.Review {
        val files = outline.files.map { it.path }
        return AtomChatFocus.Review(card.scope?.label, files, files.associateWith { document?.file(it)?.entries.orEmpty() })
    }

    /** An atom topic card spans its first unit's block to its last one's, cut short where their sections fold away. */
    override fun itemSpan(item: RailItem): Pair<Int, Int>? {
        val span = item.anchor as? AtomTopicSpan ?: return null
        val top = blockEdge(span.first, top = true) ?: return null
        val bottom = blockEdge(span.last, top = false) ?: lastSectionBottom() ?: return null
        return top to maxOf(top, bottom)
    }

    override fun stretchAnchoredItems(
        bodies: List<JComponent>,
        items: List<RailItem>,
        neededHeight: (RailItem) -> Int,
        interBodyGap: Int,
    ) {
        if (items.none { it.anchor is AtomTopicSpan }) return

        class BlockSlot(
            val section: Int,
            val wall: AtomWallBody,
            val block: AtomWallBody.Block,
        )
        val flat = mutableListOf<BlockSlot>()
        val indexOf = HashMap<Pair<Int, String>, Int>()
        bodies.forEachIndexed { section, body ->
            val wall = body as? AtomWallBody ?: return@forEachIndexed
            for (block in wall.blocks) {
                indexOf[section to block.entry.unit.id] = flat.size
                flat += BlockSlot(section, wall, block)
            }
        }
        if (flat.isEmpty()) return
        val pad = JBUI.scale(AtomWallBody.PAD)
        val blockGap = JBUI.scale(AtomWallBody.GAP)
        val heights = flat.map { it.block.naturalHeight }
        val gaps =
            (0 until flat.lastIndex).map { i ->
                val a = flat[i]
                val b = flat[i + 1]
                if (a.section == b.section) {
                    blockGap
                } else {
                    pad + interBodyGap + ((a.section + 1) until b.section).sumOf { bodies[it].preferredSize.height + interBodyGap } + pad
                }
            }
        val needs =
            items.mapNotNull { item ->
                val span = item.anchor as? AtomTopicSpan ?: return@mapNotNull null
                val firstIdx = indexOf[span.first.section to span.first.entry.unit.id] ?: return@mapNotNull null
                if (span.last.section < bodies.size) {
                    val lastIdx = indexOf[span.last.section to span.last.entry.unit.id] ?: return@mapNotNull null
                    CardNeed(firstIdx..lastIdx, neededHeight(item))
                } else {
                    val lastBuilt = span.slots.lastOrNull { it.section < bodies.size } ?: return@mapNotNull null
                    val lastIdx = indexOf[lastBuilt.section to lastBuilt.entry.unit.id] ?: return@mapNotNull null
                    val trailing =
                        pad + SECTION_BORDER +
                            ((lastBuilt.section + 1) until bodies.size).sumOf { bodies[it].preferredSize.height + interBodyGap }
                    CardNeed(firstIdx..lastIdx, neededHeight(item), trailing)
                }
            }
        if (needs.isEmpty()) return
        val extra = spanStretch(heights, gaps, needs)
        val dirty = linkedSetOf<AtomWallBody>()
        for (i in extra.indices) {
            if (extra[i] > 0) {
                flat[i].block.extraHeight = extra[i]
                dirty += flat[i].wall
            }
        }
        dirty.forEach { it.relayout() }
    }

    /** The top or bottom of [slot]'s block in document pixels, kept inside its section; null when its section isn't built. */
    private fun blockEdge(
        slot: AtomRailSlot,
        top: Boolean,
    ): Int? {
        if (slot.section >= sectionCount) return null
        val bounds = sectionBounds(slot.section) ?: return null
        val bodyTop = sectionBodyTop(slot.section) ?: return null
        val body = overlays.getOrNull(slot.section)?.body ?: sectionView(slot.section) as? AtomWallBody ?: return null
        val block = body.blocks.firstOrNull { it.entry.unit.id == slot.entry.unit.id } ?: return null
        val y = bodyTop + if (top) block.top else block.bottom
        return y.coerceIn(bounds.y, bounds.y + bounds.height)
    }

    private fun lastSectionBottom(): Int? = sectionBounds(sectionCount - 1)?.let { it.y + it.height }

    private fun openPartChat(
        file: ReviewSource,
        hit: AtomRef,
    ) {
        pinPart(part(file, hit))
        chatPort?.open?.invoke(chatFocus(hit))
    }

    private fun chatButton(
        focus: () -> AtomChatFocus,
        what: String,
    ): JComponent? {
        val port = chatPort ?: return null
        val key = focus().key
        return AtomChatButton({ port.marker(key) }, what) { port.open(focus()) }.apply {
            name = "atoms-card-chat"
            revealed = true
        }
    }

    /** Repaints every chat button and icon, as when a chat starts, answers or is shown. */
    fun chatsChanged() {
        overlays.forEach { it.chat?.repaint() }
        repaint()
    }

    /** Brings what [focus] is about into view and shows it, as the chat pane's Show link asks. */
    fun revealChat(focus: AtomChatFocus) {
        when (focus) {
            is AtomChatFocus.Sentence, is AtomChatFocus.Block -> {
                val unit = if (focus is AtomChatFocus.Sentence) focus.unit else (focus as AtomChatFocus.Block).unit
                val segment = (focus as? AtomChatFocus.Sentence)?.segment
                val index = outline.files.indexOfFirst { it.path == unit.path }.takeIf { it >= 0 } ?: return
                val found = findPart(partKey(unit, segment)) ?: findPart(partKey(unit, null)) ?: return focusFile(index)
                val top = overlay(unit.path)?.body?.blockTop(unit.id) ?: 0
                val bounds = sectionBounds(index) ?: return
                focusOn(Rectangle(bounds.x, sectionBodyTop(index)!! + top, bounds.width, scaled(CHAT_FOCUS_BAND)), null)
                pinPart(found)
            }
            is AtomChatFocus.File ->
                outline.files
                    .indexOfFirst { it.path == focus.path }
                    .takeIf { it >= 0 }
                    ?.let(::focusFile)
            is AtomChatFocus.Topic -> itemsByKey.values.firstOrNull { it.name == focus.id }?.let { focusItem(it.key) }
            is AtomChatFocus.Review -> Unit
        }
    }

    override fun headerChat(file: ReviewSource): HeaderChat? {
        val port = chatPort ?: return null
        val focus = fileChatFocus(file.path)
        val marker = port.marker(focus.key)
        return HeaderChat(
            atomChatTooltip(InsightBundle.message("atoms.chat.about.file"), marker),
            marker.talked,
            marker.busy,
            marker.open,
        ) {
            outline.files
                .indexOfFirst { it.path == file.path }
                .takeIf { it >= 0 }
                ?.let(::pinFile)
            port.open(fileChatFocus(file.path))
        }
    }

    override fun itemChatAction(item: RailItem): Pair<String, () -> Unit>? {
        val port = chatPort ?: return null
        if (item.placeholder) return null
        val what = InsightBundle.message("atoms.chat.about.topic", card.grouping.noun)
        return atomChatTooltip(what, port.marker(AtomChatFocus.Topic.keyOf(item.name))) to { port.open(topicChatFocus(item)) }
    }

    override fun doLayout() {
        super.doLayout()
        placeMarks()
    }

    override fun paintScreen(g: java.awt.Graphics2D) {
        if (placedWidth != width || placedHeight != height) placeMarks()
        super.paintScreen(g)
    }

    /** Creates section [index]'s checkboxes and chat buttons if it has none yet; they are placed by the next [placeMarks]. */
    private fun materialize(index: Int) {
        val overlay = overlays.getOrNull(index) ?: return
        synchronized(treeLock) {
            overlay.body.marks.materialize()
            overlay.chat?.materialize()
        }
    }

    /** Creates the controls of section [index] and of its neighbours, so keyboard focus can move on into them. */
    private fun materializeAround(index: Int) {
        for (near in index - 1..index + 1) materialize(near)
        placeMarks()
    }

    /**
     * Places every section's controls over the page, first creating them for the sections near the screen. Holds the AWT tree
     * lock, as Swing layout does, so a resize handled on the EDT cannot interleave with a layout on another thread, as in tests.
     */
    private fun placeMarks() = synchronized(treeLock) { placeMarksLocked() }

    private fun placeMarksLocked() {
        placedWidth = width
        placedHeight = height
        // Controls exist only for the sections within a screen above or below the visible area; the rest are painted without
        // them. Only rows count: panned sideways, a section's chat buttons can show while its checkbox gutter is off screen.
        val visible = width > 0 && height > 0
        overlays.forEachIndexed { index, overlay ->
            val marks = screenBounds(markBounds(index))
            if (visible && marks.y < 2 * height && marks.y + maxOf(marks.height, 1) > -height) {
                materialize(index)
            }
            overlay.body.marks.place(marks, camera.zoom, headerClip(index, marks.y))
            overlay.fileMark.place(sectionHeaderArea(index), sectionHeaderHeight)
            overlay.chat?.let { chat ->
                val bounds = screenBounds(chatBounds(index))
                chat.place(bounds, camera.zoom, headerClip(index, bounds.y))
            }
        }
    }

    private fun screenBounds(target: Rectangle): Rectangle {
        val screen = toScreen(target)
        val x = screen.x.roundToInt()
        val y = screen.y.roundToInt()
        return Rectangle(x, y, (screen.maxX.roundToInt() - x).coerceAtLeast(1), screen.maxY.roundToInt() - y)
    }

    private fun headerClip(
        index: Int,
        y: Int,
    ): Int = sectionHeaderBottom(index)?.let { ceil(it).toInt() - y } ?: 0

    private fun markControls() =
        overlays.flatMap { overlay ->
            listOf(overlay.fileMark) +
                overlay.body.marks.components
                    .asList()
        }

    /** The viewed checkbox that has keyboard focus, if one of this page's has. */
    private fun focusedMark(): java.awt.Component? {
        val focus = KeyboardFocusManager.getCurrentKeyboardFocusManager().focusOwner ?: return null
        if (!SwingUtilities.isDescendingFrom(focus, this)) return null
        return focus.takeIf { it in markControls() }
    }

    /** The viewed checkbox that has keyboard focus, by file and row, so a rebuilt page can focus it again. */
    fun focusedMarkKey(): MarkKey? {
        val focus = focusedMark() ?: return null
        val overlay = overlays.firstOrNull { it.fileMark === focus || it.body.marks.hitOf(focus) != null } ?: return null
        val hit = overlay.body.marks.hitOf(focus)
        return MarkKey(overlay.file.path, hit?.unit?.id, hit?.segment)
    }

    /** Focuses the checkbox of [key] once shown; its file's checkbox when the row is gone, the page when the file is. */
    fun restoreMarkFocus(key: MarkKey) {
        val index = overlays.indexOfFirst { it.file.path == key.path }
        val overlay = overlays.getOrNull(index)
        if (overlay != null) materialize(index)
        val row = key.unitId?.let { overlay?.body?.marks?.markOf(it, key.segment) }
        SwingUtilities.invokeLater {
            if (disposed.get()) return@invokeLater
            val next = row?.takeIf { it.isShowing } ?: overlay?.fileMark?.takeIf { it.isShowing } ?: this
            if (next.isShowing) next.requestFocusInWindow()
        }
    }

    /** A viewed checkbox by file and row; a null [unitId] is the file's own checkbox. */
    data class MarkKey(
        val path: String,
        val unitId: String?,
        val segment: Int?,
    )

    override fun dispose() {
        disposed.set(true)
        stopSummaryLinks()
        summaryScope?.cancel()
        transitionTimer.stop()
        prewarmTask?.cancel(true)
        prewarmTask = null
        try {
            chatSubscription?.dispose()
            chatSubscription = null
        } finally {
            try {
                sources.dispose()
            } finally {
                super.dispose()
            }
        }
    }

    override fun addNotify() {
        super.addNotify()
        if (!disposed.get()) overlays.forEach { it.body.summaryPane?.watchLinks() }
    }

    override fun removeNotify() {
        stopSummaryLinks()
        super.removeNotify()
    }

    private fun stopSummaryLinks() {
        overlays.forEach { it.body.summaryPane?.unwatchLinks() }
    }

    // Sections

    override fun sectionBody(file: ReviewSource): JComponent {
        val entries = document?.file(file.path)?.entries.orEmpty()
        val placeholder =
            InsightBundle.message(
                when {
                    document != null -> "atoms.document.no.atoms"
                    vocabulary == ReviewVocabulary.CODE -> "atoms.document.pending.file"
                    else -> "atoms.document.pending.change"
                },
            )
        val fileSummary = fileSummaries[file.path]?.takeIf { !atomTopicRail && view.fileTab(file.path) == AtomFileTab.SUMMARY }
        val bodyWidth = docMinWidth - 2 * SECTION_BORDER
        val summaryPane = fileSummary?.let { summaryPane(it.trim(), bodyWidth, file.path, listOf(file.path)) }
        return AtomWallBody(
            file.path,
            entries,
            bodyWidth,
            placeholder,
            fileMarks.getValue(file.path),
            view.showOnlyUnviewed,
            fileSummary,
            chatGutter = if (chatPort != null) AtomWallChatButtons.gutterWidth() else 0,
            summaryPane = summaryPane,
            topics = if (atomTopicRail) emptyMap() else card.atomTopics,
        ).also { wall ->
            wall.transitions = transitions
            wall.relayout()
            summaryPane?.onRendered = {
                val anchor = captureAnchor()
                if (wall.relayout()) {
                    refreshShownBlockHeight()
                    relayoutSections()
                    anchor?.let(::restoreAnchor)
                    placeMarks()
                }
                repaint()
            }
        }
    }

    override fun sectionShown(
        index: Int,
        file: ReviewSource,
    ): Double = transitions.shown(AtomWallBody.fileKey(file.path))

    override fun sectionAlpha(index: Int): Double = sectionPath(index)?.let { transitions.alpha(AtomWallBody.fileKey(it)) } ?: 1.0

    private fun toggleMark(
        file: ReviewSource,
        body: AtomWallBody,
        hit: AtomRef,
    ) {
        val marks = fileMarks.getValue(body.path)
        val shared = marks.toggle(hit.entry, hit.segment, document?.file(body.path)?.entries.orEmpty())
        body.marks.sync(hit)
        overlay(file.path)?.fileMark?.sync()
        pinPart(part(file, hit))
        if (shared != null) actions.setViewed?.invoke(body.path, shared)
        if (view.showOnlyUnviewed && !disposed.get()) foldViewed(listOf(overlays.indexOfFirst { it.file.path == file.path }), hold = true)
    }

    private fun toggleFileMark(
        index: Int,
        path: String,
    ) {
        val entries = document?.file(path)?.entries.orEmpty()
        val value = fileMarks.getValue(path).toggleFile(entries)
        val overlay = overlays[index]
        overlay.body.marks.syncAll()
        overlay.fileMark.sync()
        pinFile(index)
        actions.setViewed?.invoke(path, value)
        if (view.showOnlyUnviewed && !disposed.get()) foldViewed(listOf(index), hold = true)
    }

    // Folding viewed rows away

    /** Whether the page animates now; a page that does not changes at once. */
    fun animatesNow(): Boolean = isAnimated()

    /**
     * Folds every viewed row, block and file away at once, as when the reader turns on Show only unviewed, then rebuilds the
     * page without them. False when nothing animates or nothing is viewed, so the host rebuilds at once.
     */
    fun hideViewed(): Boolean {
        if (!isAnimated() || overlays.isEmpty()) return false
        overlays.forEach { it.body.dimViewed = true }
        if (!foldViewed(overlays.indices, hold = false)) return false
        rebuildWhenSettled = true
        return true
    }

    /** What Show only unviewed hides on this page, as transition keys: whole viewed files, else viewed blocks and sentences. */
    private fun hiddenByFilter(): List<String> =
        buildList {
            for (file in outline.files) {
                val marks = fileMarks[file.path] ?: continue
                val entries = document?.file(file.path)?.entries.orEmpty()
                if (marks.fileViewed(entries) == true) {
                    add(AtomWallBody.fileKey(file.path))
                    continue
                }
                for (entry in entries) {
                    val id = entry.unit.id
                    if (marks.viewed(entry, null) == true) {
                        add(AtomWallBody.blockKey(file.path, id))
                        continue
                    }
                    for (segment in entry.sentenceIndices()) {
                        if (marks.viewed(entry, segment) == true) add(AtomWallBody.itemKey(file.path, id, segment))
                    }
                }
            }
        }

    /**
     * Sets sections [indices]' rows to leave or stay as their marks say: a viewed file leaves whole, else its viewed blocks,
     * else its viewed sentences. With [hold] they wait for the reader to pause first. True when anything is leaving.
     */
    private fun foldViewed(
        indices: Iterable<Int>,
        hold: Boolean,
    ): Boolean {
        val now = clock()
        var leaving = false

        fun target(
            key: String,
            hidden: Boolean,
            parentHidden: Boolean,
        ) {
            when {
                // The section or block folds as one; rows inside stay as they are.
                parentHidden -> if (transitions.pending(key)) transitions.show(key, now)
                hidden -> {
                    if (!transitions.gone(key)) leaving = true
                    transitions.hide(key, now, hold)
                }
                else -> transitions.show(key, now)
            }
        }
        for (index in indices) {
            val overlay = overlays.getOrNull(index) ?: continue
            val path = overlay.file.path
            val marks = fileMarks.getValue(path)
            val fileHidden = marks.fileViewed(document?.file(path)?.entries.orEmpty()) == true
            target(AtomWallBody.fileKey(path), fileHidden, parentHidden = false)
            for (block in overlay.body.blocks) {
                val id = block.entry.unit.id
                val blockHidden = marks.viewed(block.entry, null) == true
                target(AtomWallBody.blockKey(path, id), blockHidden, fileHidden)
                for (item in block.items) {
                    val itemHidden = marks.viewed(block.entry, item.segment) == true
                    target(AtomWallBody.itemKey(path, id, item.segment), itemHidden, fileHidden || blockHidden)
                }
            }
        }
        if (isAnimated()) {
            repaint()
            if (transitions.active) transitionTimer.start()
        } else {
            val anchor = captureAnchor()
            transitions.finish()
            applyTransitions(anchor)
            settle()
        }
        return leaving
    }

    /** Advances the transitions to [clock] now, as a frame would. */
    @org.jetbrains.annotations.TestOnly
    internal fun stepTransitionsNow() = stepTransitions()

    private fun stepTransitions() {
        if (disposed.get()) {
            transitionTimer.stop()
            return
        }
        val now = clock()
        if (revealOnFirstFrame.isNotEmpty()) {
            revealOnFirstFrame.forEach { transitions.show(it, now) }
            revealOnFirstFrame = emptyList()
        }
        val anchor = captureAnchor()
        val moving = transitions.moving
        val active = transitions.step(now)
        if (moving || transitions.moving) applyTransitions(anchor) else repaint()
        if (!active) {
            transitionTimer.stop()
            settle()
        }
    }

    /** What the reader sees at the top of the view: kept in place while rows above it fold or unfold. */
    private class ViewAnchor(
        val section: Int,
        val row: Pair<String, Int>?,
        val offset: Double,
    )

    private fun captureAnchor(): ViewAnchor? {
        val y = camera.y
        val index = (0 until sectionCount).lastOrNull { checkNotNull(sectionBounds(it)).y <= y } ?: return null
        val bounds = checkNotNull(sectionBounds(index))
        val bodyTop = checkNotNull(sectionBodyTop(index))
        val local = y - bodyTop
        val row = if (local >= 0) overlays.getOrNull(index)?.body?.anchorAt(local.toInt()) else null
        return ViewAnchor(index, row, if (row != null) local - local.toInt() else y - bounds.y)
    }

    private fun restoreAnchor(anchor: ViewAnchor) {
        val bounds = sectionBounds(anchor.section) ?: return
        val y =
            anchor.row?.let { row ->
                overlays.getOrNull(anchor.section)?.body?.positionOf(row)?.let {
                    checkNotNull(sectionBodyTop(anchor.section)) + it +
                        anchor.offset
                }
            } ?: (bounds.y + anchor.offset)
        shiftCamera(y - camera.y)
    }

    /** Lays the page out again as far as each row is shown now, keeping the reader's place and keyboard focus. */
    private fun applyTransitions(anchor: ViewAnchor?) {
        val focused = focusedMark()
        for (overlay in overlays) {
            overlay.body.relayout()
            overlay.body.marks.rowsMoved()
            overlay.chat?.rowsMoved()
        }
        relayoutSections()
        anchor?.let(::restoreAnchor)
        contentChanged()
        refreshShownBlockHeight()
        placeMarks()
        focused?.let(::keepFocusNear)
        // Places the note, the controls and the scrollbars for the new layout and camera.
        notifyChanged()
        repaint()
    }

    /** Moves keyboard focus off a checkbox whose row left, to the next one still shown, else the one before. */
    private fun keepFocusNear(focused: java.awt.Component) {
        if (focused.isVisible) return
        val controls = markControls()
        val index = controls.indexOf(focused).takeIf { it >= 0 } ?: return
        val next =
            (index + 1 until controls.size).firstOrNull { controls[it].isVisible }
                ?: (index - 1 downTo 0).firstOrNull { controls[it].isVisible }
        (next?.let(controls::get) ?: this).requestFocusInWindow()
    }

    /**
     * Once rows settle: a pinned row that left hands its preview to the next row still shown, and a page whose files left
     * is rebuilt so its rail matches; so is an atom-topic rail whose blocks left, since its spans count and join blocks.
     * Rebuilding last, since it replaces this panel.
     */
    private fun settle() {
        handOverPin()
        val filesLeft = overlays.any { transitions.gone(AtomWallBody.fileKey(it.file.path)) }
        if (rebuildWhenSettled || filesLeft || (atomTopicRail && blocksLeft())) {
            rebuildWhenSettled = false
            actions.refresh()
        }
    }

    /** Whether any block folded away on this page; blocks hidden when it was built have no transition and do not count. */
    private fun blocksLeft(): Boolean =
        overlays.any { overlay ->
            val path = overlay.file.path
            document
                ?.file(path)
                ?.entries
                .orEmpty()
                .any { transitions.gone(AtomWallBody.blockKey(path, it.unit.id)) }
        }

    private fun handOverPin() {
        val ref = pinnedPartKey?.let(::findPart)?.data as? AtomRef ?: return
        val overlay = overlay(ref.unit.path) ?: return
        val body = overlay.body
        if (transitions.gone(AtomWallBody.fileKey(ref.unit.path))) {
            clearPins()
            return
        }
        if (body.takesInput(ref)) return
        val rows =
            body.blocks.flatMap { block ->
                listOf(AtomRef(block.entry, null)) + block.items.map { AtomRef(block.entry, it.segment) }
            }
        val at = rows.indexOfFirst { it.unit.id == ref.unit.id && it.segment == ref.segment }
        val next = (at + 1 until rows.size).map(rows::get).firstOrNull(body::takesInput)
        if (next != null) pinPart(part(overlay.file, next)) else clearPins()
    }

    override fun partAt(
        file: ReviewSource,
        body: JComponent,
        point: Point,
    ): DocumentPart? {
        val wall = body as? AtomWallBody ?: return null
        if (wall.onFileSummary(point)) return DocumentPart(file, fileSummaryKey(file.path), FileSummaryPart)
        val hit = wall.partAt(point) ?: return null
        return part(file, hit)
    }

    private fun summaryLinkAt(point: Point): Pair<LinkedTextFollower, ReportLink>? =
        sectionBodyAt(point) { body, local ->
            val wall = body as? AtomWallBody ?: return@sectionBodyAt null
            val link = wall.summaryLink(local) ?: return@sectionBodyAt null
            wall.summaryPane?.linksOn(this)?.let { it to link }
        }

    override fun getToolTipText(event: MouseEvent): String? =
        summaryLinkAt(event.point)?.let { (follower, link) -> follower.tooltip(link) } ?: super.getToolTipText(event)

    override fun handleClick(event: MouseEvent): Boolean {
        val (follower, link) = summaryLinkAt(event.point) ?: return false
        follower.activate(link, event.point, shift = event.isShiftDown, inEditor = event.isControlDown || event.isMetaDown)
        return true
    }

    override fun showBodyPopup(event: MouseEvent): Boolean {
        val (follower, link) = summaryLinkAt(event.point) ?: return false
        val menu = JPopupMenu()
        follower.addMenuItems(menu, link, event.point)
        menu.show(this, event.x, event.y)
        return true
    }

    /** The part standing for a file's whole summary: it previews the whole file or diff, like a file heading. */
    private object FileSummaryPart

    private fun part(
        file: ReviewSource,
        ref: AtomRef,
    ) = DocumentPart(file, partKey(ref.unit, ref.segment), ref)

    /** A pinned part of a previous build, if its unit and sentence are still shown. */
    private fun findPart(key: String): DocumentPart? {
        for (overlay in overlays) {
            val file = overlay.file
            if (key == fileSummaryKey(file.path) && overlay.body.showingFileSummary) {
                return DocumentPart(file, key, FileSummaryPart)
            }
            for (block in overlay.body.blocks) {
                val unit = block.entry.unit
                if (partKey(unit, null) == key) return part(file, AtomRef(block.entry, null))
                for (item in block.items) {
                    if (partKey(unit, item.segment) == key) return part(file, AtomRef(block.entry, item.segment))
                }
            }
        }
        return null
    }

    override fun partTop(part: DocumentPart): Int? {
        if (part.data === FileSummaryPart) return 0
        val data = part.data as? AtomRef ?: return null
        return overlay(part.file.path)?.body?.blockTop(data.unit.id)
    }

    override fun partChanged(part: DocumentPart?) {
        shownAtomPart = part
        val data = part?.data as? AtomRef
        for (overlay in overlays) {
            val body = overlay.body
            body.fileActive = part?.data === FileSummaryPart && overlay.file.path == part.file.path
            val active = data?.takeIf { overlay.file.path == part.file.path }
            body.active = active?.let { it.unit.id to it.segment }
            overlay.chat?.active = active
        }
        refreshShownBlockHeight()
        repaint()
    }

    private fun refreshShownBlockHeight() {
        val part = shownAtomPart
        val body = part?.let { overlay(it.file.path) }?.body
        shownBlockHeight =
            when {
                body == null -> 0
                part.data === FileSummaryPart -> body.height
                else ->
                    (part.data as? AtomRef)?.let { ref -> body.blocks.firstOrNull { it.entry.unit.id == ref.unit.id } }?.let {
                        it.bottom -
                            it.top
                    }
                        ?: 0
            }
    }

    // Source card placement

    /**
     * A source card grows into free space beside its column to show its longest lines, or to the width the reader
     * dragged it to; it is as tall as its code up to nearly the view's height. Every card, a sentence's, a file's or a
     * topic's, follows what it describes while short and moves to the top of the view as it grows, as the Tree's preview
     * does, and always stays in view.
     */
    override fun noteBounds(
        component: JComponent,
        anchor: NoteAnchor,
    ): Rectangle {
        val card = component as? AtomSourceCard ?: return super.noteBounds(component, anchor)
        val span =
            atomCardSpan(
                anchor.columnLeft,
                anchor.columnWidth,
                width,
                card.wantedWidth,
                view.cardWidth,
                cardMargin,
                JBUI.scale(MIN_CARD_WIDTH),
            )
        if (card.width != span.width) {
            card.setSize(span.width, Int.MAX_VALUE / 2)
            card.validate()
        }
        val cardHeight = card.preferredSize.height
        val top = anchor.top.roundToInt()
        val bottom = if (anchor.part) top + (shownBlockHeight * camera.zoom).roundToInt() else anchor.bottom.roundToInt()
        val y = followingTop(height, top, bottom, cardHeight, cardMargin)
        return Rectangle(span.x, y, span.width, cardHeight)
    }

    override fun noteRemoved(component: JComponent) = sources.released(component)

    private fun widenCard(widen: Int) {
        if (widen == 0) return
        // The grip reports how far its drag widens the card.
        val shown = components.firstOrNull { it is AtomSourceCard } ?: return
        resizeCard(shown.width + widen)
    }

    private fun resizeCard(width: Int?) {
        view.cardWidth = width
        relayoutNote()
    }

    override fun partNote(
        part: DocumentPart,
        width: Int,
    ): JComponent {
        // A file's summary previews the whole file or diff, as its heading does.
        if (part.data === FileSummaryPart) {
            return sources.file(
                part.file,
                width,
                noteBuildScale,
                chat = chatButton({ fileChatFocus(part.file.path) }, InsightBundle.message("atoms.chat.about.file")),
            )
        }
        val data = part.data as AtomRef
        val document = document
        val rows =
            if (document == null) {
                AtomSentenceRows(data.unit.path, data.unit.kind, unitRows(data.unit), wholeUnit = true, contextBounds(data.unit))
            } else {
                atomSentenceRows(document, data.unit, data.segment)
            }
        val sentence =
            data.segment?.let { segment ->
                document
                    ?.summaries
                    ?.summary(data.unit.id)
                    ?.segments
                    ?.getOrNull(segment)
                    ?.text
            }
        val what = InsightBundle.message(if (data.segment != null) "atoms.chat.about.sentence" else "atoms.chat.about.atom")
        val chat = chatButton({ chatFocus(data) }, what)
        return sources.snippet(part.file, rows, unitTitle(data.unit), sentence, width, noteBuildScale, chat)
    }

    // Files and rail cards

    override fun fileNote(
        file: ReviewSource,
        width: Int,
    ): JComponent =
        sources.file(
            file,
            width,
            noteBuildScale,
            summary = fileSummaries[file.path],
            initialTab = view.previewTab,
            chat = chatButton({ fileChatFocus(file.path) }, InsightBundle.message("atoms.chat.about.file")),
            onTabChanged = { tab ->
                view.previewTab = tab
                relayoutNote()
            },
        )

    override fun cardNote(
        item: RailItem,
        width: Int,
    ): JComponent {
        val span = item.anchor as? AtomTopicSpan
        val files =
            if (span != null) {
                val byPath = outline.files.associateBy { it.path }
                span.entriesByPath.keys.mapNotNull { byPath[it] }
            } else {
                itemFiles(item)
            }
        val unitsByPath = span?.entriesByPath?.mapValues { (_, entries) -> entries.map { it.unit } }.orEmpty()
        return sources.files(
            item.title,
            listOfNotNull(item.tooltip, item.countText, countLabel(files.size)).joinToString(" · "),
            files,
            width,
            noteBuildScale,
            topicSummary = item.summary,
            summaryLabel = item.summaryLabel,
            initialTab = view.previewTab,
            chat =
                if (item.placeholder) {
                    null
                } else {
                    chatButton({ topicChatFocus(item) }, InsightBundle.message("atoms.chat.about.topic", card.grouping.noun))
                },
            unitsByPath = unitsByPath,
            onTabChanged = { tab ->
                view.previewTab = tab
                relayoutNote()
            },
            onWantedWidthChanged = {
                // Slot loading can run inside validation of the current note bounds.
                SwingUtilities.invokeLater { if (!disposed.get()) relayoutNote() }
            },
        )
    }

    override fun openFile(file: ReviewSource) = actions.openFile(file.path)

    override fun showFileAction(file: ReviewSource): (() -> Unit)? = actions.showDiffCard?.let { show -> { show(file.path) } }

    override fun isSelected(item: RailItem): Boolean = item.key == view.selected

    override fun select(item: RailItem) {
        view.selected = item.key.takeUnless { it == view.selected }
    }

    override fun installEntryMenu(
        component: JComponent,
        target: EntryTarget,
    ) = installEntryMenu(component, target, null)

    override fun installEntryMenu(
        component: JComponent,
        target: EntryTarget,
        at: RelativePoint?,
    ) {
        val openOnWall = actions.contextHost.openOnWall
        when (target) {
            is EntryTarget.OfItem -> {
                val files = itemFiles(target.item)
                if (files.isEmpty() || (project == null && openOnWall == null)) return
                val label = target.item.tooltip?.takeIf { it.isNotBlank() } ?: target.item.title
                installAtomsEntryMenu(component) {
                    JPopupMenu().apply {
                        if (project != null) {
                            addReviewContextItem(this, project, at) {
                                atomTopicContextPick(project, label, files, actions.contextHost)
                            }
                        }
                        if (openOnWall != null) {
                            add(
                                menuItem(vocabulary.openOnWall, vocabulary.openOnWallTooltip) {
                                    openOnWall(files, label)
                                },
                            )
                        }
                    }
                }
            }
            is EntryTarget.OfFile -> installFileEntryMenu(component, target.file, at)
            is EntryTarget.OfPart -> {
                if (target.part.data === FileSummaryPart) {
                    installFileEntryMenu(component, target.part.file, at)
                    return
                }
                val ref = target.part.data as? AtomRef ?: return
                val file = target.part.file
                val rows =
                    document?.let { atomSentenceRows(it, ref.unit, ref.segment) }
                        ?: AtomSentenceRows(ref.unit.path, ref.unit.kind, unitRows(ref.unit), wholeUnit = true, contextBounds(ref.unit))
                installAtomsEntryMenu(component) {
                    JPopupMenu().apply {
                        if (project != null) {
                            addReviewContextItem(this, project, at) {
                                atomPartContextPick(
                                    project,
                                    file,
                                    ref.unit,
                                    rows,
                                    actions.contextHost,
                                    (file as? PatchSource)?.let { indexes.patchIndex(it) },
                                )
                            }
                        }
                        add(
                            menuItem(
                                InsightBundle.message(
                                    if (vocabulary == ReviewVocabulary.DIFF) "summary.entry.open.diff" else "summary.entry.open.file",
                                ),
                            ) { actions.openFile(file.path) },
                        )
                        if (openOnWall != null) {
                            add(
                                menuItem(vocabulary.openOnWall, vocabulary.openOnWallTooltip) {
                                    openOnWall(listOf(file), unitTitle(ref.unit))
                                },
                            )
                        }
                    }
                }
            }
        }
    }

    private fun installFileEntryMenu(
        component: JComponent,
        file: ReviewSource,
        at: RelativePoint?,
    ) {
        val openOnWall = actions.contextHost.openOnWall
        installAtomsEntryMenu(component) {
            JPopupMenu().apply {
                if (project != null) {
                    addReviewContextItem(this, project, at) {
                        atomFileContextPick(project, file, actions.contextHost)
                    }
                }
                add(
                    menuItem(
                        InsightBundle.message(
                            if (vocabulary == ReviewVocabulary.DIFF) "summary.entry.open.diff" else "summary.entry.open.file",
                        ),
                    ) { actions.openFile(file.path) },
                )
                actions.showDiffCard?.let { show ->
                    vocabulary.showOnCanvas?.let { label ->
                        add(menuItem(label) { show(file.path) })
                    }
                }
                if (openOnWall != null) {
                    add(
                        menuItem(vocabulary.openOnWall, vocabulary.openOnWallTooltip) {
                            openOnWall(listOf(file), file.path.substringAfterLast('/'))
                        },
                    )
                }
            }
        }
    }

    private fun menuItem(
        label: String,
        tooltip: String? = null,
        action: () -> Unit,
    ) = JMenuItem(label).apply {
        name = "atoms-action:$label"
        toolTipText = tooltip
        addActionListener { action() }
    }

    /** The entry menu of the atom, sentence, or file summary [key], as a right click would show it. */
    internal fun partEntryMenu(key: String): JPopupMenu? {
        val part = findPart(key) ?: return null
        val stub = JPanel()
        installEntryMenu(stub, EntryTarget.OfPart(part), null)
        return stub.componentPopupMenu
    }

    // Back unpins first

    override val hasReturnPoint: Boolean get() = super.hasReturnPoint || hasPins

    override fun back() {
        if (!clearPins()) super.back()
    }

    companion object {
        const val ATOM_DOC_WIDTH = 720

        /** One animation frame, about 60 per second. */
        private const val FRAME_MS = 1000 / 60
        const val ATOM_MARGIN_WIDTH = 680
        private const val FILE_MARK_GAP = 4

        /** Space a source card keeps from the view's edges. */
        const val CARD_MARGIN = 10

        /** The shortest a source card gets, even in a short view. */
        const val MIN_CARD_HEIGHT = 120

        /** The narrowest the reader can drag a source card. */
        const val MIN_CARD_WIDTH = 360

        /** How much of an atom a chat's Show link brings into view, at 100%. */
        const val CHAT_FOCUS_BAND = 160

        fun fileSummaryKey(path: String) = "$path#file-summary"

        fun partKey(
            unit: AtomUnit,
            segment: Int?,
        ) = "${unit.path}#${unit.id}.${segment ?: "unit"}"

        /** The width of an Atoms document at 100% with [depth] rail levels, for hosts sizing a card around it. */
        fun defaultWidth(depth: Int): Int =
            DocumentColumnsPanel.defaultWidth(depth) -
                com.intellij.util.ui.JBUI
                    .scale(SUMMARY_WIDTH + DOC_WIDTH) +
                com.intellij.util.ui.JBUI
                    .scale(ATOM_MARGIN_WIDTH + ATOM_DOC_WIDTH)
    }
}
