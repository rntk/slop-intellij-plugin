package dev.insight.review.ui

import com.intellij.openapi.Disposable
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.ui.JBColor
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.insight.review.AtomGrouping
import dev.insight.review.ReviewVocabulary
import dev.insight.review.ReviewedFiles
import dev.insight.review.atoms.AtomChatFocus
import dev.insight.ui.zoomScaled
import java.awt.BorderLayout
import javax.swing.JPanel

/** What the Atoms page asks of its review. */
internal class AtomsCanvasActions(
    /** Starts a run; [fresh] writes every summary again instead of continuing. */
    val generate: (fresh: Boolean) -> Unit = {},
    val stop: () -> Unit = {},
    val toggleAtomTopics: () -> Unit = {},
    val chooseGrouping: (AtomGrouping) -> Unit = {},
    val openFile: (String) -> Unit = {},
    val showDiffCard: ((String) -> Unit)? = null,
    /** Widens a scoped page back to the whole review. */
    val showWholeReview: () -> Unit = {},
    val remove: () -> Unit = {},
    /** The review's Atoms chats; null leaves chats out of the page. */
    val chats: AtomChats? = null,
)

/**
 * The experimental Atoms page shared by Code Review and Diff Review: a header with the run's status and controls above the
 * [AtomsPanel] document. A run's progress updates only the header ([updateHeaderIfCurrent]); new summaries rebuild the document,
 * which keeps its camera, page and pinned sentence.
 */
internal class AtomsCanvasCard(
    private val vocabulary: ReviewVocabulary,
    private val project: Project?,
    private val actions: () -> AtomsCanvasActions,
    private val reviewed: ReviewedFiles? = null,
    private val setViewed: ((List<String>, Boolean) -> Unit)? = null,
    private val contextHost: AtomsContextHost = AtomsContextHost(),
    private val refresh: () -> Unit,
) : Disposable {
    val view = AtomsReadingState()
    private val cameraMemory = CameraMemory()
    private val highlights = SourceSyntaxHighlights(project)
    private val indexCache = AtomSourceIndexCache()
    private var header: AtomsHeader? = null
    private var built: JPanel? = null
    private val chatSplit =
        AtomChatSplit(
            chats = { actions().chats },
            reveal = { panel?.revealChat(it) },
            onChanged = { open ->
                header?.showChatOpen(open)
                panel?.chatsChanged()
                if (!open) panel?.requestFocusInWindow()
            },
        )

    /** Set when the document itself asks to be rebuilt, e.g. for the next page of files. */
    private var stale = false
    private var reviewedRevision = reviewed?.revision

    /** The document shown now; for tests. */
    internal var panel: AtomsPanel? = null
        private set

    /** The content the card was last built or updated with. */
    var content: AtomsContent? = null
        private set

    /**
     * The page for [content]: the card built last when it shows the same document (only its header follows [content]), else
     * a new one.
     */
    fun card(content: AtomsContent): JPanel {
        built?.let { if (updateHeaderIfCurrent(content)) return it }
        stale = false
        reviewedRevision = reviewed?.revision
        val scopeChanged = this.content != null && this.content?.scope != content.scope
        val focusedMark = if (scopeChanged) null else panel?.focusedMarkIndex()
        this.content = content
        panel?.dispose()
        indexCache.retain(content.files)
        if (scopeChanged) {
            view.resetForScope()
            cameraMemory.clear()
        }
        val actions = actions()
        val document =
            AtomsPanel(
                content,
                view,
                AtomsPanelActions(
                    actions.openFile,
                    actions.showDiffCard,
                    setViewed = setViewed?.let { toggle -> { path, value -> markFromPage(toggle, path, value) } },
                    refresh = ::refreshDocument,
                    chat = actions.chats?.let { chats -> AtomChatPort(chats, ::openChat) { chatSplit.shownKey } },
                    contextHost = contextHost,
                ),
                vocabulary,
                project,
                cameraMemory,
                highlights,
                indexCache,
                reviewed,
                nativeViewers = project?.let { project -> { source -> SourcePreviewViewers.create(source, project) } },
            )
        panel = document
        focusedMark?.let(document::restoreMarkFocus)
        val controls =
            AtomsHeader(
                content,
                document,
                view,
                actions,
                refresh = ::refreshDocument,
                toggleChat = { panel?.reviewChatFocus()?.let(chatSplit::toggle) },
                onRun = ::onButton,
            )
        header = controls
        return JPanel(BorderLayout()).also { built = it }.apply {
            name = "atoms-card"
            background = UIUtil.getListBackground()
            border = JBUI.Borders.compound(JBUI.Borders.customLine(JBColor.border(), 1), JBUI.Borders.empty(1))
            putClientProperty(FILLS_VIEWPORT, true)
            add(controls.component, BorderLayout.NORTH)
            val reading =
                cameraReadingArea(document, document.preferredDocumentSize(), scaled(MAX_HEIGHT)).apply {
                    border = JBUI.Borders.empty(8, 12, 12, 12)
                }
            add(chatSplit.attach(reading, actions.chats != null), BorderLayout.CENTER)
            controls.showChatOpen(chatSplit.isOpen)
        }
    }

    /** Shows the chat about [focus] in the pane beside the document, opening the pane when closed. */
    fun openChat(focus: AtomChatFocus) = chatSplit.open(focus)

    fun syncReviewed() {
        if (markingFromPage) {
            // The page already shows its own mark; rebuilding would reset its preview, focus and moving rows.
            reviewedRevision = reviewed?.revision
            return
        }
        if (content != null && reviewedRevision != reviewed?.revision) refresh()
    }

    /** Set while the page shares a whole-file mark it made itself. */
    private var markingFromPage = false

    private fun markFromPage(
        toggle: (List<String>, Boolean) -> Unit,
        path: String,
        value: Boolean,
    ) {
        markingFromPage = true
        try {
            toggle(listOf(path), value)
        } finally {
            markingFromPage = false
        }
        reviewedRevision = reviewed?.revision
    }

    private fun refreshDocument() {
        stale = true
        refresh()
    }

    /** Updates the header in place if the document is current. */
    fun updateHeaderIfCurrent(next: AtomsContent): Boolean {
        val shown = content ?: return false
        if (stale || reviewedRevision != reviewed?.revision || shown.changesDocument(next)) return false
        content = next
        header?.updateStatus(next)
        return true
    }

    private fun onButton() {
        val content = content ?: return
        val actions = actions()
        when {
            content.running -> actions.stop()
            else -> actions.generate(content.complete)
        }
    }

    override fun dispose() {
        panel?.dispose()
        panel = null
        indexCache.clear()
        Disposer.dispose(chatSplit)
        header = null
        built = null
        content = null
        Disposer.dispose(highlights)
    }

    private fun scaled(value: Int) = zoomScaled(value, 1.0)

    internal companion object {
        const val MAX_HEIGHT = 900
    }
}
