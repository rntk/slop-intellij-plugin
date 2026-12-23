package dev.insight.canvas

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.readAction
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.ControlFlowException
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.MessageDialogBuilder
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.ScrollingUtil
import com.intellij.ui.SearchTextField
import com.intellij.ui.awt.RelativePoint
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBScrollPane
import com.intellij.util.ui.JBUI
import dev.insight.InsightBundle
import dev.insight.callgraph.CallGraphService
import dev.insight.context.installContextKeys
import dev.insight.context.prepareContextPicker
import dev.insight.core.ProjectPaths
import dev.insight.ui.accessibleAs
import dev.insight.ui.childSupervisorScope
import dev.insight.ui.firstFocus
import dev.insight.ui.labelListCellRenderer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.BorderLayout
import java.awt.FlowLayout
import java.awt.event.HierarchyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.DefaultListModel
import javax.swing.JButton
import javax.swing.JLabel
import javax.swing.JMenuItem
import javax.swing.JPanel
import javax.swing.JPopupMenu
import javax.swing.ListSelectionModel
import javax.swing.Timer
import javax.swing.event.DocumentEvent

private val LOG = logger<CanvasSessionsPanel>()

/** Project-wide saved sessions, with disk reads off the EDT and filename-only fuzzy filtering. */
internal class CanvasSessionsPanel(
    private val project: Project,
) : JPanel(BorderLayout(JBUI.scale(4), JBUI.scale(4))),
    Disposable {
    private val store = CanvasSessionStore.forProject(project)
    private val scope = project.service<CallGraphService>().scope.childSupervisorScope()
    internal val search =
        SearchTextField(false).apply {
            textEditor.emptyText.text = "Filter by file name"
            textEditor.accessibleAs("Filter canvas sessions")
            toolTipText = "Fuzzy search by root file name"
        }
    private val listModel = DefaultListModel<CanvasSessionEntry>()
    private val list =
        JBList(listModel).apply {
            accessibleAs("Canvas sessions")
            selectionMode = ListSelectionModel.SINGLE_SELECTION
            cellRenderer =
                labelListCellRenderer<CanvasSessionEntry> { entry ->
                    "${entry.rootPath} · ${canvasSessionLabel(entry)}"
                }
        }
    private val status = JLabel()
    private val open =
        JButton("Open session").apply {
            isEnabled = false
            addActionListener { openSelected() }
        }
    private val delete =
        JButton("Delete").apply {
            isEnabled = false
            addActionListener { deleteSelected() }
        }
    private var entries = emptyList<CanvasSessionEntry>()
    private var refreshing = false
    private var opening = false
    private val refreshTimer = Timer(5_000) { if (isShowing) refresh() }

    init {
        border = JBUI.Borders.empty(8)
        add(
            JPanel(BorderLayout(0, JBUI.scale(4))).apply {
                add(search, BorderLayout.CENTER)
                add(JButton("Refresh").apply { addActionListener { refresh() } }, BorderLayout.EAST)
            },
            BorderLayout.NORTH,
        )
        add(JBScrollPane(list), BorderLayout.CENTER)
        add(
            JPanel(BorderLayout()).apply {
                add(status, BorderLayout.CENTER)
                add(
                    JPanel(FlowLayout(FlowLayout.RIGHT, 0, 0)).apply {
                        add(delete)
                        add(open)
                    },
                    BorderLayout.SOUTH,
                )
            },
            BorderLayout.SOUTH,
        )
        search.addDocumentListener(
            object : DocumentAdapter() {
                override fun textChanged(e: DocumentEvent) = filter()
            },
        )
        search.textEditor.addActionListener { openSelected() }
        ScrollingUtil.installActions(list, search.textEditor)
        // The filter leads: typing narrows the list while the arrows and Enter already act on it.
        firstFocus { search.textEditor }
        list.addListSelectionListener {
            open.isEnabled = list.selectedValue != null && !opening
            delete.isEnabled = list.selectedValue != null
        }
        list.inputMap.put(javax.swing.KeyStroke.getKeyStroke("DELETE"), "deleteSession")
        list.actionMap.put(
            "deleteSession",
            object : javax.swing.AbstractAction() {
                override fun actionPerformed(e: java.awt.event.ActionEvent) = deleteSelected()
            },
        )
        list.addMouseListener(
            object : MouseAdapter() {
                override fun mouseClicked(e: MouseEvent) {
                    if (e.clickCount == 2 &&
                        javax.swing.SwingUtilities.isLeftMouseButton(e) &&
                        list.locationToIndex(e.point).let { it >= 0 && list.getCellBounds(it, it).contains(e.point) }
                    ) {
                        openSelected()
                    }
                }
            },
        )
        list.addMouseListener(
            object : MouseAdapter() {
                override fun mousePressed(e: MouseEvent) = popup(e)

                override fun mouseReleased(e: MouseEvent) = popup(e)

                private fun popup(e: MouseEvent) {
                    if (!e.isPopupTrigger) return
                    val index = list.locationToIndex(e.point)
                    if (index < 0 || list.getCellBounds(index, index)?.contains(e.point) != true) return
                    list.selectedIndex = index
                    e.consume()
                    showSessionMenu(RelativePoint(e))
                }
            },
        )
        installContextKeys(
            list,
            focusedBounds = { list.selectedIndex.takeIf { it >= 0 }?.let { list.getCellBounds(it, it) } },
            showMenu = ::showSessionMenu,
            showPicker = ::showRootContext,
        )
        list.inputMap.put(javax.swing.KeyStroke.getKeyStroke("ENTER"), "openSession")
        list.actionMap.put(
            "openSession",
            object : javax.swing.AbstractAction() {
                override fun actionPerformed(e: java.awt.event.ActionEvent) = openSelected()
            },
        )
        addHierarchyListener { event ->
            if (event.changeFlags and HierarchyEvent.SHOWING_CHANGED.toLong() != 0L) {
                if (isShowing) {
                    refresh()
                    refreshTimer.start()
                } else {
                    refreshTimer.stop()
                }
            }
        }
        refresh()
    }

    private fun refresh() {
        if (refreshing) return
        refreshing = true
        scope.launch(Dispatchers.EDT) {
            try {
                val saved = withContext(Dispatchers.IO) { store?.list().orEmpty() }
                if (saved != entries) {
                    entries = saved
                    filter()
                } else if (entries.isEmpty()) {
                    filter()
                }
            } finally {
                refreshing = false
            }
        }
    }

    private fun filter() {
        val selected = list.selectedValue?.id
        val filtered = filterCanvasSessions(entries, search.text)
        listModel.clear()
        filtered.forEach(listModel::addElement)
        selectionIndexAfterFilter(filtered.map { it.id }, selected).let { if (it >= 0) list.selectedIndex = it }
        list.emptyText.text = sessionsEmptyText(entries.isNotEmpty())
        status.text = sessionsStatusText(filtered.size, entries.size)
    }

    /** Offers the selected session's Context picker, Open and Delete. */
    private fun showSessionMenu(at: RelativePoint) {
        if (list.selectedValue == null) return
        JPopupMenu()
            .apply {
                add(
                    JMenuItem(InsightBundle.message("canvas.context.open")).apply {
                        name = "canvas-session-action:Context"
                        addActionListener { showRootContext(at) }
                    },
                )
                addSeparator()
                add(JMenuItem("Open session").apply { addActionListener { openSelected() } })
                add(JMenuItem("Delete").apply { addActionListener { deleteSelected() } })
            }.show(at.component, at.point.x, at.point.y)
    }

    /** Offers the Context picker for the selected session's root file or directory. */
    private fun showRootContext(at: RelativePoint) {
        val root = list.selectedValue?.rootPath ?: return
        prepareContextPicker(project, list, at) { sessionRootContextPick(project, root) }
    }

    private fun deleteSelected() {
        val entry = list.selectedValue ?: return
        val cards =
            if (entry.cards ==
                1
            ) {
                InsightBundle.message("dialog.canvas.cards.one")
            } else {
                InsightBundle.message("dialog.canvas.cards.many", entry.cards.toString())
            }
        val confirmed =
            MessageDialogBuilder
                .yesNo(
                    InsightBundle.message("dialog.canvas.delete.title"),
                    InsightBundle.message("dialog.canvas.delete.of.message", entry.title, entry.rootPath, cards),
                ).ask(project)
        if (!confirmed) return
        scope.launch(Dispatchers.EDT) {
            val failure = deleteCanvasSession(project, entry.id).failureMessage
            status.text = failure ?: "Deleted ${entry.title}"
            refresh()
        }
    }

    private fun openSelected() {
        val entry = list.selectedValue ?: return
        if (opening) return
        opening = true
        open.isEnabled = false
        scope.launch(Dispatchers.EDT) {
            try {
                val session = withContext(Dispatchers.IO) { store?.load(entry.id) }
                if (session == null) {
                    status.text = "Could not load session. Refresh the list and try again."
                    return@launch
                }
                val source =
                    withContext(Dispatchers.IO) {
                        readAction { ProjectPaths.findRelativeOrAbsolute(project, session.rootPath) }
                            ?: ProjectPaths
                                .resolveInRoots(session.rootPath, ProjectPaths.rootPaths(project))
                                .firstNotNullOfOrNull { LocalFileSystem.getInstance().refreshAndFindFileByPath(it) }
                    }
                status.text =
                    when {
                        source == null || source.isDirectory != session.directoryInitialized ->
                            sessionSourceUnavailableText(session.rootPath)
                        !showSavedCanvasSession(project, source, session) -> "This session could not be opened."
                        else -> "Opened ${session.title}"
                    }
            } catch (e: Throwable) {
                if (e is CancellationException || e is ControlFlowException) throw e
                LOG.warn("Could not open canvas session ${entry.id}", e)
                status.text = "Could not open session. See the IDE log."
            } finally {
                opening = false
                open.isEnabled = list.selectedValue != null
            }
        }
    }

    override fun dispose() {
        refreshTimer.stop()
        scope.cancel()
    }
}
