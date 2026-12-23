package dev.insight.review.ui

import com.intellij.codeInsight.highlighting.HighlightManager
import com.intellij.openapi.application.EDT
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.ScrollType
import com.intellij.openapi.editor.colors.EditorColors
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.platform.ide.progress.withBackgroundProgress
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.components.ActionLink
import com.intellij.ui.treeStructure.Tree
import com.intellij.util.ui.JBUI
import dev.insight.InsightBundle
import dev.insight.core.openInTextEditor
import dev.insight.core.withCountProgress
import dev.insight.review.ContextSummaryLauncher
import dev.insight.review.ContextSummaryRequest
import dev.insight.review.ReviewSummaries
import dev.insight.review.ReviewSummarizer
import dev.insight.review.ReviewSummaryRun
import dev.insight.ui.firstFocus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.BorderLayout
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JPanel

private val LOG = logger<ReviewContextSummaryLauncher>()

internal fun Tree.showReviewFileLoading(
    loading: Boolean,
    emptyMessage: String,
    refresh: () -> Unit,
) {
    setPaintBusy(loading)
    if (loading) {
        emptyText.text = InsightBundle.message("review.files.loading")
    } else {
        emptyText
            .setText(emptyMessage)
            .appendSecondaryText(InsightBundle.message("review.files.refresh"), SimpleTextAttributes.LINK_ATTRIBUTES) { refresh() }
    }
}

/** Opens [file] with [lines] centered and highlighted like search results, until Escape or an edit. */
internal fun openHighlightedLines(
    project: Project,
    file: VirtualFile,
    lines: List<Int>,
) {
    val first = lines.minOrNull() ?: return
    val editor = OpenFileDescriptor(project, file, first - 1, 0).openInTextEditor(focus = true) ?: return
    highlightLines(project, editor, lines)
    editor.scrollingModel.scrollToCaret(ScrollType.CENTER)
}

/** Highlights each run of consecutive 1-based [lines] of [editor]; lines past its end are skipped. */
internal fun highlightLines(
    project: Project,
    editor: Editor,
    lines: List<Int>,
) {
    val document = editor.document
    val manager = HighlightManager.getInstance(project)
    val sorted = lines.filter { it in 1..document.lineCount }.distinct().sorted()
    var start = 0
    for (index in sorted.indices) {
        if (index + 1 < sorted.size && sorted[index + 1] == sorted[index] + 1) continue
        manager.addRangeHighlight(
            editor,
            document.getLineStartOffset(sorted[start] - 1),
            document.getLineEndOffset(sorted[index] - 1),
            EditorColors.SEARCH_RESULT_ATTRIBUTES,
            true,
            null,
        )
        start = index + 1
    }
}

/** Uses the same evidence and prompts as an ordinary run, writing only the requested version's nodes. */
internal class ReviewContextSummaryLauncher(
    private val project: Project,
    private val scope: CoroutineScope,
    private val create: suspend () -> ReviewSummarizer,
) : ContextSummaryLauncher {
    override fun launch(
        start: ReviewSummaries,
        request: ContextSummaryRequest,
        updated: (ReviewSummaries) -> Unit,
        done: (Result<ReviewSummaryRun>) -> Unit,
    ): Job =
        scope.launch {
            val result =
                try {
                    // Capture the review's evidence on the EDT, before starting background work.
                    val summarizer = create()
                    val title = request.progressTitle ?: if (request.regenerate) "Resummarizing" else "Filling summaries"
                    Result.success(
                        withBackgroundProgress(project, title, cancellable = true) {
                            withContext(Dispatchers.Default) {
                                withCountProgress(
                                    if (request.regenerate) "Resummarizing summaries…" else "Filling missing summaries…",
                                    "summaries",
                                ) { onProgress ->
                                    var current = start
                                    summarizer.run(
                                        start,
                                        "",
                                        save = { entries ->
                                            current = current.summarize(entries, reuseSingleChildren = false)
                                            withContext(Dispatchers.EDT) { updated(current) }
                                            current
                                        },
                                        onProgress = onProgress,
                                        nodeIds = request.nodeIds,
                                        queryContext = request.query,
                                        instructions = request.instructions,
                                        reuseSingleChildren = !request.regenerate,
                                    )
                                }
                            }
                        },
                    )
                } catch (e: CancellationException) {
                    // Progress-only cancellation completes the card; workspace/job cancellation must propagate.
                    currentCoroutineContext().ensureActive()
                    Result.failure(e)
                } catch (e: Exception) {
                    LOG.warn("Summary generation failed", e)
                    Result.failure(e)
                }
            done(result)
        }
}

/**
 * A review tool window's content: the review's chat, at the full height of the side panel. The review's views live on the
 * hub in the editor area (see [ReviewHubScreen]).
 */
internal class ReviewSidePages : JPanel(BorderLayout()) {
    private val chatTitle = JLabel()
    private var clearFocus: (() -> Unit)? = null
    private val clearFocusLink =
        ActionLink("Whole review") { clearFocus?.invoke() }.apply {
            toolTipText = "Ask about the whole review instead of the focus; the conversation starts again"
            isVisible = false
        }
    private val titleRow =
        JPanel(BorderLayout(JBUI.scale(8), 0)).apply {
            border = JBUI.Borders.empty(4, 12, 0, 12)
            add(chatTitle, BorderLayout.CENTER)
            add(clearFocusLink, BorderLayout.EAST)
        }
    private val chatHost = JPanel(BorderLayout())
    private var chat: JComponent? = null
    private var input: JComponent? = null

    init {
        firstFocus { input }
        add(titleRow, BorderLayout.NORTH)
        add(chatHost, BorderLayout.CENTER)
    }

    /**
     * Shows [chat], the review's conversation titled [title], focused through [input]; null leaves the page empty. With
     * [onClearFocus], a link widens a focused chat to the whole review.
     */
    fun showChat(
        chat: JComponent?,
        input: JComponent?,
        title: String,
        onClearFocus: (() -> Unit)? = null,
    ) {
        chatTitle.text = if (chat == null) "" else title
        clearFocus = onClearFocus
        clearFocusLink.isVisible = chat != null && onClearFocus != null
        this.input = input
        if (this.chat === chat) return
        this.chat = chat
        chatHost.removeAll()
        chat?.let { chatHost.add(it, BorderLayout.CENTER) }
        chatHost.revalidate()
        chatHost.repaint()
    }

    /** Focuses the shown chat's input, once the tool window has been activated to show it. */
    fun selectChat() {
        input?.requestFocusInWindow()
    }
}
