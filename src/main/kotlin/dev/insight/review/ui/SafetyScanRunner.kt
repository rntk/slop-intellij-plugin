package dev.insight.review.ui

import dev.insight.llm.CompletionFn
import dev.insight.model.ReviewSource
import dev.insight.model.reviewFingerprint
import dev.insight.prompts.Prompts
import dev.insight.review.CONFIRM_REQUESTS
import dev.insight.review.safety.SafetyProblem
import dev.insight.review.safety.SafetyRun
import dev.insight.review.safety.SafetySource
import dev.insight.review.safety.llm.SafetyScan
import dev.insight.review.safety.llm.SafetyScanLimits
import dev.insight.review.safety.llm.SafetyScanPrompts
import dev.insight.review.safety.llm.SafetyScanResult
import dev.insight.review.safety.llm.estimateSafetyScanRequests
import dev.insight.review.safety.llm.safetyRetryNote
import dev.insight.review.safety.llm.safetyScanMessages
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal const val SAFETY_NOT_STARTED = "The run was not started."
internal const val SAFETY_REVIEW_CHANGED = "Stopped because the review changed."
private const val EARLIER_SETTINGS = "These results are of a scan with earlier model, prompt or limit settings."

private val SafetyRun.anySent: Boolean get() = coverage.any { it.anySent }

/**
 * What every kind of check of a [SafetySessionImpl] does. EDT only; [files] is the review as it is now, [publish] shows the
 * current results at once, and [changed] soon.
 */
internal class SafetyRunnerHost(
    val scope: CoroutineScope,
    val ports: SafetyPorts,
    val background: CoroutineDispatcher,
    val isDiff: Boolean,
    val files: () -> List<ReviewSource>,
    val changed: () -> Unit,
    val publish: suspend () -> Unit,
)

/** The LLM scan of one review: runs, results and their cache. EDT only. */
internal class SafetyScanRunner(
    private val host: SafetyRunnerHost,
) {
    private val ports = host.ports
    private val job = SafetyRunJob(host.scope, ports.withProgress, host.changed)
    private var results: SafetyResults? = null
    private var stale = false
    private var active: Active? = null
    private var restoreWanted = true

    val progress: SafetyProgress get() = job.progress.copy(stale = stale)

    /** One run; [latest] is written off the EDT. */
    private class Active(
        val base: SafetyResults?,
        val scanned: List<ReviewSource>,
        val focus: String,
        val configuration: String,
    ) {
        @Volatile
        var latest: SafetyScanResult? = null

        /** Set on the EDT when a file changed, so that the end of the run does not clear the stale mark. */
        var interrupted = false

        /** [shown] with what the run has so far; a run that got nowhere does not replace results it cannot be mixed with. */
        fun over(shown: SafetyResults?): SafetyResults? {
            val found = latest ?: return shown
            if (base == null && shown?.files?.isNotEmpty() == true && !found.run.anySent) return shown
            return mergeSafetyRun(base, found.run, scanned, focus, configuration, reads = found.contextReads)
        }
    }

    /** What to show, computed by the returned function off the EDT; its input does not change. */
    fun capture(): () -> SafetyResults? {
        val shown = results
        val running = active
        if (shown == null && running == null) return { null }
        val review = host.files()
        val configurationNow = configurationNow()
        return {
            val current = if (running == null) shown else running.over(shown)?.retainedIn(review)
            if (current == null || current.configuration == configurationNow(current.focus)) {
                current
            } else {
                current.withProblem(SafetyProblem(EARLIER_SETTINGS))
            }
        }
    }

    fun start(
        focus: String,
        paths: Set<String>?,
    ) {
        if (job.running) return
        val review = host.files()
        val scanned = if (paths == null) review else review.filter { it.path in paths }
        if (scanned.isEmpty()) return job.refuse("There are no files to scan.")
        val wanted = focus.trim()
        val model = ports.model()
        val limits = ports.scanLimits()
        val prompts = ports.prompts()
        val tools = ports.mode.tools()
        val configuration = configuration(model, prompts, limits, wanted)
        // Results of another focus answer another question, and another model finds other things, so they are not mixed.
        val run = Active(results?.takeIf { it.configuration == configuration }, scanned, wanted, configuration)
        active = run
        job.start(
            "Scanning for safety problems",
            "requests",
            work = { onStep ->
                withContext(host.background) {
                    val requests = estimateSafetyScanRequests(scanned, limits)
                    onStep(0, requests)
                    if (requests > CONFIRM_REQUESTS && !ports.mode.confirmLargeRun(requests, "safety findings")) {
                        return@withContext SAFETY_NOT_STARTED
                    }
                    val complete: CompletionFn =
                        try {
                            model.completion()
                        } catch (e: RuntimeException) {
                            if (e is CancellationException || (e !is IllegalStateException && e !is IllegalArgumentException)) throw e
                            return@withContext "Set up a model in Settings | Tools | Insight Chat: ${e.message}"
                        }
                    var done = 0
                    var total = requests
                    val saved = hashSetOf<String>()
                    val result =
                        SafetyScan(complete, tools, prompts, model.label, limits).run(scanned, wanted.ifEmpty { null }) { step ->
                            run.latest = step.result
                            done = step.doneRequests
                            total = step.totalRequests
                            onStep(done, total)
                            saveFinished(run, step.result.run, saved)
                        }
                    // Nothing may suspend before this: a cancelled run returns its partial result only here.
                    run.latest = result
                    when {
                        result.run.cancelled -> SAFETY_STOPPED
                        done < total -> endedEarly(result.run)
                        !result.run.anySent ->
                            listOfNotNull(
                                "No file was scanned.",
                                result.run.problems
                                    .firstOrNull()
                                    ?.message,
                            ).joinToString(" ")
                        else -> null
                    }
                }
            },
            finish = { finish(run, partial = paths != null) },
        )
    }

    /** The run gives its reason as a problem without a path, but so does a finding that names no reviewed file. */
    private fun endedEarly(run: SafetyRun): String =
        run.problems.lastOrNull { it.path == null && it.requestFiles.isEmpty() }?.message
            ?: "The scan ended before it finished."

    /** Keeps the files that are done if the review is closed during a long run. */
    private suspend fun saveFinished(
        run: Active,
        found: SafetyRun,
        saved: MutableSet<String>,
    ) {
        val cache = ports.cache ?: return
        val finished = found.coverage.filter { it.complete && it.path !in saved }.mapTo(hashSetOf()) { it.path }
        if (finished.isEmpty()) return
        cache.save(run.scanned.filter { it.path in finished }, run.configuration, run.focus, found)
        saved += finished
    }

    private suspend fun finish(
        run: Active,
        partial: Boolean,
    ) {
        val review = host.files()
        val found = run.latest
        val shown = results
        val merged = withContext(host.background) { run.over(shown) }?.retainedIn(host.files())
        if (found != null) {
            results = merged
            if (!run.interrupted && merged?.configuration == run.configuration) {
                stale = stale && partial && !merged.covers(review)
                ports.focusMemory.focus = run.focus
            }
        }
        active = null
        host.publish()
        if (found != null) ports.cache?.save(run.scanned, run.configuration, run.focus, found.run)
        restore()
    }

    fun stop() = job.stop()

    /** The review has other files: their results go, and a run on the earlier ones ends. */
    fun reviewChanged() {
        if (results != null || active != null) stale = true
        results = results?.retainedIn(host.files())
        active?.interrupted = true
        job.stop(SAFETY_REVIEW_CHANGED)
        restoreWanted = true
    }

    suspend fun estimate(paths: Set<String>?): SafetyEstimate {
        val scanned = host.files().filter { paths == null || it.path in paths }
        val limits = ports.scanLimits()
        return withContext(host.background) { SafetyEstimate(estimateSafetyScanRequests(scanned, limits), scanned.size) }
    }

    /**
     * Shows the saved results of files that have none: of the configuration shown, or else of the one now set up with the
     * last focus used. Does nothing unless the review changed since the last call.
     */
    fun restore() {
        val cache = ports.cache ?: return
        val review = host.files()
        if (!restoreWanted || job.running && active != null || review.isEmpty()) return
        restoreWanted = false
        val shown = results
        val focus = shown?.focus ?: ports.focusMemory.focus
        val missing = review.filter { shown == null || it.path !in shown.files }
        val configurationNow = configurationNow()
        host.scope.launch {
            val (configuration, found) =
                withContext(host.background) {
                    val configuration = shown?.configuration ?: configurationNow(focus)
                    configuration to cache.restore(missing, configuration)
                }
            if (found.isEmpty() || active != null || results !== shown || review !== host.files()) return@launch
            val files = missing.mapNotNull { file -> found[file.path]?.let { file.path to it.toFileResult(file) } }.toMap()
            val base = shown ?: SafetyResults(SafetySource.LLM, focus = focus, configuration = configuration, restored = true)
            results = base.withRestored(files)
            host.changed()
        }
    }

    /** The configuration a scan with a given focus would have now. The settings are read at once, the rest off the EDT. */
    private fun configurationNow(): (String) -> String {
        val model = ports.model()
        val limits = ports.scanLimits()
        val prompts = ports.prompts()
        return { focus -> configuration(model, prompts, limits, focus) }
    }

    /** Everything that changes what a scan finds. The texts themselves are included, so an update of the plugin counts too. */
    private fun configuration(
        model: SafetyModel,
        prompts: Prompts,
        limits: SafetyScanLimits,
        focus: String,
    ): String =
        reviewFingerprint(
            model.identity,
            safetyScanMessages(prompts, emptyList(), focus).joinToString("\n") { it.content },
            safetyRetryNote(prompts, ""),
            prompts.fingerprint(SafetyScanPrompts.PIPELINE),
            // How many requests run at once does not change what they say.
            limits.copy(concurrency = 1).toString(),
            focus,
            if (host.isDiff) "diff" else "code",
        )
}
