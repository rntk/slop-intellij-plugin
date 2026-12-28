package dev.insight.context

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.WriteAction
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.LineNumberConverter
import com.intellij.openapi.editor.ScrollType
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.openapi.editor.highlighter.EditorHighlighterFactory
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.popup.JBPopup
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.util.Disposer
import com.intellij.ui.ColoredListCellRenderer
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.JBColor
import com.intellij.ui.SearchTextField
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.awt.RelativePoint
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBScrollPane
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.insight.InsightBundle
import dev.insight.linkedtext.ContextualLinkedTextNavigator
import dev.insight.linkedtext.LinkedTextPane
import dev.insight.linkedtext.openReportFile
import dev.insight.links.SymbolCandidate
import dev.insight.links.SymbolMention
import dev.insight.ui.uiCoroutineScope
import kotlinx.coroutines.cancel
import java.awt.BorderLayout
import java.awt.CardLayout
import java.awt.Component
import java.awt.event.ActionEvent
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.AbstractAction
import javax.swing.BorderFactory
import javax.swing.DefaultListModel
import javax.swing.DefaultListSelectionModel
import javax.swing.JComponent
import javax.swing.JList
import javax.swing.JPanel
import javax.swing.KeyStroke
import javax.swing.ListSelectionModel
import javax.swing.ScrollPaneConstants
import javax.swing.SwingUtilities
import javax.swing.event.DocumentEvent

/**
 * Shows the context picker at [at]: the [candidates] scopes (selecting [defaultIndex] first) with a syntax-highlighted preview of
 * the selected one, and the actions that apply to it, narrowed by a fuzzy filter that typing starts. Enter or a click on an action
 * closes the popup, then performs the action for the selected scope. [owner] is the component the picker was opened over.
 */
fun showContextPicker(
    project: Project,
    candidates: List<CodeContext>,
    defaultIndex: Int,
    origin: ContextOrigin,
    data: ContextData,
    owner: Component,
    at: RelativePoint,
): JBPopup {
    val lifetime = Disposer.newDisposable("insight-context-picker")
    lateinit var popup: JBPopup
    val picker =
        buildContextPicker(
            project,
            candidates,
            defaultIndex,
            origin,
            data,
            owner,
            lifetime,
            onNavigate = { popup.closeOk(null) },
        ) { action, request ->
            popup.closeOk(null)
            // After the popup is gone, so the action's own windows take focus from the editor and not from a closing popup.
            ApplicationManager.getApplication().invokeLater({ if (!project.isDisposed) action.perform(request) }, project.disposed)
        }
    popup =
        JBPopupFactory
            .getInstance()
            .createComponentPopupBuilder(picker.component, picker.scopes)
            .setTitle(InsightBundle.message("context.picker.title"))
            .setRequestFocus(true)
            .setFocusable(true)
            .setMovable(true)
            .setResizable(true)
            .setCancelOnClickOutside(true)
            .setCancelKeyEnabled(true)
            .createPopup()
    Disposer.register(popup, lifetime)
    popup.show(at)
    return popup
}

/**
 * Builds the picker's panel without showing it. [run] receives the action to perform and its request when the user chooses one;
 * the views and the preview editor are released with [parent].
 */
internal fun buildContextPicker(
    project: Project,
    candidates: List<CodeContext>,
    defaultIndex: Int,
    origin: ContextOrigin,
    data: ContextData,
    owner: Component?,
    parent: Disposable,
    run: (ContextAction, ContextRequest) -> Unit,
): ContextPicker = ContextPicker(project, candidates, defaultIndex, origin, data, owner, parent, {}, run)

internal fun buildContextPicker(
    project: Project,
    candidates: List<CodeContext>,
    defaultIndex: Int,
    origin: ContextOrigin,
    data: ContextData,
    owner: Component?,
    parent: Disposable,
    onNavigate: () -> Unit,
    run: (ContextAction, ContextRequest) -> Unit,
): ContextPicker = ContextPicker(project, candidates, defaultIndex, origin, data, owner, parent, onNavigate, run)

/** The picker's [component] and the parts tests and the popup reach into. */
internal class ContextPicker(
    private val project: Project,
    private val candidates: List<CodeContext>,
    defaultIndex: Int,
    private val origin: ContextOrigin,
    private val data: ContextData,
    private val owner: Component?,
    parent: Disposable,
    private val onNavigate: () -> Unit = {},
    private val run: (ContextAction, ContextRequest) -> Unit,
) {
    private val scopeModel =
        DefaultListModel<PickerRow>().apply {
            addAll(
                scopeRows(candidates) {
                    when (it) {
                        ScopeGroup.LOCAL -> InsightBundle.message("context.picker.group.local")
                        ScopeGroup.CHANGES -> InsightBundle.message("context.picker.group.changes")
                        ScopeGroup.FILES -> InsightBundle.message("context.picker.group.files")
                        ScopeGroup.SUMMARIES -> InsightBundle.message("context.picker.group.summaries")
                    }
                },
            )
        }
    private val actionModel = DefaultListModel<PickerRow>()

    /** The actions available for the selected scope, before [filter] narrows them. */
    private var available: List<ContextAction> = emptyList()

    /** Fuzzy filter over the action titles; typing in either list starts it. */
    val filter: SearchTextField =
        SearchTextField(false).apply {
            name = "insight-context-filter"
            textEditor.emptyText.text = InsightBundle.message("context.picker.filter")
            textEditor.accessibleContext.accessibleName = "Filter actions"
            textEditor.focusTraversalKeysEnabled = false
        }

    val scopes = pickerList(scopeModel, "insight-context-scopes", InsightBundle.message("context.picker.scopes"))
    val actions = pickerList(actionModel, "insight-context-actions", InsightBundle.message("context.picker.actions"))

    private fun pickerList(
        rows: DefaultListModel<PickerRow>,
        componentName: String,
        accessibleLabel: String,
    ): JBList<PickerRow> =
        object : JBList<PickerRow>(rows) {
            override fun processKeyEvent(e: KeyEvent) = typeToFilter(e) { super.processKeyEvent(it) }
        }.apply {
            name = componentName
            accessibleContext.accessibleName = accessibleLabel
            focusTraversalKeysEnabled = false
            selectionModel =
                object : DefaultListSelectionModel() {
                    init {
                        selectionMode = ListSelectionModel.SINGLE_SELECTION
                    }

                    override fun setSelectionInterval(
                        index0: Int,
                        index1: Int,
                    ) {
                        if (index1 in 0 until rows.size() && rows[index1].selectable) {
                            super.setSelectionInterval(index0, index1)
                        }
                    }
                }
            cellRenderer =
                object : ColoredListCellRenderer<PickerRow>() {
                    override fun customizeCellRenderer(
                        list: JList<out PickerRow>,
                        value: PickerRow,
                        index: Int,
                        selected: Boolean,
                        focused: Boolean,
                    ) {
                        when (value) {
                            is PickerRow.Header -> {
                                append(
                                    value.group,
                                    SimpleTextAttributes(
                                        SimpleTextAttributes.STYLE_BOLD or SimpleTextAttributes.STYLE_SMALLER,
                                        UIUtil.getContextHelpForeground(),
                                    ),
                                )
                                ipad = JBUI.insets(if (index == 0) 3 else 7, 6, 2, 0)
                            }
                            is PickerRow.Scope -> {
                                val context = candidates[value.candidateIndex]
                                append(context.label)
                                val detail =
                                    scopeDetail(
                                        context,
                                        { InsightBundle.message("context.picker.detail.lines", it) },
                                        { InsightBundle.message("context.picker.detail.files", it) },
                                    )
                                if (detail.isNotEmpty()) append("  $detail", SimpleTextAttributes.GRAYED_ATTRIBUTES)
                                ipad = JBUI.insets(2, 14, 2, 6)
                            }
                            is PickerRow.Item -> {
                                icon = value.action.icon
                                append(value.action.title)
                                ipad = JBUI.insets(2, 14, 2, 6)
                            }
                            PickerRow.Empty -> {
                                append(InsightBundle.message("context.picker.no.actions"), SimpleTextAttributes.GRAYED_ATTRIBUTES)
                                ipad = JBUI.insetsLeft(4)
                            }
                            PickerRow.NoMatch -> {
                                append(InsightBundle.message("context.picker.no.matches"), SimpleTextAttributes.GRAYED_ATTRIBUTES)
                                ipad = JBUI.insetsLeft(4)
                            }
                        }
                    }
                }
        }

    private var previewLine = 1
    private val document = EditorFactory.getInstance().createDocument("")
    val preview: EditorEx =
        (EditorFactory.getInstance().createViewer(document, project) as EditorEx).apply {
            component.name = "insight-context-preview"
            settings.apply {
                isLineNumbersShown = false
                isFoldingOutlineShown = false
                isAutoCodeFoldingEnabled = false
                isLineMarkerAreaShown = false
                isIndentGuidesShown = false
                isRightMarginShown = false
                isCaretRowShown = false
                isUseSoftWraps = false
                additionalLinesCount = 0
                additionalColumnsCount = 0
                isAdditionalPageAtBottom = false
            }
            setBorder(null)
            contentComponent.isFocusable = false
            gutter.setLineNumberConverter(
                object : LineNumberConverter {
                    override fun convert(
                        editor: Editor,
                        lineNumber: Int,
                    ) = previewLine + lineNumber - 1

                    override fun getMaxLineNumber(editor: Editor) = previewLine + editor.document.lineCount - 1
                },
            )
        }

    private val summaryScope = uiCoroutineScope(project)
    internal val summaryPreview: LinkedTextPane =
        LinkedTextPane(project, summaryScope).apply {
            name = "insight-context-summary-preview"
            border = JBUI.Borders.empty(8, 10)
        }
    private val summaryScrollPane =
        JBScrollPane(summaryPreview).apply {
            border = JBUI.Borders.empty()
            horizontalScrollBarPolicy = ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER
            verticalScrollBarPolicy = ScrollPaneConstants.VERTICAL_SCROLLBAR_AS_NEEDED
            background = UIUtil.getListBackground()
            viewport.background = UIUtil.getListBackground()
        }
    private val previewCards = CardLayout()
    private val previewPane =
        JPanel(previewCards).apply {
            preferredSize = JBUI.size(540, 270)
            border = BorderFactory.createLineBorder(JBColor.border())
            add(preview.component, PREVIEW_CODE)
            add(summaryScrollPane, PREVIEW_SUMMARY)
        }
    internal var isShowingSummaryPreview: Boolean = false
        private set

    val component: JPanel =
        JPanel(BorderLayout(0, JBUI.scale(8))).apply {
            name = "insight-context-picker"
            border = JBUI.Borders.empty(8)
            val scopePane =
                JBScrollPane(scopes).apply {
                    preferredSize = JBUI.size(284, 270)
                    border = BorderFactory.createLineBorder(JBColor.border())
                }
            val top =
                JPanel(BorderLayout(JBUI.scale(8), 0)).apply {
                    add(scopePane, BorderLayout.WEST)
                    add(previewPane, BorderLayout.CENTER)
                }
            val actionPane =
                JBScrollPane(actions).apply {
                    preferredSize = JBUI.size(0, 156)
                    border = BorderFactory.createLineBorder(JBColor.border())
                }
            val bottom =
                JPanel(BorderLayout(0, JBUI.scale(4))).apply {
                    add(filter, BorderLayout.NORTH)
                    add(actionPane, BorderLayout.CENTER)
                }
            add(top, BorderLayout.CENTER)
            add(bottom, BorderLayout.SOUTH)
            toolTipText = InsightBundle.message("context.picker.hint")
        }

    val selectedContext: CodeContext? get() = (scopes.selectedValue as? PickerRow.Scope)?.let { candidates[it.candidateIndex] }
    val selectedAction: ContextAction? get() = (actions.selectedValue as? PickerRow.Item)?.action

    /** The actions listed for the selected scope, in menu order. */
    val listedActions: List<ContextAction> get() =
        (0 until actionModel.size()).mapNotNull {
            (actionModel.getElementAt(it) as? PickerRow.Item)?.action
        }

    init {
        Disposer.register(parent) {
            summaryScope.cancel()
            if (!preview.isDisposed) EditorFactory.getInstance().releaseEditor(preview)
        }
        scopes.addListSelectionListener { if (!it.valueIsAdjusting) showSelectedScope() }
        filter.addDocumentListener(
            object : DocumentAdapter() {
                override fun textChanged(e: DocumentEvent) = showActions(keepSelection = false)
            },
        )
        installKeys()
        actions.addMouseListener(
            object : MouseAdapter() {
                override fun mouseClicked(e: MouseEvent) {
                    if (!SwingUtilities.isLeftMouseButton(e)) return
                    val index = actions.locationToIndex(e.point)
                    if (index < 0 || actions.getCellBounds(index, index)?.contains(e.point) != true) return
                    if (actionModel.getElementAt(index) !is PickerRow.Item) return
                    actions.selectedIndex = index
                    runSelected()
                }
            },
        )
        if (candidates.isNotEmpty()) {
            selectScope(defaultIndex.coerceIn(0, candidates.lastIndex))
        } else {
            showSelectedScope()
        }
    }

    /** Selects the scope at [index] and lists its actions. */
    fun selectScope(index: Int) {
        val row = scopeModel.indexOf(PickerRow.Scope(index))
        if (row >= 0) scopes.selectRow(row)
    }

    /** Performs the selected action for the selected scope through the popup's [run]; false when there is none. */
    fun runSelected(): Boolean {
        val action = selectedAction ?: return false
        val context = selectedContext ?: return false
        run(action, requestFor(context))
        return true
    }

    fun focusActions() {
        if (selectedAction == null) selectFirstAction()
        actions.requestFocusInWindow()
    }

    fun focusScopes() {
        scopes.requestFocusInWindow()
    }

    private fun requestFor(context: CodeContext) = ContextRequest(project, context, candidates, origin, reviewDataFor(context, data), owner)

    private fun showSelectedScope() {
        val context = selectedContext
        showPreview(context)
        available = if (context == null) emptyList() else ContextActionRegistry.getInstance().actions(requestFor(context))
        showActions(keepSelection = true)
    }

    /**
     * Lists the [available] actions that match the filter. A scope change keeps the chosen action when it is still listed; a filter
     * change selects the best match.
     */
    private fun showActions(keepSelection: Boolean) {
        val previous = selectedAction?.id
        actions.clearSelection()
        actionModel.clear()
        val matches = filterActions(available, filter.text)
        actionModel.addAll(matches.rows)

        fun indexOf(id: String?) =
            id?.let {
                (0 until actionModel.size()).firstOrNull {
                    (actionModel.getElementAt(it) as? PickerRow.Item)?.action?.id ==
                        id
                }
            }
        val target = (if (keepSelection) indexOf(previous) else null) ?: indexOf(matches.best?.id)
        if (target != null) {
            actions.selectRow(target)
        } else {
            selectFirstAction()
        }
    }

    /** Appends [typed] to the filter and moves focus there, so typing in a list starts filtering. */
    private fun startFilter(typed: Char) {
        filter.text += typed
        filter.textEditor.requestFocusInWindow()
    }

    private fun selectFirstAction() {
        val first = (0 until actionModel.size()).firstOrNull { actionModel.getElementAt(it) is PickerRow.Item } ?: return
        actions.selectRow(first)
    }

    private fun summaryNavigator(context: CodeContext): ContextualLinkedTextNavigator =
        object : ContextualLinkedTextNavigator {
            override fun contextFiles(): List<String> = context.files

            override fun defaultFile(): String? = context.path

            override fun extraFiles(): List<String> = context.files

            override fun openFile(
                path: String,
                absolutePath: String?,
                lines: IntRange?,
                column: Int?,
            ) {
                onNavigate()
                ApplicationManager.getApplication().invokeLater({
                    if (!project.isDisposed) openReportFile(project, path, lines, column, absolutePath = absolutePath)
                }, project.disposed)
            }

            override fun openDeclaration(
                declaration: SymbolCandidate,
                mention: SymbolMention,
            ) {
                onNavigate()
                ApplicationManager.getApplication().invokeLater({
                    if (!project.isDisposed) {
                        openReportFile(
                            project,
                            declaration.path,
                            declaration.line..declaration.line,
                            declaration.column,
                            absolutePath = declaration.absolutePath,
                        )
                    }
                }, project.disposed)
            }
        }

    private fun showPreview(context: CodeContext?) {
        if (context?.kind == ContextScopeKind.SUMMARY) {
            isShowingSummaryPreview = true
            summaryPreview.navigator = summaryNavigator(context)
            summaryPreview.markdown = context.text
            summaryPreview.caretPosition = 0
            summaryScrollPane.verticalScrollBar.value = 0
            previewCards.show(previewPane, PREVIEW_SUMMARY)
            previewPane.revalidate()
            previewPane.repaint()
            return
        }
        isShowingSummaryPreview = false
        previewCards.show(previewPane, PREVIEW_CODE)
        previewLine = context?.let(::previewFirstLine) ?: 1
        preview.settings.isLineNumbersShown = context != null && previewFirstLine(context) != null
        val previewText = context?.let(::previewText).orEmpty()
        if (!previewText.contentEquals(document.immutableCharSequence)) {
            WriteAction.run<RuntimeException> { document.setText(previewText) }
        }
        val type = FileTypeManager.getInstance().getFileTypeByFileName(context?.let(::previewFileName) ?: "context.txt")
        preview.highlighter = EditorHighlighterFactory.getInstance().createEditorHighlighter(project, type)
        preview.caretModel.moveToOffset(0)
        preview.scrollingModel.scrollTo(preview.offsetToLogicalPosition(0), ScrollType.RELATIVE)
        preview.component.revalidate()
        preview.component.repaint()
    }

    private fun JBList<PickerRow>.selectRow(index: Int) {
        selectedIndex = index
        if (index > 0 && model.getElementAt(index - 1) is PickerRow.Header) ensureIndexIsVisible(index - 1)
        ensureIndexIsVisible(index)
    }

    private fun JBList<PickerRow>.moveSelection(delta: Int) {
        var index = selectedIndex
        do index += delta while (index in 0 until model.size && !model.getElementAt(index).selectable)
        if (index in 0 until model.size) selectRow(index)
    }

    private fun JBList<PickerRow>.selectEdge(first: Boolean) {
        val range = if (first) (0 until model.size) else (model.size - 1 downTo 0)
        range.firstOrNull { model.getElementAt(it).selectable }?.let { selectRow(it) }
    }

    private fun JBList<PickerRow>.movePage(direction: Int) {
        if (model.size == 0) return
        val step = visibleRowCount.coerceAtLeast(1)
        var target =
            if (selectedIndex < 0) {
                if (direction > 0) 0 else model.size - 1
            } else {
                (selectedIndex + direction * step).coerceIn(0, model.size - 1)
            }
        while (target in 0 until model.size && !model.getElementAt(target).selectable) {
            target += direction
        }
        if (target !in 0 until model.size) {
            target =
                if (direction > 0) {
                    (model.size - 1 downTo 0).firstOrNull { model.getElementAt(it).selectable } ?: return
                } else {
                    (0 until model.size).firstOrNull { model.getElementAt(it).selectable } ?: return
                }
        }
        selectRow(target)
    }

    private fun installKeys() {
        for (list in listOf(scopes, actions)) {
            list.bindKey("UP") { list.moveSelection(-1) }
            list.bindKey("DOWN") { list.moveSelection(1) }
            list.bindKey("PAGE_UP") { list.movePage(-1) }
            list.bindKey("PAGE_DOWN") { list.movePage(1) }
            list.bindKey("HOME") { list.selectEdge(first = true) }
            list.bindKey("END") { list.selectEdge(first = false) }
        }
        scopes.bindKey("TAB") { focusActions() }
        scopes.bindKey("RIGHT") { focusActions() }
        scopes.bindKey("ENTER") { runSelected() }
        actions.bindKey("LEFT") { focusScopes() }
        actions.bindKey("shift TAB") { focusScopes() }
        actions.bindKey("TAB") { focusScopes() }
        actions.bindKey("ENTER") { runSelected() }
        filter.textEditor.apply {
            bindKey("UP") { this@ContextPicker.actions.moveSelection(-1) }
            bindKey("DOWN") { this@ContextPicker.actions.moveSelection(1) }
            bindKey("PAGE_UP") { this@ContextPicker.actions.movePage(-1) }
            bindKey("PAGE_DOWN") { this@ContextPicker.actions.movePage(1) }
            bindKey("HOME") { this@ContextPicker.actions.selectEdge(first = true) }
            bindKey("END") { this@ContextPicker.actions.selectEdge(first = false) }
            bindKey("ENTER") { runSelected() }
            bindKey("TAB") { focusScopes() }
            bindKey("shift TAB") { focusScopes() }
        }
    }

    /**
     * Sends a printable character typed in a list to the filter, before the list's own prefix navigation sees it; passes other
     * events to [process].
     */
    internal fun typeToFilter(
        e: KeyEvent,
        process: (KeyEvent) -> Unit,
    ) {
        val c = e.keyChar
        if (e.id != KeyEvent.KEY_TYPED ||
            c == KeyEvent.CHAR_UNDEFINED ||
            Character.isISOControl(c) ||
            e.isControlDown ||
            e.isAltDown ||
            e.isMetaDown
        ) {
            return process(e)
        }
        e.consume()
        startFilter(c)
    }

    private companion object {
        const val PREVIEW_CODE = "code"
        const val PREVIEW_SUMMARY = "summary"
    }
}

private fun JComponent.bindKey(
    stroke: String,
    action: () -> Unit,
) {
    val key = KeyStroke.getKeyStroke(stroke) ?: error("Unknown key stroke $stroke")
    val name = "insight-context-key-$stroke"
    getInputMap(JComponent.WHEN_FOCUSED).put(key, name)
    actionMap.put(
        name,
        object : AbstractAction() {
            override fun actionPerformed(e: ActionEvent?) = action()
        },
    )
}
