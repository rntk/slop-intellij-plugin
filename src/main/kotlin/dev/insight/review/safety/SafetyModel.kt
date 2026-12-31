package dev.insight.review.safety

import dev.insight.model.reviewFingerprint
import dev.insight.review.LineSide
import java.util.BitSet

/** Which kind of check reported a finding. */
enum class SafetySource(
    val label: String,
) {
    SCANNER("Scanner"),
    LLM("LLM scan"),
    CHECK("Check"),
}

/** Most severe first. */
enum class SafetySeverity(
    val label: String,
) {
    CRITICAL("Critical"),
    HIGH("High"),
    MEDIUM("Medium"),
    LOW("Low"),
    INFO("Info"),

    /** The tool gave no severity; a yes/no check never has one. */
    UNRATED("Unrated"),
}

private const val MAX_HIGHLIGHT_LINES = 4_000

/**
 * Where a finding is. [lines] are 1-based lines of the [side] of the file; null when only the file is known.
 * A code review has only the after side.
 */
data class SafetyLocation(
    val path: String,
    val lines: IntRange?,
    val side: LineSide = LineSide.AFTER,
) {
    /** Bound per-line allocations on the UI thread while keeping the full range for labels and exports. */
    internal fun highlightLines(): List<Int>? = lines?.asSequence()?.take(MAX_HIGHLIGHT_LINES)?.toList()

    /** `path`, `path:line` or `path:first-last`, with a note for a removed line. */
    val label: String get() {
        val suffix = lines?.let { if (it.first == it.last) ":${it.first}" else ":${it.first}-${it.last}" }.orEmpty()
        return path + suffix + if (side == LineSide.BEFORE) " (removed)" else ""
    }
}

/** One reported problem. It is a lead for a human or an agent to check, not a proven defect. */
data class SafetyFinding(
    val source: SafetySource,
    /** The scanner's name, the model, or the preset; shown beside [source]. */
    val origin: String,
    /** The scanner's rule id, the LLM's category, or the question. Stable between runs, unlike [title]. */
    val rule: String,
    val title: String,
    val detail: String,
    val severity: SafetySeverity,
    val location: SafetyLocation,
    /** The source text at [location] when it was reported. */
    val excerpt: String = "",
    /** A decision's probability of yes, 0..1. */
    val score: Double? = null,
    val suggestion: String? = null,
    /** Whether [location] touches a line the diff added or removed; null in a code review. */
    val onChangedLine: Boolean? = null,
    /** Whether the cited lines were in a request the model accepted; null when that does not apply. */
    val citedLinesSent: Boolean? = null,
)

/** A finding with the [key] its triage is saved under. */
data class KeyedFinding(
    val key: String,
    val finding: SafetyFinding,
)

/**
 * Gives every finding a key that survives line shifts, reworded titles and changed scores: it depends on who reported it,
 * the file and the cited text, never on line numbers. Findings of one file that are equal in all of these are told apart by
 * their order in it, and by title and detail when they are on the same lines. Their keys also hold how many there are: when
 * one comes or goes, no dismissal can pass from one to another, and the whole group is open again. A scanner's finding
 * without cited text is known by its title and detail instead, since nothing else tells it from another of its rule.
 */
fun keyFindings(findings: List<SafetyFinding>): List<KeyedFinding> {
    val keys = arrayOfNulls<String>(findings.size)
    findings.indices
        .groupBy { index ->
            val finding = findings[index]
            val scanner = finding.source == SafetySource.SCANNER
            val cited = finding.excerpt.replace(WHITESPACE, " ").trim()
            reviewFingerprint(
                "safety-1",
                finding.source.name,
                if (scanner) finding.origin else "",
                finding.rule,
                finding.location.path,
                finding.location.side.name,
                if (scanner && cited.isEmpty()) reviewFingerprint(finding.title, finding.detail) else cited,
            )
        }.forEach { (base, indices) ->
            if (indices.size == 1) {
                keys[indices.single()] = base
                return@forEach
            }
            val sameLines = indices.groupingBy { findings[it].location.lines }.eachCount()
            indices
                .sortedWith(
                    compareBy(
                        { findings[it].location.lines?.first ?: 0 },
                        { findings[it].location.lines?.last ?: 0 },
                        { findings[it].title },
                        { findings[it].detail },
                    ),
                ).forEachIndexed { ordinal, index ->
                    val finding = findings[index]
                    val text =
                        if (sameLines.getValue(finding.location.lines) == 1) "" else ":" + reviewFingerprint(finding.title, finding.detail)
                    keys[index] = "$base:${indices.size}:$ordinal$text"
                }
        }
    return findings.mapIndexed { index, finding -> KeyedFinding(checkNotNull(keys[index]), finding) }
}

/** Equal findings once; the cited rows count as sent when they were for any of them. */
internal fun mergeFindings(findings: List<SafetyFinding>): List<SafetyFinding> =
    findings
        .groupBy { it.copy(citedLinesSent = null) }
        .values
        .map { same -> same.find { it.citedLinesSent == true } ?: same.first() }

private val WHITESPACE = Regex("\\s+")

/**
 * What a model was given of one file. Rows are 1-based rows of the file's evidence: lines of the source in a code review,
 * rows of the unified patch in a diff review. Being sent does not mean the model paid attention to a row.
 */
data class SafetyCoverage(
    val path: String,
    val totalRows: Int,
    /** Rows sent complete in a request the model accepted. */
    val sent: List<IntRange>,
    /** Rows only partly sent, for example a long line that was cut. */
    val partial: List<IntRange> = emptyList(),
    /** Rows not sent at all; blank rows are never listed. */
    val missing: List<IntRange> = emptyList(),
) {
    val complete: Boolean get() = partial.isEmpty() && missing.isEmpty()

    /** Whether a model got any row, complete or cut. */
    val anySent: Boolean get() = sent.isNotEmpty() || partial.isNotEmpty()
}

/**
 * Whether a rescan that was given [new] of a file missed rows the [earlier] one was given, or got only a part of them. The
 * earlier results then stay.
 */
internal fun keepsEarlier(
    earlier: SafetyCoverage?,
    new: SafetyCoverage?,
): Boolean {
    if (earlier == null || new?.complete == true) return false
    val sent = rowSet(new?.sent.orEmpty())
    val any = rowSet(new?.sent.orEmpty() + new?.partial.orEmpty())
    return !rowSet(earlier.sent).apply { andNot(sent) }.isEmpty || !rowSet(earlier.partial).apply { andNot(any) }.isEmpty
}

/** What two scans of the same text were given together. */
internal fun SafetyCoverage.with(other: SafetyCoverage?): SafetyCoverage {
    if (other == null) return this
    val sent = rowSet(sent + other.sent)
    val partial = rowSet(partial + other.partial).apply { andNot(sent) }
    val missing =
        rowSet(missing).apply {
            and(rowSet(other.missing))
            andNot(sent)
            andNot(partial)
        }
    return copy(sent = sent.ranges(), partial = partial.ranges(), missing = missing.ranges())
}

private fun rowSet(ranges: List<IntRange>) = BitSet().apply { ranges.forEach { set(it.first, it.last + 1) } }

/** The set bits from 1 on. */
internal fun BitSet.ranges(): List<IntRange> =
    buildList {
        var start = nextSetBit(1)
        while (start >= 0) {
            val end = nextClearBit(start)
            add(start until end)
            start = nextSetBit(end)
        }
    }

/**
 * The problems of a file whose [earlier] results stay after a rescan that had the [new] ones and was given [covered], with
 * a note that says so. Earlier problems about rows the rescan was sent are over.
 */
internal fun problemsOfKept(
    path: String,
    earlier: List<SafetyProblem>,
    new: List<SafetyProblem>,
    covered: SafetyCoverage?,
): List<SafetyProblem> {
    val sent = rowSet(covered?.sent.orEmpty())
    val open = earlier.filterNot { problem -> problem.rows?.let { sent.nextClearBit(it.first) > it.last } == true }
    val note = SafetyProblem("Earlier results are shown, because the last run did not finish this file.", path)
    return (open + note + new).distinct()
}

/** Something that was not checked, and why: a skipped file, a failed request, or a tool that could not run. */
data class SafetyProblem(
    val message: String,
    val path: String? = null,
    val rows: IntRange? = null,
    /**
     * The files of the request that led to a problem without a [path], such as a finding that names no reviewed file. It is
     * kept with their results until all of them are scanned again, but says nothing about how much of them was sent.
     */
    val requestFiles: List<String> = emptyList(),
)

/** The problems to keep with each file. */
internal fun problemsByFile(problems: List<SafetyProblem>): Map<String, List<SafetyProblem>> =
    problems
        .flatMap { problem -> (problem.path?.let(::listOf) ?: problem.requestFiles).map { it to problem } }
        .groupBy({ it.first }, { it.second })

/** The answer of one yes/no question about [rows] of a file's evidence. */
data class SafetyScore(
    val question: String,
    val path: String,
    val rows: IntRange,
    val score: Double,
)

/** What one run found. A cancelled or failed run keeps what it has; [problems] and [coverage] say what is missing. */
data class SafetyRun(
    val source: SafetySource,
    val findings: List<SafetyFinding> = emptyList(),
    val scores: List<SafetyScore> = emptyList(),
    val coverage: List<SafetyCoverage> = emptyList(),
    val problems: List<SafetyProblem> = emptyList(),
    val cancelled: Boolean = false,
)
