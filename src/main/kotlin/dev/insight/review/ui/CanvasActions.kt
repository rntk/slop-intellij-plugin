package dev.insight.review.ui

import dev.insight.canvas.SymbolSummaryCache
import dev.insight.context.ContextSummaryActions
import dev.insight.llm.CompletionFn
import dev.insight.review.CanvasTabKey
import dev.insight.review.ChartPathSearch
import dev.insight.review.ContextSummaryLauncher
import dev.insight.review.PatchSource
import dev.insight.review.ReviewSource
import dev.insight.review.ReviewSummaries
import dev.insight.review.ReviewSymbol
import dev.insight.review.ScopedSummarySave
import dev.insight.review.SummaryNode
import dev.insight.review.TreeBriefer
import kotlinx.coroutines.CoroutineScope

/** Source and file navigation supplied by the review hosting the canvas. */
internal data class SourceCanvasActions(
    val openSymbol: (ReviewSymbol) -> Unit = {},
    /** Put file content on the canvas; null hides this action. */
    val showDiffCard: ((String) -> Unit)? = {},
    /** Open a file at a line; null falls back to the canvas file opener. */
    val openFileAt: ((String, Int?) -> Unit)? = null,
    /** Put file lines on the canvas; null falls back to showing the file by path. */
    val showFileLines: ((String, IntRange) -> Unit)? = null,
    val removeFileView: () -> Unit = {},
    /** Parses files into declarations for the Charts hierarchy; null keeps files as leaves. */
    val outlines: dev.insight.review.SourceOutlines? = null,
)

internal class SymbolSummaryActions(
    val scope: CoroutineScope,
    val cache: SymbolSummaryCache,
    val complete: () -> CompletionFn,
)

/** Summary generation, tracing, review and entry actions supplied by the review hosting the canvas. */
internal data class SummaryCanvasActions(
    val summarize: () -> Unit = {},
    val removeSummaries: (CanvasTabKey.SummaryPage) -> Unit = {},
    /** Open a summary node at its source; null opens its file by path. */
    val openNode: ((SummaryNode) -> Unit)? = null,
    /** Put a summary node on the canvas; null shows its file by path. */
    val showNode: ((SummaryNode) -> Unit)? = null,
    /** Open traced lines; null opens the summary node. */
    val openLines: ((SummaryNode, LineTrace) -> Unit)? = null,
    val contextSummaries: ContextSummaryLauncher? = null,
    val deleteOriginalSummaries: (() -> Unit)? = null,
    val openWholeFile: ((PatchSource) -> Unit)? = null,
    val openDirectoryDiff: ((List<PatchSource>) -> Unit)? = null,
    /** Lay out several files, titled by the directory, group or topic they belong to, on the review's wall; null hides the menu item. */
    val openOnWall: ((files: List<ReviewSource>, title: String) -> Unit)? = null,
    /** Open a summary node's file on a canvas session of the review; null leaves a project file to open its own session. */
    val openOnCanvas: ((SummaryNode) -> Unit)? = null,
    /** Ask the review chat to explain an entry; null hides Explain. */
    val explainNode: ((SummaryNode) -> Unit)? = null,
    /** Open a chat with an entry’s displayed hierarchy and summary version; null hides To Chat. */
    val chatNode: ((SummaryNode, ReviewSummaries) -> Unit)? = null,
    val markReviewed: ((List<String>, Boolean) -> Unit)? = null,
    val contextSummaryActions: ContextSummaryActions? = null,
    val symbolSummaries: SymbolSummaryActions? = null,
    /** Finds files for a Charts query; null hides the search. */
    val chartSearch: ChartSearchActions? = null,
    /** Creates the model client for one-line Tree briefs; called off the EDT. Null hides the control. */
    val treeBriefer: (() -> TreeBriefer)? = null,
)

/** Topic classification and summary updates supplied by the review hosting the canvas. */
internal data class TopicCanvasActions(
    val generateTopics: () -> Unit = {},
    val fillTopicSummaries: () -> Unit = {},
    /** Whether a topic summary run of the card is going, so Fill summaries offers to stop it. */
    val topicSummariesRunning: () -> Boolean = { false },
    val removeTopics: () -> Unit = {},
    /** Captures the save callback at the start of a topic fill or resummarization; null hides those actions. */
    val beginTopicSummarySave: (() -> ScopedSummarySave)? = null,
)

/**
 * Runs Charts searches in [scope]. [search] is called on the EDT for each query and captures the review's tools; the
 * function it returns runs on IO and builds the search, so creating the client (a password safe read) never blocks the EDT.
 */
internal class ChartSearchActions(
    val scope: CoroutineScope,
    val search: () -> () -> ChartPathSearch,
)
