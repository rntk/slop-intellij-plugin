package dev.insight.apilog

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.intellij.ide.actions.RevealFileAction
import com.intellij.notification.NotificationType
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.fileChooser.FileChooserFactory
import com.intellij.openapi.fileChooser.FileSaverDescriptor
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.MessageDialogBuilder
import com.intellij.openapi.util.io.FileUtil
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowFactory
import com.intellij.platform.ide.progress.withBackgroundProgress
import com.intellij.ui.ColoredTreeCellRenderer
import com.intellij.ui.JBSplitter
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.TreeSpeedSearch
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTabbedPane
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.content.ContentFactory
import com.intellij.ui.treeStructure.Tree
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.insight.InsightBundle
import dev.insight.core.ApiExchange
import dev.insight.core.ApiTrafficLog
import dev.insight.core.describeFailure
import dev.insight.core.runCatchingReported
import dev.insight.settings.ChatSettings
import dev.insight.storage.InsightPaths
import dev.insight.ui.notifyWorkbench
import dev.insight.ui.uiCoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.BorderLayout
import java.awt.FlowLayout
import java.awt.datatransfer.StringSelection
import java.nio.file.Files
import java.nio.file.Path
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.concurrent.atomic.AtomicBoolean
import javax.swing.JButton
import javax.swing.JPanel
import javax.swing.JTree
import javax.swing.SwingUtilities
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.DefaultTreeModel
import javax.swing.tree.TreePath

/** The API traffic logs and the one definition of their file names. */
internal enum class ApiLogKind(
    val fileName: String,
) {
    LLM(InsightPaths.LLM_LOG),
    DECISIONS(InsightPaths.DECISIONS_LOG),
}

/**
 * Application-wide raw traffic logs, stored under the IDE system directory so they survive restarts.
 *
 * The bodies hold full prompts and responses, including project source code, so they deliberately do not live under
 * the IDE log directory: users zip that folder and attach it to bug reports.
 */
object ApiLogs {
    private val LOG = logger<ApiLogs>()

    // A log publishes its loaded history under the same lock used to delete an unopened log.
    private val initializationLock = Any()

    val directory: Path get() = InsightPaths.apiLogDir(InsightPaths.systemDir())

    /** One traffic log: its file comes from [ApiLogKind], for both opening the log and deleting it unopened. */
    private class LogSpec(
        val kind: ApiLogKind,
        private val open: (Path) -> ApiTrafficLog,
    ) {
        val file: Path get() = directory.resolve(kind.fileName)
        val log: Lazy<ApiTrafficLog> =
            lazy(initializationLock) {
                legacyCleanup
                open(file)
            }

        /** Clears the log without loading a large uninitialized file into memory. */
        fun clearHistory() {
            val loaded =
                synchronized(initializationLock) {
                    if (!log.isInitialized()) {
                        Files.deleteIfExists(file)
                        return
                    }
                    log.value
                }
            loaded.clear()
        }
    }

    private val llmSpec =
        LogSpec(ApiLogKind.LLM) {
            // LLM bodies carry whole prompts and tool schemas, so keep a shorter history.
            ApiTrafficLog("LLM", it, maxEntries = 300, recordingEnabled = ::recordingEnabled)
        }
    private val decisionsSpec =
        LogSpec(ApiLogKind.DECISIONS) {
            ApiTrafficLog("Decisions", it, recordingEnabled = ::recordingEnabled)
        }
    val llm: ApiTrafficLog by llmSpec.log
    val decisions: ApiTrafficLog by decisionsSpec.log

    private fun spec(kind: ApiLogKind) =
        when (kind) {
            ApiLogKind.LLM -> llmSpec
            ApiLogKind.DECISIONS -> decisionsSpec
        }

    /** The file of the [kind] log, whether or not it was opened. */
    internal fun file(kind: ApiLogKind): Path = spec(kind).file

    /** Clears the [kind] log without loading a large uninitialized file into memory. */
    internal fun clear(kind: ApiLogKind) = spec(kind).clearHistory()

    private fun recordingEnabled(): Boolean = ChatSettings.getInstance().recordApiTraffic

    // Runs with the first log load (off the EDT, like the file reads), not on object init, which the panel triggers on the EDT.
    private val legacyCleanup by lazy { deleteLegacyDirectory(Path.of(PathManager.getLogPath(), InsightPaths.API_LOG_DIR)) }

    /** Earlier versions wrote the logs under the IDE log directory; remove them once, without migrating. Never throws. */
    internal fun deleteLegacyDirectory(legacy: Path) {
        try {
            if (Files.exists(legacy) && !FileUtil.delete(legacy.toFile())) LOG.warn("Could not delete legacy API traffic logs $legacy")
        } catch (e: Exception) {
            LOG.warn("Could not delete legacy API traffic logs $legacy", e)
        }
    }
}

class ApiLogToolWindowFactory :
    ToolWindowFactory,
    DumbAware {
    override fun createToolWindowContent(
        project: Project,
        toolWindow: ToolWindow,
    ) {
        val factory = ContentFactory.getInstance()
        val tabs = listOf("LLM" to { ApiLogs.llm }, "Decisions" to { ApiLogs.decisions })
        for ((title, log) in tabs) {
            val panel = ApiLogPanel(project, log)
            toolWindow.contentManager.addContent(factory.createContent(panel, title, false).apply { setDisposer(panel) })
        }
    }
}

/**
 * One API's traffic: a foldable list of exchanges, each unfolding into its request and response,
 * next to the raw text of the selected node. [log] is resolved off the EDT because it loads history from disk.
 */
class ApiLogPanel(
    private val project: Project,
    log: () -> ApiTrafficLog,
) : JPanel(BorderLayout()),
    Disposable {
    private val scope = uiCoroutineScope(project)
    private val root = DefaultMutableTreeNode()
    private val model = DefaultTreeModel(root)
    private val tree =
        Tree(model).apply {
            isRootVisible = false
            showsRootHandles = true
            cellRenderer = Renderer()
            emptyText.text = "Loading…"
            TreeSpeedSearch.installOn(this, true) { path ->
                val row = (path.lastPathComponent as? DefaultMutableTreeNode)?.userObject as? Row ?: return@installOn ""
                when (row.part) {
                    ApiLogPart.EXCHANGE -> "#${row.exchange.id} ${row.exchange.status ?: "ERR"} ${summary(row.exchange)}"
                    ApiLogPart.REQUEST -> "Request ${row.exchange.method}"
                    ApiLogPart.RESPONSE -> "Response ${row.exchange.status ?: row.exchange.error.orEmpty()}"
                }
            }
        }
    private val detailTitle = JBLabel()
    private val detail =
        JBTextArea().apply {
            isEditable = false
            font = JBUI.Fonts.create(java.awt.Font.MONOSPACED, UIUtil.getLabelFont().size)
        }
    private val structured = ApiLogStructuredView()
    private var shownSelection: Pair<ApiExchange, ApiLogPart>? = null
    private var selectionVersion = 0L
    private var selectionJob: Job? = null
    private var refreshing = false
    private val refreshPending = AtomicBoolean(false)
    private val count = JBLabel()
    private var traffic: ApiTrafficLog? = null
    private var unsubscribe: (() -> Unit)? = null

    @Volatile private var disposed = false

    init {
        add(
            JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(4), 0)).apply {
                border = JBUI.Borders.empty(4)
                add(
                    button("Copy all", "Copy every exchange as JSON") { log ->
                        runLogTask("Copying API log", onSuccess = ::copy) {
                            ApiTrafficLog.toPrettyJson(log.entries())
                        }
                    },
                )
                add(button("Export…", "Save every exchange to a JSON file") { log -> export(log) })
                add(button("Open folder", "Show the JSON-lines files the log is stored in") { log -> log.file?.parent?.let(::reveal) })
                add(button("Expand all", null) { expandAll(true) })
                add(button("Collapse all", null) { expandAll(false) })
                add(button("Clear", "Delete this API's history from memory and disk") { log -> clear(log) })
                add(count)
            },
            BorderLayout.NORTH,
        )
        add(
            JBSplitter(false, 0.4f).apply {
                firstComponent = JBScrollPane(tree)
                secondComponent =
                    JPanel(BorderLayout()).apply {
                        add(
                            JPanel(BorderLayout()).apply {
                                border = JBUI.Borders.empty(4)
                                add(detailTitle, BorderLayout.CENTER)
                                add(
                                    JPanel(FlowLayout(FlowLayout.RIGHT, JBUI.scale(4), 0)).apply {
                                        add(
                                            JButton("Copy raw").apply {
                                                toolTipText = "Copy the raw transcript for the selection"
                                                addActionListener { copy(detail.text) }
                                            },
                                        )
                                        add(
                                            JButton("Copy as JSON").apply {
                                                toolTipText = "Copy the selected exchange (request and response) as JSON"
                                                addActionListener {
                                                    selected()?.let { exchange ->
                                                        runLogTask("Copying API exchange as JSON", onSuccess = ::copy) {
                                                            ApiTrafficLog.toPrettyJson(listOf(exchange))
                                                        }
                                                    }
                                                }
                                            },
                                        )
                                    },
                                    BorderLayout.EAST,
                                )
                            },
                            BorderLayout.NORTH,
                        )
                        add(
                            JBTabbedPane().apply {
                                addTab("Structured", structured)
                                addTab("Raw", JBScrollPane(detail))
                            },
                            BorderLayout.CENTER,
                        )
                    }
            },
            BorderLayout.CENTER,
        )
        add(
            JBLabel(InsightBundle.message("apilog.storage.notice", ApiLogs.directory.toString())).apply {
                componentStyle = UIUtil.ComponentStyle.SMALL
                foreground = JBUI.CurrentTheme.ContextHelp.FOREGROUND
                border = JBUI.Borders.empty(2, 6)
            },
            BorderLayout.SOUTH,
        )
        tree.addTreeSelectionListener { if (!refreshing) showSelection() }
        runLogTask("Loading API log", onSuccess = ::showLog, task = log)
    }

    override fun dispose() {
        disposed = true
        selectionJob = null
        scope.cancel()
        unsubscribe?.invoke()
    }

    private fun showLog(log: ApiTrafficLog) {
        traffic = log
        tree.emptyText.text = "No ${log.api} requests yet"
        unsubscribe = log.subscribe { scheduleRefresh() }
        refresh()
    }

    private fun scheduleRefresh() {
        if (disposed || !refreshPending.compareAndSet(false, true)) return
        SwingUtilities.invokeLater {
            refreshPending.set(false)
            if (!disposed) refresh()
        }
    }

    /** Rebuilds the tree, newest first, keeping which exchanges are unfolded and the selection. */
    private fun refresh() {
        val log = traffic ?: return
        val expanded = exchangeNodes().filter { tree.isExpanded(TreePath(it.path)) }.map { (it.userObject as Row).exchange.id }.toSet()
        val selection = (tree.lastSelectedPathComponent as? DefaultMutableTreeNode)?.userObject as? Row
        val entries = log.entries()
        refreshing = true
        root.removeAllChildren()
        for (exchange in entries.asReversed()) {
            root.add(
                DefaultMutableTreeNode(Row(exchange, ApiLogPart.EXCHANGE)).apply {
                    add(DefaultMutableTreeNode(Row(exchange, ApiLogPart.REQUEST), false))
                    if (!exchange.pending) add(DefaultMutableTreeNode(Row(exchange, ApiLogPart.RESPONSE), false))
                },
            )
        }
        model.reload()
        for (node in exchangeNodes()) {
            val row = node.userObject as Row
            if (row.exchange.id in expanded) tree.expandPath(TreePath(node.path))
        }
        selection?.let { previous ->
            val node = exchangeNodes().firstOrNull { (it.userObject as Row).exchange.id == previous.exchange.id }
            val target =
                if (previous.part == ApiLogPart.EXCHANGE) {
                    node
                } else {
                    node?.children()?.toList()?.map { it as DefaultMutableTreeNode }?.firstOrNull {
                        (it.userObject as Row).part ==
                            previous.part
                    }
                }
            target?.let { tree.selectionPath = TreePath(it.path) }
        }
        val failed = entries.count { it.failed }
        refreshing = false
        count.text = "${entries.size} requests" + if (failed > 0) ", $failed failed" else ""
        showSelection()
    }

    private fun showSelection() {
        val row = (tree.lastSelectedPathComponent as? DefaultMutableTreeNode)?.userObject as? Row
        // The tree is rebuilt with fresh exchange instances, so look up the current one by ID.
        val exchange = row?.let { r -> traffic?.entries()?.firstOrNull { it.id == r.exchange.id } }
        if (row == null || exchange == null) {
            selectionJob?.cancel()
            selectionJob = null
            detailTitle.text = "Select a request"
            detail.text = ""
            shownSelection = null
            selectionVersion++
            structured.show(null)
            return
        }
        val current = exchange to row.part
        if (shownSelection == current) return
        shownSelection = current
        val version = ++selectionVersion
        selectionJob?.cancel()
        detailTitle.text = "#${exchange.id} ${row.part.title}"
        detail.text = ""
        structured.show(null)
        selectionJob =
            scope.launch {
                runCatchingReported(LOG, "Preparing API log view") {
                    withContext(Dispatchers.Default) {
                        prepareExchangeView(exchange, row.part)
                    }
                }.onSuccess { prepared ->
                    if (!disposed && selectionVersion == version) {
                        structured.show(prepared.structured)
                        if (detail.text != prepared.rawText) {
                            detail.text = prepared.rawText
                            detail.caretPosition = 0
                        }
                    }
                }.onFailure {
                    if (!disposed && selectionVersion == version) {
                        notifyWorkbench(project, "Preparing API log view", describeFailure(it), NotificationType.ERROR)
                    }
                }
            }
    }

    private fun selected(): ApiExchange? =
        ((tree.lastSelectedPathComponent as? DefaultMutableTreeNode)?.userObject as? Row)
            ?.let { row -> traffic?.entries()?.firstOrNull { it.id == row.exchange.id } }

    private fun exchangeNodes() = root.children().toList().map { it as DefaultMutableTreeNode }

    private fun expandAll(expand: Boolean) {
        for (node in exchangeNodes()) TreePath(node.path).let { if (expand) tree.expandPath(it) else tree.collapsePath(it) }
    }

    private fun button(
        text: String,
        tooltip: String?,
        action: (ApiTrafficLog) -> Unit,
    ) = JButton(text).apply {
        toolTipText = tooltip
        addActionListener { traffic?.let(action) }
    }

    private fun copy(text: String) = CopyPasteManager.getInstance().setContents(StringSelection(text))

    private fun export(log: ApiTrafficLog) {
        val descriptor = FileSaverDescriptor("Export ${log.api} API Log", "Save the raw requests and responses as JSON", "json")
        val target =
            FileChooserFactory
                .getInstance()
                .createSaveFileDialog(descriptor, project)
                .save("insight-${log.api.lowercase()}-api-log.json") ?: return
        runLogTask("Exporting ${log.api} API log") {
            Files.writeString(target.file.toPath(), ApiTrafficLog.toPrettyJson(log.entries()))
        }
    }

    /** Keep progress non-cancellable so an in-flight disk operation can finish. */
    private fun <T> runLogTask(
        title: String,
        onSuccess: (T) -> Unit = {},
        task: () -> T,
    ) {
        scope.launch {
            runCatchingReported(LOG, title) {
                withBackgroundProgress(project, title, cancellable = false) {
                    withContext(Dispatchers.IO) { task() }
                }
            }.onSuccess {
                if (!disposed) onSuccess(it)
            }.onFailure {
                if (!disposed) notifyWorkbench(project, title, describeFailure(it), NotificationType.ERROR)
            }
        }
    }

    private fun reveal(directory: Path) {
        Files.createDirectories(directory)
        RevealFileAction.openDirectory(directory)
    }

    private fun clear(log: ApiTrafficLog) {
        val confirmed =
            MessageDialogBuilder
                .yesNo(
                    InsightBundle.message("dialog.apilog.clear.title"),
                    InsightBundle.message("dialog.apilog.clear.message", log.api),
                    null,
                ).ask(project)
        if (confirmed) runLogTask("Clearing ${log.api} API log") { log.clear() }
    }

    private data class Row(
        val exchange: ApiExchange,
        val part: ApiLogPart,
    )

    private class Renderer : ColoredTreeCellRenderer() {
        override fun customizeCellRenderer(
            tree: JTree,
            value: Any?,
            selected: Boolean,
            expanded: Boolean,
            leaf: Boolean,
            row: Int,
            hasFocus: Boolean,
        ) {
            val (exchange, part) = (value as? DefaultMutableTreeNode)?.userObject as? Row ?: return
            when (part) {
                ApiLogPart.EXCHANGE -> {
                    append("#${exchange.id} ", SimpleTextAttributes.GRAYED_ATTRIBUTES)
                    append(TIME.format(exchange.startedAt) + "  ")
                    val (outcome, attributes) =
                        when {
                            exchange.pending -> "…" to SimpleTextAttributes.GRAYED_ITALIC_ATTRIBUTES
                            exchange.failed -> (exchange.status?.toString() ?: "ERR") to SimpleTextAttributes.ERROR_ATTRIBUTES
                            else -> exchange.status.toString() to SimpleTextAttributes.REGULAR_BOLD_ATTRIBUTES
                        }
                    append(outcome, attributes)
                    exchange.durationMs?.let { append("  ${formatDuration(it)}", SimpleTextAttributes.GRAYED_ATTRIBUTES) }
                    if (exchange.attempt > 0) append("  retry ${exchange.attempt}", SimpleTextAttributes.GRAYED_ATTRIBUTES)
                    summary(exchange).takeIf { it.isNotEmpty() }?.let { append("  $it") }
                }
                ApiLogPart.REQUEST -> {
                    append("Request  ")
                    append("${exchange.method} ${size(exchange.requestBody)}", SimpleTextAttributes.GRAYED_ATTRIBUTES)
                }
                ApiLogPart.RESPONSE -> {
                    append(
                        "Response  ",
                        if (exchange.failed) SimpleTextAttributes.ERROR_ATTRIBUTES else SimpleTextAttributes.REGULAR_ATTRIBUTES,
                    )
                    append(
                        listOfNotNull(exchange.status?.let { "HTTP $it" }, exchange.responseBody?.let(::size), exchange.error)
                            .joinToString(" · "),
                        SimpleTextAttributes.GRAYED_ATTRIBUTES,
                    )
                }
            }
            toolTipText = if (part == ApiLogPart.EXCHANGE) exchange.url else null
        }
    }

    private companion object {
        val LOG = logger<ApiLogPanel>()
        val TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss").withZone(ZoneId.systemDefault())

        fun formatDuration(ms: Long) = if (ms < 1000) "$ms ms" else "%.1f s".format(ms / 1000.0)

        fun size(body: String) = body.length.let { if (it < 1024) "$it B" else "%.1f KB".format(it / 1024.0) }

        /** A one-line hint of what was asked, so related requests are easy to spot in a long list. */
        fun summary(exchange: ApiExchange): String {
            val request = runCatching { JsonParser.parseString(exchange.requestBody).asJsonObject }.getOrNull() ?: return ""
            val messages = request.getAsJsonArray("messages")
            val questions = request.getAsJsonObject("questions")
            val text =
                when {
                    messages != null -> {
                        val last = messages.lastOrNull { it.isJsonObject }?.asJsonObject
                        "${messages.size()} msgs" + (last?.let { " · ${it.string("role")}: ${it.string("content")}" } ?: "")
                    }
                    questions != null -> "questions: ${questions.keySet().joinToString(", ")}"
                    else -> ""
                }
            return text.replace(Regex("\\s+"), " ").let { if (it.length > 120) it.take(119) + "…" else it }
        }

        fun JsonObject.string(name: String) = get(name)?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
    }
}

internal enum class ApiLogPart(
    val title: String,
) {
    EXCHANGE("Request and response"),
    REQUEST("Request"),
    RESPONSE("Response"),
}

internal data class PreparedExchangeView(
    val structured: JsonElement,
    val rawText: String,
)

/** Builds both the structured JSON subtree and pretty-printed raw text for a selected log node off the EDT. */
internal fun prepareExchangeView(
    exchange: ApiExchange,
    part: ApiLogPart,
): PreparedExchangeView {
    val json = ApiTrafficLog.toJson(exchange)
    val structured: JsonElement =
        when (part) {
            ApiLogPart.EXCHANGE -> json
            ApiLogPart.REQUEST -> json.getAsJsonObject("request")
            ApiLogPart.RESPONSE ->
                JsonObject().apply {
                    json.get("response")?.let { add("response", it) }
                    exchange.error?.let { addProperty("error", it) }
                }
        }
    val rawText =
        when (part) {
            ApiLogPart.EXCHANGE -> ApiTrafficLog.toText(exchange)
            ApiLogPart.REQUEST ->
                buildString {
                    appendLine("${exchange.method} ${exchange.url}")
                    exchange.requestHeaders.forEach { (name, value) -> appendLine("$name: $value") }
                    appendLine()
                    append(ApiTrafficLog.pretty(exchange.requestBody))
                }
            ApiLogPart.RESPONSE ->
                buildString {
                    exchange.status?.let { appendLine("HTTP $it") }
                    exchange.responseHeaders.forEach { (name, value) -> appendLine("$name: $value") }
                    exchange.error?.let { appendLine("Error: $it") }
                    appendLine()
                    append(ApiTrafficLog.pretty(exchange.responseBody))
                }
        }
    return PreparedExchangeView(structured, rawText)
}
