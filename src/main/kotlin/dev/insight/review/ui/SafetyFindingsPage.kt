package dev.insight.review.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.keymap.KeymapUtil
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.util.Disposer
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.JBColor
import com.intellij.ui.SearchTextField
import com.intellij.ui.awt.RelativePoint
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBScrollPane
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.insight.review.CanvasTabKey.SafetyPage
import dev.insight.review.safety.KeyedFinding
import dev.insight.review.safety.SafetyDismissal
import dev.insight.review.safety.SafetyFilter
import dev.insight.review.safety.SafetyFiltered
import dev.insight.review.safety.SafetyOrder
import dev.insight.review.safety.SafetySeverity
import dev.insight.review.safety.SafetySource
import dev.insight.review.safety.SafetyTriageView
import dev.insight.review.safety.TriagedFinding
import dev.insight.review.safety.filterSafetyFindings
import dev.insight.review.safety.severitiesAtLeast
import dev.insight.ui.accessibleAs
import dev.insight.ui.firstFocus
import dev.insight.ui.followRowFocus
import dev.insight.ui.keepFocusWithin
import dev.insight.ui.moveDownTo
import dev.insight.ui.uiCoroutineScope
import kotlinx.coroutines.cancel
import java.awt.BorderLayout
import java.awt.FlowLayout
import java.awt.GridBagLayout
import java.awt.Point
import java.awt.event.ActionEvent
import java.awt.event.InputEvent
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.AbstractAction
import javax.swing.ButtonGroup
import javax.swing.DefaultListSelectionModel
import javax.swing.JButton
import javax.swing.JCheckBoxMenuItem
import javax.swing.JComponent
import javax.swing.JMenuItem
import javax.swing.JPanel
import javax.swing.JPopupMenu
import javax.swing.JRadioButtonMenuItem
import javax.swing.JViewport
import javax.swing.KeyStroke
import javax.swing.ListSelectionModel
import javax.swing.SwingConstants
import javax.swing.SwingUtilities
import javax.swing.event.DocumentEvent

private val DISMISS_KEY = KeyStroke.getKeyStroke(KeyEvent.VK_DELETE, 0)
private val REASON_KEY = KeyStroke.getKeyStroke(KeyEvent.VK_DELETE, InputEvent.CTRL_DOWN_MASK)
private val REOPEN_KEY = KeyStroke.getKeyStroke(KeyEvent.VK_DELETE, InputEvent.SHIFT_DOWN_MASK)
private val OPEN_KEY = KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, 0)

private fun keyHint(key: KeyStroke) = " (${KeymapUtil.getKeystrokeText(key)})"

/**
 * The findings of every check in one list beside the selected one, with triage and export. A status line always says what
 * was not checked, so that a short or empty list is never read as a clean result.
 */
internal class SafetyFindingsPage(
    private val session: SafetySession,
    parent: Disposable,
) {
    private val disposable = Disposer.newDisposable(parent, "Safety findings")
    private val scope = uiCoroutineScope(session.project)

    private var filter = SafetyFilter()
    private val collapsed = mutableSetOf<String>()
    private var filtered = SafetyFiltered(emptyList(), filterSafetyFindings(emptyList(), emptyMap()).counts, 0)

    /** The part of [filter] that another view chose, as last shown. */
    private var fileScope: SafetyFileScope? = null
    private var lastFindings: List<KeyedFinding>? = null
    private var lastDismissals: Map<String, SafetyDismissal> = emptyMap()

    /** Where the selection goes once the session has dismissed [ids]. */
    private class PendingMove(
        val ids: Set<String>,
        val next: String?,
    )

    private var pendingMove: PendingMove? = null
    private var updating = false

    // List

    private val model = ReplaceableListModel<SafetyListRow>()
    private val renderer = SafetyFindingRenderer()
    val list: JBList<SafetyListRow> =
        object : JBList<SafetyListRow>(model) {
            override fun getScrollableTracksViewportWidth() = true

            override fun getToolTipText(event: MouseEvent): String? =
                when (val row = rowAt(event.point)?.let(model::getElementAt)) {
                    is SafetyFindingRow ->
                        plainTooltip(
                            "${row.title}\n${row.location}\n\nOpen${keyHint(OPEN_KEY)} · Dismiss${keyHint(DISMISS_KEY)} · " +
                                "Dismiss with a reason${keyHint(REASON_KEY)} · Reopen${keyHint(REOPEN_KEY)}",
                        )
                    is SafetyGroupRow -> plainTooltip("${row.text}\n\nFold or unfold with Left and Right")
                    null -> null
                }

            override fun updateUI() {
                super.updateUI()
                fixRowSize()
            }
        }.apply {
            name = "safety-findings-list"
            accessibleAs("Safety findings")
            selectionMode = ListSelectionModel.MULTIPLE_INTERVAL_SELECTION
            cellRenderer = renderer
            setExpandableItemsEnabled(false)
            followRowFocus()
        }

    // Header

    private val countLabel =
        JBLabel().apply {
            name = "safety-findings-count"
            font = JBFont.label().asBold()
        }
    val searchField =
        SearchTextField(false).apply {
            name = "safety-findings-search"
            textEditor.emptyText.text = "Search findings"
            textEditor.accessibleAs("Search findings")
            textEditor.toolTipText = "Every word must occur in the title, detail, rule, path or tool"
            textEditor.moveDownTo { list.takeIf { it.isShowing && model.size > 0 } }
        }
    private val searchDebounce = TypingDebounce { setFilter(filter.copy(search = searchField.text)) }
    private val sourceButton = menuButton("safety-filter-source", "Which checks to show", ::sourceMenu)
    private val severityButton = menuButton("safety-filter-severity", "Which severities to show", ::severityMenu)
    private val triageButton = menuButton("safety-filter-triage", "Show open or dismissed findings", ::triageMenu)
    private val changedOnlyBox =
        PillCheckBox("Changed lines only", "safety-filter-changed", "Hide findings on lines the diff did not change").apply {
            isVisible = session.isDiff
            addActionListener { setFilter(filter.copy(changedOnly = isSelected)) }
        }
    private val fileScopeButton =
        PillButton("", "safety-filter-files", icon = AllIcons.Actions.Close, primary = true) { showAllFiles() }.apply {
            putClientProperty("html.disable", true)
            horizontalTextPosition = SwingConstants.LEADING
            isVisible = false
        }
    private val orderButton = menuButton("safety-order", "Group the list by severity or by file", ::orderMenu)
    private val exportMenu =
        SafetyExportMenu(
            session.project,
            scope,
            items = { safetyExportItems(filtered.items, selectedItems()) },
            scopeText = { safetyExportScopeText(filtered.items.size, selectedItems().size) },
            context = { items, secrets -> safetyExportContext(session, filter, items, secrets) },
        )
    private val exportButton =
        menuButton(
            "safety-export",
            "Copy or save the selected findings, or all that are shown",
            exportMenu::build,
        ).apply { text = "Export" }

    private val statusLabel =
        JBLabel().apply {
            name = "safety-not-checked"
            putClientProperty("html.disable", true)
            foreground = UIUtil.getContextHelpForeground()
        }
    private val statusLink =
        ActionLink("Details") { showNotChecked() }.apply {
            name = "safety-not-checked-details"
            accessibleAs("Details of what was not checked")
        }

    // Triage

    private val dismissButton =
        PillButton("Dismiss", "safety-dismiss", "Hide as not a problem, then select the next one${keyHint(DISMISS_KEY)}") { dismiss() }
    private val reasonButton =
        PillButton("Dismiss with reason…", "safety-dismiss-reason", "Dismiss and note why${keyHint(REASON_KEY)}") { dismissWithReason() }
    private val reopenButton = PillButton("Reopen", "safety-reopen", "Undo the dismissal${keyHint(REOPEN_KEY)}") { reopen() }
    private val openButton = PillButton("Open", "safety-open", "Open the file at the finding${keyHint(OPEN_KEY)}") { open() }

    val details = SafetyFindingDetails(session, scope, disposable, list, listOf(openButton, dismissButton, reasonButton, reopenButton))

    // Empty list. The session itself asks before a large run.

    private val emptyTitle = JBLabel().apply { font = JBFont.h4().asBold() }
    private val emptyText =
        plainText("safety-findings-empty-text").apply {
            foreground = UIUtil.getContextHelpForeground()
            columns = 34
        }
    private val clearFiltersButton = JButton("Clear filters").apply { addActionListener { clearFilters() } }
    private val runScannersButton = JButton("Run scanners").apply { addActionListener { session.runScanners() } }
    private val runScanButton = JButton("Run LLM scan").apply { addActionListener { session.runScan(session.scanFocus) } }
    private val runChecksButton = JButton("Run checks").apply { addActionListener { session.runChecks(session.checkQuestions) } }
    private val emptyButtons = listOf(clearFiltersButton, runScannersButton, runScanButton, runChecksButton)

    /** Where each check is set up and says what it did. */
    private val pageLinks =
        listOf(SafetyPage.SCANNERS to "Scanners", SafetyPage.LLM_SCAN to "LLM scan", SafetyPage.CHECKS to "Checks").map { (page, label) ->
            ActionLink("Open $label") { session.openPage(page) }.apply { name = "safety-open-${page.name}" }
        }
    private val emptyPanel =
        JPanel(GridBagLayout()).apply {
            name = "safety-findings-empty"
            add(
                JPanel(BorderLayout(0, JBUI.scale(8))).apply {
                    border = JBUI.Borders.empty(16)
                    add(emptyTitle, BorderLayout.NORTH)
                    add(emptyText, BorderLayout.CENTER)
                    add(
                        JPanel(BorderLayout(0, JBUI.scale(8))).apply {
                            add(JPanel(FlowLayout(FlowLayout.LEFT, 0, 0)).apply { emptyButtons.forEach(::add) }, BorderLayout.NORTH)
                            add(
                                JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(8), 0)).apply { pageLinks.forEach(::add) },
                                BorderLayout.SOUTH,
                            )
                        },
                        BorderLayout.SOUTH,
                    )
                },
            )
        }

    private val splitter =
        adaptiveSplitter(0.42f).apply {
            firstComponent =
                JBScrollPane(list).apply {
                    border = JBUI.Borders.empty()
                    minimumSize = JBUI.size(200, 80)
                }
            secondComponent = details.component
        }

    private val body: JPanel =
        JPanel(BorderLayout()).apply {
            name = "safety-findings-body"
            firstFocus { if (model.size > 0) list else (emptyButtons + pageLinks).firstOrNull { it.isVisible && it.isEnabled } }
        }

    val component: JComponent =
        JPanel(BorderLayout()).apply {
            name = "safety-findings"
            add(
                JPanel(BorderLayout()).apply {
                    border = JBUI.Borders.customLineBottom(JBColor.border())
                    add(
                        JPanel(SafetyHeaderLayout()).apply {
                            name = "safety-findings-header"
                            border = JBUI.Borders.empty(6, 10, 4, 10)
                            add(countLabel)
                            add(searchField)
                            add(fileScopeButton)
                            listOf(sourceButton, severityButton, triageButton, changedOnlyBox, orderButton, exportButton).forEach(::add)
                        },
                        BorderLayout.CENTER,
                    )
                    add(
                        JPanel(BorderLayout(JBUI.scale(8), 0)).apply {
                            border = JBUI.Borders.empty(0, 10, 6, 10)
                            add(statusLabel, BorderLayout.CENTER)
                            add(statusLink, BorderLayout.EAST)
                        },
                        BorderLayout.SOUTH,
                    )
                },
                BorderLayout.NORTH,
            )
            add(body, BorderLayout.CENTER)
        }

    private val updates = SafetyRefresh(disposable) { refresh(force = false) }

    init {
        Disposer.register(disposable) {
            searchDebounce.stop()
            scope.cancel()
        }
        searchField.addDocumentListener(
            object : DocumentAdapter() {
                override fun textChanged(e: DocumentEvent) = searchDebounce.changed(typing = true)
            },
        )
        list.addListSelectionListener { if (!updating && !it.valueIsAdjusting) showSelection() }
        installMouse()
        installKeys()
        session.addListener(disposable) { updates.request() }
        refresh(force = true)
    }

    // Content

    private fun refresh(force: Boolean) {
        val findings = session.findings
        val dismissals = session.dismissals
        val scopeChanged = session.fileScope != fileScope
        if (scopeChanged) {
            fileScope = session.fileScope
            filter = filter.copy(files = fileScope?.paths)
        }
        if (force || scopeChanged || findings !== lastFindings || dismissals != lastDismissals) {
            lastFindings = findings
            lastDismissals = HashMap(dismissals)
            filtered = filterSafetyFindings(findings, lastDismissals, filter)
            replaceRows()
            showFilters()
        }
        showStatus()
    }

    private fun setFilter(next: SafetyFilter) {
        if (next == filter) return
        filter = next
        refresh(force = true)
    }

    private fun showAllFiles() {
        session.showFiles(null)
        updates.now()
    }

    private fun clearFilters() {
        val order = filter.order
        filter = SafetyFilter(order = order)
        fileScope = null
        session.showFiles(null)
        changedOnlyBox.isSelected = false
        searchField.text = ""
        searchDebounce.stop()
        refresh(force = true)
    }

    /** Whether more is hidden than the dismissed findings. */
    private fun hasFilters() = filter.copy(order = SafetyOrder.SEVERITY) != SafetyFilter()

    /** Puts the current rows into the list; the selection, the folded groups and the place on screen stay as they are. */
    private fun replaceRows() {
        val old = model.items
        val next = safetyListRows(filtered.items, filter.order, collapsed)
        val index = HashMap<String, Int>(next.size * 2)
        next.forEachIndexed { position, row -> index[row.id] = position }

        val selected = list.selectedIndices.mapTo(linkedSetOf()) { old[it].id }
        val lead = list.leadSelectionIndex.takeIf { it in old.indices }?.let { old[it].id }
        val move = pendingMove?.takeIf { move -> move.ids.all { it in lastDismissals } }
        if (move != null) pendingMove = null
        val kept = selected.filter { it in index }
        val target =
            when {
                move?.next != null && move.next in index && move.ids.containsAll(selected) -> listOf(move.next)
                kept.isNotEmpty() -> kept
                else -> {
                    val fallback = nextSafetyRow(old, selected) { it in index } ?: next.firstOrNull { it is SafetyFindingRow }?.id
                    listOfNotNull(fallback ?: next.firstOrNull()?.id)
                }
            }
        val moved = target != kept

        updating = true
        try {
            keepingPlace(old, index) { model.replace(next) }
            select(target.mapNotNull(index::get).sorted(), lead?.let(index::get))
        } finally {
            updating = false
        }
        if (moved && selected.isNotEmpty()) index[target.firstOrNull()]?.let(list::ensureIndexIsVisible)
        showBody()
        showSelection()
    }

    private fun select(
        rows: List<Int>,
        lead: Int?,
    ) {
        val selection = list.selectionModel
        selection.valueIsAdjusting = true
        list.clearSelection()
        var start = 0
        while (start < rows.size) {
            var end = start
            while (end + 1 < rows.size && rows[end + 1] == rows[end] + 1) end++
            selection.addSelectionInterval(rows[start], rows[end])
            start = end + 1
        }
        if (lead != null && lead in rows) (selection as? DefaultListSelectionModel)?.moveLeadSelectionIndex(lead)
        selection.valueIsAdjusting = false
    }

    /** Runs [change] and then scrolls so that the row the reader looks at is where it was; a list at its top stays there. */
    private fun keepingPlace(
        old: List<SafetyListRow>,
        index: Map<String, Int>,
        change: () -> Unit,
    ) {
        val viewport = list.parent as? JViewport
        val top = viewport?.viewPosition?.y ?: 0
        val rowHeight = list.fixedCellHeight
        if (viewport == null || top <= 0 || rowHeight <= 0) return change()
        // The first visible row that is still there; the selected one would do too, but may be off screen.
        val first = top / rowHeight
        val anchor = (first until minOf(first + viewport.height / rowHeight + 1, old.size)).firstOrNull { old[it].id in index }
        val offset = anchor?.let { it * rowHeight - top }
        change()
        list.setSize(list.width, list.preferredSize.height)
        val y =
            if (anchor != null && offset != null) index.getValue(old[anchor].id) * rowHeight - offset else top
        viewport.viewPosition = Point(viewport.viewPosition.x, y.coerceIn(0, maxOf(0, list.height - viewport.height)))
    }

    private fun showBody() {
        val shown = if (model.size > 0) splitter else emptyPanel
        if (shown.parent === body) return
        keepFocusWithin(body, fallback = searchField.textEditor) {
            body.removeAll()
            body.add(shown, BorderLayout.CENTER)
            body.revalidate()
            body.repaint()
        }
    }

    private fun showFilters() {
        val counts = filtered.counts
        countLabel.text = safetyShownText(filtered.items.size, filtered.total)
        sourceButton.text = safetyChoiceText("Source", SafetySource.entries, filter.sources) { it.label }
        sourceButton.primary = filter.sources.size < SafetySource.entries.size
        severityButton.text = safetyChoiceText("Severity", SafetySeverity.entries, filter.severities) { it.label }
        severityButton.primary = filter.severities.size < SafetySeverity.entries.size
        triageButton.text = "${filter.triage.label} (${counts.triage[filter.triage] ?: 0})"
        triageButton.primary = filter.triage != SafetyTriageView.OPEN
        changedOnlyBox.text = "Changed lines only (${counts.changedOnly})"
        orderButton.text = filter.order.label
        fileScopeButton.isVisible = fileScope != null
        fileScope?.let { files ->
            fileScopeButton.text = "Files: ${files.label.trimEnd('/').substringAfterLast('/')}"
            fileScopeButton.toolTipText = plainTooltip("Only findings of ${files.label}\nClick to show those of all files")
        }
    }

    private fun showStatus() {
        val states = safetyCheckStates(session)
        val line = safetyNotCheckedLine(states)
        if (statusLabel.text != line) {
            statusLabel.text = line
            statusLabel.toolTipText = plainTooltip(line)
        }
        if (model.size > 0) return
        emptyTitle.text = safetyEmptyTitle(states, filtered.total, hasFilters())
        val text = safetyEmptyText(states, session.scanners.any { it.enabled }, session.checksUnavailable)
        if (emptyText.text != text) emptyText.text = text
        val idle = states.associate { it.source to (it.run == null && !it.progress.running) }

        fun offer(
            button: JButton,
            offered: Boolean,
        ) {
            button.isVisible = offered
            button.isEnabled = !session.refreshing
        }
        keepFocusWithin(body, fallback = searchField.textEditor) {
            clearFiltersButton.isVisible = filtered.total > 0 && hasFilters()
            offer(runScannersButton, idle.getValue(SafetySource.SCANNER) && session.scanners.any { it.enabled })
            offer(runScanButton, idle.getValue(SafetySource.LLM))
            val checksReady = session.checksUnavailable == null && session.checkQuestions.isNotEmpty()
            offer(runChecksButton, idle.getValue(SafetySource.CHECK) && checksReady)
        }
    }

    private fun showNotChecked() {
        val area =
            plainText("safety-not-checked-text").apply {
                isFocusable = true
                border = JBUI.Borders.empty(8)
                text = safetyNotCheckedDetails(safetyCheckStates(session), session.isDiff)
                caretPosition = 0
                accessibleAs("What was not checked")
            }
        val scroll = JBScrollPane(area).apply { preferredSize = JBUI.size(520, 320) }
        JBPopupFactory
            .getInstance()
            .createComponentPopupBuilder(scroll, area)
            .setTitle("What Was Not Checked")
            .setRequestFocus(true)
            .setResizable(true)
            .setMovable(true)
            .createPopup()
            .showUnderneathOf(statusLink)
    }

    // Selection and triage

    fun selectedItems(): List<TriagedFinding> = list.selectedValuesList.mapNotNull { (it as? SafetyFindingRow)?.item }

    private fun showSelection() {
        val items = selectedItems()
        val open = items.count { it.dismissal == null }
        val dismissed = items.size - open
        openButton.isEnabled = items.isNotEmpty()
        dismissButton.isEnabled = open > 0
        dismissButton.text = if (open > 1) "Dismiss $open" else "Dismiss"
        reasonButton.isEnabled = open > 0
        reopenButton.isVisible = dismissed > 0
        reopenButton.text = if (dismissed > 1) "Reopen $dismissed" else "Reopen"
        when (items.size) {
            0 -> details.showMessage("Select a finding to read it.")
            1 -> details.show(items.single())
            else -> details.showMessage("${items.size} findings selected.")
        }
    }

    private fun dismiss(reason: String? = null) {
        val keys = selectedItems().filter { it.dismissal == null }.map { it.key }
        if (keys.isEmpty()) return
        val selected = list.selectedValuesList.mapTo(hashSetOf()) { it.id }
        pendingMove = PendingMove(keys.toSet(), nextSafetyRow(model.items, selected)).takeIf { selected == keys.toSet() }
        session.dismiss(keys, reason)
        updates.now()
    }

    private fun dismissWithReason() {
        if (selectedItems().none { it.dismissal == null }) return
        val reason = Messages.showInputDialog(component, "Why is this not a problem? (optional)", "Dismiss", null) ?: return
        dismiss(reason.trim().takeIf { it.isNotEmpty() })
    }

    private fun reopen() {
        val keys = selectedItems().filter { it.dismissal != null }.map { it.key }
        if (keys.isEmpty()) return
        session.reopen(keys)
        updates.now()
    }

    private fun open() {
        val lead = list.leadSelectionIndex.takeIf { it in 0 until model.size && list.isSelectedIndex(it) } ?: list.selectedIndex
        when (val row = model.items.getOrNull(lead)) {
            is SafetyFindingRow -> session.open(row.item.keyed)
            is SafetyGroupRow -> setExpanded(row.group, !row.expanded)
            null -> Unit
        }
    }

    /** Folds or unfolds [group]. Its header takes the selection of rows that disappear. */
    private fun setExpanded(
        group: String,
        expanded: Boolean,
    ) {
        if (expanded == group !in collapsed) return
        if (!expanded) {
            val header = model.items.indexOfFirst { it is SafetyGroupRow && it.group == group }
            val hidesSelection = list.selectedValuesList.any { it is SafetyFindingRow && it.group == group }
            if (header >= 0 && hidesSelection) list.selectedIndex = header
        }
        if (expanded) collapsed -= group else collapsed += group
        replaceRows()
    }

    private fun setAllExpanded(expanded: Boolean) {
        val groups = model.items.filterIsInstance<SafetyGroupRow>()
        val selected = model.items.getOrNull(list.selectedIndex)
        if (!expanded && selected is SafetyFindingRow) {
            list.selectedIndex = model.items.indexOfFirst { it is SafetyGroupRow && it.group == selected.group }
        }
        if (expanded) collapsed -= groups.map { it.group }.toSet() else collapsed += groups.map { it.group }
        replaceRows()
    }

    // Menus

    private fun menuButton(
        name: String,
        tooltip: String,
        menu: () -> JPopupMenu,
    ) = PillButton("", name, tooltip, AllIcons.General.ArrowDown).apply {
        horizontalTextPosition = SwingConstants.LEADING
        addActionListener { menu().show(this, 0, height) }
    }

    fun sourceMenu(): JPopupMenu =
        JPopupMenu().apply {
            for (source in SafetySource.entries) {
                add(
                    checkItem(source.label, filtered.counts.sources[source], source in filter.sources) { on ->
                        setFilter(filter.copy(sources = if (on) filter.sources + source else filter.sources - source))
                    },
                )
            }
            addSeparator()
            add(plainMenuItem("All sources") { setFilter(filter.copy(sources = SafetySource.entries.toSet())) })
        }

    fun severityMenu(): JPopupMenu =
        JPopupMenu().apply {
            for (severity in SafetySeverity.entries) {
                add(
                    checkItem(severity.label, filtered.counts.severities[severity], severity in filter.severities) { on ->
                        setFilter(filter.copy(severities = if (on) filter.severities + severity else filter.severities - severity))
                    },
                )
            }
            addSeparator()
            for (floor in SAFETY_SEVERITY_FLOORS) {
                val chosen = severitiesAtLeast(floor)
                add(plainMenuItem("${floor.label} and above, and unrated") { setFilter(filter.copy(severities = chosen)) })
            }
            add(plainMenuItem("All severities") { setFilter(filter.copy(severities = SafetySeverity.entries.toSet())) })
        }

    fun triageMenu(): JPopupMenu =
        radioMenu(SafetyTriageView.entries, filter.triage, { "${it.label}  ${filtered.counts.triage[it] ?: 0}" }) {
            setFilter(filter.copy(triage = it))
        }

    fun orderMenu(): JPopupMenu = radioMenu(SafetyOrder.entries, filter.order, { it.label }) { setFilter(filter.copy(order = it)) }

    fun exportMenu(): JPopupMenu = exportMenu.build()

    private fun checkItem(
        label: String,
        count: Int?,
        selected: Boolean,
        changed: (Boolean) -> Unit,
    ) = JCheckBoxMenuItem("$label  ${count ?: 0}", selected).apply { addActionListener { changed(isSelected) } }

    private fun <T> radioMenu(
        choices: List<T>,
        current: T,
        label: (T) -> String,
        chosen: (T) -> Unit,
    ): JPopupMenu {
        val group = ButtonGroup()
        return JPopupMenu().apply {
            for (choice in choices) {
                add(
                    JRadioButtonMenuItem(label(choice), choice == current).apply {
                        group.add(this)
                        addActionListener { chosen(choice) }
                    },
                )
            }
        }
    }

    /** The places of the selected findings; a selected group stands for all findings in it. */
    internal fun selectedPlaces(): List<SafetyPlace> {
        val rows = list.selectedValuesList
        val groups = rows.filterIsInstance<SafetyGroupRow>().mapTo(hashSetOf()) { it.group }
        val keys = rows.mapTo(hashSetOf()) { it.id }
        val items = filtered.items.filter { it.key in keys || groups.isNotEmpty() && safetyGroup(it, filter.order) in groups }
        return safetyPlaces(session, items)
    }

    fun contextMenu(at: RelativePoint? = null): JPopupMenu =
        JPopupMenu().apply {
            fun item(
                text: String,
                key: KeyStroke?,
                enabled: Boolean,
                action: () -> Unit,
            ) = add(
                JMenuItem(text).apply {
                    accelerator = key
                    isEnabled = enabled
                    addActionListener { action() }
                },
            )
            val items = selectedItems()
            val open = items.count { it.dismissal == null }
            item("Open", OPEN_KEY, items.isNotEmpty(), ::open)
            addSafetyContext(session.project, list, at, selectedPlaces())
            addSeparator()
            item(dismissButton.text, DISMISS_KEY, open > 0) { dismiss() }
            item("Dismiss with reason…", REASON_KEY, open > 0, ::dismissWithReason)
            item(reopenButton.text, REOPEN_KEY, items.size > open, ::reopen)
            addSeparator()
            item("Fold all groups", null, enabled = true) { setAllExpanded(false) }
            item("Unfold all groups", null, enabled = true) { setAllExpanded(true) }
        }

    // Input

    private fun JBList<*>.fixRowSize() {
        fixedCellHeight = renderer.rowHeight(this)
        // Without a fixed width the list would measure every row; it takes the width of the viewport anyway.
        fixedCellWidth = JBUI.scale(200)
    }

    private fun rowAt(point: Point): Int? {
        val index = list.locationToIndex(point)
        return index.takeIf { it >= 0 && list.getCellBounds(it, it)?.contains(point) == true }
    }

    private fun installMouse() {
        list.fixRowSize()
        list.addMouseListener(
            object : MouseAdapter() {
                override fun mousePressed(e: MouseEvent) {
                    if (e.isPopupTrigger) return
                    val row = rowAt(e.point)?.let(model::getElementAt) as? SafetyGroupRow ?: return
                    if (SwingUtilities.isLeftMouseButton(e) && e.clickCount == 1 && e.x < JBUI.scale(SafetyFindingRenderer.GROUP_TEXT_X)) {
                        setExpanded(row.group, !row.expanded)
                    }
                }

                override fun mouseClicked(e: MouseEvent) {
                    if (SwingUtilities.isLeftMouseButton(e) && e.clickCount == 2 && rowAt(e.point) != null) open()
                }
            },
        )
        list.installRowContext(::contextMenu)
    }

    /** The keys belong to the list alone, so typing in the search field never triggers them. */
    private fun installKeys() {
        fun bind(
            id: String,
            vararg keys: KeyStroke,
            action: () -> Unit,
        ) {
            keys.forEach { list.getInputMap(JComponent.WHEN_FOCUSED).put(it, id) }
            list.actionMap.put(
                id,
                object : AbstractAction() {
                    override fun actionPerformed(e: ActionEvent) = action()
                },
            )
        }

        fun withBackspace(key: KeyStroke) = arrayOf(key, KeyStroke.getKeyStroke(KeyEvent.VK_BACK_SPACE, key.modifiers))
        bind("safety.open", OPEN_KEY) { open() }
        // The delete key of a Mac keyboard is Backspace.
        bind("safety.dismiss", *withBackspace(DISMISS_KEY)) { dismiss() }
        bind("safety.dismissReason", *withBackspace(REASON_KEY)) { dismissWithReason() }
        bind("safety.reopen", *withBackspace(REOPEN_KEY)) { reopen() }
        bind("safety.fold", KeyStroke.getKeyStroke(KeyEvent.VK_LEFT, 0)) {
            when (val row = model.items.getOrNull(list.leadSelectionIndex)) {
                is SafetyGroupRow -> setExpanded(row.group, false)
                is SafetyFindingRow -> {
                    list.selectedIndex = model.items.indexOfFirst { it is SafetyGroupRow && it.group == row.group }
                    list.ensureIndexIsVisible(list.selectedIndex)
                }
                null -> Unit
            }
        }
        bind("safety.unfold", KeyStroke.getKeyStroke(KeyEvent.VK_RIGHT, 0)) {
            (model.items.getOrNull(list.leadSelectionIndex) as? SafetyGroupRow)?.let { setExpanded(it.group, true) }
        }
    }
}
