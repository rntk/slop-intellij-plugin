package dev.insight.review.ui

import dev.insight.agent.mergeRanges
import dev.insight.model.PatchSource
import dev.insight.model.ReviewSource
import dev.insight.model.sourceLineCount
import dev.insight.review.safety.CachedSafetyFile
import dev.insight.review.safety.SafetyCoverage
import dev.insight.review.safety.SafetyFinding
import dev.insight.review.safety.SafetyProblem
import dev.insight.review.safety.SafetyRun
import dev.insight.review.safety.SafetyScore
import dev.insight.review.safety.SafetySource
import dev.insight.review.safety.keepsEarlier
import dev.insight.review.safety.llm.SafetyContextRead
import dev.insight.review.safety.mergeFindings
import dev.insight.review.safety.problemsByFile
import dev.insight.review.safety.problemsOfKept
import dev.insight.review.safety.with

/** What one kind of check found in the version of a file with [fingerprint]. */
internal class SafetyFileResult(
    val fingerprint: String,
    val findings: List<SafetyFinding> = emptyList(),
    val scores: List<SafetyScore> = emptyList(),
    /** Null when unknown, as during a run of checks. */
    val coverage: SafetyCoverage? = null,
    val problems: List<SafetyProblem> = emptyList(),
) {
    /** The run ended before it got to the file, so this says nothing about it. */
    val untouched: Boolean
        get() =
            findings.isEmpty() &&
                scores.isEmpty() &&
                problems.isEmpty() &&
                (coverage == null || !coverage.complete && !coverage.anySent)
}

/**
 * The results of the LLM scan or the checks by file, so that those of unchanged files outlive a change of the review and a
 * run over a part of it. [run] is what the pages see: it lists every file of the review, also those without a result.
 */
internal class SafetyResults(
    val source: SafetySource,
    val files: Map<String, SafetyFileResult> = emptyMap(),
    /** Problems of the last run that name no file. */
    val general: List<SafetyProblem> = emptyList(),
    val cancelled: Boolean = false,
    val focus: String = "",
    /** What the results depend on besides the files; those of different configurations are never mixed. */
    val configuration: String = "",
    val questions: List<String> = emptyList(),
    val reads: List<SafetyContextRead> = emptyList(),
    /** Read from the cache rather than found by a run of this session. */
    val restored: Boolean = false,
) {
    /** Without the results of files that changed or left the review. */
    fun retainedIn(review: List<ReviewSource>): SafetyResults {
        val current = review.associate { it.path to it.fingerprint }
        val kept = files.filter { (path, result) -> current[path] == result.fingerprint }
        if (kept.size == files.size) return this
        return copy(files = kept, reads = reads.filter { it.path !in files || it.path in kept })
    }

    /** With [found] for files that have no result yet. */
    fun withRestored(found: Map<String, SafetyFileResult>): SafetyResults = copy(files = found + files)

    /** With a [problem] that names no file. */
    fun withProblem(problem: SafetyProblem): SafetyResults = copy(general = general + problem)

    fun covers(review: List<ReviewSource>): Boolean = review.all { it.path in files }

    private fun copy(
        files: Map<String, SafetyFileResult> = this.files,
        reads: List<SafetyContextRead> = this.reads,
        general: List<SafetyProblem> = this.general,
    ) = SafetyResults(source, files, general, cancelled, focus, configuration, questions, reads, restored)

    fun run(review: List<ReviewSource>): SafetyRun {
        val coverage = mutableListOf<SafetyCoverage>()
        val problems = general.toMutableList()
        val missing = review.count { it.path !in files }
        if (restored && missing > 0) {
            problems +=
                SafetyProblem(
                    "Restored from an earlier scan, which has ${review.size - missing} of ${review.size} files. " +
                        "The other files were not scanned with this focus and model.",
                )
        }
        for (file in review) {
            val result = files[file.path]
            when {
                result?.coverage != null -> coverage += result.coverage
                result == null || result.problems.isEmpty() -> {
                    val rows = rowCount(file)
                    // The text is not read here, so blank rows are listed too.
                    if (rows > 0) {
                        coverage += SafetyCoverage(file.path, rows, emptyList(), missing = listOf(1..rows))
                    } else {
                        problems += SafetyProblem("Not checked yet", file.path)
                    }
                }
            }
            problems += result?.problems.orEmpty()
        }
        val shown = review.mapNotNull { files[it.path] }
        // A problem of a whole request is kept with each of its files.
        val distinct = problems.distinct()
        return SafetyRun(source, shown.flatMap { it.findings }, shown.flatMap { it.scores }, coverage, distinct, cancelled)
    }

    private fun rowCount(file: ReviewSource): Int = if (file is PatchSource) sourceLineCount(file.patch) else file.lineCount
}

/** What [run] says about each of the [scanned] files. */
internal fun safetyFileResults(
    run: SafetyRun,
    scanned: List<ReviewSource>,
): Map<String, SafetyFileResult> {
    val findings = run.findings.groupBy { it.location.path }
    val scores = run.scores.groupBy { it.path }
    val coverage = run.coverage.associateBy { it.path }
    val problems = problemsByFile(run.problems)
    return scanned.associate { file ->
        file.path to
            SafetyFileResult(
                file.fingerprint,
                findings[file.path].orEmpty(),
                scores[file.path].orEmpty(),
                coverage[file.path],
                problems[file.path].orEmpty(),
            )
    }
}

/**
 * [run] over the [scanned] files on top of [base], the earlier results it may be combined with. A file of which the run was
 * not sent every row sent before, since it was stopped or failed, keeps its earlier result, says so, and adds what the run
 * found and was sent.
 */
internal fun mergeSafetyRun(
    base: SafetyResults?,
    run: SafetyRun,
    scanned: List<ReviewSource>,
    focus: String = "",
    configuration: String = "",
    questions: List<String> = emptyList(),
    reads: List<SafetyContextRead> = emptyList(),
): SafetyResults {
    val files = LinkedHashMap(base?.files.orEmpty())
    var usesBase = base != null && base.files.keys.any { path -> scanned.none { it.path == path } }
    for ((path, new) in safetyFileResults(run, scanned)) {
        val old = files[path]?.takeIf { it.fingerprint == new.fingerprint }
        if (old != null && keepsEarlier(old.coverage, new.coverage)) {
            usesBase = true
            files[path] =
                SafetyFileResult(
                    old.fingerprint,
                    mergeFindings(old.findings + new.findings),
                    mergeScores(old.scores + new.scores),
                    old.coverage?.with(new.coverage),
                    problemsOfKept(path, old.problems, new.problems, new.coverage),
                )
        } else if (new.untouched) {
            files -= path
        } else {
            files[path] = new
        }
    }
    val paths = scanned.mapTo(hashSetOf<String?>()) { it.path }
    return SafetyResults(
        run.source,
        files,
        run.problems.filter { it.path !in paths && it.requestFiles.isEmpty() },
        run.cancelled,
        focus,
        configuration,
        questions,
        if (usesBase) mergeReads(base?.reads.orEmpty() + reads) else reads,
    )
}

/** One score for each question and block: the highest, so that no finding goes. */
private fun mergeScores(scores: List<SafetyScore>): List<SafetyScore> =
    scores.groupBy { it.question to it.rows }.values.map { same -> same.maxBy { it.score } }

private fun mergeReads(reads: List<SafetyContextRead>): List<SafetyContextRead> =
    reads
        .groupBy { it.path to it.kind }
        .map { (key, same) ->
            val lines = mergeRanges(same.flatMap { it.lines })
            SafetyContextRead(key.first, key.second, lines, mergeRanges(same.flatMap { it.partial }))
        }.sortedWith(compareBy({ it.path }, { it.kind }))

internal fun CachedSafetyFile.toFileResult(file: ReviewSource): SafetyFileResult =
    SafetyFileResult(file.fingerprint, findings, emptyList(), coverage, problems)
