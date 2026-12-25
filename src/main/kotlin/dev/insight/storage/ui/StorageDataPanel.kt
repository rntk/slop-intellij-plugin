package dev.insight.storage.ui

import com.intellij.CommonBundle
import com.intellij.ide.DataManager
import com.intellij.ide.actions.RevealFileAction
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.asContextElement
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.options.SearchableConfigurable
import com.intellij.openapi.options.ShowSettingsUtil
import com.intellij.openapi.options.ex.Settings
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.Messages
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.JBColor
import com.intellij.ui.JBSplitter
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.components.JBTextField
import com.intellij.ui.table.JBTable
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.insight.InsightBundle
import dev.insight.storage.StorageDeleteResult
import dev.insight.storage.StoredDataItem
import dev.insight.storage.formatStorageDeleteFailures
import dev.insight.storage.summarizeStorage
import dev.insight.ui.accessibleAs
import dev.insight.ui.installContextKeys
import dev.insight.ui.uiCoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.event.ActionEvent
import java.awt.event.HierarchyEvent
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.nio.file.Files
import javax.swing.AbstractAction
import javax.swing.DefaultComboBoxModel
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JMenuItem
import javax.swing.JPanel
import javax.swing.JPopupMenu
import javax.swing.KeyStroke
import javax.swing.ListSelectionModel
import javax.swing.SwingConstants
import javax.swing.event.DocumentEvent
import javax.swing.table.AbstractTableModel
import javax.swing.table.DefaultTableCellRenderer
import javax.swing.table.TableRowSorter

private val LOG = logger<StorageDataPanel>()

/** The id of the Insight Chat settings page in plugin.xml; the settings package is above this one. */
internal const val CHAT_SETTINGS_ID = "dev.insight.workbench.chat"

/** Asks with the item's own action text, Cancel and a warning icon; a strong confirmation defaults to Cancel. */
internal val DIALOG_STORAGE_CONFIRM =
    StorageConfirm { confirmation, parent ->
        val options = arrayOf(confirmation.actionText, CommonBundle.getCancelButtonText())
        val default = if (confirmation.strong) 1 else 0
        Messages.showDialog(parent, confirmation.message, confirmation.title, options, default, Messages.getWarningIcon()) == 0
    }

/** The rows of the storage table; replaced in one batch. */
private class StorageTableModel : AbstractTableModel() {
    var items: List<StoredDataItem> = emptyList()
        set(value) {
            field = value
            fireTableDataChanged()
        }

    private val columns =
        listOf("storage.column.item", "storage.column.scope", "storage.column.kind", "storage.column.size", "storage.column.location")

    override fun getRowCount() = items.size

    override fun getColumnCount() = columns.size

    override fun getColumnName(column: Int): String = InsightBundle.message(columns[column])

    override fun getColumnClass(column: Int): Class<*> = if (column == SIZE_COLUMN) Long::class.javaObjectType else String::class.java

    override fun getValueAt(
        row: Int,
        column: Int,
    ): Any {
        val item = items[row]
        return when (column) {
            0 -> item.name
            1 -> item.scope.label
            2 -> item.kind.label
            SIZE_COLUMN -> item.sizeBytes ?: -1L
            else -> item.location
        }
    }

    companion object {
        const val SIZE_COLUMN = 3
    }
}

/**
 * The Storage & Data settings page: lists Insight Workbench's stored data for [project] and the IDE through [gateway],
 * and deletes what the user confirms through [confirm]. It rescans each time it is shown. Dispose it to cancel its work.
 */
internal class StorageDataPanel(
    private val project: Project?,
    private val gateway: StorageGateway,
    private val confirm: StorageConfirm = DIALOG_STORAGE_CONFIRM,
) : Disposable {
    private val scope = uiCoroutineScope(project)
    private var disposed = false
    private var busy = false

    /** A rescan requested while busy; runs when the current operation ends. */
    private var refreshPending = false
    private var loaded = false
    private var scanFailed = false
    private var allItems: List<StoredDataItem> = emptyList()

    internal val summaryLabel =
        JBLabel(InsightBundle.message("storage.summary.scanning")).apply {
            name = "storage-summary"
            foreground = UIUtil.getContextHelpForeground()
        }

    internal val filterField =
        JBTextField().apply {
            name = "storage-filter"
            accessibleAs("Filter stored items")
            emptyText.text = InsightBundle.message("storage.filter.empty.text")
            toolTipText = InsightBundle.message("storage.filter.tooltip")
            document.addDocumentListener(
                object : DocumentAdapter() {
                    override fun textChanged(e: DocumentEvent) = applyFilter()
                },
            )
        }

    internal val categoryCombo =
        ComboBox(DefaultComboBoxModel(StorageFilterCategory.entries.toTypedArray())).apply {
            name = "storage-category"
            accessibleAs("Filter category")
            toolTipText = InsightBundle.message("storage.category.tooltip")
            addActionListener { applyFilter() }
        }

    internal val cleanCachesButton =
        JButton(InsightBundle.message("storage.action.clean.caches")).apply {
            name = "storage-clean-caches"
            toolTipText = InsightBundle.message("storage.action.clean.caches.tooltip")
            isEnabled = false
            addActionListener { cleanCaches() }
        }

    internal val refreshButton =
        JButton(InsightBundle.message("storage.action.refresh")).apply {
            name = "storage-refresh"
            toolTipText = InsightBundle.message("storage.action.refresh.tooltip")
            addActionListener { refresh() }
        }

    private val chatSettingsButton =
        JButton(InsightBundle.message("storage.action.open.settings")).apply {
            name = "storage-open-settings"
            toolTipText = InsightBundle.message("storage.action.open.settings.tooltip")
            addActionListener { openChatSettings() }
        }

    internal val scanErrorLabel = errorLabel("storage-scan-error").apply { text = InsightBundle.message("storage.scan.failed") }
    internal val operationErrorLabel = errorLabel("storage-operation-error")

    private val tableModel = StorageTableModel()

    internal val table =
        JBTable(tableModel).apply {
            name = "storage-table"
            accessibleAs("Stored data items")
            selectionModel.selectionMode = ListSelectionModel.MULTIPLE_INTERVAL_SELECTION
            setShowGrid(false)
            rowSorter = TableRowSorter(tableModel)
            val widths = listOf(240 to 140, 110 to 80, 95 to 70, 90 to 70, 280 to 120)
            widths.forEachIndexed { column, (preferred, min) ->
                columnModel.getColumn(column).apply {
                    preferredWidth = JBUI.scale(preferred)
                    minWidth = JBUI.scale(min)
                }
            }
            columnModel.getColumn(StorageTableModel.SIZE_COLUMN).cellRenderer =
                object : DefaultTableCellRenderer() {
                    init {
                        horizontalAlignment = SwingConstants.RIGHT
                    }

                    override fun setValue(value: Any?) {
                        text = sizeText((value as? Number)?.toLong())
                    }
                }
            selectionModel.addListSelectionListener { if (!it.valueIsAdjusting) updateSelection() }
            inputMap.put(KeyStroke.getKeyStroke(KeyEvent.VK_DELETE, 0), "deleteSelectedStorage")
            inputMap.put(KeyStroke.getKeyStroke(KeyEvent.VK_BACK_SPACE, 0), "deleteSelectedStorage")
            actionMap.put(
                "deleteSelectedStorage",
                object : AbstractAction() {
                    override fun actionPerformed(e: ActionEvent) = deleteSelected()
                },
            )
            addMouseListener(
                object : MouseAdapter() {
                    override fun mousePressed(e: MouseEvent) {
                        if (e.isPopupTrigger) showContextMenu(e)
                    }

                    override fun mouseReleased(e: MouseEvent) {
                        if (e.isPopupTrigger) showContextMenu(e)
                    }
                },
            )
            installContextKeys(
                this,
                focusedBounds = { selectedRow.takeIf { it >= 0 }?.let { getCellRect(it, 0, false) } },
                showMenu = { at ->
                    val pt = at.getPoint(this)
                    showContextMenuAt(pt.x, pt.y)
                },
                showPicker = { at ->
                    val pt = at.getPoint(this)
                    showContextMenuAt(pt.x, pt.y)
                },
            )
        }

    private val detailTitle =
        JBLabel().apply {
            name = "storage-detail-title"
            font = JBFont.label().asBold()
        }

    private val detailDescription =
        JBLabel().apply {
            name = "storage-detail-description"
            foreground = UIUtil.getContextHelpForeground()
            setAllowAutoWrapping(true)
        }

    internal val detailText =
        JBTextArea().apply {
            name = "storage-detail-text"
            accessibleAs("Item details")
            isEditable = false
            lineWrap = true
            wrapStyleWord = true
            font = JBFont.regular()
            border = JBUI.Borders.empty(6)
        }

    init {
        detailTitle.labelFor = detailText
    }

    internal val deleteSelectedButton =
        JButton().apply {
            name = "storage-delete-selected"
            addActionListener { deleteSelected() }
        }

    internal val revealButton =
        JButton(InsightBundle.message("storage.action.reveal")).apply {
            name = "storage-reveal"
            addActionListener { revealSelected() }
        }

    internal val itemSettingsButton =
        JButton(InsightBundle.message("storage.action.open.settings")).apply {
            name = "storage-item-settings"
            addActionListener { openChatSettings() }
        }

    val component: JComponent =
        JPanel(BorderLayout()).apply {
            name = "storage-page"
            preferredSize = Dimension(JBUI.scale(780), JBUI.scale(500))
            add(buildHeader(), BorderLayout.NORTH)
            val left =
                JPanel(BorderLayout()).apply {
                    minimumSize = Dimension(JBUI.scale(340), 0)
                    add(
                        JPanel(BorderLayout()).apply {
                            isOpaque = false
                            add(scanErrorLabel, BorderLayout.NORTH)
                            add(operationErrorLabel, BorderLayout.SOUTH)
                        },
                        BorderLayout.NORTH,
                    )
                    add(JBScrollPane(table), BorderLayout.CENTER)
                }
            add(
                JBSplitter(false, 0.66f).apply {
                    firstComponent = left
                    secondComponent = buildInspectorPanel()
                    setHonorComponentsMinimumSize(true)
                },
                BorderLayout.CENTER,
            )
            // Rescan whenever the page is shown, e.g. on returning from Insight Chat settings in the same dialog.
            addHierarchyListener { e ->
                if ((e.changeFlags and HierarchyEvent.SHOWING_CHANGED.toLong()) != 0L && isShowing) refresh()
            }
        }

    init {
        updateEmptyText()
        updateSelection()
    }

    /** Rescans; when an operation is running, the rescan follows it. */
    fun refresh() = runOperation(null)

    internal fun selectedItems(): List<StoredDataItem> = table.selectedRows.map { tableModel.items[table.convertRowIndexToModel(it)] }

    private fun applyScan(items: List<StoredDataItem>) {
        loaded = true
        allItems = sortItems(items)
        summaryLabel.text = summaryText(summarizeStorage(allItems))
        applyFilter()
    }

    private fun applyFilter() {
        val previousIds = selectedItems().mapTo(HashSet()) { it.id }
        val category = categoryCombo.selectedItem as? StorageFilterCategory ?: StorageFilterCategory.ALL
        tableModel.items = filterItems(allItems, filterField.text, category)
        table.clearSelection()
        for (modelRow in retainedSelection(previousIds, tableModel.items)) {
            val viewRow = table.convertRowIndexToView(modelRow)
            if (viewRow >= 0) table.addRowSelectionInterval(viewRow, viewRow)
        }
        updateEmptyText()
        updateSelection()
    }

    private fun updateEmptyText() {
        table.emptyText.text = emptyTableText(loaded, scanFailed, allItems.isNotEmpty())
    }

    private fun updateSelection() {
        val details = selectionDetails(selectedItems())
        detailTitle.text = details.title
        detailDescription.text = details.description
        detailText.text = details.details
        detailText.caretPosition = 0
        deleteSelectedButton.text = details.deleteText
        deleteSelectedButton.isEnabled = !busy && details.canDelete
        revealButton.isEnabled = !busy && details.canReveal
        itemSettingsButton.isVisible = details.opensSettings
        cleanCachesButton.isEnabled = !busy && cleanCachesPlan(allItems) != null
        refreshButton.isEnabled = !busy
    }

    private fun cleanCaches() {
        if (busy) return
        val plan = cleanCachesPlan(allItems) ?: return
        if (confirm.confirm(plan.confirmation, component)) runOperation { gateway.cleanCaches(plan.targets) }
    }

    private fun deleteSelected() {
        if (busy) return
        val plan = deletePlan(selectedItems()) ?: return
        if (confirm.confirm(plan.confirmation, component)) runOperation { gateway.delete(plan.targets) }
    }

    /** Runs [operation] if any, then rescans; a plain rescan requested while busy is queued, an operation is dropped. */
    private fun runOperation(operation: (suspend () -> StorageDeleteResult)?) {
        if (disposed) return
        if (busy) {
            if (operation == null) refreshPending = true
            return
        }
        busy = true
        operationErrorLabel.isVisible = false
        updateSelection()
        table.setPaintBusy(true)
        // The page lives in the modal Settings dialog: resume there, not after it closes.
        scope.launch(ModalityState.stateForComponent(component).asContextElement()) {
            val operationError =
                operation
                    ?.let { attempt("Storage cleanup operation failed", it) }
                    ?.fold({ result -> formatStorageDeleteFailures(result.failures) }, { e ->
                        InsightBundle.message(
                            "storage.delete.failed.generic",
                            e.message?.takeIf(String::isNotBlank) ?: e.javaClass.simpleName,
                        ) to
                            null
                    })
            val scanned = attempt("Could not scan Insight stored data") { gateway.scan() }
            busy = false
            table.setPaintBusy(false)
            scanFailed = scanned.isFailure
            scanErrorLabel.isVisible = scanFailed
            refreshButton.text = InsightBundle.message(if (scanFailed) "action.inline.retry" else "storage.action.refresh")
            scanned.onSuccess(::applyScan)
            if (scanFailed && !loaded) summaryLabel.text = ""
            operationError?.let { (text, tooltip) ->
                operationErrorLabel.text = text
                operationErrorLabel.toolTipText = tooltip
                operationErrorLabel.isVisible = true
            }
            updateEmptyText()
            updateSelection()
            if (refreshPending) {
                refreshPending = false
                refresh()
            }
        }
    }

    /** The result of [block], or its failure logged; cancellation propagates. */
    private suspend fun <T> attempt(
        failureLog: String,
        block: suspend () -> T,
    ): Result<T> =
        try {
            Result.success(block())
        } catch (e: Exception) {
            if (e is CancellationException || e is ProcessCanceledException) throw e
            LOG.warn(failureLog, e)
            Result.failure(e)
        }

    private fun revealSelected() {
        val path = selectedItems().singleOrNull()?.diskPath ?: return
        if (Files.isDirectory(path)) RevealFileAction.openDirectory(path) else RevealFileAction.openFile(path)
    }

    /** Selects Insight Chat settings in the Settings dialog showing this page, or opens them in their own dialog. */
    private fun openChatSettings() {
        val settings = Settings.KEY.getData(DataManager.getInstance().getDataContext(component))
        val chat = settings?.find(CHAT_SETTINGS_ID)
        if (settings != null && chat != null) {
            settings.select(chat) // This page rescans when shown again.
        } else {
            ShowSettingsUtil.getInstance().showSettingsDialog(project, { (it as? SearchableConfigurable)?.id == CHAT_SETTINGS_ID }, null)
            refresh()
        }
    }

    private fun showContextMenu(e: MouseEvent) {
        val row = table.rowAtPoint(e.point)
        if (row >= 0 && !table.isRowSelected(row)) table.setRowSelectionInterval(row, row)
        showContextMenuAt(e.x, e.y)
    }

    private fun showContextMenuAt(
        x: Int,
        y: Int,
    ) {
        val details = selectionDetails(selectedItems())
        val menu = JPopupMenu()
        if (details.canDelete && !busy) menu.add(JMenuItem(details.deleteText).apply { addActionListener { deleteSelected() } })
        if (details.canReveal) {
            menu.add(
                JMenuItem(InsightBundle.message("storage.action.reveal")).apply { addActionListener { revealSelected() } },
            )
        }
        if (details.opensSettings) {
            menu.add(
                JMenuItem(InsightBundle.message("storage.action.open.settings")).apply {
                    addActionListener { openChatSettings() }
                },
            )
        }
        if (menu.componentCount > 0) menu.show(table, x, y)
    }

    private fun buildHeader(): JComponent =
        JPanel(BorderLayout(0, JBUI.scale(6))).apply {
            border = JBUI.Borders.emptyBottom(8)
            add(
                JPanel(BorderLayout(JBUI.scale(8), 0)).apply {
                    isOpaque = false
                    add(summaryLabel, BorderLayout.CENTER)
                    add(
                        JPanel(FlowLayout(FlowLayout.RIGHT, JBUI.scale(6), 0)).apply {
                            isOpaque = false
                            add(cleanCachesButton)
                            add(refreshButton)
                            add(chatSettingsButton)
                        },
                        BorderLayout.EAST,
                    )
                },
                BorderLayout.NORTH,
            )
            add(
                JPanel(BorderLayout(JBUI.scale(8), 0)).apply {
                    isOpaque = false
                    add(filterField, BorderLayout.CENTER)
                    add(categoryCombo, BorderLayout.EAST)
                },
                BorderLayout.SOUTH,
            )
        }

    private fun buildInspectorPanel(): JComponent =
        JPanel(BorderLayout(0, JBUI.scale(8))).apply {
            border = JBUI.Borders.empty(0, 10)
            minimumSize = Dimension(JBUI.scale(240), 0)
            add(
                JPanel(BorderLayout(0, JBUI.scale(4))).apply {
                    isOpaque = false
                    add(detailTitle, BorderLayout.NORTH)
                    add(detailDescription, BorderLayout.CENTER)
                },
                BorderLayout.NORTH,
            )
            add(JBScrollPane(detailText), BorderLayout.CENTER)
            add(
                JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(6), 0)).apply {
                    isOpaque = false
                    add(deleteSelectedButton)
                    add(revealButton)
                    add(itemSettingsButton)
                },
                BorderLayout.SOUTH,
            )
        }

    private fun errorLabel(id: String) =
        JBLabel().apply {
            name = id
            foreground = JBColor.RED
            border = JBUI.Borders.empty(6, 10)
            setAllowAutoWrapping(true)
            isVisible = false
        }

    override fun dispose() {
        disposed = true
        scope.cancel()
    }
}
