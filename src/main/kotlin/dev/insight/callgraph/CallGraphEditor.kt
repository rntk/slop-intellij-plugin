package dev.insight.callgraph

import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.openapi.fileEditor.FileEditor
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.FileEditorPolicy
import com.intellij.openapi.fileEditor.FileEditorProvider
import com.intellij.openapi.fileEditor.FileEditorState
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.util.UserDataHolderBase
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.pom.Navigatable
import com.intellij.psi.PsiElement
import com.intellij.psi.SmartPointerManager
import com.intellij.psi.SmartPsiElementPointer
import com.intellij.testFramework.LightVirtualFile
import com.intellij.ui.JBColor
import com.intellij.ui.awt.RelativePoint
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBScrollPane
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import dev.insight.InsightBundle
import dev.insight.context.installContextKeys
import dev.insight.context.showElementContext
import dev.insight.core.describeFailure
import dev.insight.core.openInEditor
import dev.insight.core.runCatchingReported
import dev.insight.graph.CallDirection
import dev.insight.graph.CallGraphResult
import dev.insight.ui.accessibleAs
import dev.insight.ui.heading
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.awt.BorderLayout
import java.awt.FlowLayout
import java.awt.Point
import java.beans.PropertyChangeListener
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JMenuItem
import javax.swing.JPanel
import javax.swing.JPopupMenu

class CallGraphFile(
    val root: SmartPsiElementPointer<PsiElement>,
    name: String,
) : LightVirtualFile("Call Graph: $name")

fun openCallGraph(
    project: Project,
    function: PsiElement,
    name: String,
) {
    val manager = FileEditorManager.getInstance(project)
    val pointers = SmartPointerManager.getInstance(project)
    val root = pointers.createSmartPsiElementPointer(function)
    val file =
        manager.openFiles.filterIsInstance<CallGraphFile>().firstOrNull { pointers.pointToTheSameElement(it.root, root) }
            ?: CallGraphFile(root, name)
    file.openInEditor(project)
}

/** Shows the call graph of the function at the caret, the function referenced at the caret, or the selected declaration. */
class ShowCallGraphAction : AnAction() {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        e.presentation.isEnabledAndVisible = e.project != null && target(e) != null
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val function = target(e) ?: return
        openCallGraph(project, function, CallGraphAnalyzer.describe(project, function, 0, 0).name)
    }

    private fun target(e: AnActionEvent): PsiElement? {
        e.getData(CommonDataKeys.PSI_ELEMENT)?.let(CallGraphAnalyzer::findFunction)?.let { return it }
        val file = e.getData(CommonDataKeys.PSI_FILE) ?: return null
        val offset = e.getData(CommonDataKeys.CARET)?.offset ?: return null
        return CallGraphAnalyzer.findFunction(file.findElementAt(offset))
    }
}

class CallGraphEditorProvider :
    FileEditorProvider,
    DumbAware {
    override fun accept(
        project: Project,
        file: VirtualFile,
    ) = file is CallGraphFile

    override fun createEditor(
        project: Project,
        file: VirtualFile,
    ): FileEditor = CallGraphEditor(project, file as CallGraphFile)

    override fun getEditorTypeId() = "insight-call-graph"

    override fun getPolicy() = FileEditorPolicy.HIDE_DEFAULT_EDITOR
}

private class CallGraphEditor(
    project: Project,
    private val file: CallGraphFile,
) : UserDataHolderBase(),
    FileEditor {
    private val panel = CallGraphPanel(project, file.root)

    override fun getComponent(): JComponent = panel

    override fun getPreferredFocusedComponent(): JComponent = panel.canvas

    override fun getName() = "Call Graph"

    override fun getFile(): VirtualFile = file

    override fun setState(state: FileEditorState) = Unit

    override fun isModified() = false

    override fun isValid() = file.isValid

    override fun addPropertyChangeListener(listener: PropertyChangeListener) = Unit

    override fun removePropertyChangeListener(listener: PropertyChangeListener) = Unit

    override fun dispose() = panel.dispose()
}

private class CallGraphPanel(
    private val project: Project,
    private var root: SmartPsiElementPointer<PsiElement>,
) : JPanel(BorderLayout(0, JBUI.scale(12))) {
    private val direction = ComboBox(CallDirection.entries.toTypedArray()).apply { accessibleAs("Call graph direction") }
    private val depth = ComboBox(arrayOf(1, 2, 3, 4, 5)).apply { selectedItem = 2 }
    private val libraries = JBCheckBox("Library calls")
    private val refresh = JButton("Refresh")
    private val focus = JButton("Focus selected").apply { isEnabled = false }
    private val title = heading("Call graph", JBFont.h0())
    private val status = JLabel(" ")
    private var result: CallGraphResult? = null
    val canvas = CallGraphCanvas(onSelect = ::selectionChanged, onOpen = ::navigate, popup = ::nodeMenu)
    private var job: Job? = null

    init {
        border = JBUI.Borders.empty(20)
        add(
            JPanel(BorderLayout(0, JBUI.scale(8))).apply {
                add(title, BorderLayout.NORTH)
                add(
                    JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(8), 0)).apply {
                        add(direction)
                        add(JLabel("Depth").apply { labelFor = depth })
                        add(depth)
                        add(libraries)
                        add(refresh)
                        add(focus)
                    },
                    BorderLayout.CENTER,
                )
                add(status, BorderLayout.SOUTH)
            },
            BorderLayout.NORTH,
        )
        add(JBScrollPane(canvas).apply { border = JBUI.Borders.customLine(JBColor.border()) }, BorderLayout.CENTER)
        add(
            JLabel(
                "Callers are on the left, callees on the right. ▶ Start marks an entry point. Double-click a node to open its source; " +
                    "dashed nodes are library code. Drag or use arrows to pan; scroll to zoom.",
            ),
            BorderLayout.SOUTH,
        )
        installContextKeys(
            canvas,
            focusedBounds = { canvas.selected?.let(canvas::nodeBounds) },
            showMenu = { at ->
                val point = at.getPoint(canvas)
                canvas.selected?.let(::nodeMenu)?.show(canvas, point.x, point.y)
            },
            showPicker = { at -> canvas.selected?.let { showNodeContext(it, at) } },
        )
        listOf(direction, depth).forEach { it.addActionListener { rebuild() } }
        libraries.addActionListener { rebuild() }
        refresh.addActionListener { rebuild() }
        focus.addActionListener {
            canvas.selected?.let { result?.pointers?.getOrNull(it) }?.let {
                root = it
                rebuild()
            }
        }
        rebuild()
    }

    private fun rebuild() {
        job?.cancel()
        val request = CallGraphRequest(direction.selectedItem as CallDirection, depth.selectedItem as Int, libraries.isSelected)
        val service = project.service<CallGraphService>()
        status.text = "Searching…"
        job =
            service.scope.launch(Dispatchers.EDT) {
                runCatchingReported(thisLogger(), "Call graph failed") {
                    val built = service.build(root, request)
                    result = built
                    canvas.show(built?.graph)
                    // Start on the function itself, so Enter, Tab and the menu keys act at once.
                    if (canvas.selected == null) {
                        built?.graph?.root?.let {
                            canvas.select(it.id)
                            canvas.reveal(it.id)
                        }
                    }
                    status.text = built?.let(::summary) ?: "The function no longer exists."
                    built?.graph?.root?.let { title.text = "${it.name}  ${it.container}" }
                }.onFailure {
                    status.text = "The call graph could not be built: ${describeFailure(it)}"
                }
            }
    }

    private fun summary(result: CallGraphResult): String {
        val graph = result.graph
        return callGraphSummary(graph.nodes.size, graph.edges.size, graph.truncated)
    }

    private fun selectionChanged(id: Int?) {
        val inProject = id?.let { result?.graph?.nodes?.getOrNull(it) }?.inProject
        focus.isEnabled = canFocusOnNode(id, inProject)
    }

    private fun nodeElement(id: Int): PsiElement? = result?.pointers?.getOrNull(id)?.element

    private fun showNodeContext(
        id: Int,
        at: RelativePoint,
    ) = showElementContext(project, nodeElement(id), canvas, at)

    /** The right-click menu of node [id]: Context… first, then opening its source. */
    private fun nodeMenu(id: Int): JPopupMenu =
        JPopupMenu().apply {
            add(
                JMenuItem(InsightBundle.message("action.Insight.PickContext.text")).apply {
                    name = "call-graph-action:Context"
                    isEnabled = nodeElement(id) != null
                    addActionListener {
                        val box = canvas.nodeBounds(id)
                        val at = box?.let { RelativePoint(canvas, Point(it.x + minOf(it.width, 24), it.y + it.height)) }
                        showNodeContext(id, at ?: RelativePoint.getCenterOf(canvas))
                    }
                },
            )
            add(JMenuItem("Open source").apply { addActionListener { navigate(id) } })
        }

    private fun navigate(id: Int) {
        (
            result
                ?.pointers
                ?.getOrNull(id)
                ?.element
                ?.navigationElement as? Navigatable
        )?.takeIf { it.canNavigate() }?.navigate(true)
    }

    fun dispose() {
        job?.cancel()
    }
}
