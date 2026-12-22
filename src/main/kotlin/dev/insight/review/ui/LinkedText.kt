package dev.insight.review.ui

import com.intellij.ide.BrowserUtil
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.ControlFlowException
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.project.DumbService
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectFileIndex
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.openapi.vfs.newvfs.BulkFileListener
import com.intellij.openapi.vfs.newvfs.events.VFileContentChangeEvent
import com.intellij.openapi.vfs.newvfs.events.VFileEvent
import com.intellij.openapi.vfs.newvfs.events.VFileMoveEvent
import com.intellij.openapi.vfs.newvfs.events.VFilePropertyChangeEvent
import com.intellij.openapi.wm.StatusBar
import com.intellij.psi.util.PsiModificationTracker
import com.intellij.ui.awt.RelativePoint
import com.intellij.util.PathUtil
import com.intellij.util.messages.MessageBusConnection
import com.intellij.util.ui.HTMLEditorKitBuilder
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.insight.InsightBundle
import dev.insight.chat.openReportSelectionChat
import dev.insight.context.ContextPick
import dev.insight.context.ReportSelectionActions
import dev.insight.context.installContextKeys
import dev.insight.context.prepareContextPicker
import dev.insight.links.ProjectSymbols
import dev.insight.links.SymbolCandidate
import dev.insight.links.SymbolCandidateFile
import dev.insight.links.SymbolHints
import dev.insight.links.SymbolLinkNavigator
import dev.insight.links.SymbolMention
import dev.insight.links.SymbolNames
import dev.insight.review.CARD_LINK_PREFIX
import dev.insight.review.LineLinkMatch
import dev.insight.review.RenderedReport
import dev.insight.review.ReportLink
import dev.insight.review.ReportProjectIndex
import dev.insight.review.ReportTargetKind
import dev.insight.review.ReportThemeColors
import dev.insight.review.findReportTextLinks
import dev.insight.review.formatLinkLocation
import dev.insight.review.linkTooltip
import dev.insight.review.parseReportLinkHref
import dev.insight.review.renderMarkdownReport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.Point
import java.awt.Rectangle
import java.awt.datatransfer.StringSelection
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import javax.swing.JComponent
import javax.swing.JEditorPane
import javax.swing.JMenuItem
import javax.swing.JPopupMenu
import javax.swing.event.HyperlinkEvent
import javax.swing.text.DefaultCaret
import javax.swing.text.html.HTMLDocument

private val LOG = logger<LinkedTextLinks>()

/** [rendered] text and the [index] its file links were resolved against. */
internal data class LinkedText(
    val rendered: RenderedReport,
    val index: ReportProjectIndex,
    val revision: Long,
    val colors: ReportThemeColors,
)

/** The links of plain text shown as is, as spans of the text, and the [index] they were resolved against. */
internal data class PlainTextLinks(
    val matches: List<LineLinkMatch>,
    val index: ReportProjectIndex,
) {
    /** The link whose span holds character [offset], if any. */
    fun at(offset: Int): LineLinkMatch? = matches.firstOrNull { offset >= it.start && offset < it.end }
}

/**
 * [ReportProjectIndex.withExtraFiles] of one base index, built once per set of missing files: every text linked against
 * the same scope shares the overlay, which is small because it shares the base index's tables. A new base starts over.
 */
internal class ExtendedReportIndexes(
    private val maxEntries: Int = 16,
) {
    private var base: ReportProjectIndex? = null
    private val extended =
        object : LinkedHashMap<List<String>, ReportProjectIndex>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<List<String>, ReportProjectIndex>) = size > maxEntries
        }

    /** Drops the base and every overlay, so none of them is kept alive. */
    fun clear() {
        base = null
        extended.clear()
    }

    fun setBase(index: ReportProjectIndex) {
        if (base !== index) {
            base = index
            extended.clear()
        }
    }

    /** [index] extended by [missing] files, which must be sorted and distinct so equal scopes share one copy. */
    fun of(
        index: ReportProjectIndex,
        missing: List<String>,
    ): ReportProjectIndex {
        setBase(index)
        if (missing.isEmpty()) return index
        return extended.getOrPut(missing) { index.withExtraFiles(missing) }
    }
}

/**
 * The project files and declared names that generated text, such as summaries and chat replies, links to, the way the
 * report viewer links a report. One per project, shared by every [LinkedTextPane]. While any pane is shown it is brought
 * up to date in the background when files are added, moved or removed or declarations change, after which the panes
 * render again. Rendering runs off the EDT; texts shown again come from a cache.
 */
@Service(Service.Level.PROJECT)
internal class LinkedTextLinks(
    private val project: Project,
    private val scope: CoroutineScope,
) : Disposable {
    private data class RenderKey(
        val markdown: String,
        val colors: ReportThemeColors,
        val defaultFile: String?,
        val missingExtras: List<String>,
    ) {
        val bytes: Long get() = 128L + 2L * markdown.length + missingExtras.sumOf { 64L + 2L * it.length }
    }

    private var index = ReportProjectIndex()

    /** The shared snapshot [index] is from; held so report viewers find it instead of building their own. */
    private var projectFiles: ProjectReportSnapshot? = null
    private var symbols: SymbolNames = SymbolNames.NONE
    private var revision = 0L
    private var checkedAt = 0L
    private var job: Job? = null

    /** Releases [index], [symbols] and the caches once no pane has listened for a while; EDT. */
    private var release: Job? = null
    internal var idleReleaseMs: Long = IDLE_RELEASE_MS
    internal val hasLoadedData: Boolean
        get() = projectFiles != null || symbols !== SymbolNames.NONE || cache.size > 0 || plainCache.size > 0
    private val listeners = CopyOnWriteArrayList<() -> Unit>()
    private val cache =
        ByteBudgetCache<RenderKey, LinkedText>(MAX_CACHED_BYTES, MAX_CACHED) { key, text ->
            key.bytes + 2L * text.rendered.html.length + LINK_BYTES * text.rendered.links.size
        }

    /** Renderings under way, shared by panes showing the same text; all against the current [index] and [symbols]. */
    private val pending = HashMap<RenderKey, Deferred<LinkedText>>()
    private val plainCache =
        ByteBudgetCache<RenderKey, PlainTextLinks>(MAX_CACHED_PLAIN_BYTES, MAX_CACHED_PLAIN) { key, links ->
            key.bytes + LINK_BYTES * links.matches.size
        }
    private val plainPending = HashMap<RenderKey, Deferred<PlainTextLinks>>()

    /** Scoped overlays of [index], shared by texts with the same missing files; EDT. */
    private val extendedIndexes = ExtendedReportIndexes()

    /** The scope links are followed in, for views without a scope of their own. */
    internal val coroutineScope: CoroutineScope get() = scope
    private var watching: MessageBusConnection? = null
    private var disposed = false
    private val refreshQueued = AtomicBoolean()

    @Volatile private var changedAt = 0L

    private fun missingExtras(extraFiles: List<String>): List<String> {
        if (extraFiles.isEmpty()) return emptyList()
        return extraFiles
            .asSequence()
            .map {
                it
                    .trim()
                    .replace('\\', '/')
                    .removePrefix("./")
                    .trim('/')
            }.filter { it.isNotEmpty() && !index.hasExactFile(it) }
            .distinct()
            .sorted()
            .toList()
    }

    /** [markdown] as it links now if it was rendered already, else null; on the EDT. */
    fun cached(
        markdown: String,
        defaultFile: String? = null,
        extraFiles: List<String> = emptyList(),
    ): LinkedText? {
        refresh()
        return cache[RenderKey(markdown, reportThemeColors(), defaultFile, missingExtras(extraFiles))]
    }

    /** [markdown] rendered with links; call on the EDT, the rendering itself runs in the background. */
    suspend fun render(
        markdown: String,
        defaultFile: String? = null,
        extraFiles: List<String> = emptyList(),
    ): LinkedText {
        val key = RenderKey(markdown, reportThemeColors(), defaultFile, missingExtras(extraFiles))
        cache[key]?.let { return it }
        return pending.getOrPut(key) { startRendering(key) }.await()
    }

    /** Whether the project links and theme used by [text] are still current. Call on the EDT. */
    fun isCurrent(text: LinkedText): Boolean {
        refresh()
        return text.revision == revision && text.colors == reportThemeColors()
    }

    /** The links of plain [text] if they were found already, else null; on the EDT. */
    fun cachedPlain(
        text: String,
        defaultFile: String? = null,
        extraFiles: List<String> = emptyList(),
    ): PlainTextLinks? {
        refresh()
        return plainCache[RenderKey(text, ReportThemeColors.DEFAULT, defaultFile, missingExtras(extraFiles))]
    }

    /** The links of plain [text], as spans of it; call on the EDT, the search itself runs in the background. */
    suspend fun findPlain(
        text: String,
        defaultFile: String? = null,
        extraFiles: List<String> = emptyList(),
    ): PlainTextLinks {
        while (true) {
            val key = RenderKey(text, ReportThemeColors.DEFAULT, defaultFile, missingExtras(extraFiles))
            plainCache[key]?.let { return it }
            val projectIndex = index
            val names = symbols
            val resolved =
                plainPending
                    .getOrPut(key) {
                        val linkedIndex = extendedIndexes.of(projectIndex, key.missingExtras)
                        lateinit var finding: Deferred<PlainTextLinks>
                        finding =
                            scope.async(Dispatchers.EDT, start = CoroutineStart.LAZY) {
                                try {
                                    val matches =
                                        withContext(Dispatchers.Default) {
                                            findReportTextLinks(key.markdown, linkedIndex, names, key.defaultFile)
                                        }
                                    PlainTextLinks(matches, linkedIndex).also {
                                        if (plainPending[key] === finding) {
                                            plainCache[key] = it
                                            if (!disposed && listeners.isEmpty() && watching == null && release?.isActive != true) {
                                                scheduleRelease()
                                            }
                                        }
                                    }
                                } finally {
                                    if (plainPending[key] === finding) plainPending.remove(key)
                                }
                            }
                        finding
                    }.await()
            // A refresh can publish after the deferred completes and before this waiter resumes.
            if (projectIndex === index && names === symbols) return resolved
        }
    }

    /** Renders [key]'s text in the background, caching it unless the links changed meanwhile. EDT. */
    private fun startRendering(key: RenderKey): Deferred<LinkedText> {
        val linkedIndex = extendedIndexes.of(index, key.missingExtras)
        val names = symbols
        val renderRevision = revision
        lateinit var rendering: Deferred<LinkedText>
        rendering =
            scope.async(Dispatchers.EDT, start = CoroutineStart.LAZY) {
                try {
                    val html =
                        withContext(Dispatchers.Default) {
                            renderMarkdownReport(
                                key.markdown,
                                linkedIndex,
                                key.colors,
                                mapSource = false,
                                symbols = names,
                                embedded = true,
                                defaultFile = key.defaultFile,
                            )
                        }
                    LinkedText(html, linkedIndex, renderRevision, key.colors).also {
                        if (pending[key] === rendering) {
                            cache[key] = it
                            if (!disposed && listeners.isEmpty() && watching == null && release?.isActive != true) {
                                scheduleRelease()
                            }
                        }
                    }
                } finally {
                    if (pending[key] === rendering) pending.remove(key)
                }
            }
        return rendering
    }

    /** Calls [listener] on the EDT whenever texts link differently, until it is removed. EDT. */
    fun addListener(listener: () -> Unit) {
        if (disposed || project.isDisposed) return
        listeners += listener
        release?.cancel()
        release = null
        if (watching == null) {
            watch()
            // Changes made while no view was listening may have invalidated the last snapshot.
            if (job?.isActive == true) scheduleRefresh() else refresh(throttle = false)
        }
    }

    fun removeListener(listener: () -> Unit) {
        listeners -= listener
        if (listeners.isEmpty()) {
            watching?.disconnect()
            watching = null
            scheduleRelease()
        }
    }

    /**
     * Frees the project index, names and rendered texts once no pane has been shown for [IDLE_RELEASE_MS], so a project
     * that showed linked text once does not keep its whole file index for its lifetime. A pane shown again rebuilds them.
     */
    private fun scheduleRelease() {
        if (disposed || project.isDisposed) return
        release?.cancel()
        release =
            scope.launch(Dispatchers.EDT) {
                delay(idleReleaseMs)
                if (listeners.isEmpty() && watching == null) releaseData()
            }
    }

    private fun releaseData() {
        job?.cancel()
        job = null
        index = ReportProjectIndex()
        projectFiles = null
        symbols = SymbolNames.NONE
        revision++
        checkedAt = 0L
        extendedIndexes.clear()
        cache.clear()
        plainCache.clear()
        pending.values.forEach { it.cancel() }
        pending.clear()
        plainPending.values.forEach { it.cancel() }
        plainPending.clear()
    }

    override fun dispose() {
        disposed = true
        release?.cancel()
        release = null
        watching = null
        listeners.clear()
    }

    /** Refreshes after project changes that may link texts differently, for as long as any pane is shown. */
    private fun watch() {
        val connection = project.messageBus.connect(this)
        watching = connection
        connection.subscribe(
            VirtualFileManager.VFS_CHANGES,
            object : BulkFileListener {
                override fun after(events: List<VFileEvent>) {
                    if (changesIndexedFiles(events)) scheduleRefresh()
                }
            },
        )
        connection.subscribe(PsiModificationTracker.TOPIC, PsiModificationTracker.Listener { scheduleRefresh() })
        connection.subscribe(
            DumbService.DUMB_MODE,
            object : DumbService.DumbModeListener {
                override fun exitDumbMode() = scheduleRefresh()
            },
        )
    }

    /**
     * Whether [events] may add, remove or rename a file the project index holds. The index lists only project content,
     * so changes under excluded or ignored folders (build output, `.git`, `node_modules`) and outside the project are skipped.
     * Runs inside the VFS write action, so the file index can be read.
     */
    private fun changesIndexedFiles(events: List<VFileEvent>): Boolean {
        val fileIndex = ProjectFileIndex.getInstance(project)
        val contentByParent = HashMap<String, Boolean>()

        // An unknown parent (deleted in the same batch) counts as content, so a change is never missed.
        fun inContent(parent: VirtualFile?): Boolean = parent == null || !parent.isValid || fileIndex.isInContent(parent)

        fun parentInContent(event: VFileEvent): Boolean {
            val parentPath = PathUtil.getParentPath(event.path)
            return contentByParent.getOrPut(parentPath) { inContent(event.fileSystem.findFileByPath(parentPath)) }
        }

        return events.any { event ->
            when (event) {
                is VFileContentChangeEvent -> false
                is VFilePropertyChangeEvent -> event.isRename && parentInContent(event)
                is VFileMoveEvent -> inContent(event.oldParent) || inContent(event.newParent)
                else -> parentInContent(event)
            }
        }
    }

    /** Refreshes once changes have been quiet for a moment, so typing does not collect names on every keystroke. Any thread. */
    private fun scheduleRefresh() {
        changedAt = System.currentTimeMillis()
        if (project.isDisposed || !refreshQueued.compareAndSet(false, true)) return
        scope.launch(Dispatchers.EDT) {
            try {
                while (true) {
                    val now = System.currentTimeMillis()
                    val wait = maxOf(changedAt + QUIET_MS - now, checkedAt + REFRESH_INTERVAL_MS - now)
                    if (wait <= 0) break
                    delay(wait)
                }
            } finally {
                refreshQueued.set(false)
            }
            job?.join()
            if (listeners.isNotEmpty()) refresh(throttle = false)
        }
    }

    private fun refresh(throttle: Boolean = true) {
        val now = System.currentTimeMillis()
        if (job?.isActive == true || project.isDisposed || (throttle && watching != null && now - checkedAt < REFRESH_INTERVAL_MS)) return
        checkedAt = now
        job =
            scope.launch(Dispatchers.EDT) {
                try {
                    val loaded = project.service<ProjectReportFiles>().snapshot()
                    projectFiles = loaded
                    if (loaded.index !== index) publish(loaded.index, symbols)
                    // Declared names wait for indexing, so files link before names do.
                    val names = ProjectSymbols.names(project)
                    if (names !== symbols) publish(index, names)
                } catch (e: Throwable) {
                    if (e is CancellationException || e is ControlFlowException) throw e
                    LOG.warn("Could not collect the project files and names that text links to", e)
                } finally {
                    if (job === coroutineContext[Job]) {
                        job = null
                        if (!disposed && listeners.isEmpty() && watching == null) scheduleRelease()
                    }
                }
            }
    }

    private fun publish(
        nextIndex: ReportProjectIndex,
        nextSymbols: SymbolNames,
    ) {
        if (project.isDisposed) return
        extendedIndexes.setBase(nextIndex)
        index = nextIndex
        symbols = nextSymbols
        revision++
        cache.clear()
        plainCache.clear()
        // Renderings under way link the old way; panes waiting for them render again through their listeners.
        pending.values.forEach { it.cancel() }
        pending.clear()
        plainPending.values.forEach { it.cancel() }
        plainPending.clear()
        listeners.forEach { it() }
    }

    private companion object {
        const val MAX_CACHED = 128
        const val MAX_CACHED_BYTES = 16L * 1024 * 1024

        /** Plain texts are short and many: every summary of a hierarchy is one. */
        const val MAX_CACHED_PLAIN = 2048
        const val MAX_CACHED_PLAIN_BYTES = 8L * 1024 * 1024

        /** Rough size of one link with its text and candidates; the index is shared and not counted. */
        const val LINK_BYTES = 256L
        const val REFRESH_INTERVAL_MS = 3_000L
        const val QUIET_MS = 1_000L

        /** How long the index outlives the last shown pane, so switching tabs does not rebuild it. */
        const val IDLE_RELEASE_MS = 60_000L
    }
}

/**
 * Where a [LinkedTextPane]'s links lead in the view showing it, such as the canvas keeping the reader on its cards.
 * Without one, links open in the editor.
 */
internal interface LinkedTextNavigator {
    /** Project-relative paths of the files the text is about, most relevant first; ranks the declarations a symbol names. */
    fun contextFiles(): List<String> = emptyList()

    /** The declaration among [candidates] (ranked, most likely first) the view already shows, followed without asking. */
    fun shown(candidates: List<SymbolCandidate>): SymbolCandidate? = null

    /** Follows a file link to project-relative [path] (at absolute [absolutePath] when known), at 1-based [lines]. */
    fun openFile(
        path: String,
        absolutePath: String?,
        lines: IntRange?,
        column: Int?,
    )

    /** Follows a symbol link to [declaration], the one [mention] names. */
    fun openDeclaration(
        declaration: SymbolCandidate,
        mention: SymbolMention,
    )

    /**
     * Follows an external link to [url] if the view handles it itself, such as a [CARD_LINK_PREFIX] link to a card;
     * false opens it in the browser (and does nothing for a [CARD_LINK_PREFIX] link nothing handles).
     */
    fun openUrl(url: String): Boolean = false
}

/** Extended navigator adding default file resolution, ambiguous candidate preferences, tooltips, and context picks. */
internal interface ContextualLinkedTextNavigator : LinkedTextNavigator {
    /** Project-relative path assumed when the text mentions a bare line reference (`L42`, `line 10`) before naming a file. */
    fun defaultFile(): String? = null

    /** Project-relative paths (e.g. deleted diff files or synthetic test paths) to index even when absent from disk. */
    fun extraFiles(): List<String> = emptyList()

    /** Picks the matching path from ambiguous [candidates] without asking when the view's context makes it unambiguous. */
    fun preferredFile(candidates: List<String>): String? = null

    /** Orders ambiguous [candidates] most relevant first for the chooser popup. */
    fun rankFiles(candidates: List<String>): List<String> = candidates

    /** The declaration among [candidates] the view already shows, with [hints] from the surrounding text. */
    fun shown(
        candidates: List<SymbolCandidate>,
        hints: SymbolHints,
    ): SymbolCandidate? = shown(candidates)

    /** Custom tooltip for [link] in this view, or null for the default. */
    fun linkTooltip(link: ReportLink): String? = null

    /** Captures the link's context inputs on the EDT for a background read action. */
    fun captureContextPick(
        link: ReportLink,
        path: String,
        absolutePath: String?,
    ): (() -> ContextPick?)? = null

    /**
     * Whether a symbol naming several declarations lists one entry per file, handing the chosen file's declarations to
     * [openDeclarations], rather than listing every declaration.
     */
    val groupsDeclarationsByFile: Boolean get() = false

    /** Follows a symbol link to the declarations [mention] names in one [file], listed together on what opens. */
    fun openDeclarations(
        file: SymbolCandidateFile,
        mention: SymbolMention,
        at: RelativePoint? = null,
    ) = openDeclaration(file.best, mention)
}

/**
 * Read-only Markdown text whose file paths, line references, URLs and code symbols link the way they do in the report viewer:
 * a click opens the file or declaration in the editor (listing the candidates when several match), Shift+click or right-click
 * on a link offers its Context picker. A [navigator] can make links lead elsewhere in the view, in which
 * case Ctrl/Cmd+click still opens the editor. The text can still be selected and copied. Its height follows its
 * width, so it suits wrapping layouts; [onRendered] runs when a text finishes rendering in the background or the project's
 * files or names change how it links while it is shown, as its height may have changed with them.
 */
internal open class LinkedTextPane(
    private val project: Project,
    private val scope: CoroutineScope,
) : JEditorPane() {
    private val links = project.service<LinkedTextLinks>()
    private var shown: LinkedText? = null
    internal val hasRenderedMarkdown: Boolean get() = shown != null
    private var rendering: Job? = null
    private val linksChanged: () -> Unit = { showMarkdown(notify = true) }
    var onRendered: (() -> Unit)? = null

    /** Where links lead; null opens them in the editor. */
    var navigator: LinkedTextNavigator? = null
        set(value) {
            if (field === value) return
            field = value
            if (shown != null || rendering?.isActive == true) showMarkdown(notify = true)
        }
    private val contextNavigator: ContextualLinkedTextNavigator?
        get() = navigator as? ContextualLinkedTextNavigator

    /** The Markdown shown. */
    var markdown: String = ""
        set(value) {
            if (field == value && (shown != null || rendering?.isActive == true)) return
            field = value
            showMarkdown(notify = false)
        }

    /** The links resolved in the currently shown rendering. */
    internal val renderedLinks: List<ReportLink> get() = shown?.rendered?.links.orEmpty()

    /** Triggers [link] activation programmatically (primarily for headless tests). */
    internal fun activateLink(
        link: ReportLink,
        shift: Boolean = false,
        inEditor: Boolean = false,
    ) = activate(link, Point(width / 2, height / 2), shift, inEditor)

    /** Re-evaluates links against the current navigator context. */
    fun refreshLinks() = showMarkdown(notify = true)

    init {
        editorKit = HTMLEditorKitBuilder().withWordWrapViewFactory().build()
        isEditable = false
        isOpaque = false
        border = JBUI.Borders.empty()
        margin = JBUI.emptyInsets()
        font = UIUtil.getLabelFont()
        foreground = UIUtil.getLabelForeground()
        putClientProperty(HONOR_DISPLAY_PROPERTIES, true)
        // Setting the text must never scroll the canvas or view around the pane.
        (caret as? DefaultCaret)?.updatePolicy = DefaultCaret.NEVER_UPDATE
        addHyperlinkListener { event ->
            val link = parseReportLinkHref(event.description)?.let { shown?.rendered?.links?.getOrNull(it) } ?: return@addHyperlinkListener
            val mouse = event.inputEvent as? MouseEvent
            when (event.eventType) {
                HyperlinkEvent.EventType.ENTERED ->
                    toolTipText = contextNavigator?.linkTooltip(link) ?: linkTooltip(link, inReviewScope = false, isDiffReview = false)
                HyperlinkEvent.EventType.EXITED -> toolTipText = null
                HyperlinkEvent.EventType.ACTIVATED -> {
                    mouse?.consume()
                    activate(
                        link,
                        mouse?.point ?: Point(width / 2, height / 2),
                        mouse?.isShiftDown == true,
                        inEditor = mouse != null && (mouse.isControlDown || mouse.isMetaDown),
                    )
                }
            }
        }
        addMouseListener(
            object : MouseAdapter() {
                override fun mousePressed(e: MouseEvent) = popup(e)

                override fun mouseReleased(e: MouseEvent) = popup(e)

                private fun popup(e: MouseEvent) {
                    if (!e.isPopupTrigger) return
                    val link = linkAt(e.point)
                    if (link != null && !hasSelectedText()) {
                        e.consume()
                        showContext(link, e.point)
                        return
                    }
                    // Off a link, only a selection has a menu; elsewhere the host's own menu applies.
                    val menu = contextMenu(e.point) ?: return
                    e.consume()
                    menu.show(this@LinkedTextPane, e.x, e.y)
                }
            },
        )
        installContextKeys(
            this,
            focusedBounds = { caretBounds() },
            showMenu = { at -> contextMenu(null)?.show(at.component, at.point.x, at.point.y) },
            showPicker = { at -> showContextAtCaret(at.point) },
        )
    }

    private fun hasSelectedText(): Boolean = selectionStart != selectionEnd && !selectedText.isNullOrEmpty()

    private fun caretBounds(): Rectangle? = runCatching { modelToView2D(caretPosition.coerceIn(0, document.length))?.bounds }.getOrNull()

    private fun linkAtCaret(): ReportLink? = reportLinkAtOffset(document, caretPosition, shown?.rendered?.links.orEmpty())

    /**
     * Whether a context menu applies at [point] (the caret when null): a selection, or a link. Off both, hosts show their own
     * menu, such as a canvas card's.
     */
    internal fun hasContextMenu(point: Point?): Boolean = hasSelectedText() || (if (point != null) linkAt(point) else linkAtCaret()) != null

    /**
     * The menu for the selection and the link at [point] (at the caret when null): the selection's Context picker, the link's
     * items, then Copy. Null when there is neither.
     */
    internal fun contextMenu(point: Point?): JPopupMenu? {
        val selected = hasSelectedText()
        val link = if (point != null) linkAt(point) else linkAtCaret()
        if (!selected && link == null) return null
        val at = point ?: caretBounds()?.let { Point(it.x, it.y + it.height) } ?: Point(width / 2, height / 2)
        val menu = JPopupMenu()
        if (selected) {
            menu.add(
                JMenuItem(InsightBundle.message("action.Insight.PickContext.text")).apply {
                    name = "linked-text-action:SelectionContext"
                    toolTipText = "Preview the selected text, chat about it, or open every file it links to"
                    addActionListener { showSelectionContext(at) }
                },
            )
        }
        if (link != null) {
            if (menu.componentCount > 0) menu.addSeparator()
            follower.addMenuItems(menu, link, at, hasSelection = selected)
        }
        if (selected) {
            if (menu.componentCount > 0) menu.addSeparator()
            menu.add(
                JMenuItem("Copy").apply {
                    name = "linked-text-action:Copy"
                    addActionListener { copy() }
                },
            )
        }
        return menu
    }

    /** Offers the Context picker for the selected text, with the files it links to. */
    internal fun showSelectionContext(point: Point) {
        val start = selectionStart
        val end = selectionEnd
        val selected = selectedText?.takeIf { start != end } ?: return
        val inSelection = reportLinksIn(document, start, end, shown?.rendered?.links.orEmpty())
        val index = shown?.index
        val selection = ReportTextSelection(start, end, selected)
        prepareContextPicker(project, this, RelativePoint(this, point)) {
            reportSelectionContextPick(
                selection,
                ReportSelectionActions(openChat = { excerpt ->
                    if (!project.isDisposed) openReportSelectionChat(project, excerpt, dev.insight.ui.projectDisposable(project))
                }),
                emptyMap(),
                inSelection,
                absolutePath = { index?.absolutePathFor(it) },
                label = "Selected text",
            )
        }
    }

    /** Offers the Context picker for the selection, else the link at the caret. */
    private fun showContextAtCaret(point: Point) {
        if (hasSelectedText()) {
            showSelectionContext(point)
        } else {
            linkAtCaret()?.let { showContext(it, point) }
        }
    }

    override fun addNotify() {
        super.addNotify()
        watchLinks()
    }

    /** Starts watching for changes when a host paints this pane without adding it as a child. */
    fun watchLinks() {
        links.addListener(linksChanged)
        showMarkdown(notify = true)
    }

    override fun removeNotify() {
        unwatchLinks()
        super.removeNotify()
    }

    fun unwatchLinks() {
        links.removeListener(linksChanged)
        rendering?.cancel()
        rendering = null
    }

    /**
     * Draws [markdown] as it links now: at once when it was rendered already (calling [onRendered] on a change when [notify]),
     * otherwise once rendered in the background, then calling [onRendered]. A text changing while it renders, as a streamed reply
     * does, shows each finished rendering on the way to the latest.
     */
    private fun showMarkdown(notify: Boolean) {
        val defaultFile = contextNavigator?.defaultFile()
        val extraFiles = contextNavigator?.extraFiles().orEmpty()
        links.cached(markdown, defaultFile, extraFiles)?.let {
            if (draw(it) && notify) onRendered?.invoke()
            return
        }
        if (rendering?.isActive == true) return
        rendering =
            scope.launch(Dispatchers.EDT) {
                while (true) {
                    val wanted = markdown
                    val wantedDefault = contextNavigator?.defaultFile()
                    val wantedExtras = contextNavigator?.extraFiles().orEmpty()
                    val next =
                        try {
                            links.render(wanted, wantedDefault, wantedExtras)
                        } catch (e: CancellationException) {
                            // A rendering the links outdated was dropped; render again unless this pane stopped.
                            currentCoroutineContext().ensureActive()
                            continue
                        } catch (e: Throwable) {
                            if (e is ControlFlowException) throw e
                            LOG.warn("Could not render linked text", e)
                            break
                        }
                    if (draw(next)) onRendered?.invoke()
                    val latestDefault = contextNavigator?.defaultFile()
                    val latestExtras = contextNavigator?.extraFiles().orEmpty()
                    if (wanted == markdown &&
                        wantedDefault == latestDefault &&
                        wantedExtras == latestExtras &&
                        links.isCurrent(next)
                    ) {
                        break
                    }
                }
            }
    }

    /** Shows [next] unless it is shown already; returns whether it changed. */
    private fun draw(next: LinkedText): Boolean {
        if (next === shown) return false
        shown = next
        text = next.rendered.html
        revalidate()
        repaint()
        return true
    }

    protected fun followerFor(component: JComponent) = LinkedTextFollower(project, scope, component, { navigator }, { shown?.index })

    private val follower = followerFor(this)

    /** Follows [link] through the [navigator], or in the editor when there is none or [inEditor] asks for it. */
    private fun activate(
        link: ReportLink,
        point: Point,
        shift: Boolean,
        inEditor: Boolean = false,
    ) = follower.activate(link, point, shift, inEditor)

    private fun showContext(
        link: ReportLink,
        point: Point,
    ) = follower.showContext(link, point)

    /** The link whose text is under [point]; the nearest character is not enough, so empty space after a link is no link. */
    private fun linkAt(point: Point): ReportLink? {
        val offset = viewToModel2D(point).takeIf { it >= 0 } ?: return null
        val links = shown?.rendered?.links.orEmpty()
        val link = reportLinkAtOffset(document, offset, links) ?: return null
        val anchor = (document as? HTMLDocument)?.getCharacterElement(offset.coerceIn(0, maxOf(0, document.length - 1))) ?: return null
        val start = modelToView2D(anchor.startOffset) ?: return null
        val end = modelToView2D(anchor.endOffset.coerceAtMost(document.length)) ?: return null
        val inside =
            if (start.y == end.y) {
                point.x >= start.x && point.x <= end.x && point.y >= start.y && point.y <= start.maxY
            } else {
                point.y >= start.y && point.y <= end.maxY
            }
        return link.takeIf { inside }
    }
}

/**
 * Follows the links of text shown in [component] the way [LinkedTextPane] does: a click opens the file or declaration through
 * the [navigator] (in the editor without one, or when asked), listing candidates when several match; Shift+click, directories
 * and right-click offer the Context picker. Shared by views that draw linked text their own way, such as
 * summaries traced word by word. [index] resolves the absolute paths of the links shown.
 */
internal class LinkedTextFollower(
    private val project: Project,
    private val scope: CoroutineScope,
    private val component: JComponent,
    private val navigator: () -> LinkedTextNavigator?,
    private val index: () -> ReportProjectIndex?,
) {
    private val contextNavigator: ContextualLinkedTextNavigator? get() = navigator() as? ContextualLinkedTextNavigator

    /** The tooltip of [link] in the view. */
    fun tooltip(link: ReportLink): String =
        contextNavigator?.linkTooltip(link) ?: linkTooltip(link, inReviewScope = false, isDiffReview = false)

    /** Follows [link] through the navigator, or in the editor when there is none or [inEditor] asks for it. */
    fun activate(
        link: ReportLink,
        point: Point,
        shift: Boolean,
        inEditor: Boolean = false,
    ) {
        val index = index() ?: return
        val navigator = navigator().takeUnless { inEditor }
        when (linkActivation(link.kind, shift)) {
            LinkActivation.OPEN_URL -> link.externalUrl?.let { openUrl(it, navigator) }
            LinkActivation.SHOW_CONTEXT -> showContext(link, point)
            LinkActivation.FOLLOW_SYMBOL -> {
                val mention = link.symbol
                val ctx = navigator as? ContextualLinkedTextNavigator
                val byFile: ((SymbolCandidateFile) -> Unit)? =
                    if (ctx != null && mention != null && ctx.groupsDeclarationsByFile) {
                        { file -> ctx.openDeclarations(file, mention, RelativePoint(component, point)) }
                    } else {
                        null
                    }
                followSymbol(link, point, navigator, byFile) { declaration ->
                    if (navigator != null && mention != null) {
                        navigator.openDeclaration(declaration, mention)
                    } else {
                        openReportFile(
                            project,
                            declaration.path,
                            declaration.line..declaration.line,
                            declaration.column,
                            declaration.absolutePath,
                        )
                    }
                }
            }
            LinkActivation.OPEN_FILE -> {
                val ctx = navigator as? ContextualLinkedTextNavigator
                val preferred = if (link.isAmbiguous) ctx?.preferredFile(link.candidates) else null
                if (preferred != null) {
                    val absolute = index.absolutePathFor(preferred)
                    if (navigator != null) {
                        navigator.openFile(preferred, absolute, link.lines, link.column)
                    } else {
                        openReportFile(project, preferred, link.lines, link.column, absolutePath = absolute)
                    }
                } else {
                    val candidates = ctx?.rankFiles(link.candidates) ?: link.candidates
                    choosePath(candidates, point, "Open matching file…") { path ->
                        val absolute = index.absolutePathFor(path)
                        if (navigator != null) {
                            navigator.openFile(path, absolute, link.lines, link.column)
                        } else {
                            openReportFile(project, path, link.lines, link.column, absolutePath = absolute)
                        }
                    }
                }
            }
        }
    }

    /** Opens [url] through [navigator] when it handles it, else in the browser. */
    private fun openUrl(
        url: String,
        navigator: LinkedTextNavigator?,
    ) {
        if (navigator?.openUrl(url) == true || url.startsWith(CARD_LINK_PREFIX)) return
        BrowserUtil.browse(url)
    }

    /** Offers the Context picker for what [link] names, choosing among its candidates first. */
    fun showContext(
        link: ReportLink,
        point: Point,
    ) {
        val index = index() ?: return
        when (link.kind) {
            ReportTargetKind.EXTERNAL_URL -> return
            // A symbol's context is the file and line of the declaration it names.
            ReportTargetKind.SYMBOL ->
                followSymbol(link, point) { declaration ->
                    showContext(
                        ReportLink(
                            link.id,
                            link.displayText,
                            ReportTargetKind.FILE,
                            listOf(declaration.path),
                            declaration.line..declaration.line,
                        ),
                        point,
                    )
                }
            ReportTargetKind.FILE, ReportTargetKind.DIRECTORY -> {
                val title = if (link.kind == ReportTargetKind.DIRECTORY) "Choose matching directory…" else "Choose matching file…"
                val ctx = contextNavigator
                val candidates =
                    if (link.kind ==
                        ReportTargetKind.FILE
                    ) {
                        ctx?.rankFiles(link.candidates) ?: link.candidates
                    } else {
                        link.candidates
                    }
                choosePath(candidates, point, title) { path ->
                    val absolute = if (link.kind == ReportTargetKind.FILE) index.absolutePathFor(path) else index.absoluteDirPathFor(path)
                    val prepare = ctx?.captureContextPick(link, path, absolute)
                    val prepareDefault =
                        captureReportLinkContextPick(
                            project,
                            link.kind,
                            path,
                            link.lines,
                            reviewFiles = emptyList(),
                            summaryTree = null,
                            reviewDestinations = emptyMap(),
                            summaryActions = null,
                            openOnWall = null,
                            openOnCanvas = null,
                            absolutePath = absolute,
                        )
                    prepareContextPicker(project, component, RelativePoint(component, point)) {
                        prepare?.invoke() ?: prepareDefault()
                    }
                }
            }
        }
    }

    /**
     * The report viewer's items for [link] at [point] in a context menu: its Context picker, then opening the declaration or
     * file in the editor and copying its name or path. With [hasSelection], the picker is named apart from the selection's.
     */
    fun addMenuItems(
        menu: JPopupMenu,
        link: ReportLink,
        point: Point,
        hasSelection: Boolean = false,
    ) {
        if (link.kind == ReportTargetKind.EXTERNAL_URL) {
            menu.add(
                JMenuItem("Open link").apply {
                    name = "text-link-action:Browse"
                    addActionListener { link.externalUrl?.let { openUrl(it, navigator()) } }
                },
            )
            return
        }
        menu.add(
            JMenuItem(if (hasSelection) "Link context…" else "Context…").apply {
                name = "text-link-action:Context"
                addActionListener { showContext(link, point) }
            },
        )
        when (link.kind) {
            ReportTargetKind.SYMBOL -> {
                menu.add(
                    JMenuItem("Go to declaration").apply {
                        name = "text-link-action:Declaration"
                        addActionListener { activate(link, point, shift = false, inEditor = true) }
                    },
                )
                menu.add(
                    JMenuItem("Copy name").apply {
                        name = "text-link-action:CopyName"
                        addActionListener {
                            CopyPasteManager.getInstance().setContents(StringSelection(copiedSymbolName(link)))
                        }
                    },
                )
                return
            }
            ReportTargetKind.FILE ->
                menu.add(
                    JMenuItem("Open in editor").apply {
                        name = "text-link-action:Open"
                        addActionListener { activate(link, point, shift = false, inEditor = true) }
                    },
                )
            else -> Unit
        }
        menu.add(
            JMenuItem("Copy path").apply {
                name = "text-link-action:CopyPath"
                addActionListener {
                    val text = copiedLinkPath(link) ?: return@addActionListener
                    CopyPasteManager.getInstance().setContents(StringSelection(text))
                }
            },
        )
    }

    /**
     * Looks up the declarations [link] names, ranked first by the files [navigator] says the text is about, and opens the
     * only one, the one the view already shows, or the one the reader picks; with [openFile], the reader picks a file instead.
     */
    private fun followSymbol(
        link: ReportLink,
        point: Point,
        navigator: LinkedTextNavigator? = this.navigator(),
        openFile: ((SymbolCandidateFile) -> Unit)? = null,
        open: (SymbolCandidate) -> Unit,
    ) {
        val mention = link.symbol ?: return
        val index = index()
        val hints = link.symbolHints ?: SymbolHints()
        val effectiveHints = navigator?.let { hints.copy(files = (hints.files + it.contextFiles()).distinct()) } ?: hints
        val ctx = navigator as? ContextualLinkedTextNavigator
        SymbolLinkNavigator.follow(
            project,
            scope,
            mention,
            effectiveHints,
            at = { RelativePoint(component, point) },
            notice = { StatusBar.Info.set(it, project) },
            relativePath = { index?.pathForAbsolute(it.absolutePath) ?: it.path },
            preferred = { ctx?.shown(it, hints) ?: navigator?.shown(it) },
            open = open,
            openFile = openFile,
        )
    }

    private fun choosePath(
        candidates: List<String>,
        point: Point,
        title: String,
        onChosen: (String) -> Unit,
    ) {
        if (candidates.size <= 1) {
            candidates.firstOrNull()?.let(onChosen)
            return
        }
        JBPopupFactory
            .getInstance()
            .createPopupChooserBuilder(candidates)
            .setTitle(title)
            .setItemChosenCallback(onChosen)
            .createPopup()
            .show(RelativePoint(component, point))
    }
}

/** What "Copy name" puts on the clipboard for a symbol [link]: the qualified name it mentions, else its text. */
internal fun copiedSymbolName(link: ReportLink): String =
    link.symbol?.let { (it.qualifier + it.name).joinToString(".") } ?: link.displayText

/** What "Copy path" puts on the clipboard: a file [link] with its lines, or a directory with a trailing slash. */
internal fun copiedLinkPath(link: ReportLink): String? {
    val path = link.primaryPath ?: return null
    return if (link.kind == ReportTargetKind.FILE) formatLinkLocation(path, link.lines, link.column) else "$path/"
}
