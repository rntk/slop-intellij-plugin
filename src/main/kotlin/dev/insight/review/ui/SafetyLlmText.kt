package dev.insight.review.ui

import dev.insight.review.safety.KeyedFinding
import dev.insight.review.safety.SafetyCoverage
import dev.insight.review.safety.SafetyRun
import dev.insight.review.safety.SafetySource
import dev.insight.review.safety.llm.SafetyContextRead
import dev.insight.review.safety.llm.SafetyReadKind

/** How much of a file the model was given. */
internal enum class SafetySentState(
    val label: String,
) {
    NOT_SENT("Not sent"),
    SKIPPED("Skipped"),
    PARTLY("Partly sent"),
    FULL("Sent in full"),
}

/** One file of the last scan. */
internal data class SafetyFileRow(
    val path: String,
    val state: SafetySentState,
    /** Null for a skipped file, which has no rows to count. */
    val coverage: SafetyCoverage?,
    val percent: Int,
    val percentText: String,
    val findings: Int,
    /** Why the file has gaps, when that is known. */
    val reason: String?,
) {
    val hasGaps: Boolean get() = state != SafetySentState.FULL
    val status: String get() = state.label + reason?.let { ": $it" }.orEmpty()
}

private fun List<IntRange>.rowCount() = sumOf { it.last - it.first + 1 }

/** Rows sent complete in percent, rounded down: 100 only when nothing is missing, 0 only when nothing was sent. */
internal fun safetyCoveragePercent(coverage: SafetyCoverage): Int {
    if (coverage.complete) return 100
    val sent = coverage.sent.rowCount().toLong()
    // Blank rows are in no list of gaps, so counting all rows would show a share for a file of which nothing was sent.
    val counted = sent + coverage.partial.rowCount() + coverage.missing.rowCount()
    return (sent * 100 / counted).toInt().coerceIn(0, 99)
}

internal fun safetyCoveragePercentText(coverage: SafetyCoverage): String {
    val percent = safetyCoveragePercent(coverage)
    return if (percent == 0 && (coverage.sent.isNotEmpty() || coverage.partial.isNotEmpty())) "<1%" else "$percent%"
}

/** The files of [run], those with gaps first. */
internal fun safetyFileRows(
    run: SafetyRun?,
    findings: List<KeyedFinding>,
): List<SafetyFileRow> {
    if (run == null) return emptyList()
    val counts = findings.filter { it.finding.source == SafetySource.LLM }.groupingBy { it.finding.location.path }.eachCount()
    val problems = run.problems.filter { it.path != null }.groupBy { checkNotNull(it.path) }

    fun reason(path: String) =
        problems[path]
            ?.first()
            ?.message
            ?.removePrefix("Not scanned: ")
            ?.replace(Regex("\\s+"), " ")
            ?.trim()
    val known = run.coverage.mapTo(hashSetOf()) { it.path }
    val sent =
        run.coverage.map { coverage ->
            val state =
                when {
                    coverage.complete -> SafetySentState.FULL
                    coverage.sent.isEmpty() && coverage.partial.isEmpty() -> SafetySentState.NOT_SENT
                    else -> SafetySentState.PARTLY
                }
            SafetyFileRow(
                coverage.path,
                state,
                coverage,
                safetyCoveragePercent(coverage),
                safetyCoveragePercentText(coverage),
                counts[coverage.path] ?: 0,
                if (state == SafetySentState.FULL) null else reason(coverage.path),
            )
        }
    val skipped =
        problems.keys.filter { it !in known }.map { path ->
            SafetyFileRow(path, SafetySentState.SKIPPED, null, 0, "0%", counts[path] ?: 0, reason(path))
        }
    return (sent + skipped).sortedWith(compareBy({ !it.hasGaps }, { it.percent }, { it.path }))
}

/** "212 of 214 files sent in full; 2 files have rows the model never saw" */
internal fun safetyCoverageSummary(rows: List<SafetyFileRow>): String {
    if (rows.isEmpty()) return "No file was sent."
    val full = rows.count { !it.hasGaps }
    val unseen = rows.count { it.coverage?.missing?.isNotEmpty() == true }
    val cut = rows.count { it.hasGaps && it.coverage != null && it.coverage.missing.isEmpty() }
    val skipped = rows.count { it.coverage == null }
    val gaps =
        listOfNotNull(
            unseen.takeIf { it > 0 }?.let { "${pluralCount(it, "file has", "files have")} rows the model never saw" },
            cut.takeIf { it > 0 }?.let { "${pluralCount(it, "file has", "files have")} rows that were cut" },
            skipped.takeIf { it > 0 }?.let { "${pluralCount(it, "file was", "files were")} skipped" },
        )
    return (listOf("$full of ${pluralCount(rows.size, "file")} sent in full") + gaps).joinToString("; ") + "."
}

internal const val SAFETY_SENT_NOTE = "Sent means that the model received the text, not that it paid attention to it."

internal fun safetyRunLabel(
    running: Boolean,
    requests: Int?,
): String =
    when {
        running -> "Stop"
        requests == null -> "Run scan"
        else -> "Run scan (about ${pluralCount(requests, "request")})"
    }

/** What a scan is doing or why it ended; null when there is nothing to say. */
internal fun safetyProgressText(progress: SafetyProgress): String? =
    when {
        !progress.running -> null
        progress.total <= 0 -> "Preparing the files…"
        else -> "${progress.done} of ${progress.total} ${progress.unit.ifEmpty { "requests" }} done"
    }

/** Everything the reader should know about the shown results, one note per line. */
internal fun safetyScanNotes(
    run: SafetyRun?,
    progress: SafetyProgress,
    resultFocus: String,
    typedFocus: String,
): List<String> {
    val notes = mutableListOf<String>()
    progress.failure?.let { notes += "The last scan failed or ended early: $it" }
    if (run == null) return notes
    if (progress.failure == null && run.cancelled && !progress.running) notes += "The scan was stopped. These are the results so far."
    if (progress.stale) notes += "The review changed after this scan. Results and marked rows are of the earlier files."
    if (!progress.running && resultFocus.trim() != typedFocus.trim()) notes += "The shown results are for another focus text."
    run.problems.filter { it.path == null && it.message != progress.failure }.forEach { notes += it.message }
    return notes
}

/** "src/A.kt · project file · lines 1–20" */
internal fun safetyContextReadText(read: SafetyContextRead): String {
    val kind =
        when (read.kind) {
            SafetyReadKind.PROJECT -> "project file"
            SafetyReadKind.REVIEWED -> "reviewed text"
            SafetyReadKind.BEFORE -> "text before the change"
            SafetyReadKind.PATCH -> "diff"
        }
    val lines =
        listOfNotNull(
            read.lines.takeIf { it.isNotEmpty() }?.let { "lines ${safetyRangesText(it)}" },
            read.partial.takeIf { it.isNotEmpty() }?.let { "part of lines ${safetyRangesText(it)}" },
        )
    return (listOf(read.path, kind) + lines).joinToString(" · ")
}
