package dev.insight.review.ui

import dev.insight.review.constructs.normalizeRankQuestion
import dev.insight.review.safety.SafetyRun
import dev.insight.review.safety.SafetyScore

/** The scores of one run by question. Blocks are sorted only for the question a reader looks at, and once. */
internal class CheckResults(
    scores: List<SafetyScore>,
) {
    val all: List<Double> = scores.map { it.score }
    private val byQuestion: Map<String, List<SafetyScore>> = scores.groupBy { it.question }
    private val sorted = HashMap<String, List<SafetyScore>>()

    fun scores(question: String): List<SafetyScore> = byQuestion[question].orEmpty()

    /** Most probable first; equal scores by place, so that rows do not jump while results arrive. */
    fun blocks(question: String): List<SafetyScore> =
        sorted.getOrPut(question) {
            scores(question).sortedWith(compareByDescending<SafetyScore> { it.score }.thenBy { it.path }.thenBy { it.rows.first })
        }

    /** The same comparison as the one that turns scores into findings. */
    fun atLeast(
        question: String,
        threshold: Double,
    ): Int = scores(question).count { it.score >= threshold }
}

/** Rounded down, so that a block below the threshold never reads as having reached it. */
internal fun scorePercent(score: Double): Int = (score * 100 + 1e-9).toInt()

internal fun rowsText(rows: IntRange): String = if (rows.first == rows.last) "${rows.first}" else "${rows.first}-${rows.last}"

/** Whether the typed questions are not the ones [shown] results belong to; order, spacing and repeats do not matter. */
internal fun questionsDiffer(
    typed: List<String>,
    shown: List<String>,
): Boolean {
    if (shown.isEmpty()) return false

    fun normalized(questions: List<String>) = questions.map(::normalizeRankQuestion).filter { it.isNotEmpty() }.toSet()
    return normalized(typed) != normalized(shown)
}

/** What a run did not ask: one line, and one line per problem and file for those who want to know. */
internal data class NotAsked(
    val summary: String,
    val details: List<String>,
)

/** Null when every row was sent and nothing went wrong. */
internal fun notAsked(run: SafetyRun): NotAsked? {
    val failedBlocks = run.problems.count { it.path != null && it.rows != null }
    val covered = run.coverage.mapTo(HashSet<String?>()) { it.path }
    val (askedFiles, skipped) =
        run.problems
            .filter { it.path != null && it.rows == null }
            .mapTo(HashSet()) { it.path }
            .partition { it in covered }
    val skippedFiles = skipped.size
    val others = run.problems.filter { it.path == null }
    val missing = run.coverage.sumOf { file -> file.missing.sumOf { it.count() } }
    val partial = run.coverage.sumOf { file -> file.partial.sumOf { it.count() } }
    val parts =
        listOfNotNull(
            "the run was stopped".takeIf { run.cancelled },
            counted(failedBlocks, "failed block").takeIf { failedBlocks > 0 },
            counted(skippedFiles, "skipped file").takeIf { skippedFiles > 0 },
            "${counted(askedFiles.size, "file")} with a problem".takeIf { askedFiles.isNotEmpty() },
            "${counted(missing, "row")} not sent".takeIf { missing > 0 },
            "${counted(partial, "row")} only partly asked".takeIf { partial > 0 },
        ) + others.map { it.message }.distinct().take(2)
    if (parts.isEmpty()) return null
    val details =
        run.problems.map { problem ->
            val place = problem.path?.let { path -> path + problem.rows?.let { ":${rowsText(it)}" }.orEmpty() }
            listOfNotNull(place, problem.message).joinToString(": ")
        } +
            run.coverage.filterNot { it.complete }.map { file ->
                val missed = file.missing.takeIf { it.isNotEmpty() }?.let { "not sent: rows ${it.joinToString(transform = ::rowsText)}" }
                val cut = file.partial.takeIf { it.isNotEmpty() }?.let { "partly asked: rows ${it.joinToString(transform = ::rowsText)}" }
                "${file.path}: ${listOfNotNull(missed, cut).joinToString("; ")}"
            }
    return NotAsked("Not everything was asked: ${parts.joinToString(", ")}.", details)
}
