package dev.insight.review.ui

import com.intellij.openapi.Disposable
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.openapi.util.Disposer
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.JBColor
import com.intellij.ui.awt.RelativePoint
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.table.JBTable
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import com.intellij.util.ui.WrapLayout
import dev.insight.core.describeFailure
import dev.insight.core.runCatchingReported
import dev.insight.review.LineSide
import dev.insight.review.safety.SafetyLocation
import dev.insight.review.safety.SafetySource
import dev.insight.review.safety.checks.SafetyPresetKind
import dev.insight.review.safety.llm.SafetyReadKind
import dev.insight.ui.AccessibleCanvas
import dev.insight.ui.accessibleAs
import dev.insight.ui.firstFocus
import dev.insight.ui.uiCoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Component
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Graphics
import java.awt.event.MouseEvent
import javax.swing.DefaultListCellRenderer
import javax.swing.JComponent
import javax.swing.JList
import javax.swing.JPanel
import javax.swing.JPopupMenu
import javax.swing.JTable
import javax.swing.ListSelectionModel
import javax.swing.ScrollPaneConstants
import javax.swing.SwingConstants
import javax.swing.event.DocumentEvent
import javax.swing.table.AbstractTableModel
import javax.swing.table.DefaultTableCellRenderer
import javax.swing.table.TableCellRenderer

private val LLM_LOG = logger<SafetyLlmPage>()

/**
 * Runs the LLM scan and shows which rows of which files the model was given, so that a gap is seen rather than taken for a
 * clean result.
 */
internal class SafetyLlmPage(
    private val session: SafetySession,
    parent: Disposable,
) {
    private val disposable = Disposer.newDisposable(parent, "Safety LLM scan")
    private val scope = uiCoroutineScope(session.project)

    /** What the estimate depends on besides the files themselves. */
    private data class EstimateKey(
        val fileCount: Int,
        val refreshing: Boolean,
        val stale: Boolean,
    )

    private var estimateKey: EstimateKey? = null
    private var estimating: Job? = null
    private var estimate: SafetyEstimate? = null
    private var allRows: List<SafetyFileRow> = emptyList()
    private var updating = false
    private var loading: Job? = null

    /** The file and coverage that the evidence pane shows, so that a run reloads it only when they change. */
    private var shownFile: Pair<SafetyFileRow, Boolean>? = null

    // Run

    val focusArea =
        JBTextArea(3, 40).apply {
            name = "safety-scan-focus"
            lineWrap = true
            wrapStyleWord = true
            font = JBFont.label()
            border = JBUI.Borders.empty(4)
            emptyText.text = "Optional: what to look for in particular"
            accessibleAs("Focus of the scan", "Optional. What the model should look for in particular.")
            text = session.scanFocus
            focusByTab()
        }
    val runButton =
        PillButton("Run scan", "safety-scan-run", primary = true) { runOrStop() }
    private val progressLabel =
        JBLabel().apply {
            name = "safety-scan-progress"
            foreground = UIUtil.getContextHelpForeground()
        }
    private val summaryText = plainText("safety-scan-summary").apply { font = JBFont.label().asBold() }
    private val notesText = plainText("safety-scan-notes")
    private val sentNote =
        plainText("safety-scan-sent-note").apply {
            text = SAFETY_SENT_NOTE
            foreground = UIUtil.getContextHelpForeground()
        }

    // Files

    private val tableModel = FileTableModel()
    val table: JBTable =
        object : JBTable(tableModel) {
            override fun getToolTipText(event: MouseEvent): String? {
                val row = tableModel.rows.getOrNull(rowAtPoint(event.point)) ?: return null
                return plainTooltip("${row.path}\n${row.status}")
            }
        }.apply {
            name = "safety-scan-files"
            accessibleAs("Files of the scan")
            setSelectionMode(ListSelectionModel.MULTIPLE_INTERVAL_SELECTION)
            setShowGrid(false)
            emptyText.text = "No scan yet"
            tableHeader.reorderingAllowed = false
            val plain = PlainCellRenderer()
            val coverage = CoverageCellRenderer()
            listOf<Triple<Int, Int, TableCellRenderer>>(
                Triple(60, 220, plain),
                Triple(70, 100, coverage),
                Triple(40, 60, PlainCellRenderer().apply { horizontalAlignment = SwingConstants.CENTER }),
                Triple(60, 150, plain),
            ).forEachIndexed { index, (minimum, preferred, renderer) ->
                columnModel.getColumn(index).apply {
                    minWidth = JBUI.scale(minimum)
                    preferredWidth = JBUI.scale(preferred)
                    cellRenderer = renderer
                }
            }
        }
    val gapsOnlyBox =
        PillCheckBox("Only files with gaps", "safety-scan-gaps-only", "Hide the files that were sent in full").apply {
            addActionListener { showFiles() }
        }
    val rescanButton =
        PillButton("Scan again", "safety-scan-again", "Scan the selected files again and keep the results of the others") {
            scan(selectedRows().map { it.path }.toSet())
        }
    val rescanGapsButton =
        PillButton("Scan files with gaps", "safety-scan-gaps", "Scan every file again that was not sent in full") { scan(gapPaths()) }

    // Evidence

    val evidenceView = SafetyEvidenceView(session.project, "What the model was sent", table).also { Disposer.register(disposable, it) }
    private val evidenceNote =
        plainText("safety-scan-evidence-note").apply { foreground = UIUtil.getContextHelpForeground() }
    private val legend =
        JPanel(WrapLayout(FlowLayout.LEFT, JBUI.scale(10), 0)).apply {
            name = "safety-scan-legend"
            listOf(SafetyRowMark.SENT, SafetyRowMark.PARTLY, SafetyRowMark.NOT_SENT).forEach { add(LegendEntry(it)) }
            add(JBLabel("Unmarked: blank rows").apply { foreground = UIUtil.getContextHelpForeground() })
        }
    private val readsModel = ReplaceableListModel<String>()
    private val readsList =
        JBList(readsModel).apply {
            name = "safety-scan-reads"
            accessibleAs("Extra context the model read. It does not count as coverage.")
            cellRenderer = PlainListRenderer()
            visibleRowCount = 4
            setExpandableItemsEnabled(false)
            fixedCellHeight = getFontMetrics(font).height + JBUI.scale(4)
        }
    private val readsPanel =
        JPanel(BorderLayout()).apply {
            name = "safety-scan-reads-panel"
            isVisible = false
            border = JBUI.Borders.customLineTop(JBColor.border())
            add(
                plainText("safety-scan-reads-title").apply {
                    text = "The model also read these through tools. This does not count as coverage."
                    border = JBUI.Borders.empty(6, 10)
                },
                BorderLayout.NORTH,
            )
            add(JBScrollPane(readsList).apply { border = JBUI.Borders.empty() }, BorderLayout.CENTER)
        }

    val component: JComponent =
        JPanel(BorderLayout()).apply {
            name = "safety-llm"
            add(runPanel(), BorderLayout.NORTH)
            add(
                adaptiveSplitter(0.48f).apply {
                    firstComponent = filesPanel()
                    secondComponent = evidencePanel()
                },
                BorderLayout.CENTER,
            )
            firstFocus { if (tableModel.rowCount > 0) table else focusArea }
        }

    private val updates = SafetyRefresh(disposable) { refresh() }

    init {
        Disposer.register(disposable) { scope.cancel() }
        table.selectionModel.addListSelectionListener { if (!updating && !it.valueIsAdjusting) showSelection() }
        focusArea.document.addDocumentListener(
            object : DocumentAdapter() {
                override fun textChanged(e: DocumentEvent) = showNotes()
            },
        )
        table.installRowContext(::fileMenu)
        readsList.installRowContext(::readMenu)
        session.addListener(disposable) { updates.request() }
        refresh()
    }

    private fun runPanel(): JComponent {
        val area =
            JBScrollPane(focusArea).apply {
                horizontalScrollBarPolicy = ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER
            }
        val controls =
            JPanel(WrapLayout(FlowLayout.LEFT, JBUI.scale(6), JBUI.scale(2))).apply {
                add(runButton)
                add(safetyPresetButton(SafetyPresetKind.LLM_FOCUS, focusArea, this))
                add(progressLabel)
            }
        return JPanel(BorderLayout(0, JBUI.scale(4))).apply {
            border = JBUI.Borders.compound(JBUI.Borders.customLineBottom(JBColor.border()), JBUI.Borders.empty(8, 10))
            add(area, BorderLayout.NORTH)
            add(controls, BorderLayout.CENTER)
            add(notesText, BorderLayout.SOUTH)
        }
    }

    private fun filesPanel(): JComponent =
        JPanel(BorderLayout()).apply {
            minimumSize = JBUI.size(200, 80)
            add(
                JPanel(BorderLayout(0, JBUI.scale(2))).apply {
                    border = JBUI.Borders.empty(8, 10, 4, 10)
                    add(summaryText, BorderLayout.NORTH)
                    add(sentNote, BorderLayout.CENTER)
                    add(
                        JPanel(WrapLayout(FlowLayout.LEFT, JBUI.scale(4), JBUI.scale(2))).apply {
                            add(gapsOnlyBox)
                            add(rescanButton)
                            add(rescanGapsButton)
                        },
                        BorderLayout.SOUTH,
                    )
                },
                BorderLayout.NORTH,
            )
            add(JBScrollPane(table).apply { border = JBUI.Borders.empty() }, BorderLayout.CENTER)
        }

    private fun evidencePanel(): JComponent =
        JPanel(BorderLayout()).apply {
            minimumSize = JBUI.size(200, 80)
            add(
                JPanel(BorderLayout(0, JBUI.scale(2))).apply {
                    border = JBUI.Borders.empty(8, 0, 4, 0)
                    add(evidenceNote.apply { border = JBUI.Borders.empty(0, 10) }, BorderLayout.NORTH)
                    add(legend, BorderLayout.CENTER)
                },
                BorderLayout.NORTH,
            )
            add(evidenceView.component, BorderLayout.CENTER)
            add(readsPanel, BorderLayout.SOUTH)
        }

    // Content

    private fun refresh() {
        val progress = session.progress(SafetySource.LLM)
        val run = session.runs[SafetySource.LLM]
        updateEstimate(progress)
        runButton.text = safetyRunLabel(progress.running, estimate?.requests)
        runButton.isEnabled = progress.running || !session.refreshing
        runButton.toolTipText =
            when {
                progress.running -> "Stop the scan and keep what it found"
                session.refreshing -> "The review is still loading its files"
                else -> "Send every file of the review to the model"
            }
        progressLabel.text = safetyProgressText(progress).orEmpty()
        showNotes()
        val rows = safetyFileRows(run, session.findings)
        summaryText.text = if (run == null) "Nothing has been sent to a model yet." else safetyCoverageSummary(rows)
        sentNote.isVisible = run != null
        if (rows != allRows) {
            allRows = rows
            showFiles()
        } else {
            showSelection()
        }
        val reads = session.contextReads.map(::safetyContextReadText)
        if (reads != readsModel.items) readsModel.replace(reads)
        readsPanel.isVisible = reads.isNotEmpty()
    }

    private fun showNotes() {
        val notes =
            safetyScanNotes(
                session.runs[SafetySource.LLM],
                session.progress(SafetySource.LLM),
                session.scanFocus,
                focusArea.text,
            ).joinToString("\n")
        if (notesText.text != notes) notesText.text = notes
        notesText.isVisible = notes.isNotEmpty()
    }

    /** Estimating reads every file, so it runs again only when the files may have changed. */
    private fun updateEstimate(progress: SafetyProgress) {
        val key = EstimateKey(session.fileCount, session.refreshing, progress.stale)
        if (key == estimateKey) return
        estimateKey = key
        estimate = null
        estimating?.cancel()
        if (session.refreshing) return
        estimating =
            scope.launch {
                estimate = runCatchingReported(LLM_LOG, "Could not estimate the safety scan") { session.estimateScan() }.getOrNull()
                updates.request()
            }
    }

    private fun showFiles() {
        val selected = selectedRows().mapTo(hashSetOf()) { it.path }
        val rows = if (gapsOnlyBox.isSelected) allRows.filter { it.hasGaps } else allRows
        table.emptyText.text =
            when {
                allRows.isNotEmpty() -> "Every file was sent in full"
                session.runs[SafetySource.LLM] == null -> "No scan yet"
                else -> "No file was sent"
            }
        updating = true
        try {
            tableModel.show(rows)
            val selection = table.selectionModel
            selection.valueIsAdjusting = true
            rows.forEachIndexed { index, row -> if (row.path in selected) selection.addSelectionInterval(index, index) }
            if (selection.isSelectionEmpty && rows.isNotEmpty()) selection.setSelectionInterval(0, 0)
            selection.valueIsAdjusting = false
        } finally {
            updating = false
        }
        showSelection()
    }

    private fun selectedRows(): List<SafetyFileRow> = table.selectedRows.toList().mapNotNull(tableModel.rows::getOrNull)

    private fun gapPaths(): Set<String> = allRows.filter { it.hasGaps && it.coverage != null }.mapTo(linkedSetOf()) { it.path }

    private fun showSelection() {
        val rows = selectedRows()
        val ready = !session.refreshing && !session.progress(SafetySource.LLM).running
        rescanButton.isEnabled = ready && rows.isNotEmpty()
        rescanButton.text = if (rows.size > 1) "Scan ${rows.size} files again" else "Scan again"
        val gaps = gapPaths().size
        rescanGapsButton.isEnabled = ready && gaps > 0
        rescanGapsButton.text = if (gaps > 0) "Scan files with gaps ($gaps)" else "Scan files with gaps"
        showEvidence(rows.singleOrNull(), rows.size)
    }

    private fun showEvidence(
        row: SafetyFileRow?,
        selected: Int,
    ) {
        if (row == null) {
            loading?.cancel()
            shownFile = null
            legend.isVisible = false
            evidenceNote.text = ""
            evidenceView.message(if (selected > 1) "$selected files selected." else "Select a file to see what the model was sent.")
            return
        }
        val stale = session.progress(SafetySource.LLM).stale
        val previous = shownFile
        if (previous == row to stale) return
        shownFile = row to stale
        loading?.cancel()
        loading =
            scope.launch {
                val waiting =
                    launch {
                        delay(200)
                        if (previous?.first?.path != row.path) evidenceView.message("Loading the file…")
                    }
                val result =
                    runCatchingReported(LLM_LOG, "Could not load the text of a scanned file") {
                        session.evidence(row.path)?.let { withContext(Dispatchers.Default) { SafetySourceText.of(it) to it.rows.size } }
                    }
                waiting.cancel()
                val loaded = result.getOrNull()
                if (loaded == null) {
                    legend.isVisible = false
                    evidenceNote.text = "${row.path}: ${row.status}"
                    val failure = result.exceptionOrNull()?.let { ": ${describeFailure(it)}" } ?: "."
                    evidenceView.message("The text of this file cannot be shown$failure")
                } else {
                    // A run in progress updates the file that is being read; that must not scroll it.
                    val first = if (previous?.first?.path == row.path) null else 1
                    showMarks(row, loaded.first, loaded.second, stale, first)
                }
            }
    }

    private fun showMarks(
        row: SafetyFileRow,
        text: SafetySourceText,
        rowCount: Int,
        stale: Boolean,
        scrollTo: Int?,
    ) {
        // Row numbers of an earlier text would mark the wrong rows, which is worse than no marks.
        val coverage = row.coverage?.takeIf { !stale && it.totalRows == rowCount }
        legend.isVisible = coverage != null
        evidenceNote.text =
            when {
                row.coverage == null -> "${row.path}: ${row.status}"
                coverage == null -> "${row.path} changed after the scan, so its rows are not marked."
                else -> "${row.path}: ${row.percentText} sent"
            }
        val marks =
            if (coverage == null) {
                emptyMap()
            } else {
                mapOf(
                    SafetyRowMark.SENT to coverage.sent,
                    SafetyRowMark.PARTLY to coverage.partial,
                    SafetyRowMark.NOT_SENT to coverage.missing,
                )
            }
        val firstGap = coverage?.let { it.missing + it.partial }?.minOfOrNull { it.first }
        evidenceView.show(text, marks, scrollTo?.let { firstGap ?: it })
    }

    // Menus

    internal fun fileMenu(at: RelativePoint? = null): JPopupMenu =
        JPopupMenu().apply {
            val paths = selectedRows().map { it.path }
            val files = session.files(paths.toSet())
            addSafetyContext(session.project, table, at, paths.mapNotNull { files[it] }.map { SafetyPlace(it) })
            add(plainMenuItem(rescanButton.text) { rescanButton.doClick() }.apply { isEnabled = rescanButton.isEnabled })
        }

    /** The model may have read files outside the review, which are picked as they are in the project now. */
    internal fun readMenu(at: RelativePoint? = null): JPopupMenu =
        JPopupMenu().apply {
            val read = session.contextReads.getOrNull(readsList.selectedIndex) ?: return@apply
            // The lines of a diff are rows of the patch.
            val lines = (read.lines + read.partial).minByOrNull { it.first }.takeIf { read.kind != SafetyReadKind.PATCH }
            val file = session.files(setOf(read.path))[read.path]
            if (file == null || read.kind == SafetyReadKind.PROJECT) {
                addReviewContextItem(this, session.project, at) { projectFilePick(session.project, read.path, lines) }
            } else {
                val side = if (read.kind == SafetyReadKind.BEFORE) LineSide.BEFORE else LineSide.AFTER
                val place = SafetyPlace(file, "Read by the model") { SafetyLocation(file.path, lines, side) }
                addSafetyContext(session.project, readsList, at, listOf(place))
            }
        }

    // Actions

    private fun runOrStop() {
        if (session.progress(SafetySource.LLM).running) session.stop(SafetySource.LLM) else scan(null)
    }

    /** The session asks before a large run. */
    private fun scan(paths: Set<String>?) {
        if (paths != null && paths.isEmpty()) return
        session.runScan(focusArea.text.trim(), paths)
    }
}

private class FileTableModel : AbstractTableModel() {
    var rows: List<SafetyFileRow> = emptyList()
        private set

    fun show(next: List<SafetyFileRow>) {
        rows = next
        fireTableDataChanged()
    }

    override fun getRowCount() = rows.size

    override fun getColumnCount() = COLUMNS.size

    override fun getColumnName(column: Int) = COLUMNS[column]

    override fun getValueAt(
        row: Int,
        column: Int,
    ): Any =
        when (column) {
            0 -> rows[row].path
            1 -> rows[row]
            2 -> rows[row].findings
            else -> rows[row].status
        }

    private companion object {
        val COLUMNS = listOf("File", "Sent", "Findings", "Status")
    }
}

/** Shows paths and messages literally; a plain table label would read one that starts with `<html>` as markup. */
private class PlainCellRenderer : DefaultTableCellRenderer() {
    init {
        putClientProperty("html.disable", true)
    }
}

private class PlainListRenderer : DefaultListCellRenderer() {
    init {
        putClientProperty("html.disable", true)
    }

    override fun getListCellRendererComponent(
        list: JList<*>?,
        value: Any?,
        index: Int,
        isSelected: Boolean,
        cellHasFocus: Boolean,
    ): Component =
        super.getListCellRendererComponent(list, value, index, isSelected, cellHasFocus).also {
            border = JBUI.Borders.empty(0, 10)
        }
}

/** A bar with the share in words, so it reads without its colour. */
private class CoverageCellRenderer :
    AccessibleCanvas(),
    TableCellRenderer {
    private var text = ""
    private var share = 0
    private var gaps = false
    private var rowBackground: Color = JBColor.background()
    private var rowForeground: Color = JBColor.foreground()

    override fun getTableCellRendererComponent(
        table: JTable,
        value: Any?,
        isSelected: Boolean,
        hasFocus: Boolean,
        row: Int,
        column: Int,
    ): Component {
        val file = value as? SafetyFileRow
        text = file?.percentText.orEmpty()
        share = file?.percent ?: 0
        gaps = file?.hasGaps == true
        font = table.font
        rowBackground = if (isSelected) table.selectionBackground else table.background
        rowForeground = if (isSelected) table.selectionForeground else table.foreground
        accessibleAs("$text sent")
        return this
    }

    override fun getPreferredSize() = Dimension(JBUI.scale(100), getFontMetrics(font).height + JBUI.scale(4))

    override fun paintComponent(g: Graphics) {
        g.color = rowBackground
        g.fillRect(0, 0, width, height)
        g.font = font
        val metrics = g.fontMetrics
        val textWidth = metrics.stringWidth("100%")
        val bar = (width - textWidth - JBUI.scale(16)).coerceAtLeast(0)
        val barHeight = JBUI.scale(6)
        val y = (height - barHeight) / 2
        g.color = JBColor.border()
        g.fillRect(JBUI.scale(4), y, bar, barHeight)
        g.color = if (gaps) GAPS else COMPLETE
        g.fillRect(JBUI.scale(4), y, bar * share / 100, barHeight)
        g.color = rowForeground
        g.drawString(text, width - JBUI.scale(4) - metrics.stringWidth(text), (height - metrics.height) / 2 + metrics.ascent)
    }

    private companion object {
        val GAPS = JBColor(0xD9822B, 0xE0A050)
        val COMPLETE = JBColor(0x4F9E5B, 0x6AAB73)
    }
}

/** A swatch with the meaning of [mark]. */
private class LegendEntry(
    private val mark: SafetyRowMark,
) : JBLabel(mark.gutter?.let { "${mark.label} (\"$it\")" } ?: mark.label) {
    init {
        border = JBUI.Borders.emptyLeft(16)
    }

    override fun getMinimumSize(): Dimension = preferredSize

    override fun paintComponent(g: Graphics) {
        super.paintComponent(g)
        val size = JBUI.scale(11)
        val y = (height - size) / 2
        g.color = mark.background(EditorColorsManager.getInstance().globalScheme)
        g.fillRect(0, y, size, size)
        g.color = JBColor.border()
        g.drawRect(0, y, size, size)
    }
}
