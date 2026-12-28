package dev.insight.review.ui

import com.intellij.openapi.Disposable
import dev.insight.review.CanvasTabKey
import dev.insight.review.ReviewedFiles
import dev.insight.review.SummaryNode
import javax.swing.JComponent
import javax.swing.JPanel

/**
 * A review's own canvas pages beside the shared notes, sources, summaries, topics and File view, and the summaries Diff mode.
 * The extension keeps their content; [NoteCanvas] places, titles, refreshes and disposes them. Diff supplies its metric
 * cards and diff snapshots; code review has none.
 */
internal interface CanvasExtension : Disposable {
    /** Lets the extension rebuild one of its pages in place; called once by the canvas that hosts it. */
    fun attach(refresh: (CanvasTabKey) -> Unit)

    /** Applies the current content at the start of every full rebuild, before any card is built. */
    fun update()

    /** Supplies the shared reviewed state and toggle callback once the canvas attaches. */
    fun attachReviewed(
        reviewed: ReviewedFiles,
        toggleReviewed: (List<String>, Boolean) -> Unit,
    ) {}

    /** Notifies extension pages that reviewed marks changed. */
    fun syncReviewed() {}

    /** Pages placed after Topics and before the summaries, in order. */
    fun leadingCards(): Map<CanvasTabKey, JPanel>

    /**
     * Builders for the pages placed after the source cards, in order; [snapshots] draws their card frame. The canvas
     * builds a page once it is shown and rebuilds it later through [card].
     */
    fun trailingCards(snapshots: SnapshotCanvasCards): Map<CanvasTabKey, () -> JPanel>

    /** A fresh card for one of this extension's pages; null when [key] is not one of them. */
    fun card(
        key: CanvasTabKey,
        snapshots: SnapshotCanvasCards,
    ): JPanel?

    /** The tab title of one of this extension's pages; null when [key] is not one of them. */
    fun title(key: CanvasTabKey): String?

    /** The summaries Diff mode; null shows the summaries as an outline instead. */
    fun summaryDiffView(
        card: SummariesCard,
        state: ChangeSummariesViewState,
        zoom: Double,
        actions: ChangeSummaryActions,
    ): SummaryDiffView?

    /** The file diffs beneath a directory summary in Split mode. */
    fun summaryDirectoryDiffs(
        card: SummariesCard,
        directory: SummaryNode,
        zoom: Double,
        actions: ChangeSummaryActions,
        owner: Disposable,
    ): JComponent? = null
}

/** The content of the summaries Diff mode beside its file tree. */
internal interface SummaryDiffView : Disposable {
    fun withTree(
        width: Int,
        height: Int,
        treeWidth: Int?,
        rememberTreeWidth: (Int) -> Unit,
    ): JComponent
}
