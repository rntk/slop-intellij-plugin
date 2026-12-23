package dev.insight.codereview

import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.EDT
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.FileEditorManagerEvent
import com.intellij.openapi.fileEditor.FileEditorManagerListener
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.fileEditor.TextEditor
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.TextRange
import com.intellij.platform.ide.progress.withBackgroundProgress
import com.intellij.platform.util.progress.RawProgressReporter
import com.intellij.platform.util.progress.reportRawProgress
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.JBColor
import com.intellij.ui.OnePixelSplitter
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.components.JBTextField
import com.intellij.ui.dsl.listCellRenderer.listCellRenderer
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.insight.agent.ChatBackend
import dev.insight.agent.ChatMessage
import dev.insight.agent.ChatProfile
import dev.insight.agent.ChatTool
import dev.insight.agent.ToolCallEvent
import dev.insight.agent.findSourceFile
import dev.insight.agent.projectContextTools
import dev.insight.chat.ChatSession
import dev.insight.core.ProjectPaths
import dev.insight.decisions.DecisionFn
import dev.insight.decisions.configuredDecisions
import dev.insight.llm.CompletionFn
import dev.insight.review.constructs.ConstructRankingCache
import dev.insight.review.constructs.normalizeRankQuestion
import dev.insight.review.ui.CameraKeys
import dev.insight.review.ui.CodeHeatmapDocumentPanel
import dev.insight.review.ui.HeatScores
import dev.insight.review.ui.PillButton
import dev.insight.review.ui.PillCheckBox
import dev.insight.review.ui.SourceSyntaxHighlights
import dev.insight.review.ui.ThresholdSliderPanel
import dev.insight.review.ui.pillToolbarRow
import dev.insight.review.wall.WallChatPanel
import dev.insight.review.wall.WallChats
import dev.insight.settings.ChatSettings
import dev.insight.settings.configuredChatBudget
import dev.insight.ui.accessibleAs
import dev.insight.ui.firstFocus
import dev.insight.ui.keepFocusWithin
import dev.insight.ui.moveDownTo
import dev.insight.ui.uiCoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.Font
import java.lang.ref.WeakReference
import java.util.concurrent.ConcurrentHashMap
import javax.swing.BoxLayout
import javax.swing.JPanel
import javax.swing.JPopupMenu
import javax.swing.JSlider
import javax.swing.SwingConstants
import javax.swing.event.DocumentEvent

private val LOG = logger<CodeMatchView>()

private const val DEFAULT_MATCH_THRESHOLD = 50

/**
 * Code match: lets the reader pick a symbol or code snippet plus an arbitrary query, scores every block in the
 * current scope with the Decisions API, and shows the results over the source as a heatmap with a histogram rail
 * ([CodeHeatmapDocumentPanel]). Clearly communicates that the search runs only over the current scope.
 */
internal class CodeMatchView(
    private val project: Project?,
    private val decisions: suspend () -> DecisionFn? = { configuredDecisions() },
    private val openAt: (path: String, absolutePath: String, line: Int) -> Unit = { path, absolutePath, line ->
        if (project != null) {
            findSourceFile(
                project,
                path,
                absolutePath,
            )?.let { OpenFileDescriptor(project, it, (line - 1).coerceAtLeast(0), 0).navigate(true) }
        }
    },
    private val captureEditor: (Project, Editor?) -> CodeMatchReference? = ::captureActiveEditorReference,
    private val completion: suspend () -> CompletionFn? = { ChatSettings.getInstance().deferredCompletion() },
    private val chatTools: () -> List<ChatTool> = { project?.let(::projectContextTools).orEmpty() },
) : Disposable {
    val component = JPanel(BorderLayout())

    private val scope = lazy { uiCoroutineScope(project) }
    private val syntaxHighlights = SourceSyntaxHighlights(project).also { Disposer.register(this, it) }
    private val cache = ConstructRankingCache()
    private var extractJob: Job? = null
    private var rankJob: Job? = null
    private var rankRun = 0
    private var lastTextEditor: WeakReference<Editor>? = null

    private val scopeModel = HeatScopeModel()
    internal val files: List<HeatFile>
        get() = scopeModel.files
    private var pickedReference: CodeMatchReference? = null
    private var updatingReferenceText = false
    private var activeCacheKey: String? = null
    private var activeReference: CodeMatchReference? = null
    private var activeQuery: String? = null
    private val failures = LinkedHashMap<String, String>()
    private var progress: Pair<Int, Int>? = null
    private var notice: String? = null
    private var currentHit: String? = null
    private var shown = false
    private var disposed = false
    private var orderedBy: List<String> = emptyList()

    /** Where to scroll once the files in scope are shown; see [focus]. */
    private var pendingFocus: CodeMatchFocus? = null
    private val chatTargets = ConcurrentHashMap<String, HeatChatTarget>()
    private var wallChats: WallChats? = null
    private var chatDock: CodeHeatmapChatDock? = null
    private var chatSplit: OnePixelSplitter? = null
    private var chatProportion: Float? = null

    private val scopeNoticeLabel =
        JBLabel(codeMatchScopeNotice(null, 0), AllIcons.General.Information, SwingConstants.LEFT).apply {
            name = "code-match-scope"
            toolTipText = codeMatchScopeTooltip()
            font = JBFont.small()
            foreground = UIUtil.getContextHelpForeground()
        }

    private val referenceLabel =
        JBLabel("No symbol or snippet picked yet").apply {
            name = "code-match-reference-label"
            font = JBFont.small()
            foreground = UIUtil.getContextHelpForeground()
        }

    internal val pickSymbolButton: PillButton =
        PillButton(
            "Pick symbol…",
            "code-match-pick-symbol",
            "Pick a symbol or block from the current scope as the match reference",
        ) { showSymbolPicker() }.apply { isEnabled = false }

    internal val fromEditorButton =
        PillButton(
            "From editor",
            "code-match-from-editor",
            "Use the current editor selection or line at caret as the match reference",
        ) { captureFromEditor() }.apply { isEnabled = project != null }

    internal val clearReferenceButton =
        PillButton(
            "Clear",
            "code-match-clear",
            "Clear the reference code",
        ) { setReference(null) }

    internal val referenceCodeArea =
        JBTextArea(4, 40).apply {
            name = "code-match-reference-code"
            accessibleAs("Reference code snippet")
            font = Font(Font.MONOSPACED, Font.PLAIN, JBFont.small().size)
            emptyText.text = "Paste or pick a symbol/code snippet to match against the current scope…"
            lineWrap = false
            document.addDocumentListener(
                object : DocumentAdapter() {
                    override fun textChanged(e: DocumentEvent) {
                        if (updatingReferenceText) return
                        if (pickedReference != null && text != pickedReference?.code) {
                            pickedReference = null
                        }
                        referenceChanged()
                    }
                },
            )
        }

    internal val queryField =
        JBTextField().apply {
            name = "code-match-query"
            accessibleAs("Match query")
            emptyText.text = "How should code match? e.g. Uses the same retry pattern, or handles the same error (optional)"
            toolTipText = "Arbitrary query describing how candidate blocks should match the reference code"
            addActionListener {
                matchOrStop()
                results()?.requestFocusInWindow()
            }
            moveDownTo { this@CodeMatchView.document.takeIf { shown } }
        }

    /** The matched code, which takes the keys once a match has run. */
    private fun results() = document.takeIf { shown && activeCacheKey != null }

    internal val matchButton =
        PillButton(
            "Match",
            "code-match-run",
            "Match the reference and query against every block in the current scope",
            primary = true,
        ) { matchOrStop() }

    internal val exportButton: PillButton =
        PillButton(
            "Export",
            "code-match-export",
            "Copy or save the matched blocks at or above the threshold",
            icon = AllIcons.ToolbarDecorator.Export,
        ) { exportMenu().show(exportButton, 0, exportButton.height) }.apply { isEnabled = false }

    internal val chatButton: PillButton =
        PillButton(
            "Chat",
            "code-match-chat",
            "Chat about the selected block or histogram bar (C)",
            icon = AllIcons.Toolwindows.ToolWindowMessages,
        ) { openSelectedChat() }.apply {
            isVisible = project != null
            isEnabled = false
        }

    internal val thresholdSlider =
        JSlider(0, 100, DEFAULT_MATCH_THRESHOLD).apply {
            name = "code-match-threshold"
            toolTipText = "Tint blocks whose probability of matching is at least this value"
            preferredSize = Dimension(JBUI.scale(170), preferredSize.height)
            addChangeListener {
                thresholdLabel.text = "≥ $value%"
                applyScores()
            }
        }

    private val thresholdPanel = ThresholdSliderPanel(thresholdSlider)

    private val thresholdLabel =
        JBLabel("≥ $DEFAULT_MATCH_THRESHOLD%").apply {
            font = JBFont.small()
            preferredSize = Dimension(JBUI.scale(40), preferredSize.height)
        }

    internal val sortCheckBox =
        PillCheckBox(
            "Sort files by score",
            "code-match-sort",
            "Show the files with the strongest matches first",
            selected = true,
        ).apply {
            font = JBFont.small()
            addActionListener {
                orderedBy = emptyList()
                render()
            }
        }

    private val statusLabel =
        JBLabel().apply {
            name = "code-match-status"
            font = JBFont.small()
            foreground = UIUtil.getContextHelpForeground()
            setCopyable(true)
        }

    private val body = JPanel(BorderLayout())

    /** The source with its match heat and histogram rail. */
    internal val document =
        CodeHeatmapDocumentPanel(
            project,
            syntaxHighlights,
            onUseAsReference = ::pickReference,
            onChat = if (project != null) ::openChat else null,
            openBlock = { block -> openAt(block.filePath, block.absolutePath, block.lines.first) },
        ).apply {
            selected = { block ->
                currentHit = block.key
                applyScores()
            }
        }
    private val documentPane = document.withScrollbars()
    private val keys: CameraKeys
    private val documentControls = document.boardControls()

    init {
        val referenceHeaderRow =
            JPanel(BorderLayout(JBUI.scale(8), 0)).apply {
                isOpaque = false
                add(
                    pillToolbarRow(
                        listOf(JBLabel("Reference").apply { font = JBFont.small() }),
                        listOf(pickSymbolButton, fromEditorButton, clearReferenceButton),
                    ),
                    BorderLayout.WEST,
                )
                add(referenceLabel, BorderLayout.CENTER)
            }
        val referenceScroll =
            JBScrollPane(referenceCodeArea).apply {
                preferredSize = Dimension(JBUI.scale(400), JBUI.scale(76))
                minimumSize = Dimension(JBUI.scale(160), JBUI.scale(60))
            }
        val referenceSection =
            JPanel(BorderLayout(0, JBUI.scale(4))).apply {
                isOpaque = false
                add(referenceHeaderRow, BorderLayout.NORTH)
                add(referenceScroll, BorderLayout.CENTER)
            }
        val queryRow =
            JPanel(BorderLayout(JBUI.scale(6), 0)).apply {
                isOpaque = false
                add(JBLabel(AllIcons.Actions.Find), BorderLayout.WEST)
                add(queryField, BorderLayout.CENTER)
                add(matchButton, BorderLayout.EAST)
            }
        val controls =
            JPanel(BorderLayout(JBUI.scale(8), 0)).apply {
                isOpaque = false
                add(
                    pillToolbarRow(
                        listOf(JBLabel("Threshold").apply { font = JBFont.small() }, thresholdPanel, thresholdLabel),
                        listOf(sortCheckBox),
                        listOf(
                            PillButton(
                                "Previous",
                                "code-match-previous",
                                "Jump to the previous hit, best first (Shift+N)",
                                icon = AllIcons.Actions.PreviousOccurence,
                            ) { jump(-1) },
                            PillButton(
                                "Next",
                                "code-match-next",
                                "Jump to the next hit, best first (N)",
                                icon = AllIcons.Actions.NextOccurence,
                            ) { jump(1) },
                        ),
                        listOf(exportButton, chatButton),
                    ),
                    BorderLayout.WEST,
                )
                add(
                    JPanel(BorderLayout(JBUI.scale(8), 0)).apply {
                        isOpaque = false
                        add(scopeNoticeLabel, BorderLayout.WEST)
                        add(statusLabel, BorderLayout.CENTER)
                    },
                    BorderLayout.CENTER,
                )
            }
        val header =
            JPanel().apply {
                layout = BoxLayout(this, BoxLayout.Y_AXIS)
                border = JBUI.Borders.compound(JBUI.Borders.customLineBottom(JBColor.border()), JBUI.Borders.empty(6, 10, 6, 8))
                add(
                    JPanel(BorderLayout()).apply {
                        isOpaque = false
                        border = JBUI.Borders.emptyBottom(6)
                        add(referenceSection, BorderLayout.CENTER)
                    },
                )
                add(
                    JPanel(BorderLayout()).apply {
                        isOpaque = false
                        border = JBUI.Borders.emptyBottom(4)
                        add(queryRow, BorderLayout.CENTER)
                    },
                )
                add(controls)
            }
        component.add(header, BorderLayout.NORTH)
        component.add(body, BorderLayout.CENTER)
        component.firstFocus { results() ?: queryField }
        keys =
            CameraKeys(
                component,
                listOf(
                    Triple("code-match-next", listOf("N")) { jump(1) },
                    Triple("code-match-previous", listOf("shift N")) { jump(-1) },
                    Triple("code-match-chat", listOf("C")) { openSelectedChat() },
                    Triple("code-match-find", listOf("ctrl F", "meta F"), document::openBoardSearch),
                ),
            ).also { it.target = document }
        if (project != null) {
            lastTextEditor = FileEditorManager.getInstance(project).selectedTextEditor?.let(::WeakReference)
            project.messageBus.connect(this).subscribe(
                FileEditorManagerListener.FILE_EDITOR_MANAGER,
                object : FileEditorManagerListener {
                    override fun selectionChanged(event: FileEditorManagerEvent) {
                        val editor = (event.newEditor as? TextEditor)?.editor ?: (event.oldEditor as? TextEditor)?.editor
                        if (editor != null && !editor.isDisposed) {
                            lastTextEditor = WeakReference(editor)
                        }
                    }
                },
            )
        }
        updateScopeNotice()
        updateReferenceSummary()
        render()
    }

    fun setLoading(message: String) {
        scopeModel.setLoading(message)
        render()
    }

    fun setError(message: String) {
        extractJob?.cancel()
        extractJob = null
        stopRanking()
        clearChatState()
        scopeModel.setError(message)
        updateScopeNotice()
        render()
    }

    /** Shows [files]; cached match scores carry over to unchanged blocks when reference and query match. */
    fun updateFiles(
        files: List<CodeFile>,
        scopeLabel: String? = null,
        targetLines: IntRange? = null,
        targetName: String? = null,
        scopeNotice: String? = null,
    ) {
        val request = scopeModel.begin(files, scopeLabel, targetLines, targetName, scopeNotice)
        if (request == null) {
            updateScopeNotice()
            updateStatus()
            applyPendingFocus()
            return
        }
        extractJob?.cancel()
        extractJob = null
        if (rankJob?.isActive == true) {
            stopRanking()
            notice = "Stopped because the files changed. Match again to score the rest."
        }
        currentHit = null
        orderedBy = emptyList()
        failures.clear()
        document.reset()

        fun show(extracted: List<HeatFile>) {
            if (!scopeModel.complete(request, extracted)) return
            val blocksByKey = extracted.asSequence().flatMap { it.blocks }.associateBy { it.key }
            chatTargets.keys.retainAll(blocksByKey.keys)
            for (key in chatTargets.keys.toList()) {
                val fresh = blocksByKey[key]?.let(::buildChatTarget)
                if (fresh != null) chatTargets[key] = fresh else chatTargets.remove(key)
            }
            chatDock?.let { dock ->
                val fresh = shownChatKey()?.let(chatTargets::get)
                if (fresh != null) {
                    dock.refreshContext(fresh)
                } else {
                    if (isChatOpen()) {
                        chatSplit?.let { split ->
                            chatProportion = split.proportion
                            split.secondComponent = null
                        }
                    }
                    dock.clear()
                }
            }
            if (rankJob?.isActive == true) stopRanking()
            extractJob = null
            currentHit = null
            orderedBy = emptyList()
            document.reset()
            updateScopeNotice()
            render()
            applyPendingFocus()
        }
        updateScopeNotice()
        render()
        extractJob =
            scope.value.launch {
                try {
                    val extracted =
                        withContext(Dispatchers.Default) {
                            val units =
                                if (project == null) {
                                    files.flatMap { deepTopicExtraction(it, null, targetLines, targetName).units }
                                } else {
                                    extractDeepTopicUnits(project, files, targetLines, targetName).units
                                }
                            val minGapLines = if (targetLines != null) Int.MAX_VALUE else HEAT_MIN_GAP_LINES
                            heatFiles(units, minGapLines = minGapLines)
                        }
                    show(extracted)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    LOG.warn("Code match PSI extraction failed", e)
                    withContext(Dispatchers.EDT) {
                        if (scopeModel.fail(request, "Could not extract symbols: ${e.message ?: e.javaClass.simpleName}")) {
                            extractJob = null
                            stopRanking()
                            clearChatState()
                            updateScopeNotice()
                            render()
                        }
                    }
                }
            }
    }

    /** Uses [block] as the reference, or says why its code is unavailable when the file changed since it was loaded. */
    internal fun pickReference(block: HeatBlock) {
        val reference =
            try {
                CodeMatchReference.fromBlock(block)
            } catch (e: IllegalStateException) {
                notice = e.message
                updateStatus()
                return
            }
        notice = null
        setReference(reference)
        updateStatus()
    }

    fun setReference(reference: CodeMatchReference?) {
        val previous = currentReference()
        pickedReference = reference
        updatingReferenceText = true
        try {
            referenceCodeArea.text = reference?.code.orEmpty()
            referenceCodeArea.caretPosition = 0
        } finally {
            updatingReferenceText = false
        }
        if (currentReference() != previous) referenceChanged()
    }

    /** Puts the reference of [focus], if any, in the reference field and scrolls to its file once the files in scope are shown. */
    fun focus(focus: CodeMatchFocus) {
        focus.reference?.let { reference ->
            notice = null
            setReference(reference)
        }
        pendingFocus = focus
        applyPendingFocus()
    }

    private fun applyPendingFocus() {
        val focus = pendingFocus ?: return
        if (scopeModel.isLoading || !shown) return
        pendingFocus = null
        val file = codeMatchFocusFile(files, focus)
        if (file == null) {
            notice = "${focus.path ?: "The picked code"} is not in this Code match scope."
            updateStatus()
            return
        }
        document.reveal(file.absolutePath, focus.lines?.takeIf { focus.absolutePath == file.absolutePath || focus.path == file.filePath })
    }

    internal fun currentReference(): CodeMatchReference? {
        val text = referenceCodeArea.text
        if (text.isBlank()) return null
        val picked = pickedReference
        return if (picked != null && picked.code == text) {
            picked
        } else {
            CodeMatchReference(code = text)
        }
    }

    fun stop() {
        if (scopeModel.abandon()) {
            extractJob?.cancel()
            extractJob = null
        }
        if (rankJob?.isActive == true) {
            stopRanking()
            notice = "Stopped. Match again to score the rest."
            updateStatus()
        }
        wallChats?.stop()
    }

    internal fun isRunning() = rankJob?.isActive == true

    private fun showSymbolPicker() {
        val blocks =
            files
                .flatMap { it.blocks }
                .sortedWith(compareBy<HeatBlock> { it.kind == null }.thenBy { it.filePath }.thenBy { it.lines.first })
        if (blocks.isEmpty()) {
            notice = "No symbols or blocks loaded in the current scope."
            updateStatus()
            return
        }
        JBPopupFactory
            .getInstance()
            .createPopupChooserBuilder(blocks)
            .setTitle("Pick symbol or block from current scope")
            .setRenderer(
                listCellRenderer<HeatBlock> {
                    val loc =
                        if (value.lines.first == value.lines.last) {
                            "${value.filePath}:${value.lines.first}"
                        } else {
                            "${value.filePath}:${value.lines.first}-${value.lines.last}"
                        }
                    val kindPrefix = value.kind?.let { "${it.unit} · " }.orEmpty()
                    text("${value.name} ($kindPrefix$loc)")
                },
            ).setNamerForFiltering { "${it.name} ${it.filePath}" }
            .setItemChosenCallback { pickReference(it) }
            .createPopup()
            .showUnderneathOf(pickSymbolButton)
    }

    private fun captureFromEditor() {
        val proj = project ?: return
        val captured = captureEditor(proj, lastTextEditor?.get())
        if (captured == null) {
            notice = "Open a text editor or select some code first."
            updateStatus()
            return
        }
        notice = null
        setReference(captured)
    }

    private fun matchOrStop() {
        if (isRunning()) {
            stopRanking()
            notice = "Stopped. Match again to score the rest."
            updateStatus()
            return
        }
        match(queryField.text)
    }

    /** Scores every block in scope against the current reference and [query]. */
    internal fun match(query: String = queryField.text) {
        if (scopeModel.isLoading) {
            notice = "Still loading files in scope…"
            updateStatus()
            return
        }
        val ref = currentReference()
        if (ref == null) {
            notice = "Pick a symbol or paste reference code first."
            updateStatus()
            return
        }
        val normalizedQuery = normalizeRankQuestion(query)
        val effectiveQuery = effectiveMatchQuery(normalizedQuery)
        val cacheKey = codeMatchCacheKey(ref, normalizedQuery)
        stopRanking()
        if (cacheKey != activeCacheKey) {
            currentHit = null
            orderedBy = emptyList()
        }
        activeCacheKey = cacheKey
        activeReference = ref
        activeQuery = effectiveQuery
        failures.clear()
        notice = null
        if (queryField.text != normalizedQuery) queryField.text = normalizedQuery
        val known = cache.scores(cacheKey)
        val pending =
            files
                .flatMap { it.blocks }
                .filterNot { isReferenceBlock(ref, it) }
                .distinctBy { it.id }
                .filter { it.id !in known }
        if (pending.isEmpty()) {
            render()
            return
        }
        val run = ++rankRun

        fun current() = run == rankRun
        progress = 0 to pending.size
        render()
        rankJob =
            scope.value.launch {
                suspend fun score(reporter: RawProgressReporter?) {
                    val decide = decisions()
                    if (decide == null) {
                        withContext(Dispatchers.EDT) {
                            if (current()) notice = "The Decisions API is not configured. Set it up in Insight Chat settings."
                        }
                        return
                    }
                    var done = 0
                    withContext(Dispatchers.IO) {
                        CodeMatchRanker(decide).rank(ref, normalizedQuery, pending) { result ->
                            currentCoroutineContext().ensureActive()
                            withContext(Dispatchers.EDT) publish@{
                                if (!current()) return@publish
                                cache.record(cacheKey, result.scores)
                                failures.putAll(result.failures)
                                done += result.scores.size + result.failures.size
                                reporter?.fraction(done.toDouble() / pending.size)
                                reporter?.text("$done of ${pending.size} blocks scored")
                                progress = done to pending.size
                                applyScores()
                            }
                        }
                    }
                }
                try {
                    if (project == null) {
                        score(null)
                    } else {
                        withBackgroundProgress(
                            project,
                            "Matching code against reference",
                            cancellable = true,
                        ) { reportRawProgress { score(it) } }
                    }
                } catch (e: CancellationException) {
                    withContext(NonCancellableEdt) { if (current()) notice = "Stopped. Match again to score the rest." }
                    throw e
                } catch (e: Exception) {
                    LOG.warn("Code match scoring failed", e)
                    withContext(Dispatchers.EDT) { if (current()) notice = "Scoring failed: ${e.message ?: e.javaClass.simpleName}" }
                } finally {
                    withContext(NonCancellableEdt) {
                        if (current()) {
                            rankJob = null
                            progress = null
                            render()
                        }
                    }
                }
            }
        updateStatus()
    }

    private fun stopRanking() {
        rankRun++
        rankJob?.cancel()
        rankJob = null
        progress = null
    }

    private fun scores(): Map<String, Double> = activeCacheKey?.let(cache::scores).orEmpty()

    private fun threshold() = thresholdSlider.value / 100.0

    private fun heat(): HeatScores {
        val chatted =
            wallChats
                ?.keys
                ?.filter { wallChats?.hasConversation(it) == true }
                ?.toSet()
                .orEmpty()
        return HeatScores(scores(), failures.toMap(), threshold(), currentHit, chatted, shownChatKey())
    }

    private fun updateThresholdHistogram(scores: Map<String, Double>) {
        thresholdPanel.setScores(
            if (shown) {
                files.flatMap { it.blocks }.distinctBy { it.id }.mapNotNull { scores[it.id] }
            } else {
                emptyList()
            },
        )
    }

    private fun applyScores() {
        val scores = scores()
        updateThresholdHistogram(scores)
        if (isChatOpen()) {
            shownChatKey()?.let { key ->
                files
                    .asSequence()
                    .flatMap { it.blocks }
                    .firstOrNull { it.key == key }
                    ?.let(::buildChatTarget)
                    ?.let { fresh ->
                        chatTargets[key] = fresh
                        chatDock?.refreshContext(fresh)
                    }
            }
        }
        if (shown) document.applyScores(heat())
        updateStatus()
    }

    internal fun jump(step: Int) {
        val hits = heatHits(files, scores(), threshold())
        if (hits.isEmpty()) {
            notice = if (activeCacheKey == null) "Run Match first." else "No block reaches ${thresholdSlider.value}%."
            updateStatus()
            return
        }
        notice = null
        val index = hits.indexOfFirst { it.key == currentHit }
        val next = hits[if (index < 0) (if (step > 0) 0 else hits.lastIndex) else Math.floorMod(index + step, hits.size)]
        document.focus(next)
    }

    internal fun currentExport(): Pair<List<HeatExportEntry>, HeatExportContext>? {
        if (scopeModel.isLoading) return null
        if (activeCacheKey == null) return null
        val query = activeQuery ?: return null
        val ref = activeReference
        val entries = heatExportEntries(files, scores(), threshold())
        return entries to
            HeatExportContext(
                query = query,
                thresholdPercent = thresholdSlider.value,
                totalBlocks = files.sumOf { it.blocks.size },
                scopeLabel = scopeModel.scopeLabel,
                title = "Code match",
                referenceLabel = ref?.displaySummary(),
            )
    }

    internal fun exportMenu(): JPopupMenu =
        JPopupMenu().apply {
            populateHeatmapExportMenu(
                menu = this,
                project = project,
                scope = { scope.value },
                isDisposed = { disposed },
                exportProvider = {
                    currentExport()
                        ?: (emptyList<HeatExportEntry>() to HeatExportContext("", thresholdSlider.value, 0, title = "Code match"))
                },
            )
        }

    private fun updateScopeNotice() {
        scopeNoticeLabel.text = codeMatchScopeNotice(scopeModel.scopeLabel, files.size)
        scopeNoticeLabel.toolTipText = codeMatchScopeTooltip(scopeModel.scopeNotice)
    }

    private fun updateReferenceSummary() {
        val ref = currentReference()
        referenceLabel.text = ref?.displaySummary() ?: "No symbol or snippet picked yet"
        clearReferenceButton.isEnabled = ref != null
    }

    private fun referenceChanged() {
        updateReferenceSummary()
        notice = null
        if (activeCacheKey == null) {
            updateStatus()
            return
        }
        stopRanking()
        activeCacheKey = null
        activeReference = null
        activeQuery = null
        failures.clear()
        currentHit = null
        orderedBy = emptyList()
        render()
    }

    private fun updateStatus() {
        matchButton.text = if (isRunning()) "Stop" else "Match"
        matchButton.isEnabled = isRunning() || scopeModel.canScore
        pickSymbolButton.isEnabled = scopeModel.hasBlocks
        val parts = mutableListOf<String>()
        scopeModel.scopeLabel?.takeIf { it.isNotBlank() }?.let { parts += it }
        val total = files.sumOf { it.blocks.size }
        progress?.let { (done, all) -> parts += "Scoring $done / $all…" }
        val scores = scores()
        val threshold = threshold()
        val hits =
            if (activeCacheKey != null && total > 0) {
                files.sumOf { file -> file.blocks.count { (scores[it.id] ?: -1.0) >= threshold } }
            } else {
                0
            }
        exportButton.isEnabled = scopeModel.canExport(hits > 0)
        chatButton.isEnabled = project != null && shown
        if (activeCacheKey != null && total > 0) {
            parts += "$hits of $total blocks ≥ ${thresholdSlider.value}%"
            currentHit
                ?.let { key -> heatHits(files, scores, threshold).indexOfFirst { it.key == key }.takeIf { it >= 0 } }
                ?.let { parts += "hit ${it + 1}" }
        } else if (total > 0) {
            parts += "$total blocks"
        }
        if (failures.isNotEmpty()) parts += "${failures.size} failed (${failures.values.last().take(120)}); match again to retry"
        notice?.let { parts += it }
        statusLabel.text = parts.joinToString(" · ")
    }

    private fun render() = keepFocusWithin(component) { renderBody() }

    private fun renderBody() {
        val wasOpen = isChatOpen()
        chatSplit?.let { split ->
            if (wasOpen) chatProportion = split.proportion
            split.secondComponent = null
        }
        body.removeAll()
        val message = scopeModel.placeholder
        shown = message == null && files.isNotEmpty()
        val scores = scores()
        if (!shown) {
            document.closeBoardSearch()
            chatSplit = null
            body.add(
                JBLabel(message ?: "No code to score.", SwingConstants.CENTER).apply {
                    foreground = UIUtil.getContextHelpForeground()
                },
                BorderLayout.CENTER,
            )
        } else {
            val ordered =
                if (!sortCheckBox.isSelected) {
                    files
                } else if (orderedBy.isNotEmpty() && rankJob?.isActive == true) {
                    files.sortedBy { orderedBy.indexOf(it.absolutePath) }
                } else {
                    heatFileOrder(files, scores).also { list -> orderedBy = list.map { it.absolutePath } }
                }
            if (ordered != document.files) document.setFiles(ordered)
            document.applyScores(heat())
            val docContent =
                JPanel(BorderLayout()).apply {
                    add(documentControls, BorderLayout.NORTH)
                    add(documentPane, BorderLayout.CENTER)
                }
            val split =
                OnePixelSplitter(false, chatProportion ?: DEFAULT_CHAT_PROPORTION).apply {
                    name = "code-match-chat-split"
                    firstComponent = docContent
                    setHonorComponentsMinimumSize(true)
                    if (wasOpen) secondComponent = chatDock
                }
            chatSplit = split
            body.add(split, BorderLayout.CENTER)
        }
        updateThresholdHistogram(scores)
        updateStatus()
        body.revalidate()
        body.repaint()
    }

    private fun buildChatTarget(block: HeatBlock): HeatChatTarget? {
        val file = files.firstOrNull { it.absolutePath == block.absolutePath } ?: return null
        val currentScores = scores()
        return HeatChatTarget(
            block = block,
            file = file,
            query = activeQuery,
            score = currentScores[block.id],
            failure = failures[block.id],
            threshold = threshold(),
            scopeLabel = scopeModel.scopeLabel,
            scopeFileCount = files.size,
            fileScores = currentScores,
            reference = activeReference ?: currentReference(),
        )
    }

    private fun ensureChats(): WallChats? {
        val proj = project ?: return null
        wallChats?.let { return it }
        val chats =
            WallChats(
                proj,
                scope.value,
                backend = ::chatBackend,
                welcome = { key -> chatTargets[key]?.let(::heatChatWelcome) ?: "Ask about this block." },
                subject = { key -> chatTargets[key]?.block?.name ?: "match block" },
            )
        Disposer.register(this, chats)
        val subscription = chats.subscribe { applyScores() }
        Disposer.register(chats, subscription)
        wallChats = chats
        return chats
    }

    private fun chatBackend(key: String): ChatBackend =
        object : ChatBackend {
            override suspend fun reply(
                messages: List<ChatMessage>,
                onToolCall: suspend (ToolCallEvent) -> Unit,
            ): String {
                val target =
                    withContext(Dispatchers.EDT) {
                        val cached = chatTargets[key]
                        val liveBlock = files.asSequence().flatMap { it.blocks }.firstOrNull { it.key == key }
                        (liveBlock?.let(::buildChatTarget) ?: cached)?.also { chatTargets[key] = it }
                    } ?: return "The selected block is no longer available."
                val complete =
                    completion()
                        ?: return "No LLM model is configured. Set one up in Insight Chat settings."
                val budget = configuredChatBudget(ChatProfile.FOCUSED)
                return codeHeatmapChatBackend(target, complete, chatTools(), budget).reply(messages, onToolCall)
            }
        }

    internal fun openChat(block: HeatBlock) {
        if (project == null) return
        val chats = ensureChats() ?: return
        val target = buildChatTarget(block) ?: return
        currentHit = block.key
        chatTargets[block.key] = target
        val dock =
            chatDock ?: CodeHeatmapChatDock(
                chats,
                onClose = ::closeChat,
                onReveal = { b -> document.focus(b) },
                id = "code-match",
            ).also {
                Disposer.register(this, it)
                chatDock = it
            }
        val split = chatSplit
        if (split != null && split.secondComponent !== dock) {
            split.secondComponent = dock
            split.proportion = chatProportion ?: defaultChatProportion(split.width)
        }
        dock.show(target)
        applyScores()
    }

    private fun clearChatState() {
        chatTargets.clear()
        chatDock?.clear()
    }

    internal fun closeChat() {
        if (!isChatOpen()) return
        keepFocusWithin(component) {
            chatSplit?.let { split ->
                chatProportion = split.proportion
                split.secondComponent = null
                split.revalidate()
                split.repaint()
            }
            chatDock?.clear()
        }
        applyScores()
    }

    private fun openSelectedChat() {
        if (project == null) return
        val block = currentHit?.let { key -> files.asSequence().flatMap { it.blocks }.firstOrNull { it.key == key } }
        if (block != null) {
            if (isChatOpen() && chatDock?.currentKey == block.key) closeChat() else openChat(block)
        } else {
            notice = "Select a block or histogram bar first to chat about it."
            updateStatus()
        }
    }

    private fun defaultChatProportion(width: Int): Float =
        if (width <= 0) DEFAULT_CHAT_PROPORTION else (1f - JBUI.scale(CodeHeatmapChatDock.WIDTH).toFloat() / width).coerceIn(0.4f, 0.85f)

    internal fun isChatOpen(): Boolean = chatDock?.let { chatSplit?.secondComponent === it } == true

    internal fun shownChatKey(): String? = chatDock?.currentKey?.takeIf { isChatOpen() }

    internal fun chatWindow(): WallChatPanel? = if (isChatOpen()) chatDock?.activeWindow() else null

    internal fun activeChatSession(): ChatSession? = shownChatKey()?.let { wallChats?.active(it) }

    internal fun chatTarget(key: String): HeatChatTarget? = chatTargets[key]

    internal fun dockTarget(): HeatChatTarget? = chatDock?.currentTarget()

    internal fun chatTargetKeys(): Set<String> = chatTargets.keys.toSet()

    override fun dispose() {
        chatTargets.clear()
        disposed = true
        chatSplit?.secondComponent = null
        chatSplit = null
        scopeModel.abandon()
        extractJob?.cancel()
        extractJob = null
        stopRanking()
        if (scope.isInitialized()) scope.value.cancel()
        document.dispose()
        keys.dispose()
    }
}

private const val DEFAULT_CHAT_PROPORTION = 0.68f

/** Captures the current selection or caret line from the active, most recently active, or first open text editor. */
internal fun captureActiveEditorReference(
    project: Project,
    preferredEditor: Editor? = null,
): CodeMatchReference? {
    val manager = FileEditorManager.getInstance(project)
    val editor =
        manager.selectedTextEditor
            ?: preferredEditor?.takeIf { !it.isDisposed && manager.allEditors.any { fe -> (fe as? TextEditor)?.editor === it } }
            ?: manager.allEditors
                .filterIsInstance<TextEditor>()
                .firstOrNull()
                ?.editor
            ?: return null
    val document = editor.document
    val virtualFile = FileDocumentManager.getInstance().getFile(document)
    val filePath = virtualFile?.let { ProjectPaths.relative(project, it.path) }
    val selection = editor.selectionModel
    if (selection.hasSelection()) {
        val selected = selection.selectedText?.takeIf { it.isNotBlank() } ?: return null
        val startLine = document.getLineNumber(selection.selectionStart) + 1
        val endOffset = (selection.selectionEnd - 1).coerceAtLeast(selection.selectionStart)
        val endLine = document.getLineNumber(endOffset) + 1
        return CodeMatchReference(code = selected, label = "Selection", filePath = filePath, lines = startLine..endLine)
    }
    if (document.textLength == 0) return null
    val lineIndex = document.getLineNumber(editor.caretModel.offset.coerceIn(0, document.textLength))
    val start = document.getLineStartOffset(lineIndex)
    val end = document.getLineEndOffset(lineIndex)
    val lineText = document.getText(TextRange(start, end)).takeIf { it.isNotBlank() } ?: return null
    val lineNumber = lineIndex + 1
    return CodeMatchReference(code = lineText, label = "Line $lineNumber", filePath = filePath, lines = lineNumber..lineNumber)
}

/** EDT that still runs after cancellation, for the state a stopped run must reset. */
private val NonCancellableEdt = kotlinx.coroutines.NonCancellable + Dispatchers.EDT
