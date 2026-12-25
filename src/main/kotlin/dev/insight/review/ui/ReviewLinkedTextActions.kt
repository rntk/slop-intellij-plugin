package dev.insight.review.ui

import com.intellij.openapi.project.Project
import com.intellij.ui.awt.RelativePoint
import dev.insight.chat.openReportSelectionChat
import dev.insight.context.ContextPick
import dev.insight.context.ReportSelectionActions
import dev.insight.context.ReviewDestination
import dev.insight.context.prepareContextPicker
import dev.insight.linkedtext.LinkContextPick
import dev.insight.linkedtext.LinkedTextActions
import dev.insight.linkedtext.LinkedTextSelection
import dev.insight.linkedtext.ReportLink
import dev.insight.model.ReviewSource
import dev.insight.ui.projectDisposable
import javax.swing.JComponent

/** Gives linked text the Context picker, and a temporary chat about selected text. */
internal class ReviewLinkedTextActions(
    private val project: Project,
) : LinkedTextActions {
    override fun showLinkContext(
        link: ReportLink,
        path: String,
        absolutePath: String?,
        owner: JComponent,
        at: RelativePoint,
        captured: (() -> LinkContextPick?)?,
    ) {
        val prepareDefault =
            captureReportLinkContextPick(
                project,
                link.kind,
                path,
                link.lines,
                reviewFiles = emptyList(),
                summaryTree = null,
                reviewDestinations = emptyMap(),
                summaryActions = null,
                openOnWall = null,
                openOnCanvas = null,
                absolutePath = absolutePath,
            )
        prepareContextPicker(project, owner, at) {
            captured?.invoke() as ContextPick? ?: prepareDefault()
        }
    }

    override fun showSelectionContext(
        selection: LinkedTextSelection,
        owner: JComponent,
        at: RelativePoint,
        captured: (() -> LinkContextPick)?,
    ) {
        val prepare = captured ?: linkedSelectionPick(project, selection)
        prepareContextPicker(project, owner, at) { prepare() as ContextPick }
    }
}

/**
 * The Context picker of a review's summary for text selected in it: also offers the review's [reviewDestinations], read on the
 * EDT when the picker is asked for, and opens linked [reviewFiles] on its wall through [openOnWall].
 */
internal fun reviewSelectionPick(
    project: Project,
    reviewDestinations: () -> Map<ReviewDestination, () -> Unit>,
    reviewFiles: List<ReviewSource>,
    openOnWall: ((List<ReviewSource>, String) -> Unit)?,
): (LinkedTextSelection) -> () -> ContextPick =
    { selection -> linkedSelectionPick(project, selection, reviewDestinations(), reviewFiles, openOnWall) }

/** Builds the pick for [selection]; the returned builder runs in a background read action. */
private fun linkedSelectionPick(
    project: Project,
    selection: LinkedTextSelection,
    destinations: Map<ReviewDestination, () -> Unit> = emptyMap(),
    reviewFiles: List<ReviewSource> = emptyList(),
    openOnWall: ((List<ReviewSource>, String) -> Unit)? = null,
): () -> ContextPick =
    {
        reportSelectionContextPick(
            selection.selection,
            ReportSelectionActions(openChat = { excerpt ->
                if (!project.isDisposed) openReportSelectionChat(project, excerpt, projectDisposable(project))
            }),
            destinations,
            selection.links,
            absolutePath = selection.absolutePath,
            reviewFiles = reviewFiles,
            openOnWall = openOnWall,
            label = selection.label,
        )
    }
