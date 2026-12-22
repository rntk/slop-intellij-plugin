package dev.insight.chat

import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.ui.awt.RelativePoint
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.labels.LinkLabel
import com.intellij.ui.table.JBTable
import com.intellij.util.ui.JBUI
import dev.insight.InsightBundle
import dev.insight.agent.FileTrace
import dev.insight.agent.TraceDocument
import dev.insight.agent.TraceKey
import dev.insight.agent.TraceLineRange
import dev.insight.agent.mergeRanges
import dev.insight.agent.traceCoverage
import dev.insight.agent.traceLineRanges
import dev.insight.agent.traceLines
import dev.insight.context.installContextKeys
import dev.insight.context.prepareContextPicker
import dev.insight.ui.accessibleAs
import dev.insight.ui.showFocusRing
import java.awt.BorderLayout
import java.awt.Component
import java.awt.GridLayout
import java.awt.Point
import java.awt.event.ActionEvent
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.AbstractAction
import javax.swing.AbstractCellEditor
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JMenuItem
import javax.swing.JPanel
import javax.swing.JPopupMenu
import javax.swing.JTable
import javax.swing.KeyStroke
import javax.swing.ListSelectionModel
import javax.swing.table.DefaultTableModel
import javax.swing.table.TableCellEditor
import javax.swing.table.TableCellRenderer

/** A compact, deterministic view of the source supplied during each chat turn. */
internal class FileTracePanel(
    private val project: Project,
    private val openRange: (TraceDocument, IntRange) -> Unit = FileTraceNavigator(project)::open,
) : JPanel(BorderLayout(0, JBUI.scale(6))) {
    private data class Row(
        val document: TraceDocument,
        val ranges: List<IntRange>,
    ) {
        val lines by lazy { traceLineRanges(document, ranges) }
        val coverage by lazy { if (document.key.kind == "Unavailable") "Unknown" else traceCoverage(document, ranges) }
    }

    private var traces = emptyList<FileTrace>()
    private var rows = emptyList<Row>()
    private var updating = false
    private val turns = ComboBox<String>().apply { accessibleAs("Conversation turn") }
    private val status = JBLabel()
    private val model =
        object : DefaultTableModel(arrayOf("File", "Version", "Read", "Lines read"), 0) {
            override fun isCellEditable(
                row: Int,
                column: Int,
            ) = column == 3 && rows[row].lines.isNotEmpty()
        }
    private val table =
        object : JBTable(model) {
            override fun getToolTipText(event: MouseEvent): String? {
                val row = rowAtPoint(event.point).takeIf { it >= 0 }?.let { rows[convertRowIndexToModel(it)] } ?: return null
                return when (columnAtPoint(event.point).takeIf { it >= 0 }?.let(::convertColumnIndexToModel)) {
                    0 -> row.document.key.path
                    2 -> "${row.coverage} content characters; overlapping reads count once"
                    3 -> "Click a range to open and highlight it. Partial means only part of a line was read."
                    else -> null
                }
            }
        }.apply {
            accessibleAs("Referenced files")
            selectionModel.selectionMode = ListSelectionModel.SINGLE_SELECTION
            autoCreateRowSorter = true
            preferredScrollableViewportSize = JBUI.size(360, 160)
            putClientProperty("terminateEditOnFocusLost", true)
            emptyText.text = "No files read yet"
            columnModel.getColumn(0).apply {
                minWidth = JBUI.scale(100)
                preferredWidth = JBUI.scale(220)
            }
            columnModel.getColumn(1).apply {
                minWidth = JBUI.scale(55)
                preferredWidth = JBUI.scale(60)
            }
            columnModel.getColumn(2).apply {
                minWidth = JBUI.scale(65)
                preferredWidth = JBUI.scale(70)
            }
            columnModel.getColumn(3).apply {
                minWidth = JBUI.scale(110)
                preferredWidth = JBUI.scale(150)
            }
        }

    init {
        add(
            JPanel(BorderLayout(JBUI.scale(6), 0)).apply {
                add(JLabel("Turn").apply { labelFor = turns }, BorderLayout.WEST)
                add(turns, BorderLayout.CENTER)
            },
            BorderLayout.NORTH,
        )
        add(JBScrollPane(table), BorderLayout.CENTER)
        add(status, BorderLayout.SOUTH)
        status.toolTipText =
            "Percentage of content sent to the model in successful requests. Project means current project content; other versions are review snapshots. Presentation calls alone do not count as model reads. Overlapping reads count once."
        val links = RangeCells()
        table.columnModel.getColumn(3).apply {
            cellRenderer = links
            cellEditor = links
        }
        table.rowSorter.addRowSorterListener { updateRowHeights() }
        table.addMouseListener(contextMenuListener { event -> table.rowAtPoint(event.point) to rangeAt(event) })
        installContextKeys(
            table,
            focusedBounds = { table.selectedRow.takeIf { it >= 0 }?.let { table.getCellRect(it, 0, false) } },
            showMenu = { at -> table.selectedRow.takeIf { it >= 0 }?.let { showContextMenu(it, null, table, at.point) } },
            showPicker = { at -> table.selectedRow.takeIf { it >= 0 }?.let { showContext(it, null, table, at.point) } },
        )
        table.getInputMap(WHEN_FOCUSED).put(KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, 0), "file-trace-open-range")
        table.actionMap.put(
            "file-trace-open-range",
            object : AbstractAction() {
                override fun actionPerformed(e: ActionEvent) {
                    val viewRow = table.selectedRow
                    if (viewRow < 0) return
                    val row = rows.getOrNull(table.convertRowIndexToModel(viewRow)) ?: return
                    val range = row.lines.firstOrNull() ?: return
                    openRange(row.document, range.lines)
                }
            },
        )
        turns.addActionListener { if (!updating) renderFiles() }
        render(emptyList())
    }

    fun render(value: List<FileTrace>) {
        val followLatest = traces.isEmpty() || turns.selectedIndex == traces.lastIndex
        val old = turns.selectedIndex
        val changedTurns = traces != value
        traces = value.toList()
        updating = true
        if (changedTurns) {
            turns.removeAllItems()
            value.forEachIndexed { index, trace -> turns.addItem("${index + 1}: ${trace.question.replace('\n', ' ').take(45)}") }
            if (value.isNotEmpty()) turns.selectedIndex = if (followLatest) value.lastIndex else old.coerceIn(value.indices)
        }
        updating = false
        renderFiles()
    }

    private fun renderFiles() {
        val data = traces.getOrNull(turns.selectedIndex)?.snapshot()
        val accepted = data?.requests.orEmpty().filter { it.state == "Accepted" }
        val evidence =
            accepted
                .flatMap { it.evidence.entries }
                .groupBy({ it.key }, { it.value })
                .mapValues { mergeRanges(it.value.flatten()) }
        val paths = evidence.keys.map { it.path }.toSet() + data?.reads.orEmpty().keys
        val documents = data?.documents.orEmpty()
        val next =
            documents.values.filter { it.key.path in paths }.map { Row(it, evidence[it.key].orEmpty()) } +
                (paths - documents.keys.map { it.path }.toSet()).sorted().map {
                    Row(
                        TraceDocument(TraceKey(it, "Unavailable"), ""),
                        emptyList(),
                    )
                }
        if (rows != next) {
            val selected = table.selectedRow.takeIf { it >= 0 }?.let { rows[table.convertRowIndexToModel(it)].document.key }
            table.cellEditor?.cancelCellEditing()
            updating = true
            model.rowCount = 0
            rows = next
            rows.forEach { row ->
                model.addRow(
                    arrayOf(
                        row.document.key.path,
                        row.document.key.kind,
                        row.coverage.substringBefore(' '),
                        traceLines(row.document, row.ranges),
                    ),
                )
            }
            updating = false
            updateRowHeights()
            rows.indexOfFirst { it.document.key == selected }.takeIf { it >= 0 }?.let {
                val view = table.convertRowIndexToView(it)
                table.setRowSelectionInterval(view, view)
            }
        }
        status.text =
            if (rows.isEmpty()) {
                "No files read yet"
            } else {
                "${paths.size} file${if (paths.size == 1) "" else "s"} · Click a line range to open"
            }
        if (accepted.any { it.unparsed > 0 }) status.text += " · Some content unmeasured"
    }

    /** The row and, over the Lines read column, the line range under [event]. */
    private fun rangeAt(event: MouseEvent): TraceLineRange? {
        val view = table.rowAtPoint(event.point).takeIf { it >= 0 } ?: return null
        if (table.columnAtPoint(event.point).let { if (it < 0) -1 else table.convertColumnIndexToModel(it) } != 3) return null
        val lines = rows[table.convertRowIndexToModel(view)].lines
        val cell = table.getCellRect(view, 3, false)
        return lineRangeAt(lines, event.y - cell.y, cell.height)
    }

    private fun contextMenuListener(target: (MouseEvent) -> Pair<Int, TraceLineRange?>) =
        object : MouseAdapter() {
            override fun mousePressed(e: MouseEvent) = popup(e)

            override fun mouseReleased(e: MouseEvent) = popup(e)

            private fun popup(e: MouseEvent) {
                if (!e.isPopupTrigger) return
                val (view, range) = target(e)
                if (view < 0) return
                e.consume()
                showContextMenu(view, range, e.component, e.point)
            }
        }

    /** Offers Context… for the file of table row [view], around [range] when the pointer is on one. */
    private fun showContextMenu(
        view: Int,
        range: TraceLineRange?,
        owner: Component,
        point: Point,
    ) {
        val document = rows[table.convertRowIndexToModel(view)].document
        if (!traceDocumentHasContext(document)) return
        JPopupMenu()
            .apply {
                add(
                    JMenuItem(InsightBundle.message("action.Insight.PickContext.text")).apply {
                        name = "file-trace-action:Context"
                        addActionListener { showContext(view, range, owner, point) }
                    },
                )
            }.show(owner, point.x, point.y)
    }

    private fun showContext(
        view: Int,
        range: TraceLineRange?,
        owner: Component,
        point: Point,
    ) {
        val row = rows[table.convertRowIndexToModel(view)]
        if (!traceDocumentHasContext(row.document)) return
        val lines = (range ?: row.lines.firstOrNull())?.lines
        prepareContextPicker(project, owner as? JComponent ?: table, RelativePoint(owner, point)) {
            traceContextPick(project, row.document, lines)
        }
    }

    private fun updateRowHeights() {
        if (updating) return
        for (view in 0 until table.rowCount) {
            val row = rows[table.convertRowIndexToModel(view)]
            table.setRowHeight(view, maxOf(1, row.lines.size) * (table.getFontMetrics(table.font).height + JBUI.scale(4)) + JBUI.scale(4))
        }
    }

    /** Real link controls in the cell editor provide mouse and keyboard navigation. */
    private inner class RangeCells :
        AbstractCellEditor(),
        TableCellRenderer,
        TableCellEditor {
        private var editingValue: Any? = null

        override fun getCellEditorValue(): Any? = editingValue

        override fun getTableCellRendererComponent(
            table: JTable,
            value: Any?,
            selected: Boolean,
            focus: Boolean,
            row: Int,
            column: Int,
        ): Component = cell(row, selected)

        override fun getTableCellEditorComponent(
            table: JTable,
            value: Any?,
            selected: Boolean,
            row: Int,
            column: Int,
        ): Component {
            editingValue = value
            return cell(row, selected).apply {
                // JTable forwards the initiating click before the editor's first layout pass.
                setSize(table.getCellRect(row, column, false).size)
                doLayout()
            }
        }

        private fun cell(
            view: Int,
            selected: Boolean,
        ): JPanel {
            val row = rows[table.convertRowIndexToModel(view)]
            return JPanel(GridLayout(0, 1)).apply {
                border = JBUI.Borders.empty(2, 4)
                background = if (selected) table.selectionBackground else table.background
                if (row.lines.isEmpty()) {
                    add(
                        JLabel("None").apply {
                            foreground =
                                if (selected) table.selectionForeground else table.foreground
                        },
                    )
                }
                row.lines.forEach { range ->
                    add(
                        LinkLabel(range.label, null, { _, clicked ->
                            cancelCellEditing()
                            openRange(row.document, clicked.lines)
                        }, range).apply {
                            addMouseListener(
                                contextMenuListener { _ -> table.convertRowIndexToView(rows.indexOf(row)) to range },
                            )
                            toolTipText = "Open ${row.document.key.path}:${range.label} (${row.document.key.kind.lowercase()})"
                            isFocusable = true
                            showFocusRing()
                            for (key in listOf(KeyEvent.VK_ENTER, KeyEvent.VK_SPACE)) {
                                val id = "file-trace-link-$key"
                                getInputMap(WHEN_FOCUSED).put(KeyStroke.getKeyStroke(key, 0), id)
                                actionMap.put(
                                    id,
                                    object : AbstractAction() {
                                        override fun actionPerformed(e: ActionEvent) {
                                            cancelCellEditing()
                                            openRange(row.document, range.lines)
                                        }
                                    },
                                )
                            }
                        },
                    )
                }
            }
        }
    }
}

/** The one of [lines], stacked evenly in a cell [height] pixels tall, that is [offsetY] pixels below its top. */
internal fun lineRangeAt(
    lines: List<TraceLineRange>,
    offsetY: Int,
    height: Int,
): TraceLineRange? {
    if (lines.isEmpty() || height <= 0) return null
    return lines[(offsetY * lines.size / height).coerceIn(0, lines.lastIndex)]
}
