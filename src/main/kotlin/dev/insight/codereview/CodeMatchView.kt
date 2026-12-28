package dev.insight.codereview

import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.FileEditorManagerEvent
import com.intellij.openapi.fileEditor.FileEditorManagerListener
import com.intellij.openapi.fileEditor.TextEditor
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.TextRange
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.components.JBTextField
import com.intellij.ui.dsl.listCellRenderer.listCellRenderer
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.insight.agent.ChatTool
import dev.insight.agent.projectContextTools
import dev.insight.core.ProjectPaths
import dev.insight.decisions.DecisionFn
import dev.insight.llm.CompletionFn
import dev.insight.model.CodeFile
import dev.insight.prompts.Prompts
import dev.insight.review.constructs.normalizeRankQuestion
import dev.insight.review.ui.PillButton
import dev.insight.review.ui.pillToolbarRow
import dev.insight.settings.ChatSettings
import dev.insight.settings.configuredDecisions
import dev.insight.settings.configuredPrompts
import dev.insight.ui.accessibleAs
import dev.insight.ui.firstFocus
import dev.insight.ui.moveDownTo
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.Font
import java.lang.ref.WeakReference
import javax.swing.BoxLayout
import javax.swing.JPanel
import javax.swing.SwingConstants
import javax.swing.event.DocumentEvent

internal val CODE_MATCH_LABELS =
    HeatLabels(
        id = "code-match",
        title = "Code match",
        action = "Match",
        nothingAsked = "Run Match first.",
        progressTitle = "Matching code against reference",
        exportTooltip = "Copy or save the matched blocks at or above the threshold",
    )

/**
 * Code match: lets the reader pick a symbol or code snippet plus an arbitrary query, scores every block in the
 * current scope with the Decisions API, and shows the results over the source on a [HeatBoard]. Clearly communicates
 * that the search runs only over the current scope.
 */
internal class CodeMatchView(
    private val project: Project?,
    decisions: suspend () -> DecisionFn? = { configuredDecisions() },
    openAt: (path: String, absolutePath: String, line: Int) -> Unit = { path, absolutePath, line ->
        openHeatSource(project, path, absolutePath, line)
    },
    private val captureEditor: (Project, Editor?) -> CodeMatchReference? = ::captureActiveEditorReference,
    completion: suspend () -> CompletionFn? = { ChatSettings.getInstance().deferredCompletion() },
    chatTools: () -> List<ChatTool> = { project?.let(::projectContextTools).orEmpty() },
    /** Read at each match, so that the scoring it starts uses one snapshot. */
    private val prompts: () -> Prompts = ::configuredPrompts,
) : Disposable {
    internal val board =
        HeatBoard(
            project,
            CODE_MATCH_LABELS,
            decisions,
            completion,
            chatTools,
            openAt,
            onUseAsReference = ::pickReference,
            reference = ::currentReference,
            onFilesShown = ::applyPendingFocus,
            onStatus = ::updateControls,
        ).also { Disposer.register(this, it) }
    val component: JPanel get() = board.component
    internal val files: List<HeatFile> get() = board.run.files

    private var lastTextEditor: WeakReference<Editor>? = null
    private var pickedReference: CodeMatchReference? = null
    private var updatingReferenceText = false

    /** Where to scroll once the files in scope are shown; see [focus]. */
    private var pendingFocus: CodeMatchFocus? = null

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
                board.results()?.requestFocusInWindow()
            }
            moveDownTo { board.shownDocument() }
        }

    internal val matchButton =
        PillButton(
            "Match",
            "code-match-run",
            "Match the reference and query against every block in the current scope",
            primary = true,
        ) { matchOrStop() }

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
        val header =
            JPanel().apply {
                layout = BoxLayout(this, BoxLayout.Y_AXIS)
                border = heatHeaderBorder()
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
                        add(heatQueryRow(queryField, matchButton), BorderLayout.CENTER)
                    },
                )
                add(board.controls(scopeNoticeLabel))
            }
        component.add(header, BorderLayout.NORTH)
        component.firstFocus { board.results() ?: queryField }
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
        updateReferenceSummary()
        board.render()
    }

    fun setLoading(message: String) = board.setLoading(message)

    fun setError(message: String) = board.setError(message)

    /** Shows [files]; cached match scores carry over to unchanged blocks when reference and query match. */
    fun updateFiles(
        files: List<CodeFile>,
        scopeLabel: String? = null,
        targetLines: IntRange? = null,
        targetName: String? = null,
        scopeNotice: String? = null,
    ) = board.updateFiles(files, scopeLabel, targetLines, targetName, scopeNotice)

    /** Uses [block] as the reference, or says why its code is unavailable when the file changed since it was loaded. */
    internal fun pickReference(block: HeatBlock) {
        val reference =
            try {
                CodeMatchReference.fromBlock(block)
            } catch (e: IllegalStateException) {
                board.say(e.message)
                return
            }
        setReference(reference)
        board.say(null)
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
            setReference(reference)
            board.say(null)
        }
        pendingFocus = focus
        applyPendingFocus()
    }

    private fun applyPendingFocus() {
        val focus = pendingFocus ?: return
        if (board.shownDocument() == null) return
        pendingFocus = null
        val file = codeMatchFocusFile(files, focus)
        if (file == null) {
            board.say("${focus.path ?: "The picked code"} is not in this Code match scope.")
            return
        }
        val lines = focus.lines?.takeIf { focus.absolutePath == file.absolutePath || focus.path == file.filePath }
        board.document.reveal(file.absolutePath, lines)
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

    fun stop() = board.stop()

    internal fun isRunning() = board.run.isRunning

    private fun showSymbolPicker() {
        val blocks =
            board.run.blocks
                .sortedWith(compareBy<HeatBlock> { it.kind == null }.thenBy { it.filePath }.thenBy { it.lines.first })
        if (blocks.isEmpty()) {
            board.say("No symbols or blocks loaded in the current scope.")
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
            board.say("Open a text editor or select some code first.")
            return
        }
        setReference(captured)
        board.say(null)
    }

    private fun matchOrStop() {
        if (!board.stopScoring()) match(queryField.text)
    }

    /** Scores every block in scope against the current reference and [query]. */
    internal fun match(query: String = queryField.text) {
        if (board.run.isLoading) {
            board.say("Still loading files in scope…")
            return
        }
        val reference = currentReference()
        if (reference == null) {
            board.say("Pick a symbol or paste reference code first.")
            return
        }
        val normalized = normalizeRankQuestion(query)
        if (queryField.text != normalized) queryField.text = normalized
        board.start(codeMatchAsk(reference, normalized, prompts()))
    }

    /** Follows the board's state in this view's own controls. */
    private fun updateControls() {
        val run = board.run
        matchButton.text = if (run.isRunning) "Stop" else "Match"
        matchButton.isEnabled = run.isRunning || run.hasBlocks
        pickSymbolButton.isEnabled = run.hasBlocks
        scopeNoticeLabel.text = codeMatchScopeNotice(run.scopeLabel, run.files.size)
        scopeNoticeLabel.toolTipText = codeMatchScopeTooltip(run.scopeNotice)
    }

    private fun updateReferenceSummary() {
        val ref = currentReference()
        referenceLabel.text = ref?.displaySummary() ?: "No symbol or snippet picked yet"
        clearReferenceButton.isEnabled = ref != null
    }

    private fun referenceChanged() {
        updateReferenceSummary()
        board.say(null)
        if (board.run.reset()) board.render()
    }

    override fun dispose() = Unit
}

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
