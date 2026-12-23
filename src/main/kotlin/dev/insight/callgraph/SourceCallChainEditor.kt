package dev.insight.callgraph

import com.intellij.codeInsight.hint.HintManager
import com.intellij.openapi.actionSystem.ActionGroup
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.ReadConstraint
import com.intellij.openapi.application.asContextElement
import com.intellij.openapi.application.constrainedReadAction
import com.intellij.openapi.application.readAction
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.ScrollType
import com.intellij.openapi.editor.event.EditorMouseEvent
import com.intellij.openapi.editor.event.EditorMouseListener
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.openapi.editor.highlighter.EditorHighlighterFactory
import com.intellij.openapi.editor.markup.HighlighterLayer
import com.intellij.openapi.editor.markup.HighlighterTargetArea
import com.intellij.openapi.editor.markup.TextAttributes
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditor
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.FileEditorPolicy
import com.intellij.openapi.fileEditor.FileEditorProvider
import com.intellij.openapi.fileEditor.FileEditorState
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectFileIndex
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.util.UserDataHolderBase
import com.intellij.openapi.util.text.StringUtil
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.wm.StatusBar
import com.intellij.platform.ide.progress.withBackgroundProgress
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.SmartPointerManager
import com.intellij.psi.SmartPsiElementPointer
import com.intellij.testFramework.LightVirtualFile
import com.intellij.ui.JBColor
import com.intellij.ui.awt.RelativePoint
import com.intellij.ui.components.JBScrollPane
import com.intellij.util.ui.JBUI
import dev.insight.InsightBundle
import dev.insight.context.ContextOrigin
import dev.insight.context.captureEditorPick
import dev.insight.context.installContextKeys
import dev.insight.context.prepareContextPicker
import dev.insight.context.showElementContext
import dev.insight.core.openInEditor
import dev.insight.core.readSynchronously
import dev.insight.graph.CallDirection
import dev.insight.graph.CallGraphEdge
import dev.insight.graph.CallGraphResult
import dev.insight.graph.SymbolKind
import dev.insight.graph.hierarchy
import dev.insight.ui.childSupervisorScope
import dev.insight.ui.firstFocus
import dev.insight.ui.focusTarget
import dev.insight.ui.keepFocusWithin
import dev.insight.ui.runOnEdtWithWriteIntent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Point
import java.awt.Rectangle
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.awt.event.InputEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.beans.PropertyChangeListener
import javax.swing.BoxLayout
import javax.swing.DefaultComboBoxModel
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JMenuItem
import javax.swing.JPanel
import javax.swing.JPopupMenu
import javax.swing.Scrollable
import javax.swing.SwingConstants

class SourceCallChainFile(
    result: CallGraphResult,
    chain: SourceCallChain,
    val rootName: String,
) : LightVirtualFile("Side by side: $rootName") {
    internal class Content(
        val result: CallGraphResult,
        val chain: SourceCallChain,
    )

    /**
     * The project graph shown in this tab; null once its last editor closed. The IDE's recent-file and navigation history
     * keeps closed files alive, so a closed tab must not keep a whole-project call graph with it.
     */
    @Volatile internal var content: Content? = Content(result, chain)
        private set

    /** Editors showing this file; EDT only. */
    private var editors = 0

    internal fun acquire(): Content {
        editors++
        return checkNotNull(content) { "Side-by-side tab was already released" }
    }

    internal fun release(project: Project) {
        if (--editors > 0) return
        // Moving a tab to another window disposes its editor before reopening it; release only a tab that stays closed.
        ApplicationManager.getApplication().invokeLater {
            if (editors == 0 && (project.isDisposed || !FileEditorManager.getInstance(project).isFileOpen(this))) {
                content = null
                setValid(false)
                if (!project.isDisposed) project.service<CallGraphService>().releaseProjectWhenUnused()
            }
        }
    }
}

fun openSourceCallChain(
    project: Project,
    result: CallGraphResult,
    chain: SourceCallChain,
    name: String,
) {
    SourceCallChainFile(result, chain, name).openInEditor(project)
}

/**
 * Searchable action on the symbol at the caret, the symbol referenced at the caret, or the selected declaration.
 * Inside a parameter or local variable, it acts on the declaration around it.
 */
abstract class GraphSymbolAction : AnAction() {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        val project = e.project
        e.presentation.isEnabledAndVisible = project != null && target(e)?.let { inContent(project, it) } == true
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val element = target(e) ?: return
        perform(e, project, SmartPointerManager.getInstance(project).createSmartPsiElementPointer(element))
    }

    protected abstract fun perform(
        e: AnActionEvent,
        project: Project,
        pointer: SmartPsiElementPointer<PsiElement>,
    )

    private fun target(e: AnActionEvent): PsiElement? {
        e.getData(CommonDataKeys.PSI_ELEMENT)?.let(::declaration)?.let { return it }
        val file = e.getData(CommonDataKeys.PSI_FILE) ?: return null
        val offset = e.getData(CommonDataKeys.CARET)?.offset ?: return null
        return declaration(file.findElementAt(offset) ?: return null)
    }

    /** The innermost declaration around [element] that the call graph can show. */
    private fun declaration(element: PsiElement): PsiElement? {
        var current: PsiElement? = element.navigationElement
        while (current != null && current !is PsiFile) {
            if (ProjectGraphAnalyzer.kind(current) in CHART_KINDS) return current
            current = current.parent
        }
        return null
    }

    /** Project content only. */
    private fun inContent(
        project: Project,
        element: PsiElement,
    ): Boolean = element.containingFile?.virtualFile?.let { ProjectFileIndex.getInstance(project).isInContent(it) } == true

    private companion object {
        val CHART_KINDS = setOf(SymbolKind.FUNCTION, SymbolKind.CLASS, SymbolKind.PROPERTY, SymbolKind.SYMBOL)
    }
}

/**
 * Opens the symbol and what it calls side by side.
 * Reuses the last project call graph while the code is unchanged, otherwise builds one in the background.
 */
class OpenSideBySideAction : GraphSymbolAction() {
    override fun perform(
        e: AnActionEvent,
        project: Project,
        pointer: SmartPsiElementPointer<PsiElement>,
    ) {
        val editor = e.getData(CommonDataKeys.EDITOR)
        val service = project.service<CallGraphService>()

        fun showNotice(text: String) {
            if (project.isDisposed) return
            if (editor != null && !editor.isDisposed) {
                HintManager.getInstance().showInformationHint(editor, text)
            } else {
                StatusBar.Info.set(text, project)
            }
        }
        service.scope.launch(Dispatchers.EDT) {
            try {
                val built = service.currentProject()
                val found =
                    withBackgroundProgress(project, "Preparing source call chain") {
                        withContext(Dispatchers.Default) {
                            val node =
                                readAction {
                                    val element = pointer.element ?: return@readAction null
                                    val path = element.containingFile?.virtualFile?.path
                                    built.graph.nodes.firstOrNull {
                                        ProgressManager.checkCanceled()
                                        it.filePath == path && built.pointers.getOrNull(it.id)?.element == element
                                    }
                                } ?: return@withContext null
                            built.graph.hierarchy().sourceCallChain(node.id) to node.name
                        }
                    }
                if (found == null) {
                    showNotice("This symbol is not in the call graph.")
                    return@launch
                }
                openSourceCallChain(project, built, found.first, found.second)
            } catch (e: CancellationException) {
                ensureActive()
                showNotice("Side-by-side view cancelled. Choose Side by side to retry.")
                throw e
            } finally {
                // Keeps the graph only while a side-by-side tab shows it, e.g. not after "not in the call graph".
                service.releaseProjectWhenUnused()
            }
        }
    }
}

class SourceCallChainEditorProvider :
    FileEditorProvider,
    DumbAware {
    override fun accept(
        project: Project,
        file: VirtualFile,
    ) = file is SourceCallChainFile && file.content != null

    override fun createEditor(
        project: Project,
        file: VirtualFile,
    ): FileEditor = SourceCallChainEditor(project, file as SourceCallChainFile)

    override fun getEditorTypeId() = "insight-source-call-chain"

    override fun getPolicy() = FileEditorPolicy.HIDE_DEFAULT_EDITOR
}

private class SourceCallChainEditor(
    private val project: Project,
    private val file: SourceCallChainFile,
) : UserDataHolderBase(),
    FileEditor {
    private val panel = SourceCallChainPanel(project, file, file.acquire())

    override fun getComponent(): JComponent = panel

    override fun getPreferredFocusedComponent(): JComponent = panel.focusTarget() ?: panel.choice

    override fun getName() = "Side by Side"

    override fun getFile(): VirtualFile = file

    override fun setState(state: FileEditorState) = Unit

    override fun isModified() = false

    override fun isValid() = file.isValid

    override fun addPropertyChangeListener(listener: PropertyChangeListener) = Unit

    override fun removePropertyChangeListener(listener: PropertyChangeListener) = Unit

    override fun dispose() {
        try {
            panel.dispose()
        } finally {
            file.release(project)
        }
    }
}

/**
 * Full source documents, using the IDE's editors, highlighters, colour scheme and line numbering.
 * Opens with a few callers and called functions; more are added on request, here or in a new tab.
 */
internal class SourceCallChainPanel(
    private val project: Project,
    private val file: SourceCallChainFile,
    content: SourceCallChainFile.Content,
) : JPanel(BorderLayout()) {
    private val result = content.result
    private val graph = content.result.graph
    private val index = CallIndex(graph)
    private val hierarchy by lazy { graph.hierarchy() }
    private val nodesByPath by lazy { graph.nodes.groupBy({ it.filePath }, { it.id }) }

    /** The shown columns; grows and shrinks as functions are opened and closed. */
    private var chain = content.chain
    private var numbers = emptyMap<Int, Int>()
    private var calls = emptyMap<Int, List<CallGraphEdge>>()
    private var calledBy = emptyMap<Int, List<CallGraphEdge>>()

    /** The first column of the selected symbol itself; its callers are to the left. */
    private val start = chain.nodes.indexOfFirst { chain.depths[it] == 0 }.coerceAtLeast(0)
    val choice = ComboBox<String>()

    /** True while the function picker is refilled, so it does not navigate. */
    private var syncing = false
    private val summary = JLabel()
    private val columnWidth = JBUI.scale(520)
    private val columns =
        object : JPanel(), Scrollable {
            override fun getPreferredScrollableViewportSize() = preferredSize

            override fun getScrollableUnitIncrement(
                visibleRect: Rectangle,
                orientation: Int,
                direction: Int,
            ) = JBUI.scale(40)

            override fun getScrollableBlockIncrement(
                visibleRect: Rectangle,
                orientation: Int,
                direction: Int,
            ) = columnWidth

            override fun getScrollableTracksViewportWidth() = false

            override fun getScrollableTracksViewportHeight() = true
        }.apply { layout = BoxLayout(this, BoxLayout.X_AXIS) }
    private val scroll = JBScrollPane(columns)
    private val panes = hashMapOf<Int, SourceColumn>()
    private var disposed = false

    /** Resolves symbols off the EDT; cancelled with the panel. */
    private val scope = project.service<CallGraphService>().scope.childSupervisorScope()

    /** Viewport changes are ignored until the view first scrolls to [start], so callers are not loaded first. */
    private var anchored = start == 0

    init {
        border = JBUI.Borders.empty(8)
        firstFocus { chain.nodes.getOrNull(choice.selectedIndex)?.let { panes[it]?.sourceFocus() } }
        add(
            JPanel(BorderLayout(0, JBUI.scale(4))).apply {
                add(summary, BorderLayout.NORTH)
                add(
                    JPanel(FlowLayout(FlowLayout.LEFT)).apply {
                        add(JLabel("Go to function:"))
                        add(choice)
                        add(JButton("Previous").apply { addActionListener { move(-1) } })
                        add(JButton("Next").apply { addActionListener { move(1) } })
                    },
                    BorderLayout.CENTER,
                )
                add(
                    JLabel(
                        "<html>Callers are on the left, called functions on the right. Follow ← Called by and " +
                            "Calls → links, or show more with + links. " +
                            "In the source, Ctrl/Cmd+click a function to show it here, or right-click it to show its callers or calls here or in a new tab.</html>",
                    ),
                    BorderLayout.SOUTH,
                )
            },
            BorderLayout.NORTH,
        )
        rebuild()
        if (panes.isEmpty()) {
            add(JLabel("No functions or calls were found in this node."), BorderLayout.CENTER)
        } else {
            add(scroll, BorderLayout.CENTER)
        }
        add(
            JLabel(
                "Source uses current file contents. Call relationships are a graph snapshot; reopen after edits.",
            ),
            BorderLayout.SOUTH,
        )
        if (panes.isNotEmpty()) choice.selectedIndex = start
        choice.addActionListener { if (!syncing) chain.nodes.getOrNull(choice.selectedIndex)?.let(::reveal) }
        scroll.viewport.addChangeListener { if (anchored) updateVisibleEditors() }
        // Open on the selected symbol: scroll past its callers once the viewport has a size.
        if (!anchored) {
            scroll.viewport.addComponentListener(
                object : ComponentAdapter() {
                    override fun componentResized(e: ComponentEvent) {
                        if (scroll.viewport.width <= 0) return
                        scroll.viewport.removeComponentListener(this)
                        anchored = true
                        reveal(chain.nodes[start])
                    }
                },
            )
        }
        // Only nearby columns own editors. More are loaded while scrolling.
        updateVisibleEditors(start * columnWidth)
    }

    /** Lays out the columns of [chain], reusing existing columns and their editors. */
    private fun rebuild() {
        numbers = chain.nodes.mapIndexed { index, id -> id to index + 1 }.toMap()
        calls = chain.edges.groupBy { it.caller }
        calledBy = chain.edges.groupBy { it.callee }
        columns.removeAll()
        chain.nodes.forEach { id -> columns.add(panes.getOrPut(id) { SourceColumn(id) }.apply { refresh() }) }
        summary.text = chainSummary(file.rootName, chain)
        syncing = true
        choice.model = DefaultComboBoxModel(chain.nodes.map { "${numbers.getValue(it)}. ${graph.nodes[it].name}" }.toTypedArray())
        syncing = false
        columns.revalidate()
        columns.repaint()
    }

    /** Replaces the shown columns with [next] and scrolls to [focus]. */
    private fun show(
        next: SourceCallChain,
        focus: Int,
    ) = keepFocusWithin(this) { showColumns(next, focus) }

    private fun showColumns(
        next: SourceCallChain,
        focus: Int,
    ) {
        if (disposed || next == chain) return reveal(focus)
        val shown = next.nodes.toHashSet()
        val removed = chain.nodes.filter { it !in shown }
        chain = next
        runOnEdtWithWriteIntent { removed.forEach { panes.remove(it)?.release() } }
        rebuild()
        // Lay out the new columns now so the scroll target is where the column will be.
        scroll.validate()
        reveal(focus)
    }

    private fun expand(
        id: Int,
        direction: CallDirection,
    ) = show(chain.expand(index, id, direction), id)

    /** Shows [id] next to the column [near] if needed, then adds its callers or called functions. */
    private fun showAround(
        id: Int,
        near: Int,
        direction: CallDirection,
    ) = show(chain.add(index, id, near).expand(index, id, direction), id)

    private fun close(id: Int) {
        val at = chain.nodes.indexOf(id)
        val next = chain.remove(index, id)
        next.nodes.getOrNull(at.coerceAtMost(next.nodes.lastIndex))?.let { show(next, it) }
    }

    private fun openTab(
        id: Int,
        direction: CallDirection,
    ) {
        val name = graph.nodes[id].name
        val title = chainTabTitle(name, direction)
        openSourceCallChain(project, result, hierarchy.sourceCallChain(id, direction = direction, index = index), title)
    }

    private fun move(delta: Int) {
        if (chain.nodes.isNotEmpty()) choice.selectedIndex = movedColumn(choice.selectedIndex, delta, chain.nodes.size)
    }

    private fun reveal(id: Int) {
        val index = chain.nodes.indexOf(id)
        if (index < 0) return
        columns.scrollRectToVisible(Rectangle(index * columnWidth, 0, columnWidth, columns.height.coerceAtLeast(1)))
        updateVisibleEditors()
        panes[id]?.focusFunction()
        if (choice.selectedIndex != index) choice.selectedIndex = index
    }

    private fun updateVisibleEditors(left: Int = scroll.viewport.viewPosition.x) = keepFocusWithin(this) { loadVisibleEditors(left) }

    private fun loadVisibleEditors(left: Int) {
        if (disposed) return
        val right =
            left +
                scroll.viewport.extentSize.width
                    .coerceAtLeast(columnWidth)
        runOnEdtWithWriteIntent {
            chain.nodes.forEachIndexed { index, id ->
                val pane = panes[id] ?: return@forEachIndexed
                if (columnNearViewport(index, columnWidth, left, right)) {
                    pane.load()
                } else {
                    pane.release()
                }
            }
        }
    }

    /**
     * The application graph symbol referenced at [offset], or else the one declared around it. [offset] belongs to the
     * document text at [stamp]; it is resolved only against PSI committed from that text, and an edit since then drops it.
     */
    private suspend fun symbolAt(
        document: Document,
        offset: Int,
        stamp: Long,
    ): Int? =
        constrainedReadAction(ReadConstraint.inSmartMode(project), ReadConstraint.withDocumentsCommitted(project)) {
            if (document.modificationStamp != stamp) return@constrainedReadAction null
            val psi = PsiDocumentManager.getInstance(project).getPsiFile(document) ?: return@constrainedReadAction null
            val reference = psi.findReferenceAt(offset)
            // A reference to library code or a local variable is not a graph symbol; do not fall back to the enclosing one.
            if (reference != null) {
                reference.resolve()?.let { graphNode(it, enclosing = false) }
            } else {
                psi.findElementAt(offset)?.let { graphNode(it, enclosing = true) }
            }
        }

    /** Finds the symbol at [offset] in smart mode off the EDT, then calls [then] on the EDT unless the panel was disposed. */
    private fun withSymbolAt(
        document: Document,
        offset: Int,
        then: (Int?) -> Unit,
    ) {
        val stamp = document.modificationStamp
        scope.launch {
            val target = symbolAt(document, offset, stamp)
            withContext(Dispatchers.EDT) { if (!disposed) then(target) }
        }
    }

    private fun graphNode(
        element: PsiElement,
        enclosing: Boolean,
    ): Int? {
        var current: PsiElement? = ProjectGraphAnalyzer.source(element)
        while (current != null && current !is PsiFile) {
            ProjectGraphAnalyzer.key(current)?.let { key ->
                nodesByPath[key.first]
                    .orEmpty()
                    .firstOrNull { id ->
                        result.pointers
                            .getOrNull(id)
                            ?.element
                            ?.let(ProjectGraphAnalyzer::key) == key
                    }?.let { return it }
                if (!enclosing) return null
            }
            current = current.parent
        }
        return null
    }

    private fun symbolMenu(
        target: Int?,
        near: Int,
        anchor: RelativePoint? = null,
        source: ViewerSource? = null,
    ): JPopupMenu =
        JPopupMenu().apply {
            fun item(
                text: String,
                enabled: Boolean = true,
                action: () -> Unit,
            ) = add(
                JMenuItem(text).apply {
                    isEnabled = enabled
                    addActionListener { action() }
                },
            )

            // The editor's own actions stay reachable at the end of the menu, as in the other embedded viewers.
            fun editorActions() {
                val viewer = source ?: return
                val group =
                    ActionManager.getInstance().getAction(viewer.editor.contextMenuGroupId ?: "EditorPopupMenu") as? ActionGroup ?: return
                addSeparator()
                item("Editor actions…") {
                    val at = anchor ?: RelativePoint.getCenterOf(viewer.editor.contentComponent)
                    ActionManager
                        .getInstance()
                        .createActionPopupMenu("InsightSourceCallChain", group)
                        .apply { setTargetComponent(viewer.editor.contentComponent) }
                        .component
                        .show(at.component, at.originalPoint.x, at.originalPoint.y)
                }
            }
            val element =
                target?.let {
                    result.pointers
                        .getOrNull(it)
                        ?.element
                }
            if (source != null) {
                item(InsightBundle.message("action.Insight.PickContext.text")) { showEditorContext(source, anchor) }
            }
            if (target == null) {
                item("No application graph function here", enabled = false) {}
                editorActions()
                return@apply
            }
            if (element != null) {
                val label =
                    if (source == null) {
                        InsightBundle.message("action.Insight.PickContext.text")
                    } else {
                        "Context for ${graph.nodes[target].name}…"
                    }
                item(label) {
                    val at = anchor ?: RelativePoint.getCenterOf(this@SourceCallChainPanel)
                    showElementContext(project, element, this@SourceCallChainPanel, at)
                }
            }
            val name = graph.nodes[target].name
            val hasCallers = index.callers(target).isNotEmpty()
            val hasCallees = index.callees(target).isNotEmpty()
            val number = numbers[target]
            if (number != null) {
                item("Go to $number. $name") { reveal(target) }
            } else {
                item("Show $name here") { show(chain.add(index, target, near), target) }
            }
            item("Show callers of $name here", hasCallers) { showAround(target, near, CallDirection.CALLERS) }
            item("Show functions $name calls here", hasCallees) { showAround(target, near, CallDirection.CALLEES) }
            addSeparator()
            item("Open $name side by side in new tab") { openTab(target, CallDirection.BOTH) }
            item("Open callers of $name in new tab", hasCallers) { openTab(target, CallDirection.CALLERS) }
            item("Open functions $name calls in new tab", hasCallees) { openTab(target, CallDirection.CALLEES) }
            editorActions()
        }

    /** The read-only source viewer a menu or picker was opened from. */
    private class ViewerSource(
        val editor: EditorEx,
        val file: VirtualFile,
    )

    /** Opens the Context picker for the viewer's caret or selection, which also lists the function around it. */
    private fun showEditorContext(
        source: ViewerSource,
        anchor: RelativePoint?,
    ) {
        val at = anchor ?: RelativePoint.getCenterOf(source.editor.contentComponent)
        val build = captureEditorPick(project, ContextOrigin.EDITOR, source.editor, source.file)
        prepareContextPicker(project, source.editor.contentComponent, at) { build() }
    }

    /** Opens the symbol menu of the function around [viewer]'s caret, anchored at [at] or at the caret. */
    private fun showViewerMenu(
        source: ViewerSource,
        id: Int,
        at: RelativePoint,
    ) {
        val viewer = source.editor
        withSymbolAt(viewer.document, viewer.caretModel.offset) { target ->
            val component = viewer.contentComponent
            if (component.isShowing) {
                val point = at.getPoint(component)
                symbolMenu(target, id, at, source).show(component, point.x, point.y)
            }
        }
    }

    /** The caret's cell in the viewer's content component, to anchor keyboard-opened popups. */
    private fun caretBounds(viewer: EditorEx): Rectangle {
        val point = viewer.visualPositionToXY(viewer.caretModel.visualPosition)
        return Rectangle(point.x, point.y, 1, viewer.lineHeight)
    }

    /**
     * Right-click and the menu keys on a header or link [component] open the symbol menu of function [target], which starts with
     * Context…; the Context shortcut opens the picker for it directly. [near] is the column new columns are added next to.
     */
    private fun installNodeMenu(
        component: JComponent,
        target: () -> Int,
        near: Int,
    ) {
        component.addMouseListener(
            object : MouseAdapter() {
                override fun mousePressed(e: MouseEvent) = popup(e)

                override fun mouseReleased(e: MouseEvent) = popup(e)

                private fun popup(e: MouseEvent) {
                    if (!e.isPopupTrigger) return
                    symbolMenu(target(), near, RelativePoint(e)).show(component, e.x, e.y)
                    e.consume()
                }
            },
        )
        if (!component.isFocusable) return
        installContextKeys(
            component,
            showMenu = { at -> symbolMenu(target(), near, at).show(at.component, at.originalPoint.x, at.originalPoint.y) },
            showPicker = { at ->
                showElementContext(
                    project,
                    result.pointers
                        .getOrNull(target())
                        ?.element,
                    this@SourceCallChainPanel,
                    at,
                )
            },
        )
    }

    fun dispose() {
        disposed = true
        scope.cancel()
        panes.values.forEach { it.release() }
    }

    private inner class SourceColumn(
        private val id: Int,
    ) : JPanel(BorderLayout(0, JBUI.scale(4))) {
        private val node = graph.nodes[id]
        private var editor: Editor? = null
        private var loaded = false
        private var loadJob: Job? = null
        private var focusRequested = false
        private var verticalOffset: Int? = null
        private var horizontalOffset = 0
        private val title = JLabel()
        private val closeButton =
            JButton("Close").apply {
                toolTipText = "Remove this column"
                addActionListener { close(id) }
                installNodeMenu(this, { id }, id)
            }
        private val links = JPanel().apply { layout = BoxLayout(this, BoxLayout.Y_AXIS) }
        private val body = JPanel(BorderLayout()).apply { add(JLabel("Source loads when this column is visible.")) }

        init {
            preferredSize = Dimension(columnWidth, JBUI.scale(600))
            minimumSize = Dimension(columnWidth, 0)
            maximumSize = Dimension(columnWidth, Int.MAX_VALUE)
            add(
                JPanel(BorderLayout(0, JBUI.scale(4))).apply {
                    installNodeMenu(this, { id }, id)
                    installNodeMenu(title, { id }, id)
                    add(title, BorderLayout.NORTH)
                    add(
                        JLabel(node.location).apply {
                            toolTipText = node.filePath
                            installNodeMenu(this, { id }, id)
                        },
                        BorderLayout.CENTER,
                    )
                    add(
                        JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(4), 0)).apply {
                            installNodeMenu(this, { id }, id)
                            add(
                                JButton("Open source").apply {
                                    addActionListener {
                                        source()?.let { (virtualFile, offset, _) ->
                                            OpenFileDescriptor(project, virtualFile, offset).navigate(true)
                                        }
                                    }
                                    installNodeMenu(this, { id }, id)
                                },
                            )
                            add(
                                JButton("New tab").apply {
                                    toolTipText = "Open ${node.name} side by side in a new tab"
                                    addActionListener { openTab(id, CallDirection.BOTH) }
                                    installNodeMenu(this, { id }, id)
                                },
                            )
                            add(closeButton)
                        },
                        BorderLayout.SOUTH,
                    )
                },
                BorderLayout.NORTH,
            )
            add(body, BorderLayout.CENTER)
            add(JBScrollPane(links).apply { preferredSize = Dimension(columnWidth, JBUI.scale(100)) }, BorderLayout.SOUTH)
        }

        fun sourceFocus(): JComponent? = editor?.contentComponent

        /** Updates the number, role and links, which change as columns are added and closed. */
        fun refresh() {
            val depth = chain.depths.getValue(id)
            val line =
                if (depth == 0) {
                    JBUI.Borders.customLine(JBUI.CurrentTheme.Focus.focusColor(), 2)
                } else {
                    JBUI.Borders.customLine(JBColor.border())
                }
            border = JBUI.Borders.compound(line, JBUI.Borders.empty(6))
            title.text = columnTitle(numbers.getValue(id), node.name, depth)
            closeButton.isEnabled = chain.nodes.size > 1
            links.removeAll()
            calledBy[id].orEmpty().forEach { link("← Called by ", it.caller) }
            more(chain.hidden(index, id, CallDirection.CALLERS), "callers", CallDirection.CALLERS)
            val outgoing = calls[id].orEmpty()
            val hiddenCallees = chain.hidden(index, id, CallDirection.CALLEES)
            if (outgoing.isEmpty() && hiddenCallees.isEmpty()) links.add(JLabel("No outgoing project calls"))
            outgoing.forEach { link("Calls → ", it.callee) }
            more(hiddenCallees, "called functions", CallDirection.CALLEES)
            links.revalidate()
            links.repaint()
        }

        private fun link(
            prefix: String,
            target: Int,
        ) {
            val other = graph.nodes[target]
            links.add(
                JButton("$prefix${numbers.getValue(target)}. ${other.name}").apply {
                    horizontalAlignment = SwingConstants.LEFT
                    toolTipText = other.location
                    addActionListener { reveal(target) }
                    installNodeMenu(this, { target }, id)
                },
            )
        }

        private fun more(
            hidden: List<Int>,
            what: String,
            direction: CallDirection,
        ) {
            if (hidden.isEmpty()) return
            val text = showMoreLabel(hidden.size, what)
            links.add(
                JButton(text).apply {
                    horizontalAlignment = SwingConstants.LEFT
                    toolTipText = hiddenNodesTooltip(hidden.map { graph.nodes[it].name })
                    addActionListener { expand(id, direction) }
                },
            )
        }

        private fun source(): Triple<VirtualFile, Int, Int>? =
            readSynchronously {
                val element =
                    result.pointers
                        .getOrNull(id)
                        ?.element
                        ?.takeIf { it.isValid } ?: return@readSynchronously null
                val virtualFile = element.containingFile?.virtualFile ?: return@readSynchronously null
                val range = element.textRange ?: return@readSynchronously null
                Triple(virtualFile, range.startOffset, range.endOffset)
            }

        fun load() {
            if (loaded) return
            loaded = true
            focusRequested = false
            val source = source()
            if (source == null) {
                attachDocument(null, null)
                return
            }
            val cached = FileDocumentManager.getInstance().getCachedDocument(source.first)
            if (cached != null) {
                attachDocument(source, cached)
                return
            }
            body.removeAll()
            body.add(JLabel("Loading source…"))
            body.revalidate()
            body.repaint()
            loadJob?.cancel()
            loadJob =
                scope.launch {
                    val document =
                        withContext(Dispatchers.IO) {
                            readAction { if (!source.first.isValid) null else FileDocumentManager.getInstance().getDocument(source.first) }
                        }
                    withContext(Dispatchers.EDT + ModalityState.any().asContextElement()) {
                        if (!disposed && loaded && !project.isDisposed) {
                            runOnEdtWithWriteIntent {
                                if (!disposed && loaded && !project.isDisposed && editor == null) {
                                    keepFocusWithin(this@SourceCallChainPanel) { attachDocument(source, document) }
                                }
                            }
                        }
                    }
                }
        }

        private fun attachDocument(
            source: Triple<VirtualFile, Int, Int>?,
            document: Document?,
        ) {
            body.removeAll()
            if (source == null || document == null) {
                body.add(JLabel("Source is no longer available. Reopen the side-by-side view."))
            } else {
                val viewer = EditorFactory.getInstance().createViewer(document, project) as EditorEx
                editor = viewer
                viewer.highlighter = EditorHighlighterFactory.getInstance().createEditorHighlighter(project, source.first)
                viewer.settings.apply {
                    isLineNumbersShown = true
                    isFoldingOutlineShown = true
                    isUseSoftWraps = false
                }
                val start = source.second.coerceIn(0, document.textLength)
                val end = source.third.coerceIn(start, document.textLength)
                viewer.markupModel.addRangeHighlighter(
                    start,
                    end,
                    HighlighterLayer.SELECTION - 1,
                    TextAttributes().apply { backgroundColor = JBColor(Color(235, 240, 255), Color(47, 57, 77)) },
                    HighlighterTargetArea.LINES_IN_RANGE,
                )
                installSymbolActions(viewer, source.first)
                body.add(viewer.component, BorderLayout.CENTER)
                viewer.caretModel.moveToOffset(start)
                ApplicationManager.getApplication().invokeLater({
                    if (!disposed && editor === viewer) {
                        viewer.scrollingModel.disableAnimation()
                        if (focusRequested) {
                            focusFunction()
                        } else {
                            val saved = verticalOffset
                            if (saved == null) {
                                viewer.scrollingModel.scrollToCaret(ScrollType.CENTER)
                            } else {
                                viewer.scrollingModel.scrollVertically(saved)
                            }
                            viewer.scrollingModel.scrollHorizontally(horizontalOffset)
                        }
                    }
                }, ModalityState.any())
            }
            body.revalidate()
            body.repaint()
        }

        /** Right-click offers the symbol's callers and calls, here or in a new tab; Ctrl/Cmd+click shows it next to this column. */
        private fun installSymbolActions(
            viewer: EditorEx,
            file: VirtualFile,
        ) {
            val viewerSource = ViewerSource(viewer, file)
            viewer.installPopupHandler { event ->
                val mouse = event.mouseEvent
                val component = mouse.component
                val x = mouse.x
                val y = mouse.y
                val clicked = event.offset
                // Right-clicking outside the selection moves the caret there, so Context… describes what was clicked.
                val selection = viewer.selectionModel
                if (!selection.hasSelection() || clicked !in selection.selectionStart..selection.selectionEnd) {
                    viewer.caretModel.moveToOffset(clicked.coerceIn(0, viewer.document.textLength))
                    selection.removeSelection()
                }
                val at = RelativePoint(component, Point(x, y))
                withSymbolAt(viewer.document, clicked) { target ->
                    if (component.isShowing) symbolMenu(target, id, at, viewerSource).show(component, x, y)
                }
                true
            }
            installContextKeys(
                viewer.contentComponent,
                focusedBounds = { caretBounds(viewer) },
                showMenu = { at -> showViewerMenu(viewerSource, id, at) },
                showPicker = { at -> showEditorContext(viewerSource, at) },
            )
            viewer.addEditorMouseListener(
                object : EditorMouseListener {
                    override fun mouseClicked(event: EditorMouseEvent) {
                        val mouse = event.mouseEvent
                        if (mouse.button != MouseEvent.BUTTON1 ||
                            (mouse.modifiersEx and (InputEvent.CTRL_DOWN_MASK or InputEvent.META_DOWN_MASK)) == 0
                        ) {
                            return
                        }
                        // The target is not known yet, so the click is consumed whenever the modifiers match.
                        event.consume()
                        withSymbolAt(viewer.document, event.offset) { target ->
                            if (target !=
                                null
                            ) {
                                show(chain.add(index, target, id), target)
                            }
                        }
                    }
                },
            )
        }

        fun focusFunction() {
            focusRequested = true
            val viewer = editor ?: return
            val offset = source()?.second ?: return
            viewer.caretModel.moveToOffset(offset.coerceIn(0, viewer.document.textLength))
            viewer.scrollingModel.scrollToCaret(ScrollType.CENTER)
        }

        fun release() {
            loadJob?.cancel()
            loadJob = null
            val viewer = editor
            if (viewer != null) {
                verticalOffset = viewer.scrollingModel.verticalScrollOffset
                horizontalOffset = viewer.scrollingModel.horizontalScrollOffset
                editor = null
                EditorFactory.getInstance().releaseEditor(viewer)
            }
            if (loaded || viewer != null) {
                loaded = false
                body.removeAll()
                body.add(JLabel("Source loads when this column is visible."))
            }
        }
    }
}

internal fun hiddenNodesTooltip(
    names: List<String>,
    limit: Int = 20,
): String {
    val shown = names.take(limit).joinToString("<br>") { StringUtil.escapeXmlEntities(it) }
    val suffix = if (names.size > limit) "<br>…" else ""
    return "<html>$shown$suffix</html>"
}
