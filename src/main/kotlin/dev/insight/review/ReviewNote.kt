package dev.insight.review

data class ReviewNote(
    val paths: List<String>,
    val text: String,
    val symbol: String? = null,
    val evidence: ReviewSymbolEvidence? = null,
) {
    internal val key get() = ReviewNoteKey(paths, symbol)
}

/** How a topics-like page presents its topics; every [CanvasTabKey.TopicViewPage] fixes one. */
internal enum class TopicMode(
    val label: String,
) {
    HIERARCHY("Hierarchy"),
    TREE("Tree"),
    RADAR("Radar"),
    DOCUMENT("Document"),
}

/** One tab of a review canvas: a fixed view, a summary search, or a note, source or diff by its [ReviewNoteKey]. */
internal sealed interface CanvasTabKey {
    /** A hub category: its tile opens a screen of subview tiles. Only [Topics] is also a card, when a topics card names no pages. */
    sealed interface CategoryKey : CanvasTabKey

    data object Topics : CategoryKey

    sealed interface TopicViewPage : CanvasTabKey {
        val mode: TopicMode
    }

    enum class TopicPage(
        override val mode: TopicMode,
    ) : TopicViewPage {
        HIERARCHY(TopicMode.HIERARCHY),
        TREE(TopicMode.TREE),
        RADAR(TopicMode.RADAR),
        DOCUMENT(TopicMode.DOCUMENT),
    }

    data object DeepTopics : CategoryKey

    enum class DeepTopicsPage(
        override val mode: TopicMode,
    ) : TopicViewPage {
        HIERARCHY(TopicMode.HIERARCHY),
        TREE(TopicMode.TREE),
        RADAR(TopicMode.RADAR),
        DOCUMENT(TopicMode.DOCUMENT),
    }

    data object Grouping : CategoryKey

    enum class GroupingPage(
        override val mode: TopicMode,
    ) : TopicViewPage {
        HIERARCHY(TopicMode.HIERARCHY),
        TREE(TopicMode.TREE),
        RADAR(TopicMode.RADAR),
        DOCUMENT(TopicMode.DOCUMENT),
    }

    /** Experimental: brief summaries of every hunk or declaration, with their source beside them. */
    data object Atoms : CanvasTabKey

    data object Words : CategoryKey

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

    data object Metrics : CategoryKey

    enum class MetricPage(
        val label: String,
        val title: String = "Metrics · $label",
    ) : CanvasTabKey {
        METRICS("Metrics", "Metrics · Overview"),
        COMPLEXITY("Complexity"),
        TREND("Trend"),
    }

    /** Security and data safety: scanners, an LLM scan and yes/no checks over the reviewed files. */
    data object Safety : CategoryKey

    /** The Safety subviews; the Safety hub tile opens a screen with one tile per page. */
    enum class SafetyPage(
        val label: String,
        val title: String = "Safety · $label",
    ) : CanvasTabKey {
        FINDINGS("Findings"),
        SCANNERS("Scanners"),
        LLM_SCAN("LLM scan"),
        CHECKS("Checks"),
    }

    data object Moves : CategoryKey

    /** The Moves subviews; the Moves hub tile opens a screen with one tile per page. */
    enum class MovePage(
        val label: String,
        val title: String,
    ) : CanvasTabKey {
        CHART("Chart", "Moved code"),
        DOCUMENT("Document", "Moves · Document"),
    }

    /** The Heatmap category: its hub tile opens a screen of heatmap subview tiles. */
    data object Heatmap : CategoryKey

    /** Subviews of the Heatmap category; each opens as an editor tab of its own, never as a canvas page. */
    enum class HeatmapPage(
        val label: String,
    ) : CanvasTabKey {
        HEATMAP("Heatmap"),
        MATCH("Code match"),
    }

    /** The walkthrough of a diff: steps of linked hunks on a canvas of their own. */
    data object Walkthrough : CanvasTabKey

    /** The review's wall of file blocks: the Diffs wall, or a code review's wall of source files. */
    data object Wall : CanvasTabKey

    data object Summaries : CategoryKey

    /** The File tree category: its hub tile opens a screen of file-structure-first subview tiles. */
    data object FileTree : CategoryKey

    sealed interface SummaryPage : CanvasTabKey

    data object SummarySplit : SummaryPage

    data object SummaryOutline : SummaryPage

    data object SummaryExplorer : SummaryPage

    data object SummaryTree : SummaryPage

    data object SummaryDiff : SummaryPage

    data object Hierarchy : SummaryPage

    data object Document : SummaryPage

    /** The Charts category: its hub tile opens a screen of subview tiles, one per [ChartPage]. */
    data object Charts : CategoryKey

    sealed interface ChartPage : CanvasTabKey

    data object ChartLines : ChartPage

    data object ChartTree : ChartPage

    data object ChartCircles : ChartPage

    data object ChartRadar : ChartPage

    /** Markdown and text report viewer with smart clickable project paths and context picker support. */
    data object ReportViewer : CanvasTabKey

    /** Deterministic PSI scan of code constructs (error handling, control flow, resources, concurrency, comments) across files in scope. */
    data object Constructs : CanvasTabKey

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
