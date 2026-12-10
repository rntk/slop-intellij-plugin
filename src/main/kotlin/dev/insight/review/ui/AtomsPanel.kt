package dev.insight.review.ui

import com.intellij.openapi.project.Project
import com.intellij.util.concurrency.AppExecutorUtil
import com.intellij.util.ui.JBUI
import dev.insight.InsightBundle
import dev.insight.review.ReviewSource
import dev.insight.review.ReviewVocabulary
import dev.insight.review.ReviewedFiles
import dev.insight.review.TopicOutline
import dev.insight.review.followingTop
import dev.insight.review.atoms.AtomChatFocus
import dev.insight.review.atoms.AtomDocument
import dev.insight.review.atoms.AtomRef
import dev.insight.review.atoms.AtomUnit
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

internal class AtomsPanelActions(
    val openFile: (String) -> Unit = {},
    val showDiffCard: ((String) -> Unit)? = null,
    val setViewed: ((String, Boolean) -> Unit)? = null,
    /** Rebuilds the page, e.g. after the next page of files was asked for. */
    val refresh: () -> Unit = {},
    /** Chats about the page's parts; null leaves the chat buttons out. */
    val chat: AtomChatPort? = null,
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
) : DocumentColumnsPanel(vocabulary, project, memory), Accessible {
    val document: AtomDocument? = card.summaries?.let(::AtomDocument)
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
        )
    val outline: TopicOutline get() = rail.outline
    private val fileSummaries: Map<String, String> get() = rail.fileSummaries

    private class SectionOverlay(
        val file: ReviewSource,
        val body: AtomWallBody,
        val markBounds: Rectangle,
        val fileMark: AtomFileMark,
        val chat: ChatStrip?,
    )

    private class ChatStrip(
        val buttons: AtomWallChatButtons,
        val bounds: Rectangle,
        val bodyBounds: Rectangle,
    )

    private var overlays: List<SectionOverlay> = emptyList()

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
        val items = rail.items
        items.associateByTo(itemsByKey) { it.key }
        view.documentFiles = documentPage(view.documentFiles, null)
        val emptyMessage =
            if (card.files.isNotEmpty() && outline.files.isEmpty()) InsightBundle.message("atoms.no.unviewed") else vocabulary.noFiles
        layoutDocumentWithEmpty(outline.files, emptyMap(), items, rail.depth, loaded = view.documentFiles, emptyMessage = emptyMessage) { next ->
            view.documentFiles = next
            actions.refresh()
        }
        overlays = List(sectionCount, ::createOverlay)
        // Keep gutters first in the component order for accessibility.
        overlays.forEach { add(it.body.marks) }
        overlays.forEach { add(it.fileMark) }
        overlays.forEach { it.chat?.let { chat -> add(chat.buttons) } }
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
        if (outline.files.isNotEmpty()) {
            prewarmTask =
                AppExecutorUtil.getAppExecutorService().submit {
                    indexes.prewarm(outline.files) { disposed.get() || Thread.currentThread().isInterrupted }
                }
        }
    }

    private fun createOverlay(index: Int): SectionOverlay {
        val file = outline.files[index]
        val body = sectionView(index) as AtomWallBody
        val bounds = checkNotNull(sectionBounds(index))
        val bodyTop = checkNotNull(sectionBodyTop(index))
        val pad = scaled(AtomWallBody.PAD)
        val x = bounds.x + SECTION_BORDER
        val marks = body.marks
        val markBounds = Rectangle(x + pad, bodyTop, marks.gutterWidth, body.height)
        marks.onToggle = { hit -> toggleMark(file, body, hit) }
        marks.onHover = { hit ->
            if (hit != null) hoverPart(index, part(file, hit)) else clearOverlayHover()
        }
        marks.onFocus = { row ->
            revealFocusedRow(index, Rectangle(markBounds.x, bodyTop + row.y, row.width, row.height))
        }
        val entries = document?.file(file.path)?.entries.orEmpty()
        val fileMark =
            AtomFileMark(file.path) { fileMarks.getValue(file.path).fileViewed(entries) }.apply {
                sync()
                onToggle = { toggleFileMark(index, file.path) }
                onHover = { entered -> if (entered) hoverFileHeader(index) else clearOverlayHover() }
                onFocus = {
                    if (sectionHeaderArea(index) == null) focusOn(bounds, null)
                }
            }
        val chat = createChatStrip(index, file, body, Rectangle(x, bodyTop, body.width, body.height))
        return SectionOverlay(file, body, markBounds, fileMark, chat)
    }

    private fun createChatStrip(
        index: Int,
        file: ReviewSource,
        body: AtomWallBody,
        bounds: Rectangle,
    ): ChatStrip? {
        val port = chatPort ?: return null
        if (body.showingFileSummary || body.blocks.isEmpty()) return null
        val stripWidth = AtomWallChatButtons.stripWidth()
        val x = bounds.x + bounds.width - scaled(AtomWallBody.PAD) - stripWidth
        val buttons =
            AtomWallChatButtons(body, port, key = { hit -> chatFocus(hit).key }) { hit -> openPartChat(file, hit) }.apply {
                onHover = { hit ->
                    if (hit != null) hoverPart(index, part(file, hit)) else clearOverlayHover()
                }
                onFocus = { row ->
                    revealFocusedRow(index, Rectangle(x, bounds.y + row.y, row.width, row.height))
                }
            }
        return ChatStrip(buttons, Rectangle(x, bounds.y, stripWidth, bounds.height), bounds)
    }

    private fun revealFocusedRow(index: Int, target: Rectangle) {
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
        if (view.pinned?.startsWith("$path#") == true) {
            view.pinned = null
            clearPins()
        }
        actions.refresh()
    }

    override fun headerLeadingInset(
        file: ReviewSource,
        scale: Double,
    ): Double =
        (overlay(file.path)?.fileMark?.markWidth ?: 0).takeIf { it > 0 }?.let { (it + JBUI.scale(FILE_MARK_GAP)) * scale } ?: 0.0

    override fun keepHoverOnExit(): Boolean =
        overlays.any { pointerOver(it.body.marks) || pointerOver(it.fileMark) || it.chat?.buttons?.let(::pointerOver) == true }

    override fun hover(
        document: java.awt.geom.Point2D.Double?,
        screen: Point?,
    ) {
        super.hover(document, screen)
        // Chat buttons follow the pointer at once; the source card waits for its hover delay.
        for (overlay in overlays) {
            val chat = overlay.chat ?: continue
            val row = screen?.let { point ->
                toScreen(chat.bodyBounds).takeIf { it.contains(point) }?.let { ((point.y - it.y) / camera.zoom).toInt() }
            }
            chat.buttons.hover(row)
        }
    }

    // Chats

    /** The chat focus of a wall row: a summary sentence, or a whole atom for its heading. */
    private fun chatFocus(hit: AtomRef): AtomChatFocus {
        val summary = hit.entry.summary
        return hit.segment?.let { AtomChatFocus.Sentence(hit.unit, it, summary) } ?: AtomChatFocus.Block(hit.unit, summary)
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
            noun = card.grouping.noun.replaceFirstChar(Char::titlecase),
        )
    }

    /** A chat about everything the page shows. */
    fun reviewChatFocus(): AtomChatFocus.Review {
        val files = outline.files.map { it.path }
        return AtomChatFocus.Review(card.scope?.label, files, files.associateWith { document?.file(it)?.entries.orEmpty() })
    }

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
        overlays.forEach { it.chat?.buttons?.repaint() }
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
            is AtomChatFocus.File -> outline.files.indexOfFirst { it.path == focus.path }.takeIf { it >= 0 }?.let(::focusFile)
            is AtomChatFocus.Topic -> itemsByKey.values.firstOrNull { it.name == focus.id }?.let { focusItem(it.key) }
            is AtomChatFocus.Review -> Unit
        }
    }

    override fun headerChat(file: ReviewSource): HeaderChat? {
        val port = chatPort ?: return null
        val focus = fileChatFocus(file.path)
        val marker = port.marker(focus.key)
        return HeaderChat(atomChatTooltip(InsightBundle.message("atoms.chat.about.file"), marker), marker.talked, marker.busy, marker.open) {
            outline.files.indexOfFirst { it.path == file.path }.takeIf { it >= 0 }?.let(::pinFile)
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

    private fun placeMarks() {
        placedWidth = width
        placedHeight = height
        overlays.forEachIndexed { index, overlay ->
            val marks = screenBounds(overlay.markBounds)
            overlay.body.marks.place(marks, camera.zoom, headerClip(index, marks.y))
            overlay.fileMark.place(sectionHeaderArea(index), sectionHeaderHeight)
            overlay.chat?.let { chat ->
                val bounds = screenBounds(chat.bounds)
                chat.buttons.place(bounds, camera.zoom, headerClip(index, bounds.y))
            }
        }
    }

    private fun screenBounds(target: Rectangle): Rectangle {
        val screen = toScreen(target)
        val x = screen.x.roundToInt()
        val y = screen.y.roundToInt()
        return Rectangle(x, y, (screen.maxX.roundToInt() - x).coerceAtLeast(1), screen.maxY.roundToInt() - y)
    }

    private fun headerClip(index: Int, y: Int): Int = sectionHeaderBottom(index)?.let { ceil(it).toInt() - y } ?: 0

    private fun markControls() =
        overlays.flatMap { overlay -> listOf(overlay.fileMark) + overlay.body.marks.components.asList() }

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
        val fileSummary = fileSummaries[file.path]?.takeIf { view.fileTab(file.path) == AtomFileTab.SUMMARY }
        return AtomWallBody(
            file.path,
            entries,
            docMinWidth - 2 * SECTION_BORDER,
            placeholder,
            fileMarks.getValue(file.path),
            view.showOnlyUnviewed,
            fileSummary,
            chatGutter = if (chatPort != null) AtomWallChatButtons.gutterWidth() else 0,
        )
    }

    private fun toggleMark(file: ReviewSource, body: AtomWallBody, hit: AtomRef) {
        val marks = fileMarks.getValue(body.path)
        val shared = marks.toggle(hit.entry, hit.segment, document?.file(body.path)?.entries.orEmpty())
        body.marks.sync(hit)
        overlay(file.path)?.fileMark?.sync()
        pinPart(part(file, hit))
        if (shared != null && actions.setViewed != null) {
            actions.setViewed.invoke(body.path, shared)
        } else if (view.showOnlyUnviewed) {
            actions.refresh()
        }
    }

    private fun toggleFileMark(index: Int, path: String) {
        val entries = document?.file(path)?.entries.orEmpty()
        val value = fileMarks.getValue(path).toggleFile(entries)
        val overlay = overlays[index]
        overlay.body.marks.syncAll()
        overlay.fileMark.sync()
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
        val wall = body as? AtomWallBody ?: return null
        if (wall.onFileSummary(point)) return DocumentPart(file, fileSummaryKey(file.path), FileSummaryPart)
        val hit = wall.partAt(point) ?: return null
        return part(file, hit)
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
        val data = part?.data as? AtomRef
        shownBlockHeight = 0
        for (overlay in overlays) {
            val body = overlay.body
            val summaryShown = part?.data === FileSummaryPart && overlay.file.path == part.file.path
            body.fileActive = summaryShown
            if (summaryShown) shownBlockHeight = body.height
            val active = data?.takeIf { overlay.file.path == part.file.path }
            body.active = active?.let { it.unit.id to it.segment }
            val block = active?.let { item -> body.blocks.firstOrNull { it.entry.unit.id == item.unit.id } }
            overlay.chat?.buttons?.active = active
            if (block != null) shownBlockHeight = block.bottom - block.top
        }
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
            chat =
                if (item.placeholder) null else {
                    chatButton({ topicChatFocus(item) }, InsightBundle.message("atoms.chat.about.topic", card.grouping.noun))
                },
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

    // Back unpins first

    override val hasReturnPoint: Boolean get() = super.hasReturnPoint || hasPins

    override fun back() {
        if (!clearPins()) super.back()
    }

    companion object {
        const val ATOM_DOC_WIDTH = 720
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
