package dev.insight.diff

import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.ui.PopupHandler
import dev.insight.InsightBundle
import dev.insight.context.CodeContext
import dev.insight.context.ContextData
import dev.insight.context.ContextKeys
import dev.insight.context.ContextOrigin
import dev.insight.context.ContextPick
import dev.insight.context.ContextScopeKind
import dev.insight.context.directoryScope
import dev.insight.context.prepareContextPicker
import dev.insight.context.reviewDiffPick
import dev.insight.model.ReviewFile
import dev.insight.review.ui.putReviewSources
import dev.insight.review.ui.selectionAnchor
import dev.insight.review.ui.sourcesOfEntries

/** The context menus of the diff's file trees: Context for the selection, with what [review] offers for it, and [toChat]. */
internal class DiffFilesMenus(
    private val project: Project,
    private val review: DiffReviewWorkspace,
    private val changed: ChangedFilesTree,
    private val untracked: UntrackedFilesTree,
    private val toChat: AnAction,
    private val openOnCanvas: (ReviewFile, line: Int?) -> Unit,
    /** Whether the trees list the files of [review], rather than of a comparison only previewed. */
    private val listsReview: () -> Boolean,
) {
    private val state get() = review.state

    fun install() {
        PopupHandler.installPopupMenu(
            changed,
            DefaultActionGroup(pickContext({ changed.selectedEntries().isNotEmpty() }, ::showChangedContext), toChat),
            "Insight.DiffReviewFiles",
        )
        PopupHandler.installPopupMenu(
            untracked,
            DefaultActionGroup(pickContext({ untracked.selectedFiles().isNotEmpty() }, ::showUntrackedContext)),
            "Insight.DiffReviewUntracked",
        )
    }

    private fun pickContext(
        available: () -> Boolean,
        show: () -> Unit,
    ): AnAction =
        object : DumbAwareAction(InsightBundle.message("action.Insight.PickContext.text")) {
            override fun getActionUpdateThread() = ActionUpdateThread.EDT

            override fun update(e: AnActionEvent) {
                e.presentation.isEnabledAndVisible = listsReview() && available()
            }

            override fun actionPerformed(e: AnActionEvent) = show()
        }

    private fun showChangedContext() {
        val entries = changed.selectedEntries()
        if (changed.selectionCount > 1 || entries.size > 1) {
            showSelectionContext(entries)
            return
        }
        val path = entries.singleOrNull() ?: return
        val file = changed.selectedFile()
        val snapshot = state.snapshot
        val folderFiles = if (file == null) snapshot.files.filter { it.path.startsWith("$path/") } else emptyList()
        if (file == null && folderFiles.isEmpty()) return
        val data = ContextData().put(ContextKeys.REVIEW_SNAPSHOT, snapshot)
        if (file != null) {
            data.put(ContextKeys.OPEN_ON_CANVAS) { context: CodeContext -> openOnCanvas(file, context.lines?.first) }
        }
        if (!state.refreshing && file != null) {
            data.put(ContextKeys.WALK_SCOPE) { context -> review.walkthroughOf(file, context) }
        }
        putReviewActions(data, snapshot)
        prepareContextPicker(project, changed, changed.selectionAnchor()) {
            if (file != null) {
                val side = file.defaultSide
                reviewDiffPick(project, ContextOrigin.OTHER, file, null, side, snapshot.files, data)
            } else {
                ContextPick(ContextOrigin.OTHER, listOf(directoryScope(path, folderFiles)), data)
            }
        }
    }

    /** Opens Context for several selected files and folders: the change over their files, folders expanded to the snapshot's files. */
    private fun showSelectionContext(entries: List<String>) {
        val snapshot = state.snapshot
        val files = sourcesOfEntries(snapshot.files, entries)
        if (files.isEmpty()) return
        val data = ContextData().put(ContextKeys.REVIEW_SNAPSHOT, snapshot)
        putReviewSources(data, files)
        putReviewActions(data, snapshot)
        prepareContextPicker(project, changed, changed.selectionAnchor()) {
            val lead = files.first()
            val side = lead.defaultSide
            val pick = reviewDiffPick(project, ContextOrigin.OTHER, lead, null, side, files, data)
            // Several files were selected together, so their change is what the picker offers first.
            val change = pick.candidates.indexOfFirst { it.kind == ContextScopeKind.CHANGE }.takeIf { it >= 0 }
            if (change == null) pick else ContextPick(pick.origin, pick.candidates, pick.data, change)
        }
    }

    /** The tree lists the review's own [snapshot], so its actions apply unless that is reloading. */
    private fun putReviewActions(
        data: ContextData,
        snapshot: ReviewSnapshot,
    ) {
        if (state.refreshing) return
        data.put(REVIEW_CONTEXT_SESSION) { review.diffSession() }
        data.put(ContextKeys.REVIEW_DESTINATIONS, review.reviewDestinations())
        data.put(ContextKeys.SUMMARY_GENERATION, review.contextSummaryActions)
        data.put(ContextKeys.OPEN_ON_DIFFS_WALL) { context ->
            val paths = context.files.toSet()
            val shown = snapshot.files.filter { it.path in paths }
            if (shown.isNotEmpty()) review.openDiffsWall(shown, context.label)
        }
    }

    private fun showUntrackedContext() {
        val files = untracked.selectedFiles()
        if (files.isEmpty()) return
        val reviewing = !state.refreshing
        prepareContextPicker(project, untracked, untracked.selectionAnchor()) {
            untrackedFilesPick(project, files) { data ->
                if (reviewing) {
                    data.put(ContextKeys.REVIEW_DESTINATIONS, review.reviewDestinations())
                    data.put(ContextKeys.SUMMARY_GENERATION, review.contextSummaryActions)
                }
            }
        }
    }
}
