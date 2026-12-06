package dev.insight.callgraph

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.platform.ide.progress.withBackgroundProgress
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBScrollPane
import com.intellij.util.ui.JBUI
import dev.insight.InsightBundle
import dev.insight.core.describeFailure
import dev.insight.core.runCatchingReported
import dev.insight.core.withPhaseProgress
import dev.insight.enrichment.CanvasLine
import dev.insight.enrichment.EnrichmentService
import dev.insight.graph.CallGraphResult
import dev.insight.graph.RelationKind
import dev.insight.ui.CollapsibleControls
import dev.insight.ui.PanelCommand
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.BorderLayout
import java.awt.FlowLayout
import javax.swing.DefaultComboBoxModel
import javax.swing.JButton
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.SwingUtilities

private val LOG = logger<CanvasPanel>()

/** Independent reading state; coordinates with the other graph panels through [APPLICATION_GRAPH_TOPIC]. */
internal class CanvasPanel(
    private val project: Project,
) : JPanel(BorderLayout(0, JBUI.scale(8))),
    Disposable {
    private val service = project.service<CallGraphService>()
    private val enrichment = project.service<EnrichmentService>()
    private var result: CallGraphResult? = null
    private var job: Job? = null
    private var disposed = false
    private var updating = false
    private var root: Int? = null
    private var enriching = false
    private var revision = 0
    private val scopeLabel = JLabel("Application functions")
    private val status = JLabel("Building application graph…")
    private val flowChoice = flowChoiceControl()
    private val generateAction =
        PanelCommand(
            InsightBundle.message("action.inline.generate.canvas"),
            InsightBundle.message("action.inline.generate.canvas.description"),
        ) {
            if (job?.isActive == true) job?.cancel() else generateCanvas()
        }
    private val enrichAction =
        PanelCommand(InsightBundle.message("action.inline.enrich")) { project.publishGraphEvent { enrichRequested() } }
    internal val readingView = CanvasReadingView(::navigate)
    private val mode = JBCheckBox("Summary mode")
    private val depth = ComboBox(arrayOf(1, 2, 3, 4, 5, 6)).apply { selectedItem = 3 }

    init {
        border = JBUI.Borders.empty(8)
        add(
            JPanel(BorderLayout(0, JBUI.scale(4))).apply {
                add(
                    CollapsibleControls(project, "canvas", this@CanvasPanel).apply {
                        command(
                            PanelCommand(
                                InsightBundle.message("action.inline.refresh"),
                            ) { project.publishGraphEvent { rebuildRequested() } },
                        )
                        command(enrichAction)
                        command(generateAction)
                        separator()
                        section(
                            "controls",
                            "Controls",
                            JPanel(BorderLayout(0, JBUI.scale(4))).apply {
                                add(
                                    JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(4), 0)).apply {
                                        add(JLabel("Flow:"))
                                        add(flowChoice)
                                        add(scopeLabel)
                                        add(
                                            JButton("Application scope").apply {
                                                addActionListener {
                                                    root = null
                                                    flowChoice.selectedIndex = 0
                                                    scopeLabel.text =
                                                        "Application functions"
                                                    invalidateReading()
                                                }
                                            },
                                        )
                                        add(JLabel("Depth:"))
                                        add(depth)
                                        add(mode)
                                        add(zoomControl({ readingView.zoom }, { readingView.zoom = it }, readingView))
                                    },
                                    BorderLayout.NORTH,
                                )
                            },
                        )
                    },
                    BorderLayout.NORTH,
                )
                add(status, BorderLayout.SOUTH)
            },
            BorderLayout.NORTH,
        )
        add(JBScrollPane(readingView), BorderLayout.CENTER)
        add(
            JLabel("Click topics to focus · Double-click source or press Enter to open · Drag to pan · Ctrl/Cmd + wheel to zoom"),
            BorderLayout.SOUTH,
        )
        flowChoice.addActionListener {
            if (!updating) {
                root = null
                val flow = (flowChoice.selectedItem as? FlowChoice)?.flow
                scopeLabel.text = flow?.let { "${it.nodes.size} functions" } ?: "Application functions"
                scopeLabel.toolTipText = flow?.description
                invalidateReading()
            }
        }
        depth.addActionListener { readingView.depth = depth.selectedItem as Int }
        mode.addActionListener { readingView.summaryMode = mode.isSelected }
        generateAction.isEnabled = false
        refreshLens()
        // State and commands of the application graph panel, shared via the tool window's topic.
        project.messageBus.connect(this).subscribe(
            APPLICATION_GRAPH_TOPIC,
            object : ApplicationGraphListener {
                override fun graphBuilding() = setBuilding()

                override fun graphBuilt(result: CallGraphResult) = showResult(result)

                override fun graphBuildFailed(message: String) = setStatus(message)

                override fun enrichmentChanged() = refreshLens()

                override fun statusChanged(text: String) = setStatus(text)

                override fun busyChanged(busy: Boolean) = setBusy(busy)

                override fun openInCanvas(source: Int) = openFunction(source)
            },
        )
    }

    fun showResult(built: CallGraphResult) {
        val old = result
        val oldRoot = root?.let { id -> old?.graph?.nodes?.firstOrNull { it.id == id } }
        root =
            oldRoot?.let { node ->
                built.graph.nodes
                    .firstOrNull {
                        it.filePath == node.filePath && it.name == node.name && it.container == node.container && it.kind == node.kind
                    }?.id
            }
        result = built
        invalidateReading()
        refreshLens()
        scopeLabel.text = root?.let { id ->
            built.graph.nodes
                .firstOrNull { it.id == id }
                ?.let { "Call path: ${it.name}" }
        }
            ?: (flowChoice.selectedItem as? FlowChoice)?.flow?.let { "${it.nodes.size} functions" } ?: "Application functions"
        status.text = "Choose a scope and Generate canvas to read its topics."
        generateAction.isEnabled = true
    }

    fun refreshLens() {
        val selected = (flowChoice.selectedItem as? FlowChoice)?.flow?.id
        // Flow ids refer to one graph build, so stale enrichment must not become a scope for a new graph.
        val flows =
            enrichment.latest
                ?.takeIf { it.graph === result?.graph }
                ?.enrichment
                ?.flows
                .orEmpty()
        updating = true
        try {
            val choices = listOf(FlowChoice(null)) + flows.map(::FlowChoice)
            flowChoice.model = DefaultComboBoxModel(choices.toTypedArray())
            flowChoice.selectedItem = choices.firstOrNull { it.flow?.id == selected } ?: choices.first()
            flowChoice.isEnabled = flows.isNotEmpty()
            enrichAction.isEnabled = result != null && !enriching
        } finally {
            updating = false
        }
    }

    fun setBusy(busy: Boolean) {
        enriching = busy
        enrichAction.isEnabled = !busy && result != null
    }

    fun setStatus(message: String) {
        status.text = message
    }

    fun setBuilding() {
        invalidateReading()
        generateAction.isEnabled = false
        status.text = "Building application graph…"
    }

    fun openFunction(id: Int) {
        val node = result?.graph?.nodes?.firstOrNull { it.id == id } ?: return
        updating = true
        try {
            flowChoice.selectedIndex = 0
        } finally {
            updating = false
        }
        root = id
        scopeLabel.text = "Call path: ${node.name}"
        invalidateReading()
        project.activateGraphTab(this)
        status.text = "Generate canvas for ${node.name} and its callees."
    }

    private fun invalidateReading() {
        revision++
        job?.cancel()
        generateAction.text = "Generate canvas"
        readingView.data = null
        status.text = "Choose a scope and Generate canvas to read its topics."
    }

    private fun generateCanvas() {
        val built = result ?: return
        val requestRevision = ++revision
        val flow = (flowChoice.selectedItem as? FlowChoice)?.flow
        val start = root
        job =
            service.scope.launch(Dispatchers.EDT) {
                generateAction.text = "Cancel"
                status.text = "Grouping source into topics…"
                try {
                    runCatchingReported(LOG, "Canvas generation failed") {
                        val data =
                            withBackgroundProgress(project, "Generating canvas") {
                                val ids =
                                    if (start == null) {
                                        null
                                    } else {
                                        withContext(Dispatchers.Default) {
                                            val calls =
                                                built.graph.edges
                                                    .filter { it.kind == RelationKind.CALL }
                                                    .groupBy({ it.caller }, { it.callee })
                                            val seen = linkedSetOf(start)
                                            val queue = ArrayDeque(listOf(start))
                                            while (queue.isNotEmpty()) {
                                                ensureActive()
                                                calls[queue.removeFirst()].orEmpty().forEach { if (seen.add(it)) queue.add(it) }
                                            }
                                            seen.toList()
                                        }
                                    }
                                withPhaseProgress("Grouping source into topics…", "") { onProgress ->
                                    enrichment.generateCanvas(
                                        built,
                                        nodeIds = ids,
                                        flow = flow,
                                        progress = { phase, done, total ->
                                            onProgress(phase, done, total)
                                            SwingUtilities.invokeLater {
                                                if (!disposed &&
                                                    revision == requestRevision &&
                                                    job?.isActive == true
                                                ) {
                                                    status.text = "$phase · $done / $total"
                                                }
                                            }
                                        },
                                    )
                                }
                            }
                        ensureActive()
                        if (!disposed && result === built && revision == requestRevision) {
                            readingView.data = data
                            status.text =
                                if (data.document.lines.isEmpty()) {
                                    "No function source is available in this scope."
                                } else {
                                    "${data.topics.size} topics · ${data.document.lines.size} source lines" +
                                        if (data.failures >
                                            0
                                        ) {
                                            " · ${data.failures} model requests failed; source remains available. Generate again to retry."
                                        } else {
                                            ""
                                        }
                                }
                        }
                    }.onFailure {
                        if (!disposed && revision == requestRevision) status.text = "Canvas failed: ${describeFailure(it)}"
                    }
                } catch (e: CancellationException) {
                    if (!disposed && revision == requestRevision) status.text = "Canvas generation cancelled."
                    throw e
                } finally {
                    if (!disposed && revision == requestRevision) generateAction.text = "Generate canvas"
                }
            }
    }

    private fun navigate(line: CanvasLine) {
        val file = line.filePath?.let { LocalFileSystem.getInstance().findFileByPath(it) } ?: return
        OpenFileDescriptor(project, file, (line.fileLine - 1).coerceAtLeast(0), 0).navigate(true)
    }

    override fun dispose() {
        disposed = true
        job?.cancel()
    }
}
