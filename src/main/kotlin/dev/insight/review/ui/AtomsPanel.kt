package dev.insight.review.ui

import com.intellij.openapi.project.Project
import com.intellij.util.concurrency.AppExecutorUtil
import com.intellij.util.ui.JBUI
import dev.insight.InsightBundle
import dev.insight.review.AtomGrouping
import dev.insight.review.ReviewSource
import dev.insight.review.ReviewSummaries
import dev.insight.review.ReviewSummaryTree
import dev.insight.review.ReviewTopics
import dev.insight.review.ReviewVocabulary
import dev.insight.review.ReviewedFiles
import dev.insight.review.SummaryKind
import dev.insight.review.TopicOutline
import dev.insight.review.buildTopicSummaryTree
import dev.insight.review.followingTop
import dev.insight.review.atoms.AtomChatFocus
import dev.insight.review.atoms.AtomDocument
import dev.insight.review.atoms.AtomEntry
import dev.insight.review.atoms.AtomSummaries
import dev.insight.review.atoms.AtomUnit
import dev.insight.review.topicOutline
import dev.insight.review.topicReadingSummaries
import java.awt.KeyboardFocusManager
import java.awt.Point
import java.awt.Rectangle
import java.awt.geom.Rectangle2D
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicBoolean
import javax.accessibility.Accessible
import javax.accessibility.AccessibleContext
import javax.swing.JComponent
import javax.swing.SwingUtilities
import kotlin.math.ceil
import kotlin.math.roundToInt

/** What the Atoms page shows: the review's files, their atom summaries so far, and the outline that groups them. */
internal data class AtomsCard(
    val files: List<ReviewSource>,
    /** Summaries of the files unchanged since they were written; null before the first run. */
    val summaries: AtomSummaries?,
    /** The outline the files are grouped by; without labels the files read in path order. */
    val topics: ReviewTopics,
    val grouping: AtomGrouping = AtomGrouping.TOPICS,
    /** Whether the reader can choose between Topics and Grouping (diff reviews). */
    val groupingChoice: Boolean = false,
    val running: Boolean = false,
    val progress: String? = null,
    val message: String? = null,
    val canRun: Boolean = true,
    /** Whether every file in [files] still matches the fingerprint of the saved run. */
    val allFilesCovered: Boolean = true,
    /** The name of the part of the review shown, such as a file or directory; null for the whole review. */
    val scope: String? = null,
    /** Shared file and folder summaries from Summaries, reused in file and topic preview tabs. */
    val reviewSummaries: ReviewSummaries? = null,
    /** Topic or grouping summaries matching [grouping], reused in topic/group preview tabs. */
    val topicSummaries: ReviewSummaries? = null,
) {
    val complete: Boolean get() = summaries?.complete == true && allFilesCovered
}

/** Which tab is shown inside a file's summaries block in the Atoms document. */
internal enum class AtomFileTab { ATOMS, SUMMARY }

/** The Atoms page's reading state, kept across rebuilds of its card. */
internal class AtomsViewState {
    /** Files the document builds, a page at a time. */
    var documentFiles = DOCUMENT_PAGE_FILES
    var showOnlyUnviewed = false
    val viewed = AtomViewedState()

    /** The selected rail card's key. */
    var selected: String? = null

    /** The pinned sentence's part key, restored when the document is rebuilt with new summaries. */
    var pinned: String? = null

    /** The pinned file's path, restored when the document is rebuilt. */
    var pinnedFile: String? = null

    /** The source card's width the reader chose by dragging its edge, in screen pixels; null sizes it to its code. */
    var cardWidth: Int? = null

    /** Active tab on file and topic/group preview cards when summaries are available. */
    var previewTab: AtomPreviewTab = AtomPreviewTab.SOURCE

    private val fileTabs = HashMap<String, AtomFileTab>()

    fun fileTab(path: String): AtomFileTab = fileTabs[path] ?: AtomFileTab.ATOMS

    fun setFileTab(
        path: String,
        tab: AtomFileTab,
    ) {
        if (tab == AtomFileTab.ATOMS) fileTabs.remove(path) else fileTabs[path] = tab
    }

    /** Starts reading from the top, as when the page shows another scope. */
    fun reset() {
        documentFiles = DOCUMENT_PAGE_FILES
        selected = null
        pinned = null
        pinnedFile = null
    }
}

internal class AtomsPanelActions(
    val openFile: (String) -> Unit = {},
    val showDiffCard: ((String) -> Unit)? = null,
    val setViewed: ((String, Boolean) -> Unit)? = null,
    /** Rebuilds the page, e.g. after the next page of files was asked for. */
    val refresh: () -> Unit = {},
    /** Chats about the page's parts; null leaves the chat buttons out. */
    val chat: AtomChatPort? = null,
)

/** A summary sentence of a unit, or the unit itself for a null [segment]. */
internal data class AtomPart(
    val unit: AtomUnit,
    val segment: Int?,
)

/**
 * The Atoms view: a document whose middle column is a wall of brief atom summaries per file, grouped by the topic or
 * grouping rail on the right. The left margin shows source instead of summaries: a rail card's files, a file heading's
 * whole file or diff, or the snippet a summary sentence cites with those rows highlighted. Hovering previews over what a
 * click pinned; Back (Escape) unpins before it moves the camera back.
 */
internal class AtomsPanel(
    private val card: AtomsCard,
    private val view: AtomsViewState,
    private val actions: AtomsPanelActions,
    vocabulary: ReviewVocabulary = ReviewVocabulary.DIFF,
    project: Project? = null,
    memory: CameraMemory = CameraMemory(),
    highlights: SourceSyntaxHighlights? = null,
    private val indexes: AtomSourceIndexCache = AtomSourceIndexCache(),
    reviewed: ReviewedFiles? = null,
    /** The IDE's own viewers for whole files and diffs; without them the cards paint their code. */
    nativeViewers: ((ReviewSource) -> JComponent)? = null,
) : DocumentColumnsPanel(vocabulary, project, memory), Accessible {
    val document: AtomDocument? = card.summaries?.let(::AtomDocument)
    val outline: TopicOutline
    private val grouped: Boolean
    private val fileSummaries: Map<String, String>
    private val fileMarks = card.files.associate { it.path to view.viewed.forFile(it, reviewed) }
    private val markGutters = mutableListOf<Pair<AtomWallMarks, Rectangle>>()
    private val fileMarkControls = mutableListOf<AtomFileMark>()
    private val fileMarksByPath = HashMap<String, AtomFileMark>()
    private val bodies = LinkedHashMap<String, AtomWallBody>()

    /** Each file's chat strip with the document rectangle it lies over, and the body rectangle whose rows reveal its buttons. */
    private class ChatStrip(
        val strip: AtomWallChatButtons,
        val index: Int,
        val target: Rectangle,
        val body: Rectangle,
    )

    private val chatStrips = mutableListOf<ChatStrip>()
    private val chatPort = actions.chat
    private var chatSubscription: com.intellij.openapi.Disposable? = null
    private val cardMargin = JBUI.scale(CARD_MARGIN)
    private val sources =
        AtomSourceCards(
            project,
            highlights,
            actions.openFile,
            indexes,
            nativeViewers,
            AtomCardResize(drag = { widen, _ -> widenCard(widen) }, reset = { resizeCard(null) }),
        ) { atomCardMaxHeight(height, cardMargin, JBUI.scale(MIN_CARD_HEIGHT)) }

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
        val files =
            if (view.showOnlyUnviewed) {
                card.files.filter { file ->
                    val marks = fileMarks.getValue(file.path)
                    val entries = document?.file(file.path)?.entries.orEmpty()
                    marks.fileViewed(entries) != true
                }
            } else {
                card.files
            }
        val paths = files.mapTo(hashSetOf()) { it.path }
        val topics = ReviewTopics(files, card.topics.labels.filterKeys { it in paths })
        grouped = topics.labels.isNotEmpty()
        outline = topicOutline(topics)
        val shared = card.reviewSummaries ?: ReviewSummaries(ReviewSummaryTree(emptyList()))
        val reading =
            if (card.reviewSummaries != null || card.topicSummaries != null) {
                topicReadingSummaries(card.topicSummaries ?: ReviewSummaries(buildTopicSummaryTree(topics)), shared)
            } else {
                null
            }
        fileSummaries =
            if (reading != null) {
                reading.fileTexts + shared.fileTexts
            } else {
                emptyMap()
            }
        val topicTexts =
            reading
                ?.tree
                ?.nodes
                ?.mapNotNull { node -> reading.text(node.id)?.takeIf { it.isNotBlank() }?.let { node.identity to it } }
                ?.toMap()
                .orEmpty()
        val sharedByFiles =
            shared.tree.nodes
                .filter { it.kind != SummaryKind.CHUNK }
                .mapNotNull { node -> shared.text(node.id)?.takeIf { it.isNotBlank() }?.let { node.files.toSet() to it } }
                .toMap()
        val summaryLabel =
            InsightBundle.message(if (card.grouping == AtomGrouping.GROUPING) "atoms.preview.summary.group" else "atoms.preview.summary.topic")
        val levels = minOf(outline.depth, MAX_RAIL_LEVELS)
        val depth = if (!grouped) 0 else maxOf(levels, if (outline.pending != null) 1 else 0)
        val noun = if (card.grouping == AtomGrouping.GROUPING) "group" else "topic"
        val items =
            if (!grouped) {
                emptyList()
            } else {
                outline.nodes.filter { it.level < depth }.map { node ->
                    val nodeFiles = (node.first..node.last).mapTo(LinkedHashSet()) { outline.files[it].path }
                    val nodeSummary = topicTexts["topic:${node.identity}"] ?: sharedByFiles[nodeFiles]
                    RailItem(
                        key = "${node.level}:${node.identity}",
                        name = "$noun:${node.level}:${node.identity}",
                        title = node.name,
                        family = node.path.first(),
                        level = node.level,
                        first = node.first,
                        last = node.last,
                        tooltip = node.fullPath,
                        summary = nodeSummary,
                        summaryLabel = summaryLabel,
                    )
                } +
                    listOfNotNull(
                        outline.pending?.let { pending ->
                            RailItem(
                                key = "pending",
                                name = "$noun:pending",
                                title = "Awaiting $noun",
                                family = null,
                                level = depth - 1,
                                first = pending.first,
                                last = pending.last,
                                tooltip = "Generate ${card.grouping.label} to place these files",
                                placeholder = true,
                            )
                        },
                    )
            }
        items.associateByTo(itemsByKey) { it.key }
        view.documentFiles = documentPage(view.documentFiles, null)
        val emptyMessage = if (card.files.isNotEmpty() && files.isEmpty()) InsightBundle.message("atoms.no.unviewed") else vocabulary.noFiles
        layoutDocumentWithEmpty(outline.files, emptyMap(), items, depth, loaded = view.documentFiles, emptyMessage = emptyMessage) { next ->
            view.documentFiles = next
            actions.refresh()
        }
        for (index in 0 until sectionCount) {
            val file = outline.files[index]
            val body = sectionView(index) as AtomWallBody
            val marks = body.marks
            val x = sectionBounds(index)!!.x + 1 + scaled(AtomWallBody.PAD)
            val y = sectionBodyTop(index)!!
            markGutters += marks to Rectangle(x, y, marks.gutterWidth, body.height)
            marks.onToggle = { hit -> toggleMark(body, hit) }
            marks.onHover = { hit ->
                if (hit != null) hoverPart(index, part(file, hit.entry.unit, hit.segment)) else clearOverlayHover()
            }
            marks.onFocus = { row ->
                val target = Rectangle(x, y + row.y, row.width, row.height)
                val visible = Rectangle2D.Double(0.0, 0.0, width.toDouble(), height.toDouble())
                val screen = toScreen(target)
                if (screen.y < (sectionHeaderBottom(index) ?: 0.0) || !visible.contains(screen)) {
                    focusOn(target, null)
                }
            }
            add(marks)
        }
        // Added after the gutters so accessibleChild(section) keeps pointing at each section's marks gutter.
        for (index in 0 until sectionCount) {
            val file = outline.files[index]
            val entries = document?.file(file.path)?.entries.orEmpty()
            val fileMark =
                AtomFileMark(file.path) { fileMarks.getValue(file.path).fileViewed(entries) }.apply {
                    sync()
                    onToggle = { toggleFileMark(index, file.path) }
                    onHover = { entered -> if (entered) hoverFileHeader(index) else clearOverlayHover() }
                    onFocus = {
                        sectionBounds(index)?.let { bounds ->
                            if (sectionHeaderArea(index) == null) focusOn(bounds, null)
                        }
                    }
                }
            fileMarkControls += fileMark
            fileMarksByPath[file.path] = fileMark
            add(fileMark)
        }
        chatPort?.let { port ->
            for (index in 0 until sectionCount) {
                val file = outline.files[index]
                val body = sectionView(index) as AtomWallBody
                if (body.showingFileSummary || body.blocks.isEmpty()) continue
                val strip =
                    AtomWallChatButtons(body, port, key = { hit -> chatFocus(hit).key }) { hit -> openPartChat(file, hit) }.apply {
                        onHover = { hit ->
                            if (hit != null) hoverPart(index, part(file, hit.entry.unit, hit.segment)) else clearOverlayHover()
                        }
                        onFocus = { row ->
                            val bounds = sectionBounds(index)!!
                            focusOn(Rectangle(bounds.x, sectionBodyTop(index)!! + row.y, bounds.width, row.height), null)
                        }
                    }
                val x = sectionBounds(index)!!.x + 1
                val y = sectionBodyTop(index)!!
                val pad = scaled(AtomWallBody.PAD)
                chatStrips +=
                    ChatStrip(
                        strip,
                        index,
                        Rectangle(x + body.width - pad - strip.stripWidth, y, strip.stripWidth, body.height),
                        Rectangle(x, y, body.width, body.height),
                    )
                add(strip)
            }
            chatSubscription = port.chats.subscribe { chatsChanged() }
        }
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
        if (outline.files.isNotEmpty()) {
            prewarmTask =
                AppExecutorUtil.getAppExecutorService().submit {
                    indexes.prewarm(outline.files) { disposed.get() || Thread.currentThread().isInterrupted }
                }
        }
    }

    override fun getAccessibleContext(): AccessibleContext {
        if (accessibleContext == null) accessibleContext = object : AccessibleJComponent() {}
        return accessibleContext
    }

    override fun isOptimizedDrawingEnabled() = false

    override fun headerTabs(file: ReviewSource): List<HeaderTab> {
        if (fileSummaries[file.path] == null) return emptyList()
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
        if (tab == AtomFileTab.SUMMARY && view.pinned?.startsWith("$path#") == true) {
            view.pinned = null
            clearPins()
        }
        actions.refresh()
    }

    override fun headerLeadingInset(
        file: ReviewSource,
        scale: Double,
    ): Double =
        (fileMarksByPath[file.path]?.markWidth ?: 0).takeIf { it > 0 }?.let { (it + JBUI.scale(4)) * scale } ?: 0.0

    override fun keepHoverOnExit(): Boolean =
        markGutters.any { pointerOver(it.first) } || fileMarkControls.any { pointerOver(it) } || chatStrips.any { pointerOver(it.strip) }

    override fun hover(
        document: java.awt.geom.Point2D.Double?,
        screen: Point?,
    ) {
        super.hover(document, screen)
        // Chat buttons follow the pointer at once; the source card waits for its hover delay.
        for (chat in chatStrips) {
            val area = if (screen == null) null else toScreen(chat.body).takeIf { it.contains(screen) }
            chat.strip.hover(area?.let { ((screen!!.y - it.y) / camera.zoom).toInt() })
        }
    }

    // Chats

    /** The chat focus of a wall row: a summary sentence, or a whole atom for its heading. */
    private fun chatFocus(hit: AtomWallBody.Hit): AtomChatFocus {
        val summary = document?.summaries?.summary(hit.entry.unit.id) ?: hit.entry.summary
        return hit.segment?.let { AtomChatFocus.Sentence(hit.entry.unit, it, summary) } ?: AtomChatFocus.Block(hit.entry.unit, summary)
    }

    private fun fileChatFocus(path: String) = AtomChatFocus.File(path, document?.file(path)?.entries.orEmpty(), fileSummaries[path])

    private fun topicChatFocus(item: RailItem): AtomChatFocus.Topic {
        val files = outline.files.subList(item.first, (item.last + 1).coerceAtMost(outline.files.size)).map { it.path }
        return AtomChatFocus.Topic(
            id = item.name,
            title = item.title,
            outline = item.tooltip.orEmpty(),
            files = files,
            entries = files.associateWith { document?.file(it)?.entries.orEmpty() },
            summary = item.summary,
            noun = if (card.grouping == AtomGrouping.GROUPING) "Group" else "Topic",
        )
    }

    /** A chat about everything the page shows. */
    fun reviewChatFocus(): AtomChatFocus.Review {
        val files = outline.files.map { it.path }
        return AtomChatFocus.Review(card.scope, files, files.associateWith { document?.file(it)?.entries.orEmpty() })
    }

    private fun openPartChat(
        file: ReviewSource,
        hit: AtomWallBody.Hit,
    ) {
        pinPart(part(file, hit.entry.unit, hit.segment))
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
        chatStrips.forEach { it.strip.repaint() }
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
                val top = bodies[unit.path]?.blockTop(unit.id) ?: 0
                val bounds = sectionBounds(index) ?: return
                focusOn(Rectangle(bounds.x, sectionBodyTop(index)!! + top, bounds.width, scaled(CHAT_FOCUS_BAND)), null)
                pinPart(found)
            }
            is AtomChatFocus.File -> outline.files.indexOfFirst { it.path == focus.path }.takeIf { it >= 0 }?.let(::focusFile)
            is AtomChatFocus.Topic -> itemsByKey.values.firstOrNull { it.name == focus.id }?.let { focusItem(it.key) }
            is AtomChatFocus.Review -> Unit
        }
    }

    override fun headerChat(file: ReviewSource): HeaderChat? {
        val port = chatPort ?: return null
        val focus = fileChatFocus(file.path)
        val marker = port.marker(focus.key)
        return HeaderChat(atomChatTooltip("this file", marker), marker.talked, marker.busy, marker.open) {
            outline.files.indexOfFirst { it.path == file.path }.takeIf { it >= 0 }?.let(::pinFile)
            port.open(fileChatFocus(file.path))
        }
    }

    override fun itemChatAction(item: RailItem): Pair<String, () -> Unit>? {
        val port = chatPort ?: return null
        if (item.placeholder) return null
        val noun = if (card.grouping == AtomGrouping.GROUPING) "group" else "topic"
        return atomChatTooltip("this $noun", port.marker(AtomChatFocus.Topic.keyOf(item.name))) to { port.open(topicChatFocus(item)) }
    }

    override fun doLayout() {
        super.doLayout()
        placeMarks()
    }

    override fun paintScreen(g: java.awt.Graphics2D) {
        if (placedWidth != width || placedHeight != height) placeMarks()
        super.paintScreen(g)
    }

    private fun placeMarks() {
        placedWidth = width
        placedHeight = height
        markGutters.forEachIndexed { index, (marks, target) ->
            val screen = toScreen(target)
            val x = screen.x.roundToInt()
            val y = screen.y.roundToInt()
            val width = (screen.maxX.roundToInt() - x).coerceAtLeast(1)
            val height = screen.maxY.roundToInt() - y
            val clip = sectionHeaderBottom(index)?.let { ceil(it).toInt() - y } ?: 0
            marks.place(Rectangle(x, y, width, height), camera.zoom, clip)
            fileMarkControls.getOrNull(index)?.place(sectionHeaderArea(index), sectionHeaderHeight)
        }
        for (chat in chatStrips) {
            val screen = toScreen(chat.target)
            val x = screen.x.roundToInt()
            val y = screen.y.roundToInt()
            val clip = sectionHeaderBottom(chat.index)?.let { ceil(it).toInt() - y } ?: 0
            chat.strip.place(Rectangle(x, y, (screen.maxX.roundToInt() - x).coerceAtLeast(1), screen.maxY.roundToInt() - y), camera.zoom, clip)
        }
    }

    private fun markControls() =
        markGutters.indices.flatMap { index ->
            listOf(fileMarkControls[index]) + markGutters[index].first.components.asList()
        }

    fun focusedMarkIndex(): Int? {
        val focus = KeyboardFocusManager.getCurrentKeyboardFocusManager().focusOwner ?: return null
        if (!SwingUtilities.isDescendingFrom(focus, this)) return null
        return markControls().indexOf(focus).takeIf { it >= 0 }
    }

    fun restoreMarkFocus(index: Int) {
        val controls = markControls()
        val next = controls.getOrNull(minOf(index, controls.lastIndex)) ?: this
        SwingUtilities.invokeLater { if (!disposed.get() && next.isShowing) next.requestFocusInWindow() }
    }

    override fun dispose() {
        disposed.set(true)
        prewarmTask?.cancel(true)
        chatSubscription?.dispose()
        chatSubscription = null
        prewarmTask = null
        super.dispose()
        sources.dispose()
    }

    // Sections

    override fun sectionBody(file: ReviewSource): JComponent {
        val entries = document?.file(file.path)?.entries.orEmpty()
        val subject = if (vocabulary == ReviewVocabulary.CODE) "file" else "change"
        val placeholder =
            when {
                document == null -> "Not summarized yet. Generate atom summaries to read this $subject in brief."
                else -> "No atoms in this file yet."
            }
        val fileSummary = fileSummaries[file.path]?.takeIf { view.fileTab(file.path) == AtomFileTab.SUMMARY }
        return AtomWallBody(
            file.path,
            entries,
            docMinWidth - 2,
            placeholder,
            fileMarks.getValue(file.path),
            view.showOnlyUnviewed,
            fileSummary,
            chatGutter = if (chatPort != null) JBUI.scale(AtomChatButton.SIZE + 6) else 0,
        )
            .also { bodies[file.path] = it }
    }

    private fun toggleMark(body: AtomWallBody, hit: AtomWallBody.Hit) {
        val marks = fileMarks.getValue(body.path)
        val shared = marks.toggle(hit.entry, hit.segment, document?.file(body.path)?.entries.orEmpty())
        body.marks.sync(hit)
        fileMarksByPath[body.path]?.sync()
        outline.files.firstOrNull { it.path == body.path }?.let { file ->
            pinPart(part(file, hit.entry.unit, hit.segment))
        }
        if (shared != null && actions.setViewed != null) {
            actions.setViewed.invoke(body.path, shared)
        } else if (view.showOnlyUnviewed) {
            actions.refresh()
        }
    }

    private fun toggleFileMark(index: Int, path: String) {
        val entries = document?.file(path)?.entries.orEmpty()
        val value = fileMarks.getValue(path).toggleFile(entries)
        bodies[path]?.marks?.syncAll()
        fileMarksByPath[path]?.sync()
        pinFile(index)
        if (actions.setViewed != null) {
            actions.setViewed.invoke(path, value)
        } else if (view.showOnlyUnviewed) {
            actions.refresh()
        }
    }

    override fun partAt(
        file: ReviewSource,
        body: JComponent,
        point: Point,
    ): DocumentPart? {
        val hit = (body as? AtomWallBody)?.partAt(point) ?: return null
        return part(file, hit.entry.unit, hit.segment)
    }

    private fun part(
        file: ReviewSource,
        unit: AtomUnit,
        segment: Int?,
    ) = DocumentPart(file, partKey(unit, segment), AtomPart(unit, segment))

    /** A pinned part of a previous build, if its unit and sentence are still shown. */
    private fun findPart(key: String): DocumentPart? {
        for ((path, body) in bodies) {
            val file = outline.files.firstOrNull { it.path == path } ?: continue
            for (block in body.blocks) {
                val unit = block.entry.unit
                if (partKey(unit, null) == key) return part(file, unit, null)
                for (item in block.items) {
                    if (partKey(unit, item.segment) == key) return part(file, unit, item.segment)
                }
            }
        }
        return null
    }

    override fun partTop(part: DocumentPart): Int? {
        val data = part.data as? AtomPart ?: return null
        return bodies[part.file.path]?.blockTop(data.unit.id)
    }

    override fun partChanged(part: DocumentPart?) {
        val data = part?.data as? AtomPart
        for ((path, body) in bodies) {
            body.active = if (data != null && path == part.file.path) data.unit.id to data.segment else null
        }
        for (chat in chatStrips) {
            chat.strip.active =
                data
                    ?.takeIf { outline.files.getOrNull(chat.index)?.path == part.file.path }
                    ?.let { active -> bodies[part.file.path]?.blocks?.firstOrNull { it.entry.unit.id == active.unit.id }?.entry }
                    ?.let { AtomWallBody.Hit(it, data.segment) }
        }
        shownBlockHeight =
            data
                ?.let { bodies[part.file.path]?.blocks?.firstOrNull { block -> block.entry.unit.id == it.unit.id } }
                ?.let { it.bottom - it.top } ?: 0
        repaint()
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
        val data = part.data as AtomPart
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
        val hit = AtomWallBody.Hit(AtomEntry(data.unit, document?.summaries?.summary(data.unit.id)), data.segment)
        val chat = chatButton({ chatFocus(hit) }, if (data.segment != null) "this sentence" else "this atom")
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
            chat = chatButton({ fileChatFocus(file.path) }, "this file"),
            onTabChanged = { tab ->
                view.previewTab = tab
                relayoutNote()
            },
        )

    override fun cardNote(
        item: RailItem,
        width: Int,
    ): JComponent {
        val files = outline.files.subList(item.first, (item.last + 1).coerceAtMost(outline.files.size))
        return sources.files(
            item.title,
            "${item.tooltip} · ${countLabel(files.size)}",
            files,
            width,
            noteBuildScale,
            topicSummary = item.summary,
            summaryLabel = item.summaryLabel,
            initialTab = view.previewTab,
            chat = if (item.placeholder) null else chatButton({ topicChatFocus(item) }, "this ${if (card.grouping == AtomGrouping.GROUPING) "group" else "topic"}"),
            onTabChanged = { tab ->
                view.previewTab = tab
                relayoutNote()
            },
        )
    }

    override fun openFile(file: ReviewSource) = actions.openFile(file.path)

    override fun showFileAction(file: ReviewSource): (() -> Unit)? = actions.showDiffCard?.let { show -> { show(file.path) } }

    override fun isSelected(item: RailItem): Boolean = item.key == view.selected

    override fun select(item: RailItem) {
        view.selected = item.key.takeUnless { it == view.selected }
    }

    // Back unpins first

    override val hasReturnPoint: Boolean get() = super.hasReturnPoint || hasPins

    override fun back() {
        if (!clearPins()) super.back()
    }

    /** The wall of file [path], for tests. */
    internal fun wall(path: String): AtomWallBody? = bodies[path]

    /** The whole-file viewed checkbox of file [path], for tests. */
    internal fun fileMark(path: String): AtomFileMark? = fileMarksByPath[path]

    companion object {
        const val ATOM_DOC_WIDTH = 720
        const val ATOM_MARGIN_WIDTH = 680

        /** Rail levels shown at most; deeper topics read in their cards' titles. */
        const val MAX_RAIL_LEVELS = 3

        /** Space a source card keeps from the view's edges. */
        const val CARD_MARGIN = 10

        /** The shortest a source card gets, even in a short view. */
        const val MIN_CARD_HEIGHT = 120

        /** The narrowest the reader can drag a source card. */
        const val MIN_CARD_WIDTH = 360

        /** How much of an atom a chat's Show link brings into view, at 100%. */
        const val CHAT_FOCUS_BAND = 160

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
