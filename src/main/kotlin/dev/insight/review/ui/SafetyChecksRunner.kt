package dev.insight.review.ui

import dev.insight.core.describeFailure
import dev.insight.model.ReviewSource
import dev.insight.review.CONFIRM_REQUESTS
import dev.insight.review.constructs.normalizeRankQuestion
import dev.insight.review.safety.SafetyEvidence
import dev.insight.review.safety.SafetyFinding
import dev.insight.review.safety.SafetyProblem
import dev.insight.review.safety.SafetyRun
import dev.insight.review.safety.SafetyScore
import dev.insight.review.safety.SafetySource
import dev.insight.review.safety.checks.SafetyCheckPrompts
import dev.insight.review.safety.checks.SafetyChecks
import dev.insight.review.safety.checks.SafetyScoreCache
import dev.insight.review.safety.checks.safetyCheckFindings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext

/** The yes/no checks of one review: runs, scores and the answers known from earlier runs. EDT only. */
internal class SafetyChecksRunner(
    private val host: SafetyRunnerHost,
) {
    private val ports = host.ports
    private val job = SafetyRunJob(host.scope, ports.withProgress, host.changed)
    private var results: SafetyResults? = null

    /** The server, model and prompts [results] came from. */
    private var resultsBasis = ""
    private var stale = false
    private var active: Active? = null

    /** Answers of the Decisions server and model named by [answersIdentity]. */
    private var answers = SafetyScoreCache()
    private var answersIdentity: String? = null

    val progress: SafetyProgress get() = job.progress.copy(stale = stale)

    /** One run; [add] and [ended] are called off the EDT. */
    private class Active(
        val base: SafetyResults?,
        val scanned: List<ReviewSource>,
        val questions: List<String>,
        val basis: String,
    ) {
        private val scores = mutableListOf<SafetyScore>()
        private var run: SafetyRun? = null
        var interrupted = false

        @Synchronized
        fun add(new: List<SafetyScore>) {
            scores += new
        }

        @Synchronized
        fun ended(run: SafetyRun) {
            this.run = run
        }

        /**
         * The run on top of its base; null while there is nothing. Until it ends its coverage is unknown, so files that had
         * no result before are listed as missing whatever scores they have. Also null when the run ended without any answer
         * while results of other questions or another server are [shown], which it then does not replace.
         */
        fun results(shown: SafetyResults?): SafetyResults? {
            val (ended, found) = synchronized(this) { run to scores.toList() }
            if (ended != null && base == null && ended.scores.isEmpty() && shown?.files?.isNotEmpty() == true) return null
            if (ended != null) return mergeSafetyRun(base, ended, scanned, questions = questions)
            if (found.isEmpty()) return null
            return mergeSafetyRun(base, SafetyRun(SafetySource.CHECK, scores = found), scanned, questions = questions)
        }
    }

    fun capture(): () -> SafetyResults? {
        val shown = results
        val running = active ?: return { shown }
        val review = host.files()
        return { running.results(shown)?.retainedIn(review) ?: shown }
    }

    fun start(questions: List<String>) {
        if (job.running) return
        val asked = normalized(questions)
        val files = host.files()
        if (asked.isEmpty()) return job.refuse("Enter at least one question.")
        if (files.isEmpty()) return job.refuse("There are no files to check.")
        val answers = currentAnswers()
        val prompts = ports.prompts()
        val limits = ports.decisionLimits()
        val basis = "$answersIdentity\n${prompts.fingerprint(SafetyCheckPrompts.PIPELINE)}"
        val base = results?.takeIf { it.questions.toSet() == asked.toSet() && resultsBasis == basis }
        val run = Active(base, files, asked, basis)
        active = run
        job.start(
            "Running safety checks",
            "files",
            work = { onStep ->
                withContext(host.background) {
                    onStep(0, files.size)
                    val decide = ports.decisions() ?: return@withContext setupText(ports.decisionsProblem())
                    val checks = SafetyChecks(decide, prompts, answers, limits.requestTokens, limits.questionTokens)
                    val requests = checks.estimate(files, asked).requests
                    if (requests > CONFIRM_REQUESTS && !ports.mode.confirmLargeRun(requests, "safety check answers")) {
                        return@withContext SAFETY_NOT_STARTED
                    }
                    val result =
                        checks.run(files, asked) { step ->
                            run.add(step.scores)
                            onStep(step.filesDone, step.files)
                        }
                    // Nothing may suspend before this: a cancelled run returns its partial result only here.
                    run.ended(result)
                    val general = result.problems.firstOrNull { it.path == null }?.message
                    when {
                        result.cancelled -> SAFETY_STOPPED
                        general != null -> general
                        result.scores.isEmpty() ->
                            listOfNotNull("No question was answered.", result.problems.firstOrNull()?.message).joinToString(" ")
                        else -> null
                    }
                }
            },
            finish = { finish(run) },
        )
    }

    private suspend fun finish(run: Active) {
        val shown = results
        val found = withContext(host.background) { run.results(shown) }?.retainedIn(host.files())
        if (found != null) {
            results = found
            resultsBasis = run.basis
            if (!run.interrupted) stale = false
        }
        active = null
        host.publish()
    }

    fun stop() = job.stop()

    fun reviewChanged() {
        if (results != null || active != null) stale = true
        results = results?.retainedIn(host.files())
        active?.interrupted = true
        job.stop(SAFETY_REVIEW_CHANGED)
    }

    suspend fun estimate(questions: List<String>): SafetyEstimate {
        val asked = normalized(questions)
        val files = host.files()
        if (asked.isEmpty()) return SafetyEstimate(0, files.size)
        val answers = currentAnswers()
        val prompts = ports.prompts()
        val limits = ports.decisionLimits()
        return withContext(host.background) {
            val checks =
                SafetyChecks({ error("An estimate asks nothing") }, prompts, answers, limits.requestTokens, limits.questionTokens)
            checks.estimate(files, asked).let { SafetyEstimate(it.requests, files.size - it.unreadable) }
        }
    }

    /** A new cache for another server or model, rather than a cleared one: a run that is ending may still add to the old. */
    private fun currentAnswers(): SafetyScoreCache {
        val identity = ports.decisionsIdentity()
        if (identity != answersIdentity) {
            answers = SafetyScoreCache()
            answersIdentity = identity
        }
        return answers
    }

    private fun normalized(questions: List<String>) = questions.map(::normalizeRankQuestion).filter { it.isNotEmpty() }.distinct()

    companion object {
        fun setupText(problem: String?): String =
            "Set up the Decisions API in Settings | Tools | Insight Chat to run checks." + problem?.let { " $it" }.orEmpty()
    }
}

/**
 * The findings of the scores at or above a threshold. Those already made are kept, so moving the threshold reads only files
 * that had none above it. Not thread safe; call it off the EDT, since it reads the files.
 */
internal class SafetyCheckFindings {
    private val byFile = HashMap<String, FileFindings>()

    private class FileFindings(
        val fingerprint: String,
    ) {
        val findings = HashMap<SafetyScore, SafetyFinding>()

        /** Questions about the same rows share one text. */
        val excerpts = HashMap<String, String>()
    }

    /** The findings, and a problem for each file whose text could not be read to place them. */
    fun of(
        scores: List<SafetyScore>,
        review: List<ReviewSource>,
        threshold: Double,
    ): Pair<List<SafetyFinding>, List<SafetyProblem>> {
        val files = review.associateBy { it.path }
        byFile.entries.removeIf { (path, made) -> files[path]?.fingerprint != made.fingerprint }
        val problems = mutableListOf<SafetyProblem>()
        val found = mutableListOf<SafetyFinding>()
        for ((path, above) in scores.filter { it.score >= threshold }.groupBy { it.path }) {
            val file = files[path] ?: continue
            val made = byFile.getOrPut(path) { FileFindings(file.fingerprint) }
            val missing = above.filter { it !in made.findings }
            if (missing.isNotEmpty()) {
                val evidence =
                    try {
                        checkNotNull(SafetyEvidence.of(file)) { "the file has no text" }
                    } catch (e: IllegalStateException) {
                        if (e is CancellationException) throw e
                        val count = missing.size
                        val what = if (count == 1) "1 finding is" else "$count findings are"
                        problems += SafetyProblem("$what not listed: ${describeFailure(e)}", path)
                        null
                    }
                if (evidence != null) {
                    for (score in missing) {
                        val finding = safetyCheckFindings(listOf(score), listOf(evidence), threshold).single()
                        made.findings[score] = finding.copy(excerpt = made.excerpts.getOrPut(finding.excerpt) { finding.excerpt })
                    }
                }
            }
            found += above.mapNotNull(made.findings::get)
        }
        return found.sortedByDescending { it.score } to problems
    }
}
