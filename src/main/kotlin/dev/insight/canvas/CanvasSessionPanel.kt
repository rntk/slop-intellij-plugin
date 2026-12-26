package dev.insight.canvas

import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonShortcuts
import com.intellij.openapi.actionSystem.CustomShortcutSet
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.actionSystem.KeyboardShortcut
import com.intellij.openapi.actionSystem.PlatformCoreDataKeys
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.readAction
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.ControlFlowException
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.openapi.fileChooser.FileChooser
import com.intellij.openapi.fileChooser.FileChooserDescriptor
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.keymap.KeymapUtil
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.MessageDialogBuilder
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.SystemInfo
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.wm.IdeGlassPane
import com.intellij.platform.ide.progress.withBackgroundProgress
import com.intellij.ui.OnePixelSplitter
import com.intellij.ui.awt.RelativePoint
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBScrollPane
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.insight.InsightBundle
import dev.insight.agent.ChatMessage
import dev.insight.agent.ProjectSandbox
import dev.insight.agent.ToolInputException
import dev.insight.callgraph.CallGraphService
import dev.insight.chat.ChatBackendFactory
import dev.insight.chat.ChatSession
import dev.insight.context.prepareContextPicker
import dev.insight.core.openInEditor
import dev.insight.graph.CallGraphNode
import dev.insight.linkedtext.LinkedTextNavigator
import dev.insight.linkedtext.LinkedTextPane
import dev.insight.review.ui.WorkbenchToolPages
import dev.insight.ui.ApplicationUiCoroutineScope
import dev.insight.ui.ComponentMouseEvents
import dev.insight.ui.FloatingPanel
import dev.insight.ui.accessibleAs
import dev.insight.ui.childSupervisorScope
import dev.insight.ui.firstFocus
import dev.insight.ui.installContextKeys
import dev.insight.ui.itemAnnouncement
import dev.insight.ui.keepFocusWithin
import dev.insight.ui.keyboardReachable
import dev.insight.ui.labelListCellRenderer
import dev.insight.ui.openSourceChain
import dev.insight.ui.popupAction
import dev.insight.ui.showActionPopup
import dev.insight.ui.showCardSearch
import dev.insight.ui.useCtrlTabTraversal
import dev.insight.ui.zoomScaled
import dev.insight.ui.zoomed
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.BorderLayout
import java.awt.Component
import java.awt.FlowLayout
import java.awt.Font
import java.awt.KeyboardFocusManager
import java.awt.Point
import java.awt.Rectangle
import java.awt.datatransfer.StringSelection
import java.awt.event.ActionEvent
import java.awt.event.FocusAdapter
import java.awt.event.FocusEvent
import java.awt.event.HierarchyEvent
import java.awt.event.MouseEvent
import java.awt.event.MouseWheelEvent
import javax.swing.AbstractAction
import javax.swing.AbstractButton
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JScrollPane
import javax.swing.KeyStroke
import javax.swing.ScrollPaneConstants
import javax.swing.SwingUtilities
import javax.swing.Timer
import javax.swing.text.JTextComponent

/**
 * One canvas session: the root file's source on the left and the cards opened from it in columns to the right, each
 * joined to its anchor by an arrow. Clicking a link opens a symbol card, selecting text offers a selection card. The
 * canvas pans without edges by dragging empty space, middle-dragging, or Alt + dragging anywhere, and zooms with Ctrl/⌘ +
 * wheel. Every model change is saved.
 * [onSwitch] shows another session of the same file in place of this panel, which the caller then disposes.
 */
internal class CanvasSessionPanel(
    override val project: Project,
    private val file: CanvasSessionFile,
    session: CanvasSession,
    override val services: CanvasSessionServices,
    private val loadChunk: Int = CANVAS_LOAD_CHUNK,
    activeEditorLimit: Int = CANVAS_ACTIVE_EDITOR_LIMIT,
    activeEditorTarget: Int = CANVAS_ACTIVE_EDITOR_TARGET,
    private val onSwitch: (CanvasSession) -> Unit,
) : JPanel(null),
    CanvasCardHost,
    Disposable {
    override val model = CanvasSessionModel(session)
    override val controller = CanvasSessionController(project, file.source, file.exploration, file.root, model)
    override val scope: CoroutineScope = project.service<CallGraphService>().scope.childSupervisorScope()
    private val autosave = services.store?.let { CanvasSessionAutosave(it, scope) }

    /** Last asynchronous flush launched on disposal, exposed for tests to await completion. */
    internal var lastFlushJob: Job? = null
        private set

    /** Off during deletion, so autosave cannot recreate the session. */
    private var persist = true
    internal val discarding: Boolean get() = !persist
    private var disposed = false

    /** True once the root file is shown and a saved session's cards are restored. */
    internal var ready = false
        private set
    private var pendingInitialLine: Int? =
        file.initialLine.also { file.initialLine = null }
            ?: model.session.root.symbol
                ?.line
                ?.takeIf { it > 0 }
    private val directory = file.source.isDirectory
    private val rootKind = if (directory) "directory" else "file"

    /** Every card's view, the root card's first, once the root file is shown. */
    private val views = LinkedHashMap<String, CanvasCardView>()
    internal val cardViews: Map<String, CanvasCardView> get() = views
    private val presentation = CanvasSessionPresentation(model, loadChunk)
    private val loading = CanvasSessionLoading(model, controller, presentation, directory, loadChunk) { requestSave() }

    /** Inline continuation stubs by synthetic `more:<parentId>` id. */
    private val moreViews = LinkedHashMap<String, CanvasMoreCard>()
    internal val moreCards: Map<String, CanvasMoreCard> get() = moreViews
    private var loadMoreJob: Job? = null
    private val rootView: CanvasCardView? get() = views[CANVAS_ROOT]

    /** The root file's chat, once the root file is shown. */
    internal val rootChat: CanvasChatView? get() = rootView?.chat

    /** The root file's source viewer, once the root file is shown. */
    internal val rootSourcePane: CanvasSourcePane? get() = rootView?.sourcePane

    private val revealed: String? get() = presentation.revealedId

    private val content =
        CanvasSurface(model, presentation, views, moreViews, onLaidOut = ::laidOut)
    override val zoom: Double get() = content.zoom
    internal val canvas: JComponent get() = content

    /** Where the canvas is scrolled and zoomed to. */
    internal val viewport =
        CanvasViewport(content, onZoomed = ::zoomed)
    private val pan = CanvasPan(content, viewport) { ready && !disposed }
    private val status =
        JLabel().apply {
            name = "canvas-status"
            isVisible = false
        }
    private val zoomLevel = JLabel("100%")

    /** The canvas, with the board assistant beside it on the right while it is shown. */
    private val assistantSplit =
        OnePixelSplitter(false, ASSISTANT_SPLIT, 0.7f).apply {
            firstComponent = viewport.component
            name = "canvas-assistant-split"
        }

    /** The board assistant's panel, created when first shown; never when the session offers no assistant. */
    internal var assistantView: CanvasAssistantView? = null
        private set

    /** Whether the board assistant is shown beside the canvas. */
    internal val assistantOpen: Boolean get() = assistantView?.let { assistantSplit.secondComponent === it } == true

    /**
     * What the developer sees of the board, for the assistant's turns: kept on the EDT as the focus, trail, scroll,
     * zoom and cards change, and read off it.
     */
    @Volatile internal var viewState = CanvasViewState()
        private set
    private val viewSave = Timer(400) { saveView() }.apply { isRepeats = false }
    private val unreveal = Timer(1_500) { clearReveal() }.apply { isRepeats = false }
    private val selectionButton =
        JButton("Open card").apply {
            isVisible = false
            keyboardReachable()
            toolTipText = "Open a card for the selected code"
            addActionListener { selectionPane?.let(::openSelection) }
        }
    private var selectionPane: CanvasSourcePane? = null
    private val mouseEvents = ComponentMouseEvents(content, ::drag)

    private val sessions =
        JButton("Sessions").apply {
            keyboardReachable()
            toolTipText = "Browse saved canvas sessions and search by file name"
            addActionListener { WorkbenchToolPages.getInstance(project).openCanvasSessions() }
        }
    private val sessionActions =
        JButton("Session ▾").apply {
            keyboardReachable()
            toolTipText = "Start a new session, switch to another saved session of this file, or delete this one"
            addActionListener { showSessions(this) }
        }
    private val findCard =
        JButton("Find card").apply {
            keyboardReachable()
            toolTipText =
                "Fuzzy search the cards on the canvas and move to one (Ctrl/⌘ + F outside source text, where it finds in the text)"
            addActionListener { openCardSearch() }
        }
    private val refreshButton =
        JButton("Refresh").apply {
            name = "canvas-refresh"
            keyboardReachable()
            toolTipText = "Read the code again after it changed, keeping the cards, chats and layout"
            addActionListener { refresh() }
        }
    private val loadMoreButton =
        JButton().apply {
            name = "canvas-load-more"
            isVisible = false
            keyboardReachable()
            addActionListener { loadMore() }
        }
    private val assistantButton =
        JButton("Assistant").apply {
            name = "canvas-assistant-toggle"
            keyboardReachable()
            toolTipText = "Show or hide the board assistant, which answers about the whole board ($ASSISTANT_SHORTCUT_TEXT)"
            isVisible = services.assistantBackend != null
            addActionListener { toggleAssistant() }
        }
    private val controls =
        FloatingPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(6), 0)).apply {
            add(assistantButton)
            add(sessions)
            add(sessionActions)
            add(findCard)
            add(refreshButton)
            add(loadMoreButton)
            add(
                JButton("Fold all").apply {
                    keyboardReachable()
                    toolTipText = "Fold the file and every card's summary, source and chat; again to unfold them"
                    addActionListener { foldAll() }
                },
            )
            add(
                JButton("−").apply {
                    keyboardReachable()
                    toolTipText = "Zoom out (− or Ctrl/⌘ + wheel)"
                    accessibleContext.accessibleName = "Zoom out"
                    addActionListener { viewport.zoomStep(1 / ZOOM_STEP) }
                },
            )
            add(zoomLevel.apply { toolTipText = "Reset zoom (0)" }.onLeftClick { viewport.glideZoom(1.0) })
            add(
                JButton("+").apply {
                    keyboardReachable()
                    toolTipText = "Zoom in (+ or Ctrl/⌘ + wheel)"
                    accessibleContext.accessibleName = "Zoom in"
                    addActionListener { viewport.zoomStep(ZOOM_STEP) }
                },
            )
            add(status)
            add(
                JLabel("?").apply {
                    font = font.deriveFont(Font.BOLD)
                    toolTipText = canvasHelpHtml
                },
            )
        }

    private val focusedId: String? get() = presentation.focusedId
    private val cardFocused: Boolean get() = focusedId != null
    internal val hasFocusedCard: Boolean get() = cardFocused
    internal val focusedCard: String? get() = focusedId
    private val breadcrumbs =
        JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(4), 0)).apply {
            name = "canvas-breadcrumbs"
            isOpaque = false
        }
    private val trailBar =
        FloatingPanel(BorderLayout()).apply {
            isVisible = false
            add(
                JBScrollPane(
                    breadcrumbs,
                    ScrollPaneConstants.VERTICAL_SCROLLBAR_NEVER,
                    ScrollPaneConstants.HORIZONTAL_SCROLLBAR_AS_NEEDED,
                ).apply {
                    border = JBUI.Borders.empty()
                    isOpaque = false
                    viewport.isOpaque = false
                },
                BorderLayout.CENTER,
            )
        }

    /** Pauses the source editors of cards out of view. */
    internal val editors =
        CanvasEditorPool(
            object : CanvasEditorPoolHost {
                override val ready: Boolean get() = this@CanvasSessionPanel.ready && !disposed
                override val cards: Collection<CanvasPooledCard> get() = views.values
                override val viewport: CanvasViewportRect
                    get() = this@CanvasSessionPanel.viewport.viewRect.let { CanvasViewportRect(it.x, it.y, it.width, it.height) }
                override val current: Set<String> get() = setOfNotNull(focusedId, revealed)

                override fun bounds(card: CanvasPooledCard): CanvasCardBounds {
                    val view = views.getValue(card.id)
                    val at = content.destination(card.id) ?: CanvasPlacement(view.x, view.y)
                    return CanvasCardBounds(card.id, at.x, at.y, view.width.coerceAtLeast(1), view.height.coerceAtLeast(1))
                }

                override fun holds(cardId: String) = summarizingGaps(cardId) || selectionPane?.owner == cardId

                override fun changed() {
                    content.revalidate()
                    content.repaint()
                }
            },
            activeEditorLimit,
            activeEditorTarget,
        )
    private val gapRuns =
        CanvasGapRuns(
            scope,
            model,
            source = controller::source,
            read = controller::gapSource,
            summarizer = { canvasGapSummarizer(services) },
            progress = canvasGapProgress(project),
            onStatus = ::showStatus,
            onFinished = editors::scheduleHiddenHibernate,
        )
    private var selectionSearch: Job? = null

    /** The trail from the root file to the current card, as its crumbs read: the file name, then each card's title. */
    internal val trailTitles: List<String> get() = presentation.trail.mapNotNull { model.card(it)?.title }

    override val diffs: Map<String, String> get() = file.currentDiffs

    // While refreshing, sources are replaced and their symbol ids change, so they open nothing.
    override val sourceListener =
        object : CanvasSourcePane.Listener {
            override fun wheel(event: MouseWheelEvent) = this@CanvasSessionPanel.wheel(event)

            override fun linkClicked(
                pane: CanvasSourcePane,
                link: CanvasLink,
                event: MouseEvent,
            ) {
                if (!pan.panned && ready) openLink(pane, link, event)
            }

            override fun selectionChanged(pane: CanvasSourcePane) {
                if (ready) showSelectionButton(pane)
            }

            override fun contextMenu(
                pane: CanvasSourcePane,
                event: MouseEvent,
                line: Int,
                link: CanvasLink?,
            ) {
                if (ready) showContextMenu(pane, event, line, link)
            }
        }

    private val subscription = model.subscribe(::changed)

    init {
        addHierarchyListener { event ->
            if (event.changeFlags and HierarchyEvent.PARENT_CHANGED.toLong() != 0L) {
                // Null while the panel is in no window.
                if (!disposed) pan.attach(rootPane?.glassPane as? IdeGlassPane)
            }
        }
        content.isFocusable = true
        content.firstFocus { content }
        content.accessibleAs("Canvas")
        content.addFocusListener(
            object : FocusAdapter() {
                override fun focusGained(e: FocusEvent) = content.repaint()

                override fun focusLost(e: FocusEvent) = content.repaint()
            },
        )
        content.add(selectionButton)
        content.addMouseWheelListener(::wheel)
        viewport.component.viewport.addChangeListener {
            viewport.reserveShown()
            if (ready) {
                viewSave.restart()
                editors.reconcileSoon()
            }
            updateViewState()
        }
        // Earlier components paint on top, so the floating bars come before the canvas.
        add(controls)
        add(trailBar)
        add(assistantSplit)
        // Children inherit Ctrl+Tab traversal keys, so plain Tab cycles canvas cards while Ctrl+Tab leaves the canvas.
        content.useCtrlTabTraversal()
        installKeys()
        installContextKeys(
            content,
            focusedBounds = {
                val id = focusedId ?: return@installContextKeys null
                views[id]?.bounds?.intersection(viewport.viewRect)?.takeIf { !it.isEmpty }
            },
            showMenu = { at ->
                val id = focusedId ?: return@installContextKeys
                val actions = views[id]?.menuActions() ?: return@installContextKeys
                val point = at.getPoint(content)
                canvasActionMenu(actions).show(content, point.x, point.y)
            },
            showPicker = { at ->
                val id = focusedId ?: return@installContextKeys
                val actions = views[id]?.menuActions() ?: return@installContextKeys
                val point = at.getPoint(content)
                canvasActionMenu(actions).show(content, point.x, point.y)
            },
        )
        // Off inside the file's and cards' source, so the shortcut falls through to the IDE's Find there.
        object : DumbAwareAction() {
            override fun actionPerformed(e: AnActionEvent) = openCardSearch()

            override fun update(e: AnActionEvent) {
                e.presentation.isEnabled =
                    generateSequence(e.getData(PlatformCoreDataKeys.CONTEXT_COMPONENT)) { it.parent }
                        .none { it is CanvasSourcePane || it is CanvasDiffPane }
            }

            override fun getActionUpdateThread() = ActionUpdateThread.EDT
        }.registerCustomShortcutSet(CommonShortcuts.getFind(), this, this)
        if (services.assistantBackend != null) {
            // Anywhere in the session, the assistant's input included, so the same keys hide it again.
            object : DumbAwareAction() {
                override fun actionPerformed(e: AnActionEvent) = toggleAssistant()

                override fun getActionUpdateThread() = ActionUpdateThread.EDT
            }.registerCustomShortcutSet(CustomShortcutSet(KeyboardShortcut(ASSISTANT_SHORTCUT, null)), this, this)
            if (PropertiesComponent.getInstance(project).getBoolean(ASSISTANT_OPEN, false)) toggleAssistant(open = true, focus = false)
        }
        load()
    }

    /**
     * Shows the board assistant beside the canvas, creating it the first time, or hides it, keeping its conversation;
     * [focus] moves the keyboard into its input. Whether it is shown is remembered for the next sessions of the project.
     */
    internal fun toggleAssistant(
        open: Boolean = !assistantOpen,
        focus: Boolean = true,
    ) {
        val create = services.assistantBackend ?: return
        if (open == assistantOpen || disposed) return
        if (open) {
            val view =
                assistantView ?: CanvasAssistantView(
                    project,
                    scope,
                    model,
                    backend = { subagentModel -> create(actions, { viewState }, subagentModel) },
                    navigator = { textNavigator(CANVAS_ROOT) },
                    focusCard = { id -> scope.launch { runCatching { showCard(id) } } },
                    onHide = { toggleAssistant(open = false) },
                    onLeave = ::focusCanvas,
                ).also {
                    assistantView = it
                    Disposer.register(this, it)
                }
            assistantSplit.secondComponent = view
        } else {
            assistantSplit.secondComponent = null
        }
        assistantButton.isSelected = open
        PropertiesComponent.getInstance(project).setValue(ASSISTANT_OPEN, open, false)
        revalidate()
        repaint()
        if (open && focus) {
            assistantView?.focusInput()
        } else if (!open) {
            focusCanvas()
        }
    }

    private fun laidOut() {
        selectionPane?.let { pane -> if (pane.isShowing) showSelectionButton(pane) else hideSelectionButton() }
        // Cards opened, closed, resized or moved change what is in view.
        updateViewState()
    }

    /** Takes a new [viewState] snapshot from the focus, trail, viewport and card bounds. */
    private fun updateViewState() {
        val bounds = views.filterValues { it.isVisible }.mapValues { it.value.bounds }
        viewState = canvasViewState(focusedId, presentation.trail, bounds, viewport.viewRect)
    }

    private fun load() {
        showMessage("Reading ${file.source.name}…")
        scope.launch(Dispatchers.EDT) {
            try {
                val root =
                    loading.load(
                        onDirectory = { showMessage("Finding connections in ${file.source.name}…") },
                        onCard = { index, count -> showMessage("Restoring card $index of $count…") },
                        onFile = { index, count -> showMessage("Opening file $index of $count…") },
                    )
                showMessage(null)
                presentation.loadedCards.forEach { card ->
                    addView(card, materialize = editors.hasRoom)
                }
                syncContinuationControls()
                ready = true
                refreshTrail()
                showStatus(
                    when {
                        model.cards.size > 1 -> ""
                        directory -> if (root.text.isEmpty()) "This directory has no project files." else ""
                        else -> "Click an underlined name or select code to open a card, or ask about the file."
                    },
                )
                refreshAnchors()
                val initialLine =
                    pendingInitialLine
                        ?: file.initialLine.also { file.initialLine = null }
                        ?: model.session.root.symbol
                            ?.line
                            ?.takeIf { it > 0 }
                pendingInitialLine = null
                restoreCardScrolls()
                content.revalidate()
                content.repaint()
                restoreView(model.session.view, initialLine)
                editors.scheduleHiddenHibernate()
            } catch (e: Throwable) {
                if (e is CancellationException || e is ControlFlowException) {
                    if (!disposed && currentActive()) showMessage("Loading cancelled.", retry = true)
                    throw e
                }
                LOG.warn("Unable to show canvas session of ${file.rootPath}", e)
                showMessage("Unable to show ${file.source.name}: ${e.reason}. See the IDE log.", retry = true)
            }
        }
    }

    private fun currentActive() = scope.isActive

    /**
     * Reads the root file and currently loaded cards' code again in place, as reopening the session would, keeping the
     * views and their chats. Not while a chat replies, since its tools hold symbol ids of the current graph. EDT.
     */
    internal fun refresh(): Job? {
        if (disposed || !ready) return null
        if (views.values.any { it.chatBusy }) {
            showStatus("Wait for the chat replies to finish, or stop them, then refresh.")
            return null
        }
        loadMoreJob?.cancel()
        loadMoreJob = null
        gapRuns.cancelAll()
        hideSelectionButton()
        ready = false
        refreshButton.isEnabled = false
        return scope.launch(Dispatchers.EDT) {
            showStatus("Reading ${file.source.name} again…")
            var problem: String? = null
            try {
                reportingFailure(LOG, "Unable to refresh canvas session of ${file.rootPath}", { reason ->
                    problem =
                        "Could not refresh: $reason"
                }) {
                    // The views pick up the fresh sources, the root file's included, as they resync.
                    loading.refresh { index, count -> showStatus("Refreshing card $index of $count…") }
                }
            } finally {
                if (!disposed) {
                    ready = true
                    refreshButton.isEnabled = true
                    resyncViews()
                    showStatus(problem.orEmpty())
                }
            }
        }
    }

    /** Brings the views in line with the loaded subset and the controller's sources after changes made while not [ready]. */
    private fun resyncViews() = keepFocusWithin(content) { resyncLoadedViews() }

    private fun resyncLoadedViews() {
        presentation.reconcile()
        views.keys.filter { it !in presentation.loadedIds }.forEach { id ->
            editors.forget(id)
            views.remove(id)?.let { view ->
                content.removeCard(view)
                Disposer.dispose(view)
                chats.close(id)
            }
        }
        presentation.loadedCards.forEach { card ->
            chats.update(card)
            views[card.id]?.update(card) ?: addView(card, materialize = editors.hasRoom)
        }
        refreshTrail()
        syncContinuationControls()
        refreshAnchors()
        content.validate()
        editors.reconcile()
        content.revalidate()
        content.repaint()
    }

    private fun requestSave(deferred: Boolean = false) {
        if (persist) autosave?.request(model.session, deferred = deferred)
    }

    private fun changed(change: CanvasChange) {
        requestSave(deferred = change.deferred)
        if (!ready) return
        // A closed or refreshed card may hold the keys; the canvas takes them over.
        keepFocusWithin(content) { show(change) }
    }

    private fun show(change: CanvasChange) {
        when (change) {
            is CanvasChange.CardOpened -> {
                if (presentation.accept(listOf(change.card)).isEmpty()) return
                content.entering.add(change.card.id)
                addView(change.card, materialize = true)
                showStatus("")
                syncContinuationControls()
                editors.reconcileSoon()
            }
            is CanvasChange.CardsOpened -> {
                mountLoadedCards(presentation.accept(change.cards))
                showStatus("")
                syncContinuationControls()
                content.validate()
                editors.reconcile()
            }
            is CanvasChange.CardsRemoved -> {
                presentation.reconcile()
                change.ids.forEach { id ->
                    editors.forget(id)
                    views.remove(id)?.let { view ->
                        content.removeCard(view)
                        Disposer.dispose(view)
                        chats.close(id)
                        if (selectionPane === view.sourcePane) hideSelectionButton()
                    }
                    gapRuns.cancel(id)
                }
                refreshTrail()
                syncContinuationControls()
            }
            is CanvasChange.CardChanged -> {
                val view = views[change.card.id] ?: return
                chats.update(change.card)
                val anchorsChanged = view.card.anchor != change.card.anchor || view.card.wholeFile != change.card.wholeFile
                val titleChanged = view.card.title != change.card.title
                view.update(change.card)
                if (anchorsChanged) refreshAnchors()
                if (titleChanged && change.card.id in presentation.trail) refreshTrail()
            }
            else -> return
        }
        if (change !is CanvasChange.CardChanged) refreshAnchors()
        content.revalidate()
        content.repaint()
    }

    private fun addView(
        card: CanvasCard,
        materialize: Boolean = true,
    ): CanvasCardView? {
        if (card.id in views) return null
        val view = CanvasCardView(this, card, materializeSource = materialize)
        views[card.id] = view
        content.add(view)
        return view
    }

    /** Loads the next chunk of deferred cards or pending files (scoped to [branchParentId] when specified). */
    internal fun loadMore(branchParentId: String? = null): Job? {
        if (disposed || !ready || loadMoreJob?.isActive == true) return null
        val launched =
            scope.launch(Dispatchers.EDT, start = CoroutineStart.LAZY) {
                var problem: String? = null
                try {
                    reportingFailure(LOG, "Unable to load more canvas cards of ${file.rootPath}", { reason ->
                        problem =
                            "Could not load more: $reason"
                    }) {
                        problem =
                            loading.loadMore(
                                branchParentId,
                                onCard = { index, count -> showStatus("Loading card $index of $count…") },
                                onFile = { index, count -> showStatus("Opening file $index of $count…") },
                                mount = { mountLoadedCards(it) },
                            )
                    }
                } finally {
                    if (!disposed && loadMoreJob === coroutineContext[Job]) {
                        loadMoreJob = null
                        showStatus(problem.orEmpty())
                        syncContinuationControls()
                        refreshAnchors()
                        content.validate()
                        editors.reconcile()
                        content.revalidate()
                        content.repaint()
                    }
                }
            }
        loadMoreJob = launched
        launched.start()
        syncContinuationControls()
        return launched
    }

    /** Loads [cardId] and its unloaded ancestor chain on demand, and ensures its editor is materialized. */
    internal suspend fun ensureCardLoaded(cardId: String): Boolean =
        withContext(Dispatchers.EDT) {
            // Not gated on [ready]: loadChain waits on the restore lock, so a card opened during a refresh loads after it.
            if (disposed) return@withContext false
            loadMoreJob?.join()
            if (disposed) return@withContext false
            views[cardId]?.let {
                it.materializeSource()
                return@withContext true
            }
            if (model.card(cardId) == null) return@withContext false
            loading.loadChain(
                cardId,
                onStart = { showStatus("Loading ${it.title}…") },
                onCard = { index, count -> showStatus("Loading card $index of $count…") },
                mount = { mountLoadedCards(it, forceMaterializeId = cardId) },
            )
            if (disposed) return@withContext false
            views[cardId]?.materializeSource()
            showStatus("")
            syncContinuationControls()
            refreshAnchors()
            content.validate()
            editors.reconcile()
            content.revalidate()
            content.repaint()
            cardId in views
        }

    private fun mountLoadedCards(
        cards: List<CanvasCard>,
        forceMaterializeId: String? = null,
    ) {
        val added = mutableListOf<CanvasCardView>()
        for (card in cards) {
            val view = addView(card, materialize = card.id == forceMaterializeId || editors.hasRoom)
            if (view != null) {
                content.entering.add(card.id)
                added += view
            }
        }
        restoreCardScrollsFor(added)
    }

    private fun syncContinuationControls() {
        val branches = loading.deferredBranches()
        syncMoreViews(branches)
        updateLoadMoreControl(branches)
    }

    private fun syncMoreViews(branches: List<CanvasDeferredBranch>) {
        val loading = loadMoreJob?.isActive == true
        val desiredIds = branches.mapTo(hashSetOf()) { it.id }
        moreViews.keys.filter { it !in desiredIds }.forEach { id ->
            moreViews.remove(id)?.let { content.remove(it) }
        }
        for (branch in branches) {
            val existing = moreViews[branch.id]
            if (existing != null) {
                existing.update(branch, loadChunk, loading)
            } else {
                val card = CanvasMoreCard(this, branch) { parentId -> loadMore(parentId) }
                card.update(branch, loadChunk, loading)
                card.applyZoom(zoom)
                moreViews[branch.id] = card
                content.add(card)
            }
        }
    }

    private fun updateLoadMoreControl(branches: List<CanvasDeferredBranch>) {
        val remaining = branches.sumOf { it.total }
        if (remaining <= 0) {
            loadMoreButton.isVisible = false
            controls.revalidate()
            controls.repaint()
            revalidate()
            return
        }
        val loaded = (presentation.loadedIds.size - 1).coerceAtLeast(0)
        val total = loaded + remaining
        val loading = loadMoreJob?.isActive == true
        loadMoreButton.text = if (loading) "Loading…" else "Load more ($loaded / $total)"
        loadMoreButton.isEnabled = !loading
        loadMoreButton.toolTipText =
            if (remaining <= loadChunk) {
                "Load the remaining $remaining cards"
            } else {
                "Load the next $loadChunk of $remaining remaining cards"
            }
        loadMoreButton.isVisible = true
        controls.revalidate()
        controls.repaint()
        revalidate()
    }

    /**
     * Scrolls each restored card's code back to where the chain left it: the line its first child card was opened from,
     * or else its first usage site. Cards hang from those lines, and a card's code otherwise reopens at its top.
     */
    private fun restoreCardScrolls() {
        content.validate()
        restoreCardScrollsFor(views.values)
    }

    private fun restoreCardScrollsFor(targets: Collection<CanvasCardView>) {
        // The root file reopens at its top, as when it is first opened.
        for (view in targets) {
            if (view.id == CANVAS_ROOT) continue
            val src = view.source ?: continue
            if (src.text.isEmpty()) continue
            val childOrUsageOffset =
                model.children(view.id).minOfOrNull { it.anchor.startOffset }
                    ?: view.card.usages?.sites?.firstOrNull()?.let {
                        view.sourcePane?.lineStart(it.line)
                            ?: sourceLineOffset(src.text, src.firstLine, it.line)
                    }
            if (childOrUsageOffset != null) {
                // The cards hanging from this one follow the line, so lay them out again once it has moved.
                view.scheduleInitialScroll(childOrUsageOffset) { if (!disposed) content.revalidate() }
                continue
            }
            val targetLine =
                view.card.symbol
                    ?.line
                    ?.takeIf { it > 0 && view.card.wholeFile } ?: continue
            val offset = view.sourcePane?.lineStart(targetLine) ?: sourceLineOffset(src.text, src.firstLine, targetLine) ?: continue
            view.scheduleInitialLine(targetLine, offset) { if (!disposed) content.revalidate() }
        }
    }

    private fun refreshAnchors() {
        views.values.forEach { view -> view.sourcePane?.highlightAnchors(childAnchors(view.id)) }
    }

    /** Follows [link]: a use opens the card of what it names; a symbol's own declared name lists its callers and users. */
    private fun openLink(
        pane: CanvasSourcePane,
        link: CanvasLink,
        event: MouseEvent,
    ) {
        if (link.definition) return findLinkUsages(pane, link, event)
        val targets = link.targets.mapNotNull(controller::node)
        when {
            targets.isEmpty() -> showStatus("This link leads nowhere the graph knows.")
            targets.size == 1 -> opener.openSymbol(pane.owner, link, targets.single().id)
            else ->
                JBPopupFactory
                    .getInstance()
                    .createPopupChooserBuilder(targets)
                    .setTitle("Open Card")
                    .setRenderer(labelListCellRenderer { node: CallGraphNode -> canvasTargetLabel(node, controller::relative) })
                    .setItemChosenCallback { node -> opener.openSymbol(pane.owner, link, node.id) }
                    .createPopup()
                    .show(RelativePoint(event))
        }
    }

    /** Opens cards from links, usages, searches and attached files. */
    internal val opener =
        CanvasCardOpener(
            scope,
            controller,
            object : CanvasCardStage {
                override val closed: Boolean get() = disposed
                override val revealed: String? get() = this@CanvasSessionPanel.revealed

                override fun mounted(cardId: String) = cardId in views

                override suspend fun ensureLoaded(cardId: String) = ensureCardLoaded(cardId)

                override fun layOut() = content.validate()

                override fun reveal(
                    cardId: String,
                    glide: Boolean,
                ) = this@CanvasSessionPanel.reveal(cardId, glide)

                override fun revealLine(
                    cardId: String,
                    line: Int,
                ) = this@CanvasSessionPanel.revealLine(cardId, line)

                override fun scrollSource(
                    cardId: String,
                    line: Int,
                ) {
                    views[cardId]?.sourcePane?.scrollToLine(line)
                }

                override fun status(text: String) = showStatus(text)
            },
        )

    override val chats = CanvasCardChats(model, ::newChat)

    /** The cards' chats act on the canvas like the reader: each card they open or show is revealed. */
    val actions: CanvasActions =
        object : CanvasActions {
            override val session: CanvasSession get() = model.session

            override fun source(cardId: String): CanvasSource? = controller.source(cardId)

            override suspend fun loadSource(cardId: String): CanvasSource? {
                withContext(Dispatchers.EDT) {
                    if (!disposed && ready && cardId !in presentation.loadedIds && model.card(cardId) != null) ensureCardLoaded(cardId)
                }
                return controller.source(cardId)
            }

            override fun target(id: Int): CanvasTarget? = controller.target(id)

            override suspend fun declarations(
                path: String,
                name: String,
            ): List<CanvasTarget> = controller.declarations(projectFile(path), name).mapNotNull { controller.target(it.id) }

            override suspend fun findUsages(target: Int): CanvasUsageSearch = controller.findUsages(target)

            override suspend fun openSymbol(
                parentId: String,
                start: Int,
                end: Int,
                target: Int,
            ) = revealing { controller.openSymbol(parentId, start, end, target, CardOpenedBy.LLM) }

            override suspend fun openSelection(
                parentId: String,
                start: Int,
                end: Int,
            ) = revealing {
                withContext(Dispatchers.EDT) { controller.openSelection(parentId, start, end, CardOpenedBy.LLM) }
                    ?: throw ToolInputException("The selected text is blank.")
            }

            override suspend fun openFile(
                parentId: String,
                start: Int,
                end: Int,
                path: String,
            ) = revealing { controller.openOrAttachFile(parentId, start, end, projectFile(path), CardOpenedBy.LLM) }

            override suspend fun show(cardId: String) =
                withContext(Dispatchers.EDT) {
                    checkReady()
                    ensureCardLoaded(cardId)
                    content.validate()
                    reveal(cardId)
                }

            override suspend fun focus(
                cardId: String,
                line: Int?,
            ) = withContext(Dispatchers.EDT) {
                checkReady()
                ensureCardLoaded(cardId)
                content.validate()
                if (line == null) reveal(cardId) else revealLine(cardId, line - 1)
            }

            override suspend fun askCard(
                cardId: String,
                request: String,
            ): String {
                val title =
                    withContext(Dispatchers.EDT) {
                        checkReady()
                        ensureCardLoaded(cardId)
                        if (CardSection.CHAT in (model.card(cardId)?.folded ?: emptySet())) {
                            model.setFolded(cardId, CardSection.CHAT, false)
                        }
                        content.validate()
                        reveal(cardId)
                        views[cardId]?.card?.title ?: throw ToolInputException("That card is not shown; try again shortly.")
                    }
                // The assistant's transcript shows the request running until the card's chat answers.
                val waiting =
                    withContext(Dispatchers.EDT) {
                        "ask_card_chat · waiting for the chat of $title".also { assistantView?.activity = it }
                    }
                try {
                    return chats.ask(cardId, request)
                } finally {
                    withContext(NonCancellable + Dispatchers.EDT) {
                        assistantView?.takeIf { it.activity == waiting }?.activity = null
                    }
                }
            }

            override val graph: CanvasGraph get() = controller.graph

            private suspend fun revealing(open: suspend () -> CanvasCard): CanvasCard {
                withContext(Dispatchers.EDT) { checkReady() }
                val card = open()
                withContext(Dispatchers.EDT) {
                    if (!disposed) {
                        if (card.id !in views) ensureCardLoaded(card.id)
                        content.validate()
                        reveal(card.id)
                    }
                }
                return card
            }

            private fun checkReady() {
                if (disposed || !ready) throw ToolInputException("The canvas is still loading; answer without changing it.")
            }

            private suspend fun projectFile(path: String): VirtualFile =
                readAction { ProjectSandbox(project).resolve(path) }
                    .also { if (it.isDirectory) throw ToolInputException("'$path' is a directory; name a file.") }
        }

    private fun newChat(
        cardId: String,
        restored: List<ChatMessage>,
    ) = ChatSession(
        project,
        scope,
        backendFactory = ChatBackendFactory { services.chatBackend(actions, cardId) },
        welcome = model.card(cardId)?.let(::canvasWelcome),
        restored = restored,
    )

    override fun openSideBySide(cardId: String) {
        val chain = model.session.chain(cardId)
        val locations =
            canvasSourceChain(model.session, cardId).mapIndexed { index, location ->
                val source = chain.getOrNull(index)?.let { controller.source(it.id) }
                location.copy(file = source?.file?.takeIf { it.isValid } ?: controller.findFile(location.path))
            }
        openSourceChain(project, locations, model.card(cardId)?.title ?: model.session.title)
    }

    private fun sideBySideAction(cardId: String) =
        popupAction("Side by side", "Open the chain from the root file to this card in a new tab") { openSideBySide(cardId) }

    override fun openCardContext(
        cardId: String,
        anchor: JComponent,
    ) {
        val card = model.card(cardId)
        val line = card?.takeIf { !it.wholeFile && !it.isDirectoryRoot }?.let { it.firstLine + 1 }
        showCanvasContext(cardId, anchor, RelativePoint.getCenterOf(anchor), line = line)
    }

    override fun openFileContext(
        cardId: String,
        owner: JComponent,
        at: RelativePoint,
        file: VirtualFile?,
        line: Int?,
    ) = showCanvasContext(cardId, owner, at, file, line?.plus(1))

    private fun showCanvasContext(
        cardId: String,
        owner: JComponent,
        at: RelativePoint,
        file: VirtualFile? = null,
        line: Int? = null,
        defaultToWalk: Boolean = false,
    ) {
        if (!ready || disposed) return
        val session = model.session
        val initialFile =
            file?.takeIf { it.isValid }
                ?: controller.source(cardId)?.file?.takeIf { it.isValid }
                ?: if (cardId == CANVAS_ROOT) controller.rootFile.takeIf { it.isValid } else null
        prepareContextPicker(project, owner, at) {
            val resolvedFile =
                initialFile
                    ?: session
                        .card(cardId)
                        ?.filePath
                        ?.takeIf { it.isNotBlank() }
                        ?.let { controller.findFile(it) }
                        ?.takeIf { it.isValid }
            val filePick = resolvedFile?.let { canvasFilePick(project, it, line) }
            canvasContextPick(session, cardId, filePick, defaultToWalk) { path -> controller.findFile(path)?.path }
        }
    }

    override fun expandToFile(cardId: String) {
        scope.launch(Dispatchers.EDT) {
            showStatus("Opening full file…")
            reportingFailure(LOG, "Unable to expand canvas card to file", { reason -> showStatus("Could not expand to file: $reason") }) {
                controller.expandToFile(cardId)
                hideSelectionButton()
                showStatus("")
                content.validate()
                reveal(cardId)
            }
        }
    }

    internal fun openSelection(pane: CanvasSourcePane) {
        val range = pane.selection() ?: return
        hideSelectionButton()
        val card = controller.openSelection(pane.owner, range.first, range.last + 1) ?: return
        pane.clearSelection()
        opener.show(card.id)
    }

    private fun showSelectionButton(pane: CanvasSourcePane) {
        val end = pane.selectionEnd()
        if (end == null) {
            if (selectionPane === pane) hideSelectionButton()
            return
        }
        selectionPane = pane
        val at = SwingUtilities.convertPoint(pane, end, content)
        val size = selectionButton.preferredSize
        selectionButton.setBounds(at.x + JBUI.scale(4), at.y + JBUI.scale(2), size.width, size.height)
        selectionButton.isVisible = true
        content.setComponentZOrder(selectionButton, 0)
        content.repaint()
    }

    private fun hideSelectionButton() {
        selectionPane = null
        selectionButton.isVisible = false
        content.repaint()
        editors.scheduleHiddenHibernate()
    }

    private fun showContextMenu(
        pane: CanvasSourcePane,
        event: MouseEvent,
        line: Int,
        link: CanvasLink? = null,
    ) {
        val selected = pane.selection()
        val cardView = pane.owner?.let(views::get)
        val linkTargets = link?.targets?.filter(controller::canFindUsages).orEmpty()
        val group =
            DefaultActionGroup().apply {
                val cardId = pane.owner
                if (pane.source.file != null || canvasSessionScopes(model.session, cardId).isNotEmpty()) {
                    add(
                        popupAction(InsightBundle.message("canvas.context.open")) {
                            showCanvasContext(
                                cardId,
                                pane,
                                RelativePoint(event),
                                file = pane.source.file,
                                line = line + 1,
                            )
                        },
                    )
                }
                if (pane.source.file == null && model.card(pane.owner)?.isDirectoryRoot != true) {
                    add(
                        popupAction("Go to source") {
                            navigate(pane.source, pane.source.path, line)
                        },
                    )
                }
                if (pane.owner != CANVAS_ROOT) add(sideBySideAction(pane.owner))
                if (link != null && linkTargets.isNotEmpty()) {
                    add(popupAction("Find usages") { findLinkUsages(pane, link, event) })
                } else if (cardView?.canFindUsages == true) {
                    add(popupAction("Find usages") { cardView.showUsages() })
                }
                if (selected != null) {
                    add(
                        popupAction(InsightBundle.message("canvas.selection.search")) {
                            val doc = pane.editor.document
                            val first = pane.source.firstLine
                            val lines = (first + doc.getLineNumber(selected.first))..(first + doc.getLineNumber(selected.last))
                            searchSelection(
                                cardId,
                                pane.source.text.substring(selected.first, selected.last + 1),
                                RelativePoint(event),
                                pane.source,
                                selected,
                                lines,
                            )
                        },
                    )
                }
                add(popupAction("Open card for selection", enabled = selected != null) { openSelection(pane) })
                add(
                    popupAction("Copy", enabled = selected != null) {
                        pane.editor.selectionModel.selectedText
                            ?.let { CopyPasteManager.getInstance().setContents(StringSelection(it)) }
                    },
                )
            }
        showActionPopup(CONTEXT_MENU_PLACE, group, event.component, event.x, event.y)
    }

    override fun searchDiffSelection(
        cardId: String,
        text: String,
        at: RelativePoint,
    ) = searchSelection(cardId, text, at)

    private fun searchSelection(
        cardId: String,
        text: String,
        at: RelativePoint,
        source: CanvasSource? = null,
        range: IntRange? = null,
        lines: IntRange? = null,
    ) {
        selectionSearch?.cancel()
        selectionSearch =
            scope.launch(Dispatchers.EDT) {
                try {
                    val sandbox = ProjectSandbox(project)
                    val matches =
                        withBackgroundProgress(project, InsightBundle.message("canvas.selection.search.progress")) {
                            findCanvasSelectionMatches(sandbox, text, source?.file, lines)
                        }
                    if (!ready || model.card(cardId) == null || !at.component.isShowing) return@launch
                    if (matches.isEmpty()) {
                        showStatus(InsightBundle.message("canvas.selection.search.empty"))
                        return@launch
                    }
                    showStatus("")
                    val popup =
                        JBPopupFactory
                            .getInstance()
                            .createPopupChooserBuilder(matches)
                            .setTitle(InsightBundle.message("canvas.selection.search.title"))
                            .setNamerForFiltering { it.path }
                            .setRenderer(
                                labelListCellRenderer { match: CanvasSearchMatch ->
                                    match.line?.let { "${match.path}:${it + 1}  ·  ${match.preview}" } ?: match.path
                                },
                            ).setItemChosenCallback { match ->
                                if (!ready || model.card(cardId) == null) return@setItemChosenCallback
                                if (!match.file.isValid) {
                                    showStatus(InsightBundle.message("canvas.selection.search.missing", match.path))
                                    return@setItemChosenCallback
                                }
                                opener.openSearchMatch(cardId, match, text, source, range)
                            }.createPopup()
                    Disposer.register(this@CanvasSessionPanel, popup)
                    popup.show(at)
                } catch (e: Exception) {
                    if (e is CancellationException || e is ControlFlowException) throw e
                    LOG.warn("Unable to search for canvas selection", e)
                    showStatus(InsightBundle.message("canvas.selection.search.failed"))
                }
            }
    }

    private fun findLinkUsages(
        pane: CanvasSourcePane,
        link: CanvasLink,
        event: MouseEvent,
    ) {
        val targets = link.targets.filter(controller::canFindUsages).mapNotNull(controller::node)
        when {
            targets.isEmpty() -> showStatus("Cannot search usages for this symbol.")
            targets.size == 1 -> searchLinkUsages(pane, link, targets.single().id, event)
            else ->
                JBPopupFactory
                    .getInstance()
                    .createPopupChooserBuilder(targets)
                    .setTitle("Find Usages Of")
                    .setRenderer(labelListCellRenderer { node: CallGraphNode -> canvasTargetLabel(node, controller::relative) })
                    .setItemChosenCallback { node -> searchLinkUsages(pane, link, node.id, event) }
                    .createPopup()
                    .show(RelativePoint(event))
        }
    }

    internal fun searchLinkUsages(
        pane: CanvasSourcePane,
        link: CanvasLink,
        target: Int,
        event: MouseEvent,
    ): Job =
        scope.launch(Dispatchers.EDT) {
            val name = controller.node(target)?.name ?: "symbol"
            reportingFailure(LOG, "Unable to find usages of $name", { reason -> showStatus("Could not find usages of $name: $reason") }) {
                val found = controller.findUsages(target)
                showStatus(if (found.usages.isEmpty()) "No project usages found for $name." else "")
                if (found.usages.isEmpty()) return@launch
                val files = canvasUsageFiles(found.usages)
                val choices =
                    listOfNotNull(usagesOpenAllText(files)?.let { UsageChoice.All(it) }) + files.map { UsageChoice.File(it) }
                JBPopupFactory
                    .getInstance()
                    .createPopupChooserBuilder(choices)
                    .setTitle("Usages of ${found.targetName}")
                    .setRenderer(
                        labelListCellRenderer { choice: UsageChoice ->
                            when (choice) {
                                is UsageChoice.All -> choice.label
                                is UsageChoice.File -> choice.file.let { "${it.fileName} (${it.usages.size}) · ${usageFileDetail(it)}" }
                            }
                        },
                    ).setItemChosenCallback { choice ->
                        when (choice) {
                            is UsageChoice.All -> opener.openUsageFiles(pane.owner, link.range, files, found.targetName)
                            is UsageChoice.File -> opener.openUsageFiles(pane.owner, link.range, listOf(choice.file), found.targetName)
                        }
                    }.createPopup()
                    .show(RelativePoint(event))
            }
        }

    /** A row of the usages popup: one file, or every file at once. */
    private sealed interface UsageChoice {
        data class All(
            val label: String,
        ) : UsageChoice

        data class File(
            val file: CanvasUsageFile,
        ) : UsageChoice
    }

    override fun openUsageFile(
        cardId: String,
        file: CanvasUsageFile,
        targetName: String,
    ) {
        opener.openUsageFiles(cardId, controller.usageAnchor(cardId), listOf(file), targetName)
    }

    override fun openUsageFiles(
        cardId: String,
        files: List<CanvasUsageFile>,
        targetName: String,
    ) {
        opener.openUsageFiles(cardId, controller.usageAnchor(cardId), files, targetName)
    }

    override fun navigate(
        source: CanvasSource?,
        path: String,
        line: Int,
    ) {
        val target = source?.file?.takeIf { it.isValid } ?: controller.findFile(path)
        if (target == null) {
            showStatus("Cannot find $path.")
            return
        }
        if (target.fileType.isBinary) {
            target.openInEditor(project)
        } else {
            OpenFileDescriptor(project, target, maxOf(line, 0), 0).navigate(true)
        }
    }

    override fun textNavigator(cardId: String): LinkedTextNavigator = opener.textNavigator(cardId)

    override fun attachFile(cardId: String) {
        val descriptor =
            FileChooserDescriptor(true, false, true, true, false, true).apply {
                title = "Attach Files to ${model.card(cardId)?.title ?: file.source.name}"
                description = "Link documents, screenshots or other files to this card"
            }
        FileChooser.chooseFiles(descriptor, project, null) { files -> opener.attachFiles(cardId, files) }
    }

    override fun close(cardId: String) {
        val card = model.card(cardId) ?: return
        val parent = card.parentId ?: return
        model.remove(cardId)
        moveTo(parent, focus = false)
    }

    override fun cardResized() {
        if (!ready) return
        content.revalidate()
        content.repaint()
        editors.scheduleHiddenHibernate()
    }

    override fun showPausedSource(cardId: String) {
        val view = views[cardId]?.takeIf { it.hibernated } ?: return
        keepFocusWithin(content) { editors.show(view) }
    }

    private fun setCardFocus(
        focused: Boolean,
        cardId: String? = null,
    ) {
        val previous = focusedId
        presentation.focus(cardId?.takeIf { focused && it in views })
        if (previous == focusedId) return
        previous?.let { views[it]?.focused = false }
        focusedId?.let {
            views[it]?.let { view ->
                view.materializeSource()
                view.focused = true
            }
        }
        val cards = model.cards
        val idx = cards.indexOfFirst { it.id == focusedId }
        content.accessibleContext.accessibleDescription =
            itemAnnouncement("Canvas", cards.getOrNull(idx)?.title, idx, cards.size)
        updateViewState()
        content.repaint()
    }

    private fun clearReveal() {
        unreveal.stop()
        revealed?.let { views[it]?.highlighted = false }
        if (revealed != null) {
            presentation.reveal(null)
            content.repaint()
        }
    }

    private fun exitCardFocus(
        focusCanvas: Boolean = true,
        clearSelection: Boolean = false,
    ) {
        setCardFocus(false)
        clearReveal()
        if (clearSelection) {
            selectionPane?.clearSelection()
            hideSelectionButton()
        }
        if (focusCanvas) content.requestFocusInWindow()
    }

    override fun focusCanvas() {
        content.requestFocusInWindow()
    }

    private fun focusedNavigationEditor(): EditorEx? = if (!cardFocused) null else focusedId?.let(views::get)?.navigationEditor

    private fun typing(): Boolean {
        val owner = KeyboardFocusManager.getCurrentKeyboardFocusManager().focusOwner
        return owner is JTextComponent && owner.isEditable && SwingUtilities.isDescendingFrom(owner, content)
    }

    override fun revealLine(
        cardId: String,
        line: Int,
    ) {
        viewport.stopScrolling()
        val view = views[cardId] ?: return
        view.materializeSource()
        setCardFocus(true, cardId)
        select(cardId)
        if (!typing()) content.requestFocusInWindow()
        if (CardSection.SOURCE in view.card.folded) model.setFolded(cardId, CardSection.SOURCE, false)
        view.showSource()
        content.validate()
        val pane = view.sourcePane ?: return
        val y = pane.scrollToLine(line) ?: return showStatus("Line ${line + 1} is not in the shown text of ${view.card.title}.")
        // A card opened just now may still be gliding into place, so aim at where it settles.
        val inCard = SwingUtilities.convertPoint(pane, 0, y, view)
        val card = content.destination(cardId) ?: CanvasPlacement(view.x, view.y)
        val shown = viewport.viewRect
        val height = zoomScaled(96, zoom).coerceAtMost(shown.height)
        val padding = zoomScaled(16, zoom)
        viewport.bringIntoView(
            Rectangle(card.x - padding, card.y + inCard.y - height / 2, minOf(view.width + padding * 2, shown.width), height),
        )
    }

    /** Emphasises card [cardId] for a moment and scrolls it into view; null clears the emphasis. */
    private fun reveal(
        cardId: String?,
        glide: Boolean = true,
    ) {
        if (cardId == null) {
            clearReveal()
            return
        }
        revealed?.let { views[it]?.highlighted = false }
        val view = views[cardId] ?: return
        presentation.reveal(cardId)
        view.materializeSource()
        view.highlighted = true
        select(cardId)
        setCardFocus(true, cardId)
        if (!typing()) content.requestFocusInWindow()
        if (glide) {
            content.validate()
            val shown = viewport.viewRect
            val at = content.destination(cardId) ?: CanvasPlacement(view.x, view.y)
            val padding = zoomScaled(16, zoom)
            viewport.bringIntoView(
                Rectangle(
                    at.x - padding,
                    at.y - padding,
                    minOf(view.width + padding * 2, shown.width),
                    minOf(view.height, shown.height),
                ),
            )
        }
        unreveal.restart()
    }

    /**
     * Moves the canvas to card [cardId] for the reader who followed a mention of it: loads it if need be, zooms in to at
     * least 100% (never out, see [canvasCardFocusZoom]) and centres it, focusing and emphasising it as [moveTo] does.
     */
    private suspend fun showCard(cardId: String) {
        if (!ensureCardLoaded(cardId) || disposed) return
        withContext(Dispatchers.EDT) {
            if (disposed || !ready) return@withContext
            val target = canvasCardFocusZoom(zoom)
            if (target != zoom) viewport.zoomTo(target)
            content.validate()
            moveTo(cardId)
        }
    }

    private fun openCardSearch() {
        if (!ready || disposed) return
        showCardSearch(findCard, model.cards.filter { it.kind != CardKind.ROOT }.map(::canvasCardCandidate)) { id ->
            if (id in views) {
                moveTo(id)
            } else {
                scope.launch(Dispatchers.EDT) {
                    if (ensureCardLoaded(id) && !disposed) moveTo(id)
                }
            }
        }
    }

    /**
     * Centres the canvas on card [cardId] (its top, if taller than the view). With [focus], also focuses the card and
     * emphasises it for a moment; the root card, always in its place, is focused without emphasis.
     */
    private fun moveTo(
        cardId: String,
        focus: Boolean = true,
    ) {
        val view = views[cardId] ?: return
        view.materializeSource()
        if (focus) setCardFocus(true, cardId)
        content.validate()
        val at = content.destination(cardId) ?: CanvasPlacement(view.x, view.y)
        val destination = viewport.centred(Rectangle(at.x, at.y, view.width, view.height))
        if (focus) {
            if (cardId != CANVAS_ROOT) reveal(cardId, glide = false) else clearReveal()
        }
        viewport.glideTo(destination.x, destination.y)
        if (focus && !typing()) content.requestFocusInWindow()
    }

    /** Makes [cardId] the card the trail leads to. */
    private fun select(cardId: String) {
        if (presentation.select(cardId)) refreshTrail()
        updateViewState()
    }

    /** Shows the trail from the root file to the selected card. */
    private fun refreshTrail() {
        breadcrumbs.removeAll()
        val steps = presentation.trail.mapNotNull { id -> model.card(id)?.let { id to it.title } }
        steps.forEachIndexed { index, (id, title) ->
            if (index > 0) breadcrumbs.add(JLabel("›").apply { foreground = UIUtil.getContextHelpForeground() })
            breadcrumbs.add(
                ActionLink(title) { moveTo(id) }.apply {
                    name = "canvas-crumb"
                    keyboardReachable()
                    toolTipText =
                        if (id ==
                            CANVAS_ROOT
                        ) {
                            "Move to ${file.rootPath}"
                        } else {
                            this@CanvasSessionPanel.model.card(id)?.let { "Move to ${describe(it)}" }
                        }
                    if (index == steps.lastIndex) font = font.deriveFont(Font.BOLD)
                },
            )
        }
        steps.lastOrNull()?.let { (id, _) ->
            val hasFile =
                controller.source(id)?.file?.isValid == true ||
                    (id == CANVAS_ROOT && controller.rootFile.isValid) ||
                    model.card(id)?.filePath?.isNotBlank() == true
            if (hasFile || canvasSessionScopes(model.session, id).isNotEmpty()) {
                breadcrumbs.add(
                    JButton(InsightBundle.message("canvas.context.open")).apply {
                        name = "canvas-open-context"
                        keyboardReachable()
                        addActionListener { showCanvasContext(id, this, RelativePoint.getSouthWestOf(this), defaultToWalk = true) }
                    },
                )
            }
        }
        trailBar.isVisible = ready
        breadcrumbs.revalidate()
        revalidate()
        repaint()
    }

    override fun summarizingGaps(cardId: String): Boolean = gapRuns.running(cardId)

    override fun summarizeGaps(cardId: String) {
        if (!disposed) gapRuns.start(cardId)
    }

    /**
     * Arrows, pages, Space and Home/End scroll a focused card's code on its scrollable axes, and the canvas otherwise.
     * Escape or empty space returns to canvas navigation; Tab moves between cards in opening order.
     */
    private fun installKeys() {
        fun acceptsFocus(): Boolean {
            val owner = KeyboardFocusManager.getCurrentKeyboardFocusManager().focusOwner
            return owner != null && (owner === content || SwingUtilities.isDescendingFrom(owner, content)) && !typing()
        }

        fun ownerCard(): Pair<Boolean, String?>? {
            val owner = KeyboardFocusManager.getCurrentKeyboardFocusManager().focusOwner ?: return null
            if (owner is JTextComponent && owner.isEditable) return null
            val ancestors = generateSequence(owner) { it.parent }.toList()
            if (ancestors.none { it is CanvasSourcePane || it is CanvasDiffPane }) return null
            return true to ancestors.filterIsInstance<CanvasCardView>().firstOrNull()?.id
        }

        fun focusInViewer(): Boolean = ownerCard() != null

        fun bind(
            name: String,
            strokes: List<String>,
            enabled: () -> Boolean = { true },
            action: () -> Unit,
        ) {
            val keyStrokes = strokes.map { requireNotNull(KeyStroke.getKeyStroke(it)) { "Invalid keystroke: $it" } }
            keyStrokes.forEach { content.getInputMap(JComponent.WHEN_FOCUSED).put(it, name) }
            val shortcuts = keyStrokes.filter { it.keyCode != 0 }.map { KeyboardShortcut(it, null) }
            if (shortcuts.isNotEmpty()) {
                object : DumbAwareAction() {
                    override fun actionPerformed(e: AnActionEvent) {
                        if (ready && !disposed && acceptsFocus() && enabled()) action()
                    }

                    override fun update(e: AnActionEvent) {
                        e.presentation.isEnabled = ready && !disposed && acceptsFocus() && enabled()
                    }

                    override fun getActionUpdateThread() = ActionUpdateThread.EDT
                }.registerCustomShortcutSet(CustomShortcutSet(*shortcuts.toTypedArray()), content)
            }
            content.actionMap.put(
                name,
                object : AbstractAction(name) {
                    override fun actionPerformed(e: ActionEvent?) {
                        if (ready && !disposed && enabled()) action()
                    }

                    override fun isEnabled() = ready && !disposed && enabled()
                },
            )
        }
        val step = { zoomScaled(KEY_SCROLL_STEP, zoom) }

        fun page(vertical: Boolean) = maxOf(viewport.viewRect.let { if (vertical) it.height else it.width } - step(), step())

        fun scrollBy(
            dx: Int,
            dy: Int,
            page: Boolean = false,
            edge: Boolean = false,
        ) {
            if (!cardFocused) ownerCard()?.let { (_, id) -> setCardFocus(true, id) }
            val rest = focusedNavigationEditor()?.let { scrollCanvasViewer(it, dx, dy, page, edge) } ?: Point(dx, dy)
            if (rest.x == 0 && rest.y == 0) return
            viewport.scrollBy(rest.x, rest.y, edge)
        }
        bind("up", listOf("UP", "KP_UP")) { scrollBy(0, -step()) }
        bind("down", listOf("DOWN", "KP_DOWN")) { scrollBy(0, step()) }
        bind("left", listOf("LEFT", "KP_LEFT", "shift LEFT", "shift KP_LEFT", "shift UP", "shift KP_UP")) { scrollBy(-step(), 0) }
        bind("right", listOf("RIGHT", "KP_RIGHT", "shift RIGHT", "shift KP_RIGHT", "shift DOWN", "shift KP_DOWN")) { scrollBy(step(), 0) }
        bind("page-up", listOf("PAGE_UP", "shift SPACE")) { scrollBy(0, -page(true), page = true) }
        bind("page-down", listOf("PAGE_DOWN", "SPACE")) { scrollBy(0, page(true), page = true) }
        bind("page-left", listOf("shift PAGE_UP")) { scrollBy(-page(false), 0, page = true) }
        bind("page-right", listOf("shift PAGE_DOWN")) { scrollBy(page(false), 0, page = true) }
        bind("top", listOf("HOME")) { scrollBy(0, -Int.MAX_VALUE / 2, edge = true) }
        bind("bottom", listOf("END")) { scrollBy(0, Int.MAX_VALUE / 2, edge = true) }
        bind("start", listOf("ctrl HOME", "meta HOME")) { scrollBy(-Int.MAX_VALUE / 2, -Int.MAX_VALUE / 2, edge = true) }
        bind("end", listOf("ctrl END", "meta END")) { scrollBy(Int.MAX_VALUE / 2, Int.MAX_VALUE / 2, edge = true) }
        bind("escape", listOf("ESCAPE"), { cardFocused || revealed != null || selectionPane != null || focusInViewer() }) {
            exitCardFocus(focusCanvas = true, clearSelection = true)
        }
        // Typed keys follow the keyboard layout, and the numeric keypad types the same characters.
        bind(
            "zoom-in",
            listOf(
                "typed +",
                "typed =",
                "ctrl EQUALS",
                "meta EQUALS",
                "ctrl shift EQUALS",
                "meta shift EQUALS",
                "ctrl PLUS",
                "meta PLUS",
                "ctrl ADD",
                "meta ADD",
            ),
        ) { viewport.zoomStep(ZOOM_STEP) }
        bind(
            "zoom-out",
            listOf("typed -", "ctrl MINUS", "meta MINUS", "ctrl SUBTRACT", "meta SUBTRACT"),
        ) { viewport.zoomStep(1 / ZOOM_STEP) }
        bind("zoom-reset", listOf("typed 0", "ctrl 0", "meta 0", "ctrl NUMPAD0", "meta NUMPAD0")) { viewport.glideZoom(1.0) }
        bind("next-card", listOf("TAB")) { stepCard(forward = true) }
        bind("previous-card", listOf("shift TAB")) { stepCard(forward = false) }
    }

    /** Moves to the card after (or before) the current one in opening order, wrapping around through the root file. */
    internal fun stepCard(forward: Boolean) {
        val next = presentation.step(forward) ?: return
        if (next == CANVAS_ROOT) select(CANVAS_ROOT)
        moveTo(next)
        content.requestFocusInWindow()
    }

    private fun foldAll() = presentation.foldAll()

    private fun showSessions(button: JComponent) {
        val store = services.store
        scope.launch(Dispatchers.EDT) {
            val entries = store?.let { withContext(Dispatchers.IO) { it.list(file.rootPath) } }.orEmpty()
            val group =
                DefaultActionGroup().apply {
                    add(
                        popupAction("New session for this $rootKind") {
                            onSwitch(CanvasSession.new(file.rootPath, file.source.name, directory = directory))
                        },
                    )
                    val others = entries.filter { it.id != model.session.id }
                    if (others.isNotEmpty()) {
                        addSeparator()
                        others.forEach { entry -> add(popupAction(canvasSessionLabel(entry)) { switchTo(entry.id) }) }
                    }
                    addSeparator()
                    add(popupAction("Delete current session…", enabled = store != null) { deleteCurrent() })
                }
            showActionPopup(SESSIONS_MENU_PLACE, group, button, 0, button.height)
        }
    }

    private fun switchTo(id: String) {
        val store = services.store ?: return
        scope.launch(Dispatchers.EDT) {
            val next = withContext(Dispatchers.IO) { store.load(id) }
            if (next == null) showStatus("Could not load that session. See the IDE log.") else onSwitch(next)
        }
    }

    private fun deleteCurrent() {
        if (services.store == null) return
        val session = model.session
        val opened = session.cards.count { it.kind != CardKind.ROOT }
        val cards =
            if (opened ==
                1
            ) {
                InsightBundle.message("dialog.canvas.cards.one")
            } else {
                InsightBundle.message("dialog.canvas.cards.many", opened.toString())
            }
        val confirmed =
            MessageDialogBuilder
                .yesNo(
                    InsightBundle.message("dialog.canvas.delete.title"),
                    InsightBundle.message("dialog.canvas.delete.message", session.title, cards),
                ).ask(project)
        if (!confirmed) return
        scope.launch(Dispatchers.EDT) {
            deleteCanvasSession(project, session.id).failureMessage?.let(::showStatus)
        }
    }

    /** Called on the EDT before any saves are drained and the file is removed. */
    internal fun beginDiscard() {
        persist = false
        viewSave.stop()
    }

    internal fun flushForDiscard() {
        autosave?.flush()
    }

    internal fun cancelDiscard() {
        if (disposed) return
        persist = true
        requestSave()
    }

    private fun showStatus(text: String) {
        status.text = text
        status.isVisible = text.isNotBlank()
        controls.revalidate()
        controls.repaint()
        revalidate()
    }

    private fun showMessage(
        text: String?,
        retry: Boolean = false,
    ) {
        content.message =
            text?.let {
                JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(8), 0))
                    .apply {
                        isOpaque = false
                        add(zoomFont(JLabel(it)))
                        if (retry) add(zoomFont(ActionLink("Retry") { load() }))
                    }
            }
        content.revalidate()
        content.repaint()
    }

    internal fun revealInitialLine(line: Int) {
        val target = line.coerceAtLeast(0)
        file.initialLine = null
        if (ready) {
            pendingInitialLine = null
            revealLine(CANVAS_ROOT, target)
        } else {
            pendingInitialLine = target
        }
    }

    private fun restoreView(
        view: CanvasView,
        initialLine: Int? = null,
    ) {
        viewport.zoomTo(view.zoom)
        content.validate()
        if (initialLine != null) revealLine(CANVAS_ROOT, initialLine)
        SwingUtilities.invokeLater {
            if (disposed) return@invokeLater
            viewport.scrollToPosition(view.x.toLong(), view.y.toLong())
            content.validate()
            editors.reconcile()
            if (initialLine != null) revealLine(CANVAS_ROOT, initialLine)
        }
    }

    private fun saveView() {
        if (!ready || disposed || !persist) return
        // Relative to the origin, which is not saved: a resumed session grows the canvas again as needed.
        val position = viewport.position
        model.setView(CanvasView(zoom, position.x, position.y))
    }

    private fun wheel(e: MouseWheelEvent) {
        e.consume()
        if (e.isControlDown || e.isMetaDown) {
            viewport.wheelZoom(e)
            return
        }
        val editor = focusedNavigationEditor()
        val horizontal = e.isShiftDown
        if (editor != null && canScrollCanvasViewer(editor, horizontal)) {
            val delta = canvasWheelDelta(e.preciseWheelRotation, editor.lineHeight, WHEEL_ROWS)
            if (delta != 0) scrollCanvasViewer(editor, if (horizontal) delta else 0, if (horizontal) 0 else delta)
            return
        }
        viewport.wheelScroll(e)
    }

    override fun <T : JComponent> zoomFont(
        component: T,
        base: Font,
    ): T = viewport.zoomFont(component, base)

    private fun zoomed() {
        zoomLevel.text = canvasZoomLabel(zoom)
        if (ready) editors.reconcileSoon()
    }

    /** Whether [component] shows its own context menu at [contentPoint], so the card menu stays out: text fields, and linked text over a link or selection. */
    private fun ownsContextMenu(
        component: Component,
        contentPoint: Point,
    ): Boolean =
        when (component) {
            is LinkedTextPane -> component.hasContextMenu(SwingUtilities.convertPoint(content, contentPoint, component))
            is JTextComponent -> true
            else -> false
        }

    private fun drag(e: MouseEvent) {
        if (e.id == MouseEvent.MOUSE_PRESSED) viewport.stopGlides()
        if (!SwingUtilities.isDescendingFrom(e.component, content)) return
        val target = if (e.component === content) SwingUtilities.getDeepestComponentAt(content, e.x, e.y) ?: content else e.component
        val ancestors = generateSequence(target) { it.parent }.toList()
        val card = ancestors.filterIsInstance<CanvasCardView>().firstOrNull()
        if (e.isPopupTrigger) {
            val point = SwingUtilities.convertPoint(e.component, e.point, content)
            val underPointer = SwingUtilities.getDeepestComponentAt(content, point.x, point.y) ?: e.component
            val popupAncestors = generateSequence(underPointer) { it.parent }.toList()
            val popupCard = popupAncestors.filterIsInstance<CanvasCardView>().firstOrNull()
            val actions = popupCard?.menuActions()
            val keepsOwnMenu = popupAncestors.any { it is CanvasSourcePane || it is CanvasDiffPane || ownsContextMenu(it, point) }
            if (actions != null && !keepsOwnMenu) {
                pan.end()
                setCardFocus(true, popupCard.id)
                if (popupCard.id != CANVAS_ROOT) select(popupCard.id)
                canvasActionMenu(actions).show(e.component, e.x, e.y)
                return
            }
        }
        if (e.id == MouseEvent.MOUSE_PRESSED && target === selectionButton) return
        if (e.id == MouseEvent.MOUSE_PRESSED && SwingUtilities.isLeftMouseButton(e)) {
            if (card != null) setCardFocus(true, card.id) else exitCardFocus(focusCanvas = false)
        }
        // Clicking into a card makes it the one the trail leads to; the root file keeps the trail.
        if (e.id == MouseEvent.MOUSE_PRESSED) card?.takeIf { it.id != CANVAS_ROOT }?.let { select(it.id) }
        when (e.id) {
            MouseEvent.MOUSE_PRESSED ->
                if (SwingUtilities.isLeftMouseButton(e) || SwingUtilities.isMiddleMouseButton(e)) {
                    pan.pressed()
                    // A press on a card's edge resizes the card; it focuses the card above but starts no pan.
                    if (card?.resize?.claims(e) == true) return
                    // Source text, chat text and buttons keep their own selection and clicks.
                    if (SwingUtilities.isLeftMouseButton(e) &&
                        ancestors
                            .any {
                                it is CanvasSourcePane ||
                                    it is CanvasDiffPane ||
                                    it is JTextComponent ||
                                    it is AbstractButton ||
                                    it is ActionLink
                            }
                    ) {
                        return
                    }
                    pan.start(e)
                    content.requestFocusInWindow()
                }
            MouseEvent.MOUSE_DRAGGED -> pan.drag(e)
            MouseEvent.MOUSE_RELEASED -> pan.end()
        }
    }

    override fun doLayout() {
        assistantSplit.setBounds(0, 0, width, height)
        assistantSplit.validate()
        val view = SwingUtilities.convertRectangle(viewport.component, viewport.component.viewport.bounds, this)
        val gap = JBUI.scale(FLOATING_GAP)
        val size = controls.preferredSize
        val controlsWidth = minOf(size.width, maxOf(view.width - 2 * gap, 0))
        controls.setBounds(view.x + view.width - gap - controlsWidth, view.y + gap, controlsWidth, size.height)
        // The trail sits left of the controls; too narrow for both on one row, it drops below them.
        val trailScroll = trailBar.getComponent(0) as JScrollPane
        val trailPreferred = breadcrumbs.preferredSize.width + JBUI.scale(16)
        val (sameRow, trailWidth) = canvasTrailLayout(view.width, size.width, trailPreferred, gap, JBUI.scale(MIN_TRAIL_WIDTH))
        val trailHeight =
            breadcrumbs.preferredSize.height + JBUI.scale(8) +
                if (trailPreferred > trailWidth) trailScroll.horizontalScrollBar.preferredSize.height else 0
        trailBar.setBounds(view.x + gap, view.y + gap + if (sameRow) 0 else size.height + gap, trailWidth, trailHeight)
    }

    override fun dispose() {
        if (disposed) return
        if (ready && persist) {
            viewSave.stop()
            saveView()
        }
        disposed = true
        loadMoreJob?.cancel()
        loadMoreJob = null
        editors.dispose()
        content.stopMotion()
        viewport.dispose()
        viewSave.stop()
        unreveal.stop()
        mouseEvents.dispose()
        pan.detach()
        subscription.dispose()
        views.values.forEach(Disposer::dispose)
        Disposer.dispose(chats)
        views.clear()
        moreViews.clear()
        if (persist) lastFlushJob = autosave?.flushAsync(service<ApplicationUiCoroutineScope>().scope)
        scope.cancel()
        Disposer.dispose(controller)
    }

    private companion object {
        val LOG = logger<CanvasSessionPanel>()
        const val CONTEXT_MENU_PLACE = "InsightCanvasSourceContext"
        const val SESSIONS_MENU_PLACE = "InsightCanvasSessions"
        const val ZOOM_STEP = 1.2
        const val FLOATING_GAP = 6
        const val MIN_TRAIL_WIDTH = 220
        const val KEY_SCROLL_STEP = 72
        const val WHEEL_ROWS = 3

        /** Project property: whether canvas sessions open with the board assistant shown. */
        const val ASSISTANT_OPEN = "insight.canvas.assistant.open"
        const val ASSISTANT_SPLIT = "insight.canvas.assistant.split"
        val ASSISTANT_SHORTCUT: KeyStroke = KeyStroke.getKeyStroke(if (SystemInfo.isMac) "ctrl alt A" else "alt shift A")
        val ASSISTANT_SHORTCUT_TEXT: String = KeymapUtil.getKeystrokeText(ASSISTANT_SHORTCUT)
    }
}
