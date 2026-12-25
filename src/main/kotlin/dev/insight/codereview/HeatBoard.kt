package dev.insight.codereview

import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.EDT
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.platform.ide.progress.withBackgroundProgress
import com.intellij.platform.util.progress.reportRawProgress
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBTextField
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.insight.agent.ChatTool
import dev.insight.agent.findSourceFile
import dev.insight.decisions.DecisionFn
import dev.insight.llm.CompletionFn
import dev.insight.model.CodeFile
import dev.insight.review.ui.CameraKeys
import dev.insight.review.ui.CodeHeatmapDocumentPanel
import dev.insight.review.ui.HeatScores
import dev.insight.review.ui.PillButton
import dev.insight.review.ui.PillCheckBox
import dev.insight.review.ui.SourceSyntaxHighlights
import dev.insight.review.ui.ThresholdSliderPanel
import dev.insight.review.ui.pillToolbarRow
import dev.insight.ui.keepFocusWithin
import dev.insight.ui.uiCoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import java.awt.BorderLayout
import java.awt.Dimension
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.JPopupMenu
import javax.swing.JSlider
import javax.swing.SwingConstants
import javax.swing.border.Border

private const val DEFAULT_THRESHOLD = 50

/**
 * The part [CodeHeatmapView] and [CodeMatchView] share: scored source ([CodeHeatmapDocumentPanel]) with its threshold, sort,
 * hit, export, and chat controls. [HeatRun] holds the state and [HeatChatPane] the chats; the owning view adds its inputs as
 * a header on [component], then calls [render], and starts scoring with [start].
 */
internal class HeatBoard(
    private val project: Project?,
    private val labels: HeatLabels,
    decisions: suspend () -> DecisionFn?,
    completion: suspend () -> CompletionFn?,
    chatTools: () -> List<ChatTool>,
    openAt: (path: String, absolutePath: String, line: Int) -> Unit,
    onUseAsReference: ((HeatBlock) -> Unit)? = null,
    /** The reference a chat gets before anything is asked. */
    private val reference: () -> CodeMatchReference? = { null },
    /** Runs once the files given to [updateFiles] are shown. */
    private val onFilesShown: () -> Unit = {},
    /** Runs whenever the status line updates, for the owner's own controls. */
    private val onStatus: () -> Unit,
) : Disposable {
    val component = JPanel(BorderLayout())

    private val scope = lazy { uiCoroutineScope(project) }
    private val syntaxHighlights = SourceSyntaxHighlights(project).also { Disposer.register(this, it) }
    private var shown = false
    private var disposed = false

    val run =
        HeatRun(
            labels,
            scope = { scope.value },
            ui = Dispatchers.EDT,
            decisions = decisions,
            extractUnits = { request ->
                if (project == null) {
                    request.files.flatMap { deepTopicExtraction(it, null, request.targetLines, request.targetName).units }
                } else {
                    extractDeepTopicUnits(project, request.files, request.targetLines, request.targetName).units
                }
            },
            withProgress = { work ->
                if (project == null) {
                    work { _, _ -> }
                } else {
                    withBackgroundProgress(project, labels.progressTitle, cancellable = true) {
                        reportRawProgress { reporter ->
                            work { fraction, text ->
                                reporter.fraction(fraction)
                                reporter.text(text)
                            }
                        }
                    }
                }
            },
        )

    val chat: HeatChatPane =
        HeatChatPane(
            project,
            labels.id,
            scope = { scope.value },
            completion = completion,
            tools = chatTools,
            liveTarget = { key -> run.block(key)?.let { run.chatTarget(it, threshold, reference()) } },
            onReveal = { document.focus(it) },
            onChanged = ::applyScores,
            focusHost = component,
        ).also { Disposer.register(this, it) }

    /** The source with its heat, laid out once; zoom, scrolling, keys and the way back are its camera's. */
    val document: CodeHeatmapDocumentPanel =
        CodeHeatmapDocumentPanel(
            project,
            syntaxHighlights,
            onUseAsReference = onUseAsReference,
            onChat = if (project != null) ::openChat else null,
            openBlock = { block -> openAt(block.filePath, block.absolutePath, block.lines.first) },
        ).apply {
            selected = { block ->
                run.currentHit = block.key
                applyScores()
            }
        }
    private val documentPane = document.withScrollbars()
    private val documentControls = document.boardControls()
    private val body = JPanel(BorderLayout())

    val exportButton: PillButton =
        PillButton(
            "Export",
            "${labels.id}-export",
            labels.exportTooltip,
            icon = AllIcons.ToolbarDecorator.Export,
        ) { exportMenu().show(exportButton, 0, exportButton.height) }.apply { isEnabled = false }

    private val chatButton =
        PillButton(
            "Chat",
            "${labels.id}-chat",
            "Chat about the selected block or histogram bar (C)",
            icon = AllIcons.Toolwindows.ToolWindowMessages,
        ) { toggleSelectedChat() }.apply {
            isVisible = project != null
            isEnabled = false
        }

    private val thresholdLabel =
        JBLabel("≥ $DEFAULT_THRESHOLD%").apply {
            font = JBFont.small()
            preferredSize = Dimension(JBUI.scale(40), preferredSize.height)
        }

    private val thresholdSlider =
        JSlider(0, 100, DEFAULT_THRESHOLD).apply {
            name = "${labels.id}-threshold"
            toolTipText = "Tint blocks whose probability of matching is at least this value"
            preferredSize = Dimension(JBUI.scale(170), preferredSize.height)
            addChangeListener {
                thresholdLabel.text = "≥ $value%"
                applyScores()
            }
        }
    private val thresholdPanel = ThresholdSliderPanel(thresholdSlider)
    private val threshold: Int get() = thresholdSlider.value

    private val sortCheckBox =
        PillCheckBox(
            "Sort files by score",
            "${labels.id}-sort",
            "Show the files with the strongest matches first",
            selected = true,
        ).apply {
            font = JBFont.small()
            addActionListener {
                run.forgetOrder()
                render()
            }
        }

    private val statusLabel =
        JBLabel().apply {
            name = "${labels.id}-status"
            font = JBFont.small()
            foreground = UIUtil.getContextHelpForeground()
            setCopyable(true)
        }

    private val keys =
        CameraKeys(
            component,
            listOf(
                Triple("${labels.id}-next", listOf("N")) { jump(1) },
                Triple("${labels.id}-previous", listOf("shift N")) { jump(-1) },
                Triple("${labels.id}-chat", listOf("C")) { toggleSelectedChat() },
                Triple("${labels.id}-find", listOf("ctrl F", "meta F"), document::openBoardSearch),
            ),
        ).also { it.target = document }

    init {
        component.add(body, BorderLayout.CENTER)
    }

    /** The row under the owner's inputs, with [scopeNotice] before the status. */
    fun controls(scopeNotice: JComponent? = null): JPanel =
        JPanel(BorderLayout(JBUI.scale(8), 0)).apply {
            isOpaque = false
            add(
                pillToolbarRow(
                    listOf(JBLabel("Threshold").apply { font = JBFont.small() }, thresholdPanel, thresholdLabel),
                    listOf(sortCheckBox),
                    listOf(
                        PillButton(
                            "Previous",
                            "${labels.id}-previous",
                            "Jump to the previous hit, best first (Shift+N)",
                            icon = AllIcons.Actions.PreviousOccurence,
                        ) { jump(-1) },
                        PillButton(
                            "Next",
                            "${labels.id}-next",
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
                    scopeNotice?.let { add(it, BorderLayout.WEST) }
                    add(statusLabel, BorderLayout.CENTER)
                },
                BorderLayout.CENTER,
            )
        }

    /** The document once it is shown. */
    fun shownDocument(): CodeHeatmapDocumentPanel? = document.takeIf { shown }

    /** The scored code, which takes the keys once something is asked. */
    fun results(): CodeHeatmapDocumentPanel? = document.takeIf { shown && run.asked != null }

    fun setLoading(message: String) {
        run.setLoading(message)
        render()
    }

    fun setError(message: String) {
        run.setError(message)
        chat.clear()
        render()
    }

    /** Shows [files]; scores already known for what is asked carry over to every unchanged block. */
    fun updateFiles(
        files: List<CodeFile>,
        scopeLabel: String? = null,
        targetLines: IntRange? = null,
        targetName: String? = null,
        scopeNotice: String? = null,
    ) {
        val request = run.begin(files, scopeLabel, targetLines, targetName, scopeNotice)
        if (request == null) {
            updateStatus()
            onFilesShown()
            return
        }
        document.reset()
        render()
        run.extract(
            request,
            onExtracted = {
                chat.refreshScope()
                document.reset()
                render()
                onFilesShown()
            },
            onFailed = {
                chat.clear()
                render()
            },
        )
    }

    /** Scores the blocks in scope for [ask]; the heat fills in as each request returns. */
    fun start(ask: HeatAsk) {
        run.start(ask, onScores = ::applyScores, onChanged = ::render)
        updateStatus()
    }

    /** Stops scoring; false when nothing was being scored. */
    fun stopScoring(): Boolean = run.stopScoring().also { if (it) updateStatus() }

    /** Cancels extraction, scoring and chat replies, for when the view is hidden but kept. */
    fun stop() {
        run.abandonExtraction()
        stopScoring()
        chat.stop()
    }

    /** Tells the reader [message] in the status line; null clears it. */
    fun say(message: String?) {
        run.notice = message
        updateStatus()
    }

    /** Moves to the [step]th next hit, best first, and zooms onto it. */
    fun jump(step: Int) {
        val hit = run.nextHit(step, threshold)
        if (hit == null) updateStatus() else document.focus(hit)
    }

    fun openChat(block: HeatBlock) {
        if (project == null || run.block(block.key) == null) return
        run.currentHit = block.key
        chat.open(block.key)
    }

    private fun toggleSelectedChat() {
        if (project == null) return
        val block = run.currentHit?.let(run::block)
        when {
            block == null -> say("Select a block or histogram bar first to chat about it.")
            chat.shownKey == block.key -> chat.close()
            else -> openChat(block)
        }
    }

    internal fun currentExport(): Pair<List<HeatExportEntry>, HeatExportContext>? = run.export(threshold)

    private fun exportMenu(): JPopupMenu =
        JPopupMenu().apply {
            populateHeatmapExportMenu(
                menu = this,
                project = project,
                scope = { scope.value },
                isDisposed = { disposed },
                exportProvider = {
                    currentExport() ?: (emptyList<HeatExportEntry>() to HeatExportContext("", threshold, 0, title = labels.title))
                },
            )
        }

    /** Updates the shown document in place; files are reordered only by [render], so they stay put while answers arrive. */
    private fun applyScores() {
        updateThresholdHistogram()
        chat.refreshShown()
        if (shown) document.applyScores(heat())
        updateStatus()
    }

    private fun heat() = HeatScores(run.scores(), run.failures.toMap(), threshold / 100.0, run.currentHit, chat.chatted(), chat.shownKey)

    private fun updateThresholdHistogram() {
        val scores = run.scores()
        thresholdPanel.setScores(if (shown) run.blocks.distinctBy { it.id }.mapNotNull { scores[it.id] } else emptyList())
    }

    private fun updateStatus() {
        exportButton.isEnabled = run.canExport(threshold)
        chatButton.isEnabled = project != null && shown
        statusLabel.text = run.status(threshold)
        onStatus()
    }

    fun render() = keepFocusWithin(component) { renderBody() }

    private fun renderBody() {
        body.removeAll()
        val message = run.placeholder
        shown = message == null && run.files.isNotEmpty()
        if (!shown) {
            document.closeBoardSearch()
            chat.detach()
            body.add(
                JBLabel(message ?: "No code to score.", SwingConstants.CENTER).apply {
                    foreground = UIUtil.getContextHelpForeground()
                },
                BorderLayout.CENTER,
            )
        } else {
            val ordered = run.orderedFiles(sortCheckBox.isSelected)
            if (ordered != document.files) document.setFiles(ordered)
            document.applyScores(heat())
            val content =
                JPanel(BorderLayout()).apply {
                    add(documentControls, BorderLayout.NORTH)
                    add(documentPane, BorderLayout.CENTER)
                }
            body.add(chat.beside(content), BorderLayout.CENTER)
        }
        updateThresholdHistogram()
        updateStatus()
        body.revalidate()
        body.repaint()
    }

    override fun dispose() {
        disposed = true
        run.dispose()
        if (scope.isInitialized()) scope.value.cancel()
        document.dispose()
        keys.dispose()
    }
}

/** [field] with a search icon before it and [button] after it. */
internal fun heatQueryRow(
    field: JBTextField,
    button: PillButton,
): JPanel =
    JPanel(BorderLayout(JBUI.scale(6), 0)).apply {
        isOpaque = false
        add(JBLabel(AllIcons.Actions.Find), BorderLayout.WEST)
        add(field, BorderLayout.CENTER)
        add(button, BorderLayout.EAST)
    }

internal fun heatHeaderBorder(): Border? =
    JBUI.Borders.compound(JBUI.Borders.customLineBottom(JBColor.border()), JBUI.Borders.empty(6, 10, 6, 8))

/** Opens a block's source in the editor. */
internal fun openHeatSource(
    project: Project?,
    path: String,
    absolutePath: String,
    line: Int,
) {
    if (project == null) return
    findSourceFile(project, path, absolutePath)
        ?.let { OpenFileDescriptor(project, it, (line - 1).coerceAtLeast(0), 0).navigate(true) }
}
