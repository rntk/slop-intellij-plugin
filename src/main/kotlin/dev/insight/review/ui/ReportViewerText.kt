package dev.insight.review.ui

import dev.insight.linkedtext.RenderedReport
import dev.insight.linkedtext.looksLikeMarkdown

/** Text for the empty-state file list based on how far project indexing has progressed. */
internal fun reportFileListEmptyText(
    indexLoaded: Boolean,
    anyReportFiles: Boolean,
): String =
    when {
        !indexLoaded -> "Scanning project files…"
        !anyReportFiles -> "No .md, .txt, or .log files found in the project"
        else -> "No matching report files"
    }

/** Report files whose path contains the trimmed [query], ignoring case; a blank query keeps every file. */
internal fun filterReportFiles(
    files: List<String>,
    query: String,
): List<String> {
    val q = query.trim()
    return if (q.isEmpty()) files else files.filter { it.contains(q, ignoreCase = true) }
}

/** Index to select after the list is refilled: the previously selected entry when it survives, otherwise the first. */
internal fun reportFileSelectionIndex(
    matches: List<String>,
    previous: String?,
): Int = previous?.let { matches.indexOf(it) }?.takeIf { it >= 0 } ?: 0

/** Whether a link to [path] counts as part of the review scope, from the index scope and the review's own files. */
internal fun isLinkInReviewScope(
    path: String?,
    indexScopeFiles: Set<String>?,
    reviewFilePaths: Collection<String>,
): Boolean = path != null && (indexScopeFiles?.contains(path) == true || path in reviewFilePaths)

/** Status line shown under a report, derived from the viewer state. */
internal fun reportStatusText(
    notice: String?,
    rendered: RenderedReport?,
    hasSource: Boolean,
    loading: Boolean,
    projectReportFileCount: Int,
): String {
    if (notice != null) return notice
    if (rendered == null) {
        return when {
            !hasSource -> "$projectReportFileCount project report files · Click Open file… or Paste to load any report"
            loading -> "Loading report…"
            else -> "Ready"
        }
    }
    val linkWord = if (rendered.links.size == 1) "link" else "links"
    val fileWord = if (rendered.referencedFiles.size == 1) "file" else "files"
    val ambig = if (rendered.ambiguousCount > 0) " (${rendered.ambiguousCount} ambiguous)" else ""
    val trunc = if (rendered.truncated) " · Truncated" else ""
    return "${rendered.links.size} $linkWord across ${rendered.referencedFiles.size} $fileWord$ambig$trunc · " +
        "Click a link to open · Right-click a link or selection for Context…"
}

/** The status line for what this viewer shows now. */
internal fun ReportViewerState.statusText(): String = reportStatusText(noticeMessage, rendered, source != null, loading, reportFiles.size)

/** Whether a report renders as numbered plain text: an explicit override wins, then Markdown hints from the source or text. */
internal fun isRawReportMode(
    override: Boolean?,
    source: ReportSource?,
    rawContent: String?,
): Boolean {
    if (override != null) return override
    return when (source) {
        null -> false
        is ReportSource.PastedText -> !looksLikeMarkdown(rawContent ?: source.text)
        else -> !source.isMarkdownHint && !(rawContent?.let(::looksLikeMarkdown) ?: false)
    }
}
