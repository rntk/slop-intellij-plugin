package dev.insight.review.ui

import com.intellij.openapi.project.Project
import com.intellij.ui.awt.RelativePoint
import dev.insight.InsightBundle
import dev.insight.agent.SourceSide
import dev.insight.context.ContextData
import dev.insight.context.ContextKeys
import dev.insight.context.ContextOrigin
import dev.insight.context.ContextPick
import dev.insight.context.directoryScope
import dev.insight.context.prepareContextPicker
import dev.insight.context.reviewDiffPick
import dev.insight.diff.ReviewFile
import dev.insight.review.SummaryKind
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.JComponent
import javax.swing.JMenuItem
import javax.swing.JPopupMenu

/**
 * The picker's scopes for the whole review: its changes for a diff review, else its folder or entry file and what it reaches,
 * with the review's views and summaries for actions. Null when the review has no files. Reads the review, so call it on the EDT.
 */
internal fun captureReviewScopePick(
    project: Project,
    scope: ReviewChatScope,
): () -> ContextPick? {
    val files = scope.files()
    val tree = scope.summaryTree()
    val destinations = scope.destinations()
    return prepare@{
        if (files.isEmpty() || project.isDisposed) return@prepare null
        val data = ContextData()
        if (destinations.isNotEmpty()) data.put(ContextKeys.REVIEW_DESTINATIONS, destinations)
        scope.summaryActions?.let { data.put(ContextKeys.SUMMARY_GENERATION, it) }
        putReviewSources(data, files)
        putReviewWallOpeners(data, files, scope.openOnWall)
        val node = tree?.scopeNode("", SummaryKind.ROOT)
        val first = files.first()
        val scopes =
            when {
                node != null -> summaryPickerScopes(project, node, files, data)
                first is ReviewFile && scope.isDiffReview ->
                    return@prepare reviewDiffPick(
                        project,
                        ContextOrigin.OTHER,
                        first,
                        null,
                        if (first.after == null) SourceSide.BEFORE else SourceSide.AFTER,
                        files.filterIsInstance<ReviewFile>(),
                        data,
                    )
                else -> listOf(directoryScope("", files))
            }
        ContextPick(ContextOrigin.OTHER, scopes, data)
    }
}

/**
 * Gives [label], the scope shown on a review's hub, a right-click menu whose Context… offers the whole review to the picker, so
 * the scope a reader sees is also something they can carry into another view, a chat or a Git action.
 */
internal fun installScopeLabelContext(
    label: JComponent,
    project: Project,
    scope: ReviewChatScope,
) {
    label.addMouseListener(
        object : MouseAdapter() {
            override fun mousePressed(e: MouseEvent) = popup(e)

            override fun mouseReleased(e: MouseEvent) = popup(e)

            private fun popup(e: MouseEvent) {
                if (!e.isPopupTrigger) return
                e.consume()
                val at = RelativePoint(e)
                JPopupMenu()
                    .apply {
                        add(
                            JMenuItem(InsightBundle.message("action.Insight.PickContext.text")).apply {
                                name = "review-scope-action:Context"
                                toolTipText = "Pick the whole review to open in another view, a chat or a Git action"
                                addActionListener {
                                    val prepare = captureReviewScopePick(project, scope)
                                    prepareContextPicker(project, label, at, prepare)
                                }
                            },
                        )
                    }.show(label, e.x, e.y)
            }
        },
    )
}
