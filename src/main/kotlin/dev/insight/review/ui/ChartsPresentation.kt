package dev.insight.review.ui

import dev.insight.review.CanvasTabKey
import dev.insight.review.ChartSearchResult
import dev.insight.review.LineChartMetric
import dev.insight.review.ReviewLineChart
import dev.insight.review.ReviewSource
import dev.insight.review.matchChartPaths

/** The chart a Charts page shows. */
internal enum class ChartType {
    /** The line hierarchy: changed lines in a diff, file metrics otherwise. */
    LINES,
    TREE,
    CIRCLES,
    RADAR,
    ;

    /** Whether the chart sits under the metric tabs and the search; only the radar has its own controls. */
    val tabbed: Boolean get() = this != RADAR

    fun label(diff: Boolean): String =
        when (this) {
            LINES -> if (diff) "Changed lines" else "File metrics"
            TREE -> "Tree"
            CIRCLES -> "Circles"
            RADAR -> "Radar"
        }

    fun hint(diff: Boolean): String =
        when (this) {
            LINES ->
                if (diff) {
                    "Explore added or removed lines by directory and file"
                } else {
                    "Explore source lines, byte sizes, file counts and PSI lenses by directory and file"
                }
            TREE ->
                if (diff) {
                    "Inspect the whole diff tree on a pannable board with summaries and connections"
                } else {
                    "Inspect the whole project tree on a pannable board with summaries and connections"
                }
            CIRCLES ->
                if (diff) {
                    "Walk through changed directories and files as packed circles"
                } else {
                    "Walk through directories and files as packed circles"
                }
            RADAR ->
                if (diff) {
                    "Compare changed folders and files across metrics on a radar"
                } else {
                    "Compare folders and files across code structure metrics on a radar"
                }
        }

    companion object {
        fun labels(diff: Boolean): List<String> = entries.map { it.label(diff) }

        fun fromLabel(
            label: String,
            diff: Boolean,
        ): ChartType = entries.firstOrNull { it.label(diff) == label } ?: LINES
    }
}

internal fun ChartType.toTabKey(): CanvasTabKey.ChartPage =
    when (this) {
        ChartType.LINES -> CanvasTabKey.ChartLines
        ChartType.TREE -> CanvasTabKey.ChartTree
        ChartType.CIRCLES -> CanvasTabKey.ChartCircles
        ChartType.RADAR -> CanvasTabKey.ChartRadar
    }

internal fun CanvasTabKey.ChartPage.toChartType(): ChartType =
    when (this) {
        CanvasTabKey.ChartLines -> ChartType.LINES
        CanvasTabKey.ChartTree -> ChartType.TREE
        CanvasTabKey.ChartCircles -> ChartType.CIRCLES
        CanvasTabKey.ChartRadar -> ChartType.RADAR
    }

/** What a Charts page shows for its view state and content: the chart and the metric tabs. */
internal data class ChartsPage(
    val chart: ChartType,
    val metrics: List<LineChartMetric>,
    val metric: LineChartMetric,
)

/**
 * The Charts page's view decisions, kept out of Swing: which metrics are offered, when a search result is stale, and
 * when a hierarchy preview still names an entry. Focus, scroll positions and divider sizes stay in the Swing card.
 */
internal class ChartsPresentation(
    val view: ChartsViewState,
    private val diff: Boolean,
    /** Whether the page offers a search, so a search result adds its tab. */
    private val searchable: Boolean,
) {
    /**
     * The page for [files] at [revision]. A search names the files of the revision it ran against; a new revision may
     * have removed or changed them, so its result and status are dropped. A metric that is no longer offered, such as a
     * lens whose declarations disappeared, falls back to the first metric.
     */
    fun page(
        chart: ChartType,
        files: List<ReviewSource>,
        revision: Int,
    ): ChartsPage {
        if (view.searchResult?.let { it.revision != revision } == true) {
            view.searchResult = null
            view.searchStatus = null
        }
        val base =
            if (diff) {
                listOf(LineChartMetric.ADDED, LineChartMetric.REMOVED)
            } else {
                listOf(LineChartMetric.LINES, LineChartMetric.SIZE, LineChartMetric.ITEMS) + LineChartMetric.lenses(files)
            }
        val metrics = base + listOfNotNull(LineChartMetric.FOUND.takeIf { searchable && view.searchResult?.files?.isNotEmpty() == true })
        val metric = view.lineMetric?.takeIf { it in metrics } ?: metrics.first()
        return ChartsPage(chart, metrics, metric)
    }

    /** The files the hierarchy shows for [metric]: the search's files on the Search tab, all files otherwise. */
    fun only(metric: LineChartMetric): Set<String>? = view.searchResult?.files?.takeIf { metric == LineChartMetric.FOUND }

    /** The line hierarchy's open preview while [hierarchy] still has its entry; a preview of a vanished entry is closed. */
    fun preview(hierarchy: ReviewLineChart): LineChartPreview? =
        view.linesPreview
            ?.takeIf {
                when (it.kind) {
                    LineChartPreviewKind.CIRCLES, LineChartPreviewKind.RADAR -> hierarchy.entry(it.path) != null
                    else -> hierarchy.hasEntry(it.path)
                }
            }.also { view.linesPreview = it }

    /** Opens [selection], or closes it when it is already open. */
    fun togglePreview(selection: LineChartPreview) {
        view.linesPreview = if (view.linesPreview == selection) null else selection
    }

    /**
     * Records a finished search for [query] that ran against [searchRevision] and named [paths]. When the review moved on
     * to [currentRevision] meanwhile, the result is rejected; a search without matches keeps the previous result.
     */
    fun searchFinished(
        query: String,
        paths: List<String>,
        files: List<ReviewSource>,
        searchRevision: Int,
        currentRevision: Int?,
    ) {
        if (searchRevision != currentRevision) {
            view.searchResult = view.searchResult?.takeIf { it.revision == currentRevision }
            view.searchStatus = "The review changed during the search. Send again to search the current files."
            return
        }
        val found = matchChartPaths(paths, files)
        if (found.isNotEmpty()) view.searchResult = ChartSearchResult(query, paths, found, searchRevision)
        view.searchStatus =
            if (found.isEmpty()) {
                "No matching files for “${query.ellipsized(SEARCH_TAB_CHARS)}”."
            } else {
                "${found.size} ${if (found.size == 1) "file" else "files"} found — see the Search tab."
            }
    }

    companion object {
        const val SEARCH_TAB_CHARS = 28
    }
}

/**
 * Whether new content for the same tree must rebuild the page: the Tree follows summaries and connections, and an open
 * summary preview follows its summary.
 */
internal fun ChartsViewState.followsContent(chart: ChartType): Boolean =
    chart == ChartType.TREE || (chart == ChartType.LINES && linesPreview?.kind == LineChartPreviewKind.SUMMARY)

internal fun String.ellipsized(max: Int) = if (length <= max) this else take(max - 1) + "…"

/** A metric tab's title and tooltip; the Found tab names the search it shows. */
internal fun chartMetricTabText(
    metric: LineChartMetric,
    search: ChartSearchResult?,
): Pair<String, String> {
    val found =
        search?.takeIf { metric == LineChartMetric.FOUND }
            ?: return metric.label to metric.description
    return "Search: ${found.query.ellipsized(ChartsPresentation.SEARCH_TAB_CHARS)}" to
        "${found.files.size} files found for “${found.query}”"
}

/** The search field's hint for what to ask. */
internal fun chartSearchHint(diffReview: Boolean): String =
    if (diffReview) "Find changed files, e.g. “error handling”" else "Find files, e.g. “settings persistence”"

/** The status a failed search leaves: the exception's message, else its class name. */
internal fun chartSearchFailure(error: Exception): String = "The search failed: ${error.message ?: error.javaClass.simpleName}"
