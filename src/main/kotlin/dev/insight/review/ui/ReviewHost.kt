package dev.insight.review.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.components.service
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.openapi.wm.ex.ToolWindowManagerListener
import com.intellij.ui.treeStructure.Tree
import dev.insight.InsightBundle
import dev.insight.context.actions.appendToChatInput
import dev.insight.core.ProjectOpenedSignal
import dev.insight.review.ChatFocus
import dev.insight.review.chatFocusTitle
import java.awt.event.ActionEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.AbstractAction
import javax.swing.JComponent
import javax.swing.KeyStroke
import javax.swing.text.JTextComponent
import javax.swing.tree.DefaultMutableTreeNode

/**
 * Hosts a panel's one [review] and the navigation between the hub, the Start page and the tool window. The review's tiles
 * live on the [hub] in the editor area; the tool window ([pages]) holds only the review's chat and stays hidden until the
 * chat is asked for. Showing the tool window any other way, such as with its stripe button, opens the hub instead and hides
 * the window again.
 */
internal class ReviewHost<T : ReviewWorkspace<*, *>>(
    private val project: Project,
    parent: Disposable,
    private val toolWindowId: String,
    private val pages: ReviewSidePages,
    startupReady: Boolean,
    private val selectedPaths: () -> List<String>,
    /** The panel's hub, which shows the review's tiles. */
    private val hub: ReviewHubScreen,
    /** The panel's Start page, where the source is chosen; the review's source tile opens it. */
    start: ReviewStartScreen?,
    val review: T,
) : Disposable {
    private var disposed = false
    private var readyToOpenHub = startupReady

    /** Pending chat activations, which preserve the open editor view. */
    private var chatActivations = 0

    init {
        Disposer.register(parent, this)
        Disposer.register(this, review)
        hub.showReview(review)
        review.onOpenSource = { start?.open(true) }
        review.onOpenChat = ::showChat
        review.onChatChanged = ::showReviewChat
        review.onOverviewChanged = { text -> if (!disposed) hub.showOverview(text) }
        showReviewChat()
        project.messageBus.connect(this).subscribe(
            ToolWindowManagerListener.TOPIC,
            object : ToolWindowManagerListener {
                override fun toolWindowShown(toolWindow: ToolWindow) {
                    if (toolWindow.id != toolWindowId || disposed || chatActivations > 0) return
                    // Not a request for the chat: the stripe button or the Tools action leads to the hub, and the panel stays hidden.
                    if (readyToOpenHub) openDefault(true)
                    toolWindow.hide()
                }
            },
        )
        if (readyToOpenHub) {
            openDefault()
        } else {
            project.service<ProjectOpenedSignal>().runAfterOpened(this) {
                ApplicationManager.getApplication().invokeLater({
                    readyToOpenHub = true
                    openDefault()
                }, ModalityState.nonModal()) { disposed || project.isDisposed }
            }
        }
    }

    /** Opens the review's canvas on the page it shows, for callers that go to a view directly. */
    fun openCanvas(focus: Boolean = false) {
        review.openCanvas(focus)
    }

    /** Opens the hub, where the review's views are. */
    fun openDefault(focus: Boolean = false) {
        if (!disposed) hub.open(focus)
    }

    /** Highlights the files selected on the Start page on the review's canvas. */
    fun highlightSelection() {
        review.highlight(selectedPaths().toSet())
    }

    /** Focuses the review's chat on [focus], which starts a new conversation, and shows it. */
    fun openChat(focus: ChatFocus) {
        if (disposed) return
        review.focusChat(focus)
        showChat()
    }

    /** Shows the review's chat in the tool window; the chat tile calls this. */
    fun showChat() {
        if (disposed) return
        showReviewChat()
        ToolWindowManager.getInstance(project).getToolWindow(toolWindowId)?.let { window ->
            // Activation may show the window asynchronously; the shown-window listener leaves it open meanwhile.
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

    /** Appends [markdown] to the review's chat input, shows the chat, and focuses the input. */
    fun askInChat(markdown: String) {
        if (disposed) return
        (review.chatInput as? JTextComponent)?.let { input ->
            input.text = appendToChatInput(input.text, markdown)
            input.caretPosition = input.document.length
        }
        showChat()
    }

    private fun showReviewChat() {
        if (disposed) return
        pages.showChat(
            review.chat,
            review.chatInput,
            review.focus?.let(::chatFocusTitle) ?: "Review chat",
            onClearFocus = review.focus?.let { { review.focusChat(null) } },
        )
    }

    /** The To Chat action of a file tree: the review's chat, focused on the selected [entries]; [outside] reports a miss. */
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
                review.focusOn(entries())?.let(::openChat) ?: outside()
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
