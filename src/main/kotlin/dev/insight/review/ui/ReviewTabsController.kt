package dev.insight.review.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.components.service
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.openapi.wm.ex.ToolWindowManagerListener
import com.intellij.ui.tabs.JBTabsFactory
import com.intellij.ui.tabs.TabInfo
import com.intellij.ui.tabs.TabsListener
import com.intellij.ui.treeStructure.Tree
import com.intellij.xml.util.XmlStringUtil
import dev.insight.InsightBundle
import dev.insight.core.ProjectOpenedSignal
import dev.insight.review.ChatFocus
import dev.insight.review.chatFocusTabName
import java.awt.event.ActionEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.AbstractAction
import javax.swing.JComponent
import javax.swing.KeyStroke
import javax.swing.tree.DefaultMutableTreeNode

/**
 * The review tabs of a panel: adding, renaming, selecting and closing them, To Chat, and the navigation between the hub, the
 * Start page and the tool window. The tabs strip lives on the [hub] in the editor area; the tool window ([pages]) holds only
 * the selected tab's chat and stays hidden until the chat is asked for. Showing the tool window any other way, such as with
 * its stripe button, opens the hub instead and hides the window again. [create] makes a tab for a scope (null: everything)
 * and chat focus; [prepare] brings a new tab up to date with the panel's snapshot.
 */
internal class ReviewTabsController<T : ReviewTab<*, *>>(
    private val project: Project,
    private val parent: Disposable,
    private val toolWindowId: String,
    /** The name of the first tab: "All changes" | "Whole scope". */
    private val firstName: String,
    /** The action place of the tab labels' close button. */
    private val actionPlace: String,
    private val pages: ReviewSidePages,
    startupReady: Boolean,
    private val selectedPaths: () -> List<String>,
    /** The panel's hub, which shows the tabs strip and their tiles. */
    private val hub: ReviewHubScreen,
    /** The panel's Start page, where the source is chosen; each tab's source tile opens it. */
    private val start: ReviewStartScreen? = null,
    private val create: (paths: Set<String>?, focus: ChatFocus?, toChat: (ChatFocus) -> Unit) -> T,
    private val prepare: (T) -> Unit,
) : Disposable {
    private var disposed = false
    private var readyToOpenCanvas = startupReady
    private var selectingFromCanvas = false

    /** Pending chat activations, which preserve the open editor view. */
    private var chatActivations = 0
    private val tabs =
        JBTabsFactory.createTabs(project, this).apply {
            presentation.isHideTabs = false
            presentation.setSingleRow(true).setSupportsCompression(false).setTabLabelActionsAutoHide(false)
        }
    private val reviewTabs = mutableListOf<T>()
    private val frozenTabs = mutableSetOf<T>()
    private var nextTab = 1
    val component: JComponent get() = tabs.component

    /** Every open tab, in the order they were added. */
    val all: List<T> get() = reviewTabs

    /** The tabs that follow the Start page's live source. */
    val live: List<T> get() = reviewTabs.filterNot(frozenTabs::contains)
    val selectedLive: T? get() = selected?.takeUnless(frozenTabs::contains) ?: live.firstOrNull()

    /** Cache loads suspend, so also prepare any live tabs opened before the new snapshot is applied. */
    suspend fun preloadLiveCache(context: Any) {
        while (true) {
            val tab = live.firstOrNull { !it.state.isCacheLoaded(context) } ?: return
            tab.state.preloadCache(context)
        }
    }

    init {
        Disposer.register(parent, this)
        hub.showTabs(tabs.component)
        tabs.addListener(
            object : TabsListener {
                override fun selectionChanged(
                    oldSelection: TabInfo?,
                    newSelection: TabInfo?,
                ) {
                    showSelectedChat()
                    hub.showOverview(tabOf(newSelection)?.overviewSummary())
                    tabOf(newSelection)?.highlight(selectedPaths().toSet())
                }
            },
            this,
        )
        // Clicking a tab label only selects it; its tiles open the views. A double-click renames it.
        tabs.addTabMouseListener(
            object : MouseAdapter() {
                override fun mouseClicked(e: MouseEvent) {
                    if (e.button != MouseEvent.BUTTON1 || e.clickCount != 2) return
                    val info = tabs.findInfo(e) ?: return
                    val renamed =
                        Messages
                            .showInputDialog(
                                project,
                                InsightBundle.message("dialog.review.tab.rename.prompt"),
                                InsightBundle.message("dialog.review.tab.rename.title"),
                                null,
                                info.text,
                                null,
                            )?.trim()
                            ?.takeIf { it.isNotEmpty() } ?: return
                    info.setText(renamed)
                    updateTabTooltip(info)
                    showSelectedChat()
                    tabOf(info)?.rename(renamed)
                }
            },
        )
        project.messageBus.connect(this).subscribe(
            ToolWindowManagerListener.TOPIC,
            object : ToolWindowManagerListener {
                override fun toolWindowShown(toolWindow: ToolWindow) {
                    if (toolWindow.id != toolWindowId || disposed || selectingFromCanvas || chatActivations > 0) return
                    // Not a request for the chat: the stripe button or the Tools action leads to the hub, and the panel stays hidden.
                    if (readyToOpenCanvas) openDefault(true)
                    toolWindow.hide()
                }
            },
        )
        if (!readyToOpenCanvas) {
            project.service<ProjectOpenedSignal>().runAfterOpened(this) {
                ApplicationManager.getApplication().invokeLater({
                    readyToOpenCanvas = true
                    openDefault()
                }, ModalityState.nonModal()) { disposed || project.isDisposed }
            }
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun tabOf(info: TabInfo?): T? = info?.component?.takeIf { it is ReviewTab<*, *> } as T?

    val selected: T? get() = tabOf(tabs.selectedInfo)

    /** Opens the selected tab's canvas on the page it shows, for callers that go to a view directly. */
    fun openCanvas(focus: Boolean = false) {
        selected?.openCanvas(focus)
    }

    /** Opens the hub, where the review tabs and their views are. */
    fun openDefault(focus: Boolean = false) {
        if (!disposed) hub.open(focus)
    }

    /**
     * Opens a new tab with the scope [paths] whose chat is focused on [focus], and shows its chat. The canvas stays
     * where it is, so To Chat from a summary does not replace the view it was chosen from.
     */
    fun openChat(
        focus: ChatFocus,
        paths: Set<String>?,
    ) = openChat(focus, paths, null)

    private fun openChat(
        focus: ChatFocus,
        paths: Set<String>?,
        frozen: FrozenReview<T>?,
    ) {
        if (disposed) return
        selectingFromCanvas = true
        try {
            add(paths, focus, frozen)
        } finally {
            selectingFromCanvas = false
        }
        activateChat()
    }

    /** Selects [tab] and shows its chat in the tool window; the chat tile of each tab calls this. */
    fun showChat(tab: T) {
        if (disposed || tab !in reviewTabs) return
        tabs.tabs.firstOrNull { it.component === tab }?.let { info ->
            if (tabs.selectedInfo !== info) {
                selectingFromCanvas = true
                try {
                    tabs.select(info, false)
                } finally {
                    selectingFromCanvas = false
                }
            }
        }
        showSelectedChat()
        activateChat()
    }

    /** Activates the tool window to show the selected tab's chat, which the shown-window listener leaves open. */
    private fun activateChat() {
        ToolWindowManager.getInstance(project).getToolWindow(toolWindowId)?.let { window ->
            // Activation may show the window asynchronously, after the tab-selection guard has been released.
            chatActivations++
            try {
                window.activate {
                    chatActivations--
                    pages.selectChat()
                }
            } catch (e: Exception) {
                chatActivations--
                throw e
            }
        }
        pages.selectChat()
    }

    private class FrozenReview<T>(
        val name: String,
        val create: (ChatFocus?, (ChatFocus) -> Unit) -> T,
        val prepare: (T) -> Unit,
    )

    fun add(paths: Set<String>? = null) {
        add(paths, null, null)
    }

    /** A regular closable review tab whose evidence stays independent from the panel's live source. */
    fun addFrozen(
        name: String,
        create: (ChatFocus?, (ChatFocus) -> Unit) -> T,
        prepare: (T) -> Unit,
    ): T = add(null, null, FrozenReview(name, create, prepare))

    private fun add(
        paths: Set<String>?,
        focus: ChatFocus?,
        frozen: FrozenReview<T>?,
    ): T {
        val number = nextTab++
        val name =
            when {
                focus != null -> chatFocusTabName(focus)
                frozen != null -> frozen.name
                number == 1 -> firstName
                paths == null -> "Review $number"
                else -> "Selection $number"
            }
        val toChat: (ChatFocus) -> Unit = { openChat(it, paths, frozen) }
        val tab = frozen?.create?.invoke(focus, toChat) ?: create(paths, focus, toChat)
        Disposer.register(parent, tab)
        reviewTabs += tab
        if (frozen != null) frozenTabs += tab
        (frozen?.prepare ?: prepare)(tab)
        val info = TabInfo(tab).setText(name)
        tab.rename(name)
        tab.onOpenSource = { start?.open(true) }
        tab.onOpenChat = { showChat(tab) }
        tab.onOverviewChanged = { text -> if (!disposed && tabs.selectedInfo?.component === tab) hub.showOverview(text) }
        tab.onCanvasSelected = {
            if (!disposed && tab in reviewTabs && tabs.selectedInfo !== info) {
                selectingFromCanvas = true
                try {
                    tabs.select(info, false)
                } finally {
                    selectingFromCanvas = false
                }
            }
        }
        info.setTabLabelActions(
            DefaultActionGroup(
                object : DumbAwareAction(
                    InsightBundle.message("action.inline.close.tab"),
                    InsightBundle.message("action.inline.close.tab.description"),
                    AllIcons.Actions.Close,
                ) {
                    override fun getActionUpdateThread() = ActionUpdateThread.EDT

                    override fun actionPerformed(e: AnActionEvent) {
                        close(info)
                    }
                },
            ),
            actionPlace,
        )
        tabs.addTab(info)
        updateTabTooltip(info)
        tabs.select(info, false)
        showSelectedChat()
        // The panel adds the first tab as it is created, when its tool window is first shown: the review starts on the hub.
        if (number == 1 && readyToOpenCanvas) openDefault()
        return tab
    }

    private fun updateTabTooltip(info: TabInfo) {
        val label = tabs.getTabLabel(info) as? JComponent ?: return
        label.toolTipText = "<html>${XmlStringUtil.escapeString(info.text)} · Double-click to rename</html>"
    }

    private fun close(info: TabInfo) {
        val tab = tabOf(info) ?: return
        if (!reviewTabs.remove(tab)) return
        frozenTabs.remove(tab)
        Disposer.dispose(tab)
        tabs.removeTab(info)
        if (live.isEmpty()) add()
        showSelectedChat()
    }

    private fun showSelectedChat() {
        pages.showChat(selected?.chat, selected?.chatInput, tabs.selectedInfo?.text.orEmpty())
    }

    /**
     * The To Chat action of a file tree: a new tab focused on the selected [entries], scoped like the selected tab. When
     * the selection is outside that tab, [outside] is reported.
     */
    fun toChatAction(
        description: String,
        enabled: () -> Boolean,
        entries: () -> List<String>,
        outside: () -> Unit,
    ): AnAction =
        object : DumbAwareAction(InsightBundle.message("action.inline.to.chat"), description, AllIcons.Toolwindows.ToolWindowMessages) {
            override fun getActionUpdateThread() = ActionUpdateThread.EDT

            override fun update(e: AnActionEvent) {
                e.presentation.isEnabled = enabled() && entries().isNotEmpty()
            }

            override fun actionPerformed(e: AnActionEvent) {
                val tab = selectedLive ?: return
                tab.focusOn(entries())?.let { openChat(it, tab.state.scopePaths) } ?: outside()
            }
        }

    override fun dispose() {
        disposed = true
    }
}

/** The paths of the [F] files beneath the selected nodes of a file tree. */
internal inline fun <reified F : dev.insight.review.ReviewSource> Tree.selectedFilePaths(): List<String> =
    selectionPaths
        .orEmpty()
        .flatMap { path ->
            val node = path.lastPathComponent as DefaultMutableTreeNode
            node
                .depthFirstEnumeration()
                .toList()
                .mapNotNull { (it as DefaultMutableTreeNode).userObject as? F }
                .map { it.path }
        }.distinct()

/** Opens the selected file of a file tree on double-click and Enter, where Enter on a folder folds or unfolds it instead. */
internal fun Tree.openFilesOnActivate(
    actionKey: String,
    openSelected: () -> Boolean,
) {
    addMouseListener(
        object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                if (e.clickCount == 2) openSelected()
            }
        },
    )
    getInputMap(JComponent.WHEN_FOCUSED).put(KeyStroke.getKeyStroke("ENTER"), actionKey)
    actionMap.put(
        actionKey,
        object : AbstractAction() {
            override fun actionPerformed(e: ActionEvent?) {
                if (!openSelected()) selectionPath?.let { if (isExpanded(it)) collapsePath(it) else expandPath(it) }
            }
        },
    )
}
