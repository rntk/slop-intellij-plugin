package dev.insight.review

data class ReviewNote(
    val paths: List<String>,
    val text: String,
    val symbol: String? = null,
    val evidence: ReviewSymbolEvidence? = null,
) {
    internal val key get() = ReviewNoteKey(paths, symbol)
}

/** One tab of a review canvas: a fixed view, a summary search, or a note, source or diff by its [ReviewNoteKey]. */
internal sealed interface CanvasTabKey {
    data object Topics : CanvasTabKey

    sealed interface TopicViewPage : CanvasTabKey {
        val mode: TopicPage
    }

    enum class TopicPage(
        val label: String,
    ) : TopicViewPage {
        HIERARCHY("Hierarchy"),
        TREE("Tree"),
        RADAR("Radar"),
        DOCUMENT("Document"),
        ;

        override val mode: TopicPage get() = this
    }

    data object DeepTopics : CanvasTabKey

    enum class DeepTopicsPage(
        val mode: TopicPage,
    ) : CanvasTabKey {
        HIERARCHY(TopicPage.HIERARCHY),
        TREE(TopicPage.TREE),
        RADAR(TopicPage.RADAR),
        DOCUMENT(TopicPage.DOCUMENT),
    }

    data object Grouping : CanvasTabKey

    enum class GroupingPage(
        override val mode: TopicPage,
    ) : TopicViewPage {
        HIERARCHY(TopicPage.HIERARCHY),
        TREE(TopicPage.TREE),
        RADAR(TopicPage.RADAR),
        DOCUMENT(TopicPage.DOCUMENT),
    }

    /** Experimental: brief summaries of every hunk or declaration, with their source beside them. */
    data object Atoms : CanvasTabKey

    data object Words : CanvasTabKey

    /** The Code Review Words subviews; the Words hub tile opens a screen with one tile per page. */
    enum class CodeWordPage(
        val label: String,
    ) : CanvasTabKey {
        WORDS("Words"),
        CONSTRUCTS("Constructs"),
    }

    sealed interface DiffWordPage : CanvasTabKey

    data object WordChanges : DiffWordPage

    data object DiffOverview : DiffWordPage

    data object WordConstructs : DiffWordPage

    data object Metrics : CanvasTabKey

    enum class MetricPage(
        val label: String,
        val title: String = "Metrics · $label",
    ) : CanvasTabKey {
        METRICS("Metrics", "Metrics · Overview"),
        COMPLEXITY("Complexity"),
        TREND("Trend"),
    }

    data object Moves : CanvasTabKey

    /** The review's Code heatmap: opens as an editor tab of its own, never as a canvas page. */
    data object Heatmap : CanvasTabKey

    /** The walkthrough of a diff: steps of linked hunks on a canvas of their own. */
    data object Walkthrough : CanvasTabKey

    /** The review's wall of file blocks: the Diffs wall, or a code review's wall of source files. */
    data object Wall : CanvasTabKey

    data object Summaries : CanvasTabKey

    sealed interface SummaryPage : CanvasTabKey

    data object SummarySplit : SummaryPage

    data object SummaryOutline : SummaryPage

    data object SummaryExplorer : SummaryPage

    data object SummaryTree : SummaryPage

    data object SummaryDiff : SummaryPage

    data object Hierarchy : SummaryPage

    data object Document : SummaryPage

    /** The Charts category: its hub tile opens a screen of subview tiles, one per [ChartPage]. */
    data object Charts : CanvasTabKey

    sealed interface ChartPage : CanvasTabKey

    data object ChartLines : ChartPage

    data object ChartTree : ChartPage

    data object ChartCircles : ChartPage

    data object ChartRadar : ChartPage

    /** Markdown and text report viewer with smart clickable project paths and context picker support. */
    data object ReportViewer : CanvasTabKey

    /** Deterministic PSI scan of code constructs (error handling, control flow, resources, concurrency, comments) across files in scope. */
    data object ErrorHandling : CanvasTabKey

    data object FileView : CanvasTabKey

    data object SymbolFlow : CanvasTabKey

    data class SummarySearch(
        val id: Int,
    ) : CanvasTabKey
}

internal data class ReviewNoteKey(
    val paths: List<String>,
    val symbol: String?,
    val source: ReviewSourceRange? = null,
    val diff: String? = null,
) : CanvasTabKey

internal fun diffCardKey(path: String) = ReviewNoteKey(listOf(path), null, diff = path)
