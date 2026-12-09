package dev.insight.review.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.popup.IconButton
import com.intellij.openapi.util.Disposer
import com.intellij.ui.InplaceButton
import com.intellij.ui.JBColor
import com.intellij.ui.components.panels.VerticalLayout
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.insight.InsightBundle
import dev.insight.review.AtomGrouping
import dev.insight.review.ReviewVocabulary
import dev.insight.review.ReviewedFiles
import dev.insight.ui.zoomScaled
import java.awt.BorderLayout
import java.awt.Cursor
import javax.swing.JLabel
import javax.swing.JPanel

/** What the Atoms page asks of its review. */
internal class AtomsCanvasActions(
    /** Starts a run; [fresh] writes every summary again instead of continuing. */
    val generate: (fresh: Boolean) -> Unit = {},
    val stop: () -> Unit = {},
    val chooseGrouping: (AtomGrouping) -> Unit = {},
    val openFile: (String) -> Unit = {},
    val showDiffCard: ((String) -> Unit)? = null,
    /** Widens a scoped page back to the whole review. */
    val showWholeReview: () -> Unit = {},
    val remove: () -> Unit = {},
)

/**
 * The experimental Atoms page shared by Code Review and Diff Review: a header with the run's status and controls above the
 * [AtomsPanel] document. A run's progress updates only the header ([updateStatus]); new summaries rebuild the document,
 * which keeps its camera, page and pinned sentence.
 */
internal class AtomsCanvasCard(
    private val vocabulary: ReviewVocabulary,
    private val project: Project?,
    private val actions: () -> AtomsCanvasActions,
    private val reviewed: ReviewedFiles? = null,
    private val setViewed: ((List<String>, Boolean) -> Unit)? = null,
    private val refresh: () -> Unit,
) : Disposable {
    val view = AtomsViewState()
    private val cameraMemory = CameraMemory()
    private val highlights = SourceSyntaxHighlights(project)
    private val indexCache = AtomSourceIndexCache()
    private var status: JLabel? = null
    private var button: PillButton? = null
    private var built: JPanel? = null

    /** Set when the document itself asks to be rebuilt, e.g. for the next page of files. */
    private var stale = false
    private var reviewedRevision = reviewed?.revision

    /** The document shown now; for tests. */
    internal var panel: AtomsPanel? = null
        private set

    /** The content the card was last built or updated with. */
    var content: AtomsCard? = null
        private set

    /**
     * The page for [content]: the card built last when it shows the same document (only its header follows [content]), else
     * a new one.
     */
    fun card(content: AtomsCard): JPanel {
        built?.takeIf { !stale && !needsRebuild(content) }?.let { card ->
            updateStatus(content)
            return card
        }
        stale = false
        reviewedRevision = reviewed?.revision
        val scopeChanged = this.content != null && this.content?.scope != content.scope
        val focusedMark = if (scopeChanged) null else panel?.focusedMarkIndex()
        this.content = content
        panel?.dispose()
        if (scopeChanged) {
            view.reset()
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
                    setViewed = setViewed?.let { toggle -> { path, value -> toggle(listOf(path), value) } },
                    refresh = ::refreshDocument,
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
        val smallFont = JBFont.small()
        val statusLabel =
            JLabel(statusText(content)).apply {
                name = "atoms-status"
                font = smallFont
                foreground = UIUtil.getContextHelpForeground()
                toolTipText = TOOLTIP
            }
        status = statusLabel
        val run =
            PillButton(buttonText(content), "atoms-generate", buttonTooltip(content), primary = true).apply {
                font = smallFont
                isEnabled = content.running || content.canRun
                addActionListener { onButton() }
            }
        button = run
        val choices =
            if (content.groupingChoice) {
                listOf(
                    PillComboBox(
                        AtomGrouping.entries.map { it.label },
                        name = "atoms-grouping",
                        prefix = "By",
                        tooltip = GROUPING_TOOLTIP,
                    ).apply {
                        font = smallFont
                        selectedIndex = content.grouping.ordinal
                        addActionListener { actions.chooseGrouping(AtomGrouping.entries[selectedIndex]) }
                    },
                )
            } else {
                emptyList()
            }
        val whole =
            content.scope?.let {
                PillButton("Whole review", "atoms-whole-review", "Show the atoms of the whole review, not only $it").apply {
                    font = smallFont
                    addActionListener { actions.showWholeReview() }
                }
            }
        val filter =
            PillCheckBox(
                InsightBundle.message("atoms.only.unviewed"),
                "atoms-only-unviewed",
                InsightBundle.message("atoms.only.unviewed.tooltip"),
                view.showOnlyUnviewed,
            ).apply {
                font = smallFont
                addActionListener {
                    view.showOnlyUnviewed = isSelected
                    refreshDocument()
                }
            }
        val close =
            InplaceButton(IconButton("Remove atoms", AllIcons.Actions.Close, AllIcons.Actions.CloseHovered)) { actions.remove() }
                .apply { cursor = Cursor.getDefaultCursor() }
        val header =
            JPanel(BorderLayout(scaled(8), 0)).apply {
                name = "atoms-controls"
                isOpaque = false
                border = JBUI.Borders.compound(JBUI.Borders.customLineBottom(JBColor.border()), JBUI.Borders.empty(6, 12, 6, 8))
                add(pillToolbarRow(listOf(document.controls()), choices + listOfNotNull(whole, filter), listOf(run, close)), BorderLayout.WEST)
                add(
                    JPanel(VerticalLayout(scaled(2))).apply {
                        isOpaque = false
                        add(statusLabel)
                        if (content.topics.labels.isEmpty()) {
                            add(
                                JLabel(groupingHint(content)).apply {
                                    name = "atoms-grouping-hint"
                                    font = smallFont.deriveFont(java.awt.Font.ITALIC)
                                    foreground = UIUtil.getContextHelpForeground()
                                },
                            )
                        }
                    },
                    BorderLayout.CENTER,
                )
            }
        return JPanel(BorderLayout()).also { built = it }.apply {
            name = "atoms-card"
            background = UIUtil.getListBackground()
            border = JBUI.Borders.compound(JBUI.Borders.customLine(JBColor.border(), 1), JBUI.Borders.empty(1))
            putClientProperty(FILLS_VIEWPORT, true)
            add(header, BorderLayout.NORTH)
            add(
                cameraReadingArea(document, document.preferredDocumentSize(), scaled(MAX_HEIGHT)).apply {
                    border = JBUI.Borders.empty(8, 12, 12, 12)
                },
                BorderLayout.CENTER,
            )
        }
    }

    /** Whether [next] changes what the document shows, so the card must be rebuilt rather than only its header updated. */
    fun needsRebuild(next: AtomsCard): Boolean {
        val shown = content ?: return true
        return reviewedRevision != reviewed?.revision ||
            shown.summaries !== next.summaries ||
            shown.files !== next.files ||
            shown.topics !== next.topics ||
            shown.grouping != next.grouping ||
            shown.groupingChoice != next.groupingChoice ||
            shown.scope != next.scope ||
            shown.reviewSummaries !== next.reviewSummaries ||
            shown.topicSummaries !== next.topicSummaries ||
            (shown.topics.labels.isEmpty()) != (next.topics.labels.isEmpty())
    }

    fun syncReviewed() {
        if (content != null && reviewedRevision != reviewed?.revision) refresh()
    }

    private fun refreshDocument() {
        stale = true
        refresh()
    }

    /** Shows [content]'s status and controls in the card built last, without rebuilding the document. */
    fun updateStatus(content: AtomsCard) {
        this.content = content
        status?.text = statusText(content)
        button?.apply {
            text = buttonText(content)
            toolTipText = buttonTooltip(content)
            isEnabled = content.running || content.canRun
        }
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
        status = null
        button = null
        built = null
        content = null
        Disposer.dispose(highlights)
    }

    private fun scaled(value: Int) = zoomScaled(value, 1.0)

    internal companion object {
        const val MAX_HEIGHT = 900
        const val TOOLTIP =
            "Experimental: every diff hunk or declaration in a sentence or two. Hover a sentence for the rows it cites, a file " +
                "heading for the whole file, a rail card for its files; click to pin, Escape to unpin."
        const val GROUPING_TOOLTIP = "Group the atoms by the review's Topics or by its Grouping (shared change cause)"

        fun statusText(content: AtomsCard): String {
            val summaries = content.summaries
            val counts =
                when {
                    summaries == null -> "not summarized yet"
                    else -> "${summaries.count} of ${pluralCount(summaries.total, "unit")} summarized"
                }
            return listOfNotNull(
                "Atoms (experimental)",
                content.scope,
                pluralCount(content.files.size, "file"),
                counts,
                content.progress,
                content.message,
            ).joinToString(" · ")
        }

        fun buttonText(content: AtomsCard): String =
            when {
                content.running -> "Stop"
                content.summaries == null -> "Generate"
                content.complete -> "Regenerate"
                else -> "Continue"
            }

        private fun buttonTooltip(content: AtomsCard): String =
            when {
                content.running -> "Stop summarizing atoms; summaries written so far stay"
                content.complete -> "Write every atom summary again"
                content.summaries != null -> "Summarize the atoms still without a summary; unchanged ones are kept"
                else -> "Split every change or declaration into atoms, merge related neighbours, and summarize each briefly"
            }

        private fun groupingHint(content: AtomsCard): String =
            if (content.groupingChoice) {
                "No ${content.grouping.label.lowercase()} yet: files read in path order. Generate ${content.grouping.label} to group the atoms."
            } else {
                "No topics yet: files read in path order. Generate Topics to group the atoms."
            }
    }
}
