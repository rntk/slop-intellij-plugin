package dev.insight.review.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.ui.Messages
import com.intellij.ui.ColoredListCellRenderer
import com.intellij.ui.JBColor
import com.intellij.ui.ScrollPaneFactory
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.awt.RelativePoint
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBList
import com.intellij.util.ui.EmptyIcon
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import com.intellij.util.ui.WrapLayout
import dev.insight.review.CanvasTabKey.SafetyPage
import dev.insight.review.safety.SafetySource
import dev.insight.review.safety.scanner.ScannerConfig
import dev.insight.review.safety.scanner.ScannerResult
import dev.insight.review.safety.scanner.ScannerWorkspace
import dev.insight.ui.accessibleAs
import dev.insight.ui.firstFocus
import dev.insight.ui.keepFocusWithin
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.event.ActionEvent
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.util.UUID
import javax.swing.AbstractAction
import javax.swing.Icon
import javax.swing.JButton
import javax.swing.JCheckBox
import javax.swing.JComponent
import javax.swing.JList
import javax.swing.JPanel
import javax.swing.JPopupMenu
import javax.swing.KeyStroke
import javax.swing.ListSelectionModel

/** The external command line scanners: which run, how each one did, and editing them. */
internal class SafetyScannersPage(
    private val session: SafetySession,
    parent: Disposable,
    /** The edited fields, or null when cancelled. */
    private val edit: (String, ScannerForm, Collection<String>) -> ScannerForm? = { title, form, names ->
        SafetyScannerDialog(session.project, title, form, names).let { if (it.showAndGet()) it.form else null }
    },
    private val confirmRemove: (ScannerConfig) -> Boolean = {
        Messages.showYesNoDialog(session.project, "Remove the scanner “${it.name}”?", "Remove Scanner", null) == Messages.YES
    },
) {
    private val model = ReplaceableListModel<ScannerConfig>()

    /** The scanners of the run this page started, with their results from before it, to tell which are still running. */
    private var requested: Map<String, ScannerResult?> = emptyMap()
    private var syncing = false
    private var shownDetails: String? = null

    internal val list =
        JBList(model).apply {
            name = "safety-scanners-list"
            accessibleAs("Scanners", "Space turns the selected scanner on or off")
            selectionMode = ListSelectionModel.SINGLE_SELECTION
            cellRenderer = Renderer()
            emptyText.text = "No scanners"
        }

    internal val runEnabledButton = button("safety-scanners-run-enabled", "Run enabled", AllIcons.Actions.Execute) { run(null) }
    internal val stopButton =
        button("safety-scanners-stop", "Stop", AllIcons.Actions.Suspend) { session.stop(SafetySource.SCANNER) }
    private val addButton = button("safety-scanners-add", "Add…", AllIcons.General.Add) { add() }
    private val headerStatus = plainText("safety-scanners-status")

    internal val runButton =
        button("safety-scanner-run", "Run", AllIcons.Actions.Execute) { selected()?.let { run(setOf(it.id)) } }
    internal val editButton = button("safety-scanner-edit", "Edit…", AllIcons.Actions.Edit) { editSelected() }
    internal val duplicateButton = button("safety-scanner-duplicate", "Duplicate", AllIcons.Actions.Copy) { duplicate() }

    /** Removes a scanner of the user's; a built-in one cannot be removed, only reset. */
    internal val removeButton = button("safety-scanner-remove", "Remove", null) { removeOrReset() }

    private val title = plainText("safety-scanner-title").apply { font = JBFont.label().asBold() }
    internal val details = plainText("safety-scanner-details").apply { isFocusable = true }

    private val fileModel = ReplaceableListModel<Pair<String, Int>>()
    internal val findingSummary = plainText("safety-scanner-findings")
    internal val files =
        JBList(fileModel).apply {
            name = "safety-scanner-files"
            accessibleAs("Files with findings", "Enter opens the first finding of the file")
            selectionMode = ListSelectionModel.SINGLE_SELECTION
            emptyText.text = "No files"
            visibleRowCount = 6
            fixedCellHeight = JBUI.scale(22)
            cellRenderer =
                object : ColoredListCellRenderer<Pair<String, Int>>() {
                    override fun customizeCellRenderer(
                        list: JList<out Pair<String, Int>>,
                        value: Pair<String, Int>,
                        index: Int,
                        selected: Boolean,
                        hasFocus: Boolean,
                    ) {
                        append(value.first)
                        append("  ${counted(value.second, "finding")}", SimpleTextAttributes.GRAYED_ATTRIBUTES)
                    }
                }
        }

    val component: JComponent =
        JPanel(BorderLayout(0, JBUI.scale(8))).apply {
            name = "safety-scanners"
            border = JBUI.Borders.empty(8)
            add(
                JPanel(BorderLayout(0, JBUI.scale(4))).apply {
                    add(row(runEnabledButton, stopButton, addButton), BorderLayout.NORTH)
                    add(
                        plainText("safety-scanners-note").apply {
                            text = "Scanners run on a temporary copy of the reviewed files, unless one is set to run in the project."
                            foreground = UIUtil.getContextHelpForeground()
                        },
                        BorderLayout.CENTER,
                    )
                    add(headerStatus, BorderLayout.SOUTH)
                },
                BorderLayout.NORTH,
            )
            add(
                adaptiveSplitter(0.4f).apply {
                    firstComponent = ScrollPaneFactory.createScrollPane(list).apply { minimumSize = JBUI.size(200, 100) }
                    secondComponent = detailsPanel().apply { minimumSize = JBUI.size(200, 160) }
                },
                BorderLayout.CENTER,
            )
            firstFocus { list }
        }

    init {
        list.addListSelectionListener { if (!it.valueIsAdjusting && !syncing) showSelected() }
        list.addMouseListener(
            object : MouseAdapter() {
                override fun mouseClicked(e: MouseEvent) {
                    val index = list.locationToIndex(e.point)
                    if (index < 0 || list.getCellBounds(index, index)?.contains(e.point) != true) return
                    if (e.x <= JBUI.scale(CHECKBOX_WIDTH)) toggle(model.getElementAt(index))
                }
            },
        )
        list.onKey(KeyEvent.VK_SPACE, "insight.safety.toggle") { selected()?.let(::toggle) }
        files.onKey(KeyEvent.VK_ENTER, "insight.safety.open") { openFile() }
        files.addMouseListener(
            object : MouseAdapter() {
                override fun mouseClicked(e: MouseEvent) {
                    if (e.clickCount == 2) openFile()
                }
            },
        )
        files.installRowContext(::fileMenu)
        session.addListener(parent, ::refresh)
        refresh()
    }

    private fun detailsPanel(): JComponent {
        val body =
            object : JPanel(BorderLayout(0, JBUI.scale(8))) {
                // Follows the viewport's width, so that the texts wrap instead of scrolling sideways.
                override fun getPreferredSize(): Dimension = Dimension(0, super.getPreferredSize().height)
            }
        body.border = JBUI.Borders.empty(0, 8)
        body.add(
            JPanel(BorderLayout(0, JBUI.scale(4))).apply {
                add(title, BorderLayout.NORTH)
                add(row(runButton, editButton, duplicateButton, removeButton), BorderLayout.CENTER)
            },
            BorderLayout.NORTH,
        )
        body.add(details, BorderLayout.CENTER)
        body.add(
            JPanel(BorderLayout(0, JBUI.scale(4))).apply {
                add(
                    JPanel(BorderLayout()).apply {
                        add(findingSummary, BorderLayout.CENTER)
                        add(
                            ActionLink("Open Findings") { session.openPage(SafetyPage.FINDINGS) }.apply { name = "safety-open-FINDINGS" },
                            BorderLayout.EAST,
                        )
                    },
                    BorderLayout.NORTH,
                )
                add(ScrollPaneFactory.createScrollPane(files), BorderLayout.CENTER)
            },
            BorderLayout.SOUTH,
        )
        return ScrollPaneFactory.createScrollPane(body, true)
    }

    private fun refresh() =
        keepFocusWithin(component, list) {
            val progress = session.progress(SafetySource.SCANNER)
            if (!progress.running) requested = emptyMap()
            val previous = selected()?.id
            val scanners = session.scanners
            syncing = true
            list.replaceKeepingPlace(model, scanners, previous ?: scanners.firstOrNull()?.id) { it.id }
            if (list.selectedIndex < 0 && scanners.isNotEmpty()) list.selectedIndex = 0
            syncing = false
            val idle = !progress.running && !session.refreshing
            runEnabledButton.isEnabled = idle && scanners.any { it.enabled }
            stopButton.isEnabled = progress.running
            headerStatus.text =
                listOfNotNull(
                    "The review is loading its files.".takeIf { session.refreshing },
                    "Running: ${progress.done} of ${progress.total} ${progress.unit}".trim().takeIf { progress.running },
                    progress.failure?.let { "The last run failed: $it" },
                    "The review changed after the run: these results are of the earlier files.".takeIf { progress.stale },
                ).joinToString("\n")
            headerStatus.isVisible = headerStatus.text.isNotEmpty()
            showSelected()
        }

    private fun selected(): ScannerConfig? = list.selectedValue

    private fun isRunning(scanner: ScannerConfig): Boolean {
        if (!session.progress(SafetySource.SCANNER).running) return false
        val result = session.scannerResults[scanner.id]
        if (scanner.id in requested) return result == requested[scanner.id]
        return requested.isEmpty() && scanner.enabled && result == null
    }

    private fun status(scanner: ScannerConfig) = scannerStatus(session.scannerResults[scanner.id], isRunning(scanner))

    private fun showSelected() {
        val scanner = selected()
        val idle = !session.progress(SafetySource.SCANNER).running && !session.refreshing
        val builtIn = scanner?.let { builtInScanner(it.id) }
        runButton.isEnabled = scanner != null && idle
        editButton.isEnabled = scanner != null
        duplicateButton.isEnabled = scanner != null
        removeButton.text = if (builtIn != null) "Reset to default" else "Remove"
        removeButton.isEnabled = scanner != null && (builtIn == null || builtIn.copy(enabled = scanner.enabled) != scanner)
        title.text = scanner?.name.orEmpty()
        val text = scanner?.let(::describe) ?: "Select a scanner."
        // Setting equal text again would drop what the reader has selected for copying.
        if (details.text != text) {
            details.text = text
            if (shownDetails != scanner?.id) details.caretPosition = 0
        }
        shownDetails = scanner?.id
        details.accessibleAs("Scanner details")
        showFindings(scanner)
    }

    private fun describe(scanner: ScannerConfig): String {
        val result = session.scannerResults[scanner.id]
        val installed = session.isInstalled(scanner)
        return buildString {
            appendLine(status(scanner).text)
            appendLine(installedText(installed) + if (installed == false) ": '${scanner.executable}' was not found" else "")
            appendLine()
            appendLine(scanner.description.ifBlank { "No description. Whether it uses the network is not known." })
            appendLine()
            appendLine(
                if (scanner.workspace == ScannerWorkspace.PROJECT) {
                    "Runs in the project directory, with your permissions."
                } else {
                    "Runs on a temporary copy of the reviewed files, with your permissions."
                },
            )
            appendLine("Command ({dir} and {output} are filled in for each run):")
            appendLine(commandPreview(scanner.executable, scanner.arguments))
            if (result == null) return@buildString
            result.diagnostics?.let {
                appendLine()
                appendLine("Last command: ${it.commandLine}")
                appendLine("Exit code: ${it.exitCode ?: "none, the process did not finish"}")
                appendLine("Duration: ${it.duration.inWholeMilliseconds / 100 / 10.0} s")
            }
            if (result.run.problems.isNotEmpty()) {
                appendLine()
                appendLine("Problems:")
                result.run.problems.take(MAX_PROBLEMS).forEach { problem ->
                    appendLine("- " + listOfNotNull(problem.path, problem.message).joinToString(": "))
                }
                val more = result.run.problems.size - MAX_PROBLEMS
                if (more > 0) appendLine("- and $more more")
            }
            result.diagnostics?.stderrTail?.takeIf { it.isNotBlank() }?.let {
                appendLine()
                appendLine("End of error output:")
                appendLine(it)
            }
        }.trimEnd()
    }

    private fun showFindings(scanner: ScannerConfig?) {
        val result = scanner?.let { session.scannerResults[it.id] }
        val findings = result?.run?.findings.orEmpty()
        val perFile =
            findings
                .groupingBy { it.location.path }
                .eachCount()
                .toList()
                .sortedBy { it.first }
        files.replaceKeepingPlace(fileModel, perFile, files.selectedValue?.first) { it.first }
        findingSummary.text =
            when {
                result == null -> "No results yet."
                findings.isNotEmpty() ->
                    "${counted(findings.size, "finding")} in ${counted(perFile.size, "file")}."
                result.failure != null -> "No findings were read, because the scanner failed. The files are not checked."
                result.run.cancelled || result.run.problems.isNotEmpty() -> "0 findings, but not everything was checked."
                else -> "0 findings. This does not prove the code is safe."
            }
        files.parent?.parent?.isVisible = perFile.isNotEmpty()
    }

    private fun run(ids: Set<String>?) {
        val wanted = ids ?: session.scanners.filter { it.enabled }.mapTo(HashSet()) { it.id }
        requested = wanted.associateWith { session.scannerResults[it] }
        session.runScanners(ids)
    }

    private fun toggle(scanner: ScannerConfig) =
        session.updateScanners(withScanner(session.scanners, scanner.copy(enabled = !scanner.enabled)))

    private fun add() = save("Add Scanner", ScannerForm(), UUID.randomUUID().toString(), enabled = true)

    private fun editSelected() {
        val scanner = selected() ?: return
        save("Edit Scanner", ScannerForm.of(scanner), scanner.id, scanner.enabled)
    }

    private fun save(
        dialogTitle: String,
        form: ScannerForm,
        id: String,
        enabled: Boolean,
    ) {
        val names = session.scanners.filter { it.id != id }.map { it.name }
        val edited = edit(dialogTitle, form, names) ?: return
        session.updateScanners(withScanner(session.scanners, edited.toConfig(id, enabled)))
        select(id)
    }

    private fun duplicate() {
        val scanner = selected() ?: return
        val copy = duplicateScanner(scanner, session.scanners, UUID.randomUUID().toString())
        session.updateScanners(session.scanners + copy)
        select(copy.id)
    }

    private fun removeOrReset() {
        val scanner = selected() ?: return
        val builtIn = builtInScanner(scanner.id)
        if (builtIn != null) {
            session.updateScanners(withScanner(session.scanners, builtIn.copy(enabled = scanner.enabled)))
        } else if (confirmRemove(scanner)) {
            session.updateScanners(session.scanners.filter { it.id != scanner.id })
        }
    }

    private fun select(id: String) {
        val index = model.items.indexOfFirst { it.id == id }
        if (index < 0) return
        list.selectedIndex = index
        list.ensureIndexIsVisible(index)
    }

    internal fun fileMenu(at: RelativePoint? = null): JPopupMenu =
        JPopupMenu().apply {
            val path = files.selectedValue?.first ?: return@apply
            add(plainMenuItem("Open", ::openFile))
            addSafetyContext(session.project, files, at, session.files(setOf(path)).values.map { SafetyPlace(it) })
        }

    private fun openFile() {
        val scanner = selected() ?: return
        val path = files.selectedValue?.first ?: return
        // The results keep the name the scanner had when it ran.
        val origin = session.scannerResults[scanner.id]?.scanner?.name ?: return
        val ofFile =
            session.findings.filter {
                it.finding.source == SafetySource.SCANNER && it.finding.origin == origin && it.finding.location.path == path
            }
        val earliest = ofFile.minByOrNull { (_, finding) -> finding.location.lines?.first ?: 0 } ?: return
        session.open(earliest)
    }

    /** One row: the checkbox, the name, and in words whether it is installed and how the last run went. */
    private inner class Renderer : javax.swing.ListCellRenderer<ScannerConfig> {
        private val checkBox = JCheckBox()
        private val text =
            object : ColoredListCellRenderer<ScannerConfig>() {
                override fun customizeCellRenderer(
                    list: JList<out ScannerConfig>,
                    value: ScannerConfig,
                    index: Int,
                    selected: Boolean,
                    hasFocus: Boolean,
                ) {
                    val status = status(value)
                    icon = outcomeIcon(status.outcome)
                    append(value.name, SimpleTextAttributes.REGULAR_BOLD_ATTRIBUTES)
                    val failed = status.outcome == ScannerOutcome.FAILED
                    val attributes =
                        if (failed && !selected) {
                            SimpleTextAttributes(SimpleTextAttributes.STYLE_BOLD, JBColor.RED)
                        } else {
                            SimpleTextAttributes.GRAYED_ATTRIBUTES
                        }
                    append("  ${status.text}", attributes)
                    append("  ·  ${installedText(session.isInstalled(value))}", SimpleTextAttributes.GRAYED_ATTRIBUTES)
                }
            }
        private val panel =
            object : JPanel(BorderLayout()) {
                override fun getAccessibleContext() = text.accessibleContext
            }.apply {
                add(checkBox, BorderLayout.WEST)
                add(text, BorderLayout.CENTER)
            }

        override fun getListCellRendererComponent(
            list: JList<out ScannerConfig>,
            value: ScannerConfig,
            index: Int,
            selected: Boolean,
            hasFocus: Boolean,
        ): JComponent {
            text.getListCellRendererComponent(list, value, index, selected, hasFocus)
            checkBox.isSelected = value.enabled
            checkBox.isOpaque = false
            panel.background = UIUtil.getListBackground(selected, list.hasFocus())
            text.isOpaque = false
            text.accessibleContext.accessibleName =
                "${value.name}, ${if (value.enabled) "enabled" else "disabled"}, ${installedText(session.isInstalled(value))}, " +
                status(value).text
            panel.toolTipText = plainTooltip("${value.name}: ${status(value).text}")
            return panel
        }
    }

    private companion object {
        const val CHECKBOX_WIDTH = 24
        const val MAX_PROBLEMS = 50

        /** Rows without an icon keep its space, so that the names line up. */
        fun outcomeIcon(outcome: ScannerOutcome): Icon =
            when (outcome) {
                ScannerOutcome.FAILED -> AllIcons.General.Error
                ScannerOutcome.FINDINGS, ScannerOutcome.INCOMPLETE -> AllIcons.General.Warning
                ScannerOutcome.RUNNING -> AllIcons.Actions.Execute
                ScannerOutcome.NOT_RUN, ScannerOutcome.NO_FINDINGS -> EmptyIcon.ICON_16
            }

        fun button(
            name: String,
            text: String,
            icon: Icon?,
            action: () -> Unit,
        ) = JButton(text, icon).apply {
            this.name = name
            addActionListener { action() }
        }

        /** Buttons that move to further lines in a narrow tool window. */
        fun row(vararg buttons: JComponent): JPanel = JPanel(WrapLayout(FlowLayout.LEFT)).apply { buttons.forEach { add(it) } }

        fun JComponent.onKey(
            code: Int,
            id: String,
            action: () -> Unit,
        ) {
            getInputMap(JComponent.WHEN_FOCUSED).put(KeyStroke.getKeyStroke(code, 0), id)
            actionMap.put(
                id,
                object : AbstractAction() {
                    override fun actionPerformed(e: ActionEvent) = action()
                },
            )
        }
    }
}
