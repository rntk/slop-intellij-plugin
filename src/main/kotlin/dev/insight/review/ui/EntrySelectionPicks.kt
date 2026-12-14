package dev.insight.review.ui

import com.intellij.ui.awt.RelativePoint
import com.intellij.util.ui.JBUI
import dev.insight.InsightBundle
import dev.insight.agent.SourceSide
import dev.insight.context.CodeContext
import dev.insight.context.ContextScopeKind
import dev.insight.context.reviewFilesPreview
import dev.insight.review.PatchSource
import dev.insight.review.ReviewSource
import java.awt.Point
import javax.swing.JTree

/**
 * The [sources] a tree selection of file and folder [entries] (by path) covers: a file by its path, a folder by every source
 * beneath it. Keeps the order of [sources] and lists each once.
 */
internal fun <S : ReviewSource> sourcesOfEntries(
    sources: List<S>,
    entries: List<String>,
): List<S> {
    val exact = entries.filter { it.isNotEmpty() }.toSet()
    val folders = exact.map { "$it/" }
    return sources.filter { source -> source.path in exact || folders.any { source.path.startsWith(it) } }
}

/** The [files] selected together as one scope, previewing each file; its label counts the [entryCount] selected tree items. */
internal fun selectedSourcesScope(
    files: List<ReviewSource>,
    entryCount: Int,
): CodeContext =
    CodeContext(
        ContextScopeKind.CHANGE,
        InsightBundle.message("context.scope.selected.entries", entryCount),
        null,
        null,
        null,
        SourceSide.CURRENT,
        reviewFilesPreview(files),
        files.all { it is PatchSource },
        files = files.map { it.path },
    )

/** Where the picker of a tree selection opens: below the lead selected row, or the tree's center when none is visible. */
internal fun JTree.selectionAnchor(): RelativePoint {
    val row = leadSelectionRow.takeIf { it >= 0 }
    val bounds = row?.let { getRowBounds(it) }?.takeIf { it.intersects(visibleRect) }
    return if (bounds == null) {
        RelativePoint.getCenterOf(this)
    } else {
        RelativePoint(this, Point(bounds.x + minOf(bounds.width, JBUI.scale(24)), bounds.y + bounds.height))
    }
}
