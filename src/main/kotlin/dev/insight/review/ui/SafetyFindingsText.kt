package dev.insight.review.ui

import dev.insight.review.LineSide
import dev.insight.review.safety.SafetyEvidence
import dev.insight.review.safety.SafetyExportContext
import dev.insight.review.safety.SafetyFilter
import dev.insight.review.safety.SafetyLocation
import dev.insight.review.safety.SafetyOrder
import dev.insight.review.safety.SafetyRun
import dev.insight.review.safety.SafetySeverity
import dev.insight.review.safety.SafetySource
import dev.insight.review.safety.TriagedFinding
import dev.insight.review.safety.scanner.ScannerConfig
import dev.insight.review.safety.scanner.ScannerResult

/** A row of the findings list: a group's header, or a finding of the group above it. */
internal sealed interface SafetyListRow {
    /** Stays the same while findings come and go, so the selection and the scroll position can follow it. */
    val id: String
}

internal data class SafetyGroupRow(
    val group: String,
    val label: String,
    val count: Int,
    val expanded: Boolean,
) : SafetyListRow {
    override val id: String get() = "group:$group"
    val text: String get() = "$label ($count)"

    override fun toString(): String = "$text, ${if (expanded) "expanded" else "collapsed"}"
}

internal data class SafetyFindingRow(
    val item: TriagedFinding,
    val group: String,
) : SafetyListRow {
    override val id: String get() = item.key
    val title: String get() = oneLine(item.finding.title).ifEmpty { oneLine(item.finding.rule) }
    val severity: String get() = item.finding.severity.label
    val location: String get() = oneLine(item.finding.location.label)
    val source: String get() = safetySourceText(item)

    /** What screen readers announce. */
    override fun toString(): String =
        listOfNotNull(severity, title, location, source, "dismissed".takeIf { item.dismissal != null }).joinToString(", ")
}

/** "Scanner: semgrep" */
internal fun safetySourceText(item: TriagedFinding): String =
    item.finding.source.label +
        oneLine(item.finding.origin)
            .takeIf { it.isNotEmpty() }
            ?.let { ": $it" }
            .orEmpty()

private fun oneLine(text: String) = text.replace(LINE_SPACE, " ").trim()

private val LINE_SPACE = Regex("\\s+")

/** The rows of [items], which are already in [order]; a group in [collapsed] shows only its header. */
internal fun safetyListRows(
    items: List<TriagedFinding>,
    order: SafetyOrder,
    collapsed: Set<String>,
): List<SafetyListRow> {
    val rows = ArrayList<SafetyListRow>(items.size + 16)
    for ((group, members) in items.groupBy { safetyGroup(it, order) }) {
        val label =
            when (order) {
                SafetyOrder.SEVERITY ->
                    members
                        .first()
                        .finding.severity.label
                SafetyOrder.FILE ->
                    members
                        .first()
                        .finding.location.path
            }
        rows += SafetyGroupRow(group, label, members.size, expanded = group !in collapsed)
        if (group !in collapsed) members.mapTo(rows) { SafetyFindingRow(it, group) }
    }
    return rows
}

/** The places of [items] in the review; those of files that left it are dropped. */
internal fun safetyPlaces(
    session: SafetySession,
    items: List<TriagedFinding>,
): List<SafetyPlace> {
    val files = session.files(items.mapTo(hashSetOf()) { it.finding.location.path })
    return items.mapNotNull { item ->
        val finding = item.finding
        files[finding.location.path]?.let { file ->
            SafetyPlace(file, "Finding: ${oneLine(finding.title).ifEmpty { oneLine(finding.rule) }}") { finding.location }
        }
    }
}

internal fun safetyGroup(
    item: TriagedFinding,
    order: SafetyOrder,
) = when (order) {
    SafetyOrder.SEVERITY -> "severity/${item.finding.severity.name}"
    SafetyOrder.FILE -> "file/${item.finding.location.path}"
}

/** The finding that takes the selection when those with [ids] are done: the next one below them, else the one above. */
internal fun nextSafetyRow(
    rows: List<SafetyListRow>,
    ids: Set<String>,
    remaining: (String) -> Boolean = { true },
): String? {
    val last = rows.indexOfLast { it.id in ids }
    if (last < 0) return null

    fun usable(row: SafetyListRow) = row is SafetyFindingRow && row.id !in ids && remaining(row.id)
    return (rows.subList(last + 1, rows.size).firstOrNull(::usable) ?: rows.subList(0, last).lastOrNull(::usable))?.id
}

internal fun safetyShownText(
    shown: Int,
    total: Int,
): String = if (shown == total) pluralCount(shown, "finding") else "$shown of ${pluralCount(total, "finding")}"

/** What the findings page knows about one kind of check. */
internal data class SafetyCheckState(
    val source: SafetySource,
    val run: SafetyRun?,
    val progress: SafetyProgress,
    /** Enabled scanners that failed or have no result, for [SafetySource.SCANNER]. */
    val scannersNotRun: List<String> = emptyList(),
)

internal fun safetyCheckStates(session: SafetySession): List<SafetyCheckState> =
    SafetySource.entries.map { source ->
        SafetyCheckState(
            source,
            session.runs[source],
            session.progress(source),
            if (source == SafetySource.SCANNER) scannersNotRun(session.scanners, session.scannerResults) else emptyList(),
        )
    }

/** Names of the enabled scanners without a result, and of every scanner that failed. */
internal fun scannersNotRun(
    scanners: List<ScannerConfig>,
    results: Map<String, ScannerResult>,
): List<String> =
    (
        scanners.filter { it.enabled && it.id !in results }.map { it.name } +
            results.values.filter { it.failure != null }.map { it.scanner.name }
    ).distinct()

internal fun safetySourcePlural(source: SafetySource): String =
    when (source) {
        SafetySource.SCANNER -> "Scanners"
        SafetySource.LLM -> "LLM scan"
        SafetySource.CHECK -> "Checks"
    }

/** Files of [run] that a model was not given in full, those it never got to included. */
private fun unsentFiles(run: SafetyRun): Set<String> {
    val known = run.coverage.mapTo(hashSetOf()) { it.path }
    return run.coverage.filterNot { it.complete }.mapTo(linkedSetOf()) { it.path } +
        run.problems.mapNotNull { it.path }.filter { it !in known }
}

/** What is missing from one kind of check, short; null when nothing is known to be. */
internal fun safetyGapText(state: SafetyCheckState): String? {
    val run = state.run
    val progress = state.progress
    val parts = mutableListOf<String>()
    if (progress.running) parts += "still running"
    if (run == null) {
        if (!progress.running) parts += if (progress.failure == null) "not run" else "failed to run"
    } else {
        if (progress.failure != null) {
            parts += "ended early"
        } else if (run.cancelled && !progress.running) {
            parts += "stopped early"
        }
        if (state.source == SafetySource.SCANNER) {
            if (state.scannersNotRun.isNotEmpty()) parts += "${state.scannersNotRun.joinToString()} did not finish"
            if (state.scannersNotRun.isEmpty() && run.problems.isNotEmpty()) parts += pluralCount(run.problems.size, "problem")
        } else {
            val unsent = unsentFiles(run).size
            if (unsent > 0) parts += "${pluralCount(unsent, "file")} not fully sent"
            if (unsent == 0 && run.problems.isNotEmpty()) parts += pluralCount(run.problems.size, "problem")
            if (run.coverage.isEmpty() && run.problems.isEmpty() && !progress.running) parts += "no file was sent"
        }
        if (progress.stale) parts += "results are of earlier files"
    }
    return parts.takeIf { it.isNotEmpty() }?.let { "${safetySourcePlural(state.source)}: ${it.joinToString(", ")}" }
}

/** The status line under the header. It never says that the code is fine, only that no gap was reported. */
internal fun safetyNotCheckedLine(states: List<SafetyCheckState>): String =
    states.mapNotNull(::safetyGapText).joinToString(" · ").ifEmpty { "All checks ran and reported no gaps" }

/** Everything the status line sums up, for reading and copying. */
internal fun safetyNotCheckedDetails(
    states: List<SafetyCheckState>,
    isDiff: Boolean,
): String =
    states.joinToString("\n\n") { state ->
        val run = state.run
        val lines = mutableListOf(safetyRanText(state))
        state.progress.failure?.let { lines += it }
        if (state.scannersNotRun.isNotEmpty()) lines += "Failed or not run: ${state.scannersNotRun.joinToString()}"
        run?.coverage?.filterNot { it.complete }?.forEach { coverage ->
            val gaps =
                listOfNotNull(
                    coverage.missing.takeIf { it.isNotEmpty() }?.let { "${rowUnit(isDiff)} ${safetyRangesText(it)} not sent" },
                    coverage.partial.takeIf { it.isNotEmpty() }?.let { "${rowUnit(isDiff)} ${safetyRangesText(it)} partly sent" },
                )
            lines += "${coverage.path}: ${gaps.joinToString("; ")}"
        }
        run?.problems?.forEach { problem ->
            val rows = problem.rows?.let { ", ${rowUnit(isDiff)} ${safetyRangesText(listOf(it))}" }.orEmpty()
            lines += problem.path?.let { "$it$rows: ${problem.message}" } ?: problem.message
        }
        lines.joinToString("\n")
    } + "\n\nNo finding does not mean that the code is safe."

internal fun rowUnit(isDiff: Boolean) = if (isDiff) "patch rows" else "lines"

internal fun safetyRangesText(ranges: List<IntRange>): String =
    ranges.joinToString(", ") { if (it.first == it.last) "${it.first}" else "${it.first}–${it.last}" }

/** One line on whether a kind of check ran and what came of it. */
internal fun safetyRanText(state: SafetyCheckState): String {
    val label = safetySourcePlural(state.source)
    val run = state.run
    return when {
        state.progress.running -> "$label: running"
        run == null && state.progress.failure != null -> "$label: failed to run"
        run == null -> "$label: not run"
        else -> {
            val found = if (run.findings.isEmpty()) "nothing reported" else "${pluralCount(run.findings.size, "finding")} reported"
            safetyGapText(state)?.let { "$it; $found" } ?: "$label: ran, $found"
        }
    }
}

/** How a filter button reads when only some of [all] are chosen, such as "Severity: Critical, High". */
internal fun <T> safetyChoiceText(
    name: String,
    all: List<T>,
    chosen: Set<T>,
    label: (T) -> String,
): String =
    when {
        chosen.size == all.size -> name
        chosen.isEmpty() -> "$name: none"
        chosen.size > 2 -> "$name: ${chosen.size} of ${all.size}"
        else -> "$name: ${all.filter { it in chosen }.joinToString { label(it) }}"
    }

/** Which findings an export takes: the selected ones when there are several, else everything shown. */
internal fun safetyExportItems(
    shown: List<TriagedFinding>,
    selected: List<TriagedFinding>,
): List<TriagedFinding> = if (selected.size > 1) selected else shown

internal fun safetyExportScopeText(
    shown: Int,
    selected: Int,
): String =
    when {
        selected > 1 -> "Exports the $selected selected findings"
        shown == 0 -> "Nothing is shown; exports what was and was not checked"
        shown == 1 -> "Exports the finding shown"
        else -> "Exports the $shown findings shown"
    }

internal fun safetyExportContext(
    session: SafetySession,
    filter: SafetyFilter,
    items: List<TriagedFinding>,
    includeSecrets: Boolean,
): SafetyExportContext =
    SafetyExportContext(
        reviewName = session.reviewName,
        filter = filter,
        runs = SafetySource.entries.mapNotNull { session.runs[it] },
        notRun = scannersNotRun(session.scanners, session.scannerResults),
        isDiff = session.isDiff,
        totalFindings = session.findings.size,
        includeSecrets = includeSecrets,
        checkThreshold = session.checkThreshold.takeIf { SafetySource.CHECK in session.runs },
    )

/** What the details pane says about a finding, top to bottom. */
internal data class SafetyDetailsText(
    val title: String,
    val facts: String,
    val warnings: List<String>,
    val detail: String,
    val suggestion: String?,
    val dismissal: String?,
)

internal fun safetyDetailsText(item: TriagedFinding): SafetyDetailsText {
    val finding = item.finding
    val facts =
        listOfNotNull(
            finding.severity.label,
            safetySourceText(item),
            finding.score?.let { "score ${safetyScorePercent(it)}%" },
            finding.onChangedLine?.let { if (it) "on a changed line" else "not on a changed line" },
        ).joinToString(" · ")
    return SafetyDetailsText(
        title = finding.title.trim().ifEmpty { finding.rule },
        facts = "$facts\n${if (finding.source == SafetySource.CHECK) "Question" else "Rule"}: ${finding.rule}",
        warnings =
            listOfNotNull(
                "The cited lines were not sent to the model, so check this one with care.".takeIf {
                    finding.citedLinesSent ==
                        false
                },
            ),
        detail =
            finding.detail
                .trim()
                .takeIf { it != finding.title.trim() }
                .orEmpty(),
        suggestion = finding.suggestion?.trim()?.takeIf { it.isNotEmpty() },
        dismissal = item.dismissal?.let { dismissal -> "Dismissed" + dismissal.reason?.let { ": $it" }.orEmpty() },
    )
}

/** Rounded down, so that a score never seems to reach a threshold it is below. */
internal fun safetyScorePercent(score: Double): Int = (score * 100 + 1e-9).toInt()

/** The 1-based evidence rows that show [location]; empty when the evidence, such as a diff, does not include them. */
internal fun safetyEvidenceRows(
    evidence: SafetyEvidence,
    location: SafetyLocation,
): List<IntRange> {
    val lines = location.lines ?: return emptyList()
    if (!evidence.isPatch) {
        val range = maxOf(lines.first, 1)..minOf(lines.last, evidence.rows.size)
        return if (range.isEmpty() || location.side == LineSide.BEFORE) emptyList() else listOf(range)
    }
    val rows =
        (1..evidence.rows.size).filter { row ->
            evidence.location(row..row)?.let { it.side == location.side && checkNotNull(it.lines).first in lines } == true
        }
    return rows.toRanges()
}

/** The file line each evidence row shows, by row index; 0 for a header of a patch. */
internal fun safetyRowLines(evidence: SafetyEvidence): IntArray =
    IntArray(evidence.rows.size) { index ->
        if (evidence.isPatch) evidence.location(index + 1..index + 1)?.lines?.first ?: 0 else index + 1
    }

private fun List<Int>.toRanges(): List<IntRange> {
    val ranges = mutableListOf<IntRange>()
    for (row in this) {
        val last = ranges.lastOrNull()
        if (last != null && last.last + 1 == row) ranges[ranges.lastIndex] = last.first..row else ranges += row..row
    }
    return ranges
}

/** The severities a quick choice in the severity menu stands for. */
internal val SAFETY_SEVERITY_FLOORS: List<SafetySeverity> = listOf(SafetySeverity.HIGH, SafetySeverity.MEDIUM)

/** What the empty list says instead of looking like a clean result. */
internal fun safetyEmptyTitle(
    states: List<SafetyCheckState>,
    total: Int,
    filtered: Boolean,
): String =
    when {
        total > 0 -> if (filtered) "No finding matches the filters" else "No open findings"
        states.any { it.progress.running } -> "No findings so far"
        states.all { it.run == null } -> "Nothing has been checked yet"
        else -> "The checks that ran reported nothing"
    }

internal fun safetyEmptyText(
    states: List<SafetyCheckState>,
    scannersEnabled: Boolean,
    checksUnavailable: String?,
): String =
    states.joinToString("\n") { state ->
        val hint =
            when {
                state.run != null || state.progress.running -> null
                state.source == SafetySource.SCANNER && !scannersEnabled -> "no scanner is turned on"
                state.source == SafetySource.CHECK -> checksUnavailable
                else -> null
            }
        safetyRanText(state) + hint?.let { " ($it)" }.orEmpty()
    } + "\n\nNo finding does not mean that the code is safe."
